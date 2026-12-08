package dev.mibot.runtime.diagnostics

import dev.mibot.core.events.RobotEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticEventLogTest {
    @Test fun exportKeepsTimelineMetadataAndDropsFreeFormContent() {
        val export = diagnosticEventLog(
            listOf(
                RobotEvent(123, "voice", "RobotResponse", state = "private spoken response"),
                RobotEvent(124, "brain", "ProviderFailed", error = "Authorization: secret-token"),
                RobotEvent(125, "perception", "TargetFound", state = "boundingBox=private-location", latencyMs = 8),
            ),
        )

        assertTrue(export.contains("RobotResponse"))
        assertTrue(export.contains("ProviderFailed"))
        assertTrue(export.contains("\"latencyMs\":8"))
        assertFalse(export.contains("private spoken response"))
        assertFalse(export.contains("secret-token"))
        assertFalse(export.contains("private-location"))
        assertFalse(export.contains("\"state\""))
        assertFalse(export.contains("\"error\""))
    }
}
