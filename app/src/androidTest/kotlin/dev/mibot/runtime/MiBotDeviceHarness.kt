package dev.mibot.runtime

import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.After
import org.junit.Before
import org.junit.Rule

/** HyperOS rejects ActivityScenario background launches. Shell launch uses ordinary ADB authority. */
abstract class MiBotActivityHarness {
    protected lateinit var activity: MainActivity
    protected val model get() = activity.model
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private var testWakeLock: android.os.PowerManager.WakeLock? = null
    private fun node(tag: String): AccessibilityNodeInfo? {
        fun find(current: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (current.packageName == "dev.mibot.runtime" && current.viewIdResourceName == tag) return current
            for (i in 0 until current.childCount) current.getChild(i)?.let { find(it)?.let { found -> return found } }
            return null
        }
        return automation.rootInActiveWindow?.let(::find)
    }
    protected fun swipeMotorContent() {
        val top = android.graphics.Rect().also { node("motor-stop")!!.getBoundsInScreen(it) }.bottom + 12
        val close = android.graphics.Rect().also { node("usb-diagnostics-close")!!.getBoundsInScreen(it) }
        val scroll = android.graphics.Rect().also { node("motor-scroll")!!.getBoundsInScreen(it) }
        val visibleTop = maxOf(top, scroll.top)
        val visibleBottom = minOf(close.top - 12, scroll.bottom)
        val start = visibleTop + (visibleBottom - visibleTop) * 0.8f
        val end = visibleTop + (visibleBottom - visibleTop) * 0.2f
        check(start > end)
        // UiAutomation.injectInputEvent waits for surfaces/animations; use the existing shell
        // input path on this ROM without changing animation/system settings.
        val command = "input swipe ${scroll.centerX()} ${start.toInt()} ${scroll.centerX()} ${end.toInt()} 250"
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }
    }
    protected fun hasTag(tag: String) = node(tag) != null
    protected fun faceDescription() = node("robot-face")?.contentDescription?.toString()
    protected fun hasFaceDescription(description: String) = faceDescription() == description
    protected fun clickTag(tag: String): Long {
        var dispatchAt = 0L
        // A reopened Compose overlay can briefly expose a cached virtual node. Retry only rejected actions.
        waitForState(5000) {
            val control = node(tag)
            if (control == null || !control.refresh() || !control.isVisibleToUser || !control.isEnabled) false
            else control.performAction(AccessibilityNodeInfo.ACTION_CLICK).also {
                if (it) dispatchAt = android.os.SystemClock.elapsedRealtime()
            }
        }
        Thread.sleep(100)
        return dispatchAt
    }
    protected fun enterCommand(text: String) {
        waitForState(5000) { hasTag("console-command") }
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        check(node("console-command")!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        clickTag("console-send")
    }
    protected fun waitForState(timeoutMs: Long, condition: () -> Boolean) {
        val until = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(android.os.SystemClock.elapsedRealtime() < until) { "Actual device state did not reach condition within ${timeoutMs}ms" }
            Thread.sleep(25)
        }
    }
    /** Leave the app in the background and require the production background event. */
    protected fun pressHomeAndWaitForBackground() {
        ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
            "input keyevent KEYCODE_HOME"
        )).bufferedReader().use { it.readText() }
        waitForState(5000) {
            !model.world.value.living.enabled &&
                model.journal.events.value.any { it.event == "AppBackgrounded" }
        }
    }

    /**
     * Backgrounding must also stop motion: the name says what is asserted. Callers that only need the
     * background transition use [pressHomeAndWaitForBackground] instead of getting an unstated stop
     * guarantee, and callers that depend on the stop say so here.
     */
    protected fun pressHomeAndWaitForMotionStop() {
        pressHomeAndWaitForBackground()
        waitForState(5000) { model.world.value.body.motionState == dev.mibot.core.state.BodyState.STOPPED }
    }

    @Before fun launchActualActivity() {
        val power = InstrumentationRegistry.getInstrumentation().targetContext
            .getSystemService(android.os.PowerManager::class.java)
        testWakeLock = power.newWakeLock(
            android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "MiBot:instrumentation",
        ).apply {
            setReferenceCounted(false)
            acquire(10 * 60_000L)
        }
        openActualActivity(clearTask = true)
    }
    protected fun openActualActivity(clearTask: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input keyevent KEYCODE_WAKEUP")).bufferedReader().use { it.readText() }
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("wm dismiss-keyguard")).bufferedReader().use { it.readText() }
        check(!instrumentation.targetContext.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) {
            "Unlock the device before running the opt-in UI acceptance test"
        }
        val launchFlags = if (clearTask) "0x10008000" else "0x10000000"
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f $launchFlags -n dev.mibot.runtime/.MainActivity"
        )).bufferedReader().use { check(it.readText().contains("Status: ok")) }
        waitForState(15_000) {
            var current: MainActivity? = null
            instrumentation.runOnMainSync {
                current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull()
                    ?.takeIf { runCatching { it.model }.isSuccess }
            }
            current?.also { activity = it } != null
        }
    }

    @After fun closeActualActivity() {
        try {
            if (::activity.isInitialized) InstrumentationRegistry.getInstrumentation().runOnMainSync {
                activity.model.stop()
                activity.finish()
            }
        } finally {
            testWakeLock?.let { runCatching { if (it.isHeld) it.release() } }
            testWakeLock = null
        }
    }
}

/** UI assertions may control Compose time; sustained performance must use the base harness. */
abstract class MiBotDeviceHarness : MiBotActivityHarness() {
    @get:Rule val compose = createEmptyComposeRule()
}
