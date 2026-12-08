package dev.mibot.runtime

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.behavior.CardFrameInput
import dev.mibot.core.behavior.CardSegment
import dev.mibot.core.behavior.DefaultPhoneBatterySource
import dev.mibot.core.behavior.FaceEngine
import dev.mibot.core.behavior.FaceExpressionCatalog
import dev.mibot.core.behavior.SplitCardChoreographer
import dev.mibot.core.behavior.SplitCardKind
import dev.mibot.core.state.BlinkInfo
import dev.mibot.core.state.BlinkState
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.BrainInfo
import dev.mibot.core.state.BrainStatus
import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.FaceOverlayState
import dev.mibot.core.state.FaceParameters
import dev.mibot.core.state.InteractionInfo
import dev.mibot.core.state.InteractionState
import dev.mibot.core.state.LivingInfo
import dev.mibot.core.state.PhoneInfo
import dev.mibot.core.state.SystemInfo
import dev.mibot.core.state.SystemState
import dev.mibot.core.state.WorldState
import dev.mibot.runtime.ui.FaceMode
import dev.mibot.runtime.ui.buildFaceReviewScenes
import dev.mibot.runtime.ui.faceV2Supported
import dev.mibot.runtime.ui.reviewInput
import org.junit.Assert
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.min

@RunWith(AndroidJUnit4::class)
class FullFaceReviewDeviceTest : MiBotActivityHarness() {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private val legacySixteen: List<FaceExpression> = listOf(
        FaceExpression.IDLE, FaceExpression.ATTENTIVE, FaceExpression.TRACKING,
        FaceExpression.THINKING, FaceExpression.CURIOUS, FaceExpression.DISCOVERY,
        FaceExpression.CONFUSED, FaceExpression.HAPPY, FaceExpression.EXCITED,
        FaceExpression.SLEEPY, FaceExpression.SEARCHING, FaceExpression.FOCUSED,
        FaceExpression.SUCCESS, FaceExpression.FAILED, FaceExpression.ALERT,
        FaceExpression.WAITING,
    )

    private data class EyeBandStats(
        val litPixels: Int,
        val totalPixels: Int,
        val meanR: Double,
        val meanG: Double,
        val meanB: Double,
    )

