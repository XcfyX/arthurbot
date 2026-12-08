package dev.mibot.core.ble

import dev.mibot.core.body.EspFreshness
import dev.mibot.core.body.EspWheel

/**
 * BLE exposes ESP diagnostics only. This transport has no motion encoder, so the console must render
 * every motion affordance as unavailable — and must not be able to render anything else by accident.
 */
enum class BleMotionCapability(val label: String) {
    UNSUPPORTED("未实现 · 已禁用");

    val available: Boolean get() = false

    companion object {
        /** Any unknown string from a future client still resolves to the safe value. */
        fun of(raw: String?): BleMotionCapability = entries.firstOrNull { it.name == raw } ?: UNSUPPORTED
    }
}

/** How an operator should read a BLE error, and whether the safety STOP is still reachable. */
enum class BleErrorClass { NONE, TRANSIENT_RETRY, CONTROL_SESSION_ONLY, SETUP, AUTH, PERMISSION, LINK_FATAL, INPUT, UNKNOWN }

data class BleErrorInfo(
    val code: String,
    val klass: BleErrorClass,
    val message: String,
    /** A send can be attempted; an ACK or mechanical stop still requires evidence. */
    val stopReachable: Boolean,
) {
    val isError: Boolean get() = code.isNotBlank() && klass != BleErrorClass.NONE
}

data class BleWheelReading(val wheel: EspWheel, val pwm: Int?, val counts: Long?) {
    val known: Boolean get() = pwm != null && counts != null
    val active: Boolean get() = pwm != null && pwm != 0
}

/** Everything the BLE page renders for one instant, derived only from client state. */
data class BleConsoleView(
    val connection: String,
    val bonding: String,
    val access: String,
    val mtu: Int,
    val freshness: EspFreshness,
    val firmware: String?,
    val boot: Long?,
    val session: Long?,
    val epoch: Long?,
    val sourceLabel: String?,
    val armed: Boolean?,
    val fault: Boolean?,
    val network: Int?,
    val bleConnections: Int?,
    val wheels: List<BleWheelReading>,
    val stopAck: String,
    val provision: String,
    val motion: BleMotionCapability,
    val error: BleErrorInfo,
    val notes: List<String>,
) {
    val telemetryKnown: Boolean get() = firmware != null
    val protectedReadSucceeded: Boolean get() = access == "PROTECTED_GATT_READ_SUCCEEDED"
}

object BleRules {
    /** Same 2 s window the BLE client uses for "this reading is still worth showing". */
    fun freshness(receivedAtMs: Long, nowMs: Long): EspFreshness = when {
        receivedAtMs <= 0L -> EspFreshness.UNKNOWN
        nowMs < receivedAtMs -> EspFreshness.UNKNOWN
        nowMs - receivedAtMs > EspBleProtocol.FRESH_MS -> EspFreshness.STALE
        else -> EspFreshness.FRESH
    }

    /**
     * The BLE status schema carries `source` (0..3), not the Wi-Fi `owner` string. Only `source == 0`
     * is documented in the client (it is the branch that performs HELLO), so 1..3 are reported as
     * "occupied" without inventing names.
     */
    fun sourceLabel(source: Int?): String? = when (source) {
        null -> null
        0 -> "无主（idle）"
        in 1..3 -> "已被占用 source=$source"
        else -> "UNKNOWN source=$source"
    }

