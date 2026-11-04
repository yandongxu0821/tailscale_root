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
    private val pollIntervalMs = 1000L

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

        LogCollector.ensureReady()

        // 监听滚动：用户自己拉上去看历史时关闭 autoFollow，滚回底部时恢复
        logScroll.viewTreeObserver.addOnScrollChangedListener {
            if (!isAdded) return@addOnScrollChangedListener
            autoFollow = isNearBottom(logScroll)
        }

        refreshButton.setOnClickListener { refreshLogs() }
        clearButton.setOnClickListener {
            LogCollector.clear()
            autoFollow = true
            refreshLogs()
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
     * 用户停在底部时 autoFollow 保持 true；手动往上翻一点后就变 false，
     * 不会被每秒的轮询强制拉到底。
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

    private fun refreshLogs() {
        val raw = LogCollector.readAll()

        val filtered = when (currentTag) {
            "app" -> {
                raw.lineSequence()
                    .filter { it.contains("][app] ") }
                    .joinToString("\n")
            }
            "daemon" -> {
                val prefix = Regex("""^\[\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\]\[.+\] """)
                raw.lineSequence()
                    .filter { prefix.find(it) == null && it.isNotBlank() }
                    .joinToString("\n")
            }
            else -> raw
        }

        val display = filtered.ifBlank { getString(R.string.log_empty) }

        // 文本没变就跳过，避免无谓的 TextView 重排 → ScrollView 跳动
        if (logText.text?.toString() == display) return

        logText.text = display

        // 只有用户没在翻历史时才自动跟到底
        if (autoFollow) {
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