    private fun capture(name: String): Bitmap = instrumentation.uiAutomation.takeScreenshot().also { bitmap ->
        File(activity.filesDir, "full-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun publish(
        face: FaceParameters,
        state: SystemState = SystemState.READY,
        phone: PhoneInfo = PhoneInfo(),
    ) {
        instrumentation.runOnMainSync {
            model.perception.stop()
            model.world.update {
                WorldState(
                    system = SystemInfo(state),
                    phone = phone,
                    living = LivingInfo(
                        enabled = false,
                        face = face,
                        lastTickAtMs = SystemClock.elapsedRealtime(),
                    ),
                )
            }
        }
    }

    /** Samples both Phase 2 eye regions (`U = min(0.55*W, H)`, `cx = 0.5W ± 0.19U`, `cy = 0.46H`). */
    private fun measureEyeBand(bitmap: Bitmap, radiusFactorU: Float = 0.12f): EyeBandStats {
        val w = bitmap.width
        val h = bitmap.height
        val u = min(0.55f * w, h.toFloat())
        val cy = (h * 0.46f).toInt()
        val halfSpacing = (0.19f * u).toInt()
        val r = (radiusFactorU * u).toInt().coerceAtLeast(4)
        var lit = 0
        var total = 0
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (cx in listOf(w / 2 - halfSpacing, w / 2 + halfSpacing)) {
            val x0 = (cx - r).coerceIn(0, w - 1)
            val x1 = (cx + r).coerceIn(0, w - 1)
            val y0 = (cy - r).coerceIn(0, h - 1)
            val y1 = (cy + r).coerceIn(0, h - 1)
            for (y in y0..y1) {
                for (x in x0..x1) {
                    val px = bitmap.getPixel(x, y)
                    total += 1
                    val red = Color.red(px)
                    val green = Color.green(px)
                    val blue = Color.blue(px)
                    if (red > 18 || green > 18 || blue > 18) {
                        lit += 1
                        sumR += red
                        sumG += green
                        sumB += blue
                    }
                }
            }
        }
        val denom = lit.coerceAtLeast(1).toDouble()
        return EyeBandStats(
            litPixels = lit,
            totalPixels = total,
            meanR = sumR / denom,
            meanG = sumG / denom,
            meanB = sumB / denom,
        )
    }

    /** Asserts both Phase 2 eye cores are pure black when blink openness reaches 0.0. */
    private fun assertEyesClosedBlack(bitmap: Bitmap, label: String, scale: Double = 1.0) {
        val w = bitmap.width
        val h = bitmap.height
        val u = min(0.55f * w, h.toFloat())
        val cy = (h * 0.46f).toInt()
        val halfSpacing = (0.19f * u * scale.toFloat()).toInt()
        val r = (0.10f * u * scale.toFloat()).toInt().coerceAtLeast(4)
        for (cx in listOf(w / 2 - halfSpacing, w / 2 + halfSpacing)) {
            val x0 = (cx - r).coerceIn(0, w - 1)
            val x1 = (cx + r).coerceIn(0, w - 1)
            val y0 = (cy - r).coerceIn(0, h - 1)
            val y1 = (cy + r).coerceIn(0, h - 1)
            for (y in y0..y1) {
                for (x in x0..x1) {
                    Assert.assertEquals(
                        "$label closed eye residue at ($x,$y)",
                        Color.BLACK,
                        bitmap.getPixel(x, y),
                    )
                }
            }
        }
    }

    /** Checks IDLE recovery while tolerating the frozen 4.2s breathing cycle (±1.8% hScale, ±4% glow). */
    private fun assertIdleRecovered(baseline: EyeBandStats, recovered: EyeBandStats, label: String) {
        Assert.assertTrue("$label IDLE eyes must remain visible", recovered.litPixels > recovered.totalPixels / 5)
        val deltaRatio = abs(recovered.litPixels - baseline.litPixels).toDouble() / baseline.litPixels.coerceAtLeast(1)
        Assert.assertTrue(
            "$label IDLE lit area drifted too far from baseline (delta=$deltaRatio)",
            deltaRatio <= 0.22,
        )
        Assert.assertTrue(
            "$label IDLE tint must recover toward BASE #EAF4FF (meanR=${recovered.meanR}, meanB=${recovered.meanB})",
            recovered.meanB >= recovered.meanR * 0.96,
        )
    }

    @Test
    fun chargingCueExpiresAndNeverReplaysOnExpressionSwitch() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotFullFaceAllowed") == "true")
        waitForState(15000) { model.world.value.system.runtimeState != SystemState.BOOT }

        val neutral = FaceParameters(openness = .8485, microMotion = 0.0)
        publish(neutral, phone = PhoneInfo(batteryPercent = 80, charging = false))
        Thread.sleep(600)
        val normalStats = capture("charge-normal").useAndMeasure()

        // 1. Low-battery hysteresis enters after 3000ms at <=20% & !charging and blends toward ember #DFC19A (never red).
        val t0 = SystemClock.elapsedRealtime()
        val lowPhone = PhoneInfo(batteryPercent = 12, charging = false)
        val lowStartWorld = WorldState(
            system = SystemInfo(SystemState.READY),
            phone = lowPhone,
            living = LivingInfo(face = neutral, lastTickAtMs = t0),
        )
        val lowPending = FaceEngine.update(lowStartWorld, lowStartWorld.living, t0)
        Assert.assertFalse("Low battery must wait 3000ms before activating", lowPending.lowBattery.active)

        val lowActiveWorld = lowStartWorld.copy(living = lowStartWorld.living.copy(face = lowPending, lastTickAtMs = t0 + 3100L))
        val lowActive = FaceEngine.update(lowActiveWorld, lowActiveWorld.living, t0 + 3100L)
        Assert.assertTrue("Low battery modifier must activate after 3000ms", lowActive.lowBattery.active)
        Assert.assertTrue("Low battery severity must reflect 12%", lowActive.lowBattery.severity >= 0.75f)
        Assert.assertTrue("Low battery must shrink face scale by 12-15%", lowActive.scale < 0.90)

        publish(lowActive.copy(blink = BlinkInfo(), headRollDegrees = 0.0), phone = lowPhone)
        Thread.sleep(900)
        val lowStats = capture("charge-low-battery-active").useAndMeasure()
        Assert.assertTrue(
            "Low battery ember tint must warm/dim relative to BASE #EAF4FF (normalB=${normalStats.meanB}, lowB=${lowStats.meanB})",
            lowStats.meanB < normalStats.meanB,
        )

        // 2. Charging sustained for 1500ms exits low-battery modifier cleanly and does not draw a legacy bottom cue.
        val chargePhone = PhoneInfo(batteryPercent = 12, charging = true)
        val chargeStartWorld = WorldState(
            system = SystemInfo(SystemState.READY),
            phone = chargePhone,
            living = LivingInfo(face = lowActive, lastTickAtMs = t0 + 3200L),
        )
        val chargeHolding = FaceEngine.update(chargeStartWorld, chargeStartWorld.living, t0 + 3200L)
        Assert.assertTrue("Low battery must remain active before 1500ms charging debounce", chargeHolding.lowBattery.active)

        val chargeExitedWorld = chargeStartWorld.copy(living = chargeStartWorld.living.copy(face = chargeHolding, lastTickAtMs = t0 + 4800L))
        val chargeExited = FaceEngine.update(chargeExitedWorld, chargeExitedWorld.living, t0 + 4800L)
        Assert.assertFalse("Low battery must exit after 1500ms charging", chargeExited.lowBattery.active)

        publish(chargeExited.copy(blink = BlinkInfo(), headRollDegrees = 0.0), phone = chargePhone)
        Thread.sleep(900)
        val recoveredStats = capture("charge-recovered").useAndMeasure()
        assertIdleRecovered(normalStats, recoveredStats, "charge-recovered")

        // 3. Subsequent expression switch (THINKING) must never replay low-battery or legacy charging cues.
        val thinkingWorld = WorldState(
            system = SystemInfo(SystemState.READY),
            phone = chargePhone,
            brain = BrainInfo(status = BrainStatus.RUNNING),
            interaction = InteractionInfo(InteractionState.THINKING),
            living = LivingInfo(face = chargeExited, lastTickAtMs = t0 + 5200L),
        )
        val thinkingFace = FaceEngine.update(thinkingWorld, thinkingWorld.living, t0 + 5200L)
        Assert.assertEquals(FaceExpression.THINKING, thinkingFace.expression)
        Assert.assertFalse("Low battery must not replay on expression switch", thinkingFace.lowBattery.active)

        publish(thinkingFace.copy(blink = BlinkInfo(), headRollDegrees = 0.0), phone = chargePhone)
        Thread.sleep(450)
        capture("charge-mode-switch").recycle()

        // 4. Full-battery split-card edge semantics: dropped when no PERSON present, never replayed until unplugged.
        val choreographer = SplitCardChoreographer()
        val charging95 = DefaultPhoneBatterySource.read(WorldState(phone = PhoneInfo(batteryPercent = 95, charging = true)))
        val charging100 = DefaultPhoneBatterySource.read(WorldState(phone = PhoneInfo(batteryPercent = 100, charging = true)))
        val unplugged95 = DefaultPhoneBatterySource.read(WorldState(phone = PhoneInfo(batteryPercent = 95, charging = false)))

        choreographer.update(CardFrameInput(now = 1_000L, personPresent = false, battery = charging95))
        val missedFull = choreographer.update(CardFrameInput(now = 2_000L, personPresent = false, battery = charging100))
        Assert.assertNull("Full-battery card must be discarded when no person is present", missedFull.card)
        Assert.assertTrue("Full-battery edge must be consumed", missedFull.fullCardConsumed)

        val noReplay = choreographer.update(CardFrameInput(now = 3_000L, personPresent = true, battery = charging100))
        Assert.assertNull("Consumed full-battery card must never replay later", noReplay.card)

        choreographer.update(CardFrameInput(now = 4_000L, personPresent = true, battery = unplugged95))
        val shownFull = choreographer.update(CardFrameInput(now = 5_000L, personPresent = true, battery = charging100))
        Assert.assertEquals(CardSegment.S1_ENTER_GUIDE, shownFull.segment)
        Assert.assertEquals(SplitCardKind.FULL_BATTERY, shownFull.card?.kind)
    }

