package dev.mibot.core.brain

import com.google.gson.JsonParser
import dev.mibot.core.state.*
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.*

/**
 * canonical v1.2 flight recorder: one JSONL line per round, all four stages side by side, and off unless
 * a sink is installed. Nothing about the record grants authority — it only serialises strings the layers
 * hand it, so every assertion here is about *content and order*, never about execution.
 */
class BrainFlightRecorderTest {
    private fun line(recorder: BrainFlightRecorder, turn: Long = 1, round: Int = 0, trigger: String = "PERCEPTION",
                     observedState: String? = "{\"body\":{}}", decision: BrainFlightRecorder.DecisionView? = null,
                     skill: BrainFlightRecorder.SkillView? = null) =
        recorder.recordRound(turn, round, trigger, observedState = observedState, decision = decision, skill = skill)

    @Test fun disabledRecorderWritesNothing() {
        val sink = BrainFlightRecorder.MemorySink()
        val recorder = BrainFlightRecorder(sink, enabled = false)
        recorder.stageExchange("{}", "raw")
        line(recorder)
        assertTrue(sink.lines().isEmpty(), "a disabled recorder is silent even when fed")
    }

    @Test fun enabledRecorderWritesOneParseableLineWithEveryStageInOrder() {
        val sink = BrainFlightRecorder.MemorySink()
        val recorder = BrainFlightRecorder(sink)
        recorder.stageExchange("{\"request\":true}", "{\"mode\":\"act\",\"action\":{\"skill\":\"explore\",\"args\":{}}}")
        line(recorder, turn = 7, round = 1, trigger = "TOOL_RESULT",
            observedState = "{\"body\":{\"motionState\":\"STOPPED\"}}",
            decision = BrainFlightRecorder.DecisionView("act", intent = "canonical_act", skill = "explore", complete = false),
            skill = BrainFlightRecorder.SkillView("explore", outcome = "SUCCESS", detail = ""))
        val json = JsonParser.parseString(sink.lines().single()).asJsonObject
        assertEquals(7, json.get("turn").asLong)
        assertEquals(1, json.get("round").asInt)
        assertEquals("TOOL_RESULT", json.get("trigger").asString)
        assertTrue(json.get("observedState").asString.contains("motionState"))
        assertEquals("{\"mode\":\"act\",\"action\":{\"skill\":\"explore\",\"args\":{}}}", json.get("raw").asString)
        assertEquals("act", json.getAsJsonObject("decision").get("mode").asString)
        assertEquals("canonical_act", json.getAsJsonObject("decision").get("intent").asString)
        assertEquals("explore", json.getAsJsonObject("skill").get("id").asString)
        assertEquals("SUCCESS", json.getAsJsonObject("skill").get("outcome").asString)
        assertFalse(json.get("raw").isJsonNull, "the staged raw answer is on the line")
    }

    @Test fun rawIsStagedForOneRoundAndConsumed() {
        val sink = BrainFlightRecorder.MemorySink()
        val recorder = BrainFlightRecorder(sink)
        recorder.stageExchange("req", "first")
        line(recorder, round = 0)
        line(recorder, round = 1) // no stageExchange between: raw must be null
        val first = JsonParser.parseString(sink.lines()[0]).asJsonObject.get("raw")
        val second = JsonParser.parseString(sink.lines()[1]).asJsonObject.get("raw")
        assertEquals("first", first.asString)
        assertTrue(second.isJsonNull, "the second round has no staged raw")
    }

    @Test fun aNullFieldStaysNullInsteadOfBeingInvented() {
        val sink = BrainFlightRecorder.MemorySink()
        val recorder = BrainFlightRecorder(sink)
        line(recorder, trigger = "IDLE", observedState = null)
        val json = JsonParser.parseString(sink.lines().single()).asJsonObject
        assertTrue(json.get("observedState").isJsonNull)
        assertTrue(json.get("raw").isJsonNull)
        assertTrue(json.get("skill").isJsonNull)
    }

    @Test fun jsonlFileSinkAppendsAcrossReopenAndCreatesTheDirectory() {
        val dir = Files.createTempDirectory("brain-flight").toFile()
        val file = File(dir, "nested/telemetry.jsonl")
        val sink = BrainFlightRecorder.JsonlFileSink(file)
        sink.write("{\"a\":1}")
        sink.write("{\"a\":2}")
        val first = file.readLines(Charsets.UTF_8)
        assertEquals(2, first.size)
        // A fresh sink on the same file appends; it never truncates.
        BrainFlightRecorder.JsonlFileSink(file).write("{\"a\":3}")
        assertEquals(3, file.readLines(Charsets.UTF_8).size)
        file.parentFile?.delete()
        dir.delete()
    }

    @Test fun observedStateProjectionCarriesTheKeysTheProviderSends() {
        val json = JsonParser.parseString(BrainFlightRecorder.observedStateOf(WorldState())).asJsonObject
        for (key in listOf("phone", "body", "system", "safety", "perception", "attention", "emotionAndDrive", "task", "navigation")) {
            assertTrue(json.has(key), "observedState is missing $key")
        }
    }

    @Test fun environmentSwitchIsOffByDefaultAndNeedsABothValues() {
        assertNull(BrainFlightRecorderConfig.fromEnvironment(emptyMap()))
        // Truthy switch but no file path: no recorder (never write to an unspecified path).
        assertNull(BrainFlightRecorderConfig.fromEnvironment(mapOf("MIBOT_BRAIN_FLIGHT_RECORDER" to "1")))
        val recorder = assertNotNull(BrainFlightRecorderConfig.fromEnvironment(
            mapOf("MIBOT_BRAIN_FLIGHT_RECORDER" to "true", "MIBOT_BRAIN_FLIGHT_RECORDER_FILE" to "build/tmp/x.jsonl")))
        assertTrue(recorder.enabled)
    }

    @Test fun providerHookSeesTheExactPayloadAndRawAnswer() = runTest {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        val contract = ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
            read("mibot_canonical_v1.gbnf"))
        val raw = """{"mode":"act","action":{"skill":"explore","args":{}}}"""
        val captured = ArrayList<Pair<String, String>>()
        val provider = ProductBrainProvider(contract, transport = { _: String -> raw },
            onExchange = { request, answer -> captured += request to answer })
        provider.nextDecision(BrainRequest("", WorldState(), emptyList(), trigger = "IDLE"))
        val (request, answer) = captured.single()
        assertTrue(JsonParser.parseString(request).asJsonObject.getAsJsonArray("messages")
            .get(1).asJsonObject.get("content").asString.contains("\"trigger\":\"IDLE\""),
            "the hook sees the request payload, including the trigger")
        assertEquals(raw, answer, "the hook sees the model's raw answer unaltered")
    }
}
