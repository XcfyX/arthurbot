package dev.mibot.core.vision.semantics

import com.google.gson.GsonBuilder
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.vision.cloudvlm.MAX_VLM_DESCRIPTION_CHARS
import dev.mibot.core.vision.cloudvlm.VlmProvenance
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Phase 1 vision semantics: detections become world-space annotations in a layer that is
 * completely separate from the occupancy grid.
 *
 * ## What this file does not do
 *
 * - It never takes an [dev.mibot.core.navigation.mapping.OccupancyGrid], never writes one and
 *   never produces anything a planner treats as a motion decision. The only influence constant is
 *   [SemanticMotionInfluence.NONE].
 * - It never opens a camera and never runs a detector. Detection input is already-produced facts.
 * - Unknown data stays `null`. A missing range is not projected to a made-up world point; the
 *   annotation is kept without a coordinate and the projection method says why.
 *
 * Contract: docs/contracts/system-contract.md §4 (`VISION-ANN/1`) and §15 (`VISION-SEM/1`).
 */
enum class AnnotationSource { LOCAL, CLOUD }

/** What a semantic annotation is allowed to change in driving. There is exactly one answer. */
enum class SemanticMotionInfluence { NONE }

/** Stable reasons a detection was not folded into the layer. */
enum class SemanticRejectReason {
    DETECTION_INVALID,
    /** Below [SemanticLayerConfig.minReportableConfidence]; not evidence of anything. */
    LOW_CONFIDENCE,
    DETECTION_FROM_FUTURE,
    DETECTION_STALE,
    FRAME_INVALID,
    EPOCH_MISMATCH,
    CLOCK_BACKWARDS,
    RANGE_INVALID,
    RANGE_OUT_OF_LIMIT,
    POSE_STALE,
}

/** A world point in metres, same frame as [Pose2D] (+X forward at yaw 0, +Y left, CCW positive). */
data class WorldPoint2D(val xM: Double, val yM: Double) {
    init { require(xM.isFinite() && yM.isFinite()) { "world point must be finite" } }
}

/** Normalized upright/unmirrored image box, matching `VisionFact`'s coordinate space. */
data class NormalizedBox(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init {
        require(listOf(left, top, right, bottom).all { it.isFinite() && it in 0.0..1.0 })
        require(left < right && top < bottom) { "box must have positive width and height" }
    }
    val centerX: Double get() = (left + right) / 2.0
    val centerY: Double get() = (top + bottom) / 2.0
}

/** Cloud VLM note attached to an annotation. Text only; the image itself is not retained here. */
data class SemanticVlmNote(
    val model: String,
    val prompt: String,
    val description: String,
    val thumbRef: String? = null,
    val atMs: Long,
    /**
     * Where the text came from. A mock/synthetic note is kept for UI development but must not make
     * the annotation look like a real cloud observation. Deliberately has no default: every
     * construction path must state its provenance, so a mock reply cannot silently pass as real.
     */
    val provenance: VlmProvenance,
) {
    init {
        require(model.isNotBlank() && model.length <= 80)
        require(prompt.length <= 400)
        // Same bound as VlmDescription, so a valid VLM result can always become a note.
        require(description.length <= MAX_VLM_DESCRIPTION_CHARS)
        require(thumbRef == null || thumbRef.length <= 160)
        require(atMs >= 0)
    }
}

/**
 * One already-produced detection ready to be projected.
 *
 * [rangeM] and [bearingDeg] are optional on purpose: the detector may know a class and a box but
 * not a distance. `null` means unknown, never `0`.
 *
 * [bearingDeg] is **camera-relative**, CCW positive from the image centre; when null it is derived
 * from the box centre using [SemanticLayerConfig.horizontalFovDeg] (a placeholder, not a
 * calibration).
 */
data class VisionDetection(
    val classId: String,
    val label: String,
    val confidence: Double,
    val bbox: NormalizedBox,
    val rangeM: Double? = null,
    val bearingDeg: Double? = null,
    val capturedAtMs: Long,
    val source: AnnotationSource = AnnotationSource.LOCAL,
    val vlm: SemanticVlmNote? = null,
) {
    init {
        require(classId.isNotBlank() && classId.length <= 64)
        require(label.isNotBlank() && label.length <= 80)
        require(confidence.isFinite() && confidence in 0.0..1.0)
        require(capturedAtMs >= 0)
        require(rangeM == null || rangeM.isFinite())
        require(bearingDeg == null || bearingDeg.isFinite())
    }
}

