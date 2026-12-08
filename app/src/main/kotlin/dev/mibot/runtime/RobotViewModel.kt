package dev.mibot.runtime

import android.app.Application
import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import dev.mibot.core.behavior.RobotRuntime
import dev.mibot.core.behavior.LivingLoop
import dev.mibot.core.body.BodyService
import dev.mibot.core.skills.GazeService
import dev.mibot.core.brain.*
import dev.mibot.core.events.EventJournal
import dev.mibot.core.link.ManualStopReadiness
import dev.mibot.core.link.SafetyStopProof
import dev.mibot.core.link.SessionStopEvidence
import dev.mibot.core.link.StopProof
import dev.mibot.core.state.*
import dev.mibot.runtime.brain.LocalBrainProvider
import dev.mibot.runtime.config.SettingsCatalog
import dev.mibot.runtime.esp.DegradedWheels
import dev.mibot.runtime.perception.AndroidPerception
import dev.mibot.runtime.navigation.VisionAutonomyController
import dev.mibot.runtime.navigation.VisionEspTransport
import dev.mibot.runtime.platform.PhoneTelemetry
import dev.mibot.runtime.platform.ReceiverRegistration
import dev.mibot.runtime.platform.ScaleDebugReceiver
import dev.mibot.runtime.voice.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File

class RobotViewModel(application: Application) : AndroidViewModel(application) {
    private val mainHandler = Handler(Looper.getMainLooper())
    /** The debug scale receiver, held so [onCleared] can unregister it instead of leaking it. */
    private var scaleDebugReceiver: ReceiverRegistration<android.content.BroadcastReceiver>? = null
    val world = WorldStateStore()
    val journal = EventJournal(capacity = 512, onRecord = { event ->
        // 秤这条链路要能被 logcat 取到做验收（播报文本、校验结论、退回模板都要留痕）。
        if (event.module == "scale" || (event.module == "voice" && event.event.startsWith("Tts"))) {
            android.util.Log.i(
                if (event.module == "scale") "MiBotScale" else "MiBotVoice",
                buildString {
                    append(event.event)
                    event.state?.let { append(" state=").append(dev.mibot.runtime.diagnostics.diagnosticText(it)) }
                    event.latencyMs?.let { append(" latencyMs=").append(it) }
                    event.result?.let { append(" result=").append(dev.mibot.runtime.diagnostics.diagnosticText(it)) }
                    event.error?.let { append(" error=").append(dev.mibot.runtime.diagnostics.diagnosticText(it)) }
                },
            )
        }
    })
    /**
     * 云端 Gemini TTS 为主、Android 系统 TTS 为离线兜底。
     * 密钥沿用 App 现有云端配置的加密存储（[dev.mibot.runtime.brain.CloudKeyStore]，与 `cloud.apiKey`
     * 同一份），不硬编码、不写日志；没有密钥、合成失败/超时或额度受限时自动回落系统 TTS。
     */
    private val cloudKeys = dev.mibot.runtime.brain.CloudKeyStore(application)
    private val systemSpeechOutput = AndroidSpeechOutput(application, journal)
    private val geminiSpeechOutput = GeminiTtsSpeechOutput(
        fallback = systemSpeechOutput,
        journal = journal,
        apiKey = cloudKeys::read,
        closeFallback = { systemSpeechOutput.close() },
    )
    /**
     * 微软 Edge Neural TTS（默认「晓伊」活泼灵动中文神经语音，免密钥、自然度高）为主，
     * 断网或合成异常时自动无感回落至 Gemini TTS → Android 系统离线 TTS。
     */
    val speechOutput = dev.mibot.runtime.voice.EdgeNeuralTtsSpeechOutput(
        context = application,
        fallback = geminiSpeechOutput,
        journal = journal,
        closeFallback = { geminiSpeechOutput.close() },
    )

    fun previewTtsVoice() {
        viewModelScope.launch {
            val v = speechOutput.selectedVoice.value
            speechOutput.speak("你好呀，我是你的灵动小搭子米宝，现在用的是${v.shortLabel}神经语音，听起来是不是自然多了？", whisper = false)
        }
    }
    /** 端侧大脑服务：称重播报也要用它（已部署的 llama.cpp 链路），所以先于 scale 初始化。 */
    private val ownedBrainService = dev.mibot.runtime.brain.OwnedBrainService(application)
    val brainServiceState = ownedBrainService.state
    val speechInput = AndroidSpeechInput(application, journal)
    /**
     * Which body this process runs is fixed at construction because the Runtime's STOP, epoch and
     * stop latch all belong to that one binding. The choice is made by [ProductionBodyAssembly]:
     * either the real ESP body or the simulated one behind the explicit [SimulatedBodyPreference.KEY_SIMULATE_BODY] flag.
     */
    private val simulatedBodyPreferences = application.getSharedPreferences(SimulatedBodyPreference.FILE, 0)
    private val simulationEnabled = SimulatedBodyPreference.simulationSelected(simulatedBodyPreferences)
    lateinit var body: BodyService
        private set
    /** True when this process runs a software body; the settings page shows REAL/SIM from this label. */
    val bodyIsSimulated: Boolean get() = body.isSimulated

    private val usbAdapter = dev.mibot.runtime.usb.AndroidDiagnosticSerialAdapter(application)
    val usb = dev.mibot.core.usb.DiagnosticLink(usbAdapter, now = android.os.SystemClock::elapsedRealtime, log = { journal.record("usb", "Diagnostic", state = it) })
    val motors = dev.mibot.core.usb.MotorBenchSkills(usb, BuildConfig.MOTOR_BENCH_APPROVED)
    /** WP-C2: every App STOP/ESTOP transmission is attributed here (App-private JSONL). */
    private val stopTrace = dev.mibot.runtime.esp.FileStopAttributionSink(
        File(application.filesDir, "explore_traces"),
    )
    val usbEsp = dev.mibot.runtime.usb.UsbEspClient(usb, viewModelScope, stopTrace = stopTrace)
    val esp = dev.mibot.runtime.esp.EspWifiClient(application, viewModelScope, stopTrace)
    val espBle = dev.mibot.runtime.esp.ble.EspBleClient(application, viewModelScope, closeWifiSession = {
        // D041: connecting a transport must never disturb the other one. There is nothing to close
        // here — the BLE client only claims a session when the ESP reports no owner at all, and moving
        // an *existing* motion session is an explicit TAKEOVER that DualLinkController issues and the
        // ESP arbitrates. Clearing the Wi-Fi preference or tearing the socket down for a BLE connect
        // was the defect this replaces.
        true
    }, stopTrace = stopTrace)
    init {
        // Constructed after `esp`: the real ESP adapter wraps that client. The factory refuses a
        // count-goal body bound to a live finite-goal sink; only EspBodyService or an explicitly
        // simulated body may be installed here.
        body = ProductionBodyAssembly.create(
            mode = if (simulationEnabled) BodyAssemblyMode.SIMULATED else BodyAssemblyMode.REAL_ESP,
            monotonicMs = android.os.SystemClock::elapsedRealtime,
            realEspBody = {
                val transport = dev.mibot.runtime.esp.EspWifiBodyTransport(
                    esp, viewModelScope,
                    endpoint = { esp.state.value.endpoint },
                    token = { esp.savedToken() },
                )
                transport.createBody(viewModelScope) {
                    runCatching {
                        BodySwitchController.isExploreActive(exploreCoordinator.status.value.phase) ||
                            gotoCoordinator.isActive() ||
                            visionNavigation.status.value.active ||
                            links.view.value.holding
                    }.getOrDefault(false)
                }
            },
        )
    }
    val mobileFallback = dev.mibot.runtime.platform.MobileFallbackNetworkController(
        application, viewModelScope,
        restoreEspWifi = {
            if (links.view.value.mode != "USB_ONLY") { esp.discover(); esp.restoreConnection() }
        },
        espWifiConnected = { esp.state.value.connection == "CONNECTED" },
    )
    /**
     * Dual link: both transports stay connected and keep reporting; only the motion control channel is
     * exclusive, and the ESP arbitrates who holds it. The controller is the single place that knows
     * which client's renewal loop is running.
     */
    val links = dev.mibot.runtime.esp.DualLinkController(viewModelScope, esp, espBle, usbEsp, journal)
    /**
     * 体脂秤运行时：空闲扫描、称重、端侧模型播报、TTS、按外网绑定的补传。
     * 只在 Mi9 本体上启动（CONSOLE_ONLY 的遥控端不碰秤）。
     */
    val scale = dev.mibot.runtime.scale.ScaleRuntime(
        application, viewModelScope, esp, mobileFallback.cloudNetwork, speechOutput, journal,
        ensureModel = { ensureScaleBrainReady() },
        deferNarrationSpeech = { deferScaleNarrationSpeech() },
        onWeighingDetected = { approachScaleLandmarkAndFace() },
    )

    // ---------------------------------------------------------------- L0 分屏结果卡编排与语音队列
    private val splitCardLock = Any()
    private val cardSpeechLock = Any()
    @Volatile private var faceScreenVisible = false
    private var spokenDirectlyScaleSequence = Long.MIN_VALUE
    private var lastObservedStopEpoch = Long.MIN_VALUE
    private var navActiveStartedAtMs = 0L
    private var cardSpeechPumpJob: kotlinx.coroutines.Job? = null
    private val cancelledCardSpeechIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private var cardTtsQueueRef: dev.mibot.core.voice.TtsQueue? = null
    private val cardTtsOutput = object : dev.mibot.core.voice.SpeechOutputService {
        override suspend fun speak(text: String): Boolean {
            val id = cardTtsQueueRef?.currentId()
            if (id != null && cancelledCardSpeechIds.remove(id)) return true
            return speechOutput.speak(text)
        }
        override fun stop() {
            speechOutput.stop()
        }
    }
    private val cardTtsQueue = dev.mibot.core.voice.TtsQueue(cardTtsOutput).also { cardTtsQueueRef = it }
    private val cardSpeechSink = object : dev.mibot.core.behavior.CardSpeechSink {
        override fun enqueue(
            text: String,
            priority: dev.mibot.core.voice.TtsQueue.Priority,
            nowMs: Long,
        ): Long? {
            if (cardTtsQueue.isStopLatched && world.value.system.runtimeState != SystemState.EMERGENCY) {
                cardTtsQueue.resume()
            }
            val result = cardTtsQueue.enqueue(text, priority, nowMs)
            if (!result.accepted) {
                journal.record("voice", "CardTtsRejected", state = result.dropReason?.name, result = text)
                return null
            }
            ensureCardSpeechPump()
            return result.id
        }

        override fun cancelIfCurrent(id: Long) {
            cancelledCardSpeechIds.add(id)
            if (cardTtsQueue.currentId() == id) {
                cardTtsQueue.cancelCurrent()
                cancelledCardSpeechIds.remove(id)
            }
        }
    }
    private val nonActiveNavStates = setOf(
        NavigationStatus.IDLE,
        NavigationStatus.ARRIVED,
        NavigationStatus.FAILED,
        NavigationStatus.CANCELLED,
    )
    private val splitCardChoreographer = dev.mibot.core.behavior.SplitCardChoreographer(
        sink = cardSpeechSink,
        navMetrics = dev.mibot.core.behavior.NavArrivalMetrics { now ->
            val elapsed = if (navActiveStartedAtMs > 0L) (now - navActiveStartedAtMs).coerceAtLeast(0L) else 0L
            dev.mibot.core.behavior.NavArrivalFields(destination = "", elapsedMs = elapsed, distanceM = null)
        },
    )
    private val _splitCardState = MutableStateFlow(dev.mibot.core.behavior.CardFrameOutput())
    val splitCardState: StateFlow<dev.mibot.core.behavior.CardFrameOutput> = _splitCardState.asStateFlow()

    private fun deferScaleNarrationSpeech(): Boolean {
        val eligible = !BuildConfig.CONSOLE_ONLY && inForeground && faceScreenVisible
        if (!eligible) {
            scale.state.value.lastCompleted?.sequence?.let { seq ->
                synchronized(splitCardLock) {
                    if (seq > spokenDirectlyScaleSequence) spokenDirectlyScaleSequence = seq
                }
            }
        }
        return eligible
    }

