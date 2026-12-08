package dev.mibot.core.scale

/**
 * AFU-WL-TZ-A1（蚂蚁阿福 / 沃莱体脂秤）纯协议层。
 *
 * 逐字节移植自 `afu-scale-toolkit/python/afu_scale/protocol.py`，输入输出都是字节，
 * 不依赖 Android，方便用真机抓包帧做回归测试。
 *
 * 20 字节通知帧：
 * ```
 * [0]     0xAC                     帧头
 * [1]     序号                       bit7 = 1 表示设备报错
 * [2..17] 负载 16 字节
 * [18]    包类型                     0xD5 体重 / 0xD6 阻抗 / 0xD8 历史
 * [19]    (group << 5) | checksum   checksum = sum([2..18]) & 0x1F
 * ```
 *
 * **注意负载偏移**：解析用的“负载”是把它重组成 18 字节的 payload —— `payload[0] = raw[1]`，
 * `payload[17] = raw[18]`。直接用 raw 的偏移去读会整体错一位，5 路电极帧会差 0.2kg。
 *
 * 体重字段（u32 大端，位于 raw[2..5]）：
 * ```
 * bit 31     稳定标志
 * bit 21-23  lb 刻度
 * bit 18-20  kg 刻度
 * bit 0-17   克数（0..262143，18 位）
 * ```
 */
object AfuScaleProtocol {
    const val HEADER = 0xAC
    const val PACKET_WEIGHT = 0xD5
    const val PACKET_ADC = 0xD6
    const val PACKET_HISTORY = 0xD8
    const val PACKET_LEN = 20
    const val PAYLOAD_LEN = 18

    const val NAME_PREFIX = "AFU-WL"
    const val SERVICE_UUID = "0000ffb0-0000-1000-8000-00805f9b34fb"
    const val WRITE_UUID = "0000ffb1-0000-1000-8000-00805f9b34fb"
    const val NOTIFY_UUID = "0000ffb2-0000-1000-8000-00805f9b34fb"
    const val DEVICE_TYPE_DEFAULT = 0x27

    /** 放宽信号门限，不再局限于 2 米内（覆盖全宿舍范围）。 */
    const val MIN_RSSI = -95

