package dev.mibot.core.behavior

import dev.mibot.core.events.EventJournal
import dev.mibot.core.state.*
import dev.mibot.core.skills.Skill
import kotlinx.coroutines.*
import kotlin.math.abs

/** Deterministic loop; optional silent proposals enter Runtime's validated, cancellable mock path. */
class LivingLoop(private val scope: CoroutineScope, private val world: WorldStateStore,
    private val journal: EventJournal, private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val profile: PersonalityProfile = PersonalityProfile(),
    private val dispatch: ((Skill, String) -> Job?)? = null) {
    private var job: Job? = null
    /** The Runtime job returned by the last accepted proposal, so close() can cancel it. */
    private var dispatchJob: Job? = null
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                if (!world.value.living.enabled) { delay(1000); continue }
                val began = now()
                val before = world.value.living
                world.update { LivingReducer.tick(it, began, profile) }
                val after = world.value.living
                if (before.behavior.kind != after.behavior.kind || before.behavior.reason != after.behavior.reason)
                    journal.record("living", "BehaviorChanged", state = "${after.behavior.kind}: ${after.behavior.reason}")
                if (before.attention.type != after.attention.type || before.attention.targetId != after.attention.targetId || before.attention.direction != after.attention.direction)
                    journal.record("attention", "AttentionChanged", state = "${after.attention.type}/${after.attention.direction}: ${after.attention.reason}")
                if (before.mockHeadDirection != after.mockHeadDirection)
                    journal.record("head", "MockHeadChanged", state = "SIMULATED ${after.mockHeadDirection}: eyes-first/head-second")
                if (before.face.expression != after.face.expression)
                    journal.record("face", "ExpressionChanged", state = "${after.face.expression}: ${after.face.reason}")
                if (before.face.symbol.type != after.face.symbol.type)
                    journal.record("face", "SymbolChanged", state = "${after.face.symbol.type}: ${after.face.symbol.reason}; durationMs=${after.face.symbol.durationMs}")
                if (before.face.blink.startedAtMs == null && after.face.blink.startedAtMs != null)
                    journal.record("face", "BlinkStarted", state = "seed=9 sequence=${after.face.blink.sequence} double=${after.face.blink.doublePending}")
                if (before.bodyProposalSequence != after.bodyProposalSequence) {
                    val proposal = when (after.behavior.kind) {
                        BehaviorKind.APPROACH_MOCK -> Skill.Move(.1, .1)
                        BehaviorKind.BACK_AWAY_MOCK -> Skill.Move(-.1, .1)
                        BehaviorKind.EXPLORE_MOCK -> Skill.Rotate(if (after.attention.direction == Direction.LEFT) .35 else -.35)
                        else -> null
                    }
                    proposal?.let { skill ->
                        // Keep the returned hand-over job: the Runtime can cancel it through STOP,
                        // but only the loop can cancel it when the loop itself is shutting down.
                        dispatch?.invoke(skill, after.behavior.reason)?.let { dispatchJob = it }
                    }
                }
                world.update { it.copy(living = it.living.copy(tickLatencyMs = (now() - began).coerceAtLeast(0))) }
                delay(100)
            }
        }
    }
    fun close() {
        job?.cancel(); job = null
        dispatchJob?.cancel(); dispatchJob = null
    }
}

