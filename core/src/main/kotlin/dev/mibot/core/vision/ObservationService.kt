package dev.mibot.core.vision

import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.perception.PerceptionSnapshot
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.Direction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex

/**
 * Active observation: the model asks for a *new* look, the runtime answers with *new* facts.
 *
 * The distinction this file protects: `Skill.Inspect` reads whatever snapshot happens to exist, so
 * it can only ever report history. A model that asks "what is in front of you now?" needs a
 * guarantee that a frame was genuinely captured after the request, and it needs a clear failure when
 * that did not happen. Never silently answer a "look now" request with a cached frame.
 *
 * ## What "fresh" means here, precisely
 *
 * A request is only satisfied by a frame whose `frameId` is strictly greater than the baseline the
 * request reserved. The baseline is reserved per request under a lock, so two concurrent callers
 * cannot both be handed the same frame and each claim a new observation. If the camera pipeline
 * resets (frame ids restart from a low value), the reset is detected explicitly rather than
 * silently treating a recycled id as new.
 *
 * ## What this class will not do
 *
 * It will not turn a failure into a success. Timeout, cancellation, permission denial, a stopped or
 * unavailable camera, a backgrounded app and an obscured lens each produce a distinct non-OBSERVED
 * outcome with a specific blocker code, and the resulting facts are [VisualSceneFacts.neverObserved]
 * so nothing downstream can mistake them for a real observation.
 */

/** What the caller wants to look at. */
sealed interface ObservationTarget {
    /** Look at whatever the camera currently covers. */
    data object Current : ObservationTarget

    /**
     * Look toward a named direction **within the current frame**.
     *
     * This is a *screen-space* request, not a chassis rotation. If the camera only covers a fixed
     * direction, this can only report what is on that side of the picture. Turning the robot's head
     * or body is a motion decision owned by the runtime and the safety gate, not by vision.
     */
    data class Directional(val direction: Direction) : ObservationTarget

    /** Re-observe the object that was last tracked, if it is still identifiable. */
    data object TrackedTarget : ObservationTarget

    /** Look for a loose name match, e.g. "人" or "椅子". */
    data class Named(val query: String) : ObservationTarget
}

/** Outcome of an observation attempt. UNAVAILABLE is a real answer, not an error to hide. */
enum class ObservationOutcome { OBSERVED, UNAVAILABLE, TIMED_OUT, REJECTED }

/**
 * Why an observation could not be performed. Every value maps to a distinct user-facing explanation,
 * so "the camera is off" is never reported as "I looked and saw nothing".
 */
enum class ObservationBlocker {
    /** Camera permission not granted. */
    PERMISSION_DENIED,

    /** No usable camera on the device, or the pipeline failed to open one. */
    CAMERA_UNAVAILABLE,

    /** The pipeline is deliberately stopped (owner released it, app backgrounded). */
    CAMERA_STOPPED,

    /** Another consumer holds the camera. */
    CAMERA_BUSY,

    /** The pipeline reported an error. */
    CAMERA_ERROR,

    /** Lens covered or scene too dark to analyse. */
    CAMERA_OBSCURED,

    /** Pipeline is still warming up; no frame has ever been published. */
    CAMERA_NOT_READY,

    /** App is not in the foreground, so observation is not permitted. */
    BACKGROUND,

    /** A frame was requested but no newer frame arrived before the deadline. */
    NO_NEW_FRAME,

    /** Another observation is already in flight; the camera cannot serve two at once. */
    BUSY_OBSERVING,

    /** Rate limit or minimum-interval guard. */
    THROTTLED,

    /** The deadline had already passed when the request was made. */
    DEADLINE_ALREADY_PASSED,

    /** The frame source threw. */
    FRAME_SOURCE_ERROR,

    /** The pipeline restarted and frame ids went backwards. */
    CAMERA_RESET,
}

/**
 * @param facts facts produced by the request; empty-of-objects facts are still [ObservationOutcome.OBSERVED].
 * @param frameId id of the frame that satisfied the request, when one did.
 * @param frameAgeMs age of the frame that satisfied the request, when one did.
 * @param blocker why the request failed; null on success.
 * @param detail human-readable reason, always populated.
 */
