package dev.mibot.runtime

import dev.mibot.core.state.BodyState
import dev.mibot.core.state.TaskPhase
import dev.mibot.runtime.navigation.ExplorePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * 维护页「运行本体」的二选一状态机（纯 JVM，无 Robolectric，无 Android 依赖）。
 *
 * 本体在进程构造期绑定，运行期不能换：因此切换只有一条路径——先同步落盘，再整进程重启。
 * 这个类只负责“什么时候允许切、写盘、失败回滚”，真正的进程重启由 [onRestartProcess] 注入，
 * 因此全部行为都能在纯 JVM 单测里断言顺序与回滚。
 *
 * 护栏只有两条，且都由构造入参给入：
 * - 探索活跃：探索阶段为 RUNNING/PAUSED；
 * - 世界活跃：本体非 STOPPED，或任务处于 PENDING/RUNNING。
 * 不用 manualStopFence（开过一次车就常放行，并入会永久锁死切体），也不用 motionStopLatch
 * （锁存说明已停、不是运动中，停止态本就应允许切体）。
 */
class BodySwitchController(
    private val activeIsSimulated: Boolean,
    private val motionOrExplorationActive: StateFlow<Boolean>,
    private val persistSimulation: (Boolean) -> Boolean,
    scope: CoroutineScope,
    private val onRestartProcess: () -> Boolean,
) {
    /** 为什么不能切：RESTARTING 优先于运动/探索。 */
    enum class BlockedReason { MOTION_OR_EXPLORATION_ACTIVE, RESTARTING }

    /** 失败文案的二选一来源；具体中文串由界面层负责。 */
    enum class ErrorKind { PERSIST_FAILED, RESTART_FAILED }

    data class UiState(
        /** 进程启动时锁定的本体，不随写盘值变化。 */
        val simulationActive: Boolean,
        /** 已点开确认弹窗、等待用户确认的目标本体；null = 没有弹窗。 */
        val pendingTargetSimulated: Boolean? = null,
        val restarting: Boolean = false,
        val blockedReason: BlockedReason? = null,
        val error: ErrorKind? = null,
    ) {
        val switchEnabled: Boolean get() = blockedReason == null
    }

    private val pending = MutableStateFlow<Boolean?>(null)
    private val restarting = MutableStateFlow(false)
    private val error = MutableStateFlow<ErrorKind?>(null)

    val uiState: StateFlow<UiState> = combine(
        motionOrExplorationActive,
        pending,
        restarting,
        error,
    ) { active, target, isRestarting, failure ->
        UiState(
            simulationActive = activeIsSimulated,
            pendingTargetSimulated = target,
            restarting = isRestarting,
            blockedReason = when {
                isRestarting -> BlockedReason.RESTARTING
                active -> BlockedReason.MOTION_OR_EXPLORATION_ACTIVE
                else -> null
            },
            error = failure,
        )
    }.stateIn(
        scope,
        SharingStarted.Eagerly,
        UiState(
            simulationActive = activeIsSimulated,
            blockedReason = if (motionOrExplorationActive.value) {
                BlockedReason.MOTION_OR_EXPLORATION_ACTIVE
            } else {
                null
            },
        ),
    )

    /** 打开确认弹窗；运动/探索进行中直接拒绝（界面已置灰，这里再拦一次）。 */
    fun requestSwitch(simulate: Boolean) {
        if (restarting.value) return
        error.value = null
        if (motionOrExplorationActive.value) {
            pending.value = null
            return
        }
        pending.value = simulate
    }

    /** 取消弹窗：不落盘，也不清掉上一次的失败提示。 */
    fun dismissDialog() {
        pending.value = null
    }

    /**
     * 确认切换：二次校验护栏 → 置 isRestarting → 同步落盘 → 失败回滚并给出错误 → 成功才重启。
     * 落盘失败或重启发起失败都会解除 isRestarting，界面据此给出对应的手动操作文案。
     */
    fun confirmAndRestart() {
        if (restarting.value) return
        val target = pending.value ?: return
        pending.value = null
        // 弹窗打开期间运动可能已开始：写盘前再校验一次，绝不替用户发 STOP 后杀进程。
        if (motionOrExplorationActive.value) {
            error.value = null
            return
        }
        restarting.value = true
        error.value = null
        if (!persistSimulation(target)) {
            restarting.value = false
            error.value = ErrorKind.PERSIST_FAILED
            return
        }
        if (!onRestartProcess()) {
            restarting.value = false
            error.value = ErrorKind.RESTART_FAILED
        }
    }

    companion object {
        /** 探索活跃 = RUNNING/PAUSED；COMPLETE/FAILED/STOPPED/IDLE 都不阻塞切体。 */
        internal fun isExploreActive(phase: ExplorePhase): Boolean =
            phase == ExplorePhase.RUNNING || phase == ExplorePhase.PAUSED

        /** 世界活跃 = 本体非 STOPPED，或任务处于 PENDING/RUNNING；null 任务不算活跃。 */
        fun isWorldMotionOrTaskActive(motionState: BodyState, taskPhase: TaskPhase?): Boolean =
            motionState != BodyState.STOPPED ||
                taskPhase == TaskPhase.PENDING ||
                taskPhase == TaskPhase.RUNNING
    }
}
