package cn.sharinghub.headscale.tailscale_root.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** tailscale up 的持久设置；认证密钥、AuthURL 等一次性信息不进入此对象。 */
data class UpConfig(
    val controlUrl: String = "",
    val acceptDns: Boolean = true,
    val acceptRoutes: Boolean = false,
    val hostname: String = "",
    val advertiseRoutes: List<String> = emptyList(),
    val advertiseExitNode: Boolean = false,
    val advertiseTags: List<String> = emptyList(),
    val advertiseConnector: Boolean = false,
    val shieldsUp: Boolean = false,
    val runSsh: Boolean = false,
    val exitNode: String = "",
    val exitNodeAllowLanAccess: Boolean = false,
    val noSnat: Boolean = false,
    val statefulFiltering: Boolean = true,
    val netfilterMode: String = "",
    val reportPosture: Boolean = false,
    val acceptRisk: String = "",
    val operator: String = "",
)

/** 可作为出口节点的已通告节点（来自 status --json 的 Peer.ExitNodeOption）。 */
data class ExitNodePeer(val ip: String, val hostname: String)

data class TailscaleStatus(
    val backendState: String,
    val authUrl: String = "",
    val hostname: String = "",
    val tailnetName: String = "",
    val exitNodes: List<ExitNodePeer> = emptyList(),
) {
    val needsLogin: Boolean
        get() = backendState == "NeedsLogin" || backendState == "NeedsMachineAuth" ||
            backendState == "NoState"

    companion object {
        fun parse(text: String): TailscaleStatus {
            if (text.isBlank()) throw IllegalArgumentException("status --json 输出为空")
            val json = JSONObject(text)
            val state = json.optString("BackendState")
            if (state.isBlank()) throw IllegalArgumentException("status --json 缺少 BackendState")
            val self = json.optJSONObject("Self")
            return TailscaleStatus(
                backendState = state,
                authUrl = json.optString("AuthURL"),
                hostname = self?.optString("HostName").orEmpty().ifBlank {
                    self?.optString("DNSName").orEmpty().trimEnd('.')
                },
                tailnetName = json.optJSONObject("CurrentTailnet")?.optString("Name").orEmpty(),
                exitNodes = parseExitNodes(json.optJSONObject("Peer")),
            )
        }

        /** 只保留 ExitNodeOption=true 的节点，IP 用于 --exit-node。 */
        private fun parseExitNodes(peers: JSONObject?): List<ExitNodePeer> {
            if (peers == null) return emptyList()
            val result = mutableListOf<ExitNodePeer>()
            for (key in peers.keys()) {
                val peer = peers.optJSONObject(key) ?: continue
                if (!peer.optBoolean("ExitNodeOption", false)) continue
                val ip = peer.optJSONArray("TailscaleIPs")?.optString(0).orEmpty()
                if (ip.isBlank()) continue
                val hostname = peer.optString("HostName").ifBlank {
                    peer.optString("DNSName").orEmpty().trimEnd('.')
                }.ifBlank { ip }
                if (result.none { it.ip == ip }) result += ExitNodePeer(ip, hostname)
            }
            return result.sortedBy { it.hostname.lowercase() }
        }
    }
}

data class TailscaleUpOutput(
    val backendState: String = "",
    val authUrl: String = "",
    val error: String = "",
) {
    companion object {
        fun parse(json: JSONObject): TailscaleUpOutput = TailscaleUpOutput(
            backendState = json.optString("BackendState"),
            authUrl = json.optString("AuthURL"),
            error = json.optString("Error"),
        )
    }
}

/** 从 up --json 的连续输出中提取 JSON 对象，兼容逐行和格式化多行 JSON。 */
class UpJsonStreamParser {
    private val current = StringBuilder()
    private var depth = 0
    private var inString = false
    private var escaped = false

    fun appendLine(line: String): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        for (char in line) {
            if (depth == 0 && char != '{') continue
            current.append(char)

            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
                continue
            }

            when (char) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        result += JSONObject(current.toString())
                        current.setLength(0)
                        inString = false
                        escaped = false
                    }
                }
            }
        }
        return result
    }
}

