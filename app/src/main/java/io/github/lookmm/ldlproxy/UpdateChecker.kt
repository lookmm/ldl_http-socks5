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
 *   自动 —— 每个源先直连、失败立刻换同一源的代理通道（直连/代理交替），减少反代停滞的无效等待
 *   直连 —— 只直连
 *   代理 —— 先用当前节点代理，全灭降级直连
 *
 * 源顺序：GitHub 原生地址优先（直连或代理一次到位），ghfast/gh-proxy 反代兜底。
 * 实测两个反代对 27MB 大文件常停滞数十秒，放在首位会白等两分钟，故降级为兜底。
 *
 * 已下载且校验通过的安装包会缓存复用：首次安装常因「未知来源」未授权失败，
 * 用户授权后再次点击安装直接复用缓存，不再重复下载。
 */
object UpdateChecker {
    private const val TAG = "UpdateChecker"
    private const val REPO = "lookmm/ldl_http-socks5"

    private const val RAW_META = "https://raw.githubusercontent.com/$REPO/main/version.json"

    /**
     * 元数据源顺序：GitHub raw 直连优先，反代后置，jsdelivr 兜底。
     * - jsdelivr 对 gh 分支文件是快照缓存，实测长期滞留旧版本，只能兜底；
     * - ghfast / gh-proxy 对小文件还行，但大文件常停滞，故不作为首选。
     */
    private val META_URLS = listOf(
        RAW_META,
        "https://ghfast.top/$RAW_META",
        "https://gh-proxy.com/$RAW_META",
        "https://fastly.jsdelivr.net/gh/$REPO@main/version.json",
        "https://cdn.jsdelivr.net/gh/$REPO@main/version.json",
    )

    /**
     * APK 源顺序：GitHub 原生地址优先（可直连也可走代理，取决于通道设置），
     * ghfast/gh-proxy 反代放最后兜底——实测二者对 27MB 包停滞严重。
     */
    private fun apkMirrors(url: String): List<String> = listOf(
        url,
        "https://ghfast.top/$url",
        "https://gh-proxy.com/$url",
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
        else -> "自动（直连优先，失败即时切代理）"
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
        val dst = apkFile(context, info.versionCode)
        val channel = RulePrefs.updateChannel(context)
        val node = NodeConfig.load(context)
        cancelRequested = false
        reusedCache = false
        var lastErr = "下载失败"
        val total = if (info.size > 0) info.size else -1L

        // 已有校验通过的完整包（典型场景：上次装到一半被「未知来源」权限拦下），直接复用
        cachedApk(context, info)?.let {
            reusedCache = true
            onProgress?.invoke(it.length(), it.length())
            Log.i(TAG, "复用已下载安装包 ${it.length()}B，跳过下载")
            return it
        }
        pruneOldApks(context, dst)
        for ((url, viaProxy) in attempts(apkMirrors(info.url), channel, node)) {
            if (cancelRequested) throw IllegalStateException("已取消")
            try {
                dst.delete()
                onProgress?.invoke(0L, total)
                if (viaProxy) {
                    ProxyDownloader.fetchToFile(url, node, dst, MIN_APK, false, onProgress, total, isCancelled = { cancelRequested })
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

    /** 本次下载是否直接复用了本地已有安装包（UI 据此区分文案）。 */
    @Volatile
    var reusedCache: Boolean = false
        private set

    /** 缓存包按版本号命名，避免旧版本残留被误复用。 */
    fun apkFile(context: Context, versionCode: Int): File =
        File(File(context.cacheDir, "updates").apply { mkdirs() }, "update-$versionCode.apk")

    /**
     * 复用已完整下载的安装包：存在、大小与 MD5 都与远端元数据一致才复用。
     * 首次安装常因「未知来源」未授权而失败，用户授权后再次点击安装应当直接用缓存续装，
     * 而不是再下一次 27MB。校验不通过则删掉脏文件，走正常下载。
     */
    fun cachedApk(context: Context, info: Info, verifyMd5: Boolean = true): File? {
        val f = apkFile(context, info.versionCode)
        if (!f.isFile || f.length() < MIN_APK) return null
        if (info.size > 0 && f.length() != info.size) {
            runCatching { f.delete() }
            return null
        }
        if (verifyMd5 && info.md5.isNotBlank() && !md5(f).equals(info.md5, true)) {
            runCatching { f.delete() }
            return null
        }
        return f
    }

    /** 只保留当前版本的缓存包，其余清掉，避免 cache 目录越滚越大。 */
    private fun pruneOldApks(context: Context, keep: File) {
        File(context.cacheDir, "updates").listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("update-") && f.absolutePath != keep.absolutePath) {
                runCatching { f.delete() }
            }
        }
    }

    // ---------------- 内部 ----------------

    /**
     * 通道排序：与 RuleSetUpdater.plan 同构，但「自动」改为逐源交替（同一源先直连、失败立刻走代理）。
     * 旧逻辑是「所有源直连完，再所有源代理」，遇到反代停滞会让用户白等近两分钟；
     * 现在 GitHub 原生地址直连一失败就能马上用代理打通。
     */
    private fun attempts(urls: List<String>, channel: String, node: NodeConfig): List<Pair<String, Boolean>> {
        val canProxy = node.isConfigured()
        val out = ArrayList<Pair<String, Boolean>>(urls.size * 2)
        when {
            channel == "proxy" && canProxy -> {
                urls.forEach { out.add(it to true) }
                urls.forEach { out.add(it to false) }
            }
            channel == "direct" || !canProxy -> urls.forEach { out.add(it to false) }
            else -> urls.forEach { url ->
                out.add(url to false)
                out.add(url to true)
            }
        }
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