/** Robot pose and mount orientation that were in force when the frame was captured. */
data class VisionFrameContext(
    val pose: Pose2D,
    val epoch: String,
    val poseAtMs: Long,
    val mapId: String? = null,
    val gimbalYawRad: Double = 0.0,
    val cameraMountYawRad: Double = 0.0,
) {
    init {
        require(pose.isFinite) { "pose must be finite" }
        require(epoch.isNotBlank() && epoch.length <= 120)
        require(poseAtMs >= 0)
        require(mapId == null || mapId.length <= 120)
        require(gimbalYawRad.isFinite() && cameraMountYawRad.isFinite())
    }
}

/** One point of a track, kept only to show a short recent path. */
data class TrackSample(val xM: Double, val yM: Double, val atMs: Long) {
    init {
        require(xM.isFinite() && yM.isFinite() && atMs >= 0)
    }
}

/** An annotation as stored and exposed to UI/Brain. Immutable. */
data class SemanticAnnotation(
    val id: String,
    val mapId: String?,
    val epoch: String,
    val classId: String,
    val label: String,
    val confidence: Double,
    /** `null` when no measured range exists: no world coordinate is invented. */
    val world: WorldPoint2D?,
    /** Sight-line yaw in world radians; not the object's own heading. */
    val worldYawRad: Double?,
    /** Camera-relative bearing used for the projection (derived when the input had none). */
    val cameraBearingDeg: Double,
    /** World bearing of the sight line in degrees, CCW from +X. */
    val bearingDeg: Double?,
    val rangeM: Double?,
    val bbox: NormalizedBox,
    val firstSeenAtMs: Long,
    val lastSeenAtMs: Long,
    val seenCount: Long,
    val source: AnnotationSource,
    val vlm: SemanticVlmNote?,
    val dedupeKey: String,
    val ttlSec: Long,
    val samples: List<TrackSample>,
) {
    val projected: Boolean get() = world != null
    val expiredAtMs: Long get() = lastSeenAtMs + ttlSec * 1000
}

/** Detections refused before projection, with the reason preserved. */
data class RejectedDetection(
    val detection: VisionDetection,
    val reason: SemanticRejectReason,
    val detail: String,
)

data class SemanticIngestResult(
    val epoch: String?,
    val created: Int,
    val merged: Int,
    val expired: Int,
    val rejected: List<RejectedDetection>,
    val revision: Long,
) {
    val accepted: Int get() = created + merged
    val ok: Boolean get() = rejected.isEmpty()
}

/** Immutable view of the layer. Can be held indefinitely by UI/Brain consumers. */
data class SemanticSnapshot(
    val epoch: String?,
    val mapId: String?,
    val revision: Long,
    val annotations: List<SemanticAnnotation>,
    val expiredCount: Long,
    val motionInfluence: SemanticMotionInfluence = SemanticMotionInfluence.NONE,
    /**
     * True when [VisionSemanticLayer.obstacleEvidenceCells] can hand out advisory cells. This is
     * deliberately separate from [motionInfluence]: evidence export is not a driving permission.
     */
    val evidenceExportEnabled: Boolean = false,
    /** How many live annotations would be offered as advisory cells right now. */
    val evidenceCandidateCount: Int = 0,
) {
    val projectedCount: Int get() = annotations.count { it.projected }
    val unprojectedCount: Int get() = annotations.size - projectedCount
}

/** A grid cell that a caller *may* inject as a transient dynamic obstacle. Never written to a grid. */
data class SemanticEvidenceCell(val cellXM: Double, val cellYM: Double, val classId: String, val annotationId: String) {
    init { require(cellXM.isFinite() && cellYM.isFinite()) }
}

