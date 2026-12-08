package dev.mibot.core.autonomy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 分层规划：云端超时/不可达 → 端侧 Qwen3-1.7B → 确定性规划器；两条模型链路都失败时
 * **不执行模型提案**。另覆盖异步不阻塞控制拍与可取消性。
 * 全部 fake transport，不接网络、不接真模型。
 */
class TieredPlannerTest {

    private class RecordingPlanner(private val proposal: PlanProposal) : Planner {
        var calls = 0
        override fun plan(snapshot: VehicleEnvironmentSnapshot, history: LoopHistory): PlanProposal {
            calls++
            return proposal
        }
    }

    private fun snapshot() = VehicleEnvironmentSnapshot(
        capturedAtMs = 0L,
        chassis = ChassisSnapshot(
            connected = true, motionState = "IDLE", armed = true, stopLatched = false,
            pose = PoseSnapshot(0.0, 0.0, 0.0, "test"),
        ),
        map = MapSnapshot(status = "MAPPING", observedPct = 12.0, pathWaypoints = 0, homeRecorded = false),
    )

    private class ScriptedSuspend(
        private val behavior: suspend (LlmPlanRequest) -> LlmTransportResult,
    ) : SuspendLlmTransport {
        var calls = 0
        override suspend fun complete(request: LlmPlanRequest): LlmTransportResult {
            calls++
            return behavior(request)
        }
    }

    private fun transport(behavior: suspend (LlmPlanRequest) -> LlmTransportResult): ScriptedSuspend =
        ScriptedSuspend(behavior)

    private fun text(value: String): suspend (LlmPlanRequest) -> LlmTransportResult = { LlmTransportResult.Text(value) }

    private fun failed(
        code: LlmFailureCode,
        detail: String = code.name,
    ): suspend (LlmPlanRequest) -> LlmTransportResult = { LlmTransportResult.Failure(code, detail) }

    private val validStop = """{"tool":"stop_motion","args":{}}"""

    private fun planner(
        cloud: SuspendLlmTransport?,
        local: SuspendLlmTransport?,
        fallback: Planner = RecordingPlanner(PlanProposal.Finish("FALLBACK")),
        config: TieredPlannerConfig = TieredPlannerConfig(),
    ) = TieredLlmPlanner(cloud, local, fallback, ActionToolRegistry.default, config)

    // ---- ② 云端降级 ----------------------------------------------------------------------

    @Test
    fun `云端超时自动降级本地且云端只试一次`() = runTest {
        // The transport would SUCCEED if it were allowed to finish. A timeout that only waits for
        // the fake to fail on its own cannot pass this: the cancelled delay never completes.
        var cloudCompleted = false
        val cloud = transport { delay(5_000); cloudCompleted = true; LlmTransportResult.Text(validStop) }
        val local = transport(text(validStop))
        val p = planner(cloud, local, config = TieredPlannerConfig(cloudAttemptTimeoutMs = 100))

        val proposal = p.propose(snapshot(), LoopHistory())
        assertFalse(cloudCompleted, "the cloud attempt must be cancelled by the timeout, not allowed to return")
        assertEquals(PlanRoute.LOCAL, p.lastRoute)
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(ActionToolRegistry.STOP, (proposal as PlanProposal.Act).call.tool)
        assertEquals(1, cloud.calls, "云端超时不重试")
        assertEquals(2, p.lastAttempts)
        assertTrue(p.lastCloudFailure!!.contains("TIMEOUT(100ms"), p.lastCloudFailure!!)
        assertNull(p.lastFailureReason)
    }

    @Test
    fun `云端不可达自动降级本地`() = runTest {
        val cloud = transport(failed(LlmFailureCode.OFFLINE, "网络不可达"))
        val local = transport(text(validStop))
        val p = planner(cloud, local)

        val proposal = p.propose(snapshot(), LoopHistory())
        assertEquals(PlanRoute.LOCAL, p.lastRoute)
        assertEquals(ActionToolRegistry.STOP, (proposal as PlanProposal.Act).call.tool)
        assertTrue(p.lastCloudFailure!!.contains("OFFLINE"), p.lastCloudFailure!!)
    }