object UpConfigStore {
    private const val DEFAULT_CONTROL_URL = "https://controlplane.tailscale.com"

    private fun file(context: Context): File =
        File(File(context.applicationContext.filesDir, "tailscale"), "up_config.json")

    /** 每次执行前重新读取，任何来源失败都禁止返回空配置。 */
    fun load(context: Context): UpConfig {
        val base = "${BinaryInstaller.getTailscalePath()} " +
            "--socket=${BinaryInstaller.getTailscaleSockPath()}"
        val getResult = RootShell.exec("$base get --json")
        if (!getResult.success || getResult.output.isBlank()) {
            throw IllegalStateException(
                "tailscale get --json 读取失败：${getResult.error.ifBlank { getResult.output }}"
            )
        }
        val prefsResult = RootShell.exec("$base debug prefs")
        if (!prefsResult.success || prefsResult.output.isBlank()) {
            throw IllegalStateException(
                "tailscale debug prefs 读取失败：${prefsResult.error.ifBlank { prefsResult.output }}"
            )
        }

        val get = parseJsonObject(getResult.output, "get --json")
        val prefs = parseJsonObject(prefsResult.output, "debug prefs")
        if (!get.has("accept-dns") && !prefs.has("CorpDNS")) {
            throw IllegalStateException("配置输出不完整：缺少 accept-dns/CorpDNS")
        }

        fun boolean(getKey: String, prefsKey: String, default: Boolean): Boolean = when {
            get.has(getKey) -> get.optBoolean(getKey, default)
            prefs.has(prefsKey) -> prefs.optBoolean(prefsKey, default)
            else -> default
        }

        fun string(getKey: String, prefsKey: String, default: String = ""): String = when {
            get.has(getKey) && !get.isNull(getKey) -> get.optString(getKey, default)
            prefs.has(prefsKey) && !prefs.isNull(prefsKey) -> prefs.optString(prefsKey, default)
            else -> default
        }

        val allRoutes = stringArray(get, "advertise-routes")
            ?: stringArray(prefs, "AdvertiseRoutes")
            ?: emptyList()
        val exitRoutes = setOf("0.0.0.0/0", "::/0")
        val config = UpConfig(
            controlUrl = prefs.optString("ControlURL", DEFAULT_CONTROL_URL)
                .ifBlank { DEFAULT_CONTROL_URL },
            acceptDns = boolean("accept-dns", "CorpDNS", true),
            acceptRoutes = boolean("accept-routes", "RouteAll", false),
            hostname = string("hostname", "Hostname"),
            advertiseRoutes = allRoutes.filter { it.isNotBlank() && it !in exitRoutes },
            advertiseExitNode = get.optBoolean(
                "advertise-exit-node",
                allRoutes.any { it in exitRoutes },
            ),
            advertiseTags = stringArray(prefs, "AdvertiseTags") ?: emptyList(),
            advertiseConnector = boolean(
                "advertise-connector",
                "AppConnector",
                prefs.optJSONObject("AppConnector")?.optBoolean("Advertise", false) ?: false,
            ),
            shieldsUp = boolean("shields-up", "ShieldsUp", false),
            runSsh = boolean("ssh", "RunSSH", false),
            exitNode = string("exit-node", "ExitNodeIP").ifBlank {
                prefs.optString("ExitNodeID")
            },
            exitNodeAllowLanAccess = boolean(
                "exit-node-allow-lan-access",
                "ExitNodeAllowLANAccess",
                false,
            ),
            noSnat = if (get.has("snat-subnet-routes")) {
                !get.optBoolean("snat-subnet-routes", true)
            } else {
                prefs.optBoolean("NoSNAT", false)
            },
            statefulFiltering = if (get.has("stateful-filtering")) {
                get.optBoolean("stateful-filtering", true)
            } else {
                !prefs.optBoolean("NoStatefulFiltering", false)
            },
            netfilterMode = string("netfilter-mode", "NetfilterMode"),
            reportPosture = boolean("report-posture", "PostureChecking", false),
            acceptRisk = prefs.optString("AcceptRisk"),
            operator = string("operator", "OperatorUser"),
        )
        save(context, config)
        return config
    }

