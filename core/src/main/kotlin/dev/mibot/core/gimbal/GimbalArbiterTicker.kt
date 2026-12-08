package dev.mibot.core.gimbal

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * 仲裁器的固定节拍驱动（P2 接线层）。
 *
 * [GimbalArbiter] 自己不跑线程：谁持有调度器，谁每 [GimbalTickerConfig.tickIntervalMs]
 * 调一次 [tick]。本类只做三件事：
 *
 * 1. **节拍**：默认 50 ms，硬上限 100 ms（[GimbalTickerConfig] 构造时校验，不做静默纠正）；
 * 2. **卡顿保护**：两次 tick 间隔超过 [GimbalTickerConfig.maxTickGapMs]（默认 250 ms，与
 *    `GimbalLimits.maxTickGapMs` 同值）时，说明调度器卡住了。此时不把旧目标按滞后的时钟
 *    猛甩出去，而是**释放当前 owner**（[GimbalArbiter.cancelAll]）并进入 [TickState.STOPPED]，
 *    下一拍从新时钟点重新开始；
 * 3. **空转**：没有注入仲裁器（上层还没构造）时返回 [TickState.IDLE]，不抛错、不积压目标。
 *
 * 线程约定：与 [GimbalArbiter] 相同，单线程调用。`tick(nowMs)` 是纯拉取接口，测试可注入
 * 假时钟直接驱动，不需要协程；[runUntilCancelled] 只是把同一个 tick 挂到调用方的
 * `CoroutineScope`（一个协程 + `delay`，不另起线程）。
 *
 * 本类不发送任何帧：[GimbalArbiter] 的 `sink`（通常是 [GimbalDriveAdapter]）仍然是唯一
 * 的下发路径，STOP / 看门狗 / ARM 语义都不在这里重新定义。
 */
enum class TickState { IDLE, RUNNING, STOPPED }

data class GimbalTickerConfig(
    val tickIntervalMs: Long = 50L,
    val maxTickGapMs: Long = 250L,
) {
    init {
        require(tickIntervalMs in 1L..100L) { "tickIntervalMs 必须在 [1, 100]，收到 $tickIntervalMs" }
        require(maxTickGapMs > tickIntervalMs) {
            "maxTickGapMs($maxTickGapMs) 必须大于 tickIntervalMs($tickIntervalMs)"
        }
    }
}

/** 一次 tick 的观察结果。`output=null` 表示本拍没有推进仲裁器（无仲裁器或卡顿保护）。 */
data class TickReport(
    val state: TickState,
    val gapMs: Long?,
    val output: GimbalArbiter.Output?,
    val note: String? = null,
)

class GimbalArbiterTicker(
    private val arbiter: () -> GimbalArbiter?,
    private val config: GimbalTickerConfig = GimbalTickerConfig(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    /** 每拍有仲裁输出时回调（UI 镜像 / 日志用）；不参与控制。 */
    private val onOutput: ((TickReport) -> Unit)? = null,
) {

    var state: TickState = TickState.IDLE
        private set

    var lastTickMs: Long? = null
        private set

    /** 进入 STOPPED 的累计次数（诊断用）。 */
    var stopCount: Int = 0
        private set

    val tickIntervalMs: Long get() = config.tickIntervalMs

    var lastReport: TickReport? = null
        private set

    /**
     * 推进一拍。[nowMs] 是调用方的单调时钟（毫秒）。
     *
     * - 无仲裁器 → [TickState.IDLE]，并把节拍起点清空，仲裁器出现后第一拍不会误判卡顿；
     * - 间隔 > [GimbalTickerConfig.maxTickGapMs] → 释放 owner、[TickState.STOPPED]；
     * - 其余 → 调一次 [GimbalArbiter.tick]，[TickState.RUNNING]。
     */
    fun tick(nowMs: Long): TickReport {
        val current = arbiter()
        if (current == null) {
            lastTickMs = null
            state = TickState.IDLE
            return finish(TickReport(TickState.IDLE, null, null, "NO_ARBITER"))
        }
        val previous = lastTickMs
        val gap = previous?.let { (nowMs - it).coerceAtLeast(0L) }
        lastTickMs = nowMs
        if (gap != null && gap > config.maxTickGapMs) {
            current.cancelAll()
            stopCount += 1
            state = TickState.STOPPED
            return finish(
                TickReport(
                    TickState.STOPPED,
                    gap,
                    null,
                    "TICK_GAP_${gap}MS_EXCEEDS_${config.maxTickGapMs}MS_OWNER_RELEASED",
                )
            )
        }
        val output = current.tick(nowMs)
        state = TickState.RUNNING
        return finish(TickReport(TickState.RUNNING, gap, output, output.note))
    }

    /** 把 [tick] 挂到调用方作用域：一个协程，`delay(tickIntervalMs)`，不另起线程。 */
    suspend fun runUntilCancelled() {
        while (currentCoroutineContext().isActive) {
            tick(clock())
            delay(config.tickIntervalMs)
        }
    }

    private fun finish(report: TickReport): TickReport {
        lastReport = report
        if (report.output != null) onOutput?.invoke(report)
        return report
    }
}
