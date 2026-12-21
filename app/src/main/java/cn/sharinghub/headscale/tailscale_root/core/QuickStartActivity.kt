package cn.sharinghub.headscale.tailscale_root.core

import android.app.Activity
import android.os.Bundle
import android.preference.PreferenceManager
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * 无界面快速启动入口（Theme.NoDisplay）。
 *
 * 供自动化场景通过 am 直接拉起，一键完成「安装二进制 → 启动 tailscaled → tailscale up」全流程：
 *
 *   am start -n cn.sharinghub.headscale.tailscale_root/.core.QuickStartActivity
 *   am start -a cn.sharinghub.headscale.tailscale_root.action.QUICK_START \
 *            --es authkey tskey-xxxx --ez use_proxy true
 *
 * Activity 只负责解析参数并转交 QuickStartService，自身立即 finish；
 * 实际工作在 Service 子线程中完成，避免进程被系统提前杀死（与 BootActivity→BootService 同构）。
 *
 * 注意：Theme.NoDisplay 必须在 onResume 之前 finish，否则抛 IllegalStateException。
 */
class QuickStartActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = intent
        LogCollector.log(
            "QuickStart 入口被启动: action=${src?.action}, " +
                "caller=${callingPackage}, extras=${src?.extras?.keySet()}"
        )

        QuickStartService.start(
            context = this,
            authKey = src?.getStringExtra(EXTRA_AUTHKEY),
            useProxy = resolveUseProxy(src),
            forceInstall = src?.getBooleanExtra(EXTRA_FORCE_INSTALL, false) ?: false,
            waitMs = src?.getIntExtra(EXTRA_WAIT_MS, DEFAULT_WAIT_MS) ?: DEFAULT_WAIT_MS
        )
        finish()
    }

    /** 命令行显式传了 use_proxy 就用它，否则回退到 App 设置里保存的值。 */
    private fun resolveUseProxy(src: android.content.Intent?): Boolean {
        if (src != null && src.hasExtra(EXTRA_USE_PROXY)) {
            return src.getBooleanExtra(EXTRA_USE_PROXY, false)
        }
        return PreferenceManager.getDefaultSharedPreferences(this)
            .getBoolean("use_proxy", false)
    }

    companion object {
        const val ACTION_QUICK_START = "cn.sharinghub.headscale.tailscale_root.action.QUICK_START"
        const val EXTRA_AUTHKEY = "authkey"
        const val EXTRA_USE_PROXY = "use_proxy"
        const val EXTRA_FORCE_INSTALL = "force_install"
        const val EXTRA_WAIT_MS = "wait_ms"
        const val DEFAULT_WAIT_MS = 30_000
    }
}
