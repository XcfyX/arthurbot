package dev.mibot.core

import dev.mibot.core.behavior.*
import dev.mibot.core.scale.CompletedEvent
import dev.mibot.core.state.*
import dev.mibot.core.voice.TtsQueue
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.*

/**
 * Phase 1 acceptance groups ①..⑤ from §3 of the frozen face work order.
 *
 * The tests are written against the frozen contracts, not against the implementation details:
 * ① 60-row catalogue, ② low-battery hysteresis, ③ weighing tiers + 900ms lock,
 * ④ nav/full person gates and no re-pop, ⑤ 650ms speech stagger + S_ABORT.
 */
class FacePhase1Test {

    // ------------------------------------------------------------------ ① catalogue

    @Test fun catalogueHasExactlySixtyRowsAndRetiredNumbersStayGone() {
        val entries = FaceExpressionCatalog.entries
        assertEquals(60, entries.size)
        assertEquals(60, FaceExpression.entries.size)
        assertEquals(FaceExpression.entries.toSet(), entries.map { it.expression }.toSet())
        assertEquals(59, entries.map { it.number }.toSet().size)
        assertTrue(entries.none { it.number in FaceExpressionCatalog.RETIRED_NUMBERS })
        assertTrue((1..22).all { number -> FaceExpressionCatalog.byNumber(number).isNotEmpty() })
        assertEquals(setOf(FaceExpression.IDLE, FaceExpression.TRACKING),
            FaceExpressionCatalog.byNumber(22).map { it.expression }.toSet())

        val idle = FaceExpressionCatalog.specFor(FaceExpression.IDLE)
        val tracking = FaceExpressionCatalog.specFor(FaceExpression.TRACKING)
        assertEquals(idle.eyes, tracking.eyes)
        assertEquals(FacePriority.P5, tracking.priority)

        assertEquals(FacePriority.P0, FaceExpressionCatalog.priorityOf(FaceExpression.ALERT))
        assertEquals(FacePriority.P1, FaceExpressionCatalog.priorityOf(FaceExpression.SYSTEM_FAULT))
        assertEquals(FacePriority.P2, FaceExpressionCatalog.priorityOf(FaceExpression.LISTENING))
        assertEquals(FacePriority.P3, FaceExpressionCatalog.priorityOf(FaceExpression.GUIDE_GLANCE))
        assertEquals(FacePriority.P4, FaceExpressionCatalog.priorityOf(FaceExpression.PET_BLISS))

        val alert = FaceExpressionCatalog.specFor(FaceExpression.ALERT)
        assertEquals(OverlayType.EXCLAMATION, alert.overlay.type)
        assertEquals(OverlayAnchor.TOP_CENTER, alert.overlay.anchor)
        assertEquals("!", alert.overlay.text)
        assertEquals(MouthShape.ARC, alert.mouth.shape)

        val sleepy = FaceExpressionCatalog.specFor(FaceExpression.SLEEPY)
        assertEquals(OverlayType.ZZZ, sleepy.overlay.type)
        assertEquals(3600L, sleepy.overlay.periodMs)
        assertEquals(.18, sleepy.eyes.left.heightRatio)

        val listening = FaceExpressionCatalog.specFor(FaceExpression.LISTENING)
        assertEquals(OverlayType.VOICE_WAVE_ARC, listening.overlay.type)
        assertEquals(OverlayAnchor.BOTTOM_CENTER, listening.overlay.anchor)

        val shutter = FaceExpressionCatalog.specFor(FaceExpression.PHOTO_SHUTTER)
        assertTrue(shutter.suppressBlink)
        assertTrue(shutter.eyes.left.shutterBlink)
        assertEquals(OverlayType.VIEWFINDER_CORNERS, shutter.overlay.type)

        assertEquals(FaceRollout.DEFERRED, FaceExpressionCatalog.specFor(FaceExpression.SPEECH_INTERRUPTED).rollout)
        assertEquals(FaceRollout.DEFERRED, FaceExpressionCatalog.specFor(FaceExpression.NAV_RETURNING).rollout)
        assertEquals(FaceRollout.DEFERRED, FaceExpressionCatalog.specFor(FaceExpression.CHARGING_COZY).rollout)
        assertEquals(FaceRollout.DEFERRED, FaceExpressionCatalog.specFor(FaceExpression.MISCHIEVOUS_GRIN).rollout)
        assertEquals(FaceRollout.DEFERRED, FaceExpressionCatalog.specFor(FaceExpression.SPEECHLESS_DOTS).rollout)
        assertEquals(FaceRollout.PARTIAL, FaceExpressionCatalog.specFor(FaceExpression.AWE_STARSTRUCK).rollout)
        assertEquals(FaceRollout.PARTIAL, FaceExpressionCatalog.specFor(FaceExpression.LOVE_ADORE).rollout)
        assertEquals(FaceRollout.PENDING, FaceExpressionCatalog.specFor(FaceExpression.MIC_NOISE_STRAIN).rollout)
        assertEquals(FaceTint.AMBER_ALERT, FaceExpressionCatalog.specFor(FaceExpression.OVERHEAT_PANT).tint)
        assertEquals(EyeShape.STAR_4, FaceExpressionCatalog.specFor(FaceExpression.AWE_STARSTRUCK).eyes.left.shape)
        assertEquals(EyeShape.HEART, FaceExpressionCatalog.specFor(FaceExpression.LOVE_ADORE).eyes.left.shape)
    }

