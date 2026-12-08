package dev.mibot.core.brain

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression for GB-1: a finished plan must still be there when "再来一次" resolves it, and the Runtime
 * must really run it again.
 *
 * Ported from `NluRuntimeFlowTest.repeatAndReviseReallyRunThroughTheRuntime`, which borrowed the deleted
 * rule-NLU fixture. What that test measured was never the NLU layer: `RobotRuntime.submit()` forgot the
 * replayable plan *before* `memory.resolve(...)`, so a repeat answered "没有可安全继续…" and nothing moved.
 * The fix lives in the Runtime, on the canonical path, and the coverage has to survive the cluster's
 * removal — hence this harness: the real [ProductSequenceProvider] over the frozen contract with a fixed
 * canonical answer (the way the App composes it, same shape as `BrainToRuntimeSequenceTest` /
 * `CanonicalSequenceExecutionTest`), the real [RobotRuntime] over the software mock body. No NLU type is
 * involved.
 *
 * The evidence is the pose: the remembered plan moves 40 cm, so the first turn ends at 0.40 m and the repeat
 * must take the robot to 0.80 m. A repeat that leaves the pose at 0.40 m has replayed nothing.
 *
 * The original test also revised the plan with "慢一点" (halve 40 cm → 20 cm). That half came from the deleted
 * NLU context layer's magnitude arithmetic, not from the Runtime, and the canonical pipeline has no such
 * rewriting step — so only the repeat half is a Runtime behaviour worth porting, and it keeps the original's
 * exact numbers (0.40 m → 0.80 m).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RepeatAndReviseRuntimeTest {

    @Test fun aRepeatReallyReplaysTheRememberedPlanThroughTheRuntime() = runTest {
        val requests = AtomicInteger()
        val rig = Rig(this, canonical = """{"mode":"act","action":{"skill":"move_forward","args":{"distance_cm":40}}}""",
            requests = requests)
        try {
            // A word the deterministic rule parser does not claim, so the canonical provider is asked.
            rig.runtime.submit("往前挪一点点")!!.join()
            assertTrue(requests.get() >= 1, "the first turn asks the model at least once")
            assertEquals(0.40, rig.runtime.world.value.body.pose.xM, 0.005, "the first turn really moved 40 cm")
            rig.runtime.submit("再来一次")!!.join()
            assertEquals(0.80, rig.runtime.world.value.body.pose.xM, 0.005,
                "the repeat re-executed the remembered 40 cm plan, so the pose must advance to 0.80 m")
            assertEquals(ActionResult.SUCCESS, rig.runtime.world.value.task.lastActionResult,
                "the replayed plan must be reported as done, not swallowed as a refusal")
        } finally { rig.runtime.close() }
    }

    // ---- harness ---------------------------------------------------------------------------------

    /**
     * The producer the Runtime consumes in production: the real v1.1 provider, fixed canonical answer, and
     * one Runtime over the software mock body (mirrors `CanonicalSequenceExecutionTest.v11`).
     */
    private class Rig(scope: TestScope, canonical: String, requests: AtomicInteger? = null) {
        private val clock = { scope.testScheduler.currentTime }
        val runtime: RobotRuntime

        init {
            val transport: suspend (String) -> String = { requests?.incrementAndGet(); canonical }
            val provider: BrainProvider = ProductSequenceProvider(contract(), sequences = CanonicalSequenceContract.V11,
                name = "product-sequence-fake", transport = transport)
            val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY),
                body = BodyInfo(bodyConnected = true)))
            runtime = RobotRuntime(scope.backgroundScope, world, MockBodyService(monotonicMs = clock, isSimulated = true),
                router = BrainRouter(provider, timeoutMs = 1_000),
                voice = SilentSpeechOutput(), monotonicMs = clock)
            runtime.start()
            scope.runCurrent()
        }
    }

    private companion object {
        fun contract(): ProductBrainContract {
            fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
            return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
                read("mibot_canonical_v1.gbnf"))
        }
    }
}
