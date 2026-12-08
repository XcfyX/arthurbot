package dev.mibot.core.body

/**
 * Channel order for the four-wheel telemetry arrays (`pwm[]` / `counts[]`).
 *
 * This is a documented firmware contract, not a UI preference:
 *  - docs/MINI_HARDWARE_BASELINE.md: "Existing firmware order LF/LR/RF/RR means these same wheels"
 *  - docs/HARDWARE.md: "Four independent wheels/encoders; LF+LR left, RF+RR right"
 *  - firmware/motor-bench/motor_bench/Config.h: "// LF / LR / RF / RR, each independently wired"
 *  - consistent with the per-wheel residuals in
 *    docs/evidence/full-integration/20261013/final-field-checkpoint.json (LF→0, LR→1, RF→2, RR→3)
 *
 * The index is what telemetry actually carries; [side]/[axle] are the documented reading of that
 * index. Nothing here is a measurement, a calibration or a physical-motion claim.
 */
enum class EspWheel(val index: Int, val label: String, val side: String, val axle: String) {
    LEFT_FRONT(0, "LF", "左", "前"),
    LEFT_REAR(1, "LR", "左", "后"),
    RIGHT_FRONT(2, "RF", "右", "前"),
    RIGHT_REAR(3, "RR", "右", "后");

    val display: String get() = "$label · $side$axle"

    companion object {
        val ORDER: List<EspWheel> = entries.toList()
        const val CHANNEL_COUNT = 4
        fun ofIndex(index: Int): EspWheel? = entries.getOrNull(index)
    }
}

/** Telemetry duty-cycle bound enforced by the ESP and re-checked by EspWifiClient. */
const val ESP_PWM_LIMIT = 255

/** Absence of a value must render as unknown, never as a number. */
enum class EspValueState { KNOWN, UNKNOWN }

/** How well the client can actually observe a capability right now. */
enum class EspSupportLevel {
    /** Present in telemetry and already surfaced by EspWifiClient. */
    AVAILABLE,
    /** Present in real ESP telemetry but not parsed by the current client. */
    NOT_PARSED,
    /** Not present in the telemetry schema at all. */
    NOT_IN_TELEMETRY,
    /** Present, but the physical calibration behind it was never measured. */
    UNCALIBRATED,
    /** Requires the physical device; software cannot establish it. */
    DEVICE_REQUIRED,
}

data class EspCapability(val name: String, val level: EspSupportLevel, val note: String)

/**
 * Honest inventory of what the console may show. Only [EspSupportLevel.AVAILABLE] entries are
 * rendered as live values; everything else is rendered as an explicit gap, not as a placeholder zero.
 */
object EspCapabilityMatrix {
    val entries: List<EspCapability> = listOf(
        EspCapability("四轮 PWM（-255..255）", EspSupportLevel.AVAILABLE, "telemetry pwm[0..3]，客户端已校验范围"),
        EspCapability("四轮编码器计数", EspSupportLevel.AVAILABLE, "telemetry counts[0..3]，固件有界32位原始计数"),
        EspCapability("轮位 ↔ 通道索引映射", EspSupportLevel.AVAILABLE, "固件契约 LF/LR/RF/RR；非测量结论"),
        EspCapability("连接 / 固件 / IP / Owner / Boot", EspSupportLevel.AVAILABLE, "客户端已解析并去重 boot 变化"),
        EspCapability("enabled / armed / fault / watchdogExpired", EspSupportLevel.AVAILABLE, "全局标志，非每轮"),
        EspCapability("STATUS / STOP / ARM / DRIVE 回执", EspSupportLevel.AVAILABLE, "按 session+epoch+seq 严格匹配"),
        EspCapability("ACK 往返时延与心跳新鲜度", EspSupportLevel.AVAILABLE, "STATUS/STOP 往返 + 控制回执龄期"),
        EspCapability("mDNS 设备发现", EspSupportLevel.AVAILABLE, "_mibot._tcp，最多 8 个候选"),
        EspCapability("BLE 就绪 / 连接数", EspSupportLevel.AVAILABLE, "仅当 ESP 上报 bleReady/bleConnections"),
        EspCapability("PWM / 计数趋势曲线", EspSupportLevel.AVAILABLE, "本客户端按真实遥测帧采样构建，非均匀时间轴"),
        EspCapability("每轮故障位", EspSupportLevel.NOT_IN_TELEMETRY, "遥测只有全局 fault"),
        EspCapability("每轮编码器有效性位掩码", EspSupportLevel.NOT_PARSED, "现场证据含 encoderValid，客户端未解析"),
        EspCapability("每轮速度 / RPM", EspSupportLevel.NOT_PARSED, "现场证据含 speedAt/speedAvailable，客户端未解析"),
        EspCapability("车轮 CPR", EspSupportLevel.UNCALIBRATED, "手转重复测量候选 LF/LR/RF/RR=2757/2774/2744/2779；角度误差未量化，非正式标定"),
        EspCapability("每轮转向极性 / 反向配置", EspSupportLevel.UNCALIBRATED, "现有接线与反向配置已记录；新7b实体方向仍待复验"),
        EspCapability("最低有效 PWM 与安全上限", EspSupportLevel.UNCALIBRATED, "新7b起转阈值待测；手动原始 PWM 已开放 1–255；真实起转阈值仍需要实测"),
        EspCapability("物理停稳 / 停止距离", EspSupportLevel.DEVICE_REQUIRED, "ACK 只代表接收，不等于机械停止"),
    )

