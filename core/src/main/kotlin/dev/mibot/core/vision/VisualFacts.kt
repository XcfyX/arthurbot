package dev.mibot.core.vision

import dev.mibot.core.perception.CameraFrameState
import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionSnapshot
import dev.mibot.core.perception.VisualRiskState
import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.Direction
import kotlin.math.abs

/**
 * Structured, time-bounded visual facts that a language model is allowed to read.
 *
 * Why this type exists instead of handing the model raw `PerceptionInfo`:
 *  - The model must never see a detection without its **age**. A box captured 30 seconds ago is not
 *    an observation; it is history. Every fact here carries [observedAtMs] and can be re-checked
 *    with [isFreshAt].
 *  - The model must be able to tell "I looked and saw nothing" apart from "I did not look".
 *    [VisualSceneFacts.observed] distinguishes the two; `detectedObjects.isEmpty() && observed`
 *    means "a fresh frame was analysed and no supported category was found", which is still NOT a
 *    claim that the space is empty or safe.
 *  - Provenance travels with the fact ([source]) so a downstream consumer can tell a real camera
 *    from a replay fixture.
 *
 * Iron law restated here because this is the type most likely to be misused:
 * **absence of a detection is not evidence of free space.** There is deliberately no member on any
 * type in this file that yields CLEAR/FREE, and none of these types is a
 * [dev.mibot.core.safety.MotionEvidence].
 */

/** Where a set of visual facts came from. A replay/fixture source must never be mistaken for live. */
enum class VisualFactSource {
    /** Live camera frame analysed on device. */
    LIVE_CAMERA,

    /** A recorded frame sequence replayed for testing. Explicitly not a live observation. */
    REPLAY_FIXTURE,

    /** Deterministic synthetic data used by tests. */
    SYNTHETIC,
}

/** A single object fact, already normalised and clipped, with its own age. */
data class ObjectFact(
    val className: String,
    val confidence: Double,
    val box: BoundingBox,
    /** Horizontal centre in normalised upright, unmirrored camera space. */
    val centerX: Double = box.centerX,
    /** Vertical centre; a larger value means "lower in frame" i.e. usually nearer to the ground. */
    val centerY: Double = box.centerY,
    /** Height as a fraction of frame height; a cheap, uncalibrated "apparent size". */
    val apparentHeight: Double = box.bottom - box.top,
) {
    init {
        require(className.isNotBlank() && className.length <= 80) { "ObjectFact needs a bounded class name" }
        require(confidence.isFinite() && confidence in 0.0..1.0) { "confidence must be in [0,1], was $confidence" }
        require(centerX.isFinite() && centerY.isFinite()) { "centres must be finite" }
        require(apparentHeight.isFinite() && apparentHeight >= 0.0) { "apparentHeight must be finite and >= 0" }
    }

    /** Coarse direction bucket. Camera-space only; it is not a bearing in metres. */
    val direction: Direction get() = when {
        centerX < 1.0 / 3.0 -> Direction.LEFT
        centerX > 2.0 / 3.0 -> Direction.RIGHT
        else -> Direction.CENTER
    }

    /** True when the object touches the bottom edge of the frame, i.e. likely on the ground plane. */
    val touchesGroundPlane: Boolean get() = box.bottom >= 0.97

    companion object {
        /** Reject the shapes a detector sometimes emits: collapsed, inverted, degenerate, non-finite. */
        fun of(detection: DetectedObject): ObjectFact? {
            val box = detection.boundingBox
            if (!detection.confidence.isFinite() || detection.confidence !in 0.0..1.0) return null
            if (detection.className.isBlank() || detection.className.length > 80) return null
            val values = listOf(box.left, box.top, box.right, box.bottom)
            if (values.any { !it.isFinite() }) return null
            if (box.left >= box.right || box.top >= box.bottom) return null
            if (box.right - box.left < MIN_EXTENT || box.bottom - box.top < MIN_EXTENT) return null
            return ObjectFact(detection.className, detection.confidence, box)
        }

        /** A box smaller than this fraction of the frame carries no usable spatial information. */
        const val MIN_EXTENT = 0.004
    }
}

