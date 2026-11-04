package cn.sharinghub.headscale.tailscale_root.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatAutoCompleteTextView
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.core.DaemonManager
import cn.sharinghub.headscale.tailscale_root.core.TaildropManager
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import org.json.JSONObject

class ShareReceiverActivity : AppCompatActivity() {

    private lateinit var textInfo: TextView
    private lateinit var btnSend: AppCompatButton
    private lateinit var btnCancel: AppCompatButton
    private lateinit var peerInput: AppCompatAutoCompleteTextView

    private var sharedUris: List<Uri> = emptyList()
    private var peerMap: Map<String, String> = emptyMap()
    private var selectedPeerDns: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share_receiver)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.statusBarColor = ContextCompat.getColor(this, R.color.status_bar_color)
        }

        textInfo = findViewById(R.id.text_shared_content)
        btnSend = findViewById(R.id.btn_send)
        btnCancel = findViewById(R.id.btn_cancel)
        peerInput = findViewById(R.id.spinner_peers)

        handleIntent(intent)
        loadPeers()

        peerInput.threshold = 0
        peerInput.setOnItemClickListener { _, _, position, _ ->
            val name = peerInput.adapter?.getItem(position) as? String ?: return@setOnItemClickListener
            selectedPeerDns = peerMap[name]
        }

        btnSend.setOnClickListener {
            val dns = selectedPeerDns
            if (sharedUris.isNotEmpty() && dns != null) {
                btnSend.isEnabled = false
                btnSend.text = getString(R.string.share_sending)
                Thread {
                    val success = TaildropManager.sendFilesToPeer(this, sharedUris, dns)
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            if (success) R.string.share_send_success else R.string.share_send_failed,
                            Toast.LENGTH_SHORT
                        ).show()
                        finish()
                    }
                }.start()
            } else {
                Toast.makeText(this, R.string.share_select_needed, Toast.LENGTH_SHORT).show()
            }
        }

        btnCancel.setOnClickListener {
            finish()
        }
    }

    @SuppressLint("SetTextI18n")
    private fun handleIntent(intent: Intent) {
        val action = intent.action
        val type = intent.type

        if (Intent.ACTION_SEND == action && type != null) {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let {
                sharedUris = listOf(it)
            }
            val fileNames = sharedUris.map { getFileNameFromUri(it) ?: it.toString() }
            textInfo.text = fileNames.joinToString("\n")

        } else if (Intent.ACTION_SEND_MULTIPLE == action && type != null) {
            sharedUris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
            val fileNames = sharedUris.map { getFileNameFromUri(it) ?: it.toString() }
            textInfo.text = fileNames.joinToString("\n")

        } else {
            textInfo.text = getString(R.string.share_unsupported)
            btnSend.isEnabled = false
        }
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        var name: String? = null
        val cursor = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index != -1) {
                    name = it.getString(index)
                }
            }
        }
        return name
    }

    private fun loadPeers() {
        Thread {
            val peers = collectPeers()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (peers.isNotEmpty()) {
                    peerMap = peers
                    val adapter = ArrayAdapter(
                        this,
                        android.R.layout.simple_list_item_1,
                        peers.keys.toList()
                    )
                    peerInput.setAdapter(adapter)
                } else {
                    Toast.makeText(this, R.string.share_no_peers, Toast.LENGTH_SHORT).show()
                    btnSend.isEnabled = false
                }
            }
        }.start()
    }

    private fun collectPeers(): Map<String, String> {
        val status = DaemonManager.getStatusJson()
        val peers = mutableMapOf<String, String>() // HostName -> DNSName

        try {
            val json = JSONObject(status.output)
            val peerObj = json.getJSONObject("Peer")
            val keys = peerObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val peer = peerObj.getJSONObject(key)
                val hostName = peer.optString("HostName")
                val dnsName = peer.optString("DNSName")
                val online = peer.optBoolean("Online", false)
                if (online && hostName.isNotBlank() && dnsName.isNotBlank()) {
                    peers[hostName] = dnsName
                }
            }
        } catch (e: Exception) {
            e.message?.let { LogCollector.log(it) }
        }
        return peers
    }
}
