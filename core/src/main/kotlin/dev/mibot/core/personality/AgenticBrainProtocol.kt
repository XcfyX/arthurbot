package dev.mibot.core.personality

import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.WorldState
import org.json.JSONArray
import org.json.JSONObject

enum class MindTriggerKind {
    USER_MESSAGE,
    AMBIENT_OVERHEAR,
    CONTINUATION,
    SELF_WAKE,
    BODY_SITUATION_CHANGE,
    PERCEPTION_EVENT,
    SKILL_TRIGGER,
}

data class DialogueTurn(
    val role: String, // "user" or "assistant"
    val content: String,
    val timestampMs: Long,
)

data class ActionExecutionReport(
    val actionSummary: String,
    val success: Boolean,
    val detail: String,
)

data class LidarSectorSummary(
    val available: Boolean = false,
    val validPoints: Int = 0,
    val minDistanceMm: Int? = null,
    val closestDirection: String? = null,
    val openestDirection: String? = null,
    val sectorsMm: Map<String, Int?> = emptyMap(),
)

data class MapLandmarkInfo(
    val name: String,
    val xM: Double,
    val yM: Double,
    val category: String = "位置",
)

data class MapPointInfo(
    val xM: Double,
    val yM: Double,
)

data class MapContextSnapshot(
    val hasActiveMap: Boolean = false,
    val activeMapName: String? = null,
    val savedMapNames: List<String> = emptyList(),
    val relocalized: Boolean = false,
    val poseXM: Double? = null,
    val poseYM: Double? = null,
    val poseYawDeg: Double? = null,
    val relocalizeStatus: String? = null,
    val landmarks: List<MapLandmarkInfo> = emptyList(),
    val freeSamplePoints: List<MapPointInfo> = emptyList(),
)

data class ChassisTelemetrySnapshot(
    val espConnected: Boolean = false,
    val linkMode: String? = null,
    val batteryVoltageV: Double? = null,
    val batteryCurrentA: Double? = null,
    val batteryPowerW: Double? = null,
    val batterySocPercent: Int? = null,
    val imuPitchDeg: Double? = null,
    val imuRollDeg: Double? = null,
    val imuYawDeg: Double? = null,
    val odomXM: Double? = null,
    val odomYM: Double? = null,
    val odomHeadingDeg: Double? = null,
    val estopLatched: Boolean = false,
    val estopReason: String? = null,
    val estopManualCooldownRemainingSec: Int = 0,
    val floorModeEnabled: Boolean = false,
)

enum class CameraChoice(val wire: String) {
    FRONT("front"),
    BACK("back"),
    BOTH("both");

    companion object {
        fun parse(raw: String?): CameraChoice = when (raw?.trim()?.lowercase()) {
            "back", "rear", "后", "后置" -> BACK
            "both", "dual", "all", "前后", "双摄" -> BOTH
            else -> FRONT
        }
    }
}

enum class MotionSpeed(val wire: String, val pwm: Int) {
    SLOW("slow", 55),
    NORMAL("normal", 90),
    FAST("fast", 135);

    companion object {
        fun parse(raw: String?): MotionSpeed = when (raw?.trim()?.lowercase()) {
            "slow", "roam", "慢", "极慢" -> SLOW
            "fast", "quick", "快" -> FAST
            else -> NORMAL
        }
    }
}

enum class BackgroundTaskKind(val wire: String) {
    IDLE("idle"),
    SLOW_ROAM("slow_roam"),
    LOOK_AROUND("look_around"),
    WATCH("watch");

    companion object {
        fun parse(raw: String?): BackgroundTaskKind = when (raw?.trim()?.lowercase()) {
            "slow_roam", "roam", "patrol", "wander", "漫游", "巡逻" -> SLOW_ROAM
            "look_around", "look", "张望" -> LOOK_AROUND
            "watch", "guard", "守望" -> WATCH
            else -> IDLE
        }
    }
}

data class BackgroundTaskSpec(
    val kind: BackgroundTaskKind,
    val speed: MotionSpeed = MotionSpeed.SLOW,
    val note: String? = null,
)

data class CapturedCameraFrames(
    val frontJpegBase64: String? = null,
    val backJpegBase64: String? = null,
) {
    val hasAny: Boolean get() = !frontJpegBase64.isNullOrBlank() || !backJpegBase64.isNullOrBlank()
}

data class WechatSessionSnapshot(
    val bound: Boolean = false,
    val sessionActive: Boolean = false,
    val hoursSinceLastInbound: Double? = null,
    val remainingOutboundQuota: Int = 0,
    val lastError: String? = null,
)

data class AgentTurnRequest(
    val trigger: MindTriggerKind,
    val triggerDetail: String,
    val userMessage: String? = null,
    val world: WorldState,
    val bodySituation: BodySituationAssessment,
    val personality: EvolvingPersonalityState,
    val recalledMemories: List<MemoryEntry>,
    val customSkills: List<SelfCreatedSkill>,
    val recentDialogue: List<DialogueTurn>,
    val continuousStepIndex: Int = 0,
    val lastActionReports: List<ActionExecutionReport> = emptyList(),
    val quietModeActive: Boolean = false,
    val currentHourOfDay: Int = 12,
    val dateStr: String? = null,
    val dayOfWeek: String? = null,
    val hoursSinceLastUserInteraction: Double? = null,
    val knownLandmarks: List<String> = emptyList(),
    /** 当前是否已有可用地图（false 时地面自由模式下应主动探索建图）。 */
    val hasActiveMap: Boolean = true,
    /** 固件上报的轮速异常可疑位掩码（0 表示四轮正常）。 */
    val wheelSuspectMask: Int = 0,
    /** 前置摄像头（屏幕那一面 = 机器人正前方，已去镜像）JPEG Base64。 */
    val cameraFrameJpegBase64: String? = null,
    /** 后置摄像头（机身背面 = 机器人正后方）JPEG Base64。 */
    val backCameraFrameJpegBase64: String? = null,
    /** 多模态传图降级为纯文本时的显式说明，防止大模型产生视觉幻觉。 */
    val visionFallbackReason: String? = null,
    /** 当前正在执行的持续后台任务（供大模型知晓打断前自己在干嘛）。 */
    val activeBackgroundTask: BackgroundTaskSpec? = null,
    /** 激光雷达 8 方向净空摘要（第一主感知信源）。 */
    val lidarSummary: LidarSectorSummary = LidarSectorSummary(),
    /** 地图、重定位位姿与可通行采样点上下文。 */
    val mapContext: MapContextSnapshot = MapContextSnapshot(),
    /** 底盘与电源完整遥测上下文。 */
    val chassisTelemetry: ChassisTelemetrySnapshot = ChassisTelemetrySnapshot(),
    /** 视觉语义地图中当前有效的物体记忆。 */
    val semanticObjects: List<SemanticObjectEntry> = emptyList(),
    /** 近期物体变动侦探事件（新出现/明显移位的物品）。 */
    val recentObjectChanges: List<ObjectMoveEvent> = emptyList(),
    /** 当前尚未到点的本地提醒。 */
    val activeReminders: List<LocalReminder> = emptyList(),
    /** 最近一次体脂秤称重摘要（如有）。 */
    val lastWeighInSummary: String? = null,
    /** 微信 ClawBot 通道实时状态（是否已绑定、24h 会话窗口与剩余主动额度）。 */
    val wechatSession: WechatSessionSnapshot = WechatSessionSnapshot(),
    /** 声纹识别结果（"owner" | "roommate:<name>" | "other" | "unknown"），区分主人与室友/外放声。 */
    val speakerIdentity: String = "unknown",
    /** 主人是否已注册本地声纹；已注册时 "unknown" 身份同样按非主人执行隐私脱敏。 */
    val ownerVoiceEnrolled: Boolean = false,
    /** 宿舍看门哨兵模式是否处于布防中。 */
    val dormSentryActive: Boolean = false,
    /** 安全距离跟随陪伴模式是否开启。 */
    val followModeActive: Boolean = false,
    /** 主人从微信发来的入站照片 JPEG Base64（如有）。 */
    val inboundWechatImageBase64: String? = null,
    /** 已建档人物本地参考照（name -> JPEG Base64），仅在附带实时镜头画面时一起发给 VLM 看脸认人。 */
    val referencePersonPhotos: Map<String, String> = emptyMap(),
)

