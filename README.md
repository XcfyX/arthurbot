# ArthurBot（阿瑟）— 给你的 AI 和「大肥鱼」装上一副会跑、会看、有表情的实体身体

<p align="center">
  <b>简体中文</b> | <a href="README_EN.md">English</a>
</p>

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Core CI](https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml/badge.svg)](https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml)

---

## 这到底是个什么项目？

最近大家都在电脑里养**「大肥鱼」**（DeepSeek Harness / 鲸鱼娘）、养**「小龙虾」**（OpenClaw），给它们写人设、装记忆、配插件。但不管多聪明，它们大多还是被关在聊天框和屏幕桌宠里。

**ArthurBot（阿瑟）** 想干的事很简单：**拿一台吃灰的旧安卓手机 + 一块 ESP32-S3 四轮小车底盘，把你的 AI Agent 从屏幕里“放”出来。**

手机屏幕就是它的脸，前后摄像头是它的眼睛，麦克风和扬声器是它的耳朵和嘴，ESP32-S3 带着四轮编码器电机、360° 激光雷达、MPU6050 陀螺仪和头部水平云台当它的脖子与腿。你可以直接拿它当**「大肥鱼」的实体具身身体**，也可以接入 OpenClaw、DeepSeek、Qwen、Claude、Gemini 或任何 OpenAI 兼容大模型——让它真的能转头看你、在屋里巡逻、记住东西放哪儿了，甚至自己编表情和小剧场逗你乐。

> **设计原则：大模型负责有趣，确定性代码 + 硬件保险丝负责保命。**  
> 物理层面有 4A 总保险 + 双路 2A 电机保险 + 250ms 固件看门狗；软件 `:core` 层把急停锁存、死人开关防误重启、Fail-Closed 许可校验全部写死，并用 **2,228 个 JVM 单元测试**持续验证。

---

## 整机硬件方案与 BOM 清单

没有硬件也能先跑 `./gradlew :core:test` 在纯仿真模式体验；如果你想亲手攒一台实车，下面是经过实测验证的完整硬件架构与参考物料清单：

### 整机物理结构
- **头部（大脑 + 交互脸 + 眼睛 + 嘴）**：旧 Android 10+ 手机（参考小米 9 / Mi 9），固定在车顶的单轴水平云台上；通过 BLE GATT / Wi-Fi（W1 协议）控制底盘，通过 BLE 控制云台左右转头。
- **颈部（单轴偏航云台）**：参考 **Philips DLK35102** 水平云台（仅支持左右偏航 ±90° 软限位，无物理俯仰轴）。
- **躯干与底盘（动力 + 感知 + 保护）**：四轮独立直流减速编码器电机 + `AT8236 × 2` 双路驱动 + `ESP32-S3-DevKitC-1` 主控 + `MPU6050 (GY-521)` IMU + `FM1828` 360° 激光雷达 + 3S 锂电池与 5V/3.3V 降压电源板。

### 核心物料清单（BOM）

| 类别 | 推荐型号 / 规格 | 数量 | 说明与踩坑提示 |
| :--- | :--- | :---: | :--- |
| 端侧算力与脸屏 | 旧 Android 10+ 手机（参考 Xiaomi Mi 9） | 1 | 建议带 OTG/蓝牙 5.0；屏幕朝前即机器人脸 |
| 头部云台 | 单轴水平云台（参考 Philips DLK35102） | 1 | 手机支架夹持固定在底盘顶板中心；仅偏航 ±90° |
| 底盘主控 | **ESP32-S3-DevKitC-1**（44 针） | 1 | 跑 `firmware/motor-bench/`，负责 PWM、PCNT 编码器、BLE/Wi-Fi 与看门狗 |
| 电机驱动 | **AT8236** 双路直流 H 桥驱动模块 | 2 | 每块管 2 个轮子；固件默认 **24kHz Drive-Brake** 静音高扭矩模式 |
| 四轮减速电机 | 直流减速电机 + 正交霍尔编码器（带 JST ZH 6P 线） | 4 | 7 PPR × 4 边沿 × 100:1 减速箱 = 理论 **2,800 CPR**（实测基准 `19.7104 counts/mm`，有效轮径约 45.2mm） |
| 激光雷达 | **FM1828** 360° 激光雷达 | 1 | 3.3V UART 接入，装在无遮挡平面用于室内建图与避障 |
| 姿态传感器 | **MPU6050（GY-521 模块）** | 1 | I2C 地址 `0x68`，负责转向闭环与航向保持（`YawControl`） |
| 功率监测（选装） | **INA226**（R002 `0.002Ω` 分流模块） | 0 或 1 | 串联在电池总正极测整车电流与压降；不装时需用 20AWG 4A 旁路线短接 |
| 电源与降压 | **3S 锂电池（带 BMS）** + 5V/3.3V 降压电源板 | 1 套 | 3S 电池直供电机母线，降压板输出 5V 与 3.3V 给 ESP32 与传感器 |
| 过流保险 | **4A 总保险 × 1** + **2A 驱动支路保险 × 2**（≥32VDC） | 3 套 | 强烈建议保留外置保险座，别拿开发板和锂电池硬扛堵转 |
| 结构件与线材 | 底盘车架、M3 铜柱（10mm/15mm）、20AWG 动力线、22AWG 电源线 | 1 套 | 动力线用 20AWG，5V/3.3V 回供用 22AWG，不要用细杜邦线跑大电流 |

