package dev.mibot.core.state

enum class Direction { LEFT, CENTER, RIGHT }
data class BoundingBox(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init { require(listOf(left, top, right, bottom).all { it.isFinite() && it in 0.0..1.0 } && left < right && top < bottom) }
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    val area get() = (right - left) * (bottom - top)
    val direction get() = when { centerX < .4 -> Direction.LEFT; centerX > .6 -> Direction.RIGHT; else -> Direction.CENTER }
}
data class DetectedObject(val className: String, val confidence: Double, val boundingBox: BoundingBox,
    val id: String? = null, val firstSeenAtMs: Long? = null, val lastSeenAtMs: Long? = null) {
    init { require(className.isNotBlank() && className.length <= 80 && confidence.isFinite() && confidence in 0.0..1.0) }
    val position get() = boundingBox.direction
}
/** Monotonic capture time, not inference completion time; source is a provider label, not identity. */
data class PerceptionObservation(val frameId: Long, val capturedAtMs: Long, val detections: List<DetectedObject>,
    val latencyMs: Long, val source: String, val brightness: Double? = null, val motion: Double? = null) {
    init {
        require(frameId >= 0 && capturedAtMs >= 0 && latencyMs >= 0 && detections.size <= 32)
        require(source.isNotBlank() && source.length <= 160)
        require(listOfNotNull(brightness, motion).all { it.isFinite() && it in 0.0..1.0 })
    }
}
enum class AttentionType { NONE, PERSON, OBJECT, SOUND, DIRECTION, TASK_TARGET }
data class AttentionInfo(val type: AttentionType = AttentionType.NONE, val targetId: String? = null,
    val direction: Direction = Direction.CENTER, val strength: Double = 0.0, val reason: String = "IDLE",
    val sinceMs: Long = 0, val lastUpdatedMs: Long = 0, val gazeX: Double = 0.0, val gazeY: Double = 0.0)
data class PetState(val energy: Double = .8, val curiosity: Double = .55, val socialNeed: Double = .35,
    val arousal: Double = .25, val confidence: Double = .6, val boredom: Double = .2)
data class PersonalityProfile(val curiosityRate: Double = .008, val socialRate: Double = .004,
    val attentionHoldMs: Long = 900, val searchMs: Long = 2800,
    val name: String = "friendly-curious", val boredomRate: Double = .006,
    val activityCooldownMs: Long = 15_000, val minimumDwellMs: Long = 1500,
    val activityBudgetMs: Long = 5000, val budgetWindowMs: Long = 60_000) {
    init {
        require(listOf(curiosityRate, socialRate, boredomRate).all { it.isFinite() && it in 0.0..1.0 })
        require(attentionHoldMs in 0..10_000 && searchMs in 100..10_000 && activityCooldownMs >= 1000 &&
            minimumDwellMs in 100..10_000 && activityBudgetMs in 100..budgetWindowMs && budgetWindowMs >= 10_000)
    }
    companion object { val CALM = PersonalityProfile(curiosityRate = .002, socialRate = .002, boredomRate = .002, name = "calm", activityCooldownMs = 30_000) }
}
enum class BehaviorKind { IDLE, OBSERVE, ATTEND, LOOK_AROUND, TRACK_PERSON, SEARCH, INSPECT_OBJECT, REST,
    EXPLORE_MOCK, APPROACH_MOCK, BACK_AWAY_MOCK, USER_TASK, PAUSED, SAFETY }
data class BehaviorInfo(val kind: BehaviorKind = BehaviorKind.IDLE, val priority: Int = 5,
    val reason: String = "NO_TARGET", val sinceMs: Long = 0, val deadlineMs: Long? = null)
enum class FaceExpression { IDLE, ATTENTIVE, TRACKING, THINKING, CURIOUS, DISCOVERY, CONFUSED, HAPPY, EXCITED, SLEEPY, SEARCHING, FOCUSED, SUCCESS, FAILED, ALERT, WAITING,
    STARTLED_STUCK, SYSTEM_FAULT, LISTENING, SPEAKING, NOT_UNDERSTOOD, GUIDE_GLANCE, EMPATHETIC_SAD, ENCOURAGING, FAREWELL_SMILE, HAPPY_INTERACT, SHY_AVERT,
    LIFTED_PANIC, OVERHEAT_PANT, WHEEL_STALL_DIZZY, BLIND_OBSCURED, CLOUD_FALLBACK, LOW_LIGHT_PEER, MIC_NOISE_STRAIN, SENSOR_CALIBRATING, WAKE_PERK, DEEP_PONDER,
    SKEPTICAL_QUERY, WHISPER_HUSH, ACK_CONFIRMED, SPEECH_INTERRUPTED, MEMORIZING_NOTE, NAV_CAUTIOUS, NAV_RETURNING, CHARGING_COZY, PROUD_BEAM, CHEER_PUMP,
    PET_BLISS, PLAYFUL_WINK, MISCHIEVOUS_GRIN, GLARE_SQUINT, STARTLE_FLINCH, BORED_SIGHS, YAWN_DROWSY, WAKE_GROGGY, AWE_STARSTRUCK, LONELY_POUT,
    SPEECHLESS_DOTS, LOVE_ADORE, PHOTO_SHUTTER }
