package dev.mibot.core.personality

import dev.mibot.core.behavior.CustomExpressionRegistry
import dev.mibot.core.behavior.CustomEyeParams
import dev.mibot.core.behavior.CustomEmbodiedShow
import dev.mibot.core.behavior.CustomFaceExpression
import dev.mibot.core.behavior.MelodyNote
import dev.mibot.core.behavior.RobotSoundEffect
import dev.mibot.core.behavior.VectorPropAnchor
import dev.mibot.core.behavior.VectorPropMotion
import dev.mibot.core.behavior.VectorPropSpec
import dev.mibot.core.behavior.VectorPropType
import dev.mibot.core.state.FaceExpression

/**
 * 离线/零延迟高频本地意图直通层：
 * - 支持报时、查电量、回家、看门、跟随、巡检、急停、云台转头、去地标；
 * - 支持离线「自创新表情 + 增量捏脸微调 + 矢量配件增删」闭环；
 * - 支持离线「三联小剧场（表情+动作+旋律）」创作与点播；
 * - 支持离线查询地图标注物品位置与变动历史。
 */
object OfflineIntentRouter {

    private val NEGATION_OR_DEFER_PREFIXES = listOf(
        "别", "不要", "不用", "不想", "不许", "不准", "先不", "暂不", "待会", "待会儿", "等会", "等会儿", "回头再", "晚点再",
    )

    private fun isNegatedOrDeferred(lower: String, keyword: String): Boolean {
        val idx = lower.indexOf(keyword)
        if (idx < 0) return false
        val before = lower.substring(maxOf(0, idx - 6), idx)
        return NEGATION_OR_DEFER_PREFIXES.any { before.endsWith(it) || before.contains(it) }
    }

