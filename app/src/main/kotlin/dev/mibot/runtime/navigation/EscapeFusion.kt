package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.mapping.LIDAR_BIN_COUNT
import dev.mibot.core.navigation.mapping.LIDAR_BIN_STEP_DEG
import dev.mibot.core.navigation.mapping.LidarSweep
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * S2：脱困融合层与硬证据门（纯函数）。
 *
 * 本文件只做“证据是否足够 + 12 个 30° 车体扇区的占用融合”，不含 IO、时钟、状态机与运动
 * 下发。S5 负责把 [EscapeFusionResult.EvidenceWait] 转成 `ESC_EVIDENCE_WAIT` 并在宽限超时后
 * 收敛为 `ESC_LATCHED(EscapeEvidenceLost)`；S4 只消费 [EscapeObservation]。
 *
 * 规格来源（均已闭环）：
 * - 贴标优先级与 `D_min` 共享配置：`ref/esc-s4-s7-followup-reply.md`；
 * - 空值两层拦截与 `mapAligned` 精确条件：`ref/esc-s4-s7-null-verdict.md`；
 * - boot 哨兵与 `> 0L` / `==` 写法：`ref/esc-s4-s7-boot-verdict.md`；
 * - 证据门字段清单：`ref/esc-s4-s7-followup-reply.md` 与 `TASK_BRIEF.md` §3.1。
 *
 * 坐标系：车体系，+X = 车头正前，+Y = 左，角度逆时针为正，与 `EscapeSector` /
 * `LidarSweep` 的既定约定一致。扇区 k 覆盖 `[30k − 15°, 30k + 15°)`；90 个 bin（中心角
 * `2° + 4i°`）因此正好按偶数扇区 8 格、奇数扇区 7 格分配。
 *
 * 本文件没有任何 `SystemClock` / `System.currentTimeMillis` / 网络 / 电机调用，JVM 单测
 * 可直接复核；`nowMs` 与 ESP 帧接收时间由调用方传入，函数本身不读时钟。
 */

/**
 * TODO(S6 标定)：`sweep.ageMs <= min(600 ms, T_scan_app)` 里的 T_scan_app。
 * 占位与固件 `kMaxScanAgeMs = 600 ms` 同值，先保证不宽于固件硬门；S6 实车标定后收紧。
 */
const val ESCAPE_APP_SCAN_AGE_MS = 600L

/** ESP 遥测状态帧新鲜度上限；现有界面/驾驶门同样使用 500 ms（`RobotViewModel` 等）。 */
const val ESCAPE_MAX_ESP_STATUS_AGE_MS = 500L

/**
 * TODO(S6 标定)：全周 coveragePct 下限。
 * 占位沿用建图门 `SweepGateLimits.minCoveragePct = 70`（code 既有值），未按脱困单独标定。
 */
const val ESCAPE_MIN_COVERAGE_PCT = 70

/**
 * TODO(S6 标定)：全周有效 bin 下限。
 * 占位沿用建图门 `SweepGateLimits.minValidBins = 8`（code 既有值），未按脱困单独标定。
 */
const val ESCAPE_MIN_VALID_BINS = 8

/**
 * TODO(S6 标定)：扇区有效 bin 占比下限 ρ_min。
 * 占位取草案“有效点 <50% 标称即盲区”的 0.5，未实车标定。
 */
const val ESCAPE_SECTOR_MIN_VALID_FRACTION = 0.5

/**
 * TODO(S6 标定)：扇区内最大连续无效角缺口上限 α_gap,max。
 * 占位取草案“>10° 无效弧段即盲区”的 10°，未实车标定。
 */
const val ESCAPE_SECTOR_MAX_GAP_DEG = 10.0

/** 地图帧存在但被跳过的诊断码。字段名与规格一致。 */
const val MAP_SKIPPED_RECOVERED = "MAP_SKIPPED_RECOVERED"
const val MAP_SKIPPED_STALE = "MAP_SKIPPED_STALE"
const val MAP_SKIPPED_ORIGIN_MISSING = "MAP_SKIPPED_ORIGIN_MISSING"
const val MAP_SKIPPED_EPOCH_MISMATCH = "MAP_SKIPPED_EPOCH_MISMATCH"

