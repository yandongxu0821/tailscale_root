package cn.sharinghub.headscale.tailscale_root.core

import android.content.Context
import android.os.Build
import android.preference.PreferenceManager
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.Locale

object UpdateManager {

    private const val VERSION_ENDPOINT = "https://pkgs.tailscale.com/stable/?mode=json"
    private const val DOWNLOAD_BASE = "https://pkgs.tailscale.com/stable/"
    private const val PREF_SKIP_AUTO_INSTALL = "skip_binary_auto_install"
    private const val DOWNLOAD_MAX_ATTEMPTS = 3

    data class Result(val success: Boolean, val message: String)

    enum class InstallStage { IDLE, CHECKING, DOWNLOADING, EXTRACTING, REPLACING, VERIFYING, RESTARTING }

    data class InstallProgress(
        val stage: InstallStage,
        val downloadedBytes: Long = 0,
        val totalBytes: Long = 0,
    ) {
        val percent: Int
            get() = if (totalBytes > 0) (downloadedBytes * 100 / totalBytes).toInt().coerceIn(0, 100) else 0
    }

    /** 安装是否正在执行（含首启自动安装），UI 据此禁用按钮并展示进度。 */
    @Volatile
    var installRunning: Boolean = false
        private set

    @Volatile
    var lastProgress: InstallProgress = InstallProgress(InstallStage.IDLE)
        private set

    private val progressListeners = java.util.concurrent.CopyOnWriteArraySet<(InstallProgress) -> Unit>()
    private var lastDownloadReport = 0L

    fun addProgressListener(listener: (InstallProgress) -> Unit) {
        progressListeners += listener
        listener(lastProgress)
    }

    fun removeProgressListener(listener: (InstallProgress) -> Unit) {
        progressListeners -= listener
    }

    private fun reportProgress(stage: InstallStage, downloaded: Long = 0, total: Long = 0) {
        val progress = InstallProgress(stage, downloaded, total)
        lastProgress = progress
        progressListeners.forEach { runCatching { it(progress) } }
    }

    private fun reportDownloadProgress(downloaded: Long, total: Long) {
        val now = System.currentTimeMillis()
        // 下载进度最多每 200ms 刷一次，完成时必发一次
        if (now - lastDownloadReport < 200 && downloaded != total) return
        lastDownloadReport = now
        reportProgress(InstallStage.DOWNLOADING, downloaded, total)
    }

    data class LocalVersions(val tailscale: String?, val tailscaled: String?) {
        val installed: Boolean get() = tailscale != null && tailscaled != null
    }

    /** 远端版本信息：TarballsVersion + Tarballs 中各架构对应的安装包文件名。 */
    data class RemoteRelease(val version: String, val tarballs: Map<String, String>)

    fun checkRemoteVersion(context: Context): RemoteRelease? {
        return try {
            val conn = openHttpConnection(context, VERSION_ENDPOINT, 10_000, 10_000)
            if (conn.responseCode != 200) {
                LogCollector.log("获取版本号失败，HTTP ${conn.responseCode}")
                return null
            }

            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val json = org.json.JSONObject(text)
            val version = json.optString("TarballsVersion", "").trim()
            val tarballsJson = json.optJSONObject("Tarballs")
            val tarballs = mutableMapOf<String, String>()
            if (tarballsJson != null) {
                for (key in tarballsJson.keys()) {
                    val name = tarballsJson.optString(key, "").trim()
                    if (name.isNotEmpty()) tarballs[key] = name
                }
            }
            if (version.isEmpty() || tarballs.isEmpty()) {
                LogCollector.log("远端版本信息不完整：version=$version, tarballs=${tarballs.keys}")
                return null
            }
            RemoteRelease(version, tarballs)
        } catch (e: Exception) {
            LogCollector.log("检查远端版本失败：${e.message}")
            null
        }
    }