    // ------------------------------------------------------------------ ② low battery

    private fun lowTick(previous: FaceParameters, now: Long, percent: Int, charging: Boolean = false): FaceParameters {
        val living = LivingInfo(face = previous)
        val world = WorldState(living = living, phone = PhoneInfo(batteryPercent = percent, charging = charging))
        return FaceEngine.update(world, living, now, FaceEngineExtras(battery = BatterySignal(percent, charging)))
    }

    @Test fun lowBatteryNeedsThreeSecondsToEnterAndExitsOnRecoveryOrCharging() {
        var face = lowTick(FaceParameters(), 1_000, 20)
        assertFalse(face.lowBattery.active)
        assertEquals(1_000L, face.lowBattery.belowSinceMs)

        face = lowTick(face, 3_999, 20)
        assertFalse(face.lowBattery.active)

        face = lowTick(face, 4_000, 20)
        assertTrue(face.lowBattery.active)
        assertEquals(0f, face.lowBattery.severity)

        face = lowTick(face, 5_000, 10)
        assertTrue(face.lowBattery.active)
        assertEquals(1f, face.lowBattery.severity)
        val baseline = FaceMapping.parameters(WorldState(), LivingInfo())
        assertTrue(face.scale < baseline.scale)
        assertTrue(face.blinkIntervalMs > baseline.blinkIntervalMs)

        // recovery: ≥25% for 3000ms
        face = lowTick(face, 6_000, 25)
        assertTrue(face.lowBattery.active)
        assertEquals(6_000L, face.lowBattery.recoverSinceMs)
        face = lowTick(face, 8_999, 25)
        assertTrue(face.lowBattery.active)
        face = lowTick(face, 9_000, 25)
        assertFalse(face.lowBattery.active)

        // 21%~24% is inside the hysteresis gap and must not recover
        face = lowTick(face, 10_000, 20)
        face = lowTick(face, 13_000, 20)
        assertTrue(face.lowBattery.active)
        face = lowTick(face, 13_500, 21)
        face = lowTick(face, 23_000, 21)
        assertTrue(face.lowBattery.active)

        // charging: 1500ms, independent of percent
        face = lowTick(face, 24_000, 20, charging = true)
        assertTrue(face.lowBattery.active)
        assertEquals(24_000L, face.lowBattery.chargingSinceMs)
        face = lowTick(face, 25_499, 20, charging = true)
        assertTrue(face.lowBattery.active)
        face = lowTick(face, 25_500, 20, charging = true)
        assertFalse(face.lowBattery.active)
    }

    // ------------------------------------------------------------------ ③ weighing tiers + lock

    private fun event(
        sequence: Long = 1L,
        vsWeight: Double? = 0.0,
        vsFat: Double? = 0.0,
        count: Int = 3,
        consecutive: Boolean = false,
        narration: String = "体重 70.0 公斤。",
    ) = CompletedEvent(sequence, "record-$sequence", 1_000,
        weightKg = 70.0, bodyFatPercent = 20.0, hasResistance = true,
        vsLastWeight = vsWeight, vsLastFat = vsFat, recordCount30 = count,
        consecutiveFatImprove = consecutive, narrationText = narration)