/**
 * 规格只列了有地图帧时的 4 个跳过码；`map == null` 不在清单内。
 * 这里补一个只用于诊断日志的码，不改变“跳图退化为 O_scan ∨ O_vobs”的行为。
 */
const val MAP_SKIPPED_ABSENT = "MAP_SKIPPED_ABSENT"

/** 固件唯一会判为“整圈数据有效”的 health 值（`FM1828Preview.h`）。 */
internal const val ESCAPE_SWEEP_HEALTH_COMPLETE = "FRESH_COMPLETE_SWEEP"

/**
 * 融合层自己的阈值。`D_min` 不在这里：按规格与 S4 的
 * [EscapeSettings.minEligibleClearanceMm] 共享同一配置源，单测/接线直接用那个字段。
 */
data class EscapeFusionSettings(
    val appScanAgeMs: Long = ESCAPE_APP_SCAN_AGE_MS,
    val maxEspStatusAgeMs: Long = ESCAPE_MAX_ESP_STATUS_AGE_MS,
    val minCoveragePct: Int = ESCAPE_MIN_COVERAGE_PCT,
    val minValidBins: Int = ESCAPE_MIN_VALID_BINS,
    val sectorMinValidFraction: Double = ESCAPE_SECTOR_MIN_VALID_FRACTION,
    val sectorMaxGapDeg: Double = ESCAPE_SECTOR_MAX_GAP_DEG,
) {
    /** 返回 null 表示合法，否则是给调用方/日志看的中文原因；不抛异常。 */
    fun invalidReason(): String? {
        if (appScanAgeMs <= 0L) return "T_scan_app 必须为正"
        if (maxEspStatusAgeMs <= 0L) return "ESP 状态帧年龄上限必须为正"
        if (minCoveragePct !in 0..100) return "全周 coveragePct 门槛必须在 0..100"
        if (minValidBins !in 0..LIDAR_BIN_COUNT) {
            return "全周 validBins 门槛必须在 0..$LIDAR_BIN_COUNT"
        }
        if (!sectorMinValidFraction.isFinite() || sectorMinValidFraction <= 0.0 ||
            sectorMinValidFraction > 1.0
        ) {
            return "ρ_min 必须在 (0,1]"
        }
        if (!sectorMaxGapDeg.isFinite() || sectorMaxGapDeg !in 0.0..360.0) {
            return "α_gap,max 必须在 0..360°"
        }
        return null
    }
}

/**
 * 会话虚拟障碍 O_vobs：车体系下的一枚点障碍（毫米，+X 前、+Y 左）。
 *
 * 由 S5 在 `ESC_SETTLE_VERIFY` 判定打滑/完成度不足后，于卡阻方向注入；S2 只按径向距离与
 * 方位投影到扇区，不做跨会话持久化。非有限坐标或落在车体旋转中心（距离 0，方向无定义）
 * 视为非法输入，证据门 fail-closed 拒绝融合。
 */
data class EscapeVirtualObstacle(val xMm: Double, val yMm: Double)

/**
 * 一次融合请求。
 *
 * - [sessionBoot] / [sessionOriginId]：本会话基准，来自 ESP 状态帧（固件 `encoderBoot` /
 *   `originId`）。为 null 表示基准尚未建立，证据门拒绝。
 * - [lastAcceptedRevolutions]：上一帧通过证据门的 `sweep.revolutions`；null = 本会话第一帧。
 *   只做严格递增比较，不做大小阈值。
 * - [nowMs] / [espReceivedAtMs]：`SystemClock.elapsedRealtime()` 与 `EspWifiState.receivedAt`，
 *   由调用方传入，本函数不读时钟。ESP 状态帧年龄 = `nowMs - espReceivedAtMs`。
 * - [espLinkHold]：`EspWifiState.linkHold`（socket 仍开但遥测静默时的撤权标志）。
 * - [sessionBlacklistSectors]：本会话失败黑名单 `B_session` 的扇区索引；S4 目前没有独立
 *   入参，按规格由 S2 在贴标阶段应用。越界索引不对应任何真实扇区，直接忽略。
 * - [plannerSettings]：`D_min` 与扫描年龄上限共享 S4 的配置源，不另造字段。
 *
 * 雷达安装参数不单独入参：取 `map` 帧里固件上报的 `mount`（静态安装参数，与地图是否对齐
 * 无关）。`map == null` 或 `mount` 无效时，按 `LidarSweep` 文档的车体系 bearing 约定退化为
 * “传感器位于旋转中心、无偏心/偏航”，不虚构安装数值。
 */
