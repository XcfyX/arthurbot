package dev.mibot.runtime.esp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** WP-C2 attribution enum + JSONL evidence (no device, no Android). */
class StopAttributionTest {

    @Test fun `the caller tag set is exactly the verdict's six values`() {
        assertEquals(
            listOf(
                "USER_STOP_BTN", "DIR_PAD_RELEASE", "APP_LIFECYCLE_PAUSE",
                "EXPLORE_CANCEL", "TRANSPORT_TIMEOUT", "BLE_CALLBACK",
            ),
            StopCallerTag.values().map { it.name },
        )
        assertFalse(
            "there must be no anonymous/default tag",
            StopCallerTag.values().any { it.name.contains("ANON") || it.name.contains("DEFAULT") },
        )
    }

    @Test fun `a recorded STOP line carries ts transport verb tag and stopCounterBefore`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "mibot-stop-trace-${System.nanoTime()}")
        val sink = FileStopAttributionSink(dir)
        sink.record(
            StopAttribution(
                tsMs = 1234L,
                transport = "WIFI",
                verb = "STOP",
                callerTag = StopCallerTag.USER_STOP_BTN,
                stopCounterBefore = 9L,
                bootId = 77L,
                detail = "TEST",
            ),
        )
        val file = File(dir, "stop_attribution.jsonl")
        assertTrue("trace file must be written", file.isFile)
        val line = file.readLines().single()
        val json = JSONObject(line)
        assertEquals(1234L, json.getLong("tsMs"))
        assertEquals("WIFI", json.getString("transport"))
        assertEquals("STOP", json.getString("verb"))
        assertEquals("USER_STOP_BTN", json.getString("callerTag"))
        assertEquals(9L, json.getLong("stopCounterBefore"))
        assertEquals(77L, json.getLong("bootId"))
        dir.deleteRecursively()
    }

    @Test fun `an unknown stopCounter is recorded as null, never as zero`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "mibot-stop-trace-${System.nanoTime()}")
        val sink = FileStopAttributionSink(dir)
        sink.record(
            StopAttribution(
                tsMs = 1L, transport = "BLE", verb = "ESTOP",
                callerTag = StopCallerTag.BLE_CALLBACK, stopCounterBefore = null,
            ),
        )
        val json = JSONObject(File(dir, "stop_attribution.jsonl").readLines().single())
        assertTrue("absent counter must stay null", json.isNull("stopCounterBefore"))
        dir.deleteRecursively()
    }
}
