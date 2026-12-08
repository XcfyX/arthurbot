# Security & Hardware Safety Policy

## Core Safety Invariants

ArthurBot enforces the following non-negotiable safety boundaries in `:core` and firmware. **Pull requests must never weaken these contracts:**

1. **STOP Wins Immediately**: `STOP` / emergency stop cancels active turns, halts chassis and gimbal motion, and latches `motionStopLatch` until an explicit local resume.
2. **Dead-Man Anti-Restart (`MotionHandoff`)**: Once a manual press is voided by `STOP`, a fault, or a firmware identity change (`boot|session|epoch`), clearing the latch while still holding **must not** resume motion; a finger-up (`holding = false`) is required before a fresh press.
3. **Fail-Closed Motion Permits (`SafetyValidator` / `SafetyGate`)**: Physical motion is denied unless connected, armed, foregrounded, within deadline, and backed by fresh, healthy safety evidence.
4. **Lease TTL Watchdog (`CountGoalDriver` / Firmware)**: Every count-goal command carries an explicit firmware-clock expiry (max 250 ms lease). Silent links or dropped renewals must halt automatically on TTL expiry and never report `SUCCESS`.
5. **Hardware Kinematics Guard**: Yaw-only gimbals reject non-zero pitch (`tiltRad != 0`) as `INVALID` rather than silently remapping axes, and enforce soft limits (`±90°`).

## Reporting a Vulnerability or Safety Bug

Please **do not** open a public GitHub Issue for exploitable security vulnerabilities or safety-bypass bugs. Use GitHub **Private Vulnerability Reporting** (Security tab -> *Report a vulnerability*) or contact the maintainer privately.