data class EscapeFusionInput(
    val sweep: LidarSweep,
    val map: LidarMapFrame?,
    val sessionBoot: Long?,
    val sessionOriginId: Long?,
    val lastAcceptedRevolutions: Long?,
    val pose: EscapePose,
    val nowMs: Long,
    val espReceivedAtMs: Long,
    val espLinkHold: Boolean,
    val virtualObstacles: List<EscapeVirtualObstacle> = emptyList(),
    val sessionBlacklistSectors: Set<Int> = emptySet(),
    val plannerSettings: EscapeSettings = EscapeSettings(),
    val fusionSettings: EscapeFusionSettings = EscapeFusionSettings(),
)

/** 证据门拒绝原因。S5 统一映射为 `ESC_EVIDENCE_WAIT` / `EscapeEvidenceLost`。 */
enum class EscapeEvidenceRefusal {
    SWEEP_NO_RANGES,
    SWEEP_WRONG_BIN_COUNT,
    SWEEP_DISABLED,
    SWEEP_HEALTH_NOT_COMPLETE,
    SWEEP_NOT_FRESH,
    SWEEP_AGE_TOO_OLD,
    SWEEP_REVOLUTIONS_NOT_ADVANCING,
    SWEEP_COVERAGE_LOW,
    SWEEP_BOOT_MISSING,
    SWEEP_ORIGIN_MISSING,
    SESSION_BASELINE_MISSING,
    SWEEP_BOOT_MISMATCH,
    SWEEP_ORIGIN_MISMATCH,
    POSE_INVALID,
    SESSION_CLOCK_INVALID,
    ESP_STATUS_UNKNOWN,
    ESP_STATUS_STALE,
    ESP_LINK_HOLD,
    VOBS_INVALID,
    FUSION_SETTINGS_INVALID,
}

/** 一个扇区的融合证据，供日志与单测直接断言。 */
data class EscapeSectorEvidence(
    val index: Int,
    /** 落在该扇区的 bin 数（偶数扇区标称 8、奇数扇区 7）。 */
    val bins: Int,
    val validBins: Int,
    /** 扇区内最大连续无效 bin 弧宽（度），按 4°/bin 计。 */
    val maxInvalidGapDeg: Double,
    /** 融合最近距离（毫米）；三者均无命中时为 null。 */
    val fusedNearestMm: Double?,
)

sealed interface EscapeFusionResult {
    data class Ready(
        val observation: EscapeObservation,
        /** 当帧地图是否通过精确对齐并进入 `O_scan ∨ O_map ∨ O_vobs`。 */
        val mapAligned: Boolean,
        /** 地图未参与时的诊断码；已对齐时为 null。 */
        val mapSkipReason: String?,
        val sectors: List<EscapeSectorEvidence>,
    ) : EscapeFusionResult

    /** 证据不足：不进入规划与融合。 */
    data class EvidenceWait(
        val reason: EscapeEvidenceRefusal,
        val detail: String,
    ) : EscapeFusionResult
}

/** S2 唯一入口；同一输入永远得到同一结果。 */
object EscapeFusion {

