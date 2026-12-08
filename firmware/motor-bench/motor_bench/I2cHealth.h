#pragma once
// B4-16: I2C bus recovery policy.
//
// The sensor task is the only Wire user, so a stuck transaction costs the sensor feed and never the
// motor path. What was missing is a bounded recovery: a slave that holds SDA/SCL low, or a driver
// that stopped acknowledging after a glitch, stayed dead until the next reboot. This header holds
// the decision only; the sketch owns the pin-level recovery (nine clocks + STOP + Wire.begin()).
#include <stdint.h>

namespace i2chealth {
static constexpr unsigned kFailuresBeforeRecovery = 5;  // one failed 200 Hz frame is not a hang
static constexpr uint32_t kCooldownMs = 5000;           // at most one reset per 5 s
struct Policy {
  unsigned consecutive = 0;
  unsigned recoveries = 0;
  uint32_t lastRecoveryMs = 0;
  bool armed = false;
  void ok() { consecutive = 0; }
  // Returns true exactly once per recovery, after kFailuresBeforeRecovery consecutive failures and
  // only when the cooldown has elapsed. A successful transaction clears the failure streak.
  bool failed(uint32_t nowMs) {
    if (consecutive < kFailuresBeforeRecovery) ++consecutive;
    if (consecutive < kFailuresBeforeRecovery) return false;
    if (armed && uint32_t(nowMs - lastRecoveryMs) < kCooldownMs) return false;
    armed = true; lastRecoveryMs = nowMs; consecutive = 0; ++recoveries;
    return true;
  }
};
}  // namespace i2chealth
