package dev.mibot.runtime.navigation

import dev.mibot.core.link.EspFiniteGoal
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * esc-q1：脱困方向评分与**单步**有限目标原语规划（纯函数）。
 *
 * 本合同只覆盖“从一份融合占用快照选出下一条有界运动”，不含 IO、时钟、目标下发、固件、
 * 开关或状态机。输入/输出形状以现有代码为准：
 * - 12 个 30° 扇区，索引 0 = 车头正前、逆时针递增；车身坐标 +X 前、+Y 左、角度逆时针
 *   为正，与 `Pose2D` / `/api/odom` 的 `headingDeg` 约定一致；
 * - 输出只用 `dev.mibot.core.link.EspFiniteGoal.Step.Move / Turn / Arc`，不新增线上协议；
 * - ARC 的半径无符号（50..5000 mm），扫角带符号（正 = 左/逆时针），PWM 符号决定进退
 *   （负 = 倒车）。见 `firmware/motor-bench/motor_bench/Safety.h` 的 goalArc 解析与
 *   `core/src/main/kotlin/dev/mibot/core/link/EspFiniteGoal.kt`；
 * - ROT 只携带整数度（-359..359，0 不合法）；MOVE 的毫米带符号、PWM 为正能量；
 *   `EspFiniteGoal.budgetMs` 是唯一的耗时估计来源。
 *
 * 单步闭环（Gemini 2026-11-29 §7 裁定，见 `esc-q1-result.md`）：
 * - 每次规划只产出 **1 条单段有限目标**（1 个 goalId），执行完 FINISHED → 停稳 → 新扫描
 *   后才允许规划下一步；禁止在本类内串发 ROT+MOVE 或 MOVE+ARC，也禁止把多步合并成
 *   `EspFiniteGoal.encode` 的多段 TASK；
 * - 原语 A = 单步 ROT，`|deg| <= Δψmax`，不绑 MOVE；对准后的前方退出试算
 *   `D_probe` 由 S5 在 ESC_SETTLE_VERIFY 用新扫描执行，本类只提供配置项；
 * - 原语 B = 5 条独立单步候选之一：左 R1、左 R2、右 R1、右 R2（单步倒车 ARC，
 *   半径两档、弧长 s_step）或直退（单步负向 MOVE）。
 *
 * 评分（定稿公式，缺省地回到 0 的权重表示“尚未标定”）：
 * ```
 * S(k) = w_d*d̃_k + w_adj*d̃_adj(k) − w_θ*|wrap(θ_k − θ_ref)|/π
 *        − w_map*c_map(k) − w_fail*c_fail(k)
 * ```
 * - `d̃_k` = 扇区第 10 百分位距离（P10 优先，缺失回退 `nearestMm`）截断 1.2 m 后的 0..1；
 * - `d̃_adj(k)` = 左右相邻扇区同口径净空均值（缺相邻数据时回退该扇区自身值）；
 * - `θ_k` = 扇区世界方位，`θ_ref` 缺失时取当前 `pose.headingDeg`；代码以度
 *   `|wrap|/180` 计算，与弧度口径 `|wrap|/π` 等价；
 * - `c_map` / `c_fail` = 目标扇区是否在调用方给出的地图走廊占用 / 会话失败黑名单里。
 *
 * 规格待标定：`R_eff=0.125 m` 来自定稿（实车 0.20×0.15 m 外接圆），矩形扫掠保持精确
 * 0.20×0.15 m；所有未定稿数值集中在 [EscapeSettings]，标注 `TODO(S6 标定)`，
 * 不得在逻辑里散落魔数，也不得把建议值当成已标定定值。
 *
 * 本文件没有任何 `SystemClock` / `System.currentTimeMillis` / 网络 / 电机调用，JVM 单测可直接复核。
 */

/** 定稿值：12 个 30° 扇区。 */
const val ESCAPE_SECTOR_COUNT = 12
const val ESCAPE_SECTOR_WIDTH_DEG = 30.0

/**
 * 与 `firmware/motor-bench/motor_bench/FM1828ObstacleGuard.h` 的 `kMaxScanAgeMs = 600` 对齐。
 * App 侧的硬门同样是 ≤600 ms；实车是否放宽只能由 S6 标定后改具名配置，不能改逻辑。
 */
const val ESCAPE_MAX_SCAN_AGE_MS = 600L

/** 建议值（草案“微步 ≤45°”），待 S6 实车标定：单步最大转角 Δψmax。 */
const val ESCAPE_DEFAULT_MAX_ROTATION_STEP_DEG = 45.0

/** 建议值（草案单步 0.15~0.20 m，取中值占位），待 S6 实车标定：单步位移 s_step。 */
const val ESCAPE_DEFAULT_STEP_DISTANCE_MM = 150

/** 建议值（草案倒车弧线半径 0.30 / 0.50 m），待 S6 实车标定：两档半径 R1 < R2。 */
const val ESCAPE_DEFAULT_ARC_RADIUS_TIER1_MM = 300
const val ESCAPE_DEFAULT_ARC_RADIUS_TIER2_MM = 500

/**
 * 建议值，待 S6 实车标定：原语 A 对准后由 S5 在 ESC_SETTLE_VERIFY 用的退出试算距离
 * `D_probe`（原 `forwardMm` 不再作为原语 A 的 MOVE 距离）。
 */
const val ESCAPE_DEFAULT_EXIT_PROBE_DISTANCE_MM = 150

/** 建议值，待 S6 实车标定：脱困 PWM，必须 ≤ 固件 `kLowPwmCap = 140`。 */
const val ESCAPE_DEFAULT_ESCAPE_PWM = 60

/**
 * 建议值（草案“R_robot + 0.08 m”），待 S6 实车标定：安全余量 `M_safe`（毫米）。
 * 同时用于包络外扩 `envelopeMarginMm` 与 `D_min = R_eff + M_safe`，不得以 0 上地面。
 */
const val ESCAPE_DEFAULT_SAFE_MARGIN_MM = 80.0

/** 草案建议值（“第 10 百分位距离截断 1.2 m”），待 S6 实车标定：评分距离截断。 */
const val ESCAPE_DEFAULT_SCORE_TRUNCATION_MM = 1200.0

/**
 * 沿用现有 `VisionAutonomyController` 的有限目标等待下限与余量，不读时钟，只给相对截止。
 * TODO(S6 标定)：对 150 mm / 45° 级短微步偏长，不得当作定值。
 */
const val ESCAPE_MIN_GOAL_DEADLINE_MS = 10_000L
const val ESCAPE_GOAL_DEADLINE_MARGIN_MS = 3_000L

/**
 * 扇区占用三态。UNKNOWN 永不当作 FREE：没有回波/没有融合证据就不放行。
 * 语义与 `LidarCell` 一致（0/1/2 → UNKNOWN/FREE/BLOCKED），但 S4 不解析 LIDAR-MAP/1。
 * 贴标（含 `fusedNearestMm < D_min` 与黑名单）归 S2 融合层；S4 只消费结论。
 */
enum class EscapeSectorState { FREE, BLOCKED, UNKNOWN }

