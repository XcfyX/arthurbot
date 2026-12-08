#pragma once
// B4c-09: controlled stop on a sustained power drop.
//
// The sensor contract deliberately keeps every reading advisory: a single low sample must not stop
// the car. What was missing was the *other* half of that rule - a confirmed, sustained collapse of
// the pack while the wheels are powered has no stopping path at all. This guard adds exactly that
// path and nothing else:
//   * it needs a valid bus-voltage reading (NaN / invalid resets its window);
//   * the low condition must hold continuously for holdMs;
//   * it trips ONCE; it re-arms only after the voltage has stayed above releaseV for recoverMs;
//   * the caller turns a trip into the existing STOP path (Controller::externalStop), never into a
//     latch and never into an automatic resume.
//
// The voltage numbers come from Config.h (BATTERY_MIN_V is an advisory threshold, not a measured
// pack cut-off). They are therefore marked TBD in the delivery notes; this file does not invent a
// new cell count or a new "safe" voltage.
//
// Free of Arduino/FreeRTOS so the host test can drive the same state machine.
#include <stdint.h>
#include <math.h>

namespace powerguard {
struct Limits {
  float minV = 6.0f;        // TBD: copied from BATTERY_MIN_V, not a pack measurement
  float releaseV = 6.3f;    // TBD: hysteresis, not a measured recovery point
  uint32_t holdMs = 1000;   // a dip shorter than this is not a power collapse
  uint32_t recoverMs = 500; // re-arm only after a stable recovery
};

class Guard {
 public:
  explicit Guard(Limits limits = Limits{}) : lim_(limits) { if (!(lim_.releaseV > lim_.minV)) lim_.releaseV = lim_.minV; }
  // Returns true exactly on the transition that should stop motion. `nowMs` is monotonic millis().
  bool update(bool valid, float busV, uint32_t nowMs) {
    if (!valid || !isfinite(busV)) {
      lowSince_ = 0;
      highSince_ = 0;
      return false;
    }
    if (busV < lim_.minV) {
      highSince_ = 0;
      if (!lowSince_) lowSince_ = nowMs ? nowMs : 1;
      if (!armed_) return false;
      if (uint32_t(nowMs - lowSince_) >= lim_.holdMs) {
        armed_ = false;
        lowSince_ = 0;
        return true;
      }
      return false;
    }
    lowSince_ = 0;
    if (busV >= lim_.releaseV) {
      if (!highSince_) highSince_ = nowMs ? nowMs : 1;
      if (!armed_ && uint32_t(nowMs - highSince_) >= lim_.recoverMs) {
        armed_ = true;
        highSince_ = 0;
      }
    } else {
      highSince_ = 0;
    }
    return false;
  }
  bool armed() const { return armed_; }
  uint32_t lowSinceMs() const { return lowSince_; }

 private:
  Limits lim_{};
  bool armed_ = true;
  uint32_t lowSince_ = 0, highSince_ = 0;
};
}  // namespace powerguard
