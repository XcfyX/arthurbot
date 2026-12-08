package dev.mibot.core.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 36-byte ESP-origin ODOM Notify v1. Do not confuse ESP millis with Android elapsedRealtime.
 * No motion authority, no reliability/replay protocol; fresher frames replace older ones.
 */
object EspBleOdomNotify {
    const val SIZE = 36
    const val VERSION = 1
    const val VALID_FLAG = 0x01
    const val IMU_USED_FLAG = 0x02

    data class Frame(
        val boot: Long,
        val originId: Long,
        val sequence: Long,
        val sampledAtMs: Long,
        val emittedAtMs: Long,
        val xMm: Float,
        val yMm: Float,
        val headingDeg: Float,
        val valid: Boolean,
        val imuUsed: Boolean,
    ) {
        val sourceAgeAtEmitMs: Long get() = (emittedAtMs - sampledAtMs) and 0xffffffffL
    }

    fun decode(data: ByteArray): Frame? = runCatching {
        require(data.size == SIZE)
        val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        require((bytes.get().toInt() and 255) == 0x9b)
        require((bytes.get().toInt() and 255) == VERSION)
        val flags = bytes.get().toInt() and 255
        require(flags and 0xfc == 0 && bytes.get().toInt() == 0)
        fun unsigned() = bytes.int.toLong() and 0xffffffffL
        val boot = unsigned()
        val origin = unsigned()
        val sequence = unsigned()
        val sampledAt = unsigned()
        val emittedAt = unsigned()
        val x = bytes.float
        val y = bytes.float
        val heading = bytes.float
        require(boot in 1..Int.MAX_VALUE.toLong() && origin > 0 && sequence > 0)
        require(sampledAt > 0 && emittedAt > 0)
        val age = (emittedAt - sampledAt) and 0xffffffffL
        require(age <= 5_000L)  // stale ESP snapshot or malformed/wrapped timestamp
        val valid = flags and VALID_FLAG != 0
        require(!valid || (x.isFinite() && y.isFinite() && heading.isFinite()))
        Frame(boot, origin, sequence, sampledAt, emittedAt, x, y, heading,
            valid, flags and IMU_USED_FLAG != 0)
    }.getOrNull()

    /** Unsigned monotonic advance. Duplicated/out-of-order Notify never replaces a new pose. */
    fun forwardSequence(previous: Long, incoming: Long): Long? {
        val delta = (incoming - previous) and 0xffffffffL
        return delta.takeIf { it in 1 until 0x80000000L }
    }
}
