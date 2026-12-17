package dev.mibot.core.navigation.mapping

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Compact illumination-normalized visual descriptor extracted from the upper 65% of a camera frame.
 *
 * Ignoring the lower 35% of the image intentionally discards floor-level dynamic clutter
 * (shoes, chair legs, bags, feet) while preserving stable upper-room geometry (walls, desk,
 * shelves, curtains, doorframes).
 *
 * Layout: 8 columns x 4 rows = 32 spatial cells, 6 features per cell = 192 floats (L2-normalized):
 *   - 4 edge-orientation histogram bins (0°, 45°, 90°, 135°)
 *   - 1 normalized local luma contrast
 *   - 1 normalized vertical gradient energy
 */
data class VisualDescriptor(
    val values: FloatArray,
) {
    val isValid: Boolean
        get() = values.size == DIM && values.all { it.isFinite() }

    override fun equals(other: Any?): Boolean =
        other is VisualDescriptor && values.contentEquals(other.values)

    override fun hashCode(): Int = values.contentHashCode()

    companion object {
        const val GRID_COLS = 8
        const val GRID_ROWS = 4
        const val CELL_DIMS = 6
        const val DIM = GRID_COLS * GRID_ROWS * CELL_DIMS // 192

        /**
         * Extracts a 192-dim [VisualDescriptor] from a row-major 8-bit grayscale image.
         * Returns null if image dimensions are too small or the frame is nearly pitch-black/flat.
         */
        fun extractFromLuma(
            luma: ByteArray,
            width: Int,
            height: Int,
            upperFraction: Double = 0.65,
        ): VisualDescriptor? {
            if (width < 32 || height < 24 || luma.size < width * height) return null
            val roiHeight = (height * upperFraction).toInt().coerceIn(16, height)

            // Quick exposure / darkness gate: reject pitch-black frames (< 12 mean luma & low std)
            var sumLuma = 0.0
            var sumSq = 0.0
            var sampleCount = 0
            val step = max(1, min(width, roiHeight) / 32)
            var sy = 0
            while (sy < roiHeight) {
                var sx = 0
                val rowOff = sy * width
                while (sx < width) {
                    val v = (luma[rowOff + sx].toInt() and 0xFF).toDouble()
                    sumLuma += v
                    sumSq += v * v
                    sampleCount++
                    sx += step
                }
                sy += step
            }
            if (sampleCount == 0) return null
            val mean = sumLuma / sampleCount
            val std = sqrt(max(0.0, sumSq / sampleCount - mean * mean))
            if (mean < 12.0 && std < 6.0) return null // Pitch black / lens covered

            val out = FloatArray(DIM)
            val cellW = width.toDouble() / GRID_COLS
            val cellH = roiHeight.toDouble() / GRID_ROWS

            for (gy in 0 until GRID_ROWS) {
                val y0 = max(1, (gy * cellH).toInt())
                val y1 = min(roiHeight - 2, ((gy + 1) * cellH).toInt())
                for (gx in 0 until GRID_COLS) {
                    val x0 = max(1, (gx * cellW).toInt())
                    val x1 = min(width - 2, ((gx + 1) * cellW).toInt())
                    var b0 = 0.0
                    var b1 = 0.0
                    var b2 = 0.0
                    var b3 = 0.0
                    var cSum = 0.0
                    var cSq = 0.0
                    var vGrad = 0.0
                    var n = 0
                    for (y in y0..y1) {
                        val rPrev = (y - 1) * width
                        val rCur = y * width
                        val rNext = (y + 1) * width
                        for (x in x0..x1) {
                            val c = (luma[rCur + x].toInt() and 0xFF).toDouble()
                            val gxVal = (luma[rCur + x + 1].toInt() and 0xFF) - (luma[rCur + x - 1].toInt() and 0xFF)
                            val gyVal = (luma[rNext + x].toInt() and 0xFF) - (luma[rPrev + x].toInt() and 0xFF)
                            val mag = hypot(gxVal.toDouble(), gyVal.toDouble())
                            if (mag > 4.0) {
                                var ang = atan2(gyVal.toDouble(), gxVal.toDouble())
                                if (ang < 0.0) ang += PI
                                val bin = ((ang / PI) * 4.0).toInt().coerceIn(0, 3)
                                when (bin) {
                                    0 -> b0 += mag
                                    1 -> b1 += mag
                                    2 -> b2 += mag
                                    else -> b3 += mag
                                }
                            }
                            vGrad += abs(gxVal.toDouble())
                            cSum += c
                            cSq += c * c
                            n++
                        }
                    }
                    if (n == 0) continue
                    val invN = 1.0 / n
                    val cellMean = cSum * invN
                    val cellStd = sqrt(max(0.0, cSq * invN - cellMean * cellMean))
                    val normLuma = (cellMean - mean) / max(12.0, std)
                    val base = (gy * GRID_COLS + gx) * CELL_DIMS
                    out[base + 0] = (b0 * invN / 40.0).toFloat()
                    out[base + 1] = (b1 * invN / 40.0).toFloat()
                    out[base + 2] = (b2 * invN / 40.0).toFloat()
                    out[base + 3] = (b3 * invN / 40.0).toFloat()
                    out[base + 4] = (normLuma * 0.5).toFloat()
                    out[base + 5] = ((cellStd + vGrad * invN * 0.5) / 60.0).toFloat()
                }
            }

            // L2-normalize whole descriptor
            var normSq = 0.0
            for (v in out) normSq += v * v
            val norm = sqrt(normSq)
            if (norm < 1e-6) return null
            val invNorm = (1.0 / norm).toFloat()
            for (i in out.indices) out[i] *= invNorm
            return VisualDescriptor(out)
        }

        /**
         * Cosine similarity between [a] and [b] with an integer horizontal column shift [colShift]
         * (`colShift > 0` means query shifted right, i.e. robot yawed left/CCW relative to keyframe).
         */
        fun shiftedSimilarity(a: VisualDescriptor, b: VisualDescriptor, colShift: Int = 0): Double {
            if (!a.isValid || !b.isValid) return 0.0
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (gy in 0 until GRID_ROWS) {
                for (gx in 0 until GRID_COLS) {
                    val bx = gx + colShift
                    if (bx !in 0 until GRID_COLS) continue
                    val aOff = (gy * GRID_COLS + gx) * CELL_DIMS
                    val bOff = (gy * GRID_COLS + bx) * CELL_DIMS
                    for (k in 0 until CELL_DIMS) {
                        val va = a.values[aOff + k].toDouble()
                        val vb = b.values[bOff + k].toDouble()
                        dot += va * vb
                        na += va * va
                        nb += vb * vb
                    }
                }
            }
            val denom = sqrt(na * nb)
            return if (denom > 1e-9) (dot / denom).coerceIn(-1.0, 1.0) else 0.0
        }
    }
}

