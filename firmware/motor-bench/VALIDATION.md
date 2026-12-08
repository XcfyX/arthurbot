## 当前项目级策略 — D022（用户正式决定，2026-10-08）
MiBot 9 全项目采用个人 DIY 实验原型模式，覆盖 ESP/Motor/Camera/Brain/LLM/Android/通信/整机/自主行为。正常开发、编译、ESP固件烧录、App安装、网络/模型/集成测试默认授权；外部Auditor按需，不是前置门禁。必要阻断仅限明确硬件损坏、运动失控或不可恢复操作风险；保留共享设备所有权、凭据保护及禁止破坏性系统操作。
硬件仅核实实际电压、极性、接线、供电；已确认项不重复审核。满足后直接低功率实验。人工控制保留STOP、PWM/速度限幅、通信超时停止；自主实验允许低速、限时、有人监督，不以完整Camera/闭环/认证为前提。保留确定性Skills验证、watchdog及基本电气保护，无LLM直接PWM。
普通修改运行相关检查和必要冒烟，不强制全量审计。不得因候选/测试通过/等待外审而提前停工。历史测试/REJECT/Mock事实原样保留，不追溯验收；分支集成、GitHub同步与软件/Mi9/物理/用户验收分开。D019每安全检查点Commit+Push及远端SHA核实继续执行。
此规则优先替代下方旧外审/重复授权/完整感知闭环前置要求；历史证据不改。具体替代范围见DECISIONS D022。

# Motor bench firmware validation — 2026-10-07

- IMPLEMENTED: bounded ASCII/LF M1 protocol, four configurable independent H-bridge channels, zero-before-direction, separate 5ms lease/watchdog task, fail-closed parser, persistent hardware fault latch.
- HOST-TESTED: portable C++ test compiles the actual Safety.h with Zig 0.16.0, C++17, -nostdlib++, -Wall -Wextra -Werror; exit0 and PASS printed. Cases include lease boundary / uint32 wrap, replay, stale/global STOP, epoch fencing, same/old epoch STOP ERR STALE and newer epoch STOP recovery, GPIO-disabled, overflow/partial-timeout, range and hardware fault across HELLO.
- BUILT: local Arduino CLI + installed Arduino ESP32 core3.3.12, FQBN esp32:esp32:esp32s3:CDCOnBoot=default,FlashSize=16M,PSRAM=opi. Final sketch 285038 bytes / 1310720; RAM22724 / 327680. Build log in ignored build/arduino-build.log.
- SOURCE Safety.h SHA256: 91946B724E400217B536906196D01C3483011640950E07E78F5FFD91AE1150FB
- BUILD motor_bench.ino.bin SHA256: 75B92E9561F385AB15E6037284525D0C47CA17DC8A854853B0B25D119011E948
- NOT-UPLOADED: no flashing or device access performed.
- DISABLED: all motor GPIO=-1, WIRING_CONFIRMED=false. HELLO reports enabled0. No physical outputs authorized by this build.
- DEVICE-VERIFICATION-PENDING: exact driver module/channel count, GPIO mapping, voltage/current wiring, GPIO low on reset, PWM/direction, worst-case watchdog latency during UART TX blockage, fault-pin latch and real motor behavior.
- BLOCKED: first physical motor drive requires external Auditor plus owner hardware release; bench firmware is not autonomous BodyService or physical pose evidence.

Important hardware fact: AT8236 is one H-bridge per chip. Four independent N20 require four channels; two modules work only if each has two real channels. Optional nFAULT=-1 means internal driver fault cannot be observed/latched; never treat configured software output as physical motion or stopping proof.

Internal Android STOP-path observations were sent to Lead and fixes were rechecked in source: fenced old exchange errors/timeouts no longer close the port before priority STOP; exhausted counters still allow global STOP. Normal protocol reason tokens match HELLO / DRIVE / STOP / STATUS; replies echo request epoch, watchdog never increments epoch. No Android source changed by this worker.



Final profile: N16R8 16MB Flash / OPI PSRAM, UART CDCOnBoot disabled; compiled 2026-10-08. GPIO output latch is LOW before switching direction to OUTPUT. Arduino default 4MB/no-PSRAM smoke build was superseded by this profile; no upload.


## HIL injection — 2026-10-18 (CB-F, contract docs/hil/HIL_CONTRACT.md v1 §3)

