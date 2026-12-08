package dev.mibot.core.behavior

import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.OverlayAnchor
import dev.mibot.core.state.OverlayType
import dev.mibot.core.state.SymbolAnimation
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos
import kotlin.math.sin

/**
 * 阿瑟非语言萌音效枚举（WALL-E / R2-D2 风格电子拟声，由端侧合成器零延迟发声）。
 */
enum class RobotSoundEffect(val wireName: String) {
    CHIRP_HAPPY("chirp_happy"),
    CURIOUS_TILT("curious_tilt"),
    WECHAT_DING("wechat_ding"),
    SIGH_TIRED("sigh_tired"),
    PANIC_WOBBLE("panic_wobble"),
    GREET_TRILL("greet_trill"),
    THINK_HUM("think_hum"),
    SHY_PEEK("shy_peek"),
    PROUD_FANFARE("proud_fanfare"),
    WHISPER_BOOP("whisper_boop");

    companion object {
        fun parse(raw: String?): RobotSoundEffect? {
            val clean = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == clean || it.name.equals(clean, ignoreCase = true) }
        }
    }
}

/**
 * 表情共生矢量道具库（与眼睛视线、眨眼、呼吸、音乐节拍实时联动，60fps 矢量绘制）。
 */
enum class VectorPropType(val wireName: String) {
    ENVELOPE("envelope"),
    MAP_PIN("map_pin"),
    MAGNIFIER("magnifier"),
    RADAR_ARC("radar_arc"),
    MUSIC_NOTE("music_note"),
    LIGHTBULB("lightbulb"),
    QUESTION("question"),
    EXCLAMATION("exclamation"),
    ANGER_VEIN("anger_vein"),
    BLUSH("blush"),
    HEART("heart"),
    STAR("star"),
    MOON_ZZZ("moon_zzz"),
    LIGHTNING("lightning"),
    RAIN_DROP("rain_drop"),
    WATER_CUP("water_cup"),
    CAT_EARS("cat_ears"),
    CROWN("crown"),
    GLASSES("glasses");

    companion object {
        fun parse(raw: String?): VectorPropType? {
            val clean = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == clean || it.name.equals(clean, ignoreCase = true) }
        }
    }
}

enum class VectorPropAnchor {
    TOP_RIGHT,
    TOP_LEFT,
    CHEEKS,
    FRONT_EYE,
    ORBIT,
    CROWN;

    companion object {
        fun parse(raw: String?): VectorPropAnchor =
            runCatching { valueOf(raw?.trim()?.uppercase() ?: "") }.getOrDefault(TOP_RIGHT)
    }
}

enum class VectorPropMotion {
    FLOAT,
    BOUNCE,
    PULSE,
    ORBIT,
    GAZE_TRACK;

    companion object {
        fun parse(raw: String?): VectorPropMotion =
            runCatching { valueOf(raw?.trim()?.uppercase() ?: "") }.getOrDefault(FLOAT)
    }
}

/**
 * 绑定在表情或实时状态上的单个矢量互动道具。
 */
data class VectorPropSpec(
    val type: VectorPropType,
    val anchor: VectorPropAnchor = VectorPropAnchor.TOP_RIGHT,
    val motion: VectorPropMotion = VectorPropMotion.FLOAT,
    val scale: Double = 1.0,
    val colorHex: String? = null,
)

/** 归一化脸部坐标系点位（中心为 (0,0)，1.0 约等于 0.5U）。 */
data class VectorPoint(
    val x: Double,
    val y: Double,
)

/**
 * 允许云端大模型用极简矢量原语直接在阿瑟脸上“现画”配饰（如蝴蝶结、发夹、小角、墨镜等）。
 */
data class CustomVectorShape(
    val kind: String = "POLYLINE", // CIRCLE | LINE | POLYLINE
    val points: List<VectorPoint> = emptyList(),
    val radius: Double = 0.08,
    val strokeWidth: Double = 0.025,
    val filled: Boolean = false,
    val colorHex: String? = null,
)

/**
 * 单眼参数化几何定义（供模型自由组合新表情，所有字段自动限幅防止渲染越界）。
 */
