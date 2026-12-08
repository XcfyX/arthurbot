#pragma once
// B4-06: wrap-aware encoder deltas.
//
// The PCNT driver accumulates overflows, but a unit that is restarted, a 16-bit counter read at
// its boundary, or a HIL/simulated source can still deliver a value that looks like a 65 536-count
// jump. The odometry estimator used an exact int64 difference, so such a wrap was treated as a
// discontinuity (fault/jump) instead of the small real delta it was. This helper normalises a
// single 16-bit wrap only when the normalised delta is itself plausible for the sample interval;
// anything else is returned unchanged, so a genuine restart or a noisy read still fails the jump
// check and is never integrated.
#include <stdint.h>

namespace countwrap {
static constexpr int64_t kModulus = 65536;
static constexpr int64_t kHalf = 32768;
inline int64_t unwrap16(int32_t now, int32_t previous, int64_t maxAbs) {
  const int64_t d = int64_t(now) - int64_t(previous);
  if (d > kHalf) {
    const int64_t alt = d - kModulus;
    if ((alt < 0 ? -alt : alt) <= maxAbs && (alt < 0 ? -alt : alt) < d) return alt;
  } else if (d < -kHalf) {
    const int64_t alt = d + kModulus;
    const int64_t absAlt = alt < 0 ? -alt : alt;
    if (absAlt <= maxAbs && absAlt < -d) return alt;
  }
  return d;
}
}  // namespace countwrap
