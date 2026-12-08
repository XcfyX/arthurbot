package dev.mibot.runtime

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.state.*
import org.junit.*
import org.junit.runner.RunWith

/** Five-minute real camera/Runtime sampling; human choreography requires separate confirmation. */
@RunWith(AndroidJUnit4::class)
class PetDeviceTest : MiBotActivityHarness() {
    @Test fun faceOnlyThirtySecondProfile() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotPetFiveMinuteAllowed") == "true")
        waitForState(30_000) { model.world.value.perception.cameraHealthy == true }
        activity.runOnUiThread { model.perception.stop(); model.runtime.resumeLiving() }
        val thread = android.os.HandlerThread("MiBotFaceMetrics").apply { start() }
        val frames = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val dropped = java.util.concurrent.atomic.AtomicLong()
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
            val duration = metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            if (duration > 0) synchronized(frames) { if (frames.size < 5000) frames.add(duration) }
            dropped.addAndGet(lost.toLong())
        }
        activity.runOnUiThread { activity.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(thread.looper)) }
        Thread.sleep(2000) // Settle camera release before measuring the face-only phase.
        synchronized(frames) { frames.clear() }; dropped.set(0)
        val at = SystemClock.elapsedRealtime(); val cpu = android.os.Process.getElapsedCpuTime()
        try {
            Thread.sleep(30_000)
            Assert.assertFalse(model.world.value.perception.cameraRunning)
            Assert.assertEquals(BrainStatus.IDLE, model.world.value.brain.status)
            Assert.assertNull(model.world.value.task.currentTask)
            val durations = synchronized(frames) { frames.toList().sorted() }
            Assert.assertTrue("Actual frame callbacks", durations.size >= 30)
            val cpuPercent = (android.os.Process.getElapsedCpuTime() - cpu) * 100.0 / (SystemClock.elapsedRealtime() - at)
            Log.i("MiBotAcceptance", "FACE_ONLY_30S frames=${durations.size} medianTotalFrameMs=${durations[durations.size/2]/1e6} p95TotalFrameMs=${durations[(durations.size*.95).toInt().coerceAtMost(durations.lastIndex)]/1e6} droppedMetricCallbacks=${dropped.get()} cpuSingleCorePercent=$cpuPercent pssMb=${android.os.Debug.getPss()/1024.0}")
        } finally {
            activity.runOnUiThread { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
        }
    }
    @Test fun fiveMinuteSilentForegroundPet() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotPetFiveMinuteAllowed") == "true")
        waitForState(30_000) { model.world.value.perception.cameraHealthy == true }
        activity.runOnUiThread { model.runtime.resumeLiving() }
        val begin = SystemClock.elapsedRealtime()
        Log.i("MiBotAcceptance", "PET_5MIN_BEGIN elapsedRealtimeMs=$begin realClock=true noBrain=true mockBodyMotion=false")
        val firstTick = model.world.value.living.tickCount
        val firstFrame = model.world.value.perception.frameId
        val directions = mutableSetOf<Direction>(); val behaviors = mutableSetOf<BehaviorKind>()
        var samples = 0; var maxPss = 0.0; var maxCpu = 0.0; var maxLatency = 0L
        while (SystemClock.elapsedRealtime() - begin < 300_000) {
            Thread.sleep(1000)
            val world = model.world.value
            Assert.assertTrue(world.living.enabled)
            Assert.assertNull(world.task.currentTask)
            Assert.assertEquals(BodyState.STOPPED, world.body.motionState)
            Assert.assertEquals(BrainStatus.IDLE, world.brain.status)
            Assert.assertNotEquals(InteractionState.SPEAKING, world.interaction.interactionState)
            Assert.assertTrue(listOf(world.living.pet.energy, world.living.pet.curiosity, world.living.pet.socialNeed, world.living.pet.arousal, world.living.pet.confidence, world.living.pet.boredom).all { it.isFinite() && it in 0.0..1.0 })
            if (world.living.attention.type == AttentionType.PERSON) directions += world.living.attention.direction
            behaviors += world.living.behavior.kind
            maxPss = maxOf(maxPss, world.phone.processPssMb ?: 0.0)
            maxCpu = maxOf(maxCpu, world.phone.processCpuPercent ?: 0.0)
            maxLatency = maxOf(maxLatency, world.perception.perceptionLatencyMs ?: 0)
            samples++
        }
        val end = model.world.value
        Assert.assertTrue(end.living.tickCount - firstTick >= 1800)
        Assert.assertTrue(end.perception.frameId - firstFrame >= 100)
        Assert.assertNotNull(end.phone.resourceAtMs)
        Assert.assertTrue(maxPss > 0)
        Log.i("MiBotAcceptance", "PET_5MIN elapsed=${SystemClock.elapsedRealtime()-begin} samples=$samples ticks=${end.living.tickCount-firstTick} frames=${end.perception.frameId-firstFrame} directions=$directions behaviors=$behaviors maxPssMb=$maxPss maxCpuSingleCorePercent=$maxCpu maxSampledPerceptionMs=$maxLatency end=$end")
        activity.runOnUiThread { model.stop() }
        Thread.sleep(1500)
        Assert.assertTrue(model.world.value.living.paused)
        Assert.assertNull(model.world.value.task.currentTask)
        Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
    }
}
