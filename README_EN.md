<p align="center">
  <img src="docs/images/arthurbot-banner.svg" alt="ArthurBot Banner" width="100%" />
</p>

<h1 align="center">ArthurBot (阿瑟) — Give Your AI Agent &amp; "DaFeiYu" a Real Physical Body</h1>

<p align="center">
  <a href="README.md">简体中文</a> | <b>English</b>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-blue.svg" alt="License: GPL v3"></a>
  <a href="https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml"><img src="https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml/badge.svg" alt="Core CI"></a>
  <img src="https://img.shields.io/badge/Hardware-ESP32--S3%20%2B%20Android-brightgreen.svg" alt="Hardware">
  <img src="https://img.shields.io/badge/PCB-JLCPCB%20100x100mm%204--Layer-orange.svg" alt="JLCPCB 4-Layer">
</p>

---

## Why Build ArthurBot?

Everyone is raising AI agents on their desktops right now — **OpenClaw**, **DeepSeek's "DaFeiYu" (大肥鱼 / DeepSeek Harness)**, and custom personal agents with memory and plugins. They're clever and fun, yet still stuck behind flat glass.

**ArthurBot** breaks them out of the chat box with real DIY hardware: **strap a spare Android phone (like an old Xiaomi Mi 9) horizontally onto a single-axis yaw gimbal as its face and brain, stack a custom 100×100mm 4-layer backplane PCB, a blue 3S Li-ion pack, and four encoder wheels behind it on brass standoffs, and crown it with a black 360° lidar puck like a tiny top hat.**

When those soft pink-lavender OLED eyes light up on your desk (or perched safely on a jar during wheels-off-ground testing) and turn to look at you, your agent stops being a chat tab and becomes a real physical companion.

<p align="center">
  <img src="docs/images/arthurbot-hero.webp" alt="ArthurBot Studio Desk Preview" width="88%" />
</p>

Plug in **"DaFeiYu", OpenClaw, DeepSeek, Qwen, Claude, Gemini, or any OpenAI-compatible LLM/VLM** — and let deterministic `:core` code plus real hardware fuses keep everything safe.

> **Core Rule: Let the LLM be fun; let deterministic code and hardware fuses keep everyone safe.**  
> Hardware carries a **4A main fuse + dual 2A motor fuses + 250ms firmware lease watchdog**; software `:core` locks down instant `STOP`, dead-man anti-restart, and fail-closed permits under **2,228 JVM unit tests**.

---

## Hardware Anatomy & BOM

You can run `./gradlew :core:test` in pure software simulation with zero hardware. To build the physical bot, here is the real reference stack:

- **Top "Hat" (360° Lidar)**: `FM1828` cylindrical lidar elevated on brass standoffs with a clear 360° horizon.
- **Front "Face & Neck" (Phone + Yaw Gimbal)**: Spare Android 10+ OLED phone (reference: Xiaomi Mi 9) mounted horizontally on a white cone **Philips DLK35102** yaw-only gimbal (±90° soft limit).
- **Mid-Deck "Spine" (AETHER-01 Backplane)**: 100×100mm 4-layer custom PCB hosting `ESP32-S3-DevKitC-1`, `2× AT8236` motor drivers, `MPU6050 (GY-521)`, optional `INA226` shunt monitor, and a 5V/3.3V buck board.
- **Base "Heart & Legs" (3S Battery + 4WD Chassis)**: 3S Li-ion pack tucked mid-chassis, 4 geared DC Hall-encoder motors with rubber-tread wheels and 6-pin JST ZH rainbow harnesses.

| Category | Reference Part / Spec | Qty | Practical Notes |
| :--- | :--- | :---: | :--- |
| Face & Brain | Spare Android 10+ phone (e.g., Xiaomi Mi 9) | 1 | OLED screen looks best (true black background); BLE 5.0 |
| Yaw Gimbal | Single-axis yaw gimbal (e.g., **Philips DLK35102**) | 1 | ±90° yaw only, no physical pitch axis |
| Chassis MCU | **ESP32-S3-DevKitC-1** (44-pin) | 1 | Runs `firmware/motor-bench/` (24kHz PWM, PCNT, BLE/Wi-Fi, watchdog) |
| Motor Drivers | **AT8236** dual H-bridge module | 2 | 2 wheels per driver; **24kHz Drive-Brake** default (quiet, strong torque) |
| Drive Motors | Geared DC motor + Hall quadrature encoder (JST ZH 6P) | 4 | 7 PPR × 4 edges × 100:1 = **2,800 CPR** nominal (`19.7104 counts/mm`, ~45.2mm eff. dia.) |
| Lidar | **FM1828** 360° Lidar | 1 | 3.3V UART, mounted level on top standoffs |
| IMU | **MPU6050 (GY-521)** | 1 | I2C `0x68`, drives closed-loop turns (`YawControl`) |
| Power Monitor (Opt.) | **INA226** (`0.002Ω` R002 module) | 0 or 1 | Series on main positive rail; bridge J29 with 20AWG 4A jumper if omitted |
| Battery & Buck | **3S Li-ion pack (BMS)** + 5V/3.3V buck board | 1 set | 3S feeds motor bus; 7 separate 22AWG wires return 5V/3.3V/GND |
| Fuses | **4A main ×1** + **2A branch ×2** (≥32VDC) | 3 sets | External fuse holders; never rely on MCU pins during a wheel stall |