    data class ScaleFrame(
        val seq: Int,
        val raw: ByteArray,
        /** 18 字节，raw[1..18]。 */
        val payload: ByteArray,
        val group: Int,
        val packetType: Int,
        val checksumOk: Boolean = true,
        val error: Boolean = false,
    ) {
        val isWeight: Boolean get() = packetType == PACKET_WEIGHT
        val isAdc: Boolean get() = packetType == PACKET_ADC
        val isHistory: Boolean get() = packetType == PACKET_HISTORY

        // ByteArray 默认引用相等；数据类按内容语义更便于测试与日志比较。
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ScaleFrame) return false
            return seq == other.seq && raw.contentEquals(other.raw) &&
                payload.contentEquals(other.payload) && group == other.group &&
                packetType == other.packetType && checksumOk == other.checksumOk && error == other.error
        }

        override fun hashCode(): Int {
            var result = seq
            result = 31 * result + raw.contentHashCode()
            result = 31 * result + payload.contentHashCode()
            result = 31 * result + group
            result = 31 * result + packetType
            result = 31 * result + checksumOk.hashCode()
            result = 31 * result + error.hashCode()
            return result
        }
    }

    data class WeightSample(
        val weightKg: Double,
        /** 原始克数，18 位（最大 262143）。绝不能用 16 位存：73.6kg 会被截成 8.05kg。 */
        val grams: Int,
        val stable: Boolean,
        val kgDivision: Int,
        val mode: Int = 0,
        val algType: Int = 0,
    )

    data class AdcSample(
        val count: Int,
        val raw: List<Int>,
        val adcs: List<Double>,
        val mode: Int = 0,
        val weight: WeightSample? = null,
    ) {
        val hasWeight: Boolean get() = weight != null
        val hasImpedance: Boolean get() = adcs.any { it > 0.0 }
    }

    data class HistoryEvent(
        val deviceType: Int,
        val historyType: Int,
        val timestamp: Long,
        val weight: WeightSample,
        val adcs: List<Int>,
    )

    class FrameError(message: String) : IllegalArgumentException(message)

    private fun be16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun be32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFFL) shl 24) or
            ((b[off + 1].toLong() and 0xFFL) shl 16) or
            ((b[off + 2].toLong() and 0xFFL) shl 8) or
            (b[off + 3].toLong() and 0xFFL)

    /** 校验和覆盖 raw[2..18]。 */
    fun checksumOf(raw: ByteArray): Int {
        var sum = 0
        for (i in 2..18) sum += raw[i].toInt() and 0xFF
        return sum and 0x1F
    }

    /** 与固件/官方 App 一致的取整：小数部分 >= .9 时进一。 */
    private fun pyGetInt(value: Double): Int {
        val whole = value.toInt()
        var tens = (value * 10.0).toInt() % 10
        if (tens < 0) tens += 10
        return if (tens >= 9) whole + 1 else whole
    }

    private fun round2(value: Double): Double = Math.round(value * 100.0) / 100.0

    /**
     * 把克数按秤的刻度换算成 kg。
     *
     * division 描述显示精度（0.01 / 0.05 / 0.1kg ...），不能简单 grams/1000，
     * 否则 0.05 刻度的秤会到处是尾数。规则逐行对齐厂商固件。
     */
    fun gunitKg(grams: Int, division: Int): Double {
        val value = grams / 1000.0
        return when (division) {
            0 -> ((pyGetInt(value * 1000.0) + 5) / 10.0).toInt() / 100.0
            1 -> {
                var raw = pyGetInt(value * 1000.0)
                if (raw % 10 == 9) raw += 10
                var scaled = (raw / 10.0).toInt()
                if (scaled % 2 != 0) scaled += 1
                scaled / 100.0
            }
            2 -> {
                val raw = ((pyGetInt(value * 1000.0) + 20) / 10.0).toInt()
                val scaled = if (raw % 10 >= 5) (raw / 10) * 10 + 5 else (raw / 10) * 10
                scaled / 100.0
            }
            3 -> ((pyGetInt(value * 100.0) + 5) / 10.0).toInt() / 10.0
            4 -> {
                var raw = pyGetInt(value * 100.0)
                if (raw % 10 == 9) raw += 10
                var scaled = (raw / 10.0).toInt()
                if (scaled % 2 != 0) scaled += 1
                scaled / 10.0
            }
            else -> Math.round(value * 10.0) / 10.0
        }
    }

    /** 校验并切出一帧。不合法直接抛 [FrameError]，调用方决定丢弃还是报错。 */
    fun parseFrame(raw: ByteArray): ScaleFrame {
        if (raw.size < PACKET_LEN) throw FrameError("长度不足: ${raw.size} < $PACKET_LEN")
        if (raw[0].toInt() and 0xFF != HEADER) throw FrameError("帧头不对: 0x%02X".format(raw[0].toInt() and 0xFF))
        if (raw[1].toInt() and 0x80 != 0) throw FrameError("设备报错帧")
        val expect = checksumOf(raw)
        val actual = raw[19].toInt() and 0x1F
        if (expect != actual) throw FrameError("校验和不符: 期望 0x%02X 实际 0x%02X".format(expect, actual))
        val body = raw.copyOf(PACKET_LEN)
        return ScaleFrame(
            seq = raw[1].toInt() and 0xFF,
            raw = body,
            payload = body.copyOfRange(1, 19),
            group = (raw[19].toInt() and 0xFF) ushr 5,
            packetType = raw[18].toInt() and 0xFF,
            checksumOk = true,
            error = false,
        )
    }

    fun decodeWeightFields(encoded: Long, mode: Int = 0, algType: Int = 0): WeightSample {
        val grams = (encoded and 0x3FFFF).toInt()
        val kgDivision = ((encoded ushr 18) and 0x07).toInt()
        return WeightSample(
            weightKg = gunitKg(grams, kgDivision),
            grams = grams,
            stable = (encoded and 0x80000000L) != 0L,
            kgDivision = kgDivision,
            mode = mode,
            algType = algType,
        )
    }

    fun decodeWeight(frame: ScaleFrame): WeightSample {
        if (!frame.isWeight) throw FrameError("不是体重包: 0x%02X".format(frame.packetType))
        return decodeWeightFields(
            be32(frame.raw, 2),
            mode = frame.payload[5].toInt() and 0xFF,
            algType = frame.payload[16].toInt() and 0xFF,
        )
    }

    /**
     * 把原始 ADC 值换算成欧姆。
     * - 5 路电极：按固定顺序重排（秤给的是 [4,0,1,2,3]）；
     * - 单值 >= 1500：秤做了压缩编码，需要用体重反解，否则算出来是天文数字。
     */
    fun normalizeImpedance(raw: List<Int>, weightKg: Double?): List<Double> {
        if (raw.isEmpty()) return emptyList()
        if (raw.size == 5) {
            val order = intArrayOf(4, 0, 1, 2, 3)
            return order.map { round2(raw[it].toDouble()) }
        }
        return raw.map { v ->
            var value = v.toDouble()
            if (value >= 1500.0 && weightKg != null && weightKg > 0.0) {
                value = (((value - 1000.0) + (weightKg * 10.0) * -0.4) / 0.6) / 10.0
            }
            round2(value)
        }
    }

    /**
     * 解析阻抗包（0xD6）。
     *
     * ```
     * payload[0]    序号
     * payload[1]    电极路数 count
     * payload[2]    保留字节，跳过（从 payload[2] 开始读会整体错一位）
     * payload[3..]  count 个 u16 大端，原始 ADC
     * payload[3+2c] mode
     * payload[3+2c+1] mode==1 时跟一个 u32 体重
     * ```
     */
    fun decodeAdc(frame: ScaleFrame): AdcSample {
        if (!frame.isAdc) throw FrameError("不是阻抗包: 0x%02X".format(frame.packetType))
        val p = frame.payload
        val count = p[1].toInt() and 0xFF
        if (count == 0 || count > 5) throw FrameError("电极路数异常: $count")

        var off = 3
        val raw = ArrayList<Int>(count)
        repeat(count) {
            if (off + 2 > p.size) throw FrameError("阻抗数据被截断")
            raw.add(be16(p, off))
            off += 2
        }
        if (off >= p.size) throw FrameError("缺少 mode 字节")
        val mode = p[off].toInt() and 0xFF
        off += 1
        val weight = if (mode == 1 && off + 4 <= p.size) decodeWeightFields(be32(p, off)) else null
        return AdcSample(
            count = count,
            raw = raw,
            adcs = normalizeImpedance(raw, weight?.weightKg),
            mode = mode,
            weight = weight,
        )
    }

    /** 历史记录包（0xD8）：秤连上后会推几条旧记录，别当成实时体重。 */
    fun decodeHistory(frame: ScaleFrame): HistoryEvent {
        if (!frame.isHistory) throw FrameError("不是历史包: 0x%02X".format(frame.packetType))
        val p = frame.payload
        return HistoryEvent(
            deviceType = p[0].toInt() and 0xFF,
            historyType = p[1].toInt() and 0xFF,
            timestamp = be32(p, 2),
            weight = decodeWeightFields(be32(p, 6)),
            adcs = listOf(be16(p, 10), be16(p, 12)),
        )
    }

    /**
     * 组握手帧：把时间 + 身高 + 年龄 + 性别 + 功能位写给秤。
     * 不发这一帧，秤只会有体重、不会出阻抗。
     *
     * ```
     * [0]      0xAC
     * [1]      device_type 0x27
     * [2..5]   epoch，大端
     * [6]      时区，单位 15 分钟（东八区 = 32）
     * [7]      单位 0=kg 1=lb 2=斤
     * [8]      秤上的用户序号
     * [9]      身高 cm
     * [10..11] 预设体重
     * [12]     年龄
     * [13]     性别 1=男 2=女（不是 1/0）
     * [14..15] 目标体重
     * [16]     功能位 bit0 阻抗 / bit1 心率
     * [17]     0x00
     * [18]     0xD0
     * [19]     校验和 = sum([2..18]) & 0xFF（整字节求和，不是 &0x1F）
     * ```
     */
    fun buildProfileFrame(
        epochSeconds: Long,
        tzOffsetMinutes: Int = 480,
        unit: Int = 0,
        userIndex: Int = 1,
        heightCm: Int = 170,
        age: Int = 30,
        sexMale: Boolean = true,
        targetKg: Double = 0.0,
        functionFlags: Int = 0x03,
        deviceType: Int = DEVICE_TYPE_DEFAULT,
    ): ByteArray {
        val buf = ByteArray(20)
        buf[0] = HEADER.toByte()
        buf[1] = (deviceType and 0xFF).toByte()

        val tzQuarters = (tzOffsetMinutes / 15) and 0xFF
        buf[2] = ((epochSeconds ushr 24) and 0xFF).toByte()
        buf[3] = ((epochSeconds ushr 16) and 0xFF).toByte()
        buf[4] = ((epochSeconds ushr 8) and 0xFF).toByte()
        buf[5] = (epochSeconds and 0xFF).toByte()
        buf[6] = tzQuarters.toByte()

        buf[7] = (unit and 0xFF).toByte()
        buf[8] = (userIndex and 0xFF).toByte()
        buf[9] = (heightCm and 0xFF).toByte()
        // 预设体重（多数秤不用，0）
        buf[10] = 0
        buf[11] = 0
        buf[12] = (age and 0xFF).toByte()
        buf[13] = (if (sexMale) 1 else 2).toByte()

        val targetRaw = if (targetKg > 0.0) ((targetKg / 0.05).toInt()).coerceAtMost(0xFFFF) else 0
        buf[14] = ((targetRaw ushr 8) and 0xFF).toByte()
        buf[15] = (targetRaw and 0xFF).toByte()

        buf[16] = (functionFlags and 0xFF).toByte()
        buf[17] = 0
        buf[18] = 0xD0.toByte()

        var sum = 0
        for (i in 2..18) sum += buf[i].toInt() and 0xFF
        buf[19] = (sum and 0xFF).toByte()
        return buf
    }

    /** 通用组包（测试/实验用）。payload16 必须是 16 字节。 */
    fun buildFrame(packetType: Int, payload16: ByteArray, seq: Int = 0, group: Int = 0): ByteArray {
        if (payload16.size != 16) throw FrameError("负载必须是 16 字节")
        val raw = ByteArray(20)
        raw[0] = HEADER.toByte()
        raw[1] = (seq and 0x7F).toByte()
        payload16.copyInto(raw, 2)
        raw[18] = (packetType and 0xFF).toByte()
        var sum = 0
        for (i in 2..18) sum += raw[i].toInt() and 0xFF
        raw[19] = (((group and 0x07) shl 5) or (sum and 0x1F)).toByte()
        return raw
    }
}