/** One geo-tagged visual keyframe attached to a saved 2D occupancy map. */
data class VisualKeyframe(
    val id: String,
    val mapId: String,
    val xM: Double,
    val yM: Double,
    val yawRad: Double,
    val descriptor: VisualDescriptor,
    val capturedAtMs: Long,
    val source: String = "AUTO",
    /** Gimbal yaw angle relative to chassis base_link at capture time (rad, +CCW/left). */
    val gimbalYawRad: Double = 0.0,
) {
    val pose: Pose2D get() = Pose2D(xM, yM, yawRad)
    /** Camera optical-axis yaw in map frame: chassis yaw + gimbal yaw. */
    val cameraYawRad: Double get() = PoseMath.normalizeAngle(yawRad + gimbalYawRad)
}

/** Result of visual coarse place recognition against [VisualKeyframeIndex]. */
data class VisualPlaceMatch(
    val keyframe: VisualKeyframe,
    val estimatedPose: Pose2D,
    val similarity: Double,
    val estimatedYawOffsetDeg: Double,
)

/**
 * Lightweight visual keyframe index for coarse place recognition (Tier 2 of hybrid relocalization).
 *
 * Stores up to [maxKeyframes] spatially distributed keyframes per saved map and retrieves
 * yaw-compensated candidate priors for downstream 2D LiDAR local refinement.
 */
