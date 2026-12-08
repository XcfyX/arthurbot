package dev.mibot.core.perception

import dev.mibot.core.behavior.LivingReducer
import dev.mibot.core.state.*
import kotlin.math.max
import kotlin.math.min

/** Detector input is already upright. Invalid/collapsed boxes are rejected, partial boxes clipped. */
fun normalizedVisualBox(left: Double, top: Double, right: Double, bottom: Double, width: Int, height: Int): BoundingBox? {
    if (width <= 0 || height <= 0 || listOf(left, top, right, bottom).any { !it.isFinite() }) return null
    val l = (left / width).coerceIn(0.0, 1.0)
    val t = (top / height).coerceIn(0.0, 1.0)
    val r = (right / width).coerceIn(0.0, 1.0)
    val b = (bottom / height).coerceIn(0.0, 1.0)
    return if (l < r && t < b) BoundingBox(l, t, r, b) else null
}

enum class ObservationValidity { VALID, STALE, UNKNOWN }
enum class PerceptionHealth { RUNNING, STARTING, STOPPED, PERMISSION_DENIED, UNAVAILABLE, ERROR, STALE, OBSCURED, BUSY }
enum class VisualRiskState { BLOCKED, UNKNOWN, FREE }
data class CameraFrameState(val frameId: Long, val timestampMs: Long?, val validity: ObservationValidity,
    val health: PerceptionHealth, val frontCamera: Boolean?, val rotationDegrees: Int?, val mirrored: Boolean) {
    val validUntilMs get() = timestampMs?.plus(LivingReducer.FRAME_STALE_MS)
    /**
     * A frame is usable evidence only when it is marked valid, the pipeline reports [PerceptionHealth.RUNNING]
     * and the stamp is inside the freshness window. Health is checked separately from validity on purpose:
     * a producer that forgets to downgrade validity for an obscured, errored or otherwise unhealthy frame
     * must still fail closed here, because this answer gates motion and fact generation.
     */
    fun isFreshAt(nowMs: Long) = validity == ObservationValidity.VALID &&
        health == PerceptionHealth.RUNNING &&
        timestampMs?.let { nowMs >= it && nowMs <= validUntilMs!! } == true
}
/** Image-space continuity only; never a person's identity or a metric position. */
data class VisualAttentionTarget(val type: AttentionType, val normalizedX: Double, val normalizedY: Double,
    val confidence: Double, val trackingId: String?, val firstSeenAtMs: Long, val lastSeenAtMs: Long,
    val ageMs: Long, val visible: Boolean, val lost: Boolean)
data class VisualZoneRisk(val direction: Direction, val riskScore: Double?, val state: VisualRiskState,
    val confidence: Double, val timestampMs: Long?)
data class VisualRiskMap(val zones: List<VisualZoneRisk>, val coordinateSpace: String = "UPRIGHT_UNMIRRORED_CAMERA",
    val headPoseKnown: Boolean = false) {
    /**
     * Zone verdict for [direction]. Never throws: a map that simply has no record for the direction
     * (including the empty map a fixture with no zones produces) reports `UNKNOWN`, because a missing
     * record is not free space and an exception here aborts the whole control stack.
     *
     * Duplicate records for one direction resolve to the most severe state — `BLOCKED` first, then
     * `UNKNOWN`, then `FREE` — with the later record winning a tie, so an appended `BLOCKED` sample
     * can never be shadowed by an earlier optimistic one.
     */
    operator fun get(direction: Direction): VisualZoneRisk {
        var chosen: VisualZoneRisk? = null
        for (zone in zones) {
            if (zone.direction != direction) continue
            val current = chosen
            if (current == null || severity(zone.state) >= severity(current.state)) chosen = zone
        }
        return chosen ?: VisualZoneRisk(direction, null, VisualRiskState.UNKNOWN, 0.0, null)
    }

    private fun severity(state: VisualRiskState) = when (state) {
        VisualRiskState.BLOCKED -> 2
        VisualRiskState.UNKNOWN -> 1
        VisualRiskState.FREE -> 0
    }
}
data class PerceptionDiagnostics(val cameraFps: Double, val inferenceFps: Double, val samplingSkips: Long,
    val latencyMs: Long?, val meanLatencyMs: Double?, val p95LatencyMs: Long?, val cpuPercent: Double?,
    val pssMb: Double?, val batteryTemperatureC: Double?, val error: String?)
