package dev.mibot.core.navigation.facade

import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.LidarSweep
import dev.mibot.core.navigation.mapping.MapFileCodec
import dev.mibot.core.navigation.mapping.MapHeader
import dev.mibot.core.navigation.mapping.MapPoseJson
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.RecoveryConfig
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

internal const val NAV_TEST_WIDTH = 80
internal const val NAV_TEST_HEIGHT = 60
internal const val NAV_TEST_RESOLUTION = 0.1
internal const val NAV_TEST_ORIGIN_X = -4.0
internal const val NAV_TEST_ORIGIN_Y = -3.0
internal const val NAV_TEST_COUNTS_PER_METER = 19710.4

internal fun navConfig(
    planOptions: PlanOptions = PlanOptions(),
    recoveryConfig: RecoveryConfig = RecoveryConfig(),
    minFrameIntervalMs: Long = 0L,
    initialPose: Pose2D = Pose2D.IDENTITY,
): NavigationConfig = NavigationConfig(
    width = NAV_TEST_WIDTH,
    height = NAV_TEST_HEIGHT,
    resolutionM = NAV_TEST_RESOLUTION,
    originXM = NAV_TEST_ORIGIN_X,
    originYM = NAV_TEST_ORIGIN_Y,
    odometry = NavigationOdometryConfig(initialPose = initialPose),
    planOptions = planOptions,
    recoveryConfig = recoveryConfig,
    minFrameIntervalMs = minFrameIntervalMs,
)

/**
 * A 90-bin sweep of a rectangular room `[-halfX, halfX] × [-halfY, halfY]`, seen from [pose].
 *
 * Every bin gets the true wall distance; [maxRangeM] only decides when a wall is
 * out of sensor range. The default is wider than the test room (对角线约 7.2 m)
 * so a synthetic sweep still returns the far wall as an echo instead of leaving
 * forward cells UNKNOWN; the grid itself still clamps real echoes at its own
 * 3.5 m limit, exactly as the firmware range does.
 */
internal fun roomSweep(
    pose: Pose2D,
    sweepAtMs: Long,
    receivedAtMs: Long = sweepAtMs,
    boot: Long? = 1L,
    originId: Long? = 1L,
    session: Long = 1L,
    epoch: Long = 1L,
    fresh: Boolean = true,
    enabled: Boolean = true,
    coveragePct: Int = 100,
    ageMs: Long = 0L,
    halfX: Double = 3.0,
    halfY: Double = 2.0,
    maxRangeM: Double = 8.0,
): LidarSweep {
    val ranges = DoubleArray(90) { bin ->
        val worldAngle = pose.yawRad + Math.toRadians(2.0 + 4.0 * bin)
        val distance = boxExit(
            pose.xM, pose.yM, cos(worldAngle), sin(worldAngle), halfX, halfY)
        if (distance.isFinite() && distance > 0.0 && distance <= maxRangeM) distance else Double.NaN
    }
    return LidarSweep(
        sweepAtMs = sweepAtMs,
        receivedAtMs = receivedAtMs,
        boot = boot,
        originId = originId,
        session = session,
        epoch = epoch,
        health = "FRESH_COMPLETE_SWEEP",
        fresh = fresh,
        enabled = enabled,
        coveragePct = coveragePct,
        ageMs = ageMs,
        revolutions = 10L,
        rangesM = ranges,
    )
}

private fun boxExit(
    x: Double, y: Double, dx: Double, dy: Double, halfX: Double, halfY: Double,
): Double {
    var t = Double.POSITIVE_INFINITY
    if (dx > 1e-12) t = min(t, (halfX - x) / dx) else if (dx < -1e-12) t = min(t, (-halfX - x) / dx)
    if (dy > 1e-12) t = min(t, (halfY - y) / dy) else if (dy < -1e-12) t = min(t, (-halfY - y) / dy)
    return t
}

/** Serialises a sweep into the firmware's `/api/lidar` document (only real echoes become points). */
internal fun sweepToApiJson(sweep: LidarSweep): String {
    val ranges = sweep.rangesM ?: error("sweep has no ranges")
    val json = StringBuilder(1024)
    json.append("{\"sweepAt\":").append(sweep.sweepAtMs)
    json.append(",\"boot\":").append(sweep.boot ?: 1L)
    json.append(",\"originId\":").append(sweep.originId ?: 1L)
    json.append(",\"session\":").append(sweep.session)
    json.append(",\"epoch\":").append(sweep.epoch)
    json.append(",\"health\":\"").append(sweep.health).append('"')
    json.append(",\"fresh\":").append(sweep.fresh)
    json.append(",\"enabled\":").append(sweep.enabled)
    json.append(",\"coveragePct\":").append(sweep.coveragePct)
    json.append(",\"ageMs\":").append(sweep.ageMs)
    json.append(",\"revolutions\":").append(sweep.revolutions)
    json.append(",\"points\":[")
    var first = true
    for (bin in ranges.indices) {
        val range = ranges[bin]
        if (!range.isFinite() || range <= 0.0) continue
        if (!first) json.append(',')
        first = false
        json.append('[').append(2.0 + 4.0 * bin).append(',')
            .append((range * 1000.0).toInt()).append(']')
    }
    json.append("]}")
    return json.toString()
}