- IMPLEMENTED: `M1 <s> <e> <q> HILON|HILOFF|HILFEED <c0> <c1> <c2> <c3>` in the existing command
  funnel (`Safety.h`), a firmware callback (`Hil.h`) that owns the encoder array, and the two
  isolation points required by the contract.
- READ PATH: injected counts are written into `encoderCounts[]` inside the 5 ms watchdog, i.e. the
  same array the PCNT sampler fills and `wheelspeed::Chassis` reads. Nothing is written into
  `Wheel::target`, `Wheel::requested` or `Wheel::measured`.
- RATE: `HILON`/`HILFEED` mark the next control tick, and while HIL is active the chassis samples
  once per injection. This prevents the PI from measuring three zero deltas between 50 Hz feeds.
- PWM ISOLATION: `writeFourOutputs()` returns before any `ledcWrite()` while HIL is active. The
  computed PWM is stored in `previous[]` so `COMMSTATUS`/`pwm` still shows what the loop produced,
  but no H-bridge input is driven.
- TIMEOUT: >200 ms without `HILFEED` calls `Controller::hilTimeout()` — halt plus a separate
  `hilFault_` latch that refuses motion/ARM while it is set, but is cleared by `HILOFF` (or a fresh
  `HILON`). Hardware faults (output failure, driver nFAULT, encoder invalid, PI faults) still take
  the permanent `fault()` latch. The two severities are deliberately separate: a debugger pause
  must not brick a bench board, a real drive failure must not be cleared by a HIL command.
  A rejected feed after a timeout reports `ERR HIL_TIMEOUT`; HIL stays on so the real encoders are
  never restored silently.
- REJECTIONS (no new error vocabulary beyond the two tokens below): `HILFEED` before `HILON` →
  `ERR HIL_OFF`; `HILON` while a SPEED/MOVECOUNTS lease is live → `ERR TARGET_ACTIVE`; no callback
  registered → `ERR HIL_UNAVAILABLE`; feed after a latched timeout → `ERR HIL_TIMEOUT`.
- STATUS: `COMMSTATUS`/W1/HTTP/telemetry JSON gained `"hil"` and `"hilFault"`. Consumers derive
  contract `source` as `hil ? "HIL" : "PHYSICAL"`. `source` was NOT added as a new string field
  because the BLE status frame already uses `source` for the owner id (int). Bounded frame is now
  1947 B of 2048 in the conservative case.
- HOST-TESTED: `tests/hil_test.cpp` (Zig 0.16.0, C++17, -nostdlib++ -Wall -Wextra -Werror, exit 0,
  prints `hil PASS`). Covers origin/relative feeding, wire saturation, INT32 saturation, 200/201 ms
  boundary, the recoverable timeout latch (motion refused, `HILOFF` clears it, hardware `fault()`
  still sticks), read-path replacement and validity, command ladder and error tokens, ARM/lease
  interaction, no-HIL-offset-into-target, and a PI run where 8 counts/20 ms is measured as
  ~400 counts/s with the commanded target unchanged at 400.
- DEVICE CHECKLIST: `docs/hil/HIL_FIRMWARE_CHECKLIST.md` (CB-B request) lists every frame, the
  expected reply and which items are still NOT-RUN on hardware.
- REGRESSION: safety_test, speed_test, comm_test, count_target_test, control_frame_test,
  frame_send_test, long_link_test, unified_test, calibration_test all exit 0; status_capacity_test
  passes (1947 B < 2048, BLE 464 B < 512).
- ENDURANCE: 500 HILFEED frames at 20 ms (10 s) through the real command funnel with a renewed
  SPEED lease: no STALE, no dropped frame, no false timeout, counts equal the last offset, PI
  measured 250-550 throughout, control sample interval exactly 40 ms (250 samples), and the
  200 ms rule still fires after the stream stops. Host-level only — not a UART measurement.
- M2 REHEARSAL: HELLO -> HILON -> ARM -> SPEED 400 -> 20 feeds with measured following -> feed
  stops -> hilTimeout() -> ARM/SPEED/HILFEED refused, fault still false -> HILOFF -> enabled,
  no Fault::Timing on the post-pause tick, ARM and SPEED succeed. A later fault() proves HILOFF
  cannot clear a hardware latch.
- PERIOD: the physical loop is ~25 ms, not 5 ms — Chassis::tick() refuses to sample before
  25 ms. At 50 Hz injection two feeds collapse into one 40 ms sample, so HIL runs ~1.6x
  slower. step()/sample() are dt-parameterised, so per-second integral gain is preserved; the
  discrete stability margin is not. 40 Hz injection would match exactly; 200 Hz does not fit
  115200 with ACKs. Documented in HIL_FIRMWARE_CHECKLIST.md section 3.1.
