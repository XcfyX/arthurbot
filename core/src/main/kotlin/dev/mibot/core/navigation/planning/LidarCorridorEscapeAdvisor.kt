package dev.mibot.core.navigation.planning

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 面向普通四轮差速底盘（20×15cm，仅支持原地转向 `wz` + 前后直行 `vx`，非麦轮）
 * 与 FM1828 2D 激光雷达的窄走廊/桌椅腿受困脱困策略顾问。
 *
 * 只读分析雷达 8 扇区测距，绝不发送雷达停转指令，也不削弱任何硬件 STOP/ESTOP 安全门控。
 */
enum class EscapeStrategy {
    /** 前方通畅，无需脱困。 */
    CLEAR_NO_ESCAPE,
    /** 四周净空足够原地差速转向，直接转向最宽阔扇区。 */
    ROTATE_IN_PLACE_TO_OPEN,
    /** 前方及侧向贴障过窄（如钻进椅腿 U 型死角），先短距安全倒车再转向。 */
    BACK_OUT_THEN_TURN,
    /** 360° 全向被近障围死，保持 STOP 并上报告警。 */
    TRAPPED_HOLD_STOP,
}

data class EscapeAdvisorConfig(
    /** 前方触发脱困评估的近障阈值（mm）。 */
    val frontBlockedThresholdMm: Int = 240,
    /** 20×15cm 底盘安全原地旋转所需的最小四周净空（mm，含安全余量）。 */
    val minTurnInPlaceClearanceMm: Int = 165,
    /** 判定目标扇区可作为脱困出口的最小深度（mm）。 */
    val minEscapeDepthMm: Int = 340,
    /** 倒车脱困所需的后方最小安全深度（mm）。 */
    val minRearBackoutDepthMm: Int = 280,
    /** 单次受限倒车最大距离（cm，保持短距保守）。 */
    val maxBackoutCm: Int = 16,
)

data class DifferentialEscapePlan(
    val strategy: EscapeStrategy,
    /** 建议先执行的倒车距离（负数，单位 cm；0 表示不倒车）。 */
    val backoutCm: Int,
    /** 建议原地转向角度（左正右负，单位度；0 表示不转向）。 */
    val turnDeg: Int,
    /** 选定的脱困目标扇区名（如 `left` / `back_right`）。 */
    val targetSector: String?,
    val summary: String,
)

object LidarCorridorEscapeAdvisor {
    private val SECTOR_ANGLES_DEG: List<Pair<String, Int>> = listOf(
        "front" to 0,
        "front_left" to 45,
        "left" to 90,
        "back_left" to 135,
        "back" to 180,
        "back_right" to -135,
        "right" to -90,
        "front_right" to -45,
    )

    /**
     * 根据当前 8 扇区最小障碍距离（mm）给出差速脱困方案。
     * @param sectorsMm 键为 `front`/`front_left`/`left`/`back_left`/`back`/`back_right`/`right`/`front_right`
     */
    fun advise(
        sectorsMm: Map<String, Int?>,
        config: EscapeAdvisorConfig = EscapeAdvisorConfig(),
    ): DifferentialEscapePlan {
        fun dist(key: String): Int = sectorsMm[key]?.takeIf { it > 0 } ?: 0

        val frontMm = dist("front")
        if (frontMm >= config.frontBlockedThresholdMm) {
            return DifferentialEscapePlan(
                strategy = EscapeStrategy.CLEAR_NO_ESCAPE,
                backoutCm = 0,
                turnDeg = 0,
                targetSector = "front",
                summary = "前方净空 ${frontMm}mm，无需脱困",
            )
        }

        val leftMm = dist("left")
        val rightMm = dist("right")
        val backMm = dist("back")
        val minLateral = minOf(leftMm, rightMm)

        // 寻找除正前方外最宽敞的候选出口（同深度优先转角更小的方向）
        val bestOpen = SECTOR_ANGLES_DEG
            .filter { it.first != "front" }
            .map { (name, deg) -> Triple(name, deg, dist(name)) }
            .filter { it.third >= config.minEscapeDepthMm }
            .maxWithOrNull(
                compareBy<Triple<String, Int, Int>> { it.third }
                    .thenByDescending { -abs(it.second) },
            )

        // 若两侧与后方净空足以安全原地差速转向，优先直接转向最宽出口
        val canSpinInPlace = minLateral >= config.minTurnInPlaceClearanceMm &&
            frontMm >= 130 &&
            bestOpen != null
        if (canSpinInPlace && bestOpen != null) {
            return DifferentialEscapePlan(
                strategy = EscapeStrategy.ROTATE_IN_PLACE_TO_OPEN,
                backoutCm = 0,
                turnDeg = bestOpen.second,
                targetSector = bestOpen.first,
                summary = "前方受阻(${frontMm}mm)，两侧净空充足，原地转向 ${bestOpen.second}° 朝向 ${bestOpen.first}(${bestOpen.third}mm)",
            )
        }

        // 前方或侧向贴障过紧，若后方有安全退路则先短距倒车再转向
        if (backMm >= config.minRearBackoutDepthMm) {
            val safeBackCm = ((backMm - 160) / 10.0)
                .roundToInt()
                .coerceIn(8, config.maxBackoutCm.coerceAtLeast(8))
            val turnTarget = bestOpen ?: Triple("back", 180, backMm)
            val turnDeg = when {
                turnTarget.first == "back" -> if (leftMm >= rightMm) 135 else -135
                else -> turnTarget.second
            }
            return DifferentialEscapePlan(
                strategy = EscapeStrategy.BACK_OUT_THEN_TURN,
                backoutCm = -safeBackCm,
                turnDeg = turnDeg,
                targetSector = turnTarget.first,
                summary = "前方/侧向偏窄(前${frontMm}mm/侧${minLateral}mm)，先保守倒车 ${safeBackCm}cm 再转向 ${turnDeg}° 脱困",
            )
        }

        return DifferentialEscapePlan(
            strategy = EscapeStrategy.TRAPPED_HOLD_STOP,
            backoutCm = 0,
            turnDeg = 0,
            targetSector = null,
            summary = "四周均被近障围死(前${frontMm}mm/后${backMm}mm/左${leftMm}mm/右${rightMm}mm)，保持停机等待协助",
        )
    }
}
