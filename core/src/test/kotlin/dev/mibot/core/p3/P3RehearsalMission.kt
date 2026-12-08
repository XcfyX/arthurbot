package dev.mibot.core.p3

import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.control.ControlResult
import dev.mibot.core.control.ControlStatus
import dev.mibot.core.control.RobotAction
import dev.mibot.core.motion.CountGoalBodyService
import dev.mibot.core.motion.CountGoalEndpoint
import dev.mibot.core.motion.CountGoalIdentity
import dev.mibot.core.motion.DistanceCounts
import dev.mibot.core.motion.MotionSource
import dev.mibot.core.motion.MotionTaskOutcome
import dev.mibot.core.motion.MotionTaskState
import dev.mibot.core.motion.SimulatedCountGoalEndpoint
import dev.mibot.core.motion.StopPhase
import dev.mibot.core.state.*
import dev.mibot.core.voice.SilentSpeechOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs

/**
 * The four P3 demos, driven end to end through the **existing** Runtime stack.
 *
 * Every demo is a sequence of ordinary typed actions on `RobotRuntime.actions.dispatch`
 * ([RobotAction.Move] / [RobotAction.Turn] / [RobotAction.Stop]). The Runtime drives a
 * [CountGoalBodyService], which drives a [SimulatedCountGoalEndpoint]. Nothing here is a second
 * executor, a motor model or a fake body: what a demo adds is only the operator's part — press STOP
 * once the body has really reported progress, or drop the link mid-goal — and a [Snapshot] of what the
 * Runtime published afterwards.
 *
 * Shared by the CLI rehearsal (`:core:p3E2e`) and the regression suite, so both judge the same run.
 */
object P3Demos {

    @Suppress("DEPRECATION")
    const val FORWARD_M = 0.20
    @Suppress("DEPRECATION")
    const val TURN_RAD = PI / 2

    /** Demo 3 commands 0.9 m and is stopped once the body has reported movement. */
    const val STOP_MISSION_M = 0.9

    /** How long the rig waits for `RobotRuntime.start()` before a demo proceeds anyway. */
    const val START_WAIT_MS = 5_000L

    /** Speed for both mid-goal demos: slow enough that the fault lands well inside the run. */
    const val MISSION_SPEED_MPS = 0.08

    /**
     * How long the runner waits for one demo before reporting it NOT_RUN. A healthy demo finishes in
     * a couple of hundred milliseconds; this is a liveness guard for the CLI, not a criterion.
     */
    const val RUNNER_TIMEOUT_MS = 30_000L

    /** Longest a demo waits for the body to report progress before pressing STOP / cutting the link. */
    const val PROGRESS_WAIT_MS = 20_000L

    /** How long a mission waits for its dispatch to return before it reports an unfinished run. */
    const val DEMO_DEADLINE_MS = 20_000L

    /** How often the rehearsal looks at the frames the endpoint received. */
    const val POLL_MS = 10L

    /** How often the modelled watchdog re-checks the lease while the link is down. */
    const val WATCHDOG_TICK_MS = 5L

    enum class Kind { FORWARD, TURN, STOP, FEEDBACK_LOSS }

    /** How the modelled body behaves. A fault is announced in the demo's own line, never hidden. */
    enum class Setup { HEALTHY, SILENT }

    data class Demo(val id: Int, val title: String, val kind: Kind, val setup: Setup = Setup.HEALTHY)

    val ALL = listOf(
        Demo(1, "向前走 20 厘米", Kind.FORWARD),
        Demo(2, "向左转 90 度", Kind.TURN),
        Demo(3, "执行中途 STOP", Kind.STOP),
        Demo(4, "反馈中断 → 必须判为失败", Kind.FEEDBACK_LOSS, Setup.SILENT),
    )

    /**
     * One `GOALSTATUS` frame from the endpoint, read at a chosen moment: the modelled motor as the
     * firmware would report it.
     *
     * [state] and [reason] are the endpoint's own words; [outputHalted] is the judgement that matters
     * after an interruption — the firmware answers `LEASE_LAPSED` once the bodies are cut, and keeps
     * answering `ACCEPTED`/`SETTLING`/`RUNNING` while they are still driven. [travelM] is the same
     * projected distance the pre-interruption sample uses, so the two can be compared on one scale.
     */
    data class MotorSample(val state: String, val reason: String, val travelM: Double?) {
        val outputHalted: Boolean get() = reason == "LEASE_LAPSED" || state == "IDLE"

        val evidence: String get() = buildString {
            append(state).append('/').append(reason)
            if (reason == "LEASE_LAPSED") append("（输出已切断）") else append("（输出未切断）")
            travelM?.let { append("，进度 ").append("%.3f m".format(abs(it))) }
        }
    }

