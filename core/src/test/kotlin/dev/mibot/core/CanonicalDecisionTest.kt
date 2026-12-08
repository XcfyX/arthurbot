package dev.mibot.core

import dev.mibot.core.brain.CanonicalDecisionJson
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.*
import kotlin.math.PI
import kotlin.test.*
import org.junit.Test

class CanonicalDecisionTest {
    private val mock = WorldState().let { it.copy(body = it.body.copy(bodyType = BodyType.MOCK, pose = it.body.pose.copy(simulated = true))) }
    private fun act(skill: String, args: String = "{}") = """{"mode":"act","action":{"skill":"$skill","args":$args}}"""

    @Test fun modesAndCapabilityIntersection() {
        for ((mode, key) in listOf("reply" to "say", "clarify" to "question", "escalate" to "reason"))
            assertEquals("你好", CanonicalDecisionJson.decode("""{"mode":"$mode","$key":"你好"}""").text)
        assertEquals("noop", CanonicalDecisionJson.decode("""{"mode":"noop"}""").mode)
        assertEquals(Skill.Stop, CanonicalDecisionJson.decode(act("stop")).action(mock))
        assertEquals(Skill.ReportBattery, CanonicalDecisionJson.decode(act("report_battery")).action(mock))
        assertEquals(Skill.Wait(60000), CanonicalDecisionJson.decode(act("wait", """{"seconds":60}""")).action(mock))
        assertEquals(Skill.Move(-.4, .15), CanonicalDecisionJson.decode(act("move_backward", """{"distance_cm":40}""")).action(mock))
        assertEquals(Skill.Move(1.0, .15), CanonicalDecisionJson.decode(act("move_forward", """{"distance_cm":100}""")).action(mock))
        assertEquals(Skill.Rotate(-PI / 2), CanonicalDecisionJson.decode(act("rotate", """{"angle_deg":90}""")).action(mock))
        for (json in listOf(act("look"), act("detect_person"), act("look_direction", """{"direction":"left"}"""),
            act("detect_object", """{"object_name":"杯子"}"""), act("go_to", """{"location":"厨房"}"""),
            act("wait", """{"seconds":61}"""), act("move_forward", """{"distance_cm":101}"""), act("rotate", """{"angle_deg":0}""")))
            assertFails { CanonicalDecisionJson.decode(json).action(mock) }
    }

    @Test fun malformedOrForgedOutputNeverAdapts() {
        val invalid = listOf("{}", """{"mode":"noop","mode":"reply","say":"x"}""", """{"mode":"noop","extra":1}""",
            """{"mode":"noop"}{}""", """{'mode':'noop'}""", act("pwm"), act("stop", """{"x":1}"""),
            act("move_forward", """{"distance_cm":"40"}"""), act("move_forward", """{"distance_cm":1.5}"""),
            act("move_forward", """{"distance_cm":201}"""), act("move_forward", """{"distance_cm":NaN}"""),
            act("wait", """{"seconds":null}"""), act("rotate", """{"angle_deg":181}"""),
            act("look_direction", """{"direction":"back"}"""), act("go_to", """{"location":"悬崖"}"""),
            act("move_forward", """{"distance_cm":20,"distance_cm":30}"""), """{"mode":"reply","say":"x\ny"}""".replace("\\n", "\n"),
            act("stop", """{"nested":{"deeper":{}}}"""), "x".repeat(4097))
        for (json in invalid) assertFails(json) { CanonicalDecisionJson.decode(json) }
        val physical = mock.copy(body = mock.body.copy(bodyType = BodyType.USB))
        assertFails { CanonicalDecisionJson.decode(act("move_forward", """{"distance_cm":40}""")).action(physical) }
    }
}
