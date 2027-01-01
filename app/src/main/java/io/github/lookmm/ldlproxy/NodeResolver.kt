package io.github.lookmm.ldlproxy

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Locale
import java.util.Random

/**
 * 代理节点地址解析。
 *
 * 解决两个会让"填域名连不上、填 IP 能连"的问题：
 * 1. 部分移动网络的系统 DNS 对自定义域名解析失败/超时 —— 回退到直连 UDP 查询国内公共 DNS；
 * 2. 内核侧节点域名若被 DNS 规则送进 dns-proxy（经代理的 DoH），会形成
 *    "解析代理域名要先连代理"的死循环 —— 解析成功后直接把 IP 字面量交给内核出站，
 *    域名只保留给 TLS SNI。
 */
object NodeResolver {

    private const val TYPE_A = 1
    private const val TYPE_CNAME = 5
    private const val TYPE_AAAA = 28
    private const val DNS_PORT = 53
    private const val DNS_QUERY_TIMEOUT_MS = 1200
    private const val CACHE_TTL_MS = 5 * 60 * 1000L
    private val FALLBACK_DNS = listOf("223.5.5.5", "119.29.29.29")

    private data class Cache(val host: String, val at: Long, val addresses: List<InetAddress>)

    @Volatile private var cache: Cache? = null