/** A sweep with the given `bin to range` entries and NaN elsewhere. */
internal fun sweepWithBins(
    entries: List<Pair<Int, Double>>,
    sweepAtMs: Long,
    receivedAtMs: Long = sweepAtMs,
    boot: Long? = 1L,
    originId: Long? = 1L,
    fresh: Boolean = true,
    enabled: Boolean = true,
    coveragePct: Int = 100,
    ageMs: Long = 0L,
): LidarSweep {
    val ranges = DoubleArray(90) { Double.NaN }
    for ((bin, range) in entries) ranges[bin] = range
    return LidarSweep(
        sweepAtMs = sweepAtMs,
        receivedAtMs = receivedAtMs,
        boot = boot,
        originId = originId,
        session = 1L,
        epoch = 1L,
        health = "FRESH_COMPLETE_SWEEP",
        fresh = fresh,
        enabled = enabled,
        coveragePct = coveragePct,
        ageMs = ageMs,
        revolutions = 1L,
        rangesM = ranges,
    )
}

/** All-known FREE grid the size of the test map. */
internal fun openGrid(): OccupancyGrid = OccupancyGrid.fromInt8(
    ByteArray(NAV_TEST_WIDTH * NAV_TEST_HEIGHT) { OccupancyGrid.FREE_BYTE.toByte() },
    NAV_TEST_WIDTH, NAV_TEST_HEIGHT, NAV_TEST_RESOLUTION,
    NAV_TEST_ORIGIN_X, NAV_TEST_ORIGIN_Y,
)

/** A one-cell-wide north corridor at x ≈ 0.05, surrounded by occupied cells. */
internal fun corridorGrid(): OccupancyGrid {
    val payload = ByteArray(NAV_TEST_WIDTH * NAV_TEST_HEIGHT) { OccupancyGrid.OCCUPIED_BYTE.toByte() }
    val column = 40
    for (y in 15..45) payload[y * NAV_TEST_WIDTH + column] = OccupancyGrid.FREE_BYTE.toByte()
    return OccupancyGrid.fromInt8(
        payload, NAV_TEST_WIDTH, NAV_TEST_HEIGHT, NAV_TEST_RESOLUTION,
        NAV_TEST_ORIGIN_X, NAV_TEST_ORIGIN_Y,
    )
}

/** Every cell free except a full-height wall at cell x = 50 (world ≈ 1.0 m). */
internal fun wallGrid(): OccupancyGrid {
    val payload = ByteArray(NAV_TEST_WIDTH * NAV_TEST_HEIGHT) { OccupancyGrid.FREE_BYTE.toByte() }
    for (y in 0 until NAV_TEST_HEIGHT) {
        payload[y * NAV_TEST_WIDTH + 50] = OccupancyGrid.OCCUPIED_BYTE.toByte()
    }
    return OccupancyGrid.fromInt8(
        payload, NAV_TEST_WIDTH, NAV_TEST_HEIGHT, NAV_TEST_RESOLUTION,
        NAV_TEST_ORIGIN_X, NAV_TEST_ORIGIN_Y,
    )
}

internal fun writeMapFile(
    file: File,
    grid: OccupancyGrid,
    pose: Pose2D,
    version: String = MapFileCodec.VERSION,
    boot: Long? = 1L,
    originId: Long? = 1L,
    mapId: String = "test-map",
): File {
    val header = MapHeader(
        v = version,
        mapId = mapId,
        createdAt = "2026-11-25T00:00:00Z",
        updatedAt = "2026-11-25T00:00:00Z",
        session = 1L,
        epoch = 1L,
        resolution = grid.resolutionM,
        width = grid.width,
        height = grid.height,
        origin = MapPoseJson(grid.originXM, grid.originYM, 0.0),
        occupancyEncoding = "int8",
        pose = MapPoseJson(pose.xM, pose.yM, pose.yawRad),
        boot = boot,
        originId = originId,
    )
    file.absoluteFile.parentFile?.mkdirs()
    file.writeBytes(MapFileCodec.encode(grid, header, compress = false))
    return file
}

/** Corridor start pose and goal, facing +Y. */
internal fun corridorStartPose(): Pose2D = Pose2D(0.05, -1.0, PI / 2.0)
internal fun corridorGoal(): dev.mibot.core.navigation.planning.WorldPoint =
    dev.mibot.core.navigation.planning.WorldPoint(0.05, 0.5)

/** First OCCUPIED cell in row-major order, for tests that need a real obstacle. */
internal fun firstOccupiedCell(grid: GridSnapshot): Pair<Int, Int>? {
    for (y in 0 until grid.height) {
        for (x in 0 until grid.width) {
            if (grid.stateAt(x, y) == GridCellState.OCCUPIED) return x to y
        }
    }
    return null
}
