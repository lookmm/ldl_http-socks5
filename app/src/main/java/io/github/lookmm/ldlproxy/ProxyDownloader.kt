package io.github.lookmm.ldlproxy

import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.Locale
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** 服务端返回 304：本地副本仍然有效，调用方应复用已存在的文件。 */
class NotModifiedException : java.io.IOException("HTTP 304 未修改")

/**
 * 手写 HTTP CONNECT 隧道的下载器。
 *
 * 为什么不用 HttpURLConnection 走代理：
 * 节点（gost 之类）要求 Proxy-Authorization: Basic xxx，而 HttpURLConnection 在
 * CONNECT 阶段遇到 407 不会回调 Authenticator（Oracle JDK 才支持，Android 的
 * OkHttp 实现不认），直接抛 "unexpected end of stream"，导致代理通道 100% 失败。
 *
 * 这里自己发 CONNECT、自己带 Basic 凭据，隧道建好后再在其上做 TLS + HTTP/1.1 请求。
 *
 * 只支持 http 代理（socks 走原路径）；支持 3xx 重定向、Content-Length 与 chunked、
 * 连接/读取超时。任何异常都抛出，交由上层快速切下一个源。
 */
object ProxyDownloader {
    private const val TAG = "ProxyDownloader"
    private const val MAX_REDIRECT = 4
    private const val STALL_MS = 15_000L
    private const val BUDGET_MS = 300_000L

    /** 当前活动 socket，取消时立即关闭，令阻塞 read 立刻抛出。 */
    @Volatile private var current: Socket? = null

    fun cancel() {
        runCatching { current?.close() }
    }

    private fun brief(t: Throwable): String = t.javaClass.simpleName + ":" + (t.message ?: "")

    /** 下载 url 到 dst，成功后返回 "host · 通道说明"；失败抛异常。headers 用于带条件请求头（If-None-Match / If-Modified-Since）。 */
    fun fetchToFile(
        url: String,
        node: NodeConfig,
        dst: File,
        minBytes: Long,
        checkSrs: Boolean,
        onProgress: ((Long, Long) -> Unit)? = null,
        total: Long = -1L,
        isCancelled: () -> Boolean = { false },
        headers: Map<String, String> = emptyMap(),
        metaOut: MutableMap<String, String>? = null,
    ): String {
        var currentUrl = url
        var redirects = 0
        while (true) {
            if (isCancelled()) throw IllegalStateException("已取消")
            val outcome = once(currentUrl, node, dst, onProgress, total, isCancelled, headers, metaOut)
            if (outcome.redirect != null) {
                if (redirects++ >= MAX_REDIRECT) throw IllegalStateException("重定向过多")
                currentUrl = outcome.redirect!!
                continue
            }
            if (dst.length() < minBytes) {
                val n = dst.length()
                dst.delete()
                throw IllegalStateException("内容异常(${n}B)")
            }
            if (checkSrs) {
                val head = ByteArray(3)
                dst.inputStream().use { it.read(head) }
                if (head[0] != 'S'.code.toByte() || head[1] != 'R'.code.toByte() || head[2] != 'S'.code.toByte()) {
                    dst.delete()
                    throw IllegalStateException("非 SRS 文件")
                }
            }
            return "代理 ${node.host}:${node.port}"
        }
    }

    /** 下载文本（给恶意域名清单用）。 */
    fun fetchText(url: String, node: NodeConfig): String {
        val dst = File.createTempFile("pd", ".txt", null)
        try {
            var currentUrl = url
            var redirects = 0
            while (true) {
                val outcome = once(currentUrl, node, dst, null, -1L, isCancelled = { false })
                if (outcome.redirect != null) {
                    if (redirects++ >= MAX_REDIRECT) throw IllegalStateException("重定向过多")
                    currentUrl = outcome.redirect!!
                    continue
                }
                return dst.readText()
            }
        } finally {
            dst.delete()
        }
    }

    private class Outcome(val redirect: String?)