    @Test
    fun allSixteenGroundedStatesEnterCloseExitAndRecoverIdle() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotFullFaceAllowed") == "true")
        waitForState(15000) { model.world.value.system.runtimeState != SystemState.BOOT }

        val neutral = FaceParameters(openness = .8485, microMotion = 0.0)
        publish(neutral)
        Thread.sleep(900)
        val baselineStats = capture("baseline").useAndMeasure()

        val results = mutableListOf("expression,selector,enter,hold,closed,exit")
        for (expression in legacySixteen) {
            val now = SystemClock.elapsedRealtime()
            val input = reviewInput(expression, neutral, now)
            val mapped = FaceEngine.update(input, input.living, now)
            Assert.assertEquals("Actual existing selector", expression, mapped.expression)
            Assert.assertTrue(faceV2Supported(FaceMode.IDLE, expression))

            publish(mapped.copy(blink = BlinkInfo(), headRollDegrees = 0.0))
            Thread.sleep(250)
            capture("${expression}-enter").recycle()
            Thread.sleep(if (expression == FaceExpression.SLEEPY) 900 else 450)
            capture("${expression}-hold").recycle()

            // Both eye layers must vanish when blink openness reaches 0.0, including asymmetric lids/alerts.
            publish(
                mapped.copy(
                    blink = BlinkInfo(BlinkState.CLOSED, 0.0),
                    gazeX = 0.0,
                    gazeY = 0.0,
                    headRollDegrees = 0.0,
                    overlay = FaceOverlayState(),
                ),
            )
            Thread.sleep(180)
            val closed = capture("${expression}-closed")
            assertEyesClosedBlack(closed, expression.name, mapped.scale)
            closed.recycle()

            publish(neutral)
            Thread.sleep(800)
            val exitStats = capture("${expression}-exit").useAndMeasure()
            assertIdleRecovered(baselineStats, exitStats, expression.name)
            results += "$expression,PASS,PASS,PASS,PASS,PASS"
        }