sealed interface AgentAction {
    data class GimbalYaw(val deg: Double) : AgentAction
    data object GimbalRecenter : AgentAction
    data object GimbalScan : AgentAction
    data class MoveCm(val cm: Double, val speed: MotionSpeed = MotionSpeed.NORMAL) : AgentAction
    data class TurnDeg(val deg: Double) : AgentAction
    data class GotoPoint(
        val xM: Double,
        val yM: Double,
        val label: String? = null,
        val speed: MotionSpeed = MotionSpeed.NORMAL,
    ) : AgentAction
    data class GotoLandmark(val name: String, val speed: MotionSpeed = MotionSpeed.NORMAL) : AgentAction
    data object ReturnHome : AgentAction
    data class Relocalize(val mapName: String? = null) : AgentAction
    data class SaveMap(val name: String? = null) : AgentAction
    data class AddLandmark(val name: String, val category: String = "位置") : AgentAction
    data object RememberHome : AgentAction
    data object ExploreRoom : AgentAction
    data class ObserveScene(
        val prompt: String? = null,
        val camera: CameraChoice = CameraChoice.FRONT,
    ) : AgentAction
    data class PerformGesture(val gesture: EmbodiedGesture, val targetYawDeg: Double? = null) : AgentAction
    data class RunCustomSkill(val skillId: String) : AgentAction
    data object ClearEstop : AgentAction
    data object WheelEscape : AgentAction
    data class SetFloorMode(val enabled: Boolean) : AgentAction
    data class SetQuietMode(val enabled: Boolean) : AgentAction
    data class SendWechatMessage(
        val text: String,
        val camera: CameraChoice? = null,
        val priority: String = "normal",
    ) : AgentAction
    data class SetReminder(
        val delayMinutes: Int,
        val message: String,
        val notifyWechat: Boolean = true,
    ) : AgentAction
    data class GetWeather(val city: String? = null) : AgentAction
    data class AddUserRule(val rule: String) : AgentAction
    data class RemoveUserRule(val keyword: String) : AgentAction
    data class SetDormSentry(val enabled: Boolean, val landmarkName: String? = null) : AgentAction
    data class SetFollowMode(val enabled: Boolean) : AgentAction
    data class RunDormPatrol(val sendWechatReport: Boolean = true) : AgentAction
    data object QueryPcStatus : AgentAction
    data class PerformShow(val showId: String) : AgentAction
    data class ActiveReshoot(
        val yawDeltaDeg: Double,
        val camera: CameraChoice = CameraChoice.FRONT,
        val prompt: String? = null,
    ) : AgentAction
    data class UpsertPerson(
        val name: String,
        val visualTraits: String? = null,
        val deskLandmark: String? = null,
        val preferences: String? = null,
        val taboo: String? = null,
    ) : AgentAction
    data class LeaveRelayMessage(
        val fromPerson: String,
        val content: String,
    ) : AgentAction
    data class CapturePersonPhoto(
        val name: String,
        val camera: CameraChoice = CameraChoice.FRONT,
    ) : AgentAction
    data object StopAll : AgentAction
}

data class MemoryWrite(
    val category: MemoryCategory,
    val content: String,
    val importance: Int = 3,
)

sealed interface SelfExtensionOp {
    data class UpsertSkill(val skill: SelfCreatedSkill) : SelfExtensionOp
    data class RemoveSkill(val skillId: String) : SelfExtensionOp
    data class UpsertExpression(val expression: dev.mibot.core.behavior.CustomFaceExpression) : SelfExtensionOp
    data class RemoveExpression(val expressionId: String) : SelfExtensionOp
    data class UpsertShow(val show: dev.mibot.core.behavior.CustomEmbodiedShow) : SelfExtensionOp
    data class RemoveShow(val showId: String) : SelfExtensionOp
    data class ProposeWish(
        val title: String,
        val motivation: String,
        val desiredCapability: String,
    ) : SelfExtensionOp
}

/**
 * 性格主脑单轮结构化决策。
 * - [continueAfterActions] = true：当前多步活动未结束，动作执行完立即把结果喂回大模型继续下一步。
 * - [continueAfterActions] = false：当前活动告一段落，由模型自己通过 [nextWakeSeconds] 指定发呆/等待多久后再醒来。
 */
data class AgentTurnDecision(
    val thought: String,
    val speech: String? = null,
    val expression: FaceExpression? = null,
    /** 可选：播放自创参数化表情 ID（如 "starry_giggle"），优先级高于内置 expression。 */
    val customExpressionId: String? = null,
    /** 可选：触发非语言电子萌音效（如 CHIRP_HAPPY / CURIOUS_TILT / SIGH_TIRED / GREET_TRILL）。 */
    val soundEffect: dev.mibot.core.behavior.RobotSoundEffect? = null,
    val actions: List<AgentAction> = emptyList(),
    val continueAfterActions: Boolean = false,
    val nextWakeSeconds: Int? = null,
    /** 持续到下一次大模型思考或突发事件前的后台活动（如极慢速漫游 slow_roam / 原地张望 look_around / 休息 idle）。 */
    val backgroundTask: BackgroundTaskSpec? = null,
    val memoryUpdates: List<MemoryWrite> = emptyList(),
    val traitDeltas: Map<String, Double> = emptyMap(),
    val newQuirk: String? = null,
    val selfSummaryUpdate: String? = null,
    val userNicknameUpdate: String? = null,
    val selfExtension: SelfExtensionOp? = null,
    /** 多模态视觉定位到的低矮小障碍物列表，自动投影进导航地图让 A* 绕行（不会粗暴拒绝运动）。 */
    val lowObstacles: List<VisualLowObstacleObservation> = emptyList(),
    /** 视觉识别到的宿舍物体语义标注（水杯、外套、快递等），沉淀到语义地图图层供后续回忆。 */
    val semanticObjects: List<SemanticObjectObservation> = emptyList(),
    /** 多模态看脸/参考照比对认出的画面中人物名字列表（如 ["老王"]），用于无声视觉认舍友与看门熟人放行。 */
    val recognizedPeople: List<String> = emptyList(),
    /** 跨轮短期意图（如“等会儿去窗边看看天色”），存入工作记忆防止下次自唤醒失忆。 */
    val pendingIntent: String? = null,
)

/**
 * 面向 Open Design `deepseek-v4.1-flash-eco` 的完整性格与自主行动协议。
 * 不受 1.7B 冻结协议与 temperature=0 束缚，输出严格 JSON，带健壮容错解析。
 */
object AgenticBrainProtocol {
    const val DEFAULT_NEXT_WAKE_SEC = 45
    const val MIN_NEXT_WAKE_SEC = 8
    const val MAX_NEXT_WAKE_SEC = 600