/**
 * One object's motion between two observations. Purely image-space.
 *
 * [relativeApproach] is a *sign convention*, not a speed: positive means the object's box is
 * getting larger and/or moving toward the frame centre, which is consistent with the object getting
 * closer **or** the robot driving toward it. It is not metres per second and it is not a
 * time-to-collision. No consumer may treat it as a stopping distance.
 */
data class ObjectMotion(
    val className: String,
    val fromMs: Long,
    val toMs: Long,
    val deltaCenterX: Double,
    val deltaCenterY: Double,
    val apparentHeightRatio: Double?,
    val relativeApproach: Double?,
) {
    init {
        require(toMs >= fromMs) { "motion window must be forward in time" }
        require(deltaCenterX.isFinite() && deltaCenterY.isFinite()) { "deltas must be finite" }
    }

    val elapsedMs: Long get() = toMs - fromMs
}

/** Freshness verdict for a fact set. Consumers branch on this instead of guessing. */
enum class FactFreshness { FRESH, STALE, NEVER_OBSERVED }

/**
 * The complete structured visual picture at one instant.
 *
 * @param observedAtMs monotonic capture time of the newest frame these facts derive from, or null
 *   when no frame has ever been analysed.
 * @param validUntilMs exclusive upper bound; after this the facts are STALE regardless of content.
 * @param detectedObjects non-empty only when a fresh frame was actually analysed.
 * @param sceneSummary short human-readable description built from the facts, never from a model.
 */
