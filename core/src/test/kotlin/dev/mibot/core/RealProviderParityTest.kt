package dev.mibot.core

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.BodyService
import dev.mibot.core.body.MockBodyService
import dev.mibot.core.brain.BrainDecision
import dev.mibot.core.brain.BrainRequest
import dev.mibot.core.brain.CanonicalSequenceContract
import dev.mibot.core.brain.ProductBrainContract
import dev.mibot.core.brain.ProductSequenceProvider
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyInfo
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.TaskPhase
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * **Parity for the last hop**: the real [ProductSequenceProvider] — its real transport decoding, its real
 * [CanonicalSequenceContract.V11] resolution — driven through the real Runtime, compared against the scripted
 * provider the wiring rehearsal used.
 *
 * The provider is the production one: its real transport decoding, its real [CanonicalSequenceContract.V11]
 * resolution and its own `nextDecision()` declaration (`intent = "canonical_sequence"`, whole `validationPlan`,
 * `complete = false`) — no wrapper, no simulated line.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RealProviderParityTest {

    private val twoSteps = """{"mode":"act","steps":[""" +
        """{"skill":"move_forward","args":{"distance_cm":30}},""" +
        """{"skill":"rotate","args":{"angle_deg":90}}]}"""
    private val rotatedFirst = """{"mode":"act","steps":[""" +
        """{"skill":"rotate","args":{"angle_deg":90}},""" +
        """{"skill":"move_forward","args":{"distance_cm":30}}]}"""
    private val oneOutOfEnvelope = """{"mode":"act","steps":[""" +
        """{"skill":"move_forward","args":{"distance_cm":30}},""" +
        """{"skill":"move_forward","args":{"distance_cm":150}}]}"""

    /**
     * Every run below must reach the Brain, not the deterministic rule grammar: `RobotRuntime` consults
     * `RuleEngine` first, and a rule hit would silently make the "real provider" claim untrue.
     */
    private fun assertReachedTheBrain(rig: Rig) =
        assertTrue(rig.ruleMatches().isEmpty(), "the rule grammar pre-empted the Brain: ${rig.ruleMatches()}")

    @Test fun theRealProtocolResolutionProducesThePlanTheRuntimeThenRuns() = runTest {
        val rig = Rig(this, twoSteps)
        try {
            // The provider's own resolution, before any Runtime involvement.
            val resolved = rig.provider.nextPlan(BrainRequest("走三十厘米再右转", simulated(), emptyList()))
            val plan = (resolved as? CanonicalSequenceContract.Resolution.Plan)?.steps
            assertEquals(listOf(Skill.Move(0.30, .15), Skill.Rotate(-PI / 2)), plan,
                "the real transport + V11 contract produce exactly the payload's steps, in order and sign")

            rig.runtime.submit("往前走一点然后转身")!!.join()
            assertReachedTheBrain(rig)
            assertEquals(listOf("step=1/2 move", "step=2/2 rotate"), rig.startedSteps())
            assertEquals(0.30, rig.runtime.body.state.value.pose.xM, 0.005)
            assertEquals(-PI / 2, rig.runtime.body.state.value.pose.headingRad, Math.toRadians(1.0))
            val task = rig.runtime.world.value.task
            assertEquals(TaskPhase.COMPLETED, task.phase)
            assertEquals(2, task.stepTotal)
            assertEquals(2, task.stepIndex)
        } finally { rig.runtime.close() }
    }

    @Test fun theRealProviderKeepsTheOrderAndTheSignOfThePayload() = runTest {
        val rig = Rig(this, rotatedFirst)
        try {
            rig.runtime.submit("先转身再往前走")!!.join()
            assertReachedTheBrain(rig)
            assertEquals(listOf("step=1/2 rotate", "step=2/2 move"), rig.startedSteps())
            // Turning first means the move goes along -y: the payload's own order, not a normalised one.
            assertEquals(0.0, rig.runtime.body.state.value.pose.xM, 0.005)
            assertEquals(-0.30, rig.runtime.body.state.value.pose.yM, 0.005)
        } finally { rig.runtime.close() }
    }

    @Test fun theRealProviderRefusesTheWholeAnswerWhenOneStepIsOutOfEnvelope() = runTest {
        val rig = Rig(this, oneOutOfEnvelope)
        try {
            val resolved = rig.provider.nextPlan(BrainRequest("走三十厘米再走一米半", simulated(), emptyList()))
            assertTrue(resolved is CanonicalSequenceContract.Resolution.Refused,
                "the V11 contract refuses the whole answer, not just the bad step: $resolved")
            // Refused before the turn has any action to declare, so nothing is executed at all.
            rig.runtime.submit("走三十厘米再走一米半")!!.join()
            assertReachedTheBrain(rig)
            assertEquals(0, rig.moves, "a refused answer never reaches the body")
            assertEquals(0.0, rig.runtime.body.state.value.pose.xM)
            assertTrue(rig.startedSteps().isEmpty(), rig.startedSteps().toString())
        } finally { rig.runtime.close() }
    }

    @Test fun aStopInTheRealPayloadTruncatesToStopAlone() = runTest {
        val payload = """{"mode":"act","steps":[""" +
            """{"skill":"move_forward","args":{"distance_cm":30}},""" +
            """{"skill":"stop","args":{}},""" +
            """{"skill":"move_forward","args":{"distance_cm":30}}]}"""
        val rig = Rig(this, payload)
        try {
            val resolved = rig.provider.nextPlan(BrainRequest("走，停，再走", simulated(), emptyList()))
            assertEquals(listOf(Skill.Stop), (resolved as CanonicalSequenceContract.Resolution.Plan).steps,
                "an emergency stop is never queued behind another step")
        } finally { rig.runtime.close() }
    }

    @Test fun theV11ContractSwitchedOffRefusesAStepsPayload() = runTest {
        // The production default: a v1-only contract must refuse anything only v1.1 can express.
        val provider = ProductSequenceProvider(contract(), { twoSteps }, sequences = CanonicalSequenceContract.DEFAULT)
        val resolved = provider.nextPlan(BrainRequest("走三十厘米再右转", simulated(), emptyList()))
        val refused = resolved as? CanonicalSequenceContract.Resolution.Refused
        assertTrue(refused != null, "a steps payload must be refused under a v1-only contract: $resolved")
        assertTrue(refused.reason.startsWith("V11_DISABLED"), refused.reason)
    }

    @Test fun theRuntimeAndTheScriptedProviderAgreeOnTheSamePlan() = runTest {
        // Parity: the plan the real provider resolves, replayed through the scripted declaration the earlier
        // rehearsal used, must land on the same absolute pose and task state. Absolute values on *both* rigs
        // matter: comparing only one rig to the other stays green when both execute nothing.
        val rig = Rig(this, twoSteps)
        val replay = Rig(this, twoSteps, scriptedPlan = listOf(Skill.Move(0.30, .15), Skill.Rotate(-PI / 2)))
        try {
            rig.runtime.submit("走三十厘米再右转")!!.join()
            assertReachedTheBrain(rig)
            replay.runtime.submit("走三十厘米再右转")!!.join()
            assertReachedTheBrain(replay)
            for ((name, r) in listOf("real" to rig, "scripted" to replay)) {
                assertEquals(0.30, r.runtime.body.state.value.pose.xM, 0.005, "$name: step 1 really moved 30 cm")
                assertEquals(-PI / 2, r.runtime.body.state.value.pose.headingRad, Math.toRadians(1.0),
                    "$name: step 2 really turned right 90°")
                assertEquals(2, r.runtime.world.value.task.stepTotal, "$name: both steps were queued")
                assertEquals(2, r.runtime.world.value.task.stepIndex, "$name: both steps ran")
                assertEquals(listOf("step=1/2 move", "step=2/2 rotate"), r.startedSteps(), name)
                assertEquals(TaskPhase.COMPLETED, r.runtime.world.value.task.phase, "$name: the task completed")
            }
            // Every nextDecision call is recorded, not just step 0: the plan is proposed once at step 0 and
            // the turn then asks exactly one "anything left?" question at step 1. A per-step re-ask would
            // show up here as 0,1,2 — the counter must not be blind to it.
            assertEquals(listOf(0, 1), rig.decisionSteps(),
                "the ordered plan is proposed once at step 0, then one completion check at step 1")
        } finally { rig.runtime.close(); replay.runtime.close() }
    }

    @Test fun stopStillCutsARealProvidersPlanAndNothingMovesAfterwards() = runTest {
        val payload = """{"mode":"act","steps":[""" +
            """{"skill":"move_forward","args":{"distance_cm":30}},""" +
            """{"skill":"rotate","args":{"angle_deg":90}},""" +
            """{"skill":"move_forward","args":{"distance_cm":30}}]}"""
        val rig = Rig(this, payload)
        try {
            val job = rig.runtime.submit("走、转、再走")!!
            advanceTimeBy(2_600); runCurrent()
            assertEquals(BodyState.ROTATING, rig.runtime.body.state.value.motionState)
            assertTrue(rig.runtime.stop(reason = "UserStop"))
            advanceTimeBy(20_000); runCurrent()
            job.join()
            assertReachedTheBrain(rig)
            assertEquals(1, rig.moves, "the third step never reached the body")
            assertEquals(0.0, rig.runtime.body.state.value.pose.yM)
            assertEquals(TaskPhase.CANCELLED, rig.runtime.world.value.task.phase)
            assertTrue(rig.runtime.world.value.safety.motionStopLatch)
        } finally { rig.runtime.close() }
    }

    // ---- harness -----------------------------------------------------------------------------------

    /**
     * The real provider with the one missing declaration added back.
     *
     * `nextPlan()` — the real transport, the real JSON, the real [CanonicalSequenceContract.V11] — decides what
     * the answer *is*; this class only turns a [CanonicalSequenceContract.Resolution.Plan] into the
     * [BrainDecision] shape the Runtime consumes. That is exactly the change the Brain side still owes, kept
     * here so the Runtime half can be proven today.
     */
    /** The scripted declaration the wiring rehearsal used, kept only for the parity comparison. */
    private class ScriptedProvider(private val plan: List<Skill>) : dev.mibot.core.brain.BrainProvider {
        override val name: String = "product-sequence-fake"
        override val modelName: String? = null
        override suspend fun infer(request: BrainRequest) =
            dev.mibot.core.brain.BrainResult("sequence", plan, confidence = 1.0)
        override suspend fun nextDecision(request: BrainRequest): BrainDecision {
            if (request.step > 0) return BrainDecision(complete = true, confidence = 1.0)
            return BrainDecision(nextAction = plan.first(), confidence = 1.0, validationPlan = plan,
                complete = false, reasonSummary = "sequence:${plan.size}", intent = "canonical_sequence")
        }
    }

    private fun simulated() = WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true))

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
            read("mibot_canonical_v1.gbnf"))
    }

    private class CountingBody(private val target: BodyService) : BodyService by target {
        var moves = 0
            private set
        override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
            moves++
            return target.move(distanceM, speedMps)
        }
    }

    private class CountingProvider(
        private val target: ProductSequenceProvider,
    ) : dev.mibot.core.brain.BrainProvider {
        /** Every `nextDecision` call's `request.step`, in call order: a re-ask is visible, not hidden. */
        private val steps = java.util.Collections.synchronizedList(mutableListOf<Int>())
        override val name: String get() = target.name
        override val modelName: String? get() = target.modelName
        override suspend fun infer(request: BrainRequest) = target.infer(request)
        override suspend fun nextDecision(request: BrainRequest): BrainDecision {
            steps += request.step
            return target.nextDecision(request)
        }

        fun decisionSteps(): List<Int> = synchronized(steps) { steps.toList() }
    }

    private class Rig(
        scope: TestScope,
        payload: String,
        scriptedPlan: List<Skill>? = null,
    ) {
        private val clock = { scope.testScheduler.currentTime }
        private val counting = CountingBody(MockBodyService(monotonicMs = clock, isSimulated = true))
        private val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val moves get() = counting.moves
        /** The real provider, whatever the Runtime was given: its `nextPlan()` is always the real path. */
        val provider: ProductSequenceProvider = ProductSequenceProvider(contractOf(), { payload }, sequences = CanonicalSequenceContract.V11)
        val runtime: RobotRuntime
        /** The instrumented provider actually wired into this runtime, or null for the scripted rig. */
        private val brain: CountingProvider?

        init {
            val world = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)))
            brain = if (scriptedPlan != null) null else CountingProvider(provider)
            val wired: dev.mibot.core.brain.BrainProvider = brain ?: ScriptedProvider(scriptedPlan!!)
            runtime = RobotRuntime(scope.backgroundScope, world, counting,
                router = dev.mibot.core.brain.BrainRouter(wired, timeoutMs = 1_000),
                voice = SilentSpeechOutput(), monotonicMs = clock)
            runtime.start()
            scope.runCurrent()
        }

        /** Every Brain `nextDecision` step the Runtime asked for, in order (0 = the proposal). */
        fun decisionSteps(): List<Int> = brain?.decisionSteps() ?: emptyList()

        fun startedSteps(): List<String?> =
            runtime.journal.events.value.filter { it.event == "TaskStepStarted" }.map { it.state }

        /**
         * The deterministic rule grammar runs *before* the Brain. If it matched, the turn never reached
         * [ProductSequenceProvider] and any "real provider" claim about this run would be false, so every
         * test here asserts an empty list.
         */
        fun ruleMatches(): List<String?> =
            runtime.journal.events.value.filter { it.event == "RuleMatched" }.map { it.state }
    }

    private companion object {
        fun contractOf(): ProductBrainContract {
            fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
            return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"),
                read("mibot_canonical_v1.gbnf"))
        }
    }
}





