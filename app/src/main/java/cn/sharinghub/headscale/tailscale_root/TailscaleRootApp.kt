package cn.sharinghub.headscale.tailscale_root

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.preference.PreferenceManager
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

class TailscaleRootApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // 在首个 Activity 创建前应用深色模式偏好，保证整个应用统一生效
        NightModePrefs.applyNightMode(this)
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
