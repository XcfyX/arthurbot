# ArthurBot 自主心智、隐私隔离与安全执行架构（Personality & Mind Architecture）

本文档说明 `:core` 模块中 `AutonomousMindLoop`、`AgenticBrainProtocol` 与 `OfflineIntentRouter` 的自主决策时序、声纹隐私隔离、底盘电量门控及动作安全校验机制。

---

## 1. 严格「先想 → 再做 → 再说」执行时序（Think → Act → Speak）

在早期流式首句抢跑（Early Stream TTS）模式下，模型文本尚未生成完毕或动作尚未经过安全门禁校验时语音就已提前播报，容易出现“嘴比手快”或“动作被安全拦截却已口头宣布执行”的不一致问题。

`AutonomousMindLoop` 现强制采用严格的串行时序：

1. **Think（思考与决策）**：调用 `invokeBrainWithFailover(..., onSpeechSentence = null)` 完整获取 `AgentTurnDecision`，不在流式阶段提前触发 TTS。
2. **Act（安全门禁与动作执行）**：通过 `executeFilteredActions` 对本步所有 `AgentAction` 执行物理安全门禁检查（`safetyBlockReason`）并下发执行，记录 `ActionExecutionReport` 与短期工作记忆。
3. **Speak（结果同步播报）**：仅在动作执行与状态记录完成后，再写入对话历史并调用 `actuator.speak(...)` 播报；纯聊天无动作的回合会立即播报，不引入额外延迟。

---

## 2. 声纹注册状态感知的隐私隔离（Voiceprint-Gated Privacy）

在多人共享空间场景下，`AgentTurnRequest` 新增 `ownerVoiceEnrolled: Boolean = false` 字段（由 `AutonomousMindLoop` 的 `ownerVoiceEnrolledProvider` 注入）：

- 当 `speakerIdentity` 为 `"other"` 或 `"roommate:<name>"` 时，始终视为非主人说话人。
- 当 `ownerVoiceEnrolled == true` 且 `speakerIdentity == "unknown"`（未通过主人声纹校验）时，同样按受限说话人处理：
  - `AutonomousMindLoop` 在构造 `AgentTurnRequest` 时将 `lastWeighInSummary` 置空（`null`）；
  - `AgenticBrainProtocol.buildUserContextJson` 自动剥离 `activeReminders` 等个人提醒上下文，防止未授权语音触发私人信息泄露。

---

## 3. 底盘 vs. 手机电量分离与低电门控（Chassis Battery Gating）

为避免大模型将手机自身电量误判为底盘驱动电池电量，`AgenticBrainProtocol.buildUserContextJson` 在 `body` 字段中明确拆分两路电源状态：

- **显式字段拆分**：同时提供 `phoneBatteryPercent` / `phoneCharging` 与 `chassisBatterySocPercent` / `chassisLowBattery`，并附带 `batteryNote` 提示。
- **低电硬门控**：当底盘 `batterySocPercent <= 20` 或 `batteryVoltageV <= 11.2` 时，`chassisLowBattery` 为 `true`，`allowAutonomousWheelMotion` 在上下文 JSON 中被强制收紧为 `false`，阻止自主轮动漫游。
- **空闲自唤醒带宽裁剪**：当 `trigger == MindTriggerKind.SELF_WAKE` 时，`freeSamplePoints` 上限收紧为 `6` 个（常规交互为 `12` 个），降低空闲自唤醒的上下文 Token 开销。

---

## 4. 具身动作安全门禁覆盖（Safety Gate Coverage）

`AutonomousMindLoop.executeFilteredActions` 对此前直接调用执行器的高阶具身动作补齐了 `safetyBlockReason(...)` 校验：

| 动作类型 | 门禁校验方式 | 拦截后行为 |
| :--- | :--- | :--- |
| `SetDormSentry` | 对附带 `landmarkName` 的 `GotoLandmark` 调用 `safetyBlockReason` | 轮动受阻时回退为原地布防并附带原因说明 |
| `SetFollowMode(true)` | 预检 `MoveCm(0.0, SLOW)` | 受阻时拒绝开启跟随并回报原因 |
| `RunDormPatrol` | 预检 `ExploreRoom` | 受阻时拒绝启动巡检并回报原因 |
| `PerformShow` / `PerformGesture` | 分别以 `MoveCm`/`TurnDeg` 与 `GimbalYaw` 预检轮动与云台权限 | 自动降级为仅允许的安全模态（例如仅表情/音效） |
| `ActiveReshoot` | 预检目标偏航角 `GimbalYaw(targetYaw)` | 云台受阻时跳过转头，仅执行视觉重拍 |

---

## 5. 本地离线意图否定与延后过滤（Offline Negation Guard）

`OfflineIntentRouter` 新增 `NEGATION_OR_DEFER_PREFIXES` 与 `isNegatedOrDeferred(lower, keyword)`（向前检查 6 个字符窗口），过滤诸如 `"别"`、`"不要"`、`"不用"`、`"先不"`、`"待会儿"`、`"等会儿"`、`"晚点再"` 等否定或延后前缀，避免 `"别回家了"`、`"先不要向左看"`、`"待会儿再巡检房间"` 等自然语言被本地快速通道误触发。