    fun classify(code: String): BleErrorClass = when {
        code.isBlank() -> BleErrorClass.NONE
        code == "BLE_BUSY" -> BleErrorClass.TRANSIENT_RETRY
        code == "CONTROL_SESSION_LOST" -> BleErrorClass.CONTROL_SESSION_ONLY
        code == "OPERATION_TIMEOUT" -> BleErrorClass.TRANSIENT_RETRY
        code.startsWith("GATT_DISCONNECTED") || code.startsWith("GATT_STATUS") || code == "GATT_FAILED" -> BleErrorClass.LINK_FATAL
        code == "GATT_START_FAILED" || code == "SERVICE_UNSUPPORTED" || code == "COMMAND_UNSUPPORTED" ||
            code == "CHARACTERISTIC_UNSUPPORTED" || code == "RESPONSE_CCCD_UNSUPPORTED" ||
            code == "NOTIFY_SETUP_FAILED" || code == "MTU_247_REQUIRED" -> BleErrorClass.SETUP
        code == "SESSION_OR_AUTH_REJECTED" || code == "STATUS_OR_AUTH_REJECTED" -> BleErrorClass.AUTH
        code == "HELLO_OR_OWNER_REJECTED" -> BleErrorClass.CONTROL_SESSION_ONLY
        code == "BOOT_OR_SESSION_CHANGED" -> BleErrorClass.CONTROL_SESSION_ONLY
        code == "BLUETOOTH_PERMISSION_REQUIRED" -> BleErrorClass.PERMISSION
        code == "PAIR_FIRST" || code == "PAIRING_REQUIRED" || code == "SELECT_DISCOVERED_DEVICE" || code == "INVALID_NETWORK_INPUT" ||
            code == "WIFI_SESSION_NOT_CLOSED" -> BleErrorClass.INPUT
        code == "PAIRING_REJECTED" || code == "PAIRING_FAILED" || code == "PAIRING_TIMEOUT" -> BleErrorClass.SETUP
        code.startsWith("SCAN_FAILED") || code == "SCAN_START_FAILED" || code == "BLUETOOTH_DISABLED_OR_UNAVAILABLE" -> BleErrorClass.SETUP
        code == "DISCONNECTED" || code == "NOT_CONNECTED" || code == "SESSION_EXHAUSTED" -> BleErrorClass.LINK_FATAL
        else -> BleErrorClass.UNKNOWN
    }

    fun explain(code: String): String = when {
        code.isBlank() -> "无 BLE 错误"
        code == "BLE_BUSY" -> "上一条 ATT 操作未完成，本次操作被拒绝（不排队）。瞬态，可稍后重试。"
        code == "CONTROL_SESSION_LOST" -> "控制会话丢失：HEARTBEAT 回执不匹配，原因待真实日志确认。STOP 能否尝试发送另按当前链路和会话判断。"
        code == "OPERATION_TIMEOUT" -> "ATT 操作超过 8 s 未完成，链接已关闭以避免错配回执。"
        code.startsWith("GATT_DISCONNECTED") -> "GATT 已断开（$code）。"
        code.startsWith("GATT_STATUS") -> "GATT 回执状态错误（$code）。"
        code == "GATT_FAILED" -> "GATT 操作失败，原因未分类。"
        code == "MTU_247_REQUIRED" -> "协商 MTU 低于 247，无法承载状态帧；链接已关闭。"
        code == "SERVICE_UNSUPPORTED" -> "对端未提供 ESP-COMM/1.1 BLE 服务，可能不是 MiBot 固件。"
        code == "SESSION_OR_AUTH_REJECTED" || code == "STATUS_OR_AUTH_REJECTED" -> "会话或保护读被拒绝：凭据/配对不被对端接受。"
        code == "HELLO_OR_OWNER_REJECTED" -> "HELLO 被拒绝：对端已有其他 Owner，本客户端只保留只读诊断。"
        code == "BOOT_OR_SESSION_CHANGED" -> "boot/session 变化，旧遥测已作废，需重新连接。"
        code == "BLUETOOTH_PERMISSION_REQUIRED" -> "缺少蓝牙权限。"
        code == "PAIR_FIRST" -> "请先完成系统配对。"
        code == "PAIRING_REQUIRED" -> "连接过程中未完成系统配对（配对弹窗被取消或超时），请重试并输入配对码。"
        code == "SELECT_DISCOVERED_DEVICE" -> "请先在扫描结果中选择设备。"
        code == "WIFI_SESSION_NOT_CLOSED" -> "Wi-Fi 控制会话未关闭，BLE 连接被门禁拒绝。"
        code == "INVALID_NETWORK_INPUT" -> "配网输入非法（SSID 1–32 字节、密码 8–63 字节且无换行）。"
        code == "BLUETOOTH_DISABLED_OR_UNAVAILABLE" -> "蓝牙未开启或不可用。"
        code.startsWith("SCAN_FAILED") || code == "SCAN_START_FAILED" -> "BLE 扫描失败（$code）。"
        code == "PAIRING_TIMEOUT" -> "系统配对超时。"
        code == "PAIRING_REJECTED" || code == "PAIRING_FAILED" -> "系统配对未成功。"
        code == "NOT_CONNECTED" || code == "DISCONNECTED" -> "未连接。"
        code == "SESSION_EXHAUSTED" -> "会话序号耗尽，须重连。"
        else -> "$code（未分类，请按原样上报）"
    }

