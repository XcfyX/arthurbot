package dev.mibot.core

import com.google.gson.JsonParser
import dev.mibot.core.brain.*
import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AuxiliaryBrainTest {
    private fun request(id: Long = 1, step: Int = 0) = BrainRequest("你好", WorldState(), emptyList(), step = step, semanticTurnId = id)
    private fun provider(name: String, operation: suspend (BrainRequest) -> BrainDecision) = object : BrainProvider {
        override val name = name
        override val modelName = if (name == "inai-cloud") CloudModels.DEFAULT else "Qwen3-1.7B-Q4_K_M.gguf"
        override suspend fun infer(request: BrainRequest): BrainResult = error("decision only")
        override suspend fun nextDecision(request: BrainRequest) = operation(request)
    }
    private val reply = BrainDecision(complete = true, confidence = 1.0, feedback = BrainFeedback(BrainFeedbackMode.REPLY, "synthetic"))
    @Test fun onlineCallsOnceAndNeitherDuplicateTurnNorCompletionBillsAgain() = runTest {
        var cloud = 0; var local = 0
        val route = AuxiliaryBrainProvider(BrainMode.AUTO, { provider("inai-cloud") { cloud++; reply } }, { local++; error("no fallback") })
        assertEquals(reply, route.nextDecision(request()))
        assertTrue(route.nextDecision(request(step = 1)).complete)
        assertFails { route.nextDecision(request()) }
        assertEquals(1, cloud); assertEquals(0, local)
        assertEquals("inai-cloud", route.name)
    }
    @Test fun cloudErrorsFallbackExactlyOnceToRealLocalWithHonestSource() = runTest {
        for (code in listOf("HTTP_401", "HTTP_429", "HTTP_503", "INVALID_RESPONSE", "NETWORK_UNAVAILABLE")) {
            var clouds = 0; var locals = 0
            val route = AuxiliaryBrainProvider(BrainMode.AUTO, { provider("inai-cloud") { clouds++; throw CloudBrainFailure(code) } },
                { provider("local-llama") { locals++; reply } })
            assertEquals(reply, route.nextDecision(request()))
            assertEquals(1, clouds); assertEquals(1, locals)
            assertEquals("local-llama", route.name); assertEquals(code, route.status.value.fallbackReason)
        }
    }
    @Test fun cloudTimeoutFallsBackButExternalCancellationNeverDoes() = runTest {
        var locals = 0
        val route = AuxiliaryBrainProvider(BrainMode.AUTO, { provider("inai-cloud") { delay(100); reply } },
            { provider("local-llama") { locals++; reply } }, cloudTimeoutMs = 20)
        assertEquals(reply, route.nextDecision(request()))
        assertEquals("CLOUD_TIMEOUT", route.status.value.fallbackReason)
        val job = launch { route.nextDecision(request(2)) }
        runCurrent(); job.cancelAndJoin(); advanceUntilIdle()
        assertEquals(1, locals); assertEquals("CANCELLED", route.status.value.state)
    }
    @Test fun explicitModesMissingKeyAndUnavailableLocalNeverUseMock() = runTest {
        var clouds = 0
        val remote = provider("inai-cloud") { clouds++; throw CloudBrainFailure("HTTP_429") }
        val onlyCloud = AuxiliaryBrainProvider(BrainMode.CLOUD, { remote }, { error("no fallback") })
        assertFails { onlyCloud.nextDecision(request()) }
        val local = AuxiliaryBrainProvider(BrainMode.LOCAL, { remote }, { provider("local-llama") { reply } })
        assertEquals(reply, local.nextDecision(request()))
        val noKey = AuxiliaryBrainProvider(BrainMode.AUTO, { null }, { provider("local-llama") { reply } })
        assertEquals(reply, noKey.nextDecision(request()))
        assertEquals(0, noKey.status.value.cloudAttempts)
        val mock = AuxiliaryBrainProvider(BrainMode.AUTO, { null }, { MockBrainProvider() })
        assertFails { mock.nextDecision(request()) }; assertEquals("UNAVAILABLE", mock.status.value.state)
        assertEquals(1, clouds)
    }
    @Test fun contextProjectionExcludesMemoryLogsAndLocalProtocolOptions() {
        fun asset(name: String) = File("../app/src/main/assets/brain/$name").readText()
        val c = ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), asset("SKILL_SET_FROZEN.json"), asset("mibot_canonical_v1.gbnf"))
        val text = CloudCanonicalPayload.encode(c, request().copy(recentMemory = listOf("PRIVATE_MEMORY_MARKER")), CloudModels.DEFAULT)
        val payload = JsonParser.parseString(text).asJsonObject
        assertEquals(setOf("model", "messages", "stream", "max_tokens"), payload.keySet())
        assertEquals(c.prompt, payload.getAsJsonArray("messages")[0].asJsonObject.get("content").asString)
        assertFalse(text.contains("PRIVATE_MEMORY_MARKER")); assertFalse(payload.has("grammar")); assertFalse(payload.has("chat_template_kwargs"))
        assertEquals(4, CloudModels.verified.size); assertFalse("gpt-6-terra" in CloudModels.verified)
        // VC11: the whitelist is a suggestion list, not an admission gate. An unknown but well-formed
        // model ID is accepted, and only an empty/oversized/control-character one is refused.
        CloudCanonicalPayload.encode(c, request(), "vendor-x-1")
        assertFails { CloudCanonicalPayload.encode(c, request(), "") }
        assertFails { CloudCanonicalPayload.encode(c, request(), "bad\u0000model") }
    }
    @Test fun stopAndLateResponsesNeverNeedCloud() = runTest {
        var clouds = 0; var locals = 0
        val route = AuxiliaryBrainProvider(BrainMode.AUTO, { provider("inai-cloud") {
            clouds++; withContext(NonCancellable) { delay(500) }; reply
        } }, { locals++; error("cancelled must not fallback") })
        val world = WorldStateStore()
        val runtime = RobotRuntime(backgroundScope, world, MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true), BrainRouter(route, timeoutMs = 1000), monotonicMs = { testScheduler.currentTime })
        runtime.start(); runCurrent()
        // 物理 STOP 不经过模型：零云端调用、零本地回退，锁存照旧。
        // （旧的"电量/停词由规则本地回答"路径已随规则 NLU 一起删除，D-20261128-07。）
        runtime.stop()
        assertEquals(0, clouds); assertEquals(0, locals)
        assertTrue(world.value.safety.motionStopLatch)
        // 一次已经发出去的模型请求被 STOP 打断：晚到的回答不得派发任何动作。
        assertTrue(runtime.resumeMotion())
        val job = runtime.submit("请给我一个语义回答")!!; runCurrent()
        runtime.stop(); advanceTimeBy(600); runCurrent(); job.join()
        assertEquals(1, clouds); assertEquals(0, locals)
        assertNull(world.value.interaction.brainFeedback)
        assertTrue(world.value.safety.motionStopLatch)
        assertEquals(0.0, world.value.body.pose.xM)
        runtime.close()
    }
    @Test fun explicitUnsupportedObservationHasZeroCloudCalls() = runTest {
        val route = AuxiliaryBrainProvider(BrainMode.AUTO, { error("No provider selection") }, { error("No fallback") })
        val decision = route.nextDecision(request().copy(userInput = "调用 detect_person"))
        assertEquals(BrainFeedbackMode.UNSUPPORTED, decision.feedback!!.mode)
        assertEquals(0, route.status.value.cloudAttempts)
    }
}