    fun fuse(input: EscapeFusionInput): EscapeFusionResult {
        val fusion = input.fusionSettings
        fusion.invalidReason()?.let {
            return EscapeFusionResult.EvidenceWait(
                EscapeEvidenceRefusal.FUSION_SETTINGS_INVALID, it,
            )
        }
        val planner = input.plannerSettings
        if (!planner.minEligibleClearanceMm.isFinite() || planner.minEligibleClearanceMm <= 0.0) {
            return EscapeFusionResult.EvidenceWait(
                EscapeEvidenceRefusal.FUSION_SETTINGS_INVALID,
                "D_min 必须是有限正数（来自 EscapeSettings.minEligibleClearanceMm）",
            )
        }
        if (planner.maxScanAgeMs <= 0L) {
            return EscapeFusionResult.EvidenceWait(
                EscapeEvidenceRefusal.FUSION_SETTINGS_INVALID,
                "EscapeSettings.maxScanAgeMs 必须为正",
            )
        }

        evidenceGate(input)?.let { return it }

        val obstacles = vobsSectorDistances(input.virtualObstacles)
            ?: return EscapeFusionResult.EvidenceWait(
                EscapeEvidenceRefusal.VOBS_INVALID,
                "会话虚拟障碍含非有限坐标或落在车体旋转中心（距离 0，方向无定义）",
            )

        val aligned = isMapAligned(input.map, input.sweep)
        val skipReason = if (aligned) null else mapSkipReason(input.map, input.sweep)
        val mapDistances = if (aligned) mapBlockedSectorDistances(input.map!!, input.pose) else emptyList()

        val scanSamples = scanSamples(input.sweep, input.map?.mount?.takeIf { it.valid })
        val scanStats = aggregateBySector(scanSamples)

        val mapNearest = minBySector(mapDistances)
        val vobsNearest = minBySector(obstacles)

        val dMin = planner.minEligibleClearanceMm
        val sectors = (0 until ESCAPE_SECTOR_COUNT).map { index ->
            val stats = scanStats[index]
            val fused = listOfNotNull(stats.nearestMm, mapNearest[index], vobsNearest[index])
                .minOrNull()
            val unknown = stats.bins == 0 ||
                stats.validBins.toDouble() / stats.bins.toDouble() < fusion.sectorMinValidFraction ||
                stats.maxInvalidGapDeg > fusion.sectorMaxGapDeg
            val blocked = !unknown &&
                ((fused != null && fused < dMin) || index in input.sessionBlacklistSectors)
            val state = when {
                unknown -> EscapeSectorState.UNKNOWN
                blocked -> EscapeSectorState.BLOCKED
                else -> EscapeSectorState.FREE
            }
            // 距离向下取整：越小越保守；BLOCKED 判定本身用未取整的毫米值。
            val nearestMm = fused?.let { floor(it).toInt() }
            SectorLabel(
                sector = EscapeSector(index, state, nearestMm),
                evidence = EscapeSectorEvidence(
                    index = index,
                    bins = stats.bins,
                    validBins = stats.validBins,
                    maxInvalidGapDeg = stats.maxInvalidGapDeg,
                    fusedNearestMm = fused,
                ),
            )
        }

        val scanAgeMs = input.sweep.ageMs + (input.nowMs - input.sweep.receivedAtMs)
        return EscapeFusionResult.Ready(
            observation = EscapeObservation(
                sectors = sectors.map { it.sector },
                scanAgeMs = scanAgeMs,
                pose = input.pose,
            ),
            mapAligned = aligned,
            mapSkipReason = skipReason,
            sectors = sectors.map { it.evidence },
        )
    }

    // ---- 第一层：S2 证据门 ----------------------------------------------------------------

