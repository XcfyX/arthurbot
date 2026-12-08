package dev.mibot.runtime.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceStatusLabelsTest {
    @Test fun productPagesTranslateTransportStatesWithoutExposingProtocolTokens() {
        assertEquals("未连接", deviceConnectionLabel("DISCONNECTED"))
        assertEquals("正在重连", deviceConnectionLabel("RECONNECTING"))
        assertEquals("系统已配对", bleBondLabel("BONDED"))
        assertEquals("读取成功；控制权仍需单独验证", bleAccessLabel("PROTECTED_GATT_READ_SUCCEEDED"))
        assertEquals("蓝牙连接已中断", bleErrorLabel("GATT_DISCONNECTED_133"))
        assertEquals("手机热点后备已启用", mobileFallbackStateLabel("MOBILE_FALLBACK"))
        assertEquals("蜂窝网络", cloudEgressLabel("CELLULAR"))
        assertEquals("状态未知", deviceConnectionLabel("FUTURE_INTERNAL_STATE"))
        assertEquals("蓝牙操作失败", bleErrorLabel("FUTURE_INTERNAL_ERROR"))
    }

    @Test fun chassisStatusNeverCallsSimulationReal() {
        assertEquals("底盘：仿真（SIM）", chassisStatusLabel(true))
        assertEquals("底盘：真机（REAL）", chassisStatusLabel(false))
    }
}
