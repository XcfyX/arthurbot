package dev.mibot.core.navigation.mapping

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Parses the two lidar shapes the firmware actually emits:
 *
 * 1. `/api/lidar` — full FM1828 status document with `points: [[angleDeg, rangeMm], ...]`
 *    (90 bins, 4° each, first at 2°). `ranges` (360 samples at 1°) is also accepted
 *    for the RADAR-1 proposal shape.
 * 2. WS telemetry `lidar` field — the compact summary (`fm1828LidarSummaryJson`),
 *    which carries health/age only and **no ranges**. Such a frame is metadata; the
 *    mapper uses it to decide freshness/epoch, never to add cells.
 *
 * Malformed documents throw [IllegalArgumentException]; the mapper turns that into a
 * dropped frame instead of guessing. Individual malformed points are counted in
 * [LidarSweep.rejectedPoints] instead of poisoning the whole sweep.
 */
object LidarSweepParser {

    fun parseApi(json: String, receivedAtMs: Long): LidarSweep = try {
        val root = JSONObject(json)
        val points = root.optJSONArray("points")
        val ranges = root.optJSONArray("ranges")
        when {
            points != null -> {
                ParserCounters().let { counters ->
                    val bins = binsFromPoints(points, counters)
                    build(root, receivedAtMs, bins, counters.rejected)
                }
            }
            ranges != null -> build(
                root, receivedAtMs,
                binsFromRanges(ranges, root.optDouble("angleStartDeg", 0.0),
                    root.optDouble("angleStepDeg", 1.0)),
                0,
            )
            else -> build(root, receivedAtMs, null, 0)
        }
    } catch (e: JSONException) {
        throw IllegalArgumentException("malformed lidar document: ${e.message}", e)
    }

    /**
     * Accepts either a whole telemetry frame (`{"...":..., "lidar":{...}}`) or the
     * `lidar` summary object alone. The summary never has ranges.
     */
    fun parseTelemetryLidar(json: String, receivedAtMs: Long): LidarSweep = try {
        val outer = JSONObject(json)
        val lidar = outer.optJSONObject("lidar")
            ?: if (outer.optString("device") == "FM1828") outer
            else throw IllegalArgumentException("telemetry frame has no lidar object")
        build(lidar, receivedAtMs, null, 0)
    } catch (e: JSONException) {
        throw IllegalArgumentException("malformed telemetry frame: ${e.message}", e)
    }

    private fun build(root: JSONObject, receivedAtMs: Long, rangesM: DoubleArray?,
                      rejectedPoints: Int): LidarSweep {
        val revolutions = root.optLong("revolutions", 0L)
        val paired = parsePairedPose(root)
        // A pose whose `rev` is not this revolution's is another sweep's pose. Using
        // it would reintroduce exactly the skew this field exists to remove, so it is
        // dropped instead of "close enough".
        val pairedUsable = paired != null && paired.rev == revolutions
        return LidarSweep(
            sweepAtMs = root.optLong("sweepAt", 0L),
            receivedAtMs = receivedAtMs,
            boot = if (root.has("boot") && !root.isNull("boot")) root.optLong("boot") else null,
            originId = if (root.has("originId") && !root.isNull("originId")) root.optLong("originId") else null,
            session = root.optLong("session", 0L),
            epoch = root.optLong("epoch", 0L),
            health = root.optString("health", "UNKNOWN"),
            fresh = root.optBoolean("fresh", false),
            enabled = root.optBoolean("enabled", false),
            coveragePct = root.optInt("coveragePct", 0),
            ageMs = root.optLong("ageMs", LIDAR_AGE_UNKNOWN_MS),
            revolutions = revolutions,
            rangesM = rangesM,
            rejectedPoints = rejectedPoints,
            sweepStartAtMs = root.optLong("sweepStartAt", -1L).takeIf { it >= 0L },
            sectorDtMs = parseSectorDt(root),
            pairedPose = if (pairedUsable) paired.pose else null,
            pairedPoseOriginId = if (pairedUsable) paired.originId else null,
            pairedPoseLinearMps = if (pairedUsable) paired.linearMps else null,
            pairedPoseAngularDps = if (pairedUsable) paired.angularDps else null,
        )
    }

    private data class PairedPose(
        val rev: Long,
        val pose: Pose2D,
        val originId: Long?,
        val linearMps: Double?,
        val angularDps: Double?,
    )

    /**
     * The `pose` block of `/api/lidar`: the odometry pose recorded for this
     * revolution. Anything uncertain yields null — `valid:false`, a missing `rev`,
     * a non-finite number, or a frame other than `ODOM_LOCAL_RESET`. A live pose
     * is never substituted for it.
     */
    private fun parsePairedPose(root: JSONObject): PairedPose? {
        val obj = root.optJSONObject("pose") ?: return null
        if (obj.has("valid") && !obj.optBoolean("valid", true)) return null
        if (!obj.has("rev") || obj.isNull("rev")) return null
        val rev = obj.optLong("rev", -1L)
        if (rev < 0L) return null
        val xMm = obj.optDouble("xMm", Double.NaN)
        val yMm = obj.optDouble("yMm", Double.NaN)
        val headingDeg = obj.optDouble("headingDeg", Double.NaN)
        if (!xMm.isFinite() || !yMm.isFinite() || !headingDeg.isFinite()) return null
        val frame = if (obj.has("frame") && !obj.isNull("frame")) obj.optString("frame") else null
        if (frame != null && frame != "ODOM_LOCAL_RESET") return null
        val originId = if (obj.has("originId") && !obj.isNull("originId")) obj.optLong("originId") else null
        val linearMps = obj.optDouble("linearMmS", Double.NaN).takeIf { it.isFinite() }?.div(1000.0)
        val angular = obj.optDouble("angularDps", Double.NaN).takeIf { it.isFinite() }
        return PairedPose(
            rev = rev,
            pose = Pose2D(xMm / 1000.0, yMm / 1000.0, Math.toRadians(headingDeg)),
            originId = originId,
            linearMps = linearMps,
            angularDps = angular,
        )
    }