object LivingReducer {
    const val FRAME_STALE_MS = 2200L
    fun tick(world: WorldState, now: Long, profile: PersonalityProfile = PersonalityProfile()): WorldState {
        val old = world.living
        var living = old.copy(lastTickAtMs = now, tickCount = old.tickCount + 1)
        var perception = world.perception
        val age = perception.lastFrameAtMs?.let { now - it }
        val healthy = perception.cameraRunning && perception.cameraHealthy == true && age != null && age in 0..FRAME_STALE_MS
        val newFrame = healthy && perception.frameId != old.processedFrameId
        val elapsed = (now - (old.lastTickAtMs ?: now)).coerceIn(0, 5000)
        if (world.interaction.lastUserText != old.lastUserText) living = living.copy(lastUserText = world.interaction.lastUserText, userIntentAtMs = now)
        if (!healthy) {
            perception = perception.copy(personVisible = null, personCount = null, primaryPerson = null,
                objects = null, visibleObjects = null, personFirstSeenAtMs = null, personLastSeenAtMs = null,
                personTrackingDurationMs = 0, personRecentlyLost = false,
                sceneBrightness = null, motionDetected = null, sceneChanged = null,
                cameraHealthy = if (perception.cameraRunning && age != null && age > FRAME_STALE_MS) false else perception.cameraHealthy)
            living = living.copy(trackedPerson = null, seenPersonFrames = 0, lostAtMs = null, trackedObjects = emptyList())
        } else if (perception.frameId != old.processedFrameId) {
            val people = perception.objects.orEmpty().filter { it.className == "person" && it.confidence >= .4 }
            val prior = old.trackedPerson
            // ponytail: image-space nearest box is short-term continuity, never personal identity; use a tracker if crossings matter.
            val near = prior?.let { p -> people.minByOrNull { abs(it.boundingBox.centerX - p.boundingBox.centerX) + abs(it.boundingBox.centerY - p.boundingBox.centerY) } }
            val same = near != null && abs(near.boundingBox.centerX - prior!!.boundingBox.centerX) + abs(near.boundingBox.centerY - prior.boundingBox.centerY) < .5
            val selected = if (same) near else people.maxByOrNull { it.confidence + it.boundingBox.area * .2 }
            if (selected != null) {
                val first = if (same) prior?.firstSeenAtMs ?: now else perception.lastFrameAtMs ?: now
                val target = selected.copy(id = if (same) prior?.id else "person-${perception.frameId}", firstSeenAtMs = first, lastSeenAtMs = perception.lastFrameAtMs)
                living = living.copy(trackedPerson = target, seenPersonFrames = if (same) (old.seenPersonFrames + 1).coerceAtMost(3) else 1, lostAtMs = null)
            } else if (old.seenPersonFrames >= 2 && prior != null) {
                living = living.copy(lostAtMs = old.lostAtMs ?: now)
            } else living = living.copy(trackedPerson = null, seenPersonFrames = 0, lostAtMs = null)
            living = living.copy(processedFrameId = perception.frameId)
        }
        if (newFrame) {
            val available = old.trackedObjects.toMutableList()
            val objects = perception.objects.orEmpty().filter { it.className != "person" && it.confidence >= .45 }.mapIndexed { index, item ->
                val prior = available.filter { it.className == item.className }.minByOrNull { abs(it.boundingBox.centerX - item.boundingBox.centerX) + abs(it.boundingBox.centerY - item.boundingBox.centerY) }
                    ?.takeIf { abs(it.boundingBox.centerX - item.boundingBox.centerX) + abs(it.boundingBox.centerY - item.boundingBox.centerY) < .3 }
                available.remove(prior)
                item.copy(id = prior?.id ?: "${item.className}-${perception.frameId}-$index", firstSeenAtMs = prior?.firstSeenAtMs ?: perception.lastFrameAtMs, lastSeenAtMs = perception.lastFrameAtMs)
            }
            // Tracking ids and first-seen times stay on the living axis. The global
            // perception.objects list remains the detector's raw output for this frame; a
            // behaviour reducer must not replace it with its 0.45-confidence subset, and must
            // not re-publish old tracked boxes as a fresh observation between frames.
            living = living.copy(trackedObjects = objects.take(16))
        }
        living = living.copy(pet = PetDynamics.update(world.copy(perception = perception), elapsed / 1000.0, profile),
            lastResultSequence = world.task.resultSequence, personality = profile.name,
            lastResultFeedbackAtMs = if (world.task.resultSequence != old.lastResultSequence) now else old.lastResultFeedbackAtMs)
        if (now - living.activityWindowAtMs >= profile.budgetWindowMs) living = living.copy(activityWindowAtMs = now, activityUsedMs = 0)
        val target = living.trackedPerson
        val lostAge = living.lostAtMs?.let { now - it }
        if (healthy && target != null) perception = perception.copy(
            primaryPerson = target.takeIf { perception.personVisible == true }, personFirstSeenAtMs = target.firstSeenAtMs,
            personLastSeenAtMs = target.lastSeenAtMs,
            personTrackingDurationMs = ((target.lastSeenAtMs ?: now) - (target.firstSeenAtMs ?: now)).coerceAtLeast(0),
            personRecentlyLost = lostAge != null && lostAge <= profile.attentionHoldMs + profile.searchMs)

        val objectTarget = AttentionManager.interestingObject(living, perception, now, profile.minimumDwellMs)
        val (kind, reason, priority) = BehaviorArbiter.choose(world, living, healthy, objectTarget, lostAge, now, profile)
        val changed = old.behavior.kind != kind || old.behavior.reason != reason
        val behavior = BehaviorInfo(kind, priority, reason, if (changed) now else old.behavior.sinceMs,
            when (kind) { BehaviorKind.SEARCH -> living.lostAtMs?.plus(profile.attentionHoldMs + profile.searchMs)
                BehaviorKind.LOOK_AROUND, BehaviorKind.INSPECT_OBJECT -> if (changed) now + maxOf(2500, profile.minimumDwellMs) else old.behavior.deadlineMs
                else -> null })
        val activeKinds = setOf(BehaviorKind.LOOK_AROUND, BehaviorKind.INSPECT_OBJECT, BehaviorKind.EXPLORE_MOCK, BehaviorKind.APPROACH_MOCK, BehaviorKind.BACK_AWAY_MOCK)
        if (kind in activeKinds) living = living.copy(activityUsedMs = (living.activityUsedMs + elapsed).coerceAtMost(profile.activityBudgetMs),
            nextActivityAtMs = if (changed) now + profile.activityCooldownMs else living.nextActivityAtMs)
        if (changed && kind in setOf(BehaviorKind.EXPLORE_MOCK, BehaviorKind.APPROACH_MOCK, BehaviorKind.BACK_AWAY_MOCK))
            living = living.copy(bodyProposalSequence = living.bodyProposalSequence + 1)
        val attending = kind in setOf(BehaviorKind.TRACK_PERSON, BehaviorKind.ATTEND, BehaviorKind.SEARCH, BehaviorKind.APPROACH_MOCK, BehaviorKind.BACK_AWAY_MOCK)
        val strength = when (kind) { BehaviorKind.TRACK_PERSON, BehaviorKind.APPROACH_MOCK, BehaviorKind.BACK_AWAY_MOCK -> target?.confidence ?: 0.0; BehaviorKind.ATTEND -> .6; BehaviorKind.SEARCH -> .35 * (1 - ((lostAge ?: 0) - profile.attentionHoldMs).toDouble() / profile.searchMs).coerceIn(0.0, 1.0); else -> 0.0 }
        val objectAttending = kind == BehaviorKind.INSPECT_OBJECT
        val gazeTarget = if (objectAttending) objectTarget else target.takeIf { attending }
        var x = ((gazeTarget?.boundingBox?.centerX ?: .5) * 2 - 1).coerceIn(-1.0, 1.0)
        var y = ((gazeTarget?.boundingBox?.centerY ?: .5) * 2 - 1).coerceIn(-.7, .7)
        if (kind == BehaviorKind.SEARCH) x = kotlin.math.sin((now - behavior.sinceMs) / 400.0 + kotlin.math.asin((x / .75).coerceIn(-1.0, 1.0))) * .75
        if (kind in setOf(BehaviorKind.LOOK_AROUND, BehaviorKind.EXPLORE_MOCK)) x = kotlin.math.sin((now - behavior.sinceMs) / 900.0) * .65
        val activeNavigation = world.navigation.status in setOf(NavigationStatus.PLANNING, NavigationStatus.MOVING) &&
            world.task.currentSkill in setOf("go_to", "approach", "back_away", "rotate_to", "search", "explore", "follow") &&
            world.navigation.target?.let { it.location != null || now - it.lastSeenAtMs in 0..20_000 } == true
        if (kind == BehaviorKind.USER_TASK && activeNavigation && world.navigation.target?.direction != null) {
            x = when (world.navigation.target!!.direction) { Direction.LEFT -> -.6; Direction.RIGHT -> .6; else -> 0.0 }; y = 0.0
        }
        // Smooth target handoff and avoid direction chatter at center boundaries.
        val dt = ((now - (old.lastTickAtMs ?: now)).coerceIn(0, 500) / 350.0).coerceIn(0.0, 1.0)
        val gazeX = old.attention.gazeX + (x - old.attention.gazeX) * dt
        val gazeY = old.attention.gazeY + (y - old.attention.gazeY) * dt
        val direction = when { gazeX < -.25 -> Direction.LEFT; gazeX > .25 -> Direction.RIGHT; abs(gazeX) < .15 -> Direction.CENTER; else -> old.attention.direction }
        val type = when { attending -> AttentionType.PERSON; objectAttending -> AttentionType.OBJECT
            kind == BehaviorKind.USER_TASK && world.interaction.userSpeaking -> AttentionType.SOUND
            kind == BehaviorKind.USER_TASK && activeNavigation -> AttentionType.TASK_TARGET
            kind == BehaviorKind.LOOK_AROUND -> AttentionType.DIRECTION; else -> AttentionType.NONE }
        val targetId = when (type) { AttentionType.PERSON -> target?.id; AttentionType.OBJECT -> objectTarget?.id; AttentionType.TASK_TARGET -> world.navigation.target?.id; else -> null }
        val attention = AttentionInfo(type, targetId, direction, if (objectAttending) objectTarget?.confidence ?: 0.0 else strength, reason,
            if (old.attention.type != type || old.attention.targetId != targetId) now else old.attention.sinceMs, now, gazeX, gazeY)
        if (kind == BehaviorKind.IDLE && lostAge != null) {
            living = living.copy(trackedPerson = null, seenPersonFrames = 0, lostAtMs = null)
            perception = perception.copy(personFirstSeenAtMs = null, personLastSeenAtMs = null, personTrackingDurationMs = 0, personRecentlyLost = false)
        }
        val head = if (type in setOf(AttentionType.PERSON, AttentionType.OBJECT) && now - attention.sinceMs >= 700) direction else Direction.CENTER
        val socialAllowed = healthy && !living.paused && living.enabled && !world.safety.motionStopLatch &&
            world.system.runtimeState == SystemState.READY && world.task.currentTask == null &&
            world.interaction.interactionState == InteractionState.IDLE && !world.interaction.userSpeaking
        // Short-term image continuity only: a returning person is never a recognized identity.
        val returning = socialAllowed && newFrame && living.seenPersonFrames >= 2 && type == AttentionType.PERSON &&
            old.attention.type != AttentionType.PERSON && old.lastPersonSeenAtMs > 0 &&
            now - old.lastPersonSeenAtMs >= 3000 &&
            (old.lastSocialGreetingAtMs == 0L || now - old.lastSocialGreetingAtMs >= 30_000)
        living = living.copy(attention = attention, behavior = behavior, mockHeadDirection = head,
            lastPersonSeenAtMs = if (healthy && newFrame && living.seenPersonFrames >= 2 && perception.personVisible == true) now else old.lastPersonSeenAtMs,
            lastSocialGreetingAtMs = if (returning) now else old.lastSocialGreetingAtMs,
            socialGreetingUntilMs = when { !socialAllowed || type != AttentionType.PERSON -> 0; returning -> now + 1200; else -> old.socialGreetingUntilMs })
        // Screen targets retain direction and expiry, never invented metric coordinates.
        val observedTargets = if (newFrame) (living.trackedObjects + listOfNotNull(living.trackedPerson.takeIf { perception.personVisible == true }))
            .mapNotNull { obj -> obj.id?.let { NavTarget(it, obj.className, direction = obj.position, lastSeenAtMs = obj.lastSeenAtMs ?: now) } } else emptyList()
        val ids = observedTargets.map { it.id }.toSet()
        val remembered = world.navigation.lastKnownTargets.filter { it.id !in ids && (it.location != null || now - it.lastSeenAtMs in 0..20_000) }
        return world.copy(perception = perception, navigation = world.navigation.copy(lastKnownTargets = (observedTargets + remembered).take(16)), living = living.copy(face = FaceEngine.update(world, living, now)))
    }
}