Full connector/header BOM: [`hardware/lceda-backplane-v1/BOM.md`](hardware/lceda-backplane-v1/BOM.md).

---

## Open-Source PCB & JLCPCB Fabrication Guide

To eliminate messy jumper wires, the complete **AETHER-01 Backplane V1** EasyEDA Pro project, Gerbers, BOM, schematics, 1:1 mounting template, and 3-page color assembly guide are open-sourced in [`hardware/lceda-backplane-v1/`](hardware/lceda-backplane-v1/).

<p align="center">
  <img src="hardware/lceda-backplane-v1/output/preview/PCB_top.png" alt="AETHER-01 PCB Top View" width="48%" />
  <img src="hardware/lceda-backplane-v1/output/preview/assembly_2.png" alt="AETHER-01 Color Harness Assembly" width="48%" />
</p>

> ⚠️ **Honest Hardware Errata (Read Before Ordering!)**  
> **V1 (`AETHER-01`) is an open-source reference candidate** with two known items to revise before fabrication: **① `AT8236` header mirror orientation needs verification/revision; ② R010 shunt ground-loop wiring should be verified against your physical module.**  
> Do **not** blindly order the raw Gerber zip as-is — open [`project/AETHER01_POWER_V1.epro2`](hardware/lceda-backplane-v1/project/AETHER01_POWER_V1.epro2) in **EasyEDA Pro (立创 EDA 专业版)**, verify/fix the AT8236 pin orientation for your modules, then export fresh Gerbers for JLCPCB.

### Recommended JLCPCB Specs (Fits 100×100mm Promo Tier)
- **Dimensions**: `100 × 100 mm` | **Layers**: **4-Layer** FR-4 | **Thickness**: `1.6 mm`
- **Copper**: `1 oz` outer / `0.5 oz` inner | **Finish**: **OSP** or HASL (100% through-hole soldering, beginner-friendly)
- **Design & Fab Files**:
  - EasyEDA Pro Project: [`AETHER01_POWER_V1.epro2`](hardware/lceda-backplane-v1/project/AETHER01_POWER_V1.epro2)
  - Reference Gerber ZIP: [`AETHER01_POWER_V1_Gerber.zip`](hardware/lceda-backplane-v1/output/gerber/AETHER01_POWER_V1_Gerber.zip)
  - Schematic PDF: [`Schematic_native.pdf`](hardware/lceda-backplane-v1/output/pdf/Schematic_native.pdf)
  - 1:1 Printable Drill/Mounting Template: [`MiBot9_Backplane_V1_mounting_1to1.pdf`](hardware/lceda-backplane-v1/output/pdf/MiBot9_Backplane_V1_mounting_1to1.pdf)
  - 3-Page Color Harness Assembly PDF: [`AETHER01_Chinese_Assembly.pdf`](hardware/lceda-backplane-v1/output/pdf/AETHER01_Chinese_Assembly.pdf)

---

## Power Tree & ESP32-S3 Pinout

<p align="center">
  <img src="hardware/lceda-backplane-v1/output/preview/power-wiring.svg" alt="Power Wiring Diagram" width="92%" />
</p>

> **USB Back-Feed Warning**: Disconnect the 3S battery and pull the external 5V jumper (`JP1`) before connecting USB to your PC.

| Subsystem | Signal | ESP32-S3 GPIO | Firmware (`Config.h`) |
| :--- | :--- | :--- | :--- |
| **Front-Left (LF)** | Motor `IN1/IN2` / Enc `A/B` | `10/11` / `39/40` | `inverted = false` |
| **Rear-Left (LR)** | Motor `IN1/IN2` / Enc `A/B` | `41/42` / `1/2` | `inverted = false` |
| **Front-Right (RF)** | Motor `IN1/IN2` / Enc `A/B` | `17/18` / `15/16` | `inverted = true` |
| **Rear-Right (RR)** | Motor `IN1/IN2` / Enc `A/B` | `6/7` / `4/5` | `inverted = true` |
| **I2C / Alerts** | `SDA/SCL` / `MPU_INT` / `INA_ALERT` | `8/9` / `38` / `47` | MPU6050 `0x68` + INA226 |
| **UART / Servos** | `TX/RX` / `SERVO1/2` | `12/13` / `14/21` | 3.3V TTL / 5V servo reserve |

