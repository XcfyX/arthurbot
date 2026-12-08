package dev.mibot.core.behavior

import dev.mibot.core.state.*
import kotlin.math.cos
import kotlin.math.sin

/** Pure composition of grounded inputs. Canvas only interpolates and draws this output. */
object FaceEngine {
    private const val ATOMIC_LOCK_MS = 900L

    /** Expressions that existed before Phase 1; their legacy continuity formulas are kept as-is. */
    private val LEGACY_EXPRESSIONS = setOf(
        FaceExpression.IDLE, FaceExpression.ATTENTIVE, FaceExpression.TRACKING,
        FaceExpression.THINKING, FaceExpression.CURIOUS, FaceExpression.DISCOVERY,
        FaceExpression.CONFUSED, FaceExpression.HAPPY, FaceExpression.EXCITED,
        FaceExpression.SLEEPY, FaceExpression.SEARCHING, FaceExpression.FOCUSED,
        FaceExpression.SUCCESS, FaceExpression.FAILED, FaceExpression.ALERT, FaceExpression.WAITING)

    /** G0 strong centre lock (§1.1). */
    private val CENTER_LOCKED = setOf(
        FaceExpression.ALERT, FaceExpression.STARTLED_STUCK,
        FaceExpression.LIFTED_PANIC, FaceExpression.FAREWELL_SMILE)

    /** Pre-Phase-1 signature: exactly [update] with neutral extras. */
    fun update(world: WorldState, living: LivingInfo, now: Long): FaceParameters =
        update(world, living, now, FaceEngineExtras())

