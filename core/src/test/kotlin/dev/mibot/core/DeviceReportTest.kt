package dev.mibot.core

import com.google.gson.JsonParser
import dev.mibot.core.update.*
import java.nio.file.Files
import kotlin.test.*

class DeviceReportTest {
    private val manifest = UpdateManifest("a".repeat(40), 7, "test", "b".repeat(64), "c".repeat(64), 100, 28, 1, "stable")
    @Test fun canonicalAllowlistKeepsUnknownTestsAndHasNoPrivateData() {
        val (id, bytes) = DeviceReport.payload("00000000-0000-4000-8000-000000000000", manifest, 1, 2, "BLOCKED",
            DeviceReport.healthFields.associateWith { false }, DeviceReport.testFields.associateWith { "NOT_RUN" })
        val j = JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject
        assertEquals(id, j["reportId"].asString)
        assertEquals(11, j.size())
        assertEquals("NOT_RUN", j["tests"].asJsonObject["espBle"].asString)
        assertEquals(j.keySet().sorted(), j.keySet().toList())
        assertEquals(DeviceReport.healthFields.sorted(), j["health"].asJsonObject.keySet().toList())
        assertEquals("ab7449217a09275ef40f713276a24544fecb2384566401b7f300a43979c4b6a2",
            DeviceReport.digest(bytes.toString(Charsets.UTF_8).replace(id, "a".repeat(32)).toByteArray()))
    }
    @Test fun queueSurvivesRestartAndRequiresExactSavedReceipt() {
        val dir = Files.createTempDirectory("device-reports").toFile()
        try {
            val id = "a".repeat(32); val data = "report".toByteArray()
            DeviceReportQueue(dir).enqueue(id, data)
            val restarted = DeviceReportQueue(dir)
            restarted.enqueue(id, data)
            assertEquals(1, restarted.pending().size)
            assertFalse(restarted.acknowledge(id, "STORED_GITHUB_PENDING", DeviceReport.digest(data)))
            assertFalse(restarted.acknowledge(id, "GITHUB_SAVED", "0".repeat(64)))
            assertFails { restarted.enqueue(id, "changed".toByteArray()) }
            assertTrue(restarted.acknowledge(id, "GITHUB_SAVED", DeviceReport.digest(data)))
            assertTrue(restarted.pending().isEmpty())
        } finally { dir.deleteRecursively() }
    }
    @Test fun overflowAndPathInjectionNeverDeleteOldReports() {
        val dir = Files.createTempDirectory("device-reports").toFile()
        try {
            val q = DeviceReportQueue(dir)
            repeat(32) { q.enqueue("%032x".format(it), "report".toByteArray()) }
            assertFails { q.enqueue("f".repeat(32), "new".toByteArray()) }
            assertFails { q.enqueue("../outside", "new".toByteArray()) }
            assertEquals(32, q.pending().size)
        } finally { dir.deleteRecursively() }
    }
    @Test fun trustConfigurationRejectsRedirectTargetsAndNonHttps() {
        assertTrue(DeviceReport.endpoint("https://reports.example.com/v1/reports"))
        for (url in listOf("http://reports.example.com/v1/reports", "https://user@reports.example.com/v1/reports",
            "https://reports.example.com:8443/v1/reports", "https://reports.example.com/v1/reports?token=secret",
            "https://reports.example.com/v1/reports#fragment")) assertFalse(DeviceReport.endpoint(url))
        assertFalse(DeviceReport.deviceId("phone-serial"))
    }
}
