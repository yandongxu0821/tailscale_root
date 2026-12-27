package cn.sharinghub.headscale.tailscale_root.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatSpinner
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.core.DaemonManager
import cn.sharinghub.headscale.tailscale_root.core.RootShell
import cn.sharinghub.headscale.tailscale_root.core.TailscaleStatus
import cn.sharinghub.headscale.tailscale_root.core.TailscaleUpCommand
import cn.sharinghub.headscale.tailscale_root.core.TailscaleUpOutput
import cn.sharinghub.headscale.tailscale_root.core.TailscaleUpRunner
import cn.sharinghub.headscale.tailscale_root.core.UpConfig
import cn.sharinghub.headscale.tailscale_root.core.UpConfigStore
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

class UpOptionsFragment : Fragment(R.layout.fragment_up_options) {

    private lateinit var scrollView: NestedScrollView
    private lateinit var btnExecute: AppCompatButton
    private lateinit var btnReset: AppCompatButton
    private lateinit var btnForceReauth: AppCompatButton
    private lateinit var btnCancel: AppCompatButton
    private lateinit var textResult: TextView
    private lateinit var textElapsed: TextView
    private lateinit var textLoginState: TextView
    private lateinit var spinnerExitNode: AppCompatSpinner
    private lateinit var authUrlPanel: View
    private lateinit var textAuthUrl: TextView
    private lateinit var imageAuthQr: ImageView

    private var currentConfig: UpConfig? = null
    private var viewActive = false
    private var activeAuthUrl = ""
    private var displayCommand = ""
    private var runStartedAt = 0L
    private var lastUpError = ""
    /** 下拉项与 exit-node 取值一一对应，索引 0 固定为“不使用”。 */
    private var exitNodeIps: List<String> = listOf("")

    @Volatile private var running = false
    @Volatile private var cancelRequested = false
    @Volatile private var runId = 0
    @Volatile private var lastBackendState = ""