    fun update(world: WorldState, living: LivingInfo, now: Long, extras: FaceEngineExtras): FaceParameters {
        val previous = world.living.face
        val resultAge = now - living.lastResultFeedbackAtMs
        val safety = world.system.runtimeState in setOf(SystemState.FAULT, SystemState.EMERGENCY) || world.body.obstacleBlocked
        val resultFresh = living.lastResultFeedbackAtMs > 0 && resultAge in 0..2400
        val battery = extras.battery ?: DefaultPhoneBatterySource.read(world)
        val lowBattery = lowBatteryState(previous.lowBattery, battery, now)

        val proposed = chooseExpression(world, living, previous, extras, now, resultAge, resultFresh, safety)
        val locked = !safety && previous.atomicLockUntilMs > now
        val expression = if (locked) previous.expression else proposed
        val changed = expression != previous.expression
        val spec = FaceExpressionCatalog.specFor(expression)
        val quiet = !living.enabled || living.paused || safety
        val base = FaceMapping.parameters(world, living)

        // G3 intrinsic gaze (attention-free), G2 external command, G1 split-card guide, G0 centre lock.
        // G4 is the existing attention-driven base gaze; G5 free gaze is the untouched base target +
        // microMotion, whose interpolation belongs to the Phase 2 animator.
        var x = base.gazeX
        var y = base.gazeY
        if (living.attention.type == AttentionType.NONE) {
            when (expression) {
                FaceExpression.THINKING, FaceExpression.DEEP_PONDER -> {
                    x = .25 + sin(now / 3500.0) * .015
                    y = -.28 + cos(now / 3500.0) * .015
                }
                FaceExpression.SLEEPY, FaceExpression.YAWN_DROWSY -> y = .14
                FaceExpression.CONFUSED, FaceExpression.NOT_UNDERSTOOD, FaceExpression.SKEPTICAL_QUERY ->
                    x = sin((now - previous.expressionSinceMs) / 550.0) * .18
                FaceExpression.SEARCHING -> x = sin(now / 900.0) * .34
                else -> Unit
            }
        }
        if (!safety && world.system.runtimeState != SystemState.SLEEP && now < living.control.gazeUntilMs) {
            x = living.control.gazeX ?: x
            y = living.control.gazeY ?: y
        }
        val guideLock = extras.cardGazeLockX
        if (!safety && guideLock != null && guideLock.isFinite()) {
            x = guideLock
            y = 0.0
        }
        if (expression in CENTER_LOCKED) {
            x = 0.0
            y = 0.0
        }

        val focused = living.attention.type in setOf(AttentionType.PERSON, AttentionType.OBJECT, AttentionType.TASK_TARGET)
        val baseBlinkInterval = if (expression in LEGACY_EXPRESSIONS) when (expression) {
            FaceExpression.THINKING, FaceExpression.CURIOUS -> 7500L
            FaceExpression.SLEEPY -> 9000L
            else -> base.blinkIntervalMs
        } else base.blinkIntervalMs
        val blinkInterval = if (spec.suppressBlink) null
        else if (lowBattery.active) (baseBlinkInterval * 1.30).toLong() else baseBlinkInterval

        val legacyHeadRoll = when (expression) {
            FaceExpression.CURIOUS -> 4.0
            FaceExpression.CONFUSED -> -4.0
            FaceExpression.IDLE -> if (base.microMotion > 0) sin(now / 6500.0) * .35 else 0.0
            else -> living.attention.gazeX * 1.5
        }
        val rawHeadRoll = if (quiet || (focused && now - living.attention.sinceMs < 700)) 0.0
        else if (expression in LEGACY_EXPRESSIONS) legacyHeadRoll else spec.headRollDegrees
        val headRoll = (rawHeadRoll * if (lowBattery.active) .75 else 1.0).coerceIn(-6.0, 6.0)

        val baseScale = if (expression in LEGACY_EXPRESSIONS) when (expression) {
            FaceExpression.DISCOVERY, FaceExpression.EXCITED -> 1.08
            FaceExpression.FAILED -> .94
            else -> base.scale
        } else base.scale
        val scale = if (lowBattery.active) baseScale * (1.0 - (0.12 + 0.03 * lowBattery.severity.toDouble())) else baseScale

        val openness = if (expression in LEGACY_EXPRESSIONS) when (expression) {
            FaceExpression.DISCOVERY, FaceExpression.EXCITED -> 1.0
            FaceExpression.SLEEPY -> .25
            FaceExpression.THINKING -> .72
            FaceExpression.CONFUSED -> .76
            FaceExpression.HAPPY, FaceExpression.SUCCESS -> .66
            FaceExpression.FAILED -> .55
            FaceExpression.ALERT -> .95
            else -> base.openness
        } else {
            ((spec.eyes.left.heightRatio + spec.eyes.right.heightRatio) / 2.0).coerceIn(0.0, 1.0)
        }

        val transitionMs = if (expression in LEGACY_EXPRESSIONS) {
            when {
                expression == FaceExpression.ALERT -> 80
                focused -> 160
                else -> base.transitionMs
            }
        } else (spec.transitionMs.first + spec.transitionMs.last) / 2

        val symbol = SymbolExpressionController.update(previous, expression, changed,
            living.behavior.priority, living.behavior.reason, now, quiet && !safety)
        val atomicLockUntilMs = when {
            safety -> 0L
            locked -> previous.atomicLockUntilMs
            extras.cardAtomicLock && extras.cardExpression != null && proposed == extras.cardExpression ->
                now + ATOMIC_LOCK_MS
            else -> 0L
        }
        return base.copy(
            expression = expression,
            expressionSinceMs = if (changed) now else previous.expressionSinceMs,
            gazeX = x, gazeY = y,
            focus = if (focused) living.attention.strength.coerceIn(.55, 1.0) else .15,
            openness = openness,
            scale = scale,
            headRollDegrees = headRoll,
            blinkIntervalMs = blinkInterval ?: 0L,
            transitionMs = transitionMs,
            microMotion = if (quiet || focused || expression != FaceExpression.IDLE) 0.0 else base.microMotion,
            symbol = symbol,
            overlay = SymbolExpressionController.resolveOverlay(previous, expression, symbol, changed, now, quiet && !safety),
            blink = BlinkController.update(previous.blink, now, if (quiet) null else blinkInterval,
                if (expression == FaceExpression.SLEEPY) 760 else base.blinkDurationMs,
                changed && now - previous.expressionSinceMs > 800 && !safety),
            lowBattery = lowBattery,
            atomicLockUntilMs = atomicLockUntilMs,
            customExpressionId = if (!safety && now < living.control.expressionUntilMs) living.control.customExpressionId else null,
            reason = "${expression.name}: ${living.behavior.reason}; target=${living.attention.targetId ?: living.attention.type}; curiosity=${living.pet.curiosity}; confidence=${living.pet.confidence}" +
                if (lowBattery.active) "; lowBattery=${battery.percent ?: "?"}% s=${lowBattery.severity}" else "",
        )
    }