---

## 接线图与 ESP32-S3 引脚定义

以下引脚定义与 `firmware/motor-bench/motor_bench/Config.h` 100% 一致，直接照接即可刷固件起飞：

### 1. 电源树拓扑（3S 电池 + 三级保险）

```text
3S 锂电池 (+) ──[ 原装 BMS + 4A 总保险 ]──▶ BAT_RAW
                                              │
                              [ 可选：INA226 R002 总电流采样 ]
                              (不装 INA 时用 20AWG 4A 短接线直通)
                                              │
                                             VBAT
                    ┌─────────────────────────┼─────────────────────────┐
                    ▼                         ▼                         ▼
             [ 2A 支路保险 ]            [ 2A 支路保险 ]           [ 5V/3.3V 降压板 ]
                    │                         │                         │
             AT8236 驱动 #1            AT8236 驱动 #2         ┌─────────┴─────────┐
              (左前 / 左后)             (右前 / 右后)         ▼                   ▼
                                                      5V (双线并供 ESP32)  3.3V (传感器/编码器)

3S 锂电池 (-) ──▶ 公共 GND ──▶ AT8236 ×2 / 降压板 / ESP32-S3 / 传感器共地
```

> **防反灌红线**：用 USB 线连电脑给 ESP32-S3 烧录/调试时，**务必先断开 3S 电池并拔掉外部 5V 供电跳帽**，严禁让外部 5V 降压板与电脑 USB 5V 并联反灌。

### 2. ESP32-S3 GPIO 引脚映射表

| 功能分组 | 通道 / 信号 | ESP32-S3 GPIO | 固件约定与备注 |
| :--- | :--- | :--- | :--- |
| **左前轮 (LF)** | 电机 `IN1 / IN2` | `GPIO10` / `GPIO11` | `inverted = false` |
| | 编码器 `A / B` | `GPIO39` / `GPIO40` | 正转计数必须为正 |
| **左后轮 (LR)** | 电机 `IN1 / IN2` | `GPIO41` / `GPIO42` | `inverted = false` |
| | 编码器 `A / B` | `GPIO1` / `GPIO2` | 正转计数必须为正 |
| **右前轮 (RF)** | 电机 `IN1 / IN2` | `GPIO17` / `GPIO18` | `inverted = true`（对称安装反向） |
| | 编码器 `A / B` | `GPIO15` / `GPIO16` | 与同轮电机保持相同反向位 |
| **右后轮 (RR)** | 电机 `IN1 / IN2` | `GPIO6` / `GPIO7` | `inverted = true`（对称安装反向） |
| | 编码器 `A / B` | `GPIO4` / `GPIO5` | 与同轮电机保持相同反向位 |
| **I2C 传感器** | `SDA / SCL` | `GPIO8` / `GPIO9` | 挂载 MPU6050 (`0x68`) + INA226 (选装) |
| | `MPU_INT / INA_ALERT` | `GPIO38` / `GPIO47` | 中断与过流/欠压告警引脚 |
| **UART 扩展** | `TX / RX` | `GPIO12` / `GPIO13` | 3.3V TTL，用于雷达或外设通信 |
| **预留舵机口** | `SERVO1 / SERVO2` | `GPIO14` / `GPIO21` | 5V 供电、3.3V 信号（硬件预留） |