    @Test fun weighingTiersUseFatFirstThenTheWeightNoiseBandAndFirstWeighIsSuccess() {
        assertEquals(WeighTier.STABLE, WeighCardTier.classify(event(vsWeight = null, vsFat = null)))
        assertEquals(WeighTier.IMPROVED, WeighCardTier.classify(event(vsFat = -.5, vsWeight = .1)))
        assertEquals(WeighTier.WORSE, WeighCardTier.classify(event(vsFat = .5, vsWeight = -.1)))

        // Fat inside [-0.25,+0.25] is noise; weight decides at +/-0.2kg, inclusive edges stay STABLE.
        assertEquals(WeighTier.IMPROVED, WeighCardTier.classify(event(vsFat = -.1, vsWeight = -.25)))
        assertEquals(WeighTier.WORSE, WeighCardTier.classify(event(vsFat = .1, vsWeight = .21)))
        assertEquals(WeighTier.STABLE, WeighCardTier.classify(event(vsFat = .0, vsWeight = -.19)))
        assertEquals(WeighTier.IMPROVED, WeighCardTier.classify(event(vsFat = -.25, vsWeight = -.3)))
        assertEquals(WeighTier.WORSE, WeighCardTier.classify(event(vsFat = .25, vsWeight = .21)))

        // No fat baseline: weight alone at +/-0.2kg.
        assertEquals(WeighTier.IMPROVED, WeighCardTier.classify(event(vsFat = null, vsWeight = -.3)))
        assertEquals(WeighTier.WORSE, WeighCardTier.classify(event(vsFat = null, vsWeight = .3)))
        assertEquals(WeighTier.STABLE, WeighCardTier.classify(event(vsFat = null, vsWeight = -.2)))

        val firstWeigh = SplitCardChoreographer()
        var out = firstWeigh.update(CardFrameInput(now = 1_000, personPresent = true,
            completed = event(sequence = 1, vsWeight = null, vsFat = null)))
        assertEquals(CardSegment.S1_ENTER_GUIDE, out.segment)
        out = firstWeigh.update(CardFrameInput(now = 1_550, personPresent = true))
        assertEquals(FaceExpression.SUCCESS, out.cardExpression)
    }

    @Test fun weighingCardWaitsForWeighingEndAndHoldsTheNegativeReactionFor900ms() {
        val sink = RecordingSink()
        val choreographer = SplitCardChoreographer(sink)
        val worse = event(sequence = 1, vsFat = .5, vsWeight = .4, count = 1)

        var out = choreographer.update(CardFrameInput(now = 1_000, personPresent = true, weighing = true, completed = worse))
        assertEquals(CardSegment.PRE_WAIT, out.segment)
        assertNull(out.card)
        assertNull(out.cardExpression)

        out = choreographer.update(CardFrameInput(now = 1_000, personPresent = true, weighing = false, completed = worse))
        assertEquals(CardSegment.S1_ENTER_GUIDE, out.segment)
        assertEquals(SplitCardKind.WEIGH, out.card!!.kind)
        assertEquals(WeighTier.WORSE, out.card!!.weighTier)
        assertEquals(FaceExpression.GUIDE_GLANCE, out.cardExpression)
        assertEquals(0.40, out.cardGazeLockX!!)

        out = choreographer.update(CardFrameInput(now = 1_549, personPresent = true))
        assertEquals(CardSegment.S1_ENTER_GUIDE, out.segment)
        out = choreographer.update(CardFrameInput(now = 1_550, personPresent = true))
        assertEquals(CardSegment.S2_RESULT_REACT, out.segment)
        assertEquals(FaceExpression.EMPATHETIC_SAD, out.cardExpression)
        assertTrue(out.cardAtomicLock)
        assertEquals(2_450L, out.atomicLockUntilMs)

        out = choreographer.update(CardFrameInput(now = 2_000, personPresent = true))
        assertEquals(FaceExpression.EMPATHETIC_SAD, out.cardExpression)
        assertTrue(out.cardAtomicLock)
        out = choreographer.update(CardFrameInput(now = 2_450, personPresent = true))
        assertEquals(CardSegment.S3_HOLD, out.segment)
        assertEquals(FaceExpression.ENCOURAGING, out.cardExpression)
        assertFalse(out.cardAtomicLock)

        // A second completion during the card does not open a second card (single-card mutex).
        out = choreographer.update(CardFrameInput(now = 2_600, personPresent = true,
            completed = event(sequence = 2, vsFat = -.8, vsWeight = -.8)))
        assertEquals(CardSegment.S3_HOLD, out.segment)
        assertEquals(1L, out.card!!.cardId)
    }