class VisualKeyframeIndex(
    val mapId: String,
    private val maxKeyframes: Int = 60,
    private val minSpacingM: Double = 0.40,
    private val minYawSpacingDeg: Double = 28.0,
    private val cameraHfovDeg: Double = 74.0,
) {
    private val keyframes = mutableListOf<VisualKeyframe>()

    val size: Int get() = synchronized(keyframes) { keyframes.size }

    fun snapshot(): List<VisualKeyframe> = synchronized(keyframes) { keyframes.toList() }

    /** Enrolls or updates a keyframe. Replaces an existing nearby keyframe at the same pose/yaw. */
    fun enroll(keyframe: VisualKeyframe): Boolean = synchronized(keyframes) {
        if (!keyframe.descriptor.isValid || !keyframe.pose.isFinite) return false
        val minYawRad = Math.toRadians(minYawSpacingDeg)
        val existingIdx = keyframes.indexOfFirst { old ->
            PoseMath.distance(old.pose, keyframe.pose) < minSpacingM &&
                abs(PoseMath.normalizeAngle(old.yawRad - keyframe.yawRad)) < minYawRad
        }
        if (existingIdx >= 0) {
            keyframes[existingIdx] = keyframe
            return true
        }
        if (keyframes.size >= maxKeyframes) {
            // Evict oldest non-HOME keyframe
            val evictIdx = keyframes.indexOfFirst { it.source != "HOME" }.takeIf { it >= 0 } ?: 0
            keyframes.removeAt(evictIdx)
        }
        keyframes.add(keyframe)
        return true
    }

    /**
     * Queries the index with [queryDescriptor] using yaw-aware horizontal column shifts (`±2` cols ≈ `±19°`).
     * Returns up to [topK] spatially distinct candidate poses sorted by descending similarity.
     */
    fun query(
        queryDescriptor: VisualDescriptor,
        topK: Int = 3,
        minSimilarity: Double = 0.68,
        maxColShift: Int = 2,
        currentGimbalYawRad: Double = 0.0,
    ): List<VisualPlaceMatch> = synchronized(keyframes) {
        if (!queryDescriptor.isValid || keyframes.isEmpty()) return emptyList()
        val degPerCol = cameraHfovDeg / VisualDescriptor.GRID_COLS
        val scored = mutableListOf<VisualPlaceMatch>()
        for (kf in keyframes) {
            var bestSim = -1.0
            var bestShift = 0
            for (shift in -maxColShift..maxColShift) {
                val sim = VisualDescriptor.shiftedSimilarity(queryDescriptor, kf.descriptor, shift)
                if (sim > bestSim) {
                    bestSim = sim
                    bestShift = shift
                }
            }
            if (bestSim >= minSimilarity) {
                val yawOffsetDeg = bestShift * degPerCol
                // Camera optical-axis yaw in map frame = kf.cameraYawRad + visualShift;
                // subtract current gimbal yaw to recover chassis base_link yaw.
                val estCameraYaw = PoseMath.normalizeAngle(kf.cameraYawRad + Math.toRadians(yawOffsetDeg))
                val estChassisYaw = PoseMath.normalizeAngle(estCameraYaw - currentGimbalYawRad)
                scored.add(
                    VisualPlaceMatch(
                        keyframe = kf,
                        estimatedPose = Pose2D(kf.xM, kf.yM, estChassisYaw),
                        similarity = bestSim,
                        estimatedYawOffsetDeg = yawOffsetDeg,
                    ),
                )
            }
        }
        scored.sortByDescending { it.similarity }
        val distinct = mutableListOf<VisualPlaceMatch>()
        for (cand in scored) {
            val dup = distinct.any { kept ->
                PoseMath.distance(kept.estimatedPose, cand.estimatedPose) < 0.35 &&
                    abs(PoseMath.normalizeAngle(kept.estimatedPose.yawRad - cand.estimatedPose.yawRad)) < Math.toRadians(25.0)
            }
            if (!dup) {
                distinct.add(cand)
                if (distinct.size >= topK) break
            }
        }
        return distinct
    }

    fun toJsonString(): String = synchronized(keyframes) {
        val sb = StringBuilder(keyframes.size * 512 + 64)
        sb.append("{\"mapId\":\"").append(escapeJson(mapId)).append("\",\"keyframes\":[")
        keyframes.forEachIndexed { idx, kf ->
            if (idx > 0) sb.append(',')
            sb.append("{\"id\":\"").append(escapeJson(kf.id))
                .append("\",\"xM\":").append(kf.xM)
                .append(",\"yM\":").append(kf.yM)
                .append(",\"yawRad\":").append(kf.yawRad)
                .append(",\"gYaw\":").append(kf.gimbalYawRad)
                .append(",\"at\":").append(kf.capturedAtMs)
                .append(",\"src\":\"").append(escapeJson(kf.source))
                .append("\",\"d\":[")
            kf.descriptor.values.forEachIndexed { di, fv ->
                if (di > 0) sb.append(',')
                sb.append(String.format(java.util.Locale.ROOT, "%.4f", fv))
            }
            sb.append("]}")
        }
        sb.append("]}")
        sb.toString()
    }

    companion object {
        private fun escapeJson(s: String): String =
            s.replace("\\", "\\\\").replace("\"", "\\\"")

        fun fromJsonString(mapId: String, json: String): VisualKeyframeIndex {
            val index = VisualKeyframeIndex(mapId)
            val kfRegex = Regex(
                """\{"id":"([^"]*)","xM":([-\d.eE]+),"yM":([-\d.eE]+),"yawRad":([-\d.eE]+)(?:,"gYaw":([-\d.eE]+))?,"at":(\d+),"src":"([^"]*)","d":\[([^\]]*)]\}""",
            )
            for (m in kfRegex.findAll(json)) {
                val id = m.groupValues[1]
                val x = m.groupValues[2].toDoubleOrNull() ?: continue
                val y = m.groupValues[3].toDoubleOrNull() ?: continue
                val yaw = m.groupValues[4].toDoubleOrNull() ?: continue
                val gYaw = m.groupValues[5].toDoubleOrNull() ?: 0.0
                val at = m.groupValues[6].toLongOrNull() ?: 0L
                val src = m.groupValues[7]
                val parts = m.groupValues[8].split(',')
                if (parts.size != VisualDescriptor.DIM) continue
                val arr = FloatArray(VisualDescriptor.DIM)
                var ok = true
                for (i in parts.indices) {
                    val v = parts[i].toFloatOrNull()
                    if (v == null || !v.isFinite()) {
                        ok = false
                        break
                    }
                    arr[i] = v
                }
                if (ok) {
                    index.enroll(
                        VisualKeyframe(
                            id = id,
                            mapId = mapId,
                            xM = x,
                            yM = y,
                            yawRad = yaw,
                            descriptor = VisualDescriptor(arr),
                            capturedAtMs = at,
                            source = src,
                            gimbalYawRad = gYaw,
                        ),
                    )
                }
            }
            return index
        }
    }
}

