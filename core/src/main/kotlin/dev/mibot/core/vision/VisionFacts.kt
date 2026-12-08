package dev.mibot.core.vision

import com.google.gson.GsonBuilder
import dev.mibot.core.perception.ObservationValidity
import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.WorldState

/**
 * Where the pixels came from. The consumer must never infer this from "a frame exists":
 * a replayed/injected frame is not camera evidence.
 */
enum class VisionSource { PHYSICAL, HIL, SOFTWARE_SIM, UNKNOWN }

/** Why [VisionFacts.facts] is null. `null` facts and an empty list mean different things. */
enum class VisionUnknownReason { NO_FRAME, STALE_FRAME, CAMERA_UNAVAILABLE, CAMERA_STOPPED, PERMISSION_DENIED,
    CAMERA_BUSY, CAMERA_ERROR, OBSCURED, STARTING, CLOCK_BEFORE_FRAME, DETECTIONS_UNAVAILABLE }

/**
 * One observed object in upright, unmirrored image coordinates.
 *
 * [ageMs] is measured against the caller's monotonic clock, never the frame's own time.
 * This is a 2D label + confidence + image position. It is **not** a distance, a bearing in
 * robot coordinates, or an identity, and no consumer may turn it into one.
 */
data class VisionFact(val label: String, val confidence: Double, val centerX: Double, val centerY: Double,
    val width: Double, val height: Double, val frameTimestampMs: Long, val ageMs: Long, val fresh: Boolean,
    val source: VisionSource) {
    init {
        require(label.isNotBlank() && label.length <= 80)
        require(confidence.isFinite() && confidence in 0.0..1.0)
        require(listOf(centerX, centerY, width, height).all { it.isFinite() })
        require(frameTimestampMs >= 0 && ageMs >= 0)
    }
}

/**
 * Structured visual facts for one evaluation instant.
 *
 * [facts] is `null` when the observation is unknown or stale and a list when the frame is valid —
 * an empty list means "the frame was valid and nothing was detected", which is **not** the same
 * claim as "nothing is there". Truth never survives its freshness window: a stale frame yields
 * `null`, not the last known objects.
 */
data class VisionFacts(val evaluatedAtMs: Long, val source: VisionSource, val frameId: Long?,
    val frameTimestampMs: Long?, val health: PerceptionHealth, val validity: ObservationValidity,
    val unknownReason: VisionUnknownReason?, val facts: List<VisionFact>?, val provider: String?) {
    val known get() = facts != null
}

/**
 * Reads facts out of the existing perception pipeline. This adds no second tracker, no second
 * freshness threshold and no new detector: staleness, obscuration, health and the 2.2 s window all
 * come from [perceptionSnapshot], which is the same path Brain and the console already consume.
 */
fun WorldState.visionFacts(nowMs: Long, source: VisionSource, minConfidence: Double = .35,
    limit: Int = 16): VisionFacts {
    require(nowMs >= 0)
    require(minConfidence.isFinite() && minConfidence in 0.0..1.0)
    require(limit in 1..32)
    val p = perception
    val snapshot = perceptionSnapshot(nowMs)
    val camera = snapshot.camera
    val lastFrameAt = p.lastFrameAtMs
    val clockBeforeFrame = lastFrameAt != null && nowMs < lastFrameAt
    val reason = when {
        clockBeforeFrame -> VisionUnknownReason.CLOCK_BEFORE_FRAME
        p.cameraAvailable == false -> VisionUnknownReason.CAMERA_UNAVAILABLE
        !p.cameraRunning && lastFrameAt == null -> VisionUnknownReason.CAMERA_STOPPED
        lastFrameAt == null -> VisionUnknownReason.NO_FRAME
        else -> when (camera.health) {
            PerceptionHealth.PERMISSION_DENIED -> VisionUnknownReason.PERMISSION_DENIED
            PerceptionHealth.BUSY -> VisionUnknownReason.CAMERA_BUSY
            PerceptionHealth.STOPPED -> VisionUnknownReason.CAMERA_STOPPED
            PerceptionHealth.OBSCURED -> VisionUnknownReason.OBSCURED
            PerceptionHealth.STARTING -> VisionUnknownReason.STARTING
            PerceptionHealth.STALE -> VisionUnknownReason.STALE_FRAME
            PerceptionHealth.RUNNING -> null
            else -> VisionUnknownReason.CAMERA_ERROR
        }
    }
    if (reason != null || camera.validity != ObservationValidity.VALID) {
        return VisionFacts(nowMs, source, camera.frameId.takeIf { it >= 0 }, camera.timestampMs, camera.health,
            camera.validity, reason ?: VisionUnknownReason.STALE_FRAME, null, p.provider)
    }
    if (p.objects == null) {
        return VisionFacts(nowMs, source, camera.frameId, camera.timestampMs, camera.health,
            ObservationValidity.UNKNOWN, VisionUnknownReason.DETECTIONS_UNAVAILABLE, null, p.provider)
    }
    val age = nowMs - camera.timestampMs!!
    val facts = p.objects
        .filter { it.confidence >= minConfidence }
        .take(limit)
        .map { it.toFact(camera.timestampMs, age, source) }
    return VisionFacts(nowMs, source, camera.frameId, camera.timestampMs, camera.health, camera.validity, null,
        facts, p.provider)
}

private fun DetectedObject.toFact(frameAtMs: Long, ageMs: Long, source: VisionSource) = VisionFact(className,
    confidence, boundingBox.centerX, boundingBox.centerY, boundingBox.right - boundingBox.left,
    boundingBox.bottom - boundingBox.top, frameAtMs, ageMs, true, source)

/**
 * Flat wire form for Brain / console / HIL logs. Absent values stay `null` in JSON and are never
 * rendered as `0` or `""`. Coordinate space is declared rather than implied.
 */
object VisionFactJson {
    const val COORDINATE_SPACE = "UPRIGHT_UNMIRRORED_NORMALIZED"
    // Nulls are serialized on purpose: "unknown" must be a present field with a null value, so a
    // consumer cannot mistake an omitted key for "not reported" and default it to zero.
    private val gson = GsonBuilder().serializeNulls().create()
    fun encode(f: VisionFacts): String = gson.toJson(mapOf(
        "source" to f.source.name,
        "coordinateSpace" to COORDINATE_SPACE,
        "evaluatedAtMs" to f.evaluatedAtMs,
        "frameId" to f.frameId,
        "frameTimestampMs" to f.frameTimestampMs,
        "health" to f.health.name,
        "validity" to f.validity.name,
        "unknownReason" to f.unknownReason?.name,
        "provider" to f.provider,
        "facts" to f.facts?.map { mapOf(
            "label" to it.label, "confidence" to it.confidence,
            "centerX" to it.centerX, "centerY" to it.centerY,
            "width" to it.width, "height" to it.height,
            "timestampMs" to it.frameTimestampMs, "ageMs" to it.ageMs,
            "fresh" to it.fresh, "source" to it.source.name) }))
}