    @Test fun faceEngineAtomicLockBeatsHigherPriorityCandidatesAndExpiresAt900ms() {
        var face = FaceParameters()
        var living = LivingInfo(face = face)
        var world = WorldState(living = living)
        face = FaceEngine.update(world, living, 1_550,
            FaceEngineExtras(cardExpression = FaceExpression.EMPATHETIC_SAD, cardAtomicLock = true))
        assertEquals(FaceExpression.EMPATHETIC_SAD, face.expression)
        assertEquals(2_450L, face.atomicLockUntilMs)

        living = LivingInfo(face = face)
        world = WorldState(living = living, perception = PerceptionInfo(cameraHealthy = false))
        val stillSad = FaceEngine.update(world, living, 2_000,
            FaceEngineExtras(cardExpression = FaceExpression.ENCOURAGING))
        assertEquals(FaceExpression.EMPATHETIC_SAD, stillSad.expression)
        assertEquals(2_450L, stillSad.atomicLockUntilMs)

        living = LivingInfo(face = stillSad)
        world = WorldState(living = living)
        val released = FaceEngine.update(world, living, 2_450,
            FaceEngineExtras(cardExpression = FaceExpression.ENCOURAGING))
        assertEquals(FaceExpression.ENCOURAGING, released.expression)
        assertEquals(0L, released.atomicLockUntilMs)
    }

    // ------------------------------------------------------------------ ④ person gates

    private fun nav(status: NavigationStatus, target: NavTarget? = null) =
        NavigationInfo(status = status, target = target)

    @Test fun navArrivalAndFullBatteryDropWithoutPersonAndFullBatteryNeverRePops() {
        val target = NavTarget("nav-1", "厨房")
        val metrics = NavArrivalMetrics { _ -> NavArrivalFields("厨房", 12_000, .8) }
        val navCards = SplitCardChoreographer(navMetrics = metrics)
        var out = navCards.update(CardFrameInput(now = 1_000, personPresent = true, navigation = nav(NavigationStatus.MOVING, target)))
        assertEquals(CardSegment.IDLE, out.segment)

        // ARRIVED rising edge without a person: drop, no card, no queued replay.
        out = navCards.update(CardFrameInput(now = 2_000, personPresent = false, navigation = nav(NavigationStatus.ARRIVED, target)))
        assertEquals(CardSegment.IDLE, out.segment)
        assertNull(out.card)
        out = navCards.update(CardFrameInput(now = 3_000, personPresent = true, navigation = nav(NavigationStatus.ARRIVED, target)))
        assertEquals(CardSegment.IDLE, out.segment)
        assertNull(out.card)

        // Re-arm only on a new MOVING -> ARRIVED edge with a person present.
        out = navCards.update(CardFrameInput(now = 4_000, personPresent = true, navigation = nav(NavigationStatus.MOVING, target)))
        out = navCards.update(CardFrameInput(now = 5_000, personPresent = true, navigation = nav(NavigationStatus.ARRIVED, target)))
        assertEquals(CardSegment.S1_ENTER_GUIDE, out.segment)
        assertEquals(SplitCardKind.NAV_ARRIVAL, out.card!!.kind)
        assertEquals("厨房", out.card!!.destination)
        assertEquals(12_000L, out.card!!.elapsedMs)
        assertEquals(.8, out.card!!.distanceM)
        out = navCards.update(CardFrameInput(now = 15_000, personPresent = true, navigation = nav(NavigationStatus.ARRIVED, target)))
        assertEquals(CardSegment.S4_DISMISS_FAREWELL, out.segment)

        // FAILED / CANCELLED never pop a card and become full-screen FAILED.
        val failed = SplitCardChoreographer()
        failed.update(CardFrameInput(now = 1_000, personPresent = true, navigation = nav(NavigationStatus.MOVING, target)))
        out = failed.update(CardFrameInput(now = 2_000, personPresent = true, navigation = nav(NavigationStatus.FAILED, target)))
        assertEquals(CardSegment.IDLE, out.segment)
        assertNull(out.card)
        assertEquals(FaceExpression.FAILED, out.fullScreenExpression)

        // Full battery: no person at the edge consumes it for the whole charging session.
        val full = SplitCardChoreographer()
        out = full.update(CardFrameInput(now = 1_000, personPresent = false, battery = BatterySignal(100, true)))
        assertTrue(out.fullCardConsumed)
        assertNull(out.card)
        out = full.update(CardFrameInput(now = 2_000, personPresent = true, battery = BatterySignal(100, true)))
        assertNull(out.card)
        out = full.update(CardFrameInput(now = 3_000, personPresent = true, battery = BatterySignal(99, false)))
        assertFalse(out.fullCardConsumed)
        out = full.update(CardFrameInput(now = 4_000, personPresent = true, battery = BatterySignal(100, true)))
        assertEquals(CardSegment.S1_ENTER_GUIDE, out.segment)
        assertEquals(SplitCardKind.FULL_BATTERY, out.card!!.kind)
        out = full.update(CardFrameInput(now = 11_000, personPresent = true, battery = BatterySignal(100, true)))
        assertEquals(CardSegment.S4_DISMISS_FAREWELL, out.segment)
        out = full.update(CardFrameInput(now = 11_750, personPresent = true, battery = BatterySignal(100, true)))
        assertEquals(CardSegment.IDLE, out.segment)
        assertNull(out.card)
    }

