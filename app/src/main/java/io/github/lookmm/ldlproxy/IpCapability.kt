package io.github.lookmm.ldlproxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 底层网络 IP 能力探测。
 *
 * 设计原则：不是"能用 IPv4 就不碰 IPv6"，而是"底层真有 IPv6 出口时才启用双栈"。
 *
 * 一旦向 Android 声明了 IPv6 默认路由，系统就会把 AAAA 目标交给 TUN；
 * 若底层家宽没有 IPv6 出口，这些连接只会在代理侧被黑洞：
 * 有 Happy Eyeballs 的客户端（Chrome）能回退到 IPv4，
 * 而走自有 HTTPDNS 的客户端（微信内置 WebView）会一直等下去。
 *
 * 因此能力判定必须保守且可验证：地址、路由、实测出口三者同时满足才算 v6 可用。
 */
object IpCapability {

    private const val TAG = "LDLProxy"
    private const val TTL_MS = 60_000L
    private const val PROBE_TIMEOUT_MS = 1200

    /** 探测目标：公共 IPv6 DNS，只做 TCP 握手，不发送任何应用数据 */
    private val PROBES = listOf("2400:3200::1" to 53, "240c::6666" to 53)

    data class Cap(val v4: Boolean, val v6: Boolean) {
        val label: String
            get() = when {
                v4 && v6 -> "IPv4+IPv6"
                v6 -> "IPv6"
                else -> "IPv4"
            }
    }

    val IPV4_ONLY = Cap(true, false)

    @Volatile private var cached: Cap? = null
    @Volatile private var cachedAt = 0L

    /** 短 TTL 缓存：避免同一批配置生成里反复做网络探测 */
    fun cachedOrNull(): Cap? = cached?.takeIf { System.currentTimeMillis() - cachedAt < TTL_MS }

    fun invalidate() {
        cached = null
        cachedAt = 0L
    }

    fun detect(context: Context, force: Boolean = false): Cap {
        if (!force) cachedOrNull()?.let { return it }
        val cap = runCatching { probe(context) }.getOrElse {
            Log.w(TAG, "IP 能力探测异常，按 IPv4 单栈处理", it)
            IPV4_ONLY
        }
        cached = cap
        cachedAt = System.currentTimeMillis()
        Log.i(TAG, "底层 IP 能力: ${cap.label} (v4=${cap.v4}, v6=${cap.v6})")
        return cap
    }

    private fun probe(context: Context): Cap {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return IPV4_ONLY
        val caps = cm.getNetworkCapabilities(network) ?: return IPV4_ONLY
        // 当前网络本身就是 VPN 时，它不能作为"底层能力"的来源
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return IPV4_ONLY
        val v4 = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val lp = cm.getLinkProperties(network) ?: return Cap(v4, false)

        // 1) 必须存在全局 IPv6 地址：排除 link-local(fe80::/10)、回环、ULA(fc00::/7)
        val hasGlobalV6 = lp.linkAddresses.any { la ->
            val addr = la.address
            addr is Inet6Address &&
                !addr.isLinkLocalAddress &&
                !addr.isLoopbackAddress &&
                !isUniqueLocal(addr)
        }
        if (!hasGlobalV6) return Cap(v4, false)

        // 2) 必须存在 IPv6 默认路由
        val hasV6Default = lp.routes.any { route ->
            route.destination.address is Inet6Address && route.destination.prefixLength == 0
        }
        if (!hasV6Default) return Cap(v4, false)

        // 3) 必须有实测出口：任一探测目标握手成功才认定 v6 真正可用
        val reachable = PROBES.any { (host, port) -> tcpProbe(network, host, port) }
        return Cap(v4, reachable)
    }

    /** fc00::/7：首字节高 7 位为 1111 110 */
    private fun isUniqueLocal(addr: Inet6Address): Boolean {
        val bytes = addr.address
        if (bytes.isEmpty()) return false
        val first = bytes[0].toInt() and 0xFF
        return (first and 0xFE) == 0xFC
    }

    private fun tcpProbe(network: Network, host: String, port: Int): Boolean {
        val socket = Socket()
        return try {
            // 绑定到底层物理网络：即使 VPN 已建立，这个 socket 也不会被自身 TUN 捕获
            network.bindSocket(socket)
            socket.connect(InetSocketAddress(InetAddress.getByName(host), port), PROBE_TIMEOUT_MS)
            true
        } catch (t: Throwable) {
            Log.d(TAG, "IPv6 出口探测失败 $host: ${t.message}")
            false
        } finally {
            runCatching { socket.close() }
        }
    }
}
