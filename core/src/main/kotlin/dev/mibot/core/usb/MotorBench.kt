package dev.mibot.core.usb

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Manual bench skill only. No Brain, autonomous BodyService or physical pose claims. */
enum class MotorAction(val left: Int, val right: Int) {
    LEFT_FORWARD(1,0), LEFT_BACK(-1,0), RIGHT_FORWARD(0,1), RIGHT_BACK(0,-1),
    FORWARD(1,1), BACK(-1,-1), TURN_LEFT(-1,1), TURN_RIGHT(1,-1)
}
data class MotorCalibration(val pwm: Int = 30, val maximum: Int = 64, val minimum: Int = 0,
    val invertLeft: Boolean = false, val invertRight: Boolean = false, val leaseMs: Int = 250) {
    fun validate() { require(maximum in 1..255 && minimum in 0..maximum && pwm in 0..maximum && leaseMs in 50..500) }
    fun outputs(action: MotorAction): Pair<Int,Int> {
        validate()
        val magnitude = if (pwm == 0) 0 else maxOf(pwm, minimum)
        return action.left * magnitude * (if (invertLeft) -1 else 1) to action.right * magnitude * (if (invertRight) -1 else 1)
    }
}
data class MotorReply(val session: Int, val epoch: Int, val seq: Int, val ok: Boolean, val reason: String,
    val left: Int, val right: Int, val enabled: Boolean) {
    companion object {
        fun parse(line: String): MotorReply {
            val p = line.split(' ')
            require(p.size == 9 && p[0] == "M1" && p[4] in listOf("OK", "ERR") && p[8] in listOf("0","1"))
            val reply = MotorReply(p[1].toInt(), p[2].toInt(), p[3].toInt(), p[4] == "OK", p[5], p[6].toInt(), p[7].toInt(), p[8] == "1")
            require(reply.session > 0 && reply.epoch > 0 && reply.seq > 0 && reply.left in -255..255 && reply.right in -255..255)
            return reply
        }
    }
}
data class MotorBenchState(val ready: Boolean = false, val armed: Boolean = false, val busy: Boolean = false,
    val latest: MotorReply? = null, val message: String = "未握手；物理状态未知", val calibration: MotorCalibration = MotorCalibration())

