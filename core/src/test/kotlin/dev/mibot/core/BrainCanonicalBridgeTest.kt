package dev.mibot.core

import dev.mibot.core.brain.BrainCanonicalBridge
import dev.mibot.core.brain.BrainCanonicalBridge.Phase
import dev.mibot.core.brain.BrainCanonicalBridge.Translation
import dev.mibot.core.brain.CanonicalDecisionJson
import dev.mibot.core.control.ControlResult
import dev.mibot.core.control.ControlStatus
import dev.mibot.core.control.RobotAction
import dev.mibot.core.skills.CanonicalActionJson
import dev.mibot.core.state.BodyType
import dev.mibot.core.state.BrainFeedbackMode
import dev.mibot.core.state.WorldState
import kotlin.test.*

/** The Brain→Runtime hop on its own: what the model may reach, and what it may never reach. */
class BrainCanonicalBridgeTest {
    private val mock = WorldState().let { it.copy(body = it.body.copy(bodyType = BodyType.MOCK, pose = it.body.pose.copy(simulated = true))) }
    private val physical = WorldState().let { it.copy(body = it.body.copy(bodyType = BodyType.USB, pose = it.body.pose.copy(simulated = false))) }
    private fun act(skill: String, args: String = "{}") = """{"mode":"act","action":{"skill":"$skill","args":$args}}"""
    private fun accepted(raw: String, world: WorldState = mock): String =
        (BrainCanonicalBridge.translate(raw, world) as? Translation.Accepted)?.action
            ?: fail("expected an accepted translation for $raw, got ${BrainCanonicalBridge.translate(raw, world)}")
    private fun refused(raw: String, world: WorldState = mock): Translation.Refused =
        BrainCanonicalBridge.translate(raw, world) as? Translation.Refused
            ?: fail("expected a refusal for $raw, got ${BrainCanonicalBridge.translate(raw, world)}")

    @Test fun legalMovesRotationsAndStopBecomeTheExactC4Form() {
        assertEquals("""{"action":"move_distance","cm":20}""", accepted(act("move_forward", """{"distance_cm":20}""")))
        // canonical v1: positive angle_deg is clockwise (right). C4: positive deg is a left turn.
        assertEquals("""{"action":"turn_angle","deg":-90}""", accepted(act("rotate", """{"angle_deg":90}""")))
        assertEquals("""{"action":"turn_angle","deg":90}""", accepted(act("rotate", """{"angle_deg":-90}""")))
        assertEquals("""{"action":"stop"}""", accepted(act("stop")))
    }

    @Test fun backwardMotionRoundTripsThroughTheSignedC4Contract() {
        // canonical v1 carries direction in the skill name and a positive magnitude; C4 carries it in the
        // sign of cm (the same sign RobotAction.Move uses). The bridge negates exactly once and the decoder
        // accepts that signed form, so a backward proposal survives the hop instead of being refused.
        for (cm in listOf(1, 50, 100)) {
            val json = accepted(act("move_backward", """{"distance_cm":$cm}"""))
            assertEquals("""{"action":"move_distance","cm":-$cm}""", json)
            assertEquals(RobotAction.Move(-cm / 100.0), CanonicalActionJson.decode(json))
            assertTrue(BrainCanonicalBridge.label(json).startsWith("后退"), BrainCanonicalBridge.label(json))
        }
        // The envelope checks still run first, so an over-limit backward proposal keeps its own reason.
        assertEquals("Runtime distance limit is 100cm", refused(act("move_backward", """{"distance_cm":200}""")).reason)
    }

    @Test fun everyAcceptedPayloadIsDecodableByTheFrozenC4Decoder() {
        // The bridge hands Runtime a string; an undecodable one would be INVALID at dispatch, after the
        // turn already told the user it was accepted. Round-trip first, before that split can happen.
        for (raw in listOf(act("move_forward", """{"distance_cm":1}"""), act("move_forward", """{"distance_cm":100}"""),
            act("rotate", """{"angle_deg":180}"""), act("rotate", """{"angle_deg":-180}"""), act("stop"))) {
            val json = accepted(raw)
            CanonicalActionJson.decode(json)
            assertTrue(json.length <= 180, "C4 payload must stay bounded: $json")
        }
    }

