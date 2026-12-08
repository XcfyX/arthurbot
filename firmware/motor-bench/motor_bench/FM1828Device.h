#pragma once
// FM1828 on the AETHER-01 PCB's existing J15 UART header (3.3V logic).
// No motor GPIO, UART0 CH343 or native USB/JTAG resources are shared.
// Wiring note (2026-11-25, verified on the real board): the silk label says
// J15.3 = MCU TX GPIO12 -> FM1828 RX and J15.4 = MCU RX GPIO13 <- FM1828 TX,
// but on the actual AETHER-01 backplane the J15 pair is soldered REVERSED.
// With the label-order mapping UART1 received 0 frames; with the pins swapped
// in software (RX=GPIO12, TX=GPIO13) the same board/leads gave complete 100%
// sweeps. So the firmware default below is the swapped mapping, matching the
// hardware as built. Flip the two macros back to 13/12 only if the header is
// re-soldered to match the silk.
// J15.1 is 3.3V ONLY: FM1828 VCC must use a verified EXTERNAL 5V rail.
// Firmware feature is OFF by default; even an enabled build requires an
// explicit U1 LIDARSTART at runtime. STOP is never a motor command here.
#include "FM1828Preview.h"
#include <atomic>

#ifndef MIBOT_FM1828_ENABLED
#define MIBOT_FM1828_ENABLED 0
#endif
// Benchmark decision (2026-11-25): keep J15 as built and swap in firmware
// rather than re-solder. The mapping stays a compile-time switchable pair of
// macros so a re-soldered board needs only a -D override, never a code edit.
// Original silk-order values were RX=13 / TX=12 (see the wiring note above).
#ifndef MIBOT_FM1828_RX_PIN
#define MIBOT_FM1828_RX_PIN 12
#endif
#ifndef MIBOT_FM1828_TX_PIN
#define MIBOT_FM1828_TX_PIN 13
#endif
static_assert(MIBOT_FM1828_ENABLED == 0 || MIBOT_FM1828_ENABLED == 1,
    "MIBOT_FM1828_ENABLED must be 0 or 1");

// This backplane has NO other uncommitted general-purpose GPIO:
// 14/21 are wired to servo outputs, 38/47 to IMU/INA interrupt lines,
// 19/20 native USB, 43/44 CH343 UART0, 0/3/45/46 straps,
// 26..37 flash/PSRAM, 48 board LED; 1/2/4..18/39..42 motors/PCNT/I2C.
// Reserve exactly J15 so a future build flag cannot steal another output.
constexpr bool fm1828PinSafe(int pin) {
  if (pin != 12 && pin != 13) return false;
  if (reservedPin(pin) || pin == I2C_SDA_PIN || pin == I2C_SCL_PIN) return false;
  for (int i = 0; i < 4; ++i)
    if (pin == MOTORS[i].in1 || pin == MOTORS[i].in2 ||
        pin == ENCODERS[i].a || pin == ENCODERS[i].b ||
        pin == MOTORS[i].fault) return false;
  return true;
}
#if MIBOT_FM1828_ENABLED
static_assert(((MIBOT_FM1828_TX_PIN == 12 && MIBOT_FM1828_RX_PIN == 13) ||
               (MIBOT_FM1828_TX_PIN == 13 && MIBOT_FM1828_RX_PIN == 12)) &&
    MIBOT_FM1828_TX_PIN != MIBOT_FM1828_RX_PIN &&
    fm1828PinSafe(MIBOT_FM1828_TX_PIN) && fm1828PinSafe(MIBOT_FM1828_RX_PIN),
    "FM1828 AETHER-01 uses only J15 (GPIO12/13, either orientation), no overlap");
#endif

// Implemented in motor_bench.ino after the odometry/mutex declarations.
// The motor mutex is held ONLY while copying a 32-bit origin, never for UART.
static uint32_t fm1828ReadOdomOrigin();
// Same rule for the pose paired with a sweep (P0 fusion, 2026-11-28): the loop
// takes the motor mutex for one State copy and never holds it across JSON/UART.
static fm1828::TimedPose fm1828ReadTimedPose();
// Defined in CommServices.h (included later in the same translation unit); the HTTP-start
// consumption below only records its own result token into the boot event log.
static void logEvent(const char* code,int level);
static void fm1828LocalMapReset(uint32_t origin);
static void fm1828LocalMapForgetMount();
static void fm1828LocalMapTick(uint32_t origin,uint32_t now);
static void fm1828GuardInvalidate();
static void fm1828GuardSensorTick();
static fm1828::Preview fm1828Preview;
static uint32_t fm1828BoundOrigin = 0;
static bool fm1828PortReady = false;
static bool fm1828StartRequested = false;
static bool fm1828StartSent = false;
static bool fm1828StopRequiresPowerCycle = false;
static uint32_t fm1828HelloAt = 0;