    private val handler = Handler(Looper.getMainLooper())
    private val elapsedTask = object : Runnable {
        override fun run() {
            if (!running || !viewActive) return
            textElapsed.text = getString(
                R.string.login_elapsed,
                (System.currentTimeMillis() - runStartedAt) / 1_000L,
            )
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewActive = true
        scrollView = view.findViewById(R.id.scroll_up_options)
        btnExecute = view.findViewById(R.id.btn_execute_up)
        btnReset = view.findViewById(R.id.btn_reset_up)
        btnForceReauth = view.findViewById(R.id.btn_force_reauth)
        btnCancel = view.findViewById(R.id.btn_cancel_up)
        textResult = view.findViewById(R.id.text_up_result)
        textElapsed = view.findViewById(R.id.text_up_elapsed)
        textLoginState = view.findViewById(R.id.text_login_state)
        spinnerExitNode = view.findViewById(R.id.spinner_exit_node)
        authUrlPanel = view.findViewById(R.id.layout_auth_url)
        textAuthUrl = view.findViewById(R.id.text_auth_url)
        imageAuthQr = view.findViewById(R.id.image_auth_qr)

        btnExecute.setOnClickListener { submitFromForm(forceReauth = false) }
        btnForceReauth.setOnClickListener {
            confirm(R.string.force_reauth_confirm) { submitFromForm(forceReauth = true) }
        }
        btnReset.setOnClickListener {
            confirm(R.string.reset_config_confirm) {
                val config = currentConfig
                if (config == null) {
                    textResult.text = getString(R.string.config_not_ready)
                } else {
                    val timeout = readTimeout()
                    if (timeout != null) startRun(config, timeout, reset = true)
                }
            }
        }
        btnCancel.setOnClickListener {
            cancelRequested = true
            btnCancel.isEnabled = false
            textLoginState.text = getString(R.string.cancel_login)
        }
        view.findViewById<View>(R.id.btn_copy_auth_url).setOnClickListener { copyAuthUrl() }
        view.findViewById<View>(R.id.btn_open_auth_url).setOnClickListener { openAuthUrl() }

        setInputsEnabled(false)
        loadCurrentConfig()
    }

    override fun onResume() {
        super.onResume()
        if (!viewActive || running || currentConfig == null) return
        Thread {
            val status = runCatching { DaemonManager.getStatusSnapshot() }.getOrNull() ?: return@Thread
            activity?.runOnUiThread {
                if (!viewActive || !isAdded || running) return@runOnUiThread
                lastBackendState = status.backendState
                showStatus(status, showAuth = false)
                bindExitNodeOptions(
                    status,
                    exitNodeIps.getOrNull(spinnerExitNode.selectedItemPosition).orEmpty(),
                )
            }
        }.start()
    }

    private fun loadCurrentConfig() {
        if (running) return
        val appContext = requireContext().applicationContext
        currentConfig = null
        setInputsEnabled(false)
        textLoginState.text = getString(R.string.config_loading)

        Thread {
            val status = runCatching { DaemonManager.getStatusSnapshot() }.getOrNull()
            val configResult = runCatching { UpConfigStore.load(appContext) }
            activity?.runOnUiThread {
                if (!viewActive || !isAdded || running) return@runOnUiThread
                status?.let { showStatus(it, showAuth = false) }
                val config = configResult.getOrNull()
                if (config == null) {
                    currentConfig = null
                    textResult.text = getString(
                        R.string.config_load_failed,
                        configResult.exceptionOrNull()?.message ?: getString(R.string.op_no_output),
                    )
                    setInputsEnabled(false)
                } else {
                    currentConfig = config
                    applyConfig(config)
                    bindExitNodeOptions(status, config.exitNode)
                    setInputsEnabled(true)
                }
            }
        }.start()
    }

    private fun applyConfig(config: UpConfig) {
        val view = requireView()
        view.findViewById<AppCompatEditText>(R.id.edit_login_server).setText(config.controlUrl)
        view.findViewById<AppCompatEditText>(R.id.edit_hostname).setText(config.hostname)
        view.findViewById<AppCompatEditText>(R.id.edit_advertise_routes).setText(
            config.advertiseRoutes.joinToString(","),
        )
        view.findViewById<AppCompatEditText>(R.id.edit_advertise_tags).setText(
            config.advertiseTags.joinToString(","),
        )
        view.findViewById<CompoundButton>(R.id.check_accept_dns).isChecked = config.acceptDns
        view.findViewById<CompoundButton>(R.id.check_accept_routes).isChecked = config.acceptRoutes
        view.findViewById<CompoundButton>(R.id.check_advertise_connector).isChecked =
            config.advertiseConnector
        view.findViewById<CompoundButton>(R.id.check_advertise_exit_node).isChecked =
            config.advertiseExitNode
        view.findViewById<CompoundButton>(R.id.check_exit_node_lan).isChecked =
            config.exitNodeAllowLanAccess
        view.findViewById<CompoundButton>(R.id.check_shields_up).isChecked = config.shieldsUp
        view.findViewById<CompoundButton>(R.id.check_ssh).isChecked = config.runSsh
        view.findViewById<CompoundButton>(R.id.check_accept_risk).isChecked =
            config.acceptRisk.isNotBlank()
    }

    private fun submitFromForm(forceReauth: Boolean) {
        if (running) return
        val base = currentConfig
        if (base == null) {
            textResult.text = getString(R.string.config_not_ready)
            return
        }
        val timeout = readTimeout() ?: return
        val config = configFromForm(base) ?: return
        try {
            UpConfigStore.save(requireContext().applicationContext, config)
        } catch (e: Exception) {
            textResult.text = getString(R.string.up_failed) + "\n" + (e.message ?: "")
            return
        }
        startRun(config, timeout, forceReauth = forceReauth)
    }

    /** 出口节点下拉：只列已通告 ExitNodeOption 的节点，保留当前配置值以免丢失。 */
    private fun bindExitNodeOptions(status: TailscaleStatus?, selectedIp: String) {
        if (!viewActive) return
        val ips = mutableListOf("")
        val labels = mutableListOf(getString(R.string.exit_node_none))
        status?.exitNodes.orEmpty().forEach { peer ->
            if (peer.ip.isBlank() || ips.contains(peer.ip)) return@forEach
            ips += peer.ip
            labels += if (peer.hostname == peer.ip) peer.ip else "${peer.hostname} · ${peer.ip}"
        }
        if (selectedIp.isNotBlank() && !ips.contains(selectedIp)) {
            ips += selectedIp
            labels += getString(R.string.exit_node_unadvertised, selectedIp)
        }
        exitNodeIps = ips
        val adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_item,
            labels,
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerExitNode.adapter = adapter
        spinnerExitNode.setSelection(ips.indexOf(selectedIp).coerceAtLeast(0), false)
    }

    private fun configFromForm(base: UpConfig): UpConfig? {        val view = requireView()
        fun checked(id: Int) = view.findViewById<CompoundButton>(id).isChecked
        fun text(id: Int) = view.findViewById<AppCompatEditText>(id).text?.toString()?.trim().orEmpty()
        val exitNode = exitNodeIps.getOrNull(spinnerExitNode.selectedItemPosition).orEmpty()
        val allowLan = checked(R.id.check_exit_node_lan)
        if (allowLan && exitNode.isBlank()) {
            textResult.text = getString(R.string.exit_lan_requires_exit_node)
            return null
        }
        return base.copy(
            controlUrl = text(R.id.edit_login_server),
            hostname = text(R.id.edit_hostname),
            acceptDns = checked(R.id.check_accept_dns),
            acceptRoutes = checked(R.id.check_accept_routes),
            advertiseConnector = checked(R.id.check_advertise_connector),
            advertiseExitNode = checked(R.id.check_advertise_exit_node),
            advertiseRoutes = csv(text(R.id.edit_advertise_routes)),
            advertiseTags = csv(text(R.id.edit_advertise_tags)),
            exitNode = exitNode,
            exitNodeAllowLanAccess = allowLan,
            shieldsUp = checked(R.id.check_shields_up),
            runSsh = checked(R.id.check_ssh),
            acceptRisk = if (checked(R.id.check_accept_risk)) "all" else "",
        )
    }

    private fun startRun(
        config: UpConfig,
        timeoutSeconds: Int,
        forceReauth: Boolean = false,
        reset: Boolean = false,
    ) {
        if (running) return
        val authKey = text(R.id.edit_auth_key)
        val interactive = authKey.isBlank()
        val command = try {
            TailscaleUpCommand.build(config, timeoutSeconds, authKey, forceReauth, reset)
        } catch (e: Exception) {
            textResult.text = e.message ?: return
            return
        }
        displayCommand = TailscaleUpCommand.redactAuthKey(command, authKey)
        LogCollector.log("执行：$displayCommand", "app")

        running = true
        cancelRequested = false
        lastBackendState = ""
        lastUpError = ""
        runStartedAt = System.currentTimeMillis()
        val id = ++runId
        clearAuthUrl()
        setInputsEnabled(false)
        btnCancel.visibility = View.VISIBLE
        btnCancel.isEnabled = true
        textLoginState.text = getString(R.string.up_running)
        textResult.text = getString(R.string.up_running) +
            getString(R.string.up_result_command, displayCommand)
        handler.post(elapsedTask)

        Thread {
            val result = TailscaleUpRunner.run(
                config = config,
                timeoutSeconds = timeoutSeconds,
                authKey = authKey,
                forceReauth = forceReauth,
                reset = reset,
                onOutput = { output -> handleUpOutput(id, output, interactive) },
                shouldCancel = { cancelRequested },
            )
            finishRun(id, result, authKey.isNotBlank())
        }.start()
        startStatusPolling(id, timeoutSeconds, interactive)
    }

    private fun handleUpOutput(id: Int, output: TailscaleUpOutput, interactive: Boolean) {
        if (id != runId) return
        if (output.backendState.isNotBlank()) lastBackendState = output.backendState
        if (output.error.isNotBlank()) lastUpError = output.error
        activity?.runOnUiThread {
            if (!viewActive || id != runId) return@runOnUiThread
            if (output.backendState.isNotBlank()) {
                textLoginState.text = getString(R.string.login_state_format, output.backendState)
            }
            if (interactive && output.authUrl.isNotBlank()) showAuthUrl(output.authUrl)
        }
    }

    private fun startStatusPolling(id: Int, timeoutSeconds: Int, interactive: Boolean) {
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1_000L + 5_000L
        Thread {
            var emptyAuthSince = 0L
            while (running && id == runId && System.currentTimeMillis() < deadline) {
                val status = runCatching { DaemonManager.getStatusSnapshot() }.getOrNull()
                if (status != null) {
                    if (status.backendState.isNotBlank()) lastBackendState = status.backendState
                    activity?.runOnUiThread {
                        if (!viewActive || id != runId || !running) return@runOnUiThread
                        showStatus(status, interactive)
                        if (status.backendState == "NeedsLogin" && status.authUrl.isBlank()) {
                            if (emptyAuthSince == 0L) emptyAuthSince = System.currentTimeMillis()
                            if (System.currentTimeMillis() - emptyAuthSince >= 10_000L) {
                                textLoginState.text = getString(R.string.auth_url_unavailable)
                            }
                        } else {
                            emptyAuthSince = 0L
                        }
                    }
                }
                if (status?.backendState == "Running" || status?.backendState == "NeedsMachineAuth") {
                    break
                }
                try {
                    Thread.sleep(1_500L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }.start()
    }

    private fun showStatus(status: TailscaleStatus, showAuth: Boolean) {
        if (!viewActive) return
        textLoginState.text = when (status.backendState) {
            "Running" -> getString(R.string.login_running)
            "NeedsMachineAuth" -> getString(R.string.login_waiting_machine_auth)
            else -> getString(R.string.login_state_format, status.backendState)
        }
        if (showAuth && status.authUrl.isNotBlank()) showAuthUrl(status.authUrl)
        if (status.backendState == "NeedsLogin" && status.authUrl.isNotBlank()) {
            textLoginState.text = getString(R.string.login_waiting_auth)
        }
    }

    private fun finishRun(id: Int, result: RootShell.CommandResult, usedAuthKey: Boolean) {
        if (id != runId) return
        if (!cancelRequested) {
            val status = runCatching { DaemonManager.getStatusSnapshot() }.getOrNull()
            if (status != null) lastBackendState = status.backendState
        }
        running = false
        LogCollector.log(
            "tailscale up 结束：exitCode=${result.exitCode ?: "未知"}，${result.error}",
            "app",
        )
        activity?.runOnUiThread {
            if (!viewActive || id != runId) return@runOnUiThread
            handler.removeCallbacks(elapsedTask)
            btnCancel.visibility = View.GONE
            setInputsEnabled(true)
            clearAuthUrl()

            val waitingMachineAuth = lastBackendState == "NeedsMachineAuth"
            val succeeded = result.success || lastBackendState == "Running"
            val title = when {
                cancelRequested -> getString(R.string.login_cancelled)
                waitingMachineAuth -> getString(R.string.login_waiting_machine_auth)
                succeeded -> getString(R.string.up_success)
                else -> getString(R.string.up_failed)
            }
            val error = result.error.ifBlank { lastUpError }
            textResult.text = buildString {
                append(title)
                append(getString(
                    R.string.up_result_state,
                    lastBackendState.ifBlank { getString(R.string.value_placeholder) },
                ))
                append(getString(
                    R.string.up_result_exit_code,
                    result.exitCode?.toString() ?: getString(R.string.value_placeholder),
                ))
                if (error.isNotBlank()) {
                    append(getString(R.string.up_result_error, error))
                }
                if (usedAuthKey && !succeeded && !waitingMachineAuth && !cancelRequested) {
                    append('\n')
                    append(getString(R.string.auth_key_failed))
                }
                append(getString(R.string.up_result_command, displayCommand))
            }
            textLoginState.text = title
            if (succeeded) loadCurrentConfig()
            scrollView.post { scrollView.smoothScrollTo(0, textResult.top) }
        }
    }

    private fun showAuthUrl(url: String) {
        if (!viewActive || activeAuthUrl == url) return
        activeAuthUrl = url
        textAuthUrl.text = url
        runCatching { imageAuthQr.setImageBitmap(createQrCode(url)) }
        authUrlPanel.visibility = View.VISIBLE
        textLoginState.text = getString(R.string.login_waiting_auth)
        authUrlPanel.post { scrollView.smoothScrollTo(0, authUrlPanel.top) }
    }

    private fun clearAuthUrl() {
        if (!viewActive) return
        activeAuthUrl = ""
        textAuthUrl.text = ""
        imageAuthQr.setImageDrawable(null)
        authUrlPanel.visibility = View.GONE
    }

    /**
     * 用 AuthURL 原文生成图形二维码：ZXing 编码成模块矩阵后逐像素绘成 Bitmap。
     * 位图尺寸与 ImageView 内容区一致，ImageView 不做缩放，保证模块边界清晰。
     */
    private fun createQrCode(content: String): Bitmap {
        val side = qrTargetSize()
        val matrix = QRCodeWriter().encode(
            content,
            BarcodeFormat.QR_CODE,
            side,
            side,
            mapOf(
                EncodeHintType.MARGIN to QR_QUIET_ZONE_MODULES,
                EncodeHintType.CHARACTER_SET to "UTF-8",
            ),
        )
        val pixels = IntArray(side * side)
        for (y in 0 until side) {
            for (x in 0 until side) {
                pixels[y * side + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.RGB_565)
    }

    private fun qrTargetSize(): Int {
        val content = imageAuthQr.layoutParams.width -
            imageAuthQr.paddingLeft - imageAuthQr.paddingRight
        return if (content > 0) content else FALLBACK_QR_SIZE
    }

    private fun copyAuthUrl() {
        val url = activeAuthUrl
        if (url.isBlank()) return
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Tailscale AuthURL", url))
        Toast.makeText(requireContext(), R.string.login_url_copied, Toast.LENGTH_SHORT).show()
    }

    private fun openAuthUrl() {
        val url = activeAuthUrl
        if (url.isBlank()) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(requireContext(), R.string.browser_not_found, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setInputsEnabled(enabled: Boolean) {
        if (!viewActive) return
        val ids = intArrayOf(
            R.id.edit_login_server, R.id.edit_auth_key, R.id.edit_hostname,
            R.id.spinner_exit_node, R.id.edit_advertise_routes, R.id.edit_advertise_tags,
            R.id.edit_timeout, R.id.check_accept_dns, R.id.check_accept_routes,
            R.id.check_accept_risk, R.id.check_advertise_connector,
            R.id.check_advertise_exit_node, R.id.check_exit_node_lan,
            R.id.check_shields_up, R.id.check_ssh,
        )
        ids.forEach { requireView().findViewById<View>(it).isEnabled = enabled }
        val canSubmit = enabled && currentConfig != null && !running
        btnExecute.isEnabled = canSubmit
        btnReset.isEnabled = canSubmit
        btnForceReauth.isEnabled = canSubmit
    }

    private fun readTimeout(): Int? {
        val value = text(R.id.edit_timeout).toIntOrNull()
        if (value == null || value <= 0) {
            textResult.text = getString(R.string.invalid_timeout)
            return null
        }
        return value
    }

    private fun text(id: Int): String =
        requireView().findViewById<AppCompatEditText>(id).text?.toString()?.trim().orEmpty()

    private fun csv(value: String): List<String> =
        value.split(',').map { it.trim() }.filter { it.isNotBlank() }.distinct()

    private fun confirm(message: Int, action: () -> Unit) {
        AlertDialog.Builder(requireContext())
            .setMessage(message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ -> action() }
            .show()
    }

    override fun onDestroyView() {
        viewActive = false
        runId++
        cancelRequested = true
        running = false
        activeAuthUrl = ""
        handler.removeCallbacks(elapsedTask)
        super.onDestroyView()
    }

    private companion object {
        /** QR 标准静区为 4 个模块。 */
        const val QR_QUIET_ZONE_MODULES = 4
        const val FALLBACK_QR_SIZE = 512
    }
}
