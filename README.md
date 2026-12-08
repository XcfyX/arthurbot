# ArthurBot（阿瑟）— 给你的 AI 和「大肥鱼」装上一副会跑、会看、有表情的实体身体

<p align="center">
  <b>简体中文</b> | <a href="README_EN.md">English</a>
</p>

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Core CI](https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml/badge.svg)](https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml)

---

## 这到底是个什么项目？

最近大家都在电脑里养**「大肥鱼」**（DeepSeek Harness / 鲸鱼娘）、养**「小龙虾」**（OpenClaw），给它们写人设、装记忆、配插件。但不管多聪明，它们大多还是被关在聊天框和屏幕桌宠里。

**ArthurBot（阿瑟）** 想干的事很简单：**拿一台吃灰的旧安卓手机 + 一块几十块钱的 ESP32-S3 底盘，把你的 AI Agent 从屏幕里“放”出来。**

手机屏幕就是它的脸，前后摄像头是它的眼睛，麦克风和扬声器是它的耳朵和嘴，ESP32-S3 带着麦轮、360° 激光雷达和水平云台当它的脖子与腿。你可以直接拿它当**「大肥鱼」的实体具身身体**，也可以接入 OpenClaw、DeepSeek、Qwen、Claude、Gemini 或任何 OpenAI 兼容的云端/本地大模型——让它真的能转过头来看你、在屋里溜达、记住水杯放哪儿了，甚至自己编一套表情和小剧场逗你乐。

> **核心理念：大模型负责有趣，确定性代码负责保命。**  
> 我们不相信纯 Prompt 约束能拦住大模型的幻觉。ArthurBot 把所有物理安全底线（急停锁存、死人开关防误重启、250ms 固件租约看门狗、单轴云台防误转）全部写死在 `:core` 与固件层，并通过 **2,228 个 JVM 单元测试**持续守护。

---

## 核心亮点

### 1. 随时充当「大肥鱼」/ OpenClaw / 任意 Agent 的实体身体
- **标准大模型接入**：支持任意 OpenAI-compatible Chat/Vision API，也支持端侧本地模型路由与超时降级；不管是你的「大肥鱼」、OpenClaw 还是自建 Agent，填上 Endpoint 和人设就能直接“上身”。
- **结构化具身技能协议（Canonical Skill）**：模型不直接碰底层 PWM 或电机引脚，而是输出受控的高层技能（前进/转向/云台偏航/看画面/巡检/说话/做表情），由运行时统一校验、排队、打断与回执。
- **断网/无模型安全兜底**：云端不可用时自动切入无模型安全路径——立刻取消残留运动并如实播报，绝不胡乱猜词乱跑。

### 2. 有性格、有生命感的 60fps 交互脸与微音效
- **不是死板的贴图表情**：内置 18 种动态待机表情，配合 19 种 60fps 实时互动矢量道具（`FaceVectorPropsRenderer`），支持 `GAZE_TRACK` 眼神追随与光影细节。
- **AI 自己造表情、自己排小剧场**：支持云端/本地模型动态发明参数化表情与矢量图形（`CustomExpressionRegistry`），还能把「说话 + 表情 + 云台/底盘动作 + 旋律」编排成沉浸式小剧场（`CustomEmbodiedShow`）。
- **24kHz 程序化机器人微音效（`ArthurSoundSynthesizer`）**：无需外部音频素材包，实时合成呼吸感、思考、确认、撒娇、警示等机器人拟声细节。

### 3. 长期记忆、连续驱力与环境感知
- **记忆与连续状态**：支持工作记忆、中文 2-gram 召回与模糊去重、连续情绪/能量驱力与睡眠整合；配合语义物体地图（`SemanticObjectMap`），能记住常见物品位置，发现东西被挪动还能主动察觉。
- **环境感官融合**：利用手机自带传感器感知环境光照变化与音乐节拍（`AmbientEnvSensorMonitor`），配合端侧深度估计（MiDaS）与目标检测（EfficientDet-Lite0）辅助环境理解。

### 4. 工业级安全底线（`:core` 核心层，2,228 个单测 100% 通过）
- **STOP 绝对优先**：任何时刻触发急停/STOP 都会立刻打断当前任务、同时刹停底盘与云台，并锁存 `motionStopLatch`，直到显式本地恢复。
- **死人开关防误重启（`MotionHandoff`）**：手动按压控制过程中若触发 STOP、故障或固件身份切换（`boot|session|epoch`），即使故障清除、手指仍按在屏幕上也**绝不自动复动**，必须松手后重新按下。
- **Fail-Closed 许可与 250ms 租约看门狗（`SafetyValidator` / `CountGoalDriver`）**：每一条有限距离运动帧都绑定固件时钟绝对过期时间（最长 250ms）；链路静默或续租丢包时固件与驱动自动停机并回报 `LOST / FEEDBACK_STALE`，绝不把“没回包”当成“跑完了”。
- **双链路容错与物理边界**：支持 BLE GATT + Wi-Fi（W1 协议）协同；针对单轴偏航云台严格拦截非零俯仰指令（`tiltRad != 0` 直接判 `INVALID`，拒绝静默改轴）。

---

## 系统架构与目录说明

