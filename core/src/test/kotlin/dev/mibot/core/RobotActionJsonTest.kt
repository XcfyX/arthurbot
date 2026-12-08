package dev.mibot.core

import dev.mibot.core.control.RobotAction
import dev.mibot.core.control.RobotActionJson
import dev.mibot.core.state.FaceExpression
import kotlin.math.PI
import kotlin.test.*

/**
 * Dedicated boundary tests for the only path that turns external/Brain JSON into a typed RobotAction.
 * [SafetyValidator]/[ExecutionValidator] can only reject what the codec admits, so envelope strictness
 * and numeric-literal strictness are safety properties, not style.
 */
class RobotActionJsonTest {

    private fun invalid(json: String) {
        assertFailsWith<IllegalArgumentException>("expected rejection: $json") { RobotActionJson.decode(json) }
    }

    private fun accepted(json: String): RobotAction = RobotActionJson.decode(json)

    @Test fun everyActionRoundTripsThroughStrictJson() {
        val actions = listOf(
            RobotAction.Stop,
            RobotAction.Move(.5),
            RobotAction.Move(1.0, .25),
            RobotAction.Turn(PI),
            RobotAction.LookAt(.5, -.3),
            // 云台只有偏航轴：tiltRad 必须是 0（非 0 会被 GIMBAL_NO_PITCH_AXIS 拒绝，见下方 invalid 用例）。
            RobotAction.HeadMove(.1, .0),
            RobotAction.SetExpression(FaceExpression.HAPPY),
            RobotAction.Speak("你好 \"机器人\"\n第二行"),
            RobotAction.Wait(100),
        )
        for (action in actions) {
            assertEquals(action, accepted(RobotActionJson.encode(action)), "round-trip $action")
        }
    }

    @Test fun encodeRefusesInvalidActions() {
        assertFailsWith<IllegalArgumentException> { RobotActionJson.encode(RobotAction.Move(Double.NaN)) }
        assertFailsWith<IllegalArgumentException> { RobotActionJson.encode(RobotAction.Move(0.0)) }
        assertFailsWith<IllegalArgumentException> { RobotActionJson.encode(RobotAction.Speak(" ")) }
        assertFailsWith<IllegalArgumentException> { RobotActionJson.encode(RobotAction.Speak("x".repeat(501))) }
        assertFailsWith<IllegalArgumentException> { RobotActionJson.encode(RobotAction.Wait(60_001)) }
    }

    @Test fun nonObjectAndEmptyInputRejected() {
        for (json in listOf("", " ", "[]", "null", "true", "1", "\"STOP\"", "{\"version\":1}", "{\"type\":\"STOP\"}")) {
            invalid(json)
        }
    }

    @Test fun duplicateUnknownMissingAndNestedKeysRejected() {
        invalid("""{"version":1,"type":"STOP","type":"MOVE"}""")
        invalid("""{"version":1,"version":1,"type":"STOP"}""")
        invalid("""{"version":1,"type":"STOP","pwm":100}""")
        invalid("""{"version":1,"type":"MOVE","distanceM":0.1}""")          // missing speedMps
        invalid("""{"version":1,"type":"WAIT"}""")                          // missing durationMs
        invalid("""{"version":1,"type":"STOP","x":{"a":1}}""")
        invalid("""{"version":1,"type":"STOP","x":[1]}""")
        invalid("""{"version":1,"type":"STOP","x":true}""")
        invalid("""{"version":1,"type":"STOP","x":null}""")
    }