/** 一个 30° 扇区的融合观测。索引 0 = 车头正前，逆时针递增。 */
data class EscapeSector(
    val index: Int,
    val state: EscapeSectorState,
    /**
     * 该扇区内最近障碍到车体中心（原点）的距离，毫米（融合最近距离）。
     * - FREE + null：到雷达有效量程内没有回波，按“没有近障”处理；
     * - BLOCKED/UNKNOWN + null：没有可用距离，绝不补 0、也绝不当作无限远。
     * 硬淘汰（`< D_min`）以本字段为准，不用 P10 替代。
     */
    val nearestMm: Int?,
    /**
     * 该扇区第 10 百分位距离，毫米；仅用于评分。
     * 由 S2 融合层供数（待 S2 供数），缺失时评分回退 [nearestMm]，S4 不在本地虚构 P10。
     */
    val p10Mm: Int? = null,
)

/** ESP ODOM 位姿：毫米、度，heading 逆时针为正，与 `/api/odom` 一致。 */
data class EscapePose(
    val xMm: Double,
    val yMm: Double,
    val headingDeg: Double,
) {
    val isFinite: Boolean get() = xMm.isFinite() && yMm.isFinite() && headingDeg.isFinite()
}

/**
 * 一次规划用的融合快照。
 *
 * [scanAgeMs] 由调用方测量后传入（本类不读时钟）。[sectors] 必须正好覆盖 0..11 各一次；
 * 缺扇区、重复索引或额外索引都整份拒绝，不做部分应用。
 */
data class EscapeObservation(
    val sectors: List<EscapeSector>,
    val scanAgeMs: Long,
    val pose: EscapePose,
)

/** 实车矩形包络：0.20 m（前后）× 0.15 m（左右），外接圆半径 0.125 m。 */
data class EscapeChassisGeometry(
    val lengthMm: Double = 200.0,
    val widthMm: Double = 150.0,
    val circumscribedRadiusMm: Double = 125.0,
    /**
     * 矩形包络的额外外扩 `M_safe`（毫米），必须 > 0：不得以 0 上地面。
     * 建议默认 80 mm，TODO(S6 标定)。`R_robot` 本身不叠加为障碍外扩。
     */
    val envelopeMarginMm: Double = ESCAPE_DEFAULT_SAFE_MARGIN_MM,
) {
    val halfLengthMm: Double get() = lengthMm / 2.0
    val halfWidthMm: Double get() = widthMm / 2.0
    val bodyRadiusMm: Double get() = hypot(halfLengthMm, halfWidthMm)

    /** 返回 null 表示合法，否则是给调用方看的中文原因。 */
    fun invalidReason(): String? {
        if (!lengthMm.isFinite() || !widthMm.isFinite() || !circumscribedRadiusMm.isFinite() ||
            !envelopeMarginMm.isFinite()
        ) return "车身几何含非有限数值"
        if (lengthMm <= 0.0 || widthMm <= 0.0) return "车身长宽必须为正"
        if (circumscribedRadiusMm <= 0.0) return "R_robot 必须为正"
        if (envelopeMarginMm <= 0.0) return "包络外扩 M_safe 必须为正（不得以 0 上地面）"
        if (circumscribedRadiusMm + 1e-6 < bodyRadiusMm) {
            return "R_robot=${circumscribedRadiusMm}mm 小于矩形外接圆 ${bodyRadiusMm}mm"
        }
        return null
    }
}

/**
 * 原语 B 的一档倒车 ARC。语义是“半径档”而不是固定协议：
 * [radiusMm] 是无符号路径半径，[sweepDeg] 是扫角**幅度**，左右由 [EscapeArcSide] 再定符号。
 * 两档的半径与单步弧长由 [EscapeSettings] 给出，经 `EspFiniteGoal.arcDegrees` 换算扫角。
 *
 * 待实车标定：半径、弧长/扫角全部由 S6 定。
 */
data class EscapeArcTier(
    val radiusMm: Int,
    val sweepDeg: Int,
) {
    companion object {
        /**
         * 由弧长、半径和方向算出带符号扫角，再保存幅度。半径/弧长非法时返回 null。
         * 这是定稿“角用 EspFiniteGoal.arcDegrees 算”的唯一入口。
         */
        fun fromArcLength(radiusMm: Int, arcLengthMm: Int, left: Boolean): EscapeArcTier? {
            val degrees = EspFiniteGoal.arcDegrees(radiusMm, arcLengthMm, left) ?: return null
            return EscapeArcTier(radiusMm, abs(degrees))
        }
    }
}

/** 原语 B 的左右档位。LEFT = 扫角为正（逆时针）；RIGHT = 扫角为负。 */
enum class EscapeArcSide { LEFT, RIGHT }

/**
 * 由两档半径 R1 < R2 加同一步弧长 s_step（= [EscapeSettings.reverseMm]）生成两档扫角幅度；
 * 左右对称的 4 条候选由 [EscapePlanner] 在两侧各取一次。返回 null 表示配置非法。
 */
internal fun buildEscapeArcTiers(settings: EscapeSettings): List<EscapeArcTier>? {
    val first = EscapeArcTier.fromArcLength(
        radiusMm = settings.arcRadiusTier1Mm,
        arcLengthMm = settings.reverseMm,
        left = true,
    ) ?: return null
    val second = EscapeArcTier.fromArcLength(
        radiusMm = settings.arcRadiusTier2Mm,
        arcLengthMm = settings.reverseMm,
        left = true,
    ) ?: return null
    return listOf(first, second)
}