data class ObservationResult(
    val outcome: ObservationOutcome,
    val requestId: Long,
    val target: ObservationTarget,
    val facts: VisualSceneFacts,
    val frameId: Long?,
    val frameAgeMs: Long?,
    val blocker: ObservationBlocker?,
    val detail: String,
) {
    val observed: Boolean get() = outcome == ObservationOutcome.OBSERVED
}

/**
 * One analysed frame: the snapshot plus the full detection list.
 *
 * The snapshot deliberately carries only the primary person (it is a downstream summary), so a
 * "what is in the room" question needs the frame's real detections.
 *
 * [detectionsFrameId] exists to make cross-frame splicing **impossible to construct**: detections
 * captured from frame N can never be attached to frame M's metadata, because the constructor
 * rejects the mismatch. Without this, a lagging detector could silently attribute stale boxes to a
 * fresh frame and the observation would look newer than its contents.
 */
data class PerceivedFrame(
    val snapshot: PerceptionSnapshot,
    val detections: List<DetectedObject> = emptyList(),
    val detectionsFrameId: Long = snapshot.camera.frameId,
) {
    init {
        require(detectionsFrameId == snapshot.camera.frameId) {
            "Detections from frame $detectionsFrameId cannot be attached to frame ${snapshot.camera.frameId}; " +
                "cross-frame splicing would make stale boxes look like a fresh observation"
        }
    }

    val frameId: Long get() = snapshot.camera.frameId
}

/**
 * Supplies a frame strictly newer than [minFrameId]. The Android layer implements this against the
 * already-running pipeline; tests implement it deterministically.
 *
 * Implementations MUST NOT block indefinitely: the caller applies its own deadline.
 */
fun interface FrameSource {
    suspend fun awaitFreshSnapshot(minFrameId: Long): PerceivedFrame?
}

/**
 * Replays a fixed sequence of frames.
 *
 * Two properties keep a replay from masquerading as a live camera: the sequence is finite and returns
 * null once exhausted, and the caller must label the resulting facts
 * [VisualFactSource.REPLAY_FIXTURE]. A passing replay test is never a device result.
 */
class ReplayFrameSource(private val frames: List<PerceivedFrame>) : FrameSource {
    private var index = 0

    override suspend fun awaitFreshSnapshot(minFrameId: Long): PerceivedFrame? {
        while (index < frames.size && frames[index].frameId <= minFrameId) index++
        if (index >= frames.size) return null
        return frames[index++]
    }

    val exhausted: Boolean get() = index >= frames.size
}

/** Monotonic clock injection keeps every observation test deterministic. */
fun interface VisionClock { fun nowMs(): Long }

/**
 * Serialises observation requests against one camera.
 *
 * Three independent guards, because they protect against different failures:
 *  - a **mutex** so two callers cannot both be served the same frame and each call it new;
 *  - a **reserved baseline** so the freshness check is against the request's own start, not a
 *    shared high-water mark another request may have advanced;
 *  - a **rate limit** so an LLM loop that calls `observe` every turn cannot run inference as fast as
 *    the camera delivers frames, competing with the model for the same CPU.
 */
