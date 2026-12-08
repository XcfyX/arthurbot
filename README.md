# ArthurBot — Open-Source Embodied Robot Framework

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

**ArthurBot** 是一套面向消费级安卓手机 + ESP32-S3 底盘的具身智能机器人开源框架，聚焦**确定性安全控制、双链路容错接管、可验证的有限距离运动与低延迟情感化交互**。

> **安全与硬件免责声明（Safety Disclaimer）**  
> 本项目包含机器人底盘运动控制与固件通信协议代码。物理电机驱动、电池充放电、激光雷达及云台机械限位均存在现实物理风险。本项目按 GNU GPL-3.0 协议以“现状（AS IS）”提供，不附带任何明示或暗示的担保。请务必先在软件仿真模式（`SOFTWARE_SIM`）下跑通全量单元测试，并在可控、无障碍的安全环境中进行真机联调；使用本项目进行物理运行所产生的一切风险与后果均由使用者自行承担。

## 架构概览

```text
+-------------------------------------------------------------------+
|  Android App Layer (Arthur Interaction Framework)                 |
|  - 60fps Face & Interactive Vector Props (FaceVectorPropsRenderer)|
|  - Procedural 24kHz Micro-Sounds (ArthurSoundSynthesizer)         |
|  - Memory / Continuous Drives / Pluggable LLM & VLM Interfaces    |
+---------------------------------+---------------------------------+
                                  |
+---------------------------------v---------------------------------+
|  Core Safety & Motion Engine (:core, 2,228 JVM Unit Tests)        |
|  - SafetyGate & SafetyValidator (fail-closed permits & deadlines) |
|  - MotionHandoff (dead-man switch, STOP/fault anti-restart)       |
|  - CountGoalDriver & CountGoalTask (lease TTL, W1 framing)        |
|  - AutonomousLoop (Sense -> Plan -> Act -> Observe + rollback)    |
|  - SensorFusion & Simulated Body / P3 Rehearsal Suite             |
+---------------------------------+---------------------------------+
                                  | BLE GATT / Wi-Fi (W1 Protocol)
+---------------------------------v---------------------------------+
|  ESP32-S3 Chassis Firmware & Hardware Layer (firmware/)           |
|  - Motor PID / Encoder Counts / Firmware Lease Watchdog (<=250ms) |
|  - 360° Lidar (FM1828) & Yaw-Only Gimbal (±90° soft limit)        |
+-------------------------------------------------------------------+
```

## 参考硬件 BOM

| 组件 | 参考型号 | 说明 |
| :--- | :--- | :--- |
| 端侧算力与屏幕 | Android 10+ 智能手机（参考 Xiaomi Mi 9） | 负责表情渲染、语音/视觉交互与核心运行时 |
| 底盘主控 | ESP32-S3-DevKitC-1 | 电机控制、编码器计数、BLE/Wi-Fi 通信与固件级看门狗 |
| 激光雷达 | FM1828 360° Lidar | 障碍物感知与室内建图 |
| 云台 | 单轴偏航云台（参考 Philips DLK35102） | 仅支持水平偏航（Yaw ±90°），无物理俯仰轴 |

## 快速开始（纯软件仿真，无需硬件）

### 环境要求
- JDK 17+
- Android SDK（仅构建 `:app` 时需要；运行 `:core:test` 无需 Android 设备）

### 1. 配置本地模板
```bash
cp local.properties.example local.properties
# 按需填写 sdk.dir 及你自己的 LLM / VLM API Endpoint（切勿提交真实密钥）
```

### 2. 运行核心安全与运动测试套件
```bash
./gradlew :core:test
```
Windows PowerShell：
```powershell
.\gradlew.bat :core:test
```

### 3. 构建 Android Debug APK
构建 `:app` 前，请将上游 [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0）的 `sherpa-onnx-2.0.3.aar` 放入 `app/libs/`（已加入 `.gitignore`，不随仓库分发）：
```bash
./gradlew :app:assembleDebug
```

## 开源协议

本项目基于 **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)** 开源。任何基于本项目的修改或衍生分发作品须同样以 GPL-3.0 协议开放源代码并保留版权与免责声明。
