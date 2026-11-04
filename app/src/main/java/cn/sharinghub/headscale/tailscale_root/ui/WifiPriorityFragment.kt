package cn.sharinghub.headscale.tailscale_root.ui

import android.os.Bundle
import android.view.View
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.SwitchCompat
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import android.widget.LinearLayout
import android.widget.TextView
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.core.WifiConnector
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

/**
 * 优先 WiFi 网络设置页。
 *
 * 列出设备已保存的 WiFi，用户勾选几个作为开机自启的优先目标；
 * 不勾选时，开机自启会自动选择信号最强的已保存网络。
 */
class WifiPriorityFragment : Fragment(R.layout.fragment_wifi_priority) {

    private lateinit var containerNetworks: LinearLayout
    private lateinit var btnRefresh: AppCompatButton
    private var loading = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        containerNetworks = view.findViewById(R.id.container_networks)
        btnRefresh = view.findViewById(R.id.btn_refresh_networks)

        btnRefresh.setOnClickListener { loadNetworks() }
        loadNetworks()
    }

    override fun onResume() {
        super.onResume()
        // 从系统 WiFi 列表刷新（页面首次进入时 onViewCreated 已经加载过一次）
        if (isAdded && containerNetworks.childCount > 0) loadNetworks()
    }

    private fun loadNetworks() {
        if (loading || !isAdded) return
        loading = true
        btnRefresh.isEnabled = false

        val appContext = requireContext().applicationContext
        Thread {
            val networks = runCatching {
                WifiConnector.loadSavedNetworks(appContext)
            }.getOrDefault(emptyList())
            val preferred = WifiConnector.getPreferredSsids(appContext)

            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                loading = false
                btnRefresh.isEnabled = true
                render(networks, preferred)
            }
        }.start()
    }

    private fun render(networks: List<WifiConnector.SavedNetwork>, preferred: List<String>) {
        containerNetworks.removeAllViews()

        if (networks.isEmpty()) {
            val hint = TextView(requireContext()).apply {
                text = getString(R.string.wifi_priority_empty)
                TextViewCompat.setTextAppearance(
                    this,
                    R.style.TextAppearance_TailscaleRoot_RowSubtitle
                )
                setPadding(0, dp(12), 0, dp(12))
            }
            containerNetworks.addView(hint)
            return
        }

        networks.forEach { network ->
            val row = layoutInflater.inflate(R.layout.item_wifi_network, containerNetworks, false)
            row.findViewById<TextView>(R.id.text_ssid).text = network.ssid

            val subtitle = buildString {
                if (network.connected) {
                    append(getString(R.string.wifi_priority_current))
                    append(" · ")
                }
                if (network.rssi != null) {
                    append(getString(R.string.wifi_priority_signal, network.rssi))
                } else {
                    append(getString(R.string.wifi_priority_out_of_range))
                }
            }
            row.findViewById<TextView>(R.id.text_signal).text = subtitle

            val switch = row.findViewById<SwitchCompat>(R.id.switch_preferred)
            switch.isChecked = network.ssid in preferred
            switch.setOnCheckedChangeListener { _, isChecked ->
                togglePreferred(network.ssid, isChecked)
            }

            containerNetworks.addView(row)
        }
    }

    private fun togglePreferred(ssid: String, checked: Boolean) {
        val current = WifiConnector.getPreferredSsids(requireContext()).toMutableList()
        if (checked) {
            if (ssid !in current) current += ssid
        } else {
            current.remove(ssid)
        }
        WifiConnector.savePreferredSsids(requireContext(), current)
        LogCollector.log("优先 WiFi ${if (checked) "勾选" else "取消"}: $ssid", "app")
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