object AttentionManager {
    fun interestingObject(living: LivingInfo, perception: PerceptionInfo, now: Long, dwellMs: Long = 1500): DetectedObject? {
        fun score(item: DetectedObject): Double {
            val novelty = kotlin.math.exp(-(now - (item.firstSeenAtMs ?: now)).coerceAtLeast(0) / 8000.0)
            return item.confidence * .5 + living.pet.curiosity * .2 + novelty * .25 + if (perception.motionDetected == true) .05 else 0.0
        }
        val current = living.trackedObjects.firstOrNull { it.id == living.attention.targetId }
        if (current != null && now - living.attention.sinceMs < dwellMs) return current
        return living.trackedObjects.maxByOrNull(::score)?.takeIf { score(it) >= .55 }
    }
}

object BehaviorArbiter {
    fun choose(world: WorldState, living: LivingInfo, healthy: Boolean, item: DetectedObject?, lostAge: Long?, now: Long, p: PersonalityProfile): Triple<BehaviorKind, String, Int> {
        val old = world.living.behavior
        val budget = living.activityUsedMs < p.activityBudgetMs
        val ready = budget && now >= living.nextActivityAtMs
        val safety = world.system.runtimeState in setOf(SystemState.EMERGENCY, SystemState.FAULT) || world.body.obstacleBlocked
        val person = living.trackedPerson
        val confirmed = healthy && person != null && living.seenPersonFrames >= 2 && lostAge == null
        val mock = living.mockMotionEnabled && world.body.bodyType == BodyType.MOCK && world.body.bodyConnected && world.body.pose.simulated && world.body.motionState == BodyState.STOPPED && living.pet.energy > .25
        return when {
            safety -> Triple(BehaviorKind.SAFETY, "SAFETY_OVERRIDE", 0)
            !living.enabled || living.paused -> Triple(BehaviorKind.PAUSED, if (living.paused) "STOP_PAUSED" else "BACKGROUND", 0)
            world.system.runtimeState == SystemState.SLEEP || (world.phone.batteryPercent?.let { it <= 10 } == true) || living.pet.energy < .12 -> Triple(BehaviorKind.REST, "LOW_ENERGY", 1)
            world.interaction.userSpeaking || world.interaction.interactionState == InteractionState.LISTENING || world.interaction.interactionState == InteractionState.SPEAKING || (living.userIntentAtMs > 0 && now - living.userIntentAtMs < 1500) -> Triple(BehaviorKind.USER_TASK, "EXPLICIT_INTERACTION", 2)
            world.task.currentTask != null && !world.task.autonomous -> Triple(BehaviorKind.USER_TASK, "CURRENT_TASK", 3)
            world.task.currentTask != null && world.task.autonomous -> Triple(old.kind, old.reason, 4)
            confirmed && ready && mock && now - living.attention.sinceMs >= 1600 && person!!.boundingBox.area > .55 -> Triple(BehaviorKind.BACK_AWAY_MOCK, "PERSON_CLOSE_SIMULATED", 4)
            confirmed && ready && mock && now - living.attention.sinceMs >= 1600 && person!!.boundingBox.area < .18 && living.pet.socialNeed > .35 -> Triple(BehaviorKind.APPROACH_MOCK, "SOCIAL_APPROACH_SIMULATED", 4)
            confirmed && ready && item != null && now - (person!!.firstSeenAtMs ?: now) > 20_000 && now - (item.firstSeenAtMs ?: now) < 3000 -> Triple(BehaviorKind.INSPECT_OBJECT, "NEW_OBJECT_CURIOSITY", 4)
            confirmed -> Triple(BehaviorKind.TRACK_PERSON, "PERSON_CONFIRMED", 4)
            healthy && person != null && lostAge != null && lostAge <= p.attentionHoldMs -> Triple(BehaviorKind.ATTEND, "PERSON_LOST_HOLD", 4)
            healthy && person != null && lostAge != null && lostAge <= p.attentionHoldMs + p.searchMs -> Triple(BehaviorKind.SEARCH, "PERSON_LOST_SEARCH", 4)
            healthy && living.seenPersonFrames == 1 -> Triple(BehaviorKind.OBSERVE, "PERSON_DEBOUNCE", 4)
            old.kind in setOf(BehaviorKind.LOOK_AROUND, BehaviorKind.INSPECT_OBJECT) && old.deadlineMs?.let { now < it } == true && budget && (old.kind != BehaviorKind.INSPECT_OBJECT || item != null) -> Triple(old.kind, old.reason, 4)
            healthy && ready && item != null -> Triple(BehaviorKind.INSPECT_OBJECT, "NEW_OBJECT_CURIOSITY", 4)
            healthy && ready && mock && living.pet.boredom > .7 && living.pet.curiosity > .65 -> Triple(BehaviorKind.EXPLORE_MOCK, "BORED_EXPLORATION_SIMULATED", 4)
            ready && living.pet.boredom > .45 && living.pet.curiosity > .4 -> Triple(BehaviorKind.LOOK_AROUND, "CURIOSITY_SCAN", 4)
            else -> Triple(BehaviorKind.IDLE, if (healthy) "NO_TARGET" else "VISION_UNKNOWN", 5)
        }
    }
}

