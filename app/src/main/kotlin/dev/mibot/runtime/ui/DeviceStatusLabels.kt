package dev.mibot.runtime.ui

internal fun deviceConnectionLabel(value: String): String = when (value) {
    "CONNECTED" -> "已连接"
    "CONNECTING" -> "连接中"
    "RECONNECTING" -> "正在重连"
    "WAITING_ROUTE" -> "等待 Wi-Fi 路由"
    "DISCONNECTED" -> "未连接"
    "AUTH_FAILED" -> "凭据或权限无效"
    "ERROR" -> "连接异常"
    else -> "状态未知"
}

/**
 * Which body the app is actually running. This is a type label, not a connection claim: a real
 * chassis can be REAL and still show "not connected" elsewhere.
 */
internal fun chassisStatusLabel(simulated: Boolean): String =
    if (simulated) "底盘：仿真（SIM）" else "底盘：真机（REAL）"

internal fun bleBondLabel(value: String): String = when (value) {
    "BONDED" -> "系统已配对"
    "NOT_BONDED" -> "未配对"
    "PAIRING" -> "配对中"
    else -> "状态未知"
}

internal fun bleAccessLabel(value: String): String = when (value) {
    "PROTECTED_GATT_READ_SUCCEEDED" -> "读取成功；控制权仍需单独验证"
    "UNVERIFIED" -> "未验证"
    else -> "状态未知"
}

internal fun bleErrorLabel(value: String): String = when {
    value.isBlank() -> ""
    value == "BLUETOOTH_PERMISSION_REQUIRED" -> "需要蓝牙权限"
    value == "BLUETOOTH_DISABLED_OR_UNAVAILABLE" -> "蓝牙未开启或设备不可用"
    value == "SELECT_DISCOVERED_DEVICE" -> "请先选择发现的设备"
    value == "PAIRING_REJECTED" -> "系统配对未完成"
    value == "PAIRING_TIMEOUT" -> "系统配对超时"
    value == "PAIRING_FAILED" -> "系统配对失败"
    value == "SCAN_START_FAILED" || value.startsWith("SCAN_FAILED_") -> "蓝牙扫描未完成"
    value == "HELLO_OR_OWNER_REJECTED" -> "设备握手或控制权校验未通过"
    value == "CONTROL_SESSION_LOST" -> "蓝牙控制会话已断开"
    value == "BLE_BUSY" -> "蓝牙链路繁忙"
    value.startsWith("GATT_DISCONNECTED") -> "蓝牙连接已中断"
    else -> "蓝牙操作失败"
}

internal fun mobileFallbackStateLabel(value: String): String = when (value) {
    "DISABLED" -> "未启用"
    "WAITING_NETWORK" -> "等待网络"
    "HOTSPOT_STARTING" -> "正在启动手机热点"
    "HOTSPOT_STARTED_WAITING_ESP" -> "手机热点已开启，等待 ESP 接入"
    "HOTSPOT_MANUAL_REQUIRED" -> "需要手动开启手机热点"
    "HOTSPOT_UNSUPPORTED" -> "未授权自动开启手机热点"
    "MOBILE_FALLBACK" -> "手机热点后备已启用"
    "HOME_RESTORING" -> "家庭网络恢复中"
    "HOME_INTERNET" -> "家庭网络可用"
    "HOME_LAN_NO_INTERNET" -> "家庭局域网可用；互联网走蜂窝网络"
    "UNAVAILABLE" -> "此设备暂不支持"
    "PERMISSION_REQUIRED" -> "需要附近 Wi-Fi 权限"
    "ERROR" -> "网络后备启动失败"
    "CLOSED" -> "已关闭"
    else -> "状态未知"
}

internal fun cloudEgressLabel(value: String): String = when (value) {
    "WIFI" -> "家庭 Wi-Fi"
    "CELLULAR" -> "蜂窝网络"
    "PLATFORM_DEFAULT" -> "系统默认网络"
    else -> "状态未知"
}

internal fun deviceOwnerLabel(value: String): String = when (value) {
    "NONE" -> "空闲"
    "WIFI" -> "Wi-Fi"
    "BLE" -> "蓝牙"
    "USB" -> "USB"
    else -> "未知"
}

internal fun deviceErrorLabel(value: String): String = when {
    value.isBlank() -> ""
    value == "ESP_WIFI_ROUTE_UNAVAILABLE" -> "ESP 的 Wi-Fi 路由不可用"
    value == "INVALID_HOST_OR_TOKEN" -> "设备地址或凭据无效"
    value == "ADDRESS_RESOLUTION_FAILED" -> "无法找到设备地址"
    value == "WIFI_LOCK_UNAVAILABLE" -> "系统未能保持 Wi-Fi 连接"
    value == "SESSION_HTTP_401" || value == "SESSION_HTTP_403" -> "设备拒绝授权"
    value.startsWith("TAKEOVER_") || value.startsWith("SPEED_REJECTED") || value.startsWith("ARM_REJECTED") -> "设备拒绝该操作"
    value.endsWith("_ACK_TIMEOUT") -> "设备响应超时"
    value.startsWith("PI_") -> "设备速度闭环当前不可用"
    else -> "设备通信异常"
}

internal fun mobileFallbackErrorLabel(value: String): String = when {
    value.isBlank() -> ""
    value == "NETWORK_CALLBACK_FAILED" -> "系统网络监听注册失败"
    value == "HOTSPOT_FALLBACK_NOT_AUTHORIZED" -> "未授权自动开启手机热点"
    value.startsWith("HOTSPOT_MANUAL_REQUIRED") -> "系统不允许自动开启共享热点，请在系统设置中手动开启"
    value == "NEARBY_WIFI_DEVICES" -> "需要附近 Wi-Fi 权限"
    value == "HOTSPOT_CREDENTIALS_UNAVAILABLE" -> "系统未提供热点连接信息"
    value == "ESP_WIFI_PROVISION_FAILED" -> "ESP 未接受热点配置"
    value == "ESP_WIFI_RECONNECT_FAILED" -> "ESP Wi-Fi 恢复失败"
    value == "ESP_WIFI_ASSOCIATION_FAILED" -> "ESP 未连接到手机热点"
    value.startsWith("HOTSPOT_FAILED_") -> "手机热点启动失败"
    value.startsWith("CELLULAR_NETWORK_REQUEST_FAILED") -> "蜂窝网络暂不可用"
    else -> "网络后备操作失败"
}
