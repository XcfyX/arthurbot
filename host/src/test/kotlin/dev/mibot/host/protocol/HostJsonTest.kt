package dev.mibot.host.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostJsonTest {

    @Test
    fun `telemetry writes every unknown field as an explicit null`() {
        val frame = TelemetryFrame.unknown(1234, DriverTelemetry(false, null, null, 0, 120, 600, 300))
        val json = HostJson.telemetryEnvelope(7, frame)
        assertTrue(json.contains("\"seq\":7"))
        assertTrue(json.contains("\"atMs\":1234"))
        // The whole point of the shape: a missing sample is `null`, never 0 and never omitted.
        assertTrue(json.contains("\"batteryPercent\":null"), json)
        assertTrue(json.contains("\"model\":null"))
        assertTrue(json.contains("\"counts\":null"))
        assertTrue(json.contains("\"owner\":null"))
        assertTrue(json.contains("\"frameAgeMs\":null"))
        assertTrue(json.contains("\"pose\":null"))
        assertTrue(json.contains("\"objects\":null"))
        // B5e-22: no telemetry must not be reported as "stop confirmed".
        assertTrue(json.contains("\"stopConfirmed\":null"), json)
        // Known values must still be present and typed.
        assertTrue(json.contains("\"connected\":false"))
        assertTrue(json.contains("\"renewIntervalMs\":300"))
    }

    @Test
    fun `robot sensors preserve missing values and actual firmware metadata`() {
        val base = TelemetryFrame.unknown(300, DriverTelemetry(false, null, null, 0, 255, 600, 300))
        val missing = com.google.gson.JsonParser.parseString(
            HostJson.telemetryEnvelope(1, base)
        ).asJsonObject.getAsJsonObject("data")
        assertTrue(missing.get("robot").isJsonNull)
        val detail = com.google.gson.JsonParser.parseString(
            """{"boot":"esp-boot-1","power":{"voltageV":11.6,"currentA":null,"currentValid":false},"trajectory":[{"xMm":123,"yMm":456}]}"""
        ).asJsonObject
        val json = HostJson.telemetryEnvelope(2, base.copy(robotDetail = detail))
        val parsed = com.google.gson.JsonParser.parseString(json).asJsonObject
            .getAsJsonObject("data").getAsJsonObject("robot")
        assertEquals("esp-boot-1", parsed.get("boot").asString)
        assertEquals(11.6, parsed.getAsJsonObject("power").get("voltageV").asDouble)
        assertTrue(parsed.getAsJsonObject("power").get("currentA").isJsonNull)
        assertEquals(123.0, parsed.getAsJsonArray("trajectory")[0].asJsonObject.get("xMm").asDouble)
    }

    @Test
    fun `health publishes exactly its public fields and nothing else`() {
        val json = HostJson.healthJson(42, "1.2.3", "abc", paired = true, pairingOpen = true)
        val root = com.google.gson.JsonParser.parseString(json).asJsonObject
        // Health is the one route reachable without a token. Pinning the exact key set is an assertion
        // that can fail; `!contains("token")` on a body that never carried one is not evidence.
        assertEquals(
            setOf("v", "protocol", "service", "boot", "appVersion", "buildSha", "paired", "pairingOpen"),
            root.keySet(),
            json,
        )
        assertEquals("MIBOT-REMOTE/1", root.get("protocol").asString)
        assertEquals(42L, root.get("boot").asLong)
        assertEquals("1.2.3", root.get("appVersion").asString)
        assertEquals("abc", root.get("buildSha").asString)
        assertTrue(root.get("paired").asBoolean)
        assertTrue(root.get("pairingOpen").asBoolean)
    }

    @Test
    fun `valid hold parses`() {
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c1","cmd":{"type":"HOLD","left":60,"right":-60}}""")
        val ok = parsed as? CommandParse.Ok ?: error("expected ok, got $parsed")
        assertEquals("c1", ok.cmdId)
        assertEquals(HostCommand.Hold(60, -60), ok.command)
    }

    @Test
    fun `websocket envelope form parses and a wrong envelope type is rejected`() {
        val ok = HostJson.parseCommand("""{"v":1,"type":"CMD","cmdId":"c2","cmd":{"type":"RELEASE"}}""")
        assertEquals(HostCommand.Release, (ok as CommandParse.Ok).command)
        val bad = HostJson.parseCommand("""{"v":1,"type":"TELEMETRY","cmdId":"c2","cmd":{"type":"RELEASE"}}""")
        assertEquals("c2", (bad as CommandParse.Invalid).cmdId)
        assertEquals(AckStatus.REJECTED, bad.outcome.status)
    }

    @Test
    fun `wrong protocol version is rejected`() {
        val parsed = HostJson.parseCommand("""{"v":2,"cmdId":"c3","cmd":{"type":"STOP"}}""")
        assertEquals(AckStatus.REJECTED, (parsed as CommandParse.Invalid).outcome.status)
    }

    @Test
    fun `unknown top level field is rejected rather than ignored`() {
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c4","surprise":1,"cmd":{"type":"STOP"}}""")
        assertEquals(AckStatus.REJECTED, (parsed as CommandParse.Invalid).outcome.status)
    }

    @Test
    fun `unknown cmd field is rejected so a typo cannot silently do nothing`() {
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c5","cmd":{"type":"HOLD","Left":60,"right":60}}""")
        val invalid = parsed as CommandParse.Invalid
        assertEquals("c5", invalid.cmdId)
        assertEquals(AckStatus.REJECTED, invalid.outcome.status)
    }

    @Test
    fun `fractional magnitude is rejected instead of truncated`() {
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c6","cmd":{"type":"HOLD","left":1.5,"right":0}}""")
        assertEquals(AckStatus.REJECTED, (parsed as CommandParse.Invalid).outcome.status)
        val exponent = HostJson.parseCommand("""{"v":1,"cmdId":"c6","cmd":{"type":"HOLD","left":1e1,"right":0}}""")
        assertEquals(AckStatus.REJECTED, (exponent as CommandParse.Invalid).outcome.status)
    }

    @Test
    fun `host accepts full eight bit pwm magnitude`() {
        for (magnitude in listOf(1, 120, 254, 255)) {
            val parsed = HostJson.parseCommand(
                """{"v":1,"cmdId":"full-$magnitude","cmd":{"type":"HOLD","left":$magnitude,"right":-$magnitude}}"""
            )
            val ok = parsed as? CommandParse.Ok ?: error("expected ok, got $parsed")
            assertEquals(HostCommand.Hold(magnitude, -magnitude), ok.command)
        }
    }

    @Test
    fun `out of range magnitude is rejected`() {
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c7","cmd":{"type":"HOLD","left":256,"right":0}}""")
        assertEquals(AckStatus.REJECTED, (parsed as CommandParse.Invalid).outcome.status)
    }

    @Test
    fun `unknown command type answers unsupported not rejected`() {
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c8","cmd":{"type":"TELEPORT"}}""")
        assertEquals(AckStatus.UNSUPPORTED, (parsed as CommandParse.Invalid).outcome.status)
    }

    @Test
    fun `oversized message is rejected before parsing`() {
        val huge = "x".repeat(HostProtocol.MAX_MESSAGE_BYTES + 1)
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c9","cmd":{"type":"TEXT","text":"$huge"}}""")
        assertEquals(AckStatus.REJECTED, (parsed as CommandParse.Invalid).outcome.status)
    }

    @Test
    fun `text command enforces the character budget`() {
        val long = "a".repeat(HostProtocol.MAX_TEXT_CHARS + 1)
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c10","cmd":{"type":"TEXT","text":"$long"}}""")
        assertEquals(AckStatus.REJECTED, (parsed as CommandParse.Invalid).outcome.status)
        val blank = HostJson.parseCommand("""{"v":1,"cmdId":"c10","cmd":{"type":"TEXT","text":"   "}}""")
        assertEquals(AckStatus.REJECTED, (blank as CommandParse.Invalid).outcome.status)
    }

    @Test
    fun `action carries the robot action json verbatim`() {
        val inner = """{"version":1,"type":"MOVE","distanceM":0.2,"speedMps":0.15}"""
        val parsed = HostJson.parseCommand("""{"v":1,"cmdId":"c11","cmd":{"type":"ACTION","json":"{\"version\":1,\"type\":\"MOVE\",\"distanceM\":0.2,\"speedMps\":0.15}"}}""")
        val ok = parsed as CommandParse.Ok
        assertEquals(HostCommand.Action(inner), ok.command)
    }

    @Test
    fun `function accepts optional params`() {
        val withParams = HostJson.parseCommand("""{"v":1,"cmdId":"c12","cmd":{"type":"FUNCTION","name":"SET_EXPRESSION","params":{"expression":"HAPPY"}}}""")
        val ok = withParams as CommandParse.Ok
        val command = ok.command as HostCommand.Function
        assertEquals("SET_EXPRESSION", command.name)
        assertEquals("HAPPY", command.params.get("expression").asString)

        val without = HostJson.parseCommand("""{"v":1,"cmdId":"c13","cmd":{"type":"FUNCTION","name":"RESUME_MOTION"}}""")
        assertEquals(0, (without as CommandParse.Ok).let { (it.command as HostCommand.Function).params.size() })
    }

    @Test
    fun `non object and malformed json are rejected`() {
        assertEquals(AckStatus.REJECTED, (HostJson.parseCommand("[1,2,3]") as CommandParse.Invalid).outcome.status)
        assertEquals(AckStatus.REJECTED, (HostJson.parseCommand("not json") as CommandParse.Invalid).outcome.status)
        assertEquals(AckStatus.REJECTED, (HostJson.parseCommand("""{"v":1,"cmdId":"c","cmd":{}}""") as CommandParse.Invalid).outcome.status)
    }

    @Test
    fun `pair request requires a six digit code and bounds the label`() {
        assertEquals("123456" to "厨房平板", HostJson.parsePairRequest("""{"code":"123456","label":"厨房平板"}"""))
        assertEquals("123456" to "未命名终端", HostJson.parsePairRequest("""{"code":"123456"}"""))
        assertNull(HostJson.parsePairRequest("""{"code":"12345"}"""))
        assertNull(HostJson.parsePairRequest("""{"code":"abcdef"}"""))
        assertNull(HostJson.parsePairRequest("""{"code":"123456","label":"${"x".repeat(41)}"}"""))
        assertNull(HostJson.parsePairRequest("""{"code":"123456","extra":1}"""))
    }

    @Test
    fun `provenance is frame level and unknown is an explicit null`() {
        // Unknown must survive as null: a console that reads PHYSICAL out of a missing field would
        // present simulated readings as measured ones.
        val unknown = HostJson.telemetryEnvelope(1, TelemetryFrame.unknown(10, DriverTelemetry(false, null, null, 0, 120, 600, 300)))
        assertTrue(unknown.contains("\"provenance\":null"), unknown)

        val physical = TelemetryFrame.unknown(10, DriverTelemetry(false, null, null, 0, 120, 600, 300))
            .copy(provenance = TelemetryFrame.PROVENANCE_PHYSICAL)
        assertTrue(HostJson.telemetryEnvelope(1, physical).contains("\"provenance\":\"PHYSICAL\""))
        assertTrue(HostJson.telemetryEnvelope(1, physical.copy(provenance = TelemetryFrame.PROVENANCE_HIL))
            .contains("\"provenance\":\"HIL\""))
    }

    @Test
    fun `ack envelope reports the status without claiming completion for accepted`() {
        val json = HostJson.ackEnvelope("c14", CommandOutcome(AckStatus.ACCEPTED, "pending"))
        val root = com.google.gson.JsonParser.parseString(json).asJsonObject
        // The whole envelope is pinned: a new top-level or ack field is a protocol change, not an
        // incidental extra. ACCEPTED is queued, never DONE, so `result` stays an explicit JSON null.
        assertEquals(setOf("v", "type", "cmdId", "ack"), root.keySet(), json)
        assertEquals(HostProtocol.VERSION, root.get("v").asInt)
        assertEquals("ACK", root.get("type").asString)
        assertEquals("c14", root.get("cmdId").asString)
        val ack = root.getAsJsonObject("ack")
        assertEquals(setOf("status", "detail", "result"), ack.keySet(), json)
        assertEquals("ACCEPTED", ack.get("status").asString)
        assertEquals("pending", ack.get("detail").asString)
        assertTrue(ack.get("result").isJsonNull, "ACCEPTED must not carry a completed result: $json")
    }
}
