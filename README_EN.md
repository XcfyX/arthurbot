# ArthurBot (阿瑟) — Give Your AI Agent & "DaFeiYu" a Real Physical Body

<p align="center">
  <a href="README.md">简体中文</a> | <b>English</b>
</p>

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Core CI](https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml/badge.svg)](https://github.com/XcfyX/arthurbot/actions/workflows/ci.yml)

---

## Why ArthurBot?

A lot of people are currently raising AI agents on their desktops and in chat apps — whether it's **OpenClaw**, **DeepSeek's "DaFeiYu" (大肥鱼 / DeepSeek Harness)**, or custom personal agents with memory, personas, and plugins. They're fun and capable, yet still trapped behind a flat chat box.

**ArthurBot** is built around a simple maker idea: **take an old Android phone gathering dust in a drawer, pair it with an inexpensive ESP32-S3 robot chassis, and let your AI agent step into the physical world.**

The phone screen becomes its expressive 60fps face, its cameras become its eyes, its mic and speaker become its ears and voice, and the ESP32-S3 drives the wheels, 360° lidar, and yaw gimbal. You can use ArthurBot directly as a **physical body for "DaFeiYu" (大肥鱼), OpenClaw, DeepSeek, Qwen, Claude, Gemini, or any OpenAI-compatible LLM/VLM** — so your agent can turn to look at you, roam the room, remember where you left your mug, invent new facial expressions, and put on tiny embodied shows.

> **Design Philosophy: Let the LLM be fun; let deterministic code keep everyone safe.**  
> We never trust prompt engineering alone to stop a hallucination from driving a robot off a desk. Every physical safety invariant (instant `STOP` latch, dead-man anti-restart, 250ms firmware lease watchdog, and single-axis gimbal guards) is enforced in deterministic `:core` and firmware code, continuously verified by **2,228 JVM unit tests**.

---

## Key Features

### 1. Plug-and-Play Physical Body for "DaFeiYu", OpenClaw & Any AI Agent
- **OpenAI-Compatible Brain Routing**: Connect any OpenAI-compatible chat/vision API or local model backend. Point it at your DaFeiYu / OpenClaw gateway or cloud LLM, give it a persona, and your agent immediately gains eyes, voice, a face, and wheels.
- **Canonical Embodied Skill Protocol**: The model never touches raw motor PWM or hardware pins. It emits validated high-level skills (move, turn, gimbal pan, observe scene, patrol, speak, express) that pass through a single Runtime authority with queuing, cancellation, and honest receipts.
- **No-Model Safe Fallback**: When the cloud or local model is unreachable, ArthurBot falls back deterministically — cancelling any lingering motion and speaking an honest status notice instead of guessing commands.

### 2. Expressive 60fps Face & Procedural Robot Sound Engine
- **Alive, Not Static Sprites**: 18 built-in idle expressions paired with 19 expression-interactive 60fps vector props (`FaceVectorPropsRenderer`) and real-time `GAZE_TRACK` eye tracking.
- **Self-Invented Expressions & Embodied Shows**: Models can dynamically invent new parametric expressions and vector doodles (`CustomExpressionRegistry`) and choreograph multi-step embodied shows combining speech, face, melody, and movement (`CustomEmbodiedShow`).
- **24kHz Procedural Micro-Sounds (`ArthurSoundSynthesizer`)**: Zero external sound packs required — synthesizes subtle robotic chirps, acknowledgements, curiosity cues, and alerts in real time.

### 3. Memory, Continuous Drives & Environment Sensing
- **Long-Term Memory & Drives**: Working memory, 2-gram recall with fuzzy deduplication, continuous mood/energy drives, sleep consolidation, and a `SemanticObjectMap` that tracks where objects are and notices when something has moved.
- **Multi-Modal Perception**: Ambient light and music-beat sensing (`AmbientEnvSensorMonitor`), on-device depth estimation (MiDaS), and object detection (EfficientDet-Lite0).

### 4. Deterministic Safety Rails (`:core` — 2,228 Unit Tests Passing)
- **STOP Wins Immediately**: Triggering `STOP` or E-STOP immediately cancels active turns, halts both chassis and gimbal, and latches `motionStopLatch` until an explicit local resume.
- **Dead-Man Anti-Restart (`MotionHandoff`)**: Once a manual press is voided by `STOP`, a fault, or a firmware identity change (`boot|session|epoch`), clearing the latch while still holding **never** resumes motion; a finger-up (`holding = false`) is mandatory before a fresh press.
- **Fail-Closed Permits & 250ms Lease Watchdog (`SafetyValidator` / `CountGoalDriver`)**: Every finite-distance motion frame carries a firmware-clock expiry (max 250ms lease). Silent links or dropped renewals halt automatically and surface `LOST / FEEDBACK_STALE` — silence is never mistaken for completion.
- **Dual-Link Resilience & Kinematics Guards**: BLE GATT + Wi-Fi (W1 protocol) coordination; yaw-only gimbals reject non-zero pitch (`tiltRad != 0`) as `INVALID` rather than silently remapping axes.

---

## Architecture & Repository Layout

```text
+-------------------------------------------------------------------+
|  :app — Android Embodied Interaction Layer                        |
|  - 60fps Face & Vector Props / 24kHz Procedural Micro-Sounds      |
|  - Camera Perception / Voice / Memory & Drives / Pluggable LLMs   |
+---------------------------------+---------------------------------+
                                  |
+---------------------------------v---------------------------------+
|  :core — Pure Kotlin Safety & Motion Engine (2,228 JVM Tests)     |
|  - SafetyGate & SafetyValidator (fail-closed permits & deadlines) |
|  - MotionHandoff (dual-link handoff & dead-man anti-restart)      |
|  - CountGoalDriver & CountGoalTask (W1 framing & 250ms lease TTL) |
|  - AutonomousLoop (Sense -> Plan -> Act -> Observe + STOP rollback)|
|  - SensorFusion / Software Simulation Body (SOFTWARE_SIM) & P3    |
+---------------------------------+---------------------------------+
                                  | BLE GATT / Wi-Fi (W1 Protocol)
+---------------------------------v---------------------------------+
|  firmware/ — ESP32-S3 Chassis Firmware & Hardware Watchdog        |
|  - Motor PID / Encoder Counts / Lease Watchdog / FM1828 Lidar     |
+-------------------------------------------------------------------+
```

| Directory / Module | Purpose |
| :--- | :--- |
| `core/` | Pure JVM/Kotlin safety gates, state machines, motion control, autonomous loop, sensor fusion & 2,228 simulation tests |
| `app/` | De-personalized Arthur Android runtime (face/sound engine, vision perception, BLE/Wi-Fi transport, gimbal controller) |
| `host/` | Pure-JVM remote host service and configuration router (zero third-party transport dependencies) |
| `firmware/` | ESP32-S3 firmware (`motor-bench`), BLE/Wi-Fi W1 protocol, and C++ host safety tests |
| `.github/workflows/ci.yml` | GitHub Actions CI running `:core:test` on every push and pull request |

---

## Reference Hardware BOM

You can run the full simulation and test suite with **no hardware at all**. For a physical build, here is the reference stack tested by the author:

| Component | Reference Hardware | Role |
| :--- | :--- | :--- |
| Onboard Compute & Face | Spare Android 10+ phone (e.g., Xiaomi Mi 9) | 60fps face display, cameras, audio I/O, and Android runtime |
| Chassis MCU | ESP32-S3-DevKitC-1 | Motor control, encoder counting, BLE/Wi-Fi, and 250ms watchdog |
| Lidar | FM1828 360° Lidar | Mapping, relocalization, and forward obstacle guarding |
| Head Gimbal | Yaw-only gimbal (e.g., Philips DLK35102) | Horizontal head tracking (±90° soft limit, no physical pitch axis) |

---

## Quick Start

### 1. Zero-Hardware Simulation & Core Tests (Recommended First Step)
Requires **JDK 17+** only:
```bash
git clone https://github.com/XcfyX/arthurbot.git
cd arthurbot

# Linux / macOS
./gradlew :core:test

# Windows PowerShell
.\gradlew.bat :core:test
```

### 2. Connect Your AI Agent ("DaFeiYu" / OpenClaw / Any LLM) & Build Android APK
1. Copy the config template (never commit real API keys):
   ```bash
   cp local.properties.example local.properties
   ```
   Set `sdk.dir` in `local.properties`, then configure your OpenAI-compatible LLM/VLM endpoint inside the app settings or remote config panel.
2. Place `sherpa-onnx-2.0.3.aar` from upstream [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (Apache-2.0) into `app/libs/` (gitignored, not bundled in this repo).
3. Build the debug APK:
   ```bash
   ./gradlew :app:assembleDebug
   ```

### 3. Flash ESP32-S3 Firmware
Firmware sources live in `firmware/motor-bench/` (Arduino CLI / PlatformIO compatible), with C++ host-side safety tests in `firmware/motor-bench/tests/`.

---

## Safety Disclaimer

This repository contains real motor-control and firmware communication code. **Physical motors, Li-ion batteries, lidar units, and mechanical gimbals carry real-world hazards.**

- Always validate changes in `SOFTWARE_SIM` first, test on a raised bench before putting wheels on the floor, and verify `STOP` and release-to-stop behavior on your hardware.
- This project is provided **"AS IS"** without warranty of any kind under GNU GPL-3.0; you assume full responsibility for safe physical operation.
- For safety-bypass bugs or security vulnerabilities, please follow [`SECURITY.md`](SECURITY.md) instead of opening a public issue.

---

## License & Contributing

- **License**: **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**. Any modified or derivative distribution must also be licensed under GPL-3.0 with copyright and safety notices preserved.
- **Contributing**: PRs and issues are welcome — please check [`CONTRIBUTING.md`](CONTRIBUTING.md) and ensure `./gradlew :core:test` stays green.