    @Test
    fun `云端返回非法计划也降级本地`() = runTest {
        val cloud = transport(text("""{"tool":"launch_missile","args":{}}"""))
        val local = transport(text(validStop))
        val p = planner(cloud, local)

        p.propose(snapshot(), LoopHistory())
        assertEquals(PlanRoute.LOCAL, p.lastRoute)
        assertTrue(p.lastCloudFailure!!.contains("UNKNOWN_TOOL"), p.lastCloudFailure!!)
    }

    @Test
    fun `两条链路都失败时不执行并回退确定性规划器`() = runTest {
        val cloud = transport(failed(LlmFailureCode.TIMEOUT, "cloud timeout"))
        val local = transport(failed(LlmFailureCode.OFFLINE, "local unreachable"))
        val fallback = RecordingPlanner(PlanProposal.Finish("FALLBACK"))
        val p = planner(cloud, local, fallback, TieredPlannerConfig(cloudAttemptTimeoutMs = 100))

        val proposal = p.propose(snapshot(), LoopHistory())
        assertEquals(PlanRoute.DETERMINISTIC, p.lastRoute)
        assertEquals(PlanProposal.Finish("FALLBACK"), proposal, "必须返回降级规划器的提案")
        assertEquals(1, fallback.calls)
        assertTrue(p.lastFailureReason!!.contains("cloud="), p.lastFailureReason!!)
        assertTrue(p.lastFailureReason!!.contains("local="), p.lastFailureReason!!)
    }

    @Test
    fun `端侧超时也降级确定性且端侧只试一次`() = runTest {
        // Cloud is unreachable immediately; the device-side model then hangs past its own deadline.
        // The local transport would succeed if it were not really cancelled.
        var localCompleted = false
        val cloud = transport(failed(LlmFailureCode.OFFLINE, "网络不可达"))
        val local = transport { delay(5_000); localCompleted = true; LlmTransportResult.Text(validStop) }
        val fallback = RecordingPlanner(PlanProposal.Finish("FALLBACK"))
        val p = planner(cloud, local, fallback, TieredPlannerConfig(localAttemptTimeoutMs = 100))

        val proposal = p.propose(snapshot(), LoopHistory())
        assertFalse(localCompleted, "端侧超时必须真的取消在途传输")
        assertEquals(PlanRoute.DETERMINISTIC, p.lastRoute)
        assertEquals(PlanProposal.Finish("FALLBACK"), proposal)
        assertEquals(1, fallback.calls)
        assertEquals(1, local.calls, "端侧超时不重试")
        assertTrue(p.lastLocalFailure!!.contains("TIMEOUT(100ms"), p.lastLocalFailure!!)
        assertTrue(p.lastFailureReason!!.contains("local="), p.lastFailureReason!!)
    }

    @Test
    fun `端侧返回非法计划也降级确定性`() = runTest {
        val cloud = transport(failed(LlmFailureCode.OFFLINE, "网络不可达"))
        val local = transport(text("""{"tool":"launch_missile","args":{}}"""))
        val fallback = RecordingPlanner(PlanProposal.Finish("FALLBACK"))
        val p = planner(cloud, local, fallback)

        val proposal = p.propose(snapshot(), LoopHistory())
        assertEquals(PlanRoute.DETERMINISTIC, p.lastRoute)
        assertEquals(PlanProposal.Finish("FALLBACK"), proposal)
        assertEquals(1, fallback.calls)
        assertTrue(p.lastLocalFailure!!.contains("UNKNOWN_TOOL"), p.lastLocalFailure!!)
        assertTrue(p.lastFailureReason!!.contains("local="), p.lastFailureReason!!)
    }

    @Test
    fun `默认降级规划器是确定性规划器`() = runTest {
        val cloud = transport(failed(LlmFailureCode.OFFLINE))
        val local = transport(failed(LlmFailureCode.NOT_CONFIGURED))

        val proposal = TieredLlmPlanner(cloud, local).propose(snapshot(), LoopHistory())
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(
            ActionToolRegistry.START_EXPLORATION,
            (proposal as PlanProposal.Act).call.tool,
            "armed=true 且未观测完 → 确定性探索",
        )
    }

