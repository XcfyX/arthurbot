package dev.mibot.host

import dev.mibot.host.http.HttpRequest
import dev.mibot.host.remoteconfig.CloudProbeJson
import dev.mibot.host.remoteconfig.ConfigGroup
import dev.mibot.host.remoteconfig.ConfigUpdateResult
import dev.mibot.host.remoteconfig.GimbalJson
import dev.mibot.host.remoteconfig.NetworkFace
import dev.mibot.host.remoteconfig.RemoteConfigApi
import dev.mibot.host.remoteconfig.RemoteConfigRoutes
import kotlin.test.*

/** A credential must never appear in full in any log line or `toString()` output. */
class CredentialToStringTest {
    private val token = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"

    @Test fun `http request hides authorization and token query`() {
        val request = HttpRequest(
            method = "GET",
            target = "/?token=$token",
            path = "/",
            query = mapOf("token" to token),
            headers = mapOf("authorization" to "Bearer $token", "accept" to "application/json"),
            body = ByteArray(4),
        )
        assertFalse(request.toString().contains(token), request.toString())
        assertFalse(request.toString().contains("Bearer $token"), request.toString())
        assertTrue(request.toString().contains("accept=application/json"), request.toString())
    }

    @Test fun `driver seats and pair grants only show a fingerprint`() {
        val seat = DriverArbiter.Seat(token, "台机", 1)
        val revocation = DriverArbiter.Revocation(token, "IDLE_TIMEOUT", true)
        val persisted = PersistedToken(token, "台机", 1)
        val granted = PairResult.Granted(token, "台机")
        for (rendered in listOf(seat.toString(), revocation.toString(), persisted.toString(), granted.toString())) {
            assertFalse(rendered.contains(token), rendered)
            assertTrue(rendered.contains("***"), rendered)
        }
    }

    @Test fun `remote config page open log hides its session token`() {
        val logs = mutableListOf<String>()
        val routes = RemoteConfigRoutes(FakeRemoteConfigApi(), log = { logs += it })
        val fresh = routes.open(18312)
        assertTrue(fresh.length >= 16, "page token must be a real session token")
        assertTrue(logs.isNotEmpty(), "open() must log the page opening")
        for (line in logs) {
            assertFalse(line.contains(fresh), line)
        }
        assertTrue(logs.any { it.contains("***") }, logs.joinToString("\n"))
        val masked = RemoteConfigRoutes.maskToken(token)
        assertFalse(masked.contains(token), masked)
        assertFalse(masked.contains(token.take(3)), "a token fragment leaked: $masked")
        assertTrue(masked.contains("***"), masked)
    }

    private class FakeRemoteConfigApi : RemoteConfigApi {
        override fun readConfig(): List<ConfigGroup> = emptyList()
        override fun applyUpdates(updates: Map<String, String>): ConfigUpdateResult =
            ConfigUpdateResult(true, emptyList())
        override fun testCloud(): CloudProbeJson = CloudProbeJson(false, null, 0, "unused")
        override fun gimbalRecenter(): GimbalJson = GimbalJson(false, 0.0, "unused")
        override fun gimbalZero(): GimbalJson = GimbalJson(false, 0.0, "unused")
        override fun html(): String? = null
        override fun networkFaces(): List<NetworkFace> = emptyList()
    }
}
