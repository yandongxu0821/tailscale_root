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
import cn.sharinghub.headscale.tailscale_root.core.BootService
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
    private lateinit var btnApplyGateway: View
    private lateinit var textGatewayState: TextView
    private lateinit var textGatewayInterface: TextView
    private lateinit var switchIpv4: SwitchCompat
    private lateinit var switchIpv6: SwitchCompat

    // 开机自启
    private lateinit var switchAutoStartDaemon: SwitchCompat
    private lateinit var switchAutoEnableWifi: SwitchCompat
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
        btnApplyGateway = view.findViewById(R.id.btn_apply_gateway)
        textGatewayState = view.findViewById(R.id.text_gateway_state)
        textGatewayInterface = view.findViewById(R.id.text_gateway_interface)
        switchIpv4 = view.findViewById(R.id.switch_ipv4)
        switchIpv6 = view.findViewById(R.id.switch_ipv6)
        switchAutoStartDaemon = view.findViewById(R.id.switch_auto_start_daemon)
        switchAutoEnableWifi = view.findViewById(R.id.switch_auto_enable_wifi)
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

        // 上网网卡选择（多网卡并存时手动指定）
        view.findViewById<View>(R.id.row_gateway_interface).setOnClickListener {
            showGatewayInterfaceDialog()
        }

        // 默认网关 — 刷新按钮（解除锁定，重新以 DHCP/现有路由的网关为准）
        view.findViewById<View>(R.id.btn_refresh_gateway).setOnClickListener {
            val ctx = requireContext().applicationContext
            Thread {
                GatewayManager.releaseManualGateway(ctx)
                val res = GatewayManager.reconfigure(ctx, force = true)
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    updateGatewayLockState(locked = false)
                    if (res.gatewayIpv4.isNotEmpty()) editGateway.setText(res.gatewayIpv4)
                }
            }.start()
        }

        // 默认网关 — 应用按钮（校验通过后锁定，刷新前自动逻辑不再覆盖）
        view.findViewById<View>(R.id.btn_apply_gateway).setOnClickListener {
            val ip = editGateway.text?.toString()?.trim().orEmpty()
            val ctx = requireContext().applicationContext
            Thread {
                val check = GatewayManager.applyManualGateway(ctx, ip)
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    updateGatewayLockState(locked = check.ok, invalidInput = !check.ok)
                }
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

        // 开机自动连接 WiFi
        switchAutoEnableWifi.setOnCheckedChangeListener { _, isChecked ->
            val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
            // 回显赋值也会触发监听，值没变就不写、不记日志
            if (prefs.getBoolean("auto_enable_wifi", false) == isChecked) {
                return@setOnCheckedChangeListener
            }
            prefs.edit { putBoolean("auto_enable_wifi", isChecked) }
            LogCollector.log("开机自动连接 WiFi ${if (isChecked) "开启" else "关闭"}", "app")
        }

        // 自动配置默认路由（总开关：开机 + WiFi 连接/断开）
        switchAutoConfigGateway.setOnCheckedChangeListener { _, isChecked ->
            if (GatewayManager.isAutoEnabled(requireContext()) == isChecked) {
                return@setOnCheckedChangeListener
            }
            GatewayManager.setAutoEnabled(requireContext(), isChecked)
            LogCollector.log("自动配置默认路由 ${if (isChecked) "开启" else "关闭"}", "app")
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
        refreshGatewayInterfaceRow()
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
        switchAutoEnableWifi.isChecked = prefs.getBoolean("auto_enable_wifi", false)
        switchAutoConfigGateway.isChecked = GatewayManager.isAutoEnabled(requireContext())
        switchLogAutoClean.isChecked = prefs.getBoolean(LogCollector.PREF_AUTO_CLEAN, true)
        updateProxyFieldVisibility()

        // 默认网关：手动锁定后直接回显锁定值，不再用当前路由覆盖
        val lockedGateway = GatewayManager.lockedGateway(requireContext())
        if (lockedGateway != null) editGateway.setText(lockedGateway)
        updateGatewayLockState(locked = lockedGateway != null)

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
     * 手动锁定网关后的界面状态：
     * 输入框和应用按钮置灰不可用，提示"已锁定"；只有右上角"获取网关"能解锁。
     *
     * @param invalidInput true 表示刚才的应用请求没通过校验，提示"网关地址无效"
     */
    private fun updateGatewayLockState(locked: Boolean, invalidInput: Boolean = false) {
        editGateway.isEnabled = !locked
        editGateway.alpha = if (locked) 0.6f else 1f
        btnApplyGateway.isEnabled = !locked
        btnApplyGateway.alpha = if (locked) 0.5f else 1f

        when {
            invalidInput -> {
                textGatewayState.setText(R.string.gateway_invalid)
                textGatewayState.visibility = View.VISIBLE
            }
            locked -> {
                textGatewayState.setText(R.string.gateway_locked)
                textGatewayState.visibility = View.VISIBLE
            }
            else -> textGatewayState.visibility = View.GONE
        }
    }

    /**
     * "上网网卡"行：展示当前生效网卡。
     * 自动模式显示"自动：wlan0（192.168.1.5/24）"，手动指定后只显示网卡名与地址。
     */
    private fun refreshGatewayInterfaceRow() {
        val ctx = requireContext().applicationContext
        Thread {
            val iface = GatewayManager.resolveInterface(ctx)
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                val addr = iface?.addressLabel().orEmpty()
                textGatewayInterface.text = when {
                    iface == null -> getString(R.string.gateway_interface_none)
                    else -> getString(R.string.gateway_interface_value, iface.name, addr)
                }
            }
        }.start()
    }

    /** 网卡选择列表：第一项"跟随系统"，其余为当前可用网卡（纯 v6 网卡显示为"仅 IPv6"）。 */
    private fun showGatewayInterfaceDialog() {
        val ctx = requireContext().applicationContext
        Thread {
            val list = GatewayManager.allInterfaces()
            val selected = GatewayManager.selectedInterfaceName(ctx)
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                val labels = mutableListOf(getString(R.string.gateway_interface_auto))
                labels += list.map { "${it.name}  ${it.addressLabel()}" }
                val matched = list.indexOfFirst { it.name == selected }
                val checked = if (selected.isEmpty() || matched < 0) 0 else matched + 1
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.gateway_interface_title)
                    .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                        dialog.dismiss()
                        val name = if (which == 0) "" else list[which - 1].name
                        if (name == selected) return@setSingleChoiceItems
                        GatewayManager.selectInterface(ctx, name)
                        LogCollector.log("上网网卡选择为 ${name.ifEmpty { "自动" }}", "app")
                        refreshGatewayInterfaceRow()
                        // 立刻按新网卡重配默认路由（手动网关锁定时沿用锁定值）
                        Thread { GatewayManager.reconfigure(ctx, force = true) }.start()
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            }
        }.start()
    }

    /**
     * 从系统实时读取：当前默认网关、IPv4/IPv6 转发状态。
     * 网关被手动锁定时不读取，避免把用户填的值覆盖掉。
     */
    private fun loadRuntimeState() {
        val locked = GatewayManager.lockedGateway(requireContext())
        val ctx = requireContext().applicationContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        Thread {
            // 多网卡时 main 表里有多条默认路由，这里只回显优先网卡的网关
            val gateway = if (locked == null) GatewayManager.preferredGateway(ctx) else ""
            val ipv4 = RootShell.exec("sysctl -n net.ipv4.ip_forward")
            val ipv6 = RootShell.exec("sysctl -n net.ipv6.conf.all.forwarding")

            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                switchIpv4.setOnCheckedChangeListener(null)
                switchIpv6.setOnCheckedChangeListener(null)
                updateGatewayLockState(locked = locked != null)
                if (gateway.isNotEmpty()) {
                    editGateway.setText(gateway)
                }
                switchIpv4.isChecked = ipv4.success && ipv4.output.trim() == "1"
                switchIpv6.isChecked = ipv6.success && ipv6.output.trim() == "1"
                switchIpv4.setOnCheckedChangeListener { _, isChecked ->
                    val v = if (isChecked) "1" else "0"
                    Thread {
                        RootShell.exec("sysctl -w net.ipv4.ip_forward=$v")
                        // 记下来给开机恢复用：sysctl 重启后不保留
                        prefs.edit().putBoolean(BootService.PREF_FORWARD_IPV4, isChecked).apply()
                        LogCollector.log("IPv4 转发 ${if (isChecked) "开启" else "关闭"}", "app")
                    }.start()
                }
                switchIpv6.setOnCheckedChangeListener { _, isChecked ->
                    val v = if (isChecked) "1" else "0"
                    Thread {
                        RootShell.exec("sysctl -w net.ipv6.conf.all.forwarding=$v")
                        prefs.edit().putBoolean(BootService.PREF_FORWARD_IPV6, isChecked).apply()
                        LogCollector.log("IPv6 转发 ${if (isChecked) "开启" else "关闭"}", "app")
                    }.start()
                }
            }
        }.start()
    }
}