data class PerceptionSnapshot(val timestampMs: Long, val camera: CameraFrameState,
    val primaryPerson: DetectedObject?, val attentionTarget: VisualAttentionTarget?,
    val visualRisk: VisualRiskMap, val diagnostics: PerceptionDiagnostics) {
    /**
     * Cached snapshots must be revalidated at use time as well as live WorldState reads.
     *
     * A snapshot stamped later than [nowMs] is not an error worth crashing a consumer over: the
     * caller sampled its monotonic clock a moment before the frame's stamp was written, so the two
     * disagree by a millisecond. Like [VisualSceneFacts.at] and [DirectionPassability.at], anything
     * that is not fresh at [nowMs] degrades to `STALE`/`UNKNOWN` with no spatial claims. Only a clock
     * that is not a clock at all (negative) is rejected.
     */
    fun at(nowMs: Long): PerceptionSnapshot {
        require(nowMs >= 0) { "monotonic time required" }
        if (camera.isFreshAt(nowMs)) return copy(timestampMs = nowMs)
        return copy(timestampMs = nowMs, primaryPerson = null, attentionTarget = null,
            camera = if (camera.validity == ObservationValidity.VALID) camera.copy(
                validity = ObservationValidity.STALE, health = PerceptionHealth.STALE) else camera,
            visualRisk = visualRisk.copy(zones = visualRisk.zones.map {
                it.copy(riskScore = null, state = VisualRiskState.UNKNOWN, confidence = 0.0)
            }))
    }
}

/** Read-time adapter: every consumer supplies monotonic NOW; old snapshots are not motion clearance. */
fun WorldState.perceptionSnapshot(nowMs: Long): PerceptionSnapshot {
    require(nowMs >= 0)
    val p = perception
    val age = p.lastFrameAtMs?.let { nowMs - it }
    val fresh = age != null && age in 0..LivingReducer.FRAME_STALE_MS
    val obscured = p.sceneBrightness?.let { it < .025 } == true
    val health = when {
        p.error == "PermissionDenied" -> PerceptionHealth.PERMISSION_DENIED
        p.error == "CameraInUse" -> PerceptionHealth.BUSY
        p.error == "FrameStale" -> PerceptionHealth.STALE
        p.error == "CameraObscured" -> PerceptionHealth.OBSCURED
        p.cameraAvailable == false -> PerceptionHealth.UNAVAILABLE
        p.error != null -> PerceptionHealth.ERROR
        !p.cameraRunning -> PerceptionHealth.STOPPED
        age == null -> PerceptionHealth.STARTING
        !fresh -> PerceptionHealth.STALE
        p.cameraHealthy != true -> PerceptionHealth.ERROR
        obscured -> PerceptionHealth.OBSCURED
        else -> PerceptionHealth.RUNNING
    }
    val valid = health == PerceptionHealth.RUNNING
    val validity = when { valid -> ObservationValidity.VALID; health == PerceptionHealth.STALE -> ObservationValidity.STALE; else -> ObservationValidity.UNKNOWN }
    val person = p.primaryPerson.takeIf { valid && p.personVisible == true }
    // Reuse Living's target selection/dwell/loss policy; no second tracker or FaceEngine coupling.
    val tracked = living.trackedPerson.takeIf { valid && living.seenPersonFrames >= 2 &&
        (person != null || p.personRecentlyLost) }
    val target = tracked?.let {
        val first = it.firstSeenAtMs ?: p.lastFrameAtMs!!
        val last = it.lastSeenAtMs ?: p.lastFrameAtMs!!
        VisualAttentionTarget(AttentionType.PERSON, it.boundingBox.centerX, it.boundingBox.centerY,
            it.confidence, it.id, first, last, (nowMs - first).coerceAtLeast(0), person != null, person == null)
    }
    return PerceptionSnapshot(nowMs,
        CameraFrameState(p.frameId, p.lastFrameAtMs, validity, health, p.frontCamera, p.frameRotationDegrees, p.imageMirrored),
        person, target, visualRisk(p.objects.orEmpty(), valid, p.lastFrameAtMs, p.imageMirrored),
        PerceptionDiagnostics(p.cameraFps, p.inferenceFps, p.droppedFrames, p.perceptionLatencyMs,
            p.meanInferenceLatencyMs, p.p95InferenceLatencyMs, phone.processCpuPercent, phone.processPssMb,
            phone.batteryTemperatureC, p.error))
}

/** Experimental box-occupancy risk. No box, low score, darkness or stale frame NEVER proves free space. */
fun visualRisk(objects: List<DetectedObject>, valid: Boolean, timestampMs: Long?, mirrored: Boolean = false): VisualRiskMap {
    val obstacles = setOf("person", "chair", "couch", "bed", "dining table", "bench", "suitcase", "backpack", "handbag", "bicycle", "car", "motorcycle", "truck", "bus")
    return VisualRiskMap(Direction.entries.mapIndexed { index, direction ->
        var risk = 0.0
        var confidence = 0.0
        if (valid) objects.filter { it.className in obstacles && it.confidence >= .4 }.forEach {
            val box = it.boundingBox
            val left = if (mirrored) 1 - box.right else box.left
            val right = if (mirrored) 1 - box.left else box.right
            val overlap = (min(right, (index + 1) / 3.0) - max(left, index / 3.0)).coerceAtLeast(0.0)
            // ponytail: 2D occupancy is a warning heuristic, not depth/TTC; calibrate against ToF before motion use.
            val score = (overlap * 3 * (box.bottom - box.top) * it.confidence).coerceIn(0.0, 1.0)
            if (score > risk) { risk = score; confidence = it.confidence }
        }
        VisualZoneRisk(direction, risk.takeIf { valid },
            if (valid && risk >= .5) VisualRiskState.BLOCKED else VisualRiskState.UNKNOWN,
            confidence, timestampMs)
    })
}