    @Test fun modelLimitsOutsideTheRuntimeEnvelopeAreRefusedNotClamped() {
        // canonical v1 permits 101..200 cm, the Runtime envelope stops at 100: the tighter one wins and
        // the proposal is refused with a reason, never silently shortened into a different distance.
        for ((raw, reason) in listOf(act("move_forward", """{"distance_cm":101}""") to "Runtime distance limit is 100cm",
            act("rotate", """{"angle_deg":0}""") to "Zero rotation unsupported")) {
            val refusal = refused(raw)
            assertEquals(reason, refusal.reason)
            assertFalse(refusal.unsupported)
            assertTrue(BrainCanonicalBridge.readableRefusal(refusal.reason).startsWith("动作未通过校验："))
        }
    }

    @Test fun payloadsOutsideTheFrozenV1ContractAreRefusedBeforeAnyActionExists() {
        for (raw in listOf("{}", "", "not json", """{"mode":"act"}""", """{"mode":"act","action":{"skill":"pwm","args":{}}}""",
            act("move_forward", """{"distance_cm":0}"""), act("move_forward", """{"distance_cm":201}"""),
            act("move_forward", """{"distance_cm":"20"}"""), act("rotate", """{"angle_deg":181}"""),
            act("wait", """{"seconds":0}"""), act("go_to", """{"location":"月球"}"""),
            """{"mode":"noop","mode":"reply","say":"x"}""", """{"mode":"noop"}{}""", """{"mode":"unknown"}""")) {
            val refusal = refused(raw)
            assertEquals("invalid_model_json", refusal.reason, raw)
            assertFalse(refusal.unsupported)
        }
        assertEquals("模型没有返回合法的动作 JSON，未执行任何动作。", BrainCanonicalBridge.readableRefusal("invalid_model_json"))
    }

    /**
     * B3-13 follow-up: `translate` catches IllegalArgument/IO/IllegalState only, yet a fractional or
     * overflowing number reached `BigDecimal.intValueExact()` and threw ArithmeticException straight
     * through that chain. The decoder now normalises it at the source, so this entry refuses the payload;
     * a bare ArithmeticException escaping would fail this test instead of reading as a refusal.
     */
    @Test fun numericArithmeticFailuresAreRefusedInsteadOfThrown() {
        for (raw in listOf(
            act("move_forward", """{"distance_cm":1.5}"""),
            act("move_backward", """{"distance_cm":9000000000}"""),
            act("wait", """{"seconds":1.5}"""),
            act("wait", """{"seconds":1e100}"""))) {
            // Source contract: every rejection is an IllegalArgumentException, never a raw ArithmeticException.
            assertFailsWith<IllegalArgumentException>(raw) { CanonicalDecisionJson.decode(raw) }
            val refusal = refused(raw)
            assertEquals("invalid_model_json", refusal.reason, raw)
            assertFalse(refusal.unsupported, raw)
        }
    }

    @Test fun nonActModesNameThemselvesAsNoActionProposed() {
        for ((raw, mode) in listOf("""{"mode":"reply","say":"好的"}""" to "reply",
            """{"mode":"clarify","question":"去哪里？"}""" to "clarify", """{"mode":"escalate","reason":"需要更多信息"}""" to "escalate",
            """{"mode":"noop"}""" to "noop")) {
            val refusal = refused(raw)
            assertEquals("model_did_not_propose_an_action:$mode", refusal.reason)
            assertFalse(refusal.unsupported)
        }
        assertEquals("模型本轮没有提出可执行动作。",
            BrainCanonicalBridge.readableRefusal("model_did_not_propose_an_action:noop"))
    }

