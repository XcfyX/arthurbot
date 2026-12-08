package dev.mibot.core.vision.warning

import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.vision.semantics.ProjectionResult
import dev.mibot.core.vision.semantics.SemanticLayerConfig
import dev.mibot.core.vision.semantics.SemanticProjection
import dev.mibot.core.vision.semantics.VisionDetection
import dev.mibot.core.vision.semantics.VisionFrameContext
import dev.mibot.core.vision.semantics.WorldPoint2D

/**
 * Phase 1 manual-mode graded warnings (info / warn / stop-recommend).
 *
 * ## The one rule this file exists to keep
 *
 * A warning is **advice and evidence, never authority**. This module cannot:
 * - latch the vehicle, set `armed`, or issue ARM/STOP through any safety path;
 * - produce a motion command, PWM value, lease or H-bridge write.
 *
 * A test asserts that [WarningAdvisory] has no motion or safety actuator field at all, and that
 * every evaluation is pure over its inputs. The driver remains the only source of STOP, and the
 * existing STOP/watchdog/lease/ARM chain is untouched.
 *
 * Visibility geometry: [WarningConfig.horizontalFovDeg] and [WarningConfig.floorClearanceBoxFraction]
 * are placeholders (not a calibration). Contract: docs/contracts/system-contract.md §15
 * (`MANUAL-WARN/1`).
 */
enum class WarningLevel { NONE, INFO, WARN, STOP_RECOMMEND }

/** Stable reason codes; the UI/Brain may render the evidence with these, never as a command. */
enum class WarningReason {
    /** No frame, stale frame, or no pose: nothing trustworthy to warn about. */
    NO_EVIDENCE,
    /** A known-range object inside the advisory distance but outside the stop box. */
    OBJECT_IN_RANGE,
    /** A known-range object inside the stop box at advisory distance. */
    OBJECT_IN_STOP_BOX,
    /** A person (any range) in the stop box. */
    PERSON_IN_STOP_BOX,
    /** The detection is not projected because no measured range exists. */
    UNPROJECTED_DETECTION,
    /** Person you can see but cannot range. */
    PERSON_UNPROJECTED,
}

/** Points at why the level is what it is. Distances are `null` when unknown, never 0. */
data class WarningEvidence(
    val classId: String?,
    val label: String?,
    val rangeM: Double?,
    val bearingDeg: Double?,
    val confidence: Double?,
    val detectedAtMs: Long?,
)

/** Advisory output. Deliberately has no actuator, no permit and no latching field. */
data class WarningAdvisory(
    val level: WarningLevel,
    val reason: WarningReason,
    val message: String,
    val evidence: WarningEvidence?,
    val atMs: Long,
    val debounced: Boolean,
    val changed: Boolean,
)

/**
 * A hard assertion-shaped constant used by the contract and by tests: the code path that turns an
 * advisory into motion does not exist. That is encoded structurally: [WarningAdvisory] has no
 * PWM/motor/lease/arm fields, and [ManualWarningAdvisor] never returns a command.
 */
object WarningAuthority {
    const val ISSUES_MOTION_COMMANDS: Boolean = false
    const val LOCKS_VEHICLE: Boolean = false
    const val CAN_CLEAR_STOP: Boolean = false
}

data class WarningConfig(
    /** Advisory distance for a STOP_RECOMMEND; not a measured stopping distance. */
    val stopRecommendDistanceM: Double = 0.60,
    /** Below this, an object is no longer worth an INFO. */
    val infoDistanceM: Double = 1.50,
    val warnDistanceM: Double = 1.00,
    /** A detection must be inside the horizontal centre band to count as "in the way". */
    val stopBoxHalfWidthM: Double = 0.30,
    /** Normalized image band treated as the floor-contact region (placeholder). */
    val floorClearanceBoxFraction: Double = 0.55,
    val horizontalFovDeg: Double = 60.0,
    /** A person this close in the stop box always recommends stopping. */
    val personStopDistanceM: Double = 1.20,
    /** Frame/freshness bounds. */
    val maxDetectionAgeMs: Long = 2_500,
    val maxPoseSkewMs: Long = 150,
    /** Telemetry only: how long the surfaced level's evidence is considered current. */
    val debounceEvaluations: Int = 2,
    /** How long (ms) a level must persist before it is surfaced. */
    val debounceMs: Long = 400,
    /** Repeating the same advisory at most this often avoids nagging (0 = every change only). */
    val repeatIntervalMs: Long = 3_000,
) {
    init {
        require(stopRecommendDistanceM.isFinite() && stopRecommendDistanceM in 0.05..5.0)
        require(infoDistanceM.isFinite() && infoDistanceM in stopRecommendDistanceM..10.0)
        require(warnDistanceM.isFinite() && warnDistanceM in stopRecommendDistanceM..infoDistanceM)
        require(stopBoxHalfWidthM.isFinite() && stopBoxHalfWidthM in 0.05..3.0)
        require(floorClearanceBoxFraction.isFinite() && floorClearanceBoxFraction in 0.1..1.0)
        require(horizontalFovDeg.isFinite() && horizontalFovDeg in 10.0..180.0)
        require(personStopDistanceM.isFinite() && personStopDistanceM in 0.1..5.0)
        require(maxDetectionAgeMs in 1..60_000)
        require(maxPoseSkewMs in 0..2_000)
        require(debounceEvaluations in 0..20)
        require(debounceMs in 0..10_000)
        require(repeatIntervalMs in 0..60_000)
    }

    /** Highest applicable level for a projected obstacle at [rangeM] and lateral offset [lateralM]. */
    fun levelFor(rangeM: Double, lateralM: Double, isPerson: Boolean): WarningLevel = when {
        isPerson && lateralM <= stopBoxHalfWidthM && rangeM <= personStopDistanceM -> WarningLevel.STOP_RECOMMEND
        lateralM <= stopBoxHalfWidthM && rangeM <= stopRecommendDistanceM -> WarningLevel.STOP_RECOMMEND
        rangeM <= warnDistanceM -> WarningLevel.WARN
        rangeM <= infoDistanceM -> WarningLevel.INFO
        else -> WarningLevel.NONE
    }
}