/** 评分与运动参数的具名配置。默认值全部是占位/建议值，S6 标定后只改这里。 */
data class EscapeSettings(
    val chassis: EscapeChassisGeometry = EscapeChassisGeometry(),
    /** TODO(S6 标定)：App 侧扫描年龄硬门，定稿上限 600 ms。 */
    val maxScanAgeMs: Long = ESCAPE_MAX_SCAN_AGE_MS,
    /**
     * TODO(S6 标定)：`D_min = R_eff + M_safe`，建议默认 205 mm（125 + 80）。
     * 不得以 125 mm 裸外接圆上地面；必须 ≥ `circumscribedRadiusMm + envelopeMarginMm`。
     */
    val minEligibleClearanceMm: Double = chassis.circumscribedRadiusMm + chassis.envelopeMarginMm,
    /** TODO(S6 标定)：单步最大转角 Δψmax，草案建议 45°。 */
    val maxRotationStepDeg: Double = ESCAPE_DEFAULT_MAX_ROTATION_STEP_DEG,
    /**
     * TODO(S6 标定)：退出试算距离 `D_probe`（原 `forwardMm` 的新去向）。
     * 原语 A 不再携带 MOVE；对准后由 S5 在 ESC_SETTLE_VERIFY 用新扫描跑通 `D_probe`。
     */
    val exitProbeDistanceMm: Int = ESCAPE_DEFAULT_EXIT_PROBE_DISTANCE_MM,
    /** TODO(S6 标定)：原语 B 单步位移 s_step；直退距离与倒车 ARC 弧长共用这一项。 */
    val reverseMm: Int = ESCAPE_DEFAULT_STEP_DISTANCE_MM,
    /** TODO(S6 标定)：两档倒车 ARC 半径 R1 < R2，草案建议 0.30 / 0.50 m。 */
    val arcRadiusTier1Mm: Int = ESCAPE_DEFAULT_ARC_RADIUS_TIER1_MM,
    val arcRadiusTier2Mm: Int = ESCAPE_DEFAULT_ARC_RADIUS_TIER2_MM,
    /** TODO(S6 标定)：脱困专用 PWM，落在 30..140（`kLowPwmCap = 140`）。 */
    val escapePwm: Int = ESCAPE_DEFAULT_ESCAPE_PWM,
    /**
     * TODO(S6 标定)：旋转中心实测偏心 `e_rot`（机身系，毫米），默认零。
     * 预留配置项；包络接入待 S6 实测后单独立单，不在本单里猜几何。
     */
    val rotationCenterOffsetXMm: Double = 0.0,
    val rotationCenterOffsetYMm: Double = 0.0,
    /** TODO(S6 标定)：评分距离截断（饱和）值，草案建议 1.2 m。 */
    val scoreDistanceTruncationMm: Double = ESCAPE_DEFAULT_SCORE_TRUNCATION_MM,
    /** TODO(S6 标定)：距离项权重 w_d。裁定未给数值，默认 0 表示尚未标定。 */
    val scoreDistanceWeight: Double = 0.0,
    /** TODO(S6 标定)：相邻扇区净空权重 w_adj。裁定未给数值，默认 0 表示尚未标定。 */
    val scoreAdjacentWeight: Double = 0.0,
    /** TODO(S6 标定)：转角代价权重 w_θ。裁定未给数值，默认 0 表示尚未标定。 */
    val scoreHeadingWeight: Double = 0.0,
    /** TODO(S6 标定)：地图走廊占用惩罚权重 w_map。裁定未给数值，默认 0 表示尚未标定。 */
    val scoreMapPenaltyWeight: Double = 0.0,
    /** TODO(S6 标定)：会话内失败惩罚权重 w_fail。裁定未给数值，默认 0 表示尚未标定。 */
    val scoreFailPenaltyWeight: Double = 0.0,
    /** 可直接定稿（纯几何离散精度）：扫掠采样角步长（度）。不是安全阈值。 */
    val arcSampleStepDeg: Double = 5.0,
    /** 可直接定稿（纯几何离散精度）：沿障碍圆弧探测的弦长上限（毫米）。 */
    val obstacleProbeChordMm: Double = 20.0,
    /** 可直接定稿（纯几何离散精度）：未知扇区新扫掠判定网格（毫米）。 */
    val envelopeSampleMm: Double = 5.0,
    /** TODO(S6 标定)：派发后最少等待下限；对短微步的 10 s 偏长，不得当作定值。 */
    val minGoalDeadlineMs: Long = ESCAPE_MIN_GOAL_DEADLINE_MS,
    /** TODO(S6 标定)：budget + 余量的余量；3 s 对短微步偏长，不得当作定值。 */
    val goalDeadlineMarginMs: Long = ESCAPE_GOAL_DEADLINE_MARGIN_MS,
) {
    /** 返回 null 表示合法，否则是中文原因；不抛异常，避免 UI/服务因坏配置崩溃。 */
    fun invalidReason(): String? {
        chassis.invalidReason()?.let { return it }
        if (maxScanAgeMs <= 0L) return "扫描年龄上限必须为正"
        if (!minEligibleClearanceMm.isFinite() ||
            minEligibleClearanceMm + 1e-6 <
            chassis.circumscribedRadiusMm + chassis.envelopeMarginMm
        ) return "D_min 必须 ≥ R_eff + M_safe（不得以裸外接圆或 0 余量上地面）"
        if (!maxRotationStepDeg.isFinite() || maxRotationStepDeg !in 1.0..180.0) {
            return "单步最大转角 Δψmax 必须在 1..180°"
        }
        if (exitProbeDistanceMm <= 0) return "退出试算距离 D_probe 必须为正"
        if (reverseMm < 10) return "单步位移 s_step 小于单步 MOVE 下限 10 mm"
        if (escapePwm !in 30..140) return "脱困 PWM 必须在 30..140（固件 kLowPwmCap=140）"
        if (!rotationCenterOffsetXMm.isFinite() || !rotationCenterOffsetYMm.isFinite()) {
            return "旋转中心偏心 e_rot 必须为有限数"
        }
        if (arcRadiusTier1Mm !in 50..5000 || arcRadiusTier2Mm !in 50..5000) {
            return "ARC 半径必须在 50..5000 mm"
        }
        if (arcRadiusTier1Mm >= arcRadiusTier2Mm) return "ARC 两档半径必须 R1 < R2"
        val tiers = buildEscapeArcTiers(this)
        if (tiers == null || tiers.size != 2) return "两档半径 + 弧长无法生成合法 ARC 扫角"
        for (tier in tiers) {
            if (tier.sweepDeg !in 1..359) return "ARC 扫角幅度 ${tier.sweepDeg} 不在 1..359°"
        }
        if (!scoreDistanceTruncationMm.isFinite() || scoreDistanceTruncationMm <= 0.0) {
            return "评分距离截断值必须为正"
        }
        val weights = listOf(
            scoreDistanceWeight, scoreAdjacentWeight, scoreHeadingWeight,
            scoreMapPenaltyWeight, scoreFailPenaltyWeight,
        )
        if (weights.any { !it.isFinite() || it < 0.0 }) return "评分权重必须为有限非负数"
        if (!arcSampleStepDeg.isFinite() || arcSampleStepDeg !in 0.1..90.0) {
            return "扫掠采样角步长必须在 0.1..90°"
        }
        if (!obstacleProbeChordMm.isFinite() || obstacleProbeChordMm <= 0.0) {
            return "障碍探测弦长必须为正"
        }
        if (!envelopeSampleMm.isFinite() || envelopeSampleMm <= 0.0) {
            return "包络采样分辨率必须为正"
        }
        if (minGoalDeadlineMs <= 0L || goalDeadlineMarginMs < 0L) {
            return "目标截止参数非法"
        }
        return null
    }
}

/**
 * 一次规划请求。[goalIdStart] 必须由调用方从自己的单调递增计数器传入；单步只消耗 1 个 id，
 * 同一步网络超时/对账未落地前重试必须复用同一个 goalId（固件 4 槽 findGoal 幂等）。
 *
 * 下列可选字段由 S2/S5 供数，缺失时对应惩罚项为 0：
 * - [mapCorridorBlocked]：地图走廊占用的扇区 index 集合（待 S2/S5 供数）；
 * - [failedSectors]：本会话失败黑名单 `B_session`（待 S5 供数）；
 * - [thetaRefDeg]：主目标世界方向；缺失时默认当前 `pose.headingDeg`（不猜目标方向）。
 */
data class EscapePlanRequest(
    val observation: EscapeObservation,
    val goalIdStart: Int,
    val settings: EscapeSettings = EscapeSettings(),
    val mapCorridorBlocked: Set<Int>? = null,
    val failedSectors: Set<Int>? = null,
    val thetaRefDeg: Double? = null,
)

/** 一个扇区的评分/淘汰结果，供诊断与单测直接断言。 */
data class EscapeSectorVerdict(
    val index: Int,
    /** 车体系中心方位（度，逆时针为正，-180..180）。 */
    val bearingDeg: Double,
    /** 同一方位在 ODOM 世界系里的角度（pose.headingDeg + bearingDeg，0..360）。 */
    val worldBearingDeg: Double,
    val eligible: Boolean,
    val rejectReason: String?,
    val score: Double,
    /** 原始融合最近距离，毫米；硬淘汰与诊断用。 */
    val distanceMm: Int?,
    /** 评分实际使用的距离（P10 优先，缺失回退 [distanceMm]），毫米。 */
    val scoreDistanceMm: Int?,
    val mapPenalty: Double,
    val failPenalty: Double,
)