    /**
     * 90 sector offsets in ms, `-1` for "no valid frame in this sector". The whole
     * list is discarded when it is not exactly 90 entries, holds a non-integer or
     * a value outside `[-1, MAX_SECTOR_DT_MS]`: a partial list silently mislabels
     * which sectors were actually sampled.
     */
    private fun parseSectorDt(root: JSONObject): List<Int>? {
        val arr = root.optJSONArray("sectorDtMs") ?: return null
        if (arr.length() != LIDAR_BIN_COUNT) return null
        val out = ArrayList<Int>(LIDAR_BIN_COUNT)
        for (i in 0 until LIDAR_BIN_COUNT) {
            val raw = arr.opt(i) as? Number ?: return null
            val value = raw.toDouble()
            if (!value.isFinite() || value != Math.rint(value)) return null
            val n = value.toInt()
            if (n < -1 || n > MAX_SECTOR_DT_MS) return null
            out.add(n)
        }
        return out
    }

    private class ParserCounters {
        var rejected = 0
    }

    /**
     * 90 bins, first at 2°, 4° step. A duplicate bin or an off-grid angle is
     * rejected (first echo wins); a zero/negative range is a missing echo and
     * stays NaN without being counted as malformed.
     */
    private fun binsFromPoints(points: JSONArray, counters: ParserCounters): DoubleArray {
        val bins = DoubleArray(LIDAR_BIN_COUNT) { Double.NaN }
        for (i in 0 until points.length()) {
            val point = points.optJSONArray(i)
            if (point == null || point.length() < 2) {
                counters.rejected++
                continue
            }
            val angle = point.optDouble(0, Double.NaN)
            val mm = point.optDouble(1, Double.NaN)
            if (!mm.isFinite() || mm <= 0.0) continue
            val bin = lidarBinForAngleDeg(angle)
            if (bin == null || bins[bin].isFinite()) {
                counters.rejected++
                continue
            }
            if (mm > LIDAR_ABS_MAX_RANGE_M * 1000.0) {
                counters.rejected++
                continue
            }
            // A legal echo beyond the mapping cap is not a bad frame: it is simply
            // not evidence this grid uses. Counting it as rejected marked every
            // revolution with a real wall past 3.5 m as degraded.
            if (mm > LIDAR_MAX_RANGE_M * 1000.0) continue
            bins[bin] = mm / 1000.0
        }
        return bins
    }

    /**
     * RADAR-1 style array: either 90 bins (4° step) or 360 samples (1° step).
     * A 360 sample is folded into its 4° bin using the minimum echo — the
     * conservative choice when deciding whether something blocks that sector.
     */
    private fun binsFromRanges(ranges: JSONArray, startDeg: Double, stepDeg: Double): DoubleArray {
        val bins = DoubleArray(LIDAR_BIN_COUNT) { Double.NaN }
        when (ranges.length()) {
            LIDAR_BIN_COUNT -> {
                for (i in 0 until LIDAR_BIN_COUNT) {
                    val mm = ranges.optDouble(i, Double.NaN)
                    if (mm.isFinite() && mm > 0.0 && mm <= LIDAR_MAX_RANGE_M * 1000.0) {
                        bins[i] = mm / 1000.0
                    }
                }
            }
            360 -> {
                for (i in 0 until 360) {
                    val mm = ranges.optDouble(i, Double.NaN)
                    if (!mm.isFinite() || mm <= 0.0) continue
                    if (mm > LIDAR_MAX_RANGE_M * 1000.0) continue
                    val angle = ((startDeg + stepDeg * i) % 360.0 + 360.0) % 360.0
                    val bin = foldAngleToBin(angle) ?: continue
                    val value = mm / 1000.0
                    if (!bins[bin].isFinite() || value < bins[bin]) bins[bin] = value
                }
            }
            else -> throw IllegalArgumentException(
                "ranges array must have $LIDAR_BIN_COUNT or 360 entries, got ${ranges.length()}")
        }
        return bins
    }

    /**
     * Folds a 1°-step angle into its 4° sector. Bins are centred on 2° + 4° * i
     * (the bearing the firmware reports for `points`), so bin i covers
     * [4i, 4i+4). Folding by [2+4i, 6+4i) instead shifted every folded echo by
     * 2°: an echo at 5° landed in bin 0 (bearing 2°) while its true sector is
     * bin 1 (bearing 6°).
     */
    private fun foldAngleToBin(angleDeg: Double): Int? {
        if (!angleDeg.isFinite() || angleDeg < 0.0 || angleDeg >= 360.0) return null
        val bin = (angleDeg / LIDAR_BIN_STEP_DEG).toInt()
        return if (bin in 0 until LIDAR_BIN_COUNT) bin else null
    }
}

/**
 * Upper bound for one sector's offset inside a revolution, in ms. A full
 * revolution is ~800 ms on this hardware; 8000 ms is an order of magnitude
 * above that, so a larger value proves a unit error or a corrupted array
 * rather than a slow sweep.
 */
private const val MAX_SECTOR_DT_MS = 8_000