```text
+-------------------------------------------------------------------+
|  :app — Android 具身交互层（脸、耳、眼、记忆、模型路由）            |
|  - 60fps 表情与矢量道具引擎 / 24kHz 程序化微音效                    |
|  - 相机感知 / 语音交互 / 记忆与驱力 / 可插拔 LLM & VLM 客户端       |
+---------------------------------+---------------------------------+
                                  |
+---------------------------------v---------------------------------+
|  :core — 纯 Kotlin 核心安全与运动控制层（2,228 个 JVM 单测）        |
|  - SafetyGate / SafetyValidator（Fail-Closed 许可与实时重验）       |
|  - MotionHandoff（双链路接管 & 死人开关防误重启）                   |
|  - CountGoalDriver / CountGoalTask（W1 协议 & 250ms 租约 TTL）     |
|  - AutonomousLoop（Sense -> Plan -> Act -> Observe + 回滚 STOP）   |
|  - SensorFusion / 完整软件仿真底盘（SOFTWARE_SIM）与 P3 演练套件    |
+---------------------------------+---------------------------------+
                                  | BLE GATT / Wi-Fi (W1 Protocol)
+---------------------------------v---------------------------------+
|  firmware/ — ESP32-S3 底盘固件与硬件保护层                         |
|  - 电机 PID / 编码器计数 / 固件级租约看门狗 / FM1828 雷达避障       |
+-------------------------------------------------------------------+
```

| 目录 / 模块 | 说明 |
| :--- | :--- |
| `core/` | 纯 JVM/Kotlin 核心安全门禁、状态机、运动控制、自主循环、传感器融合与全量仿真单元测试 |
| `app/` | Android 客户端（去个性化后的 Arthur 交互框架、UI、视觉感知、蓝牙/Wi-Fi 通信与云台控制） |
| `host/` | 纯 JVM 远程宿主机服务与配置路由模块（零第三方传输依赖） |
| `firmware/` | ESP32-S3 固件源码（`motor-bench`）、BLE/Wi-Fi 协议实现与 C++ 宿主机单元测试 |
| `.github/workflows/ci.yml` | GitHub Actions 自动 CI（每次 push/PR 自动运行 `:core:test`） |

---

## 参考硬件清单（BOM）

没有硬件也能先用纯软件仿真跑通全部核心逻辑；如果你想真机复刻，下面是作者实测的参考搭配：

| 部件 | 参考型号 | 作用与说明 |
| :--- | :--- | :--- |
| 主控与屏幕 | 旧 Android 10+ 手机（参考小米 9 / Mi 9） | 充当脸部屏幕、前后视觉、麦克风/扬声器与端侧运行时 |
| 底盘单片机 | ESP32-S3-DevKitC-1 | 驱动四轮麦轮/差速底盘、读编码器、执行 250ms 固件看门狗 |
| 激光雷达 | FM1828 360° 激光雷达 | 室内建图、重定位与前向障碍物保护 |
| 头部云台 | 单轴水平偏航云台（参考 Philips DLK35102） | 负责左右转头看人（±90° 软限位，无物理俯仰轴） |

---

## 快速上手

### 方式一：零硬件纯仿真体验（推荐第一步）

只需 **JDK 17+**，无需 Android 手机和 ESP32 开发板，即可验证整套安全控制、双链路接管、自主循环与 P3 演练：

```bash
git clone https://github.com/XcfyX/arthurbot.git
cd arthurbot

# Linux / macOS
./gradlew :core:test

# Windows PowerShell
.\gradlew.bat :core:test
```

### 方式二：接入你的「大肥鱼」/ OpenClaw / 大模型并构建 Android APK

1. **复制本地配置模板**（切勿把真实密钥提交到 Git）：
   ```bash
   cp local.properties.example local.properties
   ```
   在 `local.properties` 中填写你的 `sdk.dir`，并在 App 内远程配置页或设置项中填入你的 OpenAI 兼容 API（如 DeepSeek / OpenClaw 网关 / 本地 Ollama 等）。

2. **放置端侧语音 AAR 依赖**：  
   由于上游二进制包体积较大，本仓库不直接分发 `.aar`。构建 `:app` 前，请从 [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0）获取 `sherpa-onnx-2.0.3.aar` 并放入 `app/libs/`（已加入 `.gitignore`）。

3. **构建 Debug APK**：
   ```bash
   ./gradlew :app:assembleDebug
   ```

### 方式三：烧录 ESP32-S3 底盘固件

固件源码位于 `firmware/motor-bench/`，可使用 Arduino CLI 或 PlatformIO 面向 ESP32-S3 编译烧录；`firmware/motor-bench/tests/` 下附带 C++ 宿主机安全与协议单元测试。

---

## 安全与免责声明

本项目包含真实机器人底盘运动控制与固件通信代码。**电机驱动、电池充放电、激光雷达及云台机械限位均存在现实物理风险。**

- 请务必先在软件仿真模式（`SOFTWARE_SIM`）下完成逻辑验证，真机联调时先架空车轮，确认急停（`STOP`）与松手停机链路有效后再落地运行。
- 本项目依据 GNU GPL-3.0 协议按“现状（AS IS）”提供，不附带任何明示或暗示的担保；使用本项目进行物理运行所产生的一切风险与后果均由使用者自行承担。
- 如发现可绕过安全门禁或急停锁存的漏洞，请先参阅 [`SECURITY.md`](SECURITY.md) 通过私密渠道上报。

---

## 开源范围与协议

本仓库为精选公开版，完整开放了 `:core` 安全运动引擎、去个性化后的 `:app` 交互框架、`:host` 远程服务与 `firmware/` 固件代码；不包含个人私有部署脚本、私有组网配置或任何个人凭据。

- **开源协议**：**[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**。欢迎学习、二次开发与给你的 AI 装上实体身体；任何基于本项目的修改或衍生分发作品须同样以 GPL-3.0 协议开源并保留版权与免责声明。
- **参与贡献**：欢迎提 Issue 与 PR，提交前请先阅读 [`CONTRIBUTING.md`](CONTRIBUTING.md) 并确保 `./gradlew :core:test` 全绿。