---

## FM1828 360° Lidar & Adapter Wiring (~$3 Salvaged Vacuum Lidar)

The cylindrical black "top hat" is a salvaged **Ecovacs DEEBOT FM1828** 360° lidar (~$3–4 on surplus markets), wired to the AETHER-01 backplane's dedicated `J15` UART1 header:

- **Power (Critical)**: Rated **5V / 0.35A** — power `VCC` from a regulated **external 5V rail** (≥1A headroom for motor spin-up) with common `GND`. **Never power FM1828 from `J15.1` (3.3V only).**
- **UART & Protocol**: **3.3V TTL, `460800 8N1`**, 62-byte frames (`0xFA` header, index `0xA0..0xF9`, 16 distance samples/frame = **1,440 pts/rev at 0.25°**, ~4.5–5 Hz).
- **V1 Backplane `J15` Pin-Swap Note**: On AETHER-01 V1, `J15.3/J15.4` (`GPIO12/13`) are soldered swapped vs. silkscreen; firmware defaults to `MIBOT_FM1828_RX_PIN=12` / `MIBOT_FM1828_TX_PIN=13` for 100% full sweeps out of the box (override via `-D` flags if re-soldered).
- **Build, Safety & Calibration**: Enable with `-DMIBOT_FM1828_ENABLED=1`; start via `$` → `startlds$` (`LIDARSTOP` / `stoplds$` is retired in firmware with `LIDAR_STOP_RETIRED_5V_ALWAYS_ON` to prevent permanent spin-down latch on always-on 5V units). Mount geometry (`forwardMm`, `leftMm`, `yawMilliDeg`, `direction: +1|-1`) can be written over HTTP (`POST /api/lidar/map/config`) and persisted in NVS to drive `FM1828LocalGrid`, `FM1828ObstacleGuard`, and pose-paired sweep fusion.

---

## 5-Step Assembly & Bring-Up

1. **Print 1:1 Paper Template & Assemble Frame**: Print the 1:1 template at 100% scale, solder `RN1` and headers (plugging modules in to align before soldering), mount motors (`+X` forward, `+Y` left, `+Z` up), keep the ESP32-S3 antenna clear of metal/wires, and mount the gimbal + phone centered up front.
2. **Bare Continuity Check**: With **no modules inserted**, confirm zero shorts across `VBAT`, `5V`, `3.3V`, and `GND`; verify clean `5.0V` & `3.3V` rails on battery power, then power off before plugging in modules and 2A fuses.
3. **Flash ESP32-S3 Firmware**: Copy `CommSecrets.example.h` & `WifiSecrets.example.h` in `firmware/motor-bench/motor_bench/` and flash `motor_bench.ino` via Arduino CLI / PlatformIO.
4. **Wheels-Off-Ground Bench Test (Mandatory)**: Elevate the bot on a stand/jar so all 4 wheels spin freely. Jog each wheel and confirm forward rotation, positive encoder counts, and `<250ms` cut on `STOP` or release.
5. **Run Tests, Build App & Connect Your AI Agent**:
   ```bash
   git clone https://github.com/XcfyX/arthurbot.git
   cd arthurbot
   ./gradlew :core:test
   cp local.properties.example local.properties
   # Place sherpa-onnx-2.0.3.aar (Apache-2.0, from k2-fsa/sherpa-onnx) into app/libs/
   ./gradlew :app:assembleDebug
   ```
   Pair the phone with your ESP32-S3 & gimbal, plug in your **"DaFeiYu" / OpenClaw / DeepSeek / OpenAI-compatible API**, put it on the desk, and say hi.

---

## Detailed Software Capabilities

<p align="center">
  <img src="docs/images/arthurbot-expressions.webp" alt="ArthurBot 60fps OLED Expressions and Vector Props" width="88%" />
</p>

