package cn.sharinghub.headscale.tailscale_root.ui

import android.os.Bundle
import android.preference.PreferenceManager
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.edit
import androidx.core.os.LocaleListCompat
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.NightModePrefs
import cn.sharinghub.headscale.tailscale_root.core.GatewayManager
import cn.sharinghub.headscale.tailscale_root.core.RootShell
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

class SettingsFragment : Fragment(R.layout.fragment_settings) {

    // 代理
    private lateinit var switchCheckUpdateProxy: SwitchCompat
    private lateinit var switchUseSocks5: SwitchCompat
    private lateinit var editSocks5Proxy: AppCompatEditText
    private lateinit var editHttpProxy: AppCompatEditText
    private lateinit var groupSocks5Proxy: View
    private lateinit var groupHttpProxy: View

    // 高级网络
    private lateinit var editGateway: AppCompatEditText
    private lateinit var switchIpv4: SwitchCompat
    private lateinit var switchIpv6: SwitchCompat

    // 开机自启
    private lateinit var switchAutoStartDaemon: SwitchCompat
    private lateinit var switchAutoConfigGateway: SwitchCompat
    private lateinit var switchLogAutoClean: SwitchCompat

    // 应用
    private lateinit var textAppVersion: TextView
    private lateinit var textLanguageValue: TextView
    private lateinit var switchDarkMode: SwitchCompat
    private lateinit var switchAutoDarkMode: SwitchCompat
    private var syncingDarkSwitch = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        switchCheckUpdateProxy = view.findViewById(R.id.switch_check_update_proxy)
        switchUseSocks5 = view.findViewById(R.id.switch_use_socks5)
        editSocks5Proxy = view.findViewById(R.id.edit_socks5_proxy)
        editHttpProxy = view.findViewById(R.id.edit_http_proxy)
        groupSocks5Proxy = view.findViewById(R.id.group_socks5_proxy)
        groupHttpProxy = view.findViewById(R.id.group_http_proxy)
        editGateway = view.findViewById(R.id.edit_gateway)
        switchIpv4 = view.findViewById(R.id.switch_ipv4)
        switchIpv6 = view.findViewById(R.id.switch_ipv6)
        switchAutoStartDaemon = view.findViewById(R.id.switch_auto_start_daemon)
        switchAutoConfigGateway = view.findViewById(R.id.switch_auto_config_gateway)
        switchLogAutoClean = view.findViewById(R.id.switch_log_auto_clean)
        textAppVersion = view.findViewById(R.id.text_app_version)
        textLanguageValue = view.findViewById(R.id.text_language_value)
        switchDarkMode = view.findViewById(R.id.switch_dark_mode)
        switchAutoDarkMode = view.findViewById(R.id.switch_auto_dark_mode)

        loadPrefs()

        // 检查更新使用代理
        switchCheckUpdateProxy.setOnCheckedChangeListener { _, isChecked ->
            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .edit { putBoolean("check_update_proxy", isChecked) }
            LogCollector.log("检查更新使用代理 ${if (isChecked) "开启" else "关闭"}", "app")
        }

        // 使用 SOCKS5 / HTTP 互斥开关
        switchUseSocks5.setOnCheckedChangeListener { _, isChecked ->
            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .edit { putBoolean("proxy_use_socks", isChecked) }
            updateProxyFieldVisibility()
            LogCollector.log("代理类型切为: ${if (isChecked) "SOCKS5" else "HTTP"}", "app")
        }

