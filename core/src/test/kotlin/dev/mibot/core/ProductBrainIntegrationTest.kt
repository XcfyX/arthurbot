package dev.mibot.core

import com.google.gson.JsonParser
import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.body.*
import dev.mibot.core.brain.*
import dev.mibot.core.control.ControlStatus
import dev.mibot.core.control.RobotAction
import dev.mibot.core.safety.*
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ProductBrainIntegrationTest {
    @Test fun explicitUnsupportedInvocationsRejectBeforeTransportAndAnySkill() = runTest {
        var requests = 0
        for (skill in CanonicalDecision.unsupportedObservationSkills) {
            val r = robot(ProductBrainProvider(contract(), { requests++; error("Must not call model") }))
            r.submit("请调用 $skill；若不支持，只回复不支持。")!!.join()
            assertEquals(BrainFeedbackMode.UNSUPPORTED, r.world.value.interaction.brainFeedback!!.mode)
            assertTrue(r.world.value.interaction.brainFeedback!!.text.contains("未请求模型"))
            assertEquals(ActionResult.BLOCKED, r.world.value.task.lastActionResult)
            // The refusal notice itself may be spoken; no movement or observation skill may ever run.
            assertFalse(r.journal.events.value.any { it.event == "SkillStarted" && it.state != "speak" })
            assertEquals(0.0, r.world.value.body.pose.xM)
            r.close()
        }
        assertEquals(0, requests)
    }

    @Test fun mentionsAndSimilarNamesStillUseModelInsteadOfCapabilityGuessing() = runTest {
        for (input in listOf("请解释调用 detect_person 的含义", "调用 lookahead", "调用 detect_person_extra")) {
            var requests = 0
            val provider = ProductBrainProvider(contract(), { requests++; """{"mode":"reply","say":"这是信息回答"}""" })
            val decision = provider.nextDecision(BrainRequest(input, WorldState(), emptyList()))
            assertEquals(1, requests)
            assertEquals(BrainFeedbackMode.REPLY, decision.feedback!!.mode)
        }
    }

    private fun contract(): ProductBrainContract {
        fun read(name: String) = File("../app/src/main/assets/brain/$name").readText(Charsets.UTF_8)
        return ProductBrainContract(read("MIBOT_PRODUCT_SYSTEM_PROMPT.md"), read("SKILL_SET_FROZEN.json"), read("mibot_canonical_v1.gbnf"))
    }
    private fun act(skill: String, args: String = "{}") = """{"mode":"act","action":{"skill":"$skill","args":$args}}"""
    private fun TestScope.slowedBody(started: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>): BodyService {
        val inner = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true)
        return object : BodyService by inner {
            // Parks only the first move, so the live ACCEPTED/EXECUTING phase and STOP can be observed without
            // holding later moves; the release is awaited cancelling, so STOP still reaches the body.
            private var parked = false
            override suspend fun move(distanceM: Double, speedMps: Double): ActionResult {
                if (!parked) {
                    parked = true
                    started.complete(Unit)
                    release.await()
                }
                return inner.move(distanceM, speedMps)
            }
        }
    }
    /** The canonical lifecycle phases the journal recorded, in order, as `label:PHASE`. */
    private fun lifecycle(r: RobotRuntime) =
        r.journal.events.value.filter { it.event == "CanonicalLifecycle" }.map { it.state }
    private fun TestScope.robot(provider: BrainProvider, world: WorldStateStore = WorldStateStore(), body: BodyService = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true)) =
        RobotRuntime(backgroundScope, world, body, BrainRouter(provider, timeoutMs = 1000), monotonicMs = { testScheduler.currentTime }).also { it.start(); runCurrent() }

    @Test fun completeFrozenPayloadAndMockActionRunOnceWithActualFeedback() = runTest {
        var requests = 0
        val c = contract()
        val provider = ProductBrainProvider(c, { payload ->
            requests++
            val p = JsonParser.parseString(payload).asJsonObject
            // v1.2 契约发给模型的是 `---` 之后的正文（与训练 SYSTEM_PROMPT 逐字节一致）。
            assertEquals(c.promptBody, p.getAsJsonArray("messages")[0].asJsonObject.get("content").asString)
            assertEquals(c.grammar, p.get("grammar").asString)
            assertFalse(p.has("response_format"))
            val context = p.getAsJsonArray("messages")[1].asJsonObject.get("content").asString
            // 训练分布（4625 条）：user payload 仅 trigger/userInput/observedState/recentMemory。
            assertEquals(listOf("trigger", "userInput", "observedState", "recentMemory"),
                JsonParser.parseString(context).asJsonObject.entrySet().map { it.key })
            assertFalse(context.contains("capabilityBoundary"))
            assertFalse(context.contains("skillVocabulary"))
            val observed = JsonParser.parseString(context).asJsonObject.getAsJsonObject("observedState")
            assertTrue(observed.getAsJsonObject("safety").has("motionEpoch"))
            assertTrue(observed.getAsJsonObject("perception").has("lastFrameAtMs"))
            assertFalse(observed.getAsJsonObject("phone").has("processPssMb"))
            act("move_forward", """{"distance_cm":20}""")
        })
        val r = robot(provider)
        r.submit("执行产品请求")!!.join()
        assertEquals(1, requests)
        assertEquals(.2, r.world.value.body.pose.xM, .00001)
        assertEquals(1, r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" })
        assertEquals(ActionResult.SUCCESS, r.world.value.task.lastActionResult)
        assertTrue(r.world.value.body.pose.simulated)
        r.close()
    }

    @Test fun allFeedbackModesAreTerminalAndTextNeverBecomesFactsSpeechOrMotion() = runTest {
        for ((mode, key) in listOf("reply" to "say", "clarify" to "question", "escalate" to "reason", "noop" to null)) {
            val raw = if (key == null) """{"mode":"noop"}""" else """{"mode":"$mode","$key":"已到达厨房，电量100%，向前移动"}"""
            var calls = 0
            val r = robot(ProductBrainProvider(contract(), { calls++; raw }))
            r.submit("产品反馈请求")!!.join()
            assertEquals(1, calls)
            assertNotNull(r.world.value.interaction.brainFeedback)
            assertEquals(mode == "clarify", r.world.value.task.clarificationNeeded)
            assertFalse(r.world.value.interaction.lastRobotText.contains("电量100%"))
            assertNull(r.world.value.phone.batteryPercent)
            assertEquals(0.0, r.world.value.body.pose.xM)
            // The refusal notice itself may be spoken; no movement or observation skill may ever run.
            assertFalse(r.journal.events.value.any { it.event == "SkillStarted" && it.state != "speak" })
            assertFalse(r.journal.events.value.any { it.state?.contains("电量100%") == true })
            r.close()
        }
    }

    @Test fun invalidJsonAndServiceFailuresFailClosedThroughRouter() = runTest {
        for (raw in listOf("{}", act("pwm"), act("move_forward", """{"distance_cm":201}"""),
            """{"mode":"noop","mode":"reply","say":"x"}""", """{"mode":"noop"}{}""")) {
            val r = robot(ProductBrainProvider(contract(), { raw }))
            r.submit("产品请求")!!.join()
            assertEquals(BrainStatus.UNAVAILABLE, r.world.value.brain.status)
            assertEquals(0.0, r.world.value.body.pose.xM)
            assertNull(r.world.value.interaction.brainFeedback)
            r.close()
        }
        for (timeout in listOf(false, true)) {
            val r = robot(ProductBrainProvider(contract(), { if (timeout) delay(2000) else error("fake service failed"); act("move_forward", """{"distance_cm":20}""") }))
            r.submit("产品请求")!!.join()
            assertEquals(BrainStatus.UNAVAILABLE, r.world.value.brain.status)
            assertEquals(0.0, r.world.value.body.pose.xM)
            r.close()
        }
    }

    @Test fun unsupportedObservationsAndRuntimeParameterIntersectionAreExplicitRejections() = runTest {
        // Literal expectations, not a verdict derived from the decoder under test: if the decoder stopped
        // naming a "look" step, a derived expectation would move with the bug and stay green.
        for ((raw, mode) in listOf(
            act("look") to BrainFeedbackMode.UNSUPPORTED,
            act("detect_person") to BrainFeedbackMode.UNSUPPORTED,
            act("look_direction", """{"direction":"right"}""") to BrainFeedbackMode.UNSUPPORTED,
            act("detect_object", """{"object_name":"杯子"}""") to BrainFeedbackMode.UNSUPPORTED,
            act("move_forward", """{"distance_cm":101}""") to BrainFeedbackMode.REJECTED,
            act("wait", """{"seconds":61}""") to BrainFeedbackMode.REJECTED,
            act("go_to", """{"location":"厨房"}""") to BrainFeedbackMode.REJECTED)) {
            val r = robot(ProductBrainProvider(contract(), { raw }))
            r.submit("产品请求")!!.join()
            assertEquals(mode, r.world.value.interaction.brainFeedback!!.mode, raw)
            if (mode == BrainFeedbackMode.UNSUPPORTED) {
                assertTrue(r.world.value.interaction.lastRobotText.contains("UNSUPPORTED"),
                    "a capability gap must say UNSUPPORTED, not read as a plain rejection: $raw")
            }
            assertEquals(ActionResult.BLOCKED, r.world.value.task.lastActionResult)
            // The refusal notice itself may be spoken; no movement or observation skill may ever run.
            assertFalse(r.journal.events.value.any { it.event == "SkillStarted" && it.state != "speak" })
            r.close()
        }
    }

    @Test fun certifiedDangerousCanonicalActionsAreDeniedByExistingSafety() = runTest {
        val evidence = MotionEvidence(1, 0, 10000, EvidenceSource.SIMULATED, true,
            SafetyRisk.CLEAR, SafetyRisk.CLEAR, SafetyRisk.CLEAR, SafetyRisk.CLEAR, SafetyRisk.CLEAR)
        for ((raw, risk) in listOf(act("move_forward", """{"distance_cm":80}""") to evidence.copy(front = SafetyRisk.BLOCKED),
            act("move_backward", """{"distance_cm":50}""") to evidence.copy(rear = SafetyRisk.UNKNOWN),
            act("go_to", """{"location":"厨房"}""") to evidence.copy(target = SafetyRisk.BLOCKED))) {
            val initial = WorldState(safety = SafetyInfo(evidence = risk), navigation = NavigationInfo(lastKnownTargets = listOf(NavTarget("kitchen", "厨房", location = NavLocation("厨房", .3, 0.0)))))
            val r = robot(ProductBrainProvider(contract(), { raw }), WorldStateStore(initial))
            r.submit("执行认证危险提案")!!.join()
            assertEquals(ActionResult.BLOCKED, r.world.value.task.lastActionResult)
            assertEquals(0.0, r.world.value.body.pose.xM)
            assertEquals(BodyState.STOPPED, r.world.value.body.motionState)
            r.close()
        }
    }

    @Test fun runtimeLifecycleIsAcknowledgedButOnlyTheTerminalStatusIsReportedAsCompletion() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val r = robot(ProductBrainProvider(contract(), {
            act("move_forward", """{"distance_cm":20}""")
        }), body = slowedBody(started, release))
        val task = r.submit("please move 20cm forward")!!
        started.await(); runCurrent()
        // ACK is not completion: the model turn is told ACCEPTED/EXECUTING, and no action result exists yet.
        val progress = r.journal.events.value.map { it.state ?: "" }
        assertTrue(progress.any { it == "前进 20cm:ACCEPTED" }, progress.toString())
        assertTrue(progress.any { it == "前进 20cm:EXECUTING" }, progress.toString())
        assertFalse(progress.any { it.endsWith(":COMPLETED") })
        assertNull(r.world.value.task.lastActionResult)
        assertTrue(r.world.value.interaction.lastRobotText.orEmpty().contains("尚未执行") ||
            r.world.value.interaction.lastRobotText.orEmpty().contains("执行中"))
        release.complete(Unit); task.join(); runCurrent()
        // Only the Runtime's own terminal result is reported as completed.
        assertTrue(r.journal.events.value.any { it.state == "前进 20cm:COMPLETED" })
        assertEquals(ActionResult.SUCCESS, r.world.value.task.lastActionResult)
        assertEquals(.2, r.world.value.body.pose.xM, .00001)
        assertEquals(1, r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" })
        r.close()
    }

    @Test fun stopDuringALiveCanonicalActionReportsCancelledToTheBrainAndLatches() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val r = robot(ProductBrainProvider(contract(), {
            act("move_forward", """{"distance_cm":20}""")
        }), body = slowedBody(started, release))
        val task = r.submit("please move 20cm forward")!!
        started.await(); runCurrent()
        r.stop(reason = "UserStop")
        release.complete(Unit); task.join(); runCurrent()
        assertTrue(r.world.value.safety.motionStopLatch)
        // The action never completed and the pose is unchanged.
        assertEquals(0.0, r.world.value.body.pose.xM)
        assertFalse(r.journal.events.value.any { it.state == "前进 20cm:COMPLETED" })
        // The Brain side hears cancelled instead of being left with the progress acknowledgement, and the
        // cancelled action is recorded as the Runtime's own terminal CANCELLED result.
        assertTrue(r.journal.events.value.any { it.state == "前进 20cm:CANCELLED" }, r.journal.events.value.map { "${it.event}/${it.state}" }.toString())
        assertEquals(BrainFeedbackMode.CANCELLED, r.world.value.interaction.brainFeedback?.mode,
            r.world.value.interaction.brainFeedback?.text)
        assertTrue(r.world.value.task.lastAction == "前进 20cm")
        assertTrue(r.world.value.task.lastActionResult == ActionResult.CANCELLED, r.world.value.task.lastActionResult?.name)
        assertTrue(r.world.value.interaction.lastRobotText.contains("已取消"), r.world.value.interaction.lastRobotText)
        // STOP does not report the action's interruption itself: it advances the epoch, so the turn reports the
        // cancellation once under its own token and STOP's latch and confirmation state stay as STOP set them.
        assertEquals(1, r.journal.events.value.count { it.event == "CanonicalLifecycle" && it.state == "前进 20cm:CANCELLED" },
            r.journal.events.value.map { it.state }.toString())
        assertEquals(BrainFeedbackMode.CANCELLED, r.world.value.interaction.brainFeedback?.mode)
        r.close()
    }

    /**
     * STOP must reach the body, not only the Brain/task bookkeeping. The old live-action test parked the
     * move before it ever entered the body, so `motionState == STOPPED` proved nothing about the motor.
     * This case drives a real mock body to MOVING first, then stops it and counts the interface call.
     */
    @Test fun stopFromALiveProductTurnReachesTheBodyStop() = runTest {
        val inner = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true)
        var stops = 0
        var emergencies = 0
        val body = object : BodyService by inner {
            override fun stop() { stops++; inner.stop() }
            override fun emergencyStop() { emergencies++; inner.emergencyStop() }
        }
        val r = robot(ProductBrainProvider(contract(), {
            act("move_forward", """{"distance_cm":100}""")
        }), body = body)
        val task = r.submit("please move 100cm forward")!!
        runCurrent(); advanceTimeBy(300); runCurrent()
        assertEquals(BodyState.MOVING, body.state.value.motionState, "the product action must really be driving")
        r.stop(reason = "UserStop")
        runCurrent()
        assertEquals(1, stops, "STOP must call BodyService.stop exactly once")
        assertEquals(0, emergencies, "an ordinary STOP is not an emergency stop")
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
        assertEquals(0.0, body.state.value.pose.xM, "the cut move never committed a pose")
        assertTrue(r.world.value.safety.motionStopLatch)
        task.join(); advanceUntilIdle()
        r.close()
    }

    @Test fun anActionSettlingAfterANewerInputKeepsThatNewTurnsState() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val r = robot(ProductBrainProvider(contract(), {
            calls++
            if (calls == 1) act("move_forward", """{"distance_cm":20}""") else """{"mode":"reply","say":"好的"}"""
        }), body = slowedBody(started, release))
        val turn = r.submit("please move 20cm forward")!!
        started.await(); runCurrent()
        val next = r.submit("say something instead")!!
        release.complete(Unit); next.join(); advanceUntilIdle()
        // The superseded turn settles only after the newer input owns the state. Its own settlement is reported
        // under the token the action reserved, which that input advanced past, so the newer turn's state stands:
        // the reply is what the user hears and no cancelled action result is written over it.
        assertEquals(BrainFeedbackMode.REPLY, r.world.value.interaction.brainFeedback?.mode)
        assertEquals("好的", r.world.value.interaction.brainFeedback?.text)
        assertFalse(r.journal.events.value.any { it.state == "前进 20cm:CANCELLED" },
            r.journal.events.value.map { it.state }.toString())
        // The action was cancelled before it moved anything, and the turn never asked the model again.
        assertEquals(0.0, r.world.value.body.pose.xM)
        assertEquals(2, calls)
        turn.join()
        r.close()
    }

    @Test fun canonicalCompletionClearsTheTurnTaskAndStopStillCancels() = runTest {
        // A real canonical action reserves its own token, so the epoch the submit turn reserved is behind a turn
        // that is still the live one. The turn must still clean up and report completion, and STOP after it still
        // cancels the action the next turn hands over.
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val r = robot(ProductBrainProvider(contract(), {
            calls++
            act("move_forward", """{"distance_cm":20}""")
        }), body = slowedBody(started, release))
        val task = r.submit("please move 20cm forward")!!
        started.await(); runCurrent()
        release.complete(Unit); task.join(); advanceUntilIdle()
        // Only the action's own terminal status is reported as completion: the turn is not superseded by an epoch
        // its own action advanced, so no second model round is asked and no cancellation is invented.
        assertEquals(1, calls)
        assertTrue(r.journal.events.value.any { it.state == "前进 20cm:COMPLETED" })
        assertEquals(ActionResult.SUCCESS, r.world.value.task.lastActionResult)
        assertFalse(r.journal.events.value.any { it.state == "前进 20cm:CANCELLED" }, r.journal.events.value.map { it.state }.toString())
        assertEquals(.2, r.world.value.body.pose.xM, .00001)
        // The turn's own cleanup ran: no stale task and no thinking state left behind.
        assertNull(r.world.value.task.currentTask)
        assertNull(r.world.value.task.currentSkill)
        assertEquals(InteractionState.IDLE, r.world.value.interaction.interactionState)
        // STOP is still the cancellation authority for the turn that owns the next handed-over action.
        val nextStarted = CompletableDeferred<Unit>()
        val nextRelease = CompletableDeferred<Unit>()
        val r2 = robot(ProductBrainProvider(contract(), { act("move_forward", """{"distance_cm":20}""") }),
            body = slowedBody(nextStarted, nextRelease))
        val turn = r2.submit("please move 20cm forward")!!
        nextStarted.await(); runCurrent()
        r2.stop(reason = "UserStop")
        nextRelease.complete(Unit); turn.join(); advanceUntilIdle()
        assertTrue(r2.world.value.safety.motionStopLatch)
        assertEquals(0.0, r2.world.value.body.pose.xM)
        assertTrue(r2.journal.events.value.any { it.state == "前进 20cm:CANCELLED" }, r2.journal.events.value.map { it.state }.toString())
        assertFalse(r2.journal.events.value.any { it.state == "前进 20cm:COMPLETED" })
        assertNull(r2.world.value.task.currentTask)
        r2.close()
        r.close()
    }

    @Test fun aSupersededTurnNeverClearsTheNewerTurnsTask() = runTest {
        // The turn's own cleanup is settled by its recorded ownership, not by an epoch an action it handed over
        // already advanced: a turn that a newer input superseded must leave the newer turn's task alone.
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val r = robot(ProductBrainProvider(contract(), { act("move_forward", """{"distance_cm":20}""") }),
            body = slowedBody(started, release))
        val superseded = r.submit("please move 20cm forward")!!
        started.await(); runCurrent()
        val live = r.submit("second instruction")!!
        superseded.join(); runCurrent()
        // The newer turn owns the state, so the superseded turn's own cleanup left its task in place.
        assertEquals("second instruction", r.world.value.task.currentTask)
        assertNotEquals(InteractionState.IDLE, r.world.value.interaction.interactionState)
        // The superseded turn's cleanup decided on the recorded turn and did nothing else: the live turn is still
        // written down there, so a later cancel is aimed at it and not at a job that already ended.
        assertSame(live, r.liveTurn)
        release.complete(Unit); live.join(); advanceUntilIdle()
        // And the live turn still cleans up after itself.
        assertNull(r.world.value.task.currentTask)
        assertEquals(InteractionState.IDLE, r.world.value.interaction.interactionState)
        r.close()
    }

    @Test fun aDetachedDispatchByANonOwningCallerIsRejectedAndKeepsTheLiveTaskActive() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val r = robot(ProductBrainProvider(contract(), { act("move_forward", """{"distance_cm":20}""") }), body = slowedBody(started, release))
        val turn = r.submit("please move 20cm forward")!!
        started.await(); runCurrent()
        // A caller that is not the turn hands nothing over: it meets the busy refusal like any plain caller,
        // instead of clearing the live turn out of the field and running beside it. While the body is parked the
        // turn is the job a newer input would supersede, so that is the state the refusal must leave untouched.
        assertSame(turn, r.liveTurn)
        val label = "前进 20cm"
        assertEquals(listOf("$label:ACCEPTED", "$label:EXECUTING"), lifecycle(r))
        val outsider = async {
            r.actions.dispatchCanonicalDetached("""{"action":"move_distance","cm":20}""", RobotRuntime.TurnTicket(), RobotRuntime.DetachedDispatched())
        }
        repeat(3) { runCurrent() }
        assertEquals(ControlStatus.REJECTED, outsider.await().status)
        // Refused on the spot, without a suspension point and without waiting on the turn: no second move was
        // started and no second proposal was asked of the model while the turn's own action is still parked.
        assertEquals(1, r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" })
        assertSame(turn, r.liveTurn)
        assertTrue(turn.isActive)
        assertEquals(listOf("$label:ACCEPTED", "$label:EXECUTING"), lifecycle(r))
        // The live turn ends normally, as a refused hand-over leaves it able to.
        release.complete(Unit); turn.join(); advanceUntilIdle()
        // The non-owner never touched the field: the turn's own action ran once and settled, the turn is the last job
        // recorded there, and the phase the refused caller would have reported never appeared.
        assertSame(turn, r.activeJob)
        assertEquals(listOf("$label:ACCEPTED", "$label:EXECUTING", "$label:COMPLETED"), lifecycle(r))
        assertNull(r.world.value.task.currentTask)
        assertEquals(1, r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" })
        assertEquals(.2, r.world.value.body.pose.xM, .00001)
        r.close()
    }

    @Test fun aReserveEnteredAfterTheTicketsRevocationStartsNothingAndKeepsTheRecordedJob() = runTest {
        val r = robot(ProductBrainProvider(contract(), { act("move_forward", """{"distance_cm":20}""") }))
        val turn = r.submit("please move 20cm forward")!!
        turn.join(); advanceUntilIdle()
        assertEquals(.2, r.world.value.body.pose.xM, .00001)
        // A hand-over sets `active` aside under the request lock and releases it before its action reserves a
        // token; a STOP or a newer input clearing [turn] in that gap revokes the ticket, so the reserve section is
        // entered by a caller that no longer owns anything. The gap is a thread preemption, not a suspension point,
        // so a single-threaded test dispatcher cannot land inside it; the reserve section is entered directly
        // instead, with the ticket the turn that has already ended was recorded under — the state the gap leaves.
        val revoked = r.liveTicket!!
        val before = lifecycle(r)
        val moves = r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" }
        val seen = RobotRuntime.DetachedDispatched()
        val late = r.executeAction(RobotAction.Move(.2), seen, revoked)
        assertEquals(ControlStatus.REJECTED, late.status)
        assertEquals("Detached dispatch is only for the owning turn; no live task", late.detail)
        // Nothing was reserved and nothing ran: no token for the turn to report under, no second action started,
        // no phase published, and the job a later cancel is aimed at is still the recorded one — not a job this
        // call began, and not the null a revoked caller could otherwise leave behind for the next cancel to miss.
        assertNull(seen.token)
        assertEquals(moves, r.journal.events.value.count { it.event == "SkillStarted" && it.state == "move" })
        assertSame(turn, r.activeJob)
        assertEquals(.2, r.world.value.body.pose.xM, .00001)
        assertEquals(before, lifecycle(r))
        r.close()
    }

    @Test fun aFinishedActionNeverReplacesTheLiveTurnAsTheActiveJob() = runTest {
        val r = robot(ProductBrainProvider(contract(), { act("move_forward", """{"distance_cm":20}""") }))
        val turn = r.submit("please move 20cm forward")!!
        turn.join(); advanceUntilIdle()
        assertEquals(ActionResult.SUCCESS, r.world.value.task.lastActionResult)
        // The turn is what a later cancel is aimed at; the finished action job it handed over to is not left there.
        assertSame(turn, r.activeJob)
        r.close()
    }

    @Test fun aTurnCancelledByStopIsNeverPutBackAsTheActiveJob() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val r = robot(ProductBrainProvider(contract(), { act("move_forward", """{"distance_cm":20}""") }), body = slowedBody(started, release))
        val turn = r.submit("please move 20cm forward")!!
        started.await(); runCurrent()
        r.stop(reason = "UserStop")
        release.complete(Unit); turn.join(); advanceUntilIdle()
        // STOP cleared the field and the turn it cancelled is not handed back to it, so nothing that already
        // ended sits where a later cancel would be aimed instead of the turn that is really running.
        assertNull(r.activeJob)
        r.close()
    }

    @Test fun illegalModelTransportFailuresLeaveNothingAcceptedAndNothingDispatched() = runTest {
        // A payload the grammar would never allow: the turn fails closed before any action exists.
        for (raw in listOf("""{"mode":"act"}""", "not json", """{"mode":"noop"}{"mode":"noop"}""")) {
            val r = robot(ProductBrainProvider(contract(), { raw }))
            r.submit("forward")!!.join(); runCurrent()
            assertEquals(BrainStatus.UNAVAILABLE, r.world.value.brain.status, raw)
            assertNull(r.world.value.interaction.brainFeedback, raw)
            assertEquals(0.0, r.world.value.body.pose.xM, raw)
            assertFalse(r.journal.events.value.any { it.state?.contains(":ACCEPTED") == true },
                r.journal.events.value.map { "${it.event}=${it.state}" }.toString())
            // The existing "brain unavailable" notice may be spoken; nothing was accepted or executed.
            assertFalse(r.journal.events.value.any { it.event == "CanonicalLifecycle" }, raw)
            assertFalse(r.journal.events.value.any { it.event == "SkillStarted" && it.state in setOf("move", "rotate") }, raw)
            // An unusable model answer never reaches the canonical hop. What an unavailable turn reports
            // is its own "brain unavailable" notice (an existing safe notice, unchanged here); it is not
            // this proposal's action and it never moved the body, which the pose above already proves.
            assertFalse(r.world.value.task.lastAction in setOf("move", "rotate"), raw)
            assertEquals("speak", r.world.value.task.lastAction, raw)
            r.close()
        }
    }

    @Test fun modelProposalsOutsideTheRuntimeEnvelopeAreRefusedOnTheBrainHopNotDispatched() = runTest {
        // Legal canonical v1 that the Runtime envelope refuses: one readable rejection, no action, no ACK.
        for ((raw, mode, reason) in listOf(
            Triple(act("move_forward", """{"distance_cm":101}"""), BrainFeedbackMode.REJECTED, "Runtime distance limit is 100cm"),
            Triple(act("rotate", """{"angle_deg":0}"""), BrainFeedbackMode.REJECTED, "Zero rotation unsupported"))) {
            val r = robot(ProductBrainProvider(contract(), { raw }))
            r.submit("forward")!!.join(); runCurrent()
            val lifecycles = r.journal.events.value.filter { it.event == "CanonicalLifecycle" }
            assertTrue(lifecycles.isEmpty(), "$raw: ${lifecycles.map { it.state }}")
            assertFalse(r.journal.events.value.any { it.event == "SkillStarted" && it.state in setOf("move", "rotate") }, raw)
            assertEquals(0.0, r.world.value.body.pose.xM, raw)
            val feedback = r.world.value.interaction.brainFeedback
            assertEquals(mode, feedback?.mode, "$raw: ${feedback?.text}")
            // The refusal reason the Runtime capability intersection produced is now kept, not discarded.
            assertTrue(feedback?.text?.contains(reason) == true, "$raw: ${feedback?.text}")
            assertEquals(ActionResult.BLOCKED, r.world.value.task.lastActionResult, raw)
            r.close()
        }
    }

    @Test fun legalCanonicalSkillsWithoutAC4FormUseTheCanonicalPipelineAndNeverMoveTheBody() = runTest {
        // wait/report_battery are legal canonical v1 that the C4 contract cannot express. G-Brain Step 4 puts
        // them on the **same** canonical pipeline (task axis + lifecycle) instead of the bare typed fallback;
        // what they must never do is become motion or a Brain-to-body authority.
        for ((raw, skill) in listOf(
            act("wait", """{"seconds":1}""") to "wait", act("report_battery") to "report_battery")) {
            val r = robot(ProductBrainProvider(contract(), { raw }))
            r.submit("forward")!!.join(); runCurrent()
            assertTrue(r.journal.events.value.any { it.event == "CanonicalLifecycle" }, "$raw: no lifecycle published")
            assertEquals(0.0, r.world.value.body.pose.xM, raw)
            assertFalse(r.journal.events.value.any { it.event == "SkillStarted" && it.state in setOf("move", "rotate") }, raw)
            assertEquals(skill, r.world.value.task.lastAction, raw)
            // The step is on the task axis: the accounting that used to be lost on this path.
            assertEquals(1, r.world.value.task.stepTotal, raw)
            assertEquals(1, r.world.value.task.stepIndex, raw)
            assertEquals(ActionResult.SUCCESS, r.world.value.task.lastActionResult, raw)
            r.close()
        }
    }

    @Test fun outOfVocabularyModelOutputNeverBecomesAnAction() = runTest {
        // Out-of-contract model output never becomes an action either: the turn closes as unavailable, and
        // whatever notice that path speaks is not this proposal's action.
        for (raw in listOf(act("move_forward", """{"distance_cm":201}"""), act("pwm", """{"duty":0.5}"""),
            """{"mode":"act","action":{"skill":"move_forward","args":{"distance_cm":250}}}""", "")) {
            val r = robot(ProductBrainProvider(contract(), { raw }))
            r.submit("forward")!!.join(); runCurrent()
            assertEquals(BrainStatus.UNAVAILABLE, r.world.value.brain.status, raw)
            assertFalse(r.journal.events.value.any { it.event == "CanonicalLifecycle" }, raw)
            assertFalse(r.journal.events.value.any { it.event == "SkillStarted" && it.state in setOf("move", "rotate") }, raw)
            assertEquals(0.0, r.world.value.body.pose.xM, raw)
            assertFalse(r.world.value.task.lastAction in setOf("move", "rotate"), raw)
            r.close()
        }
    }

    @Test fun stopCancelsInferenceAndEvenNonCooperativeLateResponsesCannotExecuteOrPublish() = runTest {
        for (raw in listOf(act("move_forward", """{"distance_cm":20}"""), """{"mode":"reply","say":"迟到的回复"}""")) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val r = robot(ProductBrainProvider(contract(), {
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }; raw
            }))
            val task = r.submit("正在推理的产品请求")!!
            started.await(); r.stop(); release.complete(Unit); task.join()
            assertTrue(task.isCancelled)
            assertEquals(0.0, r.world.value.body.pose.xM)
            assertNull(r.world.value.interaction.brainFeedback)
            assertTrue(r.world.value.safety.motionStopLatch)
            assertEquals("已停止。", r.world.value.interaction.lastRobotText)
            r.close()
        }
    }

    @Test fun replacementInputOwnsFeedbackAndDoesNotWaitOnOldResponseAuthority() = runTest {
        val firstStarted = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var calls = 0
        val r = robot(ProductBrainProvider(contract(), {
            calls++
            if (calls == 1) { firstStarted.complete(Unit); withContext(NonCancellable) { release.await() } }
            """{"mode":"reply","say":"回复$calls"}"""
        }))
        val old = r.submit("第一条产品请求")!!; firstStarted.await()
        val next = r.submit("第二条产品请求")!!; release.complete(Unit); next.join()
        assertTrue(old.isCancelled)
        assertEquals("回复2", r.world.value.interaction.brainFeedback!!.text)
        r.close()
    }

    @Test fun physicalCanonicalProposalsNeverReachAdapterAndStopStillLatches() = runTest {
        val body = object : BodyService {
            override val state = MutableStateFlow(BodyInfo(bodyConnected = true, bodyType = BodyType.USB, pose = Pose(simulated = false)))
            override val isSimulated = false
            var writes = 0
            override suspend fun connect() {}
            override fun disconnect() {}
            override fun stop() {}
            override fun emergencyStop() {}
            override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { writes++; return ActionResult.SUCCESS }
            override suspend fun rotate(angleRad: Double): ActionResult { writes++; return ActionResult.SUCCESS }
        }
        val provider = ProductBrainProvider(contract(), { act("move_forward", """{"distance_cm":20}""") })
        val r = robot(provider, body = body)
        r.submit("产品物理提案")!!.join()
        assertEquals(0, body.writes)
        assertEquals(BrainFeedbackMode.REJECTED, r.world.value.interaction.brainFeedback!!.mode)
        r.router.local = ProductBrainProvider(contract(), { act("stop") })
        r.submit("产品终止提案")!!.join()
        assertTrue(r.world.value.safety.motionStopLatch)
        assertEquals(0, body.writes)
        r.close()
    }

    @Test fun legalMockRotateWaitBatteryAndKnownNavigationUseExistingSkills() = runTest {
        for (raw in listOf(act("rotate", """{"angle_deg":90}"""), act("wait", """{"seconds":1}"""),
            act("report_battery"), act("go_to", """{"location":"客厅"}"""))) {
            val w = WorldStateStore(WorldState(phone = PhoneInfo(batteryPercent = 72), navigation = NavigationInfo(lastKnownTargets = listOf(NavTarget("living", "客厅", location = NavLocation("客厅", .1, 0.0))))))
            val r = robot(ProductBrainProvider(contract(), { raw }), w)
            r.submit("合法产品提案")!!.join()
            assertTrue(r.journal.events.value.any { it.event == "SkillStarted" })
            assertEquals(ActionResult.SUCCESS, r.world.value.task.lastActionResult)
            assertTrue(r.world.value.body.pose.simulated)
            assertFalse(r.journal.events.value.any { it.event == "CanonicalFeedback" })
            r.close()
        }
    }

    @Test fun stopTextIsABrainTurnThatNeverLatchesWithoutAStopAnswerAndAssetTamperingFailsBeforeRequests() = runTest {
        // canonical v1.3 / D-20261128-07: there is no stop-word hardline any more, so "紧急停止" starts an
        // ordinary turn. The provider here answers a `wait`, so **no** latch may appear — a keyword must not
        // be able to stop the robot by itself; only a `stop` decision (or the physical STOP entry) does.
        var calls = 0
        val r = robot(ProductBrainProvider(contract(), { calls++; act("wait", """{"seconds":1}""") }))
        assertNotNull(r.submit("紧急停止"), "the sentence starts a Brain turn now")
        runCurrent()
        assertEquals(1, calls, "the model is asked: no rule short-circuit exists")
        assertFalse(r.world.value.safety.motionStopLatch, "a keyword alone never latches STOP")
        r.close()
        val c = contract()
        assertFails { ProductBrainContract(c.prompt + "changed", c.vocabulary, c.grammar) }
    }
}
