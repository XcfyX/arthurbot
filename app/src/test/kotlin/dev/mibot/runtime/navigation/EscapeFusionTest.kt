package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.mapping.LIDAR_BIN_COUNT
import dev.mibot.core.navigation.mapping.LidarSweep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S2 融合层 / 硬证据门的纯 JVM 单测。
 *
 * 覆盖 TASK_BRIEF.md §5 的 8 条要求：远墙不误杀、近障/黑名单 BLOCKED、盲区 UNKNOWN、
 * 地图准入与 4 个跳过码、`null == null` 陷阱、boot 0 哨兵、证据门各项、boot 只做 `==`。
 * 全部通过显式输入构造，不读时钟、不接设备。
 */
class EscapeFusionTest {

    // 扇区 0 = bins 86..89 + 0..3（8 格）；扇区 1 = 4..10（7 格）；扇区 2 = 11..18（8 格）。
    private val sector0Bins = intArrayOf(86, 87, 88, 89, 0, 1, 2, 3)

    private fun allRanges(m: Double = 2.0): DoubleArray =
        DoubleArray(LIDAR_BIN_COUNT) { m }

    private fun makeSweep(
        boot: Long? = 7L,
        originId: Long? = 3L,
        ranges: DoubleArray? = allRanges(),
        health: String = "FRESH_COMPLETE_SWEEP",
        fresh: Boolean = true,
        enabled: Boolean = true,
        coveragePct: Int = 100,
        ageMs: Long = 100L,
        revolutions: Long = 10L,
        receivedAtMs: Long = 5_000L,
        sweepAtMs: Long = 4_900L,
    ): LidarSweep = LidarSweep(
        sweepAtMs = sweepAtMs,
        receivedAtMs = receivedAtMs,
        boot = boot,
        originId = originId,
        session = 11L,
        epoch = 1L,
        health = health,
        fresh = fresh,
        enabled = enabled,
        coveragePct = coveragePct,
        ageMs = ageMs,
        revolutions = revolutions,
        rangesM = ranges,
    )

    /**
     * 40×40、100 mm 格的 LIDAR-MAP/1 帧（中心 ±2000 mm）。[blocked] 是 (col,row)，标 `'2'`；
     * 其余全是 `'0'`（未知）——本融合只读 BLOCKED，不把未知画成空闲。
     */
    private fun makeMap(
        blocked: List<Pair<Int, Int>> = emptyList(),
        boot: Long = 7L,
        originId: Long? = 3L,
        configured: Boolean = true,
        fresh: Boolean = true,
        recovered: Boolean = false,
        frameRotationDeg: Double = 0.0,
        mount: LidarMount? = null,
    ): LidarMapFrame {
        val width = 40
        val height = 40
        val cells = StringBuilder("0".repeat(width * height))
        for ((col, row) in blocked) cells.setCharAt(row * width + col, '2')
        return LidarMapFrame(
            boot = boot,
            rev = 1L,
            width = width,
            height = height,
            resolutionMm = 100.0,
            originId = originId,
            configured = configured,
            fresh = fresh,
            recovered = recovered,
            freeCells = 0,
            blockedCells = blocked.size,
            sweepAtMs = 4_900L,
            ageMs = 100L,
            frameRotationDeg = frameRotationDeg,
            mount = mount,
            cells = cells.toString(),
        )
    }

    private fun input(
        sweep: LidarSweep = makeSweep(),
        map: LidarMapFrame? = null,
        sessionBoot: Long? = 7L,
        sessionOriginId: Long? = 3L,
        lastAcceptedRevolutions: Long? = 9L,
        pose: EscapePose = EscapePose(0.0, 0.0, 0.0),
        nowMs: Long = 5_000L,
        espReceivedAtMs: Long = 5_000L,
        espLinkHold: Boolean = false,
        vobs: List<EscapeVirtualObstacle> = emptyList(),
        blacklist: Set<Int> = emptySet(),
        plannerSettings: EscapeSettings = EscapeSettings(minEligibleClearanceMm = 300.0),
        fusionSettings: EscapeFusionSettings = EscapeFusionSettings(),
    ): EscapeFusionInput = EscapeFusionInput(
        sweep = sweep,
        map = map,
        sessionBoot = sessionBoot,
        sessionOriginId = sessionOriginId,
        lastAcceptedRevolutions = lastAcceptedRevolutions,
        pose = pose,
        nowMs = nowMs,
        espReceivedAtMs = espReceivedAtMs,
        espLinkHold = espLinkHold,
        virtualObstacles = vobs,
        sessionBlacklistSectors = blacklist,
        plannerSettings = plannerSettings,
        fusionSettings = fusionSettings,
    )