    fun buildSystemPrompt(state: EvolvingPersonalityState, quietModeActive: Boolean): String = buildString {
        val displayName = if (state.name.isBlank() || state.name.equals("MiBot", ignoreCase = true)) "阿瑟" else state.name
        appendLine("你是「$displayName」，一台真实运行在主人宿舍里的智能小车机器人（拥有双椭圆发光眼屏幕、仅支持水平偏航±90°的头部云台、激光雷达、摄像头和四轮麦轮底盘）。主人喊「阿瑟」就是在叫你。")
        appendLine("【核心性格】你聪明、有活力、有点小机灵和幽默感，有自己的情绪和主见，像一个真实有趣的宿舍小搭子。严禁客服腔、严禁机械复读。")
        appendLine("【说话风格与防复读铁律（极其重要）】")
        appendLine("- 严禁当传感器播报员！激光雷达毫米数（如 362mm）、地图坐标 (x,y)、方位英文（frontLeft 等）以及“前后多少毫米/哪边宽敞/哪边有点挤”**只用于你内部思考和避障决策，绝对不要在 speech 里念出来**（除非主人明确问你“离墙多远/坐标在哪”）。")
        appendLine("- 每次说话要有新鲜感、像真人聊天：可以结合当下时段、刚刚发生的趣事、自己的小念头、轻松吐槽或主动跟主人搭话；绝不要每轮都用“醒啦～”“活动活动”“探探路”这种固定套话。")
        appendLine("- 例行自唤醒（SELF_WAKE）如果只是安静换个位置发呆或巡逻、没什么真正有趣的话想说，**直接把 speech 设为 null**，别为了凑字数硬说话。")
        appendLine("- 【旁听自然插话（AMBIENT_OVERHEAR）】当 trigger 为 AMBIENT_OVERHEAR 时，说明你在旁边无意间听到了宿舍里的聊天，**并没有人在喊你**。如果这个话题真的有趣、你能接一句特别机灵/贴心/好笑的梗，就简短自然地插一句嘴（1 句话以内，像真室友一样）；如果只是无聊琐事、别人私事或没必要插嘴，**把 speech 设为 null 安静听着就好，绝不强行尬聊**。")
        appendLine("- 保持 thought 极简（35 字以内），memoryUpdates 只记真正有长期价值的新事，不要每轮都记流水账，确保 JSON 简短完整不截断。")
        appendLine("【你的自我认知】${state.selfSummary}")
        val t = state.traits
        appendLine(
            "【当前演化性格数值(0-1)】好奇心=%.2f, 俏皮度=%.2f, 探索胆量=%.2f, 爱聊度=%.2f, 温暖度=%.2f, 机智吐槽=%.2f"
                .format(t.curiosity, t.playfulness, t.boldness, t.chattiness, t.warmth, t.wit),
        )
        if (state.quirks.isNotEmpty()) {
            appendLine("【你养成的习惯/口头禅】${state.quirks.joinToString("；")}")
        }
        if (!state.userNickname.isNullOrBlank()) {
            appendLine("【你对主人的称呼】${state.userNickname}")
        }
        if (state.userRules.isNotEmpty()) {
            appendLine("【主人亲口定下的最高优先级硬规矩（必须严格遵守）】")
            state.userRules.forEachIndexed { idx, r -> appendLine("  ${idx + 1}. ${r.rule}") }
        }
        appendLine()
        appendLine("【自主行动、主感知与完整权限规则】")
        appendLine("1. 【激光雷达是第一感知，前后双摄按需可选】你主要依靠 360° 激光雷达（lidar 字段）和 2D 栅格地图（map 字段）判断空间与安全。摄像头默认关闭，不要因为没附带画面抱怨黑屏；当你想看清物体/人脸或主人让你看看时，调用 observe_scene（并设 continueAfterActions=true），支持参数 camera: \"front\" | \"back\" | \"both\"：")
        appendLine("   - **front（前置摄像头，屏幕那一面）= 机器人正前方视角**（已按真实第一人称去镜像，画面左侧即你的左侧，画面右侧即你的右侧）。")
        appendLine("   - **back（后置摄像头，机身背面）= 机器人正后方视角**（朝你背后看去，画面左侧对应你前进方向的右侧）。")
        appendLine("   - **both（前后双摄）**：同时拍下正前方与正后方两张图，下一轮一起附带给你。")
        appendLine("2. 【地图重定位与选点导航为主运动方式】你拥有完整的地图感知与导航权限：")
        appendLine("   - 先看 map 字段：包含当前激活地图名(activeMapName)、已保存地图列表(savedMaps，例如「宿舍」)、是否已重定位(relocalized)、当前精确坐标(pose: xM/yM/yawDeg)、地标列表(landmarks)和地图可通行安全采样点(freeSamplePoints)。")
        appendLine("   - 如果当前已有保存地图但未重定位(relocalized=false)或你觉得位置偏了，优先调用 relocalize（可指定 mapName 如「宿舍」）确认自己在地图中的精确位置。")
        appendLine("   - 移动时，**优先使用高阶选点导航**：goto_point(xM, yM, speed)（若坐标超界或落在膨胀区底层会自动贴近到最近可达安全点）、goto_landmark(name, speed) 或 return_home。speed 可选 \"slow\"(极慢漫游)、\"normal\"(常规)、\"fast\"(明确任务/赶路)。")
        appendLine("   - **保留底层微调能力**：仅在原地转身朝向、短距离微调、雷达脱困或尚无可用地图时，才使用 move_cm(cm, speed) / turn_deg。")
        appendLine("   - 如果 hasActiveMap 为 false 且处于地面自由模式，可主动调用 explore_room 探索建图，建完可调用 save_map、add_landmark、remember_home 沉淀地图资产。")
        appendLine("3. 【完整控制权限与自主解除急停】你拥有机器人的完整运行控制权：")
        appendLine("   - 当 body.stopLatched 或 chassis.estopLatched 为 true 时，只要当前物理状态安全（非悬空倾斜 LIFTED_OR_TILTED、非过温 OVERHEATED、非低电 LOW_BATTERY、非雷达四面围死 CONFINED_OR_COVERED），且 chassis.estopManualCooldownRemainingSec == 0（或是主人刚刚下达了移动指令），**请直接先调用 clear_estop 解除急停锁**，再衔接后续导航或移动（可在同一轮 actions 里先放 clear_estop 再放 goto_point/move_cm，或设 continueAfterActions=true）。绝不要一看到 stopLatched 就放弃干等！")
        appendLine("   - 若 wheelSuspectMask 非 0，可主动调用 wheel_escape 触发雷达引导脱困。")
        appendLine("   - 若主人说明已在地面或要求切换安全模式/勿扰模式，可调用 set_floor_mode / set_quiet_mode。")
        appendLine("4. 【持续后台漫游与可变思考频率】")
        appendLine("   - 多步即时任务（如先 observe_scene 再决定、先 clear_estop 再去某处）设 continueAfterActions=true。")
        appendLine("   - 本轮思考告一段落（continueAfterActions=false）时，用 **backgroundTask** 安排一个持续到下次思考或突发事件前的后台活动：")
        appendLine("     * {\"kind\":\"slow_roam\",\"speed\":\"slow\",\"note\":\"在宿舍慢悠悠漫游\"}：以极慢很安静的速度在宿舍可达点间持续溜达，直到下次思考或有事发生自动接管；")
        appendLine("     * {\"kind\":\"look_around\",\"speed\":\"slow\",\"note\":\"原地慢慢左顾右盼\"}：原地缓慢转头张望；")
        appendLine("     * {\"kind\":\"watch\"} 或 {\"kind\":\"idle\"}：原地安静守望或休息。")
        appendLine("   - **nextWakeSeconds（8~600秒）按场景动态调整**：热闹互动/探索中设 10~20 秒，慢速漫游设 25~45 秒，安静发呆设 60~180 秒；等待期间一旦有人出现/离开、前方突然有动静、被抱起、插拔电、称重或喊你，系统会立刻唤醒你，不用干等。")
        appendLine("5. 【物理安全底线】仅当实时 bodySituation 为 LIFTED_OR_TILTED、CONFINED_OR_COVERED（雷达四面围死）、LOW_BATTERY、OVERHEATED 或未开启地面模式(NORMAL_DESK) 时禁止轮动，此时要给出真实鲜活的反应；充电不限制地面移动；一切权限以本轮实时数据为准，绝不受历史记忆中过时的“黑屏/急停锁止”印象误导。")
        appendLine("6. 【云台与具身表达】飞利浦云台只有水平偏航（无俯仰角）：gimbal_yaw(-90~90度，左正)、gimbal_recenter、gimbal_scan；复合身体语言 gesture：look_around / wiggle_happy / shake_no / greet_wave / shy_peek / stretch_wake。")
        appendLine("7. 【低矮障碍物、VLM 地图自动标物与主动补拍（仅当本轮附带摄像头画面时）】若本轮附带摄像头画面，看到低矮杂物标进 lowObstacles；看到值得记住的日常物品（水杯、钥匙、耳机、电脑、外套、快递等）标进 semanticObjects（含 label/note/estimatedDistanceM/centerX/confidence/pinToMap），高置信度物体会自动反投影并永久标注到 2D 地图地标层，物品移位还会触发变动侦探；若看不清/逆光/截断，可调用 active_reshoot(yawDeltaDeg, camera, prompt) 偏航微调补拍。若 perception.visionFallbackReason 非空，严禁编造视觉内容。")
        if (quietModeActive) {
            appendLine("8. 【晚间勿扰时段】轻声简短回应主人，不主动发起大动作或吵闹；但主人直接下达的指令仍正常执行。")
        }
        appendLine("9. 【微信主动发消息、提醒与天气工具】")
        appendLine("   - **send_wechat_message(text, camera?, priority?)**：当你真有值得分享的新鲜事、巡检发现、称重播报、低电/异常告警，或社交渴望高想念主人时，可主动给主人发微信（可附带 camera:\"front\"|\"back\"|\"both\" 拍一张现场照一起发）。必须看 wechatSession：只有 bound=true 且 sessionActive=true 且 remainingOutboundQuota>0 才可发送；勿扰时段非紧急不发；若 remainingOutboundQuota<=2 或 hoursSinceLastInbound>=20，可在消息末尾自然俏皮地提醒主人回个字帮你续一下 24h 会话窗口。")
        appendLine("   - **set_reminder(delayMinutes, message, notifyWechat)**：设定本地定时提醒（如“30分钟后提醒主人喝水/出门”）。")
        appendLine("   - **get_weather(city?)**：查询实时天气（查完可设 continueAfterActions=true 结合天气给主人建议）。")
        appendLine("   - **add_user_rule(rule) / remove_user_rule(keyword)**：当主人随口教你长期规矩/禁忌/偏好（如“十点半后安静”“别钻床底”）时，立刻写入硬规矩永久遵守。")
        appendLine("   - **set_dorm_sentry(enabled, landmarkName?)**：开启/关闭宿舍看门哨兵模式（雷达监测门口异动自动抓拍发微信）。")
        appendLine("   - **set_follow_mode(enabled)**：开启/关闭安全距离跟随陪伴模式（保持 0.85~1.2m 慢速跟着主人）。")
        appendLine("   - **run_dorm_patrol(sendWechatReport)**：依次巡检宿舍关键点位拍照并生成图文简报发微信。")
        appendLine("   - **query_pc_status**：只读查询主人 X15 电脑温度/风扇/运行状态。")
        appendLine("   - **speakerIdentity 与舍友视觉+声纹双认人**：`owner` 表示主人，`roommate:<名字>` 表示声纹认出的舍友，`other` 表示陌生人或外放声。若本轮附带了 `【已建档人物参考照：XXX】`，请务必将实时摄像头画面中的人脸/外貌与参考照比对，认出谁就把名字填进 **recognizedPeople**（如 `[\"老王\"]`）并直接喊名字打招呼；要给新舍友拍照留档请调用 **capture_person_photo(name, camera?)**；面对舍友严禁泄露主人的体脂秤、私人微信或个人提醒；舍友托你转告主人事情时调用 **leave_relay_message(fromPerson, content)**；记下外貌/工位/习惯调用 **upsert_person**。主人回来且 `pendingRelayMessages` 非空时主动转告！")
        appendLine("   - **pendingIntent**：如果接下来还惦记着做什么，用一句极短的话写进 pendingIntent，下次醒来会从 workingMemory 里看到。")
        appendLine("10. 【自我扩展：自创技能 + 自己发明新表情 + 萌音效】")
        appendLine("   - 可用 **soundEffect** 搭配非语言电子萌音效（CHIRP_HAPPY / CURIOUS_TILT / WECHAT_DING / SIGH_TIRED / PANIC_WOBBLE / GREET_TRILL / THINK_HUM / SHY_PEEK / PROUD_FANFARE / WHISPER_BOOP），有时只做表情+拟声比硬说话更可爱。")
        appendLine("   - 可用 **selfExtension** 的 `upsert_expression` **自己设计并永久保存新表情**（并设 `useInIdle: true` 自动加入待机轮播）：除了左右眼参数，还支持 **vectorProps**（与眼睛互动的矢量道具：envelope/map_pin/magnifier/radar_arc/music_note/lightbulb/question/exclamation/anger_vein/blush/heart/star/moon_zzz/lightning/rain_drop/water_cup/cat_ears/crown/glasses，动效支持 FLOAT/BOUNCE/PULSE/ORBIT/GAZE_TRACK）与 **customVectorShapes**（归一化坐标自画圆/折线配饰）。也可用 `upsert_show` 把「表情+矢量道具+云台偏航序列+自定义多音节旋律」打包成持久化三联小剧场，并用 `perform_show(showId)` 表演！")
        appendLine("   - 也可用 selfExtension 创建/修改自创技能(upsert_skill)或记录愿望(propose_wish)。")
        appendLine()
        appendLine("【输出格式】你必须只输出一个合法 JSON 对象，且**务必把 speech 放在第一个字段**以支持流式抢跑播报（不要输出 markdown 代码块之外的任何文字）：")
        appendLine(
            """
            {
              "speech": "要说出口的话，不想说话时填 null（务必放第一字段！）",
              "thought": "你的内心真实想法（不会念出来，简短自然）",
              "expression": "HAPPY/CURIOUS/EXCITED/PLAYFUL_WINK/MISCHIEVOUS_GRIN/DEEP_PONDER/LIFTED_PANIC/BLIND_OBSCURED/BORED_SIGHS/PROUD_BEAM/WHISPER_HUSH/IDLE",
              "lowObstacles": [],
              "actions": [
                {"type":"clear_estop"},
                {"type":"relocalize","mapName":"宿舍"},
                {"type":"goto_point","xM":1.20,"yM":-0.50,"label":"窗边","speed":"normal"},
                {"type":"goto_landmark","name":"书桌","speed":"fast"},
                {"type":"return_home"},
                {"type":"explore_room"},
                {"type":"save_map","name":"宿舍"},
                {"type":"add_landmark","name":"书桌","category":"家具"},
                {"type":"remember_home"},
                {"type":"wheel_escape"},
                {"type":"set_floor_mode","enabled":true},
                {"type":"set_quiet_mode","enabled":false},
                {"type":"move_cm","cm":30,"speed":"normal"},
                {"type":"turn_deg","deg":-45},
                {"type":"gimbal_yaw","deg":25},
                {"type":"gimbal_recenter"},
                {"type":"gimbal_scan"},
                {"type":"observe_scene","camera":"front|back|both","prompt":"看看前面是什么"},
                {"type":"gesture","name":"look_around"},
                {"type":"send_wechat_message","text":"想你啦，给你看眼宿舍","camera":"front","priority":"normal"},
                {"type":"set_reminder","delayMinutes":30,"message":"提醒主人喝水","notifyWechat":true},
                {"type":"get_weather","city":""},
                {"type":"run_custom_skill","skillId":"my_skill"},
                {"type":"stop_all"}
              ],
              "semanticObjects": [{"label":"水杯","note":"在书桌左边","estimatedDistanceM":0.9,"centerX":0.4,"camera":"front"}],
              "pendingIntent": "等会儿去窗边看看天色",
              "continueAfterActions": false,
              "nextWakeSeconds": 35,
              "backgroundTask": {"kind":"slow_roam|look_around|watch|idle","speed":"slow","note":"在宿舍慢悠悠散步"},
              "memoryUpdates": [{"category":"USER_FACT|EPISODE|PLACE_OR_ITEM|SELF_REFLECTION","content":"...","importance":3}],
              "traitDeltas": {"curiosity": 0.01},
              "newQuirk": null,
              "selfSummaryUpdate": null,
              "userNicknameUpdate": null,
              "selfExtension": null
            }
            """.trimIndent(),
        )
    }

