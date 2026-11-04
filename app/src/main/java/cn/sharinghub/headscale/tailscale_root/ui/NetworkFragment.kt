package cn.sharinghub.headscale.tailscale_root.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.preference.PreferenceManager
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.core.BinaryInstaller
import cn.sharinghub.headscale.tailscale_root.core.DaemonManager
import cn.sharinghub.headscale.tailscale_root.core.RootShell
import cn.sharinghub.headscale.tailscale_root.core.UpdateManager
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

class NetworkFragment : Fragment(R.layout.fragment_network) {

    private lateinit var switchDaemon: SwitchCompat
    private lateinit var switchProxy: SwitchCompat
    private lateinit var textUseProxyDesc: TextView
    private lateinit var textVersion: TextView
    private lateinit var textResult: TextView

    private var updatingSwitches = false
    private var versionLoaded = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        switchDaemon = view.findViewById(R.id.switch_daemon)
        switchProxy = view.findViewById(R.id.switch_proxy)
        textUseProxyDesc = view.findViewById(R.id.text_use_proxy_desc)
        textVersion = view.findViewById(R.id.text_version)
        textResult = view.findViewById(R.id.text_result)

        view.findViewById<TextView>(R.id.text_cli_path).text = BinaryInstaller.getCliPath()

        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        switchProxy.isChecked = prefs.getBoolean("use_proxy", false)
        textVersion.text = getString(R.string.text_binary_version_unknown)

        setupListeners(view)
        updateProxyDesc()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
        updateProxyDesc()
    }

    /**
     * 动态更新"使用代理"行副标题：显示当前生效的代理 URL。
     */
    private fun updateProxyDesc() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        val useProxy = prefs.getBoolean("use_proxy", false)
        val useSocks = prefs.getBoolean("proxy_use_socks", true)

        if (!useProxy) {
            textUseProxyDesc.text = getString(R.string.use_proxy_desc)
            return
        }

        val url = if (useSocks) {
            prefs.getString("socks5_proxy_url", "socks5://127.0.0.1:10808").orEmpty()
        } else {
            prefs.getString("http_proxy_url", "").orEmpty()
        }

        val typeLabel = if (useSocks) "SOCKS5" else "HTTP"
        textUseProxyDesc.text = if (url.isBlank()) {
            "当前使用 $typeLabel（未配置地址）"
        } else {
            "当前使用 $typeLabel $url"
        }
    }

    private fun setupListeners(view: View) {
        switchDaemon.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            val useProxy = PreferenceManager.getDefaultSharedPreferences(requireContext())
                .getBoolean("use_proxy", false)
            runOp(
                getString(if (isChecked) R.string.text_start_daemon else R.string.text_stop_daemon),
                onFinish = { refreshState() }
            ) {
                val ok = if (isChecked) DaemonManager.startDaemon(requireContext(), useProxy) else DaemonManager.stopDaemon()
                ok to ""
            }
        }

        switchProxy.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .edit { putBoolean("use_proxy", isChecked) }
            LogCollector.log("使用代理 ${if (isChecked) "开启" else "关闭"}", "app")
            updateProxyDesc()
        }

        view.findViewById<View>(R.id.btn_install).setOnClickListener {
            val ctx = requireContext()
            runOp(getString(R.string.text_install), onFinish = {
                versionLoaded = false
                refreshState()
            }) {
                val ok = BinaryInstaller.installAllBinaries(ctx)
                ok to ""
            }
        }

        view.findViewById<View>(R.id.btn_binaryupdate).setOnClickListener {
            val ctx = requireContext()
            runOp(getString(R.string.text_binary_update), onFinish = {
                versionLoaded = false
                refreshState()
            }) {
                val result = UpdateManager.performUpdate(ctx)
                result.success to result.message
            }
        }

        view.findViewById<View>(R.id.btn_connect).setOnClickListener {
            val useProxy = PreferenceManager.getDefaultSharedPreferences(requireContext())
                .getBoolean("use_proxy", false)
            runOp(getString(R.string.text_connect), onFinish = { refreshState() }) {
                if (!DaemonManager.isRunning()) {
                    DaemonManager.startDaemon(requireContext(), useProxy)
                }
                val result = DaemonManager.tailscaleUp()
                LogCollector.log("tailscale up：${result.output.ifBlank { result.error }}", "app")
                result.success to result.output.ifBlank { result.error }
            }
        }

        view.findViewById<View>(R.id.btn_disconnect).setOnClickListener {
            runOp(getString(R.string.text_disconnect), onFinish = { refreshState() }) {
                val result = DaemonManager.tailscaleDown()
                LogCollector.log("tailscale down：${result.output.ifBlank { result.error }}", "app")
                result.success to result.output.ifBlank { result.error }
            }
        }

        view.findViewById<View>(R.id.btn_up_settings).setOnClickListener {
            findNavController().navigate(R.id.navigation_up_options)
        }

        view.findViewById<View>(R.id.btn_recv).setOnClickListener {
            runOp(getString(R.string.text_recv)) {
                val result = DaemonManager.recvFileFromTaildrop()
                result.success to result.output.ifBlank { result.error }
            }
        }

        view.findViewById<View>(R.id.btn_copy_cli).setOnClickListener {
            val clipboard = requireContext()
                .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("tailscale", BinaryInstaller.getCliPath()))
            Toast.makeText(requireContext(), R.string.cli_copied, Toast.LENGTH_SHORT).show()
        }
    }

    fun refreshState() {
        if (!isAdded) return
        val loadVersion = !versionLoaded

        Thread {
            val running = DaemonManager.isRunning()
            val version = if (loadVersion) UpdateManager.getLocalVersion() else null

            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                updatingSwitches = true
                switchDaemon.isChecked = running
                updatingSwitches = false

                if (version != null) {
                    versionLoaded = true
                    textVersion.text = if (version.isBlank()) {
                        getString(R.string.text_binary_version_unknown)
                    } else {
                        getString(R.string.text_binary_version, version)
                    }
                }
            }
        }.start()
    }

    private fun runOp(
        title: String,
        onFinish: (() -> Unit)? = null,
        action: () -> Pair<Boolean, String>,
    ) {
        if (!isAdded) return
        textResult.text = getString(R.string.op_running, title)
        val noOutput = getString(R.string.op_no_output)

        Thread {
            val (ok, message) = try {
                action()
            } catch (e: Exception) {
                false to (e.message ?: "")
            }
            val detail = message.ifBlank { noOutput }

            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                textResult.text = getString(
                    if (ok) R.string.op_success else R.string.op_failed,
                    title,
                    detail
                )
                onFinish?.invoke()
            }
        }.start()
    }
}