    /**
     * 读取 App 设置中的更新代理配置；未开启或无有效地址时返回 null（直连）。
     * 开关为 SettingsFragment 中的 "通过代理检查更新"（check_update_proxy）。
     */
    private fun resolveUpdateProxy(context: Context): Proxy? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        if (!prefs.getBoolean("check_update_proxy", false)) return null

        val useSocks = prefs.getBoolean("proxy_use_socks", true)
        val raw = (if (useSocks) {
            prefs.getString("socks5_proxy_url", "socks5://127.0.0.1:10808")
        } else {
            prefs.getString("http_proxy_url", "")
        }).orEmpty().trim()

        if (raw.isEmpty()) {
            LogCollector.log("已开启更新代理，但${if (useSocks) "SOCKS5" else "HTTP"}代理地址为空，回退直连")
            return null
        }

        val withScheme = if (raw.contains("://")) raw else {
            "${if (useSocks) "socks5" else "http"}://$raw"
        }
        return try {
            val uri = URI(withScheme)
            val host = uri.host?.removePrefix("[")?.removeSuffix("]")
            if (host.isNullOrBlank()) {
                LogCollector.log("更新代理地址无效：$raw，回退直连")
                return null
            }
            val port = if (uri.port > 0) uri.port else if (useSocks) 1080 else 8080
            val type = if (useSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP
            LogCollector.log("更新使用代理：${if (useSocks) "SOCKS5" else "HTTP"} $host:$port")
            Proxy(type, InetSocketAddress(host, port))
        } catch (e: Exception) {
            LogCollector.log("解析更新代理失败：${e.message}，回退直连")
            null
        }
    }

    private fun openHttpConnection(
        context: Context,
        url: String,
        connectTimeout: Int,
        readTimeout: Int
    ): HttpURLConnection {
        val proxy = resolveUpdateProxy(context)
        val conn = if (proxy != null) {
            URL(url).openConnection(proxy) as HttpURLConnection
        } else {
            URL(url).openConnection() as HttpURLConnection
        }
        conn.requestMethod = "GET"
        conn.connectTimeout = connectTimeout
        conn.readTimeout = readTimeout
        return conn
    }

    /**
     * 读取本地两个二进制的版本：
     *   /data/local/tailscale/tailscale version
     *   /data/local/tailscale/tailscaled --version
     * 各自取输出第一行作为版本号。
     */
    fun getLocalVersions(): LocalVersions {
        return LocalVersions(
            tailscale = readVersion("${BinaryInstaller.getTailscalePath()} version"),
            tailscaled = readVersion("${BinaryInstaller.getTailscaledPath()} --version")
        )
    }

    private fun readVersion(cmd: String): String? {
        return try {
            val res = RootShell.exec(cmd)
            if (!res.success) return null
            res.output.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            LogCollector.log("读取本地版本失败：${e.message}")
            null
        }
    }

    /**
     * 检测设备 CPU 架构，返回 Tailscale 官方包命名使用的架构名：
     * arm / arm64 / amd64（对应 x86-64）。
     */
    fun detectArch(): String? {
        // 优先用系统声明的 ABI：模拟器/转译环境里 uname 可能被伪装成 aarch64，
        // 实际能原生跑的是 x86_64 包，用 ABI 判断更可靠。
        val abis = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Build.SUPPORTED_ABIS.toList()
        } else {
            @Suppress("DEPRECATION")
            listOf(Build.CPU_ABI, Build.CPU_ABI2)
        }
        for (abi in abis) {
            mapArch(abi.lowercase(Locale.ROOT))?.let { return it }
        }

