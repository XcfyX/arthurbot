package dev.mibot.core.vision

import dev.mibot.core.state.Direction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The vision command adapter is the gate that decides whether the model's `look`-family output
 * becomes a real observation. Two failure modes matter: silently accepting a malformed command, and
 * silently dropping a valid one (which would look like "the model chose not to look").
 */
class VisionCommandTest {

    @Test
    fun `look decodes with no arguments`() {
        val command = VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"look","args":{}}}""")
        assertEquals(VisionCommand.Look, command)
        assertEquals(ObservationTarget.Current, command!!.target())
    }

    @Test
    fun `detect_person decodes and targets a person search`() {
        val command = VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"detect_person","args":{}}}""")
        assertEquals(VisionCommand.DetectPerson, command)
        assertEquals(ObservationTarget.Named("person"), command!!.target())
    }

    @Test
    fun `look_direction maps every declared direction word`() {
        fun dir(word: String) = VisionCommandJson.decodeOrNull(
            """{"mode":"act","action":{"skill":"look_direction","args":{"direction":"$word"}}}""")
        assertEquals(ObservationTarget.Directional(Direction.LEFT), dir("left")!!.target())
        assertEquals(ObservationTarget.Directional(Direction.RIGHT), dir("right")!!.target())
        assertEquals(ObservationTarget.Directional(Direction.CENTER), dir("front")!!.target())
        // Case-insensitive: models emit mixed case.
        assertEquals(ObservationTarget.Directional(Direction.LEFT), dir("LEFT")!!.target())
    }

    @Test
    fun `detect_object carries the requested class through`() {
        val command = VisionCommandJson.decodeOrNull(
            """{"mode":"act","action":{"skill":"detect_object","args":{"object_name":"椅子"}}}""")
        assertEquals(VisionCommand.DetectObject("椅子"), command)
        assertEquals(ObservationTarget.Named("椅子"), command!!.target())
    }

    @Test
    fun `non-visual actions return null so other paths still own them`() {
        assertNull(VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"stop","args":{}}}"""))
        assertNull(VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"move_forward","args":{"distance_cm":20}}}"""))
        assertNull(VisionCommandJson.decodeOrNull("""{"mode":"reply","say":"你好"}"""))
        assertNull(VisionCommandJson.decodeOrNull("""{"mode":"noop"}"""))
    }

    @Test
    fun `v1_1 steps array with one visual step decodes like the action form`() {
        // The v1.1 form of the same command: one step in `steps` instead of `action`.
        assertEquals(VisionCommand.Look,
            VisionCommandJson.decodeOrNull("""{"mode":"act","steps":[{"skill":"look","args":{}}]}"""))
    }

    @Test
    fun `v1_2 steps array with one visual step decodes like the action form`() {
        // The v1.2 grammar/product model emits the one-step `steps` form even for a single action.
        assertEquals(VisionCommand.DetectObject("椅子"),
            VisionCommandJson.decodeOrNull(
                """{"mode":"act","steps":[{"skill":"detect_object","args":{"object_name":"椅子"}}]}"""))
        assertEquals(ObservationTarget.Directional(Direction.LEFT),
            VisionCommandJson.decodeOrNull(
                """{"mode":"act","steps":[{"skill":"look_direction","args":{"direction":"left"}}]}""")!!.target())
    }

    @Test
    fun `a multi-step plan or non-visual steps are null, not a single vision command`() {
        // Two steps are an ordered plan no single VisionCommand can represent; the sequence reader owns it.
        assertNull(VisionCommandJson.decodeOrNull(
            """{"mode":"act","steps":[{"skill":"look","args":{}},{"skill":"rotate","args":{"angle_deg":90}}]}"""))
        assertNull(VisionCommandJson.decodeOrNull("""{"mode":"act","steps":[{"skill":"stop","args":{}}]}"""))
    }

    @Test
    fun `the steps form keeps the strict step checks`() {
        // Unknown direction inside steps must not silently become CENTER.
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull(
                """{"mode":"act","steps":[{"skill":"look_direction","args":{"direction":"up"}}]}""")
        }
        // The six-step bound still applies; so does the one-of-action-or-steps rule.
        val sevenSteps = (1..7).joinToString(",") { """{"skill":"look","args":{}}""" }
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("""{"mode":"act","steps":[$sevenSteps]}""")
        }
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull(
                """{"mode":"act","steps":{"skill":"look","args":{}}}""")
        }
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull(
                """{"mode":"act","action":{"skill":"look","args":{}},"steps":[{"skill":"look","args":{}}]}""")
        }
    }

    @Test
    fun `a malformed visual command throws instead of degrading to 'did not look'`() {
        // Unknown direction must not silently become CENTER.
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"look_direction","args":{"direction":"up"}}}""")
        }
        // look takes no arguments.
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"look","args":{"direction":"left"}}}""")
        }
        // Missing required argument.
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"look_direction","args":{}}}""")
        }
        // Blank object name.
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"detect_object","args":{"object_name":""}}}""")
        }
        // Wrong type.
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"detect_object","args":{"object_name":7}}}""")
        }
    }

    @Test
    fun `strict parsing rejects duplicate keys and trailing data`() {
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("""{"mode":"act","mode":"act","action":{"skill":"look","args":{}}}""")
        }
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("""{"mode":"act","action":{"skill":"look","args":{}}} trailing""")
        }
    }

    @Test
    fun `oversized payloads are rejected before parsing`() {
        assertFailsWith<IllegalArgumentException> {
            VisionCommandJson.decodeOrNull("x".repeat(5000))
        }
    }

    @Test
    fun `the vision skill set matches the frozen vocabulary entries it claims`() {
        assertEquals(setOf("look", "look_direction", "detect_person", "detect_object"), VISION_SKILL_NAMES)
        assertTrue(VISION_SKILL_NAMES.none { it in setOf("stop", "move_forward", "move_backward", "rotate", "go_to", "wait", "report_battery") },
            "the adapter must not claim any non-visual skill")
    }
}