    fun byLevel(level: EspSupportLevel): List<EspCapability> = entries.filter { it.level == level }
}

/** One validated four-channel telemetry observation. Invalid frames are rejected, never guessed. */
data class EspTelemetryFrame(val atMs: Long, val pwm: List<Int>, val counts: List<Long>) {
    val valid: Boolean
        get() = atMs > 0 && pwm.size == EspWheel.CHANNEL_COUNT && counts.size == EspWheel.CHANNEL_COUNT &&
            pwm.all { it in -ESP_PWM_LIMIT..ESP_PWM_LIMIT }

    companion object {
        /** @return null when the observation is missing or out of contract, so callers record a gap. */
        fun of(atMs: Long, pwm: List<Int>, counts: List<Long>): EspTelemetryFrame? =
            EspTelemetryFrame(atMs, pwm, counts).takeIf { it.valid }
    }
}

/**
 * Telemetry identity. A new boot, a new session or a different link means the previous samples
 * describe a different run of the controller, so no statistic may be carried across the change.
 */
data class EspLinkIdentity(val boot: Long, val session: Long, val connection: String) {
    /** Only a connected link with an issued session and a boot id can produce comparable samples. */
    val usable: Boolean get() = boot > 0 && session > 0 && connection == "CONNECTED"
}

/**
 * Bounded per-wheel history built only from validated telemetry frames.
 *
 * An absent, malformed or out-of-order frame appends an explicit gap instead of interpolating, so a
 * plotted curve can never invent motion that was not reported. Gaps are also inserted when the
 * stream goes stale, which is why [push] takes a nullable frame.
 */
class EspTrendHistory(val capacityPerWheel: Int = 120, private val maxGapMs: Long = EspLinkPolicy.TELEMETRY_MS) {
    init { require(capacityPerWheel in 2..4096) { "capacityPerWheel must be in 2..4096, was $capacityPerWheel" } }

    private val times = ArrayDeque<Long>(capacityPerWheel)
    private val pwmSeries = List(EspWheel.CHANNEL_COUNT) { ArrayDeque<Int?>(capacityPerWheel) }
    private val countsSeries = List(EspWheel.CHANNEL_COUNT) { ArrayDeque<Long?>(capacityPerWheel) }
    private var identity: EspLinkIdentity? = null

    val size: Int get() = times.size

    /**
     * Cut the history whenever the controller identity changes (boot, session or link), so an encoder
     * delta can never be computed across two different sessions or across a reconnection.
     *
     * @return true when the identity changed and the history was cleared.
     */
    fun cutIfIdentityChanged(next: EspLinkIdentity): Boolean {
        val previous = identity
        identity = next
        if (previous == null || previous == next) return false
        clear()
        return true
    }
    val knownFrames: Int get() = pwmSeries[EspWheel.LEFT_FRONT.index].count { it != null }
    val gaps: Int get() = size - knownFrames

