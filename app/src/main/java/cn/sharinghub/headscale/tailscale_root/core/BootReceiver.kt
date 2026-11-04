package cn.sharinghub.headscale.tailscale_root.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * 开机自启入口。
 *
 * 只负责读取开关并启动 BootService，实际工作在 Service 的子线程中完成。
 * 这样避免了 onReceive 返回后进程被系统杀死导致延迟任务不执行的问题。
 *
 * 处理两个 action：
 *   - ACTION_BOOT_COMPLETED         （普通开机完成）
 *   - ACTION_LOCKED_BOOT_COMPLETED  （direct boot 阶段，部分机型只发这个）
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) return

        // LOCKED_BOOT_COMPLETED 在 direct boot 阶段触发，此时凭据加密存储可能不可用，
        // 等用户解锁后 BOOT_COMPLETED 会再次触发，那时再启动服务。
        // 但部分机型只发 LOCKED_BOOT_COMPLETED，所以两种都尝试启动。
        LogCollector.log("收到开机广播: action=$action, sdk=${Build.VERSION.SDK_INT}")

        try {
            BootService.startFromPrefs(context)
        } catch (e: Exception) {
            LogCollector.log("⚠ 启动 BootService 失败: ${e.message}")
        }
    }
}
