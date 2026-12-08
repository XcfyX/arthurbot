package dev.mibot.core.personality

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 大模型在多模态画面中识别到的语义物体观测（如书桌上的水杯、椅背上的外套、门口快递）。
 */
data class SemanticObjectObservation(
    val label: String,
    val note: String? = null,
    val estimatedDistanceM: Double? = null,
    /** 画面水平方向归一化坐标（0=最左, 0.5=正中, 1=最右），用于估算相对机器人朝向的偏角。 */
    val centerX: Double = 0.5,
    val camera: CameraChoice = CameraChoice.FRONT,
    /** 大模型识别置信度（0..1）；>=0.65 自动同步标注到 2D 导航地图地标层；<0.45 可触发主动偏航补拍。 */
    val confidence: Double = 0.80,
    /** 是否应持久化标注到地图地标层（默认 true）。 */
    val pinToMap: Boolean = true,
)

/**
 * 投影到宿舍 2D 地图坐标系中的语义物体记录，带 TTL 自动过期与迁移追踪。
 */
data class SemanticObjectEntry(
    val id: String,
    val label: String,
    val note: String? = null,
    val xM: Double,
    val yM: Double,
    val observedAtMs: Long,
    val ttlMs: Long = DEFAULT_TTL_MS,
    val confidence: Double = 0.80,
    val previousXM: Double? = null,
    val previousYM: Double? = null,
    val previousObservedAtMs: Long? = null,
    val moveCount: Int = 0,
    val pinnedToMap: Boolean = false,
) {
    companion object {
        const val DEFAULT_TTL_MS = 6L * 3_600_000L // 默认 6 小时有效
    }

    fun isExpired(nowMs: Long): Boolean = nowMs - observedAtMs > ttlMs
}

/**
 * 物品变动侦探事件：记录新出现或位置发生明显迁移（> 0.75m）的物品。
 */
data class ObjectMoveEvent(
    val label: String,
    val fromXM: Double?,
    val fromYM: Double?,
    val toXM: Double,
    val toYM: Double,
    val distanceM: Double,
    val detectedAtMs: Long,
    val isNewAppearance: Boolean,
    val note: String? = null,
) {
    fun toBriefChinese(): String = if (isNewAppearance) {
        "新发现「$label」标注在地图 (${"%.2f".format(toXM)}, ${"%.2f".format(toYM)})" +
            (note?.let { "（$it）" } ?: "")
    } else {
        "「$label」移动了 ${"%.2f".format(distanceM)}m：(${"%.2f".format(fromXM ?: 0.0)}, ${"%.2f".format(fromYM ?: 0.0)}) → (${"%.2f".format(toXM)}, ${"%.2f".format(toYM)})"
    }
}

data class SemanticRecordResult(
    val updatedEntries: List<SemanticObjectEntry> = emptyList(),
    val mapPinCandidates: List<SemanticObjectEntry> = emptyList(),
    val moveEvents: List<ObjectMoveEvent> = emptyList(),
    val lowConfidenceObservations: List<SemanticObjectObservation> = emptyList(),
)

/**
 * 视觉语义地图图层 + 物品变动侦探：
 * - 将 VLM 识图物体结合当前位姿与云台偏航角反投影到 2D 地图世界坐标；
 * - 高置信度物品自动输出为地图地标标注候选（[SemanticRecordResult.mapPinCandidates]）；
 * - 追踪同名物体跨位置迁移（> 0.75m），沉淀物品变动历史供后续追问“我耳机放哪了”；
 * - 标记低置信度观测供主动视觉（Active Vision）偏航补拍确认。
 */