/**
 * 原语类型。A = 单步 ROT 对准；B = 单步倒车 ARC 或单步直退（5 条候选）。
 * 不再存在串发原语（`A_ROTATE_THEN_MOVE` / `B_REVERSE_THEN_ARC` 已删除）。
 */
enum class EscapePrimitiveKind { A_ROTATE, B_REVERSE_ARC, B_REVERSE_STRAIGHT }

/** 一个候选原语是否被包络/评分否决。否决原因直接写给人看。 */
data class EscapeCandidateVerdict(
    val kind: EscapePrimitiveKind,
    /** 原语 A = 目标扇区；B = 执行后朝向所在扇区（直退 = 0）。被否决时可能为 -1。 */
    val targetSector: Int,
    val side: EscapeArcSide?,
    val tierIndex: Int?,
    val accepted: Boolean,
    val rejectReason: String?,
    val score: Double,
    /** 末端扇区净空相对当前净空（车头扇区 0）的增量，毫米；越大越好。 */
    val clearanceGainMm: Double = 0.0,
)

/** 选中的原语描述，与 [EscapePlanResult.Planned.steps] 的单条目标一一对应。 */
sealed interface EscapePrimitive {
    /** 原语 A：单步 ROT，`|turnDeg| <= Δψmax`，不绑 MOVE。 */
    data class Rotate(
        val targetSector: Int,
        val turnDeg: Int,
        val worldBearingDeg: Double,
    ) : EscapePrimitive

    /** 原语 B：单步倒车 ARC（左右 × 两档半径之一）。 */
    data class ReverseArc(
        val outcomeSector: Int,
        val side: EscapeArcSide,
        val tierIndex: Int,
        val radiusMm: Int,
        val sweepDeg: Int,
        val worldBearingDeg: Double,
    ) : EscapePrimitive

    /** 原语 B：单步直退（单段负向 MOVE，距离 = `reverseMm` = s_step）。 */
    data class ReverseStraight(
        val outcomeSector: Int,
        val reverseMm: Int,
        val worldBearingDeg: Double,
    ) : EscapePrimitive
}

/**
 * 一条待派发的有限目标。
 *
 * [goalId] 是占位规则：调用方在派发前把 `goalIdStart` 传入，规划器按步递增分配；S4 每次
 * 规划只产出 **1 条**，因此只消耗 1 个 id。重试同一步必须复用同一个 [goalId]，不能重新
 * 分配，否则 `findGoal` 4 槽幂等失效；确认进入下一步时才严格递增。
 *
 * [deadlineMsAfterDispatch] 是相对截止，规划器不读时钟：调用方在真正派发那一刻计算
 * `deadlineAtMs = dispatchAtMs + deadlineMsAfterDispatch`。ARC/ROT 线层没有 deadline 字段，
 * 这个值只用于 App 侧轮询/看门狗，不写进 `EspFiniteGoal.encode`。
 */
data class EscapePlannedStep(
    val goalId: Int,
    val step: EspFiniteGoal.Step,
    val budgetMs: Long,
    val deadlineMsAfterDispatch: Long,
)

sealed interface EscapePlanResult {
    /**
     * [steps] 恒为 1 条单段目标（单步闭环）；调用方不得把多步合并成一个 TASK。
     */
    data class Planned(
        val primitive: EscapePrimitive,
        val steps: List<EscapePlannedStep>,
        val sectorVerdicts: List<EscapeSectorVerdict>,
        val candidates: List<EscapeCandidateVerdict>,
    ) : EscapePlanResult

    data class Refused(
        val reason: String,
        val detail: String,
        val sectorVerdicts: List<EscapeSectorVerdict> = emptyList(),
        val candidates: List<EscapeCandidateVerdict> = emptyList(),
    ) : EscapePlanResult
}

/** S4 的唯一入口。所有函数均为纯计算；同一请求永远得到同一结果。 */
object EscapePlanner {

    fun plan(request: EscapePlanRequest): EscapePlanResult {
        val settings = request.settings
        settings.invalidReason()?.let {
            return EscapePlanResult.Refused("INVALID_SETTINGS", it)
        }
        val observation = request.observation
        if (!observation.pose.isFinite) {
            return EscapePlanResult.Refused("INVALID_POSE", "位姿含非有限数值")
        }
        if (request.goalIdStart <= 0) {
            return EscapePlanResult.Refused("INVALID_GOAL_ID", "goalId 必须是单调递增正整数")
        }
        if (observation.scanAgeMs < 0L) {
            return EscapePlanResult.Refused("INVALID_SCAN_AGE", "扫描年龄不能为负")
        }
        if (observation.scanAgeMs > settings.maxScanAgeMs) {
            return EscapePlanResult.Refused(
                "STALE_SCAN",
                "融合扫描年龄 ${observation.scanAgeMs} ms 超过 ${settings.maxScanAgeMs} ms",
            )
        }
        val sectors = indexSectors(observation.sectors)
            ?: return EscapePlanResult.Refused(
                "INVALID_SECTORS",
                "扇区必须正好是 0..${ESCAPE_SECTOR_COUNT - 1} 各一次",
            )
        val thetaRefDeg = request.thetaRefDeg ?: observation.pose.headingDeg
        if (!thetaRefDeg.isFinite()) {
            return EscapePlanResult.Refused("INVALID_THETA_REF", "主目标方向含非有限数值")
        }
        val tiers = buildEscapeArcTiers(settings)
            ?: return EscapePlanResult.Refused(
                "INVALID_SETTINGS",
                "两档半径 + 弧长无法生成合法 ARC 扫角",
            )

        val verdicts = scoreSectors(
            sectors = sectors,
            headingDeg = observation.pose.headingDeg,
            thetaRefDeg = thetaRefDeg,
            mapCorridorBlocked = request.mapCorridorBlocked,
            failedSectors = request.failedSectors,
            settings = settings,
        )
        val scored = verdicts.filter { it.eligible }
            .sortedWith(
                compareByDescending<EscapeSectorVerdict> { it.score }
                    .thenByDescending { it.distanceMm ?: Int.MAX_VALUE }
                    .thenBy { abs(it.bearingDeg) }
                    .thenBy { it.index },
            )
        if (scored.isEmpty()) {
            return EscapePlanResult.Refused(
                "NO_ELIGIBLE_SECTOR",
                "12 个扇区都不可走：全部被 BLOCKED/UNKNOWN、缺距离或近于 D_min 淘汰",
                verdicts,
            )
        }
        val target = scored.first()

        val candidates = ArrayList<EscapeCandidate>(6)
        candidates += buildRotateStep(target, sectors, settings)
        candidates += buildReverseStraightStep(
            verdicts, sectors, observation.pose.headingDeg, settings,
        )
        for (side in EscapeArcSide.values()) {
            tiers.forEachIndexed { tierIndex, tier ->
                candidates += buildReverseArcStep(
                    side, tierIndex, tier, verdicts, sectors, observation.pose.headingDeg, settings,
                )
            }
        }
        val candidateVerdicts = candidates.map { it.verdict }

        // 优先级按几何硬条件：旋转包络清空、存在有效出口且未对准 → A；否则 B 5 选 1。
        val rotate = candidates.firstOrNull {
            it.verdict.kind == EscapePrimitiveKind.A_ROTATE && it.verdict.accepted
        }
        val best = rotate ?: bestReverse(candidates)
        val step = best?.step
        if (best == null || step == null) {
            return EscapePlanResult.Refused(
                "NO_FEASIBLE_PRIMITIVE",
                "有可走扇区，但 A/B 单步候选的矩形扫掠包络都碰到障碍或未知扇区",
                verdicts,
                candidateVerdicts,
            )
        }

        val steps = assignGoalIds(listOf(step), request.goalIdStart, settings)
            ?: return EscapePlanResult.Refused(
                "INVALID_GOAL_ID",
                "goalId 分配将超出 Int 正数范围",
                verdicts,
                candidateVerdicts,
            )
        return EscapePlanResult.Planned(
            primitive = best.primitive,
            steps = steps,
            sectorVerdicts = verdicts,
            candidates = candidateVerdicts,
        )
    }

