package dev.mibot.runtime.personality

import android.app.Application
import android.os.SystemClock
import dev.mibot.core.behavior.FaceEngine
import dev.mibot.core.brain.CloudEndpoint
import dev.mibot.core.personality.*
import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.InteractionState
import dev.mibot.core.state.WorldState
import dev.mibot.core.state.WorldStateStore
import dev.mibot.runtime.brain.CloudKeyStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Android 端智能性格总控：
 * - 持久化演化性格、长期记忆、自创技能与愿望单到本地 `filesDir/personality/`；
 * - 联网走 Open Design (`deepseek-v4.1-flash-eco`)，断网无缝降级本地离线兜底；
 * - 1Hz 采样具身传感器（IMU/雷达/亮度/电量/充电/温控），触发被抱起/被盖住等鲜活反应；
 * - 所有动作通过安全回调接入真实表情、TTS 语音、偏航云台、底盘与导航。
 */
class PersonalityController(
    application: Application,
    private val scope: CoroutineScope,
    private val world: WorldStateStore,
    private val sharedCloudKeys: CloudKeyStore,
    private val speakText: suspend (String, Boolean) -> Boolean,
    private val onGimbalYaw: suspend (Double) -> ActionExecutionReport,
    private val onGimbalRecenter: suspend () -> ActionExecutionReport,
    private val onGimbalScan: suspend () -> ActionExecutionReport,
    private val onMoveCm: suspend (Double, MotionSpeed) -> ActionExecutionReport,
    private val onTurnDeg: suspend (Double) -> ActionExecutionReport,
    private val onGotoPoint: suspend (Double, Double, String?, MotionSpeed) -> ActionExecutionReport = { x, y, _, _ ->
        ActionExecutionReport("goto_point($x,$y)", false, "未接入坐标导航")
    },
    private val onGotoLandmark: suspend (String, MotionSpeed) -> ActionExecutionReport,
    private val onReturnHome: suspend () -> ActionExecutionReport = {
        ActionExecutionReport("return_home", false, "未接入回家导航")
    },
    private val onRelocalize: suspend (String?) -> ActionExecutionReport = {
        ActionExecutionReport("relocalize", false, "未接入重定位")
    },
    private val onSaveMap: suspend (String?) -> ActionExecutionReport = {
        ActionExecutionReport("save_map", false, "未接入保存地图")
    },
    private val onAddLandmark: suspend (String, String) -> ActionExecutionReport = { name, _ ->
        ActionExecutionReport("add_landmark($name)", false, "未接入地标记录")
    },
    private val onRememberHome: suspend () -> ActionExecutionReport = {
        ActionExecutionReport("remember_home", false, "未接入记住家")
    },
    private val onClearEstop: suspend () -> ActionExecutionReport = {
        ActionExecutionReport("clear_estop", false, "未接入解除急停")
    },
    private val onStartExplore: suspend () -> ActionExecutionReport,
    private val onObserveScene: suspend (String?, CameraChoice) -> ActionExecutionReport,
    private val onSendWechatMessage: suspend (String, CameraChoice?, String) -> ActionExecutionReport = { _, _, _ ->
        ActionExecutionReport("send_wechat_message", false, "未接入微信 ClawBot 通道")
    },
    private val onGetWeather: suspend (String?) -> ActionExecutionReport = {
        ActionExecutionReport("get_weather", false, "未接入天气查询工具")
    },
    private val onQueryPcStatus: suspend () -> ActionExecutionReport = {
        ActionExecutionReport("query_pc_status", false, "未接入 PC 状态查询")
    },
    private val onUrgentWechatAlert: (suspend (String, CameraChoice?) -> Unit)? = null,
    private val onRunDormPatrol: (suspend (Boolean) -> ActionExecutionReport)? = null,
    private val onVisualFaceTrack: (suspend () -> Unit)? = null,
    private val onPlaySound: ((dev.mibot.core.behavior.RobotSoundEffect, Boolean) -> Unit)? = null,
    private val onPlayMelody: ((List<dev.mibot.core.behavior.MelodyNote>, Boolean) -> Unit)? = null,
    private val onPinObjectLandmark: (suspend (String, Double, Double, String) -> Boolean)? = null,
    private val wechatSessionProvider: () -> WechatSessionSnapshot = { WechatSessionSnapshot() },
    private val lastWeighInProvider: () -> String? = { null },
    private val onReminderWechatPush: (suspend (String) -> Unit)? = null,
    private val onStopAll: () -> Unit,
    private val onCancelMotion: (() -> Unit)? = null,
    private val sensorSampler: suspend () -> BodySensorSnapshot,
    private val landmarksProvider: () -> List<String>,
    private val cameraFrameProvider: suspend () -> String? = { null },
    private val cameraFramesProvider: (suspend (CameraChoice) -> CapturedCameraFrames)? = null,
    private val lidarSummaryProvider: () -> LidarSectorSummary = { LidarSectorSummary() },
    private val mapContextProvider: () -> MapContextSnapshot = { MapContextSnapshot() },
    private val chassisTelemetryProvider: () -> ChassisTelemetrySnapshot = { ChassisTelemetrySnapshot() },
    private val localBrainDelegate: (suspend (AgentTurnRequest) -> AgentTurnDecision?)? = null,
    val visualObstacleMap: VisualObstacleMap = VisualObstacleMap(),
    private val hasActiveMapProvider: () -> Boolean = { true },
    private val onWheelAutoEscape: (suspend (Int) -> ActionExecutionReport)? = null,
) {
    private val prefs = application.getSharedPreferences("mibot-personality-v1", 0)
    private val openDesignKeys = CloudKeyStore(
        application,
        fileName = "opendesign-personality-key.v1",
        alias = "dev.mibot.runtime.opendesign-personality.v1",
    )
    private val repository = FilePersonalityRepository(File(application.filesDir, "personality"))
    val roommatePhotoStore = RoommatePhotoStore(application)

    val personalityStore = PersonalityStore()
    val skillEngine = DynamicSkillEngine()
    val situationDetector = BodySituationDetector()

    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _floorModeEnabled = MutableStateFlow(prefs.getBoolean("floorModeEnabled", false))
    val floorModeEnabled: StateFlow<Boolean> = _floorModeEnabled.asStateFlow()

    private val _endpoint = MutableStateFlow(
        prefs.getString("endpoint", OpenDesignPersonalityClient.DEFAULT_ENDPOINT)
            ?: OpenDesignPersonalityClient.DEFAULT_ENDPOINT,
    )
    val endpoint: StateFlow<String> = _endpoint.asStateFlow()

    private val _model = MutableStateFlow(
        prefs.getString("model", OpenDesignPersonalityClient.DEFAULT_MODEL)
            ?: OpenDesignPersonalityClient.DEFAULT_MODEL,
    )
    val model: StateFlow<String> = _model.asStateFlow()

    private val _keyMasked = MutableStateFlow<String?>(null)
    val keyMasked: StateFlow<String?> = _keyMasked.asStateFlow()

    private val _personalityState = MutableStateFlow(personalityStore.snapshot())
    val personalityState: StateFlow<EvolvingPersonalityState> = _personalityState.asStateFlow()

    private val _skillState = MutableStateFlow(skillEngine.snapshot())
    val skillState: StateFlow<DynamicSkillState> = _skillState.asStateFlow()

    @Volatile
    private var latestSensorSnapshot: BodySensorSnapshot = BodySensorSnapshot()
    private var heartbeatJob: Job? = null

    @Volatile
    private var cachedCloudClient: Triple<String, String, OpenDesignPersonalityClient>? = null

    private val dynamicCloudClient = object : PersonalityBrainClient {
        override val name: String get() = "opendesign:${_model.value}"
        private fun resolveClient(): OpenDesignPersonalityClient {
            val ep = _endpoint.value
            val mdl = _model.value
            val cur = cachedCloudClient
            return if (cur != null && cur.first == ep && cur.second == mdl) {
                cur.third
            } else {
                OpenDesignPersonalityClient(
                    apiKeyProvider = ::resolveApiKey,
                    endpointUrl = ep,
                    modelId = mdl,
                ).also { cachedCloudClient = Triple(ep, mdl, it) }
            }
        }
        override suspend fun decide(request: AgentTurnRequest): AgentTurnDecision = resolveClient().decide(request)
        override suspend fun decideStreaming(
            request: AgentTurnRequest,
            onSpeechSentence: ((String) -> Unit)?,
        ): AgentTurnDecision = resolveClient().decideStreaming(request, onSpeechSentence)
    }

    private val actuator = object : PersonalityActuator {
        override suspend fun setExpression(expression: FaceExpression, holdMs: Long) {
            val now = SystemClock.elapsedRealtime()
            world.update { w ->
                val control = w.living.control.copy(
                    expression = expression,
                    expressionUntilMs = now + holdMs,
                    customExpressionId = null,
                )
                val living = w.living.copy(control = control)
                w.copy(living = living.copy(face = FaceEngine.update(w, living, now)))
            }
        }

        override suspend fun setCustomExpression(expressionId: String, holdMs: Long) {
            val now = SystemClock.elapsedRealtime()
            world.update { w ->
                val control = w.living.control.copy(
                    expression = FaceExpression.HAPPY_INTERACT,
                    expressionUntilMs = now + holdMs,
                    customExpressionId = expressionId,
                )
                val living = w.living.copy(control = control)
                w.copy(living = living.copy(face = FaceEngine.update(w, living, now)))
            }
        }

        override suspend fun playSound(effect: dev.mibot.core.behavior.RobotSoundEffect, whisper: Boolean) {
            runCatching { onPlaySound?.invoke(effect, whisper) }
        }

        override suspend fun playMelody(notes: List<dev.mibot.core.behavior.MelodyNote>, whisper: Boolean) {
            runCatching { onPlayMelody?.invoke(notes, whisper) }
        }

        override suspend fun speak(text: String, whisper: Boolean): Boolean {
            world.update {
                it.copy(
                    interaction = it.interaction.copy(
                        interactionState = InteractionState.SPEAKING,
                        lastRobotText = text,
                    ),
                )
            }
            return try {
                speakText(text, whisper)
            } finally {
                world.update {
                    if (it.interaction.interactionState == InteractionState.SPEAKING) {
                        it.copy(interaction = it.interaction.copy(interactionState = InteractionState.IDLE))
                    } else it
                }
            }
        }

        override suspend fun executeAction(action: AgentAction): ActionExecutionReport = when (action) {
            is AgentAction.GimbalYaw -> onGimbalYaw(action.deg)
            AgentAction.GimbalRecenter -> onGimbalRecenter()
            AgentAction.GimbalScan -> onGimbalScan()
            is AgentAction.MoveCm -> onMoveCm(action.cm, action.speed)
            is AgentAction.TurnDeg -> onTurnDeg(action.deg)
            is AgentAction.GotoPoint -> onGotoPoint(action.xM, action.yM, action.label, action.speed)
            is AgentAction.GotoLandmark -> onGotoLandmark(action.name, action.speed)
            AgentAction.ReturnHome -> onReturnHome()
            is AgentAction.Relocalize -> onRelocalize(action.mapName)
            is AgentAction.SaveMap -> onSaveMap(action.name)
            is AgentAction.AddLandmark -> onAddLandmark(action.name, action.category)
            AgentAction.RememberHome -> onRememberHome()
            AgentAction.ExploreRoom -> onStartExplore()
            is AgentAction.ObserveScene -> onObserveScene(action.prompt, action.camera)
            is AgentAction.PerformGesture -> ActionExecutionReport("gesture:${action.gesture.wireName}", true, "delegated")
            AgentAction.ClearEstop -> onClearEstop()
            AgentAction.WheelEscape -> onWheelAutoEscape?.invoke(latestSensorSnapshot.wheelSuspectMask)
                ?: ActionExecutionReport("wheel_escape", false, "未接入雷达脱困")
            is AgentAction.SetFloorMode -> {
                setFloorModeEnabled(action.enabled)
                ActionExecutionReport("set_floor_mode(${action.enabled})", true, if (action.enabled) "已切换为地面自由活动模式" else "已切换为桌面防摔模式")
            }
            is AgentAction.SetQuietMode -> {
                val cur = personalityStore.snapshot().quietHours
                updateQuietHours(action.enabled, cur.startHour, cur.endHour)
                ActionExecutionReport("set_quiet_mode(${action.enabled})", true, if (action.enabled) "已开启晚间勿扰" else "已关闭晚间勿扰")
            }
            is AgentAction.SendWechatMessage -> onSendWechatMessage(action.text, action.camera, action.priority)
            is AgentAction.GetWeather -> onGetWeather(action.city)
            AgentAction.QueryPcStatus -> onQueryPcStatus()
            is AgentAction.SetReminder -> ActionExecutionReport("set_reminder", true, "delegated")
            is AgentAction.AddUserRule -> ActionExecutionReport("add_user_rule", true, "delegated")
            is AgentAction.RemoveUserRule -> ActionExecutionReport("remove_user_rule", true, "delegated")
            is AgentAction.SetDormSentry -> ActionExecutionReport("set_dorm_sentry", true, "delegated")
            is AgentAction.SetFollowMode -> ActionExecutionReport("set_follow_mode", true, "delegated")
            is AgentAction.RunDormPatrol -> ActionExecutionReport("run_dorm_patrol", true, "delegated")
            is AgentAction.PerformShow -> ActionExecutionReport("perform_show", true, "delegated")
            is AgentAction.ActiveReshoot -> ActionExecutionReport("active_reshoot", true, "delegated")
            is AgentAction.UpsertPerson -> ActionExecutionReport("upsert_person", true, "delegated")
            is AgentAction.LeaveRelayMessage -> ActionExecutionReport("leave_relay_message", true, "delegated")
            is AgentAction.CapturePersonPhoto -> ActionExecutionReport("capture_person_photo", true, "delegated")
            AgentAction.StopAll -> {
                onStopAll()
                ActionExecutionReport("stop_all", true, "已执行急停")
            }
            is AgentAction.RunCustomSkill -> ActionExecutionReport("run_custom_skill", true, "delegated")
        }
    }

    val mindLoop = AutonomousMindLoop(
        scope = scope,
        personalityStore = personalityStore,
        skillEngine = skillEngine,
        situationDetector = situationDetector,
        cloudBrain = dynamicCloudClient,
        offlineBrain = OfflinePersonalityFallback(localDelegate = localBrainDelegate),
        actuator = actuator,
        worldProvider = { world.value },
        sensorProvider = { latestSensorSnapshot.copy(floorModeEnabled = _floorModeEnabled.value) },
        landmarksProvider = landmarksProvider,
        cameraFrameProvider = cameraFrameProvider,
        cameraFramesProvider = cameraFramesProvider,
        onCancelMotion = onCancelMotion,
        lidarSummaryProvider = lidarSummaryProvider,
        mapContextProvider = mapContextProvider,
        chassisTelemetryProvider = chassisTelemetryProvider,
        visualObstacleMap = visualObstacleMap,
        wechatSessionProvider = wechatSessionProvider,
        lastWeighInProvider = lastWeighInProvider,
        onReminderWechatPush = onReminderWechatPush,
        onUrgentWechatAlert = onUrgentWechatAlert,
        onRunDormPatrol = onRunDormPatrol,
        onVisualFaceTrack = onVisualFaceTrack,
        onPinObjectLandmark = onPinObjectLandmark,
        referencePersonPhotosProvider = { roommatePhotoStore.loadAllBase64(4) },
        referencePersonPhotosForFrameProvider = { liveB64 -> roommatePhotoStore.loadTopMatchesBase64(liveB64, limit = 2) },
        onCapturePersonPhoto = { name, cam ->
            val frames = runCatching { cameraFramesProvider?.invoke(cam) }.getOrNull()
            val jpeg = when (cam) {
                CameraChoice.BACK -> frames?.backJpegBase64 ?: frames?.frontJpegBase64
                else -> frames?.frontJpegBase64 ?: runCatching { cameraFrameProvider() }.getOrNull()
            }
            if (!jpeg.isNullOrBlank() && roommatePhotoStore.saveFromBase64(name, jpeg)) {
                personalityStore.upsertPerson(
                    name = name,
                    role = PersonRole.ROOMMATE,
                    photoEnrolled = true,
                    nowMs = System.currentTimeMillis(),
                )
                persistAndPublish()
                ActionExecutionReport("capture_person_photo($name)", true, "已拍下并保存「$name」的本地视觉参考照，以后看脸就能认出来！")
            } else {
                ActionExecutionReport("capture_person_photo($name)", false, "当前未能采集到清晰画面，请确认摄像头已开启")
            }
        },
        hasActiveMapProvider = hasActiveMapProvider,
        onWheelAutoEscape = onWheelAutoEscape,
        onPersist = ::persistAndPublish,
    )

    val mindStatus: StateFlow<MindStatusSnapshot> = mindLoop.status

    init {
        repository.loadInto(personalityStore, skillEngine)
        refreshKeyMask()
        publishSnapshots()
        if (_enabled.value) {
            startHeartbeat()
            mindLoop.scheduleNextSelfWake(35)
        }
    }

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        prefs.edit().putBoolean("enabled", value).apply()
        if (value) {
            startHeartbeat()
            mindLoop.scheduleNextSelfWake(25)
        } else {
            heartbeatJob?.cancel()
            heartbeatJob = null
            mindLoop.stopAll()
        }
    }

    fun setFloorModeEnabled(value: Boolean) {
        _floorModeEnabled.value = value
        prefs.edit().putBoolean("floorModeEnabled", value).apply()
    }

    fun updateQuietHours(enabled: Boolean, startHour: Int, endHour: Int) {
        personalityStore.updateQuietHours(
            NightQuietHours(enabled = enabled, startHour = startHour.coerceIn(0, 23), endHour = endHour.coerceIn(0, 23)),
            System.currentTimeMillis(),
        )
        persistAndPublish()
    }

    fun saveCloudConfig(endpointUrl: String, modelId: String, rawApiKey: String?): String? {
        val cleanEndpoint = endpointUrl.trim().ifBlank { OpenDesignPersonalityClient.DEFAULT_ENDPOINT }
        val cleanModel = modelId.trim().ifBlank { OpenDesignPersonalityClient.DEFAULT_MODEL }
        if (!cleanEndpoint.startsWith("https://") && !cleanEndpoint.startsWith("http://127.0.0.1")) {
            return "端点必须使用 https://（或本机回环）"
        }
        if (!rawApiKey.isNullOrBlank()) {
            val saved = runCatching { openDesignKeys.save(rawApiKey.trim()) }
            if (saved.isFailure) return "API Key 格式无效（需 16~512 位可见 ASCII 字符）"
        }
        _endpoint.value = cleanEndpoint
        _model.value = cleanModel
        prefs.edit()
            .putString("endpoint", cleanEndpoint)
            .putString("model", cleanModel)
            .apply()
        refreshKeyMask()
        return null
    }

    fun clearOpenDesignKey() {
        runCatching { openDesignKeys.forget() }
        refreshKeyMask()
    }

    fun registerRoommateVoiceprint(name: String) {
        if (personalityStore.upsertPerson(name = name, role = PersonRole.ROOMMATE, voiceEnrolled = true, nowMs = System.currentTimeMillis()) != null) {
            persistAndPublish()
        }
        // 录声纹时顺手静默拍一张前置参考照，声纹+人脸一次建档
        scope.launch {
            val jpeg = runCatching { cameraFramesProvider?.invoke(CameraChoice.FRONT)?.frontJpegBase64 ?: cameraFrameProvider() }.getOrNull()
            if (!jpeg.isNullOrBlank() && roommatePhotoStore.saveFromBase64(name, jpeg)) {
                personalityStore.upsertPerson(name = name, role = PersonRole.ROOMMATE, photoEnrolled = true, nowMs = System.currentTimeMillis())
                persistAndPublish()
            }
        }
    }

    fun onUserMessage(text: String, speakerIdentity: String = "unknown"): Boolean {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        world.update { it.copy(interaction = it.interaction.copy(lastUserText = cleaned)) }
        mindLoop.onUserMessage(cleaned, speakerIdentity = speakerIdentity)
        return true
    }

    /** 微信 ClawBot 入站消息入口（支持文字 + 主人发来的照片）：支持直接发舍友照片建档，并把回复同步回传微信。 */
    fun onWechatUserMessage(
        text: String,
        inboundImageBase64: String? = null,
        onSpeechReady: (String) -> Unit,
    ): Boolean {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        // 支持主人直接微信发一张舍友照片并配文“这是我舍友老王 / 记住舍友老王”完成人脸参考照建档
        if (!inboundImageBase64.isNullOrBlank()) {
            val wxRmMatch = Regex("(?:这是我舍友|这是舍友|记住舍友|记住这是)([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})").find(cleaned)
            val rmName = wxRmMatch?.groupValues?.getOrNull(1)?.trim()
            if (!rmName.isNullOrBlank() && roommatePhotoStore.saveFromBase64(rmName, inboundImageBase64)) {
                personalityStore.upsertPerson(name = rmName, role = PersonRole.ROOMMATE, photoEnrolled = true, nowMs = System.currentTimeMillis())
                persistAndPublish()
            }
        }
        world.update { it.copy(interaction = it.interaction.copy(lastUserText = "[微信] $cleaned")) }
        mindLoop.onUserMessage(
            text = "[主人从微信发来消息] $cleaned",
            speakerIdentity = "owner",
            inboundImageBase64 = inboundImageBase64,
            onSpeechReady = onSpeechReady,
        )
        return true
    }

    /** 旁听模式自然插话入口（未喊唤醒词时由阿瑟自行决定是否接话）。 */
    fun onAmbientOverhear(text: String, onChimedIn: (() -> Unit)? = null) {
        if (!_enabled.value) return
        mindLoop.onAmbientOverhear(text, onChimedIn)
    }

    /** 语音自然打断：取消当前思考轮次（TTS 停止由调用方同步触发）。 */
    fun cancelActiveTurnForBargeIn() {
        mindLoop.cancelCurrentTurn()
    }

    fun triggerAdventureNow() {
        mindLoop.scheduleNextSelfWake(AgenticBrainProtocol.MIN_NEXT_WAKE_SEC)
    }

    fun triggerGesture(gesture: EmbodiedGesture) {
        mindLoop.performGestureNow(gesture)
    }

    fun forgetMemory(id: String) {
        if (personalityStore.forget(id, System.currentTimeMillis())) persistAndPublish()
    }

    fun resetPersonality() {
        personalityStore.resetToSeed(System.currentTimeMillis())
        persistAndPublish()
    }

    fun setCustomSkillEnabled(id: String, enabled: Boolean) {
        if (skillEngine.setSkillEnabled(id, enabled)) persistAndPublish()
    }

    fun removeCustomSkill(id: String) {
        if (skillEngine.removeSkill(id)) persistAndPublish()
    }

    fun onStop() {
        mindLoop.stopAll()
        if (_enabled.value) {
            mindLoop.scheduleNextSelfWake(60)
        }
    }

    fun close() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        mindLoop.stopAll()
        runCatching { repository.save(personalityStore, skillEngine) }
    }

    private fun startHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching {
                    latestSensorSnapshot = sensorSampler().copy(floorModeEnabled = _floorModeEnabled.value)
                    mindLoop.onSensorHeartbeat()
                }
                delay(1_000L)
            }
        }
    }

    private fun resolveApiKey(): String? {
        val dedicated = runCatching { openDesignKeys.read() }.getOrNull()
        if (!dedicated.isNullOrBlank()) return dedicated
        return runCatching { sharedCloudKeys.read() }.getOrNull()
    }

    private fun refreshKeyMask() {
        _keyMasked.value = runCatching { CloudEndpoint.maskKey(resolveApiKey()) }.getOrNull()
    }

    private fun persistAndPublish() {
        runCatching { repository.save(personalityStore, skillEngine) }
        publishSnapshots()
    }

    private fun publishSnapshots() {
        _personalityState.value = personalityStore.snapshot()
        _skillState.value = skillEngine.snapshot()
    }
}