/**
 * Stateful debounce only; it holds the last level and timestamps, nothing about the vehicle.
 */
class ManualWarningAdvisor(
    private val config: WarningConfig = WarningConfig(),
) {
    private var candidate: WarningLevel = WarningLevel.NONE
    private var candidateSinceMs: Long = -1L
    private var candidateCount = 0
    private var surfaced: WarningLevel = WarningLevel.NONE
    private var surfacedReason: WarningReason = WarningReason.NO_EVIDENCE
    private var surfacedAtMs: Long = -1L
    private var lastEmittedAtMs: Long = Long.MIN_VALUE
    private var lastEvaluationAtMs: Long = -1L

    /** The level most recently surfaced. Diagnostics only; never read by a safety path. */
    val currentLevel: WarningLevel get() = surfaced

    fun reset() {
        candidate = WarningLevel.NONE
        candidateSinceMs = -1L
        candidateCount = 0
        surfaced = WarningLevel.NONE
        surfacedReason = WarningReason.NO_EVIDENCE
        surfacedAtMs = -1L
        lastEmittedAtMs = Long.MIN_VALUE
        lastEvaluationAtMs = -1L
    }

    /**
     * Evaluate one frame. Pure with respect to the outside world: it reads its arguments only and
     * writes at most the debounce state of this instance. No command leaves this method.
     */
    @Synchronized
    fun evaluate(
        nowMs: Long,
        frame: VisionFrameContext?,
        detections: List<VisionDetection>,
        semanticConfig: SemanticLayerConfig = SemanticLayerConfig(),
        manualDriveActive: Boolean = true,
    ): WarningAdvisory {
        if (nowMs < 0 || (lastEvaluationAtMs >= 0 && nowMs < lastEvaluationAtMs)) {
            return emit(nowMs, WarningLevel.NONE, WarningReason.NO_EVIDENCE, "时钟无效或无新证据", null)
        }
        lastEvaluationAtMs = nowMs
        if (!manualDriveActive) {
            reset()
            return emit(nowMs, WarningLevel.NONE, WarningReason.NO_EVIDENCE,
                "非手动驾驶模式，视觉预警未启用", null)
        }
        if (frame == null) {
            return propose(nowMs, WarningLevel.NONE, WarningReason.NO_EVIDENCE,
                "没有可用的位姿，视觉预警关闭", null)
        }
        var bestLevel = WarningLevel.NONE
        var bestReason = WarningReason.NO_EVIDENCE
        var bestEvidence: WarningEvidence? = null
        var personUnprojected = false
        var unprojectedCount = 0
        val evaluated = ArrayList<Pair<VisionDetection, ProjectionResult.Projected>>(detections.size)
        for (detection in detections) {
            val result = SemanticProjection.project(nowMs, frame, detection,
                semanticConfig.copy(maxDetectionAgeMs = config.maxDetectionAgeMs,
                    maxPoseSkewMs = config.maxPoseSkewMs)
            )
            when (result) {
                is ProjectionResult.Rejected -> {
                    unprojectedCount++
                    if (result.reason != dev.mibot.core.vision.semantics.SemanticRejectReason.DETECTION_STALE &&
                        result.reason != dev.mibot.core.vision.semantics.SemanticRejectReason.POSE_STALE) {
                        if (isPerson(detection)) personUnprojected = true
                    }
                }
                is ProjectionResult.Projected -> evaluated += detection to result
            }
        }
        for ((detection, projected) in evaluated) {
            val world = projected.detection.world
            val range = projected.detection.rangeM
            if (world == null || range == null) {
                unprojectedCount++
                if (isPerson(detection)) personUnprojected = true
                continue
            }
            val lateral = lateralOffset(frame.pose, world, projected.detection.bearingDeg)
                ?: continue
            val person = isPerson(detection)
            val level = config.levelFor(range, lateral, person)
            if (level.ordinal > bestLevel.ordinal) {
                bestLevel = level
                bestReason = when {
                    level == WarningLevel.STOP_RECOMMEND && person && lateral <= config.stopBoxHalfWidthM &&
                        range <= config.personStopDistanceM -> WarningReason.PERSON_IN_STOP_BOX
                    level == WarningLevel.STOP_RECOMMEND -> WarningReason.OBJECT_IN_STOP_BOX
                    else -> WarningReason.OBJECT_IN_RANGE
                }
                bestEvidence = WarningEvidence(detection.classId, detection.label, range,
                    projected.detection.bearingDeg, detection.confidence, detection.capturedAtMs)
            }
        }
        if (bestLevel == WarningLevel.NONE) {
            bestReason = when {
                personUnprojected -> WarningReason.PERSON_UNPROJECTED
                unprojectedCount > 0 && detections.isNotEmpty() -> WarningReason.UNPROJECTED_DETECTION
                else -> WarningReason.NO_EVIDENCE
            }
            if (bestReason == WarningReason.PERSON_UNPROJECTED) {
                // A person you can see but cannot range is worth an INFO, never a STOP_RECOMMEND.
                bestLevel = WarningLevel.INFO
                val person = detections.firstOrNull { isPerson(it) }
                bestEvidence = person?.let {
                    WarningEvidence(it.classId, it.label, null, null, it.confidence, it.capturedAtMs)
                }
            }
        }
        return propose(nowMs, bestLevel, bestReason, messageFor(bestReason, bestLevel, bestEvidence), bestEvidence)
    }

    private fun propose(
        nowMs: Long,
        level: WarningLevel,
        reason: WarningReason,
        message: String,
        evidence: WarningEvidence?,
    ): WarningAdvisory {
        if (level != candidate) {
            candidate = level
            candidateSinceMs = nowMs
            candidateCount = 0
        }
        candidateCount++
        val heldLongEnough = candidateCount >= config.debounceEvaluations &&
            (candidateSinceMs < 0 || nowMs - candidateSinceMs >= config.debounceMs)
        if (!heldLongEnough) {
            return WarningAdvisory(surfaced, surfacedReason, "证据尚未稳定", evidence, nowMs,
                debounced = true, changed = false)
        }
        val changed = level != surfaced || reason != surfacedReason
        val dueForRepeat = lastEmittedAtMs == Long.MIN_VALUE ||
            nowMs - lastEmittedAtMs >= config.repeatIntervalMs
        if (!changed && !dueForRepeat) {
            return WarningAdvisory(surfaced, surfacedReason, message, evidence, nowMs,
                debounced = false, changed = false)
        }
        surfaced = level
        surfacedReason = reason
        surfacedAtMs = nowMs
        lastEmittedAtMs = nowMs
        return WarningAdvisory(level, reason, message, evidence, nowMs, debounced = false, changed = changed)
    }

    private fun emit(nowMs: Long, level: WarningLevel, reason: WarningReason, message: String,
        evidence: WarningEvidence?) =
        WarningAdvisory(level, reason, message, evidence, nowMs, debounced = true, changed = false)

    private fun lateralOffset(pose: Pose2D, world: WorldPoint2D, bearingDeg: Double?): Double? {
        if (bearingDeg == null) return null
        val dx = world.xM - pose.xM
        val dy = world.yM - pose.yM
        val c = kotlin.math.cos(pose.yawRad)
        val s = kotlin.math.sin(pose.yawRad)
        // Robot-frame y is left; lateral is the absolute sideways offset from the forward axis.
        val robotY = -dx * s + dy * c
        return kotlin.math.abs(robotY)
    }

    private fun isPerson(detection: VisionDetection): Boolean {
        val id = detection.classId.lowercase()
        val label = detection.label.lowercase()
        return id == "person" || id == "human" || label == "人" || label.contains("person") ||
            label.contains("人")
    }

    private fun messageFor(reason: WarningReason, level: WarningLevel,
        evidence: WarningEvidence?): String = when (reason) {
        WarningReason.PERSON_IN_STOP_BOX ->
            "前方${evidence?.rangeM?.let { "约 %.1f 米处".format(java.util.Locale.ROOT, it) } ?: ""}有人，建议停车"
        WarningReason.OBJECT_IN_STOP_BOX ->
            "正前方有障碍物，建议停车"
        WarningReason.OBJECT_IN_RANGE -> when (level) {
            WarningLevel.WARN -> "前方较近处有物体"
            WarningLevel.INFO -> "前方有物体"
            else -> "前方有物体"
        }
        WarningReason.PERSON_UNPROJECTED -> "画面中有人，但缺少距离信息"
        WarningReason.UNPROJECTED_DETECTION -> "有检测结果但缺少距离，未按障碍处理"
        WarningReason.NO_EVIDENCE -> "没有可用的视觉证据"
    }
}
