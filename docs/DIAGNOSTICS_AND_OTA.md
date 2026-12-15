# Sanitized Diagnostics & Remote OTA Hardening (`docs/DIAGNOSTICS_AND_OTA.md`)

> 本文档说明 ArthurBot Android 运行时（`:app`）的**脱敏诊断导出架构**与 **Remote OTA HTTP 状态码规范**，确保排障数据零隐私泄露、远程运维接口语义完整。

## 1. 脱敏诊断导出器（`RobotDiagnosticsExporter`）

源码位置：`app/src/main/kotlin/dev/mibot/runtime/diagnostics/RobotDiagnosticsExporter.kt`

为降低 `RobotViewModel` 耦合度并确保导出边界可审计，日志与运行态快照导出逻辑已封装为独立纯静态对象 `RobotDiagnosticsExporter`：

- **`exportEventLogs(filesDir, journal)`**：将 `EventJournal` 中的事件流经 `diagnosticEventLog(...)` 脱敏后写入 App 私有目录 `mibot-events.jsonl`。
- **`exportDiagnostics(filesDir, snapshot)`**：接收显式不可变快照 `DiagnosticsSnapshot` 与 `EspDiagnostics`，输出结构化 `control-center-diagnostics.json`（`schema = 1`）。

### 严格隐私红线（Hard Privacy Guarantees）

`RobotDiagnosticsExporter` **永不导出**以下任何敏感字段：

- SharedPreferences 原始配置、Wi-Fi SSID/密码、设备序列号或个人 IP/主机名；
- Bearer Token、Session Ticket、API Key 或签名证书信息；
- 用户语音/文本输入原文、对话历史或大模型回复正文。

所有自由文本字段（如 `model`、`espFirmware`）均强制经过 `diagnosticText(...)`（底层调用 `core/.../security/Redaction.text(...)` 并截断至 600 字符）进行密钥/令牌模式擦除；`espBoot` 与 `espOwner` 仅在遥测新鲜度满足 `EspLinkPolicy.TELEMETRY_MS` 时输出，否则回落为 `null` / `"UNKNOWN"`。

### 导出字段摘要（`control-center-diagnostics.json`）

| 分组 | 字段示例 | 说明 |
| :--- | :--- | :--- |
| 构建与运行态 | `schema`, `capturedAtElapsedMs`, `appVersion`, `buildSourceSha`, `runtime`, `bodyType` | 运行状态与构建版本基线 |
| 大脑与云端路由 | `brainProvider`, `brainStatus`, `model`, `brainMode`, `cloudOutcome`, `cloudLatencyMs`, `cloudActualProvider`, `cloudFallbackReason` | 模型名称经 `diagnosticText` 脱敏 |
| 感知与电量 | `cameraRequested`, `cameraRunning`, `cameraHealthy`, `cameraFrameAgeMs`, `phoneBatteryPercent` | 不包含图像帧与像素数据 |
| 底盘与链路 | `espConnection`, `espFresh`, `espFirmware`, `espBoot`, `espOwner`, `espStopAck`, `espAckRoundTripMs`, `usbStatus` | 仅包含链路健康与急停确认状态 |

---

## 2. 远程 OTA 服务状态码加固（`RemoteOtaServer`）

源码位置：`app/src/main/kotlin/dev/mibot/runtime/update/RemoteOtaServer.kt`

`RemoteOtaServer` 在 `HTTP/1.1` JSON 响应头中显式映射标准状态码文案，现已补齐 **`504 -> "Gateway Timeout"`**：

- `200 OK` / `400 Bad Request` / `401 Unauthorized` / `404 Not Found` / `409 Conflict`
- `502 Bad Gateway` / `503 Service Unavailable` / `504 Gateway Timeout` / `500 Internal Server Error`

当上游远程指令或网关链路发生超时时，客户端（如桌面控制台或局域网运维脚本）可准确收到标准 `HTTP/1.1 504 Gateway Timeout` 响应，避免被归类为通用 `500 Internal Server Error`。