data class SemanticLayerConfig(
    /** Contract default is 600 s. */
    val ttlMs: Long = 600_000,
    val dedupeCellM: Double = 0.5,
    val maxAnnotations: Int = 2048,
    val maxSamplesPerTrack: Int = 32,
    val sampleMinMoveM: Double = 0.10,
    val sampleMinIntervalMs: Long = 500,
    /** A detection older than this is not evidence about now. */
    val maxDetectionAgeMs: Long = 2500,
    /** Detections below this confidence are not reported; matches the visual fact layer (B3-24). */
    val minReportableConfidence: Double = 0.40,
    /**
     * A detection older than this is not offered as *current* obstacle evidence even when the
     * annotation TTL (600 s) has not run out yet. Same horizon as [maxDetectionAgeMs].
     */
    val evidenceMaxAgeMs: Long = 2500,
    /** Pose and capture must describe the same instant. */
    val maxPoseSkewMs: Long = 150,
    val maxRangeM: Double = 8.0,
    /**
     * Placeholder horizontal field of view used only to derive a bearing from a box centre.
     * Not a calibration; recorded as such in §15.
     */
    val horizontalFovDeg: Double = 60.0,
    /** Vision avoidance is OFF by default: identification and annotation only. */
    val visionAvoidanceEnabled: Boolean = false,
) {
    init {
        require(ttlMs in 1_000..86_400_000)
        require(dedupeCellM.isFinite() && dedupeCellM in 0.10..5.0)
        require(maxAnnotations in 1..100_000)
        require(maxSamplesPerTrack in 0..1024)
        require(sampleMinMoveM.isFinite() && sampleMinMoveM in 0.0..5.0)
        require(sampleMinIntervalMs in 0..60_000)
        require(maxDetectionAgeMs in 1..60_000)
        require(minReportableConfidence.isFinite() && minReportableConfidence in 0.40..1.0) {
            "minReportableConfidence may be raised but never lowered below the 0.40 product floor"
        }
        require(evidenceMaxAgeMs in 1..60_000)
        require(maxPoseSkewMs in 0..2_000)
        require(maxRangeM.isFinite() && maxRangeM in 0.5..50.0)
        require(horizontalFovDeg.isFinite() && horizontalFovDeg in 10.0..180.0)
    }
}

/** Projection result before it becomes an annotation. */
data class ProjectedDetection(
    val world: WorldPoint2D?,
    val worldYawRad: Double?,
    val bearingDeg: Double?,
    val cameraBearingRad: Double,
    val rangeM: Double?,
)

sealed interface ProjectionResult {
    data class Projected(val detection: ProjectedDetection) : ProjectionResult
    data class Rejected(val reason: SemanticRejectReason, val detail: String) : ProjectionResult
}

object SemanticProjection {
    private const val TWO_PI = 2.0 * PI

    /**
     * Project one detection with the frame's pose and mount orientation.
     *
     * World bearing = pose yaw + camera mount yaw + gimbal yaw + camera bearing. The gimbal sign
     * convention (CCW positive) is an assumption recorded in §15; the drive layer has never
     * measured direction on hardware.
     */
    fun project(
        nowMs: Long,
        frame: VisionFrameContext,
        detection: VisionDetection,
        config: SemanticLayerConfig = SemanticLayerConfig(),
    ): ProjectionResult {
        if (nowMs < 0) return rejected(SemanticRejectReason.FRAME_INVALID, "negative clock")
        if (frame.epoch.isBlank() || !frame.pose.isFinite) {
            return rejected(SemanticRejectReason.FRAME_INVALID, "frame pose/epoch invalid")
        }
        if (detection.confidence < config.minReportableConfidence) {
            return rejected(SemanticRejectReason.LOW_CONFIDENCE,
                "confidence=${detection.confidence} < ${config.minReportableConfidence}")
        }
        if (detection.capturedAtMs > nowMs) {
            return rejected(SemanticRejectReason.DETECTION_FROM_FUTURE, "capturedAtMs=${
                detection.capturedAtMs} > now=$nowMs")
        }
        val ageMs = nowMs - detection.capturedAtMs
        if (ageMs > config.maxDetectionAgeMs) {
            return rejected(SemanticRejectReason.DETECTION_STALE, "ageMs=$ageMs > ${
                config.maxDetectionAgeMs}")
        }
        val skewMs = kotlin.math.abs(frame.poseAtMs - detection.capturedAtMs)
        if (skewMs > config.maxPoseSkewMs) {
            return rejected(SemanticRejectReason.POSE_STALE, "pose skew ${skewMs}ms > ${
                config.maxPoseSkewMs}ms")
        }
        val range = detection.rangeM
        if (range != null) {
            if (range <= 0.0) {
                return rejected(SemanticRejectReason.RANGE_INVALID, "rangeM must be > 0 when present")
            }
            if (range > config.maxRangeM) {
                return rejected(SemanticRejectReason.RANGE_OUT_OF_LIMIT, "rangeM=$range > ${
                    config.maxRangeM}")
            }
        }
        val cameraBearingRad = detection.bearingDeg?.let { Math.toRadians(it) }
            ?: derivedCameraBearingRad(detection.bbox, config.horizontalFovDeg)
        val worldBearingRad = normalize(frame.pose.yawRad + frame.cameraMountYawRad +
            frame.gimbalYawRad + cameraBearingRad)
        val world = range?.let {
            WorldPoint2D(
                xM = frame.pose.xM + it * cos(worldBearingRad),
                yM = frame.pose.yM + it * sin(worldBearingRad),
            )
        }
        return ProjectionResult.Projected(
            ProjectedDetection(
                world = world,
                worldYawRad = if (world != null) worldBearingRad else null,
                bearingDeg = if (world != null) Math.toDegrees(worldBearingRad) else null,
                cameraBearingRad = cameraBearingRad,
                rangeM = range,
            )
        )
    }

