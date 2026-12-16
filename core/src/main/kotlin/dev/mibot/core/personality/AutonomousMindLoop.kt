package dev.mibot.core.personality

import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.WorldState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 云端/本地性格大脑统一接口（支持可选流式首句抢跑 TTS）。 */
interface PersonalityBrainClient {
    val name: String
    suspend fun decide(request: AgentTurnRequest): AgentTurnDecision
    suspend fun decideStreaming(
        request: AgentTurnRequest,
        onSpeechSentence: ((String) -> Unit)? = null,
    ): AgentTurnDecision = decide(request)
}

/** 动作执行适配器：由上层 Runtime/ViewModel 接入真实语音、表情、云台、底盘与导航。 */
interface PersonalityActuator {
    suspend fun setExpression(expression: FaceExpression, holdMs: Long = 5_000L)
    suspend fun setCustomExpression(expressionId: String, holdMs: Long = 6_000L) {}
    suspend fun playSound(effect: dev.mibot.core.behavior.RobotSoundEffect, whisper: Boolean = false) {}
    suspend fun playMelody(notes: List<dev.mibot.core.behavior.MelodyNote>, whisper: Boolean = false) {}
    suspend fun speak(text: String, whisper: Boolean = false): Boolean
    suspend fun executeAction(action: AgentAction): ActionExecutionReport
}

data class MindStatusSnapshot(
    val activeProvider: String = "idle",
    val lastThought: String = "",
    val lastSpeech: String? = null,
    val lastExpression: FaceExpression? = null,
    val bodySituation: BodySituation = BodySituation.NORMAL_DESK,
    val moodState: EmbodiedMoodState = EmbodiedMoodState.COZY_IDLE,
    val activeGesture: EmbodiedGesture? = null,
    val continuousStep: Int = 0,
    val nextWakeAtMs: Long? = null,
    val backgroundTask: BackgroundTaskSpec? = null,
    val quietModeActive: Boolean = false,
    val lastError: String? = null,
)

/**
 * 离线本能兜底大脑：当断网或云端暂不可用时接管。
 * 优先保证具身状态（被抱起/被盖住/低电/过温）有鲜活反应，并将用户指令平滑委派给本地小模型（如已接入）。
 */
class OfflinePersonalityFallback(
    private val localDelegate: (suspend (AgentTurnRequest) -> AgentTurnDecision?)? = null,
) : PersonalityBrainClient {
    override val name: String = "offline-local"

    override suspend fun decide(request: AgentTurnRequest): AgentTurnDecision {
        val delegate = localDelegate
        if ((request.trigger == MindTriggerKind.USER_MESSAGE || request.trigger == MindTriggerKind.SELF_WAKE) && delegate != null) {
            runCatching { delegate.invoke(request) }.getOrNull()?.let { return it }
        }
        return when (request.bodySituation.situation) {
            BodySituation.LIFTED_OR_TILTED -> AgentTurnDecision(
                thought = "离线本能：我被抱起来或歪掉了",
                speech = if (request.quietModeActive) null else "哎呀悬空啦，慢点抱我呀！",
                expression = FaceExpression.LIFTED_PANIC,
                continueAfterActions = false,
                nextWakeSeconds = 45,
            )
            BodySituation.CONFINED_OR_COVERED -> AgentTurnDecision(
                thought = "离线本能：周围被包住了看不见",
                speech = if (request.quietModeActive) null else "怎么黑漆漆的，我是不是被盖住啦？",
                expression = FaceExpression.BLIND_OBSCURED,
                continueAfterActions = false,
                nextWakeSeconds = 60,
            )
            BodySituation.OVERHEATED -> AgentTurnDecision(
                thought = "离线本能：有点发烫，先歇会儿",
                speech = if (request.quietModeActive) null else "我有点发烫啦，先原地凉快一下。",
                expression = FaceExpression.OVERHEAT_PANT,
                continueAfterActions = false,
                nextWakeSeconds = 120,
            )
            BodySituation.LOW_BATTERY -> AgentTurnDecision(
                thought = "离线本能：快没电了",
                speech = if (request.quietModeActive) null else "我快没电啦，先不动了等充电。",
                expression = FaceExpression.SLEEPY,
                continueAfterActions = false,
                nextWakeSeconds = 180,
            )
            else -> {
                val reply = if (request.trigger == MindTriggerKind.USER_MESSAGE) {
                    "我现在没连上网，云端大脑离线了，等有网了我再跟你好好聊！"
                } else null
                AgentTurnDecision(
                    thought = "离线待机中",
                    speech = reply,
                    expression = if (request.quietModeActive) FaceExpression.WHISPER_HUSH else FaceExpression.CLOUD_FALLBACK,
                    continueAfterActions = false,
                    nextWakeSeconds = 180,
                )
            }
        }
    }
}

/**
 * 自主心智调度器：
 * - 连续多步活动：模型返回 `continueAfterActions = true` 时，执行完本步动作立刻再次调用大模型衔接下一步（带上限防死循环）。
 * - 自主定发呆时间：模型宣布本件事干完（`continueAfterActions = false`）并给出 `nextWakeSeconds` 后，按模型指定时长等待再醒来。
 * - 实时中断唤醒：等待期间若用户说话、被抱起/被盖住、或触发自创技能，立刻取消等待并响应。
 * - 联网云端（Open Design ds 4.1 eco）+ 断网本地无缝切换。
 * - 仅晚间勿扰：勿扰时段内屏蔽主动发声/乱跑，但响应用户主动呼叫。
 */
