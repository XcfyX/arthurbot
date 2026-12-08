package dev.mibot.core.brain

import dev.mibot.core.state.WorldState
import java.io.File
import java.io.IOException

/**
 * Opt-in **flight recorder** for Brain turns (canonical v1.2).
 *
 * One JSONL line per round, carrying the whole decision chain side by side so a replay sees what the
 * model saw, what it said, what the robot parsed it into and what the Runtime actually did — without
 * stitching five logs together:
 *
 * ```
 * {"turn":7,"round":1,"trigger":"PERCEPTION","observedState":{…},"raw":"{\"mode\":\"act\"…}",
 *  "decision":{"mode":"act","intent":"canonical_act","skill":"explore"},"skill":{"id":"explore","outcome":"SUCCESS"}}
 * ```
 *
 * Each of the four stages is *staged* by the layer that owns it and flushed together:
 * - `observedState` — [BrainFlightRecorder.observedStateOf] over the same [WorldState] the turn read;
 * - `raw` — [stageExchange], called by the provider's `onExchange` hook with the exact model text;
 * - `decision` — what the parser produced (mode / intent / skill / complete);
 * - `skill` — the Terminal outcome the Runtime's own executor reported, never an optimistic guess.
 *
 * Off unless a [Sink] is installed: the composition root can switch it on with
 * [BrainFlightRecorderConfig.fromEnvironment] (an env var + a file path), which is off by default so a
 * shipping robot never writes a log it was not asked to write. A throwing sink is swallowed, and a
 * disabled recorder writes nothing — a debug instrument must never be able to break a turn.
 */
class BrainFlightRecorder(
    private val sink: Sink,
    @Volatile var enabled: Boolean = true,
) {
    data class Record(
        val turn: Long,
        val round: Int,
        val trigger: String,
        val observedState: String? = null,
        val raw: String? = null,
        val decision: DecisionView? = null,
        val skill: SkillView? = null,
        val unavailable: Boolean? = null,
        val note: String? = null,
    ) { fun toJson(): String = JsonLine.gson.toJson(this, Record::class.java) }

    /** What the canonical decision means; grants no authority (a replay only reads it). */
    data class DecisionView(val mode: String, val intent: String? = null, val skill: String? = null,
                            val reason: String? = null, val complete: Boolean? = null)

    /** What the Runtime actually executed: the skill id and its terminal result. */
    data class SkillView(val id: String, val outcome: String? = null, val detail: String? = null)

    interface Sink { fun write(line: String) }

    /** The off switch: a recorder built with this writes nothing, whatever [enabled] says. */
    object Disabled : Sink { override fun write(line: String) = Unit }

    /** Appends JSONL lines to [file]; creates the directory once; a write failure is dropped, not thrown. */
    class JsonlFileSink(private val file: File) : Sink {
        init { file.parentFile?.let { if (!it.exists()) it.mkdirs() } }
        override fun write(line: String) = try {
            file.appendText(line + "\n", Charsets.UTF_8)
        } catch (_: IOException) { /* dropped: the gap in the file is the visible symptom */ }
    }

    /** In-memory sink for tests and one-shot diagnostics. */
    class MemorySink : Sink {
        private val list = ArrayList<String>()
        override fun write(line: String) { synchronized(list) { list += line } }
        fun lines(): List<String> = synchronized(list) { list.toList() }
    }

    private val lock = Any()
    private var stagedRaw: String? = null

    /** Provider hook target: the exact raw answer for the round the Runtime is currently running. */
    fun stageExchange(request: String, raw: String) { synchronized(lock) { stagedRaw = raw } }

    /** Flush one round. All fields are the caller's own truth; nothing is inferred. */
    fun recordRound(turn: Long, round: Int, trigger: String,
                    observedState: String? = null, decision: DecisionView? = null,
                    skill: SkillView? = null, unavailable: Boolean? = null, note: String? = null) {
        synchronized(lock) {
            if (!enabled) { stagedRaw = null; return }
            val record = Record(turn, round, trigger, observedState, stagedRaw, decision, skill, unavailable, note)
            stagedRaw = null
            runCatching { sink.write(record.toJson()) }
        }
    }

    companion object {
        private val gson = com.google.gson.GsonBuilder().serializeNulls().disableHtmlEscaping().create()

        /** The observedState the provider sends, projected from the same world, without inventing fields. */
        fun observedStateOf(world: WorldState): String = gson.toJson(mapOf(
            "phone" to mapOf("batteryPercent" to world.phone.batteryPercent,
                "batteryTemperatureC" to world.phone.batteryTemperatureC, "thermalStatus" to world.phone.thermalStatus),
            "body" to world.body, "system" to world.system, "safety" to world.safety,
            "perception" to mapOf("cameraRunning" to world.perception.cameraRunning,
                "cameraHealthy" to world.perception.cameraHealthy, "lastFrameAtMs" to world.perception.lastFrameAtMs,
                "provider" to world.perception.provider, "error" to world.perception.error,
                "personVisible" to world.perception.personVisible, "primaryPerson" to world.perception.primaryPerson,
                "visibleObjects" to world.perception.visibleObjects?.take(8),
                "objects" to world.perception.objects?.take(8)),
            "attention" to world.living.attention, "emotionAndDrive" to world.living.pet,
            "task" to world.task, "navigation" to world.navigation,
            // canonical v1.3: the same projection the provider sends, so a replay sees the gimbal facts the
            // turn actually had (an unknown yaw stays null).
            "gimbal" to mapOf("connected" to world.gimbal.connected, "state" to world.gimbal.state,
                "healthy" to world.gimbal.healthy, "yawDeg" to world.gimbal.yawDeg)))
    }
}

/** One shared Gson instance for the record line: nulls kept (a null field is a fact), HTML not escaped. */
private object JsonLine {
    val gson = com.google.gson.GsonBuilder().serializeNulls().disableHtmlEscaping().create()
}

/**
 * True when the environment asked for the recorder. Off unless `MIBOT_BRAIN_FLIGHT_RECORDER` names a
 * truthy value; the path comes from `MIBOT_BRAIN_FLIGHT_RECORDER_FILE` so a test never touches a real log.
 */
object BrainFlightRecorderConfig {
    fun fromEnvironment(env: Map<String, String> = System.getenv()): BrainFlightRecorder? {
        if (env["MIBOT_BRAIN_FLIGHT_RECORDER"]?.lowercase() !in setOf("1", "true", "on", "yes")) return null
        val path = env["MIBOT_BRAIN_FLIGHT_RECORDER_FILE"]?.takeIf { it.isNotBlank() } ?: return null
        return BrainFlightRecorder(BrainFlightRecorder.JsonlFileSink(File(path)))
    }
}