    /**
     * Everything a judge may look at, read **after** the mission ended.
     *
     * The body's final state is read at that point on purpose: `CountGoalBodyService` publishes
     * `STOPPED` when the goal finishes, so a body that is still `MOVING` after the action returned did
     * not actually stop.
     */
    data class Snapshot(
        /** The action's own status name, or null when it never returned before the deadline. */
        val result: String?,
        val detail: String?,
        val simulated: Boolean?,
        val poseBeforeM: Double,
        /**
         * The pose at the instant STOP was requested / the link was cut, read before the fault is
         * issued. Null when the demo never reached that point.
         */
        val poseAtInterruptM: Double?,
        val poseAfterM: Double,
        val headingBeforeRad: Double,
        val headingAtInterruptRad: Double?,
        val headingAfterRad: Double,
        val bodyState: String,
        val source: String,
        val taskState: String?,
        val taskDetail: String?,
        val stopPhase: String?,
        /** True when the Runtime saw the STOP and cut its own task before the move returned. */
        val runtimeCancelledMove: Boolean,
        /** Action results the Runtime recorded *after* the STOP request. */
        val resultsAfterStopRequest: Int,
        /** The endpoint's go-ahead counter advanced after the STOP request. */
        val stopCounterAdvancedAfterStop: Boolean?,
        /** Goals that went on the wire after the STOP request — must be zero. */
        val goalsSentAfterStop: Int,
        /** True when the demo ran to its own end before the caller's deadline. */
        val completed: Boolean,
        val elapsedMs: Long,
        /** Why the demo could not run at all, or null when its own steps all happened. */
        val unfinishedReason: String? = null,
        /**
         * How far the modelled motor had already travelled when the interruption landed, read at the
         * endpoint **before** the request went out.
         *
         * This is the "it was really moving" half of the interruption criteria: the published pose
         * cannot supply it, because [CountGoalBodyService] writes a new pose only when a goal
         * completes, and a goal stopped or lost mid-way never completes. Null when the demo never
         * reached the interruption point or the endpoint reported no bound goal.
         */
        val motorAtInterruptM: Double? = null,
        /**
         * What the endpoint reported about the modelled motor **after** the interruption, read once
         * the fault has taken effect. Null when the demo never reached the interruption point, or when
         * the endpoint did not answer the probe.
         *
         * This is one half of the interruption criteria: its [MotorSample.outputHalted] says the
         * modelled firmware declares the output cut, and its travel must have frozen there — the
         * endpoint stops integrating once the wheels are cut, so a travel that kept growing after the
         * request is the signature of a body that did **not** stop.
         */
        val motorAfterInterrupt: MotorSample? = null,
        /**
         * For demo 3: how many `GOALSTATUS` reads the Runtime issued after the STOP request. Any count
         * above zero means the cancelled run is still polling the endpoint, so it is still supervised
         * and its later output is still watched.
         */
        val stopGoalStatusReadsAfterRequest: Int? = null,
        /**
         * How many times the modelled firmware's own lease watchdog cut the output, without the rehearsal
         * calling `stop()`. Demo 4 requires this to be non-zero so "the link went silent" is not passed by
         * a manual STOP standing in for the TTL cut.
         */
        val firmwareTtlCuts: Int = 0,
    ) {
        val bodyStopped: Boolean get() = bodyState == BodyState.STOPPED.name

        /**
         * The pose did not change after the interruption point by more than [HELD_TOLERANCE_M]. False
         * when the demo never got there. The same tolerance as the motor half on purpose: a body that
         * jitters by less than the resolution the hold is judged at has not moved, and the two halves of
         * one criterion must not disagree about what counts as motion. Heading is exact — a rotation
         * cannot be hidden by a position tolerance.
         */
        val poseUnchangedAfterInterrupt: Boolean
            get() {
                val at = poseAtInterruptM ?: return false
                val heading = headingAtInterruptRad ?: return false
                return abs(poseAfterM - at) <= HELD_TOLERANCE_M && abs(headingAfterRad - heading) < 1e-9
            }

        /**
         * The robot had really moved before the interruption point — the endpoint had driven the motor,
         * or the body published a pose change. Without this, "nothing moved after the request" would be
         * satisfied by a run that never started, so it is part of the criterion, not decoration.
         */
        val progressedBeforeInterrupt: Boolean
            get() {
                val motor = motorAtInterruptM
                if (motor != null && abs(motor) > HELD_TOLERANCE_M) return true
                val at = poseAtInterruptM ?: return false
                val heading = headingAtInterruptRad ?: return false
                return abs(at - poseBeforeM) > 1e-9 || abs(heading - headingBeforeRad) > 1e-9
            }

        /** The same judgement under the demo-4 wording ("断链"). */
        val faultHonoured: Boolean get() = heldAfterInterrupt

        /** [notHeldReason] under the demo-4 wording ("断链"). */
        fun faultNotHonouredReason(what: String = "断链"): String = notHeldReason(what)

        /** How far the robot ran on after the interruption point; null when it never got there. */
        val displacementAfterInterruptM: Double?
            get() = poseAtInterruptM?.let { poseAfterM - it }

        /**
         * The fault was really honoured: nothing kept driving after the interruption point. This — not
         * the run's total displacement, which a deliberate mid-goal interruption always leaves positive —
         * is what proves it.
         *
         * Everything but the last term is judged from [motorAfterInterrupt], the endpoint's own
         * post-interrupt frame:
         *
         * - [motorOutputHaltedM]: the endpoint declares the output stopped (`LEASE_LAPSED` / `IDLE`);
         * - [motorTravelFrozenM]: a second, independent observation of the same cut — where the wheels
         *   came to rest. The endpoint freezes its travel at the instant output stops, so a post-request
         *   frame that agrees with the pre-request sample within [HELD_TOLERANCE_M] is positive evidence
         *   the motor is not still integrating; a frame that has run on past it fails.
         * - [poseWithinToleranceAfterInterrupt]: the published pose did not move either. Secondary —
         *   the body only publishes a pose when a goal completes — but cheap and it catches a run that
         *   went round the endpoint.
         *
         * A link that went silent is not success either: an interruption nobody measured proves
         * nothing, so a missing post-interrupt frame fails, and so does a frame with no travel in it.
         */
        val heldAfterInterrupt: Boolean
            get() = motorOutputHaltedM && motorTravelFrozenM && poseWithinToleranceAfterInterrupt

        /** The endpoint's post-interrupt frame exists and says its output has been cut. */
        val motorOutputHaltedM: Boolean
            get() = motorAfterInterrupt?.outputHalted == true

        /**
         * The endpoint's recorded travel is where it was when the interruption landed: the
         * pre-interrupt sample and the post-interrupt frame agree within [HELD_TOLERANCE_M].
         *
         * Two-sided on purpose. The endpoint freezes its travel the instant output is cut, so a
         * tolerance either way catches both a travel that reset *and* one that kept integrating after
         * the request — the latter is the failure a growing `progress` would otherwise hide. False when
         * either sample is missing: an unmeasured travel is not a frozen one.
         */
        val motorTravelFrozenM: Boolean
            get() {
                val before = motorAtInterruptM ?: return false
                val after = motorAfterInterrupt?.travelM ?: return false
                return abs(abs(after) - abs(before)) <= HELD_TOLERANCE_M
            }

        /**
         * Why [heldAfterInterrupt] failed, naming the channel that gave it away: a pose that moved, a
         * missing post-interruption endpoint frame, an endpoint still reporting motor output, or an
         * endpoint travel that no longer matches the pre-interrupt sample.
         */
        fun notHeldReason(what: String = "中断"): String {
            val motor = motorAfterInterrupt
            return when {
                !poseWithinToleranceAfterInterrupt -> "${what} 后机体仍在动（请求后位姿变化）"
                motor == null -> "${what} 后端点输出未测量，无法证明电机已被切断"
                !motor.outputHalted ->
                    "${what} 后端点仍报 ${motor.state}/${motor.reason}，端点输出未切断（进度仍随墙钟增长）"
                else -> "${what} 后端点行程未冻结，与请求前不一致（请求前 ${
                    motorAtInterruptM?.let { "%.3f m".format(abs(it)) } ?: "未知"}，请求后 ${
                    motor.travelM?.let { "%.3f m".format(abs(it)) } ?: "未知"}），端点仍在积分行程"
            }
        }

