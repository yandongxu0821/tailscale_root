package cn.sharinghub.headscale.tailscale_root

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.preference.PreferenceManager
import cn.sharinghub.headscale.tailscale_root.core.BinaryInstaller
import cn.sharinghub.headscale.tailscale_root.core.PersistentSu
import cn.sharinghub.headscale.tailscale_root.core.UpdateManager
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

class TailscaleRootApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // 在首个 Activity 创建前应用深色模式偏好，保证整个应用统一生效
        NightModePrefs.applyNightMode(this)

        LogCollector.init(this)

        // 预热长期 su 进程，避免后续每次 RootShell.exec 都 fork 新 su 进程导致
        // SuperSU NativeAccess 广播进程泄漏（设备 vmalloc 只有 ~240MB，几分钟就爆）。
        // fork 失败不影响主流程——RootShell 内部会 fallback 到单次 su -c。
        Thread {
            PersistentSu.ensureStarted()
            // 启动时做一次日志目录准备（应用日志已在 init 中创建/清空）
            LogCollector.ensureReady()
            // 超限兜底清理（>512KB 截断）
            runCatching { LogCollector.autoCleanIfNeeded() }

            // 包内不再携带二进制：首次启动未安装时自动下载安装；
            // 用户手动清除部署后跳过自动安装，避免下次冷启动又装回来。
            if (!BinaryInstaller.isInstalled() && !UpdateManager.isAutoInstallSkipped(this)) {
                LogCollector.log("首次启动：未检测到 tailscale 二进制，开始自动安装")
                val result = UpdateManager.installOrUpdate(this)
                LogCollector.log("首次启动安装结果: success=${result.success}, ${result.message}")
            }
        }.start()
    }

    override fun onTerminate() {
        super.onTerminate()
        PersistentSu.shutdown()
    }
}

/**
 * 深色模式偏好：自动模式（跟随系统）优先，否则使用手动开关。
 */
object NightModePrefs {

    private const val KEY_AUTO_DARK = "theme_auto_dark"
    private const val KEY_DARK = "theme_dark"

    fun isAutoDark(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(KEY_AUTO_DARK, true)

    fun isDark(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(KEY_DARK, false)

    fun saveAutoDark(context: Context, enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putBoolean(KEY_AUTO_DARK, enabled)
        }
    }

    fun saveDark(context: Context, enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putBoolean(KEY_DARK, enabled)
        }
    }

    fun isSystemDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun applyNightMode(context: Context) {
        AppCompatDelegate.setDefaultNightMode(
            when {
                isAutoDark(context) -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                isDark(context) -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_NO
            }
        )
    }
}