class SemanticObjectMap(
    private val maxEntries: Int = 40,
    private val maxMoveHistory: Int = 24,
) {
    private val entries = mutableListOf<SemanticObjectEntry>()
    private val moveHistory = mutableListOf<ObjectMoveEvent>()

    @Synchronized
    fun recordObservations(
        observations: List<SemanticObjectObservation>,
        robotXM: Double,
        robotYM: Double,
        robotYawRad: Double,
        gimbalYawDeg: Double,
        nowMs: Long,
        lidarFrontRangeM: Double? = null,
    ): SemanticRecordResult {
        if (observations.isEmpty()) return SemanticRecordResult()
        pruneExpired(nowMs)
        val updated = mutableListOf<SemanticObjectEntry>()
        val pinCandidates = mutableListOf<SemanticObjectEntry>()
        val newMoves = mutableListOf<ObjectMoveEvent>()
        val lowConf = mutableListOf<SemanticObjectObservation>()

        for (obs in observations) {
            val cleanLabel = obs.label.trim().take(24)
            if (cleanLabel.isBlank()) continue
            val conf = obs.confidence.takeIf { it.isFinite() }?.coerceIn(0.05, 1.0) ?: 0.80
            if (conf < 0.45) {
                lowConf += obs
                continue
            }
            // 若大模型未估计距离但物体在正前方且有激光雷达测距，借用雷达前向距离提高标定精度
            val fusedDist = obs.estimatedDistanceM
                ?: if (obs.camera == CameraChoice.FRONT && kotlin.math.abs(obs.centerX - 0.5) <= 0.18 && lidarFrontRangeM != null && lidarFrontRangeM in 0.25..4.0) {
                    lidarFrontRangeM
                } else {
                    1.0
                }
            val dist = fusedDist.coerceIn(0.25, 4.5)
            val fovOffsetRad = Math.toRadians((0.5 - obs.centerX.coerceIn(0.0, 1.0)) * 64.0)
            val camBaseRad = if (obs.camera == CameraChoice.BACK) Math.PI else 0.0
            val worldAngle = robotYawRad + Math.toRadians(gimbalYawDeg) + camBaseRad + fovOffsetRad
            val x = robotXM + dist * cos(worldAngle)
            val y = robotYM + dist * sin(worldAngle)

            // 先查找同名物体最近一次记录（无论距离，用于物品变动侦探）
            val sameLabelIdx = entries.indexOfFirst { it.label.equals(cleanLabel, ignoreCase = true) }
            val existing = if (sameLabelIdx >= 0) entries[sameLabelIdx] else null
            val movedDist = existing?.let { hypotDist(it.xM, it.yM, x, y) } ?: 0.0
            val movedSignificantly = existing != null && movedDist >= 0.75

            val shouldPin = obs.pinToMap && conf >= 0.65
            val nextEntry = SemanticObjectEntry(
                id = existing?.id ?: "sem_${nowMs}_${entries.size + 1}",
                label = cleanLabel,
                note = obs.note?.trim()?.take(48)?.takeIf { it.isNotBlank() } ?: existing?.note,
                xM = x,
                yM = y,
                observedAtMs = nowMs,
                confidence = conf,
                previousXM = if (movedSignificantly) existing!!.xM else existing?.previousXM,
                previousYM = if (movedSignificantly) existing!!.yM else existing?.previousYM,
                previousObservedAtMs = if (movedSignificantly) existing!!.observedAtMs else existing?.previousObservedAtMs,
                moveCount = if (movedSignificantly) existing!!.moveCount + 1 else (existing?.moveCount ?: 0),
                pinnedToMap = shouldPin || (existing?.pinnedToMap == true),
            )
            if (sameLabelIdx >= 0) {
                entries[sameLabelIdx] = nextEntry
            } else {
                entries += nextEntry
            }
            updated += nextEntry
            if (shouldPin) pinCandidates += nextEntry

            if (existing == null) {
                val ev = ObjectMoveEvent(
                    label = cleanLabel,
                    fromXM = null,
                    fromYM = null,
                    toXM = x,
                    toYM = y,
                    distanceM = 0.0,
                    detectedAtMs = nowMs,
                    isNewAppearance = true,
                    note = nextEntry.note,
                )
                moveHistory += ev
                newMoves += ev
            } else if (movedSignificantly) {
                val ev = ObjectMoveEvent(
                    label = cleanLabel,
                    fromXM = existing.xM,
                    fromYM = existing.yM,
                    toXM = x,
                    toYM = y,
                    distanceM = movedDist,
                    detectedAtMs = nowMs,
                    isNewAppearance = false,
                    note = nextEntry.note,
                )
                moveHistory += ev
                newMoves += ev
            }
        }

        if (entries.size > maxEntries) {
            entries.sortByDescending { it.observedAtMs }
            while (entries.size > maxEntries) entries.removeAt(entries.lastIndex)
        }
        while (moveHistory.size > maxMoveHistory) moveHistory.removeAt(0)

        return SemanticRecordResult(
            updatedEntries = updated,
            mapPinCandidates = pinCandidates,
            moveEvents = newMoves,
            lowConfidenceObservations = lowConf,
        )
    }

    @Synchronized
    fun activeEntries(nowMs: Long, limit: Int = 16): List<SemanticObjectEntry> {
        pruneExpired(nowMs)
        return entries.sortedByDescending { it.observedAtMs }.take(limit)
    }

    @Synchronized
    fun recentChanges(limit: Int = 6): List<ObjectMoveEvent> =
        moveHistory.takeLast(limit).reversed()

    /** 按物品名查询当前位置与迁移历史（供“我耳机放哪了”等本地/云端快速回答）。 */
    @Synchronized
    fun describeObjectLocation(query: String, nowMs: Long): String? {
        pruneExpired(nowMs)
        val q = query.trim()
        if (q.isBlank()) return null
        val match = entries.firstOrNull {
            it.label.contains(q, ignoreCase = true) || q.contains(it.label, ignoreCase = true)
        } ?: return null
        val notePart = match.note?.let { "（$it）" } ?: ""
        return if (match.previousXM != null && match.previousYM != null && match.moveCount > 0) {
            "「${match.label}」之前在 (${"%.2f".format(match.previousXM)}, ${"%.2f".format(match.previousYM)})，最近挪到了地图 (${"%.2f".format(match.xM)}, ${"%.2f".format(match.yM)})$notePart。"
        } else {
            "「${match.label}」在地图 (${"%.2f".format(match.xM)}, ${"%.2f".format(match.yM)}) 附近$notePart。"
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        moveHistory.clear()
    }

    private fun pruneExpired(nowMs: Long) {
        entries.removeAll { it.isExpired(nowMs) }
    }

    private fun hypotDist(x1: Double, y1: Double, x2: Double, y2: Double): Double {
        val dx = x1 - x2
        val dy = y1 - y2
        return sqrt(dx * dx + dy * dy)
    }
}
