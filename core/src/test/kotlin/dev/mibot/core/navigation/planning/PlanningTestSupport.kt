package dev.mibot.core.navigation.planning

import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D

/**
 * Builds an occupancy grid from ASCII rows. '#' occupied, '.' free, anything
 * else unknown. Rows are written top-of-map first, so row 0 becomes
 * y = height-1 (north is up).
 */
internal fun asciiGrid(vararg rows: String, resolutionM: Double = 0.1): OccupancyGrid {
    require(rows.isNotEmpty())
    val height = rows.size
    val width = rows.maxOf { it.length }
    val payload = ByteArray(width * height) { OccupancyGrid.UNKNOWN_BYTE.toByte() }
    for (rowIndex in 0 until height) {
        val row = rows[rowIndex]
        val y = height - 1 - rowIndex
        for (x in row.indices) {
            payload[y * width + x] = when (row[x]) {
                '.' -> OccupancyGrid.FREE_BYTE.toByte()
                '#' -> OccupancyGrid.OCCUPIED_BYTE.toByte()
                else -> OccupancyGrid.UNKNOWN_BYTE.toByte()
            }
        }
    }
    return OccupancyGrid.fromInt8(payload, width, height, resolutionM)
}

internal fun OccupancyGrid.cellWorld(cx: Int, cy: Int): WorldPoint =
    WorldPoint(originXM + (cx + 0.5) * resolutionM, originYM + (cy + 0.5) * resolutionM)

internal fun OccupancyGrid.poseAt(cx: Int, cy: Int, yawRad: Double = 0.0): Pose2D {
    val point = cellWorld(cx, cy)
    return Pose2D(point.xM, point.yM, yawRad)
}

/** A 90-bin sweep with every bin NaN except the given `bin to range` pairs. */
internal fun sweep90(
    vararg entries: Pair<Int, Double>,
    sweepAtMs: Long = 1_000L,
    receivedAtMs: Long = sweepAtMs,
    ageMs: Long = 0L,
    fresh: Boolean = true,
    enabled: Boolean = true,
): LidarSweep {
    val ranges = DoubleArray(90) { Double.NaN }
    for ((bin, range) in entries) ranges[bin] = range
    return LidarSweep(
        sweepAtMs = sweepAtMs,
        receivedAtMs = receivedAtMs,
        boot = 1L,
        originId = 1L,
        session = 1L,
        epoch = 1L,
        health = "FRESH_COMPLETE_SWEEP",
        fresh = fresh,
        enabled = enabled,
        coveragePct = 100,
        ageMs = ageMs,
        revolutions = 10L,
        rangesM = ranges,
    )
}

internal fun sweep90All(rangeM: Double): LidarSweep = LidarSweep(
    sweepAtMs = 1_000L,
    receivedAtMs = 1_000L,
    boot = 1L,
    originId = 1L,
    session = 1L,
    epoch = 1L,
    health = "FRESH_COMPLETE_SWEEP",
    fresh = true,
    enabled = true,
    coveragePct = 100,
    ageMs = 0L,
    revolutions = 10L,
    rangesM = DoubleArray(90) { rangeM },
)