/**
 * Tier 2 (visual recall + local LiDAR refine) acceptance & anti-poisoning enrollment gate.
 *
 * Prevents symmetric corridor/room walls or unmapped headings from chaining a weak visual match
 * into a distant local LiDAR optimum and persisting a poisoned keyframe into [VisualKeyframeIndex].
 */
object VisualRelocalizeGate {
    const val MIN_ACCEPT_SIMILARITY = 0.74
    const val MIN_ACCEPT_LIDAR_SCORE = 0.44
    const val MIN_ACCEPT_HIT_FRACTION = 0.40
    const val MAX_ACCEPT_POS_SHIFT_M = 0.70
    const val MAX_ACCEPT_YAW_SHIFT_DEG = 30.0

    const val MIN_ENROLL_SIMILARITY = 0.85
    const val MIN_ENROLL_LIDAR_SCORE = 0.58
    const val MIN_ENROLL_HIT_FRACTION = 0.52
    const val MAX_ENROLL_POS_SHIFT_M = 0.55
    const val MAX_ENROLL_YAW_SHIFT_DEG = 22.0

    fun shouldAcceptTier2(
        similarity: Double,
        lidarScore: Double,
        lidarHitFraction: Double,
        posShiftFromPriorM: Double,
        yawShiftFromPriorDeg: Double,
    ): Boolean =
        similarity >= MIN_ACCEPT_SIMILARITY &&
            lidarScore >= MIN_ACCEPT_LIDAR_SCORE &&
            lidarHitFraction >= MIN_ACCEPT_HIT_FRACTION &&
            posShiftFromPriorM <= MAX_ACCEPT_POS_SHIFT_M &&
            abs(yawShiftFromPriorDeg) <= MAX_ACCEPT_YAW_SHIFT_DEG

    fun shouldEnrollFromTier2(
        similarity: Double,
        lidarScore: Double,
        lidarHitFraction: Double,
        posShiftFromPriorM: Double,
        yawShiftFromPriorDeg: Double,
    ): Boolean =
        similarity >= MIN_ENROLL_SIMILARITY &&
            lidarScore >= MIN_ENROLL_LIDAR_SCORE &&
            lidarHitFraction >= MIN_ENROLL_HIT_FRACTION &&
            posShiftFromPriorM <= MAX_ENROLL_POS_SHIFT_M &&
            abs(yawShiftFromPriorDeg) <= MAX_ENROLL_YAW_SHIFT_DEG
}
