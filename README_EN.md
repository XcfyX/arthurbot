# ArthurBot (阿瑟) — Give Your AI Agent & "DaFeiYu" a Real Physical Body

<p align="center">
  <a href="README.md">简体中文</a> | <b>English</b>
</p>

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Core CI](https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml/badge.svg)](https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml)

---

## What Is ArthurBot?

A lot of people are raising AI agents on their desktops and in chat apps — **OpenClaw**, **DeepSeek's "DaFeiYu" (大肥鱼 / DeepSeek Harness)**, or custom LLM agents with memory and plugins. They're fun, yet still stuck behind a flat screen.

**ArthurBot** is built on a straightforward maker idea: **take a spare Android phone sitting in a drawer, bolt it onto an ESP32-S3 4-wheel robot chassis, and let your AI agent step into the real world.**

The phone screen becomes its expressive 60fps face, its cameras become its eyes, its mic and speaker become its ears and voice, and the ESP32-S3 drives four encoder motors, a 360° lidar, an MPU6050 IMU, and a yaw gimbal as its neck and legs. Plug in **"DaFeiYu", OpenClaw, DeepSeek, Qwen, Claude, Gemini, or any OpenAI-compatible LLM/VLM** and give it a real body that turns to look at you, roams your room, remembers where objects live, and invents its own expressions and mini-shows.

> **Design Philosophy: Let the LLM be fun; let deterministic code and hardware fuses keep everyone safe.**  
> Hardware protection pairs a 4A main fuse, dual 2A motor-branch fuses, and a 250ms firmware lease watchdog; software `:core` locks down instant `STOP`, dead-man anti-restart, and fail-closed permits under **2,228 JVM unit tests**.

---

## Hardware Architecture & BOM

You can run the full simulation suite (`./gradlew :core:test`) with zero hardware. To build a physical ArthurBot, here is the verified reference hardware stack:

### Physical Anatomy
- **Head (Brain + Face + Eyes + Voice)**: Spare Android 10+ phone (reference: Xiaomi Mi 9) mounted on a top yaw gimbal; talks to the chassis over BLE GATT / Wi-Fi (W1 protocol) and drives the gimbal over BLE.
- **Neck (Yaw-Only Gimbal)**: Reference **Philips DLK35102** single-axis yaw gimbal (±90° soft limit, no physical pitch axis).
- **Chassis (Drive + Sensing + Protection)**: 4 independent geared DC encoder motors + `2× AT8236` dual H-bridge drivers + `ESP32-S3-DevKitC-1` + `MPU6050 (GY-521)` IMU + `FM1828` 360° lidar + 3S Li-ion battery with 5V/3.3V buck power board.

### Bill of Materials (BOM)

| Category | Reference Part / Spec | Qty | Notes |
| :--- | :--- | :---: | :--- |
| Onboard Compute & Face | Spare Android 10+ phone (e.g., Xiaomi Mi 9) | 1 | Front screen = robot face; cameras & audio built-in |
| Head Gimbal | Single-axis yaw gimbal (e.g., Philips DLK35102) | 1 | Mounted centered on top deck; ±90° yaw only |
| Chassis MCU | **ESP32-S3-DevKitC-1** (44-pin) | 1 | Runs `firmware/motor-bench/` (PWM, PCNT encoders, BLE/Wi-Fi, watchdog) |
| Motor Drivers | **AT8236** dual-channel H-bridge module | 2 | 2 wheels per module; default **24kHz Drive-Brake** PWM (quiet, strong startup torque) |
| Drive Motors | Geared DC motor + quadrature Hall encoder (JST ZH 6P) | 4 | 7 PPR × 4 edges × 100:1 gear = **2,800 CPR** nominal (`19.7104 counts/mm` bench scale, ~45.2mm eff. wheel dia.) |
| Lidar | **FM1828** 360° Lidar | 1 | 3.3V UART; mount on an unobstructed horizontal plane |
| IMU | **MPU6050 (GY-521 module)** | 1 | I2C `0x68`; used for closed-loop yaw turns & heading hold (`YawControl`) |
| Power Monitor (Optional) | **INA226** (`0.002Ω` R002 shunt module) | 0 or 1 | Series on main positive rail; if omitted, bridge with a 20AWG 4A bypass jumper |
| Battery & Buck Board | **3S Li-ion pack (with BMS)** + 5V/3.3V buck board | 1 set | 3S feeds motor rail; buck supplies 5V (ESP32) and 3.3V (sensors) |
| Fuses | **4A main fuse ×1** + **2A driver branch fuses ×2** (≥32VDC) | 3 sets | Keep external fuse holders; never rely on MCU pins to survive a stall |
| Hardware & Wiring | Chassis frame, M3 standoffs (10mm/15mm), 20AWG/22AWG wire | 1 set | 20AWG for battery/motor power, 22AWG for 5V/3.3V rails (never thin DuPont wires for power) |