    /** @return true when the frame became data, false when a gap was recorded instead. */
    fun push(frame: EspTelemetryFrame?, atMs: Long): Boolean {
        val ordered = times.lastOrNull()?.let { atMs > it } ?: (atMs > 0)
        val accepted = ordered && frame != null && frame.valid
        if (!ordered) return false
        append(times, atMs)
        for (wheel in EspWheel.ORDER) {
            append(pwmSeries[wheel.index], if (accepted) frame!!.pwm[wheel.index] else null)
            append(countsSeries[wheel.index], if (accepted) frame!!.counts[wheel.index] else null)
        }
        return accepted
    }

    private fun <T> append(series: ArrayDeque<T>, value: T) {
        if (series.size == capacityPerWheel) series.removeFirst()
        series.addLast(value)
    }

    fun times(): List<Long> = times.toList()
    fun pwm(wheel: EspWheel): List<Int?> = pwmSeries[wheel.index].toList()
    fun counts(wheel: EspWheel): List<Long?> = countsSeries[wheel.index].toList()

    /**
     * Per-sample count difference. Null whenever either side is a gap or the two samples are farther
     * apart than [maxGapMs], because a difference across an outage is not a measured increment.
     */
    fun delta(wheel: EspWheel): List<Long?> {
        val counts = countsSeries[wheel.index]
        return List(counts.size) { index ->
            if (index == 0) null
            else {
                val previous = counts[index - 1]
                val current = counts[index]
                if (previous == null || current == null || times[index] - times[index - 1] > maxGapMs) null
                else current - previous
            }
        }
    }

    /** Newest known reading for one wheel, or null when the newest sample is a gap. */
    fun latest(wheel: EspWheel): Int? = pwmSeries[wheel.index].lastOrNull()
    fun latestCounts(wheel: EspWheel): Long? = countsSeries[wheel.index].lastOrNull()

    fun clear() {
        times.clear()
        for (series in pwmSeries) series.clear()
        for (series in countsSeries) series.clear()
    }
}

enum class EspFreshness { FRESH, STALE, UNKNOWN }

/** What the console sampler should append for one poll. Kept in core so the policy is unit-testable. */
sealed interface EspSampleDecision {
    data object Idle : EspSampleDecision
    data class Frame(val atMs: Long) : EspSampleDecision
    data class Gap(val atMs: Long) : EspSampleDecision
}

object EspFrameSampler {
    /**
     * A frame is appended only when telemetry actually delivered a new observation, and a gap only
     * once the stream has been silent for longer than the shared freshness limit. Polling therefore
     * never creates samples, so the plotted trend can never look denser than real telemetry.
     */
    fun decide(
        receivedAtMs: Long,
        lastFrameAtMs: Long,
        lastAppendAtMs: Long,
        nowMs: Long,
        freshnessLimitMs: Long = EspLinkPolicy.TELEMETRY_MS,
    ): EspSampleDecision = when {
        receivedAtMs > 0 && receivedAtMs != lastFrameAtMs -> EspSampleDecision.Frame(receivedAtMs)
        lastFrameAtMs > 0 && nowMs - lastAppendAtMs > freshnessLimitMs -> EspSampleDecision.Gap(nowMs)
        else -> EspSampleDecision.Idle
    }
}

/**
 * Whether the manual controls may currently be attempted. The UI uses this to grey out buttons; the
 * client still re-checks every precondition and can refuse, so this is never the only guard.
 */
data class EspManualGate(val armBlockers: List<String>, val holdBlockers: List<String>) {
    val armEnabled: Boolean get() = armBlockers.isEmpty()
    val holdEnabled: Boolean get() = armBlockers.isEmpty() && holdBlockers.isEmpty()
    val holdReason: String get() = holdBlockers.joinToString("；")
}

/** Pure presentation rules shared by the console UI and its tests. */
object EspConsoleRules {
    /**
     * Freshness window the *client* enforces before ARM and before every DRIVE:
     * `EspWifiClient.arm()` and `drive()` both bail out when `now - receivedAt` is outside `0..500`.
     * The console must use this window for the ARM/hold gate, otherwise the UI enables a button that
     * the transport will silently ignore. [EspLinkPolicy.TELEMETRY_MS] (2000 ms) stays the display
     * freshness limit only — it answers "is the reading still worth showing", not "may I command".
     */
    const val ARM_FRESHNESS_MS = 500L

