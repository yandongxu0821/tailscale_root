package cn.sharinghub.headscale.tailscale_root.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.core.DaemonManager
import org.json.JSONObject

class HomeFragment : Fragment(R.layout.fragment_home) {

    private lateinit var statusDot: View
    private lateinit var heroNetwork: TextView
    private lateinit var heroState: TextView
    private lateinit var btnRefresh: android.widget.ImageButton
    private lateinit var textHostname: TextView
    private lateinit var textIp: TextView
    private lateinit var textPeerCount: TextView
    private lateinit var textPeersEmpty: TextView
    private lateinit var recyclerPeers: RecyclerView
    private lateinit var diagnosticsPanel: View
    private lateinit var diagnosticsIcon: View
    private lateinit var textStatusOutput: TextView
    private lateinit var textNetcheckOutput: TextView

    private val adapter = PeerAdapter()

    private var loading = false
    private var diagnosticsExpanded = false
    private var netcheckLoaded = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        statusDot = view.findViewById(R.id.hero_status_dot)
        heroNetwork = view.findViewById(R.id.hero_network)
        heroState = view.findViewById(R.id.hero_state)
        btnRefresh = view.findViewById(R.id.btn_refresh)
        textHostname = view.findViewById(R.id.text_hostname)
        textIp = view.findViewById(R.id.text_ip)
        textPeerCount = view.findViewById(R.id.text_peer_count)
        textPeersEmpty = view.findViewById(R.id.text_peers_empty)
        recyclerPeers = view.findViewById(R.id.recycler_peers)
        diagnosticsPanel = view.findViewById(R.id.layout_diagnostics)
        diagnosticsIcon = view.findViewById(R.id.icon_diagnostics)
        textStatusOutput = view.findViewById(R.id.text_status_output)
        textNetcheckOutput = view.findViewById(R.id.text_netcheck_output)

        recyclerPeers.layoutManager = LinearLayoutManager(requireContext())
        // 列表获得焦点会让外层滚动到设备列表处，进入页面时应停在顶部
        recyclerPeers.isFocusable = false
        recyclerPeers.isFocusableInTouchMode = false
        recyclerPeers.adapter = adapter
        adapter.onPeerClick = { peer ->
            findNavController().navigate(
                R.id.navigation_device_detail,
                bundleOf(
                    "peer_name" to peer.name,
                    "peer_ip" to peer.ip,
                    "peer_os" to peer.os,
                    "peer_online" to peer.online,
                    "peer_exit_node" to peer.isExitNode
                )
            )
        }

        btnRefresh.setOnClickListener { refreshState() }
        view.findViewById<View>(R.id.btn_diagnostics).setOnClickListener { toggleDiagnostics() }
        // 避免“诊断信息”成为初始焦点，导致 ScrollView 自动滚动
        view.findViewById<View>(R.id.btn_diagnostics).isFocusable = false