class ObservationService(
    private val frames: FrameSource,
    private val clock: VisionClock,
    private val minIntervalMs: Long = 250,
    private val maxRequestsPerWindow: Int = 12,
    private val windowMs: Long = 10_000,
    /** Observation is not permitted while the app is backgrounded; the camera is not ours then. */
    private val foreground: () -> Boolean = { true },
) {
    init {
        require(minIntervalMs >= 0) { "minIntervalMs must be >= 0" }
        require(maxRequestsPerWindow >= 1) { "maxRequestsPerWindow must be >= 1" }
        require(windowMs > 0) { "windowMs must be > 0" }
    }

    private val lock = Any()
    private val observing = Mutex()
    private var nextRequestId = 0L
    private var lastCompletedAtMs = Long.MIN_VALUE
    private var lastFrameId = -1L
    private var lastFacts: VisualSceneFacts? = null
    private val recentRequests = ArrayDeque<Long>()

    /** Facts from the most recent successful observation, for consumers that only need a summary. */
    fun latestFacts(): VisualSceneFacts? = synchronized(lock) { lastFacts }

    /**
     * Request one fresh observation.
     *
     * @param deadlineMs monotonic instant by which the frame must be **captured**. A frame captured
     *   after this instant is a timeout, not a success, even if it eventually arrives.
     */
    suspend fun observe(
        target: ObservationTarget,
        deadlineMs: Long,
        source: VisualFactSource = VisualFactSource.LIVE_CAMERA,
    ): ObservationResult {
        val now = clock.nowMs()
        val requestId: Long
        val baseline: Long

        synchronized(lock) {
            while (recentRequests.isNotEmpty() && recentRequests.first() < now - windowMs) recentRequests.removeFirst()
            if (recentRequests.size >= maxRequestsPerWindow) {
                return failure(ObservationOutcome.REJECTED, -1, target, ObservationBlocker.THROTTLED,
                    "观察限流：${windowMs}ms 内最多 $maxRequestsPerWindow 次")
            }
            val earliest = lastCompletedAtMs + minIntervalMs
            if (lastCompletedAtMs != Long.MIN_VALUE && now < earliest) {
                return failure(ObservationOutcome.REJECTED, -1, target, ObservationBlocker.THROTTLED,
                    "观察间隔过短：需等待 ${earliest - now}ms")
            }
            requestId = ++nextRequestId
            recentRequests.addLast(now)
            baseline = lastFrameId
        }

        if (deadlineMs <= now) {
            return failure(ObservationOutcome.TIMED_OUT, requestId, target,
                ObservationBlocker.DEADLINE_ALREADY_PASSED, "截止时间已过（deadline=$deadlineMs, now=$now）")
        }
        // The app being backgrounded means the camera is not ours to use; say so rather than
        // returning a frame that may belong to a different lifecycle.
        if (!foreground()) {
            return failure(ObservationOutcome.UNAVAILABLE, requestId, target,
                ObservationBlocker.BACKGROUND, "应用不在前台，未进行相机观察")
        }
        // One camera, one observation. A second concurrent caller is told to retry rather than being
        // handed the same frame as the first.
        if (!observing.tryLock()) {
            return failure(ObservationOutcome.REJECTED, requestId, target,
                ObservationBlocker.BUSY_OBSERVING, "已有观察正在进行，未共享同一帧")
        }
        try {
            currentCoroutineContext().ensureActive()
            return performObservation(requestId, target, deadlineMs, source, baseline)
        } finally {
            observing.unlock()
        }
    }

    private suspend fun performObservation(
        requestId: Long,
        target: ObservationTarget,
        deadlineMs: Long,
        source: VisualFactSource,
        baseline: Long,
    ): ObservationResult {
        val frame = try {
            frames.awaitFreshSnapshot(baseline)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            markCompleted()
            return failure(ObservationOutcome.UNAVAILABLE, requestId, target,
                ObservationBlocker.FRAME_SOURCE_ERROR, "取帧异常：${e.javaClass.simpleName}")
        } ?: run {
            markCompleted()
            return failure(ObservationOutcome.UNAVAILABLE, requestId, target,
                ObservationBlocker.NO_NEW_FRAME, "相机没有提供新画面")
        }

        val snapshot = frame.snapshot
        val frameId = frame.frameId
        val completedAt = clock.nowMs()
        val frameAt = snapshot.camera.timestampMs

        // --- freshness: the frame must be genuinely newer than this request's baseline -----------
        // A reset is the one legitimate case where the id goes backwards: the pipeline restarted and
        // numbering began again. It is reported as a reset, never silently accepted as "new".
        val resetDetected = synchronized(lock) { lastFrameId >= 0 && frameId < lastFrameId }
        if (resetDetected) {
            val previousId = lastFrameIdSeen()
            synchronized(lock) { lastFrameId = -1; lastFacts = null }
            markCompleted()
            return failure(ObservationOutcome.UNAVAILABLE, requestId, target,
                ObservationBlocker.CAMERA_RESET,
                "相机管线已重启（frameId $frameId < 上次 $previousId）；本次不作为有效新观察")
        }
        if (frameId <= baseline) {
            markCompleted()
            return failure(ObservationOutcome.TIMED_OUT, requestId, target,
                ObservationBlocker.NO_NEW_FRAME,
                "取到的帧不是新帧（frameId=$frameId 未超过请求基线 $baseline）")
        }
        if (frameAt == null || frameAt > completedAt) {
            markCompleted()
            return failure(ObservationOutcome.UNAVAILABLE, requestId, target,
                ObservationBlocker.CAMERA_NOT_READY, "帧缺少有效的采集时间戳")
        }
        if (frameAt > deadlineMs) {
            markCompleted()
            return failure(ObservationOutcome.TIMED_OUT, requestId, target,
                ObservationBlocker.NO_NEW_FRAME,
                "新画面在截止时间之后才被采集（frameAt=$frameAt > deadline=$deadlineMs）")
        }

        // --- camera health: a degraded pipeline is not an observation ----------------------------
        blockerFor(snapshot)?.let { blocker ->
            markCompleted()
            return failure(ObservationOutcome.UNAVAILABLE, requestId, target, blocker,
                healthDetail(blocker, snapshot))
        }

        val previous = synchronized(lock) { lastFacts }
        val facts = buildVisualFacts(snapshot, completedAt, source, previous, frame.detections).at(completedAt)
        currentCoroutineContext().ensureActive()
        if (!facts.observed) {
            synchronized(lock) { lastCompletedAtMs = completedAt; lastFrameId = frameId }
            return failure(ObservationOutcome.UNAVAILABLE, requestId, target,
                blockerFor(snapshot) ?: ObservationBlocker.CAMERA_NOT_READY,
                facts.unavailableReason ?: "画面不可用")
        }

        val filtered = filter(facts, target)
        synchronized(lock) {
            lastCompletedAtMs = completedAt
            lastFrameId = frameId
            lastFacts = filtered
        }
        return ObservationResult(ObservationOutcome.OBSERVED, requestId, target, filtered,
            frameId, completedAt - frameAt, null, describe(target, filtered))
    }

    private fun lastFrameIdSeen() = synchronized(lock) { lastFrameId }

    private fun markCompleted() = synchronized(lock) { lastCompletedAtMs = clock.nowMs() }

    /** A degraded pipeline is never a successful observation. */
    private fun blockerFor(snapshot: PerceptionSnapshot): ObservationBlocker? = when (snapshot.camera.health) {
        PerceptionHealth.RUNNING -> null
        PerceptionHealth.PERMISSION_DENIED -> ObservationBlocker.PERMISSION_DENIED
        PerceptionHealth.UNAVAILABLE -> ObservationBlocker.CAMERA_UNAVAILABLE
        PerceptionHealth.STOPPED -> ObservationBlocker.CAMERA_STOPPED
        PerceptionHealth.BUSY -> ObservationBlocker.CAMERA_BUSY
        PerceptionHealth.ERROR -> ObservationBlocker.CAMERA_ERROR
        PerceptionHealth.OBSCURED -> ObservationBlocker.CAMERA_OBSCURED
        PerceptionHealth.STARTING -> ObservationBlocker.CAMERA_NOT_READY
        PerceptionHealth.STALE -> ObservationBlocker.NO_NEW_FRAME
    }

    private fun healthDetail(blocker: ObservationBlocker, snapshot: PerceptionSnapshot): String {
        val error = snapshot.diagnostics.error
        return when (blocker) {
            ObservationBlocker.PERMISSION_DENIED -> "相机权限被拒绝，无法观察"
            ObservationBlocker.CAMERA_UNAVAILABLE -> "设备没有可用的相机，无法观察"
            ObservationBlocker.CAMERA_STOPPED -> "相机已停止（未持有相机所有权），无法观察"
            ObservationBlocker.CAMERA_BUSY -> "相机被其他程序占用，无法观察"
            ObservationBlocker.CAMERA_ERROR -> "相机管线报错，无法观察${error?.let { "：$it" } ?: ""}"
            ObservationBlocker.CAMERA_OBSCURED -> "镜头被遮挡或画面过暗，无法生成有效视觉事实"
            ObservationBlocker.CAMERA_NOT_READY -> "相机尚未就绪，没有可用的画面"
            ObservationBlocker.NO_NEW_FRAME -> "没有取得新的画面${error?.let { "（$it）" } ?: ""}"
            else -> "观察未能完成"
        }
    }

    private fun failure(outcome: ObservationOutcome, requestId: Long, target: ObservationTarget,
        blocker: ObservationBlocker, detail: String): ObservationResult = ObservationResult(
        outcome, requestId, target, VisualSceneFacts.neverObserved(detail), null, null, blocker, detail)

    /** Filtering never invents facts; it only narrows what the caller is shown. */
    private fun filter(facts: VisualSceneFacts, target: ObservationTarget): VisualSceneFacts = when (target) {
        ObservationTarget.Current -> facts
        ObservationTarget.TrackedTarget -> {
            if (facts.trackerId == null) facts.copy(personFacts = emptyList(),
                sceneSummary = "${facts.sceneSummary}（没有正在跟踪的目标）")
            else facts
        }
        is ObservationTarget.Directional -> {
            val matching = facts.detectedObjects.filter { it.direction == target.direction }
            facts.copy(detectedObjects = matching, personFacts = matching.filter { it.className == "person" },
                sceneSummary = if (matching.isEmpty())
                    "在画面${target.direction.screenName()}未识别到支持类别的物体；这不表示该方向安全或空旷。"
                else "在画面${target.direction.screenName()}识别到：" +
                    matching.groupingBy { it.className }.eachCount().entries.joinToString("、") { "${it.key}×${it.value}" } +
                    "。检测结果可能有误。")
        }
        is ObservationTarget.Named -> {
            // Use the reason-carrying match so "the detector cannot report that class" is not
            // reported as "I looked and it is not there". Those are different statements and only
            // one of them is true for an unsupported class.
            val match = facts.matchObjects(target.query)
            val matching = match.objects
            val summary = when (match.status) {
                ObjectMatchStatus.UNSUPPORTED_CLASS ->
                    "「${target.query}」不在当前检测模型的类别表内，我无法通过摄像头找到它；" +
                        "这不是「没有」，而是「看不到」。"
                ObjectMatchStatus.UNUSABLE_QUERY ->
                    "请告诉我一个具体的物体名称，例如椅子、瓶子、人。"
                ObjectMatchStatus.NOT_IN_FRAME -> {
                    val weak = if (match.weakDetections > 0)
                        "另有 ${match.weakDetections} 个疑似目标但置信度过低。" else ""
                    "最近一帧已分析，未找到「${target.query}」；这一类物体是可以识别的，" +
                        "但当前画面里没有达到置信度的目标。${weak}这不表示它不存在，也不表示前方安全。"
                }
                ObjectMatchStatus.FOUND -> {
                    val weak = if (match.weakDetections > 0)
                        "；另有 ${match.weakDetections} 个疑似目标置信度过低未计入" else ""
                    "找到 ${matching.size} 个「${target.query}」相关目标：" +
                        matching.joinToString("、") {
                            "${it.className}(${(it.confidence * 100).toInt()}%, 画面${it.direction.screenName()})"
                        } + weak
                }
            }
            facts.copy(detectedObjects = matching, personFacts = matching.filter { it.className == "person" },
                sceneSummary = summary)
        }
    }

    private fun describe(target: ObservationTarget, facts: VisualSceneFacts): String = when (target) {
        ObservationTarget.Current -> facts.sceneSummary
        ObservationTarget.TrackedTarget -> facts.trackerId?.let { "已重新观察跟踪目标 $it。${facts.sceneSummary}" }
            ?: "没有正在跟踪的目标；已返回当前画面。${facts.sceneSummary}"
        is ObservationTarget.Directional -> facts.sceneSummary
        is ObservationTarget.Named -> facts.sceneSummary
    }
}

/**
 * Screen-space naming. Deliberately says "画面左侧" rather than "左边", because with a mirrored
 * front camera the left of the picture is not the robot's left, and a model told "左边" will happily
 * repeat it as if it were a bearing.
 */
fun Direction.screenName(): String = when (this) {
    Direction.LEFT -> "左侧"
    Direction.RIGHT -> "右侧"
    Direction.CENTER -> "中间"
}

/** True when a validity/health pair represents a usable frame. */
internal fun usableFrame(snapshot: PerceptionSnapshot): Boolean =
    snapshot.camera.validity == ObservationValidity.VALID && snapshot.camera.health == PerceptionHealth.RUNNING