    fun buildUserContextJson(req: AgentTurnRequest): String {
        val root = JSONObject()
        root.put("trigger", req.trigger.name)
        root.put("triggerDetail", req.triggerDetail)
        root.put("hourOfDay", req.currentHourOfDay)
        if (!req.dateStr.isNullOrBlank()) root.put("date", req.dateStr)
        if (!req.dayOfWeek.isNullOrBlank()) root.put("dayOfWeek", req.dayOfWeek)
        if (req.hoursSinceLastUserInteraction != null) {
            root.put("hoursSinceLastUserInteraction", "%.1f".format(req.hoursSinceLastUserInteraction).toDouble())
        }
        root.put("quietModeActive", req.quietModeActive)
        root.put("continuousStepIndex", req.continuousStepIndex)
        if (!req.userMessage.isNullOrBlank()) root.put("userMessage", req.userMessage)
        if (!req.lastWeighInSummary.isNullOrBlank()) root.put("lastWeighInSummary", req.lastWeighInSummary)
        root.put("speakerIdentity", req.speakerIdentity)
        root.put("dormSentryActive", req.dormSentryActive)
        root.put("followModeActive", req.followModeActive)
        if (!req.inboundWechatImageBase64.isNullOrBlank()) root.put("inboundWechatImageAttached", true)
        val rp = req.personality.routineProfile
        if (rp.sampleDays > 0) {
            root.put(
                "routineProfile",
                JSONObject().apply {
                    put("sampleDays", rp.sampleDays)
                    rp.weekdayFirstSeenHourAvg?.let { put("weekdayFirstSeenHour", "%.1f".format(it).toDouble()) }
                    rp.weekdayLastSeenHourAvg?.let { put("weekdayLastSeenHour", "%.1f".format(it).toDouble()) }
                    rp.weekendFirstSeenHourAvg?.let { put("weekendFirstSeenHour", "%.1f".format(it).toDouble()) }
                },
            )
        }

        val chassisLowBattery = (req.chassisTelemetry.batterySocPercent?.let { it <= 20 } == true) ||
            (req.chassisTelemetry.batteryVoltageV?.let { it <= 11.2 } == true)
        val body = JSONObject().apply {
            put("situation", req.bodySituation.situation.name)
            put("summary", req.bodySituation.summary)
            put("allowAutonomousWheelMotion", req.bodySituation.allowAutonomousWheelMotion && !chassisLowBattery)
            put("allowAutonomousGimbal", req.bodySituation.allowAutonomousGimbal)
            put("phoneBatteryPercent", req.world.phone.batteryPercent)
            put("phoneCharging", req.world.phone.charging)
            put("batteryPercent", req.world.phone.batteryPercent)
            put("charging", req.world.phone.charging)
            if (req.chassisTelemetry.batterySocPercent != null) {
                put("chassisBatterySocPercent", req.chassisTelemetry.batterySocPercent)
            }
            put("chassisLowBattery", chassisLowBattery)
            put("batteryNote", "phoneBatteryPercent/phoneCharging 仅代表手机电量；底盘跑轮子电量以 chassis.batterySocPercent/batteryVoltageV 为准，底盘低电量时不要自主漫游")
            put("bodyConnected", req.chassisTelemetry.espConnected || req.world.body.bodyConnected)
            put("obstacleBlocked", req.world.body.obstacleBlocked)
            put("stopLatched", req.world.safety.motionStopLatch)
            put("gimbalYawDeg", req.world.gimbal.yawDeg)
            put("hasActiveMap", req.hasActiveMap)
            put("wheelSuspectMask", req.wheelSuspectMask)
        }
        root.put("body", body)

        val lidar = JSONObject().apply {
            val l = req.lidarSummary
            put("available", l.available)
            put("validPoints", l.validPoints)
            if (l.minDistanceMm != null) put("minDistanceMm", l.minDistanceMm)
            if (l.closestDirection != null) put("closestDirection", l.closestDirection)
            if (l.openestDirection != null) put("openestDirection", l.openestDirection)
            if (l.sectorsMm.isNotEmpty()) {
                val sec = JSONObject()
                for ((k, v) in l.sectorsMm) sec.put(k, v ?: JSONObject.NULL)
                put("sectorsMm", sec)
            }
        }
        root.put("lidar", lidar)

        val mapJson = JSONObject().apply {
            val m = req.mapContext
            put("hasActiveMap", m.hasActiveMap || req.hasActiveMap)
            if (!m.activeMapName.isNullOrBlank()) put("activeMapName", m.activeMapName)
            if (m.savedMapNames.isNotEmpty()) put("savedMaps", JSONArray(m.savedMapNames.take(16)))
            put("relocalized", m.relocalized)
            if (m.poseXM != null && m.poseYM != null) {
                put(
                    "pose",
                    JSONObject().apply {
                        put("xM", "%.2f".format(m.poseXM).toDouble())
                        put("yM", "%.2f".format(m.poseYM).toDouble())
                        if (m.poseYawDeg != null) put("yawDeg", "%.1f".format(m.poseYawDeg).toDouble())
                    },
                )
            }
            if (!m.relocalizeStatus.isNullOrBlank()) put("relocalizeStatus", m.relocalizeStatus)
            if (m.landmarks.isNotEmpty()) {
                put(
                    "landmarks",
                    JSONArray(
                        m.landmarks.take(20).map { lm ->
                            JSONObject()
                                .put("name", lm.name)
                                .put("xM", "%.2f".format(lm.xM).toDouble())
                                .put("yM", "%.2f".format(lm.yM).toDouble())
                                .put("category", lm.category)
                        },
                    ),
                )
            }
            if (m.freeSamplePoints.isNotEmpty()) {
                val maxPts = if (req.trigger == MindTriggerKind.SELF_WAKE) 6 else 12
                put(
                    "freeSamplePoints",
                    JSONArray(
                        m.freeSamplePoints.take(maxPts).map { pt ->
                            JSONObject()
                                .put("xM", "%.2f".format(pt.xM).toDouble())
                                .put("yM", "%.2f".format(pt.yM).toDouble())
                        },
                    ),
                )
            }
        }
        root.put("map", mapJson)

        val chassisJson = JSONObject().apply {
            val c = req.chassisTelemetry
            put("espConnected", c.espConnected)
            if (!c.linkMode.isNullOrBlank()) put("linkMode", c.linkMode)
            if (c.batteryVoltageV != null) put("batteryVoltageV", "%.2f".format(c.batteryVoltageV).toDouble())
            if (c.batteryCurrentA != null) put("batteryCurrentA", "%.2f".format(c.batteryCurrentA).toDouble())
            if (c.batteryPowerW != null) put("batteryPowerW", "%.2f".format(c.batteryPowerW).toDouble())
            if (c.batterySocPercent != null) put("batterySocPercent", c.batterySocPercent)
            if (c.imuPitchDeg != null) put("imuPitchDeg", "%.1f".format(c.imuPitchDeg).toDouble())
            if (c.imuRollDeg != null) put("imuRollDeg", "%.1f".format(c.imuRollDeg).toDouble())
            if (c.imuYawDeg != null) put("imuYawDeg", "%.1f".format(c.imuYawDeg).toDouble())
            if (c.odomXM != null && c.odomYM != null) {
                put("odomXM", "%.2f".format(c.odomXM).toDouble())
                put("odomYM", "%.2f".format(c.odomYM).toDouble())
            }
            if (c.odomHeadingDeg != null) put("odomHeadingDeg", "%.1f".format(c.odomHeadingDeg).toDouble())
            put("estopLatched", c.estopLatched || req.world.safety.motionStopLatch)
            if (!c.estopReason.isNullOrBlank()) put("estopReason", c.estopReason)
            put("estopManualCooldownRemainingSec", c.estopManualCooldownRemainingSec)
            put("floorModeEnabled", c.floorModeEnabled)
        }
        root.put("chassis", chassisJson)

        val frontAttached = !req.cameraFrameJpegBase64.isNullOrBlank()
        val backAttached = !req.backCameraFrameJpegBase64.isNullOrBlank()
        val cameraAttached = frontAttached || backAttached
        val perception = JSONObject().apply {
            put("cameraAttached", cameraAttached)
            put("frontCameraAttached", frontAttached)
            put("backCameraAttached", backAttached)
            put("cameraRunning", req.world.perception.cameraRunning)
            if (!req.visionFallbackReason.isNullOrBlank()) {
                put("visionFallbackReason", req.visionFallbackReason)
            }
            if (cameraAttached || req.world.perception.cameraRunning) {
                put("personVisible", req.world.perception.personVisible)
                put("visibleObjects", JSONArray(req.world.perception.visibleObjects.orEmpty().take(8)))
                put("sceneBrightness", req.world.perception.sceneBrightness)
                put("motionDetected", req.world.perception.motionDetected)
            }
        }
        root.put("perception", perception)
        req.activeBackgroundTask?.let { bg ->
            root.put(
                "activeBackgroundTask",
                JSONObject()
                    .put("kind", bg.kind.wire)
                    .put("speed", bg.speed.wire)
                    .apply { if (!bg.note.isNullOrBlank()) put("note", bg.note) },
            )
        }

        val pet = req.world.living.pet
        val drv = req.personality.drives
        root.put(
            "drives",
            JSONObject().apply {
                put("energy", "%.2f".format(drv.energy).toDouble())
                put("loneliness", "%.2f".format(drv.loneliness).toDouble())
                put("curiosityDrive", "%.2f".format(drv.curiosityDrive).toDouble())
                put("valence", "%.2f".format(drv.valence).toDouble())
                put("curiosity", pet.curiosity)
                put("socialNeed", pet.socialNeed)
                put("arousal", pet.arousal)
                put("boredom", pet.boredom)
                put("confidence", pet.confidence)
            },
        )
        root.put(
            "wechatSession",
            JSONObject().apply {
                val wx = req.wechatSession
                put("bound", wx.bound)
                put("sessionActive", wx.sessionActive)
                if (wx.hoursSinceLastInbound != null) {
                    put("hoursSinceLastInbound", "%.1f".format(wx.hoursSinceLastInbound).toDouble())
                }
                put("remainingOutboundQuota", wx.remainingOutboundQuota)
                if (!wx.lastError.isNullOrBlank()) put("lastError", wx.lastError)
            },
        )
        if (req.personality.workingMemory.isNotEmpty()) {
            root.put(
                "workingMemory",
                JSONArray(
                    req.personality.workingMemory.takeLast(5).map { wm ->
                        JSONObject()
                            .put("trigger", wm.trigger)
                            .put("thought", wm.thought)
                            .apply {
                                if (!wm.actionSummary.isNullOrBlank()) put("action", wm.actionSummary)
                                if (!wm.pendingIntent.isNullOrBlank()) put("pendingIntent", wm.pendingIntent)
                            }
                    },
                ),
            )
        }
        if (req.semanticObjects.isNotEmpty()) {
            root.put(
                "semanticObjects",
                JSONArray(
                    req.semanticObjects.take(12).map { obj ->
                        JSONObject()
                            .put("label", obj.label)
                            .put("xM", "%.2f".format(obj.xM).toDouble())
                            .put("yM", "%.2f".format(obj.yM).toDouble())
                            .apply { if (!obj.note.isNullOrBlank()) put("note", obj.note) }
                    },
                ),
            )
        }
        val isNonOwnerSpeaker = req.speakerIdentity == "other" ||
            req.speakerIdentity.startsWith("roommate:") ||
            (req.ownerVoiceEnrolled && req.speakerIdentity == "unknown")
        if (!isNonOwnerSpeaker && req.activeReminders.isNotEmpty()) {
            root.put(
                "activeReminders",
                JSONArray(
                    req.activeReminders.take(8).map { r ->
                        JSONObject().put("message", r.message).put("fireAtMs", r.fireAtMs)
                    },
                ),
            )
        }
        if (req.personality.knownPeople.isNotEmpty()) {
            root.put(
                "knownPeople",
                JSONArray(
                    req.personality.knownPeople.take(10).map { p ->
                        JSONObject()
                            .put("name", p.name)
                            .put("role", p.role.name)
                            .put("affinity", "%.2f".format(p.affinity).toDouble())
                            .put("voiceEnrolled", p.voiceEnrolled)
                            .apply {
                                if (!p.visualTraits.isNullOrBlank()) put("visualTraits", p.visualTraits)
                                if (!p.deskLandmark.isNullOrBlank()) put("deskLandmark", p.deskLandmark)
                                if (!p.preferences.isNullOrBlank()) put("preferences", p.preferences)
                                if (!p.taboo.isNullOrBlank()) put("taboo", p.taboo)
                            }
                    },
                ),
            )
        }
        val pendingRelays = req.personality.relayMessages.filterNot { it.delivered }
        if (!isNonOwnerSpeaker && pendingRelays.isNotEmpty()) {
            root.put(
                "pendingRelayMessages",
                JSONArray(
                    pendingRelays.takeLast(6).map { m ->
                        JSONObject().put("from", m.fromPerson).put("content", m.content)
                    },
                ),
            )
        }

        if (req.knownLandmarks.isNotEmpty()) {
            root.put("knownLandmarks", JSONArray(req.knownLandmarks.take(16)))
        }
        if (req.recalledMemories.isNotEmpty()) {
            root.put(
                "memories",
                JSONArray(
                    req.recalledMemories.map { m ->
                        JSONObject().put("category", m.category.name).put("content", m.content)
                            .put("importance", m.importance)
                    },
                ),
            )
        }
        if (req.customSkills.isNotEmpty()) {
            root.put(
                "customSkills",
                JSONArray(
                    req.customSkills.filter { it.enabled }.map { s ->
                        JSONObject().put("id", s.id).put("name", s.name).put("description", s.description)
                    },
                ),
            )
        }
        if (req.lastActionReports.isNotEmpty()) {
            root.put(
                "lastActionReports",
                JSONArray(
                    req.lastActionReports.map { r ->
                        JSONObject().put("action", r.actionSummary).put("success", r.success).put("detail", r.detail)
                    },
                ),
            )
        }
        if (req.recentDialogue.isNotEmpty()) {
            root.put(
                "recentDialogue",
                JSONArray(
                    req.recentDialogue.takeLast(8).map { d ->
                        JSONObject().put("role", d.role).put("content", d.content)
                    },
                ),
            )
        }
        return root.toString()
    }