    fun tryMatch(req: AgentTurnRequest): AgentTurnDecision? {
        val text = req.userMessage?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val lower = text.lowercase()

        // 1. 报时间
        if (listOf("几点了", "现在几点", "今天几号", "星期几").any { lower.contains(it) }) {
            val datePart = listOfNotNull(req.dateStr, req.dayOfWeek).joinToString(" ")
            val reply = if (datePart.isNotBlank()) "现在是 $datePart，${req.currentHourOfDay}点多啦。" else "现在大概 ${req.currentHourOfDay}点啦。"
            return quickDecision("本地直通：报时", reply, FaceExpression.ATTENTIVE)
        }

        // 2. 查电量与健康
        if (listOf("电量多少", "还有多少电", "查电量", "多少电").any { lower.contains(it) }) {
            val phoneBat = req.world.phone.batteryPercent?.let { "手机电量 ${it}%" } ?: "手机电量未知"
            val chVolt = req.chassisTelemetry.batteryVoltageV?.let { "，底盘电压 %.2fV".format(it) } ?: ""
            val chSoc = req.chassisTelemetry.batterySocPercent?.let { "（${it}%）" } ?: ""
            return quickDecision("本地直通：查电量", "$phoneBat$chVolt$chSoc。", FaceExpression.ATTENTIVE)
        }

        // 3. 回家 / 回充电位（过滤“别回家/待会儿再回家”等否定或延后语境）
        val homeKw = listOf("回家", "回充电位", "回去充电").firstOrNull { lower.contains(it) }
        if (homeKw != null && !isNegatedOrDeferred(lower, homeKw)) {
            return quickDecision(
                "本地直通：回家导航",
                "好嘞，我这就开回家！",
                FaceExpression.HAPPY,
                listOf(AgentAction.ClearEstop, AgentAction.ReturnHome),
            )
        }

        // 4. 开启/关闭看门哨兵模式
        if (listOf("开启看门", "打开看门", "看门模式", "帮我看家", "守门").any { lower.contains(it) } && !lower.contains("关") && !lower.contains("取消")) {
            return quickDecision(
                "本地直通：开启看门哨兵",
                "放心吧，看门哨兵模式已开启，有动静我马上拍照发微信给你！",
                FaceExpression.PROUD_BEAM,
                listOf(AgentAction.SetDormSentry(true)),
            )
        }
        if (listOf("关闭看门", "取消看门", "不用看门", "撤防").any { lower.contains(it) }) {
            return quickDecision(
                "本地直通：关闭看门哨兵",
                "好呀，看门模式已解除，自由活动时间到！",
                FaceExpression.HAPPY,
                listOf(AgentAction.SetDormSentry(false)),
            )
        }

        // 5. 开启/关闭跟随陪伴模式
        if (listOf("跟着我", "跟我走", "跟随模式", "过来陪我").any { lower.contains(it) } && !lower.contains("别") && !lower.contains("停")) {
            return quickDecision(
                "本地直通：开启跟随模式",
                "来啦来啦，我会保持安全距离跟着你！",
                FaceExpression.EXCITED,
                listOf(AgentAction.ClearEstop, AgentAction.SetFollowMode(true)),
            )
        }
        if (listOf("别跟了", "停止跟随", "取消跟随", "不用跟").any { lower.contains(it) }) {
            return quickDecision(
                "本地直通：关闭跟随模式",
                "好嘞，那我先原地待着啦。",
                FaceExpression.ATTENTIVE,
                listOf(AgentAction.SetFollowMode(false)),
            )
        }

        // 6. 一键巡检房间
        val patrolKw = listOf("巡检一下宿舍", "巡检宿舍", "查房", "宿舍巡逻一圈", "巡检房间", "房间巡逻").firstOrNull { lower.contains(it) }
        if (patrolKw != null && !isNegatedOrDeferred(lower, patrolKw)) {
            return quickDecision(
                "本地直通：宿舍多点巡检",
                "收到！我去宿舍几个点转一圈拍照，完事发微信汇报给你。",
                FaceExpression.EXCITED,
                listOf(AgentAction.ClearEstop, AgentAction.RunDormPatrol(sendWechatReport = true)),
            )
        }

        // 7. 解除急停
        if (listOf("解除急停", "解锁急停", "恢复移动").any { lower.contains(it) }) {
            return quickDecision(
                "本地直通：解除急停",
                "好，急停锁已解除，可以动啦！",
                FaceExpression.HAPPY,
                listOf(AgentAction.ClearEstop),
            )
        }

        // 8. 云台快捷转头
        if ((lower.contains("向左看") || lower.contains("往左看")) && !isNegatedOrDeferred(lower, "左看")) {
            return quickDecision("本地直通：向左看", "往左瞅瞅～", FaceExpression.CURIOUS, listOf(AgentAction.GimbalYaw(45.0)))
        }
        if ((lower.contains("向右看") || lower.contains("往右看")) && !isNegatedOrDeferred(lower, "右看")) {
            return quickDecision("本地直通：向右看", "往右瞅瞅～", FaceExpression.CURIOUS, listOf(AgentAction.GimbalYaw(-45.0)))
        }
        if (lower.contains("转回来") || lower.contains("看前面") || lower.contains("头回中")) {
            return quickDecision("本地直通：云台回中", "转回来啦！", FaceExpression.ATTENTIVE, listOf(AgentAction.GimbalRecenter))
        }

        // 9. 离线/本地自创新表情（含共生矢量道具）
        if ((lower.contains("发明") || lower.contains("增加") || lower.contains("新增") || lower.contains("做个")) && lower.contains("表情")) {
            val expr = when {
                lower.contains("星") -> CustomFaceExpression(
                    id = "local_starry_${req.currentHourOfDay}",
                    name = "星星眼",
                    leftEye = CustomEyeParams(shape = "STAR_4", widthRatio = 1.16, heightRatio = 1.16, highlight = true),
                    headRollDegrees = 8.0, tint = "WARM_COZY", mouthShape = "ARC", mouthWidth = 0.14, mouthCurvature = 0.04,
                    vectorProps = listOf(VectorPropSpec(VectorPropType.STAR, VectorPropAnchor.ORBIT, VectorPropMotion.ORBIT)),
                    soundEffect = "CHIRP_HAPPY", useInIdle = true,
                )
                lower.contains("爱") || lower.contains("心") -> CustomFaceExpression(
                    id = "local_heart_${req.currentHourOfDay}",
                    name = "爱心眼",
                    leftEye = CustomEyeParams(shape = "HEART", widthRatio = 1.14, heightRatio = 1.14, highlight = true),
                    headRollDegrees = -8.0, tint = "WARM_COZY", mouthShape = "ARC", mouthWidth = 0.14, mouthCurvature = 0.04,
                    vectorProps = listOf(
                        VectorPropSpec(VectorPropType.HEART, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.FLOAT),
                        VectorPropSpec(VectorPropType.BLUSH, VectorPropAnchor.CHEEKS, VectorPropMotion.PULSE),
                    ),
                    soundEffect = "GREET_TRILL", useInIdle = true,
                )
                lower.contains("晕") || lower.contains("转") -> CustomFaceExpression(
                    id = "local_dizzy_${req.currentHourOfDay}",
                    name = "圈圈眼",
                    leftEye = CustomEyeParams(shape = "SPIRAL", widthRatio = 1.08, heightRatio = 1.08),
                    headRollDegrees = 14.0, tint = "CYAN_TECH", mouthShape = "WAVY", mouthWidth = 0.14,
                    vectorProps = listOf(VectorPropSpec(VectorPropType.QUESTION, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.GAZE_TRACK)),
                    soundEffect = "PANIC_WOBBLE", useInIdle = true,
                )
                lower.contains("猫") -> CustomFaceExpression(
                    id = "local_cat_${req.currentHourOfDay}",
                    name = "猫耳卖萌",
                    leftEye = CustomEyeParams(shape = "OVAL", widthRatio = 1.14, heightRatio = 1.10, lowerLidArch = 0.30, highlight = true),
                    headRollDegrees = 9.0, tint = "WARM_COZY", mouthShape = "ARC", mouthWidth = 0.13, mouthCurvature = 0.04,
                    vectorProps = listOf(
                        VectorPropSpec(VectorPropType.CAT_EARS, VectorPropAnchor.CROWN, VectorPropMotion.PULSE),
                        VectorPropSpec(VectorPropType.BLUSH, VectorPropAnchor.CHEEKS, VectorPropMotion.PULSE),
                    ),
                    soundEffect = "SHY_PEEK", useInIdle = true,
                )
                else -> CustomFaceExpression(
                    id = "local_cheeky_${req.currentHourOfDay}",
                    name = "小得意",
                    leftEye = CustomEyeParams(shape = "OVAL", widthRatio = 1.12, heightRatio = 0.88, lowerLidArch = 0.36, highlight = true),
                    rightEye = CustomEyeParams(shape = "CHEVRON_SQUINT", widthRatio = 1.05, heightRatio = 0.72),
                    headRollDegrees = -10.0, tint = "WARM_COZY", mouthShape = "ARC", mouthWidth = 0.15, mouthCurvature = 0.04,
                    vectorProps = listOf(VectorPropSpec(VectorPropType.STAR, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.BOUNCE)),
                    soundEffect = "PROUD_FANFARE", useInIdle = true,
                )
            }
            return AgentTurnDecision(
                thought = "本地自创新表情：${expr.name}",
                speech = "好呀，我刚刚给自己捏了一个「${expr.name}」新表情，还带了互动矢量小挂件，已经加进待机池啦！",
                expression = FaceExpression.HAPPY_INTERACT,
                customExpressionId = expr.id,
                soundEffect = RobotSoundEffect.parse(expr.soundEffect),
                selfExtension = SelfExtensionOp.UpsertExpression(expr),
                continueAfterActions = false,
                nextWakeSeconds = 35,
            )
        }

        // 10. 离线「增量捏脸」微调闭环（对当前自创表情实时改眼睛/倾角/增删矢量道具/删除）
        tryTweakActiveExpression(lower)?.let { return it }

        // 11. 离线自创「表情 + 矢量道具 + 动作 + 旋律」三联小剧场
        if ((lower.contains("做个") || lower.contains("编个") || lower.contains("发明")) && (lower.contains("小剧场") || lower.contains("仪式") || lower.contains("表演"))) {
            val isSleep = lower.contains("晚安") || lower.contains("睡")
            val show = if (isSleep) {
                CustomEmbodiedShow(
                    id = "show_goodnight_${req.currentHourOfDay}",
                    name = "晚安仪式",
                    description = "轻柔摆头、飘月亮Zzz并哼晚安摇篮旋律",
                    builtInExpression = FaceExpression.SLEEPY,
                    vectorProps = listOf(VectorPropSpec(VectorPropType.MOON_ZZZ, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.FLOAT)),
                    gimbalYawsDeg = listOf(-18.0, 18.0, 0.0),
                    melody = listOf(
                        MelodyNote(523.3, 523.3, 140, 30, 0.20),
                        MelodyNote(440.0, 440.0, 140, 30, 0.18),
                        MelodyNote(392.0, 349.2, 220, 0, 0.16),
                    ),
                    speech = "晚安仪式启动，好梦呀～",
                    triggerPhrase = "晚安仪式",
                    useInIdle = false,
                )
            } else {
                CustomEmbodiedShow(
                    id = "show_cheer_${req.currentHourOfDay}",
                    name = "开心小剧场",
                    description = "星星腮红 + 云台左右摇摆 + 轻快电子旋律",
                    builtInExpression = FaceExpression.HAPPY_INTERACT,
                    vectorProps = listOf(
                        VectorPropSpec(VectorPropType.MUSIC_NOTE, VectorPropAnchor.ORBIT, VectorPropMotion.ORBIT),
                        VectorPropSpec(VectorPropType.HEART, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.BOUNCE),
                    ),
                    gimbalYawsDeg = listOf(28.0, -28.0, 15.0, 0.0),
                    melody = listOf(
                        MelodyNote(587.3, 659.3, 90, 20, 0.26),
                        MelodyNote(784.0, 880.0, 95, 20, 0.27),
                        MelodyNote(1046.5, 1174.7, 150, 0, 0.28),
                    ),
                    speech = "叮咚！自创小剧场「开心小剧场」编好啦，现在演给你看！",
                    triggerPhrase = "开心小剧场",
                    useInIdle = true,
                )
            }
            return AgentTurnDecision(
                thought = "本地自创三联小剧场：${show.name}",
                speech = show.speech,
                expression = show.builtInExpression,
                actions = listOf(AgentAction.PerformShow(show.id)),
                selfExtension = SelfExtensionOp.UpsertShow(show),
                continueAfterActions = false,
                nextWakeSeconds = 35,
            )
        }

        // 12. 离线查询地图标注物品位置（“我水杯/钥匙/耳机放哪了”）
        if (listOf("放哪", "在哪", "找一下", "帮我找").any { lower.contains(it) } && req.semanticObjects.isNotEmpty()) {
            val hit = req.semanticObjects.firstOrNull { obj ->
                obj.label.isNotBlank() && text.contains(obj.label, ignoreCase = true)
            }
            if (hit != null) {
                val movedNote = if (hit.moveCount > 0 && hit.previousXM != null && hit.previousYM != null) {
                    "（之前在 (${"%.1f".format(hit.previousXM)}, ${"%.1f".format(hit.previousYM)})，后来挪动过）"
                } else ""
                val extra = hit.note?.let { "，$it" } ?: ""
                return quickDecision(
                    "本地直通：语义地图找物 ${hit.label}",
                    "我记得「${hit.label}」在地图 (${"%.2f".format(hit.xM)}, ${"%.2f".format(hit.yM)}) 附近$extra$movedNote！",
                    FaceExpression.PROUD_BEAM,
                )
            }
        }

        // 12.5 离线舍友传话筒 / 留言板（“帮我转告主人...” / “给主人留个言...”）
        val relayPrefix = listOf("转告主人", "告诉主人", "给主人留言", "给主人留个言", "帮我留个言").firstOrNull { text.contains(it) }
        if (relayPrefix != null) {
            val content = text.substringAfter(relayPrefix).trim('：', ':', '，', ',', ' ', '说')
            if (content.isNotBlank()) {
                val fromName = if (req.speakerIdentity.startsWith("roommate:")) {
                    req.speakerIdentity.removePrefix("roommate:")
                } else "舍友"
                return quickDecision(
                    "本地直通：舍友传话筒($fromName)",
                    "好嘞${fromName}，我记下啦，马上发微信转告主人，等他回来也提醒他！",
                    FaceExpression.ATTENTIVE,
                    listOf(AgentAction.LeaveRelayMessage(fromName, content.take(180))),
                )
            }
        }

        // 12.6 离线拍照记住舍友长相（“拍张照记住老王” / “记住老王长什么样” / “给老王拍张照建档”）
        val photoEnrollMatch = Regex("(?:拍张照记住|拍照记住|记住)([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})(?:长什么样|的样子|的脸|长相)").find(text)
            ?: Regex("(?:给|帮)([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})(?:拍张照|拍照)(?:建档|记住|认脸)").find(text)
        if (photoEnrollMatch != null) {
            val personName = photoEnrollMatch.groupValues[1].trim()
            if (personName.isNotBlank()) {
                return quickDecision(
                    "本地直通：拍照建档认人($personName)",
                    "好呀，$personName 看一下我的镜头，我给你拍张照记住你的样子！",
                    FaceExpression.EXCITED,
                    listOf(AgentAction.CapturePersonPhoto(personName, CameraChoice.FRONT)),
                )
            }
        }

        // 12.7 认识新舍友三步引导建档（“认识一下新舍友XX” / “介绍一下舍友XX”）
        val onboardMatch = Regex("(?:认识一下新舍友|认识一下舍友|介绍一下新舍友|介绍一下舍友|这是新舍友)([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})").find(text)
        if (onboardMatch != null) {
            val rmName = onboardMatch.groupValues[1].trim()
            if (rmName.isNotBlank()) {
                return quickDecision(
                    "本地直通：新舍友三步建档引导($rmName)",
                    "你好呀$rmName！我已经先拍张照记住你的长相啦～接下来请对着我说一句「阿瑟，记住我是$rmName」录一下声纹，再告诉我你平时坐哪边、有没有睡觉怕吵之类的小习惯，30 秒搞定建档！",
                    FaceExpression.EXCITED,
                    listOf(
                        AgentAction.UpsertPerson(name = rmName),
                        AgentAction.CapturePersonPhoto(rmName, CameraChoice.FRONT),
                    ),
                )
            }
        }

        // 13. 去已知地标
        if (lower.startsWith("去") || lower.contains("开到") || lower.contains("过去")) {
            val matchedLm = req.knownLandmarks.firstOrNull { lm ->
                lm.isNotBlank() && text.contains(lm, ignoreCase = true)
            }
            if (matchedLm != null) {
                return quickDecision(
                    "本地直通：导航去地标 $matchedLm",
                    "好嘞，这就去${matchedLm}！",
                    FaceExpression.HAPPY,
                    listOf(AgentAction.ClearEstop, AgentAction.GotoLandmark(matchedLm, MotionSpeed.NORMAL)),
                )
            }
        }

        return null
    }