---

## Wiring & ESP32-S3 Pinout

All pins below match `firmware/motor-bench/motor_bench/Config.h` verbatim:

### 1. Power Tree (3S Battery + 3-Fuse Protection)

```text
3S Battery (+) ──[ BMS + 4A Main Fuse ]──▶ BAT_RAW
                                             │
                           [ Optional: INA226 R002 Shunt ]
                           (Or 20AWG 4A bypass jumper if omitted)
                                             │
                                            VBAT
                  ┌──────────────────────────┼──────────────────────────┐
                  ▼                          ▼                          ▼
          [ 2A Branch Fuse ]         [ 2A Branch Fuse ]         [ 5V/3.3V Buck Board ]
                  │                          │                          │
           AT8236 Driver #1           AT8236 Driver #2         ┌────────┴────────┐
            (LF / LR wheels)           (RF / RR wheels)        ▼                 ▼
                                                         5V (to ESP32)    3.3V (sensors/enc)

3S Battery (-) ──▶ Common GND ──▶ AT8236 ×2 / Buck Board / ESP32-S3 / Sensors
```

> **Back-Feed Warning**: Before plugging USB into the ESP32-S3 for flashing/debugging, **disconnect the 3S battery and remove the external 5V jumper (JP1)** so the 5V buck rail never back-feeds your PC's USB port.

### 2. ESP32-S3 GPIO Pinout Table

| Subsystem | Signal | ESP32-S3 GPIO | Firmware Convention |
| :--- | :--- | :--- | :--- |
| **Front-Left (LF)** | Motor `IN1 / IN2` | `GPIO10` / `GPIO11` | `inverted = false` |
| | Encoder `A / B` | `GPIO39` / `GPIO40` | Forward roll = positive counts |
| **Rear-Left (LR)** | Motor `IN1 / IN2` | `GPIO41` / `GPIO42` | `inverted = false` |
| | Encoder `A / B` | `GPIO1` / `GPIO2` | Forward roll = positive counts |
| **Front-Right (RF)** | Motor `IN1 / IN2` | `GPIO17` / `GPIO18` | `inverted = true` (mirrored mount) |
| | Encoder `A / B` | `GPIO15` / `GPIO16` | Matches motor inversion bit |
| **Rear-Right (RR)** | Motor `IN1 / IN2` | `GPIO6` / `GPIO7` | `inverted = true` (mirrored mount) |
| | Encoder `A / B` | `GPIO4` / `GPIO5` | Matches motor inversion bit |
| **I2C Bus** | `SDA / SCL` | `GPIO8` / `GPIO9` | MPU6050 (`0x68`) + optional INA226 |
| | `MPU_INT / INA_ALERT` | `GPIO38` / `GPIO47` | Sensor interrupt / power alert |
| **UART Expansion** | `TX / RX` | `GPIO12` / `GPIO13` | 3.3V TTL (lidar / peripheral bus) |
| **Reserved Servos** | `SERVO1 / SERVO2` | `GPIO14` / `GPIO21` | 5V power, 3.3V signal (hardware reserved) |

*Reserved pins: Do not repurpose boot/USB pins (`GPIO0/3/19/20/45/46`) or flash/PSRAM pins (`GPIO35–37`).*

### 3. 6-Pin Motor Harness Reference (JST ZH 6P)

| Pin | Typical Color | Signal | Notes |
| :---: | :---: | :--- | :--- |
| 1 | Red | `M2 / Driver OUT2` | Rated 1A/contact; verify continuity before powering |
| 2 | Black | `Encoder 3.3V` | **Never connect to 5V or VBAT** |
| 3 | Yellow | `Encoder B` | To wheel `ENC_B` |
| 4 | Green | `Encoder A` | To wheel `ENC_A` |
| 5 | Blue | `GND` | Common ground |
| 6 | White | `M1 / Driver OUT1` | To AT8236 output |

---

## 5-Step Physical Assembly & First Bring-Up

### Step 1: Mechanical Assembly
1. Mount all 4 geared encoder motors onto your chassis using the standard robot frame: **`+X` forward, `+Y` left, `+Z` up**.
2. Mount the ESP32-S3, two AT8236 drivers, and buck power board on M3 standoffs. **Keep the ESP32-S3 PCB antenna clear of metal boards and heavy wire looms** above and below.
3. Rigidly mount the **MPU6050 (GY-521)** (reference orientation: board `+Y` forward, `+X` right, `+Z` up → `(X,Y,Z)=(imuY,-imuX,imuZ)`).
4. Mount the **FM1828 lidar** level with an unobstructed 360° view, and center the **yaw gimbal (DLK35102) + spare Android phone** on the top deck with full ±90° clearance.