    private fun evidenceGate(input: EscapeFusionInput): EscapeFusionResult.EvidenceWait? {
        val sweep = input.sweep
        val settings = input.fusionSettings

        if (!sweep.hasRanges) {
            return wait(EscapeEvidenceRefusal.SWEEP_NO_RANGES, "实时扫描没有 ranges（WS 摘要帧不能参与融合）")
        }
        if (sweep.binCount != LIDAR_BIN_COUNT) {
            return wait(
                EscapeEvidenceRefusal.SWEEP_WRONG_BIN_COUNT,
                "扫描 bin 数 ${sweep.binCount}，要求 $LIDAR_BIN_COUNT",
            )
        }
        if (!sweep.enabled) return wait(EscapeEvidenceRefusal.SWEEP_DISABLED, "雷达未 enable")
        if (sweep.health != ESCAPE_SWEEP_HEALTH_COMPLETE) {
            return wait(
                EscapeEvidenceRefusal.SWEEP_HEALTH_NOT_COMPLETE,
                "health=${sweep.health}，要求 $ESCAPE_SWEEP_HEALTH_COMPLETE",
            )
        }
        if (!sweep.fresh) return wait(EscapeEvidenceRefusal.SWEEP_NOT_FRESH, "固件 fresh=false")

        // App 侧扫描年龄 = 固件 ageMs + App 本地驻留时间；按 min(600 ms, T_scan_app) 拦截。
        if (input.nowMs <= 0L || sweep.receivedAtMs <= 0L || input.nowMs < sweep.receivedAtMs) {
            return wait(
                EscapeEvidenceRefusal.SESSION_CLOCK_INVALID,
                "nowMs=${input.nowMs} / receivedAtMs=${sweep.receivedAtMs} 不能算出非负驻留时间",
            )
        }
        if (sweep.ageMs < 0L) {
            return wait(EscapeEvidenceRefusal.SWEEP_AGE_TOO_OLD, "固件 ageMs=${sweep.ageMs} 为负")
        }
        val scanAgeMs = sweep.ageMs + (input.nowMs - sweep.receivedAtMs)
        val maxScanAgeMs = min(input.plannerSettings.maxScanAgeMs, settings.appScanAgeMs)
        if (scanAgeMs > maxScanAgeMs) {
            return wait(
                EscapeEvidenceRefusal.SWEEP_AGE_TOO_OLD,
                "App 侧扫描年龄 ${scanAgeMs} ms 超过 ${maxScanAgeMs} ms",
            )
        }
        val lastRevolutions = input.lastAcceptedRevolutions
        if (lastRevolutions != null && sweep.revolutions <= lastRevolutions) {
            return wait(
                EscapeEvidenceRefusal.SWEEP_REVOLUTIONS_NOT_ADVANCING,
                "revolutions=${sweep.revolutions} 未严格大于上一帧 $lastRevolutions",
            )
        }
        if (sweep.coveragePct < settings.minCoveragePct) {
            return wait(
                EscapeEvidenceRefusal.SWEEP_COVERAGE_LOW,
                "coveragePct=${sweep.coveragePct} 低于 ${settings.minCoveragePct}",
            )
        }
        if (sweep.validBins < settings.minValidBins) {
            return wait(
                EscapeEvidenceRefusal.SWEEP_COVERAGE_LOW,
                "validBins=${sweep.validBins} 低于 ${settings.minValidBins}",
            )
        }

        val sweepBoot = sweep.boot
        val sweepOrigin = sweep.originId
        if (sweepBoot == null || sweepBoot <= 0L) {
            return wait(EscapeEvidenceRefusal.SWEEP_BOOT_MISSING, "sweep.boot 缺失或 $sweepBoot <= 0")
        }
        if (sweepOrigin == null) {
            return wait(EscapeEvidenceRefusal.SWEEP_ORIGIN_MISSING, "sweep.originId 缺失")
        }
        val sessionBoot = input.sessionBoot
        val sessionOrigin = input.sessionOriginId
        if (sessionBoot == null || sessionOrigin == null) {
            return wait(EscapeEvidenceRefusal.SESSION_BASELINE_MISSING, "会话 boot/originId 基准尚未建立")
        }
        if (sweepBoot != sessionBoot) {
            return wait(
                EscapeEvidenceRefusal.SWEEP_BOOT_MISMATCH,
                "sweep.boot=$sweepBoot 与会话基准 $sessionBoot 不等（boot 只做 ==，不比较大小）",
            )
        }
        if (sweepOrigin != sessionOrigin) {
            return wait(
                EscapeEvidenceRefusal.SWEEP_ORIGIN_MISMATCH,
                "sweep.originId=$sweepOrigin 与会话基准 $sessionOrigin 不等",
            )
        }

        if (!input.pose.isFinite) {
            return wait(EscapeEvidenceRefusal.POSE_INVALID, "位姿含非有限数值")
        }

        if (input.espReceivedAtMs <= 0L || input.espReceivedAtMs > input.nowMs) {
            return wait(
                EscapeEvidenceRefusal.ESP_STATUS_UNKNOWN,
                "ESP 状态帧接收时间 ${input.espReceivedAtMs} 无效",
            )
        }
        val espAge = input.nowMs - input.espReceivedAtMs
        if (espAge > settings.maxEspStatusAgeMs) {
            return wait(
                EscapeEvidenceRefusal.ESP_STATUS_STALE,
                "ESP 状态帧年龄 ${espAge} ms 超过 ${settings.maxEspStatusAgeMs} ms",
            )
        }
        if (input.espLinkHold) {
            return wait(EscapeEvidenceRefusal.ESP_LINK_HOLD, "ESP linkHold：socket 仍在但遥测静默，撤权")
        }
        return null
    }