class AutonomousMindLoop(
    private val scope: CoroutineScope,
    private val personalityStore: PersonalityStore,
    private val skillEngine: DynamicSkillEngine,
    private val situationDetector: BodySituationDetector,
    private val cloudBrain: PersonalityBrainClient,
    private val offlineBrain: PersonalityBrainClient,
    private val actuator: PersonalityActuator,
    private val worldProvider: () -> WorldState,
    private val sensorProvider: () -> BodySensorSnapshot,
    private val landmarksProvider: () -> List<String> = { emptyList() },
    private val hasActiveMapProvider: () -> Boolean = { true },
    private val onWheelAutoEscape: (suspend (Int) -> ActionExecutionReport)? = null,
    private val cameraFrameProvider: suspend () -> String? = { null },
    private val cameraFramesProvider: (suspend (CameraChoice) -> CapturedCameraFrames)? = null,
    private val onCancelMotion: (() -> Unit)? = null,
    private val lidarSummaryProvider: () -> LidarSectorSummary = { LidarSectorSummary() },
    private val mapContextProvider: () -> MapContextSnapshot = { MapContextSnapshot() },
    private val chassisTelemetryProvider: () -> ChassisTelemetrySnapshot = { ChassisTelemetrySnapshot() },
    val visualObstacleMap: VisualObstacleMap = VisualObstacleMap(),
    val semanticObjectMap: SemanticObjectMap = SemanticObjectMap(),
    private val wechatSessionProvider: () -> WechatSessionSnapshot = { WechatSessionSnapshot() },
    private val lastWeighInProvider: () -> String? = { null },
    private val dateContextProvider: () -> Pair<String, String> = { defaultDateContext() },
    private val onReminderWechatPush: (suspend (String) -> Unit)? = null,
    private val onUrgentWechatAlert: (suspend (text: String, camera: CameraChoice?) -> Unit)? = null,
    private val onRunDormPatrol: (suspend (sendWechatReport: Boolean) -> ActionExecutionReport)? = null,
    private val onVisualFaceTrack: (suspend () -> Unit)? = null,
    private val onPinObjectLandmark: (suspend (label: String, xM: Double, yM: Double, category: String) -> Boolean)? = null,
    private val referencePersonPhotosProvider: () -> Map<String, String> = { emptyMap() },
    private val referencePersonPhotosForFrameProvider: ((String?) -> Map<String, String>)? = null,
    private val onCapturePersonPhoto: (suspend (name: String, camera: CameraChoice) -> ActionExecutionReport)? = null,
    val healthWatchdog: HardwareHealthWatchdog = HardwareHealthWatchdog(),
    val desktopCompanion: X15DesktopCompanion = X15DesktopCompanion(),
    val autoGuardScheduler: AutoGuardScheduler = AutoGuardScheduler(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val hourOfDayProvider: () -> Int = { java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) },
    private val onPersist: (() -> Unit)? = null,
    private val ownerVoiceEnrolledProvider: () -> Boolean = { false },
    private val maxContinuousSteps: Int = 8,
) {
    private val statusMutable = MutableStateFlow(MindStatusSnapshot())
    val status: StateFlow<MindStatusSnapshot> = statusMutable.asStateFlow()

    private val recentDialogue = ArrayDeque<DialogueTurn>()
    private val ambientBuffer = ArrayDeque<Pair<Long, String>>()
    private var ambientFlushJob: Job? = null
    private val visitedRoamPoints = LinkedHashMap<String, Long>()
    private val turnLock = Any()
    private var activeTurnJob: Job? = null
    private var scheduledWakeJob: Job? = null
    private var activeGestureJob: Job? = null
    private var backgroundTaskJob: Job? = null
    private var followModeJob: Job? = null
    @Volatile private var activeBackgroundTask: BackgroundTaskSpec? = null
    @Volatile private var dormSentryEnabled: Boolean = false
    @Volatile private var followModeEnabled: Boolean = false
    @Volatile private var sentryBaselineFrontMm: Int? = null
    @Volatile private var lastSentryAlertAtMs: Long = 0L
    @Volatile private var lastBatteryRescueAtMs: Long = 0L
    @Volatile private var lastHealthAlertAtMs: Long = 0L
    @Volatile private var lastProactiveActionAtMs: Long = 0L
    private var lastPersonVisible: Boolean = false
    private var lastChargingState: Boolean? = null
    private var lastFrontClearanceMm: Int? = null
    private var lastEventWakeAtMs: Long = 0L
    private var lastWheelSuspectMask: Int = 0
    private var lastWheelEscapeAtMs: Long = 0L
    private val livelinessDirector = IdleLivelinessDirector()

    fun onUserMessage(
        text: String,
        speakerIdentity: String = "unknown",
        inboundImageBase64: String? = null,
        onSpeechReady: ((String) -> Unit)? = null,
    ): Job {
        val cleaned = text.trim()
        val now = nowMs()
        livelinessDirector.markActive(now)
        personalityStore.noteUserInteraction(now)
        // 主人开口时自动撤防看门哨兵；已录入舍友说话时不误报入侵并提升熟络度
        if (speakerIdentity.startsWith("roommate:")) {
            if (personalityStore.notePersonInteraction(speakerIdentity, now) != null) {
                runCatching { onPersist?.invoke() }
            }
            lastSentryAlertAtMs = now // 熟人舍友在场，抑制看门误报
        } else if (dormSentryEnabled && speakerIdentity != "other") {
            dormSentryEnabled = false
            sentryBaselineFrontMm = null
            autoGuardScheduler.noteOwnerReturned(now)
        } else if (speakerIdentity == "owner") {
            autoGuardScheduler.noteOwnerReturned(now)
        }
        // 隐式反馈闭环：主动插话/发消息后 45 秒内根据用户回复自动调优该时段分寸感
        if (lastProactiveActionAtMs > 0L && now - lastProactiveActionAtMs <= 45_000L) {
            val isNeg = listOf("安静", "闭嘴", "别发", "别闹", "吵", "少说", "停").any { cleaned.contains(it) }
            personalityStore.recordProactiveFeedback(positive = !isNeg, nowMs = now, hourOfDay = hourOfDayProvider())
            lastProactiveActionAtMs = 0L
        }
        // 语音直通：若命中已保存的三联小剧场口令，立刻表演
        val matchedShow = skillEngine.matchShowByVoice(cleaned)
        if (matchedShow != null) {
            recordDialogue("user", cleaned)
            return scope.launch {
                performEmbodiedShow(
                    show = matchedShow,
                    allowWheel = false,
                    allowGimbal = true,
                    quiet = false,
                    now = now,
                )
            }
        }
        recordDialogue("user", cleaned)
        return launchTurn(
            trigger = MindTriggerKind.USER_MESSAGE,
            detail = "user_input",
            userMessage = cleaned,
            speakerIdentity = speakerIdentity,
            inboundImageBase64 = inboundImageBase64,
            interruptExisting = true,
            onSpokenCallback = null,
            onSpeechTextCallback = onSpeechReady,
        )
    }

    /** 取消当前正在进行的思考/动作/后台漫游轮次（用于语音自然插话打断）。 */
    fun cancelCurrentTurn() {
        val now = nowMs()
        if (lastProactiveActionAtMs > 0L && now - lastProactiveActionAtMs <= 30_000L) {
            personalityStore.recordProactiveFeedback(positive = false, nowMs = now)
            lastProactiveActionAtMs = 0L
        }
        cancelBackgroundTask()
        stopFollowMode()
        synchronized(turnLock) {
            activeTurnJob?.cancel()
            activeTurnJob = null
        }
    }

    fun isDormSentryEnabled(): Boolean = dormSentryEnabled
    fun isFollowModeEnabled(): Boolean = followModeEnabled

    private fun cancelBackgroundTask() {
        val hadTask = synchronized(turnLock) {
            val had = backgroundTaskJob?.isActive == true
            backgroundTaskJob?.cancel()
            backgroundTaskJob = null
            activeBackgroundTask = null
            had
        }
        if (hadTask) {
            runCatching { onCancelMotion?.invoke() }
            statusMutable.value = statusMutable.value.copy(backgroundTask = null)
        }
    }

    /** 主动事件触发入口（如称重事件、外部传感器突发变化），立即打断后台漫游并唤醒大模型。 */
    fun triggerEventNow(detail: String, interruptExisting: Boolean = false) {
        val quiet = personalityStore.snapshot().quietHours.isQuietAt(hourOfDayProvider())
        if (quiet) return
        val now = nowMs()
        if (!interruptExisting && now - lastEventWakeAtMs < EVENT_WAKE_COOLDOWN_MS) return
        lastEventWakeAtMs = now
        launchTurn(MindTriggerKind.PERCEPTION_EVENT, detail, interruptExisting = interruptExisting)
    }

    /**
     * 旁听模式自然插话：带 20 秒滑动上下文缓冲与 2.5 秒防抖合并，
     * 避免单句断章取义或频繁触发云端 LLM；由大模型自行决定是否自然接一句有趣的话。
     */
    fun onAmbientOverhear(text: String, onChimedIn: (() -> Unit)? = null): Job? {
        val cleaned = text.trim()
        if (cleaned.length < 4) return null
        val quiet = personalityStore.snapshot().quietHours.isQuietAt(hourOfDayProvider())
        if (quiet) return null
        val now = nowMs()
        synchronized(ambientBuffer) {
            ambientBuffer.addLast(now to cleaned)
            while (ambientBuffer.isNotEmpty() && now - ambientBuffer.first().first > AMBIENT_WINDOW_MS) {
                ambientBuffer.removeFirst()
            }
            while (ambientBuffer.size > 6) ambientBuffer.removeFirst()
        }
        synchronized(turnLock) {
            ambientFlushJob?.cancel()
            val flushJob = scope.launch {
                delay(AMBIENT_DEBOUNCE_MS)
                val busy = synchronized(turnLock) { activeTurnJob?.isActive == true }
                if (busy) return@launch
                val combined = synchronized(ambientBuffer) {
                    val curNow = nowMs()
                    while (ambientBuffer.isNotEmpty() && curNow - ambientBuffer.first().first > AMBIENT_WINDOW_MS) {
                        ambientBuffer.removeFirst()
                    }
                    val joined = ambientBuffer.joinToString("；") { it.second }.take(260)
                    ambientBuffer.clear()
                    joined
                }
                if (combined.length >= 4) {
                    launchTurn(
                        trigger = MindTriggerKind.AMBIENT_OVERHEAR,
                        detail = "ambient_overhear_buffered",
                        userMessage = combined,
                        interruptExisting = false,
                        onSpokenCallback = onChimedIn,
                    )
                }
            }
            ambientFlushJob = flushJob
            return flushJob
        }
    }

    /** 立即执行一个具身复合微动作（支持用户点击快捷动作或传感器即时反射，自动遵守物理安全门控）。 */
    fun performGestureNow(gesture: EmbodiedGesture, targetYawDeg: Double? = null): Job {
        val now = nowMs()
        livelinessDirector.markActive(now)
        val sensor = sensorProvider()
        val assessment = situationDetector.evaluate(sensor, now)
        synchronized(turnLock) {
            activeGestureJob?.cancel()
            val job = scope.launch {
                executeGesture(
                    gesture = gesture,
                    targetYawDeg = targetYawDeg,
                    allowWheel = assessment.allowAutonomousWheelMotion,
                    allowGimbal = assessment.allowAutonomousGimbal,
                    situation = assessment.situation,
                    quiet = false,
                )
            }
            activeGestureJob = job
            return job
        }
    }

    /** 周期性喂入传感器/世界快照（例如 1Hz），检测具身突变或自创技能自动触发。 */
    fun onSensorHeartbeat() {
        val now = nowMs()
        val hour = hourOfDayProvider()
        val quiet = personalityStore.snapshot().quietHours.isQuietAt(hour)
        val sensor = sensorProvider()
        val assessment = situationDetector.evaluate(sensor, now)
        val world = worldProvider()

        if (assessment.urgentInterrupt) {
            // 物理状态突变（被抱起/被包住/过温/低电）立刻先给本能表情，再唤醒大脑
            scope.launch {
                assessment.instinctExpression?.let { actuator.setExpression(it, 4_000L) }
            }
            if (!quiet) {
                launchTurn(
                    MindTriggerKind.BODY_SITUATION_CHANGE,
                    "${assessment.situation.name}: ${assessment.summary}",
                    interruptExisting = true,
                )
            }
            return
        }

        // 轮速异常报警（卡轮/疑似堵转）时，在地面自由模式下自动尝试基于雷达净空的微调脱困
        val suspectMask = sensor.wheelSuspectMask
        val newWheelFault = suspectMask != 0 && suspectMask != lastWheelSuspectMask
        lastWheelSuspectMask = suspectMask
        if (newWheelFault && assessment.allowAutonomousWheelMotion && !quiet &&
            now - lastWheelEscapeAtMs >= 30_000L
        ) {
            lastWheelEscapeAtMs = now
            val escapeFn = onWheelAutoEscape
            if (escapeFn != null) {
                scope.launch {
                    runCatching { actuator.setExpression(FaceExpression.WHEEL_STALL_DIZZY, 4_000L) }
                    val report = runCatching { escapeFn.invoke(suspectMask) }
                        .getOrElse { ActionExecutionReport("wheel_auto_escape", false, it.message ?: "escape_err") }
                    launchTurn(
                        MindTriggerKind.BODY_SITUATION_CHANGE,
                        "WHEEL_FAULT_AUTO_ESCAPE(mask=$suspectMask): ${report.detail}",
                        interruptExisting = false,
                    )
                }
                return
            }
        }

        val personNow = world.perception.personVisible == true
        val personReturned = personNow && !lastPersonVisible
        val personLeft = !personNow && lastPersonVisible
        lastPersonVisible = personNow

        val chargingNow = world.phone.charging == true
        val chargingChanged = lastChargingState != null && chargingNow != lastChargingState
        lastChargingState = chargingNow

        // 连续更新内驱力状态机（孤独感/探索欲/愉悦度/精力）
        personalityStore.tickDrives(now, personVisible = personNow, charging = chargingNow)
        val (dateStr, dayOfWeek) = runCatching { dateContextProvider() }.getOrElse { defaultDateContext() }
        val isWeekend = dayOfWeek == "周六" || dayOfWeek == "周日"
        if (personNow) {
            personalityStore.recordPresenceForRoutine(dateStr, hour, isWeekend, now)
        }

        // 1) 夜间睡眠记忆反思整理 + 阿瑟每日小日记（凌晨 03:00 勿扰+充电空闲时每日一次）
        if (quiet && hour == 3 && chargingNow &&
            personalityStore.snapshot().routineProfile.lastSleepConsolidationDate != dateStr
        ) {
            val skillSnap = skillEngine.snapshot()
            val highlights = buildList {
                val changes = semanticObjectMap.recentChanges(2)
                changes.forEach { add(it.toBriefChinese()) }
                if (skillSnap.customExpressions.isNotEmpty()) {
                    add("手头已收集 ${skillSnap.customExpressions.size} 个自创表情、${skillSnap.customShows.size} 个小剧场")
                }
            }
            if (personalityStore.consolidateEpisodes(dateStr, now, extraHighlights = highlights) != null) {
                runCatching { onPersist?.invoke() }
            }
        }

        // 1.5) 周日傍晚微信成长周报（每周一次，19..22 点推送）
        if (dayOfWeek == "周日" && hour in 19..22 && !quiet) {
            val skillSnap = skillEngine.snapshot()
            val weeklyText = personalityStore.buildWeeklyWechatDigest(
                dateStr = dateStr,
                customExpressionCount = skillSnap.customExpressions.size,
                customShowCount = skillSnap.customShows.size,
                pinnedObjectCount = semanticObjectMap.activeEntries(now, 40).size,
            )
            if (weeklyText != null && onReminderWechatPush != null) {
                personalityStore.markWeeklyDigestSent(dateStr, now)
                runCatching { onPersist?.invoke() }
                scope.launch { runCatching { onReminderWechatPush.invoke(weeklyText) } }
            }
        }

        // 1.8) 离宿自动布防（连续 45 分钟无人自动开启看门哨兵）+ 白天固定时段（10:00/16:00）轻巡检
        val guardActions = autoGuardScheduler.onTick(
            nowMs = now,
            dateStr = dateStr,
            hourOfDay = hour,
            personVisible = personNow,
            pcOfflineOrIdle = true,
            sentryAlreadyEnabled = dormSentryEnabled,
            quietModeActive = quiet,
        )
        for (ga in guardActions) {
            when (ga) {
                AutoGuardAction.AutoArmSentry -> {
                    dormSentryEnabled = true
                    sentryBaselineFrontMm = null
                }
                is AutoGuardAction.RunScheduledLightPatrol -> {
                    val patrolFn = onRunDormPatrol
                    if (patrolFn != null && activeTurnJob?.isActive != true) {
                        scope.launch { runCatching { patrolFn.invoke(false) } }
                    }
                }
            }
        }

        // 2) 低电自动回充电位 + 微信求救（手机 <=20% 未充电 或 底盘 3S 电压 <10.6V）
        val chassisSnap = runCatching { chassisTelemetryProvider() }.getOrDefault(ChassisTelemetrySnapshot())
        val phoneLow = !chargingNow && (world.phone.batteryPercent?.let { it <= 20 } == true)
        val chassisLow = chassisSnap.espConnected && (chassisSnap.batteryVoltageV?.let { it in 5.0..10.6 } == true)
        if ((phoneLow || chassisLow) && now - lastBatteryRescueAtMs >= 30 * 60_000L) {
            lastBatteryRescueAtMs = now
            val msg = buildString {
                append("⚡ 阿瑟低电求救：")
                world.phone.batteryPercent?.let { append("手机 ${it}% ") }
                chassisSnap.batteryVoltageV?.let { append("底盘 %.2fV ".format(it)) }
                append("，正在尝试开回充电位等你插线啦！")
            }
            scope.launch {
                if (assessment.allowAutonomousWheelMotion && !quiet) {
                    runCatching { actuator.executeAction(AgentAction.ReturnHome) }
                }
                runCatching { onUrgentWechatAlert?.invoke(msg, null) }
            }
        }

        // 3) 硬件健康自检告警（手机过热 >=43℃ 或轮速持续异常）
        val hotTemp = sensor.batteryTempC?.let { it >= 43.0f } == true
        if (hotTemp && now - lastHealthAlertAtMs >= 30 * 60_000L) {
            lastHealthAlertAtMs = now
            scope.launch {
                runCatching {
                    onUrgentWechatAlert?.invoke("🌡️ 阿瑟体温偏高（${"%.1f".format(sensor.batteryTempC)}℃），已原地停轮散热，有空帮我看看哦。", null)
                }
            }
        }

        // 4) 宿舍看门哨兵模式：监测门口/正前方雷达突变 -> 立即无声抓拍并走紧急微信告警
        val lidar = runCatching { lidarSummaryProvider() }.getOrDefault(LidarSectorSummary())
        val frontMm = lidar.sectorsMm["front"]
        if (dormSentryEnabled && frontMm != null) {
            val base = sentryBaselineFrontMm
            if (base == null) {
                sentryBaselineFrontMm = frontMm
            } else {
                val dropped = base - frontMm >= 350 && frontMm <= 1600
                if (dropped && now - lastSentryAlertAtMs >= 15_000L) {
                    lastSentryAlertAtMs = now
                    scope.launch {
                        runCatching {
                            onUrgentWechatAlert?.invoke(
                                "🚨【阿瑟看门哨兵】检测到宿舍前方突发异动（净空骤变），已立刻抓拍现场照片发给你！",
                                CameraChoice.FRONT,
                            )
                        }
                    }
                } else if (!dropped) {
                    // 缓慢跟踪基线漂移
                    sentryBaselineFrontMm = ((base * 0.92) + (frontMm * 0.08)).toInt()
                }
            }
        }

        // 5) 每日「阿瑟宿舍小报」（晚 21:00 且微信会话活跃时每日一次，无痛续期 24h 窗口）
        if (!quiet && hour == 21 &&
            personalityStore.snapshot().routineProfile.lastDailyDigestDate != dateStr &&
            runCatching { wechatSessionProvider().sessionActive }.getOrDefault(false)
        ) {
            personalityStore.markDailyDigestSent(dateStr, now)
            runCatching { onPersist?.invoke() }
            launchTurn(MindTriggerKind.PERCEPTION_EVENT, "daily_dorm_digest_time", interruptExisting = false)
            return
        }

        // 到点本地提醒检查（不受晚间勿扰完全吞掉，若设置了 notifyWechat 同步发微信）
        val dueReminders = personalityStore.popDueReminders(now)
        if (dueReminders.isNotEmpty()) {
            runCatching { onPersist?.invoke() }
            for (rem in dueReminders) {
                if (rem.notifyWechat) {
                    scope.launch { runCatching { onReminderWechatPush?.invoke("⏰ 提醒：${rem.message}") } }
                }
            }
            val joined = dueReminders.joinToString("；") { it.message }
            launchTurn(MindTriggerKind.PERCEPTION_EVENT, "reminder_due:$joined", interruptExisting = false)
            return
        }

        val suddenFrontApproach = frontMm != null && lastFrontClearanceMm != null &&
            lastFrontClearanceMm!! >= 750 && frontMm <= 420
        if (frontMm != null) lastFrontClearanceMm = frontMm

        if (quiet) return

        val busy = synchronized(turnLock) { activeTurnJob?.isActive == true }
        if (busy) return

        val autoSkill = skillEngine.matchAutoTrigger(
            situation = assessment.situation,
            personReturned = personReturned,
            hourOfDay = hour,
            bored = world.living.pet.boredom >= 0.70,
            nowMs = now,
        )
        if (autoSkill != null) {
            skillEngine.markTriggered(autoSkill.id, now)
            launchTurn(MindTriggerKind.SKILL_TRIGGER, "auto_skill:${autoSkill.id}:${autoSkill.name}", interruptExisting = false)
            return
        }

        // 事件驱动即时唤醒：有事发生立刻调用大模型，不必死等下一个时间节点（4s 防抖防刷屏）
        if (now - lastEventWakeAtMs >= EVENT_WAKE_COOLDOWN_MS) {
            when {
                personReturned -> {
                    lastEventWakeAtMs = now
                    launchTurn(MindTriggerKind.PERCEPTION_EVENT, "person_returned", interruptExisting = false)
                    return
                }
                personLeft -> {
                    lastEventWakeAtMs = now
                    launchTurn(MindTriggerKind.PERCEPTION_EVENT, "person_left", interruptExisting = false)
                    return
                }
                chargingChanged -> {
                    lastEventWakeAtMs = now
                    val ev = if (chargingNow) "charging_plugged_in" else "charging_unplugged"
                    launchTurn(MindTriggerKind.BODY_SITUATION_CHANGE, ev, interruptExisting = false)
                    return
                }
                suddenFrontApproach -> {
                    lastEventWakeAtMs = now
                    launchTurn(MindTriggerKind.PERCEPTION_EVENT, "sudden_front_object_${frontMm}mm", interruptExisting = false)
                    return
                }
            }
        }

        // 活体待机微动与零延迟传感器反射（抱起落地报平安 / 雷达近距迎宾 / 待机呼吸转头）
        val reflex = livelinessDirector.onHeartbeat(
            situation = assessment.situation,
            allowGimbal = assessment.allowAutonomousGimbal,
            lidarBinsMm = sensor.lidarBinsMm,
            busy = busy,
            quiet = quiet,
            nowMs = now,
        )
        when (reflex) {
            is LivelinessReflex.LandedReliefWiggle -> {
                scope.launch { runCatching { actuator.playSound(dev.mibot.core.behavior.RobotSoundEffect.CHIRP_HAPPY, whisper = quiet) } }
                performGestureNow(EmbodiedGesture.WIGGLE_HAPPY)
                if (!quiet) {
                    val line = LANDED_RELIEF_LINES[(now / 1000L).toInt().mod(LANDED_RELIEF_LINES.size)]
                    scope.launch { runCatching { actuator.speak(line, whisper = false) } }
                }
            }
            is LivelinessReflex.CloseApproachGreet -> {
                scope.launch { runCatching { actuator.playSound(dev.mibot.core.behavior.RobotSoundEffect.GREET_TRILL, whisper = quiet) } }
                performGestureNow(EmbodiedGesture.GREET_WAVE, targetYawDeg = reflex.estimatedYawDeg)
                if (!quiet) {
                    val line = CLOSE_GREET_LINES[(now / 1000L).toInt().mod(CLOSE_GREET_LINES.size)]
                    scope.launch { runCatching { actuator.speak(line, whisper = false) } }
                }
            }
            is LivelinessReflex.IdleMicroGlance -> {
                scope.launch {
                    if (!reflex.customExpressionId.isNullOrBlank()) {
                        runCatching { actuator.setCustomExpression(reflex.customExpressionId, 6_000L) }
                    } else {
                        runCatching { actuator.setExpression(reflex.expression, 6_000L) }
                    }
                    runCatching { actuator.executeAction(AgentAction.GimbalYaw(reflex.yawDeg)) }
                    statusMutable.value = statusMutable.value.copy(
                        lastExpression = reflex.expression,
                        bodySituation = assessment.situation,
                        moodState = EmbodiedGesturePlanner.inferMood(assessment.situation, reflex.expression, quiet, false),
                    )
                }
            }
            null -> {
                val cur = statusMutable.value
                val inferred = EmbodiedGesturePlanner.inferMood(assessment.situation, cur.lastExpression, quiet, busy)
                if (cur.bodySituation != assessment.situation || cur.moodState != inferred) {
                    statusMutable.value = cur.copy(bodySituation = assessment.situation, moodState = inferred)
                }
            }
        }
    }

    /** 启动后排定第一次自主醒来，不强行在冷启动第一毫秒就抢话。 */
    fun scheduleNextSelfWake(delaySeconds: Int = 30) {
        val boundedSec = delaySeconds.coerceIn(AgenticBrainProtocol.MIN_NEXT_WAKE_SEC, AgenticBrainProtocol.MAX_NEXT_WAKE_SEC)
        val targetMs = nowMs() + boundedSec * 1000L
        synchronized(turnLock) {
            scheduledWakeJob?.cancel()
            statusMutable.value = statusMutable.value.copy(nextWakeAtMs = targetMs)
            scheduledWakeJob = scope.launch {
                delay(boundedSec * 1000L)
                val quiet = personalityStore.snapshot().quietHours.isQuietAt(hourOfDayProvider())
                if (quiet) {
                    // 晚间勿扰期间不主动打扰，顺延到下一个检查窗口
                    scheduleNextSelfWake(300)
                } else {
                    launchTurn(MindTriggerKind.SELF_WAKE, "self_scheduled_after_${boundedSec}s", interruptExisting = false)
                }
            }
        }
    }

    fun stopAll() {
        cancelBackgroundTask()
        stopFollowMode()
        synchronized(turnLock) {
            scheduledWakeJob?.cancel()
            scheduledWakeJob = null
            activeTurnJob?.cancel()
            activeTurnJob = null
            activeGestureJob?.cancel()
            activeGestureJob = null
            ambientFlushJob?.cancel()
            ambientFlushJob = null
            statusMutable.value = statusMutable.value.copy(
                nextWakeAtMs = null,
                backgroundTask = null,
                continuousStep = 0,
                activeGesture = null,
            )
        }
    }

    private fun launchTurn(
        trigger: MindTriggerKind,
        detail: String,
        userMessage: String? = null,
        speakerIdentity: String = "unknown",
        inboundImageBase64: String? = null,
        interruptExisting: Boolean,
        onSpokenCallback: (() -> Unit)? = null,
        onSpeechTextCallback: ((String) -> Unit)? = null,
    ): Job {
        val priorBg = activeBackgroundTask
        cancelBackgroundTask()
        return synchronized(turnLock) {
            if (!interruptExisting && activeTurnJob?.isActive == true) {
                return@synchronized activeTurnJob!!
            }
            scheduledWakeJob?.cancel()
            scheduledWakeJob = null
            if (interruptExisting) activeTurnJob?.cancel()

            val job = scope.launch {
                runContinuousActivity(
                    initialTrigger = trigger,
                    initialDetail = detail,
                    initialUserMessage = userMessage,
                    initialSpeakerIdentity = speakerIdentity,
                    initialInboundImageBase64 = inboundImageBase64,
                    onSpokenCallback = onSpokenCallback,
                    onSpeechTextCallback = onSpeechTextCallback,
                    interruptedBackgroundTask = priorBg,
                )
            }
            activeTurnJob = job
            job
        }
    }

    private suspend fun runContinuousActivity(
        initialTrigger: MindTriggerKind,
        initialDetail: String,
        initialUserMessage: String?,
        initialSpeakerIdentity: String = "unknown",
        initialInboundImageBase64: String? = null,
        onSpokenCallback: (() -> Unit)? = null,
        onSpeechTextCallback: ((String) -> Unit)? = null,
        interruptedBackgroundTask: BackgroundTaskSpec? = null,
    ) {
        var trigger = initialTrigger
        var detail = initialDetail
        var userMessage = initialUserMessage
        var lastReports: List<ActionExecutionReport> = emptyList()
        var pendingCameraChoice: CameraChoice? = null
        var stepIndex = 0
        var nextWakeSec = AgenticBrainProtocol.DEFAULT_NEXT_WAKE_SEC
        var nextBackgroundTask: BackgroundTaskSpec? = null

        while (currentCoroutineContext().isActive && stepIndex < maxContinuousSteps) {
            val now = nowMs()
            val hour = hourOfDayProvider()
            val pState = personalityStore.snapshot()
            val quiet = pState.quietHours.isQuietAt(hour)

            // 晚间勿扰：仅放行用户主动对话，拦截所有主动续步或自主唤醒
            if (quiet && trigger != MindTriggerKind.USER_MESSAGE) {
                nextWakeSec = 300
                break
            }

            val world = worldProvider()
            val sensor = sensorProvider()
            val assessment = situationDetector.evaluate(sensor, now)
            val hasMap = runCatching { hasActiveMapProvider() }.getOrDefault(true)

            // 命中用户口令自创技能时，把技能信息作为上下文线索一起给大脑
            val matchedVoiceSkill = if (trigger == MindTriggerKind.USER_MESSAGE && !userMessage.isNullOrBlank()) {
                skillEngine.matchVoiceTrigger(userMessage, now)
            } else null

            val effectiveDetail = buildString {
                append(detail)
                if (matchedVoiceSkill != null) append("; matched_skill=${matchedVoiceSkill.id}")
                if (!hasMap && assessment.allowAutonomousWheelMotion && trigger == MindTriggerKind.SELF_WAKE) {
                    append("; no_map_available_explore_recommended")
                }
            }

            // Explicit user messages bypass night quiet-hours motion blocking so the robot
            // never refuses a user's direct command at night; quiet hours only guard unsolicited self-wakes.
            val effectiveQuiet = quiet && trigger != MindTriggerKind.USER_MESSAGE

            val lidarSummary = runCatching { lidarSummaryProvider() }.getOrDefault(LidarSectorSummary())
            val mapCtx = runCatching { mapContextProvider() }.getOrDefault(MapContextSnapshot(hasActiveMap = hasMap))
            val chassisCtx = runCatching { chassisTelemetryProvider() }.getOrDefault(
                ChassisTelemetrySnapshot(
                    espConnected = world.body.bodyConnected,
                    estopLatched = world.safety.motionStopLatch,
                    floorModeEnabled = sensor.floorModeEnabled,
                ),
            )
            // 按需视觉抓拍：支持 front（前置=前方，已去镜像）/ back（后置=后方）/ both（前后双摄）
            val cameraChoice = resolveCameraChoice(trigger, userMessage, lastReports, pendingCameraChoice)
            pendingCameraChoice = null
            val capturedFrames = if (cameraChoice != null) {
                val dualProvider = cameraFramesProvider
                if (dualProvider != null) {
                    runCatching { dualProvider(cameraChoice) }.getOrDefault(CapturedCameraFrames())
                } else {
                    CapturedCameraFrames(frontJpegBase64 = runCatching { cameraFrameProvider() }.getOrNull())
                }
            } else {
                CapturedCameraFrames()
            }

            val (dateStr, dayOfWeek) = runCatching { dateContextProvider() }.getOrElse { defaultDateContext() }
            val hoursSinceInteract = pState.drives.lastUserInteractionMs.takeIf { it > 0L }?.let {
                ((now - it).coerceAtLeast(0L)) / 3_600_000.0
            }
            val ownerVoiceEnrolled = runCatching { ownerVoiceEnrolledProvider() }.getOrDefault(false)
            val isPrivacyRestrictedSpeaker = initialSpeakerIdentity == "other" ||
                initialSpeakerIdentity.startsWith("roommate:") ||
                (ownerVoiceEnrolled && initialSpeakerIdentity == "unknown")

            val request = AgentTurnRequest(
                trigger = trigger,
                triggerDetail = effectiveDetail,
                userMessage = userMessage,
                world = world,
                bodySituation = assessment,
                personality = pState,
                recalledMemories = personalityStore.recall(userMessage ?: detail, limit = 12, nowMs = now),
                customSkills = skillEngine.snapshot().skills,
                recentDialogue = recentDialogue.toList(),
                continuousStepIndex = stepIndex,
                lastActionReports = lastReports,
                quietModeActive = effectiveQuiet,
                currentHourOfDay = hour,
                dateStr = dateStr,
                dayOfWeek = dayOfWeek,
                hoursSinceLastUserInteraction = hoursSinceInteract,
                knownLandmarks = landmarksProvider(),
                hasActiveMap = hasMap,
                wheelSuspectMask = sensor.wheelSuspectMask,
                cameraFrameJpegBase64 = capturedFrames.frontJpegBase64,
                backCameraFrameJpegBase64 = capturedFrames.backJpegBase64,
                activeBackgroundTask = if (stepIndex == 0) interruptedBackgroundTask else null,
                lidarSummary = lidarSummary,
                mapContext = mapCtx,
                chassisTelemetry = chassisCtx,
                semanticObjects = semanticObjectMap.activeEntries(now),
                recentObjectChanges = semanticObjectMap.recentChanges(),
                activeReminders = personalityStore.activeReminders(now),
                lastWeighInSummary = if (isPrivacyRestrictedSpeaker) {
                    null
                } else {
                    runCatching { lastWeighInProvider() }.getOrNull()
                },
                wechatSession = runCatching { wechatSessionProvider() }.getOrDefault(WechatSessionSnapshot()),
                speakerIdentity = if (stepIndex == 0) initialSpeakerIdentity else "unknown",
                ownerVoiceEnrolled = ownerVoiceEnrolled,
                dormSentryActive = dormSentryEnabled,
                followModeActive = followModeEnabled,
                inboundWechatImageBase64 = if (stepIndex == 0) initialInboundImageBase64 else null,
                referencePersonPhotos = if (capturedFrames.hasAny) {
                    runCatching {
                        val live = capturedFrames.frontJpegBase64 ?: capturedFrames.backJpegBase64
                        referencePersonPhotosForFrameProvider?.invoke(live) ?: referencePersonPhotosProvider()
                    }.getOrDefault(emptyMap())
                } else emptyMap(),
            )

            // 视觉伺服：对话开始且前置摄像头在线时，微微转头面向主人
            if (stepIndex == 0 && trigger == MindTriggerKind.USER_MESSAGE && assessment.allowAutonomousGimbal && !effectiveQuiet) {
                scope.launch { runCatching { onVisualFaceTrack?.invoke() } }
            }

            // 严格保持「先想 → 再做 → 再说」：不在模型尚未想完/动作尚未执行前抢跑开口，避免嘴比手快或动作被安全拦住却已报喜
            val (providerUsed, decision, err) = invokeBrainWithFailover(
                request = request,
                networkAvailable = world.phone.networkAvailable,
                onSpeechSentence = null,
            )

            // 1. 先应用记忆/自扩展（确保刚发明的新表情立即注册可渲染），再应用表情与非语言萌音效
            applyEvolutionAndExtensions(decision, now)

            val exprToShow = decision.expression ?: assessment.instinctExpression
                ?: if (effectiveQuiet) FaceExpression.WHISPER_HUSH else null
            val customId = decision.customExpressionId
                ?: (decision.selfExtension as? SelfExtensionOp.UpsertExpression)?.expression?.id
            if (!customId.isNullOrBlank()) {
                dev.mibot.core.behavior.CustomExpressionRegistry.markActive(customId)
                runCatching { actuator.setCustomExpression(customId, 7_000L) }
            } else if (exprToShow != null) {
                runCatching { actuator.setExpression(exprToShow, 6_000L) }
            }

            // 播放非语言萌音效（模型显式指定，或按情绪自动配温和拟声）
            val soundToPlay = decision.soundEffect ?: when (exprToShow) {
                FaceExpression.LIFTED_PANIC -> dev.mibot.core.behavior.RobotSoundEffect.PANIC_WOBBLE
                FaceExpression.EXCITED, FaceExpression.PROUD_BEAM -> dev.mibot.core.behavior.RobotSoundEffect.CHIRP_HAPPY
                FaceExpression.CURIOUS, FaceExpression.CONFUSED -> dev.mibot.core.behavior.RobotSoundEffect.CURIOUS_TILT
                FaceExpression.BORED_SIGHS, FaceExpression.YAWN_DROWSY -> dev.mibot.core.behavior.RobotSoundEffect.SIGH_TIRED
                else -> null
            }
            if (soundToPlay != null && (!quiet || trigger == MindTriggerKind.USER_MESSAGE)) {
                runCatching { actuator.playSound(soundToPlay, whisper = quiet) }
            }

            // 2.5 把视觉识别到的低矮障碍物与日常物体语义分别投影到地图图层
            val pose = world.body.pose
            if (decision.lowObstacles.isNotEmpty()) {
                visualObstacleMap.recordObservations(
                    observations = decision.lowObstacles,
                    robotXM = pose.xM,
                    robotYM = pose.yM,
                    robotYawRad = pose.headingRad,
                    gimbalYawDeg = world.gimbal.yawDeg ?: 0.0,
                    nowMs = now,
                )
            }
            if (decision.semanticObjects.isNotEmpty()) {
                val frontRangeM = lidarSummary.sectorsMm["front"]?.let { it / 1000.0 }
                val semResult = semanticObjectMap.recordObservations(
                    observations = decision.semanticObjects,
                    robotXM = pose.xM,
                    robotYM = pose.yM,
                    robotYawRad = pose.headingRad,
                    gimbalYawDeg = world.gimbal.yawDeg ?: 0.0,
                    nowMs = now,
                    lidarFrontRangeM = frontRangeM,
                )
                // 自动将 VLM 高置信度识图物品同步标注到 2D 导航地图地标层，并弹出活体定位针挂件
                if (semResult.mapPinCandidates.isNotEmpty()) {
                    var pinnedAny = false
                    for (pin in semResult.mapPinCandidates) {
                        val ok = runCatching {
                            onPinObjectLandmark?.invoke(pin.label, pin.xM, pin.yM, "物品") ?: false
                        }.getOrDefault(false)
                        if (ok) pinnedAny = true
                    }
                    if (pinnedAny || semResult.mapPinCandidates.isNotEmpty()) {
                        dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                            props = listOf(
                                dev.mibot.core.behavior.VectorPropSpec(
                                    type = dev.mibot.core.behavior.VectorPropType.MAP_PIN,
                                    anchor = dev.mibot.core.behavior.VectorPropAnchor.TOP_RIGHT,
                                    motion = dev.mibot.core.behavior.VectorPropMotion.BOUNCE,
                                ),
                                dev.mibot.core.behavior.VectorPropSpec(
                                    type = dev.mibot.core.behavior.VectorPropType.STAR,
                                    anchor = dev.mibot.core.behavior.VectorPropAnchor.TOP_LEFT,
                                    motion = dev.mibot.core.behavior.VectorPropMotion.PULSE,
                                ),
                            ),
                            durationMs = 5_500L,
                            nowMs = now,
                        )
                    }
                }
                // 物品变动侦探：记录发生明显移位的物品到长期记忆
                for (ev in semResult.moveEvents) {
                    if (!ev.isNewAppearance) {
                        personalityStore.remember(
                            category = MemoryCategory.PLACE_OR_ITEM,
                            content = ev.toBriefChinese(),
                            importance = 3,
                            nowMs = now,
                        )
                    }
                }
            }

            // 2.6 多模态图像认人结果同步：更新被看到的舍友档案与熟络度，并抑制看门哨兵对熟人的误报
            if (decision.recognizedPeople.isNotEmpty()) {
                var sawKnownRoommate = false
                for (personName in decision.recognizedPeople) {
                    if (personalityStore.notePersonInteraction("roommate:$personName", now) != null) {
                        sawKnownRoommate = true
                    }
                }
                if (sawKnownRoommate) {
                    lastSentryAlertAtMs = now
                    runCatching { onPersist?.invoke() }
                }
            }

            // 3. 先执行本步动作（严格「先想 → 再做 → 再说」；物理底线过滤 + 视觉低矮障碍物图层自动绕行）
            val reports = executeFilteredActions(
                actions = decision.actions,
                assessment = assessment,
                world = world,
                chassis = chassisCtx,
                userInitiated = trigger == MindTriggerKind.USER_MESSAGE,
                quiet = effectiveQuiet,
                now = now,
            )

            // 3.5 记录跨轮短期工作记忆与内驱力动作反馈
            val actionSummary = reports.joinToString("; ") { "${it.actionSummary}:${if (it.success) "ok" else "fail"}" }
                .takeIf { it.isNotBlank() }
            personalityStore.recordWorkingMemory(
                trigger = trigger.name,
                thought = decision.thought,
                actionSummary = actionSummary,
                pendingIntent = decision.pendingIntent,
                nowMs = now,
            )
            if (reports.isNotEmpty()) {
                val anyOk = reports.any { it.success }
                val isExp = decision.actions.any {
                    it is AgentAction.GotoPoint || it is AgentAction.ExploreRoom || it is AgentAction.MoveCm
                }
                personalityStore.noteActionOutcome(success = anyOk, isExploration = isExp, nowMs = now)
            }

            // 4. 动作完成后再开口说话 + 语音-云台同步微动作编排（纯聊天无动作时立刻开口，不额外延迟）
            if (!decision.speech.isNullOrBlank() && (!quiet || trigger == MindTriggerKind.USER_MESSAGE)) {
                recordDialogue("assistant", decision.speech)
                if (trigger != MindTriggerKind.USER_MESSAGE) {
                    lastProactiveActionAtMs = now
                }
                runCatching { onSpokenCallback?.invoke() }
                runCatching { onSpeechTextCallback?.invoke(decision.speech) }
                // 具身同步微动作：仅在与人直接聊天且本步无显式动作时叠加情绪微动作，避免与主动作抢云台
                if (trigger == MindTriggerKind.USER_MESSAGE && assessment.allowAutonomousGimbal && !effectiveQuiet &&
                    !decision.continueAfterActions && decision.actions.isEmpty()
                ) {
                    launchLiveBodyVoiceChoreography(exprToShow)
                }
                runCatching { actuator.speak(decision.speech, whisper = quiet) }
            }
            runCatching { onPersist?.invoke() }

            statusMutable.value = MindStatusSnapshot(
                activeProvider = providerUsed,
                lastThought = decision.thought,
                lastSpeech = decision.speech,
                lastExpression = exprToShow,
                bodySituation = assessment.situation,
                moodState = EmbodiedGesturePlanner.inferMood(assessment.situation, exprToShow, quiet, decision.continueAfterActions),
                activeGesture = null,
                continuousStep = stepIndex + 1,
                nextWakeAtMs = null,
                quietModeActive = quiet,
                lastError = err,
            )

            // 5. 核心节奏控制：如果模型说这件事还没干完且本步执行了动作，立刻继续下一步！
            val obsAction = decision.actions.filterIsInstance<AgentAction.ObserveScene>().lastOrNull()
            if (decision.continueAfterActions && reports.isNotEmpty() && stepIndex + 1 < maxContinuousSteps) {
                stepIndex += 1
                trigger = MindTriggerKind.CONTINUATION
                detail = "step_${stepIndex}_after_${reports.last().actionSummary}"
                userMessage = null
                lastReports = reports
                pendingCameraChoice = obsAction?.camera
                continue
            }

            // 6. 事情干完了，采用模型自己指定的下次醒来时长与持续后台任务（如极慢速漫游）
            nextWakeSec = decision.nextWakeSeconds ?: AgenticBrainProtocol.DEFAULT_NEXT_WAKE_SEC
            nextBackgroundTask = decision.backgroundTask
            break
        }

        if (currentCoroutineContext().isActive) {
            scheduleNextSelfWake(nextWakeSec)
            val bg = nextBackgroundTask
            if (bg != null && bg.kind != BackgroundTaskKind.IDLE && bg.kind != BackgroundTaskKind.WATCH) {
                startBackgroundTask(bg)
            } else if (bg != null) {
                activeBackgroundTask = bg
                statusMutable.value = statusMutable.value.copy(backgroundTask = bg)
            }
        }
    }

    /**
     * 启动持续到下一次大模型思考或突发事件前的后台任务（例如极慢速漫游 SLOW_ROAM 或原地张望 LOOK_AROUND）。
     */
    private fun startBackgroundTask(spec: BackgroundTaskSpec) {
        cancelBackgroundTask()
        val quiet = personalityStore.snapshot().quietHours.isQuietAt(hourOfDayProvider())
        if (quiet) return
        activeBackgroundTask = spec
        statusMutable.value = statusMutable.value.copy(backgroundTask = spec)
        val job = scope.launch {
            var lastRoamTarget: MapPointInfo? = null
            var stepCount = 0
            while (isActive) {
                val now = nowMs()
                if (personalityStore.snapshot().quietHours.isQuietAt(hourOfDayProvider())) break
                val sensor = sensorProvider()
                val assessment = situationDetector.evaluate(sensor, now)
                if (assessment.urgentInterrupt) break

                when (spec.kind) {
                    BackgroundTaskKind.SLOW_ROAM -> {
                        if (!assessment.allowAutonomousWheelMotion) {
                            delay(3_000L)
                            continue
                        }
                        val mapCtx = runCatching { mapContextProvider() }.getOrDefault(MapContextSnapshot())
                        val curX = mapCtx.poseXM ?: worldProvider().body.pose.xM
                        val curY = mapCtx.poseYM ?: worldProvider().body.pose.yM
                        val candidates = mapCtx.freeSamplePoints.filter { pt ->
                            val dx = pt.xM - curX
                            val dy = pt.yM - curY
                            val distSq = dx * dx + dy * dy
                            val sameAsLast = lastRoamTarget != null &&
                                kotlin.math.abs(pt.xM - lastRoamTarget!!.xM) < 0.2 &&
                                kotlin.math.abs(pt.yM - lastRoamTarget!!.yM) < 0.2
                            distSq >= 0.45 * 0.45 && !sameAsLast
                        }
                        if (candidates.isNotEmpty()) {
                            // 好奇心驱动巡检：优先前往最久没去过的可达区域，而不是盲目按取模来回走
                            val chosen = candidates.minByOrNull { pt ->
                                val key = "%.1f,%.1f".format(pt.xM, pt.yM)
                                visitedRoamPoints[key] ?: 0L
                            } ?: candidates[0]
                            visitedRoamPoints["%.1f,%.1f".format(chosen.xM, chosen.yM)] = now
                            if (visitedRoamPoints.size > 64) {
                                visitedRoamPoints.entries.firstOrNull()?.key?.let { visitedRoamPoints.remove(it) }
                            }
                            lastRoamTarget = chosen
                            runCatching {
                                actuator.executeAction(
                                    AgentAction.GotoPoint(
                                        xM = chosen.xM,
                                        yM = chosen.yM,
                                        label = spec.note ?: "好奇心慢速巡检",
                                        speed = spec.speed,
                                    ),
                                )
                            }
                        } else {
                            // 尚无地图采样点时，极慢速朝雷达最开阔方向缓步试探或轻轻转头
                            val lidar = runCatching { lidarSummaryProvider() }.getOrDefault(LidarSectorSummary())
                            val frontMm = lidar.sectorsMm["front"] ?: 0
                            if (frontMm >= 550) {
                                runCatching { actuator.executeAction(AgentAction.MoveCm(25.0, MotionSpeed.SLOW)) }
                            } else {
                                val yaw = if (stepCount % 2 == 0) 35.0 else -35.0
                                runCatching { actuator.executeAction(AgentAction.TurnDeg(yaw)) }
                            }
                        }
                        stepCount++
                        delay(2_500L)
                    }
                    BackgroundTaskKind.LOOK_AROUND -> {
                        if (assessment.allowAutonomousGimbal) {
                            val angles = listOf(-35.0, 0.0, 35.0, 0.0)
                            runCatching { actuator.executeAction(AgentAction.GimbalYaw(angles[stepCount % angles.size])) }
                        }
                        stepCount++
                        delay(4_500L)
                    }
                    else -> break
                }
            }
        }
        synchronized(turnLock) {
            backgroundTaskJob = job
        }
    }

    private suspend fun invokeBrainWithFailover(
        request: AgentTurnRequest,
        networkAvailable: Boolean,
        onSpeechSentence: ((String) -> Unit)? = null,
    ): Triple<String, AgentTurnDecision, String?> {
        // 离线高频意图零延迟直通：断网时立即命中本地指令，绝不干等云端超时
        if (!networkAvailable && request.trigger == MindTriggerKind.USER_MESSAGE) {
            OfflineIntentRouter.tryMatch(request)?.let { return Triple("offline-intent-fastpath", it, null) }
        }
        if (networkAvailable) {
            val cloudResult = runCatching { cloudBrain.decideStreaming(request, onSpeechSentence) }
            if (cloudResult.isSuccess) {
                return Triple(cloudBrain.name, cloudResult.getOrThrow(), null)
            }
            val errMsg = cloudResult.exceptionOrNull()?.message ?: "cloud_error"
            if (request.trigger == MindTriggerKind.USER_MESSAGE) {
                OfflineIntentRouter.tryMatch(request)?.let {
                    return Triple("offline-intent-fastpath", it, "云端降级本地直通: $errMsg")
                }
            }
            val fallback = offlineBrain.decide(request)
            return Triple(offlineBrain.name, fallback, "云端降级本地: $errMsg")
        }
        return Triple(offlineBrain.name, offlineBrain.decide(request), null)
    }

    /** 语音-表情-云台同步微动作编排：说话时根据当下情绪叠加细腻小动作。 */
    private fun launchLiveBodyVoiceChoreography(expression: FaceExpression?) {
        val targetYaw = when (expression) {
            FaceExpression.HAPPY, FaceExpression.EXCITED, FaceExpression.PROUD_BEAM -> 14.0
            FaceExpression.DEEP_PONDER, FaceExpression.CURIOUS -> -16.0
            FaceExpression.PLAYFUL_WINK, FaceExpression.MISCHIEVOUS_GRIN -> 20.0
            else -> return
        }
        scope.launch {
            runCatching {
                actuator.executeAction(AgentAction.GimbalYaw(targetYaw))
                delay(700L)
                actuator.executeAction(AgentAction.GimbalYaw(0.0))
            }
        }
    }

    /** 开启安全距离跟随陪伴模式（激光雷达人腿/近距目标跟踪，保持 0.85~1.20m，绝不撞脚）。 */
    private fun startFollowMode() {
        stopFollowMode()
        followModeEnabled = true
        followModeJob = scope.launch {
            while (isActive && followModeEnabled) {
                val now = nowMs()
                val sensor = sensorProvider()
                val assessment = situationDetector.evaluate(sensor, now)
                if (!assessment.allowAutonomousWheelMotion || assessment.urgentInterrupt) {
                    delay(1_500L)
                    continue
                }
                val lidar = runCatching { lidarSummaryProvider() }.getOrDefault(LidarSectorSummary())
                val frontMm = lidar.sectorsMm["front"]
                val flMm = lidar.sectorsMm["frontLeft"]
                val frMm = lidar.sectorsMm["frontRight"]
                val leftMm = lidar.sectorsMm["left"]
                val rightMm = lidar.sectorsMm["right"]
                when {
                    // 距离已经 < 75cm，原地停稳绝不撞脚
                    frontMm != null && frontMm < 750 -> delay(900L)
                    // 正前方 1.2m~2.6m 有人/目标，慢速跟进保持 ~1.0m 社交距离
                    frontMm != null && frontMm in 1200..2600 -> {
                        val stepCm = ((frontMm - 950) / 10.0).coerceIn(15.0, 45.0)
                        runCatching { actuator.executeAction(AgentAction.MoveCm(stepCm, MotionSpeed.SLOW)) }
                    }
                    // 偏左有目标，轻轻左转对准
                    (flMm != null && flMm in 500..2200) || (leftMm != null && leftMm in 500..1800) -> {
                        runCatching { actuator.executeAction(AgentAction.TurnDeg(28.0)) }
                    }
                    // 偏右有目标，轻轻右转对准
                    (frMm != null && frMm in 500..2200) || (rightMm != null && rightMm in 500..1800) -> {
                        runCatching { actuator.executeAction(AgentAction.TurnDeg(-28.0)) }
                    }
                }
                delay(1_400L)
            }
        }
    }

    private fun stopFollowMode() {
        followModeEnabled = false
        followModeJob?.cancel()
        followModeJob = null
    }

    private fun applyEvolutionAndExtensions(decision: AgentTurnDecision, now: Long) {
        var dirty = false
        if (decision.traitDeltas.isNotEmpty() || decision.newQuirk != null ||
            decision.selfSummaryUpdate != null || decision.userNicknameUpdate != null
        ) {
            personalityStore.evolve(
                traitDeltas = decision.traitDeltas,
                newQuirk = decision.newQuirk,
                selfSummary = decision.selfSummaryUpdate,
                userNickname = decision.userNicknameUpdate,
                nowMs = now,
            )
            dirty = true
        }
        for (m in decision.memoryUpdates) {
            if (personalityStore.remember(m.category, m.content, m.importance, now) != null) {
                dirty = true
            }
        }
        when (val ext = decision.selfExtension) {
            is SelfExtensionOp.UpsertSkill -> {
                if (skillEngine.upsertSkill(ext.skill, now) is SkillUpsertResult.Accepted) dirty = true
            }
            is SelfExtensionOp.RemoveSkill -> {
                if (skillEngine.removeSkill(ext.skillId)) dirty = true
            }
            is SelfExtensionOp.UpsertExpression -> {
                if (skillEngine.upsertExpression(ext.expression, now) != null) dirty = true
            }
            is SelfExtensionOp.RemoveExpression -> {
                if (skillEngine.removeExpression(ext.expressionId)) dirty = true
            }
            is SelfExtensionOp.UpsertShow -> {
                if (skillEngine.upsertShow(ext.show, now) != null) dirty = true
            }
            is SelfExtensionOp.RemoveShow -> {
                if (skillEngine.removeShow(ext.showId)) dirty = true
            }
            is SelfExtensionOp.ProposeWish -> {
                if (skillEngine.proposeFeatureWish(ext.title, ext.motivation, ext.desiredCapability, now) != null) {
                    dirty = true
                }
            }
            null -> Unit
        }
        if (dirty) runCatching { onPersist?.invoke() }
    }

    private suspend fun executeFilteredActions(
        actions: List<AgentAction>,
        assessment: BodySituationAssessment,
        world: WorldState,
        chassis: ChassisTelemetrySnapshot,
        userInitiated: Boolean,
        quiet: Boolean,
        now: Long,
    ): List<ActionExecutionReport> {
        val reports = mutableListOf<ActionExecutionReport>()
        for (action in actions) {
            if (action is AgentAction.SetReminder) {
                val created = personalityStore.addReminder(action.delayMinutes, action.message, action.notifyWechat, now)
                if (created != null) {
                    runCatching { onPersist?.invoke() }
                    reports += ActionExecutionReport(
                        "set_reminder(${action.delayMinutes}m)",
                        true,
                        "已设定 ${action.delayMinutes} 分钟后提醒：${action.message}",
                    )
                } else {
                    reports += ActionExecutionReport("set_reminder", false, "提醒内容为空")
                }
                continue
            }
            if (action is AgentAction.AddUserRule) {
                val added = personalityStore.addUserRule(action.rule, now)
                if (added != null) runCatching { onPersist?.invoke() }
                reports += ActionExecutionReport("add_user_rule", added != null, added?.rule ?: "规矩为空")
                continue
            }
            if (action is AgentAction.RemoveUserRule) {
                val count = personalityStore.removeUserRuleByKeyword(action.keyword, now)
                if (count > 0) runCatching { onPersist?.invoke() }
                reports += ActionExecutionReport("remove_user_rule", count > 0, "已删除 $count 条匹配规矩")
                continue
            }
            if (action is AgentAction.SetDormSentry) {
                dormSentryEnabled = action.enabled
                sentryBaselineFrontMm = null
                var moveNote = ""
                if (action.enabled && !action.landmarkName.isNullOrBlank()) {
                    val gotoAct = AgentAction.GotoLandmark(action.landmarkName, MotionSpeed.NORMAL)
                    val moveBlocked = safetyBlockReason(gotoAct, assessment, world, chassis, userInitiated, quiet, now)
                    if (moveBlocked == null) {
                        runCatching { actuator.executeAction(gotoAct) }
                    } else {
                        moveNote = "（原地布防，$moveBlocked）"
                    }
                }
                reports += ActionExecutionReport(
                    "set_dorm_sentry(${action.enabled})",
                    true,
                    if (action.enabled) "看门哨兵模式已布防$moveNote" else "看门哨兵模式已撤防",
                )
                continue
            }
            if (action is AgentAction.SetFollowMode) {
                if (action.enabled) {
                    val followBlocked = safetyBlockReason(
                        AgentAction.MoveCm(0.0, MotionSpeed.SLOW),
                        assessment,
                        world,
                        chassis,
                        userInitiated,
                        quiet,
                        now,
                    )
                    if (followBlocked != null) {
                        reports += ActionExecutionReport("set_follow_mode(true)", false, followBlocked)
                        continue
                    }
                    startFollowMode()
                } else {
                    stopFollowMode()
                }
                reports += ActionExecutionReport(
                    "set_follow_mode(${action.enabled})",
                    true,
                    if (action.enabled) "安全距离跟随陪伴模式已开启" else "跟随陪伴模式已关闭",
                )
                continue
            }
            if (action is AgentAction.RunDormPatrol) {
                val patrolBlocked = safetyBlockReason(
                    AgentAction.ExploreRoom,
                    assessment,
                    world,
                    chassis,
                    userInitiated,
                    quiet,
                    now,
                )
                if (patrolBlocked != null) {
                    reports += ActionExecutionReport("run_dorm_patrol", false, patrolBlocked)
                    continue
                }
                val fn = onRunDormPatrol
                reports += if (fn != null) {
                    runCatching { fn.invoke(action.sendWechatReport) }
                        .getOrElse { ActionExecutionReport("run_dorm_patrol", false, it.message ?: "patrol_err") }
                } else {
                    ActionExecutionReport("run_dorm_patrol", false, "未接入多点巡检执行器")
                }
                continue
            }
            if (action is AgentAction.RunCustomSkill) {
                reports += runCustomSkill(action.skillId, assessment, world, chassis, userInitiated, quiet, now)
                continue
            }
            if (action is AgentAction.UpsertPerson) {
                val p = personalityStore.upsertPerson(
                    name = action.name,
                    role = PersonRole.ROOMMATE,
                    visualTraits = action.visualTraits,
                    deskLandmark = action.deskLandmark,
                    preferences = action.preferences,
                    taboo = action.taboo,
                    nowMs = now,
                )
                if (p != null) runCatching { onPersist?.invoke() }
                reports += ActionExecutionReport("upsert_person(${action.name})", p != null, if (p != null) "已记住舍友「${p.name}」的档案" else "姓名无效")
                continue
            }
            if (action is AgentAction.LeaveRelayMessage) {
                val saved = personalityStore.addRelayMessage(action.fromPerson, action.content, now)
                if (saved != null) {
                    runCatching { onPersist?.invoke() }
                    dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                        props = listOf(
                            dev.mibot.core.behavior.VectorPropSpec(
                                type = dev.mibot.core.behavior.VectorPropType.ENVELOPE,
                                anchor = dev.mibot.core.behavior.VectorPropAnchor.TOP_RIGHT,
                                motion = dev.mibot.core.behavior.VectorPropMotion.BOUNCE,
                            ),
                        ),
                        durationMs = 5_000L,
                        nowMs = now,
                    )
                    val wxNotice = "📨 舍友「${saved.fromPerson}」托阿瑟转告你：${saved.content}"
                    scope.launch { runCatching { onReminderWechatPush?.invoke(wxNotice) } }
                }
                reports += ActionExecutionReport("leave_relay_message", saved != null, if (saved != null) "已记下并微信转告主人" else "留言为空")
                continue
            }
            if (action is AgentAction.CapturePersonPhoto) {
                val fn = onCapturePersonPhoto
                reports += if (fn != null) {
                    runCatching { fn.invoke(action.name, action.camera) }
                        .getOrElse { ActionExecutionReport("capture_person_photo(${action.name})", false, it.message ?: "capture_err") }
                } else {
                    ActionExecutionReport("capture_person_photo(${action.name})", false, "未接入人脸拍照建档")
                }
                continue
            }
            if (action is AgentAction.PerformShow) {
                val show = skillEngine.findShowById(action.showId)
                val showAllowWheel = safetyBlockReason(
                    AgentAction.MoveCm(0.0, MotionSpeed.SLOW),
                    assessment,
                    world,
                    chassis,
                    userInitiated,
                    quiet,
                    now,
                ) == null
                val showAllowGimbal = safetyBlockReason(
                    AgentAction.GimbalYaw(0.0),
                    assessment,
                    world,
                    chassis,
                    userInitiated,
                    quiet,
                    now,
                ) == null
                reports += if (show != null) {
                    performEmbodiedShow(
                        show = show,
                        allowWheel = showAllowWheel,
                        allowGimbal = showAllowGimbal,
                        quiet = quiet,
                        now = now,
                    )
                } else {
                    ActionExecutionReport("perform_show(${action.showId})", false, "未找到该小剧场")
                }
                continue
            }
            if (action is AgentAction.ActiveReshoot) {
                // 主动补拍识图（Active Vision）：弹出放大镜/雷达挂件，微调云台偏航角后再拍照确认
                dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                    props = listOf(
                        dev.mibot.core.behavior.VectorPropSpec(
                            type = dev.mibot.core.behavior.VectorPropType.MAGNIFIER,
                            anchor = dev.mibot.core.behavior.VectorPropAnchor.FRONT_EYE,
                            motion = dev.mibot.core.behavior.VectorPropMotion.GAZE_TRACK,
                        ),
                        dev.mibot.core.behavior.VectorPropSpec(
                            type = dev.mibot.core.behavior.VectorPropType.RADAR_ARC,
                            anchor = dev.mibot.core.behavior.VectorPropAnchor.TOP_RIGHT,
                            motion = dev.mibot.core.behavior.VectorPropMotion.PULSE,
                        ),
                    ),
                    durationMs = 5_000L,
                    nowMs = now,
                )
                val curYaw = world.gimbal.yawDeg ?: 0.0
                val targetYaw = (curYaw + action.yawDeltaDeg).coerceIn(-85.0, 85.0)
                val gimbalAct = AgentAction.GimbalYaw(targetYaw)
                val gimbalBlocked = safetyBlockReason(
                    gimbalAct,
                    assessment,
                    world,
                    chassis,
                    userInitiated,
                    quiet,
                    now,
                )
                if (gimbalBlocked == null) {
                    runCatching { actuator.executeAction(gimbalAct) }
                    delay(450L)
                }
                val obsRep = runCatching {
                    actuator.executeAction(AgentAction.ObserveScene(action.prompt ?: "主动补拍确认物体", action.camera))
                }.getOrElse { ActionExecutionReport("active_reshoot", false, it.message ?: "reshoot_err") }
                reports += ActionExecutionReport("active_reshoot(yaw=${"%.0f".format(targetYaw)})", obsRep.success, obsRep.detail)
                continue
            }
            if (action is AgentAction.PerformGesture) {
                val gestureAllowWheel = safetyBlockReason(
                    AgentAction.TurnDeg(0.0),
                    assessment,
                    world,
                    chassis,
                    userInitiated,
                    quiet,
                    now,
                ) == null
                val gestureAllowGimbal = safetyBlockReason(
                    AgentAction.GimbalYaw(0.0),
                    assessment,
                    world,
                    chassis,
                    userInitiated,
                    quiet,
                    now,
                ) == null
                reports += executeGesture(
                    gesture = action.gesture,
                    targetYawDeg = action.targetYawDeg,
                    allowWheel = gestureAllowWheel,
                    allowGimbal = gestureAllowGimbal,
                    situation = assessment.situation,
                    quiet = quiet,
                )
                continue
            }
            val blockedReason = safetyBlockReason(action, assessment, world, chassis, userInitiated, quiet, now)
            if (blockedReason != null) {
                reports += ActionExecutionReport(action.toString(), false, blockedReason)
                continue
            }
            val report = runCatching { actuator.executeAction(action) }
                .getOrElse { ActionExecutionReport(action.toString(), false, it.message ?: "execution_error") }
            reports += report
            if (!report.success && isWheelAction(action)) break
        }
        return reports
    }

    private suspend fun executeGesture(
        gesture: EmbodiedGesture,
        targetYawDeg: Double?,
        allowWheel: Boolean,
        allowGimbal: Boolean,
        situation: BodySituation,
        quiet: Boolean,
    ): ActionExecutionReport {
        val steps = EmbodiedGesturePlanner.plan(
            gesture = gesture,
            allowWheel = allowWheel,
            allowGimbal = allowGimbal,
            targetYawDeg = targetYawDeg,
        )
        statusMutable.value = statusMutable.value.copy(
            activeGesture = gesture,
            moodState = gesture.defaultMood,
            lastExpression = gesture.defaultExpression,
            bodySituation = situation,
        )
        var executedSteps = 0
        var lastDetail = "ok"
        try {
            for (step in steps) {
                when (step) {
                    is GestureStep.SetExpression -> {
                        runCatching { actuator.setExpression(step.expression, step.holdMs) }
                        statusMutable.value = statusMutable.value.copy(lastExpression = step.expression)
                        executedSteps++
                    }
                    is GestureStep.GimbalYaw -> {
                        val r = runCatching { actuator.executeAction(AgentAction.GimbalYaw(step.deg)) }
                            .getOrElse { ActionExecutionReport("gesture_gimbal", false, it.message ?: "err") }
                        lastDetail = r.detail
                        executedSteps++
                    }
                    is GestureStep.TurnDeg -> {
                        val r = runCatching { actuator.executeAction(AgentAction.TurnDeg(step.deg)) }
                            .getOrElse { ActionExecutionReport("gesture_turn", false, it.message ?: "err") }
                        lastDetail = r.detail
                        executedSteps++
                        if (!r.success) break
                    }
                    is GestureStep.PauseMs -> delay(step.durationMs)
                }
            }
        } finally {
            val cur = statusMutable.value
            statusMutable.value = cur.copy(
                activeGesture = null,
                moodState = EmbodiedGesturePlanner.inferMood(situation, cur.lastExpression, quiet, false),
            )
        }
        return ActionExecutionReport(
            actionSummary = "gesture:${gesture.wireName}",
            success = executedSteps > 0,
            detail = "${gesture.labelZh}（${executedSteps}步，$lastDetail）",
        )
    }

    private suspend fun runCustomSkill(
        skillId: String,
        assessment: BodySituationAssessment,
        world: WorldState,
        chassis: ChassisTelemetrySnapshot,
        userInitiated: Boolean,
        quiet: Boolean,
        now: Long,
    ): List<ActionExecutionReport> {
        val skill = skillEngine.findById(skillId)
            ?: return listOf(ActionExecutionReport("custom_skill:$skillId", false, "未找到或已禁用该自创技能"))
        skillEngine.markTriggered(skill.id, now)
        val reports = mutableListOf<ActionExecutionReport>()
        for (step in skill.steps) {
            when (step.kind) {
                AtomicStepKind.SPEAK -> if (!quiet && !step.text.isNullOrBlank()) {
                    val ok = runCatching { actuator.speak(step.text, whisper = false) }.getOrDefault(false)
                    reports += ActionExecutionReport("skill_speak", ok, step.text)
                }
                AtomicStepKind.EXPRESSION -> step.expression?.let {
                    runCatching { actuator.setExpression(it, 4_000L) }
                    reports += ActionExecutionReport("skill_expr:${it.name}", true, "ok")
                }
                AtomicStepKind.GIMBAL_YAW -> {
                    val act = AgentAction.GimbalYaw(step.numberValue ?: 0.0)
                    val blocked = safetyBlockReason(act, assessment, world, chassis, userInitiated, quiet, now)
                    reports += if (blocked != null) ActionExecutionReport("skill_gimbal", false, blocked)
                    else actuator.executeAction(act)
                }
                AtomicStepKind.GIMBAL_RECENTER -> {
                    val act = AgentAction.GimbalRecenter
                    val blocked = safetyBlockReason(act, assessment, world, chassis, userInitiated, quiet, now)
                    reports += if (blocked != null) ActionExecutionReport("skill_gimbal_recenter", false, blocked)
                    else actuator.executeAction(act)
                }
                AtomicStepKind.GIMBAL_SCAN -> {
                    val act = AgentAction.GimbalScan
                    val blocked = safetyBlockReason(act, assessment, world, chassis, userInitiated, quiet, now)
                    reports += if (blocked != null) ActionExecutionReport("skill_gimbal_scan", false, blocked)
                    else actuator.executeAction(act)
                }
                AtomicStepKind.MOVE_CM -> {
                    val act = AgentAction.MoveCm(step.numberValue ?: 0.0)
                    val blocked = safetyBlockReason(act, assessment, world, chassis, userInitiated, quiet, now)
                    reports += if (blocked != null) ActionExecutionReport("skill_move", false, blocked)
                    else actuator.executeAction(act)
                }
                AtomicStepKind.TURN_DEG -> {
                    val act = AgentAction.TurnDeg(step.numberValue ?: 0.0)
                    val blocked = safetyBlockReason(act, assessment, world, chassis, userInitiated, quiet, now)
                    reports += if (blocked != null) ActionExecutionReport("skill_turn", false, blocked)
                    else actuator.executeAction(act)
                }
                AtomicStepKind.GOTO_LANDMARK -> {
                    val act = AgentAction.GotoLandmark(step.text.orEmpty())
                    val blocked = safetyBlockReason(act, assessment, world, chassis, userInitiated, quiet, now)
                    reports += if (blocked != null) ActionExecutionReport("skill_goto", false, blocked)
                    else actuator.executeAction(act)
                }
                AtomicStepKind.OBSERVE_SCENE -> reports += actuator.executeAction(AgentAction.ObserveScene(step.text))
                AtomicStepKind.WAIT_SEC -> {
                    val ms = ((step.numberValue ?: 1.0).coerceIn(1.0, 30.0) * 1000L).toLong()
                    delay(ms)
                    reports += ActionExecutionReport("skill_wait", true, "${ms}ms")
                }
                AtomicStepKind.WRITE_MEMORY -> if (!step.text.isNullOrBlank()) {
                    personalityStore.remember(MemoryCategory.EPISODE, step.text, 3, now)
                    runCatching { onPersist?.invoke() }
                    reports += ActionExecutionReport("skill_memory", true, step.text)
                }
            }
        }
        return reports
    }

    private fun safetyBlockReason(
        action: AgentAction,
        assessment: BodySituationAssessment,
        world: WorldState,
        chassis: ChassisTelemetrySnapshot,
        userInitiated: Boolean,
        quiet: Boolean,
        now: Long,
    ): String? {
        if (action is AgentAction.ClearEstop) {
            if (assessment.situation in setOf(
                    BodySituation.LIFTED_OR_TILTED,
                    BodySituation.OVERHEATED,
                    BodySituation.LOW_BATTERY,
                    BodySituation.CONFINED_OR_COVERED,
                )
            ) {
                return "当前物理状态(${assessment.situation.name})不安全，暂不允许解除急停"
            }
            if (!userInitiated && chassis.estopManualCooldownRemainingSec > 0) {
                return "距离主人手动按下急停尚在冷却期（剩余 ${chassis.estopManualCooldownRemainingSec}s），暂不自动解除"
            }
            return null
        }
        if (isWheelAction(action)) {
            if (quiet) return "晚间勿扰期间禁止自主轮动"
            if (!assessment.allowAutonomousWheelMotion) return "当前物理状态(${assessment.situation.name})禁止轮动：${assessment.summary}"
            // 仅当低矮障碍物真的贴脸堵在车头正前方 32cm 内时，阻止无规划盲目直线前冲 MoveCm；
            // GotoPoint / GotoLandmark / ReturnHome / ExploreRoom 绝不拦截，由 A* 带着视觉低矮障碍物地图层自动绕行！
            if (action is AgentAction.MoveCm && action.cm > 0) {
                val pose = world.body.pose
                val blocker = visualObstacleMap.immediateBumperBlocker(pose.xM, pose.yM, pose.headingRad, now)
                if (blocker != null) {
                    return "车头正前方贴脸处有低矮障碍物（${blocker.label}），已标入地图；请转向或使用导航绕开"
                }
            }
        }
        if (action is AgentAction.GimbalYaw || action is AgentAction.GimbalRecenter || action is AgentAction.GimbalScan) {
            if (quiet) return "晚间勿扰期间禁止自主云台运动"
            if (!assessment.allowAutonomousGimbal) return "当前物理状态(${assessment.situation.name})禁止云台运动"
        }
        return null
    }

    private fun isWheelAction(action: AgentAction): Boolean = action is AgentAction.MoveCm ||
        action is AgentAction.TurnDeg || action is AgentAction.GotoPoint ||
        action is AgentAction.GotoLandmark || action is AgentAction.ReturnHome ||
        action is AgentAction.ExploreRoom || action is AgentAction.WheelEscape

    private fun resolveCameraChoice(
        trigger: MindTriggerKind,
        userMessage: String?,
        lastReports: List<ActionExecutionReport>,
        pendingChoice: CameraChoice?,
    ): CameraChoice? {
        if (pendingChoice != null) return pendingChoice
        if (lastReports.any { it.actionSummary.startsWith("observe_scene") }) {
            val obs = lastReports.last { it.actionSummary.startsWith("observe_scene") }.actionSummary.lowercase()
            return when {
                obs.contains("both") -> CameraChoice.BOTH
                obs.contains("back") -> CameraChoice.BACK
                else -> CameraChoice.FRONT
            }
        }
        if (trigger == MindTriggerKind.USER_MESSAGE && !userMessage.isNullOrBlank()) {
            val lower = userMessage.lowercase()
            val visualKeywords = listOf("看", "拍", "瞧", "镜头", "画面", "照片", "长什么样", "有什么", "找", "谁在", "look", "see", "camera", "photo")
            if (visualKeywords.any { lower.contains(it) }) {
                return when {
                    listOf("前后", "四周", "周围", "两边", "双摄", "both").any { lower.contains(it) } -> CameraChoice.BOTH
                    listOf("后面", "背后", "后方", "后置", "身后", "back", "rear").any { lower.contains(it) } -> CameraChoice.BACK
                    else -> CameraChoice.FRONT
                }
            }
        }
        return null
    }

    private suspend fun performEmbodiedShow(
        show: dev.mibot.core.behavior.CustomEmbodiedShow,
        allowWheel: Boolean,
        allowGimbal: Boolean,
        quiet: Boolean,
        now: Long,
    ): ActionExecutionReport {
        if (!show.customExpressionId.isNullOrBlank()) {
            dev.mibot.core.behavior.CustomExpressionRegistry.markActive(show.customExpressionId)
            runCatching { actuator.setCustomExpression(show.customExpressionId, 7_500L) }
        } else {
            runCatching { actuator.setExpression(show.builtInExpression, 7_500L) }
        }
        if (show.vectorProps.isNotEmpty()) {
            dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                props = show.vectorProps,
                durationMs = 7_500L,
                nowMs = now,
            )
        }
        if (show.melody.isNotEmpty()) {
            runCatching { actuator.playMelody(show.melody, whisper = quiet) }
        }
        if (allowGimbal && show.gimbalYawsDeg.isNotEmpty()) {
            for (yaw in show.gimbalYawsDeg.take(6)) {
                runCatching { actuator.executeAction(AgentAction.GimbalYaw(yaw.coerceIn(-90.0, 90.0))) }
                delay(280L)
            }
        }
        if (allowWheel && show.moveStepsCm.isNotEmpty()) {
            for (cm in show.moveStepsCm.take(4)) {
                if (kotlin.math.abs(cm) >= 3.0) {
                    runCatching { actuator.executeAction(AgentAction.MoveCm(cm.coerceIn(-20.0, 20.0), MotionSpeed.SLOW)) }
                    delay(260L)
                }
            }
        }
        return ActionExecutionReport("perform_show(${show.id})", true, "已表演小剧场「${show.name}」")
    }

    /** 硬件健康守护入口：静默自愈优先，连续失败或过温时发微信诊断告警并弹出闪电挂件。 */
    suspend fun onHealthProbe(
        probe: HealthProbeSnapshot,
        onAttemptRecovery: (suspend (HardwareIssueKind) -> Unit)? = null,
    ): List<WatchdogAction> {
        val actions = healthWatchdog.evaluate(probe)
        for (act in actions) {
            when (act) {
                is WatchdogAction.AttemptSilentRecovery -> {
                    runCatching { onAttemptRecovery?.invoke(act.issue) }
                }
                is WatchdogAction.SendWechatAlert -> {
                    dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                        props = listOf(
                            dev.mibot.core.behavior.VectorPropSpec(
                                type = dev.mibot.core.behavior.VectorPropType.LIGHTNING,
                                anchor = dev.mibot.core.behavior.VectorPropAnchor.TOP_RIGHT,
                                motion = dev.mibot.core.behavior.VectorPropMotion.PULSE,
                            ),
                        ),
                        durationMs = 8_000L,
                        nowMs = probe.nowMs,
                    )
                    runCatching { onUrgentWechatAlert?.invoke(act.message, null) ?: onReminderWechatPush?.invoke(act.message) }
                }
            }
        }
        return actions
    }

    /** X15 电脑双向桌面联动入口：久坐喝水提醒、高负载任务完成报喜、离座忘关电脑微信提醒。 */
    suspend fun onX15Status(snap: X15StatusSnapshot): List<DesktopCompanionEvent> {
        val events = desktopCompanion.onSnapshot(snap, personVisible = lastPersonVisible)
        val quiet = personalityStore.snapshot().quietHours.isQuietAt(hourOfDayProvider())
        for (ev in events) {
            when (ev) {
                is DesktopCompanionEvent.HeavyTaskCompleted -> {
                    dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                        props = listOf(
                            dev.mibot.core.behavior.VectorPropSpec(
                                type = dev.mibot.core.behavior.VectorPropType.STAR,
                                anchor = dev.mibot.core.behavior.VectorPropAnchor.ORBIT,
                                motion = dev.mibot.core.behavior.VectorPropMotion.ORBIT,
                            ),
                        ),
                        durationMs = 6_000L,
                        nowMs = snap.nowMs,
                    )
                    if (!quiet) {
                        runCatching { actuator.playSound(dev.mibot.core.behavior.RobotSoundEffect.PROUD_FANFARE, whisper = false) }
                        runCatching { actuator.speak(ev.summary, whisper = false) }
                    }
                }
                is DesktopCompanionEvent.LongSittingReminder -> {
                    dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                        props = listOf(
                            dev.mibot.core.behavior.VectorPropSpec(
                                type = dev.mibot.core.behavior.VectorPropType.WATER_CUP,
                                anchor = dev.mibot.core.behavior.VectorPropAnchor.TOP_RIGHT,
                                motion = dev.mibot.core.behavior.VectorPropMotion.BOUNCE,
                            ),
                        ),
                        durationMs = 8_000L,
                        nowMs = snap.nowMs,
                    )
                    if (!quiet) {
                        runCatching { actuator.setExpression(FaceExpression.HAPPY_INTERACT, 6_000L) }
                        runCatching { actuator.playSound(dev.mibot.core.behavior.RobotSoundEffect.CHIRP_HAPPY, whisper = false) }
                        runCatching { actuator.speak("你已经在电脑前坐了 ${ev.activeMinutes} 分钟啦，起来伸个懒腰喝口水吧！", whisper = false) }
                    }
                }
                is DesktopCompanionEvent.UnattendedPcAlert -> {
                    val msg = "💻 阿瑟桌面提醒：你已经离开电脑约 ${ev.idleMinutes} 分钟且宿舍没人，X15 还开着机，记得远程锁屏或关机哦。"
                    runCatching { onReminderWechatPush?.invoke(msg) }
                }
            }
        }
        return events
    }

    fun setDormSentryExternal(enabled: Boolean) {
        dormSentryEnabled = enabled
        sentryBaselineFrontMm = null
    }

    private fun recordDialogue(role: String, content: String) {
        if (content.isBlank()) return
        synchronized(recentDialogue) {
            recentDialogue.addLast(DialogueTurn(role, content.take(300), nowMs()))
            while (recentDialogue.size > 16) recentDialogue.removeFirst()
        }
    }

    companion object {
        private const val EVENT_WAKE_COOLDOWN_MS = 4_000L
        private const val AMBIENT_WINDOW_MS = 20_000L
        private const val AMBIENT_DEBOUNCE_MS = 2_500L

        private fun defaultDateContext(): Pair<String, String> {
            val cal = java.util.Calendar.getInstance()
            val dateStr = "%04d-%02d-%02d".format(
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH),
            )
            val weekDays = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
            val dow = weekDays.getOrElse(cal.get(java.util.Calendar.DAY_OF_WEEK) - 1) { "未知" }
            return dateStr to dow
        }

        private val LANDED_RELIEF_LINES = listOf(
            "稳稳落地啦，刚才吓我一跳！",
            "安全着陆，我又满血复活啦！",
            "脚踏实地的感觉真好呀！",
        )
        private val CLOSE_GREET_LINES = listOf(
            "嗨，你凑这么近看我干嘛呀？",
            "你好呀，找我有事吗？",
            "抓到你啦，要不要和我聊两句？",
        )
    }
}
