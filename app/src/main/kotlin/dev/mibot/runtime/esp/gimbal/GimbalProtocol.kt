package dev.mibot.runtime.esp.gimbal

import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController.State
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 飞利浦 DLK35102 云台的线格式与判定策略，纯 Kotlin，不引用任何 Android 类型。
 *
 * 控制器只负责 GATT 收发；"该不该发、发什么字节、回包算什么"的决定全部收在这里，
 * 因此帧构造、角度折算、拒绝规则、DONE 去重都能在 JVM 单测里复核，不需要真机 BLE。
 */
internal object GimbalProtocol {

    /** 帧长必须正好 17 字节：16 字节帧 GATT 返回成功但设备完全静默，是最隐蔽的失败模式。 */
    const val FRAME_BYTES = 17

    /**
     * `FFF4` 回包的最小可用长度。真机通知只到 `T1` 加一个填充字节就结束
     * （`11 10 11 01 02 08 02 00 01 03 01 88`，12 字节），不能按发送帧的 17 字节去卡。
     */
    const val MIN_REPLY_BYTES = 12

    /** 回包里的启动/完成标记位置与取值（真机帧实测，见 [parseReply]）。 */
    const val TAG_INDEX = 10
    const val TAG_START = 0x01
    const val TAG_DONE = 0x02

    /** 角度定点：`raw = round(deg / 360 * 4096)`，即 4096 步一圈。 */
    const val ANGLE_SCALE = 4096f

    /** 业务上只允许一圈以内，避免误传巨值让云台转几十秒。 */
    const val MIN_DEG = 0.1f
    const val MAX_DEG = 360f

    /** 完成回包的附加余量；兜底定时器再叠加一次容差。 */
    const val DONE_MARGIN_MS = 400L
    const val TIMEOUT_SLACK_MS = 1200L

    /** 停止帧兜底窗口：设备正常 149 ms 回包，这里只防状态机卡死。 */
    const val STOP_FALLBACK_MS = 500L

    /** 固定填充字节 `88 88 88 88`，与固件发送帧一致。 */
    private const val FILL: Byte = 0x88.toByte()

    sealed interface Turn {
        data class Valid(val degrees: Float, val clockwise: Boolean) : Turn
        data class Rejected(val reason: String) : Turn
    }

    /**
     * 角度准入。设备角度字段无符号位，所以负角度必须折算成正角度并把方向取反；
     * 非有限值与越界值一律拒绝 —— 违规帧真发下去云台会转几十秒。
     */
    fun normalizeTurn(degrees: Float, clockwise: Boolean): Turn {
        if (!degrees.isFinite()) return Turn.Rejected("NON_FINITE_ANGLE")
        var angle = degrees
        var cw = clockwise
        if (angle < 0f) {
            angle = abs(angle)
            cw = !cw
        }
        if (angle !in MIN_DEG..MAX_DEG) return Turn.Rejected("ANGLE_OUT_OF_RANGE")
        return Turn.Valid(angle, cw)
    }

    /** 角度 → 12 位定点原始值。 */
    fun rawAngle(degrees: Float): Int =
        (degrees / 360f * ANGLE_SCALE).roundToInt().coerceIn(0, 0xFFFF)

    /**
     * 17 字节定长帧，无校验和：
     * `11 01 55 01 | 02 08 | AH AL | dir | ch | 88 88 88 88 | 00 0D | 0A`。
     */
    fun buildFrame(degrees: Float, clockwise: Boolean, channelCode: Int): ByteArray {
        val raw = rawAngle(degrees)
        return byteArrayOf(
            0x11, 0x01, 0x55, 0x01,
            0x02, 0x08,
            (raw ushr 8).toByte(), (raw and 0xFF).toByte(),
            (if (clockwise) 0x00 else 0x01).toByte(),
            channelCode.toByte(),
            FILL, FILL, FILL, FILL,
            0x00, 0x0D,
            0x0A,
        )
    }

    /** 急停帧：零角度 + 通道 0、方向位 0x01，实测 149 ms 抢断进行中的动作。 */
    fun stopFrame(): ByteArray = byteArrayOf(
        0x11, 0x01, 0x55, 0x01,
        0x02, 0x08,
        0x00, 0x00,
        0x01, 0x00,
        FILL, FILL, FILL, FILL,
        0x00, 0x0D,
        0x0A,
    )

    /** 预计动作耗时（毫秒）。只给 UI/超时参考，不参与安全判定。 */
    fun estimateDurationMs(degrees: Float, dps: Float): Long {
        val safe = abs(degrees).coerceIn(MIN_DEG, MAX_DEG)
        return (safe / dps * 1000f).roundToInt().toLong() + DONE_MARGIN_MS
    }

    /** 完成兜底定时器的总时长：预期动作时长 + 一次回包余量。 */
    fun timeoutMs(degrees: Float, dps: Float): Long = estimateDurationMs(degrees, dps) + TIMEOUT_SLACK_MS

    sealed interface Reply {
        data class Accepted(val tag: Int, val direction: Int) : Reply
        data class Ignored(val reason: String) : Reply
    }

