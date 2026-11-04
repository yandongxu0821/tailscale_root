package cn.sharinghub.headscale.tailscale_root.core

import android.app.Activity
import android.os.Bundle
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * 无界面（Theme.NoDisplay）开机入口。
 *
 * 用途：部分 ROM（如 Flyme）会在开机时拦截 BOOT_COMPLETED 广播，导致第三方应用的进程
 * 拉不起来（系统日志：Unable to launch app ... : process is bad）。
 * 此时由 root 开机钩子执行
 *   am start -n cn.sharinghub.headscale.tailscale_root/.core.BootActivity
 * 通过 Activity 启动路径拉起进程，再复用 BootService 完成自启任务。
 *
 * 注意：必须在 onResume 之前 finish，否则 Theme.NoDisplay 会抛 IllegalStateException。
 */
class BootActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogCollector.log("收到 root 开机钩子启动")
        BootService.startFromPrefs(this)
        finish()
    }
}