    fun freshness(receivedAtMs: Long, nowMs: Long, limitMs: Long = EspLinkPolicy.TELEMETRY_MS): EspFreshness = when {
        receivedAtMs <= 0 -> EspFreshness.UNKNOWN
        nowMs < receivedAtMs -> EspFreshness.UNKNOWN
        nowMs - receivedAtMs > limitMs -> EspFreshness.STALE
        else -> EspFreshness.FRESH
    }

    /** Freshness judged against the client's own ARM/DRIVE window rather than the display window. */
    fun commandFreshness(receivedAtMs: Long, nowMs: Long): EspFreshness =
        freshness(receivedAtMs, nowMs, ARM_FRESHNESS_MS)

    /** ARM is refused by the client unless every one of these already holds. */
    fun armBlockers(connection: String, enabled: Boolean, fault: Boolean, owner: String, receivedAtMs: Long, nowMs: Long): List<String> = buildList {
        if (connection != "CONNECTED") add("链路未连接（$connection）")
        if (!enabled) add("ESP enabled=false")
        if (fault) add("ESP 故障中")
        if (owner != "WIFI") add("Owner=$owner，非 WIFI")
        if (commandFreshness(receivedAtMs, nowMs) != EspFreshness.FRESH) {
            add("遥测不新鲜（>${ARM_FRESHNESS_MS} ms，客户端 ARM/DRIVE 门禁）")
        }
    }

    fun armAllowed(connection: String, enabled: Boolean, fault: Boolean, owner: String, receivedAtMs: Long, nowMs: Long): Boolean =
        armBlockers(connection, enabled, fault, owner, receivedAtMs, nowMs).isEmpty()

    /** Manual hold is additionally gated on the ARM permit held by the client. */
    fun holdBlockers(motionPermit: Boolean, armed: Boolean, magnitude: Int): List<String> = buildList {
        if (!motionPermit) add("尚未 ARM（无运动许可）")
        if (!armed) add("ESP 未 armed")
        if (magnitude == 0) add("幅值为 0")
    }

    /**
     * Single composite gate for the manual page. A hold is only attempted when the link, ESP flags,
     * Owner, telemetry freshness, ARM permit and magnitude are all currently valid — the same
     * conditions `EspWifiClient.drive()` checks before it will send anything.
     */
    fun manualGate(
        connection: String,
        enabled: Boolean,
        fault: Boolean,
        owner: String,
        receivedAtMs: Long,
        motionPermit: Boolean,
        armed: Boolean,
        magnitude: Int,
        nowMs: Long,
    ): EspManualGate {
        val arm = armBlockers(connection, enabled, fault, owner, receivedAtMs, nowMs)
        val hold = buildList {
            addAll(arm)
            addAll(holdBlockers(motionPermit, armed, magnitude))
        }
        return EspManualGate(arm, hold)
    }

    /** Human explanation for the raw error codes produced by EspWifiClient. */
    fun explainError(code: String): String {
        // EspWifiClient reports compound reasons such as "DRIVE_REJECTED:<result>".
        if (code.startsWith("DRIVE_REJECTED")) {
            val detail = code.substringAfter(':', "").ifBlank { "无原因" }
            return "DRIVE 被 ESP 拒绝（$detail），已立即 STOP"
        }
        return when (code) {
            "" -> "无连接错误"
            "INVALID_HOST_OR_TOKEN" -> "请输入局域网地址和有效凭据"
            "SESSION_HTTP_401", "SESSION_HTTP_403" -> "凭据被拒绝，已停止自动重连；请检查后重试"
            "SESSION_HTTP_404" -> "地址可达但未找到 /session；请确认是 MiBot ESP 固件"
            "HANDSHAKE_TIMEOUT" -> "握手超时，正在恢复诊断连接"
            "BOOT_CHANGED" -> "ESP 已重启，会话已撤销，正在重新建立诊断连接"
            "SESSION_CHANGED" -> "会话已改变，旧回执已拒绝"
            "INVALID_SESSION_REPLY" -> "会话回复不符合契约，已断开"
            "UNSUPPORTED_PROTOCOL" -> "对端协议不是 ESP-COMM/1.1，已断开"
            "INVALID_ESP_REPLY" -> "遥测载荷不符合契约，已断开"
            "WIFI_LOCK_UNAVAILABLE" -> "无法保持 Wi-Fi 连接；请检查应用权限或系统限制后重试"
            "CONTROL_ACK_STALE", "STATUS_ACK_TIMEOUT", "STOP_ACK_TIMEOUT" -> "控制回执超时，已撤销连接；STOP 结果未知，请检查网络"
            "TELEMETRY_STALE" -> "遥测过期，状态已撤销；正在恢复诊断连接"
            "SEND_FAILED" -> "控制通道发送失败，已撤销连接"
            "SOCKET_CLOSED", "SOCKET_FAILED" -> "链路中断，正在恢复诊断连接"
            "DIAGNOSTIC_LINK_INTERRUPTION" -> "已执行诊断性断链（故障注入）"
            "ARM_REJECTED" -> "ARM 被 ESP 拒绝"
            else -> "$code；请检查 ESP 电源与同一 Wi-Fi"
        }
    }
}

