package io.github.lookmm.ldlproxy

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64

/**
 * 连接前的节点可用性探测。
 *
 * 背景：内核起得来不代表节点收流量。socks 用户名/密码写错时，内核照常建 TUN、
 * 照常"已连接"，只是所有代理流量被节点拒绝，表现为直连能上、外网全挂，用户无从判断。
 * 这里在启动内核前先做一次真实的认证握手（再做一次 CONNECT 出网确认），
 * 失败直接返回可读原因，由服务把连接判为失败。
 */
object NodeProbe {

    private const val CONNECT_HOST = "www.baidu.com"
    private const val CONNECT_PORT = 443

    /** 成功返回 null；失败返回可直接展示给用户的中文原因。 */
    fun check(node: NodeConfig, timeoutMs: Int = 6000): String? {
        if (!node.isConfigured()) return "未配置代理节点，请先填写节点地址与端口"
        return try {
            if (node.type.equals("socks", true)) {
                checkSocks(node, timeoutMs)
            } else {
                checkHttp(node, timeoutMs)
            }
        } catch (t: java.net.SocketTimeoutException) {
            "节点无响应：${node.host}:${node.port} 连接超时"
        } catch (t: Throwable) {
            "节点不可用：" + (t.message ?: t.javaClass.simpleName)
        }
    }

    // ---------------- SOCKS5 ----------------

    private fun checkSocks(node: NodeConfig, timeoutMs: Int): String? {
        Socket().use { s ->
            s.connect(InetSocketAddress(node.host, node.port), timeoutMs)
            s.soTimeout = timeoutMs
            s.tcpNoDelay = true
            val out = s.getOutputStream()
            val ins = s.getInputStream()

            val hasAuth = node.user.isNotBlank()
            out.write(if (hasAuth) byteArrayOf(5, 1, 2) else byteArrayOf(5, 1, 0))
            out.flush()
            val greet = readN(ins, 2)
            if (greet[0] != 5.toByte()) return "该端口不是 SOCKS5 服务（握手响应异常）"
            when (val method = greet[1].toInt() and 0xFF) {
                0xFF -> return "节点拒绝所有认证方式"
                0x02 -> {
                    if (!hasAuth) return "节点要求用户名密码认证，但当前未填写账号"
                    val buf = ByteArrayOutputStream()
                    val u = node.user.toByteArray()
                    val p = node.pass.toByteArray()
                    buf.write(1)
                    buf.write(u.size)
                    buf.write(u)
                    buf.write(p.size)
                    buf.write(p)
                    out.write(buf.toByteArray())
                    out.flush()
                    val r = readN(ins, 2)
                    val status = r[1].toInt() and 0xFF
                    if (status != 0) {
                        return "代理认证失败：用户名或密码错误（SOCKS5 返回 0x%02X）".format(status)
                    }
                }
                0x00 -> {
                    // 节点免认证：只要连得上就算通过，不再做 CONNECT 校验
                    if (hasAuth) return null
                }
                else -> return "节点认证方式不受支持（0x%02X）".format(method)
            }

            // 认证通过后再 CONNECT 一次，确认节点真的能把流量送出去
            val req = ByteArrayOutputStream()
            req.write(5)
            req.write(1)
            req.write(0)
            req.write(3) // 域名寻址
            val hostBytes = CONNECT_HOST.toByteArray()
            req.write(hostBytes.size)
            req.write(hostBytes)
            req.write((CONNECT_PORT shr 8) and 0xFF)
            req.write(CONNECT_PORT and 0xFF)
            out.write(req.toByteArray())
            out.flush()

            val head = readN(ins, 4)
            if (head[0] != 5.toByte()) return "节点响应异常（CONNECT 应答头错误）"
            val rep = head[1].toInt() and 0xFF
            if (rep != 0) {
                return "节点认证通过但无法出网（SOCKS5 错误码 $rep），请检查节点出口或稍后重试"
            }
            val atyp = head[3].toInt() and 0xFF
            when (atyp) {
                1 -> readN(ins, 4 + 2)
                4 -> readN(ins, 16 + 2)
                3 -> {
                    val len = readN(ins, 1)[0].toInt() and 0xFF
                    readN(ins, len + 2)
                }
                else -> return null
            }
            return null
        }
    }

    // ---------------- HTTP / HTTPS 代理 ----------------

    private fun checkHttp(node: NodeConfig, timeoutMs: Int): String? {
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(node.host, node.port), timeoutMs)
            raw.soTimeout = timeoutMs
            raw.tcpNoDelay = true
            val socket: Socket = if (node.tls) {
                ProxyDownloader.layeredSocket(raw, node.host, node.port)
            } else {
                raw
            }
            val out = socket.getOutputStream()
            val ins = socket.getInputStream()

            val sb = StringBuilder()
            sb.append("CONNECT ").append(CONNECT_HOST).append(':').append(CONNECT_PORT)
                .append(" HTTP/1.1\r\n")
                .append("Host: ").append(CONNECT_HOST).append(':').append(CONNECT_PORT).append("\r\n")
                .append("User-Agent: LDLProxy/1.0\r\n")
                .append("Proxy-Connection: keep-alive\r\n")
            if (node.user.isNotBlank()) {
                val token = Base64.getEncoder()
                    .encodeToString((node.user + ":" + node.pass).toByteArray())
                sb.append("Proxy-Authorization: Basic ").append(token).append("\r\n")
            }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray())
            out.flush()

            val head = readHead(ins)
            val code = head.lineSequence().firstOrNull()
                ?.split(' ')?.getOrNull(1)?.toIntOrNull()
                ?: return "节点响应异常（无法解析状态行）"
            when {
                code == 407 -> return "代理认证失败：用户名或密码错误（HTTP 407）"
                code in 200..299 -> return null
                else -> return "节点拒绝连接（HTTP $code），请检查节点配置"
            }
        } finally {
            runCatching { raw.close() }
        }
    }

    private fun readHead(ins: InputStream): String {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (buf.size() < 8192) {
            val b = ins.read()
            if (b < 0) break
            buf.write(b)
            last4 = (last4 shl 8) or b
            if ((last4 and 0xFFFFFF) == 0x0D0A0D0A) break
        }
        return buf.toString("ISO-8859-1")
    }

    private fun readN(ins: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = ins.read(out, read, n - read)
            if (r <= 0) throw IllegalStateException("节点提前断开连接")
            read += r
        }
        return out
    }

}