    /**
     * P0..P5 candidate arbitration. Candidates are added in the legacy first-match order and the
     * lowest priority number wins; equal priority keeps that order. Hard masks that must be total
     * (safety, system sleep, explicit FaceControl, STOP/background) return before the candidate list,
     * exactly as the pre-Phase-1 when-chain did.
     */
    private fun chooseExpression(
        world: WorldState, living: LivingInfo, previous: FaceParameters, extras: FaceEngineExtras,
        now: Long, resultAge: Long, resultFresh: Boolean, safety: Boolean,
    ): FaceExpression {
        if (safety) return FaceExpression.ALERT
        if (world.system.runtimeState == SystemState.SLEEP) return FaceExpression.SLEEPY
        val controlled = living.control.expression
        if (now < living.control.expressionUntilMs && controlled != null) return controlled
        if (living.paused || !living.enabled) return FaceExpression.IDLE

        val candidates = ArrayList<FaceExpression>(24)
        fun add(expression: FaceExpression) { candidates += expression }

        val hot = (world.phone.batteryTemperatureC ?: 0.0) >= 45.0 || (world.phone.thermalStatus ?: 0) >= 3
        if (hot) add(FaceExpression.OVERHEAT_PANT)
        extras.cardExpression?.let { add(it) }
        if (extras.photoShutterAtMs > 0 && now - extras.photoShutterAtMs in 0..650) add(FaceExpression.PHOTO_SHUTTER)
        if (extras.glareAtMs > 0 && now - extras.glareAtMs in 0..1400) add(FaceExpression.GLARE_SQUINT)
        if (extras.touchPetActive) add(FaceExpression.PET_BLISS)
        if (extras.isNightHours && (world.interaction.interactionState == InteractionState.LISTENING ||
            world.interaction.userSpeaking || world.interaction.interactionState == InteractionState.SPEAKING)) {
            add(FaceExpression.WHISPER_HUSH)
        }
        if (extras.asrLowConfidenceAtMs > 0 && now - extras.asrLowConfidenceAtMs in 0..2200) {
            add(FaceExpression.MIC_NOISE_STRAIN)
        }
        if (world.perception.cameraHealthy == false) add(FaceExpression.BLIND_OBSCURED)
        if (world.perception.sceneBrightness?.let { it <= .15 } == true &&
            (living.behavior.kind == BehaviorKind.SEARCH || living.attention.type == AttentionType.DIRECTION)) {
            add(FaceExpression.LOW_LIGHT_PEER)
        }
        if (world.interaction.interactionState == InteractionState.LISTENING || world.interaction.userSpeaking) {
            add(FaceExpression.LISTENING)
        }
        val thinking = world.brain.status == BrainStatus.RUNNING ||
            (world.interaction.interactionState == InteractionState.THINKING && world.task.currentSkill == null)
        if (thinking && previous.expression == FaceExpression.THINKING &&
            now - previous.expressionSinceMs >= 4000) add(FaceExpression.DEEP_PONDER)
        if (thinking) add(FaceExpression.THINKING)
        if (world.interaction.interactionState == InteractionState.SPEAKING) add(FaceExpression.SPEAKING)
        if (world.task.currentSkill == "wait") add(FaceExpression.WAITING)
        if (living.behavior.kind == BehaviorKind.REST) add(FaceExpression.SLEEPY)

        if (resultFresh) {
            if (world.task.clarificationNeeded) add(FaceExpression.CONFUSED)
            if (world.task.lastAction == "speak" && world.brain.status == BrainStatus.UNAVAILABLE) add(FaceExpression.CONFUSED)
            if (world.task.lastActionResult == ActionResult.SUCCESS && world.task.lastAction !in setOf("stop", "speak")) {
                add(if (resultAge < 1200) FaceExpression.DISCOVERY else FaceExpression.SUCCESS)
            }
            if (world.task.lastActionResult in setOf(ActionResult.BLOCKED, ActionResult.UNAVAILABLE)) add(FaceExpression.CONFUSED)
            if (world.task.lastActionResult in setOf(ActionResult.FAILED, ActionResult.TIMEOUT)) add(FaceExpression.FAILED)
        }

        if (living.behavior.kind == BehaviorKind.SEARCH) add(FaceExpression.SEARCHING)
        if (living.behavior.kind == BehaviorKind.INSPECT_OBJECT) add(FaceExpression.CURIOUS)
        if (living.behavior.kind == BehaviorKind.USER_TASK) add(FaceExpression.FOCUSED)
        if (now < living.socialGreetingUntilMs && living.attention.type == AttentionType.PERSON) add(FaceExpression.HAPPY)
        if (living.attention.type == AttentionType.PERSON) {
            add(if (now - living.attention.sinceMs < 900) FaceExpression.ATTENTIVE else FaceExpression.TRACKING)
        }
        if (living.behavior.kind == BehaviorKind.OBSERVE) add(FaceExpression.ATTENTIVE)
        if (living.pet.arousal > .85 && living.pet.energy > .4) add(FaceExpression.EXCITED)
        if (living.pet.confidence < .25) add(FaceExpression.CONFUSED)
        if (living.pet.confidence > .8 && living.pet.socialNeed < .25) add(FaceExpression.HAPPY)
        if (living.pet.curiosity > .75 && living.behavior.kind == BehaviorKind.LOOK_AROUND) add(FaceExpression.CURIOUS)
        if (living.pet.boredom > .75 && living.attention.type == AttentionType.NONE) add(FaceExpression.BORED_SIGHS)
        add(FaceExpression.IDLE)

        var best = Int.MAX_VALUE
        var chosen = FaceExpression.IDLE
        for (candidate in candidates) {
            val priority = FaceExpressionCatalog.priorityOf(candidate).ordinal
            if (priority < best) {
                best = priority
                chosen = candidate
            }
        }
        return chosen
    }