    /**
     * Camera-relative bearing from a normalized box centre: centre of frame is 0, right of frame
     * is a clockwise (negative) bearing because +Y is left in the robot frame.
     */
    fun derivedCameraBearingRad(bbox: NormalizedBox, horizontalFovDeg: Double): Double {
        require(horizontalFovDeg.isFinite() && horizontalFovDeg in 10.0..180.0)
        val fraction = bbox.centerX - 0.5
        return Math.toRadians(-fraction * horizontalFovDeg)
    }

    private fun rejected(reason: SemanticRejectReason, detail: String) =
        ProjectionResult.Rejected(reason, detail)

    private fun normalize(rad: Double): Double {
        if (!rad.isFinite()) return rad
        var a = rad % TWO_PI
        if (a >= PI) a -= TWO_PI
        if (a < -PI) a += TWO_PI
        return a
    }
}

/**
 * The semantic layer. Owns nothing but annotations; it has no handle to a grid, a planner, a motor
 * or a safety gate.
 *
 * All public methods are `@Synchronized`; snapshots returned are immutable copies.
 */
class VisionSemanticLayer(val config: SemanticLayerConfig = SemanticLayerConfig()) {

    private var epoch: String? = null
    private var mapId: String? = null
    private val annotations = LinkedHashMap<String, SemanticAnnotation>()
    private var revision = 0L
    private var nextId = 0L
    private var expiredCount = 0L
    private var lastNowMs = -1L

    /** Adopt a new epoch, clearing anything from the old one. Returns true when it changed. */
    @Synchronized
    fun reset(newEpoch: String, newMapId: String? = null): Boolean {
        require(newEpoch.isNotBlank())
        val changed = epoch != newEpoch || mapId != newMapId
        epoch = newEpoch
        mapId = newMapId
        annotations.clear()
        revision++
        expiredCount = 0
        lastNowMs = -1
        return changed
    }

    @Synchronized
    fun currentEpoch(): String? = epoch

    @Synchronized
    fun clear(): Int {
        val removed = annotations.size
        annotations.clear()
        revision++
        return removed
    }

