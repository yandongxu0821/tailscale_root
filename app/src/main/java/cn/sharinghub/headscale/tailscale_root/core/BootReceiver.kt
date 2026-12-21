package cn.sharinghub.headscale.tailscale_root.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * 开机自启入口。
 *
 * 只负责读取开关并启动 BootService，实际工作在 Service 的子线程中完成。
 * 这样避免了 onReceive 返回后进程被系统杀死导致延迟任务不执行的问题。
 *
 * 处理两个 action：
 *   - ACTION_BOOT_COMPLETED         （普通开机完成）
 *   - ACTION_LOCKED_BOOT_COMPLETED  （direct boot 阶段，部分机型只发这个）
 *
 * 注意：本 onReceive 内**禁止执行任何 su 命令**。
 * 原因：Flyme / MIUI 等定制 ROM 给广播接收器的 deadline 很严（几百 ms），
 * 同步 su 会阻塞 BroadcastQueue 导致进程被杀（文档 §问题 1）。
 * 以前的 LogCollector.log() 内部也会触发 su，已改成 Log.d。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) return

        Log.d(TAG, "收到开机广播: action=$action, sdk=${Build.VERSION.SDK_INT}")

        try {
            BootService.startFromPrefs(context)
        } catch (e: Exception) {
            Log.e(TAG, "启动 BootService 失败: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
