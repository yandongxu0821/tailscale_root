package cn.sharinghub.headscale.tailscale_root.ui

import android.os.Bundle
import android.view.View
import android.widget.CompoundButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import cn.sharinghub.headscale.tailscale_root.R
import cn.sharinghub.headscale.tailscale_root.core.BinaryInstaller
import cn.sharinghub.headscale.tailscale_root.core.RootShell
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import org.json.JSONArray
import org.json.JSONObject

class UpOptionsFragment : Fragment(R.layout.fragment_up_options) {

    private lateinit var btnExecute: AppCompatButton
    private lateinit var textResult: TextView

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        btnExecute = view.findViewById(R.id.btn_execute_up)
        textResult = view.findViewById(R.id.text_up_result)

        loadCurrentPrefs(view)

        btnExecute.setOnClickListener {
            val command = buildCommand(view)
            val noOutput = getString(R.string.op_no_output)
            LogCollector.log("执行 tailscale up:\n$command", "app")

            btnExecute.isEnabled = false
            textResult.text = getString(R.string.up_running)

            Thread {
                val result = RootShell.exec(command)
                val output = result.output.ifBlank { result.error }.ifBlank { noOutput }

                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    btnExecute.isEnabled = true
                    textResult.text = getString(
                        if (result.success) R.string.up_success else R.string.up_failed
                    ) + "\n" + output
                    Toast.makeText(requireContext(), R.string.up_executed, Toast.LENGTH_SHORT).show()
                    // 成功后把服务端实际生效的参数重新拉回来
                    if (result.success) loadCurrentPrefs(view)
                }
            }.start()
        }
    }

    /**
     * 读取 tailscaled 当前生效的 prefs，回填到界面。
     *
     * 这一步很关键：`tailscale up` 带参数时要求传入「完整的设置集」，
     * 未提及的非默认项会直接报错。回填后用户不改动任何开关直接执行，
     * 拼出的命令即等同于当前状态，是合法且幂等的。
     */
    private fun loadCurrentPrefs(view: View) {
        Thread {
            val cmd = "${BinaryInstaller.getTailscalePath()} " +
                    "--socket=${BinaryInstaller.getTailscaleSockPath()} debug prefs"
            val result = RootShell.exec(cmd)
            if (!result.success || result.output.isBlank()) return@Thread

            val json = runCatching { JSONObject(result.output) }.getOrNull() ?: return@Thread

            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread

                val routes = joinArray(json.optJSONArray("AdvertiseRoutes"))
                view.findViewById<SwitchCompat>(R.id.check_accept_dns).isChecked =
                    json.optBoolean("CorpDNS", true)
                view.findViewById<SwitchCompat>(R.id.check_accept_routes).isChecked =
                    json.optBoolean("RouteAll", false)
                view.findViewById<SwitchCompat>(R.id.check_exit_node_lan).isChecked =
                    json.optBoolean("ExitNodeAllowLANAccess", false)
                view.findViewById<SwitchCompat>(R.id.check_ssh).isChecked =
                    json.optBoolean("RunSSH", false)
                view.findViewById<SwitchCompat>(R.id.check_shields_up).isChecked =
                    json.optBoolean("ShieldsUp", false)
                view.findViewById<SwitchCompat>(R.id.check_advertise_connector).isChecked =
                    json.optJSONObject("AppConnector")?.optBoolean("Advertise", false) ?: false

                // 广播出口节点在部分版本体现为 0.0.0.0/0 路由，这里拆成独立开关
                val exitRoute = routes.split(",").filter { it == "0.0.0.0/0" || it == "::/0" }
                view.findViewById<SwitchCompat>(R.id.check_advertise_exit_node).isChecked =
                    exitRoute.isNotEmpty()
                view.findViewById<AppCompatEditText>(R.id.edit_advertise_routes).setText(
                    routes.split(",").filter { it.isNotBlank() && it !in exitRoute }.joinToString(",")
                )

                view.findViewById<AppCompatEditText>(R.id.edit_advertise_tags).setText(
                    joinArray(json.optJSONArray("AdvertiseTags"))
                )
                view.findViewById<AppCompatEditText>(R.id.edit_hostname).setText(
                    json.optString("Hostname")
                )
                view.findViewById<AppCompatEditText>(R.id.edit_login_server).setText(
                    json.optString("ControlURL")
                )
                view.findViewById<AppCompatEditText>(R.id.edit_exit_node).setText(
                    json.optString("ExitNodeIP").ifBlank { json.optString("ExitNodeID") }
                )
            }
        }.start()
    }

    private fun joinArray(array: JSONArray?): String {
        if (array == null) return ""
        return (0 until array.length())
            .mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() } }
            .joinToString(",")
    }

    private fun buildCommand(view: View): String {
        val base = "${BinaryInstaller.getTailscalePath()} " +
                "--socket=${BinaryInstaller.getTailscaleSockPath()} up"

        fun isChecked(id: Int) = view.findViewById<CompoundButton>(id)?.isChecked == true
        fun getText(id: Int): String =
            view.findViewById<AppCompatEditText>(id)?.text?.toString()?.trim().orEmpty()

        // 重置：直接交给 --reset，其余参数会被全部还原为默认值
        if (isChecked(R.id.check_reset)) {
            return "$base --reset"
        }

        val args = mutableListOf<String>()

        // 布尔型设置必须显式传 true/false：
        // 只传「开启」而不传「关闭」时，tailscale up 会因缺少完整设置集直接报错
        args += "--accept-dns=${isChecked(R.id.check_accept_dns)}"
        args += "--accept-routes=${isChecked(R.id.check_accept_routes)}"
        args += "--advertise-connector=${isChecked(R.id.check_advertise_connector)}"
        args += "--advertise-exit-node=${isChecked(R.id.check_advertise_exit_node)}"
        args += "--exit-node-allow-lan-access=${isChecked(R.id.check_exit_node_lan)}"
        args += "--shields-up=${isChecked(R.id.check_shields_up)}"
        args += "--ssh=${isChecked(R.id.check_ssh)}"

        // 风险类型是枚举值，只有开启时才需要传
        if (isChecked(R.id.check_accept_risk)) args += "--accept-risk=all"

        // 字符串型设置：留空表示不修改
        getText(R.id.edit_hostname).takeIf { it.isNotEmpty() }?.let { args += "--hostname=$it" }
        getText(R.id.edit_login_server).takeIf { it.isNotEmpty() }?.let { args += "--login-server=$it" }
        getText(R.id.edit_exit_node).takeIf { it.isNotEmpty() }?.let { args += "--exit-node=$it" }
        getText(R.id.edit_advertise_routes).takeIf { it.isNotEmpty() }?.let { args += "--advertise-routes=$it" }
        getText(R.id.edit_advertise_tags).takeIf { it.isNotEmpty() }?.let { args += "--advertise-tags=$it" }
        getText(R.id.edit_auth_key).takeIf { it.isNotEmpty() }?.let { args += "--auth-key=$it" }
        getText(R.id.edit_timeout).takeIf { it.isNotEmpty() }?.let { args += "--timeout=$it" }

        // 单次行为参数
        if (isChecked(R.id.check_force_reauth)) args += "--force-reauth"
        if (isChecked(R.id.check_json)) args += "--json"
        if (isChecked(R.id.check_qr)) args += "--qr"

        return "$base ${args.joinToString(" ")}"
    }
}
