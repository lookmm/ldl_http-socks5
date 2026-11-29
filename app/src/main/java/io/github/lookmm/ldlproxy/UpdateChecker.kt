package io.github.lookmm.ldlproxy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 版本更新：GitHub 仓库的 version.json 作为唯一元数据源，APK 走 Release 附件。
 *
 * 下载通道与规则集更新完全复用一套逻辑（RulePrefs.updateChannel + ProxyDownloader）：
 *   自动 —— 先直连各镜像，全灭再用代理兜底
 *   直连 —— 只直连
 *   代理 —— 先用当前节点代理，全灭降级直连
 *
 * 元数据源五个：jsdelivr(fastly/cdn) 在国内通常最快，raw 与两个 GitHub 反代(ghfast/gh-proxy)兜底。
 * 拿到后比较 versionCode，大于本机才提示。
 */
object UpdateChecker {
    private const val TAG = "UpdateChecker"
    private const val REPO = "lookmm/ldl_http-socks5"

    private const val RAW_META = "https://raw.githubusercontent.com/$REPO/main/version.json"

    /**
     * 元数据源顺序：GitHub 反代与 raw 在前，jsdelivr 降为兜底。
     * jsdelivr 对 gh 分支文件是快照缓存，实测长期滞留旧版本（曾落后 3 个版本），
     * 放在首位会让客户端读到旧 versionCode 而误判"已是最新"。
     */
    private val META_URLS = listOf(
        "https://ghfast.top/$RAW_META",
        "https://gh-proxy.com/$RAW_META",
        RAW_META,
        "https://fastly.jsdelivr.net/gh/$REPO@main/version.json",
        "https://cdn.jsdelivr.net/gh/$REPO@main/version.json",
    )

    /** Release 附件同样给反代镜像：国内直连 objects.githubusercontent.com 常失败。 */
    private fun apkMirrors(url: String): List<String> = listOf(
        "https://ghfast.top/$url",
        "https://gh-proxy.com/$url",
        url,
    )