data class CustomEyeParams(
    val shape: String = "OVAL",
    val widthRatio: Double = 1.0,
    val heightRatio: Double = 1.0,
    val cornerRadius: Double = 0.5,
    val upperLidCut: Double = 0.0,
    val upperLidDegrees: Double = 0.0,
    val lowerLidArch: Double = 0.0,
    val offsetX: Double = 0.0,
    val offsetY: Double = 0.0,
    val brightness: Double = 0.94,
    val highlight: Boolean = false,
) {
    fun toEyePoseSpec(): EyePoseSpec = EyePoseSpec(
        shape = runCatching { EyeShape.valueOf(shape.trim().uppercase()) }.getOrDefault(EyeShape.OVAL),
        widthRatio = widthRatio.takeIf { it.isFinite() }?.coerceIn(0.45, 1.35) ?: 1.0,
        heightRatio = heightRatio.takeIf { it.isFinite() }?.coerceIn(0.20, 1.35) ?: 1.0,
        cornerRadius = cornerRadius.takeIf { it.isFinite() }?.coerceIn(0.15, 0.50) ?: 0.5,
        upperLidCut = upperLidCut.takeIf { it.isFinite() }?.coerceIn(0.0, 0.55) ?: 0.0,
        upperLidDegrees = upperLidDegrees.takeIf { it.isFinite() }?.coerceIn(-25.0, 25.0) ?: 0.0,
        lowerLidArch = lowerLidArch.takeIf { it.isFinite() }?.coerceIn(0.0, 0.65) ?: 0.0,
        offsetX = offsetX.takeIf { it.isFinite() }?.coerceIn(-0.14, 0.14) ?: 0.0,
        offsetY = offsetY.takeIf { it.isFinite() }?.coerceIn(-0.12, 0.12) ?: 0.0,
        brightness = brightness.takeIf { it.isFinite() }?.coerceIn(0.55, 1.0) ?: 0.94,
        highlight = highlight,
    )
}

/**
 * 模型自创参数化表情（云端/本地模型均可创建、增量微调并落盘，60fps 原生渲染，自带矢量互动道具）。
 */
data class CustomFaceExpression(
    val id: String,
    val name: String,
    val description: String = "",
    val leftEye: CustomEyeParams = CustomEyeParams(),
    val rightEye: CustomEyeParams? = null,
    val headRollDegrees: Double = 0.0,
    val tint: String = "BASE",
    val mouthShape: String = "NONE",
    val mouthWidth: Double = 0.0,
    val mouthCurvature: Double = 0.0,
    val overlayType: String = "NONE",
    val overlayText: String = "",
    val soundEffect: String? = null,
    /** 与眼睛共生互动的矢量道具列表（如头顶灯泡、双颊腮红、追视信封、猫耳、皇冠）。 */
    val vectorProps: List<VectorPropSpec> = emptyList(),
    /** 大模型用极简原语现画的自定义矢量配饰。 */
    val customVectorShapes: List<CustomVectorShape> = emptyList(),
    /** 是否自动加入待机微动表情轮播池，让阿瑟待机越来越丰富。 */
    val useInIdle: Boolean = true,
    val createdAtMs: Long = 0L,
) {
    fun toFaceExpressionSpec(): FaceExpressionSpec {
        val left = leftEye.toEyePoseSpec()
        val right = rightEye?.toEyePoseSpec() ?: left
        val tintEnum = runCatching { FaceTint.valueOf(tint.trim().uppercase()) }.getOrDefault(FaceTint.BASE)
        val mouthEnum = runCatching { MouthShape.valueOf(mouthShape.trim().uppercase()) }.getOrDefault(MouthShape.NONE)
        val ovEnum = runCatching { OverlayType.valueOf(overlayType.trim().uppercase()) }.getOrDefault(OverlayType.NONE)
        return FaceExpressionSpec(
            number = 900,
            expression = FaceExpression.HAPPY_INTERACT,
            priority = FacePriority.P4,
            eyes = EyePairSpec(left = left, right = right),
            headRollDegrees = headRollDegrees.takeIf { it.isFinite() }?.coerceIn(-22.0, 22.0) ?: 0.0,
            tint = tintEnum,
            mouth = MouthPoseSpec(
                shape = mouthEnum,
                width = mouthWidth.takeIf { it.isFinite() }?.coerceIn(0.0, 0.22) ?: 0.0,
                curvature = mouthCurvature.takeIf { it.isFinite() }?.coerceIn(-0.05, 0.06) ?: 0.0,
            ),
            overlay = FaceOverlaySpec(
                type = ovEnum,
                anchor = OverlayAnchor.TOP_RIGHT,
                text = overlayText.trim().take(8),
                animation = SymbolAnimation.BREATHE,
            ),
            transitionMs = 220..340,
            hint = "custom:$id:$name",
        )
    }
}

/**
 * 自定义电子旋律单音节（供三联小剧场与合成器使用）。
 */
data class MelodyNote(
    val freqHz: Double,
    val endFreqHz: Double = freqHz,
    val durationMs: Int = 110,
    val gapAfterMs: Int = 25,
    val volume: Double = 0.26,
)

/**
 * 自创「表情 + 矢量道具 + 动作 + 旋律」三联小剧场（持久化，可语音触发或待机表演）。
 */
data class CustomEmbodiedShow(
    val id: String,
    val name: String,
    val description: String = "",
    val customExpressionId: String? = null,
    val builtInExpression: FaceExpression = FaceExpression.HAPPY_INTERACT,
    val vectorProps: List<VectorPropSpec> = emptyList(),
    /** 偏航角动作序列（严格限制在 ±90° 内，飞利浦云台仅支持水平偏航）。 */
    val gimbalYawsDeg: List<Double> = emptyList(),
    /** 可选底盘微动（cm，单步限幅 ±20cm，仅地面模式执行）。 */
    val moveStepsCm: List<Double> = emptyList(),
    /** 自定义多音节电子旋律（最多 12 个音符）。 */
    val melody: List<MelodyNote> = emptyList(),
    val speech: String? = null,
    val triggerPhrase: String? = null,
    val useInIdle: Boolean = true,
    val createdAtMs: Long = 0L,
)