    private fun wait(reason: EscapeEvidenceRefusal, detail: String) =
        EscapeFusionResult.EvidenceWait(reason, detail)

    // ---- 第二层：地图对齐（精确条件，显式判非空） -------------------------------------------

    /**
     * `mapAligned` 精确条件。显式判空，杜绝 Kotlin 里 `null == null` 被当成对齐。
     * 供单测直接调用，即使证据门已拒绝 `sweep.originId == null` 的输入。
     */
    internal fun isMapAligned(map: LidarMapFrame?, sweep: LidarSweep): Boolean {
        if (map == null) return false
        val sweepBoot = sweep.boot
        val sweepOrigin = sweep.originId
        val mapOrigin = map.originId
        return map.configured &&
            !map.recovered &&
            map.fresh &&
            map.boot > 0L &&
            sweepBoot != null &&
            sweepBoot > 0L &&
            sweepOrigin != null &&
            mapOrigin != null &&
            map.boot == sweepBoot &&
            mapOrigin == sweepOrigin
    }

    /** 地图未参与融合的原因码；已对齐返回 null。 */
    internal fun mapSkipReason(map: LidarMapFrame?, sweep: LidarSweep): String? {
        if (map == null) return MAP_SKIPPED_ABSENT
        if (map.recovered) return MAP_SKIPPED_RECOVERED
        if (!map.configured || !map.fresh || map.boot <= 0L) return MAP_SKIPPED_STALE
        val sweepBoot = sweep.boot
        val sweepOrigin = sweep.originId
        if (sweepBoot == null || sweepBoot <= 0L || sweepOrigin == null || map.originId == null) {
            return MAP_SKIPPED_ORIGIN_MISSING
        }
        if (map.boot != sweepBoot || map.originId != sweepOrigin) return MAP_SKIPPED_EPOCH_MISMATCH
        return null
    }

    // ---- 实时扫描 → 车体扇区 ---------------------------------------------------------------

    private data class BinSample(
        val sector: Int,
        /** 相对扇区中心的方位角（度，-15..15）。 */
        val relativeBearingDeg: Double,
        val valid: Boolean,
        val distanceMm: Double?,
    )

    private data class SectorScanStats(
        val bins: Int,
        val validBins: Int,
        val maxInvalidGapDeg: Double,
        val nearestMm: Double?,
    )

    private data class SectorLabel(
        val sector: EscapeSector,
        val evidence: EscapeSectorEvidence,
    )

    /**
     * 90 个 bin → 车体旋转中心系。有效回波换算到旋转中心的径向距离与方位；
     * 无回波的 bin 只保留射线方向，用于扇区覆盖率/缺口统计（绝不把 NaN 当成 0 距离）。
     *
     * [mount] 来自地图帧的固件安装参数，公式与 `LidarPointCloud.project` 一致：
     * `θ = yawDeg + directionSign * 原始角`，起点 `(forwardMm, leftMm)`。
     */
    private fun scanSamples(sweep: LidarSweep, mount: LidarMount?): List<BinSample> {
        val out = ArrayList<BinSample>(LIDAR_BIN_COUNT)
        for (bin in 0 until LIDAR_BIN_COUNT) {
            val rawDeg = sweep.bearingDeg(bin)
            val rangeM = sweep.rangeM(bin)
            val valid = rangeM.isFinite() && rangeM > 0.0
            var bearingDeg = rawDeg
            var distanceMm: Double? = null
            if (mount != null) {
                val thetaDeg = mount.yawDeg + mount.directionSign.toDouble() * rawDeg
                if (valid) {
                    val theta = Math.toRadians(thetaDeg)
                    val x = mount.forwardMm + rangeM * 1000.0 * cos(theta)
                    val y = mount.leftMm + rangeM * 1000.0 * sin(theta)
                    distanceMm = hypot(x, y)
                    bearingDeg = Math.toDegrees(atan2(y, x))
                } else {
                    bearingDeg = thetaDeg
                }
            } else if (valid) {
                distanceMm = rangeM * 1000.0
            }
            val normalized = normalize360Deg(bearingDeg)
            val sector = sectorIndexForBearing(normalized)
            val relative = normalizeSignedDeg(normalized - sector * ESCAPE_SECTOR_WIDTH_DEG)
            out += BinSample(sector, relative, valid, distanceMm)
        }
        return out
    }

