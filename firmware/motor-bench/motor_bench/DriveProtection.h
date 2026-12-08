#pragma once
// Output-gate protections that are pure logic so the host tests can pin them.
//
// B4-08 (pack-voltage compensation) and B4-09 (thermal derating) are POLICY numbers, not measured
// chassis tuning. The nominal voltage is the documented 3S LiPo pack (docs/HARDWARE.md: 3S,
// 11.1 V nominal, 3000 mAh, ~9..12.6 V); the boost ceiling and the two thermal thresholds are
// first-pass values and are listed as "to be calibrated on the real car" in the result report.
#include <stdint.h>
#include <math.h>

namespace powercomp {
// A low pack voltage sags the same duty into less wheel speed. Restoring the commanded speed by
// Vnom/Vbus is a gain on the PWM request, not a new ceiling: the caller still clamps to PWM_CEILING
// (and the degraded/thermal ceiling) after this multiplier, so a collapsed pack can never ask for
// more duty than the board is allowed to deliver.
static constexpr float kNominalV = 11.1f;   // documented 3S nominal, not a live measurement
static constexpr float kMaxBoost = 1.25f;   // +25% duty at ~8.9 V; conservative first pass
inline float factor(bool fresh, float busV) {
  if (!fresh || !isfinite(busV) || busV <= 0.1f) return 1.0f;
  float f = kNominalV / busV;
  if (f < 1.0f) f = 1.0f;        // never reduce duty on a healthy/high pack
  if (f > kMaxBoost) f = kMaxBoost;
  return f;
}
}  // namespace powercomp

namespace thermal {
// No motor or H-bridge thermistor is fitted. The MPU6050 die temperature is the only temperature
// the board reports: it is a coarse board-temperature proxy, not a winding measurement, so both
// thresholds below are unvalidated and must be replaced after a real thermal run.
static constexpr float kWarnC = 65.0f;       // derate above this
static constexpr float kStopC = 80.0f;       // latch a clearable stop above this
static constexpr int kWarnPwmCeiling = 150;  // of the 255 manual ceiling
inline int pwmCeiling(float tempC, int normalCeiling) {
  if (!isfinite(tempC)) return normalCeiling;
  if (tempC >= kStopC) return 0;
  if (tempC >= kWarnC) return (kWarnPwmCeiling < normalCeiling) ? kWarnPwmCeiling : normalCeiling;
  return normalCeiling;
}
inline bool stopRequired(float tempC) { return isfinite(tempC) && tempC >= kStopC; }
}  // namespace thermal