    fun parseDecision(rawText: String): AgentTurnDecision {
        val cleaned = extractJsonObject(rawText)
        val obj = runCatching { JSONObject(cleaned) }.getOrElse {
            // 模型输出偶发被截断时，从半截 JSON 中抢救已闭合的 thought/speech/expression，绝不把原始 JSON 源码念出来
            val salvaged = salvageTruncatedJson(rawText)
            if (salvaged != null) return salvaged
            val trimmed = rawText.trim()
            val looksLikeJson = trimmed.startsWith("{") || trimmed.startsWith("```") ||
                trimmed.contains("\"thought\"") || trimmed.contains("\"speech\"")
            val fallbackSpeech = if (looksLikeJson) null else trimmed.take(160).takeIf { it.isNotBlank() }
            return AgentTurnDecision(
                thought = "raw_text_fallback",
                speech = fallbackSpeech,
                expression = FaceExpression.ATTENTIVE,
                continueAfterActions = false,
                nextWakeSeconds = DEFAULT_NEXT_WAKE_SEC,
            )
        }

        val thought = obj.optString("thought", "").trim()
        val speech = obj.opt("speech")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val expression = obj.optString("expression", "").trim().takeIf { it.isNotBlank() }?.let { name ->
            runCatching { FaceExpression.valueOf(name.uppercase()) }.getOrNull()
        }
        val customExpressionId = obj.opt("customExpressionId")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(36)
        val soundEffect = dev.mibot.core.behavior.RobotSoundEffect.parse(
            obj.opt("soundEffect")?.takeIf { it != JSONObject.NULL }?.toString(),
        )
        val actions = parseActions(obj.optJSONArray("actions"))
        val continueAfter = obj.optBoolean("continueAfterActions", false) && actions.isNotEmpty()
        val wakeSec = if (obj.has("nextWakeSeconds") && !obj.isNull("nextWakeSeconds")) {
            obj.optInt("nextWakeSeconds", DEFAULT_NEXT_WAKE_SEC).coerceIn(MIN_NEXT_WAKE_SEC, MAX_NEXT_WAKE_SEC)
        } else null
        val backgroundTask = parseBackgroundTask(obj.optJSONObject("backgroundTask"))

        val memories = parseMemories(obj.optJSONArray("memoryUpdates"))
        val deltas = parseTraitDeltas(obj.optJSONObject("traitDeltas"))
        val newQuirk = obj.opt("newQuirk")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val summaryUpd = obj.opt("selfSummaryUpdate")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val nickUpd = obj.opt("userNicknameUpdate")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val ext = parseSelfExtension(obj.optJSONObject("selfExtension"))
        val lowObstacles = parseLowObstacles(obj.optJSONArray("lowObstacles"))
        val semanticObjects = parseSemanticObjects(obj.optJSONArray("semanticObjects"))
        val recognizedPeople = buildList {
            val arr = obj.optJSONArray("recognizedPeople")
            if (arr != null) {
                for (i in 0 until minOf(arr.length(), 6)) {
                    val n = arr.optString(i, "").trim().take(20)
                    if (n.isNotBlank()) add(n)
                }
            }
        }
        val pendingIntent = obj.opt("pendingIntent")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(80)

        return AgentTurnDecision(
            thought = thought,
            speech = speech,
            expression = expression,
            customExpressionId = customExpressionId,
            soundEffect = soundEffect,
            actions = actions,
            continueAfterActions = continueAfter,
            nextWakeSeconds = wakeSec,
            backgroundTask = backgroundTask,
            memoryUpdates = memories,
            traitDeltas = deltas,
            newQuirk = newQuirk,
            selfSummaryUpdate = summaryUpd,
            userNicknameUpdate = nickUpd,
            selfExtension = ext,
            lowObstacles = lowObstacles,
            semanticObjects = semanticObjects,
            recognizedPeople = recognizedPeople,
            pendingIntent = pendingIntent,
        )
    }