    // ---- 扇区校验、硬淘汰与评分 --------------------------------------------------------------

    private fun indexSectors(input: List<EscapeSector>): List<EscapeSector>? {
        if (input.size != ESCAPE_SECTOR_COUNT) return null
        val byIndex = arrayOfNulls<EscapeSector>(ESCAPE_SECTOR_COUNT)
        for (sector in input) {
            if (sector.index !in 0 until ESCAPE_SECTOR_COUNT) return null
            if (byIndex[sector.index] != null) return null
            byIndex[sector.index] = sector
        }
        val out = ArrayList<EscapeSector>(ESCAPE_SECTOR_COUNT)
        for (i in 0 until ESCAPE_SECTOR_COUNT) out += byIndex[i] ?: return null
        return out
    }

    /** 评分距离：P10 优先，缺失回退最近距离；两者都缺返回 null（按截断饱和计分）。 */
    internal fun scoringDistanceMm(sector: EscapeSector): Int? = sector.p10Mm ?: sector.nearestMm

    /** 截断后的净空（毫米）：缺失或超过截断都取截断值，负值按 0。 */
    private fun truncatedClearanceMm(distanceMm: Int?, settings: EscapeSettings): Double {
        val truncation = settings.scoreDistanceTruncationMm
        if (distanceMm == null) return truncation
        return distanceMm.toDouble().coerceIn(0.0, truncation)
    }

    private fun distanceFraction(distanceMm: Int?, settings: EscapeSettings): Double =
        truncatedClearanceMm(distanceMm, settings) / settings.scoreDistanceTruncationMm

    private fun scoreSectors(
        sectors: List<EscapeSector>,
        headingDeg: Double,
        thetaRefDeg: Double,
        mapCorridorBlocked: Set<Int>?,
        failedSectors: Set<Int>?,
        settings: EscapeSettings,
    ): List<EscapeSectorVerdict> {
        val fractions = sectors.map { distanceFraction(scoringDistanceMm(it), settings) }
        fun neighbourFraction(index: Int, ownFraction: Double): Double {
            val sector = sectors[(index + ESCAPE_SECTOR_COUNT) % ESCAPE_SECTOR_COUNT]
            val distance = scoringDistanceMm(sector) ?: return ownFraction
            return distanceFraction(distance, settings)
        }

        return sectors.map { sector ->
            val bearing = normalizeSignedDeg(sector.index * ESCAPE_SECTOR_WIDTH_DEG)
            val world = normalize360Deg(headingDeg + bearing)
            val distance = sector.nearestMm
            val p10 = sector.p10Mm
            val reject = when {
                sector.state == EscapeSectorState.UNKNOWN -> "UNKNOWN_NOT_FREE"
                sector.state != EscapeSectorState.FREE -> "BLOCKED"
                distance != null && distance < 0 -> "INVALID_DISTANCE"
                p10 != null && p10 < 0 -> "INVALID_DISTANCE"
                distance != null && distance.toDouble() < settings.minEligibleClearanceMm ->
                    "CLOSER_THAN_MIN_CLEARANCE"
                else -> null
            }
            val mapPenalty = if (mapCorridorBlocked?.contains(sector.index) == true) 1.0 else 0.0
            val failPenalty = if (failedSectors?.contains(sector.index) == true) 1.0 else 0.0
            if (reject != null) {
                return@map EscapeSectorVerdict(
                    index = sector.index, bearingDeg = bearing, worldBearingDeg = world,
                    eligible = false, rejectReason = reject, score = 0.0,
                    distanceMm = distance, scoreDistanceMm = scoringDistanceMm(sector),
                    mapPenalty = mapPenalty, failPenalty = failPenalty,
                )
            }
            val own = fractions[sector.index]
            val adjacent = (neighbourFraction(sector.index - 1, own) +
                neighbourFraction(sector.index + 1, own)) / 2.0
            val delta = normalizeSignedDeg(world - thetaRefDeg)
            // 定稿写 |wrap|/π（θ 以弧度计）；这里以度算 |wrap|/180，数值等价。
            val headingTerm = abs(delta) / 180.0
            val score = settings.scoreDistanceWeight * own +
                settings.scoreAdjacentWeight * adjacent -
                settings.scoreHeadingWeight * headingTerm -
                settings.scoreMapPenaltyWeight * mapPenalty -
                settings.scoreFailPenaltyWeight * failPenalty
            EscapeSectorVerdict(
                index = sector.index, bearingDeg = bearing, worldBearingDeg = world,
                eligible = true, rejectReason = null, score = score,
                distanceMm = distance, scoreDistanceMm = scoringDistanceMm(sector),
                mapPenalty = mapPenalty, failPenalty = failPenalty,
            )
        }
    }

    // ---- 原语 A：单步 ROT（不绑 MOVE） --------------------------------------------------------

    private fun buildRotateStep(
        target: EscapeSectorVerdict,
        sectors: List<EscapeSector>,
        settings: EscapeSettings,
    ): EscapeCandidate {
        val turn = normalizeSignedDeg(target.bearingDeg).roundToInt()
        if (turn !in -359..359) {
            return rejectedRotate(target, "TURN_OUT_OF_RANGE")
        }
        if (turn == 0) {
            // 已对准：A 没有可发的旋转步，转 B 的 5 条单步候选。
            return rejectedRotate(target, "ALREADY_ALIGNED")
        }
        val maxStep = settings.maxRotationStepDeg.toInt().coerceAtLeast(1)
        val drive = turn.coerceIn(-maxStep, maxStep)
        // 原语 A 只检原地旋转包络；对准后的前进 D_probe 由 S5 在 ESC_SETTLE_VERIFY 另测。
        val envelope = EscapeSweep.rotation(drive.toDouble(), settings)
        if (EscapeSweep.collidesWithSectors(
                envelope, sectors, settings, EscapeSweep.startRect(settings),
            )
        ) {
            return rejectedRotate(target, "ROTATION_ENVELOPE_BLOCKED")
        }
        return EscapeCandidate(
            verdict = EscapeCandidateVerdict(
                kind = EscapePrimitiveKind.A_ROTATE,
                targetSector = target.index, side = null, tierIndex = null,
                accepted = true, rejectReason = null,
                score = target.score, clearanceGainMm = 0.0,
            ),
            primitive = EscapePrimitive.Rotate(
                targetSector = target.index, turnDeg = drive,
                worldBearingDeg = target.worldBearingDeg,
            ),
            step = EspFiniteGoal.Step.Turn(drive),
            outcomeClearanceMm = 0.0,
            outcomeBearingDeg = target.bearingDeg,
            outcomeSector = target.index,
            sweepDeg = abs(drive),
            tieSideOrder = 0,
            tieTierIndex = 0,
        )
    }