// HTTP start request (step 2, 2026-11-25). The HTTP task never touches the
// live parser or UART1: it only raises this flag, and the Arduino loop — the
// ONE writer of Preview and Serial1 — consumes it inside fm1828Tick(). The
// result token is a static string, safe to hand to logEvent() and to readers.
static std::atomic<bool> fm1828HttpStartPending{false};
static std::atomic<const char*> fm1828HttpStartResult{"IDLE"};

// ---- task-safe publication --------------------------------------------------
// fm1828Preview is written ONLY by the Arduino loop (feed/reset/backlog). The
// WebSocket telemetry task and the HTTP server run elsewhere, so they must
// never read those live members: a UART chunk or a rebind can be mid-flight.
// The loop publishes a bounded snapshot once per iteration; readers copy that
// snapshot under this spinlock. 250 ms-class guarantees are unaffected: this
// lock is held for one struct copy, never across UART or JSON work.
static portMUX_TYPE fm1828StatusLock = portMUX_INITIALIZER_UNLOCKED;
static fm1828::Status fm1828StatusSnapshot;
static uint32_t fm1828StatusOrigin = 0;
// The pose paired with the most recently published sweep (P0 fusion, 2026-11-28).
// It is read in the SAME loop iteration that published the sweep, so pose.atMs is
// within one loop period of sweepAt - it is not the HTTP request time. The USB U1
// LIDAR path reports this same value, so HTTP and USB keep one document shape.
static fm1828::TimedPose fm1828SweepPose;
static uint32_t fm1828SweepPoseRev = 0;

static void fm1828PublishStatus() {
  fm1828::Status s = fm1828Preview.snapshot(
      millis(), fm1828StartRequested, MIBOT_FM1828_ENABLED != 0);
  if (s.revolutions != fm1828SweepPoseRev) {
    fm1828SweepPoseRev = s.revolutions; // a newly accepted sweep: pair it now
    fm1828SweepPose = fm1828ReadTimedPose();
  }
  s.pose = fm1828SweepPose;
  portENTER_CRITICAL(&fm1828StatusLock);
  fm1828StatusSnapshot = s;
  fm1828StatusOrigin = fm1828BoundOrigin;
  portEXIT_CRITICAL(&fm1828StatusLock);
}

static fm1828::Status fm1828CopyStatus(uint32_t* origin = nullptr) {
  portENTER_CRITICAL(&fm1828StatusLock);
  const fm1828::Status s = fm1828StatusSnapshot;
  const uint32_t originId = fm1828StatusOrigin;
  portEXIT_CRITICAL(&fm1828StatusLock);
  if (origin) *origin = originId;
  return s;
}

// All Preview writes happen on the Arduino loop (same as U1 LIDAR).
// On a new origin, discard BOTH the frozen sweep and any partial frame,
// and drop buffered UART bytes which may have been received pre-reset.
static void fm1828BindOrigin(uint32_t origin) {
  if (!origin || origin == fm1828BoundOrigin) return;
  fm1828Preview = fm1828::Preview{};
  fm1828BoundOrigin = origin;
  fm1828LocalMapReset(origin);
#if MIBOT_FM1828_ENABLED
  if (fm1828PortReady)
    while (Serial1.available() > 0) Serial1.read();
#endif
}

static void fm1828Setup() {
#if MIBOT_FM1828_ENABLED
  Serial1.setRxBufferSize(4096);
  Serial1.begin(fm1828::kBaud, SERIAL_8N1,
                MIBOT_FM1828_RX_PIN, MIBOT_FM1828_TX_PIN);
  fm1828PortReady = true;
  // Runtime gate starts CLOSED after every ESP boot.
  // No '$' or startlds$ is transmitted until a deliberate U1 command.
#endif
}

// Non-motion diagnostic request from the user's Mi9 USB panel only.
static uint32_t fm1828LastPassiveRxAt = 0;

static bool fm1828AlreadyStreamingNow() {
#if MIBOT_FM1828_ENABLED
  if (Serial1.available() > 0) {
    fm1828LastPassiveRxAt = millis();
    return true;
  }
  return fm1828LastPassiveRxAt != 0 &&
         uint32_t(millis() - fm1828LastPassiveRxAt) < 1500;
#else
  return false;
#endif
}