    fun save(context: Context, config: UpConfig) {
        val target = file(context)
        target.parentFile?.mkdirs()
        val json = JSONObject()
            .put("ControlURL", config.controlUrl)
            .put("CorpDNS", config.acceptDns)
            .put("RouteAll", config.acceptRoutes)
            .put("Hostname", config.hostname)
            .put("AdvertiseRoutes", JSONArray(config.advertiseRoutes))
            .put("AdvertiseExitNode", config.advertiseExitNode)
            .put("AdvertiseTags", JSONArray(config.advertiseTags))
            .put("AppConnector", JSONObject().put("Advertise", config.advertiseConnector))
            .put("ShieldsUp", config.shieldsUp)
            .put("RunSSH", config.runSsh)
            .put("ExitNode", config.exitNode)
            .put("ExitNodeAllowLANAccess", config.exitNodeAllowLanAccess)
            .put("NoSNAT", config.noSnat)
            .put("StatefulFiltering", config.statefulFiltering)
            .put("NetfilterMode", config.netfilterMode)
            .put("PostureChecking", config.reportPosture)
            .put("AcceptRisk", config.acceptRisk)
            .put("Operator", config.operator)
        target.writeText(json.toString())
    }

    private fun parseJsonObject(text: String, source: String): JSONObject =
        runCatching { JSONObject(text.trim()) }.getOrElse {
            throw IllegalStateException("$source 输出格式不兼容：${it.message}")
        }

    private fun stringArray(json: JSONObject, key: String): List<String>? {
        val array = json.optJSONArray(key) ?: return null
        return (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
    }
}

object TailscaleUpCommand {
    fun build(
        config: UpConfig?,
        timeoutSeconds: Int,
        authKey: String = "",
        forceReauth: Boolean = false,
        reset: Boolean = false,
    ): String {
        require(timeoutSeconds > 0) { "timeout 必须大于 0 秒" }
        require(reset || config != null) { "UpConfig 为空，禁止执行 tailscale up" }

        val args = mutableListOf<String>()
        if (reset) {
            args += "--reset"
        } else {
            val value = config!!
            args += "--accept-dns=${value.acceptDns}"
            args += "--accept-routes=${value.acceptRoutes}"
            args += "--advertise-connector=${value.advertiseConnector}"
            args += "--advertise-exit-node=${value.advertiseExitNode}"
            args += "--advertise-routes=${value.advertiseRoutes.joinToString(",")}"
            args += "--advertise-tags=${value.advertiseTags.joinToString(",")}"
            args += "--exit-node=${value.exitNode}"
            args += "--exit-node-allow-lan-access=${value.exitNodeAllowLanAccess}"
            args += "--report-posture=${value.reportPosture}"
            args += "--shields-up=${value.shieldsUp}"
            args += "--snat-subnet-routes=${!value.noSnat}"
            args += "--ssh=${value.runSsh}"
            args += "--stateful-filtering=${value.statefulFiltering}"
            if (value.hostname.isNotBlank()) args += "--hostname=${value.hostname}"
            if (value.controlUrl.isNotBlank()) args += "--login-server=${value.controlUrl}"
            if (value.netfilterMode.isNotBlank()) args += "--netfilter-mode=${value.netfilterMode}"
            if (value.operator.isNotBlank()) args += "--operator=${value.operator}"
            if (value.acceptRisk.isNotBlank()) args += "--accept-risk=${value.acceptRisk}"
        }
        if (authKey.isNotBlank()) args += "--auth-key=$authKey"
        if (forceReauth) args += "--force-reauth"
        args += "--json"
        args += "--timeout=${timeoutSeconds}s"

        val command = listOf(
            BinaryInstaller.getTailscalePath(),
            "--socket=${BinaryInstaller.getTailscaleSockPath()}",
            "up",
        ) + args
        return command.joinToString(" ") { shellQuote(it) }
    }

    fun redactAuthKey(command: String, authKey: String): String =
        if (authKey.isBlank()) command else command.replace(authKey, "<redacted>")

    private fun shellQuote(value: String): String {
        if (value.matches(Regex("[A-Za-z0-9_./:=,@%+\\-]+"))) return value
        return "'${value.replace("'", "'\\''")}'"
    }
}
