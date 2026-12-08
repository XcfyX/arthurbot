package dev.mibot.runtime

import dev.mibot.core.state.BodyState
import dev.mibot.core.state.TaskPhase
import dev.mibot.runtime.navigation.ExplorePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本体切换状态机：护栏、二次校验、先落盘后重启、失败回滚。
 *
 * 全部纯 JVM；重启回调是注入的假实现，测试不启动任何 Android 进程，也不是设备证据。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BodySwitchControllerTest {
    private class Harness(private val activeIsSimulated: Boolean = false) {
        val motion = MutableStateFlow(false)
        val events = mutableListOf<String>()
        var persistResult = true
        var restartResult = true

        lateinit var controller: BodySwitchController

        fun build(scope: CoroutineScope) {
            controller = BodySwitchController(
                activeIsSimulated = activeIsSimulated,
                motionOrExplorationActive = motion,
                persistSimulation = { target ->
                    events += "persist:$target"
                    persistResult
                },
                scope = scope,
                onRestartProcess = {
                    events += "restart"
                    restartResult
                },
            )
        }
    }

    private fun TestScope.harness(activeIsSimulated: Boolean = false): Harness {
        val harness = Harness(activeIsSimulated)
        harness.build(CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))
        return harness
    }

    @Test
    fun initialStateReflectsStartupBindingOnly() = runTest {
        val harness = harness(activeIsSimulated = true)
        val ui = harness.controller.uiState.value
        assertTrue("初始状态只读进程启动时的绑定", ui.simulationActive)
        assertNull(ui.pendingTargetSimulated)
        assertNull(ui.blockedReason)
        assertFalse(ui.restarting)
        assertNull(ui.error)
        assertTrue("构造期不落盘、不重启", harness.events.isEmpty())
    }

    @Test
    fun blocksRequestWhenMotionOrExplorationActive() = runTest {
        val harness = harness()
        harness.motion.value = true
        harness.controller.requestSwitch(true)
        assertNull("运动中不开弹窗", harness.controller.uiState.value.pendingTargetSimulated)
        assertEquals(
            BodySwitchController.BlockedReason.MOTION_OR_EXPLORATION_ACTIVE,
            harness.controller.uiState.value.blockedReason,
        )
        assertTrue("拒绝的请求不落盘、不重启", harness.events.isEmpty())
    }

    @Test
    fun dismissClearsPendingWithoutPersisting() = runTest {
        val harness = harness()
        harness.controller.requestSwitch(true)
        assertEquals(true, harness.controller.uiState.value.pendingTargetSimulated)
        harness.controller.dismissDialog()
        assertNull(harness.controller.uiState.value.pendingTargetSimulated)
        assertTrue("取消不落盘、不重启", harness.events.isEmpty())
    }

    @Test
    fun confirmPersistsBeforeRestarting() = runTest {
        val harness = harness()
        harness.controller.requestSwitch(false)
        harness.controller.confirmAndRestart()
        assertEquals(listOf("persist:false", "restart"), harness.events)
        assertTrue("成功发起重启后保持重启态", harness.controller.uiState.value.restarting)
        assertFalse("重启态下禁止再次切换", harness.controller.uiState.value.switchEnabled)
    }

    @Test
    fun confirmDoesNotRestartWhenPersistFails() = runTest {
        val harness = harness()
        harness.persistResult = false
        harness.controller.requestSwitch(true)
        harness.controller.confirmAndRestart()
        assertEquals("落盘失败不得重启", listOf("persist:true"), harness.events)
        assertEquals(
            BodySwitchController.ErrorKind.PERSIST_FAILED,
            harness.controller.uiState.value.error,
        )
        assertFalse(harness.controller.uiState.value.restarting)
        assertNull(harness.controller.uiState.value.pendingTargetSimulated)
    }

    @Test
    fun confirmRevalidatesActiveGuardBeforePersist() = runTest {
        val harness = harness()
        harness.controller.requestSwitch(true)
        assertEquals(true, harness.controller.uiState.value.pendingTargetSimulated)
        // 弹窗打开后运动开始：确认时必须重新校验，而不是替用户 STOP 后杀进程。
        harness.motion.value = true
        harness.controller.confirmAndRestart()
        assertTrue("二次校验拦下后不落盘、不重启", harness.events.isEmpty())
        assertNull(harness.controller.uiState.value.pendingTargetSimulated)
        assertEquals(
            BodySwitchController.BlockedReason.MOTION_OR_EXPLORATION_ACTIVE,
            harness.controller.uiState.value.blockedReason,
        )
    }

    @Test
    fun confirmSurfacesManualRestartErrorWhenRestartFails() = runTest {
        val harness = harness()
        harness.restartResult = false
        harness.controller.requestSwitch(true)
        harness.controller.confirmAndRestart()
        assertEquals(listOf("persist:true", "restart"), harness.events)
        assertEquals(
            BodySwitchController.ErrorKind.RESTART_FAILED,
            harness.controller.uiState.value.error,
        )
        assertFalse("重启失败要复位 isRestarting", harness.controller.uiState.value.restarting)
        assertNull(harness.controller.uiState.value.pendingTargetSimulated)
    }

    @Test
    fun exploreGateMatchesRunningAndPausedOnly() {
        ExplorePhase.entries.forEach { phase ->
            assertEquals(
                "$phase",
                phase == ExplorePhase.RUNNING || phase == ExplorePhase.PAUSED,
                BodySwitchController.isExploreActive(phase),
            )
        }
    }

    @Test
    fun worldGateCoversEveryBodyStateAndTaskPhase() {
        BodyState.entries.forEach { state ->
            assertEquals(
                "$state",
                state != BodyState.STOPPED,
                BodySwitchController.isWorldMotionOrTaskActive(state, null),
            )
        }
        TaskPhase.entries.forEach { phase ->
            assertEquals(
                "$phase",
                phase == TaskPhase.PENDING || phase == TaskPhase.RUNNING,
                BodySwitchController.isWorldMotionOrTaskActive(BodyState.STOPPED, phase),
            )
        }
        assertFalse(
            "null 任务相位不算活跃",
            BodySwitchController.isWorldMotionOrTaskActive(BodyState.STOPPED, null),
        )
    }
}