static bool fm1828RequestStart(const char*& reason) {
#if MIBOT_FM1828_ENABLED
  if (!fm1828PortReady) { reason = "LIDAR_UART_UNAVAILABLE"; return false; }
  if (fm1828StopRequiresPowerCycle) {
    reason = "LIDAR_POWER_CYCLE_REQUIRED"; return false;
  }
  if (fm1828StartRequested) { reason = "LIDAR_ALREADY_STARTED"; return true; }
  const bool alreadyStreaming = fm1828AlreadyStreamingNow();
  fm1828Preview = fm1828::Preview{};
  fm1828BoundOrigin = 0; // bind at next tick, after the USB request
  // A start resets evidence only. The measured mount survives: F4 showed that clearing it here
  // forced a USB LMAPCFG after every start and left the Wi-Fi map route without geometry.
  fm1828LocalMapReset(0);
  fm1828StartRequested = true;
  if (alreadyStreaming) {
    // Lidar is already physically spinning (e.g. ESP rebooted while 5V rail stayed on).
    // NEVER send "$" or "startlds$" while streaming, as FM1828 stops spinning on mid-stream handshake.
    fm1828StartSent = true;
    reason = "LIDAR_ATTACHED_LIVE_STREAM";
    return true;
  }
  fm1828StartSent = false;
  Serial1.print("$");
  fm1828HelloAt = millis();
  reason = "LIDAR_START_QUEUED";
  return true;
#else
  reason = "LIDAR_DISABLED_AT_BUILD";
  return false;
#endif
}

// Started-but-stalled recovery (2026-11-25). Evidence: a "$"+startlds$ handshake sent while the
// module is still streaming makes it stop after ~108 frames (observed 18:47, reproduced 20:2x
// after a flash reset); the same handshake sent while the module is truly stopped revives it
// (19:05, 12+ min of clean scanning). So a re-handshake is allowed ONLY when frames have really
// stopped, and it never touches stoplds$: no HTTP/USB surface can reach the power-cycle latch.
static bool fm1828RequestRestart(const char*& reason) {
#if MIBOT_FM1828_ENABLED
  if (!fm1828PortReady) { reason = "LIDAR_UART_UNAVAILABLE"; return false; }
  if (fm1828StopRequiresPowerCycle) { reason = "LIDAR_POWER_CYCLE_REQUIRED"; return false; }
  if (!fm1828StartRequested) return fm1828RequestStart(reason);
  fm1828::Status s = fm1828Preview.snapshot(millis(), true, true);
  if ((s.validFrames && uint32_t(millis() - s.lastFrameAt) < fm1828::kFreshMs) ||
      fm1828AlreadyStreamingNow()) {
    fm1828StartSent = true;
    reason = "LIDAR_FRAMES_ACTIVE_REFUSED_RESTART"; return false;
  }
  fm1828Preview = fm1828::Preview{};
  fm1828BoundOrigin = 0; // bind at next tick, after the USB request
  // Restart resets evidence only; the persisted mount is not a property of one sensor session.
  fm1828LocalMapReset(0);
  fm1828StartSent = false;
  fm1828HelloAt = millis();
  Serial1.print("$");
  reason = "LIDAR_RESTART_QUEUED";
  return true;
#else
  reason = "LIDAR_DISABLED_AT_BUILD";
  return false;
#endif
}

// Do not couple laser runtime operation to the motor STOP.
// Some FM1828 revisions only restart after cycling their 5V rail.
static bool fm1828RequestStop(const char*& reason) {
#if MIBOT_FM1828_ENABLED
  if (!fm1828PortReady) { reason = "LIDAR_UART_UNAVAILABLE"; return false; }
  if (!fm1828StartRequested) { reason = "LIDAR_ALREADY_STOPPED"; return true; }
  Serial1.print("stoplds$");
  fm1828StartRequested = false;
  fm1828StartSent = false;
  fm1828StopRequiresPowerCycle = true;
  fm1828Preview = fm1828::Preview{};
  fm1828BoundOrigin = 0;
  // Stop resets evidence only. The mount is persisted installation geometry, not sensor runtime
  // state, and a stop must not cost the operator another USB calibration round.
  fm1828LocalMapReset(0);
  reason = "LIDAR_STOP_SENT_POWER_CYCLE_TO_RESTART";
  return true;
#else
  reason = "LIDAR_DISABLED_AT_BUILD";
  return false;
#endif
}