        /** [poseUnchangedAfterInterrupt] without its exact requirement on the position half. */
        private val poseWithinToleranceAfterInterrupt: Boolean
            get() {
                val at = poseAtInterruptM ?: return false
                val heading = headingAtInterruptRad ?: return false
                return abs(poseAfterM - at) <= HELD_TOLERANCE_M && abs(headingAfterRad - heading) < 1e-9
            }

        val turnedLeft: Boolean get() = headingAfterRad - headingBeforeRad in 0.0..PI
    }

    // ---- verdicts ---------------------------------------------------------

    enum class Verdict { PASS, FAIL, NOT_RUN }

    data class Report(
        val demo: Demo,
        val verdict: Verdict,
        val detail: String,
    ) {
        fun line(): String = "演示 ${demo.id}「${demo.title}」：${verdict.name} — $detail"
    }

    /** Motor travel this small is not evidence that the robot moved (mm-scale noise). */
    const val HELD_TOLERANCE_M = 0.002

    /** Forward tolerance: 20 cm ± 5 mm. */
    const val FORWARD_TOLERANCE_M = 0.005

    /** Turn tolerance: 90° ± 1°. */
    val TURN_TOLERANCE_RAD = Math.toRadians(1.0)

    /**
     * Demo 1. PASS needs a verified completion that moved the robot 20 cm ± 5 mm.
     *
     * A REJECTED / INVALID action is a FAIL: the Runtime refused a command it should have executed.
     * A run that never returned is NOT_RUN — waiting is not a verdict.
     */
    fun judgeForward(s: Snapshot): Report {
        val demo = ALL[0]
        if (!s.completed) return Report(demo, Verdict.NOT_RUN, "动作在 ${DEMO_DEADLINE_MS} ms 内没有返回，未到终态")
        val r = s.result.orEmpty()
        val moved = s.poseAfterM - s.poseBeforeM
        val evidence = "位移 %.3f m（x %.3f，y %.3f），任务态 ${s.taskState}，机体 ${s.bodyState}".format(
            moved, s.poseAfterM, s.poseAfterM - s.poseBeforeM)
        return when {
            r == "SUCCESS" && abs(moved - FORWARD_M) <= FORWARD_TOLERANCE_M &&
                s.taskState == MotionTaskState.COMPLETED.name && s.bodyStopped ->
                Report(demo, Verdict.PASS, "目标完成：$evidence；来源 ${s.source}。软件仿真，非实测")
            r == "SUCCESS" && !s.bodyStopped ->
                Report(demo, Verdict.FAIL, "报 SUCCESS 但机体仍在 ${s.bodyState}，不得宣称完成：$evidence")
            r == "SUCCESS" -> Report(demo, Verdict.FAIL, "报 SUCCESS 但没有 20 cm 完成证据：$evidence")
            else -> Report(demo, Verdict.FAIL, "动作结果 $r（${s.detail}），未完成前进 20 cm：$evidence")
        }
    }

    /** Demo 2. PASS needs a verified left turn of 90° ± 1°. */
    fun judgeTurn(s: Snapshot): Report {
        val demo = ALL[1]
        if (!s.completed) return Report(demo, Verdict.NOT_RUN, "动作在 ${DEMO_DEADLINE_MS} ms 内没有返回，未到终态")
        val r = s.result.orEmpty()
        val delta = s.headingAfterRad - s.headingBeforeRad
        val evidence = "航向变化 %.2f°，任务态 ${s.taskState}，机体 ${s.bodyState}".format(Math.toDegrees(delta))
        return when {
            r == "SUCCESS" && abs(delta - TURN_RAD) <= TURN_TOLERANCE_RAD &&
                s.taskState == MotionTaskState.COMPLETED.name && s.bodyStopped ->
                Report(demo, Verdict.PASS, "目标完成：$evidence；来源 ${s.source}。软件仿真，非实测")
            r == "SUCCESS" && !s.bodyStopped ->
                Report(demo, Verdict.FAIL, "报 SUCCESS 但机体仍在 ${s.bodyState}，不得宣称完成：$evidence")
            r == "SUCCESS" -> Report(demo, Verdict.FAIL, "报 SUCCESS 但不是 90° 左转：$evidence")
            else -> Report(demo, Verdict.FAIL, "动作结果 $r（${s.detail}），未完成左转 90°：$evidence")
        }
    }

    /**
     * Demo 3, by the STOP criterion already merged on main: only evidence produced **after** the
     * request can prove a cancel.
     *
     * PASS needs all of: the goal was really in flight when STOP was pressed (the endpoint had driven
     * the motor), the move returned CANCELLED, the Runtime recorded a post-request result, the body is
     * STOPPED and published no movement after the request, the endpoint's monotonic stop counter
     * advanced after the request, the count-goal task reported its own STOP as ACKNOWLEDGED, and no
     * goal went on the wire after the STOP. Elapsed time is never evidence; a move that is still
     * running is FAIL (取消待确认), not a silent pass.
     */
    fun judgeStop(s: Snapshot): Report {
        val demo = ALL[2]
        if (!s.completed) {
            return Report(demo, Verdict.FAIL,
                "按下 STOP 后动作仍未返回（${DEMO_DEADLINE_MS} ms）：取消待确认，不得算作成功")
        }
        val r = s.result.orEmpty()
        val counter = s.stopCounterAdvancedAfterStop == true
        val acknowledged = s.stopPhase == StopPhase.ACKNOWLEDGED.name
        val quiet = s.goalsSentAfterStop == 0
        // A cut output nobody kept watching is not a confirmed cancel: the demo only counts a stop it
        // can still see on the wire after the request.
        val watched = (s.stopGoalStatusReadsAfterRequest ?: 0) > 0
        // Both interruption demos stop the robot *mid-goal*, so it has legitimately moved before the
        // request. Two separate facts are required and neither substitutes for the other: it had
        // really been moving when STOP was pressed (`progressedBeforeInterrupt`, read at the endpoint,
        // because a goal that never completes publishes no pose), and the endpoint's own post-request
        // frame says the output was cut (`heldAfterInterrupt`). A still pose is not the question — the
        // published pose only moves on completion, so a cancelled goal shows nothing there while the
        // modelled motor signal may still be live. The run's total displacement is not the question
        // either.
        val stopped = s.bodyStopped && s.progressedBeforeInterrupt && s.heldAfterInterrupt && watched
        val cancelled = r == "CANCELLED" && s.resultsAfterStopRequest >= 1
        val evidence = buildString {
            append("动作 ").append(r)
            append("，请求后结果 ").append(s.resultsAfterStopRequest).append(" 条")
            append("，机体 ").append(s.bodyState)
            append("，急停计数前进 ").append(if (counter) "是" else "否")
            append("，停机相位 ").append(s.stopPhase ?: "未知")
            append("，请求后下发目标 ").append(s.goalsSentAfterStop).append(" 个")
            append("，请求前电机行程 ").append(
                s.motorAtInterruptM?.let { "%.3f m".format(abs(it)) } ?: "未知（未测量）")
            append("，请求后机体位移 ").append(
                s.displacementAfterInterruptM?.let { "%.3f m".format(it) } ?: "未知（未到请求点）")
            append("，请求后端点输出 ").append(s.motorAfterInterrupt?.evidence ?: "未知（未测量）")
            append("，请求后端点行程冻结 ").append(if (s.motorTravelFrozenM) "是" else "否")
            append("，请求后状态轮询 ").append(
                s.stopGoalStatusReadsAfterRequest?.let { "${it} 次" } ?: "未知")
        }
        return when {
            cancelled && stopped && counter && acknowledged && quiet ->
                Report(demo, Verdict.PASS, "请求后证据齐全：$evidence；来源 ${s.source}。软件仿真，非实测")
            r == "CANCELLED" && s.bodyStopped && !s.progressedBeforeInterrupt ->
                Report(demo, Verdict.FAIL, "取消证据不足：STOP 时目标并未真正在执行（请求前无电机行程、也无位姿变化），停机结论无从谈起：$evidence")
            r == "CANCELLED" && s.bodyStopped && !watched ->
                Report(demo, Verdict.FAIL,
                    "取消证据不足：STOP 请求后不再轮询端点状态，停机后的电机输出无人证实：$evidence")
            r == "CANCELLED" && s.bodyStopped && !s.heldAfterInterrupt ->
                Report(demo, Verdict.FAIL, "取消证据不足：" + s.notHeldReason("STOP") + "：$evidence")
            else ->
                Report(demo, Verdict.FAIL, "取消未获全部请求后证据：$evidence")
        }
    }

    /**
     * Demo 4. PASS means **the failure was reported** — not that the move worked.
     *
     * The link goes silent mid-goal after real progress. PASS requires a non-SUCCESS result whose
     * detail blames stale feedback, a count-goal task that ended `LOST/FEEDBACK_STALE`, and a body that
     * is STOPPED and did not claim the distance. A SUCCESS here is a FAIL of the whole demo: silence
     * must never read as completion. A non-SUCCESS with the wrong reason, or a body left MOVING, is
     * also FAIL. A run that never reached a terminal state is NOT_RUN.
     */
    fun judgeFeedbackLoss(s: Snapshot): Report {
        val demo = ALL[3]
        val task = s.taskState
        val taskDetail = s.taskDetail.orEmpty()
        if (!s.completed) {
            return Report(demo, Verdict.NOT_RUN,
                "反馈中断后 ${DEMO_DEADLINE_MS} ms 内没有终态：既未报失败也未报成功，不能算通过")
        }
        val r = s.result.orEmpty()
        // The failure must name stale feedback from whichever side reported it: the dispatch's own
        // detail, or the task's, when the Runtime published the task's outcome under its own status.
        val reason = listOfNotNull(s.detail, s.taskDetail).joinToString(" / ")
        val honestFailure = r != "SUCCESS" && reason.contains("FEEDBACK_STALE")
        val attributed = task == MotionTaskState.LOST.name && taskDetail == "FEEDBACK_STALE"
        // The link is cut mid-goal, so the same split applies: it had to be moving when the cut landed,
        // and the endpoint's post-cut frame has to show the modelled firmware having cut the output. A
        // body that ran on after the cut has not honoured the fault, whatever it later reported.
        val movingAtCut = s.progressedBeforeInterrupt
        val heldAtCut = s.faultHonoured
        val stopped = s.bodyStopped && movingAtCut && heldAtCut
        val evidence = "动作 $r（${s.detail ?: "见任务结果"}），任务态 $task/$taskDetail，机体 ${s.bodyState}" +
            "，断链前电机行程 " + (s.motorAtInterruptM?.let { "%.3f m".format(abs(it)) } ?: "未知（未测量）") +
            "，断链后端点输出 " + (s.motorAfterInterrupt?.evidence ?: "未知（未测量）") +
            "，断链后端点行程冻结 " + (if (s.motorTravelFrozenM) "是" else "否")
        return when {
            honestFailure && attributed && stopped ->
                Report(demo, Verdict.PASS, "链路中断被正确判为失败：$evidence；来源 ${s.source}。软件仿真，非实测")
            !honestFailure ->
                Report(demo, Verdict.FAIL, "反馈中断后没有报 FEEDBACK_STALE 失败（$r）：不得视为成功，也不得静默通过。$evidence")
            !movingAtCut && s.bodyStopped ->
                Report(demo, Verdict.FAIL, "断链时目标并未真正在执行（断链前无电机行程、也无位姿变化）：$evidence")
            !heldAtCut && s.bodyStopped ->
                Report(demo, Verdict.FAIL, "断链后机体没有停在断链点（断链后不得再动）：" + s.faultNotHonouredReason("断链") + "：$evidence")
            else ->
                Report(demo, Verdict.FAIL, "失败原因不可归属或不完整：$evidence")
        }
    }

    /** The verdict for one snapshot, by the demo it belongs to. */
    fun judge(demo: Demo, s: Snapshot): Report {
        s.unfinishedReason?.let {
            return Report(demo, Verdict.NOT_RUN, "$it（演示未按自身步骤发生，不判 PASS/FAIL）")
        }
        return when (demo.kind) {
            Kind.FORWARD -> judgeForward(s)
            Kind.TURN -> judgeTurn(s)
            Kind.STOP -> judgeStop(s)
            Kind.FEEDBACK_LOSS -> judgeFeedbackLoss(s)
        }
    }

    // ---- execution --------------------------------------------------------

    /**
     * A test transport around the simulated firmware that can cut the link **and let the firmware's own
     * lease watchdog run**. While [linkDown] is set no reply reaches the Runtime, but [firmwareWatchdogTick]
     * still feeds a status read into the model so its TTL check — not a rehearsal `stop()` — performs the
     * cut and advances the stop counter.
     */
    class FirmwareWatchdogEndpoint(
        val inner: SimulatedCountGoalEndpoint,
        private val identity: CountGoalIdentity,
    ) : CountGoalEndpoint {
        var linkDown = false
        var ttlCuts = 0
        val received: MutableList<String> get() = inner.received
        override val source get() = inner.source
        override fun firmwareNow(): Long? = inner.firmwareNow()
        override fun stopCounter(): Long = inner.stopCounter()
        override fun stop() = inner.stop()

        override fun exchange(frame: String): ByteArray? {
            if (!linkDown) return inner.exchange(frame)
            // The link carried no frame, but the firmware task keeps checking its lease. The probe is
            // the model's own status read; its reply is not delivered to the Runtime.
            firmwareWatchdogTick()
            return null
        }

        /** Run the firmware's TTL check once. A stop-counter advance here is the watchdog's own cut. */
        fun firmwareWatchdogTick() {
            val before = inner.stopCounter()
            probeStatus()
            val after = inner.stopCounter()
            if (after > before) ttlCuts += (after - before).toInt()
        }

        /** The operator-console probe: read the firmware directly without delivering it to the Runtime. */
        fun probeStatus(): ByteArray? = inner.exchange("W1 ${identity.session} ${identity.epoch} 0 GOALSTATUS")
    }

    /** A started Runtime and the simulated body behind it, for one demo. */
    class Rig(
        val runtime: RobotRuntime,
        val body: CountGoalBodyService,
        val endpoint: FirmwareWatchdogEndpoint,
        val identity: CountGoalIdentity,
    ) {
        /** The start-up wait; a no-op by the time the runtime has closed. */
        lateinit var started: Job
    }

    /**
     * Build and start a Runtime over a simulated count-goal body.
     *
     * Nothing here opens a port, a serial line or a socket: the endpoint is arithmetic, its source is
     * `SOFTWARE_SIM`, and both [CountGoalBodyService] and the count-goal task refuse a physical
     * endpoint at construction. `RobotRuntime.start()` connects the body and owns the body->world
     * collector; the rig adds nothing but a wait for that start to finish.
     */
    fun rig(
        scope: CoroutineScope,
        clock: () -> Long,
        world: WorldStateStore = readyWorld(),
    ): Rig {
        val identity = CountGoalIdentity(boot = 71, session = 7, epoch = 1)
        val firmware = SimulatedCountGoalEndpoint(identity, clock = clock)
        val endpoint = FirmwareWatchdogEndpoint(firmware, identity)
        val body = CountGoalBodyService(endpoint, identity, clock = clock)
        val runtime = RobotRuntime(scope, world, body, voice = SilentSpeechOutput(), monotonicMs = clock)
        // start() connects the body and installs the body->world collector; the rig only waits for it.
        val started = runtime.start()
        val waited = scope.launch {
            withTimeoutOrNull(START_WAIT_MS) { started.join() }
            world.update { it.copy(body = body.state.value) }
        }
        return Rig(runtime, body, endpoint, identity).also { it.started = waited }
    }

    fun readyWorld(): WorldStateStore {
        val world = WorldStateStore(
            WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true)),
        )
        // The rig replaces the body with the live service once it connects.
        return world
    }

    /**
     * Run [demo] on a fresh [Rig] and return its snapshot, then close that runtime.
     *
     * Every wait is bounded: a demo that never reaches its trigger or its terminal state returns
     * `completed = false` so the judge can say NOT_RUN instead of hanging the CLI.
     *
     * Both waits below use `withTimeoutOrNull`, which is built on the scheduler's *timed* wait, so the
     * same code runs on a virtual-time test scope (nothing stalls, the deadline never elapses) and on
     * the real clock behind the CLI.
     */
    suspend fun run(demo: Demo, scope: CoroutineScope, clock: () -> Long): Snapshot {
        val started = clock()
        val rig = rig(scope, clock)
        try {
            rig.started.join()
            return snapshotOf(demo, scope, rig, started, clock)
        } finally {
            rig.runtime.close()
        }
    }

    /** Drive the open [rig] through [demo]'s operator steps and snapshot the result before shutdown. */
    private suspend fun snapshotOf(
        demo: Demo,
        scope: CoroutineScope,
        rig: Rig,
        started: Long,
        clock: () -> Long,
    ): Snapshot {
        val poseBefore = rig.body.state.value.pose
        var result: ControlResult? = null
        var runtimeCancelledMove = false
        var resultsAfterRequest = 0
        var counterAdvanced: Boolean? = null
        var goalsAfterRequest = 0
        var settled = false
        var poseAtInterrupt: Pose? = null
        // The modelled motor's travel at the request, read before it: after a STOP the endpoint still
        // reports progress but marks it `LEASE_LAPSED`, so only the pre-request frame is a baseline.
        var motorAtInterrupt: Double? = null
        var motorAfterInterrupt: MotorSample? = null
        var stopGoalStatusReadsAfterRequest: Int? = null
        var outcomeBaseline: MotionTaskOutcome? = null

        // Wait until the modelled firmware has really been asked for progress, so STOP / the cut link
        // land mid-goal. `received` holds the command frames the Runtime put on the wire, not the
        // replies, so the trigger is the `GOALSTATUS` read the Runtime only issues while it is
        // executing — an accepted `MOVECOUNTS` alone is an ACK and proves nothing.
        suspend fun awaitExecuting(): Boolean = withTimeoutOrNull(PROGRESS_WAIT_MS) {
            while (!readGoalStatus(rig.endpoint.received.toList())) {
                delay(POLL_MS)
            }
            // One more poll so the modelled motor is measurably inside the mission.
            delay(PROGRESS_SETTLE_MS)
            true
        } ?: false

        when (demo.kind) {
            Kind.FORWARD, Kind.TURN -> {
                val action = if (demo.kind == Kind.FORWARD) {
                    RobotAction.Move(FORWARD_M, speedMps = MISSION_SPEED_MPS)
                } else {
                    RobotAction.Turn(TURN_RAD)
                }
                result = withTimeoutOrNull(DEMO_DEADLINE_MS) { rig.runtime.actions.dispatch(action) }
            }
            Kind.STOP -> {
                // The operator's STOP goes through the Runtime (safety stop -> body.stop), as the
                // console's does. [RobotAction.Stop] is not used: the Runtime refuses it as "busy"
                // while it holds its own motion, so it could never reach a running goal.
                // The evidence is the body task's own outcome after the STOP, not a dispatch result.
                dispatchMove(scope, rig)
                if (!awaitExecuting()) return unfinished(rig, started, clock, "运行中的目标没有发出 GOALSTATUS 读，STOP 未能在执行中按下")
                val seqAtRequest = rig.runtime.world.value.task.resultSequence
                val stopsAtRequest = rig.endpoint.stopCounter()
                val framesAtRequest = rig.endpoint.received.toList().size
                // Sampled before the STOP: a stopped run never records its own outcome, because
                // `stop()` bumps the body's generation and the cancelled run's `finish` is skipped.
                // So anything `lastOutcome` shows after the STOP would be the *previous* task's, and
                // only a value that differs from this baseline is evidence produced by this request.
                val outcomeBefore = rig.body.lastOutcome
                outcomeBaseline = outcomeBefore
                // Read before the request is issued: the cancel must hold the robot from this pose.
                poseAtInterrupt = rig.body.state.value.pose
                motorAtInterrupt = readMotor(rig)?.travelM
                runtimeCancelledMove = rig.runtime.stop(reason = "RehearsalStop")
                // The task acknowledges the cancel itself, so its own STOPPED / ACKNOWLEDGED is the
                // post-request evidence. A task that never records one leaves the demo 取消待确认.
                // A stop publishes no new outcome (see above), so the only chance of post-request
                // evidence is a result the Runtime itself records; wait for a new result *sequence*,
                // never for the body's outcome.
                val seqAtRequest0 = seqAtRequest
                result = withTimeoutOrNull(DEMO_DEADLINE_MS) {
                    while (rig.runtime.world.value.task.resultSequence <= seqAtRequest0) delay(OUTCOME_POLL_MS)
                    ControlResult(
                        when (val last = rig.runtime.world.value.task.lastActionResult) {
                            ActionResult.CANCELLED -> ControlStatus.CANCELLED
                            null -> ControlStatus.FAILED
                            else -> ControlStatus.FAILED
                        },
                        "Runtime 结果#" + rig.runtime.world.value.task.resultSequence +
                            " " + rig.runtime.world.value.task.lastActionResult,
                        simulated = true,
                    )
                }
                // Any published control result counts as the run ending, SUCCESS included: whether it
                // is the *right* result is the judge's question, not this line's.
                settled = result != null
                // After the request: what does the endpoint say about the motor *now*? A pose that
                // stands still is not enough -- the modelled output must report itself halted too.
                motorAfterInterrupt = readMotorAfterInterrupt(rig)
                stopGoalStatusReadsAfterRequest =
                    rig.endpoint.received.toList().drop(framesAtRequest).count { it.split(' ').getOrNull(4) == "GOALSTATUS" }
                resultsAfterRequest = (rig.runtime.world.value.task.resultSequence - seqAtRequest).toInt()
                counterAdvanced = rig.endpoint.stopCounter() > stopsAtRequest
                goalsAfterRequest = rig.endpoint.received.toList().drop(framesAtRequest).count { it.contains("MOVECOUNTS") }
            }
            Kind.FEEDBACK_LOSS -> {
                dispatchMove(scope, rig)
                if (!awaitExecuting()) return unfinished(rig, started, clock, "运行中的目标没有发出 GOALSTATUS 读，STOP 未能在执行中按下")
                // The link drops: no reply reaches the Runtime any more. On a real board the firmware
                // also lapses its lease on silence and cuts output. The wrapper drops every frame to the
                // Runtime, while this tick loop keeps running the model's own lease check; the model, not
                // the rehearsal, must issue the cut after its TTL. The old version called stop() itself
                // (and kept re-calling it), which proved a manual stop, never the TTL watchdog.
                poseAtInterrupt = rig.body.state.value.pose
                motorAtInterrupt = readMotor(rig)?.travelM
                rig.endpoint.linkDown = true
                val watchdog = scope.launch {
                    while (isActive) {
                        rig.endpoint.firmwareWatchdogTick()
                        delay(WATCHDOG_TICK_MS)
                    }
                }
                try {
                    // Wait only for the body to leave MOVING: the verdict reads the task's own
                    // outcome. Running out of time leaves no outcome, so the demo is NOT_RUN.
                    settled = withTimeoutOrNull(DEMO_DEADLINE_MS) {
                        // The wheels keep turning until the firmware's lease TTL, so the "frozen travel"
                        // baseline is taken at the TTL cut, not at the earlier link drop. Until then the
                        // run is still MOVING; once the watchdog cuts, sample where it came to rest.
                        while (rig.endpoint.ttlCuts == 0 && rig.body.state.value.motionState == BodyState.MOVING) {
                            delay(WATCHDOG_TICK_MS)
                        }
                        if (rig.endpoint.ttlCuts > 0) motorAtInterrupt = readMotorAfterInterrupt(rig)?.travelM
                        settle(rig)
                        true
                    } ?: false
                } finally {
                    watchdog.cancel()
                }
                // The link is still cut, so the Runtime cannot read the endpoint; the rehearsal can,
                // directly, and that post-cut frame is the evidence that the modelled output was cut.
                motorAfterInterrupt = readMotorAfterInterrupt(rig)
            }
        }
        // The task's own outcome, which is what demos 3 and 4 judge; demos 1 and 2 also get their
        // result from the dispatch itself, and both must agree before a demo passes.
        val taskOutcome = rig.body.lastOutcome
        return Snapshot(
            result = result?.status?.name ?: taskOutcome?.state?.name,
            detail = result?.detail,
            simulated = result?.simulated,
            poseBeforeM = poseBefore.xM,
            poseAtInterruptM = poseAtInterrupt?.xM,
            // Read here, after the interruption point and after any post-interrupt probe frame above:
            // whether the *published* pose moved is a separate, secondary fact, never the proof.
            poseAfterM = rig.body.state.value.pose.xM,
            headingBeforeRad = poseBefore.headingRad,
            headingAtInterruptRad = poseAtInterrupt?.headingRad,
            headingAfterRad = rig.body.state.value.pose.headingRad,
            bodyState = rig.body.state.value.motionState.name,
            source = rig.endpoint.source.name,
            taskState = taskOutcome?.state?.name,
            taskDetail = taskOutcome?.detail,
            stopPhase = if (demo.kind == Kind.STOP && settled) stoppedPhase(rig, outcomeBaseline) else taskOutcome?.stopPhase?.name,
            runtimeCancelledMove = runtimeCancelledMove,
            resultsAfterStopRequest = resultsAfterRequest,
            stopCounterAdvancedAfterStop = counterAdvanced,
            goalsSentAfterStop = goalsAfterRequest,
            // Which signal counts as "the run ended" differs by demo and is never interchangeable:
            // demos 1 and 2 own their dispatch, so its return is the end; demos 3 and 4 deliberately do
            // not await it, so the end is the body leaving MOVING *after* the operator's step — a body
            // that is still MOVING when the deadline passes has reported nothing.
            completed = if (demo.kind == Kind.FORWARD || demo.kind == Kind.TURN) result != null else settled,
            elapsedMs = clock() - started,
            unfinishedReason = null,
            motorAtInterruptM = motorAtInterrupt,
            motorAfterInterrupt = motorAfterInterrupt,
            stopGoalStatusReadsAfterRequest =
                if (demo.kind == Kind.STOP) stopGoalStatusReadsAfterRequest else null,
            firmwareTtlCuts = if (demo.kind == Kind.FEEDBACK_LOSS) rig.endpoint.ttlCuts else 0,
        )
    }

    /**
     * The snapshot for a demo whose own pre-condition never held: the mission never started the way the
     * operator's step assumes, so nothing may be judged from it.
     */
    private fun unfinished(rig: Rig, started: Long, clock: () -> Long, reason: String): Snapshot {
        val pose = rig.body.state.value.pose
        return Snapshot(
            result = null, detail = reason, simulated = true,
            poseBeforeM = pose.xM, poseAtInterruptM = null, poseAfterM = pose.xM,
            headingBeforeRad = pose.headingRad, headingAtInterruptRad = null, headingAfterRad = pose.headingRad,
            bodyState = rig.body.state.value.motionState.name,
            source = rig.endpoint.source.name,
            taskState = rig.body.lastOutcome?.state?.name,
            taskDetail = rig.body.lastOutcome?.detail,
            stopPhase = rig.body.lastOutcome?.stopPhase?.name,
            runtimeCancelledMove = false, resultsAfterStopRequest = 0,
            stopCounterAdvancedAfterStop = null, goalsSentAfterStop = 0,
            completed = false, elapsedMs = clock() - started,
            unfinishedReason = reason,
        )
    }

    /**
     * Start a move on its own coroutine and do not wait for it.
     *
     * The demos that interrupt a move must not await its dispatch: STOP cancels that caller's own wait
     * (demo 3), and demo 4's verdict is the task's, not the dispatcher's.
     */
    private fun dispatchMove(scope: CoroutineScope, rig: Rig) {
        scope.launch {
            runCatching {
                rig.runtime.actions.dispatch(RobotAction.Move(STOP_MISSION_M, speedMps = MISSION_SPEED_MPS))
            }
        }
    }

    /**
     * Wait until the body stops being MOVING after a move dispatched by [dispatchMove].
     *
     * A body that is still MOVING when the wait fails has not reported anything: the caller times out
     * and the demo is NOT_RUN.
     */
    private suspend fun settle(rig: Rig) {
        while (rig.body.state.value.motionState == BodyState.MOVING) {
            delay(OUTCOME_POLL_MS)
        }
    }

    /** How long the STOP window waits for the body to record its own outcome. */
    private const val OUTCOME_POLL_MS = 20L

    /**
     * The cancelled task's own outcome, as a [ControlResult] — only if the STOP produced one.
     *
     * [before] is `lastOutcome` sampled at the request. The body keeps the value it had before the
     * stop, so a value equal to [before] is stale and proves nothing about this request; only a new
     * outcome, recorded after the stop, is evidence. If none arrives before the deadline the caller
     * gets null and the demo is 取消待确认 — never a pass, and never the previous run's SUCCESS.
     */
    private suspend fun boundOutcome(rig: Rig, before: MotionTaskOutcome?): ControlResult? {
        // Bounded by the caller's DEMO_DEADLINE_MS; until then "no outcome" simply means "not yet".
        while (true) {
            val outcome = rig.body.lastOutcome
            if (outcome != null && outcome !== before && rig.body.state.value.motionState != BodyState.MOVING) {
                return resultOf(outcome)
            }
            delay(OUTCOME_POLL_MS)
        }
    }

    /**
     * The stop phase the cancelled run itself reached, or null when it published none.
     *
     * [before] is the outcome sampled at the request. A stopped run's own `finish` is skipped, so the
     * body keeps the previous run's outcome — and its `NOT_REQUESTED` phase — after the STOP. When the
     * published outcome is still [before], `lastOutcome.stopPhase` is *unknown* here; the body's latest
     * outcome after the request (a new run's, or null) is never borrowed.
     */
    private fun stoppedPhase(rig: Rig, before: MotionTaskOutcome?): String? {
        val current = rig.body.lastOutcome
        return if (current == null || current === before) null else current.stopPhase.name
    }

    /** One task outcome in the Runtime's own result vocabulary. */
    private fun resultOf(outcome: MotionTaskOutcome): ControlResult = ControlResult(
        when (outcome.state) {
            MotionTaskState.COMPLETED -> ControlStatus.SUCCESS
            MotionTaskState.CANCELLED -> ControlStatus.CANCELLED
            MotionTaskState.TIMEOUT -> ControlStatus.TIMEOUT
            else -> ControlStatus.FAILED
        },
        outcome.detail,
        simulated = outcome.simulated,
    )

    /**
     * True once the Runtime has read the goal's status while executing.
     *
     * `GOALSTATUS` is the read the count-goal task issues between renewals; progress itself only comes
     * back in the reply, which this list does not hold. A `MOVECOUNTS` is the goal being accepted, not
     * run, so it does not count.
     */
    fun readGoalStatus(frames: List<String>): Boolean =
        frames.any { it.split(' ').getOrNull(4) == "GOALSTATUS" }

    /**
     * How far the modelled motor had driven when an interruption was requested, in metres.
     *
     * Read from the same `GOALSTATUS` reply the Runtime reads, projected onto the commanded direction —
     * so it is the motion the firmware itself would report, not the body's completion-time pose. Null
     * when the endpoint reports no bound goal or has not been driven yet. The post-interruption sample
     * is a separate read: [readMotorAfterInterrupt].
     *
     * The `progress` figure of a stopped endpoint is where the wheels came to rest: the model stops
     * integrating the moment output is cut, so a post-request frame that still shows more travel than
     * the pre-request one means the motor kept running. Both halves are therefore read for travel.
     */
    fun readMotor(rig: Rig): MotorSample? = readStatus(rig)

    /**
     * The endpoint's own account of the modelled motor **after** an interruption was requested.
     *
     * This is a separate read from [readMotor] because the two halves of the hold criterion are
     * different questions: before the request the sample's `progress` answers "was there travel at all",
     * after it both `state` / `reason` ("is the output cut" — `LEASE_LAPSED` is the modelled firmware
     * having cut the wheels) and `progress` ("did it keep running after the cut") are read, and travel
     * that has moved past the pre-request sample is a failure.
     *
     * For demo 4 the link is cut, so the Runtime gets nothing back; the rehearsal holds the
     * [SimulatedCountGoalEndpoint] directly, so it lifts the silence for this one frame (the transport
     * probe an operator's console would still have) and restores it. That frame is the model's own
     * post-cut state, not something the rehearsal wrote. An unreachable endpoint yields null, which the
     * judge treats as unmeasured — never as held.
     */
    fun readMotorAfterInterrupt(rig: Rig): MotorSample? = readStatus(rig, liftSilence = true)

    private fun readStatus(rig: Rig, liftSilence: Boolean = false): MotorSample? {
        // A link-down probe still reads the firmware directly, exactly as an operator console would; the
        // reply is never delivered to the Runtime. No link flag is toggled, so a task exchange cannot slip
        // through that window and be treated as a fresh live reply.
        val reply = if (liftSilence) rig.endpoint.probeStatus()
        else rig.endpoint.exchange("W1 ${rig.identity.session} ${rig.identity.epoch} 0 GOALSTATUS")
        reply ?: return null
        val text = String(reply, Charsets.UTF_8)
        if (!text.contains("\"result\":\"GOALSTATUS\"")) return null
        // Nothing bound: no goal, so no motor travel to report. That is the baseline before an
        // interruption point, so it is null rather than a zero the judge could mistake for evidence.
        // After an interruption "nothing bound" is not an answer either, so it stays null too.
        if (text.contains("\"reason\":\"NONE\"") || text.contains("\"state\":\"IDLE\"")) return null
        return sampleOf(text)
    }

    /** One `GOALSTATUS` reply as a [MotorSample]; null when it carries no state or reason field. */
    private fun sampleOf(text: String): MotorSample? {
        val state = fieldIn(text, "state") ?: return null
        val reason = fieldIn(text, "reason") ?: return null
        val target = countsIn(text, "delta")
        val progress = countsIn(text, "progress") ?: return MotorSample(state, reason, null)
        // Two wheels the same way is a straight drive, two opposing is a pivot; both read as the
        // travelled distance either way, so the magnitude of one wheel is the travel.
        val straight = target == null || target.getOrNull(0) == target.getOrNull(1)
        val counts = if (straight) (abs(progress.getOrElse(0) { 0 }) + abs(progress.getOrElse(1) { 0 })) / 2.0
        else abs(progress.getOrElse(0) { 0 }).toDouble()
        return MotorSample(state, reason, counts / DistanceCounts.Calibration().countsPerMetre())
    }

    /** A JSON string field (`"state":"RUNNING"`), or null when absent. */
    private fun fieldIn(json: String, field: String): String? =
        Regex("\"" + field + "\"\\s*:\\s*\"([^\"\\\\]*)").find(json)?.groupValues?.get(1)

    /**
     * The integers of a JSON array field (`"progress":[...]`), or null when the field is absent.
     *
     * [wholeReply] decides which array of that name is meant. A bound `GOALSTATUS` carries the goal's
     * own `delta` / `progress` inside `"goal":{...}` **before** the wrapper repeats them, while an
     * unbound reply reports an IDLE goal that is not in `goal` at all; so the goal object is scanned
     * first, and the whole reply only when the goal object holds no such array.
     */
    private fun countsIn(json: String, field: String, wholeReply: Boolean = false): List<Int>? {
        val goalObject = if (wholeReply) null else arrayIn(json, field, GOAL_OBJECT)
        return goalObject ?: arrayIn(json, field, WHOLE_REPLY)
    }

    private fun arrayIn(json: String, field: String, scope: String): List<Int>? =
        Regex("\"" + field + "\"" + ARRAY + scope)
            .find(json)?.groupValues?.get(1)?.split(',')?.mapNotNull { it.trim().toIntOrNull() }

    /** `\s*:\s*\[([^]]*)]` — the JSON integer array that follows a field name. */
    private const val ARRAY = "\\s*:\\s*\\[([^]]*)]"
    /** Up to the wrapper's `"goal":{`; the goal's own arrays come first, so this is the bound goal. */
    private const val GOAL_OBJECT = "(?:(?!\"goal\").)*?"
    private const val WHOLE_REPLY = ""

    /** The modelled motor has advanced this long after the first status read before STOP / the cut. */
    const val PROGRESS_SETTLE_MS = 150L
}
