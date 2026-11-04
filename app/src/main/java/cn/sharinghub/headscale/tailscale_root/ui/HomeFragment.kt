package cn.sharinghub.headscale.tailscale_root.ui

import android.content.Context
import android.content.SharedPreferences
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
import org.json.JSONArray
import org.json.JSONObject

class HomeFragment : Fragment(R.layout.fragment_home) {

    private lateinit var statusDot: View
    private lateinit var heroNetwork: TextView
    private lateinit var heroState: TextView
    private lateinit var heroChip: TextView
    private lateinit var btnRefresh: android.widget.ImageButton
    private lateinit var textHostname: TextView
    private lateinit var textIp: TextView
    private lateinit var textOnline: TextView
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
    private var connected = false

    private val cachePrefs: SharedPreferences by lazy {
        requireContext().getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        statusDot = view.findViewById(R.id.hero_status_dot)
        heroNetwork = view.findViewById(R.id.hero_network)
        heroState = view.findViewById(R.id.hero_state)
        heroChip = view.findViewById(R.id.hero_chip)
        btnRefresh = view.findViewById(R.id.btn_refresh)
        textHostname = view.findViewById(R.id.text_hostname)
        textIp = view.findViewById(R.id.text_ip)
        textOnline = view.findViewById(R.id.text_online)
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

        // 先用上次缓存填充页面，随后 onResume 再后台刷新
        loadCachedSnapshot()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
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
            if (snapshot != null) saveSnapshotCache(running, snapshot)
            val rawStatus = statusText.output.ifBlank { statusText.error }

            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                loading = false
                btnRefresh.isEnabled = true
                applySnapshot(running, snapshot, rawStatus)
            }
        }.start()
    }

    /** 读取上次刷新的快照，先渲染页面避免空白。 */
    private fun loadCachedSnapshot() {
        val raw = cachePrefs.getString(KEY_CACHE, null) ?: return
        val cached = runCatching {
            val json = JSONObject(raw)
            val peerArray = json.optJSONArray("peers") ?: JSONArray()
            val peers = mutableListOf<Peer>()
            for (index in 0 until peerArray.length()) {
                val peer = peerArray.optJSONObject(index) ?: continue
                peers += Peer(
                    name = peer.optString("name"),
                    ip = peer.optString("ip"),
                    os = peer.optString("os"),
                    online = peer.optBoolean("online", false),
                    isExitNode = peer.optBoolean("exitNode", false),
                )
            }
            Pair(
                json.optBoolean("running", false),
                Snapshot(
                    backendState = json.optString("backendState", "NoState"),
                    online = json.optBoolean("online", false),
                    hostname = json.optString("hostname"),
                    ip = json.optString("ip"),
                    network = json.optString("network"),
                    peers = peers,
                )
            )
        }.getOrNull() ?: return

        applySnapshot(cached.first, cached.second, "")
    }

    /** 刷新成功后写入缓存，供下次进入页面立即展示。 */
    private fun saveSnapshotCache(running: Boolean, snapshot: Snapshot) {
        val json = JSONObject().apply {
            put("running", running)
            put("backendState", snapshot.backendState)
            put("online", snapshot.online)
            put("hostname", snapshot.hostname)
            put("ip", snapshot.ip)
            put("network", snapshot.network)
            put("peers", JSONArray().apply {
                snapshot.peers.forEach { peer ->
                    put(JSONObject().apply {
                        put("name", peer.name)
                        put("ip", peer.ip)
                        put("os", peer.os)
                        put("online", peer.online)
                        put("exitNode", peer.isExitNode)
                    })
                }
            })
        }
        cachePrefs.edit().putString(KEY_CACHE, json.toString()).apply()
    }

    private fun parseSnapshot(jsonText: String): Snapshot {
        val json = JSONObject(jsonText)
        val self = json.optJSONObject("Self")
        val backendState = json.optString("BackendState", "NoState")
        val hostname = self?.optString("HostName").orEmpty()
            .ifBlank { self?.optString("DNSName").orEmpty().trimEnd('.') }
        val online = self?.optBoolean("Online", false) ?: false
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

        return Snapshot(backendState, online, hostname, ip, network, peers)
    }

    private fun firstIp(obj: JSONObject?): String {
        val ips = obj?.optJSONArray("TailscaleIPs") ?: return ""
        return if (ips.length() > 0) ips.optString(0, "") else ""
    }

    private fun applySnapshot(running: Boolean, snapshot: Snapshot?, rawStatus: String) {
        val ctx = requireContext()
        connected = snapshot?.backendState == "Running"

        statusDot.setBackgroundResource(
            if (snapshot?.online == true) R.drawable.bg_dot_online else R.drawable.bg_dot_offline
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

        val ip = snapshot?.ip.orEmpty()

        heroNetwork.text = snapshot?.network.orEmpty()
            .ifBlank { getString(R.string.value_placeholder) }

        heroChip.text = getString(
            if (running) R.string.value_daemon_running else R.string.value_daemon_stopped
        )
        heroChip.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (running) R.color.state_online else R.color.state_offline
            )
        )

        textHostname.text = snapshot?.hostname.orEmpty().ifBlank { getString(R.string.value_placeholder) }
        textIp.text = ip.ifBlank { getString(R.string.label_not_assigned) }

        val online = snapshot?.online == true
        textOnline.text = getString(if (online) R.string.label_online else R.string.label_offline)
        textOnline.setTextColor(
            ContextCompat.getColor(ctx, if (online) R.color.state_online else R.color.state_offline)
        )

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
        val online: Boolean,
        val hostname: String,
        val ip: String,
        val network: String,
        val peers: List<Peer>,
    )

    private companion object {
        const val CACHE_PREFS = "home_status_cache"
        const val KEY_CACHE = "snapshot"
    }
}