enum class SymbolType { NONE, THINKING_SPINNER, QUESTION, LIGHTBULB, EXCLAMATION, ELLIPSIS, FOCUS }
enum class SymbolAnimation { FADE, ROTATE, BREATHE }
data class SymbolExpression(val type: SymbolType = SymbolType.NONE, val intensity: Double = 0.0,
    val durationMs: Long = 0, val animation: SymbolAnimation = SymbolAnimation.FADE,
    val priority: Int = 5, val reason: String = "NONE", val startedAtMs: Long = 0)
/** Low-battery hysteresis: 20% for 3s enters; 25% for 3s or charging for 1.5s exits. */
data class LowBatteryState(val active: Boolean = false, val severity: Float = 0f,
    val belowSinceMs: Long = 0L, val recoverSinceMs: Long = 0L, val chargingSinceMs: Long = 0L)
enum class OverlayType { NONE, SPINNER, QUESTION_MARK, EXCLAMATION, LIGHTBULB, ELLIPSIS, ZZZ, HEART_FLOAT, SPARKLE, SPARKLE_TRIO, SPARKLE_ORBIT, SPARKLE_PLUS, SWEAT_DROP, RADAR_ARC, RADAR_RING, SYNC_ARCS, VOICE_WAVE_ARC, NOISE_WAVE, VIEWFINDER_CORNERS, SUN_FLARE, CHECK_MARK, CHEVRON_FLOW, WARM_MOTES, SHORT_TEXT }
enum class OverlayAnchor { TOP_RIGHT, TOP_LEFT, TOP_CENTER, BOTTOM_CENTER, AROUND_EYES }
data class FaceOverlayState(val type: OverlayType = OverlayType.NONE, val anchor: OverlayAnchor = OverlayAnchor.TOP_RIGHT, val text: String = "", val animation: SymbolAnimation = SymbolAnimation.FADE, val intensity: Double = 0.0, val durationMs: Long = 0L, val startedAtMs: Long = 0L)
enum class BlinkState { OPEN, CLOSING, CLOSED, OPENING }
data class BlinkInfo(val state: BlinkState = BlinkState.OPEN, val openness: Double = 1.0,
    val nextAtMs: Long = 0, val startedAtMs: Long? = null, val sequence: Long = 0, val doublePending: Boolean = false, val durationMs: Long = 340)
data class FaceParameters(val gazeX: Double = 0.0, val gazeY: Double = 0.0, val openness: Double = 1.0,
    val scale: Double = 1.0, val intensity: Double = .3, val blinkIntervalMs: Long = 5000,
    val blinkDurationMs: Long = 140, val transitionMs: Int = 350, val microMotion: Double = .25,
    val reason: String = "IDLE", val expression: FaceExpression = FaceExpression.IDLE,
    val expressionSinceMs: Long = 0, val symbol: SymbolExpression = SymbolExpression(),
    val focus: Double = 0.0, val headRollDegrees: Double = 0.0, val blink: BlinkInfo = BlinkInfo(),
    val lowBattery: LowBatteryState = LowBatteryState(), val overlay: FaceOverlayState = FaceOverlayState(),
    val atomicLockUntilMs: Long = 0L, val customExpressionId: String? = null)
/** Bounded semantic requests consumed by FaceEngine, never direct renderer mutations. */
data class FaceControl(val expression: FaceExpression? = null, val expressionUntilMs: Long = 0,
    val gazeX: Double? = null, val gazeY: Double? = null, val gazeUntilMs: Long = 0,
    val customExpressionId: String? = null)
data class LivingInfo(val enabled: Boolean = true, val paused: Boolean = false,
    val control: FaceControl = FaceControl(),
    val attention: AttentionInfo = AttentionInfo(), val pet: PetState = PetState(),
    val behavior: BehaviorInfo = BehaviorInfo(), val face: FaceParameters = FaceParameters(),
    val lastTickAtMs: Long? = null, val tickLatencyMs: Long = 0, val tickCount: Long = 0,
    val processedFrameId: Long = -1, val trackedPerson: DetectedObject? = null,
    val seenPersonFrames: Int = 0, val lostAtMs: Long? = null,
    val lastResultSequence: Long = 0, val activityWindowAtMs: Long = 0,
    val activityUsedMs: Long = 0, val nextActivityAtMs: Long = 0,
    val mockMotionEnabled: Boolean = false, val mockHeadDirection: Direction = Direction.CENTER,
    val mockHeadSimulated: Boolean = true, val bodyProposalSequence: Long = 0,
    val trackedObjects: List<DetectedObject> = emptyList(), val lastUserText: String = "",
    val userIntentAtMs: Long = 0, val personality: String = "friendly-curious", val lastResultFeedbackAtMs: Long = 0,
    val lastPersonSeenAtMs: Long = 0, val lastSocialGreetingAtMs: Long = 0, val socialGreetingUntilMs: Long = 0)