### Step 2: Continuity Check & Bare Power-On
1. **Before inserting the ESP32, AT8236, or sensors**, check with a multimeter that `VBAT`, `5V`, `3.3V`, and `GND` have zero shorts.
2. Connect the 3S battery (through the 4A main fuse), verify clean `5.0V` and `3.3V` rails, then **power off** before plugging in modules and the 2A driver fuses.

### Step 3: Flash ESP32-S3 Firmware
1. Copy and edit `firmware/motor-bench/motor_bench/CommSecrets.example.h` and `WifiSecrets.example.h` (never commit real credentials).
2. Compile and flash `firmware/motor-bench/motor_bench/motor_bench.ino` via Arduino CLI or PlatformIO (C++ host safety tests live in `firmware/motor-bench/tests/`).

### Step 4: Wheels-Off-Ground First Test (Mandatory!)
1. **Elevate the chassis so all 4 wheels spin freely in the air**, with a hand on the power switch.
2. Jog each wheel (`LF / LR / RF / RR`) at low PWM and confirm:
   - Positive commands roll each wheel **forward**;
   - Encoder counts increment **positively** (swap physical A/B if reversed);
   - Pressing `STOP` or releasing manual hold cuts motor output within 250ms.

### Step 5: Build the App & Give Your AI Agent a Body
1. **Run the zero-hardware core test suite (JDK 17+ only)**:
   ```bash
   git clone https://github.com/XcfyX/arthurbot.git
   cd arthurbot
   ./gradlew :core:test
   ```
2. **Configure local template & voice AAR**:
   ```bash
   cp local.properties.example local.properties
   ```
   Set `sdk.dir`, and place `sherpa-onnx-2.0.3.aar` from [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (Apache-2.0) in `app/libs/` (gitignored).
3. **Build & install the Android APK**:
   ```bash
   ./gradlew :app:assembleDebug
   ```
4. Pair the phone with your ESP32-S3 chassis & gimbal, enter your **"DaFeiYu" / OpenClaw / DeepSeek / OpenAI-compatible API** in settings, put the bot on the floor, and call its name.

---

## Software Highlights & Repo Layout

- **Plug-and-Play Body for "DaFeiYu", OpenClaw & Any LLM/VLM**: OpenAI-compatible routing, Canonical Skill protocol, and deterministic no-model safe fallback.
- **Expressive 60fps Face & Procedural Sound**: 18 idle expressions, 19 interactive 60fps vector props (`FaceVectorPropsRenderer` + `GAZE_TRACK`), model-invented expressions & embodied shows (`CustomExpressionRegistry` / `CustomEmbodiedShow`), and 24kHz procedural micro-sounds (`ArthurSoundSynthesizer`).
- **Memory, Drives & Perception**: Working memory, 2-gram recall, continuous drives, `SemanticObjectMap`, `AmbientEnvSensorMonitor`, MiDaS depth, and EfficientDet-Lite0 detection.
- **Safety Core (`:core`, 2,228 Unit Tests Passing)**: `SafetyGate`, `SafetyValidator`, `MotionHandoff` (dead-man anti-restart), `CountGoalDriver`/`CountGoalTask` (250ms lease watchdog), and `AutonomousLoop`.

| Directory / Module | Purpose |
| :--- | :--- |
| `firmware/` | ESP32-S3 firmware (`motor-bench`), GPIO `Config.h`, BLE/Wi-Fi W1 protocol, and C++ host safety tests |
| `core/` | Pure JVM/Kotlin safety gates, dual-link handoff, motion control, sensor fusion & 2,228 unit tests |
| `app/` | De-personalized Arthur Android app (face/sound engine, vision, BLE/Wi-Fi & gimbal control) |
| `host/` | Pure-JVM remote host service and configuration router |
| `.github/workflows/ci.yml` | GitHub Actions CI running `:core:test` on every push/PR |

---

## Safety Disclaimer & License

- **Hardware Safety**: Physical Li-ion packs, DC motors, lidar units, and gimbals carry real hazards. Never skip fuses, continuity checks, or wheels-off-ground testing. Provided **"AS IS"** under GPL-3.0 without warranty; you assume all responsibility for physical operation. Report safety/security bugs privately via [`SECURITY.md`](SECURITY.md).
- **License**: **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**. PRs and issues welcome — see [`CONTRIBUTING.md`](CONTRIBUTING.md).