    /**
     * Fold detections into the layer. Never touches an occupancy grid and never emits a command.
     */
    @Synchronized
    fun accept(nowMs: Long, frame: VisionFrameContext, detections: List<VisionDetection>): SemanticIngestResult {
        if (nowMs < 0) {
            return SemanticIngestResult(epoch, 0, 0, 0,
                detections.map { RejectedDetection(it, SemanticRejectReason.FRAME_INVALID, "negative clock") },
                revision)
        }
        if (lastNowMs >= 0 && nowMs < lastNowMs) {
            return SemanticIngestResult(epoch, 0, 0, 0,
                detections.map { RejectedDetection(it, SemanticRejectReason.CLOCK_BACKWARDS, "now < previous") },
                revision)
        }
        // Validate the frame before adopting its timestamp. Updating lastNowMs first meant a frame
        // from a wrong epoch with a much larger clock value poisoned the baseline, and every later
        // frame from the real epoch was rejected as CLOCK_BACKWARDS.
        val adoptingFirstEpoch = epoch == null
        if (!adoptingFirstEpoch && frame.epoch != epoch) {
            return SemanticIngestResult(epoch, 0, 0, 0,
                detections.map { RejectedDetection(it, SemanticRejectReason.EPOCH_MISMATCH, "frame epoch differs") },
                revision)
        }
        lastNowMs = nowMs
        if (adoptingFirstEpoch) {
            epoch = frame.epoch
            mapId = frame.mapId
        }
        if (frame.mapId != null) mapId = frame.mapId
        val expired = purgeExpiredInternal(nowMs)
        var created = 0
        var merged = 0
        val rejected = ArrayList<RejectedDetection>(detections.size)
        for (detection in detections) {
            when (val result = SemanticProjection.project(nowMs, frame, detection, config)) {
                is ProjectionResult.Rejected -> rejected +=
                    RejectedDetection(detection, result.reason, result.detail)
                is ProjectionResult.Projected -> {
                    val key = dedupeKey(result.detection, detection)
                    val existing = annotations[key]
                    if (existing == null) {
                        annotations[key] = newAnnotation(result.detection, detection, frame, key)
                        created++
                        revision++
                        evictIfNeeded()
                    } else {
                        annotations[key] = merge(existing, result.detection, detection, frame)
                        merged++
                        revision++
                    }
                }
            }
        }
        return SemanticIngestResult(epoch, created, merged, expired, rejected, revision)
    }

    /** Immutable snapshot; purges expired entries first. */
    @Synchronized
    fun snapshot(nowMs: Long): SemanticSnapshot {
        val expired = if (nowMs >= 0) purgeExpiredInternal(nowMs) else 0
        val list = annotations.values.sortedWith(compareBy({ it.classId }, { it.id }))
        // Report the evidence path honestly instead of describing the whole layer as inert while
        // obstacleEvidenceCells can hand cells out. Drives no motion; it only makes the existing
        // advisory export observable.
        val evidenceEnabled = config.visionAvoidanceEnabled
        val evidenceCandidates = if (evidenceEnabled && nowMs >= 0) {
            list.count { it.world != null && isEvidenceFresh(it, nowMs) }
        } else 0
        return SemanticSnapshot(
            epoch = epoch,
            mapId = mapId,
            revision = revision,
            annotations = list,
            expiredCount = expiredCount,
            motionInfluence = SemanticMotionInfluence.NONE,
            evidenceExportEnabled = evidenceEnabled,
            evidenceCandidateCount = evidenceCandidates,
        )
    }

    /**
     * Cells that a caller *may* hand to the planner as **transient dynamic obstacles**. OFF by
     * default: returns an empty list unless [SemanticLayerConfig.visionAvoidanceEnabled] is explicitly
     * true. This method never writes a grid and never returns a driving permit.
     */
    @Synchronized
    fun obstacleEvidenceCells(nowMs: Long): List<SemanticEvidenceCell> {
        if (!config.visionAvoidanceEnabled) return emptyList()
        purgeExpiredInternal(nowMs)
        return annotations.values.mapNotNull { annotation ->
            val world = annotation.world ?: return@mapNotNull null
            // The 600 s annotation TTL is a memory horizon, not a claim that a ten-minute-old box is
            // still an obstacle now. Evidence export gets its own much shorter freshness horizon.
            if (nowMs >= 0 && !isEvidenceFresh(annotation, nowMs)) return@mapNotNull null
            val cellSize = config.dedupeCellM
            SemanticEvidenceCell(
                cellXM = floor(world.xM / cellSize) * cellSize,
                cellYM = floor(world.yM / cellSize) * cellSize,
                classId = annotation.classId,
                annotationId = annotation.id,
            )
        }
    }

