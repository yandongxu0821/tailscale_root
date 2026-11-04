package cn.sharinghub.headscale.tailscale_root.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.core.DaemonManager

class DeviceDetailFragment : Fragment(R.layout.fragment_device_detail) {

    private var pingRunning = false

    private var sampleCount = 0
    private var minMs = Double.MAX_VALUE
    private var maxMs = 0.0
    private var totalMs = 0.0

    private lateinit var textPingMessage: TextView
    private lateinit var layoutPingChart: View
    private lateinit var chartPingLine: PingChartView
    private lateinit var textPingStats: TextView
    private lateinit var rowPingRoute: View
    private lateinit var textPingRoute: TextView
    private lateinit var textPingLast: TextView

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val args = requireArguments()
        val name = args.getString(ARG_NAME).orEmpty()
        val ip = args.getString(ARG_IP).orEmpty()
        val os = args.getString(ARG_OS).orEmpty()
        val online = args.getBoolean(ARG_ONLINE, false)
        val exitNode = args.getBoolean(ARG_EXIT_NODE, false)

        view.findViewById<TextView>(R.id.text_peer_name).text =
            name.ifBlank { getString(R.string.value_placeholder) }
        view.findViewById<TextView>(R.id.text_peer_ip).text =
            ip.ifBlank { getString(R.string.label_not_assigned) }
        view.findViewById<TextView>(R.id.text_peer_os).text =
            os.ifBlank { getString(R.string.value_placeholder) }
        view.findViewById<TextView>(R.id.text_peer_exit_node).text =
            getString(if (exitNode) R.string.exit_node_yes else R.string.exit_node_no)

        val textOnline = view.findViewById<TextView>(R.id.text_peer_online)
        textOnline.text = getString(if (online) R.string.label_online else R.string.label_offline)
        textOnline.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (online) R.color.state_online else R.color.state_offline
            )
        )

        textPingMessage = view.findViewById(R.id.text_ping_message)
        layoutPingChart = view.findViewById(R.id.layout_ping_chart)
        chartPingLine = view.findViewById(R.id.chart_ping_line)
        textPingStats = view.findViewById(R.id.text_ping_stats)
        rowPingRoute = view.findViewById(R.id.row_ping_route)
        textPingRoute = view.findViewById(R.id.text_ping_route)
        textPingLast = view.findViewById(R.id.text_ping_last)

        val btnPing = view.findViewById<AppCompatButton>(R.id.btn_ping)
        val target = ip.ifBlank { name }

        btnPing.setOnClickListener {
            if (pingRunning) return@setOnClickListener
            pingRunning = true
            btnPing.isEnabled = false

            sampleCount = 0
            minMs = Double.MAX_VALUE
            maxMs = 0.0
            totalMs = 0.0
            chartPingLine.clear()
            layoutPingChart.visibility = View.GONE
            rowPingRoute.visibility = View.GONE
            textPingMessage.visibility = View.VISIBLE
            textPingMessage.text = getString(R.string.ping_running)

            Thread {
                val result = DaemonManager.tailscalePing(target) { line ->
                    val delay = parseDelay(line)
                    val routeRes = if (delay != null) parseRoute(line) else null
                    activity?.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        if (delay != null) onPingPoint(delay, routeRes)
                    }
                }

                val output = result.output.ifBlank { result.error }
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    pingRunning = false
                    btnPing.isEnabled = true
                    if (sampleCount == 0) {
                        layoutPingChart.visibility = View.GONE
                        textPingMessage.visibility = View.VISIBLE
                        textPingMessage.text =
                            output.ifBlank { getString(R.string.ping_no_reply) }.trim()
                    }
                }
            }.start()
        }
    }

    /** 每收到一行 ping 结果绘制一个数据点并刷新统计。 */
    private fun onPingPoint(delayMs: Double, routeRes: Int?) {
        chartPingLine.addPoint(delayMs.toFloat())

        sampleCount += 1
        totalMs += delayMs
        minMs = minOf(minMs, delayMs)
        maxMs = maxOf(maxMs, delayMs)

        textPingMessage.visibility = View.GONE
        layoutPingChart.visibility = View.VISIBLE
        textPingStats.text = getString(
            R.string.ping_stats_format,
            sampleCount,
            minMs,
            totalMs / sampleCount,
            maxMs
        )
        if (routeRes != null) {
            textPingRoute.setText(routeRes)
        }
        textPingLast.text = getString(R.string.ping_last_format, delayMs)
        rowPingRoute.visibility = View.VISIBLE
    }

    /** 从一行输出中解析延迟（毫秒）；非 pong 行返回 null。 */
    private fun parseDelay(line: String): Double? {
        val match = Regex("in\\s+([0-9]+(?:\\.[0-9]+)?)(ms|µs|us|s)\\b").find(line)
            ?: return null
        val value = match.groupValues[1].toDoubleOrNull() ?: return null
        return when (match.groupValues[2]) {
            "s" -> value * 1000
            "µs", "us" -> value / 1000
            else -> value
        }
    }

    /** 根据输出判断路径类型：直连 / peer relay / DERP 中转。 */
    private fun parseRoute(line: String): Int? {
        val lower = line.lowercase()
        return when {
            lower.contains("derp") -> R.string.ping_route_derp
            lower.contains("relay") -> R.string.ping_route_peer_relay
            Regex("via\\s+[^\\s]+:[0-9]+").containsMatchIn(line) -> R.string.ping_route_direct
            else -> null
        }
    }

    companion object {
        const val ARG_NAME = "peer_name"
        const val ARG_IP = "peer_ip"
        const val ARG_OS = "peer_os"
        const val ARG_ONLINE = "peer_online"
        const val ARG_EXIT_NODE = "peer_exit_node"
    }
}