    @Test fun trailingDataAndUnterminatedInputRejected() {
        invalid("""{"version":1,"type":"STOP"} {}""")
        invalid("""{"version":1,"type":"STOP"} 1""")
        invalid("""{"version":1,"type":"STOP"}{}""")
        invalid("""{"version":1,"type":"STOP"""")
    }

    @Test fun oversizedInputRejected() {
        invalid("x".repeat(4097))
        invalid("""{"version":1,"type":"SPEAK","text":"${"x".repeat(4090)}"}""")
    }

    @Test fun typeConfusionRejected() {
        invalid("""{"version":"1","type":"STOP"}""")
        invalid("""{"version":1,"type":1}""")
        invalid("""{"version":1,"type":"WAIT","durationMs":"10"}""")
        invalid("""{"version":1,"type":"MOVE","distanceM":"0.1","speedMps":0.1}""")
        invalid("""{"version":1,"type":"SPEAK","text":1}""")
    }

    @Test fun versionMustBeExactlyOne() {
        invalid("""{"version":0,"type":"STOP"}""")
        invalid("""{"version":2,"type":"STOP"}""")
        invalid("""{"version":-1,"type":"STOP"}""")
        invalid("""{"version":1.5,"type":"STOP"}""")
        accepted("""{"version":1,"type":"STOP"}""")
    }

    @Test fun unknownActionTypeRejected() {
        invalid("""{"version":1,"type":"FLY"}""")
        invalid("""{"version":1,"type":"stop"}""")
        invalid("""{"version":1,"type":"MOVE","distanceM":0.1,"speedMps":0.1,"extra":1}""")
    }

    @Test fun integerFieldsRejectNonIntegerLiterals() {
        // 10.0 / 1e1 / 1E0 decode to an integral value but are a different JSON literal: coercion, not an integer.
        invalid("""{"version":1,"type":"WAIT","durationMs":10.0}""")
        invalid("""{"version":1,"type":"WAIT","durationMs":1e1}""")
        invalid("""{"version":1,"type":"WAIT","durationMs":1E0}""")
        invalid("""{"version":1e0,"type":"STOP"}""")
        invalid("""{"version":1.0,"type":"STOP"}""")
        invalid("""{"version":1,"type":"WAIT","durationMs":1.5}""")
        invalid("""{"version":1,"type":"SET_EXPRESSION","expression":"HAPPY","holdMs":2.0}""")
        invalid("""{"version":1,"type":"LOOK_AT","x":0.0,"y":0.0,"holdMs":1e3}""")
    }

    @Test fun integerFieldsAcceptPlainIntegerLiterals() {
        assertEquals(RobotAction.Wait(10), accepted("""{"version":1,"type":"WAIT","durationMs":10}"""))
        assertEquals(RobotAction.SetExpression(FaceExpression.HAPPY, 2),
            accepted("""{"version":1,"type":"SET_EXPRESSION","expression":"HAPPY","holdMs":2}"""))
        assertEquals(RobotAction.Turn(1.0), accepted("""{"version":1,"type":"TURN","angleRad":1}"""))
    }

    @Test fun durationAndHoldBoundsEnforcedAtDecode() {
        for (ms in listOf(-1, 60_001, 1_000_000)) invalid("""{"version":1,"type":"WAIT","durationMs":$ms}""")
        for (hold in listOf(-1, 0, 10_001)) invalid("""{"version":1,"type":"SET_EXPRESSION","expression":"HAPPY","holdMs":$hold}""")
        for (hold in listOf(-1, 0, 10_001)) invalid("""{"version":1,"type":"LOOK_AT","x":0.0,"y":0.0,"holdMs":$hold}""")
        assertEquals(RobotAction.Wait(0), accepted("""{"version":1,"type":"WAIT","durationMs":0}"""))
        assertEquals(RobotAction.Wait(60_000), accepted("""{"version":1,"type":"WAIT","durationMs":60000}"""))
    }

    @Test fun moveBoundsEnforcedAtDecode() {
        for (d in listOf(0.0, 0.009, 1.01, -0.0)) invalid("""{"version":1,"type":"MOVE","distanceM":$d,"speedMps":0.1}""")
        for (s in listOf(0.0, 0.019, 0.251)) invalid("""{"version":1,"type":"MOVE","distanceM":0.1,"speedMps":$s}""")
        assertEquals(RobotAction.Move(0.01, 0.02), accepted("""{"version":1,"type":"MOVE","distanceM":0.01,"speedMps":0.02}"""))
        assertEquals(RobotAction.Move(1.0, 0.25), accepted("""{"version":1,"type":"MOVE","distanceM":1.0,"speedMps":0.25}"""))
        assertEquals(RobotAction.Move(-0.1, 0.1), accepted("""{"version":1,"type":"MOVE","distanceM":-0.1,"speedMps":0.1}"""))
    }

    @Test fun turnAndGazeBoundsEnforcedAtDecode() {
        for (a in listOf(0.0, 0.0001, PI + 0.01)) invalid("""{"version":1,"type":"TURN","angleRad":$a}""")
        for (x in listOf(1.01, -1.01)) invalid("""{"version":1,"type":"LOOK_AT","x":$x,"y":0.0,"holdMs":10}""")
        for (y in listOf(0.71, -0.71)) invalid("""{"version":1,"type":"LOOK_AT","x":0.0,"y":$y,"holdMs":10}""")
        assertEquals(RobotAction.LookAt(1.0, 0.7, 10), accepted("""{"version":1,"type":"LOOK_AT","x":1,"y":0.7,"holdMs":10}"""))
        assertEquals(RobotAction.LookAt(-1.0, -0.7, 1), accepted("""{"version":1,"type":"LOOK_AT","x":-1,"y":-0.7,"holdMs":1}"""))
    }

    @Test fun headBoundsAndExpressionEnumEnforcedAtDecode() {
        invalid("""{"version":1,"type":"HEAD_MOVE","panRad":1.58,"tiltRad":0.0}""")
        invalid("""{"version":1,"type":"HEAD_MOVE","panRad":0.0,"tiltRad":0.79}""")
        invalid("""{"version":1,"type":"SET_EXPRESSION","expression":"FAKE","holdMs":10}""")
        assertEquals(RobotAction.HeadMove(0.0, 0.0), accepted("""{"version":1,"type":"HEAD_MOVE","panRad":0,"tiltRad":0}"""))
    }

    @Test fun nonFiniteNumbersRejected() {
        invalid("""{"version":1,"type":"MOVE","distanceM":1e400,"speedMps":0.1}""")
        invalid("""{"version":1,"type":"TURN","angleRad":1e400}""")
        invalid("""{"version":1,"type":"TURN","angleRad":NaN}""")
        invalid("""{"version":1,"type":"TURN","angleRad":Infinity}""")
    }

    @Test fun speakTextBoundsAndEscapesHandled() {
        assertEquals(RobotAction.Speak("a"), accepted("""{"version":1,"type":"SPEAK","text":"a"}"""))
        assertEquals(RobotAction.Speak("x".repeat(500)), accepted("""{"version":1,"type":"SPEAK","text":"${"x".repeat(500)}"}"""))
        invalid("""{"version":1,"type":"SPEAK","text":"${"x".repeat(501)}"}""")
        invalid("""{"version":1,"type":"SPEAK","text":""}""")
        invalid("""{"version":1,"type":"SPEAK","text":"   "}""")
        assertEquals(RobotAction.Speak("tab\there"), accepted("""{"version":1,"type":"SPEAK","text":"tab\there"}"""))
        assertEquals(RobotAction.Speak("中文🙂"), accepted(RobotActionJson.encode(RobotAction.Speak("中文🙂"))))
    }

    @Test fun jsonWhitespaceAndKeyOrderAreAccepted() {
        assertEquals(RobotAction.Stop, accepted("""{ "type" : "STOP" , "version" : 1 }"""))
        assertEquals(RobotAction.Stop, accepted("\n{\n  \"version\": 1,\n  \"type\": \"STOP\"\n}\n"))
    }

    @Test fun encodedShapeMatchesTheStrictDeadlineContract() {
        assertEquals("""{"version":1,"type":"STOP"}""", RobotActionJson.encode(RobotAction.Stop))
        val move = RobotActionJson.encode(RobotAction.Move(0.5))
        assertTrue(move.contains("\"distanceM\":0.5"), move)
        assertTrue(move.contains("\"speedMps\":0.15"), move)
    }
}