    @Test fun weighingCardDismissesAfterFourSecondsWithoutAPerson() {
        val choreographer = SplitCardChoreographer()
        choreographer.update(CardFrameInput(now = 5_000, personPresent = false, completed = event(sequence = 1)))
        var out = choreographer.update(CardFrameInput(now = 8_999, personPresent = false))
        assertNotEquals(CardSegment.S4_DISMISS_FAREWELL, out.segment)
        out = choreographer.update(CardFrameInput(now = 9_000, personPresent = false))
        assertEquals(CardSegment.S4_DISMISS_FAREWELL, out.segment)
        out = choreographer.update(CardFrameInput(now = 9_750, personPresent = false))
        assertEquals(CardSegment.IDLE, out.segment)
    }

    // ------------------------------------------------------------------ ⑤ speech stagger + abort

    private class RecordingSink : CardSpeechSink {
        val enqueued = mutableListOf<Pair<String, TtsQueue.Priority>>()
        val cancelled = mutableListOf<Long>()
        var nextId = 1L
        var currentId: Long? = null
        override fun enqueue(text: String, priority: TtsQueue.Priority, nowMs: Long): Long {
            enqueued += text to priority
            val id = nextId++
            currentId = id
            return id
        }
        override fun cancelIfCurrent(id: Long) {
            if (currentId == id) {
                cancelled += id
                currentId = null
            }
        }
    }

    @Test fun speechLeaves650msAfterS2AndIsSplitUnder120CharsThenAbortCancelsThisCardOnly() {
        val sink = RecordingSink()
        val choreographer = SplitCardChoreographer(sink)
        val narration = "体重 70.5 公斤，体脂 20.1%。" + "比上次体重下降 0.3 公斤，体脂下降 0.4%。".repeat(5)
        val stable = event(sequence = 1, vsFat = -.1, vsWeight = -.1, count = 1, narration = narration)

        var out = choreographer.update(CardFrameInput(now = 1_000, personPresent = true, completed = stable))
        assertEquals(CardSegment.S1_ENTER_GUIDE, out.segment)
        out = choreographer.update(CardFrameInput(now = 1_550, personPresent = true))
        assertEquals(CardSegment.S2_RESULT_REACT, out.segment)
        out = choreographer.update(CardFrameInput(now = 2_199, personPresent = true))
        assertTrue(sink.enqueued.isEmpty())
        assertNull(out.speech)

        out = choreographer.update(CardFrameInput(now = 2_200, personPresent = true))
        assertNotNull(out.speech)
        assertEquals(1L, out.speech!!.cardId)
        assertTrue(out.speech!!.text.length > 120)
        assertTrue(sink.enqueued.isNotEmpty())
        assertTrue(sink.enqueued.all { it.first.length <= CardSpeechText.MAX_CHARS })

        val lastId = assertNotNull(sink.currentId)
        out = choreographer.update(CardFrameInput(now = 2_500, personPresent = true, stopLatched = true))
        assertEquals(CardSegment.S_ABORT, out.segment)
        assertNull(out.card)
        assertTrue(sink.cancelled.contains(lastId))

        out = choreographer.update(CardFrameInput(now = 2_600, personPresent = true))
        assertEquals(CardSegment.IDLE, out.segment)
        assertNull(out.card)
    }