    /** Attach a cloud VLM note to an existing annotation. Unknown id returns false. */
    @Synchronized
    fun attachVlm(annotationId: String, note: SemanticVlmNote, nowMs: Long): Boolean {
        if (note.atMs < 0 || nowMs < 0) return false
        // A delayed reply must not find an annotation whose TTL already ran out. Purge first so the
        // lookup can only see live tracks.
        purgeExpiredInternal(nowMs)
        val annotation = annotations.values.firstOrNull { it.id == annotationId } ?: return false
        // The note describes a moment; it cannot be captured after "now" and it cannot predate the
        // detection it accompanies. Either would fabricate a future lastSeenAtMs / ghost track.
        if (note.atMs > nowMs) return false
        if (note.atMs < annotation.firstSeenAtMs) return false
        val key = annotation.dedupeKey
        annotations[key] = annotation.copy(
            vlm = note,
            // Only a real model result may turn the annotation into a cloud observation. A mock
            // note is retained for UI/tests but keeps the detection's existing source.
            source = if (note.provenance == VlmProvenance.REAL) AnnotationSource.CLOUD
                else annotation.source,
            lastSeenAtMs = maxOf(annotation.lastSeenAtMs, note.atMs),
        )
        revision++
        return true
    }

    @Synchronized
    fun annotationById(id: String, nowMs: Long): SemanticAnnotation? {
        if (nowMs >= 0) purgeExpiredInternal(nowMs)
        return annotations.values.firstOrNull { it.id == id }
    }

    /** A box seen longer ago than [SemanticLayerConfig.evidenceMaxAgeMs] is history, not evidence. */
    private fun isEvidenceFresh(annotation: SemanticAnnotation, nowMs: Long): Boolean =
        nowMs - annotation.lastSeenAtMs <= config.evidenceMaxAgeMs

    private fun purgeExpiredInternal(nowMs: Long): Int {
        if (nowMs < 0) return 0
        var removed = 0
        val iterator = annotations.values.iterator()
        while (iterator.hasNext()) {
            val annotation = iterator.next()
            if (nowMs >= annotation.expiredAtMs) {
                iterator.remove()
                removed++
            }
        }
        if (removed > 0) {
            expiredCount += removed
            revision++
        }
        return removed
    }

    private fun newAnnotation(
        projected: ProjectedDetection,
        detection: VisionDetection,
        frame: VisionFrameContext,
        key: String,
    ): SemanticAnnotation {
        val sample = projected.world?.let { TrackSample(it.xM, it.yM, detection.capturedAtMs) }
        return SemanticAnnotation(
            id = "${epoch ?: "epoch"}-${nextId++}",
            mapId = frame.mapId ?: mapId,
            epoch = epoch ?: frame.epoch,
            classId = detection.classId,
            label = detection.label,
            confidence = detection.confidence,
            world = projected.world,
            worldYawRad = projected.worldYawRad,
            cameraBearingDeg = Math.toDegrees(projected.cameraBearingRad),
            bearingDeg = projected.bearingDeg,
            rangeM = projected.rangeM,
            bbox = detection.bbox,
            firstSeenAtMs = detection.capturedAtMs,
            lastSeenAtMs = detection.capturedAtMs,
            seenCount = 1,
            source = sourceFor(detection),
            vlm = detection.vlm,
            dedupeKey = key,
            ttlSec = config.ttlMs / 1000,
            samples = listOfNotNull(sample),
        )
    }

    private fun merge(
        existing: SemanticAnnotation,
        projected: ProjectedDetection,
        detection: VisionDetection,
        frame: VisionFrameContext,
    ): SemanticAnnotation {
        val sample = projected.world?.let { TrackSample(it.xM, it.yM, detection.capturedAtMs) }
        val samples = if (sample == null) existing.samples else appendSample(existing.samples, sample)
        return existing.copy(
            mapId = frame.mapId ?: existing.mapId,
            label = detection.label.ifBlank { existing.label },
            confidence = maxOf(existing.confidence, detection.confidence),
            world = projected.world ?: existing.world,
            worldYawRad = projected.worldYawRad ?: existing.worldYawRad,
            cameraBearingDeg = Math.toDegrees(projected.cameraBearingRad),
            bearingDeg = projected.bearingDeg ?: existing.bearingDeg,
            rangeM = projected.rangeM ?: existing.rangeM,
            bbox = detection.bbox,
            lastSeenAtMs = maxOf(existing.lastSeenAtMs, detection.capturedAtMs),
            seenCount = existing.seenCount + 1,
            source = if (existing.source == AnnotationSource.CLOUD ||
                detection.vlm?.provenance == VlmProvenance.REAL) AnnotationSource.CLOUD
            else detection.source,
            vlm = detection.vlm ?: existing.vlm,
            samples = samples,
        )
    }

