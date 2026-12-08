package dev.mibot.core.behavior

import dev.mibot.core.scale.CompletedEvent
import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.NavigationInfo
import dev.mibot.core.state.NavigationStatus
import dev.mibot.core.voice.TtsQueue
import java.util.Locale

/** Four card segments plus the pre-trigger wait and the hard abort (§3). */
enum class CardSegment { IDLE, PRE_WAIT, S1_ENTER_GUIDE, S2_RESULT_REACT, S3_HOLD, S4_DISMISS_FAREWELL, S_ABORT }

enum class SplitCardKind { WEIGH, NAV_ARRIVAL, FULL_BATTERY }

enum class WeighTier { IMPROVED, STABLE, WORSE }

/** Host-supplied navigation arrival fields. Source material is still pending Phase 2; the seam is frozen. */
data class NavArrivalFields(val destination: String = "", val elapsedMs: Long = 0L, val distanceM: Double? = null)

fun interface NavArrivalMetrics {
    fun fields(now: Long): NavArrivalFields
}

/**
 * Phase 2 enqueues the split chunks. `cancelIfCurrent` is deliberately a no-op by default so the
 * interface stays a SAM while a host that actually owns playback can override it.
 */
fun interface CardSpeechSink {
    fun enqueue(text: String, priority: TtsQueue.Priority, nowMs: Long): Long?
    fun cancelIfCurrent(id: Long) {}
}

data class PendingCardSpeech(val cardId: Long, val text: String, val priority: TtsQueue.Priority = TtsQueue.Priority.AI)

/** Pure sentence splitting for the 120-char TtsQueue guard; never lets a whole narration be dropped. */
object CardSpeechText {
    const val MAX_CHARS = 120
    private val SENTENCE_END = charArrayOf('。', '！', '？', '；', '!', '?', ';')
    private val COMMA = charArrayOf('，', ',')

    fun split(text: String, maxChars: Int = MAX_CHARS): List<String> {
        require(maxChars >= 8) { "maxChars must be at least 8" }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()

        val sentences = ArrayList<String>()
        val sentence = StringBuilder()
        for (ch in trimmed) {
            sentence.append(ch)
            if (ch in SENTENCE_END) {
                val piece = sentence.toString().trim()
                if (piece.isNotEmpty()) sentences += piece
                sentence.setLength(0)
            }
        }
        val tail = sentence.toString().trim()
        if (tail.isNotEmpty()) sentences += tail

        val out = ArrayList<String>()
        for (raw in sentences) {
            if (raw.length <= maxChars) { out += raw; continue }
            val clauses = ArrayList<String>()
            val clause = StringBuilder()
            for (ch in raw) {
                clause.append(ch)
                if (ch in COMMA) {
                    val piece = clause.toString()
                    if (piece.isNotBlank()) clauses += piece
                    clause.setLength(0)
                }
            }
            val lastClause = clause.toString()
            if (lastClause.isNotBlank()) clauses += lastClause

            val current = StringBuilder()
            fun flush() {
                val piece = current.toString().trim()
                if (piece.isNotEmpty()) out += piece
                current.setLength(0)
            }
            for (part in clauses) {
                if (part.length > maxChars) {
                    flush()
                    var rest = part
                    while (rest.length > maxChars) {
                        out += rest.take(maxChars)
                        rest = rest.drop(maxChars)
                    }
                    current.append(rest)
                } else if (current.length + part.length > maxChars) {
                    flush()
                    current.append(part)
                } else {
                    current.append(part)
                }
            }
            flush()
        }
        return out.map { it.trim() }.filter { it.isNotEmpty() }
    }
}

object WeighCardTier {
    const val FAT_BAND = 0.25
    const val WEIGHT_BAND = 0.2