    @Test fun stopDuringS2NeverQueuesSpeechAndNavAbortDoesNotCancelForeignSpeech() {
        val sink = RecordingSink()
        val choreographer = SplitCardChoreographer(sink)
        choreographer.update(CardFrameInput(now = 1_000, personPresent = true, completed = event(sequence = 1)))
        var out = choreographer.update(CardFrameInput(now = 2_199, personPresent = true, stopLatched = true))
        assertEquals(CardSegment.S_ABORT, out.segment)
        assertTrue(sink.enqueued.isEmpty())
        assertTrue(sink.cancelled.isEmpty())

        val target = NavTarget("nav-1", "厨房")
        sink.currentId = 999L
        val nav = SplitCardChoreographer(sink)
        nav.update(CardFrameInput(now = 1_000, personPresent = true, navigation = nav(NavigationStatus.MOVING, target)))
        out = nav.update(CardFrameInput(now = 2_000, personPresent = true, navigation = nav(NavigationStatus.ARRIVED, target)))
        assertEquals(CardSegment.S1_ENTER_GUIDE, out.segment)
        out = nav.update(CardFrameInput(now = 2_500, personPresent = true,
            navigation = nav(NavigationStatus.ARRIVED, target), stopLatched = true))
        assertEquals(CardSegment.S_ABORT, out.segment)
        assertEquals(999L, sink.currentId)
        assertTrue(sink.cancelled.isEmpty())
    }

    @Test fun speechSplitNeverExceedsTheTtsQueueLimit() {
        val longClause = "一".repeat(250)
        val chunks = CardSpeechText.split(longClause)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= CardSpeechText.MAX_CHARS })

        val commas = "，".repeat(80)
        val commaChunks = CardSpeechText.split("词语${commas}词语")
        assertTrue(commaChunks.all { it.length <= CardSpeechText.MAX_CHARS })
        assertTrue(commaChunks.isNotEmpty())
    }

    // ------------------------------------------------------------------ extras + G0..G3

    @Test fun extrasDriveTheNewRowsAndGazeLocksFollowG0G1G3() {
        val photo = FaceEngine.update(WorldState(), WorldState().living, 1_000,
            FaceEngineExtras(photoShutterAtMs = 900))
        assertEquals(FaceExpression.PHOTO_SHUTTER, photo.expression)
        assertEquals(0L, photo.blinkIntervalMs)
        assertEquals(1.0, photo.blink.openness)
        assertEquals(OverlayType.VIEWFINDER_CORNERS, photo.overlay.type)

        assertEquals(FaceExpression.GLARE_SQUINT, FaceEngine.update(WorldState(), WorldState().living, 1_000,
            FaceEngineExtras(glareAtMs = 900)).expression)
        assertEquals(FaceExpression.PET_BLISS, FaceEngine.update(WorldState(), WorldState().living, 1_000,
            FaceEngineExtras(touchPetActive = true)).expression)

        val talking = WorldState(interaction = InteractionInfo(userSpeaking = true))
        assertEquals(FaceExpression.WHISPER_HUSH, FaceEngine.update(talking, talking.living, 1_000,
            FaceEngineExtras(isNightHours = true)).expression)

        val listening = WorldState(interaction = InteractionInfo(InteractionState.LISTENING))
        assertEquals(FaceExpression.MIC_NOISE_STRAIN, FaceEngine.update(listening, listening.living, 1_000,
            FaceEngineExtras(asrLowConfidenceAtMs = 900)).expression)

        assertEquals(FaceExpression.OVERHEAT_PANT,
            FaceEngine.update(WorldState(phone = PhoneInfo(batteryTemperatureC = 46.0)), LivingInfo(), 1_000).expression)

        val controlled = LivingInfo(control = FaceControl(gazeX = .8, gazeY = .5, gazeUntilMs = 10_000))
        val guided = FaceEngine.update(WorldState(living = controlled), controlled, 1_000,
            FaceEngineExtras(cardGazeLockX = .4))
        assertEquals(.4, guided.gazeX)
        assertEquals(0.0, guided.gazeY)

        val emergency = FaceEngine.update(WorldState(system = SystemInfo(SystemState.EMERGENCY), living = controlled),
            controlled, 1_000)
        assertEquals(0.0, emergency.gazeX)
        assertEquals(0.0, emergency.gazeY)

        val farewell = FaceEngine.update(WorldState(), WorldState().living, 1_000,
            FaceEngineExtras(cardExpression = FaceExpression.FAREWELL_SMILE))
        assertEquals(0.0, farewell.gazeX)
        assertEquals(0.0, farewell.gazeY)

        val thinking = WorldState(interaction = InteractionInfo(InteractionState.THINKING))
        val drift = FaceEngine.update(thinking, thinking.living, 1_000)
        assertEquals(FaceExpression.THINKING, drift.expression)
        assertEquals(.25 + sin(1_000 / 3500.0) * .015, drift.gazeX, 1e-9)
        assertEquals(-.28 + cos(1_000 / 3500.0) * .015, drift.gazeY, 1e-9)
    }
}