    /**
     * 解析 `FFF4` 回包。位置以真机帧为准，不再沿用旧注释：
     *
     * ```
     * 11 10 11 01 02 08 | AH AL | dir | ch | T1 | 88 …
     * ```
     * - `byte[10]` = `T1`：`0x01` 启动、`0x02` 完成（真机同一次 45° 右转的两帧只有这一字节不同）；
     * - `byte[11]` = `0x88`，是帧尾填充，**不是**标记位；
     * - `byte[8]` = 方向位镜像，仅作诊断记录，不参与状态判定。
     *
     * 旧实现取 `byte[11]` 当标记，永远只读到 `0x88`，于是完成帧从不生效、
     * 每次动作都被 DONE_TIMEOUT 兜住（迟到约 1.4 s，STOP 落到 FALLBACK）。
     */
    fun parseReply(value: ByteArray): Reply {
        if (value.size < MIN_REPLY_BYTES) return Reply.Ignored("SHORT len=${value.size}")
        if (value[0] != 0x11.toByte() || value[1] != 0x10.toByte()) {
            return Reply.Ignored("NOT_A_REPLY " + value.joinToString("") { "%02X".format(it) })
        }
        return Reply.Accepted(tag = value[TAG_INDEX].toInt() and 0xFF, direction = value[8].toInt() and 0xFF)
    }

    sealed interface StopDecision {
        object Send : StopDecision
        data class Refused(val reason: String) : StopDecision
    }

    /**
     * `stop()` 的准入：没有 GATT 链路或没有可写特征值时拒绝并落 ERROR，不抛异常、不卡调用方。
     */
    fun decideStop(hasLink: Boolean, hasWriteCharacteristic: Boolean): StopDecision = when {
        !hasLink -> StopDecision.Refused("NOT_CONNECTED")
        !hasWriteCharacteristic -> StopDecision.Refused("CHARACTERISTIC_MISSING")
        else -> StopDecision.Send
    }
}

/**
 * `DONE` 表示上一条动作已走完、链路仍可复用，与 `READY` 在"能否下发新动作"这一点上等价。
 * `ROTATING` / `CONNECTING` 必须拒绝（防止连点覆盖当前动作），`ERROR` / `DISCONNECTED` 无链路。
 */
internal fun canDispatchTurn(state: State): Boolean =
    state == State.READY || state == State.DONE

/**
 * 一条解析过的回包该触发什么状态迁移。纯逻辑，与 GATT 无关，因此可以在 JVM 单测里
 * 用真机帧原样复核，不需要真机 BLE。
 */
internal sealed interface ReplyDecision {
    /** 启动应答 → `ROTATING`。 */
    object Start : ReplyDecision

    /** 完成应答；[deliver] 为 false 表示同一动作的 DONE 已经投递过（回包与兜底定时器竞争）。 */
    data class Done(val sequence: Int, val deliver: Boolean) : ReplyDecision

    /** 与当前动作无关的回包，必须忽略。 */
    data class Ignore(val reason: String) : ReplyDecision
}

/**
 * 动作序号与 DONE 去重门：`0x02` 回包与兜底定时器可能同帧竞争，两条路径共用这一个门，
 * 保证同一次动作只推一次 `DONE`，也保证旧动作迟到的回包不会终结新动作。
 */
internal class GimbalActionTracker {
    var actionSequence: Int = 0
        private set
    private var doneDeliveredFor: Int = -1
    private var startSeenFor: Int = -1

    /** 开始一次新动作（旋转或停止），返回本次序号。 */
    fun beginAction(): Int {
        actionSequence += 1
        return actionSequence
    }

    fun isDoneDelivered(sequence: Int): Boolean = doneDeliveredFor == sequence

    fun doneDeliveredForCurrent(): Boolean = doneDeliveredFor == actionSequence

    /**
     * Close the current action without reporting progress: a GATT write/ACK failure.
     *
     * Marking the current sequence as settled is what stops the already-armed fallback timer (or a
     * late `0x02`) from publishing `DONE` over the `ERROR` the failure just set. It grants nothing.
     */
    fun abortAction() {
        doneDeliveredFor = actionSequence
        startSeenFor = -1
    }

    /** 首次投递返回 true；同一序号再次投递返回 false。 */
    fun deliverDone(sequence: Int): Boolean {
        if (doneDeliveredFor == sequence) return false
        doneDeliveredFor = sequence
        return true
    }

    /**
     * 回包 → 状态迁移，含迟到回包的闸门。
     *
     * 完成帧只有在三种情况下才认作**当前**动作的完成：
     * 1. 本次动作已经收到过启动帧（真机每次动作都是 `0x01` 后跟 `0x02`）；
     * 2. 本次动作是停止帧（预期时长 0，设备可能不回启动帧）；
     * 3. 已经走过预期动作时长 —— 此时兜底定时器本来就该报 DONE，认这条回包不会提前结束动作。
     *
     * 其余 `0x02` 一律当作旧动作的迟到回包忽略，绝不让它终结新动作。
     */
    fun decide(tag: Int, elapsedMs: Long, expectDoneAfterMs: Long): ReplyDecision = when (tag) {
        GimbalProtocol.TAG_START ->
            if (doneDeliveredFor == actionSequence) {
                ReplyDecision.Ignore("START_AFTER_DONE seq=$actionSequence")
            } else {
                startSeenFor = actionSequence
                ReplyDecision.Start
            }
        GimbalProtocol.TAG_DONE -> {
            val sequence = actionSequence
            when {
                !belongsHere(elapsedMs, expectDoneAfterMs) ->
                    ReplyDecision.Ignore("STALE_DONE seq=$sequence elapsed=${elapsedMs}ms expect=${expectDoneAfterMs}ms")
                doneDeliveredFor == sequence -> ReplyDecision.Done(sequence, deliver = false)
                else -> {
                    doneDeliveredFor = sequence
                    ReplyDecision.Done(sequence, deliver = true)
                }
            }
        }
        else -> ReplyDecision.Ignore("UNKNOWN_TAG $tag")
    }

    private fun belongsHere(elapsedMs: Long, expectDoneAfterMs: Long): Boolean =
        startSeenFor == actionSequence || expectDoneAfterMs == 0L || elapsedMs >= expectDoneAfterMs
}
