package dev.mibot.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The refusal banner's copy is policy-adjacent: it must tell the operator what stands and what to
 * do next without turning the refusal into permission. The Compose rendering is a later batch; this
 * pins the state the banner will read.
 */
class MotionRefusalUiStateTest {
    @Test
    fun anUnconfirmedInterruptionSaysItWillNotAutoStop() {
        val state = MotionRefusalText.of(
            code = "AUTO_STOP_REFUSED:UNCONFIRMED_MOTION_SAME_BOOT",
            cause = MotionStopLatchCause.UNCONFIRMED_MOTION_INTERRUPT,
            detail = "cause=UNCONFIRMED_MOTION_INTERRUPT lastBoot=8 firmwareBoot=8",
            links = listOf("WiFi STOP_FROM_OTHER_SESSION", "BLE 未连接"),
        )
        assertEquals("不能自动补发 STOP", state.headline)
        assertTrue(state.detail.contains("上次运动在没有确认停止的情况下中断"))
        assertTrue(state.nextStep.contains("红色 STOP"))
        assertEquals(listOf("WiFi STOP_FROM_OTHER_SESSION", "BLE 未连接"), state.links)
    }

    @Test
    fun anExternalSerialOwnerTellsTheOperatorToDisconnectIt() {
        val state = MotionRefusalText.of(
            code = "AUTO_STOP_REFUSED:OWNER_EXTERNAL_SERIAL",
            cause = MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT,
            links = listOf("WiFi SERIAL 占用"),
        )
        assertEquals("不能自动补发 STOP", state.headline)
        assertTrue(state.nextStep.contains("串口"))
    }

    @Test
    fun eachHardRefusalHasItsOwnActionableText() {
        assertEquals("App 不在前台",
            MotionRefusalText.of("NOT_FOREGROUND", MotionStopLatchCause.NONE).headline)
        assertTrue(MotionRefusalText.of("NOT_FOREGROUND", MotionStopLatchCause.NONE)
            .nextStep.contains("前台"))

        assertEquals("机器人当前不能开始运动",
            MotionRefusalText.of("RUNTIME_NOT_READY", MotionStopLatchCause.NONE).headline)
        assertTrue(MotionRefusalText.of("RUNTIME_NOT_READY", MotionStopLatchCause.NONE)
            .nextStep.contains("急停"))

        assertEquals("STOP 尚未确认",
            MotionRefusalText.of("STOP_NOT_CONFIRMED", MotionStopLatchCause.USER_STOP).headline)
        assertTrue(MotionRefusalText.of("STOP_NOT_CONFIRMED", MotionStopLatchCause.USER_STOP)
            .nextStep.contains("红色 STOP"))

        assertEquals("自动补发 STOP 未获确认",
            MotionRefusalText.of("AUTO_STOP_FAILED", MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT).headline)
    }

    @Test
    fun theDiagnosticCodeNeverLosesTheCodeCauseOrLinks() {
        val state = MotionRefusalText.of(
            code = "AUTO_STOP_REFUSED:STATUS_STALE",
            cause = MotionStopLatchCause.INITIAL_OR_RECONNECT_DEFAULT,
            links = listOf("WiFi NO_STOP_IN_SESSION"),
        )
        assertEquals("AUTO_STOP_REFUSED:STATUS_STALE", state.code)
        assertEquals(
            "AUTO_STOP_REFUSED:STATUS_STALE | INITIAL_OR_RECONNECT_DEFAULT | WiFi NO_STOP_IN_SESSION",
            state.diagnostic,
        )
        assertTrue(state.nextStep.contains("状态刷新"))
    }

    @Test
    fun anUnknownCodeStillProducesACompleteBanner() {
        val state = MotionRefusalText.of("SOMETHING_NEW", MotionStopLatchCause.NONE)
        assertEquals("暂时不能开始运动", state.headline)
        assertTrue(state.detail.isNotBlank())
        assertTrue(state.nextStep.isNotBlank())
        assertEquals("SOMETHING_NEW | NONE", state.diagnostic)
    }
}