    /** §2.3: body fat leads at ±0.25; inside the fat noise band weight decides at ±0.2kg. */
    fun classify(event: CompletedEvent): WeighTier {
        val fat = event.vsLastFat
        val weight = event.vsLastWeight
        if (fat != null) {
            if (fat < -FAT_BAND) return WeighTier.IMPROVED
            if (fat > FAT_BAND) return WeighTier.WORSE
            return weightTier(weight)
        }
        if (weight == null) return WeighTier.STABLE // first usable record
        return weightTier(weight)
    }

    private fun weightTier(weight: Double?): WeighTier = when {
        weight == null -> WeighTier.STABLE
        weight < -WEIGHT_BAND -> WeighTier.IMPROVED
        weight > WEIGHT_BAND -> WeighTier.WORSE
        else -> WeighTier.STABLE
    }
}

/** All frozen card timing constants in one place so Phase 2 and tests agree. */
object SplitCardTiming {
    const val GUIDE_MS = 550L
    const val SPEECH_DELAY_MS = 650L
    const val ATOMIC_LOCK_MS = 900L
    const val FAREWELL_MS = 750L
    const val WEIGH_HOLD_MS = 18_000L
    const val WEIGH_MAX_MS = 30_000L
    const val WEIGH_NO_PERSON_DISMISS_MS = 4_000L
    const val NAV_HOLD_MS = 10_000L
    const val NAV_MAX_MS = 15_000L
    const val FULL_HOLD_MS = 7_000L
    const val FULL_MAX_MS = 8_000L
    const val GUIDE_GAZE_X = 0.40
}

data class CardFrameInput(
    val now: Long,
    /** Instantaneous PERSON presence, not a held attention type. */
    val personPresent: Boolean,
    val weighing: Boolean = false,
    val completed: CompletedEvent? = null,
    val navigation: NavigationInfo = NavigationInfo(),
    val battery: BatterySignal = BatterySignal(),
    /** STOP / L1 long-press: abort the card and cancel only this card's speech. */
    val stopLatched: Boolean = false,
)

data class SplitCardView(
    val cardId: Long,
    val kind: SplitCardKind,
    val segment: CardSegment,
    val destination: String? = null,
    val elapsedMs: Long? = null,
    val distanceM: Double? = null,
    val weighTier: WeighTier? = null,
    val weightKg: Double? = null,
    val bodyFatPercent: Double? = null,
    val narrationText: String = "",
)

data class CardFrameOutput(
    val segment: CardSegment = CardSegment.IDLE,
    val card: SplitCardView? = null,
    val cardExpression: FaceExpression? = null,
    val cardGazeLockX: Double? = null,
    val cardAtomicLock: Boolean = false,
    val atomicLockUntilMs: Long = 0L,
    val speech: PendingCardSpeech? = null,
    /** Nav FAILED/CANCELLED rises to a full-screen FAILED face, never a card. */
    val fullScreenExpression: FaceExpression? = null,
    val fullCardConsumed: Boolean = false,
    val weighingInProgress: Boolean = false,
) {
    /** Host mapping into the 4-argument FaceEngine path. */
    fun toFaceExtras(battery: BatterySignal? = null) = FaceEngineExtras(
        battery = battery,
        cardExpression = cardExpression,
        cardGazeLockX = cardGazeLockX,
        cardAtomicLock = cardAtomicLock,
        weighingInProgress = weighingInProgress,
    )
}

/**
 * Deterministic three-card / four-segment state machine. One card at a time; it never holds Android
 * TTS, only an optional [CardSpeechSink]. All trigger times are supplied by the caller.
 */