    @Test
    fun `云端瞬时失败按次数重试后成功仍用云端计划`() = runTest {
        var call = 0
        val cloud = transport {
            call++
            if (call == 1) LlmTransportResult.Failure(LlmFailureCode.TRANSPORT_ERROR, "blip")
            else LlmTransportResult.Text(validStop)
        }
        val local = transport(text(validStop))
        val p = planner(cloud, local, config = TieredPlannerConfig(cloudAttempts = 2, backoffMs = 10))

        p.propose(snapshot(), LoopHistory())
        assertEquals(PlanRoute.CLOUD, p.lastRoute)
        assertEquals(2, p.lastAttempts)
    }

    @Test
    fun `云端给出结束或拒绝时原样采用`() = runTest {
        val cloud = transport(text("""{"finish":true,"reason":"已到达"}"""))
        val p = planner(cloud, transport(text(validStop)))

        assertEquals(PlanProposal.Finish("已到达"), p.propose(snapshot(), LoopHistory()))
        assertEquals(PlanRoute.CLOUD, p.lastRoute)

        val refuseCloud = transport(text("""{"refuse":true,"reason":"地图未加载"}"""))
        val p2 = planner(refuseCloud, transport(text(validStop)))
        assertEquals(PlanProposal.Refuse("地图未加载"), p2.propose(snapshot(), LoopHistory()))
    }

    @Test
    fun `没有配置任何模型时直接走确定性`() = runTest {
        val p = planner(cloud = null, local = null)
        p.propose(snapshot(), LoopHistory())
        assertEquals(PlanRoute.DETERMINISTIC, p.lastRoute)
        assertTrue(p.lastFailureReason!!.contains("NOT_CONFIGURED"), p.lastFailureReason!!)
    }

    // ---- ① 异步不阻塞控制拍 / 可中断 ------------------------------------------------------

    @Test
    fun `慢模型推理时控制拍仍按周期推进且提交立即返回`() {
        runBlocking {
        var ticks = 0
        val ticker = launch(Dispatchers.Default) {
            repeat(10) { delay(10); ticks++ }
        }
        val slow = object : SuspendLlmTransport {
            override suspend fun complete(request: LlmPlanRequest): LlmTransportResult {
                delay(3_000) // 模拟 3 s 推理
                return LlmTransportResult.Failure(LlmFailureCode.TIMEOUT, "never")
            }
        }
        val planner = TieredLlmPlanner(
            cloud = slow,
            local = null,
            fallback = RecordingPlanner(PlanProposal.Finish("FALLBACK")),
            config = TieredPlannerConfig(cloudAttemptTimeoutMs = 10_000),
        )
        val runner = AsyncPlanRunner(planner, CoroutineScope(Dispatchers.Default))

        assertTrue(runner.submit(snapshot(), LoopHistory()))
        delay(200)

        assertTrue(ticks >= 5, "推理进行中控制拍仍按 10ms 周期推进，实际 $ticks 拍")
        assertNull(runner.lastResult, "200ms 时模型仍在推理，不应有阻塞式结果")
        assertTrue(runner.running, "规划协程仍在跑")

        runner.cancel()
        ticker.cancelAndJoin()
        runner.awaitIdle()?.join()
        }
    }