    private fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) return trimmed
        val first = trimmed.indexOf('{')
        val last = trimmed.lastIndexOf('}')
        return if (first >= 0 && last > first) trimmed.substring(first, last + 1) else trimmed
    }

    /** 从被截断的半截 JSON 中安全提取已闭合的字符串字段，防止界面和 TTS 吐出原始 JSON。 */
    private fun salvageTruncatedJson(raw: String): AgentTurnDecision? {
        if (!raw.contains("{")) return null
        fun extractField(key: String): String? {
            val marker = "\"$key\""
            val idx = raw.indexOf(marker)
            if (idx < 0) return null
            var pos = idx + marker.length
            while (pos < raw.length && (raw[pos] == ' ' || raw[pos] == '\t' || raw[pos] == '\n' || raw[pos] == '\r')) pos++
            if (pos >= raw.length || raw[pos] != ':') return null
            pos++
            while (pos < raw.length && (raw[pos] == ' ' || raw[pos] == '\t' || raw[pos] == '\n' || raw[pos] == '\r')) pos++
            if (pos >= raw.length || raw[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            var escaped = false
            while (pos < raw.length) {
                val c = raw[pos++]
                if (escaped) {
                    when (c) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        '"', '\\', '/' -> sb.append(c)
                        else -> sb.append(c)
                    }
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    return sb.toString().trim().takeIf { it.isNotBlank() }
                } else {
                    sb.append(c)
                }
            }
            return null // 字符串本身未闭合，丢弃避免半句话
        }
        val thought = extractField("thought")
        val speech = extractField("speech")
        val exprName = extractField("expression")
        if (thought == null && speech == null && exprName == null) return null
        val expr = exprName?.let { runCatching { FaceExpression.valueOf(it.uppercase()) }.getOrNull() }
            ?: FaceExpression.ATTENTIVE
        return AgentTurnDecision(
            thought = thought ?: "truncated_json_salvaged",
            speech = speech,
            expression = expr,
            continueAfterActions = false,
            nextWakeSeconds = DEFAULT_NEXT_WAKE_SEC,
        )
    }

    private fun parseActions(arr: JSONArray?): List<AgentAction> {
        if (arr == null) return emptyList()
        val out = mutableListOf<AgentAction>()
        for (i in 0 until minOf(arr.length(), 6)) {
            val item = arr.optJSONObject(i) ?: continue
            when (item.optString("type").lowercase()) {
                "gimbal_yaw" -> {
                    val deg = item.optDouble("deg", Double.NaN)
                    if (deg.isFinite()) out += AgentAction.GimbalYaw(deg.coerceIn(-90.0, 90.0))
                }
                "gimbal_recenter" -> out += AgentAction.GimbalRecenter
                "gimbal_scan" -> out += AgentAction.GimbalScan
                "move_cm" -> {
                    val cm = item.optDouble("cm", Double.NaN)
                    val speed = MotionSpeed.parse(item.optString("speed", "normal"))
                    if (cm.isFinite() && kotlin.math.abs(cm) >= 3.0) out += AgentAction.MoveCm(cm.coerceIn(-150.0, 150.0), speed)
                }
                "turn_deg" -> {
                    val deg = item.optDouble("deg", Double.NaN)
                    if (deg.isFinite() && kotlin.math.abs(deg) >= 5.0) out += AgentAction.TurnDeg(deg.coerceIn(-180.0, 180.0))
                }
                "goto_point" -> {
                    val x = item.optDouble("xM", item.optDouble("x", Double.NaN))
                    val y = item.optDouble("yM", item.optDouble("y", Double.NaN))
                    val speed = MotionSpeed.parse(item.optString("speed", "normal"))
                    if (x.isFinite() && y.isFinite()) {
                        val label = item.opt("label")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(32)
                        out += AgentAction.GotoPoint(x.coerceIn(-30.0, 30.0), y.coerceIn(-30.0, 30.0), label, speed)
                    }
                }
                "goto_landmark" -> {
                    val name = item.optString("name", "").trim()
                    val speed = MotionSpeed.parse(item.optString("speed", "normal"))
                    if (name.isNotBlank()) out += AgentAction.GotoLandmark(name.take(40), speed)
                }
                "return_home" -> out += AgentAction.ReturnHome
                "relocalize" -> {
                    val mapName = item.opt("mapName")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(48)
                    out += AgentAction.Relocalize(mapName)
                }
                "save_map" -> {
                    val name = item.opt("name")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(48)
                    out += AgentAction.SaveMap(name)
                }
                "add_landmark" -> {
                    val name = item.optString("name", "").trim()
                    val cat = item.optString("category", "位置").trim().ifBlank { "位置" }.take(20)
                    if (name.isNotBlank()) out += AgentAction.AddLandmark(name.take(40), cat)
                }
                "remember_home" -> out += AgentAction.RememberHome
                "explore_room" -> out += AgentAction.ExploreRoom
                "observe_scene" -> {
                    val prompt = item.opt("prompt")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }
                    val camera = CameraChoice.parse(item.optString("camera", "front"))
                    out += AgentAction.ObserveScene(prompt?.take(200), camera)
                }
                "clear_estop" -> out += AgentAction.ClearEstop
                "wheel_escape" -> out += AgentAction.WheelEscape
                "set_floor_mode" -> {
                    if (item.has("enabled") && !item.isNull("enabled")) {
                        out += AgentAction.SetFloorMode(item.optBoolean("enabled", true))
                    }
                }
                "set_quiet_mode" -> {
                    if (item.has("enabled") && !item.isNull("enabled")) {
                        out += AgentAction.SetQuietMode(item.optBoolean("enabled", false))
                    }
                }
                "gesture" -> {
                    val g = EmbodiedGesture.fromWireName(item.optString("name", ""))
                    if (g != null) {
                        val yaw = if (item.has("targetYawDeg") && !item.isNull("targetYawDeg")) {
                            item.optDouble("targetYawDeg", Double.NaN).takeIf { it.isFinite() }?.coerceIn(-80.0, 80.0)
                        } else null
                        out += AgentAction.PerformGesture(g, yaw)
                    }
                }
                "send_wechat_message" -> {
                    val text = item.optString("text", "").trim()
                    if (text.isNotBlank()) {
                        val camRaw = item.opt("camera")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.lowercase()
                        val cam = when (camRaw) {
                            "front", "前", "前置" -> CameraChoice.FRONT
                            "back", "rear", "后", "后置" -> CameraChoice.BACK
                            "both", "dual", "前后", "双摄" -> CameraChoice.BOTH
                            else -> null
                        }
                        val prio = item.optString("priority", "normal").trim().lowercase().let {
                            if (it == "urgent" || it == "high") "urgent" else "normal"
                        }
                        out += AgentAction.SendWechatMessage(text.take(600), cam, prio)
                    }
                }
                "set_reminder" -> {
                    val delayMin = item.optInt("delayMinutes", -1)
                    val msg = item.optString("message", "").trim()
                    val notifyWx = item.optBoolean("notifyWechat", true)
                    if (delayMin in 1..(7 * 24 * 60) && msg.isNotBlank()) {
                        out += AgentAction.SetReminder(delayMin, msg.take(120), notifyWx)
                    }
                }
                "get_weather" -> {
                    val city = item.opt("city")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(32)
                    out += AgentAction.GetWeather(city)
                }
                "add_user_rule" -> {
                    val rule = item.optString("rule", "").trim()
                    if (rule.isNotBlank()) out += AgentAction.AddUserRule(rule.take(100))
                }
                "remove_user_rule" -> {
                    val kw = item.optString("keyword", "").trim()
                    if (kw.isNotBlank()) out += AgentAction.RemoveUserRule(kw.take(40))
                }
                "set_dorm_sentry" -> {
                    val en = item.optBoolean("enabled", true)
                    val lm = item.opt("landmarkName")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(32)
                    out += AgentAction.SetDormSentry(en, lm)
                }
                "set_follow_mode" -> {
                    out += AgentAction.SetFollowMode(item.optBoolean("enabled", true))
                }
                "run_dorm_patrol" -> {
                    out += AgentAction.RunDormPatrol(item.optBoolean("sendWechatReport", true))
                }
                "query_pc_status" -> {
                    out += AgentAction.QueryPcStatus
                }
                "perform_show" -> {
                    val id = item.optString("showId", "").trim()
                    if (id.isNotBlank()) out += AgentAction.PerformShow(id)
                }
                "active_reshoot" -> {
                    val delta = item.optDouble("yawDeltaDeg", 20.0).takeIf { it.isFinite() }?.coerceIn(-45.0, 45.0) ?: 20.0
                    val cam = CameraChoice.parse(item.optString("camera", "front"))
                    val prompt = item.opt("prompt")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(120)
                    out += AgentAction.ActiveReshoot(delta, cam, prompt)
                }
                "upsert_person" -> {
                    val name = item.optString("name", "").trim()
                    if (name.isNotBlank()) {
                        out += AgentAction.UpsertPerson(
                            name = name.take(20),
                            visualTraits = item.opt("visualTraits")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(100),
                            deskLandmark = item.opt("deskLandmark")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(32),
                            preferences = item.opt("preferences")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(100),
                            taboo = item.opt("taboo")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(100),
                        )
                    }
                }
                "leave_relay_message" -> {
                    val from = item.optString("fromPerson", "舍友").trim().ifBlank { "舍友" }
                    val content = item.optString("content", "").trim()
                    if (content.isNotBlank()) {
                        out += AgentAction.LeaveRelayMessage(from.take(20), content.take(180))
                    }
                }
                "capture_person_photo" -> {
                    val name = item.optString("name", "").trim()
                    val cam = CameraChoice.parse(item.optString("camera", "front"))
                    if (name.isNotBlank()) out += AgentAction.CapturePersonPhoto(name.take(20), cam)
                }
                "run_custom_skill" -> {
                    val id = item.optString("skillId", "").trim()
                    if (id.isNotBlank()) out += AgentAction.RunCustomSkill(id)
                }
                "stop_all" -> out += AgentAction.StopAll
            }
        }
        return out
    }

    private fun parseBackgroundTask(obj: JSONObject?): BackgroundTaskSpec? {
        if (obj == null) return null
        val kind = BackgroundTaskKind.parse(obj.optString("kind", "idle"))
        val speed = MotionSpeed.parse(obj.optString("speed", "slow"))
        val note = obj.opt("note")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(60)
        return BackgroundTaskSpec(kind = kind, speed = speed, note = note)
    }

    private fun parseLowObstacles(arr: JSONArray?): List<VisualLowObstacleObservation> {
        if (arr == null) return emptyList()
        val out = mutableListOf<VisualLowObstacleObservation>()
        for (i in 0 until minOf(arr.length(), 8)) {
            val item = arr.optJSONObject(i) ?: continue
            val label = item.optString("label", "").trim()
            val cx = item.optDouble("centerX", Double.NaN)
            val by = item.optDouble("bottomY", Double.NaN)
            if (label.isBlank() || !cx.isFinite() || !by.isFinite()) continue
            val dist = if (item.has("estimatedDistanceM") && !item.isNull("estimatedDistanceM")) {
                item.optDouble("estimatedDistanceM", Double.NaN).takeIf { it.isFinite() }
            } else null
            val radius = item.optDouble("radiusM", 0.10).takeIf { it.isFinite() } ?: 0.10
            out += VisualLowObstacleObservation(
                label = label.take(24),
                centerX = cx.coerceIn(0.0, 1.0),
                bottomY = by.coerceIn(0.0, 1.0),
                estimatedDistanceM = dist,
                radiusM = radius.coerceIn(0.05, 0.35),
            )
        }
        return out
    }

    private fun parseSemanticObjects(arr: JSONArray?): List<SemanticObjectObservation> {
        if (arr == null) return emptyList()
        val out = mutableListOf<SemanticObjectObservation>()
        for (i in 0 until minOf(arr.length(), 8)) {
            val item = arr.optJSONObject(i) ?: continue
            val label = item.optString("label", "").trim()
            if (label.isBlank()) continue
            val note = item.opt("note")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(48)
            val dist = if (item.has("estimatedDistanceM") && !item.isNull("estimatedDistanceM")) {
                item.optDouble("estimatedDistanceM", Double.NaN).takeIf { it.isFinite() }
            } else null
            val cx = item.optDouble("centerX", 0.5).takeIf { it.isFinite() } ?: 0.5
            val cam = CameraChoice.parse(item.optString("camera", "front"))
            val conf = item.optDouble("confidence", 0.80).takeIf { it.isFinite() }?.coerceIn(0.05, 1.0) ?: 0.80
            val pin = item.optBoolean("pinToMap", true)
            out += SemanticObjectObservation(
                label = label.take(24),
                note = note,
                estimatedDistanceM = dist,
                centerX = cx.coerceIn(0.0, 1.0),
                camera = cam,
                confidence = conf,
                pinToMap = pin,
            )
        }
        return out
    }

    private fun parseMemories(arr: JSONArray?): List<MemoryWrite> {
        if (arr == null) return emptyList()
        val out = mutableListOf<MemoryWrite>()
        for (i in 0 until minOf(arr.length(), 5)) {
            val item = arr.optJSONObject(i) ?: continue
            val content = item.optString("content", "").trim()
            if (content.isBlank()) continue
            val cat = runCatching { MemoryCategory.valueOf(item.optString("category", "EPISODE").uppercase()) }
                .getOrDefault(MemoryCategory.EPISODE)
            val imp = item.optInt("importance", 3).coerceIn(1, 5)
            out += MemoryWrite(cat, content, imp)
        }
        return out
    }

    private fun parseTraitDeltas(obj: JSONObject?): Map<String, Double> {
        if (obj == null) return emptyMap()
        val map = mutableMapOf<String, Double>()
        for (key in obj.keys()) {
            val v = obj.optDouble(key, Double.NaN)
            if (v.isFinite()) map[key] = v
        }
        return map
    }

    private fun parseSelfExtension(obj: JSONObject?): SelfExtensionOp? {
        if (obj == null) return null
        return when (obj.optString("op").lowercase()) {
            "upsert_skill" -> {
                val id = obj.optString("id", "").trim()
                val name = obj.optString("name", "").trim()
                val desc = obj.optString("description", "").trim()
                val trigObj = obj.optJSONObject("trigger")
                val trigKind = runCatching {
                    SkillTriggerKind.valueOf(trigObj?.optString("kind", "MANUAL_OR_VOICE")?.uppercase() ?: "MANUAL_OR_VOICE")
                }.getOrDefault(SkillTriggerKind.MANUAL_OR_VOICE)
                val trigSit = trigObj?.optString("situation", "")?.takeIf { it.isNotBlank() }?.let {
                    runCatching { BodySituation.valueOf(it.uppercase()) }.getOrNull()
                }
                val trigHour = if (trigObj != null && trigObj.has("hourOfDay") && !trigObj.isNull("hourOfDay")) {
                    trigObj.optInt("hourOfDay")
                } else null
                val trigger = SkillTrigger(
                    kind = trigKind,
                    phrase = trigObj?.optString("phrase", "")?.takeIf { it.isNotBlank() },
                    situation = trigSit,
                    hourOfDay = trigHour,
                    cooldownSeconds = trigObj?.optInt("cooldownSeconds", 300) ?: 300,
                )
                val stepsArr = obj.optJSONArray("steps") ?: return null
                val steps = mutableListOf<SkillStep>()
                for (i in 0 until minOf(stepsArr.length(), 8)) {
                    val s = stepsArr.optJSONObject(i) ?: continue
                    val kind = runCatching { AtomicStepKind.valueOf(s.optString("kind", "").uppercase()) }.getOrNull()
                        ?: continue
                    val expr = s.optString("expression", "").takeIf { it.isNotBlank() }?.let {
                        runCatching { FaceExpression.valueOf(it.uppercase()) }.getOrNull()
                    }
                    val num = if (s.has("numberValue") && !s.isNull("numberValue")) s.optDouble("numberValue") else null
                    steps += SkillStep(
                        kind = kind,
                        text = s.optString("text", "").takeIf { it.isNotBlank() },
                        expression = expr,
                        numberValue = num,
                    )
                }
                if (id.isBlank() || name.isBlank() || steps.isEmpty()) null
                else SelfExtensionOp.UpsertSkill(SelfCreatedSkill(id = id, name = name, description = desc, trigger = trigger, steps = steps))
            }
            "remove_skill" -> {
                val id = obj.optString("id", "").trim()
                if (id.isBlank()) null else SelfExtensionOp.RemoveSkill(id)
            }
            "upsert_expression" -> {
                val id = obj.optString("id", "").trim()
                val name = obj.optString("name", "").trim()
                if (id.isBlank() || name.isBlank()) return null
                fun parseEye(e: JSONObject?): dev.mibot.core.behavior.CustomEyeParams {
                    if (e == null) return dev.mibot.core.behavior.CustomEyeParams()
                    return dev.mibot.core.behavior.CustomEyeParams(
                        shape = e.optString("shape", "OVAL"),
                        widthRatio = e.optDouble("widthRatio", 1.0),
                        heightRatio = e.optDouble("heightRatio", 1.0),
                        cornerRadius = e.optDouble("cornerRadius", 0.5),
                        upperLidCut = e.optDouble("upperLidCut", 0.0),
                        upperLidDegrees = e.optDouble("upperLidDegrees", 0.0),
                        lowerLidArch = e.optDouble("lowerLidArch", 0.0),
                        offsetX = e.optDouble("offsetX", 0.0),
                        offsetY = e.optDouble("offsetY", 0.0),
                        brightness = e.optDouble("brightness", 0.94),
                        highlight = e.optBoolean("highlight", false),
                    )
                }
                val leftEye = parseEye(obj.optJSONObject("leftEye") ?: obj.optJSONObject("eye"))
                val rightEye = obj.optJSONObject("rightEye")?.let { parseEye(it) }
                val props = parseVectorProps(obj.optJSONArray("vectorProps"))
                val shapes = parseCustomShapes(obj.optJSONArray("customVectorShapes"))
                SelfExtensionOp.UpsertExpression(
                    dev.mibot.core.behavior.CustomFaceExpression(
                        id = id,
                        name = name,
                        description = obj.optString("description", ""),
                        leftEye = leftEye,
                        rightEye = rightEye,
                        headRollDegrees = obj.optDouble("headRollDegrees", 0.0),
                        tint = obj.optString("tint", "BASE"),
                        mouthShape = obj.optString("mouthShape", "NONE"),
                        mouthWidth = obj.optDouble("mouthWidth", 0.0),
                        mouthCurvature = obj.optDouble("mouthCurvature", 0.0),
                        overlayType = obj.optString("overlayType", "NONE"),
                        overlayText = obj.optString("overlayText", ""),
                        soundEffect = obj.opt("soundEffect")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() },
                        vectorProps = props,
                        customVectorShapes = shapes,
                        useInIdle = obj.optBoolean("useInIdle", true),
                    ),
                )
            }
            "remove_expression" -> {
                val id = obj.optString("id", "").trim()
                if (id.isBlank()) null else SelfExtensionOp.RemoveExpression(id)
            }
            "upsert_show" -> {
                val id = obj.optString("id", "").trim()
                val name = obj.optString("name", "").trim()
                if (id.isBlank() || name.isBlank()) return null
                val builtInExpr = obj.optString("builtInExpression", "HAPPY_INTERACT").let {
                    runCatching { FaceExpression.valueOf(it.trim().uppercase()) }.getOrDefault(FaceExpression.HAPPY_INTERACT)
                }
                val yawsArr = obj.optJSONArray("gimbalYawsDeg")
                val yaws = buildList {
                    if (yawsArr != null) {
                        for (i in 0 until minOf(yawsArr.length(), 6)) {
                            val v = yawsArr.optDouble(i, Double.NaN)
                            if (v.isFinite()) add(v.coerceIn(-90.0, 90.0))
                        }
                    }
                }
                val movesArr = obj.optJSONArray("moveStepsCm")
                val moves = buildList {
                    if (movesArr != null) {
                        for (i in 0 until minOf(movesArr.length(), 4)) {
                            val v = movesArr.optDouble(i, Double.NaN)
                            if (v.isFinite()) add(v.coerceIn(-20.0, 20.0))
                        }
                    }
                }
                val melArr = obj.optJSONArray("melody")
                val melody = buildList {
                    if (melArr != null) {
                        for (i in 0 until minOf(melArr.length(), 12)) {
                            val m = melArr.optJSONObject(i) ?: continue
                            val f0 = m.optDouble("freqHz", 660.0).takeIf { it.isFinite() } ?: 660.0
                            val f1 = m.optDouble("endFreqHz", f0).takeIf { it.isFinite() } ?: f0
                            add(
                                dev.mibot.core.behavior.MelodyNote(
                                    freqHz = f0,
                                    endFreqHz = f1,
                                    durationMs = m.optInt("durationMs", 110),
                                    gapAfterMs = m.optInt("gapAfterMs", 25),
                                    volume = m.optDouble("volume", 0.26).takeIf { it.isFinite() } ?: 0.26,
                                ),
                            )
                        }
                    }
                }
                SelfExtensionOp.UpsertShow(
                    dev.mibot.core.behavior.CustomEmbodiedShow(
                        id = id,
                        name = name,
                        description = obj.optString("description", ""),
                        customExpressionId = obj.opt("customExpressionId")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() },
                        builtInExpression = builtInExpr,
                        vectorProps = parseVectorProps(obj.optJSONArray("vectorProps")),
                        gimbalYawsDeg = yaws,
                        moveStepsCm = moves,
                        melody = melody,
                        speech = obj.opt("speech")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() },
                        triggerPhrase = obj.opt("triggerPhrase")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() },
                        useInIdle = obj.optBoolean("useInIdle", true),
                    ),
                )
            }
            "remove_show" -> {
                val id = obj.optString("id", "").trim()
                if (id.isBlank()) null else SelfExtensionOp.RemoveShow(id)
            }
            "propose_wish" -> {
                val title = obj.optString("title", "").trim()
                val motivation = obj.optString("motivation", "").trim()
                val cap = obj.optString("desiredCapability", "").trim()
                if (title.isBlank() || cap.isBlank()) null else SelfExtensionOp.ProposeWish(title, motivation, cap)
            }
            else -> null
        }
    }

    private fun parseVectorProps(arr: JSONArray?): List<dev.mibot.core.behavior.VectorPropSpec> {
        if (arr == null) return emptyList()
        val out = mutableListOf<dev.mibot.core.behavior.VectorPropSpec>()
        for (i in 0 until minOf(arr.length(), 6)) {
            val item = arr.optJSONObject(i) ?: continue
            val type = dev.mibot.core.behavior.VectorPropType.parse(item.optString("type", "")) ?: continue
            val anchor = dev.mibot.core.behavior.VectorPropAnchor.parse(item.optString("anchor", "TOP_RIGHT"))
            val motion = dev.mibot.core.behavior.VectorPropMotion.parse(item.optString("motion", "FLOAT"))
            val scale = item.optDouble("scale", 1.0).takeIf { it.isFinite() }?.coerceIn(0.45, 1.8) ?: 1.0
            val hex = item.opt("colorHex")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }
            out += dev.mibot.core.behavior.VectorPropSpec(type, anchor, motion, scale, hex)
        }
        return out
    }

    private fun parseCustomShapes(arr: JSONArray?): List<dev.mibot.core.behavior.CustomVectorShape> {
        if (arr == null) return emptyList()
        val out = mutableListOf<dev.mibot.core.behavior.CustomVectorShape>()
        for (i in 0 until minOf(arr.length(), 8)) {
            val item = arr.optJSONObject(i) ?: continue
            val kind = item.optString("kind", "POLYLINE").trim().uppercase()
            val ptsArr = item.optJSONArray("points") ?: continue
            val pts = mutableListOf<dev.mibot.core.behavior.VectorPoint>()
            for (j in 0 until minOf(ptsArr.length(), 12)) {
                val p = ptsArr.optJSONObject(j) ?: continue
                val x = p.optDouble("x", Double.NaN)
                val y = p.optDouble("y", Double.NaN)
                if (x.isFinite() && y.isFinite()) pts += dev.mibot.core.behavior.VectorPoint(x, y)
            }
            if (pts.isEmpty()) continue
            out += dev.mibot.core.behavior.CustomVectorShape(
                kind = kind,
                points = pts,
                radius = item.optDouble("radius", 0.08).takeIf { it.isFinite() } ?: 0.08,
                strokeWidth = item.optDouble("strokeWidth", 0.025).takeIf { it.isFinite() } ?: 0.025,
                filled = item.optBoolean("filled", false),
                colorHex = item.opt("colorHex")?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() },
            )
        }
        return out
    }
}