class MotorBenchSkills(private val usb: DiagnosticLink, private val auditApproved: Boolean = false,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sessionFactory: () -> Int = { java.security.SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1 },
    private val clockNs: () -> Long = System::nanoTime) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val guard = Any()
    private var session = 0
    private var epoch = 1
    private var seq = 0
    private var revision = 0
    private var closed = false
    private var emergencyLatched = false
    private var manualUntilNs = 0L
    /** Local reception time of [MotorBenchState.latest]; no reply timestamp crosses the wire. */
    private var latestAtNs = 0L
    private val mutable = MutableStateFlow(MotorBenchState())
    val state = mutable.asStateFlow()
    val physicalGateApproved get() = auditApproved
    init { scope.launch { usb.state.collect { if (!it.portOpen) synchronized(guard) {
        revision++; latestAtNs = 0L
        mutable.value = mutable.value.copy(ready = false, armed = false, busy = false, latest = null)
    } } } }
    fun configure(config: MotorCalibration) = synchronized(guard) {
        config.validate(); stop(); mutable.value = mutable.value.copy(calibration = config)
    }
    private fun exchange(op: String, priority: Boolean = false, onReply: (MotorReply) -> Unit = {}): Job? = synchronized(guard) {
        if (closed || !usb.state.value.portOpen) return null
        if (!priority && mutable.value.busy) return null
        if (seq == Int.MAX_VALUE) { mutable.value = mutable.value.copy(ready = false, armed = false, message = "序列耗尽：停止后重新握手"); if (!priority) return null }
        val requestSeq = if (seq == Int.MAX_VALUE) seq else ++seq
        val requestSession = session
        val requestEpoch = epoch
        val token = revision
        val fence = if (priority) usb.interruptWire(priority = true) else currentFence
        currentFence = fence
        mutable.value = mutable.value.copy(busy = true)
        scope.launch {
            try {
                val line = usb.frame("M1 $requestSession $requestEpoch $requestSeq $op", matches = { line ->
                    val p = line.split(' ')
                    p.size >= 4 && p[0] == "M1" && p[1] == requestSession.toString() && p[3] == requestSeq.toString()
                }, fence = fence, priority = priority)
                synchronized(guard) {
                    if (token != revision || closed) return@synchronized
                    val reply = line?.let(MotorReply::parse)
                    if (reply == null) {
                        latestAtNs = 0L
                        mutable.value = mutable.value.copy(ready = false, armed = false, message = "无有效 ACK；输出/物理状态未知")
                    } else {
                        require(reply.epoch == requestEpoch) { "Unexpected motor epoch" }
                        latestAtNs = clockNs()
                        mutable.value = mutable.value.copy(latest = reply, message = "${reply.reason}: 输出 ${reply.left}/${reply.right}；物理状态未知")
                        if (!reply.ok) mutable.value = mutable.value.copy(armed = false)
                        onReply(reply)
                    }
                }
            } catch (e: Exception) {
                synchronized(guard) {
                    if (token == revision) {
                        latestAtNs = 0L
                        mutable.value = mutable.value.copy(ready = false, armed = false, message = e.message ?: "协议错误")
                    }
                }
                usb.disconnect("Invalid motor reply")
            } finally { synchronized(guard) { if (token == revision) mutable.value = mutable.value.copy(busy = false) } }
        }
    }
    private var currentFence = 0
    fun handshake(): Job? = synchronized(guard) {
        if (closed || mutable.value.busy || !usb.state.value.portOpen) return null
        revision++; session = sessionFactory(); require(session > 0); epoch = 1; seq = 0
        currentFence = usb.interruptWire()
        mutable.value = mutable.value.copy(ready = false, armed = false)
        exchange("HELLO") { reply -> mutable.value = mutable.value.copy(ready = reply.ok && reply.reason == "HELLO" && reply.left == 0 && reply.right == 0) }
    }
    /** STOP fences synchronously, even while a normal request is awaiting its ACK. */
    fun stop(): Job? = synchronized(guard) {
        manualUntilNs = 0L
        revision++; mutable.value = mutable.value.copy(armed = false, busy = false)
        currentFence = usb.interruptWire()
        if (session == 0) { session = sessionFactory(); require(session > 0); seq = 0 }
        if (epoch == Int.MAX_VALUE) mutable.value = mutable.value.copy(ready = false) else epoch++
        exchange("STOP", priority = true)
    }
    fun arm(): Job? = synchronized(guard) {
        val replyAgeNs = clockNs() - latestAtNs
        val replyFresh = latestAtNs != 0L && replyAgeNs in 0..REPLY_FRESH_NS
        if (emergencyLatched || !auditApproved || !mutable.value.ready || epoch == Int.MAX_VALUE ||
            mutable.value.busy || mutable.value.latest?.enabled != true || !replyFresh) {
            val why = if (mutable.value.latest?.enabled == true && !replyFresh)
                "运动锁定：固件状态已过期，须先刷新 STATUS 再 ARM"
            else "运动锁定：须外部审计、已配置固件、停止握手及操作者启用"
            mutable.value = mutable.value.copy(message = why)
            return null
        }
        revision++; epoch++; currentFence = usb.interruptWire()
        exchange("STOP", priority = true) { reply -> mutable.value = mutable.value.copy(armed = reply.ok && reply.reason == "STOP" && reply.left == 0 && reply.right == 0) }
    }
    fun drive(action: MotorAction): Job? = synchronized(guard) {
        if (!mutable.value.armed || !auditApproved || mutable.value.busy) return null
        val (left, right) = mutable.value.calibration.outputs(action)
        manualUntilNs = clockNs() + (mutable.value.calibration.leaseMs + 250L) * 1_000_000L
        // One bounded pulse, no background keepalive, no blind retransmission.
        mutable.value = mutable.value.copy(armed = false)
        exchange("DRIVE $left $right ${mutable.value.calibration.leaseMs}")
    }
    fun status(): Job? = synchronized(guard) { if (session == 0) null else exchange("STATUS") }
    /**
     * E-stop latch. [stop] deliberately keeps the ordinary ①/② meaning, so this is the only
     * path that sends `ESTOP`; the firmware then refuses every motion/authorisation until
     * [acknowledgeEmergency] sends `CLEARSTOP`.
     */
    fun emergencyStop() { synchronized(guard) { emergencyLatched = true; latchStop() } }
    private fun latchStop(): Job? = synchronized(guard) {
        manualUntilNs = 0L
        revision++; mutable.value = mutable.value.copy(armed = false, busy = false)
        currentFence = usb.interruptWire()
        if (session == 0) { session = sessionFactory(); require(session > 0); seq = 0 }
        if (epoch == Int.MAX_VALUE) mutable.value = mutable.value.copy(ready = false) else epoch++
        exchange("ESTOP", priority = true)
    }
    /**
     * The explicit release. A retired/absent serial session is re-established with one `HELLO`
     * before `CLEARSTOP`, because the firmware accepts the release only from a live session.
     * It never ARM's and never resumes the motion that was cut.
     *
     * The local latch is cleared only by the firmware's own answer (`STOPCLEARED`, or `NO_LATCH`
     * when the board already had none). Until that arrives, the local flag keeps refusing ARM —
     * the firmware latch is the authority, and a local "we asked" must not read as "it is clear".
     */
    fun acknowledgeEmergency() {
        val hello = synchronized(guard) {
            if (!closed && usb.state.value.portOpen && (session == 0 || !mutable.value.ready)) handshake() else null
        }
        if (hello == null) sendClearStop()
        else scope.launch { hello.join(); sendClearStop() }
    }
    private fun sendClearStop(): Job? = synchronized(guard) {
        if (closed || !usb.state.value.portOpen || session == 0) return null
        revision++; mutable.value = mutable.value.copy(armed = false, busy = false)
        currentFence = usb.interruptWire()
        exchange("CLEARSTOP", priority = true) { reply ->
            if (reply.ok && reply.reason == "STOPCLEARED") emergencyLatched = false
            // `NO_LATCH` is an explicit statement that the firmware holds no latch: clearing the
            // local copy matches the authoritative state instead of inventing a release.
            if (!reply.ok && reply.reason == "NO_LATCH") emergencyLatched = false
            mutable.value = mutable.value.copy(message = "${reply.reason}: 急停锁存")
        }
    }
    fun disconnect() { val stopping = stop(); scope.launch { stopping?.join(); usb.disconnect("Manual bench disconnected") } }
    fun close() { val stopping = stop(); synchronized(guard) { closed = true }; scope.launch { stopping?.join(); usb.close(); scope.cancel() } }
    private fun stopManualIfNeeded(): Job? = synchronized(guard) {
        if (clockNs() < manualUntilNs) stop() else null
    }
    fun disconnectForBackground() {
        val stopping = stopManualIfNeeded()
        scope.launch { stopping?.join(); usb.disconnect("App backgrounded") }
    }
    fun closeForBackground() {
        val stopping = stopManualIfNeeded()
        synchronized(guard) { closed = true }
        scope.launch { stopping?.join(); usb.close(); scope.cancel() }
    }
    private companion object {
        /**
         * How old the last firmware reply may be for [arm] to trust `enabled`.
         *
         * The reply has no timestamp of its own, so the local reception time is the only age
         * evidence; a STATUS older than this says nothing about what the board allows now. Two
         * seconds matches the telemetry freshness window the rest of the link uses.
         */
        const val REPLY_FRESH_NS = 2_000_000_000L
    }
}
