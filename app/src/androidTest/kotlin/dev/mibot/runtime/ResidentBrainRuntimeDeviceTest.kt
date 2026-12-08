package dev.mibot.runtime

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.state.*
import org.junit.*
import org.junit.runner.RunWith

/** Actual APK ViewModel/Runtime/HTTP on Mi9, without Activity. Camera/Face are NOT verified here. */
@RunWith(AndroidJUnit4::class)
class ResidentBrainRuntimeDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(block: () -> Unit) {
        val completed = java.util.concurrent.CountDownLatch(1)
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (!active.get()) return@post
            try { block() } catch (error: Throwable) { failure.set(error) } finally { completed.countDown() }
        }
        if (!completed.await(15, java.util.concurrent.TimeUnit.SECONDS)) {
            active.set(false)
            error("App main thread stalled for 15s; no repeated queued work")
        }
        failure.get()?.let { throw it }
    }
    private fun await(timeoutMs: Long = 75_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "No-Activity App state did not reach condition" }
            Thread.sleep(25)
        }
    }
    private fun appCase(label: String, realModel: Boolean = true, check: (RobotViewModel) -> Unit) {
        if (realModel) Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("mibotLocalBrainAllowed") == "true")
        val store = ViewModelStore()
        lateinit var model: RobotViewModel
        android.util.Log.i("MiBotRuntimePhase", "$label:createViewModel")
        main {
            val app = instrumentation.targetContext.applicationContext as Application
            model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[RobotViewModel::class.java]
        }
        try {
            Assert.assertFalse(BuildConfig.MOTOR_BENCH_APPROVED)
            Assert.assertFalse(model.world.value.perception.cameraRunning)
            if (realModel) {
                android.util.Log.i("MiBotRuntimePhase", "$label:probe")
                val probe = dev.mibot.runtime.brain.LocalBrainProvider(instrumentation.targetContext)
                await(60_000) { kotlinx.coroutines.runBlocking { runCatching { probe.probe() }.isSuccess } }
                main { model.enableLocal(true) }
                android.util.Log.i("MiBotRuntimePhase", "$label:enableLocal")
                await(75_000) { model.localEnabled.value || model.notice.value.startsWith("本地服务不可用") }
                Assert.assertTrue(model.notice.value, model.localEnabled.value)
            }
            check(model)
            android.util.Log.i("MiBotRuntimePhase", "$label:completed")
            Assert.assertEquals(BodyType.MOCK, model.world.value.body.bodyType)
            Assert.assertEquals(BodyState.STOPPED, model.world.value.body.motionState)
            Assert.assertFalse(model.journal.events.value.any { it.event == "SkillStarted" && it.state in listOf("move", "rotate", "go_to") })
        } finally {
            main {
                model.exportLogs().copyTo(java.io.File(instrumentation.targetContext.filesDir, "brain-no-activity-$label.jsonl"), overwrite = true)
                model.stop()
                store.clear()
            }
        }
    }

    @Test fun actualQwenReplyThroughAppViewModelAndRuntime() = appCase("reply") { model ->
        main { model.submit("你好，用不超过十个字介绍你自己。") }
        await { model.world.value.interaction.brainFeedback != null && model.world.value.task.currentTask == null }
        Assert.assertEquals(BrainFeedbackMode.REPLY, model.world.value.interaction.brainFeedback!!.mode)
        Assert.assertEquals("local-llama", model.world.value.brain.provider)
    }

    @Test fun actualQwenBoundedWaitThroughAppRuntime() = appCase("wait") { model ->
        main { model.submit("请调用 wait 技能，seconds 为1。只执行，不解释。") }
        await(10_000) { model.journal.events.value.any { it.event == "BrainRequestStarted" } }
        await { model.world.value.task.currentTask == null }
        Assert.assertEquals(ActionResult.SUCCESS, model.world.value.task.lastActionResult)
        Assert.assertTrue(model.journal.events.value.any { it.event == "SkillCompleted" && it.state == "wait" })
    }

    @Test fun explicitUnsupportedUsesClientBoundaryWithoutModelOrSkill() = appCase("unsupported") { model ->
        main { model.submit("请调用 detect_person；若不支持，只回复不支持。") }
        await(5000) { model.world.value.interaction.brainFeedback != null }
        Assert.assertEquals(BrainFeedbackMode.UNSUPPORTED, model.world.value.interaction.brainFeedback!!.mode)
        Assert.assertTrue(model.world.value.interaction.brainFeedback!!.text.contains("未请求模型"))
        Assert.assertEquals(ActionResult.BLOCKED, model.world.value.task.lastActionResult)
        Assert.assertFalse(model.journal.events.value.any { it.event == "SkillStarted" })
    }

    @Test fun stopCancelsActualAppInferenceAndKeepsMockPose() = appCase("stop") { model ->
        val pose = model.world.value.body.pose
        val epoch = model.world.value.safety.motionEpoch
        main { model.submit("请调用 move_forward 技能，距离十厘米。") }
        await(10_000) { model.world.value.brain.status == BrainStatus.RUNNING }
        Thread.sleep(1000)
        val started = SystemClock.elapsedRealtime()
        main { model.stop() }
        Assert.assertTrue(SystemClock.elapsedRealtime() - started < 2000)
        await(5000) { model.world.value.task.currentTask == null && model.world.value.safety.motionStopLatch }
        Thread.sleep(3000)
        Assert.assertTrue(model.world.value.safety.motionEpoch > epoch)
        Assert.assertEquals(pose, model.world.value.body.pose)
    }

    @Test fun stopDuringProbeCannotEnableLateProvider() = probeCase(false)
    @Test fun backgroundDuringProbeCannotEnableLateProvider() = probeCase(true)
    private fun probeCase(background: Boolean) = appCase("probe-$background", realModel = false) { model ->
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var request: String? = null
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    request = socket.getInputStream().bufferedReader().readLine()
                    accepted.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 15\r\nConnection: close\r\n\r\n{\"status\":\"ok\"}".toByteArray())
                }
            }
        }
        try {
            main { model.enableLocal(true, server.localPort) }
            Assert.assertTrue(accepted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            main { if (background) model.foreground(false) else model.stop() }
            release.countDown(); worker.join(1000); Thread.sleep(500)
            Assert.assertFalse(model.localEnabled.value)
            Assert.assertEquals("mock", model.runtime.router.local.name)
            Assert.assertTrue(model.world.value.safety.motionStopLatch)
            Assert.assertFalse(model.journal.events.value.any { it.event == "LocalProviderEnabled" })
            Assert.assertEquals("GET /health HTTP/1.1", request)
        } finally { release.countDown(); server.close(); worker.join(1000) }
    }
}