    private fun ensureCardSpeechPump() {
        synchronized(cardSpeechLock) {
            if (cardSpeechPumpJob?.isActive == true) return
            cardSpeechPumpJob = viewModelScope.launch {
                while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                    when (val outcome = cardTtsQueue.dequeue(android.os.SystemClock.elapsedRealtime())) {
                        is dev.mibot.core.voice.TtsQueue.Outcome.Started -> {
                            cardTtsQueue.finish()
                        }
                        is dev.mibot.core.voice.TtsQueue.Outcome.Retrying -> {
                            kotlinx.coroutines.delay(50L)
                        }
                        is dev.mibot.core.voice.TtsQueue.Outcome.Dropped -> {
                            journal.record("voice", "CardTtsDropped", state = outcome.reason.name)
                        }
                        is dev.mibot.core.voice.TtsQueue.Outcome.Idle -> {
                            val done = synchronized(cardSpeechLock) {
                                if (cardTtsQueue.pendingCount() == 0 || cardTtsQueue.isStopLatched) {
                                    cardSpeechPumpJob = null
                                    true
                                } else {
                                    false
                                }
                            }
                            if (done) break
                        }
                    }
                }
                if (cardTtsQueue.pendingCount() == 0 && cardTtsQueue.currentId() == null) {
                    cancelledCardSpeechIds.clear()
                }
            }
        }
    }

    fun setFaceScreenVisible(visible: Boolean) {
        faceScreenVisible = visible
        if (!visible) abortSplitCard()
    }

    fun stepSplitCard(nowMs: Long = android.os.SystemClock.elapsedRealtime()) {
        if (BuildConfig.CONSOLE_ONLY) return
        val w = world.value
        val scaleUi = scale.state.value
        val output = synchronized(splitCardLock) {
            val navStatus = w.navigation.status
            if (navStatus !in nonActiveNavStates) {
                if (navActiveStartedAtMs == 0L) navActiveStartedAtMs = nowMs
            } else if (navStatus != NavigationStatus.ARRIVED) {
                navActiveStartedAtMs = 0L
            }

            val stopEdge = w.safety.motionStopLatch && w.safety.motionEpoch != lastObservedStopEpoch
            if (w.safety.motionStopLatch) lastObservedStopEpoch = w.safety.motionEpoch
            val stopLatched = w.system.runtimeState == SystemState.EMERGENCY || stopEdge
            if (!stopLatched && cardTtsQueue.isStopLatched) {
                cardTtsQueue.resume()
            }

            val completed = scaleUi.lastCompleted?.takeIf { it.sequence > spokenDirectlyScaleSequence }
            val result = splitCardChoreographer.update(
                dev.mibot.core.behavior.CardFrameInput(
                    now = nowMs,
                    personPresent = w.perception.personVisible == true,
                    weighing = scaleUi.weighing,
                    completed = completed,
                    navigation = w.navigation,
                    battery = dev.mibot.core.behavior.DefaultPhoneBatterySource.read(w),
                    stopLatched = stopLatched,
                ),
            )
            if (navStatus == NavigationStatus.ARRIVED) navActiveStartedAtMs = 0L
            result
        }
        _splitCardState.value = output
    }

    fun abortSplitCard(nowMs: Long = android.os.SystemClock.elapsedRealtime()) {
        val w = world.value
        val scaleUi = scale.state.value
        val output = synchronized(splitCardLock) {
            splitCardChoreographer.update(
                dev.mibot.core.behavior.CardFrameInput(
                    now = nowMs,
                    personPresent = w.perception.personVisible == true,
                    weighing = scaleUi.weighing,
                    completed = scaleUi.lastCompleted,
                    navigation = w.navigation,
                    battery = dev.mibot.core.behavior.DefaultPhoneBatterySource.read(w),
                    stopLatched = true,
                ),
            )
        }
        _splitCardState.value = output
    }

    /**
     * 只读局域网接口（+ UDP 自动发现），给装在别的手机上的「体脂秤」App 读数据。
     * 主 App 界面上没有入口，纯后台跑。
     */
    private val scaleStore = dev.mibot.runtime.scale.ScaleStore(application)
    private val arthurSound = dev.mibot.runtime.voice.ArthurSoundSynthesizer(viewModelScope)
    private var lastMusicSwayDir: Int = 1
    private var lastMusicSwayAtMs: Long = 0L
    val ambientEnvMonitor = dev.mibot.runtime.perception.AmbientEnvSensorMonitor(
        context = application,
        onLightsOff = {
            dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                props = listOf(
                    dev.mibot.core.behavior.VectorPropSpec(
                        type = dev.mibot.core.behavior.VectorPropType.MOON_ZZZ,
                        anchor = dev.mibot.core.behavior.VectorPropAnchor.TOP_RIGHT,
                        motion = dev.mibot.core.behavior.VectorPropMotion.FLOAT,
                    ),
                ),
                durationMs = 15_000L,
            )
            val now = android.os.SystemClock.elapsedRealtime()
            world.update { w ->
                val control = w.living.control.copy(
                    expression = dev.mibot.core.state.FaceExpression.SLEEPY,
                    expressionUntilMs = now + 10_000L,
                )
                val living = w.living.copy(control = control)
                w.copy(living = living.copy(face = dev.mibot.core.behavior.FaceEngine.update(w, living, now)))
            }
        },
        onMorningLightsOn = {
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            val quiet = personalityController.personalityState.value.quietHours.isQuietAt(hour)
            if (!quiet) {
                arthurSound.play(dev.mibot.core.behavior.RobotSoundEffect.SIGH_TIRED, quiet = false)
            }
            val now = android.os.SystemClock.elapsedRealtime()
            world.update { w ->
                val control = w.living.control.copy(
                    expression = dev.mibot.core.state.FaceExpression.YAWN_DROWSY,
                    expressionUntilMs = now + 4_500L,
                )
                val living = w.living.copy(control = control)
                w.copy(living = living.copy(face = dev.mibot.core.behavior.FaceEngine.update(w, living, now)))
            }
        },
        onMusicBeat = { _ ->
            val nowMs = System.currentTimeMillis()
            dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                props = listOf(
                    dev.mibot.core.behavior.VectorPropSpec(
                        type = dev.mibot.core.behavior.VectorPropType.MUSIC_NOTE,
                        anchor = dev.mibot.core.behavior.VectorPropAnchor.ORBIT,
                        motion = dev.mibot.core.behavior.VectorPropMotion.BOUNCE,
                    ),
                ),
                durationMs = 3_500L,
                nowMs = nowMs,
            )
            // 音乐节拍轻摇云台（严格限制在 ±20° 偏航内，节流 1.2s）
            if (gimbalReady && nowMs - lastMusicSwayAtMs >= 1_200L) {
                lastMusicSwayAtMs = nowMs
                lastMusicSwayDir = -lastMusicSwayDir
                val targetDelta = lastMusicSwayDir * 14.0
                val projected = (gimbalYaw.estimatedYawDeg + targetDelta).coerceIn(-65.0, 65.0)
                val safeDelta = projected - gimbalYaw.estimatedYawDeg
                if (kotlin.math.abs(safeDelta) >= 4.0) {
                    viewModelScope.launch {
                        runCatching {
                            gimbalTurns.turn(safeDelta, gimbalChannelPreference.value)
                            _gimbalYawDeg.value = gimbalYaw.estimatedYawDeg
                        }
                    }
                }
            }
        },
    ).also { it.start() }
    private val scaleLan = dev.mibot.runtime.scale.ScaleLanServer(
        viewModelScope, scaleStore, journal,
    )
    /**
     * 小米 9 本体直连微信 ClawBot（iLink 协议）：支持主动给主人发消息/照片、双向微信图文指令控制。
     */
    val weixinClawBot: dev.mibot.runtime.wechat.WeixinClawBotClient =
        dev.mibot.runtime.wechat.WeixinClawBotClient(
            context = application,
            scope = viewModelScope,
            journal = journal,
            onInboundMessage = { text, inboundImageBase64 ->
                // 收到主人微信时播放专属电子萌音效并闪一下雀跃表情
                val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
                val quiet = personalityController.personalityState.value.quietHours.isQuietAt(hour)
                arthurSound.play(dev.mibot.core.behavior.RobotSoundEffect.WECHAT_DING, quiet = quiet)
                dev.mibot.core.behavior.CustomExpressionRegistry.emitTransientProps(
                    props = listOf(
                        dev.mibot.core.behavior.VectorPropSpec(
                            type = dev.mibot.core.behavior.VectorPropType.ENVELOPE,
                            anchor = dev.mibot.core.behavior.VectorPropAnchor.TOP_RIGHT,
                            motion = dev.mibot.core.behavior.VectorPropMotion.GAZE_TRACK,
                        ),
                    ),
                    durationMs = 5_000L,
                )
                val now = android.os.SystemClock.elapsedRealtime()
                world.update { w ->
                    val control = w.living.control.copy(
                        expression = dev.mibot.core.state.FaceExpression.EXCITED,
                        expressionUntilMs = now + 3_500L,
                    )
                    val living = w.living.copy(control = control)
                    w.copy(living = living.copy(face = dev.mibot.core.behavior.FaceEngine.update(w, living, now)))
                }
                val remoteCmd = dev.mibot.core.personality.WechatCommandRouter.parse(text)
                if (remoteCmd != null) {
                    viewModelScope.launch {
                        handleWechatRemoteCommand(remoteCmd, quiet)
                    }
                    return@WeixinClawBotClient
                }
                personalityController.onWechatUserMessage(text, inboundImageBase64) { replySpeech ->
                    viewModelScope.launch {
                        weixinClawBot.sendProactiveMessage(
                            text = replySpeech,
                            priority = "urgent",
                            isDirectReply = true,
                        )
                    }
                }
            },
        )
    /**
     * 远程流式 OTA 服务（18314 端口）：支持经 Tailscale/局域网无线升级小米 9 App、转发 ESP32-S3 OTA 与微信配对接口。
     */
    private val remoteOta = dev.mibot.runtime.update.RemoteOtaServer(
        context = application,
        journal = journal,
        tokenProvider = { listOf(navAdminTokenStored.value, esp.savedToken()) },
        espHostProvider = { esp.state.value.endpoint.ifBlank { esp.savedEndpoint() } },
        onVoiceModelUpdated = { arthurVoice.reloadIfReady() },
        wechatClientProvider = { weixinClawBot },
    )
    @Volatile private var arthurSpeakingNow: Boolean = false
    /**
     * 阿瑟全本地语音对话引擎（sherpa-onnx Silero VAD + Paraformer 中文离线识别 + 硬件 AEC）：
     * 支持喊「阿瑟」立刻回应、连续对话、播报中自然打断以及无唤醒词旁听自然插话。
     */
    val arthurVoice: dev.mibot.runtime.voice.ArthurVoiceEngine = dev.mibot.runtime.voice.ArthurVoiceEngine(
        context = application,
        scope = viewModelScope,
        journal = journal,
        isBotSpeaking = { arthurSpeakingNow },
        isQuietHours = {
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            personalityController.personalityState.value.quietHours.isQuietAt(hour)
        },
        onWakeAck = { ack ->
            arthurSound.play(dev.mibot.core.behavior.RobotSoundEffect.GREET_TRILL, quiet = false)
            val now = android.os.SystemClock.elapsedRealtime()
            world.update { w ->
                val control = w.living.control.copy(
                    expression = dev.mibot.core.state.FaceExpression.HAPPY,
                    expressionUntilMs = now + 4_000L,
                )
                val living = w.living.copy(control = control)
                w.copy(living = living.copy(face = dev.mibot.core.behavior.FaceEngine.update(w, living, now)))
            }
            arthurSpeakingNow = true
            try {
                speechOutput.speak(ack, whisper = false)
            } finally {
                arthurSpeakingNow = false
                arthurVoice.noteBotFinishedSpeaking()
            }
        },
        onUserSpeech = { text ->
            personalityController.onUserMessage(text)
        },
        onUserSpeechWithSpeaker = { text, speaker ->
            personalityController.onUserMessage(text, speakerIdentity = speaker)
        },
        onRoommateVoiceEnrolled = { name ->
            personalityController.registerRoommateVoiceprint(name)
        },
        onBargeIn = {
            runCatching { personalityController.cancelActiveTurnForBargeIn() }
            runCatching { speechOutput.stop() }
            arthurSpeakingNow = false
        },
        onEmergencyStop = {
            stop()
        },
        onAmbientOverhear = { snippet, onChimedIn ->
            personalityController.onAmbientOverhear(snippet, onChimedIn)
        },
    )
    /**
     * 飞利浦 DLK35102 蓝牙全景云台：与 ESP 底盘彼此独立的第二条硬件控制通道。
     *
     * 不参与 ARM / 250ms 租约 / DualLink 仲裁：设备自带动作计时器，转满角度自动停并上报，
     * 应用侧不做心跳续租。云台未连接时 [stopGimbalOnStop] 不会下发停止帧，避免把
     * 一次无关的底盘 STOP 误记成云台错误。
     */
    private val _gimbalState = MutableStateFlow(dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.DISCONNECTED)
    val gimbalState: StateFlow<dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State> = _gimbalState
    val gimbal = dev.mibot.runtime.esp.gimbal.PhilipsGimbalController(application, viewModelScope) { state ->
        _gimbalState.value = state
        publishGimbalObservation(state)
        if (state == dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.ERROR ||
            state == dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.DISCONNECTED
        ) journal.record("gimbal", "State", state = state.name)
    }
    /** READY 是刚连上、DONE 是上一条动作已走完——两者都能下发新动作；ROTATING/CONNECTING 拒绝。 */
    val gimbalReady: Boolean get() = dev.mibot.runtime.esp.gimbal.canDispatchTurn(_gimbalState.value)

    /**
     * 云台的软件限位与估算角。设备没有绝对角度回读，[gimbalYaw] 是应用侧累计的估算值，
     * 用来防止同方向无限绕死排线；软限位本身持久化在 `gimbal-settings`，可被配网页修改。
     */
    private val gimbalPreferences = application.getSharedPreferences("gimbal-settings", 0)
    val gimbalYaw = dev.mibot.runtime.esp.gimbal.GimbalYaw(
        minDeg = gimbalPreferences.getFloat("softMinDeg", -90f).toDouble(),
        maxDeg = gimbalPreferences.getFloat("softMaxDeg", 90f).toDouble(),
    )
    private val gimbalChannelPreference = MutableStateFlow(
        runCatching { dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel.valueOf(gimbalPreferences.getString("channel", "FAST")!!) }
            .getOrDefault(dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel.FAST))
    val gimbalChannel: StateFlow<dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel> = gimbalChannelPreference
    /** 云台转到多少度由 UI 文案回读：Compose 不能读私有 var，所以这里镜像一个状态流。 */
    private val _gimbalYawDeg = MutableStateFlow(gimbalYaw.estimatedYawDeg)
    val gimbalYawDeg: StateFlow<Double> = _gimbalYawDeg

    /**
     * 把云台的在线/健康/估算偏航写进 `WorldState.gimbal`（canonical v1.3 的 observedState 来源）。
     *
     * 口径只有一条：**不知道就是 null**。设备没有绝对角回读，所以未连接时不写 0 冒充"回中"；
     * `healthy` 只在 READY/DONE/ERROR 这三种可判定的状态上给值。这里只描述观测，不参与授权。
     */
    private fun publishGimbalObservation(state: dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State) {
        val healthy = when (state) {
            dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.READY,
            dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.DONE -> true
            dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.ERROR -> false
            else -> null
        }
        val connected = state != dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.DISCONNECTED
        // 构造顺序保护：状态回调可能在 gimbalYaw 初始化之前到达，读不到就保持未知。
        val yaw = if (connected) runCatching { gimbalYaw.estimatedYawDeg }.getOrNull() else null
        world.update {
            it.copy(gimbal = dev.mibot.core.state.GimbalInfo(connected = connected, state = state.name, healthy = healthy, yawDeg = yaw))
        }
    }

    /** 估算角变化后同步 UI 镜像与 world.gimbal：两者读的都是同一个 [gimbalYaw]。 */
    private fun syncGimbalYaw() {
        _gimbalYawDeg.value = gimbalYaw.estimatedYawDeg
        publishGimbalObservation(_gimbalState.value)
    }
    val gimbalTurns = dev.mibot.runtime.esp.gimbal.GimbalTurnController(
        gimbalYaw,
        canDispatch = { gimbalReady },
        channel = { gimbalChannelPreference.value },
        // The raw rotate now reports whether the GATT write was accepted, so a failed write no
        // longer advances the estimated angle into the soft limit.
        sendFrame = { deg, clockwise, channel -> gimbal.rotate(deg, clockwise, channel) },
        // Manual override wins: an arbiter owner would otherwise keep issuing its own absolute
        // target every 50 ms alongside the operator's button.
        onManualTakeover = { onGimbalManualTakeover() },
        isRotating = { _gimbalState.value == dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.ROTATING },
    )

    /**
     * P2 仲裁层接线点：驱动端口 + 执行器适配器。两者只是把现有路径（[gimbalTurns] / [gimbal.stop]）
     * 暴露给 `core.gimbal.GimbalArbiter`，**不新增下发路径**；为 null 的空闲注入点见 [gimbalArbiter]。
     * 适配器运行时读取 [gimbalYaw] 的软限位，配网页改限位即时生效，无需重建。
     */
    val gimbalDrivePort = dev.mibot.runtime.esp.gimbal.PhilipsGimbalDrivePort(
        turns = gimbalTurns,
        yaw = gimbalYaw,
        stateProvider = { _gimbalState.value },
        channel = { gimbalChannelPreference.value },
        stopAction = { gimbal.stop() },
    )
    val gimbalDriveSink: dev.mibot.core.gimbal.GimbalDriveAdapter =
        dev.mibot.core.gimbal.GimbalDriveAdapter(
            port = gimbalDrivePort,
            minYawDeg = { gimbalYaw.softMinDeg },
            maxYawDeg = { gimbalYaw.softMaxDeg },
        )

    /**
     * 云台仲裁器：默认就在本进程构造好，`sink` 是 [gimbalDriveSink]（既有 `gimbalTurns` 路径，
     * **不新增下发路径**）。没有请求时 `tick()` 只做空转，既有公共行为（手动按钮、回中、零点、
     * 技能 `look_direction`）完全不变；上层若要替换配置（限位/释放窗口）可直接赋新实例。
     * 注意：仲裁 tick 推进的估算角以 [gimbalYaw] 为准，[gimbalYawDeg] 镜像由节拍回调按需刷新。
     */
    var gimbalArbiter: dev.mibot.core.gimbal.GimbalArbiter? =
        dev.mibot.core.gimbal.GimbalArbiter(dev.mibot.core.gimbal.GimbalArbiterConfig(), gimbalDriveSink)

    /**
     * Manual gimbal input must take the arbiter's owner away before it writes a frame. Kept as a
     * method (not a property lambda) so [gimbalTurns] can wire it without a forward property
     * reference, and the arbiter itself stays replaceable by the caller.
     */
    private fun onGimbalManualTakeover() {
        gimbalArbiter?.cancelAll()
    }

    /**
     * P2 仲裁节拍：固定 50 ms 推进 [gimbalArbiter]，单协程挂在 [viewModelScope]，不另起线程。
     * 两次 tick 间隔超过 250 ms（调度器卡顿/进程被冻结）时，ticker 释放当前 owner 并进入
     * STOPPED，不用滞后的时钟把旧目标猛甩出去。没有注入仲裁器时返回 IDLE，空转不积压目标。
     */
    private val gimbalArbiterTicker = dev.mibot.core.gimbal.GimbalArbiterTicker(
        arbiter = { gimbalArbiter },
        clock = android.os.SystemClock::elapsedRealtime,
        onOutput = { report ->
            // UI 镜像只在真的动了的时候刷新，避免每拍都触发重组。
            if (report.output?.moved == true) syncGimbalYaw()
        },
    )

    /** 启动仲裁节拍（幂等：runUntilCancelled 只挂一个协程，重复调用不会再起第二个）。 */
    private fun startGimbalArbiterTicker() {
        if (gimbalArbiterTickerStarted) return
        gimbalArbiterTickerStarted = true
        viewModelScope.launch { gimbalArbiterTicker.runUntilCancelled() }
    }

    private var gimbalArbiterTickerStarted = false

    /** 大脑技能看到的云台：`look_direction` 优先云台，`search` / `inspect` 先小扫一圈。 */
    private val gimbalGaze = dev.mibot.runtime.esp.gimbal.PhilipsGazeAdapter(
        gimbalTurns,
        availability = { gimbalReady },
        sweepDeg = 45.0,
        stepPause = { turnDeg ->
            // 等设备真的转完（估算时长 + 余量），下一步才不会因为 ROTATING 被拒；
            // 这只是扫视技能自己的等待，不占用决策循环，也不碰 STOP / 租约。
            val dps = gimbalChannelPreference.value.dps.toDouble()
            kotlinx.coroutines.delay((turnDeg / dps * 1_000.0).toLong().coerceIn(200L, 6_000L) + 300L)
        },
        // canonical v1.3：Runtime 的 STOP / 动作失败兜底也要刹停云台，而这条通道只能从技能层发起。
        // 与 safetyStop 里的同一次停止请求重复出现是安全的：stopGimbalOnStop 只在可能仍在动作时下发。
        stopHook = { stopGimbalOnStop() },
    )
    fun gazeService(): GazeService = gimbalGaze

    // 声明在 gimbalGaze 之后：Kotlin 按声明顺序初始化属性，Runtime 构造时就要拿到同一份 gaze。
    val runtime = RobotRuntime(viewModelScope, world, body, BrainRouter(timeoutMs = 85_000), speechOutput, journal, monotonicMs = android.os.SystemClock::elapsedRealtime,
        gaze = gimbalGaze,
        safetyStop = { emergency ->
            cancelProviderProbe()
            // Every channel is isolated. A client throwing must never short-circuit the other
            // STOP paths: that is exactly how one dead link used to leave the other link moving.
            if (emergency) {
                runCatching { motors.emergencyStop() }
                runCatching { usbEsp.emergencyStop(dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
                runCatching { esp.emergencyStop(dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
                runCatching { if (espBle.state.value.connection == "CONNECTED") espBle.emergencyStop(dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
            } else {
                runCatching { motors.stop() }
                runCatching { usbEsp.stop(dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
                runCatching { esp.stop(dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
                runCatching { if (espBle.state.value.connection == "CONNECTED") espBle.stop(dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
            }
            // 云台是独立的物理自由度：Runtime 的 STOP/紧急停止必须同时刹停它，否则底盘停了云台还在转。
            // 未连接时不下发停止帧，也不会把状态误推成 ERROR。
            runCatching { stopGimbalOnStop() }
        }, backgroundSafetyStop = {
            cancelProviderProbe()
            // The gateway, not the raw clients: the page teardown/background path must not bypass
            // DualLinkController, and each channel is isolated inside releaseAll.
            links.releaseAll("background", dev.mibot.runtime.esp.StopCallerTag.APP_LIFECYCLE_PAUSE)
        })

    fun connectGimbal(address: String = gimbalPreferences.getString("address",
        dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.DEFAULT_ADDRESS) ?: dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.DEFAULT_ADDRESS) {
        journal.record("gimbal", "Connect", state = address)
        gimbal.connect(address)
    }

    fun disconnectGimbal() {
        journal.record("gimbal", "Disconnect")
        gimbal.disconnect()
    }

    /**
     * 手动旋转：先过软限位再下发。正值 = 向左（CCW），与 `look_direction` 符号一致。
     *
     * 到达限位时返回拒绝原因，UI 据此提示「已达限位」，不会让云台继续同方向绕。
     */
    fun rotateGimbal(
        degrees: Float,
        clockwise: Boolean,
        channel: dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel =
            gimbalChannelPreference.value,
    ): dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome {
        val signed = if (clockwise) -degrees.toDouble() else degrees.toDouble()
        val outcome = gimbalTurns.turn(signed, channel)
        syncGimbalYaw()
        journal.record("gimbal", "Rotate",
            state = "deg=$degrees cw=$clockwise ch=${channel.code} result=${
                when (outcome) {
                    is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Sent -> "SENT clamped=${outcome.clamped}"
                    is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Refused -> "REFUSED ${outcome.reason}"
                }
            }")
        return outcome
    }

    /** 回中：估算 0°，下反向动作；未连接或转动中不改变估算值。 */
    fun recenterGimbal(): dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome {
        val outcome = gimbalTurns.recenter()
        syncGimbalYaw()
        journal.record("gimbal", "Recenter", state = "yaw=${gimbalYaw.estimatedYawDeg}")
        return outcome
    }

    /** 把当前估算角定义为零点：纯软件，不下发帧；云台转动中拒绝重置以保护软限位基准。 */
    fun setGimbalZeroPoint(): Boolean {
        val ok = gimbalTurns.setZeroPoint()
        syncGimbalYaw()
        journal.record("gimbal", "SetZero", state = if (ok) "yaw=0" else "REFUSED_ROTATING")
        return ok
    }

    /** 配网页改软限位后立刻生效：同一个 [gimbalYaw] 对象被读，不需要重建。 */
    fun applyGimbalLimits(minDeg: Double, maxDeg: Double, channel: String?) {
        gimbalYaw.softMinDeg = minDeg
        gimbalYaw.softMaxDeg = maxDeg
        syncGimbalYaw()
        if (channel != null) runCatching {
            gimbalChannelPreference.value = dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel.valueOf(channel)
        }
    }

    /**
     * 切换云台转速通道（设备唯一的“模式”）：立即生效并持久化到 `gimbal-settings`。
     * 远程 `GIMBAL_SET_MODE` 与手机端芯片、配网页走同一个状态流，不会各存一份。
     */
    fun setGimbalChannel(channel: dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.Channel) {
        gimbalChannelPreference.value = channel
        gimbalPreferences.edit().putString("channel", channel.name).apply()
        journal.record("gimbal", "SetChannel", state = channel.name)
    }

    fun stopGimbal() {
        journal.record("gimbal", "Stop")
        // 先释放仲裁 owner，节拍不会在 STOP 之后把旧目标再下发一次。
        gimbalArbiter?.cancelAll()
        gimbal.stop()
    }

    /** 只在云台可能仍在动作时下发停止帧；未连接时不动它，也不把状态推成 ERROR。 */
    private fun stopGimbalOnStop() {
        // 无论是否连接：STOP 之后仲裁器不得保留任何目标，否则 50 ms 节拍会重新派发。
        gimbalArbiter?.cancelAll()
        if (_gimbalState.value == dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.READY ||
            _gimbalState.value == dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.ROTATING ||
            _gimbalState.value == dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State.DONE
        ) runCatching { gimbal.stop() }
    }
    private val linkPreferences = application.getSharedPreferences("mibot-link-mode", 0)

    fun setEspControlMode(mode: dev.mibot.runtime.esp.EspControlMode) {
        links.setControlMode(mode)
        linkPreferences.edit().putString("mode", mode.name).apply()
    }
    private val manualStopFence = dev.mibot.core.link.ManualStopFence()
    /**
     * Runtime motion epoch established by the latest STOP/ESTOP. A link ACK is only accepted for this
     * epoch; a late ACK from a stop that has since been superseded is ignored.
     */
    @Volatile private var pendingStopEpoch: Long = 0L
    /**
     * Persistent refusal banner state (Compose rendering is deferred to the UI batch). It carries the
     * conclusion, the per-link detail and the next action; it is never permission to move.
     */
    private val _motionRefusal = MutableStateFlow<MotionRefusalUiState?>(null)
    val motionRefusal: StateFlow<MotionRefusalUiState?> = _motionRefusal.asStateFlow()
    /** One-shot: the next latch edge came from the operator, not from a reconnect/background stop. */
    @Volatile private var pendingUserStopLatch = false
    @Volatile private var autoStopHandshakeJob: kotlinx.coroutines.Job? = null
    /**
     * WO-Q3: the stopCounter proven settled by the automatic STOP handshake, handed to the
     * exploration baseline. `null` means "not settled" and refuses the start instead of sampling a
     * value the STOP has not reached yet.
     */
    @Volatile private var settledStopCounterForStart: Long? = null
    /** WO-Q3: pre-STOP counters of a handshake whose settlement is still outstanding. */
    @Volatile private var pendingStopSettleBaselines: Map<String, Long?>? = null
    /** WO-Q3: the ESP boot those outstanding baselines belong to; a reboot retires them. */
    @Volatile private var pendingStopSettleBoot: Long? = null
    /** WO-Q3: refusal code of the last automatic handshake, so the start path can name it. */
    @Volatile private var autoStopRefusalCode: String? = null
    /** Serializes the automatic handshake so two presses cannot send a second STOP (0 retry). */
    private val autoStopHandshakeMutex = Mutex()
    init {
        // 云台仲裁节拍（50 ms）随 ViewModel 生命周期运行；没人向仲裁器提请求时只是空转。
        startGimbalArbiterTicker()
        installStopAckConfirmation()
        installMotionStopCauseTracking()
        links.setControlMode(runCatching {
            dev.mibot.runtime.esp.EspControlMode.valueOf(
                linkPreferences.getString("mode", dev.mibot.runtime.esp.EspControlMode.USB_ONLY.name)!!)
        }.getOrDefault(dev.mibot.runtime.esp.EspControlMode.USB_ONLY))
        if (!BuildConfig.CONSOLE_ONLY) {
            // Only a fresh authenticated BLE status can confirm that a newly discovered
            // Wi-Fi IP belongs to this ESP. Never send the saved Wi-Fi token on NSD alone.
            esp.setTrustedBleBoot {
                espBle.state.value.let { ble ->
                    if (ble.connection == "CONNECTED" && ble.fresh) ble.telemetry?.boot else null
                }
            }
            mobileFallback.setEspAddressProvider {
            esp.state.value.endpoint.ifBlank { esp.state.value.ip.takeUnless { it == "UNKNOWN" } ?: esp.savedEndpoint() }
        }
        // A restore attempt without a route must ask the network controller to re-evaluate, not
        // spin on the old address. The route it selects arrives through the combine below.
        esp.setRouteRefreshCallback { mobileFallback.refreshNow() }
        mobileFallback.start()
        viewModelScope.launch {
            esp.state.map { it.endpoint to it.ip }.distinctUntilChanged().collect { mobileFallback.refreshNow() }
        }
        viewModelScope.launch {
            // The first route snapshot is applied synchronously so startup does not spend 750 ms
            // pretending to connect with no route. Later Android capability flaps are coalesced.
            var firstRouteEmission = true
            kotlinx.coroutines.flow.combine(
                mobileFallback.espNetwork,
                mobileFallback.hotspotSubnet,
                mobileFallback.espRouteGateway,
            ) { network, subnet, gateway -> Triple(network, subnet, gateway) }
                .collectLatest { (network, subnet, gateway) ->
                    if (!firstRouteEmission) kotlinx.coroutines.delay(750L)
                    firstRouteEmission = false
                    esp.setLocalNetwork(network, subnet, gateway)
                    if (subnet != null && links.view.value.mode != "USB_ONLY") esp.discoverHotspotCandidates()
                }
        }
        viewModelScope.launch {
            espBle.state.map { it.connection to (if (it.fresh) it.telemetry?.boot else null) }
                .distinctUntilChanged().collect {
                    if (links.view.value.mode != "USB_ONLY") esp.discoverHotspotCandidates()
                }
        }
        // The ESP may join the phone hotspot long after the subnet was detected; flow collectors
        // only fire on changes, so poll (discoverHotspotCandidates self-throttles to 30s scans).
        viewModelScope.launch {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                kotlinx.coroutines.delay(5_000L)
                if (links.view.value.mode != "USB_ONLY" && esp.state.value.connection != "CONNECTED") esp.discoverHotspotCandidates()
            }
        }
        // Only the motion session is exclusive, and the ESP arbitrates it. There is deliberately no
        // connection-level gate between the transports: BLE online must not block Wi-Fi, Wi-Fi online
        // must not block the BLE GATT link, and both may authenticate, read state and keep their own
        // heartbeat at the same time.
        }
        // Keep authorized read/telemetry links alive even when the face Activity is backgrounded.
        // Reconnection never arms or replays an old press; manual STOP remains authoritative.
        if (!BuildConfig.CONSOLE_ONLY) viewModelScope.launch {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                kotlinx.coroutines.delay(10_000L)
                if (links.view.value.mode == "USB_ONLY") continue
                // CONNECTING can be permanently stuck if an Android GATT callback is lost.
                // Probe it too; EspBleClient decides whether the 60s attempt is stale.
                if (dev.mibot.core.link.LinkConnectionPolicy.bleRestoreProbeNeeded(espBle.state.value.connection) &&
                    espBle.restoreAuthorized() && !espBle.restoreIsSuppressed())
                    espBle.restoreAuthorizedConnection()
                if (esp.state.value.connection != "CONNECTED" && esp.restoreAuthorized())
                    esp.restoreConnection()
            }
        }
        links.stopLatch = { val safety = world.value.safety; manualStopFence.isLatched(safety.motionStopLatch, safety.motionEpoch) }
        if (!BuildConfig.CONSOLE_ONLY) {
            scale.start()
            scaleLan.start()
            remoteOta.start()
            arthurVoice.start()
            // 秤没有可见入口，验收和排障只能靠命令：adb shell am broadcast -a dev.mibot.runtime.SCALE_SELFTEST
            scaleDebugReceiver = ReceiverRegistration(
                create = {
                    val receiver: android.content.BroadcastReceiver = object : android.content.BroadcastReceiver() {
                        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
                            when (intent?.action) {
                                ScaleDebugReceiver.ACTION_SELFTEST -> scale.injectBadNarrationForTest()
                                ScaleDebugReceiver.ACTION_WEIGH -> scale.weighNow()
                            }
                        }
                    }
                    receiver
                },
                register = { receiver ->
                    androidx.core.content.ContextCompat.registerReceiver(
                        application,
                        receiver,
                        android.content.IntentFilter().apply {
                            addAction(ScaleDebugReceiver.ACTION_SELFTEST)
                            addAction(ScaleDebugReceiver.ACTION_WEIGH)
                        },
                        // Not exported: only this app's own UID may trigger the hooks.
                        ScaleDebugReceiver.EXPORTED_FLAG,
                    )
                },
                unregister = { receiver -> application.unregisterReceiver(receiver) },
            ).also { it.open() }
        }
        // The count-goal link is no longer a production body source: only the ESP transport layer
        // (EspWifiCountGoalTransport) is kept, for HIL/test use. No CountGoalBodyService is built here.
        if (!BuildConfig.CONSOLE_ONLY) viewModelScope.launch {
            esp.state.collect {
                mobileFallback.refreshNow()
                if (links.view.value.mode != "USB_ONLY" && it.connection != "CONNECTED") esp.discoverHotspotCandidates()
            }
        }
    }

    /**
     * 称重播报前的模型就绪检查：只在服务没起来时启动已部署的那条链路。
     * 它不发送任何产品提示词、不占主任务之外的槽位；服务在忙时这里也不去打断，交给播报层排队。
     */
    private suspend fun ensureScaleBrainReady(): Boolean =
        runCatching { ownedBrainService.ensureReady(18311) }.isSuccess

    // Cloud<=12s + Qwen fallback<=70s / router85s remain below Runtime90s. STOP is independent.
    val perception = AndroidPerception(application, world, journal)
    // Process-local authorization: never persisted. Reboot/restart always turns
    // autonomous *motion* OFF; CameraX observation and mapping remain available.
    private val visionExperimentMutable = MutableStateFlow(false)
    val visionExperimentEnabled = visionExperimentMutable.asStateFlow()
    fun setVisionExperimentEnabled(enabled: Boolean) {
        visionExperimentMutable.value = enabled
        if (!enabled) {
            dev.mibot.runtime.ui.V1VisionPanelPolicy.onExperimentDisabled(
                stopVisionMotion = { visionNavigation.stopMotionWhenExperimentDisabled() },
                stopAll = { stop() },
            )
        }
    }
    // One real ESP executor for vision via #286 USB/BLE/Wi-Fi; RobotRuntime's
    // body binding is the production chassis path, not this vision transport.
    private val visionEspTransport = VisionEspTransport(application, viewModelScope,
        esp, espBle, usbEsp, links)
    internal val visionNavigation = VisionAutonomyController(application, viewModelScope,
        visionEspTransport, perception, world) { visionExperimentMutable.value }
    fun startVisionNavigation(forwardCm: Double, leftCm: Double,
        bodyLengthCm: Double, bodyWidthCm: Double, observeOnly: Boolean = false) {
        viewModelScope.launch {
            startVisionNavigationNow(forwardCm, leftCm, bodyLengthCm, bodyWidthCm, observeOnly)
        }
    }

    private suspend fun startVisionNavigationNow(forwardCm: Double, leftCm: Double,
        bodyLengthCm: Double, bodyWidthCm: Double, observeOnly: Boolean) {
        if (!inForeground) {
            notice.value = "请在前台启动视觉自主试行"
            return
        }
        if (!observeOnly && !visionExperimentMutable.value) {
            notice.value = "先开启本次自主避障实验开关；静态建图无需开启"
            return
        }
        // A navigation start may clear only the Runtime's own emergency latch for a software body.
        // A real chassis keeps its emergency-stop latch until an explicit operator acknowledgment
        // reaches the body; starting navigation is never that acknowledgment. This path must not
        // read a simulated body's state to decide it has cleared a real chassis.
        if (world.value.system.runtimeState == SystemState.EMERGENCY) {
            if (!ChassisNavigationStart.mayClearEmergency(body)) {
                notice.value = "真机急停锁存：请先在控制台确认复位；导航启动不会自动清除"
                return
            }
            if (world.value.body.motionState != dev.mibot.core.state.BodyState.STOPPED) {
                notice.value = "急停未复位：机器人尚未静止，无法启动导航"
                return
            }
            val cleared = ChassisNavigationStart.confirmStart(body) { runtime.acknowledgeEmergency() }
            if (!cleared || world.value.system.runtimeState == SystemState.EMERGENCY) {
                notice.value = "仍处于急停状态：请确认机器人完全静止后再启动"
                return
            }
        }
        val service = runtimeCameraOwner
        if (service == null) {
            notice.value = "机器人后台服务未就绪，不能启动自主任务"
            return
        }
        val promoted = runCatching { service.setCameraForeground(true) }.isSuccess &&
            service.cameraForeground
        if (!promoted) {
            notice.value = "摄像头服务未获授权，请在前台重新开启相机"
            return
        }
        // A finite vision step is a *new* local motion the operator just asked for, so it
        // needs the same one-epoch STOP acknowledgement a manual gesture gets. Without it
        // ManualStopFence keeps the link layer's readyToSubmit() false after any STOP and
        // every goal is rejected there. This authorises the current epoch only: it does not
        // restore a cancelled task, and the next STOP bumps the epoch and re-latches.
        if (!observeOnly && !prepareManualMotionAwaitingLinkStop(forVisionNavigation = true)) {
            notice.value = "无法提交运动任务：请确认 ESP 已停止、链路就绪且未处于急停"
            return
        }
        visionNavigation.start(forwardCm / 100.0, leftCm / 100.0,
            bodyLengthCm / 100.0, bodyWidthCm / 100.0, observeOnly)
    }
    private val living = LivingLoop(viewModelScope, world, journal, now = android.os.SystemClock::elapsedRealtime, dispatch = runtime::executeAutonomous)
    private val telemetry = PhoneTelemetry(application, world, journal, viewModelScope)
    private val motorPreferences = application.getSharedPreferences("motor-calibration", 0)
    val notice = MutableStateFlow("")
    val localEnabled = MutableStateFlow(false)
    private val brainPreferences = application.getSharedPreferences("product-brain", 0)
    private var localWanted = brainPreferences.getBoolean("enabled", false)
    val localRequested = MutableStateFlow(localWanted)
    val brainConnecting = MutableStateFlow(false)
    private val consolePreferences = application.getSharedPreferences("control-center", 0)
    val cameraRequested = MutableStateFlow(consolePreferences.getBoolean("cameraEnabled", true))
    @Volatile private var inForeground = false
    private var providerGeneration = 0
    private var providerProbe: kotlinx.coroutines.Job? = null
    private val cloudPreferences = application.getSharedPreferences("cloud-brain-settings", 0)
    val cloudConfigured = MutableStateFlow(cloudKeys.configured())
    /** 模型 ID 现在由用户自由填写：旧白名单降为建议清单，只在 UI 里做快捷选择。 */
    val cloudModel = MutableStateFlow(
        cloudPreferences.getString("model", CloudEndpoint.DEFAULT_MODEL)
            ?.takeIf { CloudEndpoint.isValidModel(it) } ?: CloudEndpoint.DEFAULT_MODEL
    )
    /** 归一化后的 base；存盘的是 base（不含 /chat/completions），请求时再拼唯一路径。 */
    val cloudBaseUrl = MutableStateFlow(runCatching {
        (CloudEndpoint.normalize(cloudPreferences.getString("baseUrl", null)) as? CloudEndpoint.Normalized.Ok)?.baseUrl
    }.getOrNull() ?: CloudEndpoint.DEFAULT_BASE_URL)
    val cloudTimeoutSeconds = MutableStateFlow(cloudPreferences.getInt("timeoutSeconds", 10).coerceIn(3, 60))
    val cloudFallback = MutableStateFlow(cloudPreferences.getBoolean("fallback", true))
    /** 最近一次「测试云端连通性」的结果，设置页与配网页共用同一个探测实现。 */
    val cloudTestResult = MutableStateFlow<dev.mibot.core.brain.CloudTestResult?>(null)
    private var cloudTestJob: kotlinx.coroutines.Job? = null
    val brainMode = MutableStateFlow(runCatching { BrainMode.valueOf(cloudPreferences.getString("mode", "LOCAL")!!) }.getOrDefault(BrainMode.LOCAL))
    val cloudRouteState = MutableStateFlow(AuxiliaryRouteStatus())
    val cloudCallState = MutableStateFlow(dev.mibot.runtime.brain.CloudCallStatus())
    private var localProvider: LocalBrainProvider? = null
    private var routeObserver: kotlinx.coroutines.Job? = null
    private var callObserver: kotlinx.coroutines.Job? = null

    /**
     * N1 remote host service. Declared last on purpose: `HostRemoteController` starts listening from
     * its own `init` when the operator left it enabled, and the server's ticking thread reads this
     * view model immediately. Kotlin runs property initialisers in declaration order, so everything
     * above is constructed by the time the first frame can be built.
     *
     * Constructing it opens no port: the controller only listens while its persisted switch is on,
     * which defaults to off, so a robot nobody handed to a console stays unreachable.
     */
    val host = dev.mibot.runtime.remote.HostRemoteController(this)
    /** Standalone Android video viewer; LAN and cloud reception share the camera source on Mi9. */
    val remoteVideo = dev.mibot.runtime.remote.AndroidRemoteVideoController(application, viewModelScope)
    /** Internet control uplink; its failures are isolated from motion and video safety. */
    val cloudGateway = dev.mibot.runtime.remote.RemoteCloudGateway(this, viewModelScope, remoteNetwork = mobileFallback.cloudNetwork)
    init { perception.setRemoteVideoSink(cloudGateway::publishCameraFrame) }

    @Volatile private var runtimeCameraOwner: RobotRuntimeService? = null
    @Volatile private var remoteCameraConfigured = false

    fun attachRuntimeService(service: RobotRuntimeService) {
        runtimeCameraOwner = service
        remoteCameraConfigured = cloudGateway.isConfigured()
    }

    fun remoteCameraConfigurationChanged(enabled: Boolean) {
        remoteCameraConfigured = enabled
        if (enabled || host.enabled.value) promoteRemoteCameraIfReady()
        else runtimeCameraOwner?.setCameraForeground(false)
    }

    private fun promoteRemoteCameraIfReady() {
        val service = runtimeCameraOwner ?: return
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (cameraRequested.value && (remoteCameraConfigured || host.enabled.value) &&
            dev.mibot.runtime.remote.RemoteCameraStartPolicy.canPromote(granted, inForeground)) service.setCameraForeground(true)
    }

    fun ensureRemoteCamera(): Boolean {
        if ((!remoteCameraConfigured && !host.enabled.value) || !cameraRequested.value) return false
        val service = runtimeCameraOwner ?: return false
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) { notice.value = "远程视频需要先在 MiBot 前台授权相机。"; return false }
        if (!dev.mibot.runtime.remote.RemoteCameraStartPolicy.canStart(granted, inForeground, service.cameraForeground)) return false
        mainHandler.post {
            val permissionStillGranted = androidx.core.content.ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            if ((remoteCameraConfigured || host.enabled.value) && cameraRequested.value &&
                dev.mibot.runtime.remote.RemoteCameraStartPolicy.canStart(permissionStillGranted, inForeground, service.cameraForeground)) {
                if (!service.cameraForeground) {
                    try { service.setCameraForeground(true) }
                    catch (_: SecurityException) { notice.value = "系统拒绝后台相机服务；请回到 MiBot 前台重新启用相机。"; return@post }
                }
                perception.start(service)
            }
        }
        return true
    }

    fun releaseRemoteCameraIfIdle() {
        mainHandler.post {
            if (!inForeground && !keepRemoteCameraAlive()) perception.stop()
        }
    }

    private fun keepRemoteCameraAlive(): Boolean = cameraRequested.value &&
        (cloudGateway.hasActiveVideoViewers() ||
            (host.enabled.value && runtimeCameraOwner?.cameraForeground == true) ||
            (visionNavigation.status.value.active && runtimeCameraOwner?.cameraForeground == true))

    /** No cloud probe/POST on startup, foreground, Camera or living ticks. */
    private fun applyBrainRouting() {
        routeObserver?.cancel(); callObserver?.cancel()
        cloudRouteState.value = AuxiliaryRouteStatus(); cloudCallState.value = dev.mibot.runtime.brain.CloudCallStatus()
        if (brainMode.value == BrainMode.LOCAL) {
            runtime.router.local = localProvider ?: MockBrainProvider()
            return
        }
        val remote = if (cloudConfigured.value) runCatching {
            dev.mibot.runtime.brain.CloudBrainProvider(
                getApplication(), cloudModel.value, cloudKeys::read,
                endpoint = cloudBaseUrl.value,
                timeoutMs = cloudTimeoutSeconds.value * 1_000L,
            )
        }.getOrElse {
            notice.value = "云端地址无效：${it.message}；已只保留本地路径。"
            null
        } else null
        // 用户关掉「云端失败回退本地」时，AUTO 不再静默换模型：失败即如实报错。
        val allowFallback = brainMode.value != BrainMode.AUTO || cloudFallback.value
        val fallback: suspend () -> BrainProvider = if (allowFallback) {
            { localProvider ?: LocalBrainProvider(getApplication()).also { it.probe(); localProvider = it; localEnabled.value = true } }
        } else {
            { error("CLOUD_FALLBACK_DISABLED") }
        }
        val route = AuxiliaryBrainProvider(brainMode.value, { remote }, fallback)
        runtime.router.local = route
        routeObserver = viewModelScope.launch { route.status.collect { cloudRouteState.value = it } }
        if (remote != null) callObserver = viewModelScope.launch { remote.status.collect { cloudCallState.value = it } }
    }
    /**
     * 保存云端配置并立即生效（不需要重启 App）。
     *
     * 地址先归一化再存：页面粘了 `/v1/`、`/chat/completions` 或末尾带斜杠，都折成同一个 base，
     * 请求时只拼一次固定路径。模型 ID 只要格式合法就接受，旧白名单不再拦截。
     */
    fun configureCloud(
        model: String,
        key: String,
        baseUrl: String? = null,
        timeoutSeconds: Int = cloudTimeoutSeconds.value,
        fallback: Boolean = cloudFallback.value,
    ): Boolean {
        stop()
        if (!CloudEndpoint.isValidModel(model)) { notice.value = "模型 ID 为空或含非法字符。"; return false }
        val normalized = CloudEndpoint.normalize(baseUrl ?: cloudBaseUrl.value)
        val base = when (normalized) {
            is CloudEndpoint.Normalized.Ok -> normalized.baseUrl
            is CloudEndpoint.Normalized.Invalid -> {
                notice.value = "Base URL 无效（${normalized.reason}）；请填 http/https 的 OpenAI 兼容地址。"
                return false
            }
        }
        val timeout = timeoutSeconds.coerceIn(3, 60)
        if (key.isNotBlank()) {
            val keyResult = configState.apply(mapOf(SettingsCatalog.KEY_CLOUD_API_KEY to key))
            if (keyResult.errors.isNotEmpty()) {
                notice.value = "密钥保存失败；请检查格式或手机 Keystore。"
                return false
            }
        }
        if (!configState.refresh().cloudKeyPresent) {
            notice.value = "请先安全保存 API Key。"
            return false
        }
        val result = configState.apply(
            mapOf(
                SettingsCatalog.KEY_CLOUD_BASE_URL to base,
                SettingsCatalog.KEY_CLOUD_MODEL to model.trim(),
                SettingsCatalog.KEY_CLOUD_TIMEOUT to timeout.toString(),
                SettingsCatalog.KEY_CLOUD_FALLBACK to fallback.toString(),
                SettingsCatalog.KEY_INFERENCE_MODE to BrainMode.AUTO.name,
            ),
        )
        if (result.errors.isNotEmpty()) {
            notice.value = result.errors.joinToString("；")
            return false
        }
        notice.value = "已保存并选择在线自动模式；仅正式语义决策发起一次云端请求${if (fallback) "，失败回退本地 Qwen" else ""}。"
        return true
    }

    /**
     * 测试云端连通性：单条最小请求，返回 HTTP 状态、耗时和可读错误。
     *
     * 跑在 IO 线程、可取消；永远不阻塞主线程，也不把 Key 写进任何结果文本。
     */
    fun testCloudConnection(keyOverride: String? = null) {
        cloudTestJob?.cancel()
        val base = cloudBaseUrl.value
        val model = cloudModel.value
        val key = keyOverride?.takeIf { it.isNotBlank() }
            ?: runCatching { cloudKeys.read() }.getOrNull()
        cloudTestResult.value = null
        cloudTestJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val result = CloudConnectionProbe.probe(base, model, key, cloudTimeoutSeconds.value * 1_000)
            if (kotlinx.coroutines.currentCoroutineContext().isActive) cloudTestResult.value = result
        }
    }

    private fun applyBrainModeRuntime(mode: BrainMode) {
        stop()
        brainMode.value = mode
        if (mode == BrainMode.LOCAL) {
            enableLocalRuntime(true)
        } else {
            applyBrainRouting()
            world.update { it.copy(brain = BrainInfo(provider = runtime.router.local.name, modelName = cloudModel.value)) }
        }
    }

    fun setBrainMode(mode: BrainMode) {
        val previous = brainMode.value
        val result = configState.apply(mapOf(SettingsCatalog.KEY_INFERENCE_MODE to mode.name))
        if (result.errors.isNotEmpty()) {
            notice.value = result.errors.joinToString("；")
            return
        }
        if (previous == mode) applyBrainModeRuntime(mode)
    }

    fun forgetCloudKey() {
        stop()
        val result = configState.forgetSecret(SettingsCatalog.KEY_CLOUD_API_KEY)
        if (result.errors.isNotEmpty()) {
            notice.value = result.errors.joinToString("；")
            return
        }
        notice.value = "云端密钥已删除；自动模式只尝试本地 Qwen，仅云端模式将显示不可用。"
    }

    // ---------------------------------------------------------------- 原生侧 Web 配置中心
    /**
     * 设置持久化在既有的几个 SharedPreferences 文件里（见 AppConfigStore），API Key 仍走 Keystore。
     */
    private val configStore = dev.mibot.runtime.config.AppConfigStore(application, cloudKeys)
    /**
     * 设置写入的唯一路径：落盘 → 回读 → 运行时热更新 → 状态流更新。
     *
     * 配网页和手机设置页都走这里，所以"保存并生效"不需要重启 App，也不会出现两套状态。
     * 云台的回中/零点同样从这里下发，网页按钮与手机按钮共用一套判断。
     */
    val configState = dev.mibot.runtime.config.ConfigState(
        store = configStore,
        applyRuntime = { snapshot, keys -> applySettings(snapshot, keys) },
        recenterGimbal = { gimbalJsonFor(recenterGimbal(), "回中") },
        zeroGimbal = {
            if (setGimbalZeroPoint()) {
                dev.mibot.host.remoteconfig.GimbalJson(true, gimbalYaw.estimatedYawDeg, "已把当前角度设为零点")
            } else {
                dev.mibot.host.remoteconfig.GimbalJson(false, gimbalYaw.estimatedYawDeg, "云台转动中，无法设当前为零点")
            }
        },
        yawDeg = { gimbalYaw.estimatedYawDeg },
        log = { journal.record("config", "Apply", state = it) },
    )
    private val remoteConfigBridge = dev.mibot.runtime.config.RemoteConfigBridge(
        application, configState, cloudKeys, { gimbalYaw.estimatedYawDeg },
    )
    /**
     * 配网页与远程控制共用 [host] 的同一个监听（D-20261128-10）。这里只把设置接口挂到已构造的
     * HostServer；页面会话（Token）仍由配网页开关独立开启/关闭，监听本身不归它管。
     */
    init { host.attachConfigApi(remoteConfigBridge) }
    private val _remoteConfig = MutableStateFlow(dev.mibot.runtime.config.RemoteConfigUiState())
    val remoteConfig: StateFlow<dev.mibot.runtime.config.RemoteConfigUiState> = _remoteConfig.asStateFlow()

    /** 配网页开关。开启时在共享监听上生成新的会话 Token；监听未启动则明确失败，不另起端口。 */
    fun setRemoteConfigEnabled(enabled: Boolean) {
        if (!enabled) {
            host.closeConfigPage()
            _remoteConfig.value = dev.mibot.runtime.config.RemoteConfigUiState(enabled = false, message = "已关闭；旧地址立即失效")
            journal.record("config", "Server", state = "DISABLED")
            return
        }
        if (host.openConfigPage() == null) {
            _remoteConfig.value = dev.mibot.runtime.config.RemoteConfigUiState(
                enabled = false,
                message = "配置页与远程控制共用同一个监听；请先在“远程服务”里启用监听",
            )
            return
        }
        publishRemoteConfig(true, "已开启；手机上扫码或直接打开地址")
    }

    /** 换 Token：旧二维码和旧链接立刻 401。 */
    fun refreshRemoteConfigToken() {
        val running = host.configPageRunning()
        if (running) host.refreshConfigToken()
        publishRemoteConfig(running, if (running) "已刷新 Token，旧链接立即失效" else "服务未开启")
    }

    /** 重新枚举网卡并发布地址：Tailscale 优先，局域网作为备选；都没有不编地址。 */
    fun refreshRemoteConfigAddresses() {
        val running = host.configPageRunning()
        publishRemoteConfig(running, if (running) _remoteConfig.value.message else "配网页已关闭：共享监听未运行")
    }

    private fun publishRemoteConfig(enabled: Boolean, message: String) {
        val addresses = runCatching {
            dev.mibot.host.remoteconfig.IpSelection.select(remoteConfigBridge.networkFaces())
        }.getOrDefault(emptyList())
        val primary = dev.mibot.host.remoteconfig.IpSelection.primary(addresses)
        val others = dev.mibot.host.remoteconfig.IpSelection.alternates(addresses)
        val port = host.configPort()
        _remoteConfig.value = dev.mibot.runtime.config.RemoteConfigUiState(
            enabled = enabled,
            port = port,
            token = host.configToken(),
            primaryLabel = primary?.label,
            primaryUrl = primary?.let { host.configUrlFor(it.host) },
            alternates = others.mapNotNull { a -> host.configUrlFor(a.host)?.let { a.label to it } },
            message = if (primary == null) {
                "暂无可用地址：请先连上 Wi-Fi 或 Tailscale（服务在 ${port ?: "—"} 端口）"
            } else message,
        )
    }

    private fun gimbalJsonFor(
        outcome: dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome,
        verb: String,
    ): dev.mibot.host.remoteconfig.GimbalJson {
        val yaw = gimbalYaw.estimatedYawDeg
        return when (outcome) {
            is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Sent -> dev.mibot.host.remoteconfig.GimbalJson(
                true, yaw, "${verb}已下发：${outcome.turnDeg}°${if (outcome.clamped) "（超出限位，已截断）" else ""}",
            )
            is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Refused ->
                dev.mibot.host.remoteconfig.GimbalJson(false, yaw, outcome.reason)
        }
    }

    /** 会重建云端 provider 的键：改完必须重新构造，地址/模型/超时/密钥任一变化都算。 */
    private val cloudRoutingKeys = setOf(
        SettingsCatalog.KEY_CLOUD_BASE_URL, SettingsCatalog.KEY_CLOUD_MODEL,
        SettingsCatalog.KEY_CLOUD_TIMEOUT, SettingsCatalog.KEY_CLOUD_FALLBACK,
        SettingsCatalog.KEY_CLOUD_API_KEY,
    )
    private val espKeys = setOf(
        SettingsCatalog.KEY_ESP_ENDPOINT, SettingsCatalog.KEY_ESP_TOKEN,
        SettingsCatalog.KEY_ESP_AUTO_RECONNECT, SettingsCatalog.KEY_ESP_AUTO_CONNECT,
    )

    /**
     * 接受来自配网页/设置页的一批更新：落盘 → 立即热更新 → 状态流同步。
     *
     * 这里不重建 App，也不重启 Runtime：地址/模型/超时/回退开关都只替换 router 里的 provider，
     * STOP、watchdog、租约、安全校验一个都不动。云台软限位直接改同一个 [gimbalYaw] 对象。
     */
    fun applySettings(snapshot: dev.mibot.runtime.config.SettingsSnapshot, keys: Set<String>) {
        cloudModel.value = snapshot.cloudModel
        runCatching { (CloudEndpoint.normalize(snapshot.cloudBaseUrl) as? CloudEndpoint.Normalized.Ok)?.baseUrl }
            .getOrNull()?.let { cloudBaseUrl.value = it }
        cloudTimeoutSeconds.value = snapshot.cloudTimeoutSeconds
        cloudFallback.value = snapshot.cloudFallback
        cloudConfigured.value = snapshot.cloudKeyPresent
        if (keys.any { it.startsWith("gimbal.") }) {
            applyGimbalLimits(snapshot.gimbalSoftMinDeg, snapshot.gimbalSoftMaxDeg, snapshot.gimbalChannel)
        }
        var routed = false
        if (SettingsCatalog.KEY_INFERENCE_MODE in keys) {
            runCatching { BrainMode.valueOf(snapshot.inferenceMode) }.getOrNull()?.let { target ->
                if (target != brainMode.value) {
                    applyBrainModeRuntime(target)
                    routed = true
                }
            }
        }
        if (!routed && keys.any { it in cloudRoutingKeys }) {
            applyBrainRouting()
            if (brainMode.value != BrainMode.LOCAL) {
                world.update { it.copy(brain = BrainInfo(provider = runtime.router.local.name, modelName = cloudModel.value)) }
            }
        }
        if (keys.any { it in espKeys }) {
            // 端点/自动连接改了之后，下一次前台恢复会用新值；不在后台偷偷重连。
            notice.value = "ESP 连接设置已保存"
        }
    }

    fun semanticClientReady(): Boolean = brainMode.value != BrainMode.LOCAL || localEnabled.value

    // ---------------------------------------------------------------- §16 NAV-HTTP/1 地图工作台
    /**
     * 地图与导航的**只读**接口接线（docs/contracts/system-contract.md §16）。
     *
     * 基址取 ESP 的当前端点（`host:port`，无 scheme），未连接则用上次保存的端点；控制令牌优先用
     * 工作台单独保存的值，留空则复用已配对 ESP 的 Token（两者都只存在于 prefs 与请求头，
     * **不进日志、不进界面文案**）。这里不碰运动/STOP/ARM/租约：`path` 只是路线建议，
     * 真正的动作仍走既有手动驾驶或有限目标链路。
     */
    private val navPrefs = application.getSharedPreferences("nav-workbench", 0)
    private val navAdminTokenStored = MutableStateFlow(navPrefs.getString("adminToken", "").orEmpty())
    val navClient = dev.mibot.runtime.navigation.NavHttpClient(
        baseUrl = {
            esp.state.value.endpoint.trim().ifBlank {
                if (isEspChassisOnline()) esp.savedEndpoint().trim() else ""
            }.removePrefix("http://")
        },
        adminToken = { navAdminTokenStored.value.ifBlank { esp.savedToken() } },
    )
    private val exploreNow: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    /** Per-round exploration trace files (analysis evidence; App-private directory). */
    private val exploreTraceSink = dev.mibot.runtime.navigation.FileExploreTraceSink(
        File(application.filesDir, "explore_traces"),
    )
    /**
     * 激光前沿探索的 App 侧协调器。它只读 `/api/odom`、`/api/lidar` 并走既有
     * 持久化有限目标；手动驾驶、视觉近障与 STOP/ARM 语义都不在这里另建一套。
     */
    private val exploreCoordinator = dev.mibot.runtime.navigation.ExploreCoordinator(
        scope = viewModelScope,
        sensors = dev.mibot.runtime.navigation.NavExploreSensors(navClient, exploreNow),
        transport = dev.mibot.runtime.navigation.VisionExploreTransport(visionEspTransport),
        now = exploreNow,
        preflight = { navigationRefusal() },
        stopConfirmed = { world.value.safety.stopConfirmed },
        authorityToken = { world.value.safety.motionEpoch },
        // Read per round from prefs so an A/B comparison (matcher off vs on) can run
        // inside one power session; the FM1828 starts only once per power cycle.
        // Default false: the correction path produced inconsistent poses on hardware
        // (see NavigationConfig.scanMatchingEnabled), so a fresh install stays on the
        // firmware-pose baseline until that is fixed.
        scanMatchingEnabled = { navPrefs.getBoolean(KEY_EXPLORE_SCAN_MATCHING, true) },
        trace = exploreTraceSink,
        onRoundMapReady = { controller, status -> onExploreMapCompleted(controller, status) },
    )
    /** 地图页与智能中心共用的探索阶段（未开始/进行中/暂停/完成/失败/停止）。 */
    internal val exploreStatus: StateFlow<dev.mibot.runtime.navigation.ExploreStatus> =
        exploreCoordinator.status

    /**
     * 探索建图是否启用扫描匹配（Gauss-Newton + map<-odom 累积）。
     *
     * 每轮开始读取一次，改开关不需要重装 APK、更不需要重启 ESP —— 这一点是硬要求：
     * FM1828 一次上电只有第一次启动会成功，A/B 对比必须挤在同一次上电里做完，
     * 中途重装 APK 风险太大。
     */
    private val exploreScanMatchingMutable = MutableStateFlow(
        navPrefs.getBoolean(KEY_EXPLORE_SCAN_MATCHING, true),
    )
    internal val exploreScanMatching: StateFlow<Boolean> = exploreScanMatchingMutable.asStateFlow()

    /** Call before starting the next round; the running round keeps its own snapshot. */
    internal fun setExploreScanMatching(enabled: Boolean) {
        navPrefs.edit().putBoolean(KEY_EXPLORE_SCAN_MATCHING, enabled).apply()
        exploreScanMatchingMutable.value = enabled
    }
    /** 探索轮次自己那份实时栅格/位姿/路线/前沿（与执行中的规划同源，不是设备地图的副本）。 */
    internal val exploreLiveMap: StateFlow<dev.mibot.runtime.navigation.ExploreLiveMapFrame?> =
        exploreCoordinator.liveMap

    // ---------------------------------------------- 固定目标（选中点/回家）执行链
    /**
     * 已记住的家位姿。当前固件没有 home 存储与路径规划器（`/api/nav/home` 固定回
     * NO_PLANNER），所以“记住当前为家”改为在本机保存 `/api/odom` 位姿；回家由与探索
     * 同一套 App 侧执行链完成。boot/originId 一起保存，里程计纪元变化时拒绝旧坐标。
     */
    private data class RememberedHome(
        val pose: dev.mibot.core.navigation.mapping.Pose2D,
        val boot: Long,
        val originId: Long,
    )

    private fun storedHomeFromPrefs(): RememberedHome? {
        val x = navPrefs.getString("homeX", null)?.toDoubleOrNull() ?: return null
        val y = navPrefs.getString("homeY", null)?.toDoubleOrNull() ?: return null
        val boot = navPrefs.getLong("homeBoot", Long.MIN_VALUE)
        val origin = navPrefs.getLong("homeOrigin", Long.MIN_VALUE)
        if (!x.isFinite() || !y.isFinite() || boot == Long.MIN_VALUE || origin == Long.MIN_VALUE) {
            return null
        }
        return RememberedHome(
            pose = dev.mibot.core.navigation.mapping.Pose2D(
                xM = x,
                yM = y,
                yawRad = Math.toRadians(navPrefs.getString("homeYawDeg", "0")?.toDoubleOrNull() ?: 0.0),
            ),
            boot = boot,
            originId = origin,
        )
    }

    private val rememberedHomeMutable = MutableStateFlow(storedHomeFromPrefs()?.pose)
    /** 供界面显示的已记住家位姿；null = 尚未记录。 */
    internal val rememberedHomePose: StateFlow<dev.mibot.core.navigation.mapping.Pose2D?> =
        rememberedHomeMutable.asStateFlow()

    /**
     * 选中点/回家的执行协调器：与探索共用 /api/odom、/api/lidar 建图、GlobalPathPlanner
     * （0.20 m 膨胀）、LOS 剪枝、ExploreGoalSteps 原语和 sendGoalOnce 对账；不另建运动通道。
     */
    /** 临时视觉低矮障碍物图层（带 TTL 自动过期，不污染保存的雷达原图，供 Goto A* 自动绕行）。 */
    val visualObstacleMap = dev.mibot.core.personality.VisualObstacleMap()

    private val gotoCoordinator = dev.mibot.runtime.navigation.GotoCoordinator(
        scope = viewModelScope,
        sensors = dev.mibot.runtime.navigation.NavExploreSensors(navClient, exploreNow),
        transport = dev.mibot.runtime.navigation.VisionExploreTransport(visionEspTransport),
        now = exploreNow,
        preflight = { navigationRefusal() },
        stopConfirmed = { world.value.safety.stopConfirmed },
        authorityToken = { world.value.safety.motionEpoch },
        notifyTerminal = { status -> onGotoTerminal(status) },
        initialController = { exploreCoordinator.latestController() ?: relocalizeController },
        visualObstacleOverlay = { grid -> visualObstacleMap.overlayOnto(grid, System.currentTimeMillis()) },
        onContactObstacleDetected = { contact ->
            visualObstacleMap.recordWorldObstacle(
                label = "触碰低障(${contact.side.label})",
                worldXM = contact.obstacleWorldX,
                worldYM = contact.obstacleWorldY,
                radiusM = contact.obstacleRadiusM,
                nowMs = contact.detectedAtMs,
            )
        },
    )
    /** 固定目标执行状态（idle / running / 到达 / 失败 / 停止 + 具体原因）。 */
    internal val gotoStatus: StateFlow<dev.mibot.runtime.navigation.GotoStatus> = gotoCoordinator.status

    private fun onGotoTerminal(status: dev.mibot.runtime.navigation.GotoStatus) {
        _navNotice.value = when (status.phase) {
            dev.mibot.runtime.navigation.GotoPhase.ARRIVED -> status.detail
            else -> navFailure(status.reason.ifBlank { "GOTO_ENDED" }, status.detail)
        }
    }

    /**
     * 探索地图副本：固定 80×80 / 0.1 m，地图轮询成功才合入；MAP_UNAVAILABLE/单帧失败只降为
     * STALE，不清画布。窗格只订阅这份副本，不直接消费设备帧。
     */
    private val liveMapReplica = dev.mibot.runtime.navigation.LiveMapReplica(now = exploreNow)
    internal val liveMapReplicaState: StateFlow<dev.mibot.runtime.navigation.LiveMapState> =
        liveMapReplica.state
    /** 运行期草稿（10 s / +≥20 已知空闲格）与终态命名转存。 */
    private val exploreMapArchive = dev.mibot.runtime.navigation.ExploreMapArchive(
        dir = File(application.filesDir, "explore_maps"),
        replica = liveMapReplica,
        now = exploreNow,
    )
    private var exploreMapSessionId = 0L
    init {
        viewModelScope.launch {
            exploreStatus.collect { exploreMapArchive.onExploreStatus(it, exploreNow()) }
        }
        viewModelScope.launch {
            liveMapReplicaState.collect { exploreMapArchive.onReplica(it, exploreNow()) }
        }
    }

    /**
     * 本体切换护栏：探索活跃（RUNNING/PAUSED）、视觉自主的独立等待态、世界运动/任务活跃，三者取“或”。
     * 明确不并入 manualStopFence（开过一次车就常放行，并入会永久锁死切体），也不并入 motionStopLatch
     * （锁存表示已停、不是运动中，停止/锁停态本就应允许切体）。
     */
    internal val motionOrExplorationActive: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(
        exploreCoordinator.status.map { BodySwitchController.isExploreActive(it.phase) },
        visionNavigation.status.map { it.active },
        world.state.map {
            BodySwitchController.isWorldMotionOrTaskActive(it.body.motionState, it.task.phase)
        },
        gotoCoordinator.status.map {
            it.phase == dev.mibot.runtime.navigation.GotoPhase.RUNNING
        },
    ) { exploreActive, visionActive, worldActive, gotoActive ->
        exploreActive || visionActive || worldActive || gotoActive
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * 维护页「运行本体」的二选一入口。activeIsSimulated 用进程构造期锁定的 [simulationEnabled]：
     * 落盘值只影响下一次进程启动，界面显示当前生效本体时不重读 prefs。
     */
    private val bodySwitch = BodySwitchController(
        activeIsSimulated = simulationEnabled,
        motionOrExplorationActive = motionOrExplorationActive,
        persistSimulation = { simulate ->
            SimulatedBodyPreference.setSimulationSelected(simulatedBodyPreferences, simulate)
        },
        scope = viewModelScope,
        onRestartProcess = { AppProcessRestarter.restart(getApplication(), ::closeResourcesOnce) },
    )
    val bodySwitchUiState: StateFlow<BodySwitchController.UiState> = bodySwitch.uiState

    fun requestBodySwitch(simulate: Boolean) = bodySwitch.requestSwitch(simulate)
    fun dismissBodySwitchDialog() = bodySwitch.dismissDialog()
    fun confirmBodySwitchAndRestart() = bodySwitch.confirmAndRestart()

    private val _navSnapshot = MutableStateFlow<dev.mibot.runtime.navigation.NavSnapshot?>(null)
    val navSnapshot: StateFlow<dev.mibot.runtime.navigation.NavSnapshot?> = _navSnapshot.asStateFlow()
    /** 最近一次导航/地图请求的失败码与说明；成功时清空。界面必须显示，不静默吞掉。 */
    private val _navNotice = MutableStateFlow("")
    val navNotice: StateFlow<String> = _navNotice.asStateFlow()
    /** 已下载并把 int8 栅格降采样成 ARGB 的地图；只在地图版本变化时重建，不逐帧重画。 */
    private val _navMapModel = MutableStateFlow<dev.mibot.runtime.navigation.MapRenderModel?>(null)
    val navMapModel: StateFlow<dev.mibot.runtime.navigation.MapRenderModel?> = _navMapModel.asStateFlow()
    private val _navTokenPresent = MutableStateFlow(false)
    val navTokenPresent: StateFlow<Boolean> = _navTokenPresent.asStateFlow()
    private var navLoadedMap: dev.mibot.core.navigation.mapping.LoadedMap? = null
    private var navMapRevision: Long? = null

    /** 工作台基址（仅供显示，不含令牌）。 */
    fun navBaseUrlLabel(): String = when (val raw = navClient.baseLabel()) {
        null -> "未连接 ESP"
        else -> raw
    }

    fun refreshNavTokenPresence() {
        _navTokenPresent.value = navAdminTokenStored.value.isNotBlank() || esp.savedToken().isNotBlank()
    }

    /** 保存工作台控制令牌（MIBOT_ADMIN_TOKEN）；空串表示改回复用 ESP 已存 Token。从不写日志。 */
    fun setNavAdminToken(raw: String) {
        val clean = raw.trim()
        navPrefs.edit().putString("adminToken", clean).apply()
        navAdminTokenStored.value = clean
        refreshNavTokenPresence()
        _navNotice.value = if (clean.isBlank()) "已清空工作台令牌，改为复用 ESP 已存 Token"
        else "工作台令牌已保存在本机"
    }

    private fun navFailure(code: String, detail: String): String =
        if (detail.isBlank()) code else "$code：$detail"

    /** 拉一次 `/api/nav/state`。地图版本变了才重下整幅地图，避免每次轮询都传整张图。 */
    suspend fun refreshNavState(): Boolean {
        refreshNavTokenPresence()
        return when (val out = navClient.fetchState()) {
            is dev.mibot.runtime.navigation.NavOutcome.Ok -> {
                _navSnapshot.value = out.value
                _navNotice.value = ""
                val rev = out.value.map?.revision
                if (rev != null && rev != navMapRevision) fetchNavMap()
                true
            }
            is dev.mibot.runtime.navigation.NavOutcome.Failed -> {
                _navNotice.value = navFailure(out.code, out.detail)
                false
            }
        }
    }

    /** 下载 `/api/map/file`，用 core 的 MapFileCodec 严格校验后降采样成一张可贴图的像素表。 */
    suspend fun fetchNavMap(): Boolean {
        return when (val result = navClient.fetchMap()) {
            is dev.mibot.runtime.navigation.MapResult.Ok -> {
                navLoadedMap = result.map
                val grid = result.map.grid
                navMapRevision = _navSnapshot.value?.map?.revision ?: result.map.header.session
                _navMapModel.value = dev.mibot.runtime.navigation.MapRenderModelFactory.build(
                    width = grid.width, height = grid.height, resolutionM = grid.resolutionM,
                    originXM = grid.originXM, originYM = grid.originYM,
                    cells = { col, row -> grid.encodedValueAt(col, row) },
                )
                _navNotice.value = ""
                true
            }
            is dev.mibot.runtime.navigation.MapResult.Failed -> {
                _navMapModel.value = null
                navLoadedMap = null
                _navNotice.value = navFailure(result.code, result.detail)
                false
            }
        }
    }

    /** `POST /api/nav/plan`：把地图上点选的世界坐标交给设备侧规划器。 */
    suspend fun planNavGoal(x: Double, y: Double): Boolean =
        guardedNav { submitNav { navClient.plan(x, y) } }

    /**
     * 显式用户点击启动激光前沿探索。前置条件与视觉导航一致：四轮可用、前台、
     * 视觉导航未占用、ESP 的 STOP/链路检查通过；启动本身不会自动 ARM 或产生旧目标重放。
     */
    suspend fun startExplore(): Boolean {
        navigationRefusal()?.let { _navNotice.value = it; return false }
        if (!inForeground) {
            _navNotice.value = "请在前台启动探索"
            return false
        }
        if (visionNavigation.status.value.active) {
            _navNotice.value = "视觉导航正在运行；先停止视觉导航再开始探索"
            return false
        }
        if (gotoCoordinator.isActive()) {
            _navNotice.value = "选中点/回家执行正在运行；先停止再开始探索"
            return false
        }
        // A fresh, explicit start may authorize only its own motion epoch after a
        // confirmed standstill, exactly like the vision finite-goal entry.
        if (!prepareManualMotionAwaitingLinkStop(forVisionNavigation = true)) {
            val notSettled = autoStopRefusalCode ==
                dev.mibot.core.link.StopHandshakeSettlement.REASON_NOT_SETTLED
            _navNotice.value = if (notSettled) {
                "STOP_COUNTER_NOT_SETTLED：两路 STOP 计数未刷新，已拒绝启动"
            } else {
                "无法启动探索：请确认 ESP 已停止、链路就绪且未处于急停"
            }
            return false
        }
        // WO-Q3: never let the coordinator sample a counter the handshake has not settled.
        val started = exploreCoordinator.start(settledStopCounterForStart)
        if (!started) {
            val status = exploreCoordinator.status.value
            _navNotice.value = navFailure(status.reason.ifBlank { "EXPLORE_REFUSED" }, status.detail)
        } else {
            _navNotice.value = ""
            _loadedMapFrame.value = null
            // New round: new map copy session and a full first map fetch (not `unchanged`).
            liveMapReplica.beginSession(++exploreMapSessionId)
            liveMapRev = null
        }
        return started
    }

    // Stopping an exploration must stay reachable in every mode; it is a stop, not a route.
    suspend fun stopExplore(): Boolean {
        exploreCoordinator.stop()
        _navNotice.value = "已请求停止探索"
        return true
    }

    /**
     * 记录当前为家。当前固件没有 home 存储/规划器（`/api/nav/home` 固定回 NO_PLANNER），
     * 因此这里读取 ESP 自己的 `/api/odom` 位姿并保存在本机；回家由 App 侧执行链完成，
     * boot/originId 一并保存，里程计纪元变化时拒绝旧坐标。记录本身不产生任何运动。
     */
    suspend fun rememberHome(): Boolean {
        val reloc = relocalizedPoseMutable.value
        val activeMeta = activeMapMetaMutable.value
        if (reloc != null && relocalizeController?.isRelocalized() == true) {
            val x = reloc.xM
            val y = reloc.yM
            val yawDeg = reloc.yawDeg()
            val odom = navClient.fetchOdomPose()
            navPrefs.edit()
                .putString("homeX", x.toString())
                .putString("homeY", y.toString())
                .putString("homeYawDeg", yawDeg.toString())
                .putLong("homeBoot", odom?.boot ?: esp.state.value.boot)
                .putLong("homeOrigin", odom?.originId ?: 1L)
                .putString("homeMapId", activeMeta?.id ?: "")
                .apply()
            rememberedHomeMutable.value = reloc
            if (activeMeta != null) {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    runCatching {
                        mapLibrary.addOrUpdateLandmark(
                            activeMeta.id,
                            dev.mibot.core.navigation.mapping.MapLandmark(
                                name = "家",
                                xM = x,
                                yM = y,
                                category = "家",
                            ),
                        )
                        refreshSavedMaps(selectId = activeMeta.id)
                    }
                }
            }
            _navNotice.value = "已在地图「${activeMeta?.name ?: "当前"}」记住家位姿 (%.2f, %.2f) m".format(x, y)
            return true
        }
        val pose = navClient.fetchOdomPose()
        if (pose == null) {
            _navNotice.value = "无法读取 ESP 位姿；未记住家位姿"
            return false
        }
        val x = pose.xMm / 1000.0
        val y = pose.yMm / 1000.0
        val boot = pose.boot
        val origin = pose.originId
        if (!x.isFinite() || !y.isFinite()) {
            _navNotice.value = "ESP 位姿不是有限数；未记住家位姿"
            return false
        }
        if (boot == null || origin == null) {
            _navNotice.value = "ESP 未报告里程计启动标识；拒绝记住无法校验的家位姿"
            return false
        }
        navPrefs.edit()
            .putString("homeX", x.toString())
            .putString("homeY", y.toString())
            .putString("homeYawDeg", pose.headingDeg.toString())
            .putLong("homeBoot", boot)
            .putLong("homeOrigin", origin)
            .putString("homeMapId", "")
            .apply()
        rememberedHomeMutable.value = dev.mibot.core.navigation.mapping.Pose2D(
            xM = x,
            yM = y,
            yawRad = Math.toRadians(pose.headingDeg),
        )
        _navNotice.value = "已在本机记住家位姿 (%.2f, %.2f) m".format(x, y)
        return true
    }

    // planHome 保持原样：设备侧规划预览仍可用（固件没有规划器时如实返回 NO_PLANNER）。
    suspend fun planHome(): Boolean =
        guardedNav { submitNav { navClient.home(dev.mibot.runtime.navigation.NavActions.HOME_PLAN) } }

    /**
     * “规划到选中点”的可执行版本：App 侧规划 → LOS 剪枝 → 有限目标逐步执行。
     * 前置与探索一致（四轮、前台、视觉/探索未占用、W6 STOP 握手），成功只表示
     * 执行链已启动；终态从 [gotoStatus] 读取，失败原因同时写入 [navNotice]。
     */
    suspend fun executeNavGoal(x: Double, y: Double, pwmOverride: Int? = null): Boolean {
        if (!x.isFinite() || !y.isFinite()) {
            _navNotice.value = "目标坐标不是有限数"
            return false
        }
        return startGoto(
            dev.mibot.runtime.navigation.GotoTarget(
                xM = x,
                yM = y,
                label = "选中点",
                pwmOverride = pwmOverride,
            )
        )
    }

    /** “回家”的可执行版本：支持重定位后的保存地图（优先使用地图内“家”点位或已对齐的家位姿）。 */
    suspend fun executeHome(): Boolean {
        val relocReady = relocalizedPoseMutable.value != null && relocalizeController?.isRelocalized() == true
        if (relocReady) {
            val mapHome = activeMapMetaMutable.value?.landmarks?.firstOrNull { it.name == "家" }
            if (mapHome != null) {
                return startGoto(
                    dev.mibot.runtime.navigation.GotoTarget(
                        xM = mapHome.xM,
                        yM = mapHome.yM,
                        label = "家",
                        rememberedStandingPose = true,
                        relocalizedInSavedMap = true,
                    ),
                )
            }
            val home = storedHomeFromPrefs()
            if (home != null) {
                return startGoto(
                    dev.mibot.runtime.navigation.GotoTarget(
                        xM = home.pose.xM,
                        yM = home.pose.yM,
                        label = "家",
                        rememberedStandingPose = true,
                        relocalizedInSavedMap = true,
                    ),
                )
            }
            _navNotice.value = "当前地图尚未记住家位姿；请先点击「记住当前为家」"
            return false
        }
        val home = storedHomeFromPrefs()
        if (home == null) {
            _navNotice.value = "尚未记住家位姿；请先「记住当前为家」"
            return false
        }
        return startGoto(
            dev.mibot.runtime.navigation.GotoTarget(
                xM = home.pose.xM,
                yM = home.pose.yM,
                label = "家",
                rememberedStandingPose = true,
                boot = home.boot,
                originId = home.originId,
            ),
        )
    }

    /** Shared start gate for both goto entries: same preconditions and W6 handshake as explore. */
    private suspend fun startGoto(target: dev.mibot.runtime.navigation.GotoTarget): Boolean {
        navigationRefusal()?.let { _navNotice.value = it; return false }
        if (!inForeground) {
            _navNotice.value = "请在前台启动选中点/回家执行"
            return false
        }
        if (visionNavigation.status.value.active) {
            _navNotice.value = "视觉导航正在运行；先停止视觉导航再执行目标"
            return false
        }
        if (BodySwitchController.isExploreActive(exploreCoordinator.status.value.phase)) {
            _navNotice.value = "探索正在运行；先停止探索再执行目标"
            return false
        }
        if (gotoCoordinator.isActive()) {
            // 残留旧目标自动终止并让路给新导航目标，不再直接拒绝移动
            gotoCoordinator.stop()
            kotlinx.coroutines.delay(250L)
        }
        // 非人工急停 15s 冷却期内，若仅残留软件侧 motionStopLatch（如前序 stop_all），自动放行
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val manualCooldownActive = lastManualEstopAtMs > 0L && (nowElapsed - lastManualEstopAtMs) < 15_000L
        if (!manualCooldownActive && world.value.safety.motionStopLatch &&
            esp.state.value.estopLatched != true && espBle.state.value.estopLatched != true
        ) {
            acknowledgeEmergencyNow()
            kotlinx.coroutines.delay(200L)
        }
        // A fresh, explicit start may authorize only its own motion epoch after a
        // confirmed standstill, exactly like startExplore().
        var ready = prepareManualMotionAwaitingLinkStop(forVisionNavigation = true)
        if (!ready) {
            kotlinx.coroutines.delay(350L)
            ready = prepareManualMotionAwaitingLinkStop(forVisionNavigation = true)
        }
        if (!ready) {
            val notSettled = autoStopRefusalCode ==
                dev.mibot.core.link.StopHandshakeSettlement.REASON_NOT_SETTLED
            _navNotice.value = if (notSettled) {
                "STOP_COUNTER_NOT_SETTLED：两路 STOP 计数未刷新，已拒绝启动"
            } else {
                "无法启动固定目标执行：请确认 ESP 已停止、链路就绪且未处于急停"
            }
            return false
        }
        val started = gotoCoordinator.start(settledStopCounterForStart, target)
        if (!started) {
            val status = gotoCoordinator.status.value
            _navNotice.value = navFailure(status.reason.ifBlank { "GOTO_REFUSED" }, status.detail)
        } else {
            _navNotice.value = ""
        }
        return started
    }

    /** Cancel the goto chain with the same stop entry as the exploration round. */
    suspend fun stopGoto(): Boolean {
        gotoCoordinator.stop()
        _navNotice.value = "已请求停止目标执行"
        return true
    }

    // ---------------------------------------------- 命名地图库、自动重定位与物品位置点
    private val mapLibrary = dev.mibot.core.navigation.mapping.MapLibraryStore(
        File(application.filesDir, "named_maps"),
    )
    private val savedMapsMutable = MutableStateFlow(mapLibrary.listMaps())
    val savedMaps: StateFlow<List<dev.mibot.core.navigation.mapping.SavedMapMeta>> =
        savedMapsMutable.asStateFlow()

    private val activeMapMetaMutable = MutableStateFlow(
        savedMapsMutable.value.firstOrNull { it.name == "宿舍" } ?: savedMapsMutable.value.firstOrNull(),
    )
    val activeMapMeta: StateFlow<dev.mibot.core.navigation.mapping.SavedMapMeta?> =
        activeMapMetaMutable.asStateFlow()

    private val relocalizeStatusMutable = MutableStateFlow("")
    val relocalizeStatus: StateFlow<String> = relocalizeStatusMutable.asStateFlow()

    private val relocalizedPoseMutable = MutableStateFlow<dev.mibot.core.navigation.mapping.Pose2D?>(null)
    val relocalizedPose: StateFlow<dev.mibot.core.navigation.mapping.Pose2D?> =
        relocalizedPoseMutable.asStateFlow()

    /** Loaded saved map rendered as a LidarMapFrame so the Radar & Trajectory canvas displays it immediately. */
    private val _loadedMapFrame = MutableStateFlow<dev.mibot.runtime.navigation.LidarMapFrame?>(null)
    val loadedMapFrame: StateFlow<dev.mibot.runtime.navigation.LidarMapFrame?> =
        _loadedMapFrame.asStateFlow()

    private fun savedMapToLidarFrame(
        g: dev.mibot.core.navigation.mapping.OccupancyGrid,
    ): dev.mibot.runtime.navigation.LidarMapFrame {
        val sb = StringBuilder(g.width * g.height)
        var freeCount = 0
        var blockedCount = 0
        for (y in 0 until g.height) {
            for (x in 0 until g.width) {
                when (g.stateAt(x, y)) {
                    dev.mibot.core.navigation.mapping.GridCellState.FREE -> {
                        sb.append('1')
                        freeCount++
                    }
                    dev.mibot.core.navigation.mapping.GridCellState.OCCUPIED -> {
                        sb.append('2')
                        blockedCount++
                    }
                    dev.mibot.core.navigation.mapping.GridCellState.UNKNOWN -> sb.append('0')
                }
            }
        }
        return dev.mibot.runtime.navigation.LidarMapFrame(
            boot = esp.state.value.boot,
            rev = System.currentTimeMillis(),
            width = g.width,
            height = g.height,
            resolutionMm = g.resolutionM * 1000.0,
            originId = _lidarFrame.value?.originId,
            configured = true,
            fresh = true,
            recovered = true,
            freeCells = freeCount,
            blockedCells = blockedCount,
            sweepAtMs = null,
            ageMs = 0L,
            frameRotationDeg = 0.0,
            mount = _lidarFrame.value?.mount,
            cells = sb.toString(),
        )
    }

    fun clearLoadedMapDisplay() {
        _loadedMapFrame.value = null
    }

    @Volatile
    private var relocalizeController: dev.mibot.core.navigation.facade.NavigationController? = null

    private fun refreshSavedMaps(selectId: String? = null) {
        val list = mapLibrary.listMaps()
        savedMapsMutable.value = list
        val chosen = when {
            selectId != null -> list.firstOrNull { it.id == selectId }
            activeMapMetaMutable.value != null -> list.firstOrNull { it.id == activeMapMetaMutable.value!!.id }
            else -> list.firstOrNull()
        }
        activeMapMetaMutable.value = chosen
    }

    private fun onExploreMapCompleted(
        controller: dev.mibot.core.navigation.facade.NavigationController,
        status: dev.mibot.runtime.navigation.ExploreStatus,
    ) {
        val stamp = java.time.format.DateTimeFormatter.ofPattern("MMdd_HHmm", java.util.Locale.ROOT)
            .withZone(java.time.ZoneId.systemDefault())
            .format(java.time.Instant.now())
        val prefix = if (status.phase == dev.mibot.runtime.navigation.ExplorePhase.COMPLETE) "自动建图" else "部分建图"
        val saved = controller.saveToLibrary(mapLibrary, "${prefix}_$stamp", autoSaved = true)
        if (saved != null) {
            relocalizeController = controller
            refreshSavedMaps(selectId = saved.id)
            _navNotice.value = "建图完成，已自动保存地图「${saved.name}」"
        }
    }

    /** 手动保存当前 5cm 探索地图（或将当前命名地图另存）。 */
    fun saveCurrentMap(name: String): Boolean {
        val clean = name.trim()
        val controller = exploreCoordinator.latestController() ?: relocalizeController
        if (controller == null) {
            _navNotice.value = "当前暂无可保存的 5cm 激光建图数据，请先运行激光探索"
            return false
        }
        val meta = controller.saveToLibrary(
            store = mapLibrary,
            name = clean.ifEmpty { "地图_${System.currentTimeMillis() / 1000}" },
            autoSaved = false,
        )
        if (meta == null) {
            _navNotice.value = "当前地图尚无有效观测栅格，无法保存"
            return false
        }
        relocalizeController = controller
        refreshSavedMaps(selectId = meta.id)
        _navNotice.value = "已保存地图「${meta.name}」"
        return true
    }

    fun deleteSavedMap(mapId: String): Boolean {
        val ok = mapLibrary.deleteMap(mapId)
        if (!ok) {
            _navNotice.value = "该地图受保护（如「宿舍」）或不存在，不可删除"
            return false
        }
        refreshSavedMaps()
        _navNotice.value = "已删除地图"
        return true
    }

    /** 加载指定已存地图并立刻用当前激光扫描执行全局自动重定位。 */
    suspend fun loadSavedMapAndRelocalize(mapId: String): Boolean {
        val pair = kotlinx.coroutines.withContext(Dispatchers.IO) { mapLibrary.loadMap(mapId) }
        if (pair == null) {
            relocalizeStatusMutable.value = "加载地图失败：文件不存在或损坏"
            return false
        }
        val (meta, loaded) = pair
        val ctrl = dev.mibot.core.navigation.facade.NavigationController(
            dev.mibot.core.navigation.facade.NavigationConfig(
                width = loaded.grid.width,
                height = loaded.grid.height,
                resolutionM = loaded.grid.resolutionM,
                originXM = loaded.grid.originXM,
                originYM = loaded.grid.originYM,
                scanMatchingEnabled = true,
            ),
        )
        ctrl.loadSavedMapForRelocalization(loaded)
        relocalizeController = ctrl
        activeMapMetaMutable.value = meta
        _loadedMapFrame.value = savedMapToLidarFrame(loaded.grid)
        return relocalizeNow()
    }

    /** 用当前最新一圈激光扫描与已加载地图做 2D 全局重定位匹配。 */
    suspend fun relocalizeNow(): Boolean {
        val meta = activeMapMetaMutable.value
        if (meta == null) {
            relocalizeStatusMutable.value = "请先保存或选择一张地图"
            return false
        }
        var ctrl = relocalizeController
        if (ctrl == null) {
            val loaded = kotlinx.coroutines.withContext(Dispatchers.IO) { mapLibrary.loadMap(meta.id) }?.second
            if (loaded == null) {
                relocalizeStatusMutable.value = "无法读取地图「${meta.name}」"
                return false
            }
            ctrl = dev.mibot.core.navigation.facade.NavigationController(
                dev.mibot.core.navigation.facade.NavigationConfig(
                    width = loaded.grid.width,
                    height = loaded.grid.height,
                    resolutionM = loaded.grid.resolutionM,
                    originXM = loaded.grid.originXM,
                    originYM = loaded.grid.originYM,
                    scanMatchingEnabled = true,
                ),
            )
            ctrl.loadSavedMapForRelocalization(loaded)
            relocalizeController = ctrl
            _loadedMapFrame.value = savedMapToLidarFrame(loaded.grid)
        }
        relocalizeStatusMutable.value = "正在匹配激光扫描与地图「${meta.name}」…"
        val lidarDoc = runCatching { navClient.fetchLidarDocument() }.getOrNull()
        if (lidarDoc.isNullOrBlank()) {
            relocalizeStatusMutable.value = "重定位失败：无法获取 /api/lidar 扫描帧"
            return false
        }
        dev.mibot.runtime.navigation.LidarScanJson.parse(lidarDoc)?.let { _lidarScan.value = it }
        val sweep = runCatching {
            dev.mibot.core.navigation.mapping.LidarSweepParser.parseApi(lidarDoc, exploreNow())
        }.getOrNull()
        if (sweep == null || !sweep.hasRanges) {
            relocalizeStatusMutable.value = "重定位失败：雷达尚未产出完整扫描圈"
            return false
        }
        val rawOdom = odomPose.value?.let {
            dev.mibot.core.navigation.mapping.Pose2D(
                xM = it.xMm / 1000.0,
                yM = it.yMm / 1000.0,
                yawRad = Math.toRadians(it.headingDeg),
            )
        }
        val result = kotlinx.coroutines.withContext(Dispatchers.Default) {
            ctrl.relocalize(sweep, rawOdom)
        }
        val p = result.pose
        return if (result.accepted && p != null) {
            relocalizedPoseMutable.value = p
            lastRelocBoot = odomPose.value?.boot ?: esp.state.value.boot
            lastRelocOrigin = odomPose.value?.originId
            consecutiveMapMismatchCount = 0
            autoRelocalizePending = false
            relocalizeStatusMutable.value =
                "重定位成功 (${"%.2f".format(p.xM)}, ${"%.2f".format(p.yM)})m · " +
                    "${"%.0f".format(p.yawDeg())}° · 匹配度 ${(result.score * 100).toInt()}% (${result.elapsedMs}ms)"
            _navNotice.value = relocalizeStatusMutable.value
            true
        } else {
            relocalizeStatusMutable.value =
                "重定位未通过 (${result.reason}) · 匹配度 ${(result.score * 100).toInt()}%，请确认机器在地图内"
            false
        }
    }

    /** 在当前激活地图上记录一个物品/地标位置点。 */
    fun addLandmark(name: String, xM: Double, yM: Double, category: String = "物品"): Boolean {
        val clean = name.trim()
        if (clean.isEmpty() || !xM.isFinite() || !yM.isFinite()) {
            _navNotice.value = "请输入物品名称并确认坐标有效"
            return false
        }
        var meta = activeMapMetaMutable.value
        if (meta == null) {
            // If no saved map is active yet, create one from current controller or a placeholder 5cm map
            if (saveCurrentMap("默认地图")) {
                meta = activeMapMetaMutable.value
            }
        }
        if (meta == null) {
            _navNotice.value = "请先建图并保存地图，再记录物品位置点"
            return false
        }
        val updated = mapLibrary.addOrUpdateLandmark(
            meta.id,
            dev.mibot.core.navigation.mapping.MapLandmark(
                name = clean,
                xM = xM,
                yM = yM,
                category = category,
            ),
        )
        if (updated == null) {
            _navNotice.value = "保存物品位置点失败"
            return false
        }
        refreshSavedMaps(selectId = updated.id)
        _navNotice.value = "已记录「$clean」(${"%.2f".format(xM)}, ${"%.2f".format(yM)})m"
        return true
    }

    fun addLandmarkAtCurrentPose(name: String, category: String = "物品"): Boolean {
        val p = relocalizedPoseMutable.value
            ?: exploreLiveMap.value?.pose
            ?: odomPose.value?.let {
                dev.mibot.core.navigation.mapping.Pose2D(it.xMm / 1000.0, it.yMm / 1000.0, Math.toRadians(it.headingDeg))
            }
        if (p == null || !p.isFinite) {
            _navNotice.value = "当前位姿不可用，无法标记当前位置"
            return false
        }
        return addLandmark(name, p.xM, p.yM, category)
    }

    fun removeLandmark(landmarkId: String): Boolean {
        val meta = activeMapMetaMutable.value ?: return false
        val updated = mapLibrary.removeLandmark(meta.id, landmarkId) ?: return false
        refreshSavedMaps(selectId = updated.id)
        return true
    }

    /** 点击已记录的物品位置点直接导航到达。 */
    suspend fun executeLandmarkGoal(
        landmark: dev.mibot.core.navigation.mapping.MapLandmark,
        pwmOverride: Int? = null,
    ): Boolean =
        startGoto(
            dev.mibot.runtime.navigation.GotoTarget(
                xM = landmark.xM,
                yM = landmark.yM,
                label = landmark.name,
                pwmOverride = pwmOverride,
            ),
        )

    /**
     * One user wheel-mode switch. The ESP decides whether the mask is accepted (its outputs must be
     * stopped) and reports the effective mask in the next STATUS; nothing is assumed here.
     *
     * The frame goes out on whichever transport currently carries commands (D041): BLE and Wi-Fi use
     * the same W1 `WHEELMASK` verb, so a BLE-only console can still set the degraded mode.
     */
    fun setWheelMode(mask: Int): Boolean {
        val view = links.view.value
        return when (dev.mibot.runtime.esp.WheelModeLink.resolve(
            view.active, esp.state.value, view.wifiFresh, espBle.state.value, mode = view.mode).link) {
            "BLE" -> espBle.setWheelMode(mask)
            "WIFI" -> esp.setWheelMode(mask)
            else -> false
        }
    }

    /** Manually clear latched wheel speed-loop fault and autoSuspect warning on ESP. */
    fun clearWheelFault() {
        viewModelScope.launch {
            val res = esp.clearWheelFault()
            notice.value = res.fold(
                onSuccess = { it },
                onFailure = { "解除轮速报警失败：${it.message ?: "未知错误"}" },
            )
        }
    }

    /**
     * Route-following entries are refused while a wheel is out of service: planning, exploration
     * and going home all assume a four-wheel chassis. Manual driving is deliberately not gated.
     */
    private fun navigationRefusal(): String? {
        val view = links.view.value
        val usbState = usbEsp.state.value
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val usbFresh = usbState.connection == "CONNECTED" && usbState.receivedAtMs > 0L &&
            nowMs - usbState.receivedAtMs in -1_000L..2_000L
        val usbSnapshot = usbState.status?.takeIf { usbFresh }?.let { status ->
            dev.mibot.runtime.esp.UsbWheelModeSnapshot(
                connected = true,
                fresh = true,
                wheelMask = status.optInt("wheelMask", 0).coerceIn(0, 15),
                wheelMaskKnown = status.has("wheelMask"),
                degraded = status.optBoolean("degraded", false),
                autoSuspect = status.optInt("autoSuspect", 0).coerceIn(0, 15),
                manualPwmCeiling = status.optInt("manualPwmCeiling", 255).coerceIn(0, 255),
            )
        }
        val wheel = dev.mibot.runtime.esp.WheelModeLink.resolve(
            view.active, esp.state.value, view.wifiFresh, espBle.state.value,
            mode = view.mode, usb = usbSnapshot)
        return DegradedWheels.navRefusal(wheel.degraded, wheel.mask, wheel.maskKnown)
    }

    private suspend fun guardedNav(call: suspend () -> Boolean): Boolean {
        navigationRefusal()?.let { _navNotice.value = it; return false }
        return call()
    }

    /**
     * `PUT /api/map/file`：先在本机用 core 的 MapFileCodec 严格校验，非法文件不上传；
     * 需要 Bearer 管理员令牌（见 [setNavAdminToken]）。上传成功后立刻重下地图刷新底图。
     */
    suspend fun uploadNavMap(bytes: ByteArray): Boolean {
        try {
            dev.mibot.core.navigation.mapping.MapFileCodec.decode(bytes)
        } catch (e: Exception) {
            _navNotice.value = "地图文件未通过校验：${e.message ?: e.javaClass.simpleName}"
            return false
        }
        return when (val out = navClient.uploadMap(bytes)) {
            is dev.mibot.runtime.navigation.NavOutcome.Ok -> {
                _navNotice.value = "地图已写入设备"
                navMapRevision = null
                fetchNavMap()
                true
            }
            is dev.mibot.runtime.navigation.NavOutcome.Failed -> {
                _navNotice.value = navFailure(out.code, out.detail)
                false
            }
        }
    }

    // ------------------------------------------------- LIDAR-MAP/1 实时栅格（§16 外的只读扩展）
    /**
     * FM1828 局部栅格实时图（GET /api/lidar/map）。**只读**：不申请控制权、不碰运动/STOP/ARM。
     * 1.5 s 轮询由界面驱动，带 `?rev=` 时设备无新图只回 `unchanged`，不重绘、不重传整幅。
     */
    private val _lidarFrame = MutableStateFlow<dev.mibot.runtime.navigation.LidarMapFrame?>(null)
    val lidarFrame: StateFlow<dev.mibot.runtime.navigation.LidarMapFrame?> = _lidarFrame.asStateFlow()

    /** 实时图状态；与 `/api/nav/state` 的 [navNotice] 分开，互不覆盖。 */
    private val _lidarStatus = MutableStateFlow<dev.mibot.runtime.navigation.LidarMapStatus?>(null)
    val lidarStatus: StateFlow<dev.mibot.runtime.navigation.LidarMapStatus?> = _lidarStatus.asStateFlow()

    /** `/api/odom` 位姿（mm/度），只用来画机器人箭头；读不到保持 null，不画。 */
    private val _odomPose = MutableStateFlow<dev.mibot.runtime.navigation.OdomPose?>(null)
    val odomPose: StateFlow<dev.mibot.runtime.navigation.OdomPose?> = _odomPose.asStateFlow()

    /** 当前一圈原始点云；每轮重新取，读不到就清空（绝不把上一圈的点继续叠在新图上）。 */
    private val _lidarScan = MutableStateFlow<dev.mibot.runtime.navigation.LidarScan?>(null)
    val lidarScan: StateFlow<dev.mibot.runtime.navigation.LidarScan?> = _lidarScan.asStateFlow()

    /** 下一轮实时图请求要带的 `?rev=`；失败时沿用上次已知值，重连后清空从设备当前图重新对齐。 */
    private var liveMapRev: Long? = null
    private var lastRelocMapUpdateAtMs: Long = 0L
    private var lastRelocBoot: Long? = null
    private var lastRelocOrigin: Long? = null
    private var consecutiveMapMismatchCount: Int = 0
    @Volatile private var autoRelocalizePending: Boolean = false
    @Volatile private var lastDisplacementEventMs: Long = 0L
    @Volatile private var currentlyLiftedOrTilted: Boolean = false
    private var lastAutoRelocAttemptMs: Long = 0L

    /** Called when IMU/sensors detect uncommanded lift, tilt, or hand-carry: immediately freezes map writes. */
    private fun markUncommandedDisplacement(reason: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        lastDisplacementEventMs = now
        val hadMap = activeMapMetaMutable.value != null || relocalizeController != null
        if (hadMap) {
            relocalizeController?.invalidateLocalization()
            autoRelocalizePending = true
            consecutiveMapMismatchCount = 0
            relocalizeStatusMutable.value = "检测到非受控位移（$reason），已冻结地图更新，落地稳定后自动重定位…"
        }
    }

    /**
     * 一次实时图轮询：位姿 → 当前圈点云 → 地图（带上一次的 rev，无新图时设备只回 unchanged）。
     * - 防错位污染地图：只有当最新扫描与当前位姿下的已有地图高度一致时，才增量融入地图；
     * - 自动重定位：发生悬空/人为移动/ESP 重启/连续扫描不匹配时，立即冻结地图写入并在落地稳定后自动全局重定位。
     */
    @Volatile private var lastLiveMapPollAtMs: Long = 0L
    @Volatile private var cachedLidarMount: dev.mibot.runtime.navigation.LidarMount? = null
    @Volatile private var personalityMotionActive: Boolean = false
    @Volatile private var lastCommandedMotionAtMs: Long = 0L
    @Volatile private var liftDisplacementStreak: Int = 0

    suspend fun pollLiveMap(): Unit = withContext(Dispatchers.IO) {
        lastLiveMapPollAtMs = android.os.SystemClock.elapsedRealtime()
        _odomPose.value = navClient.fetchOdomPose()
        _lidarScan.value = navClient.fetchLidarScan()
        val result = navClient.fetchLidarMap(liveMapRev)
        liveMapRev = dev.mibot.runtime.navigation.LidarLivePolling.nextRev(result, liveMapRev)
        applyLidarResult(result)
        liveMapReplica.onResult(result, _odomPose.value, atMs = exploreNow())

        val ctrl = relocalizeController
        val nowMs = exploreNow()
        val odom = _odomPose.value
        val exploreRunning = BodySwitchController.isExploreActive(exploreCoordinator.status.value.phase)
        if (exploreRunning) return@withContext

        // 1. Detect ESP reboot / odometry epoch jump while a saved map is active.
        if (ctrl != null && ctrl.isRelocalized() && odom != null) {
            if ((lastRelocBoot != null && odom.boot != null && odom.boot != lastRelocBoot) ||
                (lastRelocOrigin != null && odom.originId != null && odom.originId != lastRelocOrigin)
            ) {
                ctrl.invalidateLocalization()
                autoRelocalizePending = true
                consecutiveMapMismatchCount = 0
                relocalizeStatusMutable.value = "检测到 ESP 重启/里程计重置，已暂停地图更新并准备自动重定位…"
            }
        }

        // 2. If auto-relocalization is pending and robot has settled on ground, run global relocalization.
        val settledOnGround = !currentlyLiftedOrTilted &&
            (lastDisplacementEventMs == 0L || android.os.SystemClock.elapsedRealtime() - lastDisplacementEventMs >= 1_800L)
        if (autoRelocalizePending && activeMapMetaMutable.value != null && settledOnGround &&
            android.os.SystemClock.elapsedRealtime() - lastAutoRelocAttemptMs >= 6_000L
        ) {
            lastAutoRelocAttemptMs = android.os.SystemClock.elapsedRealtime()
            val ok = relocalizeNow()
            if (ok) {
                autoRelocalizePending = false
                consecutiveMapMismatchCount = 0
                lastRelocBoot = odom?.boot ?: esp.state.value.boot
                lastRelocOrigin = odom?.originId
                relocalizeStatusMutable.value = "已自动重定位 · ${relocalizeStatusMutable.value}"
            }
            return@withContext
        }

        // 3. Consistency-gated incremental map update (NEVER writes misaligned scans into the saved map).
        if (ctrl != null && ctrl.isRelocalized() && !currentlyLiftedOrTilted &&
            nowMs - lastRelocMapUpdateAtMs >= 1_500L
        ) {
            lastRelocMapUpdateAtMs = nowMs
            odom?.let {
                ctrl.onExternalPose(
                    dev.mibot.core.navigation.mapping.Pose2D(
                        xM = it.xMm / 1000.0,
                        yM = it.yMm / 1000.0,
                        yawRad = Math.toRadians(it.headingDeg),
                    ),
                    it.sampledAtMs ?: nowMs,
                )
            }
            val lidarDoc = runCatching { navClient.fetchLidarDocument() }.getOrNull()
            if (!lidarDoc.isNullOrBlank()) {
                val safeRes = runCatching { ctrl.ingestSweepIfConsistent(lidarDoc, nowMs) }.getOrNull()
                when {
                    safeRes == null -> Unit
                    safeRes.poseSuspect -> {
                        consecutiveMapMismatchCount++
                        if (consecutiveMapMismatchCount >= 2) {
                            ctrl.invalidateLocalization()
                            autoRelocalizePending = true
                            consecutiveMapMismatchCount = 0
                            relocalizeStatusMutable.value =
                                "扫描与原地图不符（匹配度 ${(safeRes.consistencyScore * 100).toInt()}%），已冻结更新并自动重定位…"
                        }
                    }
                    safeRes.integrated -> {
                        consecutiveMapMismatchCount = 0
                        ctrl.pose()?.let { relocalizedPoseMutable.value = it }
                        _loadedMapFrame.value = ctrl.readGrid { savedMapToLidarFrame(it) }
                    }
                }
            }
        }
    }

    /** 离开页面/断开连接时清掉实时图，避免把旧帧继续标成“实时”。 */
    fun clearLiveMap() {
        _lidarFrame.value = null
        _lidarStatus.value = null
        _odomPose.value = null
        _lidarScan.value = null
        liveMapRev = null
        // The retained map copy is not blanked here; it only loses its live badge.
        liveMapReplica.onPollingPaused(exploreNow())
    }

    private fun applyLidarResult(result: dev.mibot.runtime.navigation.LidarMapResult) {
        when (result) {
            is dev.mibot.runtime.navigation.LidarMapResult.Frame -> {
                _lidarFrame.value = result.map
                _lidarStatus.value = dev.mibot.runtime.navigation.LidarMapStatus.Ok(
                    rev = result.map.rev, unchanged = false, ageMs = result.map.ageMs,
                )
            }
            is dev.mibot.runtime.navigation.LidarMapResult.Unchanged -> {
                _lidarStatus.value = dev.mibot.runtime.navigation.LidarMapStatus.Ok(
                    rev = result.rev, unchanged = true, ageMs = null,
                )
            }
            is dev.mibot.runtime.navigation.LidarMapResult.Unavailable -> {
                _lidarFrame.value = null
                _lidarStatus.value = dev.mibot.runtime.navigation.LidarMapStatus.Unavailable(result.reason)
            }
            is dev.mibot.runtime.navigation.LidarMapResult.Failed -> {
                val codes = dev.mibot.runtime.navigation.NavFailureCodes
                when (result.code) {
                    codes.NOT_CONFIGURED -> {
                        _lidarFrame.value = null
                        _lidarStatus.value =
                            dev.mibot.runtime.navigation.LidarMapStatus.Transport("尚未连接 ESP")
                    }
                    codes.NOT_SERVED -> {
                        _lidarFrame.value = null
                        _lidarStatus.value =
                            dev.mibot.runtime.navigation.LidarMapStatus.NotServed(result.detail)
                    }
                    codes.BAD_RESPONSE, codes.INVALID_LIDAR_MAP, codes.UNSUPPORTED_MAP -> {
                        _lidarFrame.value = null
                        _lidarStatus.value = dev.mibot.runtime.navigation.LidarMapStatus.Invalid(
                            if (result.detail.isBlank()) result.code else "${result.code}：${result.detail}",
                        )
                    }
                    codes.TRANSPORT -> {
                        // 传输失败保留上一帧，但状态明确写“读取失败”，不冒充实时。
                        _lidarStatus.value =
                            dev.mibot.runtime.navigation.LidarMapStatus.Transport(result.detail)
                    }
                    else -> {
                        _lidarStatus.value = dev.mibot.runtime.navigation.LidarMapStatus.HttpError(
                            result.code, result.detail,
                        )
                    }
                }
            }
        }
    }

    private suspend fun submitNav(
        call: suspend () -> dev.mibot.runtime.navigation.NavOutcome<dev.mibot.runtime.navigation.NavSnapshot>,
    ): Boolean = when (val out = call()) {
        is dev.mibot.runtime.navigation.NavOutcome.Ok -> {
            _navSnapshot.value = out.value
            _navNotice.value = ""
            true
        }
        is dev.mibot.runtime.navigation.NavOutcome.Failed -> {
            _navNotice.value = navFailure(out.code, out.detail)
            false
        }
    }

    // ---------------------------------------------------------------- Tailscale 配置（只保存，不自动登录）
    private val tailscalePrefs = application.getSharedPreferences("tailscale-config", 0)

    fun tailscaleConfig(): dev.mibot.runtime.config.TailscaleConfig =
        dev.mibot.runtime.config.TailscaleConfig(
            host = tailscalePrefs.getString("host", "").orEmpty(),
            tailnet = tailscalePrefs.getString("tailnet", "").orEmpty(),
            authKeyPresent = tailscalePrefs.getBoolean("authKeyPresent", false),
        )

    /**
     * 保存 Tailscale 字段：主机与 tailnet 立即落盘；预授权密钥**校验后只记「有没有」，内容不落盘**
     * ——本版不做自动登录，也就没有需要长期保存它的地方。空密钥表示不改变「已填写」标记。
     */
    fun saveTailscale(host: String, tailnet: String, authKey: String): String {
        val vh = dev.mibot.runtime.config.TailscaleValidation.validateHost(host)
        if (vh is dev.mibot.runtime.config.FieldResult.Invalid) return "主机：${vh.reason}"
        val vt = dev.mibot.runtime.config.TailscaleValidation.validateTailnet(tailnet)
        if (vt is dev.mibot.runtime.config.FieldResult.Invalid) return "Tailnet：${vt.reason}"
        val vk = dev.mibot.runtime.config.TailscaleValidation.validateAuthKey(authKey)
        if (vk is dev.mibot.runtime.config.FieldResult.Invalid) return "预授权密钥：${vk.reason}"
        val hostValue = (vh as dev.mibot.runtime.config.FieldResult.Ok).value
        val tailnetValue = (vt as dev.mibot.runtime.config.FieldResult.Ok).value
        val keyValue = (vk as dev.mibot.runtime.config.FieldResult.Ok).value
        tailscalePrefs.edit()
            .putString("host", hostValue)
            .putString("tailnet", tailnetValue)
            .apply()
        if (keyValue.isNotBlank()) tailscalePrefs.edit().putBoolean("authKeyPresent", true).apply()
        return "已保存 Tailscale 配置（不做自动登录）"
    }

    fun clearTailscale() {
        tailscalePrefs.edit().clear().apply()
    }

    /** Real ESP finite target status, never synthesized from a local button press. */
    val currentEspGoal = MutableStateFlow<JSONObject?>(null)

    /** UI compatibility wrapper; vision/automation should use the typed task result. */
    suspend fun sendEspFiniteGoal(command: String): String =
        sendEspFiniteGoalResult(command).displayText()

    suspend fun sendEspFiniteGoalResult(
        command: String, expectedBoot: Long? = null
    ): dev.mibot.runtime.esp.EspTaskSubmission =
        links.submitFiniteGoal(command, expectedBoot)

    init {
        if (!BuildConfig.CONSOLE_ONLY) {            // Read the goal independently of history: a slow trajectory/power HTTP request must
            // never leave BLE_ONLY with a stale/unknown task label or hold up the control panel.
            viewModelScope.launch {
                while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                    // A manual press owns the ATT budget. The ESP still enforces task exclusivity;
                    // task polling is purely informational and can resume after the release.
                    if (!links.view.value.holding) {
                        val status = links.navigationTaskStatus()
                        currentEspGoal.value = status.boot?.let { boot ->
                            runCatching { links.queryFiniteGoal(boot) }.getOrNull()
                        }
                    }
                    kotlinx.coroutines.delay(1_500L)
                }
            }
            viewModelScope.launch {
                kotlinx.coroutines.delay(3_000L)
                while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                    // Nonessential history is best-effort and only uses an idle Wi-Fi connection.
                    if (esp.state.value.connection == "CONNECTED" &&
                        !links.view.value.holding && currentEspGoal.value?.optBoolean("active") != true) {
                        runCatching { esp.refreshTrajectory() }
                        runCatching { esp.refreshPowerHistory() }
                        runCatching { esp.refreshHistory() }
                    }
                    kotlinx.coroutines.delay(5_000L)
                }
            }
        }
        if (!BuildConfig.CONSOLE_ONLY) {
            cloudGateway.start()
            usbAdapter.onDevicesChanged = usb::refresh; usb.refresh()
            usbEsp.start()
            runCatching { motors.configure(dev.mibot.core.usb.MotorCalibration(
                pwm = motorPreferences.getInt("pwm", 30), maximum = motorPreferences.getInt("max", 64), minimum = motorPreferences.getInt("min", 0),
                invertLeft = motorPreferences.getBoolean("left", false), invertRight = motorPreferences.getBoolean("right", false), leaseMs = 250)) }
            telemetry.start(); perception.probeAvailability(); runtime.start(); living.start()
            if (brainMode.value != BrainMode.LOCAL) applyBrainRouting()
        }
        viewModelScope.launch {
            brainServiceState.collect { status ->
                if (providerProbe?.isActive == true && status.state == dev.mibot.runtime.brain.OwnedBrainService.State.WARMING)
                    notice.value = "正在预热固定产品前缀；STOP可取消，没有动作下发。"
            }
        }
        viewModelScope.launch {
            var last: dev.mibot.core.events.RobotEvent? = null
            journal.events.collect { events ->
                val index = events.indexOf(last)
                events.drop(if (index >= 0) index + 1 else 0).forEach { event ->
                    Log.i("MiBot", JSONObject().put("timestamp", event.timestampMs).put("module", event.module).put("event", event.event)
                        .put("state", event.state?.let { dev.mibot.runtime.diagnostics.diagnosticText(it) })
                        .put("latencyMs", event.latencyMs)
                        .put("result", event.result?.let { dev.mibot.runtime.diagnostics.diagnosticText(it) })
                        .put("error", event.error?.let { dev.mibot.runtime.diagnostics.diagnosticText(it) }).toString())
                }
                last = events.lastOrNull()
            }
        }
    }
    fun connectUsb() { usbEsp.start() }
    fun disconnectUsb() { usbEsp.close(); motors.disconnect() }
    fun testUsb(command: dev.mibot.core.usb.DiagnosticCommand) { viewModelScope.launch { usb.request(command) } }
    fun configureMotor(config: dev.mibot.core.usb.MotorCalibration) {
        motors.configure(config)
        motorPreferences.edit().putInt("pwm", config.pwm).putInt("max", config.maximum).putInt("min", config.minimum)
            .putBoolean("left", config.invertLeft).putBoolean("right", config.invertRight).apply()
    }
    fun submit(text: String): Boolean = submitConsole(text)
    // Body/inference cancellation has priority over optional Android voice cleanup.
    private fun cancelProviderProbe() {
        ++providerGeneration; providerProbe?.cancel(); providerProbe = null
        if (brainConnecting.value) {
            brainConnecting.value = false
            notice.value = "已取消本地服务准备；重试或显式切换 Mock 演示。"
            if (localWanted && !localEnabled.value) world.update { it.copy(brain = BrainInfo(status = BrainStatus.UNAVAILABLE, provider = "local-llama")) }
        }
    }
    @Volatile private var lastManualEstopAtMs: Long = 0L
    @Volatile private var fallbackLocalBrain: dev.mibot.runtime.brain.LocalBrainProvider? = null

    /** 智能性格与自主心智总控（Open Design ds 4.1 eco 云端主脑 + 断网本地兜底 + 具身自感知 + 自创技能）。 */
    val personalityController: dev.mibot.runtime.personality.PersonalityController =
        dev.mibot.runtime.personality.PersonalityController(
            application = application,
            scope = viewModelScope,
            world = world,
            sharedCloudKeys = cloudKeys,
            speakText = { text, whisper ->
                arthurSpeakingNow = true
                try {
                    speechOutput.speak(text, whisper)
                } finally {
                    arthurSpeakingNow = false
                    arthurVoice.noteBotFinishedSpeaking()
                }
            },
            onGimbalYaw = { deg ->
                if (!gimbalReady) {
                    dev.mibot.core.personality.ActionExecutionReport("gimbal_yaw($deg)", false, "云台未连接或未就绪")
                } else {
                    val outcome = gimbalTurns.turn(deg, gimbalChannelPreference.value)
                    _gimbalYawDeg.value = gimbalYaw.estimatedYawDeg
                    publishGimbalObservation(_gimbalState.value)
                    when (outcome) {
                        is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Sent ->
                            dev.mibot.core.personality.ActionExecutionReport("gimbal_yaw($deg)", true, "云台已转动")
                        is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Refused ->
                            dev.mibot.core.personality.ActionExecutionReport("gimbal_yaw($deg)", false, outcome.reason)
                    }
                }
            },
            onGimbalRecenter = {
                if (!gimbalReady) {
                    dev.mibot.core.personality.ActionExecutionReport("gimbal_recenter", false, "云台未连接或未就绪")
                } else {
                    val outcome = recenterGimbal()
                    _gimbalYawDeg.value = gimbalYaw.estimatedYawDeg
                    publishGimbalObservation(_gimbalState.value)
                    when (outcome) {
                        is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Sent ->
                            dev.mibot.core.personality.ActionExecutionReport("gimbal_recenter", true, "云台已回中")
                        is dev.mibot.runtime.esp.gimbal.GimbalTurnController.Outcome.Refused ->
                            dev.mibot.core.personality.ActionExecutionReport("gimbal_recenter", false, outcome.reason)
                    }
                }
            },
            onGimbalScan = {
                if (!gimbalReady) {
                    dev.mibot.core.personality.ActionExecutionReport("gimbal_scan", false, "云台未连接或未就绪")
                } else {
                    val ch = gimbalChannelPreference.value
                    gimbalTurns.turn(45.0, ch)
                    kotlinx.coroutines.delay(750L)
                    gimbalTurns.turn(-90.0, ch)
                    kotlinx.coroutines.delay(900L)
                    recenterGimbal()
                    _gimbalYawDeg.value = gimbalYaw.estimatedYawDeg
                    publishGimbalObservation(_gimbalState.value)
                    dev.mibot.core.personality.ActionExecutionReport("gimbal_scan", true, "云台已完成左右环视并回中")
                }
            },
            onMoveCm = { cm, speed ->
                if (bodyIsSimulated) {
                    val v = when (speed) {
                        dev.mibot.core.personality.MotionSpeed.SLOW -> 0.08
                        dev.mibot.core.personality.MotionSpeed.NORMAL -> 0.14
                        dev.mibot.core.personality.MotionSpeed.FAST -> 0.22
                    }
                    val res = runtime.executeAction(dev.mibot.core.control.RobotAction.Move(cm / 100.0, v))
                    dev.mibot.core.personality.ActionExecutionReport(
                        "move_cm($cm,${speed.wire})",
                        res.status == dev.mibot.core.control.ControlStatus.SUCCESS,
                        res.detail,
                    )
                } else {
                    val mm = (cm * 10.0).toInt().coerceIn(-1000, 1000)
                    executePersonalityEspGoal("move_cm($cm,${speed.wire})", "MOVE", mm, pwm = speed.pwm)
                }
            },
            onTurnDeg = { deg ->
                if (bodyIsSimulated) {
                    val res = runtime.executeAction(dev.mibot.core.control.RobotAction.Turn(Math.toRadians(deg)))
                    dev.mibot.core.personality.ActionExecutionReport(
                        "turn_deg($deg)",
                        res.status == dev.mibot.core.control.ControlStatus.SUCCESS,
                        res.detail,
                    )
                } else {
                    val degInt = deg.toInt().coerceIn(-180, 180)
                    executePersonalityEspGoal("turn_deg($deg)", "ROT", degInt)
                }
            },
            onGotoPoint = { xM, yM, label, speed ->
                val tag = label?.takeIf { it.isNotBlank() } ?: "(%.2f,%.2f)".format(xM, yM)
                val ok = executeNavGoal(xM, yM, pwmOverride = speed.pwm)
                if (!ok) {
                    dev.mibot.core.personality.ActionExecutionReport("goto_point($tag)", false, _navNotice.value.ifBlank { "坐标导航未能启动" })
                } else {
                    val terminal = kotlinx.coroutines.withTimeoutOrNull(90_000L) {
                        gotoCoordinator.status.first {
                            it.phase != dev.mibot.runtime.navigation.GotoPhase.RUNNING &&
                                it.phase != dev.mibot.runtime.navigation.GotoPhase.IDLE
                        }
                    }
                    val arrived = terminal?.phase == dev.mibot.runtime.navigation.GotoPhase.ARRIVED
                    val detail = terminal?.let { "${it.phase.name}: ${it.detail}" } ?: "坐标导航超时未结束"
                    dev.mibot.core.personality.ActionExecutionReport("goto_point($tag)", arrived, detail)
                }
            },
            onGotoLandmark = { name, speed ->
                val target = activeMapMetaMutable.value?.landmarks?.firstOrNull {
                    it.name.equals(name, ignoreCase = true) || it.name.contains(name, ignoreCase = true)
                }
                if (target == null) {
                    dev.mibot.core.personality.ActionExecutionReport("goto_landmark($name)", false, "当前地图未找到点位：$name")
                } else {
                    val ok = executeLandmarkGoal(target, pwmOverride = speed.pwm)
                    if (!ok) {
                        dev.mibot.core.personality.ActionExecutionReport("goto_landmark(${target.name})", false, _navNotice.value.ifBlank { "导航未能启动" })
                    } else {
                        val terminal = kotlinx.coroutines.withTimeoutOrNull(90_000L) {
                            gotoCoordinator.status.first {
                                it.phase != dev.mibot.runtime.navigation.GotoPhase.RUNNING &&
                                    it.phase != dev.mibot.runtime.navigation.GotoPhase.IDLE
                            }
                        }
                        val arrived = terminal?.phase == dev.mibot.runtime.navigation.GotoPhase.ARRIVED
                        val detail = terminal?.let { "${it.phase.name}: ${it.detail}" } ?: "导航超时未结束"
                        dev.mibot.core.personality.ActionExecutionReport("goto_landmark(${target.name})", arrived, detail)
                    }
                }
            },
            onReturnHome = {
                val ok = executeHome()
                if (!ok) {
                    dev.mibot.core.personality.ActionExecutionReport("return_home", false, _navNotice.value.ifBlank { "回家导航未能启动" })
                } else {
                    val terminal = kotlinx.coroutines.withTimeoutOrNull(90_000L) {
                        gotoCoordinator.status.first {
                            it.phase != dev.mibot.runtime.navigation.GotoPhase.RUNNING &&
                                it.phase != dev.mibot.runtime.navigation.GotoPhase.IDLE
                        }
                    }
                    val arrived = terminal?.phase == dev.mibot.runtime.navigation.GotoPhase.ARRIVED
                    val detail = terminal?.let { "${it.phase.name}: ${it.detail}" } ?: "回家导航超时未结束"
                    dev.mibot.core.personality.ActionExecutionReport("return_home", arrived, detail)
                }
            },
            onRelocalize = { mapName ->
                val ok = if (!mapName.isNullOrBlank()) {
                    val matched = savedMapsMutable.value.firstOrNull {
                        it.name.equals(mapName, ignoreCase = true) || it.name.contains(mapName, ignoreCase = true)
                    }
                    if (matched != null) loadSavedMapAndRelocalize(matched.id) else relocalizeNow()
                } else {
                    relocalizeNow()
                }
                val p = relocalizedPoseMutable.value
                val poseStr = p?.let { "(%.2f, %.2f)m %.0f°".format(it.xM, it.yM, it.yawDeg()) } ?: "未知"
                dev.mibot.core.personality.ActionExecutionReport(
                    "relocalize(${mapName.orEmpty()})",
                    ok,
                    "${relocalizeStatusMutable.value} | 当前位姿=$poseStr",
                )
            },
            onSaveMap = { name ->
                val ok = saveCurrentMap(name.orEmpty())
                dev.mibot.core.personality.ActionExecutionReport("save_map(${name.orEmpty()})", ok, _navNotice.value.ifBlank { if (ok) "已保存地图" else "保存地图失败" })
            },
            onAddLandmark = { name, category ->
                val ok = addLandmarkAtCurrentPose(name, category)
                dev.mibot.core.personality.ActionExecutionReport("add_landmark($name)", ok, _navNotice.value.ifBlank { if (ok) "已记录地标" else "记录地标失败" })
            },
            onRememberHome = {
                val ok = rememberHome()
                dev.mibot.core.personality.ActionExecutionReport("remember_home", ok, _navNotice.value.ifBlank { if (ok) "已记住家位姿" else "记住家失败" })
            },
            onClearEstop = {
                val ok = acknowledgeEmergencyNow()
                if (ok) kotlinx.coroutines.delay(250L)
                dev.mibot.core.personality.ActionExecutionReport(
                    "clear_estop",
                    ok,
                    if (ok) "急停锁已成功解除，底盘处于静止就绪状态" else notice.value.ifBlank { "急停复位未获底盘确认" },
                )
            },
            onStartExplore = {
                val ok = startExplore()
                if (!ok) {
                    dev.mibot.core.personality.ActionExecutionReport("explore_room", false, _navNotice.value.ifBlank { "探索未能启动" })
                } else {
                    val terminal = kotlinx.coroutines.withTimeoutOrNull(120_000L) {
                        exploreCoordinator.status.first {
                            it.phase != dev.mibot.runtime.navigation.ExplorePhase.RUNNING &&
                                it.phase != dev.mibot.runtime.navigation.ExplorePhase.PAUSED &&
                                it.phase != dev.mibot.runtime.navigation.ExplorePhase.IDLE
                        }
                    }
                    val done = terminal?.phase == dev.mibot.runtime.navigation.ExplorePhase.COMPLETE ||
                        terminal?.phase == dev.mibot.runtime.navigation.ExplorePhase.PARTIAL
                    val detail = terminal?.let { "${it.phase.name}: ${it.detail}" } ?: "探索超时未结束"
                    dev.mibot.core.personality.ActionExecutionReport("explore_room", done, detail)
                }
            },
            onObserveScene = { prompt, camera ->
                val frames = captureOnDemandCameraFrames(camera)
                val p = world.value.perception
                val objects = p.visibleObjects.orEmpty().joinToString("、").ifBlank { "无明显物体" }
                val person = if (p.personVisible == true) "视野里有人" else "视野里没人"
                val desc = buildList {
                    if (!frames.frontJpegBase64.isNullOrBlank()) add("前置(正前方)")
                    if (!frames.backJpegBase64.isNullOrBlank()) add("后置(正后方)")
                }.joinToString("+")
                dev.mibot.core.personality.ActionExecutionReport(
                    "observe_scene(${camera.wire}:${prompt.orEmpty()})",
                    frames.hasAny || p.cameraHealthy == true,
                    if (frames.hasAny) "已按需抓拍 $desc 画面（下一轮将附带图像供你查看）；$person；可见物体：$objects"
                    else "摄像头当前不可用或未在前台（$person；可见物体：$objects）",
                )
            },
            onSendWechatMessage = { text, camera, priority ->
                val imgs = mutableListOf<ByteArray>()
                if (camera != null) {
                    val frames = runCatching { captureOnDemandCameraFrames(camera) }.getOrNull()
                    frames?.frontJpegBase64?.let { b64 ->
                        runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()?.let { imgs += it }
                    }
                    frames?.backJpegBase64?.let { b64 ->
                        runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()?.let { imgs += it }
                    }
                }
                val res = weixinClawBot.sendProactiveMessage(text = text, jpegBytesList = imgs, priority = priority)
                dev.mibot.core.personality.ActionExecutionReport("send_wechat_message", res.ok, res.detail)
            },
            onGetWeather = { city ->
                fetchLightweightWeather(city)
            },
            onQueryPcStatus = {
                queryX15PcStatus()
            },
            onUrgentWechatAlert = { alertText, cam ->
                val imgs = mutableListOf<ByteArray>()
                if (cam != null) {
                    val frames = runCatching { captureOnDemandCameraFrames(cam) }.getOrNull()
                    frames?.frontJpegBase64?.let { b64 ->
                        runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()?.let { imgs += it }
                    }
                    frames?.backJpegBase64?.let { b64 ->
                        runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()?.let { imgs += it }
                    }
                }
                weixinClawBot.sendProactiveMessage(text = alertText, jpegBytesList = imgs, priority = "urgent")
            },
            onRunDormPatrol = { sendReport ->
                executeMultiLandmarkDormPatrol(sendReport)
            },
            onVisualFaceTrack = {
                if (gimbalReady && world.value.perception.personVisible == true) {
                    val curYaw = gimbalYaw.estimatedYawDeg
                    if (kotlin.math.abs(curYaw) > 12.0) {
                        gimbalTurns.turn(-curYaw * 0.35, gimbalChannelPreference.value)
                        _gimbalYawDeg.value = gimbalYaw.estimatedYawDeg
                    }
                }
            },
            onPlaySound = { effect, whisper -> arthurSound.play(effect, quiet = whisper) },
            onPlayMelody = { notes, whisper ->
                val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
                val volScale = personalityController.personalityState.value.feedbackStats.volumeScaleForHour(hour)
                arthurSound.playMelody(notes, quiet = whisper, volumeScale = volScale)
            },
            onPinObjectLandmark = { label, xM, yM, cat -> addLandmark(label, xM, yM, cat) },
            wechatSessionProvider = { weixinClawBot.snapshot() },
            lastWeighInProvider = { scaleStore.recentWeightTrendSummary(5) },
            onReminderWechatPush = { msg ->
                weixinClawBot.sendProactiveMessage(text = msg, priority = "urgent")
            },
            onStopAll = { stop() },
            onCancelMotion = { gotoCoordinator.stop() },
            sensorSampler = {
                val w = world.value
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                // 即使手机停留在 L0 脸面页未打开地图页，也在后台每 2s 自动刷新雷达点云与里程计，
                // 避免大模型看到 lidar.validPoints=0、odom=null 或错过落地自动重定位。
                if (isEspChassisOnline() && !links.view.value.holding &&
                    nowElapsed - lastLiveMapPollAtMs >= 2_000L
                ) {
                    lastLiveMapPollAtMs = nowElapsed
                    runCatching { navClient.fetchLidarScan() }.getOrNull()?.let { _lidarScan.value = it }
                    runCatching { navClient.fetchOdomPose() }.getOrNull()?.let { _odomPose.value = it }
                    if (cachedLidarMount == null) {
                        val mapRes = runCatching { navClient.fetchLidarMap(null) }.getOrNull()
                        if (mapRes is dev.mibot.runtime.navigation.LidarMapResult.Frame && mapRes.map.mount?.valid == true) {
                            cachedLidarMount = mapRes.map.mount
                        }
                    }
                    val settledOnGround = !currentlyLiftedOrTilted &&
                        (lastDisplacementEventMs == 0L || nowElapsed - lastDisplacementEventMs >= 1_800L)
                    if (autoRelocalizePending && activeMapMetaMutable.value != null && settledOnGround &&
                        nowElapsed - lastAutoRelocAttemptMs >= 6_000L
                    ) {
                        lastAutoRelocAttemptMs = nowElapsed
                        runCatching { relocalizeNow() }
                    }
                }
                val bins = _lidarScan.value?.points?.map { it.rangeMm.toInt() }.orEmpty()
                val imu = fetchEspImuSnapshot()
                val movingNow = w.body.motionState != dev.mibot.core.state.BodyState.STOPPED ||
                    gotoCoordinator.isActive() ||
                    personalityMotionActive ||
                    BodySwitchController.isExploreActive(exploreCoordinator.status.value.phase)
                if (movingNow) lastCommandedMotionAtMs = nowElapsed
                val commanded = movingNow || (lastCommandedMotionAtMs > 0L && nowElapsed - lastCommandedMotionAtMs < 2_500L)
                val rawTiltedOrLifted = imu != null && (
                    (imu.pitchDeg?.let { kotlin.math.abs(it) > 26.0 } == true) ||
                        (imu.rollDeg?.let { kotlin.math.abs(it) > 26.0 } == true) ||
                        (!commanded && imu.accelZG?.let { kotlin.math.abs(it - 1.0) > 0.55 } == true)
                    )
                if (rawTiltedOrLifted) liftDisplacementStreak++ else liftDisplacementStreak = 0
                val tiltedOrLifted = liftDisplacementStreak >= 2 || (
                    imu != null && (
                        (imu.pitchDeg?.let { kotlin.math.abs(it) > 38.0 } == true) ||
                            (imu.rollDeg?.let { kotlin.math.abs(it) > 38.0 } == true)
                        )
                    )
                val uncommandedSpin = !commanded && (imu?.gyroMagDps?.let { it > 45.0 } == true)
                currentlyLiftedOrTilted = tiltedOrLifted
                if (tiltedOrLifted) {
                    markUncommandedDisplacement("悬空/倾斜")
                } else if (uncommandedSpin) {
                    markUncommandedDisplacement("非受控人为转动")
                }
                dev.mibot.core.personality.BodySensorSnapshot(
                    pitchDeg = imu?.pitchDeg,
                    rollDeg = imu?.rollDeg,
                    accelZG = imu?.accelZG,
                    gyroMagDps = imu?.gyroMagDps,
                    lidarBinsMm = bins,
                    cameraHealthy = w.perception.cameraHealthy,
                    sceneBrightness = w.perception.sceneBrightness,
                    batteryPercent = w.phone.batteryPercent,
                    charging = w.phone.charging,
                    batteryTempC = w.phone.batteryTemperatureC,
                    commandedMotion = commanded,
                    wheelSuspectMask = esp.state.value.autoSuspect,
                )
            },
            landmarksProvider = { activeMapMetaMutable.value?.landmarks?.map { it.name }.orEmpty() },
            cameraFrameProvider = { captureOnDemandCameraFrames(dev.mibot.core.personality.CameraChoice.FRONT).frontJpegBase64 },
            cameraFramesProvider = { choice -> captureOnDemandCameraFrames(choice) },
            lidarSummaryProvider = { buildLidarSectorSummary() },
            mapContextProvider = { buildMapContextSnapshot() },
            chassisTelemetryProvider = { buildChassisTelemetrySnapshot() },
            localBrainDelegate = { req -> delegateOfflineToLocal17B(req) },
            visualObstacleMap = visualObstacleMap,
            hasActiveMapProvider = {
                activeMapMetaMutable.value != null ||
                    exploreCoordinator.latestController() != null ||
                    relocalizeController != null
            },
            onWheelAutoEscape = { suspectMask -> attemptRadarGuidedWheelEscape(suspectMask) },
        )

    /**
     * 按需前后双摄抓拍（支持 FRONT / BACK / BOTH）：
     * - 前置摄像头（屏幕那一面）= 机器人正前方视角，AndroidPerception 输出已去镜像（非镜像真实第一人称）；
     * - 后置摄像头（机身背面）= 机器人正后方视角；
     * - 若调用前摄像头未开启，抓拍完毕自动关闭；若切换过镜头，抓拍完毕自动恢复原镜头。
     */
    private suspend fun captureOnDemandCameraFrames(
        choice: dev.mibot.core.personality.CameraChoice,
    ): dev.mibot.core.personality.CapturedCameraFrames {
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            getApplication(),
            android.Manifest.permission.CAMERA,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val owner = runtimeCameraOwner
        if (!granted || !inForeground || owner == null) {
            return dev.mibot.core.personality.CapturedCameraFrames()
        }

        val prevRequested = cameraRequested.value
        val wasRunning = world.value.perception.cameraRunning
        val originalFront = perception.cameraFacing.value != "back"

        suspend fun ensureFacing(front: Boolean): Boolean {
            val targetFacing = if (front) "front" else "back"
            if (perception.cameraFacing.value == targetFacing && world.value.perception.cameraRunning) return true
            val ok = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { cont ->
                    perception.switchToFacing(front) { switched, _ ->
                        if (cont.isActive) cont.resumeWith(Result.success(switched))
                    }
                }
            } ?: false
            return ok
        }

        suspend fun grabFreshFrame(wantFront: Boolean, minFrameIdExclusive: Long?): String? {
            if (!ensureFacing(wantFront)) return null
            val deadline = android.os.SystemClock.elapsedRealtime() + 2_200L
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                val snap = cameraPreview()
                val jpeg = snap.frame?.jpeg
                val fid = snap.status.frameId
                val facingMatches = (perception.cameraFacing.value == if (wantFront) "front" else "back")
                val isNewEnough = minFrameIdExclusive == null || (fid != null && fid > minFrameIdExclusive)
                if (snap.status.live && facingMatches && isNewEnough && jpeg != null && jpeg.isNotEmpty() && jpeg.size <= 320_000) {
                    return android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)
                }
                kotlinx.coroutines.delay(120L)
            }
            return null
        }

        return try {
            if (!wasRunning) {
                perception.setDepthRequested(false)
                cameraRequested.value = true
                val firstFront = choice != dev.mibot.core.personality.CameraChoice.BACK
                ensureFacing(firstFront)
                mainHandler.post {
                    runCatching {
                        if (!owner.cameraForeground) owner.setCameraForeground(true)
                        perception.start(owner)
                    }
                }
            }
            when (choice) {
                dev.mibot.core.personality.CameraChoice.FRONT -> {
                    val f = grabFreshFrame(wantFront = true, minFrameIdExclusive = null)
                    dev.mibot.core.personality.CapturedCameraFrames(frontJpegBase64 = f)
                }
                dev.mibot.core.personality.CameraChoice.BACK -> {
                    val prevId = if (originalFront && wasRunning) cameraPreview().status.frameId else null
                    val b = grabFreshFrame(wantFront = false, minFrameIdExclusive = prevId)
                    dev.mibot.core.personality.CapturedCameraFrames(backJpegBase64 = b)
                }
                dev.mibot.core.personality.CameraChoice.BOTH -> {
                    val f = grabFreshFrame(wantFront = true, minFrameIdExclusive = null)
                    val frontId = cameraPreview().status.frameId
                    val b = grabFreshFrame(wantFront = false, minFrameIdExclusive = frontId)
                    dev.mibot.core.personality.CapturedCameraFrames(frontJpegBase64 = f, backJpegBase64 = b)
                }
            }
        } finally {
            if ((perception.cameraFacing.value != "back") != originalFront) {
                runCatching { ensureFacing(originalFront) }
            }
            if (!prevRequested && !wasRunning) {
                cameraRequested.value = false
                mainHandler.post {
                    runCatching {
                        perception.stop()
                        owner.setCameraForeground(false)
                    }
                }
            }
        }
    }

    /**
     * 检测到有人称体重时，自动导航到当前地图上标注为「称/秤」的地标附近约 1m 处，
     * 到位后原地转向面朝称，再由 ScaleRuntime 播报体重与身份结果。
     */
    private suspend fun approachScaleLandmarkAndFace() {
        if (!isEspChassisOnline() || currentlyLiftedOrTilted || !personalityController.floorModeEnabled.value) {
            journal.record("scale", "ApproachSkipped", state = "NOT_READY_OR_OFF_FLOOR")
            return
        }
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (personalityController.personalityState.value.quietHours.isQuietAt(hour)) {
            journal.record("scale", "ApproachSkipped", state = "QUIET_HOURS")
            return
        }
        val landmarks = activeMapMetaMutable.value?.landmarks.orEmpty()
        val scaleLandmark = landmarks.firstOrNull { it.name.trim() == "称" || it.name.trim() == "秤" }
            ?: landmarks.firstOrNull { it.name.contains("称") || it.name.contains("秤") }
        if (scaleLandmark == null) {
            journal.record("scale", "ApproachSkipped", state = "NO_SCALE_LANDMARK")
            return
        }
        // 若此前残留非人工急停锁存且不在人工急停 15s 冷却期，先自动清锁以便导航启动
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val manualCooldownActive = lastManualEstopAtMs > 0L && (nowElapsed - lastManualEstopAtMs) < 15_000L
        if (!manualCooldownActive &&
            (world.value.safety.motionStopLatch || esp.state.value.estopLatched == true || espBle.state.value.estopLatched == true)
        ) {
            if (acknowledgeEmergencyNow()) kotlinx.coroutines.delay(250L)
        }
        if (relocalizedPoseMutable.value == null && activeMapMetaMutable.value != null) {
            runCatching { relocalizeNow() }
        }
        val startPose = relocalizedPoseMutable.value ?: exploreLiveMap.value?.pose ?: run {
            journal.record("scale", "ApproachSkipped", state = "NO_POSE")
            return
        }
        val lx = scaleLandmark.xM
        val ly = scaleLandmark.yM
        val dist0 = kotlin.math.hypot(lx - startPose.xM, ly - startPose.yM)
        if (dist0 !in 0.70..1.35) {
            // 优先在地图自由栅格里挑距离「称」0.85~1.20m 且离机器人最近的空旷安全点
            val ctrl = relocalizeController ?: exploreCoordinator.latestController()
            val gridTarget = if (ctrl != null) {
                runCatching {
                    ctrl.readGrid { g ->
                        var bestX = Double.NaN
                        var bestY = Double.NaN
                        var bestScore = Double.POSITIVE_INFINITY
                        for (cy in 2 until (g.height - 2)) {
                            for (cx in 2 until (g.width - 2)) {
                                if (g.stateAt(cx, cy) != dev.mibot.core.navigation.mapping.GridCellState.FREE) continue
                                val wx = g.originXM + (cx + 0.5) * g.resolutionM
                                val wy = g.originYM + (cy + 0.5) * g.resolutionM
                                val dScale = kotlin.math.hypot(wx - lx, wy - ly)
                                if (dScale !in 0.85..1.20) continue
                                var clear = true
                                for (dy in -2..2) {
                                    for (dx in -2..2) {
                                        if (g.stateAt(cx + dx, cy + dy) == dev.mibot.core.navigation.mapping.GridCellState.OCCUPIED) {
                                            clear = false
                                            break
                                        }
                                    }
                                    if (!clear) break
                                }
                                if (!clear) continue
                                val dRobot = kotlin.math.hypot(wx - startPose.xM, wy - startPose.yM)
                                val score = dRobot + kotlin.math.abs(dScale - 1.0) * 1.5
                                if (score < bestScore) {
                                    bestScore = score
                                    bestX = wx
                                    bestY = wy
                                }
                            }
                        }
                        if (bestX.isFinite() && bestY.isFinite()) bestX to bestY else null
                    }
                }.getOrNull()
            } else null
            val (tx, ty) = gridTarget ?: run {
                val dx = startPose.xM - lx
                val dy = startPose.yM - ly
                val norm = kotlin.math.hypot(dx, dy).coerceAtLeast(1e-3)
                (lx + dx / norm * 1.0) to (ly + dy / norm * 1.0)
            }
            journal.record("scale", "ApproachStart", state = "landmark=${scaleLandmark.name} target=(%.2f,%.2f)".format(tx, ty))
            if (executeNavGoal(tx, ty)) {
                kotlinx.coroutines.withTimeoutOrNull(40_000L) {
                    gotoCoordinator.status.first {
                        it.phase != dev.mibot.runtime.navigation.GotoPhase.RUNNING &&
                            it.phase != dev.mibot.runtime.navigation.GotoPhase.IDLE
                    }
                }
            }
        }
        // 到位后刷新位姿并原地转向面朝「称」地标
        runCatching { relocalizeNow() }
        val curPose = relocalizedPoseMutable.value ?: exploreLiveMap.value?.pose ?: startPose
        val targetYawDeg = Math.toDegrees(kotlin.math.atan2(ly - curPose.yM, lx - curPose.xM))
        val deltaDeg = ((targetYawDeg - curPose.yawDeg() + 540.0) % 360.0) - 180.0
        if (kotlin.math.abs(deltaDeg) > 12.0) {
            executePersonalityEspGoal("face_scale", "ROT", deltaDeg.toInt().coerceIn(-180, 180))
        }
        journal.record("scale", "ApproachDone", state = "landmark=${scaleLandmark.name} turn=${deltaDeg.toInt()}deg")
    }

    /**
     * Radar-guided micro-escape when wheel-speed fault/suspect triggers.
     * Strictly uses 360° lidar sectors to find an open direction (>400mm) and NEVER blind-backs.
     * After freeing the wheel, normal commanded rotation lets firmware auto-clear the suspicion.
     */
    private suspend fun attemptRadarGuidedWheelEscape(
        suspectMask: Int,
    ): dev.mibot.core.personality.ActionExecutionReport {
        val scan = _lidarScan.value
            ?: runCatching { navClient.fetchLidarScan() }.getOrNull()?.also { _lidarScan.value = it }
            ?: return dev.mibot.core.personality.ActionExecutionReport(
                "wheel_auto_escape",
                false,
                "无有效激光雷达数据，拒绝盲动脱困（mask=$suspectMask）",
            )
        // Candidate headings relative to robot front: 0°, ±45°, ±90°, ±135°, 180° (all verified by lidar).
        val candidatesDeg = listOf(0, 45, -45, 90, -90, 135, -135, 180)
        val validPoints = scan.points.filter { it.rangeMm > 50.0 && it.rangeMm.isFinite() }
        if (validPoints.size < 12) {
            return dev.mibot.core.personality.ActionExecutionReport(
                "wheel_auto_escape",
                false,
                "雷达有效点不足（${validPoints.size}），拒绝盲动脱困",
            )
        }
        fun sectorMinClearanceMm(centerDeg: Int): Double {
            var minMm = Double.POSITIVE_INFINITY
            var count = 0
            for (pt in validPoints) {
                var diff = (pt.angleDeg - centerDeg) % 360.0
                if (diff > 180.0) diff -= 360.0
                if (diff < -180.0) diff += 360.0
                if (kotlin.math.abs(diff) <= 22.0) {
                    count++
                    if (pt.rangeMm < minMm) minMm = pt.rangeMm
                }
            }
            return if (count >= 2 && minMm.isFinite()) minMm else 0.0
        }
        val best = candidatesDeg
            .map { deg -> deg to sectorMinClearanceMm(deg) }
            .maxByOrNull { it.second }
        if (best == null || best.second < 400.0) {
            return dev.mibot.core.personality.ActionExecutionReport(
                "wheel_auto_escape",
                false,
                "四周障碍过近（最大净空 ${best?.second?.toInt() ?: 0}mm < 400mm），暂停脱困等待人工协助",
            )
        }
        val (turnDeg, clearanceMm) = best
        if (turnDeg != 0) {
            val rotReport = executePersonalityEspGoal("wheel_escape_rot($turnDeg)", "ROT", turnDeg, timeoutMs = 10_000L)
            if (!rotReport.success) {
                return dev.mibot.core.personality.ActionExecutionReport(
                    "wheel_auto_escape",
                    false,
                    "脱困转向 ${turnDeg}° 失败：${rotReport.detail}",
                )
            }
        }
        val moveMm = ((clearanceMm - 250.0).toInt()).coerceIn(120, 220)
        val moveReport = executePersonalityEspGoal("wheel_escape_move($moveMm)", "MOVE", moveMm, timeoutMs = 10_000L)
        return dev.mibot.core.personality.ActionExecutionReport(
            "wheel_auto_escape",
            moveReport.success,
            "雷达引导向 ${turnDeg}° 净空(${clearanceMm.toInt()}mm) 脱困移动 ${moveMm}mm：${moveReport.detail}",
        )
    }

    private suspend fun executePersonalityEspGoal(
        label: String,
        verb: String,
        value: Int,
        timeoutMs: Long = 18_000L,
        pwm: Int = 90,
    ): dev.mibot.core.personality.ActionExecutionReport {
        navigationRefusal()?.let { return dev.mibot.core.personality.ActionExecutionReport(label, false, it) }
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val manualCooldownActive = lastManualEstopAtMs > 0L && (nowElapsed - lastManualEstopAtMs) < 15_000L
        if (!manualCooldownActive && world.value.safety.motionStopLatch &&
            esp.state.value.estopLatched != true && espBle.state.value.estopLatched != true
        ) {
            acknowledgeEmergencyNow()
            kotlinx.coroutines.delay(200L)
        }
        var ready = prepareManualMotionAwaitingLinkStop(forVisionNavigation = true)
        if (!ready) {
            kotlinx.coroutines.delay(350L)
            ready = prepareManualMotionAwaitingLinkStop(forVisionNavigation = true)
        }
        if (!ready) {
            return dev.mibot.core.personality.ActionExecutionReport(label, false, "未通过站立安全握手，已拒绝执行")
        }
        val goalId = ((System.nanoTime() and 0x3FFFFFFFL).toInt()).coerceAtLeast(1000)
        val step = when (verb) {
            "MOVE" -> dev.mibot.core.link.EspFiniteGoal.Step.Move(millimetres = value, pwm = pwm.coerceIn(40, 180))
            "ROT" -> dev.mibot.core.link.EspFiniteGoal.Step.Turn(degrees = value)
            else -> return dev.mibot.core.personality.ActionExecutionReport(label, false, "不支持的底盘指令：$verb")
        }
        val cmd = dev.mibot.core.link.EspFiniteGoal.encode(goalId, listOf(step))
            ?: return dev.mibot.core.personality.ActionExecutionReport(label, false, "有限目标参数超出范围：$verb $value")
        personalityMotionActive = true
        lastCommandedMotionAtMs = android.os.SystemClock.elapsedRealtime()
        try {
            val sub = esp.submitFiniteGoal(cmd)
            if (sub.state != dev.mibot.runtime.esp.EspTaskSubmissionState.ACCEPTED) {
                return dev.mibot.core.personality.ActionExecutionReport(label, false, "ESP 拒绝：${sub.reason}")
            }
            val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                lastCommandedMotionAtMs = android.os.SystemClock.elapsedRealtime()
                kotlinx.coroutines.delay(250L)
                val status = esp.readFiniteGoalById(goalId) ?: continue
                if (status.optBoolean("found", false) && status.optString("state") == "FINISHED") {
                    val ok = status.optBoolean("success", false)
                    val reason = status.optString("reason", if (ok) "DONE" else "FAILED")
                    val achieved = status.optDouble("achieved", Double.NaN)
                    val achievedText = if (achieved.isFinite()) " actual=${"%.1f".format(achieved)}" else ""
                    return dev.mibot.core.personality.ActionExecutionReport(label, ok, "$reason$achievedText")
                }
            }
            return dev.mibot.core.personality.ActionExecutionReport(label, false, "ESP 有限目标等待超时")
        } finally {
            personalityMotionActive = false
            lastCommandedMotionAtMs = android.os.SystemClock.elapsedRealtime()
        }
    }

    /** 汇总 360° 激光雷达为 8 方向净空（mm），作为大模型第一主感知信源。 */
    private fun buildLidarSectorSummary(): dev.mibot.core.personality.LidarSectorSummary {
        val scan = _lidarScan.value ?: return dev.mibot.core.personality.LidarSectorSummary(available = false)
        val valid = scan.points.filter { it.rangeMm > 50.0 && it.rangeMm.isFinite() }
        if (valid.isEmpty()) return dev.mibot.core.personality.LidarSectorSummary(available = false)
        val sectorDefs = listOf(
            "front" to 0.0,
            "frontLeft" to 45.0,
            "left" to 90.0,
            "backLeft" to 135.0,
            "back" to 180.0,
            "backRight" to -135.0,
            "right" to -90.0,
            "frontRight" to -45.0,
        )
        val sectors = linkedMapOf<String, Int?>()
        var globalMin = Int.MAX_VALUE
        var closestDir: String? = null
        var openestDist = -1
        var openestDir: String? = null
        val mount = _lidarFrame.value?.mount ?: cachedLidarMount
        for ((name, centerDeg) in sectorDefs) {
            var minMm = Double.POSITIVE_INFINITY
            var count = 0
            for (pt in valid) {
                // 使用固件安装参数把 FM1828 原始角变换到车体坐标系（0°=机头前，+90°=左，±180°=后，-90°=右），解决前后左右颠倒问题
                val bodyDeg = if (mount != null && mount.valid) {
                    mount.yawDeg + mount.directionSign.toDouble() * pt.angleDeg
                } else {
                    pt.angleDeg
                }
                var diff = (bodyDeg - centerDeg) % 360.0
                if (diff > 180.0) diff -= 360.0
                if (diff < -180.0) diff += 360.0
                if (kotlin.math.abs(diff) <= 22.5) {
                    count++
                    if (pt.rangeMm < minMm) minMm = pt.rangeMm
                }
            }
            val valMm = if (count > 0 && minMm.isFinite()) minMm.toInt() else null
            sectors[name] = valMm
            if (valMm != null) {
                if (valMm < globalMin) {
                    globalMin = valMm
                    closestDir = name
                }
                if (valMm > openestDist) {
                    openestDist = valMm
                    openestDir = name
                }
            }
        }
        return dev.mibot.core.personality.LidarSectorSummary(
            available = true,
            validPoints = valid.size,
            minDistanceMm = if (globalMin < Int.MAX_VALUE) globalMin else null,
            closestDirection = closestDir,
            openestDirection = openestDir,
            sectorsMm = sectors,
        )
    }

    /** 汇总当前地图、重定位位姿、已知地标与若干安全可通行自由点，供大模型直接选点导航。 */
    private fun buildMapContextSnapshot(): dev.mibot.core.personality.MapContextSnapshot {
        val meta = activeMapMetaMutable.value
        val savedNames = savedMapsMutable.value.map { it.name }
        val ctrl = relocalizeController ?: exploreCoordinator.latestController()
        val relocPose = relocalizedPoseMutable.value
        val livePose = exploreLiveMap.value?.pose
        val pose = relocPose ?: livePose
        val isReloc = relocPose != null && (relocalizeController?.isRelocalized() == true)
        val landmarks = meta?.landmarks?.map {
            dev.mibot.core.personality.MapLandmarkInfo(
                name = it.name,
                xM = it.xM,
                yM = it.yM,
                category = it.category,
            )
        }.orEmpty()
        val samplePoints = if (ctrl != null) {
            runCatching {
                ctrl.readGrid { g ->
                    fun hasClearance(cx: Int, cy: Int, r: Int): Boolean {
                        if (cx - r < 0 || cy - r < 0 || cx + r >= g.width || cy + r >= g.height) return false
                        if (g.stateAt(cx, cy) != dev.mibot.core.navigation.mapping.GridCellState.FREE) return false
                        for (dy in -r..r) {
                            for (dx in -r..r) {
                                if (g.stateAt(cx + dx, cy + dy) == dev.mibot.core.navigation.mapping.GridCellState.OCCUPIED) {
                                    return false
                                }
                            }
                        }
                        return true
                    }
                    val out = mutableListOf<dev.mibot.core.personality.MapPointInfo>()
                    val minSpacingSq = 0.45 * 0.45
                    fun tryAdd(wx: Double, wy: Double): Boolean {
                        if (pose != null) {
                            val d0x = wx - pose.xM
                            val d0y = wy - pose.yM
                            if (d0x * d0x + d0y * d0y < 0.35 * 0.35) return false
                        }
                        if (out.any { p ->
                                val dx = wx - p.xM
                                val dy = wy - p.yM
                                dx * dx + dy * dy < minSpacingSq
                            }
                        ) return false
                        out += dev.mibot.core.personality.MapPointInfo(wx, wy)
                        return out.size >= 12
                    }
                    // 已重定位时优先从当前位姿做连通域 BFS 采样，确保给大模型的候选点都真实可达（不再只有不可达孤点）
                    if (pose != null && g.resolutionM > 0.0) {
                        val sx = kotlin.math.floor((pose.xM - g.originXM) / g.resolutionM).toInt()
                        val sy = kotlin.math.floor((pose.yM - g.originYM) / g.resolutionM).toInt()
                        if (sx in 0 until g.width && sy in 0 until g.height) {
                            for (clearance in listOf(2, 1)) {
                                val visited = BooleanArray(g.width * g.height)
                                val q = ArrayDeque<Int>()
                                var seedX = sx
                                var seedY = sy
                                // 若当前格紧贴障碍，在附近 3 格内找最近安全起点
                                if (!hasClearance(seedX, seedY, clearance)) {
                                    outer@ for (rad in 1..4) {
                                        for (dy in -rad..rad) {
                                            for (dx in -rad..rad) {
                                                val nx = sx + dx
                                                val ny = sy + dy
                                                if (hasClearance(nx, ny, clearance)) {
                                                    seedX = nx
                                                    seedY = ny
                                                    break@outer
                                                }
                                            }
                                        }
                                    }
                                }
                                if (hasClearance(seedX, seedY, clearance)) {
                                    val startIdx = seedY * g.width + seedX
                                    visited[startIdx] = true
                                    q.addLast(startIdx)
                                    val dirs = intArrayOf(1, 0, -1, 0, 0, 1, 0, -1)
                                    var expanded = 0
                                    while (q.isNotEmpty() && expanded < 20_000) {
                                        val idx = q.removeFirst()
                                        expanded++
                                        val cx = idx % g.width
                                        val cy = idx / g.width
                                        val wx = g.originXM + (cx + 0.5) * g.resolutionM
                                        val wy = g.originYM + (cy + 0.5) * g.resolutionM
                                        if (tryAdd(wx, wy)) return@readGrid out
                                        for (d in 0 until 4) {
                                            val nx = cx + dirs[d * 2]
                                            val ny = cy + dirs[d * 2 + 1]
                                            if (nx !in 1 until (g.width - 1) || ny !in 1 until (g.height - 1)) continue
                                            val nIdx = ny * g.width + nx
                                            if (visited[nIdx]) continue
                                            if (!hasClearance(nx, ny, clearance)) continue
                                            visited[nIdx] = true
                                            q.addLast(nIdx)
                                        }
                                    }
                                }
                                if (out.size >= 6) return@readGrid out
                            }
                        }
                    }
                    // 未重定位或连通域点数不足时，全图细步长兜底采样
                    val margin = 2
                    val step = 4
                    for (cy in margin until (g.height - margin) step step) {
                        for (cx in margin until (g.width - margin) step step) {
                            if (!hasClearance(cx, cy, 2)) continue
                            val wx = g.originXM + (cx + 0.5) * g.resolutionM
                            val wy = g.originYM + (cy + 0.5) * g.resolutionM
                            if (tryAdd(wx, wy)) return@readGrid out
                        }
                    }
                    out
                }
            }.getOrDefault(emptyList())
        } else emptyList()
        return dev.mibot.core.personality.MapContextSnapshot(
            hasActiveMap = meta != null || ctrl != null,
            activeMapName = meta?.name,
            savedMapNames = savedNames,
            relocalized = isReloc,
            poseXM = pose?.xM,
            poseYM = pose?.yM,
            poseYawDeg = pose?.yawDeg(),
            relocalizeStatus = relocalizeStatusMutable.value.takeIf { it.isNotBlank() },
            landmarks = landmarks,
            freeSamplePoints = samplePoints,
        )
    }

    /** 汇总底盘电源、IMU、里程计、急停锁存与人工急停冷却倒计时（方案 A：15 秒冷却，支持 Wi-Fi / BLE 双路兜底）。 */
    private fun buildChassisTelemetrySnapshot(): dev.mibot.core.personality.ChassisTelemetrySnapshot {
        val snap = esp.robotState.value.snapshot
        val power = snap?.power
        val att = snap?.attitude
        val bleRich = espBle.richData.value
        val blePower = bleRich.power
        val bleImu = bleRich.imu
        val odom = odomPose.value
        val espSt = esp.state.value
        val bleSt = espBle.state.value
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val cooldownRemainMs = if (lastManualEstopAtMs > 0L) {
            (15_000L - (nowElapsed - lastManualEstopAtMs)).coerceAtLeast(0L)
        } else 0L
        fun bleNum(obj: org.json.JSONObject?, key: String): Double? =
            obj?.optDouble(key, Double.NaN)?.takeIf { it.isFinite() }
        return dev.mibot.core.personality.ChassisTelemetrySnapshot(
            espConnected = isEspChassisOnline(),
            linkMode = links.view.value.mode,
            batteryVoltageV = power?.voltageV ?: bleNum(blePower, "busV"),
            batteryCurrentA = power?.currentA ?: bleNum(blePower, "currentA"),
            batteryPowerW = power?.powerW ?: bleNum(blePower, "powerW"),
            batterySocPercent = power?.socPercent?.toInt() ?: bleNum(blePower, "socPercent")?.toInt(),
            imuPitchDeg = att?.pitchDeg ?: bleNum(bleImu, "pitchDeg"),
            imuRollDeg = att?.rollDeg ?: bleNum(bleImu, "rollDeg"),
            imuYawDeg = att?.yawDeg ?: bleNum(bleImu, "yawAngleDeg"),
            odomXM = odom?.let { it.xMm / 1000.0 },
            odomYM = odom?.let { it.yMm / 1000.0 },
            odomHeadingDeg = odom?.headingDeg,
            estopLatched = world.value.safety.motionStopLatch || espSt.estopLatched == true || bleSt.estopLatched == true,
            estopReason = espSt.estopReason?.takeIf { it.isNotBlank() && it != "NONE" }
                ?: bleSt.estopReason?.takeIf { it.isNotBlank() && it != "NONE" },
            estopManualCooldownRemainingSec = ((cooldownRemainMs + 999L) / 1000L).toInt(),
            floorModeEnabled = personalityController.floorModeEnabled.value,
        )
    }

    private suspend fun delegateOfflineToLocal17B(
        req: dev.mibot.core.personality.AgentTurnRequest,
    ): dev.mibot.core.personality.AgentTurnDecision? {
        val provider = localProvider ?: run {
            val cached = fallbackLocalBrain ?: dev.mibot.runtime.brain.LocalBrainProvider(getApplication()).also {
                fallbackLocalBrain = it
            }
            val ready = runCatching { cached.probe() }.isSuccess ||
                runCatching {
                    kotlinx.coroutines.withTimeout(25_000L) { ownedBrainService.ensureReady(18311) }
                    cached.probe()
                }.isSuccess
            if (ready) cached else null
        } ?: return null
        val promptInput = req.userMessage?.takeIf { it.isNotBlank() }
            ?: "自主巡视：当前位置=${req.mapContext.poseXM?.let { "(%.1f,%.1f)".format(it, req.mapContext.poseYM ?: 0.0) } ?: "未知"}，最近障碍=${req.lidarSummary.minDistanceMm ?: -1}mm(${req.lidarSummary.closestDirection ?: "未知"})"
        val brainReq = dev.mibot.core.brain.BrainRequest(
            userInput = promptInput.take(240),
            world = world.value,
            recentMemory = req.recalledMemories.take(3).map { it.content.take(96) },
            trigger = if (req.trigger == dev.mibot.core.personality.MindTriggerKind.USER_MESSAGE) "USER" else "AUTONOMOUS",
        )
        val decision = runCatching { provider.nextDecision(brainReq) }.getOrNull() ?: return null
        val actions = buildList {
            when (val act = decision.nextAction) {
                is dev.mibot.core.skills.Skill.Move -> add(dev.mibot.core.personality.AgentAction.MoveCm(act.distanceM * 100.0))
                is dev.mibot.core.skills.Skill.Rotate -> add(dev.mibot.core.personality.AgentAction.TurnDeg(Math.toDegrees(act.angleRad)))
                is dev.mibot.core.skills.Skill.GimbalLook -> add(dev.mibot.core.personality.AgentAction.GimbalYaw(Math.toDegrees(act.yawRad)))
                dev.mibot.core.skills.Skill.GimbalRecenter -> add(dev.mibot.core.personality.AgentAction.GimbalRecenter)
                dev.mibot.core.skills.Skill.GimbalScan -> add(dev.mibot.core.personality.AgentAction.GimbalScan)
                dev.mibot.core.skills.Skill.Stop -> add(dev.mibot.core.personality.AgentAction.StopAll)
                else -> Unit
            }
        }
        val speech = decision.feedback?.text?.takeIf { it.isNotBlank() }
            ?: if (actions.isNotEmpty() && req.trigger == dev.mibot.core.personality.MindTriggerKind.USER_MESSAGE) "好的，我先用本地大脑帮你执行。" else null
        return dev.mibot.core.personality.AgentTurnDecision(
            thought = "断网由本地 1.7B 接管：${decision.intent}",
            speech = speech,
            expression = dev.mibot.core.state.FaceExpression.CLOUD_FALLBACK,
            actions = actions,
            continueAfterActions = false,
            nextWakeSeconds = 120,
        )
    }

    private data class EspImuSample(val pitchDeg: Double?, val rollDeg: Double?, val accelZG: Double?, val gyroMagDps: Double?)

    /** 判断真实 ESP32-S3 底盘是否在线（覆盖 Wi-Fi / BLE / USB 三链路，而非依赖旧的 world.body.bodyConnected）。 */
    private fun isEspChassisOnline(): Boolean {
        val view = links.view.value
        return view.wifiConnected || view.bleConnected || view.active != "NONE" ||
            esp.state.value.connection == "CONNECTED" ||
            espBle.state.value.connection == "CONNECTED" ||
            world.value.body.bodyConnected
    }

    private fun fetchEspImuSnapshot(): EspImuSample? {
        if (!isEspChassisOnline()) return null
        val base = navClient.baseLabel()?.trimEnd('/')
        val httpSample = if (!base.isNullOrBlank()) {
            runCatching {
                val conn = java.net.URL("$base/api/imu").openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 600
                conn.readTimeout = 600
                conn.requestMethod = "GET"
                try {
                    if (conn.responseCode != 200) return@runCatching null
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val json = org.json.JSONObject(body)
                    if (!json.optBoolean("imuValid", false)) return@runCatching null
                    val pitch = json.optDouble("pitchDeg", Double.NaN).takeIf { it.isFinite() }
                    val roll = json.optDouble("rollDeg", Double.NaN).takeIf { it.isFinite() }
                    val accelArr = json.optJSONArray("accelG")
                    val az = if (accelArr != null && accelArr.length() >= 3) accelArr.optDouble(2, Double.NaN).takeIf { it.isFinite() } else null
                    val gyroArr = json.optJSONArray("gyroDps")
                    val gMag = if (gyroArr != null && gyroArr.length() >= 3) {
                        val gx = gyroArr.optDouble(0, 0.0)
                        val gy = gyroArr.optDouble(1, 0.0)
                        val gz = gyroArr.optDouble(2, 0.0)
                        kotlin.math.sqrt(gx * gx + gy * gy + gz * gz).takeIf { it.isFinite() }
                    } else null
                    EspImuSample(pitch, roll, az, gMag)
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        } else null
        if (httpSample != null) return httpSample
        val bleImu = espBle.richData.value.imu ?: return null
        val pitch = bleImu.optDouble("pitchDeg", Double.NaN).takeIf { it.isFinite() }
        val roll = bleImu.optDouble("rollDeg", Double.NaN).takeIf { it.isFinite() }
        if (pitch == null && roll == null) return null
        return EspImuSample(pitch, roll, null, null)
    }

    fun submitConsole(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed == "停" || trimmed == "停止" || trimmed.equals("stop", ignoreCase = true) ||
            trimmed.contains("急停") || trimmed.contains("紧急停止")
        ) {
            if (trimmed.contains("急停") || trimmed.contains("紧急停止")) emergencyStop() else stop()
            return true
        }
        if (personalityController.enabled.value && inForeground && trimmed.length <= 240) {
            return personalityController.onUserMessage(trimmed)
        }
        val gate = dev.mibot.core.control.ConsoleRequestGate.evaluate(text, world.value, localWanted || brainMode.value != BrainMode.LOCAL,
            semanticClientReady(), brainConnecting.value, inForeground)
        when (gate) {
            dev.mibot.core.control.ConsoleRequestGate.Result.ALLOW -> runtime.submit(text)
            dev.mibot.core.control.ConsoleRequestGate.Result.STOP -> { if (text.contains("急停") || text.contains("紧急停止")) emergencyStop() else stop() }
            else -> {
                notice.value = when (gate) {
                    dev.mibot.core.control.ConsoleRequestGate.Result.PREPARING -> "本地服务正在准备；请稍候或取消，不会切成 Mock 执行。"
                    dev.mibot.core.control.ConsoleRequestGate.Result.LOCAL_UNAVAILABLE -> "本地 Brain 尚未就绪；请重试或显式切换 Mock 演示。"
                    dev.mibot.core.control.ConsoleRequestGate.Result.BUSY -> "当前请求仍在执行；请先取消，再发送新的请求。"
                    dev.mibot.core.control.ConsoleRequestGate.Result.TOO_LONG -> "请求上限为240字。"
                    dev.mibot.core.control.ConsoleRequestGate.Result.BACKGROUND -> "App 当前在后台，请返回前台后重试。"
                    else -> "请输入请求。"
                }
                return false
            }
        }
        return true
    }
    fun setCameraEnabled(enabled: Boolean, owner: androidx.lifecycle.LifecycleOwner) {
        cameraRequested.value = enabled
        consolePreferences.edit().putBoolean("cameraEnabled", enabled).apply()
        if (enabled) startPerception(owner) else {
            perception.stop()
            runtimeCameraOwner?.setCameraForeground(false)
        }
    }
    fun startPerception(owner: androidx.lifecycle.LifecycleOwner) {
        if (cameraRequested.value && inForeground) {
            promoteRemoteCameraIfReady()
            perception.start(runtimeCameraOwner ?: owner)
        }
    }

    /** Remote camera switching stays isolated from motion and uses the existing CameraX session. */
    fun switchRemoteCamera(onResult: (Boolean, String) -> Unit) {
        perception.switchCamera(onResult)
    }
    fun cameraPreview(): dev.mibot.runtime.perception.CameraPreviewStore.Snapshot {
        val permission = androidx.core.content.ContextCompat.checkSelfPermission(getApplication(),
            android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val camera = world.value.perception
        // Camera belongs to the already-promoted foreground service, not the lockscreen.
        val cameraServiceActive = runtimeCameraOwner?.cameraForeground == true
        return perception.remotePreview.snapshot(android.os.SystemClock.elapsedRealtime(), permission,
            cameraRequested.value, inForeground || cameraServiceActive, camera.cameraRunning, camera.cameraHealthy, camera.error,
            source = if (perception.cameraFacing.value == "back") "CAMERAX_BACK" else "CAMERAX_FRONT")
    }
    /**
     * Wire real-link STOP acknowledgements into `world.safety.stopConfirmed` (2A).
     *
     * A real body's `stop()` cannot confirm itself, so without this every manual gesture was refused
     * after the first STOP until the process was killed. Each collector only reacts to a real ACK
     * edge, and [confirmPendingStopAck] re-checks the epoch against the Runtime.
     */
    private fun installStopAckConfirmation() {
        viewModelScope.launch {
            world.state.map { it.safety.motionEpoch to it.safety.motionStopLatch }
                .distinctUntilChanged()
                .collect { (epoch, latched) -> if (latched) pendingStopEpoch = epoch }
        }
        viewModelScope.launch {
            esp.state.map { it.stopAck in CONFIRMED_STOP_ACKS }
                .distinctUntilChanged()
                .collect { if (it) confirmPendingStopAck() }
        }
        viewModelScope.launch {
            espBle.state.map { it.stopResult == "ACK_ACCEPTED" }
                .distinctUntilChanged()
                .collect { if (it) confirmPendingStopAck() }
        }
        viewModelScope.launch {
            usbEsp.state.map { it.connection == "CONNECTED" && it.stopAck }
                .distinctUntilChanged()
                .collect { if (it) confirmPendingStopAck() }
        }
    }

    private fun confirmPendingStopAck() {
        val epoch = pendingStopEpoch
        val safety = world.value.safety
        if (epoch <= 0 || epoch != safety.motionEpoch || safety.stopConfirmed) return
        runtime.confirmExternalStop(epoch)
    }

    // ------------------------------------------------------------------ motion STOP latch cause + auto STOP

    /**
     * Attribute the Runtime's STOP latch exactly once, on the edge where it is raised.
     *
     * The Runtime sets the latch for every STOP (operator, background, reconnect default). This
     * collector records **why** it stands so the automatic handshake can tell a safe default stop
     * from an interruption that happened while the chassis was live. It never clears the latch and
     * never touches [SafetyInfo.stopConfirmed].
     */
    private fun installMotionStopCauseTracking() {
        viewModelScope.launch {
            var wasLatched = world.value.safety.motionStopLatch
            world.state
                .map { it.safety.motionStopLatch to it.safety.motionEpoch }
                .distinctUntilChanged()
                .collect { (latched, _) ->
                    if (!latched) {
                        pendingUserStopLatch = false
                        wasLatched = false
                        if (world.value.safety.motionStopLatchCause != MotionStopLatchCause.NONE) {
                            world.update { it.copy(safety = it.safety.copy(motionStopLatchCause = MotionStopLatchCause.NONE)) }
                        }
                        return@collect
                    }
                    if (wasLatched) return@collect
                    wasLatched = true
                    val userStop = pendingUserStopLatch
                    pendingUserStopLatch = false
                    val cause = MotionStopLatchRules.attribute(
                        latchRaised = true,
                        userStop = userStop,
                        lastActiveMotionBootId = world.value.safety.lastActiveMotionBootId,
                    )
                    val snapshot = captureFirmwareSnapshot(android.os.SystemClock.elapsedRealtime())
                    world.update { it.copy(safety = it.safety.copy(
                        motionStopLatchCause = cause,
                        firmwareMotionSnapshot = snapshot,
                    )) }
                    android.util.Log.i("MiBotPad",
                        "MOTION_STOP_LATCH_CAUSE=$cause userStop=$userStop boot=${currentFirmwareBootId()}")
                }
        }
    }

    /** The firmware boot the App is currently talking to, preferring the active motion link. */
    private fun currentFirmwareBootId(): Long {
        val active = links.view.value.active
        val wifi = esp.state.value
        val ble = espBle.state.value
        val usb = usbEsp.state.value
        return when {
            active == "USB" && usb.connection == "CONNECTED" && usb.boot > 0 -> usb.boot
            active == "WIFI" && wifi.connection == "CONNECTED" && wifi.boot > 0 -> wifi.boot
            active == "BLE" && ble.connection == "CONNECTED" && ble.boot > 0 -> ble.boot
            wifi.connection == "CONNECTED" && wifi.boot > 0 -> wifi.boot
            ble.connection == "CONNECTED" && ble.boot > 0 -> ble.boot
            usb.connection == "CONNECTED" && usb.boot > 0 -> usb.boot
            // A dropped link keeps its last boot; that is still the boot the motion was authorised in.
            wifi.boot > 0 -> wifi.boot
            ble.boot > 0 -> ble.boot
            else -> 0L
        }
    }

    /**
     * Record the firmware boot in which a motion was just authorised, so a later latch can tell
     * "interrupted while live in this boot" from "nothing was moving". Called only after the gate
     * authorizes the gesture; never from a request that merely queued.
     */
    private fun noteMotionDispatched() {
        val boot = currentFirmwareBootId()
        if (boot > 0 && world.value.safety.lastActiveMotionBootId != boot) {
            world.update { it.copy(safety = it.safety.copy(lastActiveMotionBootId = boot)) }
        }
    }

    /**
     * The one firmware standstill snapshot the automatic handshake may read.
     *
     * Wi-Fi STATUS is preferred because it is the only link that reports measured cps; BLE STATUS
     * has no speed field, so its snapshot is never `stationary` and the handshake fails closed
     * there. USB is only used in `USB_ONLY`, whose stop channel is the USB RPC.
     */
    private fun captureFirmwareSnapshot(now: Long): MotionStopFirmwareSnapshot? {
        val mode = links.view.value.mode
        val usb = usbEsp.state.value
        if (mode == "USB_ONLY") {
            if (usb.connection != "CONNECTED" || usb.boot <= 0 || usb.receivedAtMs <= 0) return null
            val status = usb.status ?: return null
            return MotionStopFirmwareSnapshotRules.fromStatus(
                firmwareBootId = usb.boot, armed = usb.armed, owner = usb.owner,
                pwm = jsonIntList(status.optJSONArray("pwm")),
                measuredCps = jsonDoubleList(status.optJSONArray("measuredCps")),
                estopLatched = status.optJSONObject("estop")?.let { it.optBoolean("latched") },
                statusElapsedMs = usb.receivedAtMs, observedAtElapsedMs = now,
            )
        }
        val wifi = esp.state.value
        if (wifi.connection == "CONNECTED" && wifi.boot > 0 && wifi.receivedAt > 0) {
            return MotionStopFirmwareSnapshotRules.fromStatus(
                firmwareBootId = wifi.boot, armed = wifi.armed, owner = wifi.owner,
                pwm = wifi.pwm, measuredCps = wifi.measuredCps,
                estopLatched = wifi.estopLatched,
                statusElapsedMs = wifi.receivedAt, observedAtElapsedMs = now,
            )
        }
        val ble = espBle.state.value
        val telemetry = ble.telemetry ?: return null
        if (ble.connection != "CONNECTED" || ble.boot <= 0 || ble.receivedAt <= 0) return null
        return MotionStopFirmwareSnapshotRules.fromStatus(
            firmwareBootId = ble.boot, armed = ble.armed, owner = ble.owner,
            pwm = telemetry.pwm, measuredCps = emptyList(),
            estopLatched = ble.estopLatched,
            statusElapsedMs = ble.receivedAt, observedAtElapsedMs = now,
        )
    }

    private fun jsonIntList(array: org.json.JSONArray?): List<Int> =
        if (array == null || array.length() != 4) emptyList() else (0 until 4).map { array.optInt(it, 0) }

    private fun jsonDoubleList(array: org.json.JSONArray?): List<Double> =
        if (array == null || array.length() != 4) emptyList() else (0 until 4).map { array.optDouble(it, Double.NaN) }

    /** Everything the manual-motion gate reads, sampled once so the decision never mixes eras. */
    private data class ManualMotionGate(
        val nowElapsedMs: Long,
        val mode: String,
        val stopConfirmed: Boolean,
        val latched: Boolean,
        val cause: MotionStopLatchCause,
        val lastActiveMotionBootId: Long?,
        val snapshot: MotionStopFirmwareSnapshot?,
        val wifiConnected: Boolean,
        val wifiProof: StopProof,
        val bleConnected: Boolean,
        val bleProof: StopProof,
        val usbConnected: Boolean,
        val usbStopReady: Boolean,
        val authorized: Boolean,
    ) {
        fun links(): List<LinkStopGate> = buildList {
            if (wifiConnected) add(LinkStopGate("WIFI", true, wifiProof is StopProof.Proven,
                (wifiProof as? StopProof.Unproven)?.reason))
            if (bleConnected) add(LinkStopGate("BLE", true, bleProof is StopProof.Proven,
                (bleProof as? StopProof.Unproven)?.reason))
            if (mode == "USB_ONLY") add(LinkStopGate("USB", usbConnected, usbStopReady,
                if (usbStopReady) null else "USB_STOP_UNCONFIRMED"))
        }
        fun unprovenConnectedLinks(): List<String> =
            links().filter { it.connected && !it.proven }.map { it.link }
        fun details(): List<String> = links().map { gate ->
            val label = when (gate.link) { "WIFI" -> "WiFi"; "BLE" -> "BLE"; else -> "USB" }
            when {
                !gate.connected -> "$label 未连接"
                gate.proven -> "$label 已确认停止"
                else -> "$label ${gate.unprovenReason ?: "未确认"}"
            }
        }
    }

    /**
     * The BLE freshness window comes from [ManualMotionBleFreshness]; the generation/receipt/latch
     * rules stay in `SafetyStopProof.prove`. Never a second, looser copy of them.
     */
    private fun evaluateManualMotionGate(now: Long): ManualMotionGate {
        val w = world.value
        val wifi = esp.state.value
        val ble = espBle.state.value
        val wifiProof = SafetyStopProof.prove(SessionStopEvidence(
            linkGeneration = wifi.linkGeneration,
            stopGeneration = wifi.stopGeneration,
            ackGeneration = wifi.stopAckGeneration,
            stopAck = wifi.stopAck,
            latched = wifi.estopLatched,
            stopCounter = wifi.stopCounter,
            fresh = wifi.connection == "CONNECTED" && !wifi.fault &&
                maxOf(wifi.lastRobotAtMs, wifi.receivedAt) > 0 &&
                now - maxOf(wifi.lastRobotAtMs, wifi.receivedAt) in 0..500,
        ))
        val bleProof = SafetyStopProof.prove(SessionStopEvidence(
            linkGeneration = ble.linkGeneration,
            stopGeneration = ble.stopGeneration,
            ackGeneration = ble.stopAckGeneration,
            stopAck = ble.stopResult,
            latched = ble.estopLatched,
            stopCounter = ble.telemetry?.stopCounter,
            fresh = ManualMotionBleFreshness.isFresh(
                ble.connection, ble.fresh, ble.telemetry?.fault, ble.receivedAt, now,
            ),
        ))
        val mode = links.view.value.mode
        val usbStatus = usbEsp.state.value
        val usbStopReady = usbStatus.connection == "CONNECTED" && usbStatus.enabled &&
            !usbStatus.fault && usbStatus.receivedAtMs > 0 &&
            now - usbStatus.receivedAtMs in 0..2_000 &&
            ManualStopReadiness.usbConfirmed(usbStatus.stopAck)
        val authorized = ManualStopReadiness.authorized(
            mode,
            wifiConnected = wifi.connection == "CONNECTED", wifiReady = wifiProof is StopProof.Proven,
            bleConnected = ble.connection == "CONNECTED", bleReady = bleProof is StopProof.Proven,
            usbReady = usbStopReady,
        )
        return ManualMotionGate(
            nowElapsedMs = now, mode = mode, stopConfirmed = w.safety.stopConfirmed,
            latched = w.safety.motionStopLatch,
            cause = w.safety.motionStopLatchCause,
            lastActiveMotionBootId = w.safety.lastActiveMotionBootId,
            snapshot = captureFirmwareSnapshot(now),
            wifiConnected = wifi.connection == "CONNECTED", wifiProof = wifiProof,
            bleConnected = ble.connection == "CONNECTED", bleProof = bleProof,
            usbConnected = usbStatus.connection == "CONNECTED", usbStopReady = usbStopReady,
            authorized = authorized,
        )
    }

    private sealed interface ManualMotionAdmission {
        data object Ready : ManualMotionAdmission
        data object Cancelled : ManualMotionAdmission
        data class NeedAutoStop(val gate: ManualMotionGate) : ManualMotionAdmission
        data class Refused(val code: String, val detail: String, val gate: ManualMotionGate) : ManualMotionAdmission
    }

    /**
     * The admission decision in the order the verdict fixed: hard external preconditions first, then
     * the per-link stop gate, then the strictly-classified automatic stop condition. A refusal never
     * authorizes and never sends ESTOP.
     */
    private fun manualMotionAdmission(
        forVisionNavigation: Boolean,
        now: Long = android.os.SystemClock.elapsedRealtime(),
    ): ManualMotionAdmission {
        // Manual input first cancels autonomous motion and issues STOP. Do not race its in-flight
        // STOP against a new DRIVE in the same touch.
        if (!forVisionNavigation) {
            val cancelledVision = visionNavigation.cancelForManualTakeover()
            val cancelledExplore = exploreCoordinator.cancelForManualTakeover()
            val cancelledGoto = gotoCoordinator.cancelForManualTakeover()
            if (cancelledVision || cancelledExplore || cancelledGoto) {
                notice.value = when {
                    cancelledExplore -> "已取消探索，ESP 确认停止后即可手动接管"
                    cancelledGoto -> "已取消目标执行，ESP 确认停止后即可手动接管"
                    else -> "已取消自主导航，ESP 确认停止后即可手动接管"
                }
                return ManualMotionAdmission.Cancelled
            }
        }
        val w = world.value
        if (!w.safety.motionStopLatch) return ManualMotionAdmission.Ready
        val gate = evaluateManualMotionGate(now)
        val stoppedEmergency = w.system.runtimeState == SystemState.EMERGENCY &&
            w.body.motionState == dev.mibot.core.state.BodyState.STOPPED
        if (!inForeground) return ManualMotionAdmission.Refused("NOT_FOREGROUND", "", gate)
        if (w.system.runtimeState !in setOf(SystemState.READY, SystemState.CHARGING) && !stoppedEmergency) {
            return ManualMotionAdmission.Refused("RUNTIME_NOT_READY", "state=${w.system.runtimeState}", gate)
        }
        if (gate.authorized && gate.stopConfirmed) return ManualMotionAdmission.Ready
        if (gate.authorized) {
            // Every link proved its own STOP but the Runtime never saw the acknowledgement.
            return ManualMotionAdmission.Refused("STOP_NOT_CONFIRMED", "epoch=${w.safety.motionEpoch}", gate)
        }
        val verdict = MotionStopAutoStop.canAutoStopHandshake(
            cause = gate.cause,
            lastActiveMotionBootId = gate.lastActiveMotionBootId,
            snapshot = gate.snapshot,
            links = gate.links(),
            nowElapsedMs = now,
        )
        return when (verdict) {
            AutoStopVerdict.Allowed -> ManualMotionAdmission.NeedAutoStop(gate)
            is AutoStopVerdict.Refused ->
                ManualMotionAdmission.Refused("AUTO_STOP_REFUSED:${verdict.code}", verdict.detail, gate)
        }
    }

    private fun recordManualMotionRefusal(admission: ManualMotionAdmission, source: String) {
        if (admission !is ManualMotionAdmission.Refused) return
        val links = admission.gate.details()
        _motionRefusal.value = MotionRefusalText.of(admission.code, admission.gate.cause, admission.detail, links)
        android.util.Log.i("MiBotPad", "PRESS_REFUSED source=$source code=${admission.code}" +
            " cause=${admission.gate.cause} mode=${admission.gate.mode}" +
            " stopConfirmed=${admission.gate.stopConfirmed} wifi=${admission.gate.wifiProof}" +
            " ble=${admission.gate.bleProof} usbStopReady=${admission.gate.usbStopReady}" +
            " links=$links detail=${admission.detail}")
    }

    /**
     * One bounded automatic STOP handshake. Each unproven link is stopped on **its own** channel
     * (Wi-Fi: HTTP `/api/stop`; BLE: its W1 command lane; USB: only in `USB_ONLY`). It is never an
     * ESTOP, never a Wi-Fi W1 STOP frame, and never retried: a non-acknowledged STOP fails closed
     * and leaves the latch standing.
     *
     * WO-Q3: an ACK is not the end. A transport can acknowledge the STOP before its next STATUS
     * carries the new `stopCounter` (Wi-Fi HTTP 200 only flips `stopAck`; BLE publishes
     * `ACK_ACCEPTED` and re-reads STATUS a few tens of ms later). The handshake therefore returns
     * true only after every link it stopped reports a counter above its pre-STOP value; otherwise it
     * fails closed with `StopHandshakeSettlement.REASON_NOT_SETTLED` and never hands a start path a
     * stale baseline.
     */
    private suspend fun runAutomaticStopHandshake(): Boolean = autoStopHandshakeMutex.withLock {
        settledStopCounterForStart = null
        // A previous handshake may have been acknowledged while its counters were still
        // outstanding: finish that settlement first, so a quick retry cannot reuse the stale value.
        if (!awaitStopCounterSettlement()) {
            autoStopRefusalCode = dev.mibot.core.link.StopHandshakeSettlement.REASON_NOT_SETTLED
            android.util.Log.i("MiBotPad",
                "AUTO_STOP_NOT_SETTLED pending=$pendingStopSettleBaselines")
            return@withLock false
        }
        autoStopRefusalCode = null
        val gate = evaluateManualMotionGate(android.os.SystemClock.elapsedRealtime())
        if (gate.authorized && gate.stopConfirmed) {
            settleStopCounterForStart()
            return@withLock true
        }
        val verdict = MotionStopAutoStop.canAutoStopHandshake(
            cause = gate.cause,
            lastActiveMotionBootId = gate.lastActiveMotionBootId,
            snapshot = gate.snapshot,
            links = gate.links(),
            nowElapsedMs = gate.nowElapsedMs,
        )
        val refusal = verdict as? AutoStopVerdict.Refused
        if (refusal != null) {
            android.util.Log.i("MiBotPad", "AUTO_STOP_SKIPPED code=${refusal.code} cause=${gate.cause}")
            autoStopRefusalCode = "AUTO_STOP_REFUSED:${refusal.code}"
            return@withLock false
        }
        val targets = gate.unprovenConnectedLinks()
        // The Runtime latched this epoch; the acknowledgement we are about to await belongs to it.
        if (world.value.safety.motionStopLatch && pendingStopEpoch <= 0L) {
            pendingStopEpoch = world.value.safety.motionEpoch
        }
        // WO-Q3: record each stopped link's counter *before* sending, so settlement can prove the
        // STOP really reached the firmware counter rather than only the transport receipt.
        pendingStopSettleBoot = links.navigationTaskStatus().boot
        pendingStopSettleBaselines = stopCounterBaselines(targets)
        // Parallel: each channel is requested once, then the loop waits for all of them.
        if ("WIFI" in targets) esp.requestHttpStop(dev.mibot.runtime.esp.StopCallerTag.TRANSPORT_TIMEOUT, command = "STOP", detail = "AUTO_STOP_HANDSHAKE")
        if ("BLE" in targets) espBle.stop(dev.mibot.runtime.esp.StopCallerTag.TRANSPORT_TIMEOUT, "AUTO_STOP_HANDSHAKE")
        if ("USB" in targets && gate.mode == "USB_ONLY") usbEsp.stop(dev.mibot.runtime.esp.StopCallerTag.TRANSPORT_TIMEOUT, "AUTO_STOP_HANDSHAKE")
        android.util.Log.i("MiBotPad",
            "AUTO_STOP_TX targets=$targets mode=${gate.mode} cause=${gate.cause} links=${gate.details()}" +
                " baselines=$pendingStopSettleBaselines")
        var acknowledged: ManualMotionGate? = null
        val deadline = android.os.SystemClock.elapsedRealtime() + MotionStopAutoStop.HAND_SHAKE_TIMEOUT_MS
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(20L)
            confirmPendingStopAck()
            val after = evaluateManualMotionGate(android.os.SystemClock.elapsedRealtime())
            if (after.authorized && after.stopConfirmed) {
                acknowledged = after
                break
            }
        }
        confirmPendingStopAck()
        val final = acknowledged ?: evaluateManualMotionGate(android.os.SystemClock.elapsedRealtime())
        world.update { it.copy(safety = it.safety.copy(firmwareMotionSnapshot = final.snapshot)) }
        if (!(final.authorized && final.stopConfirmed)) {
            android.util.Log.i("MiBotPad", "AUTO_STOP_TIMEOUT links=${final.details()}" +
                " authorized=${final.authorized} stopConfirmed=${final.stopConfirmed}")
            autoStopRefusalCode = "AUTO_STOP_FAILED"
            return@withLock false
        }
        android.util.Log.i("MiBotPad", "AUTO_STOP_ACK links=${final.details()}")
        if (!awaitStopCounterSettlement()) {
            autoStopRefusalCode = dev.mibot.core.link.StopHandshakeSettlement.REASON_NOT_SETTLED
            android.util.Log.i("MiBotPad", "AUTO_STOP_NOT_SETTLED links=${final.details()} " +
                "pending=$pendingStopSettleBaselines")
            return@withLock false
        }
        settleStopCounterForStart()
        true
    }

    /** WO-Q3: the network links carry a counter that lags their STOP receipt; USB has no such pair. */
    private fun stopCounterBaselines(targets: List<String>): Map<String, Long?> = buildMap {
        if ("WIFI" in targets) put("WIFI", esp.state.value.stopCounter)
        if ("BLE" in targets) put("BLE", espBle.state.value.telemetry?.stopCounter)
    }

    private fun currentStopCounters(): Map<String, Long?> = mapOf(
        "WIFI" to esp.state.value.stopCounter,
        "BLE" to espBle.state.value.telemetry?.stopCounter,
    )

    /**
     * WO-Q3: bounded (500 ms) wait until every stopped link reports a counter above its pre-STOP
     * value. The Wi-Fi route only flips `stopAck`, so one read-only `/api/status` is requested as
     * soon as its receipt lands (launched, never awaited here, so the budget stays a real bound);
     * BLE refreshes its own STATUS right after its ACK.
     */
    private suspend fun awaitStopCounterSettlement(): Boolean {
        val pending = pendingStopSettleBaselines ?: return true
        // The ESP restarted: the old boot's counters are gone, so the outstanding baselines can no
        // longer be compared and do not block a start on the new boot (the new epoch's counters are
        // sampled by the caller instead).
        val currentBoot = links.navigationTaskStatus().boot
        if (pendingStopSettleBoot != null && currentBoot != null &&
            currentBoot != pendingStopSettleBoot) {
            pendingStopSettleBaselines = null
            pendingStopSettleBoot = null
            return true
        }
        // A link that went away during a previous attempt can never refresh its counter. The STOP
        // that matters is the one on the surviving link, so only connected targets stay required.
        // (A start on a link-less chassis is refused separately by the link gate.)
        val required = pending.filterKeys { link ->
            when (link) {
                "WIFI" -> esp.state.value.connection == "CONNECTED"
                "BLE" -> espBle.state.value.connection == "CONNECTED"
                else -> false
            }
        }
        if (required.isEmpty()) {
            pendingStopSettleBaselines = null
            pendingStopSettleBoot = null
            return true
        }
        if (required.size != pending.size) pendingStopSettleBaselines = required
        val deadline = android.os.SystemClock.elapsedRealtime() +
            dev.mibot.core.link.StopHandshakeSettlement.SETTLE_TIMEOUT_MS
        var requestedWifiRefresh = false
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            confirmPendingStopAck()
            if (!requestedWifiRefresh && "WIFI" in required &&
                esp.state.value.stopAck in CONFIRMED_STOP_ACKS) {
                requestedWifiRefresh = true
                viewModelScope.launch { runCatching { esp.refreshStatusAfterStop() } }
            }
            if (dev.mibot.core.link.StopHandshakeSettlement.allAdvanced(
                    required, currentStopCounters())) {
                pendingStopSettleBaselines = null
                pendingStopSettleBoot = null
                return true
            }
            delay(20L)
        }
        return false
    }

    /** WO-Q3: the cross-link monotonic value is the only baseline a start path may use. */
    private fun settleStopCounterForStart() {
        settledStopCounterForStart = links.navigationTaskStatus().stopCounter
    }

    /** Fire-and-forget handshake for the non-suspend pad entry; the next press reuses its receipt. */
    private fun startAutomaticStopHandshake() {
        if (autoStopHandshakeJob?.isActive == true) return
        autoStopHandshakeJob = viewModelScope.launch {
            val ok = runAutomaticStopHandshake()
            val gate = evaluateManualMotionGate(android.os.SystemClock.elapsedRealtime())
            if (ok && gate.authorized && gate.stopConfirmed) {
                _motionRefusal.value = null
            } else {
                _motionRefusal.value = MotionRefusalText.of(
                    "AUTO_STOP_FAILED", gate.cause, "", gate.details())
            }
        }
    }

    /** A real ESTOP/CLEARSTOP also proves standstill; it is not permission to move. */
    private fun wifiStandstillConfirmed(): Boolean {
        val s = esp.state.value
        return s.connection == "CONNECTED" && !s.armed && s.pwm == listOf(0, 0, 0, 0)
    }

    private fun bleStandstillConfirmed(): Boolean {
        val s = espBle.state.value
        val telemetry = s.telemetry ?: return false
        return s.connection == "CONNECTED" && !telemetry.armed && telemetry.pwm == listOf(0, 0, 0, 0)
    }

    fun stop() {
        // Each stage is isolated: a failing navigation/perception stop must never skip the
        // physical STOP that follows. The STOP semantics themselves are unchanged.
        runCatching { visionNavigation.stop(dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
        // The exploration round is cancelled with the same isolation: its pending ESP goal is
        // closed by the coordinator's own tagged STOP (EXPLORE_CANCEL), never replayed.
        runCatching { exploreCoordinator.stop() }
        // The fixed-goal (selected point / home) chain uses the same cancel path.
        runCatching { gotoCoordinator.stop() }
        // Cancel the press first: the coordinator's renewal loop must not outlive the STOP, or it would
        // keep renewing a lease the operator just revoked.
        runCatching { links.cancelAll("stop", dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
        // 云台是独立硬件，STOP 必须同时覆盖它：只停底盘而不停云台等于漏掉一个仍在动作的物理自由度。
        // 未连接时不下发，也不把状态推成 ERROR。
        runCatching { stopGimbalOnStop() }
        runCatching { personalityController.onStop() }
        abortSplitCard(); cardTtsQueue.stopAll()
        if (!world.value.safety.motionStopLatch) pendingUserStopLatch = true
        runtime.stop(); pendingStopEpoch = world.value.safety.motionEpoch; cancelSpeechInput()
        if (!world.value.safety.motionStopLatch) pendingUserStopLatch = false
    }
    /** Authorize only this new local gesture, leaving the Brain's STOP latch intact. */
    private fun authorizeManualGesture(): Boolean {
        manualStopFence.authorize(world.value.safety.motionEpoch)
        noteMotionDispatched()
        _motionRefusal.value = null
        return true
    }

    /** Authorize only this new local gesture, leaving the Brain's STOP latch intact. */
    fun prepareManualMotion(forVisionNavigation: Boolean = false): Boolean =
        when (val admission = manualMotionAdmission(forVisionNavigation)) {
            ManualMotionAdmission.Ready -> authorizeManualGesture()
            ManualMotionAdmission.Cancelled -> false
            is ManualMotionAdmission.NeedAutoStop -> {
                // The pad and console entries are not suspend functions; start the same bounded
                // handshake in the background and refuse this press. Its STOP receipt authorizes
                // the next press without an operator detour through the red button.
                _motionRefusal.value = MotionRefusalText.of(
                    "AUTO_STOP_IN_PROGRESS", admission.gate.cause, "", admission.gate.details())
                startAutomaticStopHandshake()
                false
            }
            is ManualMotionAdmission.Refused -> {
                recordManualMotionRefusal(admission, "pad")
                false
            }
        }

    /**
     * Suspend entry for the start paths (explore / vision) that can wait for the bounded automatic
     * STOP handshake (its ACK window plus the WO-Q3 counter-settlement window). It uses the same admission decision as [prepareManualMotion]; the only
     * difference is that an auto-eligible latch is compensated and re-evaluated in place instead of
     * returning false to the caller.
     */
    suspend fun prepareManualMotionAwaitingLinkStop(forVisionNavigation: Boolean = false): Boolean =
        when (val admission = manualMotionAdmission(forVisionNavigation)) {
            ManualMotionAdmission.Ready -> {
                // WO-Q3: if an earlier handshake was acknowledged but its counters never settled, a
                // start in this admission would still sample that stale value. Finish the settlement
                // (bounded) or refuse; never authorize on an outstanding STOP.
                if (!awaitStopCounterSettlement()) {
                    autoStopRefusalCode = dev.mibot.core.link.StopHandshakeSettlement.REASON_NOT_SETTLED
                    android.util.Log.i("MiBotPad",
                        "AUTO_STOP_NOT_SETTLED_AT_START pending=$pendingStopSettleBaselines")
                    false
                } else {
                    // No STOP is owed now, so the cross-link monotonic counter is already final;
                    // hand it to the explore start as the settled baseline.
                    settleStopCounterForStart()
                    autoStopRefusalCode = null
                    authorizeManualGesture()
                }
            }
            ManualMotionAdmission.Cancelled -> {
                autoStopRefusalCode = null
                false
            }
            is ManualMotionAdmission.NeedAutoStop -> {
                _motionRefusal.value = MotionRefusalText.of(
                    "AUTO_STOP_IN_PROGRESS", admission.gate.cause, "", admission.gate.details())
                val ok = runAutomaticStopHandshake()
                val gate = evaluateManualMotionGate(android.os.SystemClock.elapsedRealtime())
                if (ok && gate.authorized && gate.stopConfirmed) {
                    android.util.Log.i("MiBotPad", "AUTO_STOP_READY cause=${gate.cause} links=${gate.details()}")
                    authorizeManualGesture()
                } else {
                    val code = autoStopRefusalCode ?: "AUTO_STOP_FAILED"
                    _motionRefusal.value = MotionRefusalText.of(
                        code, gate.cause, "", gate.details())
                    android.util.Log.i("MiBotPad",
                        "AUTO_STOP_FAILED code=$code cause=${gate.cause} links=${gate.details()}")
                    false
                }
            }
            is ManualMotionAdmission.Refused -> {
                autoStopRefusalCode = admission.code
                recordManualMotionRefusal(admission, "start")
                false
            }
        }
    fun emergencyStop() {
        lastManualEstopAtMs = android.os.SystemClock.elapsedRealtime()
        // The emergency path must deliver every cut even if one stage throws; the latch/STOP
        // semantics are unchanged, only the exception isolation is new.
        runCatching { visionNavigation.stop(dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
        runCatching { exploreCoordinator.stop() }
        runCatching { gotoCoordinator.stop() }
        runCatching { links.cancelAll("emergency stop", dev.mibot.runtime.esp.StopCallerTag.USER_STOP_BTN) }
        runCatching { stopGimbalOnStop() }
        runCatching { personalityController.onStop() }
        abortSplitCard(); cardTtsQueue.stopAll()
        if (!world.value.safety.motionStopLatch) pendingUserStopLatch = true
        runCatching { runtime.stop(emergency = true) }
        if (!world.value.safety.motionStopLatch) pendingUserStopLatch = false
        pendingStopEpoch = world.value.safety.motionEpoch
        cancelSpeechInput()
    }
    private fun cancelSpeechInput() {
        runCatching { speechInput.cancel() }.onFailure { journal.record("voice", "AsrCancelFailed", error = it.message) }
    }
    fun acknowledgeEmergency() { viewModelScope.launch { acknowledgeEmergencyNow() } }

    /**
     * Explicit operator acknowledgment. It goes through the runtime/body interface; a real chassis
     * that cannot release its latch from the phone reports failure and the emergency stays standing.
     *
     * D041: the body call must not gate the per-link CLEARSTOP, and a body that fails (every real
     * chassis) must not leave the Runtime's EMERGENCY standing when a link has already proven the
     * latch is gone. Each connected link is released independently; one failure cannot block another.
     */
    private suspend fun acknowledgeEmergencyNow(): Boolean = coroutineScope {
        val emergencyEpoch = world.value.safety.motionEpoch
        // Body failure (all real chassis) is isolated: it must not short-circuit the links that can
        // actually release the firmware latch.
        val bodyAcknowledged = runCatching { runtime.acknowledgeEmergency() }.getOrDefault(false)
        runCatching { motors.acknowledgeEmergency() }
        // The Runtime latch and the firmware latch are separate. Clearing only the former would leave
        // the board refusing ARM/DRIVE with ESTOP_LATCHED; this is the explicit release, and it never
        // ARM's or resumes the motion that was cut.
        // Each transport releases only when the latch it last reported is actually set. A refused
        // release is reported, not treated as success: the firmware answer (NO_LATCH) and a stale
        // UI latch used to look identical from here.
        //
        // Wi-Fi: main's Boolean is the expected-latched gate. A LATCH_ refusal queues no frame, so it
        // is not awaited; a release that did queue is bounded to 2.5 s for STOPCLEARED / NO_LATCH.
        val wifiConnected = esp.state.value.connection == "CONNECTED"
        val bleConnected = espBle.state.value.connection == "CONNECTED"
        val wifiHwLatched = wifiConnected && esp.state.value.estopLatched == true
        val bleHwLatched = bleConnected && espBle.state.value.estopLatched == true
        val anyHwLatched = wifiHwLatched || bleHwLatched

        val wifiClearJob = if (wifiHwLatched) async {
            runCatching {
                if (esp.clearEmergencyStop(expectedLatched = true)) {
                    withTimeoutOrNull(2_500L) {
                        esp.state.map { it.estopClearResult }.first { it in LATCH_CLEAR_REPLIES }
                    }
                } else null
            }.getOrNull()
        } else null
        // USB keeps the original fire-and-forget path; it has no awaited release verdict.
        runCatching { usbEsp.clearEmergencyStop() }
        // BLE: clearEmergencyStopAwait carries the same expected-latched gate and waits for the
        // firmware's own conclusion. It never ARM's or resumes.
        val bleClearJob = if (bleHwLatched) async {
            runCatching { espBle.clearEmergencyStopAwait(expectedLatched = true) }.getOrNull()
        } else null
        val wifiClear = wifiClearJob?.await()
        val bleClear = bleClearJob?.await()
        val wifiClearRefused = wifiHwLatched &&
            esp.state.value.estopClearResult.startsWith("LATCH_")
        val bleClearRefused = bleHwLatched &&
            espBle.state.value.estopClearResult.startsWith("LATCH_")
        // A real link proves the firmware latch is gone only with a clear reply AND standstill
        // telemetry. Acknowledging the emergency is never an ARM or a resume.
        val linkCleared = (wifiClear?.takeIf { it in LATCH_CLEAR_REPLIES } != null && wifiStandstillConfirmed()) ||
            (bleClear?.takeIf { it in LATCH_CLEAR_REPLIES } != null && bleStandstillConfirmed())
        // 若硬件底盘本身未处于急停锁存（例如仅是软件侧 stop_all / STOP 触发的 motionStopLatch），
        // 不应误报 LATCH_STATE_MISMATCH，直接清除软件锁存并放行 manualStopFence。
        val hwConfirmedUnlatched = !anyHwLatched || linkCleared ||
            (esp.state.value.estopLatched != true && espBle.state.value.estopLatched != true)
        val swLatchWasStanding = world.value.safety.motionStopLatch ||
            world.value.system.runtimeState == SystemState.EMERGENCY
        val emergencyCleared = hwConfirmedUnlatched && world.value.system.runtimeState == SystemState.EMERGENCY &&
            runtime.confirmExternalEmergencyClear(emergencyEpoch)
        val softwareLatchCleared = hwConfirmedUnlatched && world.value.safety.motionStopLatch
        if (hwConfirmedUnlatched && (linkCleared || swLatchWasStanding || bodyAcknowledged)) {
            world.update {
                it.copy(
                    safety = it.safety.copy(
                        motionStopLatch = false,
                        motionStopLatchCause = dev.mibot.core.state.MotionStopLatchCause.NONE,
                        lastDenial = null,
                    ),
                )
            }
            manualStopFence.authorize(world.value.safety.motionEpoch)
            _motionRefusal.value = null
            notice.value = ""
        }
        val acknowledged = bodyAcknowledged || emergencyCleared || linkCleared || softwareLatchCleared || !anyHwLatched
        if (!acknowledged) {
            val reason = when {
                wifiClearRefused -> esp.state.value.estopClearResult
                bleClearRefused -> espBle.state.value.estopClearResult
                else -> ""
            }
            notice.value = if (reason.isBlank()) "急停复位未获底盘确认；仍处于急停状态"
            else "急停复位未执行：$reason；锁存状态未确认"
        }
        acknowledged
    }
    fun enableMockMotion(enabled: Boolean) {
        if (!enabled) stop()
        world.update { it.copy(living = it.living.copy(mockMotionEnabled = enabled)) }
        journal.record("living", "MockMotionOptIn", state = "SIMULATED enabled=$enabled")
    }
    fun listen() {
        speechOutput.stop(); runtime.listening()
        speechInput.start(onText = { if (!submit(it)) runtime.endListening() }, onError = { notice.value = it; runtime.endListening() }, onSpeaking = { runtime.listening(it) })
    }
    fun foreground(active: Boolean) {
        // Losing the foreground ends any press: the intent is not allowed to outlive the gesture.
        if (!active) {
            links.cancelAll("background", dev.mibot.runtime.esp.StopCallerTag.APP_LIFECYCLE_PAUSE)
            abortSplitCard()
        }
        if (BuildConfig.CONSOLE_ONLY) {
            if (active) {
                remoteVideo.start()
                remoteVideo.setViewerForeground(true)
            } else {
                // Release a manual gesture while keeping the viewer's video request.
                remoteVideo.releaseRemoteDrive()
                remoteVideo.setViewerForeground(false)
            }
        }
        inForeground = active
        if (!active) cancelProviderProbe()
        runtime.setForeground(active)
        if (!active) {
            if (links.view.value.mode == "USB_ONLY") usbEsp.release(dev.mibot.runtime.esp.StopCallerTag.APP_LIFECYCLE_PAUSE) else motors.disconnectForBackground()
            cancelSpeechInput(); if (!keepRemoteCameraAlive()) perception.stop()
        }
        else {
            mobileFallback.start()
            usb.refresh()
            usbEsp.start()
            // D041: every authorised link is restored on its own, so one transport failing to come
            // back can no longer leave the other one down. The order of the two calls is irrelevant
            // and neither result gates the other.
            val restorable = dev.mibot.core.link.LinkConnectionPolicy.restorableOnForeground(listOf(
                dev.mibot.core.link.LinkAuthorization(dev.mibot.core.link.LinkId.WIFI, esp.restoreAuthorized()),
                dev.mibot.core.link.LinkAuthorization(dev.mibot.core.link.LinkId.BLE, espBle.restoreAuthorized(),
                    restoreSuppressed = espBle.restoreIsSuppressed()),
            ))
            if (dev.mibot.core.link.LinkId.WIFI in restorable) esp.restoreConnection()
            if (esp.savedToken().isNotBlank()) esp.discover()
            if (dev.mibot.core.link.LinkId.BLE in restorable) espBle.restoreAuthorizedConnection()
            if (brainMode.value == BrainMode.LOCAL && localWanted && !localEnabled.value && !brainConnecting.value) enableLocal(true)
        }
    }

    /** Approval authority exists only while the real app is foregrounded. */
    fun isForegroundForPairingApproval(): Boolean = inForeground
    fun enableLocal(enabled: Boolean, port: Int = 18311) {
        stop()
        brainMode.value = BrainMode.LOCAL
        configState.apply(mapOf(SettingsCatalog.KEY_INFERENCE_MODE to BrainMode.LOCAL.name))
        enableLocalRuntime(enabled, port)
    }

    private fun enableLocalRuntime(enabled: Boolean, port: Int = 18311) {
        routeObserver?.cancel(); callObserver?.cancel()
        localWanted = enabled
        localRequested.value = enabled
        brainPreferences.edit().putBoolean("enabled", enabled).apply()
        val token = ++providerGeneration
        val epoch = world.value.safety.motionEpoch
        if (!enabled) {
            localEnabled.value = false; localProvider = null; runtime.router.local = MockBrainProvider()
            world.update { it.copy(brain = BrainInfo()) }
            notice.value = "已切换 Mock 演示；没有真实模型参与。"
            return
        }
        brainConnecting.value = true
        providerProbe = viewModelScope.launch {
            localEnabled.value = false; runtime.router.local = MockBrainProvider()
            world.update { it.copy(brain = BrainInfo(status = BrainStatus.UNAVAILABLE, provider = "local-llama")) }
            notice.value = "正在检查并恢复本地产品服务；不恢复旧请求或动作。"
            try { runCatching {
                ownedBrainService.ensureReady(port)
                LocalBrainProvider(getApplication(), port).also { it.probe() }
            }.onSuccess { provider ->
                if (token != providerGeneration || epoch != world.value.safety.motionEpoch) return@onSuccess
                val model = provider.modelName.orEmpty()
                localProvider = provider; runtime.router.local = provider; localEnabled.value = true
                world.update { it.copy(brain = BrainInfo(provider = provider.name, modelName = model)) }
                notice.value = "产品协议客户端已连接：$model；服务资产资格与真机产品验收以3B证据为准。"
                journal.record("brain", "LocalProviderEnabled", state = model)
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                if (token == providerGeneration && epoch == world.value.safety.motionEpoch) {
                world.update { it.copy(brain = BrainInfo(status = BrainStatus.UNAVAILABLE, provider = "local-llama")) }
                notice.value = "本地服务不可用：${error.message}；请重试或显式切换 Mock 演示。"
                journal.record("brain", "LocalProbeFailed", error = error.javaClass.simpleName)
            } }
            } finally { if (token == providerGeneration) brainConnecting.value = false }
        }
    }
    fun exportLogs(): File {
        val file = File(getApplication<Application>().filesDir, "mibot-events.jsonl")
        file.writeText(dev.mibot.runtime.diagnostics.diagnosticEventLog(journal.events.value))
        notice.value = "日志已导出：${file.name}（App 私有目录，可用 ADB run-as 读取）"
        return file
    }
    /**
     * 最近一轮探索的飞行记录（ROUND_START / STEP_PLAN / STEP_RESULT / ROUND_END 逐行 JSON）。
     * 返回文件绝对路径；还没有记录时返回空串并把原因写进 notice。
     */
    fun exportLatestExploreTrace(): String {
        val file = runCatching { exploreTraceSink.latestFile() }.getOrNull()
        return if (file == null) {
            notice.value = "还没有探索记录：先开始一轮探索，结束后再导出"
            ""
        } else {
            notice.value = "探索记录已导出：${file.name}（App 私有目录，可用 ADB run-as 读取）"
            file.absolutePath
        }
    }
    /** No preferences, token, session ticket, user utterance or model reply is exported. */
    fun exportDiagnostics(): File {
        val state = world.value
        val link = esp.state.value
        val now = android.os.SystemClock.elapsedRealtime()
        val fresh = link.receivedAt > 0 && now - link.receivedAt in 0..dev.mibot.core.body.EspLinkPolicy.TELEMETRY_MS
        val report = JSONObject().put("schema", 1).put("capturedAtElapsedMs", now)
            .put("appVersion", BuildConfig.VERSION_NAME).put("buildSourceSha", BuildConfig.BUILD_SOURCE_SHA)
            .put("runtime", state.system.runtimeState.name).put("bodyType", state.body.bodyType.name)
            .put("physicalMotionEnabled", false).put("brainProvider", state.brain.provider)
            .put("brainStatus", state.brain.status.name).put("model", dev.mibot.runtime.diagnostics.diagnosticText(state.brain.modelName ?: "UNKNOWN"))
            .put("serviceLastProbe", brainServiceState.value.state.name).put("localClientEnabled", localEnabled.value).put("localRequested", localRequested.value)
            .put("brainPreparing", brainConnecting.value).put("serviceAttempt", brainServiceState.value.attempt)
            .put("serviceErrorCode", brainServiceState.value.errorCode ?: JSONObject.NULL).put("cameraRequested", cameraRequested.value)
            .put("brainMode", brainMode.value.name).put("cloudConfigured", cloudConfigured.value).put("cloudSelectedModel", cloudModel.value)
            .put("cloudCallsSinceConfiguration", cloudCallState.value.calls).put("cloudOutcome", cloudCallState.value.outcome)
            .put("cloudLatencyMs", cloudCallState.value.latencyMs ?: JSONObject.NULL).put("cloudTotalTokens", cloudCallState.value.totalTokens ?: JSONObject.NULL)
            .put("cloudActualProvider", cloudRouteState.value.provider).put("cloudActualModel", cloudRouteState.value.model ?: JSONObject.NULL)
            .put("cloudFallbackReason", cloudRouteState.value.fallbackReason ?: JSONObject.NULL).put("cloudActualCost", "UNKNOWN")
            .put("cameraRunning", state.perception.cameraRunning).put("cameraHealthy", state.perception.cameraHealthy ?: JSONObject.NULL)
            .put("cameraFrameAgeMs", state.perception.lastFrameAtMs?.let { now - it } ?: JSONObject.NULL)
            .put("phoneBatteryPercent", state.phone.batteryPercent ?: JSONObject.NULL)
            .put("espConnection", link.connection).put("espFresh", fresh)
            .put("espFirmware", dev.mibot.runtime.diagnostics.diagnosticText(link.firmware)).put("espBoot", if (fresh) link.boot else JSONObject.NULL)
            .put("espOwner", if (fresh) link.owner else "UNKNOWN").put("espStopAck", link.stopAck)
            .put("espStatusResult", link.statusResult).put("espAckRoundTripMs", link.roundTripMs ?: JSONObject.NULL)
            .put("espReconnectAttempts", link.reconnectAttempts).put("espAutoReconnect", esp.autoReconnectEnabled())
            .put("espError", link.error).put("usbStatus", usb.state.value.status.name)
            .put("bleDirect", "NOT_CONFIGURED").put("deviceAcceptance", "PENDING")
        val file = File(getApplication<Application>().filesDir, "control-center-diagnostics.json")
        file.writeText(report.toString(2))
        notice.value = "脱敏诊断已导出：${file.name}（App 私有目录，ADB export 可读取）"
        return file
    }
    // host.close() comes first, ahead of the motion release: it stops the socket accepting new
    // commands, so nothing remote can take a press in the window between the release and teardown.
    // links.cancelAll stays unconditional, so a remote press can never block the release.
    /** 关闭链唯一入口的幂等闸：重启跳板先调一次，Service 销毁触发的 [onCleared] 再调时为空操作。 */
    private val resourcesClosed = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun closeResourcesOnce() {
        if (!resourcesClosed.compareAndSet(false, true)) return
        runCatching { ambientEnvMonitor.stop() }; runCatching { weixinClawBot.close() }; runCatching { arthurVoice.close() }; runCatching { remoteOta.close() }; runCatching { personalityController.close() }; exploreCoordinator.close(); gotoCoordinator.close(); visionNavigation.close(); remoteVideo.stop(); cloudGateway.close(); mobileFallback.close(); host.close(); cancelProviderProbe(); scaleDebugReceiver?.close(); scaleDebugReceiver = null; links.cancelAll("viewmodel cleared", dev.mibot.runtime.esp.StopCallerTag.APP_LIFECYCLE_PAUSE); usbEsp.close(); espBle.close(); gimbal.close(); living.close(); runtime.close(); esp.close(); motors.closeForBackground(); usb.close(); usbAdapter.close(); telemetry.close(); cancelSpeechInput(); cardSpeechPumpJob?.cancel(); cardTtsQueue.stopAll(); cancelledCardSpeechIds.clear(); speechOutput.close(); perception.close()
    }

    private suspend fun handleWechatRemoteCommand(
        cmd: dev.mibot.core.personality.WechatRemoteCommand,
        quiet: Boolean,
    ) {
        when (cmd) {
            dev.mibot.core.personality.WechatRemoteCommand.Help -> {
                weixinClawBot.sendProactiveMessage(
                    text = dev.mibot.core.personality.WechatCommandRouter.helpMenu(),
                    priority = "urgent",
                    isDirectReply = true,
                )
            }
            dev.mibot.core.personality.WechatRemoteCommand.Status -> {
                val w = world.value
                val pSnap = personalityController.personalityState.value
                val sSnap = personalityController.skillState.value
                val bat = w.phone.batteryPercent?.let { "${it}%" } ?: "未知"
                val chargeStr = if (w.phone.charging == true) "充电中" else "未充电"
                val esp = if (isEspChassisOnline()) "在线" else "离线"
                val mapName = activeMapMetaMutable.value?.name ?: "无"
                val objCount = personalityController.mindLoop.semanticObjectMap.activeEntries(System.currentTimeMillis(), 40).size
                val sentry = if (personalityController.mindLoop.isDormSentryEnabled()) "布防中" else "未开启"
                val pendingMsg = pSnap.relayMessages.count { !it.delivered }
                val rmNames = pSnap.knownPeople.map { it.name }.ifEmpty { listOf("暂未录入") }.joinToString("、")
                val weight = scaleStore.recentWeightTrendSummary(3)?.let { "\n• 体重：$it" } ?: ""
                val msg = buildString {
                    appendLine("📊 阿瑟实时状态")
                    appendLine("• 米 9：电量 $bat（$chargeStr）")
                    appendLine("• 底盘 ESP32：$esp｜看门哨兵：$sentry")
                    appendLine("• 地图：$mapName（已标物品 $objCount 件）")
                    appendLine("• 认识舍友：$rmNames｜未读留言：$pendingMsg 条")
                    append("• 自创资产：${sSnap.customExpressions.size} 表情 / ${sSnap.customShows.size} 小剧场$weight")
                }
                weixinClawBot.sendProactiveMessage(text = msg, priority = "urgent", isDirectReply = true)
            }
            is dev.mibot.core.personality.WechatRemoteCommand.SayAloud -> {
                if (quiet && !cmd.urgent) {
                    weixinClawBot.sendProactiveMessage(
                        text = "🌙 当前是晚间勿扰时段，如需强制发声请用 `/say! ${cmd.text}`。",
                        priority = "urgent",
                        isDirectReply = true,
                    )
                    return
                }
                arthurSpeakingNow = true
                try {
                    speechOutput.speak(cmd.text, whisper = quiet && !cmd.urgent)
                } finally {
                    arthurSpeakingNow = false
                    arthurVoice.noteBotFinishedSpeaking()
                }
                weixinClawBot.sendProactiveMessage(
                    text = "📢 已在宿舍替你喊话：「${cmd.text}」",
                    priority = "urgent",
                    isDirectReply = true,
                )
            }
            is dev.mibot.core.personality.WechatRemoteCommand.SetSentry -> {
                personalityController.mindLoop.setDormSentryExternal(cmd.enabled)
                weixinClawBot.sendProactiveMessage(
                    text = if (cmd.enabled) "🛡️ 宿舍看门哨兵已布防（已录入舍友放行，陌生人抓拍告警）。" else "✅ 宿舍看门哨兵已撤防。",
                    priority = "urgent",
                    isDirectReply = true,
                )
            }
            dev.mibot.core.personality.WechatRemoteCommand.ListMessages -> {
                val list = personalityController.personalityStore.markAllRelayMessagesDelivered(System.currentTimeMillis())
                val reply = if (list.isEmpty()) {
                    "📭 暂时没有舍友给你的新留言。"
                } else {
                    "📨 舍友托阿瑟转告你的留言：\n" + list.joinToString("\n") { "• ${it.fromPerson}：${it.content}" }
                }
                weixinClawBot.sendProactiveMessage(text = reply, priority = "urgent", isDirectReply = true)
            }
            is dev.mibot.core.personality.WechatRemoteCommand.FindObject -> {
                val nowMs = System.currentTimeMillis()
                val semMap = personalityController.mindLoop.semanticObjectMap
                val found = semMap.describeObjectLocation(cmd.query, nowMs)
                if (found == null) {
                    weixinClawBot.sendProactiveMessage(
                        text = "🔍 地图里暂时没找到「${cmd.query}」的记录，发 `/patrol` 我去宿舍巡一圈帮你找！",
                        priority = "urgent",
                        isDirectReply = true,
                    )
                } else {
                    // 若云台在线，根据物品坐标与当前机器人位姿计算偏航角并转头朝向该物品拍一张实景确认
                    val matchEntry = semMap.activeEntries(nowMs, 40).firstOrNull {
                        it.label.contains(cmd.query, ignoreCase = true) || cmd.query.contains(it.label, ignoreCase = true)
                    }
                    if (matchEntry != null && gimbalReady) {
                        val pose = world.value.body.pose
                        val dx = matchEntry.xM - pose.xM
                        val dy = matchEntry.yM - pose.yM
                        if (dx * dx + dy * dy > 0.04) {
                            val targetWorldRad = kotlin.math.atan2(dy, dx)
                            var relDeg = Math.toDegrees(targetWorldRad - pose.headingRad)
                            while (relDeg > 180.0) relDeg -= 360.0
                            while (relDeg < -180.0) relDeg += 360.0
                            val clampedTarget = relDeg.coerceIn(-80.0, 80.0)
                            val delta = clampedTarget - gimbalYaw.estimatedYawDeg
                            if (kotlin.math.abs(delta) >= 5.0) {
                                runCatching {
                                    gimbalTurns.turn(delta, gimbalChannelPreference.value)
                                    _gimbalYawDeg.value = gimbalYaw.estimatedYawDeg
                                }
                            }
                        }
                    }
                    weixinClawBot.sendProactiveMessage(text = "🔍 $found 正在转头帮你拍一张确认…", priority = "urgent", isDirectReply = true)
                    personalityController.onWechatUserMessage(
                        "主人发了 /find ${cmd.query}，我已面向该方向，请用前置摄像头拍一张现场照发给主人确认「${cmd.query}」是否还在那里。",
                        null,
                    ) { replySpeech ->
                        viewModelScope.launch {
                            weixinClawBot.sendProactiveMessage(text = replySpeech, priority = "urgent", isDirectReply = true)
                        }
                    }
                }
            }
            dev.mibot.core.personality.WechatRemoteCommand.Who -> {
                personalityController.onWechatUserMessage(
                    "主人通过微信发了 /who，请立刻用前置摄像头拍一张宿舍照片并比对已建档舍友参考照，告诉主人现在宿舍里谁在、谁不在，并把照片发给主人。",
                    null,
                ) { replySpeech ->
                    viewModelScope.launch {
                        weixinClawBot.sendProactiveMessage(text = replySpeech, priority = "urgent", isDirectReply = true)
                    }
                }
            }
            dev.mibot.core.personality.WechatRemoteCommand.ListPeople -> {
                val people = personalityController.personalityState.value.knownPeople
                val reply = if (people.isEmpty()) {
                    "👥 暂未建档任何舍友。你可以当面对阿瑟说「认识一下新舍友老王」，或直接微信发舍友照片配文「这是我舍友老王」。"
                } else {
                    "👥 已建档宿舍成员（${people.size}人）：\n" + people.joinToString("\n") { p ->
                        val vTag = if (p.voiceEnrolled) "声纹✓" else "声纹✗"
                        val pTag = if (p.photoEnrolled) "人脸✓" else "人脸✗"
                        val desk = p.deskLandmark?.let { "｜工位:$it" } ?: ""
                        "• ${p.name}（$vTag $pTag｜熟络度 ${"%.0f".format(p.affinity * 100)}%$desk）"
                    }
                }
                weixinClawBot.sendProactiveMessage(text = reply, priority = "urgent", isDirectReply = true)
            }
            dev.mibot.core.personality.WechatRemoteCommand.ListFaces -> {
                val s = personalityController.skillState.value
                val exprs = s.customExpressions.joinToString("、") { it.name }.ifBlank { "暂无" }
                val shows = s.customShows.joinToString("、") { it.name }.ifBlank { "暂无" }
                val msg = "🎨 自创表情（${s.customExpressions.size}个）：$exprs\n🎭 三联小剧场（${s.customShows.size}个）：$shows\n发送 `/play 剧场名` 可远程让阿瑟在宿舍表演！"
                weixinClawBot.sendProactiveMessage(text = msg, priority = "urgent", isDirectReply = true)
            }
            dev.mibot.core.personality.WechatRemoteCommand.ListRules -> {
                val rules = personalityController.personalityState.value.userRules
                val msg = if (rules.isEmpty()) {
                    "📜 还没有写入主人硬规矩，直接对阿瑟说“以后十点半后别出声”就能记住。"
                } else {
                    "📜 主人硬规矩（${rules.size}条）：\n" + rules.mapIndexed { idx, r -> "${idx + 1}. ${r.rule}" }.joinToString("\n")
                }
                weixinClawBot.sendProactiveMessage(text = msg, priority = "urgent", isDirectReply = true)
            }
            is dev.mibot.core.personality.WechatRemoteCommand.PlayShow -> {
                val matched = personalityController.skillEngine.snapshot().customShows.firstOrNull {
                    it.name.contains(cmd.query, ignoreCase = true) || it.id.equals(cmd.query, ignoreCase = true)
                }
                if (matched != null) {
                    personalityController.onUserMessage("表演${matched.name}", speakerIdentity = "owner")
                    weixinClawBot.sendProactiveMessage(text = "🎭 正在宿舍表演小剧场「${matched.name}」！", priority = "urgent", isDirectReply = true)
                } else {
                    weixinClawBot.sendProactiveMessage(text = "未找到名为「${cmd.query}」的小剧场，发 `/faces` 查看全部小剧场列表。", priority = "urgent", isDirectReply = true)
                }
            }
            is dev.mibot.core.personality.WechatRemoteCommand.Look -> {
                val camPrompt = when (cmd.camera) {
                    dev.mibot.core.personality.CameraChoice.BACK -> "主人通过微信发了 /look back，请立刻用后置摄像头拍一张发给主人并一句话描述看到什么。"
                    dev.mibot.core.personality.CameraChoice.BOTH -> "主人通过微信发了 /look both，请立刻用前后双摄拍照发给主人并一句话描述。"
                    else -> "主人通过微信发了 /look，请立刻用前置摄像头拍一张宿舍现场照发给主人并一句话描述看到什么。"
                }
                personalityController.onWechatUserMessage(camPrompt, null) { replySpeech ->
                    viewModelScope.launch {
                        weixinClawBot.sendProactiveMessage(text = replySpeech, priority = "urgent", isDirectReply = true)
                    }
                }
            }
            dev.mibot.core.personality.WechatRemoteCommand.Patrol -> {
                weixinClawBot.sendProactiveMessage(
                    text = "🚀 收到！阿瑟这就开始多点巡检宿舍，巡完发图文简报给你。",
                    priority = "urgent",
                    isDirectReply = true,
                )
                personalityController.onUserMessage("巡检一下宿舍", speakerIdentity = "owner")
            }
        }
    }

    private suspend fun fetchLightweightWeather(city: String?): dev.mibot.core.personality.ActionExecutionReport =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val loc = city?.trim()?.takeIf { it.isNotBlank() }?.let { java.net.URLEncoder.encode(it, "UTF-8") } ?: ""
                val url = "https://wttr.in/$loc?format=3&lang=zh-cn"
                val cli = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val req = okhttp3.Request.Builder().url(url).header("User-Agent", "curl/8.0").get().build()
                val text = cli.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) throw IllegalStateException("HTTP_${res.code}")
                    res.body?.string()?.trim().orEmpty()
                }
                if (text.isBlank()) throw IllegalStateException("EMPTY_WEATHER")
                dev.mibot.core.personality.ActionExecutionReport("get_weather", true, text.take(160))
            }.getOrElse { e ->
                dev.mibot.core.personality.ActionExecutionReport("get_weather", false, "天气查询失败: ${e.message?.take(60)}")
            }
        }

    /** 只读查询宿主机伴侣服务状态（按用户配置的 Tailscale/局域网主机地址探测）。 */
    private suspend fun queryX15PcStatus(): dev.mibot.core.personality.ActionExecutionReport =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val host = tailscaleConfig().host.trim()
            if (host.isBlank()) {
                return@withContext dev.mibot.core.personality.ActionExecutionReport(
                    "query_pc_status", false, "尚未配置宿主机伴侣地址"
                )
            }
            val cli = okhttp3.OkHttpClient.Builder()
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val url = if (host.startsWith("http")) host else "http://$host/api/status"
            val res = runCatching {
                val req = okhttp3.Request.Builder().url(url).get().build()
                cli.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) null else r.body?.string()?.trim()?.take(220)
                }
            }.getOrNull()
            if (!res.isNullOrBlank()) {
                return@withContext dev.mibot.core.personality.ActionExecutionReport("query_pc_status", true, "宿主机在线: $res")
            }
            dev.mibot.core.personality.ActionExecutionReport("query_pc_status", false, "未能连上宿主机（可能已休眠或不在同一网络）")
        }

    /** 多地标一键宿舍巡检：依次去最多 3 个地标拍前置现场图，汇总成图文简报发到主人微信。 */
    private suspend fun executeMultiLandmarkDormPatrol(sendWechatReport: Boolean): dev.mibot.core.personality.ActionExecutionReport {
        val landmarks = activeMapMetaMutable.value?.landmarks.orEmpty().take(3)
        val visitedNames = mutableListOf<String>()
        val photos = mutableListOf<ByteArray>()
        if (landmarks.isEmpty()) {
            val frame = runCatching { captureOnDemandCameraFrames(dev.mibot.core.personality.CameraChoice.FRONT) }.getOrNull()
            frame?.frontJpegBase64?.let { b64 ->
                runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()?.let { photos += it }
            }
            visitedNames += "当前位置"
        } else {
            for (lm in landmarks) {
                val ok = executeLandmarkGoal(lm, pwmOverride = dev.mibot.core.personality.MotionSpeed.NORMAL.pwm)
                if (ok) {
                    kotlinx.coroutines.withTimeoutOrNull(45_000L) {
                        gotoCoordinator.status.first {
                            it.phase != dev.mibot.runtime.navigation.GotoPhase.RUNNING &&
                                it.phase != dev.mibot.runtime.navigation.GotoPhase.IDLE
                        }
                    }
                }
                val frame = runCatching { captureOnDemandCameraFrames(dev.mibot.core.personality.CameraChoice.FRONT) }.getOrNull()
                frame?.frontJpegBase64?.let { b64 ->
                    runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()?.let { photos += it }
                }
                visitedNames += lm.name
            }
        }
        val summary = "📋 阿瑟宿舍巡检简报：已巡视 ${visitedNames.joinToString(" → ")}，共抓拍 ${photos.size} 张现场照。"
        if (sendWechatReport) {
            weixinClawBot.sendProactiveMessage(text = summary, jpegBytesList = photos.take(2), priority = "urgent")
        }
        return dev.mibot.core.personality.ActionExecutionReport("run_dorm_patrol", true, summary)
    }

    override fun onCleared() { closeResourcesOnce(); super.onCleared() }


    private companion object {
        /** Firmware replies that prove the e-stop latch is no longer set. */
        val LATCH_CLEAR_REPLIES = setOf("STOPCLEARED", "NO_LATCH")
        /** Wi-Fi STOP acknowledgements that may confirm the Runtime's stop once the epoch matches. */
        val CONFIRMED_STOP_ACKS = setOf("ESP_ACK_STOP", "HTTP_ACK_STOP", "ESP_ACK_ESTOP")
        /** Explore scan-matching switch; persisted so the choice survives an App restart. */
        const val KEY_EXPLORE_SCAN_MATCHING = "exploreScanMatching"
    }
}