/** Per-wheel row rendered by the console. Null members must be shown as unknown. */
data class EspWheelView(
    val wheel: EspWheel,
    val pwm: Int?,
    val counts: Long?,
    val delta: Long?,
    val pwmTrend: List<Int?>,
    val countsTrend: List<Long?>,
) {
    val pwmState: EspValueState get() = if (pwm == null) EspValueState.UNKNOWN else EspValueState.KNOWN
    val countsState: EspValueState get() = if (counts == null) EspValueState.UNKNOWN else EspValueState.KNOWN
    val active: Boolean get() = pwm != null && pwm != 0
}

/** Everything the dashboard renders for one instant, derived only from real telemetry. */
data class EspConsoleView(
    val freshness: EspFreshness,
    val connection: String,
    val wheels: List<EspWheelView>,
    val knownFrames: Int,
    val gaps: Int,
    val anomalies: List<String>,
) {
    val wheelByIndex: Map<EspWheel, EspWheelView> get() = wheels.associateBy { it.wheel }
}

object EspConsoleModel {
    /** Pure assembly step; the Compose layer adds no numbers of its own. */
    fun build(
        connection: String,
        receivedAtMs: Long,
        nowMs: Long,
        history: EspTrendHistory,
        fault: Boolean,
        watchdogExpired: Boolean,
        owner: String,
        armed: Boolean,
        enabled: Boolean,
        motionPermit: Boolean,
        stopAck: String = "NOT_SENT",
    ): EspConsoleView {
        val freshness = EspConsoleRules.freshness(receivedAtMs, nowMs)
        val live = freshness == EspFreshness.FRESH
        val wheels = EspWheel.ORDER.map { wheel ->
            EspWheelView(
                wheel = wheel,
                // Stale telemetry must not be rendered as a current value.
                pwm = history.latest(wheel).takeIf { live },
                counts = history.latestCounts(wheel).takeIf { live },
                delta = history.delta(wheel).lastOrNull().takeIf { live },
                pwmTrend = history.pwm(wheel),
                countsTrend = history.counts(wheel),
            )
        }
        val anomalies = buildList {
            when (freshness) {
                EspFreshness.UNKNOWN -> add("遥测未知：尚无有效样本")
                EspFreshness.STALE -> add("遥测过期：超过 ${EspLinkPolicy.TELEMETRY_MS} ms 未收到样本")
                EspFreshness.FRESH -> Unit
            }
            if (fault) add("ESP 上报故障 fault=true")
            if (watchdogExpired) add("ESP watchdog 已过期")
            if (owner != "WIFI" && owner != "UNKNOWN") add("Owner=$owner：控制通道不归本客户端")
            if (enabled && !armed) add("ESP 已启用但未 ARM")
            if (motionPermit) add("运动许可有效（仍受 250 ms 绝对到期限制）")
            if (stopAck.startsWith("TIMEOUT") || stopAck == "STOP_REJECTED") add("STOP 回执异常：$stopAck")
        }
        return EspConsoleView(freshness, connection, wheels, history.knownFrames, history.gaps, anomalies)
    }
}