data class VisualSceneFacts(
    val observedAtMs: Long?,
    val validUntilMs: Long?,
    val source: VisualFactSource,
    val camera: CameraFrameState,
    val detectedObjects: List<ObjectFact>,
    val personFacts: List<ObjectFact>,
    val motion: List<ObjectMotion>,
    val trackerId: String?,
    val sceneSummary: String,
    /** True only when a frame was genuinely analysed. False means "I have not looked". */
    val observed: Boolean,
    /** Free-text reason when [observed] is false or the camera is degraded. */
    val unavailableReason: String?,
) {
    init {
        require(observedAtMs == null || observedAtMs >= 0) { "observedAtMs must be >= 0 when present" }
        require(!observed || observedAtMs != null) { "observed facts must carry an observation time" }
        require(validUntilMs == null || observedAtMs == null || validUntilMs >= observedAtMs) {
            "validUntilMs must not precede observedAtMs"
        }
    }

    fun freshness(nowMs: Long): FactFreshness {
        val at = observedAtMs ?: return FactFreshness.NEVER_OBSERVED
        val until = validUntilMs ?: return FactFreshness.NEVER_OBSERVED
        return if (nowMs in at..until && observed) FactFreshness.FRESH else FactFreshness.STALE
    }

    fun isFreshAt(nowMs: Long): Boolean = freshness(nowMs) == FactFreshness.FRESH

    /**
     * Age-bounded copy. Stale facts keep their timestamps but drop every spatial claim, because a
     * remembered box position is not a current observation. The returned facts are still
     * [observed] == true only if the frame was fresh; otherwise this degrades to "not observed now".
     */
    fun at(nowMs: Long): VisualSceneFacts {
        require(nowMs >= 0) { "monotonic time required" }
        if (isFreshAt(nowMs)) return this
        return copy(
            detectedObjects = emptyList(),
            personFacts = emptyList(),
            motion = emptyList(),
            trackerId = null,
            observed = false,
            unavailableReason = unavailableReason ?: "视觉事实已过期：最近一次观察在 ${observedAtMs?.let { "${nowMs - it}ms 前" } ?: "从未发生"}",
        )
    }

    /**
     * Objects matching a user-facing name, resolved through [ObjectNameResolver].
     *
     * The resolver is what makes Chinese input work: the detector emits `chair`, the user says 椅子,
     * and a plain substring comparison between those two always fails. It also keeps "I cannot detect
     * that class" separate from "I looked and it is not there", which a raw filter cannot express.
     */
    fun objectsMatching(query: String): List<ObjectFact> = when (val resolved = ObjectNameResolver.resolve(query)) {
        is ObjectQuery.Resolved -> detectedObjects.filter {
            it.className.lowercase() in resolved.classes && it.confidence >= MIN_REPORTABLE_CONFIDENCE
        }
        // An unsupported or unusable name has no matching objects by definition; the caller is
        // expected to ask [ObjectNameResolver.resolve] itself to report the reason.
        is ObjectQuery.Unsupported -> emptyList()
        is ObjectQuery.Unusable -> emptyList()
    }

    /**
     * Match with the reason, for callers that must report *why* nothing was found.
     *
     * Distinguishing "unsupported class" from "not present in this frame" is the difference between
     * an honest capability limit and a false claim of absence.
     */
    fun matchObjects(query: String): ObjectMatch = when (val resolved = ObjectNameResolver.resolve(query)) {
        is ObjectQuery.Resolved -> {
            // A confidence floor keeps a weak detection from being reported as a confident find.
            val hits = detectedObjects.filter { it.className.lowercase() in resolved.classes }
            val strong = hits.filter { it.confidence >= MIN_REPORTABLE_CONFIDENCE }
            ObjectMatch(resolved.query, resolved.classes, strong, hits.size - strong.size,
                ObjectMatchStatus.FOUND.takeIf { strong.isNotEmpty() } ?: ObjectMatchStatus.NOT_IN_FRAME)
        }
        is ObjectQuery.Unsupported -> ObjectMatch(query, emptySet(), emptyList(), 0, ObjectMatchStatus.UNSUPPORTED_CLASS)
        is ObjectQuery.Unusable -> ObjectMatch(query, emptySet(), emptyList(), 0, ObjectMatchStatus.UNUSABLE_QUERY)
    }

    companion object {
        /**
         * Detections below this confidence are not reported as finds.
         *
         * A quantised detector on a phone produces weak boxes on textured background; reporting those
         * as "found" is how a robot ends up confidently announcing a chair that is a shadow.
         */
        const val MIN_REPORTABLE_CONFIDENCE = 0.40

        /** Nothing has ever been observed. Distinct from "observed and saw nothing". */
        fun neverObserved(reason: String, camera: CameraFrameState = CameraFrameState(
            frameId = -1, timestampMs = null, validity = ObservationValidity.UNKNOWN,
            health = dev.mibot.core.perception.PerceptionHealth.STARTING,
            frontCamera = null, rotationDegrees = null, mirrored = false,
        )) = VisualSceneFacts(null, null, VisualFactSource.LIVE_CAMERA, camera, emptyList(), emptyList(),
            emptyList(), null, "尚未进行任何视觉观察。", false, reason)

        /** A fresh frame was analysed and contained no supported category. Still not "safe". */
        fun observedEmpty(observedAtMs: Long, validUntilMs: Long, source: VisualFactSource, camera: CameraFrameState) =
            VisualSceneFacts(observedAtMs, validUntilMs, source, camera, emptyList(), emptyList(), emptyList(),
                null, "最近一帧已分析，未识别到支持类别的物体；这不表示场景为空或前方安全。", true, null)
    }
}

/**
 * Build structured facts from a perception snapshot plus the previous facts, so image-space motion
 * can be derived. Pure function: same inputs, same output, no hidden clock.
 *
 * @param nowMs monotonic now, used only to stamp the validity window.
 * @param previous the fact set from the prior frame, if any, for motion derivation.
 * @param detections the frame's full detection list. `PerceptionSnapshot` deliberately carries only
 *   the primary person, so the Android layer passes the frame's real detection set here; omitting it
 *   degrades to the snapshot's own (much narrower) view rather than inventing objects.
 */