    @Test
    fun `取消在途规划会让挂起中的传输立即收到中断`() = runBlocking {
        var interrupted = false
        var delivered: PlanProposal? = null
        val entered = java.util.concurrent.CountDownLatch(1)
        val slow = object : SuspendLlmTransport {
            override suspend fun complete(request: LlmPlanRequest): LlmTransportResult {
                entered.countDown()
                try {
                    delay(3_000)
                } catch (e: CancellationException) {
                    interrupted = true
                    throw e
                }
                return LlmTransportResult.Failure(LlmFailureCode.TIMEOUT, "never")
            }
        }
        // If cancellation were swallowed as a tier failure, this fallback would answer
        // START_EXPLORATION for the armed, unexplored snapshot: the "cancel becomes exploration"
        // accident. The test must see that it is never called.
        val fallback = RecordingPlanner(
            PlanProposal.Act(ToolCall(ActionToolRegistry.START_EXPLORATION), "must not run after cancel"),
        )
        val planner = TieredLlmPlanner(slow, null, fallback)
        val runner = AsyncPlanRunner(planner, CoroutineScope(Dispatchers.Default))

        assertTrue(runner.submit(snapshot(), LoopHistory(), onResult = { delivered = it }))
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
            "the in-flight transport never started")
        val startedAt = System.nanoTime()
        assertTrue(runner.cancel())
        runner.awaitIdle()?.join()
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue(interrupted, "挂起中的传输必须收到 CancellationException")
        assertFalse(runner.running)
        assertTrue(elapsedMs < 1_000, "取消必须在毫秒级返回，实际 ${elapsedMs}ms")
        assertEquals(0, fallback.calls, "取消不得被吞成降级，更不得变成探索提案")
        assertNull(runner.lastResult)
        assertNull(delivered, "取消后不得把任何提案交给执行方；收到 $delivered")
    }

    @Test
    fun `同一时刻只跑一次规划 重复提交被拒绝`() {
        runBlocking {
        val slow = object : SuspendLlmTransport {
            override suspend fun complete(request: LlmPlanRequest): LlmTransportResult {
                delay(500)
                return LlmTransportResult.Text(validStop)
            }
        }
        val planner = TieredLlmPlanner(slow, null)
        val runner = AsyncPlanRunner(planner, CoroutineScope(Dispatchers.Default))

        assertTrue(runner.submit(snapshot(), LoopHistory()))
        assertFalse(runner.submit(snapshot(), LoopHistory()), "在途规划未结束时不排队、不叠加")
        runner.awaitIdle()?.join()
        assertTrue(runner.submit(snapshot(), LoopHistory()), "空闲后可以再次提交")
        runner.awaitIdle()?.join()
        }
    }

    @Test
    fun `Retry-After 超过上限时不再等待 直接降级`() = runTest {
        val cloud = transport { LlmTransportResult.Failure(LlmFailureCode.RATE_LIMITED, "429", 3_600_000L) }
        val local = transport(text(validStop))
        val p = planner(cloud, local, config = TieredPlannerConfig(maxRetryAfterMs = 1_000L))

        val proposal = p.propose(snapshot(), LoopHistory())
        assertEquals(PlanRoute.LOCAL, p.lastRoute)
        assertTrue(proposal is PlanProposal.Act)
        assertEquals(1, cloud.calls, "要求等待一小时：不能真的等，也不能重试，立即降级")
        assertTrue(p.lastCloudFailure!!.contains("RATE_LIMITED"), p.lastCloudFailure!!)
    }

    @Test
    fun `传输层自报 TIMEOUT 也不在云端重试`() = runTest {
        val cloud = transport(failed(LlmFailureCode.TIMEOUT, "socket timeout"))
        val local = transport(text(validStop))
        val p = planner(cloud, local, config = TieredPlannerConfig(cloudAttempts = 3))

        p.propose(snapshot(), LoopHistory())
        assertEquals(PlanRoute.LOCAL, p.lastRoute)
        assertEquals(1, cloud.calls, "TIMEOUT 已经用完这次尝试，契约要求立即降级")
    }

    @Test
    fun `并发提交只有一个被接受`() = runBlocking<Unit> {
        val slow = object : SuspendLlmTransport {
            override suspend fun complete(request: LlmPlanRequest): LlmTransportResult {
                delay(300)
                return LlmTransportResult.Text(validStop)
            }
        }
        val runner = AsyncPlanRunner(TieredLlmPlanner(slow, null), CoroutineScope(Dispatchers.Default))
        val accepted = coroutineScope {
            (1..32).map { async(Dispatchers.Default) { runner.submit(snapshot(), LoopHistory()) } }
                .map { it.await() }
        }
        assertEquals(1, accepted.count { it }, "检查与占位必须原子，否则会同时启动多次规划")
        runner.awaitIdle()?.join()
    }

    @Test
    fun `被取消的规划不会回填结果或触发回调`() = runBlocking {
        var callbacks = 0
        val slow = object : SuspendLlmTransport {
            override suspend fun complete(request: LlmPlanRequest): LlmTransportResult {
                delay(3_000)
                return LlmTransportResult.Text(validStop)
            }
        }
        val runner = AsyncPlanRunner(TieredLlmPlanner(slow, null), CoroutineScope(Dispatchers.Default))
        runner.submit(snapshot(), LoopHistory()) { callbacks++ }
        delay(50)
        assertTrue(runner.cancel())
        runner.awaitIdle()?.join()

        assertEquals(0, callbacks)
        assertNull(runner.lastResult)
    }
}