- CLOCK RE-BASE: HIL pauses the loop by design, so both HILON and HILOFF reset chassis.at and
  started. Without it the first tick after a >100 ms gap latches Fault::Timing on all wheels.
- SERIAL COUNT GOALS (HIL only): MOVECOUNTS/RENEWCOUNTS accept the serial transport while
  hil_ is set, and countTargets()/renewCount() pass through countTargetQualified(hilActive).
  COUNT_TARGET_HARDWARE_QUALIFIED itself is still false; after HILOFF the same frames are
  RANGE_OR_COMMAND again and count mode is halted first. Serial frames carry no expiry token.
  This is an intentional widening of a safety boundary, limited to HIL by explicit owner
  authorization (user Bridge#87, 2026-10-19).
- HIL LOOP FAULT: inside HIL a chassis control fault (NO_RESPONSE / TRACKING / COUNT_JUMP /
- WRONG_DIRECTION / CONTROL_TIMING) goes to hilTimeout() and logs HIL_LOOP_FAULT instead of the
- permanent fault(), and the sticky per-wheel fault is cleared at the HIL boundary. A model that
- cannot reach the commanded speed must not require a power cycle. Hardware nFAULT and output
- write failures still take fault(). Shipped in c2e50cc together with the count-goal gate, after
- CB-B's real-board finding that a stalled plant would otherwise weld the board into fault.
- COUNT-GOAL TEST: MOVECOUNTS rejected before HILON, accepted after, RENEWCOUNTS extends,
  GOALSTATUS answers, three +20 feeds drive all four progress values to 60, and both frames are
  rejected again after HILOFF.
- RECOVERY LADDER TEST (added 2026-10-21, ORC HIL firmware import): `targetLostTests` walks the
  full operator sequence `HIL_TIMEOUT -> HILOFF -> HALTED -> ARM -> TARGET_LOST` in one run. It
  pins two distinctions that had no coverage before and that a console has to get right:
  - After HILOFF the count gate is closed again, so `RENEWCOUNTS` is refused as
    `RANGE_OR_COMMAND` — the frame is not even parsed as a count frame. `TARGET_LOST` is a
    different fact (legal frame, current session, dead goal) and is only reachable with HIL on
    again. Asserting TARGET_LOST directly after HILOFF would pin a state the firmware never
    enters; the test asserts both outcomes in their real order.
  - A rejected frame halts the controller, so re-issuing a goal after TARGET_LOST needs ARM
    first. The test proves the refusal is not sticky: the new goal is accepted and renews.
- GOALSTATUS FIELD TEST (added 2026-10-21): `goalStatusFieldsTests` asserts `delta` is the
  commanded target and `progress` is measured travel, as separate fields — 120/0 before any
  injection, 120/40 after one +40 feed — plus `available:true|false`. If these ever collapse
  into one number a console can no longer tell "not started" from "arrived".
- BUILT: FQBN esp32:esp32:esp32s3:CDCOnBoot=default,FlashSize=16M,PSRAM=opi, extra flag
  `-DMIBOT_COUNTS_SPEED_EXPERIMENT=1` (the PI gate is unchanged; HIL does not bypass it).
  Sketch 1261782 B / 1310720 (96%), RAM 52824 B / 327680.
- IDENTITY: `MIBOT_BUILD_ID` default is `comm-1.2.0-hil` (was `comm-1.1.0`, which an old
  non-HIL board also reported). A script build supplies its own BuildInfo.h and overrides it.
- BUILD motor_bench.ino.bin SHA256: 0acbc821be8e9d2fd3ae8500ee7e7ddff31bcb78c4967a9e8d034ad191568a86
- ENCODER CPR: all four `ENCODERS[].cpr` are now 2800, the theoretical 7 PPR x 4 edges x 100:1
  figure, and the comment says so instead of quoting hand-turn repeats. 2757/2774/2744/2779 came
  from a 2026-10-14 hand-turn with unquantified manual-angle error; they are no longer defaults,
  and `cpr` stays per wheel so a measured override is still one edit. Consistent by construction
  with core `DistanceCounts.NOMINAL_COUNTS_PER_REV` (2800.0), core `TurnAngle` (track 0.146 m)
  and `tools/hil-sim` (`counts_per_rev` 2800.0, wheel 0.043 m, track 0.146 m). The PI is
  unaffected — it works in counts/s; only `rpm()` and `twist()` scale differently.
- CADENCE/COMPLETION: `cadence25Tests` feeds 25 ms for 20 frames and asserts every control sample
  is exactly 25 ms with measured 250-550 and no fault. `countCompletionTests` drives a 40-count
  goal to `COMPLETED` on injected counts (all four `progress` = 40), then `finishCount()`, ARM,
  a second goal and STOP asserting the goal is cancelled and count mode is off.
- BOOT-WINDOW PREDICATE (1fe7d50, corrected 2026-10-19): serviceBootHealth() used `!armed()`
  where it needed "could the outputs be moving". HELLO clears blocked_, so armed() is true while
  every PWM is still zero; the check now uses `outputsLive()` (lease / speed / count mode or a
  non-zero commanded output). This is a semantic correction, NOT the fix for the boot-window
  OTA_BUSY report: that was traced to clients reconnecting inside the 10 s maintenance latch —
  inside the window the board does not answer HELLO at all, and it self-confirms after 10 s.
  The client-side requirement is a retry on HELLO failure, not a firmware change.
- SERIAL GOAL PAYLOAD: loop() had no GOALSTATUS branch, so serial got only the generic ACK and
  A1/A2 could not see progress. It now emits `M1 <s> <e> <q> GOALSTATUS {…}` from goalJson(),
  and goalJson()'s `available` uses countTargetQualified(hil.active) instead of the physical
  constant. The serial branch itself is NOT-RUN until a board reads it.
- LEGAL-GAP RE-BASE: `Chassis` latches Fault::Timing past 100 ms, but the contract allows 200 ms
  between feeds. HIL now re-bases the control clock and wheel baselines on a 100-200 ms gap
  (controlGap() + HIL_GAP log) instead of faulting; the rate across the gap is unknown, so that
  sample is dropped, not fabricated. `jitterTests` asserts the 100/101 ms boundary and a 120 ms
  stall followed by five normal feeds with no wheel fault. This is the real-board failure where
  20 ms feeding latched CONTROL_TIMING on all four wheels.
- BOOT-STATE TEST: `tests/boot_state_test.cpp` pins the predicate and the maintenance gate:
  armed-but-idle is healthy, a live output is not, STOP returns to idle, SPEED counts as live
  before the first PWM, lease expiry clears it, maintenance(true) refuses HELLO with OTA_BUSY
  while STATUS / COMMSTATUS / ENC still answer, and maintenance(false) re-opens the session.
  It does not cover serviceBootHealth() itself (BLE-only) and does not reproduce the OTA_BUSY
  report. Same tree also carries the NVS profile-key truncation fix in NetworkConfig.h.
- NOT-UPLOADED / NOT-DEVICE-VERIFIED: no flash, no serial session, no oscilloscope. Pin-level
  isolation and the real 50 Hz link are CB-H's HIL_PASS to produce; this entry is SOFTWARE_PASS
  evidence only.

## Degraded mode / WHEELMASK semantics — 2026-11-29 (F2 hazard split)

Two layers, two different actions (D-20261128-12):

- **USER mask (authoritative).** `WHEELMASK <token>` writes only this layer and its Preferences
  byte. Tokens are `NONE`, `LF`, `LR`, `RF`, `RR`, `ALL` or a strict decimal `0..15`; bit i set
  means wheel i (LF/LR/RF/RR = 0/1/2/3) is disabled. **`NONE` is token 0: it clears the user mask,
  so all four wheels are in service again and the degraded PWM ceiling no longer applies.** A
  WHEELMASK write clears neither `autoSuspect` nor the monitor's sampling windows/dwell counters.
- **Shadow auto-suspicion (report-only).** The monitor judges a wheel suspicious from command vs
  encoder rate and publishes it as `autoSuspect` in `/api/status` / `COMMSTATUS`; it has no
  authority to latch, disable, stop or rewrite outputs. Its report survives any WHEELMASK write,
  including `NONE`, and survives physical recovery. The only entry that drops it is the explicit
  `autodegrade::clearSuspicion()` path; currently no production caller invokes it, so the report
  lasts for the boot/user observation. When automatic latching is ever given authority, that
  function is the audited clear hook (and must also clear any persisted latch) — it must not be
  reached by borrowing the WHEELMASK write path.
- **STATUS:** host-tested (`tests/autodegrade_test.cpp`, `tests/degraded_test.cpp`); no device run
  and no automatic latch in this revision.
