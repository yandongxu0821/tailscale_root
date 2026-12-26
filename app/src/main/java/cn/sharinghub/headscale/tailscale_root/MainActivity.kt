package cn.sharinghub.headscale.tailscale_root

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.preference.PreferenceManager
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.navigation.NavController
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import cn.sharinghub.headscale.tailscale_root.core.DaemonManager
import cn.sharinghub.headscale.tailscale_root.databinding.ActivityMainBinding
import cn.sharinghub.headscale.tailscale_root.ui.HomeFragment
import cn.sharinghub.headscale.tailscale_root.ui.NetworkFragment
import cn.sharinghub.headscale.tailscale_root.util.LogCollector

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var navController: NavController
    private lateinit var navHostFragment: NavHostFragment
    private lateinit var switchConnection: SwitchCompat
    private lateinit var textConnectionState: TextView
    private lateinit var groupConnectionControls: View

    /** 代码回写开关状态时避免触发监听，防止重复执行连接/断开。 */
    private var syncingSwitch = false
    private var togglingConnection = false
    private var queryingConnection = false

    private val pollHandler = Handler(Looper.getMainLooper())
    private val pollTask = object : Runnable {
        override fun run() {
            refreshConnectionState()
            pollHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private data class NavItem(
        val destinationId: Int,
        val itemId: Int,
        val iconId: Int,
        val labelId: Int
    )

    private val navItems = listOf(
        NavItem(R.id.navigation_status, R.id.nav_item_home, R.id.nav_icon_home, R.id.nav_label_home),
        NavItem(R.id.navigation_control, R.id.nav_item_network, R.id.nav_icon_network, R.id.nav_label_network),
        NavItem(R.id.navigation_log, R.id.nav_item_log, R.id.nav_icon_log, R.id.nav_label_log),
        NavItem(R.id.navigation_settings, R.id.nav_item_settings, R.id.nav_icon_settings, R.id.nav_label_settings)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarColors()
        setSupportActionBar(binding.toolbar)

        navHostFragment = supportFragmentManager
            .findFragmentById(R.id.nav_host_fragment_activity_main) as NavHostFragment
        navController = navHostFragment.navController

        setupConnectionSwitch()
        setupBottomNavigation(navController)
    }

    override fun onResume() {
        super.onResume()
        pollHandler.post(pollTask)
    }

    override fun onPause() {
        pollHandler.removeCallbacks(pollTask)
        super.onPause()
    }

    private fun applySystemBarColors() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.statusBarColor = ContextCompat.getColor(this, R.color.status_bar_color)
            window.navigationBarColor = ContextCompat.getColor(this, R.color.navigation_bar_color)
        }
    }

    private fun setupConnectionSwitch() {
        switchConnection = findViewById(R.id.switch_connection)
        textConnectionState = findViewById(R.id.text_connection_state)
        groupConnectionControls = findViewById(R.id.group_connection_controls)

        switchConnection.setOnCheckedChangeListener { _, isChecked ->
            if (syncingSwitch) return@setOnCheckedChangeListener
            setConnection(isChecked)
        }
    }

    /**
     * 查询 tailscaled 的 BackendState，同步标题栏开关。
     */
    private fun refreshConnectionState() {
        if (queryingConnection || togglingConnection) return
        queryingConnection = true

        Thread {
            // 先查 socket 是否存在：守护进程已停时直接判定未连接，避免 status 调用等待超时
            val status = if (DaemonManager.isRunning()) {
                runCatching { DaemonManager.getStatusSnapshot() }.getOrNull()
            } else {
                null
            }
            val connected = status?.backendState == "Running"

            runOnUiThread {
                queryingConnection = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                syncingSwitch = true
                switchConnection.isChecked = connected
                syncingSwitch = false
                applyConnectionStateText(connected, status?.backendState.orEmpty())
            }
        }.start()
    }

    private fun applyConnectionStateText(connected: Boolean, backendState: String = "") {
        // 连接/断开执行期间保留“连接中/断开中”中间态，避免轮询把文案覆盖回去。
        if (togglingConnection) return
        val text = when (backendState) {
            "NeedsLogin", "NoState" -> getString(R.string.state_needs_login)
            "NeedsMachineAuth" -> getString(R.string.state_needs_machine_auth)
            else -> getString(
                if (connected) R.string.state_connected else R.string.state_disconnected
            )
        }
        textConnectionState.text = text
        textConnectionState.setTextColor(
            ContextCompat.getColor(
                this,
                if (connected) R.color.state_online else R.color.state_offline
            )
        )
    }

    /**
     * 标题栏开关执行连接（按需启动守护进程）/ 断开。
     */
    private fun setConnection(connect: Boolean) {
        if (togglingConnection) return
        togglingConnection = true
        switchConnection.isEnabled = false
        textConnectionState.text = getString(
            if (connect) R.string.state_connecting else R.string.state_disconnecting
        )

        val appContext = applicationContext
        val useProxy = PreferenceManager.getDefaultSharedPreferences(appContext)
            .getBoolean("use_proxy", false)

        Thread {
            var openLoginOptions = false
            val success = if (connect) {
                if (!DaemonManager.isRunning()) {
                    DaemonManager.startDaemon(appContext, useProxy)
                }
                val status = runCatching { DaemonManager.getStatusSnapshot() }.getOrNull()
                if (status?.needsLogin == true) {
                    openLoginOptions = true
                    true
                } else if (status == null) {
                    false
                } else {
                    val result = DaemonManager.tailscaleUp(appContext)
                    LogCollector.log("tailscale up：${result.error}", "app")
                    result.success
                }
            } else {
                val result = DaemonManager.tailscaleDown()
                LogCollector.log("tailscale down：${result.output.ifBlank { result.error }}", "app")
                result.success
            }

            runOnUiThread {
                togglingConnection = false
                switchConnection.isEnabled = true
                if (openLoginOptions) {
                    syncingSwitch = true
                    switchConnection.isChecked = false
                    syncingSwitch = false
                    Toast.makeText(this, R.string.open_login_options, Toast.LENGTH_SHORT).show()
                    navController.navigate(R.id.navigation_up_options)
                } else {
                    Toast.makeText(
                        this,
                        if (success) R.string.toast_see_log else R.string.toast_op_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                refreshConnectionState()
                if (!openLoginOptions) refreshVisibleFragment()
            }
        }.start()
    }

    /**
     * 操作完成后刷新当前页面，让状态卡片 / 守护进程开关同步更新。
     */
    private fun refreshVisibleFragment() {
        when (val current = navHostFragment.childFragmentManager.primaryNavigationFragment) {
            is HomeFragment -> current.refreshState()
            is NetworkFragment -> current.refreshState()
            else -> Unit
        }
    }

    private fun setupBottomNavigation(navController: NavController) {
        val selectedColor = ContextCompat.getColor(this, R.color.brand_primary)
        val idleColor = ContextCompat.getColor(this, R.color.app_on_surface_variant)

        navItems.forEach { navItem ->
            findViewById<View>(navItem.itemId).setOnClickListener {
                if (navController.currentDestination?.id == navItem.destinationId) {
                    return@setOnClickListener
                }
                val options = NavOptions.Builder()
                    .setLaunchSingleTop(true)
                    .setPopUpTo(navController.graph.startDestinationId, false)
                    .build()
                navController.navigate(navItem.destinationId, null, options)
            }
        }

        navController.addOnDestinationChangedListener { _, destination, _ ->
            val isTopLevel = navItems.any { it.destinationId == destination.id }
            val isHome = destination.id == R.id.navigation_status
            supportActionBar?.setDisplayHomeAsUpEnabled(!isTopLevel)
            supportActionBar?.title = destination.label ?: getString(R.string.app_name)

            // 二级页隐藏连接控件；其余一级页中仅首页不显示连接状态文字
            groupConnectionControls.visibility = if (isTopLevel) View.VISIBLE else View.GONE
            textConnectionState.visibility =
                if (isTopLevel && !isHome) View.VISIBLE else View.GONE

            // 二级页面保持所属一级 Tab 的高亮
            val selectedId = when {
                isTopLevel -> destination.id
                destination.id == R.id.navigation_up_options -> R.id.navigation_control
                destination.id == R.id.navigation_wifi_priority -> R.id.navigation_settings
                else -> R.id.navigation_status
            }
            navItems.forEach { navItem ->
                val color = if (navItem.destinationId == selectedId) selectedColor else idleColor
                findViewById<ImageView>(navItem.iconId).setColorFilter(color)
                findViewById<TextView>(navItem.labelId).setTextColor(color)
            }

            refreshConnectionState()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        return navController.navigateUp() || super.onSupportNavigateUp()
    }

    private companion object {
        const val POLL_INTERVAL_MS = 3000L
    }
}