- **Plug-and-Play Body for "DaFeiYu", OpenClaw & Any LLM/VLM (`docs/PERSONALITY_AND_MIND.md`)**: OpenAI-compatible Chat/Vision routing with strict **Think → Act → Speak** execution ordering (safety-gated actions before speech), voiceprint-gated privacy redaction (`ownerVoiceEnrolled`), chassis vs. phone battery gating, Canonical Skill protocol, negation-aware offline intent fallback (`OfflineIntentRouter`), and deterministic no-model safe fallback ([`PERSONALITY_AND_MIND.md`](docs/PERSONALITY_AND_MIND.md)).
- **60fps Expressive OLED Face & 24kHz Procedural Micro-Sounds**: 18 idle expressions, 19 expression-interactive 60fps vector props (`FaceVectorPropsRenderer` + `GAZE_TRACK` eye tracking), model-invented parametric expressions & doodles (`CustomExpressionRegistry`), multi-step embodied shows (`CustomEmbodiedShow` + `playMelody`), and 10 real-time synthesized robotic micro-sounds (`ArthurSoundSynthesizer`).
- **Memory, Continuous Drives & Multi-Modal Sensing**: Working memory, 2-gram recall with fuzzy deduplication, continuous mood/energy drives, sleep consolidation, `SemanticObjectMap` + object-movement detective (`ObjectMoveEvent`), `AmbientEnvSensorMonitor` (light & music beat), MiDaS depth, EfficientDet-Lite0 detection, and on-device multi-speaker voiceprint/face recognition framework with owner privacy isolation.
- **2D LiDAR SLAM & Anti-Poisoning Visual Relocalization (`docs/SLAM_AND_MAPPING.md`)**: `LidarMountExtrinsics` + intra-sweep motion deskew + flying-pixel filtering, per-sweep HIT-over-MISS deduplication, dual-layer dynamic map overlay, stationary anchor dwell cap, coarse-halo Gauss-Newton scan matching, solid-wall ray-pierce filtering with multi-frame GN refinement, continuous local tracking rescue (`relocalizeLocal` / `refinePoseOnly`), plus 192-dim upper-room `VisualKeyframeIndex` & `VisualRelocalizeGate`, `RelocalizationRoamPolicy` for safe active pose recovery, wall-start escape (`FrontierExplorer`), tiered narrow-passage planning (`GotoRoutePlanner`), continuous tracking (`RegulatedPurePursuitController`), `ElasticContactRecovery`, and SLAM v2 core modules (`EkfPoseTracker2D`, `PersistenceOccupancyGrid`, `BranchAndBoundMatcher2D` / `PoseGraphSlamBackend`, `MultiFrameBranchAndBoundRelocalizer`, gimbal-yaw compensation in `VisualKeyframeIndex`, wheel-slip ghost-wall protection with local BnB recovery & EKF gating, symmetry-peak disambiguation / lock-free pose-graph snapshot hardening, `NavigationController` runtime wiring with end-to-end rollback tests, `RelocalizationConfidenceGate` lock hysteresis, `LidarCorridorEscapeAdvisor` 8-sector differential escape planning, and `FrontierPassageClearanceScorer` corridor-width ranking) ([`SLAM_AND_MAPPING.md`](docs/SLAM_AND_MAPPING.md), [`POWER_AND_DOCKING.md`](docs/POWER_AND_DOCKING.md), [`CHANGELOG.md`](CHANGELOG.md)).
- **Sanitized Diagnostics & Remote OTA (`docs/DIAGNOSTICS_AND_OTA.md`)**: Pure `RobotDiagnosticsExporter` extracted from `RobotViewModel` (redacting all tokens, preferences, utterances, and model replies) plus `504 Gateway Timeout` HTTP status mapping in `RemoteOtaServer` ([`DIAGNOSTICS_AND_OTA.md`](docs/DIAGNOSTICS_AND_OTA.md)).
- **Deterministic Safety Core (`:core`, 2,228 Unit Tests Passing)**: Instant `STOP` latch, `MotionHandoff` dead-man anti-restart, `SafetyGate`/`SafetyValidator` fail-closed permits, `CountGoalDriver`/`CountGoalTask` 250ms firmware lease watchdog, and `AutonomousLoop` rollback, plus `DualBatteryPowerGovernor` for phone + 3S Li-ion sysfs power governance (0.28A-calibrated CV-taper full-charge detection and SoC drift guard) and `ThermalPowerSafetyGovernor` for unified thermal/battery hysteresis, charging motor lock, and fail-closed ESTOP gating ([`POWER_AND_DOCKING.md`](docs/POWER_AND_DOCKING.md)).
- **Safety Disclaimer & License**: Physical Li-ion batteries, motors, lidar, and gimbals carry real hazards — never skip fuses, continuity checks, or wheels-off-ground testing. Provided **"AS IS"** under **[GNU GPL-3.0](LICENSE)** without warranty; report security/safety issues via [`SECURITY.md`](SECURITY.md) and see [`CONTRIBUTING.md`](CONTRIBUTING.md) to contribute.
