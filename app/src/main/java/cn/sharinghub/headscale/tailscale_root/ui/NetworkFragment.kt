package cn.sharinghub.headscale.tailscale_root.ui

import android.os.Bundle
import android.preference.PreferenceManager
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.core.DaemonManager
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
    private var btnBinaryUpdate: TextView? = null
    private var btnDeployCleanup: View? = null

    private val installProgressListener: (UpdateManager.InstallProgress) -> Unit = { progress ->
        activity?.runOnUiThread { renderInstallProgress(progress) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        switchDaemon = view.findViewById(R.id.switch_daemon)
        switchProxy = view.findViewById(R.id.switch_proxy)
        textUseProxyDesc = view.findViewById(R.id.text_use_proxy_desc)
        textVersion = view.findViewById(R.id.text_version)
        textResult = view.findViewById(R.id.text_result)
        btnBinaryUpdate = view.findViewById(R.id.btn_binaryupdate)
        btnDeployCleanup = view.findViewById(R.id.btn_deploy_cleanup)

        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        switchProxy.isChecked = prefs.getBoolean("use_proxy", false)
        textVersion.text = getString(R.string.text_binary_version_unknown)

        setupListeners(view)
        updateProxyDesc()
    }

    override fun onResume() {
        super.onResume()
        UpdateManager.addProgressListener(installProgressListener)
        refreshState()
        updateProxyDesc()
    }

    override fun onPause() {
        UpdateManager.removeProgressListener(installProgressListener)
        super.onPause()
    }

    /** 前台展示安装/更新进度：结果区显示阶段与百分比，按钮文案随进度变化。 */
    private fun renderInstallProgress(progress: UpdateManager.InstallProgress) {
        if (!isAdded) return
        val running = UpdateManager.installRunning
        btnBinaryUpdate?.isEnabled = !running
        btnDeployCleanup?.isEnabled = !running
        btnBinaryUpdate?.text = when {
            !running -> getString(R.string.text_binary_update)
            progress.stage == UpdateManager.InstallStage.DOWNLOADING && progress.totalBytes > 0 ->
                getString(R.string.install_btn_progress, progress.percent)
            else -> getString(R.string.install_btn_busy)
        }
        if (!running) return

        textResult.text = when (progress.stage) {
            UpdateManager.InstallStage.CHECKING -> getString(R.string.install_stage_checking)
            UpdateManager.InstallStage.DOWNLOADING ->
                if (progress.totalBytes > 0) {
                    getString(
                        R.string.install_stage_downloading,
                        progress.percent,
                        mb(progress.downloadedBytes),
                        mb(progress.totalBytes)
                    )
                } else {
                    getString(R.string.install_stage_downloading_unknown, mb(progress.downloadedBytes))
                }
            UpdateManager.InstallStage.EXTRACTING -> getString(R.string.install_stage_extracting)
            UpdateManager.InstallStage.REPLACING -> getString(R.string.install_stage_replacing)
            UpdateManager.InstallStage.VERIFYING -> getString(R.string.install_stage_verifying)
            UpdateManager.InstallStage.RESTARTING -> getString(R.string.install_stage_restarting)
            UpdateManager.InstallStage.IDLE -> textResult.text
        }
    }

    private fun mb(bytes: Long): Float = bytes / 1024f / 1024f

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
            getString(R.string.proxy_active_unconfigured, typeLabel)
        } else {
            getString(R.string.proxy_active, typeLabel, url)
        }
    }

    private fun setupListeners(view: View) {
        val btnBinaryUpdate = view.findViewById<View>(R.id.btn_binaryupdate)
        val btnDeployCleanup = view.findViewById<View>(R.id.btn_deploy_cleanup)
        // 两个部署按钮都会改动本地二进制，执行期间一起禁用，避免并发安装/清除。
        val deployControls = listOf(btnBinaryUpdate, btnDeployCleanup)

        switchDaemon.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitches) return@setOnCheckedChangeListener
            val useProxy = PreferenceManager.getDefaultSharedPreferences(requireContext())
                .getBoolean("use_proxy", false)
            runOp(
                getString(if (isChecked) R.string.text_start_daemon else R.string.text_stop_daemon),
                busyControls = listOf(switchDaemon),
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

        btnBinaryUpdate.setOnClickListener {
            val ctx = requireContext()
            runOp(
                getString(R.string.text_binary_update),
                busyControls = deployControls,
                onFinish = {
                    versionLoaded = false
                    refreshState()
                }
            ) {
                val result = UpdateManager.installOrUpdate(ctx)
                result.success to result.message
            }
        }

        btnDeployCleanup.setOnClickListener {
            confirm(R.string.deploy_cleanup_confirm) {
                val ctx = requireContext()
                runOp(
                    getString(R.string.text_deploy_cleanup),
                    busyControls = deployControls,
                    onFinish = {
                        versionLoaded = false
                        refreshState()
                    }
                ) {
                    val result = UpdateManager.uninstallLocal(ctx)
                    result.success to result.message
                }
            }
        }

        view.findViewById<View>(R.id.btn_connect).setOnClickListener {
            val appContext = requireContext().applicationContext
            val useProxy = PreferenceManager.getDefaultSharedPreferences(appContext)
                .getBoolean("use_proxy", false)
            var openLoginOptions = false
            runOp(getString(R.string.text_connect), onFinish = {
                refreshState()
                if (openLoginOptions && isAdded) {
                    findNavController().navigate(R.id.navigation_up_options)
                }
            }) {
                if (!DaemonManager.isRunning()) {
                    DaemonManager.startDaemon(appContext, useProxy)
                }
                val status = runCatching { DaemonManager.getStatusSnapshot() }.getOrNull()
                when {
                    status?.needsLogin == true -> {
                        openLoginOptions = true
                        true to getString(R.string.open_login_options)
                    }
                    status == null -> false to getString(R.string.config_not_ready)
                    else -> {
                        val result = DaemonManager.tailscaleUp(appContext)
                        LogCollector.log("tailscale up：${result.error}", "app")
                        result.success to result.error.ifBlank { status.backendState }
                    }
                }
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
    }

    fun refreshState() {
        if (!isAdded) return
        val loadVersion = !versionLoaded

        Thread {
            val running = DaemonManager.isRunning()
            val versions = if (loadVersion) UpdateManager.getLocalVersions() else null

            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                updatingSwitches = true
                switchDaemon.isChecked = running
                updatingSwitches = false

                if (versions != null) {
                    versionLoaded = true
                    textVersion.text = if (versions.tailscale == null && versions.tailscaled == null) {
                        getString(R.string.text_binary_not_installed)
                    } else {
                        getString(
                            R.string.text_binary_version,
                            versions.tailscale ?: getString(R.string.value_placeholder),
                            versions.tailscaled ?: getString(R.string.value_placeholder)
                        )
                    }
                }
            }
        }.start()
    }

    private fun confirm(message: Int, action: () -> Unit) {
        AlertDialog.Builder(requireContext())
            .setMessage(message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ -> action() }
            .show()
    }

    private fun runOp(
        title: String,
        busyControls: List<View> = emptyList(),
        onFinish: (() -> Unit)? = null,
        action: () -> Pair<Boolean, String>,
    ) {
        if (!isAdded) return
        busyControls.forEach { it.isEnabled = false }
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
                busyControls.forEach { it.isEnabled = true }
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