object FaceMapping {
    fun parameters(world: WorldState, living: LivingInfo): FaceParameters {
        val p = living.pet
        val rest = living.behavior.kind == BehaviorKind.REST
        val paused = living.behavior.kind in setOf(BehaviorKind.SAFETY, BehaviorKind.PAUSED)
        return FaceParameters(gazeX = living.attention.gazeX, gazeY = living.attention.gazeY,
            openness = if (rest) .35 + p.energy * .2 else (.72 + p.arousal * .25 + p.curiosity * .12).coerceIn(.4, 1.0),
            scale = (.95 + p.arousal * .08).coerceIn(.9, 1.1), intensity = (.2 + p.curiosity * .3 + p.arousal * .25).coerceIn(0.0, 1.0),
            blinkIntervalMs = (6500 - p.arousal * 2500 + if (rest) 2000 else 0).toLong(), blinkDurationMs = if (rest) 220 else 140,
            transitionMs = if (living.behavior.kind == BehaviorKind.SEARCH) 550 else 350,
            microMotion = if (paused || world.task.currentTask != null) 0.0 else .1 + p.curiosity * .25,
            reason = "${living.behavior.reason}; ${living.attention.type}; curiosity=${"%.2f".format(java.util.Locale.ROOT, p.curiosity)} arousal=${"%.2f".format(java.util.Locale.ROOT, p.arousal)}")
    }
}