        // SOCKS5 proxy URL
        editSocks5Proxy.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val url = editSocks5Proxy.text?.toString()?.trim().orEmpty()
                PreferenceManager.getDefaultSharedPreferences(requireContext())
                    .edit { putString("socks5_proxy_url", url) }
                LogCollector.log("SOCKS5 代理地址已保存: ${if (url.isBlank()) "(空)" else url}", "app")
            }
        }

        // HTTP proxy URL
        editHttpProxy.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val url = editHttpProxy.text?.toString()?.trim().orEmpty()
                PreferenceManager.getDefaultSharedPreferences(requireContext())
                    .edit { putString("http_proxy_url", url) }
                LogCollector.log("HTTP 代理地址已保存: ${if (url.isBlank()) "(空)" else url}", "app")
            }
        }

        // 应用语言
        view.findViewById<View>(R.id.row_language).setOnClickListener {
            showLanguageDialog()
        }

        // 优先 WiFi 网络
        view.findViewById<View>(R.id.row_wifi_priority).setOnClickListener {
            findNavController().navigate(R.id.navigation_wifi_priority)
        }

        // 默认网关 — 刷新按钮
        view.findViewById<View>(R.id.btn_refresh_gateway).setOnClickListener {
            Thread {
                val ctx = requireContext().applicationContext
                val res = GatewayManager.reconfigure(ctx, force = true)
                if (res.gatewayIpv4.isNotEmpty()) {
                    activity?.runOnUiThread {
                        if (isAdded) editGateway.setText(res.gatewayIpv4)
                    }
                }
            }.start()
        }

        // 默认网关 — 应用按钮
        view.findViewById<View>(R.id.btn_apply_gateway).setOnClickListener {
            val ip = editGateway.text?.toString()?.trim().orEmpty()
            val ipv4Regex = Regex("^((25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)$")
            if (ip.isEmpty() || !ipv4Regex.matches(ip)) {
                LogCollector.log("输入的网关地址无效", "app")
                return@setOnClickListener
            }
            Thread {
                val result = RootShell.exec("ip route add default via $ip dev wlan0")
                LogCollector.log("默认网关设置成 $ip，success=${result.success}", "app")
            }.start()
        }

        // IPv4 转发
        switchIpv4.setOnCheckedChangeListener { _, isChecked ->
            val value = if (isChecked) "1" else "0"
            Thread {
                val res = RootShell.exec("sysctl -w net.ipv4.ip_forward=$value")
                LogCollector.log("IPv4 转发 ${if (isChecked) "开启" else "关闭"}", "app")
            }.start()
        }

        // IPv6 转发
        switchIpv6.setOnCheckedChangeListener { _, isChecked ->
            val value = if (isChecked) "1" else "0"
            Thread {
                val res = RootShell.exec("sysctl -w net.ipv6.conf.all.forwarding=$value")
                LogCollector.log("IPv6 转发 ${if (isChecked) "开启" else "关闭"}", "app")
            }.start()
        }

        // DNS 追加
        view.findViewById<View>(R.id.btn_add_dns).setOnClickListener {
            Thread {
                val result = RootShell.exec("echo 'nameserver 223.5.5.5' >> /etc/resolv.conf")
                LogCollector.log("DNS 名称服务器 223.5.5.5 已添加，success=${result.success}", "app")
            }.start()
        }

        // 开机自启守护进程
        switchAutoStartDaemon.setOnCheckedChangeListener { _, isChecked ->
            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .edit { putBoolean("auto_start_daemon", isChecked) }
            LogCollector.log("开机自启守护进程 ${if (isChecked) "开启" else "关闭"}", "app")
        }

        // 开机自启网关
        switchAutoConfigGateway.setOnCheckedChangeListener { _, isChecked ->
            PreferenceManager.getDefaultSharedPreferences(requireContext()).edit {
                putBoolean("auto_config_gateway", isChecked)
                putBoolean("auto_enable_wifi", isChecked)
            }
            LogCollector.log("开机自启网关 ${if (isChecked) "开启" else "关闭"}", "app")
        }

        // 日志自动清理
        switchLogAutoClean.setOnCheckedChangeListener { _, isChecked ->
            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .edit { putBoolean(LogCollector.PREF_AUTO_CLEAN, isChecked) }
            LogCollector.log("日志自动清理 ${if (isChecked) "开启" else "关闭"}", "app")
            if (isChecked) {
                // 立即执行一次，把已超限的文件收回来
                Thread { runCatching { LogCollector.autoCleanIfNeeded() } }.start()
            }
        }

        // 手动深色模式（自动模式关闭时生效）
        switchDarkMode.setOnCheckedChangeListener { _, isChecked ->
            if (syncingDarkSwitch) return@setOnCheckedChangeListener
            NightModePrefs.saveDark(requireContext(), isChecked)
            LogCollector.log("深色模式 ${if (isChecked) "开启" else "关闭"}", "app")
            NightModePrefs.applyNightMode(requireContext())
        }

        // 自动深色模式（跟随系统）
        switchAutoDarkMode.setOnCheckedChangeListener { _, isChecked ->
            NightModePrefs.saveAutoDark(requireContext(), isChecked)
            syncingDarkSwitch = true
            switchDarkMode.isChecked =
                if (isChecked) NightModePrefs.isSystemDark(requireContext())
                else NightModePrefs.isDark(requireContext())
            syncingDarkSwitch = false
            updateDarkModeSwitchState(isChecked)
            LogCollector.log("自动深色模式 ${if (isChecked) "开启" else "关闭"}", "app")
            NightModePrefs.applyNightMode(requireContext())
        }
    }

    override fun onResume() {
        super.onResume()
        loadRuntimeState()
    }

    private fun loadPrefs() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        switchCheckUpdateProxy.isChecked = prefs.getBoolean("check_update_proxy", false)
        switchUseSocks5.isChecked = prefs.getBoolean("proxy_use_socks", true)

        // 读取 URL：如果 prefs 里是空字符串，给个默认值并写回文件，确保 DaemonManager 能读到
        val socksDefault = "socks5://127.0.0.1:10808"
        val httpDefault = ""
        val socks5Saved = prefs.getString("socks5_proxy_url", null).orEmpty()
        val httpSaved = prefs.getString("http_proxy_url", null).orEmpty()
        val socks5Display = socks5Saved.ifBlank { socksDefault }
        val httpDisplay = httpSaved.ifBlank { httpDefault }
        editSocks5Proxy.setText(socks5Display)
        editHttpProxy.setText(httpDisplay)

        // 如果 prefs 里 URL 还是空，立即把默认值写回去
        val needPersist = socks5Saved.isBlank() || (httpSaved.isBlank() && httpDefault.isNotBlank())
        if (needPersist) {
            prefs.edit {
                if (socks5Saved.isBlank()) putString("socks5_proxy_url", socksDefault)
                if (httpSaved.isBlank() && httpDefault.isNotBlank()) putString("http_proxy_url", httpDefault)
            }
        }

        switchAutoStartDaemon.isChecked = prefs.getBoolean("auto_start_daemon", false)
        switchAutoConfigGateway.isChecked = prefs.getBoolean("auto_config_gateway", false)
        switchLogAutoClean.isChecked = prefs.getBoolean(LogCollector.PREF_AUTO_CLEAN, true)
        updateProxyFieldVisibility()

        // 深色模式
        val autoDark = NightModePrefs.isAutoDark(requireContext())
        switchAutoDarkMode.isChecked = autoDark
        syncingDarkSwitch = true
        switchDarkMode.isChecked =
            if (autoDark) NightModePrefs.isSystemDark(requireContext())
            else NightModePrefs.isDark(requireContext())
        syncingDarkSwitch = false
        updateDarkModeSwitchState(autoDark)

        val pkgInfo = requireContext().packageManager.getPackageInfo(requireContext().packageName, 0)
        val version = pkgInfo.versionName ?: "?"
        val code = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P)
            pkgInfo.longVersionCode.toInt() else pkgInfo.versionCode
        textAppVersion.text = getString(R.string.app_version_format, version, code)
        updateLanguageSummary()
    }

    private fun showLanguageDialog() {
        val selected = selectedLanguageIndex()
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.language)
            .setSingleChoiceItems(R.array.language_options, selected) { dialog, which ->
                dialog.dismiss()
                if (which == selected) return@setSingleChoiceItems
                val locales = when (which) {
                    1 -> LocaleListCompat.forLanguageTags("zh-CN")
                    2 -> LocaleListCompat.forLanguageTags("en")
                    else -> LocaleListCompat.getEmptyLocaleList()
                }
                AppCompatDelegate.setApplicationLocales(locales)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun updateLanguageSummary() {
        textLanguageValue.text = resources.getStringArray(R.array.language_options)[selectedLanguageIndex()]
    }

    private fun selectedLanguageIndex(): Int {
        val tags = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        return when {
            tags.startsWith("zh") -> 1
            tags.startsWith("en") -> 2
            else -> 0
        }
    }

    /**
     * 根据"使用 SOCKS5"开关，仅显示对应的代理输入框，另一侧隐藏。
     * 两边 URL 都保留原值，只是同一时刻只展示一个。
     */
    private fun updateProxyFieldVisibility() {
        val useSocks = switchUseSocks5.isChecked
        groupSocks5Proxy.visibility = if (useSocks) View.VISIBLE else View.GONE
        groupHttpProxy.visibility = if (useSocks) View.GONE else View.VISIBLE
    }

    /**
     * 自动深色模式开启时，手动深色模式开关置灰不可用。
     */
    private fun updateDarkModeSwitchState(autoDark: Boolean) {
        switchDarkMode.isEnabled = !autoDark
        switchDarkMode.alpha = if (autoDark) 0.4f else 1.0f
    }

    /**
     * 从系统实时读取：当前默认网关、IPv4/IPv6 转发状态。
     */
    private fun loadRuntimeState() {
        Thread {
            val gateway = RootShell.exec("ip route show default | awk '/default/ {print \$3}'")
            val ipv4 = RootShell.exec("sysctl -n net.ipv4.ip_forward")
            val ipv6 = RootShell.exec("sysctl -n net.ipv6.conf.all.forwarding")

            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                switchIpv4.setOnCheckedChangeListener(null)
                switchIpv6.setOnCheckedChangeListener(null)
                if (gateway.success && gateway.output.trim().isNotEmpty()) {
                    editGateway.setText(gateway.output.trim())
                }
                switchIpv4.isChecked = ipv4.success && ipv4.output.trim() == "1"
                switchIpv6.isChecked = ipv6.success && ipv6.output.trim() == "1"
                switchIpv4.setOnCheckedChangeListener { _, isChecked ->
                    val v = if (isChecked) "1" else "0"
                    Thread {
                        RootShell.exec("sysctl -w net.ipv4.ip_forward=$v")
                        LogCollector.log("IPv4 转发 ${if (isChecked) "开启" else "关闭"}", "app")
                    }.start()
                }
                switchIpv6.setOnCheckedChangeListener { _, isChecked ->
                    val v = if (isChecked) "1" else "0"
                    Thread {
                        RootShell.exec("sysctl -w net.ipv6.conf.all.forwarding=$v")
                        LogCollector.log("IPv6 转发 ${if (isChecked) "开启" else "关闭"}", "app")
                    }.start()
                }
            }
        }.start()
    }
}