static void fm1828Tick() {
#if MIBOT_FM1828_ENABLED
  // Consume a queued HTTP start on the loop task (the only Preview/Serial1 writer).
  // A request that arrives while the session is already started is a restart: only the
  // stopped-frame state gets a re-handshake (see fm1828RequestRestart above).
  if (fm1828HttpStartPending.exchange(false)) {
    const char* reason = nullptr;
    const bool restart = fm1828StartRequested;
    const bool ok = restart ? fm1828RequestRestart(reason) : fm1828RequestStart(reason);
    fm1828HttpStartResult.store(ok ? (reason ? reason : (restart ? "LIDAR_RESTART_QUEUED"
                                                               : "LIDAR_START_QUEUED"))
                                   : (reason ? reason : "LIDAR_REFUSED"));
    logEvent(ok ? (restart ? "LIDAR_HTTP_RESTART_OK" : "LIDAR_HTTP_START_OK")
                : (restart ? "LIDAR_HTTP_RESTART_REFUSED" : "LIDAR_HTTP_START_REFUSED"),2);
  }
  if (!fm1828PortReady) return;
  if (!fm1828StartRequested) {
    // Passively detect an already-spinning FM1828 (e.g. after ESP reboot while 5V stayed on)
    // and drain RX so UART1 does not overflow; fm1828RequestStart() will attach without
    // sending "$" / "startlds$" (which would otherwise stop the spinning lidar).
    unsigned drained = 0;
    while (drained < 256 && Serial1.available()) {
      Serial1.read();
      ++drained;
    }
    if (drained > 0) fm1828LastPassiveRxAt = millis();
    return;
  }
  const uint32_t originBefore = fm1828ReadOdomOrigin();
  if (!originBefore) return;
  fm1828BindOrigin(originBefore);
  if (!fm1828StartSent &&
      uint32_t(millis() - fm1828HelloAt) >= 2000) {
    Serial1.print("startlds$");
    fm1828StartSent = true;
  }
  // Budgeted on the Arduino loop, never on the motor watchdog task or
  // within the motor mutex. This UART is separate from USB UART0.
  unsigned consumed = 0;
  while (consumed < 384 && Serial1.available()) {
    const int value = Serial1.read();
    if (value >= 0) {
      fm1828Preview.feed(uint8_t(value), millis());
      ++consumed;
    } else break;
  }
  const int pending = Serial1.available();
  fm1828Preview.noteUartBacklog(pending > 0 ? unsigned(pending) : 0,
      consumed == 384 && pending > 0);
  // A Wi-Fi reset/calibration may run on another FreeRTOS task while we
  // parse this bounded UART chunk. The second read invalidates the whole
  // chunk rather than attributing crossing packets to the new origin.
  const uint32_t originAfter = fm1828ReadOdomOrigin();
  if (originAfter != originBefore) fm1828BindOrigin(originAfter);
  // Independent map update occurs only after complete revolution is accepted.
  // No map ray cast inside the 100Hz motor watchdog or under its mutex.
  fm1828LocalMapTick(originAfter, millis());
#endif
}
// USB-only (loop task): binds the observation epoch and may reset the local
// map, which is why the HTTP path must use fm1828LidarJson instead.
static bool fm1828Json(char* out, size_t cap, uint32_t boot) {
  const uint32_t originBefore = fm1828ReadOdomOrigin();
  if (!originBefore) return false;
  fm1828BindOrigin(originBefore);
  bool fits = fm1828Preview.json(out, cap, boot, millis(),
      fm1828StartRequested, originBefore, MIBOT_FM1828_ENABLED != 0,
      &fm1828SweepPose);
  const uint32_t originAfter = fm1828ReadOdomOrigin();
  if (originAfter != originBefore) {
    fm1828BindOrigin(originAfter);
    // Do not return even a valid old-origin frame after a concurrent reset.
    fits = fm1828Preview.json(out, cap, boot, millis(),
        fm1828StartRequested, originAfter, MIBOT_FM1828_ENABLED != 0,
        &fm1828SweepPose);
  }
  return fits;
}

// Read-only views for the HTTP server and the telemetry task. Neither binds an
// origin nor resets the local map: those side effects belong to the loop-owned
// fm1828Json (USB U1 LIDAR) path above. A refused start is NOT masked here -
// the document carries enabled/started/health and the real reason token.
static bool fm1828LidarJson(char* out, size_t cap, uint32_t boot) {
  uint32_t origin = 0;
  const fm1828::Status s = fm1828CopyStatus(&origin);
  return fm1828::statusJson(out, cap, boot, millis(), s, origin);
}

static bool fm1828LidarSummaryJson(char* out, size_t cap) {
  const fm1828::Status s = fm1828CopyStatus();
  return fm1828::summaryJson(out, cap, millis(), s);
}