*注意：`GPIO0 / 3 / 19 / 20 / 45 / 46` 为启动/USB 特殊脚，`GPIO35–37` 为模组 Flash/PSRAM 保留脚，请勿挪作普通外设。*

### 3. 六芯电机线束色序参考（JST ZH 6P）

| 针位 | 常见线色 | 信号定义 | 注意事项 |
| :---: | :---: | :--- | :--- |
| 1 | 红 | `M2 / 驱动 OUT2` | 单触点额定 1A，焊座前先拿万用表核对通断 |
| 2 | 黑 | `编码器 3.3V` | **严禁误接 5V 或电池 VBAT** |
| 3 | 黄 | `编码器 B 相` | 接对应轮 `ENC_B` |
| 4 | 绿 | `编码器 A 相` | 接对应轮 `ENC_A` |
| 5 | 蓝 | `GND` | 与主板共地 |
| 6 | 白 | `M1 / 驱动 OUT1` | 接 AT8236 对应输出 |

---

## 手把手组装与首次上电 5 步走

### Step 1：底盘与结构装配
1. 将 4 个编码器减速电机固定在底盘上，统一车体坐标系：**`+X` 朝车头、`+Y` 朝左侧、`+Z` 朝上**。
2. 用 M3 铜柱架起 ESP32-S3、两块 AT8236 与降压电源板；**ESP32-S3 天线区域上方与下方保持净空**，不要把电源板或粗金属线束压在天线上（否则 BLE/Wi-Fi 信号会暴跌）。
3. 将 **MPU6050 (GY-521)** 刚性固定在车体上，记录芯片丝印朝向（参考背板装法为芯片 `+Y` 朝前、`+X` 朝右、`+Z` 朝上，映射为 `(X,Y,Z)=(imuY,-imuX,imuZ)`）。
4. 将 **FM1828 雷达** 水平安装在视野无遮挡的平台；将 **单轴云台（DLK35102）+ 旧安卓手机** 稳固装在车顶居中位置，确保云台左右 ±90° 旋转时不会打到雷达或线束。

### Step 2：电源查短路与空载上电（最关键一步！）
1. **先不要插 ESP32、AT8236 和传感器！** 用万用表蜂鸣档确认 `VBAT`、`5V`、`3.3V` 两两之间及对 `GND` 均无短路。
2. 接上 3S 电池（经 4A 总保险），测降压板输出确为稳定 `5.0V` 与 `3.3V` 后**立即断电**。
3. 断电后插上 ESP32-S3、AT8236（装好两路 2A 保险）与 MPU6050，核对六芯电机插头红/白仅通驱动输出、黑通 3.3V、蓝通 GND。

### Step 3：刷写 ESP32-S3 底盘固件
1. 复制并按需修改 `firmware/motor-bench/motor_bench/CommSecrets.example.h` 与 `WifiSecrets.example.h`（切勿提交含真实密码的文件）。
2. 使用 Arduino CLI 或 PlatformIO 编译并烧录 `firmware/motor-bench/motor_bench/motor_bench.ino` 到 ESP32-S3。
3. 烧录前务必先在电脑上跑一遍固件 C++ 宿主机安全单测（位于 `firmware/motor-bench/tests/`）。

### Step 4：架空离地首测（严禁直接放地上！）
1. **把小车架空让四个轮子完全悬空**，一人手按电源开关随时准备断电。
2. 开机后通过串口或 App 依次给 LF / LR / RF / RR 发送低速点动指令，逐轮确认三件事：
   - 给定正指令时，轮子确实朝**车头前进方向**滚动；
   - 对应编码器读数同步为**正增长**（`Config.h` 编译期会检查软件极性一致性，物理 A/B 线接反则需调换）；
   - 按下 `STOP` 或松开手控按钮时，电机在 250ms 内立即断电刹停。