    /** Low-battery hysteresis: ≤20% for 3s enters; ≥25% for 3s or charging for 1.5s exits. */
    private fun lowBatteryState(previous: LowBatteryState, battery: BatterySignal, now: Long): LowBatteryState {
        val percent = battery.percent
        val charging = battery.charging == true
        fun severity(p: Int?): Float = if (p == null) 0f else ((20 - p) / 10.0).coerceIn(0.0, 1.0).toFloat()

        if (previous.active) {
            val recoverSince = if (percent != null && percent >= 25) {
                previous.recoverSinceMs.takeIf { it > 0 } ?: now
            } else 0L
            val chargingSince = if (charging) previous.chargingSinceMs.takeIf { it > 0 } ?: now else 0L
            val leaveByRecovery = recoverSince > 0 && now - recoverSince >= 3000
            val leaveByCharging = chargingSince > 0 && now - chargingSince >= 1500
            if (leaveByRecovery || leaveByCharging) return LowBatteryState()
            return LowBatteryState(active = true, severity = severity(percent),
                belowSinceMs = previous.belowSinceMs, recoverSinceMs = recoverSince, chargingSinceMs = chargingSince)
        }

        val belowSince = if (percent != null && percent <= 20 && !charging) {
            previous.belowSinceMs.takeIf { it > 0 } ?: now
        } else 0L
        val chargingSince = if (charging) previous.chargingSinceMs.takeIf { it > 0 } ?: now else 0L
        if (belowSince > 0 && now - belowSince >= 3000) {
            return LowBatteryState(active = true, severity = severity(percent),
                belowSinceMs = belowSince, chargingSinceMs = chargingSince)
        }
        return LowBatteryState(active = false, severity = 0f, belowSinceMs = belowSince, chargingSinceMs = chargingSince)
    }
}

object SymbolExpressionController {
    fun update(previous: FaceParameters, expression: FaceExpression, changed: Boolean, priority: Int, reason: String, now: Long, disabled: Boolean): SymbolExpression {
        if (disabled) return SymbolExpression()
        if (!changed) return if (now - previous.symbol.startedAtMs < previous.symbol.durationMs) previous.symbol else SymbolExpression()
        val type = when (expression) {
            FaceExpression.THINKING -> SymbolType.THINKING_SPINNER
            FaceExpression.CURIOUS, FaceExpression.CONFUSED -> SymbolType.QUESTION
            FaceExpression.DISCOVERY -> SymbolType.LIGHTBULB
            FaceExpression.ALERT, FaceExpression.EXCITED, FaceExpression.FAILED -> SymbolType.EXCLAMATION
            FaceExpression.SEARCHING, FaceExpression.WAITING -> SymbolType.ELLIPSIS
            FaceExpression.ATTENTIVE, FaceExpression.FOCUSED -> SymbolType.FOCUS
            else -> SymbolType.NONE
        }
        val duration = when (type) { SymbolType.NONE -> 0L; SymbolType.FOCUS -> 900L; SymbolType.THINKING_SPINNER -> 2400L; else -> 1600L }
        return SymbolExpression(type, if (type == SymbolType.NONE) 0.0 else .7, duration,
            when (type) { SymbolType.THINKING_SPINNER -> SymbolAnimation.ROTATE; SymbolType.ELLIPSIS -> SymbolAnimation.BREATHE; else -> SymbolAnimation.FADE }, priority, reason, now)
    }