    private fun rejectedRotate(
        target: EscapeSectorVerdict,
        reason: String,
    ): EscapeCandidate = EscapeCandidate(
        verdict = EscapeCandidateVerdict(
            kind = EscapePrimitiveKind.A_ROTATE,
            targetSector = target.index, side = null, tierIndex = null,
            accepted = false, rejectReason = reason, score = target.score,
        ),
        primitive = EscapePrimitive.Rotate(target.index, 0, target.worldBearingDeg),
        step = null,
        outcomeClearanceMm = 0.0,
        outcomeBearingDeg = target.bearingDeg,
        outcomeSector = target.index,
        sweepDeg = 0,
        tieSideOrder = 0,
        tieTierIndex = 0,
    )

    // ---- 原语 B：5 条独立单步候选 -------------------------------------------------------------

    /** 单步直退：末端仍是车头朝向（扇区 0），净空增量恒为 0，只靠排序兜底。 */
    private fun buildReverseStraightStep(
        verdicts: List<EscapeSectorVerdict>,
        sectors: List<EscapeSector>,
        headingDeg: Double,
        settings: EscapeSettings,
    ): EscapeCandidate {
        val outcome = verdicts[0]
        val world = normalize360Deg(headingDeg)
        val currentClearance = truncatedClearanceMm(verdicts[0].scoreDistanceMm, settings)
        if (!outcome.eligible) {
            return rejectedReverseStraight(world, "REVERSE_ENDS_IN_UNWALKABLE_SECTOR", outcome, settings)
        }
        val envelope = EscapeSweep.translation(-settings.reverseMm.toDouble(), 0.0, settings)
        if (EscapeSweep.collidesWithSectors(
                envelope, sectors, settings, EscapeSweep.startRect(settings),
            )
        ) {
            return rejectedReverseStraight(world, "REVERSE_ENVELOPE_BLOCKED", outcome, settings)
        }
        return EscapeCandidate(
            verdict = EscapeCandidateVerdict(
                kind = EscapePrimitiveKind.B_REVERSE_STRAIGHT,
                targetSector = 0, side = null, tierIndex = null,
                accepted = true, rejectReason = null,
                score = outcome.score, clearanceGainMm = 0.0,
            ),
            primitive = EscapePrimitive.ReverseStraight(
                outcomeSector = 0, reverseMm = settings.reverseMm, worldBearingDeg = world,
            ),
            step = EspFiniteGoal.Step.Move(-settings.reverseMm, settings.escapePwm),
            outcomeClearanceMm = currentClearance,
            outcomeBearingDeg = 0.0,
            outcomeSector = 0,
            sweepDeg = 0,
            tieSideOrder = 0,
            tieTierIndex = 0,
        )
    }

    private fun rejectedReverseStraight(
        worldBearingDeg: Double,
        reason: String,
        outcome: EscapeSectorVerdict,
        settings: EscapeSettings,
    ): EscapeCandidate = EscapeCandidate(
        verdict = EscapeCandidateVerdict(
            kind = EscapePrimitiveKind.B_REVERSE_STRAIGHT,
            targetSector = 0, side = null, tierIndex = null,
            accepted = false, rejectReason = reason, score = outcome.score, clearanceGainMm = 0.0,
        ),
        primitive = EscapePrimitive.ReverseStraight(
            outcomeSector = 0, reverseMm = settings.reverseMm, worldBearingDeg = worldBearingDeg,
        ),
        step = null,
        outcomeClearanceMm = 0.0,
        outcomeBearingDeg = 0.0,
        outcomeSector = 0,
        sweepDeg = 0,
        tieSideOrder = 0,
        tieTierIndex = 0,
    )

    private fun buildReverseArcStep(
        side: EscapeArcSide,
        tierIndex: Int,
        tier: EscapeArcTier,
        verdicts: List<EscapeSectorVerdict>,
        sectors: List<EscapeSector>,
        headingDeg: Double,
        settings: EscapeSettings,
    ): EscapeCandidate {
        val signedSweep = if (side == EscapeArcSide.LEFT) tier.sweepDeg else -tier.sweepDeg
        if (signedSweep !in -359..359 || signedSweep == 0) {
            return rejectedReverseArc(
                side, tierIndex, tier, signedSweep, -1, 0.0, "ARC_SWEEP_OUT_OF_RANGE",
                score = 0.0, clearanceGainMm = 0.0,
            )
        }
        val finalBearing = normalizeSignedDeg(signedSweep.toDouble())
        val outcomeIndex = sectorIndexForBearing(finalBearing)
        val outcome = verdicts[outcomeIndex]
        val outcomeClearance = truncatedClearanceMm(outcome.scoreDistanceMm, settings)
        val currentClearance = truncatedClearanceMm(verdicts[0].scoreDistanceMm, settings)
        val gain = outcomeClearance - currentClearance
        // 末端扇区也必须通过硬淘汰：不允许“退进”不可走方向。
        if (!outcome.eligible) {
            return rejectedReverseArc(
                side, tierIndex, tier, signedSweep, outcomeIndex, finalBearing,
                "ARC_ENDS_IN_UNWALKABLE_SECTOR",
                score = outcome.score, clearanceGainMm = gain,
            )
        }
        // 单段倒车弧线从静止起始位姿 (0,0,heading 0) 起算，不再串发先直退。
        val envelope = EscapeSweep.arc(
            startXMm = 0.0,
            startYMm = 0.0,
            radiusMm = tier.radiusMm.toDouble(),
            sweepDeg = signedSweep.toDouble(),
            travelSign = -1,
            settings = settings,
        )
        if (EscapeSweep.collidesWithSectors(
                envelope, sectors, settings, EscapeSweep.startRect(settings),
            )
        ) {
            return rejectedReverseArc(
                side, tierIndex, tier, signedSweep, outcomeIndex, finalBearing,
                "ARC_ENVELOPE_BLOCKED",
                score = outcome.score, clearanceGainMm = gain,
            )
        }
        return EscapeCandidate(
            verdict = EscapeCandidateVerdict(
                kind = EscapePrimitiveKind.B_REVERSE_ARC,
                targetSector = outcomeIndex, side = side, tierIndex = tierIndex,
                accepted = true, rejectReason = null,
                score = outcome.score, clearanceGainMm = gain,
            ),
            primitive = EscapePrimitive.ReverseArc(
                outcomeSector = outcomeIndex, side = side, tierIndex = tierIndex,
                radiusMm = tier.radiusMm, sweepDeg = signedSweep,
                worldBearingDeg = outcome.worldBearingDeg,
            ),
            step = EspFiniteGoal.Step.Arc(tier.radiusMm, signedSweep, -settings.escapePwm),
            outcomeClearanceMm = outcomeClearance,
            outcomeBearingDeg = finalBearing,
            outcomeSector = outcomeIndex,
            sweepDeg = signedSweep,
            tieSideOrder = if (side == EscapeArcSide.LEFT) 0 else 1,
            tieTierIndex = tierIndex,
        )
    }