    @Test fun skillsWithoutAC4EquivalentAreUnsupportedAndPhysicalMotionIsDisabled() {
        // wait/report_battery are legal canonical v1 and executed by the typed path, not this hop.
        for (skill in listOf(act("wait", """{"seconds":1}"""), act("report_battery"))) {
            val refusal = refused(skill)
            assertTrue(refusal.unsupported)
            assertTrue(refusal.reason.startsWith("UNSUPPORTED_ACTION: "))
            assertTrue(BrainCanonicalBridge.readableRefusal(refusal.reason, refusal.unsupported).startsWith("当前不支持该动作。"))
        }
        // No simulated body, no motion: the hop applies the same intersection the typed path does.
        for (skill in listOf(act("move_forward", """{"distance_cm":20}"""), act("rotate", """{"angle_deg":90}"""))) {
            assertEquals("PHYSICAL_DISABLED", refused(skill, physical).reason)
        }
        assertEquals(BrainFeedbackMode.FAILED, BrainCanonicalBridge.feedback(Phase.FAILED))
    }

    @Test fun lifecycleMapsOnlyTheRuntimeTerminalStatusToCompletion() {
        assertEquals(Phase.COMPLETED, BrainCanonicalBridge.phaseOf(ControlResult(ControlStatus.SUCCESS, "ok")))
        for (status in listOf(ControlStatus.REJECTED, ControlStatus.UNSUPPORTED, ControlStatus.INVALID,
            ControlStatus.TIMEOUT, ControlStatus.FAILED, ControlStatus.DISCONNECTED)) {
            assertEquals(Phase.FAILED, BrainCanonicalBridge.phaseOf(ControlResult(status, "x")), status.name)
        }
        assertEquals(Phase.CANCELLED, BrainCanonicalBridge.phaseOf(ControlResult(ControlStatus.CANCELLED, "Action cancelled")))
        assertEquals(BrainFeedbackMode.ACCEPTED, BrainCanonicalBridge.feedback(Phase.ACCEPTED))
        assertEquals(BrainFeedbackMode.EXECUTING, BrainCanonicalBridge.feedback(Phase.EXECUTING))
        assertEquals(BrainFeedbackMode.COMPLETED, BrainCanonicalBridge.feedback(Phase.COMPLETED))
        assertEquals(BrainFeedbackMode.CANCELLED, BrainCanonicalBridge.feedback(Phase.CANCELLED))
    }

    @Test fun progressTextNeverReadsAsAFinishedAction() {
        val move = """{"action":"move_distance","cm":20}"""
        assertEquals("前进 20cm", BrainCanonicalBridge.label(move))
        // The signed decoder rebuilds a backward move, so the label states it truthfully.
        assertEquals("后退 20cm", BrainCanonicalBridge.label("""{"action":"move_distance","cm":-20}"""))
        assertEquals("左转 90°", BrainCanonicalBridge.label("""{"action":"turn_angle","deg":90}"""))
        assertEquals("右转 90°", BrainCanonicalBridge.label("""{"action":"turn_angle","deg":-90}"""))
        assertEquals("STOP（停止）", BrainCanonicalBridge.label("""{"action":"stop"}"""))
        val acceptedText = BrainCanonicalBridge.statusText("前进 20cm", Phase.ACCEPTED)
        val executingText = BrainCanonicalBridge.statusText("前进 20cm", Phase.EXECUTING)
        assertTrue(acceptedText.contains("尚未执行"))
        assertFalse(acceptedText.contains("已完成") || executingText.contains("已完成"))
        assertTrue(BrainCanonicalBridge.statusText("前进 20cm", Phase.COMPLETED).startsWith("已完成"))
        assertTrue(BrainCanonicalBridge.statusText("前进 20cm", Phase.CANCELLED).startsWith("已取消"))
        assertTrue(BrainCanonicalBridge.statusText("前进 20cm", Phase.FAILED, ControlResult(ControlStatus.REJECTED, "MOTION_STOP_LATCHED; explicit resume required"))
            .contains("停止锁定"))
    }

    @Test fun refusalTextIsReadableAndKeepsUnmappableTypedProposalsOnTheirExistingPath() {
        assertEquals("该提案不是 canonical 动作，未通过 Brain→Runtime 通道执行。", BrainCanonicalBridge.readableRefusal("not_canonical_v1"))
        assertEquals("动作超出当前能力边界，未执行。", BrainCanonicalBridge.readableRefusal("rejected_by_capability_boundary"))
        assertEquals("动作未通过校验：UNKNOWN_SKILL", BrainCanonicalBridge.readableRefusal("UNKNOWN_SKILL"))
    }
}