    /** A note may already ride on the detection; only real provenance makes it a cloud annotation. */
    private fun sourceFor(detection: VisionDetection): AnnotationSource =
        if (detection.vlm?.provenance == VlmProvenance.REAL) AnnotationSource.CLOUD
        else detection.source

    private fun appendSample(samples: List<TrackSample>, sample: TrackSample): List<TrackSample> {
        if (config.maxSamplesPerTrack == 0) return emptyList()
        val last = samples.lastOrNull()
        if (last != null) {
            val moved = kotlin.math.hypot(sample.xM - last.xM, sample.yM - last.yM)
            if (moved < config.sampleMinMoveM &&
                sample.atMs - last.atMs < config.sampleMinIntervalMs) {
                return samples
            }
        }
        val updated = samples + sample
        return if (updated.size <= config.maxSamplesPerTrack) updated
        else updated.takeLast(config.maxSamplesPerTrack)
    }

    private fun dedupeKey(projected: ProjectedDetection, detection: VisionDetection): String {
        val world = projected.world
        return if (world == null) {
            // No measured coordinate: dedupe only on class + quantized box, and never claim a cell.
            val bx = (detection.bbox.centerX * 20).toInt()
            val by = (detection.bbox.centerY * 20).toInt()
            "${detection.classId}|unprojected:$bx:$by|${epoch ?: ""}"
        } else {
            val cell = config.dedupeCellM
            val cx = floor(world.xM / cell).toLong()
            val cy = floor(world.yM / cell).toLong()
            "${detection.classId}|$cx:$cy|${epoch ?: ""}"
        }
    }

    private fun evictIfNeeded() {
        while (annotations.size > config.maxAnnotations) {
            val oldest = annotations.entries.minByOrNull { it.value.lastSeenAtMs } ?: return
            annotations.remove(oldest.key)
            revision++
        }
    }
}

/**
 * JSON wire form matching §4's field names, with nulls serialized so "unknown" is a present null
 * rather than an omitted key.
 */
object SemanticJson {
    private val gson = GsonBuilder().serializeNulls().create()

    fun encode(snapshot: SemanticSnapshot): String = gson.toJson(mapOf(
        "v" to "VISION-SEM/1",
        "epoch" to snapshot.epoch,
        "mapId" to snapshot.mapId,
        "revision" to snapshot.revision,
        "motionInfluence" to snapshot.motionInfluence.name,
        "evidenceExportEnabled" to snapshot.evidenceExportEnabled,
        "evidenceCandidateCount" to snapshot.evidenceCandidateCount,
        "annotations" to snapshot.annotations.map { annotation ->
            mapOf(
                "id" to annotation.id,
                "mapId" to annotation.mapId,
                "epoch" to annotation.epoch,
                "class" to annotation.classId,
                "label" to annotation.label,
                "confidence" to annotation.confidence,
                "world" to annotation.world?.let { mapOf("x" to it.xM, "y" to it.yM,
                    "yaw" to annotation.worldYawRad) },
                "bearingDeg" to annotation.bearingDeg,
                "cameraBearingDeg" to annotation.cameraBearingDeg,
                "rangeM" to annotation.rangeM,
                "bbox" to listOf(annotation.bbox.left, annotation.bbox.top,
                    annotation.bbox.right, annotation.bbox.bottom),
                "vlm" to annotation.vlm?.let { mapOf(
                    "model" to it.model, "prompt" to it.prompt, "description" to it.description,
                    "thumb" to it.thumbRef, "t" to it.atMs,
                    "provenance" to it.provenance.name) },
                "source" to annotation.source.name,
                "dedupeKey" to annotation.dedupeKey,
                "ttlSec" to annotation.ttlSec,
                "firstSeenAtMs" to annotation.firstSeenAtMs,
                "lastSeenAtMs" to annotation.lastSeenAtMs,
                "seenCount" to annotation.seenCount,
                "samples" to annotation.samples.map { listOf(it.xM, it.yM, it.atMs) },
            )
        },
    ))
}