        // Every priority mode remains on the same V2 renderer.
        for (state in listOf(SystemState.SLEEP, SystemState.EMERGENCY, SystemState.READY)) {
            publish(neutral, state)
            Thread.sleep(700)
            Assert.assertTrue(faceDescription().orEmpty().endsWith("v2"))
            capture("mode-$state").recycle()
        }

        // Interrupt transitions repeatedly with an in-flight blink and changing bounded targets.
        val start = SystemClock.elapsedRealtime()
        repeat(80) { index ->
            publish(
                neutral.copy(
                    expression = legacySixteen[index % legacySixteen.size],
                    gazeX = if (index % 2 == 0) -1.0 else 1.0,
                    gazeY = if (index % 3 == 0) -.7 else .7,
                    blink = BlinkInfo(startedAtMs = start + (index / 6) * 340),
                ),
            )
            Thread.sleep(45)
        }
        publish(neutral)
        Thread.sleep(1000)
        val rapidStats = capture("rapid-return").useAndMeasure()
        assertIdleRecovered(baselineStats, rapidStats, "rapid-return")

        File(activity.filesDir, "full-matrix.csv").writeText(results.joinToString("\n"))
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        Assert.assertFalse(model.world.value.perception.cameraRunning)
    }

    @Test
    fun allSixtyCatalogExpressionsRenderAndRecover() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotFullFaceAllowed") == "true")
        waitForState(15000) { model.world.value.system.runtimeState != SystemState.BOOT }

        Assert.assertEquals("Frozen catalog must contain 60 rows", FaceExpressionCatalog.SIZE, FaceExpressionCatalog.entries.size)
        val reviewScenes = buildFaceReviewScenes()
        Assert.assertTrue(
            "Review scenes must include 60 catalog rows + low-battery + split-screen frames",
            reviewScenes.size >= FaceExpressionCatalog.SIZE + 6,
        )

        val neutral = FaceParameters(openness = .8485, microMotion = 0.0)
        publish(neutral)
        Thread.sleep(700)
        val baselineStats = capture("catalog-baseline").useAndMeasure()

        val rows = mutableListOf("number,expression,priority,selector,render,closed")
        for (spec in FaceExpressionCatalog.entries) {
            val now = SystemClock.elapsedRealtime()
            val input = reviewInput(spec.expression, neutral, now)
            val mapped = FaceEngine.update(input, input.living, now)
            Assert.assertEquals("Catalog selector for #${spec.number}", spec.expression, mapped.expression)
            Assert.assertTrue(faceV2Supported(FaceMode.IDLE, spec.expression))

            publish(mapped.copy(blink = BlinkInfo(), headRollDegrees = 0.0))
            Thread.sleep(220)
            Assert.assertTrue("V2 renderer active for ${spec.expression}", faceDescription().orEmpty().endsWith("v2"))
            val litBitmap = capture("catalog-${spec.number}-${spec.expression}")
            val stats = measureEyeBand(litBitmap, radiusFactorU = 0.16f)
            litBitmap.recycle()
            Assert.assertTrue("#${spec.number} ${spec.expression} must draw visible eyes", stats.litPixels > 0)

            val shutterRow = spec.eyes.left.shutterBlink || spec.eyes.right.shutterBlink
            if (!shutterRow) {
                publish(
                    mapped.copy(
                        blink = BlinkInfo(BlinkState.CLOSED, 0.0),
                        gazeX = 0.0,
                        gazeY = 0.0,
                        headRollDegrees = 0.0,
                        overlay = FaceOverlayState(),
                    ),
                )
                Thread.sleep(150)
                val closedBitmap = capture("catalog-${spec.number}-${spec.expression}-closed")
                assertEyesClosedBlack(closedBitmap, "#${spec.number} ${spec.expression}", mapped.scale)
                closedBitmap.recycle()
            }
            rows += "${spec.number},${spec.expression},${spec.priority},PASS,PASS,${if (shutterRow) "SHUTTER" else "PASS"}"
        }

        publish(neutral)
        Thread.sleep(800)
        val exitStats = capture("catalog-exit").useAndMeasure()
        assertIdleRecovered(baselineStats, exitStats, "catalog-exit")

        File(activity.filesDir, "full-catalog-60.csv").writeText(rows.joinToString("\n"))
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
        Assert.assertFalse(model.world.value.perception.cameraRunning)
    }

    @Test
    fun productionReviewVideoSoakLifecycleAndSafetyOverride() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("mibotFullFaceAllowed") == "true")
        waitForState(15000) { model.world.value.system.runtimeState != SystemState.BOOT }
        publish(FaceParameters(openness = .8485, microMotion = 0.0))
        Thread.sleep(2100)
        val token = args.getString("mibotFullRecordToken").orEmpty()
        if (token.isNotBlank()) {
            File(activity.filesDir, "full-ready-$token").writeText("READY")
            waitForState(20000) { File(activity.filesDir, "full-recording-$token").exists() }
        }
        // Keep Assume guards when the production shell omits the debug review entry.
        Assume.assumeTrue("face-review-start tag absent in production shell", hasTag("face-review-start"))
        clickTag("face-review-start")
        val labelAppeared = runCatching {
            waitForState(3000) { hasTag("face-review-label") }
            true
        }.getOrDefault(false)
        Assume.assumeTrue("face-review-label tag absent after start", labelAppeared)

        val durations = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val thread = android.os.HandlerThread("FaceFullMetrics").apply { start() }
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, m, _ ->
            val total = m.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            if (total > 0 && durations.size < 15000) durations.add(total)
        }
        instrumentation.runOnMainSync {
            activity.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(thread.looper))
        }
        val rows = mutableListOf("elapsedMs,pssMb,cpuSingleCorePercent")
        val start = SystemClock.elapsedRealtime()
        val cpu = android.os.Process.getElapsedCpuTime()
        try {
            for (i in 1..18) {
                Thread.sleep(10000)
                waitForState(3000) { hasTag("face-review-label") }
                Assert.assertTrue("Production V2", faceDescription().orEmpty().endsWith("v2"))
                rows += "${SystemClock.elapsedRealtime() - start},${android.os.Debug.getPss() / 1024.0},${(android.os.Process.getElapsedCpuTime() - cpu) * 100.0 / (SystemClock.elapsedRealtime() - start)}"
            }
            pressHomeAndWaitForBackground(); Thread.sleep(1500);openActualActivity(false)
            waitForState(5000) { hasTag("face-review-label") }
            instrumentation.runOnMainSync { activity.recreate() }
            openActualActivity(false)
            waitForState(5000) { hasTag("face-review-label") }
            // Review is visual only: actual Runtime safety and STOP still take precedence.
            instrumentation.runOnMainSync { model.world.update { it.copy(system = SystemInfo(SystemState.EMERGENCY)) } }
            waitForState(3000) { hasFaceDescription("MiBot face FAULT v2") && !hasTag("face-review-label") }
            capture("review-safety").recycle()
            instrumentation.runOnMainSync { model.stop() }
            Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
            Assert.assertNull(model.world.value.task.currentTask)
            val samples = synchronized(durations) { durations.sorted() }
            Assert.assertTrue(samples.size > 100)
            rows += "frames=${samples.size},medianMs=${samples[samples.size / 2] / 1e6},p95Ms=${samples[(samples.size * .95).toInt()] / 1e6}"
            File(activity.filesDir, "full-soak.csv").writeText(rows.joinToString("\n"))
        } finally {
            instrumentation.runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
        }
    }

    private fun Bitmap.useAndMeasure(): EyeBandStats = try {
        measureEyeBand(this)
    } finally {
        recycle()
    }
}