    /**
     * Catalogue-first overlay resolution (§2.2). The directory row wins when it has an overlay; otherwise
     * the legacy 1-to-1 symbol mapping fills the same channel so the Phase 2 renderer reads one source.
     */
    fun resolveOverlay(previous: FaceParameters, expression: FaceExpression, symbol: SymbolExpression,
                       changed: Boolean, now: Long, disabled: Boolean): FaceOverlayState {
        if (disabled) return FaceOverlayState()
        val previousOverlay = previous.overlay
        if (!changed) {
            if (previousOverlay.type == OverlayType.NONE) return FaceOverlayState()
            val duration = previousOverlay.durationMs
            return if (duration <= 0L || now - previousOverlay.startedAtMs < duration) previousOverlay
            else FaceOverlayState()
        }
        val spec = FaceExpressionCatalog.specFor(expression)
        val directory = spec.overlay
        if (directory.type != OverlayType.NONE) {
            val duration = when {
                directory.durationMs > 0 -> directory.durationMs
                spec.durationMs > 0 -> spec.durationMs
                else -> 0L
            }
            return FaceOverlayState(type = directory.type, anchor = directory.anchor, text = directory.text,
                animation = directory.animation, intensity = .7, durationMs = duration, startedAtMs = now)
        }
        val fallback = when (symbol.type) {
            SymbolType.THINKING_SPINNER -> OverlayType.SPINNER
            SymbolType.QUESTION -> OverlayType.QUESTION_MARK
            SymbolType.LIGHTBULB -> OverlayType.LIGHTBULB
            SymbolType.EXCLAMATION -> OverlayType.EXCLAMATION
            SymbolType.ELLIPSIS -> OverlayType.ELLIPSIS
            SymbolType.FOCUS -> OverlayType.SPARKLE
            SymbolType.NONE -> OverlayType.NONE
        }
        if (fallback == OverlayType.NONE) return FaceOverlayState()
        return FaceOverlayState(type = fallback, animation = symbol.animation, intensity = .7,
            durationMs = symbol.durationMs, startedAtMs = now)
    }

    fun alpha(symbol: SymbolExpression, now: Long): Double {
        val age = now - symbol.startedAtMs
        if (age < 0 || age >= symbol.durationMs || symbol.type == SymbolType.NONE) return 0.0
        return minOf(age / 160.0, (symbol.durationMs - age) / 260.0, 1.0).coerceIn(0.0, 1.0) * symbol.intensity
    }
}

/** Seed 9, deterministic sparse single/double blinks; no random generator in the renderer. */
object BlinkController {
    private fun jitter(sequence: Long) = kotlin.random.Random(9 + sequence.toInt()).nextDouble()
    /** Existing controller timeline, also sampled by the renderer between 10Hz Runtime updates. */
    fun opennessAt(blink: BlinkInfo, now: Long): Double {
        val start = blink.startedAtMs ?: return blink.openness.coerceIn(0.0, 1.0)
        val phaseMs = (now - start).coerceAtLeast(0).toDouble() / blink.durationMs.coerceAtLeast(340) * 340
        fun ease(t: Double) = t * t * (3 - 2 * t)
        return when {
            phaseMs < 130 -> 1 - ease(phaseMs / 130)
            phaseMs < 180 -> 0.0
            phaseMs < 340 -> ease((phaseMs - 180) / 160)
            else -> 1.0
        }
    }
    fun update(old: BlinkInfo, now: Long, interval: Long?, duration: Long, bridge: Boolean = false): BlinkInfo {
        if (interval == null) return old.copy(state = BlinkState.OPEN, openness = 1.0, startedAtMs = null, nextAtMs = now + 1000, doublePending = false)
        var next = old
        if (next.nextAtMs == 0L) next = next.copy(nextAtMs = now + interval)
        if (bridge && next.startedAtMs == null) next = next.copy(nextAtMs = minOf(next.nextAtMs, now + 80))
        if (next.startedAtMs == null && now >= next.nextAtMs) next = next.copy(startedAtMs = now)
        val start = next.startedAtMs ?: return next
        val elapsed = now - start
        // Frame rendering samples this timestamp so the 50ms closed phase cannot be skipped by 10Hz.
        val effectiveDuration = duration.coerceAtLeast(340)
        if (elapsed >= effectiveDuration) {
            val double = !next.doublePending && jitter(next.sequence) < .07
            return BlinkInfo(nextAtMs = now + if (double) 160 else (interval * (.85 + jitter(next.sequence + 1) * .3)).toLong(), sequence = next.sequence + 1, doublePending = double)
        }
        val phaseMs = elapsed.toDouble() / effectiveDuration * 340
        next = next.copy(durationMs = effectiveDuration)
        return next.copy(state = when { phaseMs < 130 -> BlinkState.CLOSING; phaseMs < 180 -> BlinkState.CLOSED; else -> BlinkState.OPENING },
            openness = opennessAt(next, now))
    }
}