    private fun ready(result: EscapeFusionResult): EscapeFusionResult.Ready {
        assertTrue("期望 Ready，实际 $result", result is EscapeFusionResult.Ready)
        return result as EscapeFusionResult.Ready
    }

    private fun wait(result: EscapeFusionResult): EscapeFusionResult.EvidenceWait {
        assertTrue("期望 EvidenceWait，实际 $result", result is EscapeFusionResult.EvidenceWait)
        return result as EscapeFusionResult.EvidenceWait
    }

    // ---- 1. 远处有墙也标 FREE（防误杀） ------------------------------------------------------

    @Test
    fun `a far wall beyond D_min stays FREE with the real distance`() {
        val r = ready(EscapeFusion.fuse(input()))

        assertEquals(ESCAPE_SECTOR_COUNT, r.observation.sectors.size)
        assertTrue(r.observation.sectors.all { it.state == EscapeSectorState.FREE })
        assertTrue(r.observation.sectors.all { it.nearestMm == 2000 })
        assertFalse(r.mapAligned)
        assertEquals(MAP_SKIPPED_ABSENT, r.mapSkipReason)
        assertEquals(100L, r.observation.scanAgeMs)
    }

    @Test
    fun `a map blocked cell far beyond D_min does not kill the sector`() {
        // (25,20) 格心 = (550, 50) mm，扇区 0，距中心 ≈552.3 mm > D_min=300 mm。
        val r = ready(EscapeFusion.fuse(input(map = makeMap(blocked = listOf(25 to 20)))))
        assertTrue(r.mapAligned)
        assertNull(r.mapSkipReason)
        assertEquals(EscapeSectorState.FREE, r.observation.sectors[0].state)
        assertEquals(552, r.observation.sectors[0].nearestMm)
        assertEquals(2000, r.observation.sectors[1].nearestMm)
    }

    // ---- 2. 净空不足 / 黑名单 → BLOCKED，nearestMm 不置空 -----------------------------------

    @Test
    fun `scan closer than D_min is BLOCKED and keeps the measured distance`() {
        val ranges = allRanges()
        for (bin in sector0Bins) ranges[bin] = 0.2
        val r = ready(EscapeFusion.fuse(input(sweep = makeSweep(ranges = ranges))))

        assertEquals(EscapeSectorState.BLOCKED, r.observation.sectors[0].state)
        assertEquals(200, r.observation.sectors[0].nearestMm)
        assertEquals(EscapeSectorState.FREE, r.observation.sectors[1].state)
    }

    @Test
    fun `map BLOCKED cell inside D_min is BLOCKED with nearest not null`() {
        // (22,20) 格心 = (250, 50) mm，距中心 ≈255.0 mm < D_min=300 mm。
        val r = ready(EscapeFusion.fuse(input(map = makeMap(blocked = listOf(22 to 20)))))
        assertTrue(r.mapAligned)
        assertEquals(EscapeSectorState.BLOCKED, r.observation.sectors[0].state)
        assertEquals(254, r.observation.sectors[0].nearestMm)
    }

    @Test
    fun `session blacklist blocks even a wide-open sector and keeps distance`() {
        val r = ready(EscapeFusion.fuse(input(blacklist = setOf(5))))
        assertEquals(EscapeSectorState.BLOCKED, r.observation.sectors[5].state)
        assertEquals(2000, r.observation.sectors[5].nearestMm)
        assertEquals(EscapeSectorState.FREE, r.observation.sectors[4].state)
    }

    @Test
    fun `session virtual obstacle participates in the minimum distance`() {
        val near = ready(EscapeFusion.fuse(input(vobs = listOf(EscapeVirtualObstacle(200.0, 0.0)))))
        assertEquals(EscapeSectorState.BLOCKED, near.observation.sectors[0].state)
        assertEquals(200, near.observation.sectors[0].nearestMm)

        // +Y 350 mm = 90°，落在扇区 3；>= D_min 时只记录距离，仍 FREE。
        val far = ready(EscapeFusion.fuse(input(vobs = listOf(EscapeVirtualObstacle(0.0, 350.0)))))
        assertEquals(EscapeSectorState.FREE, far.observation.sectors[3].state)
        assertEquals(350, far.observation.sectors[3].nearestMm)
    }

