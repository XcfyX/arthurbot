package dev.mibot.core

import dev.mibot.core.control.RobotAction
import dev.mibot.core.skills.CanonicalActionJson
import dev.mibot.core.skills.UnsupportedActionException
import kotlin.math.PI
import kotlin.test.*
import org.junit.Test

/** C4 canonical action contract, frozen 2026-10-16. */
class CanonicalActionJsonTest {
    @Test fun mapsTheFrozenForms() {
        assertEquals(RobotAction.Move(20.0 / 100.0), CanonicalActionJson.decode("""{"action":"move_distance","cm":20}"""))
        // Backward is the same signed distance contract, not a separate verb: negative cm = backward.
        assertEquals(RobotAction.Move(-20.0 / 100.0), CanonicalActionJson.decode("""{"action":"move_distance","cm":-20}"""))
        assertEquals(RobotAction.Stop, CanonicalActionJson.decode("""{"action":"stop"}"""))
    }

    @Test fun positiveDegIsALeftTurn() {
        // Matches RobotAction.Turn's positive angleRad, and is the opposite of the legacy v1 rotate mapping.
        assertEquals(RobotAction.Turn(90.0 * PI / 180.0), CanonicalActionJson.decode("""{"action":"turn_angle","deg":90}"""))
        assertEquals(RobotAction.Turn(-90.0 * PI / 180.0), CanonicalActionJson.decode("""{"action":"turn_angle","deg":-90}"""))
    }

    @Test fun refusesKnownButUnsupportedVerbsDistinctly() {
        // A capability gap must be distinguishable from a typo: these two verbs are recognised C4 verbs
        // that this round declines to execute, not malformed input.
        for (verb in listOf("go_to", "report_battery")) {
            val error = assertFails { CanonicalActionJson.decode("""{"action":"$verb"}""") }
            assertTrue(error is UnsupportedActionException,
                "$verb should raise the unsupported type, was $error")
            assertTrue(error.message.orEmpty().contains(verb), "$verb reason should name the verb")
        }
        // An unknown verb stays a plain rejection and must not be reported as a capability gap.
        val unknown = assertFails { CanonicalActionJson.decode("""{"action":"teleport"}""") }
        assertFalse(unknown is UnsupportedActionException,
            "unknown verbs must not masquerade as unsupported actions")
        // Every malformed payload is an IllegalArgumentException, as the decoder's own contract says.
        // A caller coding to that contract must not be hit by IllegalStateException instead; a dispatcher
        // that catches the documented type would let an unknown verb escape as a crash rather than a
        // rejected command.
        assertIs<IllegalArgumentException>(unknown)
    }

    @Test fun everyRejectionUsesTheDocumentedExceptionType() {
        val rejected = listOf(
            """{"action":"teleport"}""", """{"action":"move_distance"}""", """{"action":"move_distance","cm":{}}""",
            """{"action":"move_distance","cm":0}""", """{"action":"stop","cm":1}""", "not json",
        )
        for (json in rejected) {
            val error = assertFails(json) { CanonicalActionJson.decode(json) }
            assertIs<IllegalArgumentException>(error, json)
        }
    }

    @Test fun rejectsMalformedForgedOrOutOfEnvelope() {
        val invalid = listOf(
            "", "{}", """{"action":"move"}""", """{"action":"pwm"}""", """{"action":"drive_wheel"}""",
            """{"action":"move_distance"}""", """{"action":"move_distance","cm":20,"speed":1}""",
            """{"action":"move_distance","cm":20,"cm":30}""", """{"action":"move_distance","cm":"20"}""",
            """{"action":"move_distance","cm":0}""", """{"action":"move_distance","cm":101}""",
            """{"action":"move_distance","cm":-101}""", """{"action":"move_distance","cm":-0.5}""",
            """{"action":"move_distance","cm":-0}""",
            """{"action":"move_distance","cm":20.5,"x":{"y":1}}""",
            """{"action":"turn_angle","deg":0}""", """{"action":"turn_angle","deg":181}""",
            """{"action":"turn_angle","deg":-181}""", """{"action":"turn_angle","deg":NaN}""",
            """{"action":"turn_angle"}""", """{"action":"stop","cm":1}""",
            """{"action":"stop"}{"action":"stop"}""", """{'action':'stop'}""", "x".repeat(513),
        )
        for (json in invalid) assertFails(json) { CanonicalActionJson.decode(json) }
    }
}