fun buildVisualFacts(
    snapshot: PerceptionSnapshot,
    nowMs: Long,
    source: VisualFactSource = VisualFactSource.LIVE_CAMERA,
    previous: VisualSceneFacts? = null,
    detections: List<DetectedObject> = emptyList(),
): VisualSceneFacts {
    require(nowMs >= 0) { "monotonic time required" }
    val camera = snapshot.camera
    if (!camera.isFreshAt(nowMs)) {
        return VisualSceneFacts.neverObserved(
            reason = when {
                camera.validity == ObservationValidity.UNKNOWN -> "相机不可用或未就绪：${snapshot.diagnostics.error ?: "未知原因"}"
                else -> "相机画面已过期；没有生成视觉事实"
            },
            camera = camera,
        )
    }
    val at = camera.timestampMs!!
    val objects = mergeDetections(detections, snapshot).mapNotNull { ObjectFact.of(it) }
    // The confidence floor is applied once here so every consumer of the derived views (people,
    // motion trends, the model-facing summary) agrees on what counts as a reportable object.
    // `detectedObjects` itself keeps the weak boxes so `matchObjects` can still say "I saw
    // something that might be a chair but was not sure".
    val reportable = objects.filter { it.confidence >= VisualSceneFacts.MIN_REPORTABLE_CONFIDENCE }
    val persons = reportable.filter { it.className.equals("person", ignoreCase = true) }
    val motion = deriveMotion(reportable, previous?.takeIf { it.observed }, at)
    val summary = summarize(objects, reportable, persons, snapshot, motion)
    return VisualSceneFacts(
        observedAtMs = at,
        validUntilMs = at + (camera.validUntilMs!! - at).coerceAtLeast(0),
        source = source,
        camera = camera,
        detectedObjects = objects,
        personFacts = persons,
        motion = motion,
        trackerId = snapshot.attentionTarget?.trackingId,
        sceneSummary = summary,
        observed = true,
        unavailableReason = null,
    )
}

/**
 * Prefer the caller-supplied full detection set; fall back to what the snapshot exposes. Dedup by
 * class + box so a person present in both lists is not counted twice.
 */
private fun mergeDetections(detections: List<DetectedObject>, snapshot: PerceptionSnapshot): List<DetectedObject> {
    if (detections.isNotEmpty()) return detections
    return snapshot.exposedObjects()
}

/**
 * Objects the snapshot itself exposes. `PerceptionSnapshot` keeps only the primary person.
 *
 * The attention target is deliberately **not** re-materialised as a detection: a tracker carries a
 * centre point, not a real box or a class. Inventing a fixed-size `person` box from it used to make
 * the fact layer report a person nobody detected and derive a fake "getting closer" trend from the
 * placeholder's size. The tracker id is still exported ([VisualSceneFacts.trackerId]); only the
 * fabricated detection is gone.
 */
private fun PerceptionSnapshot.exposedObjects(): List<DetectedObject> =
    listOfNotNull(primaryPerson).distinctBy { it.className to it.boundingBox }

/**
 * Image-space motion between the previous and current object sets, matched by class name only.
 * This is a deliberately weak matcher: without appearance features a class-name match can pair two
 * different chairs, so the result is reported as a *trend* and never as a per-object trajectory.
 */