    private fun once(
        url: String,
        node: NodeConfig,
        dst: File,
        onProgress: ((Long, Long) -> Unit)?,
        total: Long,
        isCancelled: () -> Boolean,
        headers: Map<String, String> = emptyMap(),
        metaOut: MutableMap<String, String>? = null,
    ): Outcome {
        val u = java.net.URL(url)
        val https = u.protocol.equals("https", true)
        val host = u.host
        val port = if (u.port > 0) u.port else if (https) 443 else 80
        var raw: Socket? = null
        try {
            // 解析节点地址（系统 DNS 失败时回退公共 DNS），逐个地址尝试
            val addrs = NodeResolver.resolve(node.host, 3000)
                .sortedBy { if (it is Inet4Address) 0 else 1 }
                .take(3)
            if (addrs.isEmpty()) throw IllegalStateException("节点域名解析失败：${node.host}")
            var lastError: Throwable? = null
            var connected: Socket? = null
            for (addr in addrs) {
                val candidate = Socket()
                try {
                    candidate.connect(InetSocketAddress(addr, node.port), 6000)
                    connected = candidate
                    break
                } catch (t: Throwable) {
                    lastError = t
                    runCatching { candidate.close() }
                }
            }
            val sock: Socket = connected ?: throw (lastError ?: IllegalStateException("无法连接节点"))
            raw = sock
            current = sock
            sock.soTimeout = 15000

            val auth = StringBuilder("CONNECT ").append(host).append(':').append(port)
                .append(" HTTP/1.1\r\nHost: ").append(host).append(':').append(port)
                .append("\r\nUser-Agent: LDLProxy/1.0\r\n")
            if (node.user.isNotBlank()) {
                val token = Base64.getEncoder()
                    .encodeToString((node.user + ":" + node.pass).toByteArray())
                auth.append("Proxy-Authorization: Basic ").append(token).append("\r\n")
            }
            auth.append("Proxy-Connection: keep-alive\r\n\r\n")

            val out = sock.getOutputStream()
            out.write(auth.toString().toByteArray())
            out.flush()

            val tunnelIn = BufferedInputStream(sock.getInputStream())
            val head = readHead(tunnelIn)
            val code = statusOf(head) ?: throw IllegalStateException("隧道无响应")
            if (code != 200) {
                if (code == 407) throw IllegalStateException("代理鉴权失败(407)")
                throw IllegalStateException("隧道建立失败($code)")
            }

            val base = sock
            val socket: Socket = if (https) {
                val ssl = layered(SSLSocketFactory.getDefault() as SSLSocketFactory, base, host, port)
                ssl.soTimeout = 15000
                ssl.startHandshake()
                ssl
            } else base

            val path = if (u.file.isNullOrEmpty()) "/" else u.file
            val reqBuilder = StringBuilder("GET ").append(path).append(" HTTP/1.1\r\nHost: ").append(host)
                .append("\r\nUser-Agent: LDLProxy/1.0\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n")
            for ((hk, hv) in headers) {
                if (hv.isNotBlank()) reqBuilder.append(hk).append(": ").append(hv).append("\r\n")
            }
            val req = reqBuilder.append("\r\n").toString()
            val so = socket.getOutputStream()
            so.write(req.toByteArray())
            so.flush()

            val din = BufferedInputStream(socket.getInputStream())
            val respHead = readHead(din)
            val status = statusOf(respHead) ?: throw IllegalStateException("响应异常")
            // 记录条件请求所需的校验头，供上层下次发 If-None-Match / If-Modified-Since
            if (metaOut != null) {
                headerOf(respHead, "etag")?.trim()?.takeIf { it.isNotEmpty() }?.let { metaOut["etag"] = it }
                headerOf(respHead, "last-modified")?.trim()?.takeIf { it.isNotEmpty() }?.let { metaOut["last-modified"] = it }
            }
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                val loc = headerOf(respHead, "location") ?: throw IllegalStateException("重定向缺 Location")
                return Outcome(loc)
            }
            if (status == 304) throw NotModifiedException()
            if (status != 200) throw IllegalStateException("HTTP $status")

            val declared = headerOf(respHead, "content-length")?.trim()?.toLongOrNull()
            if (total > 0 && declared != null && declared != total) {
                throw IllegalStateException("源大小异常(${declared}B)")
            }
            val expect = if (declared != null && declared > 0) declared else total
            dst.parentFile?.mkdirs()
            dst.outputStream().use { fo ->
                if ((headerOf(respHead, "transfer-encoding") ?: "").contains("chunked", true)) {
                    copyChunked(din, fo, expect, onProgress, isCancelled)
                } else if (declared != null) {
                    copyN(din, fo, declared, expect, onProgress, isCancelled)
                } else {
                    copyAll(din, fo, expect, onProgress, isCancelled)
                }
            }
            return Outcome(null)
        } catch (t: Throwable) {
            Log.w(TAG, "代理下载失败 ${brief(t)} $url")
            dst.delete()
            throw t
        } finally {
            current = null
            try {
                raw?.close()
            } catch (_: Throwable) {
            }
        }
    }


    /**
     * 对外暴露的分层 TLS 建连，供 NodeProbe 在 https 代理上做认证探测复用同一套反射实现。
     */
    fun layeredSocket(base: Socket, host: String, port: Int): Socket =
        layered(SSLSocketFactory.getDefault() as SSLSocketFactory, base, host, port)

    /**
     * android.jar 的 SSLSocketFactory 桩里没暴露 createSocket(Socket, String, int, boolean)
     * 这个分层重载，编译期取不到，所以用反射拿运行时的实现；反射失败返回明确异常，
     * 由上层快速回退到直连，不会卡住。
     */
    private fun layered(factory: SSLSocketFactory, base: Socket, host: String, port: Int): SSLSocket {
        return try {
            val m = factory.javaClass.getMethod(
                "createSocket",
                Socket::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
            m.invoke(factory, base, host, port, true) as SSLSocket
        } catch (t: Throwable) {
            throw IllegalStateException("TLS 隧道建立失败:" + brief(t))
        }
    }

    private fun readHead(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) break
            val c = b.toChar()
            sb.append(c)
            if (sb.length >= 4 && sb.endsWith("\r\n\r\n")) break
            if (sb.length > 16384) throw IllegalStateException("响应头过长")
        }
        return sb.toString()
    }

    private fun statusOf(head: String): Int? {
        val line = head.lineSequence().firstOrNull() ?: return null
        val parts = line.split(' ')
        return if (parts.size >= 2) parts[1].toIntOrNull() else null
    }

    private fun headerOf(head: String, name: String): String? {
        val key = name.lowercase(Locale.ROOT) + ":"
        for (line in head.lineSequence()) {
            if (line.lowercase(Locale.ROOT).startsWith(key)) return line.substring(key.length).trim()
        }
        return null
    }

    private fun copyN(
        input: InputStream,
        out: java.io.OutputStream,
        len: Long,
        total: Long,
        onProgress: ((Long, Long) -> Unit)?,
        isCancelled: () -> Boolean,
    ) {
        var left = len
        val buf = ByteArray(32 * 1024)
        var lastBump = System.currentTimeMillis()
        var lastReport = 0L
        val start = lastBump
        while (left > 0) {
            if (isCancelled()) throw IllegalStateException("已取消")
            val n = try {
                input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            } catch (e: java.net.SocketTimeoutException) {
                throw IllegalStateException("下载停滞（剩 ${left / 1024}KB）")
            }
            if (n <= 0) throw IllegalStateException("连接被提前关闭(剩 $left)")
            out.write(buf, 0, n)
            left -= n
            val now = System.currentTimeMillis()
            if (now - lastBump > STALL_MS) throw IllegalStateException("下载停滞（剩 ${left / 1024}KB）")
            lastBump = now
            if (now - start > BUDGET_MS) throw IllegalStateException("下载超时")
            if (onProgress != null && now - lastReport > 200) {
                lastReport = now
                onProgress(len - left, total)
            }
        }
        onProgress?.invoke(len, total)
    }

    private fun copyAll(
        input: InputStream,
        out: java.io.OutputStream,
        total: Long,
        onProgress: ((Long, Long) -> Unit)?,
        isCancelled: () -> Boolean,
    ) {
        val buf = ByteArray(32 * 1024)
        var done = 0L
        var lastBump = System.currentTimeMillis()
        var lastReport = 0L
        val start = lastBump
        while (true) {
            if (isCancelled()) throw IllegalStateException("已取消")
            val n = try {
                input.read(buf)
            } catch (e: java.net.SocketTimeoutException) {
                throw IllegalStateException("下载停滞（${done / 1024}KB 后超时）")
            }
            if (n < 0) break
            if (n > 0) {
                out.write(buf, 0, n)
                done += n
                lastBump = System.currentTimeMillis()
            }
            val now = System.currentTimeMillis()
            if (now - lastBump > STALL_MS) throw IllegalStateException("下载停滞（${done / 1024}KB 后无数据）")
            if (now - start > BUDGET_MS) throw IllegalStateException("下载超时（${done / 1024}KB）")
            if (onProgress != null && now - lastReport > 200) {
                lastReport = now
                onProgress(done, total)
            }
        }
        onProgress?.invoke(done, total)
    }

    private fun copyChunked(
        input: InputStream,
        out: java.io.OutputStream,
        total: Long,
        onProgress: ((Long, Long) -> Unit)?,
        isCancelled: () -> Boolean,
    ) {
        val buf = ByteArray(32 * 1024)
        var done = 0L
        var lastBump = System.currentTimeMillis()
        var lastReport = 0L
        val start = lastBump
        while (true) {
            if (isCancelled()) throw IllegalStateException("已取消")
            val line = readAsciiLine(input) ?: throw IllegalStateException("chunk 结束异常")
            val size = line.trim().split(' ')[0].toIntOrNull(16) ?: throw IllegalStateException("chunk 头异常")
            if (size == 0) break
            var left = size
            while (left > 0) {
                if (isCancelled()) throw IllegalStateException("已取消")
                val n = try {
                    input.read(buf, 0, minOf(buf.size, left))
                } catch (e: java.net.SocketTimeoutException) {
                    throw IllegalStateException("下载停滞（${done / 1024}KB 后超时）")
                }
                if (n <= 0) throw IllegalStateException("chunk 数据不全")
                out.write(buf, 0, n)
                left -= n
                done += n
                val now = System.currentTimeMillis()
                if (now - lastBump > STALL_MS) throw IllegalStateException("下载停滞（${done / 1024}KB 后无数据）")
                lastBump = now
                if (now - start > BUDGET_MS) throw IllegalStateException("下载超时")
                if (onProgress != null && now - lastReport > 200) {
                    lastReport = now
                    onProgress(done, total)
                }
            }
            readAsciiLine(input)
        }
        onProgress?.invoke(done, total)
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == 10) break
            if (b != 13) sb.append(b.toChar())
        }
        return sb.toString()
    }
}