    fun isIpLiteral(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        if (h.isEmpty()) return false
        if (h.contains(':')) {
            return runCatching { InetAddress.getByName(h) is Inet6Address }.getOrDefault(false)
        }
        val parts = h.split('.')
        return parts.size == 4 && parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all(Char::isDigit) &&
                (p.toIntOrNull() ?: 256) in 0..255
        }
    }

    fun normalizeHost(host: String): String {
        val raw = host.trim().removePrefix("[").removeSuffix("]").trimEnd('.')
        if (raw.isEmpty()) return ""
        return try {
            if (raw.all { it.code < 128 }) raw.lowercase(Locale.ROOT)
            else IDN.toASCII(raw).lowercase(Locale.ROOT)
        } catch (t: Throwable) {
            raw.lowercase(Locale.ROOT)
        }
    }

    /**
     * 解析节点地址。优先系统 DNS（兼容内网域名/VPN DNS），失败后改装直连 UDP
     * 查询 223.5.5.5 / 119.29.29.29。结果缓存 5 分钟，供内核出站直接使用。
     */
    fun resolve(host: String, @Suppress("UNUSED_PARAMETER") timeoutMs: Int = 2500): List<InetAddress> {
        val h = normalizeHost(host)
        if (h.isEmpty()) return emptyList()
        if (isIpLiteral(h)) {
            return runCatching { listOf(InetAddress.getByName(h)) }.getOrDefault(emptyList())
        }
        cache?.let { c ->
            if (c.host == h && System.currentTimeMillis() - c.at <= CACHE_TTL_MS && c.addresses.isNotEmpty()) {
                return c.addresses
            }
        }
        val system = runCatching { InetAddress.getAllByName(h).toList() }.getOrDefault(emptyList())
        val addrs = (if (system.isNotEmpty()) system else fallbackResolve(h))
            .distinctBy { it.hostAddress ?: it.toString() }
        if (addrs.isNotEmpty()) cache = Cache(h, System.currentTimeMillis(), addrs)
        return addrs
    }

    /** 本次成功连上的地址 → 内核出站 server 使用的 IP 字面量。 */
    fun dialAddress(addresses: List<InetAddress>): String? {
        if (addresses.isEmpty()) return null
        val pick = addresses.firstOrNull { it is Inet4Address } ?: addresses.first()
        return pick.hostAddress
    }

    /** 最近解析结果（未过期时），用于内核重载时不再走域名解析。 */
    fun cachedDialHost(host: String, maxAgeMs: Long = CACHE_TTL_MS): String? {
        val h = normalizeHost(host)
        if (h.isEmpty()) return null
        if (isIpLiteral(h)) return h
        val c = cache ?: return null
        if (c.host != h || System.currentTimeMillis() - c.at > maxAgeMs || c.addresses.isEmpty()) return null
        return dialAddress(c.addresses)
    }

    private fun fallbackResolve(host: String): List<InetAddress> {
        val result = ArrayList<InetAddress>()
        for (server in FALLBACK_DNS) {
            result += queryDns(host, TYPE_A, server, 0)
            if (result.isEmpty()) result += queryDns(host, TYPE_AAAA, server, 0)
            if (result.isNotEmpty()) break
        }
        return result
    }

    private fun queryDns(host: String, qtype: Int, server: String, depth: Int): List<InetAddress> {
        if (depth > 4) return emptyList()
        val id = Random().nextInt(0x10000)
        val query = buildQuery(id, host, qtype)
        val buf = ByteArray(1500)
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = DNS_QUERY_TIMEOUT_MS
                socket.connect(InetSocketAddress(server, DNS_PORT))
                socket.send(DatagramPacket(query, query.size))
                val resp = DatagramPacket(buf, buf.size)
                socket.receive(resp)
                parseAnswer(buf, resp.length, id, qtype, server, depth)
            }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    private fun buildQuery(id: Int, host: String, qtype: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((id shr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(0x01) // RD
        out.write(0x00)
        out.write(0x00); out.write(0x01) // QDCOUNT=1
        repeat(6) { out.write(0x00) } // AN/NS/AR COUNT
        for (label in host.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 63) return ByteArray(0)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        out.write((qtype shr 8) and 0xFF); out.write(qtype and 0xFF)
        out.write(0x00); out.write(0x01) // IN
        return out.toByteArray()
    }

    private fun parseAnswer(
        data: ByteArray, len: Int, id: Int, qtype: Int, server: String, depth: Int
    ): List<InetAddress> {
        if (len < 12) return emptyList()
        val rid = u16(data, 0)
        if (rid != id) return emptyList()
        val flags = u16(data, 2)
        if ((flags and 0x8000) == 0) return emptyList() // 不是应答
        if ((flags and 0x000F) != 0) return emptyList() // NXDOMAIN 等
        val qdCount = u16(data, 4)
        val anCount = u16(data, 6)
        var off = 12
        for (i in 0 until qdCount) {
            val next = skipName(data, off, len) ?: return emptyList()
            off = next + 4
            if (off > len) return emptyList()
        }
        val out = ArrayList<InetAddress>()
        var cname: String? = null
        for (i in 0 until anCount) {
            val next = skipName(data, off, len) ?: break
            off = next
            if (off + 10 > len) break
            val type = u16(data, off)
            val rdLen = u16(data, off + 8)
            val rdStart = off + 10
            if (rdStart + rdLen > len) break
            if (type == TYPE_A && rdLen == 4) {
                out.add(InetAddress.getByAddress(data.copyOfRange(rdStart, rdStart + 4)))
            } else if (type == TYPE_AAAA && rdLen == 16) {
                out.add(InetAddress.getByAddress(data.copyOfRange(rdStart, rdStart + 16)))
            } else if (type == TYPE_CNAME) {
                cname = decodeName(data, rdStart, len)
            }
            off = rdStart + rdLen
        }
        if (out.isEmpty() && cname != null) {
            return queryDns(cname, qtype, server, depth + 1)
        }
        return out
    }

    private fun u16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    private fun skipName(data: ByteArray, start: Int, len: Int): Int? {
        var off = start
        var guard = 0
        while (off < len && guard++ < 128) {
            val l = data[off].toInt() and 0xFF
            if (l == 0) return off + 1
            if ((l and 0xC0) == 0xC0) return if (off + 2 <= len) off + 2 else null
            off += 1 + l
        }
        return null
    }

    private fun decodeName(data: ByteArray, start: Int, len: Int): String? {
        val sb = StringBuilder()
        var off = start
        var guard = 0
        while (off < len && guard++ < 128) {
            val l = data[off].toInt() and 0xFF
            if (l == 0) break
            if ((l and 0xC0) == 0xC0) {
                if (off + 1 >= len) return null
                off = ((l and 0x3F) shl 8) or (data[off + 1].toInt() and 0xFF)
                continue
            }
            if (off + 1 + l > len) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(data, off + 1, l, Charsets.US_ASCII))
            off += 1 + l
        }
        return if (sb.isEmpty()) null else sb.toString()
    }
}
