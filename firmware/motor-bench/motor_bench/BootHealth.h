#pragma once
// Boot-health heap policy. Pure C++ (no Arduino/FreeRTOS) so the host test can pin the exact
// boundary the firmware applies.
//
// WHY THE OLD 30000-BIT THRESHOLD WAS WRONG
// -----------------------------------------
// `ESP.getFreeHeap()` is NOT the whole free heap on this build. Arduino-ESP32 3.3.12
// (cores/esp32/Esp.cpp:164-166) implements it as
//   heap_caps_get_free_size(MALLOC_CAP_INTERNAL)
// i.e. INTERNAL SRAM ONLY. The device is built with PSRAM=opi (scripts/build-firmware.ps1 FQBN),
// and `esp_get_free_heap_size()` (used by /api/diag) counts the PSRAM arena too, which is why diag
// reports ~5.12 MB while /api/status reports ~12.5 kB. Both numbers are real; they answer different
// questions.
//
// MEASURED BASELINE (evidence, not a guess)
// -----------------------------------------
// docs/evidence/20261127-jog-tier1/: a healthy idle boot of `esp-final-ee0b9ecc03a9-x98838d`
// reported `heap` = 12,540 in /api/status, armed=false, all PWM 0, fault=false, uptime ~17.8 h.
// That build's manifest (docs/evidence/20261126-ee0b9ecc-flash/) records
// `extraFlags=-DMIBOT_NAV_HTTP_ENABLED=1`, so the NAV worker and its buffers are already in that
// number; FM1828 was OFF. On that build the 30,000 threshold never became true, so
// controller.maintenance(false) never ran and every finite target was refused with OTA_BUSY. That
// is a threshold/measurement mismatch, not a heap leak: 12,540 is the normal internal-SRAM
// operating point of this firmware with Wi-Fi (AP+STA), NimBLE and the HTTP task stacks resident.
//
// FLOOR CHOICE
// ------------
// 5,000 B. Enabling FM1828 on the formal build adds one provable internal-SRAM consumer that the
// measured build did not have: `Serial1.setRxBufferSize(4096)` in FM1828Device.h (the UART driver
// ring buffer must be internal RAM for the ISR). Expected flags-on baseline is therefore roughly
// 12,540 - 4,096 ~ 8.4 kB, and 5,000 B keeps ~3.4 kB (~40%) of transient headroom under it for a
// BLE peer / one HTTP request without making the gate depend on a lucky sample.
// 5,000 B is also above CONFIG_SPIRAM_MALLOC_ALWAYSINTERNAL=4096 (esp32s3-libs 3.3.12
// sdkconfig:2126): allocations of that size are forced to internal SRAM, so the floor still admits
// one full-size always-internal allocation even in the worst accepted case.
//
// IMPORTANT SCOPE: this is a floor for "the boot can leave maintenance", not a promise that OTA,
// a large upload or a future feature fits. Those still fail closed on their own checks.
//
// Re-measure and adjust from the /api/status `heap` + `bh` fields after any build whose internal
// SRAM occupancy changes (notably a new task stack or a new static buffer). Do not raise this
// number back to a PSRAM-inclusive figure: that would reintroduce the 2026-11-27 deadlock.
#include <stdint.h>
#include "Safety.h"

namespace boothealth {
// Measured internal free heap of the deployed build (2026-11-27, see header comment).
static constexpr uint32_t kMeasuredInternalFreeHeapBytes = 12540;
// Allocations of this size or less are forced to internal SRAM
// (CONFIG_SPIRAM_MALLOC_ALWAYSINTERNAL=4096 on esp32s3-libs 3.3.12).
static constexpr uint32_t kInternalAlwaysAllocReserveBytes = 4096;
// Operational floor: expected flags-on baseline minus ~40% transient margin, still above the
// always-internal allocation size.
static constexpr uint32_t kMinInternalFreeHeapBytes = 5000;
static_assert(kMinInternalFreeHeapBytes < kMeasuredInternalFreeHeapBytes,
              "floor must stay below the measured healthy baseline");
static_assert(kMinInternalFreeHeapBytes > kInternalAlwaysAllocReserveBytes,
              "floor must stay above the always-internal allocation reserve");

constexpr bool heapSufficient(uint32_t freeInternalHeapBytes) {
  return freeInternalHeapBytes >= kMinInternalFreeHeapBytes;
}

// Reason tokens exposed by /api/status as `bh` (boot health). "OK" means the latch was cleared
// (or the check has not needed to run since); every other token names the first failing
// fail-closed condition, so an OTA_BUSY no longer has to be diagnosed by guessing.
static constexpr const char* kReasonOk = "OK";
static constexpr const char* kReasonWait = "BOOT_WAIT";
static constexpr const char* kReasonFaulted = "FAULTED";
static constexpr const char* kReasonOutputsLive = "OUTPUTS_LIVE";
static constexpr const char* kReasonOutputNotZero = "OUTPUT_NOT_ZERO";
static constexpr const char* kReasonWatchdog = "WATCHDOG_STALE";
static constexpr const char* kReasonWeb = "WEB_NOT_READY";
static constexpr const char* kReasonOtaWeb = "OTA_WEB_NOT_READY";
static constexpr const char* kReasonBleReady = "BLE_NOT_READY";
static constexpr const char* kReasonBleStarted = "BLE_NOT_STARTED";
static constexpr const char* kReasonLowHeap = "LOW_HEAP";
}  // namespace boothealth

// The controller-state half of serviceBootHealth()'s health predicate (BleRemote.h).
//
// This exists as a named function instead of an inline expression inside the BLE service so the
// host test can call the exact predicate the boot path uses. The predicate is "could the outputs be
// moving", not "is a session armed": HELLO clears blocked_ and makes armed() true while every PWM is
// still zero, so armed() is the wrong question here (2026-10-19 semantic correction).
namespace motorbench {

// `outputs` is the same four-entry `previous[]` snapshot serviceBootHealth() checks.
inline bool bootHealthControllerHealthy(const Controller& controller, const int outputs[4]) {
  bool healthy = !controller.faulted() && !controller.outputsLive();
  for (int i = 0; i < 4; ++i) healthy = healthy && outputs[i] == 0;
  return healthy;
}

}  // namespace motorbench