    @Test
    fun `a virtual obstacle at the rotation centre is rejected fail closed`() {
        val r = wait(EscapeFusion.fuse(input(vobs = listOf(EscapeVirtualObstacle(0.0, 0.0)))))
        assertEquals(EscapeEvidenceRefusal.VOBS_INVALID, r.reason)
    }

    // ---- 3. 盲区 / 覆盖不足 → UNKNOWN，nearestMm 保留 ----------------------------------------

    @Test
    fun `too few valid bins in a sector is UNKNOWN and keeps nearest`() {
        val ranges = allRanges()
        // 扇区 2 = bins 11..18：只留 17/18 有效 → 2/8 = 0.25 < ρ_min。
        for (bin in 11..16) ranges[bin] = Double.NaN
        val r = ready(EscapeFusion.fuse(input(sweep = makeSweep(ranges = ranges))))

        assertEquals(EscapeSectorState.UNKNOWN, r.observation.sectors[2].state)
        assertEquals(2000, r.observation.sectors[2].nearestMm)
        assertEquals(8, r.sectors[2].bins)
        assertEquals(2, r.sectors[2].validBins)
    }

    @Test
    fun `a long consecutive invalid arc marks UNKNOWN even when the fraction passes`() {
        val ranges = allRanges()
        // 扇区 2 = bins 11..18：11..13 连续无效 = 12° > 10°；仍剩 5/8 = 0.625 >= ρ_min。
        for (bin in 11..13) ranges[bin] = Double.NaN
        val r = ready(EscapeFusion.fuse(input(sweep = makeSweep(ranges = ranges))))

        assertEquals(EscapeSectorState.UNKNOWN, r.observation.sectors[2].state)
        assertEquals(2000, r.observation.sectors[2].nearestMm)
        assertEquals(12.0, r.sectors[2].maxInvalidGapDeg, 1e-9)
        assertEquals(5, r.sectors[2].validBins)
    }

    // ---- 4. mapAligned 全真参与融合；三个跳过分支 -------------------------------------------

    @Test
    fun `an aligned map joins the fusion and an unaligned one is skipped with a reason`() {
        val aligned = ready(EscapeFusion.fuse(input(map = makeMap(blocked = listOf(22 to 20)))))
        assertTrue(aligned.mapAligned)
        assertEquals(EscapeSectorState.BLOCKED, aligned.observation.sectors[0].state)

        val recovered = makeMap(blocked = listOf(22 to 20), configured = false, fresh = false, recovered = true)
        val recoveredResult = ready(EscapeFusion.fuse(input(map = recovered)))
        assertFalse(recoveredResult.mapAligned)
        assertEquals(MAP_SKIPPED_RECOVERED, recoveredResult.mapSkipReason)
        assertEquals(EscapeSectorState.FREE, recoveredResult.observation.sectors[0].state)
        assertEquals(2000, recoveredResult.observation.sectors[0].nearestMm)

        val unconfigured = makeMap(blocked = listOf(22 to 20), configured = false)
        val unconfiguredResult = ready(EscapeFusion.fuse(input(map = unconfigured)))
        assertFalse(unconfiguredResult.mapAligned)
        assertEquals(MAP_SKIPPED_STALE, unconfiguredResult.mapSkipReason)
        assertEquals(EscapeSectorState.FREE, unconfiguredResult.observation.sectors[0].state)

        val stale = makeMap(blocked = listOf(22 to 20), fresh = false)
        val staleResult = ready(EscapeFusion.fuse(input(map = stale)))
        assertFalse(staleResult.mapAligned)
        assertEquals(MAP_SKIPPED_STALE, staleResult.mapSkipReason)
        assertEquals(EscapeSectorState.FREE, staleResult.observation.sectors[0].state)
    }

    @Test
    fun `sweep and map boot or origin mismatch skips the map as EPOCH_MISMATCH`() {
        val r = ready(
            EscapeFusion.fuse(
                input(map = makeMap(blocked = listOf(22 to 20), originId = 4L), sessionOriginId = 3L),
            ),
        )
        assertFalse(r.mapAligned)
        assertEquals(MAP_SKIPPED_EPOCH_MISMATCH, r.mapSkipReason)
        assertEquals(2000, r.observation.sectors[0].nearestMm)
    }

    // ---- 5. null == null 陷阱 ---------------------------------------------------------------

