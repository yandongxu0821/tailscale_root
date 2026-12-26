package cn.sharinghub.headscale.tailscale_root

import cn.sharinghub.headscale.tailscale_root.core.TailscaleUpCommand
import cn.sharinghub.headscale.tailscale_root.core.UpConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleUpCommandTest {

    private val config = UpConfig(
        controlUrl = "https://controlplane.tailscale.com",
        acceptDns = true,
        acceptRoutes = true,
        hostname = "vivo-y51",
        advertiseRoutes = listOf("192.168.10.0/24"),
        advertiseTags = listOf("tag:android"),
        noSnat = true,
        statefulFiltering = false,
        netfilterMode = "on",
    )

    @Test
    fun interactiveLoginUsesCompleteConfigAndJsonTimeout() {
        val command = TailscaleUpCommand.build(config, timeoutSeconds = 120)

        assertTrue(command.contains("--accept-dns=true"))
        assertTrue(command.contains("--accept-routes=true"))
        assertTrue(command.contains("--advertise-routes=192.168.10.0/24"))
        assertTrue(command.contains("--advertise-tags=tag:android"))
        assertTrue(command.contains("--snat-subnet-routes=false"))
        assertTrue(command.contains("--stateful-filtering=false"))
        assertTrue(command.contains("--hostname=vivo-y51"))
        assertTrue(command.contains("--json"))
        assertTrue(command.contains("--timeout=120s"))
        assertFalse(command.contains("--force-reauth"))
        assertFalse(command.contains("--auth-key="))
    }

    @Test
    fun oneTimeOptionsAreExplicitAndAuthKeyCanBeRedacted() {
        val authKey = "tskey-auth-secret"
        val command = TailscaleUpCommand.build(
            config = config,
            timeoutSeconds = 30,
            authKey = authKey,
            forceReauth = true,
        )

        assertTrue(command.contains("--auth-key=$authKey"))
        assertTrue(command.contains("--force-reauth"))
        assertFalse(command.contains("--authkey="))
        assertFalse(TailscaleUpCommand.redactAuthKey(command, authKey).contains(authKey))
    }

    @Test
    fun resetDoesNotIncludePersistentConfigFlags() {
        val command = TailscaleUpCommand.build(
            config = null,
            timeoutSeconds = 120,
            reset = true,
        )

        assertTrue(command.contains("--reset"))
        assertTrue(command.contains("--json"))
        assertFalse(command.contains("--accept-dns="))
        assertFalse(command.contains("--hostname="))
    }
}