    private fun aggregateBySector(samples: List<BinSample>): List<SectorScanStats> {
        val buckets = List(ESCAPE_SECTOR_COUNT) { ArrayList<BinSample>() }
        for (sample in samples) buckets[sample.sector] += sample
        return buckets.map { bucket ->
            val sorted = bucket.sortedBy { it.relativeBearingDeg }
            var maxRun = 0
            var run = 0
            for (sample in sorted) {
                if (sample.valid) {
                    run = 0
                } else {
                    run++
                    if (run > maxRun) maxRun = run
                }
            }
            SectorScanStats(
                bins = sorted.size,
                validBins = sorted.count { it.valid },
                maxInvalidGapDeg = maxRun * LIDAR_BIN_STEP_DEG,
                nearestMm = sorted.mapNotNull { it.distanceMm }.minOrNull(),
            )
        }
    }

    // ---- 地图 BLOCKED / O_vobs → 车体扇区 ---------------------------------------------------

    /**
     * 地图 BLOCKED 格心 → 车体旋转中心系。位姿转换使用同一帧的 `frameRotationDeg`：
     * `body = R(-headingInMap) * (cellWorld - pose)`。
     */
    private fun mapBlockedSectorDistances(
        map: LidarMapFrame,
        pose: EscapePose,
    ): List<Pair<Int, Double>> {
        if (!pose.isFinite || map.resolutionMm <= 0.0 || map.width <= 0 || map.height <= 0) {
            return emptyList()
        }
        val heading = Math.toRadians(map.headingInMapDeg(pose.headingDeg))
        val c = cos(heading)
        val s = sin(heading)
        val out = ArrayList<Pair<Int, Double>>()
        for (row in 0 until map.height) {
            for (col in 0 until map.width) {
                if (map.cellAt(col, row) != LidarCell.BLOCKED) continue
                val worldX = (col + 0.5) * map.resolutionMm - map.halfExtentMm
                val worldY = (row + 0.5) * map.resolutionMm - map.halfExtentMm
                val dx = worldX - pose.xMm
                val dy = worldY - pose.yMm
                val bodyX = c * dx + s * dy
                val bodyY = -s * dx + c * dy
                val distance = hypot(bodyX, bodyY)
                val bearing = Math.toDegrees(atan2(bodyY, bodyX))
                out += sectorIndexForBearing(bearing) to distance
            }
        }
        return out
    }

    /** 返回 null 表示列表里有非法点（fail-closed），不是“空列表”。 */
    private fun vobsSectorDistances(
        obstacles: List<EscapeVirtualObstacle>,
    ): List<Pair<Int, Double>>? {
        val out = ArrayList<Pair<Int, Double>>(obstacles.size)
        for (obstacle in obstacles) {
            if (!obstacle.xMm.isFinite() || !obstacle.yMm.isFinite()) return null
            val distance = hypot(obstacle.xMm, obstacle.yMm)
            if (!distance.isFinite() || distance <= 0.0) return null
            val bearing = Math.toDegrees(atan2(obstacle.yMm, obstacle.xMm))
            out += sectorIndexForBearing(bearing) to distance
        }
        return out
    }

    private fun minBySector(distances: List<Pair<Int, Double>>): Map<Int, Double> {
        val out = HashMap<Int, Double>()
        for ((sector, distance) in distances) {
            val current = out[sector]
            if (current == null || distance < current) out[sector] = distance
        }
        return out
    }
}
