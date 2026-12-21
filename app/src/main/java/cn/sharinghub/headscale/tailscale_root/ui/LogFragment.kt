package cn.sharinghub.headscale.tailscale_root.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.Fragment
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 日志页。
 *
 * 性能要点（旧实现会卡死 UI）：
 *  - 所有读取都在后台线程完成（executor），主线程只做一次 setText；
 *  - 只 tail 文件尾部 800 行，而不是每秒 cat 整个文件；
 *  - 同一时刻最多一个刷新任务在跑，避免 su 通道被轮询刷屏；
 *  - 轮询间隔 2s，离开页面立即停止。
 */
class LogFragment : Fragment(R.layout.fragment_log) {

    private lateinit var logText: TextView
    private lateinit var refreshButton: View
    private lateinit var clearButton: View
    private lateinit var tagSelect: TextView
    private lateinit var logScroll: ScrollView

    /**
     * "all" — 全部
     * "app" — 只看 App 自己的 LogCollector 消息
     * "daemon" — tailscaled 原生输出（无 tag 前缀的行）
     */
    private var currentTag = "app"
    private val handler = Handler(Looper.getMainLooper())
    private val refreshing = AtomicBoolean(false)
    private val pollIntervalMs = 2000L

    /**
     * 是否跟随到底部。
     * true  — 用户停在底部附近，新日志自动滚到底
     * false — 用户手动向上翻历史，暂停自动滚动
     */
    private var autoFollow = true

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshLogs()
            handler.postDelayed(this, pollIntervalMs)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        logText = view.findViewById(R.id.text_log)
        refreshButton = view.findViewById(R.id.btn_refresh)
        clearButton = view.findViewById(R.id.btn_clear)
        tagSelect = view.findViewById(R.id.tag_select)
        logScroll = view.findViewById(R.id.log_scroll)

        // 目录准备 + 自动清理都走后台，避免主线程 root 调用
        ioExecutor.execute {
            LogCollector.ensureReady()
            runCatching { LogCollector.autoCleanIfNeeded() }
        }

        // 监听滚动：用户自己拉上去看历史时关闭 autoFollow，滚回底部时恢复
        logScroll.viewTreeObserver.addOnScrollChangedListener {
            if (!isAdded) return@addOnScrollChangedListener
            autoFollow = isNearBottom(logScroll)
        }

        refreshButton.setOnClickListener { refreshLogs() }
        clearButton.setOnClickListener {
            autoFollow = true
            ioExecutor.execute {
                LogCollector.clear()
                activity?.runOnUiThread {
                    if (isAdded) refreshLogs()
                }
            }
        }
        tagSelect.setOnClickListener {
            cycleTag()
            autoFollow = true
            refreshLogs()
        }

        updateTagDisplay()
        refreshLogs()
    }

    /**
     * 判断 ScrollView 是否在底部附近（距离底部 < 一屏高度）。
     */
    private fun isNearBottom(sv: ScrollView): Boolean {
        val childHeight = sv.getChildAt(0).height
        val svHeight = sv.height
        val scrollY = sv.scrollY
        val maxScroll = (childHeight - svHeight).coerceAtLeast(0)
        return scrollY >= maxScroll - svHeight / 2
    }

    override fun onResume() {
        super.onResume()
        autoFollow = true
        refreshLogs()
        handler.post(pollRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(pollRunnable)
    }

    override fun onDestroyView() {
        handler.removeCallbacks(pollRunnable)
        super.onDestroyView()
    }

    private fun cycleTag() {
        currentTag = when (currentTag) {
            "all" -> "app"
            "app" -> "daemon"
            else -> "all"
        }
        updateTagDisplay()
    }

    private fun updateTagDisplay() {
        val label = when (currentTag) {
            "app" -> getString(R.string.log_app)
            "daemon" -> getString(R.string.log_daemon)
            else -> getString(R.string.log_general)
        }
        tagSelect.text = label
    }

    /**
     * 后台读取日志尾部，主线程仅更新一次文本。
     * 重叠调用直接丢弃，保证 su 通道不会被轮询压满。
     */
    private fun refreshLogs() {
        if (!isAdded) return
        if (!refreshing.compareAndSet(false, true)) return

        val tag = currentTag
        val emptyText = getString(R.string.log_empty)

        ioExecutor.execute {
            val display = try {
                LogCollector.readTail(800, tag).ifBlank { emptyText }
            } catch (_: Throwable) {
                emptyText
            }

            val act = activity
            if (act == null) {
                refreshing.set(false)
                return@execute
            }
            act.runOnUiThread {
                refreshing.set(false)
                if (!isAdded || !::logText.isInitialized) return@runOnUiThread
                // 文本没变就跳过，避免无谓的 TextView 重排 → ScrollView 跳动
                if (logText.text?.toString() == display) return@runOnUiThread

                logText.text = display
                if (autoFollow) {
                    logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
    }

    companion object {
        /**
         * App 级共享后台线程，**永不 shutdown**。
         *
         * 之前每个 LogFragment 自建线程并在 onDestroy 里 shutdownNow()，
         * 会把正在 await() 的 root 命令线程 interrupt，
         * InterruptedException 冒到 ThreadPoolExecutor 变成 java.lang.Error，
         * 直接杀死进程 —— 这就是"随机崩溃"的来源之一。
         */
        private val ioExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "LogFragment-io").apply { isDaemon = true }
        }
    }
}