class SplitCardChoreographer(
    private val sink: CardSpeechSink? = null,
    private val navMetrics: NavArrivalMetrics? = null,
) {
    private data class Active(
        val id: Long,
        val kind: SplitCardKind,
        val startedAtMs: Long,
        val s2AtMs: Long,
        val holdMs: Long,
        val maxMs: Long,
        val weigh: CompletedEvent? = null,
        val nav: NavArrivalFields? = null,
        val tier: WeighTier? = null,
        val batteryPercent: Int? = null,
        var speechEmitted: Boolean = false,
        var dismissAtMs: Long? = null,
        val speechIds: MutableList<Long> = mutableListOf(),
    )

    private var segment: CardSegment = CardSegment.IDLE
    private var active: Active? = null
    private var pendingScale: CompletedEvent? = null
    private var lastScaleSequence: Long = Long.MIN_VALUE
    private var lastNavigationStatus: NavigationStatus = NavigationStatus.IDLE
    private var lastFullBattery: Boolean = false
    private var fullCardConsumed: Boolean = false
    private var nextCardId: Long = 1L
    private var personAbsentSinceMs: Long? = null
    private var emittedSpeech: PendingCardSpeech? = null

    /** Visible for diagnostics/tests; the frame output is the authoritative per-tick view. */
    val currentSegment: CardSegment get() = segment

    fun update(input: CardFrameInput): CardFrameOutput {
        emittedSpeech = null
        val now = input.now
        var fullScreen: FaceExpression? = null

        if (input.stopLatched) {
            input.completed?.let { lastScaleSequence = it.sequence }
            active?.let { cancelSpeech(it) }
            active = null
            pendingScale = null
            personAbsentSinceMs = null
            segment = CardSegment.S_ABORT
            rememberEdges(input)
            return output(input, fullScreen = null)
        }
        if (segment == CardSegment.S_ABORT) segment = CardSegment.IDLE

        // "weighing 期间绝不出卡": an in-progress weighing takes the screen back.
        if (input.weighing && active != null) {
            cancelSpeech(active!!)
            active = null
            personAbsentSinceMs = null
            segment = CardSegment.IDLE
        }

        val completed = input.completed
        if (completed != null && completed.sequence != lastScaleSequence) {
            lastScaleSequence = completed.sequence
            if (active == null) {
                if (input.weighing) {
                    pendingScale = completed
                    segment = CardSegment.PRE_WAIT
                } else {
                    startWeigh(completed, now)
                }
            }
        }
        if (segment == CardSegment.PRE_WAIT && active == null && !input.weighing) {
            val pending = pendingScale
            if (pending != null) {
                pendingScale = null
                startWeigh(pending, now)
            } else {
                segment = CardSegment.IDLE
            }
        }

        val navTerminal = input.navigation.status in TERMINAL_NAV &&
            lastNavigationStatus !in TERMINAL_NAV
        if (navTerminal) {
            active?.let { cancelSpeech(it) }
            active = null
            personAbsentSinceMs = null
            segment = CardSegment.IDLE
            fullScreen = FaceExpression.FAILED
        }

        if (input.battery.charging == false) fullCardConsumed = false

        if (active == null && segment != CardSegment.PRE_WAIT && !input.weighing && fullScreen == null) {
            val arrived = input.navigation.status == NavigationStatus.ARRIVED &&
                lastNavigationStatus != NavigationStatus.ARRIVED
            if (arrived && input.personPresent) {
                val fields = navMetrics?.fields(now) ?: NavArrivalFields()
                val destination = fields.destination.ifBlank { input.navigation.target?.label.orEmpty() }
                startCard(SplitCardKind.NAV_ARRIVAL, now,
                    holdMs = SplitCardTiming.NAV_HOLD_MS, maxMs = SplitCardTiming.NAV_MAX_MS,
                    nav = fields.copy(destination = destination))
            }
            val fullNow = isFull(input.battery)
            if (fullNow && !lastFullBattery && !fullCardConsumed) {
                if (input.personPresent) {
                    startCard(SplitCardKind.FULL_BATTERY, now,
                        holdMs = SplitCardTiming.FULL_HOLD_MS, maxMs = SplitCardTiming.FULL_MAX_MS,
                        batteryPercent = input.battery.percent)
                } else {
                    fullCardConsumed = true
                }
            }
        }

        rememberEdges(input)
        advance(input)
        return output(input, fullScreen)
    }

    private fun startWeigh(event: CompletedEvent, now: Long) {
        startCard(SplitCardKind.WEIGH, now,
            holdMs = SplitCardTiming.WEIGH_HOLD_MS, maxMs = SplitCardTiming.WEIGH_MAX_MS,
            weigh = event, tier = WeighCardTier.classify(event))
    }

    private fun startCard(
        kind: SplitCardKind, now: Long, holdMs: Long, maxMs: Long,
        weigh: CompletedEvent? = null, nav: NavArrivalFields? = null,
        tier: WeighTier? = null, batteryPercent: Int? = null,
    ) {
        active = Active(
            id = nextCardId++,
            kind = kind,
            startedAtMs = now,
            s2AtMs = now + SplitCardTiming.GUIDE_MS,
            holdMs = holdMs,
            maxMs = maxMs,
            weigh = weigh,
            nav = nav,
            tier = tier,
            batteryPercent = batteryPercent,
        )
        segment = CardSegment.S1_ENTER_GUIDE
        personAbsentSinceMs = null
    }

    private fun advance(input: CardFrameInput) {
        val a = active
        if (a == null) {
            if (segment == CardSegment.PRE_WAIT) return
            segment = CardSegment.IDLE
            return
        }
        val now = input.now

        val dismissedAt = a.dismissAtMs
        if (dismissedAt != null) {
            segment = CardSegment.S4_DISMISS_FAREWELL
            if (now >= dismissedAt + SplitCardTiming.FAREWELL_MS) {
                active = null
                segment = CardSegment.IDLE
                personAbsentSinceMs = null
            }
            return
        }

        if (a.kind == SplitCardKind.WEIGH) {
            if (input.personPresent) {
                personAbsentSinceMs = null
            } else {
                val since = personAbsentSinceMs ?: now.also { personAbsentSinceMs = it }
                if (now - since >= SplitCardTiming.WEIGH_NO_PERSON_DISMISS_MS) {
                    a.dismissAtMs = now
                    segment = CardSegment.S4_DISMISS_FAREWELL
                    return
                }
            }
        }

        val elapsed = now - a.startedAtMs
        if (elapsed >= a.holdMs || elapsed >= a.maxMs) {
            a.dismissAtMs = now
            segment = CardSegment.S4_DISMISS_FAREWELL
            return
        }

        val reactMs = if (a.kind == SplitCardKind.WEIGH && a.tier == WeighTier.WORSE) {
            SplitCardTiming.ATOMIC_LOCK_MS
        } else SplitCardTiming.SPEECH_DELAY_MS
        segment = when {
            now < a.s2AtMs -> CardSegment.S1_ENTER_GUIDE
            now < a.s2AtMs + reactMs -> CardSegment.S2_RESULT_REACT
            else -> CardSegment.S3_HOLD
        }
        if (!a.speechEmitted && now >= a.s2AtMs + SplitCardTiming.SPEECH_DELAY_MS) emitSpeech(a, now, input)
    }

    private fun emitSpeech(a: Active, now: Long, input: CardFrameInput): PendingCardSpeech? {
        a.speechEmitted = true
        if (input.stopLatched) return null
        val text = speechText(a).trim()
        if (text.isEmpty()) return null
        val pending = PendingCardSpeech(a.id, text)
        CardSpeechText.split(text).forEach { chunk ->
            sink?.enqueue(chunk, pending.priority, now)?.let { a.speechIds += it }
        }
        emittedSpeech = pending
        return pending
    }

    private fun speechText(a: Active): String = when (a.kind) {
        SplitCardKind.WEIGH -> a.weigh?.narrationText.orEmpty()
        SplitCardKind.NAV_ARRIVAL -> {
            val destination = a.nav?.destination?.ifBlank { "目的地" } ?: "目的地"
            val elapsed = elapsedText(a.nav?.elapsedMs ?: 0)
            val distance = a.nav?.distanceM?.let { String.format(Locale.ROOT, "%.1f 米", it) } ?: "距离未知"
            "到达$destination，用时$elapsed，$distance。"
        }
        SplitCardKind.FULL_BATTERY -> "电池已充满，随时可以出发。"
    }

    private fun elapsedText(ms: Long): String =
        if (ms < 60_000) "${ms / 1000} 秒"
        else "${ms / 60_000} 分 ${(ms % 60_000) / 1000} 秒"

    private fun cancelSpeech(a: Active) {
        a.speechIds.forEach { sink?.cancelIfCurrent(it) }
        a.speechIds.clear()
    }

    private fun rememberEdges(input: CardFrameInput) {
        lastNavigationStatus = input.navigation.status
        lastFullBattery = isFull(input.battery)
    }

    private fun isFull(battery: BatterySignal): Boolean =
        battery.charging == true && (battery.percent ?: -1) >= 100

    private fun reaction(a: Active, now: Long): FaceExpression = when (a.kind) {
        SplitCardKind.WEIGH -> when (a.tier ?: WeighTier.STABLE) {
            WeighTier.IMPROVED ->
                if (a.weigh?.consecutiveFatImprove == true) FaceExpression.PROUD_BEAM else FaceExpression.EXCITED
            WeighTier.WORSE ->
                if (now < a.s2AtMs + SplitCardTiming.ATOMIC_LOCK_MS) FaceExpression.EMPATHETIC_SAD
                else if ((a.weigh?.recordCount30 ?: 0) >= 3) FaceExpression.CHEER_PUMP
                else FaceExpression.ENCOURAGING
            WeighTier.STABLE -> FaceExpression.SUCCESS
        }
        SplitCardKind.NAV_ARRIVAL -> FaceExpression.PROUD_BEAM
        SplitCardKind.FULL_BATTERY -> FaceExpression.SUCCESS
    }

    private fun output(input: CardFrameInput, fullScreen: FaceExpression?): CardFrameOutput {
        val a = active
        val now = input.now
        val current = segment
        val expression = if (a == null) null else when (current) {
            CardSegment.S1_ENTER_GUIDE -> FaceExpression.GUIDE_GLANCE
            CardSegment.S2_RESULT_REACT, CardSegment.S3_HOLD -> reaction(a, now)
            CardSegment.S4_DISMISS_FAREWELL -> FaceExpression.FAREWELL_SMILE
            else -> null
        }
        val atomicLockUntil = if (a != null && current == CardSegment.S2_RESULT_REACT &&
            a.kind == SplitCardKind.WEIGH && a.tier == WeighTier.WORSE
        ) a.s2AtMs + SplitCardTiming.ATOMIC_LOCK_MS else 0L
        val card = a?.let {
            SplitCardView(
                cardId = it.id,
                kind = it.kind,
                segment = current,
                destination = it.nav?.destination,
                elapsedMs = it.nav?.elapsedMs,
                distanceM = it.nav?.distanceM,
                weighTier = it.tier,
                weightKg = it.weigh?.weightKg,
                bodyFatPercent = it.weigh?.bodyFatPercent,
                narrationText = it.weigh?.narrationText.orEmpty(),
            )
        }
        return CardFrameOutput(
            segment = current,
            card = card,
            cardExpression = expression,
            cardGazeLockX = if (a != null && current == CardSegment.S1_ENTER_GUIDE) SplitCardTiming.GUIDE_GAZE_X else null,
            cardAtomicLock = atomicLockUntil > 0L && now < atomicLockUntil,
            atomicLockUntilMs = atomicLockUntil,
            speech = emittedSpeech,
            fullScreenExpression = fullScreen,
            fullCardConsumed = fullCardConsumed,
            weighingInProgress = input.weighing,
        )
    }

    private companion object {
        val TERMINAL_NAV = setOf(NavigationStatus.FAILED, NavigationStatus.CANCELLED)
    }
}