private fun deriveMotion(current: List<ObjectFact>, previous: VisualSceneFacts?, nowMs: Long): List<ObjectMotion> {
    val prev = previous ?: return emptyList()
    val prevAt = prev.observedAtMs ?: return emptyList()
    if (nowMs <= prevAt) return emptyList()
    // A weak previous box must not become the baseline for a confident current one: pairing them
    // would report motion for an object that was never reliably seen.
    val previousByClass = prev.detectedObjects
        .filter { it.confidence >= VisualSceneFacts.MIN_REPORTABLE_CONFIDENCE }
        .groupBy { it.className.lowercase() }
    return current.mapNotNull { fact ->
        val candidate = previousByClass[fact.className.lowercase()]?.minByOrNull { previous ->
            abs(previous.centerX - fact.centerX) + abs(previous.centerY - fact.centerY)
        } ?: return@mapNotNull null
        val ratio = if (candidate.apparentHeight > 0.0) fact.apparentHeight / candidate.apparentHeight else null
        val approach = ratio?.minus(1.0)
        ObjectMotion(
            className = fact.className,
            fromMs = prevAt,
            toMs = nowMs,
            deltaCenterX = fact.centerX - candidate.centerX,
            deltaCenterY = fact.centerY - candidate.centerY,
            apparentHeightRatio = ratio,
            relativeApproach = approach,
        )
    }
}

private fun summarize(objects: List<ObjectFact>, reportable: List<ObjectFact>, persons: List<ObjectFact>,
    snapshot: PerceptionSnapshot, motion: List<ObjectMotion>): String {
    if (objects.isEmpty()) {
        return "最近一帧已分析，未识别到支持类别的物体；这不表示场景为空或前方安全。"
    }
    if (reportable.isEmpty()) {
        return "最近一帧只识别到 ${objects.size} 个低置信度目标（低于 ${(VisualSceneFacts.MIN_REPORTABLE_CONFIDENCE * 100).toInt()}%），" +
            "不作为可用检测报告；这不表示场景为空或前方安全。"
    }
    val counts = reportable.groupingBy { it.className }.eachCount()
        .entries.joinToString("、") { "${it.key}×${it.value}" }
    val personPart = when {
        persons.isEmpty() -> "画面中未识别到人物"
        persons.size == 1 -> "画面中有 1 个人"
        else -> "画面中有 ${persons.size} 个人"
    }
    val approach = motion.filter { (it.relativeApproach ?: 0.0) > 0.05 && it.className == "person" }
        .maxByOrNull { it.relativeApproach ?: 0.0 }
    val approachPart = approach?.let { "；最近 ${it.elapsedMs}ms 内人物在画面中变大，可能正在靠近（图像空间趋势，不是米制距离）" }.orEmpty()
    val riskPart = snapshot.visualRisk.zones
        .filter { it.state == VisualRiskState.BLOCKED }
        .joinToString("、") { it.direction.name }
        .takeIf { it.isNotEmpty() }
        ?.let { "；以下方向检测到疑似遮挡：$it（二维启发式，非深度测距）" }
        .orEmpty()
    return "最近一帧识别到：$counts；$personPart$approachPart$riskPart。检测结果可能有误。"
}

/** Outcome of a named-object search, including why it came out that way. */
enum class ObjectMatchStatus {
    /** At least one detection of the requested class passed the confidence floor. */
    FOUND,

    /** The class is detectable, but nothing of it is in this frame. */
    NOT_IN_FRAME,

    /** The detector cannot report this class at all, so no search was possible. */
    UNSUPPORTED_CLASS,

    /** The query was empty or not a usable object name. */
    UNUSABLE_QUERY,
}

/**
 * A named-object search result.
 *
 * [weakDetections] counts boxes that matched the class but fell below the confidence floor. They are
 * reported separately rather than dropped, because "I saw something that might be a chair but was not
 * sure" is a different statement from "no chair", and the user is entitled to the difference.
 */
data class ObjectMatch(
    val query: String,
    val resolvedClasses: Set<String>,
    val objects: List<ObjectFact>,
    val weakDetections: Int,
    val status: ObjectMatchStatus,
) {
    init {
        require(weakDetections >= 0) { "weakDetections must be >= 0" }
    }

    val found: Boolean get() = status == ObjectMatchStatus.FOUND
}
