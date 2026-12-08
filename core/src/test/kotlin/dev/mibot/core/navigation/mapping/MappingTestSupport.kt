package dev.mibot.core.navigation.mapping

internal fun sweep(
    rangesM: DoubleArray?,
    sweepAtMs: Long = 1_000,
    receivedAtMs: Long = sweepAtMs,
    boot: Long? = 7L,
    originId: Long? = 1L,
    fresh: Boolean = true,
    coveragePct: Int = 100,
    rejectedPoints: Int = 0,
    health: String = "FRESH_COMPLETE_SWEEP",
    enabled: Boolean = true,
    ageMs: Long = 0,
    sweepStartAtMs: Long? = null,
    sectorDtMs: List<Int>? = null,
    pairedPose: Pose2D? = null,
    pairedPoseOriginId: Long? = null,
    pairedPoseAngularDps: Double? = null,
): LidarSweep = LidarSweep(
    sweepAtMs = sweepAtMs,
    receivedAtMs = receivedAtMs,
    boot = boot,
    originId = originId,
    session = 1,
    epoch = 1,
    health = health,
    fresh = fresh,
    enabled = enabled,
    coveragePct = coveragePct,
    ageMs = ageMs,
    revolutions = 10,
    rangesM = rangesM,
    rejectedPoints = rejectedPoints,
    sweepStartAtMs = sweepStartAtMs,
    sectorDtMs = sectorDtMs,
    pairedPose = pairedPose,
    pairedPoseOriginId = pairedPoseOriginId,
    pairedPoseAngularDps = pairedPoseAngularDps,
)

internal fun bins(vararg entries: Pair<Int, Double>): DoubleArray {
    val bins = DoubleArray(LIDAR_BIN_COUNT) { Double.NaN }
    for ((bin, range) in entries) bins[bin] = range
    return bins
}

internal fun allBins(rangeM: Double): DoubleArray = DoubleArray(LIDAR_BIN_COUNT) { rangeM }

internal fun countsForDistanceM(distanceM: Double, countsPerMeter: Double = 19710.4): Int =
    Math.round(distanceM * countsPerMeter).toInt()

internal fun straightCounts(distanceM: Double, countsPerMeter: Double = 19710.4): IntArray {
    val counts = countsForDistanceM(distanceM, countsPerMeter)
    return intArrayOf(counts, counts, counts, counts)
}

internal fun turningCounts(leftDistanceM: Double, rightDistanceM: Double,
                           countsPerMeter: Double = 19710.4): IntArray {
    val left = countsForDistanceM(leftDistanceM, countsPerMeter)
    val right = countsForDistanceM(rightDistanceM, countsPerMeter)
    return intArrayOf(left, left, right, right)
}