data class TransientVectorPropBurst(
    val props: List<VectorPropSpec>,
    val expiresAtMs: Long,
)

/**
 * 运行时自定义表情与矢量互动道具注册表（供 [FaceAnimator] / [FaceCanvas] 60fps 零分配查表渲染）。
 */
object CustomExpressionRegistry {
    private val map = ConcurrentHashMap<String, FaceExpressionSpec>()
    private val rawMap = ConcurrentHashMap<String, CustomFaceExpression>()
    @Volatile
    private var lastActiveCustomId: String? = null
    @Volatile
    private var transientBurst: TransientVectorPropBurst? = null

    fun syncAll(expressions: List<CustomFaceExpression>) {
        map.clear()
        rawMap.clear()
        for (expr in expressions) {
            val key = expr.id.trim().lowercase()
            if (key.isNotBlank()) {
                rawMap[key] = expr
                map[key] = expr.toFaceExpressionSpec()
            }
        }
        if (lastActiveCustomId != null && !rawMap.containsKey(lastActiveCustomId)) {
            lastActiveCustomId = rawMap.values.maxByOrNull { it.createdAtMs }?.id
        }
    }

    fun register(expr: CustomFaceExpression) {
        val key = expr.id.trim().lowercase()
        if (key.isBlank()) return
        rawMap[key] = expr
        map[key] = expr.toFaceExpressionSpec()
        lastActiveCustomId = key
    }

    fun unregister(id: String) {
        val key = id.trim().lowercase()
        rawMap.remove(key)
        map.remove(key)
        if (lastActiveCustomId == key) {
            lastActiveCustomId = rawMap.values.maxByOrNull { it.createdAtMs }?.id
        }
    }

    fun resolve(id: String?): FaceExpressionSpec? {
        val key = id?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return map[key]
    }

    fun resolveRaw(id: String?): CustomFaceExpression? {
        val key = id?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return rawMap[key]
    }

    fun markActive(id: String?) {
        val key = id?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return
        if (rawMap.containsKey(key)) lastActiveCustomId = key
    }

    fun lastActiveExpression(): CustomFaceExpression? {
        val key = lastActiveCustomId
        return (if (key != null) rawMap[key] else null) ?: rawMap.values.maxByOrNull { it.createdAtMs }
    }

    /** 触发一组短时活体矢量道具（如收到微信飞入信封、标到地图物品弹出定位针、检测到音乐飘音符）。 */
    fun emitTransientProps(props: List<VectorPropSpec>, durationMs: Long = 5_000L, nowMs: Long = System.currentTimeMillis()) {
        if (props.isEmpty()) return
        transientBurst = TransientVectorPropBurst(
            props = props.take(6),
            expiresAtMs = nowMs + durationMs.coerceIn(1_000L, 30_000L),
        )
    }

    fun clearTransientProps() {
        transientBurst = null
    }

    /** 合并当前自定义表情自带道具与未过期的实时状态道具。 */
    fun activeVectorProps(customExpressionId: String?, nowMs: Long = System.currentTimeMillis()): List<VectorPropSpec> {
        val fromExpr = resolveRaw(customExpressionId)?.vectorProps.orEmpty()
        val burst = transientBurst?.takeIf { nowMs <= it.expiresAtMs }?.props.orEmpty()
        if (fromExpr.isEmpty()) return burst
        if (burst.isEmpty()) return fromExpr
        return (fromExpr + burst).take(8)
    }

    fun activeCustomShapes(customExpressionId: String?): List<CustomVectorShape> =
        resolveRaw(customExpressionId)?.customVectorShapes.orEmpty()

    /**
     * 若当前存在带 [VectorPropMotion.GAZE_TRACK] 的活体道具，计算双眼视线应追随的归一化偏移 (dx, dy)。
     */
    fun gazeAttractionForProps(props: List<VectorPropSpec>, elapsedSec: Float): Pair<Float, Float>? {
        val tracked = props.firstOrNull { it.motion == VectorPropMotion.GAZE_TRACK } ?: return null
        val angle = elapsedSec * 1.4f
        return when (tracked.anchor) {
            VectorPropAnchor.TOP_RIGHT -> Pair(0.08f + 0.02f * cos(angle), -0.06f + 0.015f * sin(angle))
            VectorPropAnchor.TOP_LEFT -> Pair(-0.08f + 0.02f * cos(angle), -0.06f + 0.015f * sin(angle))
            VectorPropAnchor.ORBIT -> Pair(0.09f * cos(angle), -0.05f * sin(angle))
            VectorPropAnchor.CROWN -> Pair(0.02f * sin(angle), -0.07f)
            else -> Pair(0.06f * sin(angle), -0.04f)
        }
    }

    fun idleExpressionIds(): List<String> =
        rawMap.values.filter { it.useInIdle }.map { it.id }

    fun all(): List<CustomFaceExpression> = rawMap.values.toList()
}