    private fun rejectedReverseArc(
        side: EscapeArcSide,
        tierIndex: Int,
        tier: EscapeArcTier,
        signedSweep: Int,
        outcomeIndex: Int,
        outcomeBearingDeg: Double,
        reason: String,
        score: Double,
        clearanceGainMm: Double,
    ): EscapeCandidate = EscapeCandidate(
        verdict = EscapeCandidateVerdict(
            kind = EscapePrimitiveKind.B_REVERSE_ARC,
            targetSector = outcomeIndex, side = side, tierIndex = tierIndex,
            accepted = false, rejectReason = reason,
            score = score, clearanceGainMm = clearanceGainMm,
        ),
        primitive = EscapePrimitive.ReverseArc(
            outcomeSector = outcomeIndex, side = side, tierIndex = tierIndex,
            radiusMm = tier.radiusMm, sweepDeg = signedSweep, worldBearingDeg = 0.0,
        ),
        step = null,
        outcomeClearanceMm = 0.0,
        outcomeBearingDeg = outcomeBearingDeg,
        outcomeSector = outcomeIndex,
        sweepDeg = signedSweep,
        tieSideOrder = if (side == EscapeArcSide.LEFT) 0 else 1,
        tieTierIndex = tierIndex,
    )

    /** 5 条 B 候选按末端净空增量 ΔC 选优；并列时按 score → 距离 → |方位| → 扇区 → 扫角兜底。 */
    private fun bestReverse(candidates: List<EscapeCandidate>): EscapeCandidate? =
        candidates.filter {
            it.verdict.kind != EscapePrimitiveKind.A_ROTATE && it.verdict.accepted
        }.maxWithOrNull(
            compareBy<EscapeCandidate> { it.verdict.clearanceGainMm }
                .thenBy { it.verdict.score }
                .thenBy { it.outcomeClearanceMm }
                .thenBy { -abs(it.outcomeBearingDeg) }
                .thenBy { -it.outcomeSector }
                .thenBy { -abs(it.sweepDeg) }
                .thenBy { -it.tieSideOrder }
                .thenBy { -it.tieTierIndex }
                .thenBy { it.verdict.kind },
        )

    // ---- goalId 与相对截止 --------------------------------------------------------------------

    private fun assignGoalIds(
        steps: List<EspFiniteGoal.Step>,
        start: Int,
        settings: EscapeSettings,
    ): List<EscapePlannedStep>? {
        if (steps.isEmpty()) return null
        val last = start.toLong() + steps.size.toLong() - 1L
        if (last > Int.MAX_VALUE.toLong()) return null
        return steps.mapIndexed { i, step ->
            val budget = EspFiniteGoal.budgetMs(listOf(step))
            EscapePlannedStep(
                goalId = start + i,
                step = step,
                budgetMs = budget,
                deadlineMsAfterDispatch = max(
                    settings.minGoalDeadlineMs,
                    budget + settings.goalDeadlineMarginMs,
                ),
            )
        }
    }

    private data class EscapeCandidate(
        val verdict: EscapeCandidateVerdict,
        val primitive: EscapePrimitive,
        val step: EspFiniteGoal.Step?,
        val outcomeClearanceMm: Double,
        val outcomeBearingDeg: Double,
        val outcomeSector: Int,
        val sweepDeg: Int,
        val tieSideOrder: Int,
        val tieTierIndex: Int,
    )
}

/** 角度归一：(-180, 180]，180 保留 +180（ROT 允许 +180）。 */
internal fun normalizeSignedDeg(deg: Double): Double {
    if (!deg.isFinite()) return 0.0
    var r = deg % 360.0
    if (r <= -180.0) r += 360.0
    if (r > 180.0) r -= 360.0
    return r
}

/** 角度归一：[0, 360)。 */
internal fun normalize360Deg(deg: Double): Double {
    if (!deg.isFinite()) return 0.0
    val r = deg % 360.0
    return if (r < 0.0) r + 360.0 else r
}

/** 方位落在哪一个 30° 扇区的**跨区**（中心 ±15°）。 */
internal fun sectorIndexForBearing(bearingDeg: Double): Int {
    val n = normalize360Deg(bearingDeg)
    return ((n + ESCAPE_SECTOR_WIDTH_DEG / 2.0) / ESCAPE_SECTOR_WIDTH_DEG).toInt() %
        ESCAPE_SECTOR_COUNT
}

/**
 * 矩形扫掠几何。全部是确定性的解析/采样计算，不含时钟或设备。
 *
 * 坐标：毫米、车身系，+X 前、+Y 左、逆时针为正。包络用相邻位姿矩形的凸包拼接；
 * 凸包是对真实扫掠区域的**保守外包**（宁可多挡，不会少挡）。未知扇区另按“新扫过的
 * 车身外区域”判定，站立车体本身不算新扫掠。
 *
 * `e_rot`（旋转中心偏心）尚未接入，见 [EscapeSettings.rotationCenterOffsetXMm] 的 TODO。
 */
internal object EscapeSweep {

    data class Pt(val x: Double, val y: Double)

    private const val EPS = 1e-6

    fun startRect(settings: EscapeSettings): List<Pt> =
        rectangle(0.0, 0.0, 0.0, settings.chassis)

    /** 原地转到 [turnDeg]：0° 起点到终点的矩形序列凸包。 */
    fun rotation(turnDeg: Double, settings: EscapeSettings): List<List<Pt>> {
        if (!turnDeg.isFinite() || abs(turnDeg) < EPS) return emptyList()
        val steps = sampleCount(abs(turnDeg), settings.arcSampleStepDeg)
        var previous = rectangle(0.0, 0.0, 0.0, settings.chassis)
        val out = ArrayList<List<Pt>>(steps)
        for (i in 1..steps) {
            val heading = turnDeg * i.toDouble() / steps.toDouble()
            val next = rectangle(0.0, 0.0, heading, settings.chassis)
            out += hull(previous + next)
            previous = next
        }
        return out
    }

    /** 沿当前朝向平移 [distanceMm]（负 = 后退）；扫掠 = 起止矩形的凸包。 */
    fun translation(distanceMm: Double, headingDeg: Double, settings: EscapeSettings): List<List<Pt>> {
        if (!distanceMm.isFinite()) return emptyList()
        if (abs(distanceMm) < EPS) return listOf(rectangle(0.0, 0.0, headingDeg, settings.chassis))
        val h = Math.toRadians(headingDeg)
        val endX = distanceMm * cos(h)
        val endY = distanceMm * sin(h)
        val start = rectangle(0.0, 0.0, headingDeg, settings.chassis)
        val end = rectangle(endX, endY, headingDeg, settings.chassis)
        return listOf(hull(start + end))
    }