    fun stopReachable(connection: String, sessionReady: Boolean, permissionGranted: Boolean,
        sequence: Long, epoch: Long, stopQueued: Boolean): Boolean =
        connection == "CONNECTED" && sessionReady && permissionGranted && !stopQueued &&
            sequence in 0 until Int.MAX_VALUE.toLong() && epoch in 1 until Int.MAX_VALUE.toLong()

    fun error(code: String, stopReachable: Boolean = false): BleErrorInfo {
        val klass = classify(code)
        return BleErrorInfo(code, klass, explain(code), stopReachable)
    }

    /** `null` whenever the wheel is absent from the frame, so the UI can render an explicit UNKNOWN. */
    fun wheel(wheel: EspWheel, pwm: List<Int>, counts: List<Long>): BleWheelReading {
        val index = wheel.index
        return BleWheelReading(
            wheel = wheel,
            pwm = pwm.getOrNull(index),
            counts = counts.getOrNull(index),
        )
    }
}

object BleConsoleModel {
    private val staticNotes = listOf(
        "BLE 运动未实现：本页不提供 ARM/DRIVE，也不解锁任何运动能力。",
        "GATT 保护读成功只证明读被接受，不等于 MITM 认证；配对状态也不是链路认证证明。",
        "STOP ACK 只代表对端收到命令，不代表机械停止。",
        "BLE 状态帧没有 owner 字段，只有 source（0=无主，1..3=被占用）；owner 语义需固件契约确认。",
    )

    fun build(
        connection: String,
        error: String,
        bonding: String,
        access: String,
        mtu: Int,
        telemetry: EspBleProtocol.Status?,
        receivedAtMs: Long,
        nowMs: Long,
        stopResult: String,
        provisionResult: String,
        motionCapability: String,
        stopReachable: Boolean = false,
    ): BleConsoleView {
        val freshness = BleRules.freshness(receivedAtMs, nowMs)
        // A stale or absent frame must not produce numbers.
        val live = freshness == EspFreshness.FRESH
        val frame = telemetry?.takeIf { live }
        return BleConsoleView(
            connection = connection,
            bonding = bonding,
            access = access,
            mtu = mtu,
            freshness = freshness,
            firmware = frame?.firmware,
            boot = frame?.boot,
            session = frame?.session,
            epoch = frame?.epoch,
            sourceLabel = frame?.let { BleRules.sourceLabel(it.source) },
            armed = frame?.armed,
            fault = frame?.fault,
            network = frame?.network,
            bleConnections = frame?.bleConnections,
            wheels = EspWheel.ORDER.map { BleRules.wheel(it, frame?.pwm.orEmpty(), frame?.counts.orEmpty()) },
            stopAck = stopResult,
            provision = provisionResult,
            motion = BleMotionCapability.of(motionCapability),
            error = BleRules.error(error, connection == "CONNECTED" && stopReachable),
            notes = buildList {
                addAll(staticNotes)
                if (connection == "CONNECTED" && !live) add("已连接但遥测不新鲜：所有数值按未知显示。")
                if (mtu in 1 until 247) add("当前 MTU $mtu 低于 247；不影响只读诊断，但状态帧可能被截断。")
                if (frame?.fault == true) add("对端上报 fault=true。")
            },
        )
    }
}