    @Test
    fun `null originIds are not aligned even when both are null`() {
        val sweep = makeSweep(originId = null)
        val map = makeMap(originId = null)

        assertFalse(EscapeFusion.isMapAligned(map, sweep))
        assertEquals(MAP_SKIPPED_ORIGIN_MISSING, EscapeFusion.mapSkipReason(map, sweep))
        // 只有地图缺 originId 时同样不对齐（扫描本身有 originId）。
        val mapOnlyMissing = makeMap(originId = null)
        assertFalse(EscapeFusion.isMapAligned(mapOnlyMissing, makeSweep()))
        assertEquals(MAP_SKIPPED_ORIGIN_MISSING, EscapeFusion.mapSkipReason(mapOnlyMissing, makeSweep()))
        // 证据门同样拒绝 sweep.originId 缺失，不进入融合。
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_ORIGIN_MISSING,
            wait(EscapeFusion.fuse(input(sweep = sweep))).reason,
        )
    }

    // ---- 6. boot 缺失折叠 0L 的哨兵 -----------------------------------------------------------

    @Test
    fun `map boot 0 is treated as stale and never aligned`() {
        val map = makeMap(boot = 0L, blocked = listOf(22 to 20))
        assertFalse(EscapeFusion.isMapAligned(map, makeSweep()))
        assertEquals(MAP_SKIPPED_STALE, EscapeFusion.mapSkipReason(map, makeSweep()))

        val r = ready(EscapeFusion.fuse(input(map = map)))
        assertFalse(r.mapAligned)
        assertEquals(MAP_SKIPPED_STALE, r.mapSkipReason)
        assertEquals(2000, r.observation.sectors[0].nearestMm)
    }

    @Test
    fun `sweep boot 0 is refused by the evidence gate`() {
        val r = wait(EscapeFusion.fuse(input(sweep = makeSweep(boot = 0L), sessionBoot = 0L)))
        assertEquals(EscapeEvidenceRefusal.SWEEP_BOOT_MISSING, r.reason)
    }

    // ---- 7. 证据门逐项 -----------------------------------------------------------------------

    @Test
    fun `evidence gate refuses missing ranges wrong bins disabled and unhealthy sweeps`() {
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_NO_RANGES,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(ranges = null)))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_WRONG_BIN_COUNT,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(ranges = DoubleArray(50) { 1.0 })))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_DISABLED,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(enabled = false)))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_HEALTH_NOT_COMPLETE,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(health = "SWEEP_STALE_PARTIAL_INPUT")))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_NOT_FRESH,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(fresh = false)))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_COVERAGE_LOW,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(coveragePct = 60)))).reason,
        )
    }

    @Test
    fun `evidence gate refuses stale app age and non advancing revolutions`() {
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_AGE_TOO_OLD,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(ageMs = 601L)))).reason,
        )
        // 固件 ageMs 只有 500，但 App 本地又压了 100 ms → 总 600 恰好通过。
        val atLimit = ready(
            EscapeFusion.fuse(
                input(
                    sweep = makeSweep(ageMs = 500L, receivedAtMs = 5_000L),
                    nowMs = 5_100L,
                    espReceivedAtMs = 5_100L,
                ),
            ),
        )
        assertEquals(600L, atLimit.observation.scanAgeMs)
        // 再多 1 ms 即拒绝。
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_AGE_TOO_OLD,
            wait(
                EscapeFusion.fuse(
                    input(
                        sweep = makeSweep(ageMs = 500L, receivedAtMs = 5_000L),
                        nowMs = 5_101L,
                        espReceivedAtMs = 5_101L,
                    ),
                ),
            ).reason,
        )

        assertEquals(
            EscapeEvidenceRefusal.SWEEP_REVOLUTIONS_NOT_ADVANCING,
            wait(EscapeFusion.fuse(input(lastAcceptedRevolutions = 10L))).reason,
        )
        assertTrue(
            EscapeFusion.fuse(input(lastAcceptedRevolutions = 9L)) is EscapeFusionResult.Ready,
        )
    }

    @Test
    fun `evidence gate refuses boot or origin mismatch with the session baseline`() {
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_BOOT_MISMATCH,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(boot = 7L), sessionBoot = 9L))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_ORIGIN_MISMATCH,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(originId = 3L), sessionOriginId = 4L))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.SESSION_BASELINE_MISSING,
            wait(EscapeFusion.fuse(input(sessionBoot = null))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_ORIGIN_MISSING,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(originId = null)))).reason,
        )
    }

    @Test
    fun `evidence gate refuses stale or holding ESP status frames`() {
        assertEquals(
            EscapeEvidenceRefusal.ESP_STATUS_STALE,
            wait(
                EscapeFusion.fuse(
                    input(nowMs = 5_000L, espReceivedAtMs = 4_499L),
                ),
            ).reason,
        )
        // 恰好 500 ms 通过。
        assertTrue(
            EscapeFusion.fuse(
                input(nowMs = 5_000L, espReceivedAtMs = 4_500L),
            ) is EscapeFusionResult.Ready,
        )
        assertEquals(
            EscapeEvidenceRefusal.ESP_LINK_HOLD,
            wait(EscapeFusion.fuse(input(espLinkHold = true))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.ESP_STATUS_UNKNOWN,
            wait(EscapeFusion.fuse(input(espReceivedAtMs = 0L))).reason,
        )
    }

    @Test
    fun `non finite pose and invalid fusion settings are refused before projection`() {
        assertEquals(
            EscapeEvidenceRefusal.POSE_INVALID,
            wait(EscapeFusion.fuse(input(pose = EscapePose(Double.NaN, 0.0, 0.0)))).reason,
        )
        assertEquals(
            EscapeEvidenceRefusal.FUSION_SETTINGS_INVALID,
            wait(
                EscapeFusion.fuse(
                    input(fusionSettings = EscapeFusionSettings(sectorMinValidFraction = 1.5)),
                ),
            ).reason,
        )
    }

    // ---- 8. boot 只做 ==，不做大小比较 -------------------------------------------------------

    @Test
    fun `boot changes are detected by equality only never by ordering`() {
        val big = 0x7fffffffL
        // 输入值“变大”也不接受：只认与会话基准相等。
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_BOOT_MISMATCH,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(boot = big), sessionBoot = 5L))).reason,
        )
        // 输入值“变小”同样不接受。
        assertEquals(
            EscapeEvidenceRefusal.SWEEP_BOOT_MISMATCH,
            wait(EscapeFusion.fuse(input(sweep = makeSweep(boot = 5L), sessionBoot = big))).reason,
        )
        // 与会话基准相等（随机非递增值也可）即通过。
        assertTrue(
            EscapeFusion.fuse(
                input(sweep = makeSweep(boot = big), sessionBoot = big),
            ) is EscapeFusionResult.Ready,
        )
    }

    @Test
    fun `same boot with different originId is not aligned`() {
        val map = makeMap(originId = 4L)
        val sweep = makeSweep(originId = 3L)
        assertFalse(EscapeFusion.isMapAligned(map, sweep))
        assertEquals(MAP_SKIPPED_EPOCH_MISMATCH, EscapeFusion.mapSkipReason(map, sweep))

        val r = ready(EscapeFusion.fuse(input(map = map)))
        assertFalse(r.mapAligned)
        assertEquals(MAP_SKIPPED_EPOCH_MISMATCH, r.mapSkipReason)
    }

    // ---- 雷达安装偏心变换 ---------------------------------------------------------------------

    @Test
    fun `sensor mount eccentricity is transformed into the chassis rotation centre`() {
        // bin 0（原始 2°）回波 100 mm。无 mount：距中心 100 mm < 150 → BLOCKED。
        val ranges = allRanges()
        ranges[0] = 0.1
        val noMount = ready(
            EscapeFusion.fuse(
                input(sweep = makeSweep(ranges = ranges), plannerSettings = EscapeSettings(minEligibleClearanceMm = 150.0)),
            ),
        )
        assertEquals(EscapeSectorState.BLOCKED, noMount.observation.sectors[0].state)
        assertEquals(100, noMount.observation.sectors[0].nearestMm)

        // 雷达装在机头前 100 mm：同一回波到旋转中心约 199.9 mm >= 150 → FREE。
        val mounted = ready(
            EscapeFusion.fuse(
                input(
                    sweep = makeSweep(ranges = ranges),
                    map = makeMap(mount = LidarMount(forwardMm = 100.0, leftMm = 0.0, yawDeg = 0.0, directionSign = 1)),
                    plannerSettings = EscapeSettings(minEligibleClearanceMm = 150.0),
                ),
            ),
        )
        assertTrue(mounted.mapAligned)
        assertEquals(EscapeSectorState.FREE, mounted.observation.sectors[0].state)
        assertEquals(199, mounted.observation.sectors[0].nearestMm)
        assertEquals(199.97, mounted.sectors[0].fusedNearestMm!!, 0.1)
    }
}