    /**
     * 倒车/前进圆弧扫掠（单段从静止起始位姿 (0,0,heading 0) 起算）。
     *
     * 运动学：`x(h)=u/ω·sin(h)`, `y(h)=u/ω·(1−cos(h))`，h 从 0 到 signedSweep；
     * `u/ω` 的符号 = 行进方向符号 × 扫角符号。因此“倒车 + 正扫角”的圆心在车身右侧，
     * 与固件 GoalArc 的约定一致（扫角定转向，PWM 符号定进退）。
     */
    fun arc(
        startXMm: Double,
        startYMm: Double,
        radiusMm: Double,
        sweepDeg: Double,
        travelSign: Int,
        settings: EscapeSettings,
    ): List<List<Pt>> {
        if (!startXMm.isFinite() || !startYMm.isFinite() || !radiusMm.isFinite() ||
            !sweepDeg.isFinite() || abs(sweepDeg) < EPS || radiusMm <= 0.0
        ) return emptyList()
        if (travelSign != 1 && travelSign != -1) return emptyList()
        val sweepSign = if (sweepDeg > 0.0) 1 else -1
        val effectiveRadius = radiusMm * travelSign.toDouble() * sweepSign.toDouble()
        val steps = sampleCount(abs(sweepDeg), settings.arcSampleStepDeg)
        var previous = rectangle(startXMm, startYMm, 0.0, settings.chassis)
        val out = ArrayList<List<Pt>>(steps)
        for (i in 1..steps) {
            val h = Math.toRadians(sweepDeg * i.toDouble() / steps.toDouble())
            val x = startXMm + effectiveRadius * sin(h)
            val y = startYMm + effectiveRadius * (1.0 - cos(h))
            val next = rectangle(x, y, Math.toDegrees(h), settings.chassis)
            out += hull(previous + next)
            previous = next
        }
        return out
    }

    fun rectangle(cx: Double, cy: Double, headingDeg: Double, chassis: EscapeChassisGeometry): List<Pt> {
        val h = Math.toRadians(headingDeg)
        val c = cos(h)
        val s = sin(h)
        val hl = chassis.halfLengthMm + chassis.envelopeMarginMm
        val hw = chassis.halfWidthMm + chassis.envelopeMarginMm
        // 必须按周长顺序给四个角，不能按 x/y 两层循环：后者是交叉顺序，
        // 会让 contains(startRect) 把站立车体判成非凸/错多边形。
        val corners = listOf(
            hl to -hw,
            hl to hw,
            -hl to hw,
            -hl to -hw,
        )
        val out = ArrayList<Pt>(4)
        for ((sx, sy) in corners) {
            out += Pt(cx + sx * c - sy * s, cy + sx * s + sy * c)
        }
        return out
    }

    /**
     * 包络是否碰到任何扇区的证据。
     *
     * - 已知距离的扇区：把该 30° 弧上、距离为 d 的点逐一做点在多边形内测试。障碍可能出现在
     *   扇区内任一角度，所以按弧采样，而不是只测中心线。
     * - UNKNOWN / BLOCKED 且没有距离：只有“新扫过、超出站立车体”的区域才算碰撞；
     *   站立矩形本身不算。未知不当作无限远。
     */
    fun collidesWithSectors(
        polygons: List<List<Pt>>,
        sectors: List<EscapeSector>,
        settings: EscapeSettings,
        startRect: List<Pt>,
    ): Boolean {
        if (polygons.isEmpty()) return false
        for (sector in sectors) {
            val distance = sector.nearestMm
            if (sector.state != EscapeSectorState.UNKNOWN && distance != null && distance >= 0) {
                val center = normalizeSignedDeg(sector.index * ESCAPE_SECTOR_WIDTH_DEG)
                val half = ESCAPE_SECTOR_WIDTH_DEG / 2.0
                val chord = settings.obstacleProbeChordMm
                val step = min(1.0, Math.toDegrees(chord / max(distance.toDouble(), 1.0)))
                    .coerceAtLeast(0.2)
                var bearing = center - half
                while (bearing <= center + half + EPS) {
                    val p = pointAt(distance.toDouble(), bearing)
                    if (polygons.any { contains(it, p, EPS) }) return true
                    bearing += step
                }
            } else if (sector.state != EscapeSectorState.FREE) {
                for (polygon in polygons) {
                    if (unknownSectorTouched(polygon, sector.index, settings, startRect)) return true
                }
            }
        }
        return false
    }

    private fun unknownSectorTouched(
        polygon: List<Pt>,
        sectorIndex: Int,
        settings: EscapeSettings,
        startRect: List<Pt>,
    ): Boolean {
        if (polygon.size < 3) return false
        val minX = polygon.minOf { it.x }
        val maxX = polygon.maxOf { it.x }
        val minY = polygon.minOf { it.y }
        val maxY = polygon.maxOf { it.y }
        // 网格最多 160×160 点；大包络自动放粗，仍保持确定性，不随机器速度变化。
        val step = max(
            settings.envelopeSampleMm,
            max((maxX - minX) / 160.0, (maxY - minY) / 160.0),
        ).coerceAtLeast(1e-3)
        val sectorCenter = normalizeSignedDeg(sectorIndex * ESCAPE_SECTOR_WIDTH_DEG)
        val half = ESCAPE_SECTOR_WIDTH_DEG / 2.0
        var x = minX
        while (x <= maxX + EPS) {
            var y = minY
            while (y <= maxY + EPS) {
                val p = Pt(x, y)
                if (contains(polygon, p, EPS) &&
                    !contains(startRect, p, EPS) && // 站立车体本身不是新扫掠
                    hypot(p.x, p.y) > EPS &&
                    abs(normalizeSignedDeg(Math.toDegrees(atan2(p.y, p.x)) - sectorCenter)) <= half + EPS
                ) return true
                y += step
            }
            x += step
        }
        return false
    }

    private fun pointAt(distanceMm: Double, bearingDeg: Double): Pt {
        val b = Math.toRadians(bearingDeg)
        return Pt(distanceMm * cos(b), distanceMm * sin(b))
    }

    private fun sampleCount(spanDeg: Double, stepDeg: Double): Int =
        ceil(spanDeg / stepDeg).toInt().coerceAtLeast(1)

    /** Andrew monotone chain；返回凸包，允许 2 点退化。 */
    fun hull(points: List<Pt>): List<Pt> {
        if (points.size <= 2) return points
        val sorted = points.distinct().sortedWith(compareBy<Pt> { it.x }.thenBy { it.y })
        if (sorted.size <= 2) return sorted
        val lower = ArrayList<Pt>(sorted.size)
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= EPS) {
                lower.removeAt(lower.size - 1)
            }
            lower += p
        }
        val upper = ArrayList<Pt>(sorted.size)
        for (p in sorted.asReversed()) {
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= EPS) {
                upper.removeAt(upper.size - 1)
            }
            upper += p
        }
        return (lower.dropLast(1) + upper.dropLast(1))
    }

    private fun cross(o: Pt, a: Pt, b: Pt): Double =
        (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

    /** 点是否在凸多边形内/边界。支持任意绕向。 */
    fun contains(polygon: List<Pt>, p: Pt, eps: Double): Boolean {
        if (polygon.size < 3) return false
        var positive = false
        var negative = false
        for (i in polygon.indices) {
            val a = polygon[i]
            val b = polygon[(i + 1) % polygon.size]
            val c = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)
            if (c > eps) positive = true
            if (c < -eps) negative = true
            if (positive && negative) return false
        }
        return true
    }
}