        // 不再直接展示上次缓存的旧数据（信息可能已过期，误导性强），
        // 先用占位符撑住布局，随后 onResume 后台拉取最新状态再填充。
        showPlaceholders()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
    }

    /** 首屏占位：所有可能过期的字段都显示占位，不带任何旧值。 */
    private fun showPlaceholders() {
        val ctx = requireContext()
        statusDot.setBackgroundResource(R.drawable.bg_dot_offline)
        heroState.text = getString(R.string.loading)
        heroState.setTextColor(ContextCompat.getColor(ctx, R.color.app_on_surface_variant))
        heroNetwork.text = getString(R.string.value_placeholder)
        textHostname.text = getString(R.string.value_placeholder)
        textIp.text = getString(R.string.value_placeholder)
        textPeerCount.text = ""
        textPeersEmpty.visibility = View.GONE
        recyclerPeers.visibility = View.GONE
    }

    fun refreshState() {
        if (loading || !isAdded) return
        loading = true
        btnRefresh.isEnabled = false

        Thread {
            val running = DaemonManager.isRunning()
            val statusJson = DaemonManager.getStatusJson()
            val statusText = DaemonManager.getStatus()

            val snapshot = runCatching { parseSnapshot(statusJson.output) }.getOrNull()
            val rawStatus = statusText.output.ifBlank { statusText.error }

            activity?.runOnUiThread {
                loading = false
                if (!isAdded) return@runOnUiThread
                btnRefresh.isEnabled = true
                applySnapshot(running, snapshot, rawStatus)
            } ?: run { loading = false }
        }.start()
    }

    private fun parseSnapshot(jsonText: String): Snapshot {
        val json = JSONObject(jsonText)
        val self = json.optJSONObject("Self")
        val backendState = json.optString("BackendState", "NoState")
        val hostname = self?.optString("HostName").orEmpty()
            .ifBlank { self?.optString("DNSName").orEmpty().trimEnd('.') }
        val ip = firstIp(self)
        val network = json.optJSONObject("CurrentTailnet")
            ?.optString("Name").orEmpty()

        val peers = mutableListOf<Peer>()
        val peerObj = json.optJSONObject("Peer")
        if (peerObj != null) {
            val keys = peerObj.keys()
            while (keys.hasNext()) {
                val peer = peerObj.optJSONObject(keys.next()) ?: continue
                val name = peer.optString("HostName").ifBlank {
                    peer.optString("DNSName").trimEnd('.')
                }
                if (name.isBlank()) continue
                peers += Peer(
                    name = name,
                    ip = firstIp(peer),
                    os = peer.optString("OS"),
                    online = peer.optBoolean("Online", false),
                    isExitNode = peer.optBoolean("ExitNodeOption", false) ||
                        peer.optBoolean("ExitNode", false),
                )
            }
        }
        peers.sortWith(compareByDescending<Peer> { it.online }.thenBy { it.name.lowercase() })

        return Snapshot(backendState, hostname, ip, network, peers)
    }

    private fun firstIp(obj: JSONObject?): String {
        val ips = obj?.optJSONArray("TailscaleIPs") ?: return ""
        return if (ips.length() > 0) ips.optString(0, "") else ""
    }

    private fun applySnapshot(running: Boolean, snapshot: Snapshot?, rawStatus: String) {
        val ctx = requireContext()
        val connected = snapshot?.backendState == "Running"

        // 状态点与状态文字都只反映"是否已连接"，避免和守护进程/在线状态重复展示
        statusDot.setBackgroundResource(
            if (connected) R.drawable.bg_dot_online else R.drawable.bg_dot_offline
        )
        heroState.text = getString(
            if (connected) R.string.state_connected else R.string.state_disconnected
        )
        heroState.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (connected) R.color.state_online else R.color.state_offline
            )
        )

        heroNetwork.text = snapshot?.network.orEmpty()
            .ifBlank { getString(R.string.value_placeholder) }

        textHostname.text = snapshot?.hostname.orEmpty().ifBlank { getString(R.string.value_placeholder) }
        textIp.text = snapshot?.ip.orEmpty().ifBlank { getString(R.string.label_not_assigned) }

        val peers = snapshot?.peers.orEmpty()
        adapter.submit(peers)
        recyclerPeers.visibility = if (peers.isEmpty()) View.GONE else View.VISIBLE
        textPeersEmpty.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
        textPeersEmpty.text = getString(
            if (running) R.string.peers_empty else R.string.peers_empty_offline
        )
        textPeerCount.text = if (peers.isEmpty()) "" else getString(R.string.peer_count_format, peers.size)

        textStatusOutput.text = rawStatus.ifBlank { getString(R.string.diagnostics_empty) }
    }

    private fun toggleDiagnostics() {
        diagnosticsExpanded = !diagnosticsExpanded
        diagnosticsPanel.visibility = if (diagnosticsExpanded) View.VISIBLE else View.GONE
        diagnosticsIcon.rotation = if (diagnosticsExpanded) 90f else 0f
        if (diagnosticsExpanded && !netcheckLoaded) {
            loadNetcheck()
        }
    }

    private fun loadNetcheck() {
        netcheckLoaded = true
        textNetcheckOutput.text = getString(R.string.loading)

        Thread {
            val result = DaemonManager.getNetCheck()
            val output = result.output.ifBlank { result.error }.ifBlank { "-" }
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                textNetcheckOutput.text = output
            }
        }.start()
    }

    private data class Snapshot(
        val backendState: String,
        val hostname: String,
        val ip: String,
        val network: String,
        val peers: List<Peer>,
    )
}