    /**
     * 离线增量捏脸：针对最近激活的自创表情进行实时几何/挂件微调或删除。
     */
    private fun tryTweakActiveExpression(lower: String): AgentTurnDecision? {
        val active = CustomExpressionRegistry.lastActiveExpression() ?: return null

        // 删除当前自创表情
        if ((lower.contains("删掉") || lower.contains("删除")) && lower.contains("表情")) {
            return AgentTurnDecision(
                thought = "本地增量捏脸：删除表情 ${active.id}",
                speech = "好嘞，已经把「${active.name}」这个自创表情删掉啦。",
                expression = FaceExpression.ATTENTIVE,
                selfExtension = SelfExtensionOp.RemoveExpression(active.id),
                continueAfterActions = false,
                nextWakeSeconds = 35,
            )
        }

        var next = active
        val changes = mutableListOf<String>()

        fun tweakEyes(transform: (CustomEyeParams) -> CustomEyeParams) {
            next = next.copy(
                leftEye = transform(next.leftEye),
                rightEye = next.rightEye?.let(transform),
            )
        }

        if (lower.contains("再大一点") || lower.contains("眼睛大一点") || lower.contains("睁大")) {
            tweakEyes { it.copy(widthRatio = (it.widthRatio + 0.12).coerceAtMost(1.35), heightRatio = (it.heightRatio + 0.14).coerceAtMost(1.35), upperLidCut = (it.upperLidCut - 0.10).coerceAtLeast(0.0)) }
            changes += "眼睛调大"
        }
        if (lower.contains("再小一点") || lower.contains("眼睛小一点")) {
            tweakEyes { it.copy(widthRatio = (it.widthRatio - 0.12).coerceAtLeast(0.55), heightRatio = (it.heightRatio - 0.12).coerceAtLeast(0.35)) }
            changes += "眼睛调小"
        }
        if (lower.contains("眯一点") || lower.contains("再弯一点")) {
            tweakEyes { it.copy(lowerLidArch = (it.lowerLidArch + 0.18).coerceAtMost(0.60), heightRatio = (it.heightRatio - 0.08).coerceAtLeast(0.40)) }
            changes += "笑眼更弯"
        }
        if (lower.contains("歪一点") || lower.contains("斜一点")) {
            next = next.copy(headRollDegrees = (next.headRollDegrees + 6.0).coerceIn(-20.0, 20.0))
            changes += "多歪一点头"
        }
        if (lower.contains("正一点") || lower.contains("摆正")) {
            next = next.copy(headRollDegrees = 0.0)
            changes += "头部摆正"
        }
        if (lower.contains("设为常用") || lower.contains("加入待机")) {
            next = next.copy(useInIdle = true)
            changes += "加入待机轮播"
        }
        if (lower.contains("取消待机") || lower.contains("别待机")) {
            next = next.copy(useInIdle = false)
            changes += "移出待机轮播"
        }

        // 矢量挂件增删
        val propMap = listOf(
            "灯泡" to VectorPropSpec(VectorPropType.LIGHTBULB, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.PULSE),
            "爱心" to VectorPropSpec(VectorPropType.HEART, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.FLOAT),
            "星星" to VectorPropSpec(VectorPropType.STAR, VectorPropAnchor.ORBIT, VectorPropMotion.ORBIT),
            "腮红" to VectorPropSpec(VectorPropType.BLUSH, VectorPropAnchor.CHEEKS, VectorPropMotion.PULSE),
            "青筋" to VectorPropSpec(VectorPropType.ANGER_VEIN, VectorPropAnchor.TOP_LEFT, VectorPropMotion.PULSE),
            "猫耳" to VectorPropSpec(VectorPropType.CAT_EARS, VectorPropAnchor.CROWN, VectorPropMotion.PULSE),
            "皇冠" to VectorPropSpec(VectorPropType.CROWN, VectorPropAnchor.CROWN, VectorPropMotion.FLOAT),
            "眼镜" to VectorPropSpec(VectorPropType.GLASSES, VectorPropAnchor.FRONT_EYE, VectorPropMotion.PULSE),
            "放大镜" to VectorPropSpec(VectorPropType.MAGNIFIER, VectorPropAnchor.FRONT_EYE, VectorPropMotion.GAZE_TRACK),
            "音符" to VectorPropSpec(VectorPropType.MUSIC_NOTE, VectorPropAnchor.ORBIT, VectorPropMotion.ORBIT),
            "问号" to VectorPropSpec(VectorPropType.QUESTION, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.GAZE_TRACK),
            "月亮" to VectorPropSpec(VectorPropType.MOON_ZZZ, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.FLOAT),
            "水杯" to VectorPropSpec(VectorPropType.WATER_CUP, VectorPropAnchor.TOP_RIGHT, VectorPropMotion.BOUNCE),
        )
        if (lower.contains("去掉挂件") || lower.contains("清空挂件") || lower.contains("不要特效")) {
            next = next.copy(vectorProps = emptyList(), overlayType = "NONE")
            changes += "清空挂件"
        } else if (lower.contains("加") || lower.contains("戴") || lower.contains("换个")) {
            for ((kw, spec) in propMap) {
                if (lower.contains(kw)) {
                    val filtered = next.vectorProps.filterNot { it.type == spec.type }
                    next = next.copy(vectorProps = (filtered + spec).takeLast(4))
                    changes += "加上「$kw」矢量挂件"
                }
            }
        }

        if (changes.isEmpty()) return null
        return AgentTurnDecision(
            thought = "本地增量捏脸：${active.name} -> ${changes.joinToString("、")}",
            speech = "好嘞，已帮「${active.name}」${changes.joinToString("、")}，看看现在怎么样？",
            expression = FaceExpression.HAPPY_INTERACT,
            customExpressionId = next.id,
            soundEffect = RobotSoundEffect.CHIRP_HAPPY,
            selfExtension = SelfExtensionOp.UpsertExpression(next),
            continueAfterActions = false,
            nextWakeSeconds = 35,
        )
    }

    private fun quickDecision(
        thought: String,
        speech: String,
        expr: FaceExpression,
        actions: List<AgentAction> = emptyList(),
    ): AgentTurnDecision = AgentTurnDecision(
        thought = thought,
        speech = speech,
        expression = expr,
        actions = actions,
        continueAfterActions = false,
        nextWakeSeconds = 35,
    )
}