    private const val CONNECT_TIMEOUT = 4
    private const val READ_TIMEOUT = 8
    private const val APK_READ_TIMEOUT = 30
    /** 15s 无新增字节即判该源停滞，立刻换源，避免慢速滴流把界面焊死 */
    private const val STALL_MS = 15_000L
    /** 单源下载上限 5 分钟 */
    private const val APK_BUDGET_MS = 300_000L
    /** 检查总预算：源再多也不拖过 20s，超时直接判失败让用户重试 */
    private const val CHECK_BUDGET_MS = 20_000L
    private const val MIN_APK = 100_000L

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val md5: String,
        val size: Long,
        val notes: String,
    ) {
        fun label(): String = "v$versionName（$versionCode）"
    }

    fun currentCode(context: Context): Int = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode
    }.getOrDefault(0)

    fun currentName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    fun channelLabel(channel: String): String = when (channel) {
        "proxy" -> "代理"
        "direct" -> "直连"
        else -> "自动（直连优先，代理兜底）"
    }

    /** 检查最新版本。全部源失败时抛异常，异常信息可直接展示。 */
    fun check(context: Context): Info {
        val channel = RulePrefs.updateChannel(context)
        val node = NodeConfig.load(context)
        val localCode = currentCode(context)
        var best: Info? = null
        var okCount = 0
        var lastErr = "无可用源"
        val deadline = System.currentTimeMillis() + CHECK_BUDGET_MS
        for ((url, viaProxy) in attempts(META_URLS, channel, node)) {
            if (System.currentTimeMillis() > deadline) {
                lastErr = "检查超时（20s）"
                break
            }
            try {
                val text = if (viaProxy) ProxyDownloader.fetchText(url, node) else directText(url)
                val info = parse(text)
                if (info == null) {
                    lastErr = "元数据格式不对"
                } else {
                    okCount++
                    if (best == null || info.versionCode > best.versionCode) best = info
                    // 已确认存在比本机更高的版本，其余源不可能更高，直接收工
                    if (best.versionCode > localCode) {
                        Log.i(TAG, "发现新版本 " + best.label() + "（来源 " + url + "，本机 " + localCode + "）")
                        return best
                    }
                    Log.i(TAG, "源 " + url + " 返回 " + info.label() + "，不高于本机 " + localCode + "，继续查找")
                }
            } catch (t: Throwable) {
                lastErr = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "元数据源不可用 $url(proxy=$viaProxy): $lastErr")
            }
        }
        best?.let { return it }
        throw IllegalStateException(if (okCount == 0) lastErr else "源返回版本异常")
    }

    /** 当前下载连接，取消时直接断开，让阻塞的 read 立刻返回。 */
    @Volatile private var activeConn: HttpURLConnection? = null
    @Volatile private var cancelRequested = false

    /** UI 侧取消：置标志 + 立即断开活动连接，不依赖协程取消。 */
    fun cancelDownload() {
        cancelRequested = true
        runCatching { activeConn?.disconnect() }
        ProxyDownloader.cancel()
    }

    /** 下载 APK 并校验 MD5，返回就绪文件。必须在后台线程调用。 */
    fun download(context: Context, info: Info, onProgress: ((Long, Long) -> Unit)? = null): File {
        val dst = apkFile(context)
        val channel = RulePrefs.updateChannel(context)
        val node = NodeConfig.load(context)
        cancelRequested = false
        var lastErr = "下载失败"
        val total = if (info.size > 0) info.size else -1L
        for ((url, viaProxy) in attempts(apkMirrors(info.url), channel, node)) {
            if (cancelRequested) throw IllegalStateException("已取消")
            try {
                dst.delete()
                onProgress?.invoke(0L, total)
                if (viaProxy) {
                    ProxyDownloader.fetchToFile(url, node, dst, MIN_APK, false, onProgress, total) { cancelRequested }
                } else {
                    directToFile(url, dst, total, onProgress)
                }
                val len = if (dst.exists()) dst.length() else 0L
                if (len < MIN_APK) throw IllegalStateException("文件异常(${len}B)")
                if (info.size > 0 && len != info.size) {
                    dst.delete()
                    throw IllegalStateException("大小不符(${len}/${info.size}B)")
                }
                if (info.md5.isNotBlank() && !md5(dst).equals(info.md5, true)) {
                    dst.delete()
                    throw IllegalStateException("MD5 校验失败")
                }
                Log.i(TAG, "下载完成 ${len}B via=${if (viaProxy) "proxy" else "direct"}")
                return dst
            } catch (t: Throwable) {
                lastErr = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "下载失败 $url(proxy=$viaProxy): $lastErr")
                dst.delete()
                if (cancelRequested) throw IllegalStateException("已取消")
            }
        }
        throw IllegalStateException(lastErr)
    }

    /** 调起系统安装器。缺「安装未知应用」授权时先跳系统开关页并给出可读提示。 */
    fun install(context: Context, apk: File) {
        if (!apk.exists() || apk.length() <= 0L) throw IllegalStateException("安装包不存在，请重新下载")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val go = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
            go.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(go) }
            throw IllegalStateException("请先允许「老戴理」安装未知应用，然后回到本页再点安装")
        }
        val uri: Uri = FileProvider.getUriForFile(context, context.packageName + ".updatefile", apk)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
    }

    fun apkFile(context: Context): File =
        File(File(context.cacheDir, "updates").apply { mkdirs() }, "update.apk")

    // ---------------- 内部 ----------------

    /** 与 RuleSetUpdater.plan 同构的通道排序：proxy 优先 / 直连优先，另一侧兜底。 */
    private fun attempts(urls: List<String>, channel: String, node: NodeConfig): List<Pair<String, Boolean>> {
        val canProxy = node.isConfigured()
        val out = ArrayList<Pair<String, Boolean>>(urls.size * 2)
        if (channel == "proxy" && canProxy) urls.forEach { out.add(it to true) }
        urls.forEach { out.add(it to false) }
        if (channel != "direct" && canProxy) urls.forEach { out.add(it to true) }
        return out
    }

    private fun directText(url: String): String {
        val c = open(url)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun directToFile(url: String, dst: File, total: Long, onProgress: ((Long, Long) -> Unit)?) {
        val c = open(url, APK_READ_TIMEOUT)
        activeConn = c
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val declared = c.contentLengthLong
            if (total > 0 && declared > 0 && declared != total) {
                throw IllegalStateException("源大小异常(${declared}B)")
            }
            val expect = if (declared > 0) declared else total
            dst.parentFile?.mkdirs()
            c.inputStream.use { ins ->
                dst.outputStream().use { outs -> copyStream(ins, outs, expect, onProgress) }
            }
        } finally {
            activeConn = null
            c.disconnect()
        }
    }

    /** 分块拷贝：进度回调 + 15s 停滞检测 + 单源总时长上限 + 取消检查。 */
    private fun copyStream(ins: java.io.InputStream, outs: java.io.OutputStream, total: Long, onProgress: ((Long, Long) -> Unit)?) {
        val buf = ByteArray(64 * 1024)
        var done = 0L
        var lastBump = System.currentTimeMillis()
        var lastReport = 0L
        val start = lastBump
        while (true) {
            if (cancelRequested) throw IllegalStateException("已取消")
            val n = try {
                ins.read(buf)
            } catch (e: java.net.SocketTimeoutException) {
                throw IllegalStateException("下载停滞（${done / 1024}KB 后超时）")
            }
            if (n < 0) break
            if (n > 0) {
                outs.write(buf, 0, n)
                done += n
                lastBump = System.currentTimeMillis()
            }
            val now = System.currentTimeMillis()
            if (now - lastBump > STALL_MS) throw IllegalStateException("下载停滞（${done / 1024}KB 后无数据）")
            if (now - start > APK_BUDGET_MS) throw IllegalStateException("下载超时（${done / 1024}KB）")
            if (onProgress != null && now - lastReport > 200) {
                lastReport = now
                onProgress(done, total)
            }
        }
        outs.flush()
        onProgress?.invoke(done, total)
    }

    private fun open(url: String, readSec: Int = READ_TIMEOUT): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT * 1000
            readTimeout = readSec * 1000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ldl-http-socks5-updater")
            setRequestProperty("Accept", "application/json, application/octet-stream, */*")
        }

    private fun parse(text: String): Info? = runCatching {
        val o = JSONObject(text)
        Info(
            versionCode = o.optInt("versionCode", 0),
            versionName = o.optString("versionName", ""),
            url = o.optString("url", ""),
            md5 = o.optString("md5", ""),
            size = o.optLong("size", 0L),
            notes = o.optString("notes", ""),
        )
    }.getOrNull()?.takeIf { it.versionCode > 0 && it.url.startsWith("http") }

    private fun md5(file: File): String {
        val d = MessageDigest.getInstance("MD5")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                d.update(buf, 0, n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }
}