### Step 5：给手机装 App，让「大肥鱼」或你的 AI 上身
1. **零硬件先跑核心测试（只需 JDK 17+）**：
   ```bash
   git clone https://github.com/XcfyX/arthurbot.git
   cd arthurbot
   ./gradlew :core:test   # Windows 用 .\gradlew.bat :core:test
   ```
2. **准备本地配置与语音依赖**：
   ```bash
   cp local.properties.example local.properties
   # 填写你的 sdk.dir（切勿提交真实密钥）
   ```
   从 [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0）下载 `sherpa-onnx-2.0.3.aar` 放入 `app/libs/`（已加入 `.gitignore`）。
3. **编译安装 APK 到旧手机**：
   ```bash
   ./gradlew :app:assembleDebug
   ```
4. 打开手机上的 ArthurBot App → 蓝牙/Wi-Fi 配对你的 ESP32-S3 底盘与云台 → 在设置/远程配置页填入你的 **「大肥鱼」/ OpenClaw / DeepSeek / 任意 OpenAI 兼容 API** → 把小车放回地面，喊一声它的名字，它就活过来了。

---

## 软件核心能力一览

- **随时当「大肥鱼」/ OpenClaw / 任意大模型 Agent 的实体身体**：标准 OpenAI-compatible Chat/Vision 接口 + 结构化 Canonical Skill 协议 + 断网/无模型自动安全降级。
- **有灵魂的 60fps 交互脸与微音效**：18 种动态待机表情、19 种 60fps 互动矢量道具（`FaceVectorPropsRenderer` + `GAZE_TRACK` 眼神追随）、AI 自创参数化表情与三联小剧场（`CustomExpressionRegistry` / `CustomEmbodiedShow`）、24kHz 实时程序化机器人微音效（`ArthurSoundSynthesizer`）。
- **记忆、驱力与环境感知**：工作记忆、中文 2-gram 召回、连续情绪/能量驱力、语义物体地图（`SemanticObjectMap`）、环境光与音乐节拍感知（`AmbientEnvSensorMonitor`）、端侧 MiDaS 深度估计与 EfficientDet-Lite0 目标检测。
- **2,228 个 JVM 单元测试守护的安全核心（`:core`）**：`SafetyGate` / `SafetyValidator`、`MotionHandoff`（死人开关防误重启）、`CountGoalDriver` / `CountGoalTask`（250ms 固件租约看门狗）、`AutonomousLoop`（Sense → Plan → Act → Observe + 异常回滚 STOP）。

### 仓库目录结构

| 目录 / 模块 | 说明 |
| :--- | :--- |
| `firmware/` | ESP32-S3 固件源码（`motor-bench`）、GPIO 引脚配置（`Config.h`）、BLE/Wi-Fi W1 协议与 C++ 宿主机单元测试 |
| `core/` | 纯 JVM/Kotlin 核心安全门禁、双链路接管、运动控制、传感器融合与 2,228 个仿真单元测试 |
| `app/` | Android 客户端（去个性化后的 Arthur 交互框架、60fps 表情与音效、视觉感知、蓝牙/Wi-Fi 与云台控制） |
| `host/` | 纯 JVM 远程宿主机服务与配置路由模块（零第三方传输依赖） |
| `.github/workflows/ci.yml` | GitHub Actions 自动 CI（每次 push/PR 自动运行 `:core:test`） |

---

## 安全与免责声明

- 本项目涉及真实锂电池供电、直流电机驱动、激光雷达及机械云台控制，存在电气与机械物理风险。**严禁跳过保险丝、空载测短路和离地测试环节直接落地运行。**
- 本项目依据 GNU GPL-3.0 协议按“现状（AS IS）”提供，不附带任何明示或暗示的担保；一切物理组装、接线与运行风险由使用者自行承担。
- 发现安全漏洞或可绕过安全门禁的缺陷，请按 [`SECURITY.md`](SECURITY.md) 私密上报。

## 开源协议与贡献

- **协议**：**[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**。欢迎复刻、魔改底盘或给你的 AI 装上实体身体；基于本项目的修改或衍生分发须同样以 GPL-3.0 开源。
- **贡献**：欢迎提 Issue 与 PR，提交前请阅读 [`CONTRIBUTING.md`](CONTRIBUTING.md) 并确保 `./gradlew :core:test` 全绿。