        val uname = RootShell.exec("uname -m").output
            .lineSequence().firstOrNull().orEmpty()
            .trim().lowercase(Locale.ROOT)
        // armv7l / armv8l 等内核输出统一映射为 Tailscale 的 arm
        return mapArch(uname)
    }

    private fun mapArch(value: String): String? = when (value) {
        "armv7l", "armv8l", "armv6l", "arm", "armeabi-v7a", "armeabi" -> "arm"
        "aarch64", "arm64", "arm64-v8a" -> "arm64"
        "x86_64", "amd64" -> "amd64"
        else -> null
    }

    /**
     * 下载安装包，支持断点续传：未完成的内容保存在 `.part` 文件中，
     * 失败或中断后下次用 HTTP Range 接着下，最多尝试 3 次。
     */
    fun downloadTgz(context: Context, url: String, version: String, arch: String): File? {
        val finalFile = File(context.cacheDir, "tailscale_update_${version}_${arch}.tgz")
        val partFile = File(context.cacheDir, "tailscale_update_${version}_${arch}.tgz.part")
        if (finalFile.isFile && finalFile.length() > 0) {
            LogCollector.log("复用已下载安装包：${finalFile.absolutePath}")
            return finalFile
        }

        repeat(DOWNLOAD_MAX_ATTEMPTS) { attempt ->
            val resumedFrom = if (partFile.isFile) partFile.length() else 0L
            try {
                LogCollector.log(
                    "开始下载：$url（第 ${attempt + 1} 次，已有 $resumedFrom 字节）"
                )
                val conn = openHttpConnection(context, url, 15_000, 30_000)
                if (resumedFrom > 0) conn.setRequestProperty("Range", "bytes=$resumedFrom-")
                val code = conn.responseCode
                if (code != 200 && code != 206) {
                    LogCollector.log("下载失败，HTTP $code")
                    conn.disconnect()
                    // 416 = 续传区间非法（如服务端文件已变），丢弃重来
                    if (code == 416) partFile.delete()
                    return@repeat
                }

                // 206 = 服务端接受续传，追加写；200 = 忽略 Range，从头写
                val append = code == 206 && resumedFrom > 0
                val total = conn.contentLength.toLong() + (if (append) resumedFrom else 0L)
                var downloaded = if (append) resumedFrom else 0L
                reportDownloadProgress(downloaded, total)
                conn.inputStream.use { input ->
                    FileOutputStream(partFile, append).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            downloaded += read
                            reportDownloadProgress(downloaded, total)
                        }
                    }
                }
                conn.disconnect()

                if (partFile.length() == 0L) {
                    LogCollector.log("下载失败：文件为空")
                    partFile.delete()
                    return@repeat
                }
                if (total > 0 && partFile.length() < total) {
                    LogCollector.log("下载不完整：${partFile.length()}/$total，保留断点续传")
                    return@repeat
                }
                if (partFile.renameTo(finalFile)) {
                    LogCollector.log("已下载到 ${finalFile.absolutePath}")
                    return finalFile
                }
                LogCollector.log("下载完成但重命名失败：${partFile.absolutePath}")
                return partFile
            } catch (e: Exception) {
                LogCollector.log("下载中断（保留已下载部分用于续传）：${e.message}")
            }
        }
        return null
    }

    private fun extractTgz(tgz: File, destDir: File): Boolean {
        return try {
            val cmd = "tar -xzf '${tgz.absolutePath}' -C '${destDir.absolutePath}'"
            val res = RootShell.exec(cmd)
            if (!res.success) {
                LogCollector.log("解压失败：${res.output.ifBlank { res.error }}")
                return false
            }
            true
        } catch (e: Exception) {
            LogCollector.log("解压失败：${e.message}")
            false
        }
    }

    private fun findBinaries(dir: File): Pair<File, File>? {
        var tailscaleFile: File? = null
        var tailscaledFile: File? = null
        dir.walkTopDown().forEach { file ->
            if (file.isFile) {
                when (file.name) {
                    "tailscale" -> if (tailscaleFile == null) tailscaleFile = file
                    "tailscaled" -> if (tailscaledFile == null) tailscaledFile = file
                }
            }
        }
        val tailscale = tailscaleFile
        val tailscaled = tailscaledFile
        return if (tailscale != null && tailscaled != null) tailscale to tailscaled else null
    }

    private fun versionEquals(local: String?, remote: String): Boolean =
        local != null && (local == remote || local.startsWith("$remote-"))

    private fun verifyInstalled(remote: String): Pair<Boolean, String> {
        val v = getLocalVersions()
        val ok = versionEquals(v.tailscale, remote) && versionEquals(v.tailscaled, remote)
        val detail = "tailscale=${v.tailscale ?: "无法读取"}, " +
            "tailscaled=${v.tailscaled ?: "无法读取"}, 期望=$remote"
        if (ok) {
            LogCollector.log("二进制校验通过：$detail")
        } else {
            LogCollector.log("⚠ 二进制校验失败：$detail")
        }
        return ok to detail
    }

    private fun waitDaemonStopped(timeoutMs: Long = 3_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!DaemonManager.isRunning()) return true
            Thread.sleep(200)
        }
        return !DaemonManager.isRunning()
    }

    /**
     * 统一安装/更新入口：
     *   - 本地缺少任一二进制 → 全新安装（不停/不启守护进程，由调用方负责启动）
     *   - 本地已安装 → 检查版本，落后/不一致则更新（停守护进程 → 备份 → 原子替换 → 校验 → 重启）
     *   - [force] = true 时跳过“已是最新”判断强制重装
     * 替换或校验失败时自动回滚到备份；首次安装失败则清理残缺文件。
     */
    @Synchronized
    fun installOrUpdate(context: Context, force: Boolean = false): Result {
        var tgz: File? = null
        var extractDir: File? = null
        var backupCreated = false
        var freshInstall = false
        var committed = false
        var daemonWasRunning = false

        try {
            installRunning = true
            reportProgress(InstallStage.CHECKING)
            val local = getLocalVersions()
            freshInstall = !local.installed
            val action = if (freshInstall) "安装" else "更新"
            LogCollector.log(
                "二进制${action}检查：tailscale=${local.tailscale ?: "未安装"}, " +
                    "tailscaled=${local.tailscaled ?: "未安装"}"
            )

            val release = checkRemoteVersion(context) ?: return Result(false, "无法获取远端版本")
            val remote = release.version
            LogCollector.log("远端版本=$remote")

            if (!freshInstall && !force &&
                versionEquals(local.tailscale, remote) &&
                versionEquals(local.tailscaled, remote)
            ) {
                setAutoInstallSkipped(context, false)
                return Result(true, "已是最新版本：$remote")
            }

            val arch = detectArch() ?: return Result(false, "不支持的 CPU 架构")
            val tarballName = release.tarballs[arch]
                ?: return Result(false, "远端未提供架构 $arch 的安装包")
            val downloadUrl = if (tarballName.startsWith("http")) {
                tarballName
            } else {
                DOWNLOAD_BASE + tarballName
            }
            LogCollector.log("当前架构=$arch，目标版本=$remote，安装包=$tarballName")

            tgz = downloadTgz(context, downloadUrl, remote, arch) ?: return Result(false, "下载失败")

            val dir = File(context.cacheDir, "tailscale_update_${remote}_${arch}")
            RootShell.exec("rm -rf '${dir.absolutePath}'")
            if (!dir.mkdirs()) {
                LogCollector.log("创建解压目录失败：${dir.absolutePath}")
                return Result(false, "创建解压目录失败")
            }
            extractDir = dir
            reportProgress(InstallStage.EXTRACTING)
            if (!extractTgz(tgz, dir)) return Result(false, "解压失败")

            val binaries = findBinaries(dir) ?: return Result(false, "未在解压目录找到二进制文件")
            reportProgress(InstallStage.REPLACING)
            if (!BinaryInstaller.stageBinaries(binaries.first, binaries.second)) {
                return Result(false, "准备新二进制失败")
            }

            if (!freshInstall) {
                daemonWasRunning = DaemonManager.isRunning()
                if (daemonWasRunning) {
                    if (!DaemonManager.stopDaemon() || !waitDaemonStopped()) {
                        return Result(false, "停止 tailscaled 失败")
                    }
                }
                if (!BinaryInstaller.backupExisting()) {
                    if (daemonWasRunning) DaemonManager.startDaemon(context)
                    return Result(false, "备份旧二进制失败")
                }
                backupCreated = true
            }

            if (!BinaryInstaller.commitStaged()) {
                val rolledBack = rollback(context, backupCreated, daemonWasRunning)
                return Result(false, "替换二进制失败${if (rolledBack) "，已回滚" else "，回滚失败"}")
            }
            committed = true

            reportProgress(InstallStage.VERIFYING)
            val (verified, detail) = verifyInstalled(remote)
            if (!verified) {
                val rolledBack = rollback(context, backupCreated, daemonWasRunning)
                return Result(false, "新二进制校验失败（$detail）${if (rolledBack) "，已回滚" else "，回滚失败"}")
            }

            if (!freshInstall) {
                reportProgress(InstallStage.RESTARTING)
                if (!DaemonManager.startDaemon(context)) {
                    val rolledBack = rollback(context, backupCreated, restartDaemon = true)
                    return Result(false, "重启 tailscaled 失败${if (rolledBack) "，已回滚" else "，回滚失败"}")
                }
            }

            val message = if (freshInstall) "安装成功：$remote" else "更新成功：$remote"
            BinaryInstaller.ensurePermissions()
            setAutoInstallSkipped(context, false)
            LogCollector.log(message)
            return Result(true, message)
        } catch (e: Exception) {
            LogCollector.log("安装/更新异常：${e.message}")
            if (committed) {
                rollback(context, backupCreated, daemonWasRunning)
            } else if (!freshInstall && daemonWasRunning && !DaemonManager.isRunning()) {
                DaemonManager.startDaemon(context)
            }
            return Result(false, "安装/更新异常：${e.message}")
        } finally {
            BinaryInstaller.cleanupStaging()
            extractDir?.let { RootShell.exec("rm -rf '${it.absolutePath}'") }
            tgz?.let { RootShell.exec("rm -f '${it.absolutePath}'") }
            installRunning = false
            reportProgress(InstallStage.IDLE)
        }
    }

    private fun rollback(context: Context, backupCreated: Boolean, restartDaemon: Boolean): Boolean {
        if (backupCreated) {
            val ok = BinaryInstaller.rollbackFromBackup()
            LogCollector.log(if (ok) "已回滚到旧二进制" else "⚠ 回滚旧二进制失败")
            if (ok && restartDaemon && !DaemonManager.isRunning()) {
                val started = DaemonManager.startDaemon(context)
                LogCollector.log("回滚后启动旧守护进程: $started")
            }
            return ok
        }
        BinaryInstaller.removeInstalled()
        LogCollector.log("首次安装失败，已清理不完整的二进制")
        return true
    }

    /** 用户手动清除部署后，冷启动不再自动安装。 */
    fun isAutoInstallSkipped(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_SKIP_AUTO_INSTALL, false)

    private fun setAutoInstallSkipped(context: Context, skipped: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putBoolean(PREF_SKIP_AUTO_INSTALL, skipped)
            .apply()
    }

    /**
     * 清除本地部署：停止守护进程，删除二进制、状态、日志、UpConfig 与下载缓存，
     * 并标记跳过后续冷启动的自动安装；再次部署需手动点「安装 / 更新」。
     */
    @Synchronized
    fun uninstallLocal(context: Context): Result {
        DaemonManager.stopDaemon()
        val binariesRemoved = BinaryInstaller.removeAll()
        File(context.filesDir, "tailscale").deleteRecursively()
        context.cacheDir.listFiles()
            ?.filter { it.name.startsWith("tailscale_update_") }
            ?.forEach { it.deleteRecursively() }
        setAutoInstallSkipped(context, true)
        LogCollector.log("已清除本地部署：二进制删除=${if (binariesRemoved) "成功" else "失败"}")
        return if (binariesRemoved) {
            Result(true, "二进制、状态、日志与配置已清除")
        } else {
            Result(false, "二进制删除失败，请检查 root 权限")
        }
    }
}
