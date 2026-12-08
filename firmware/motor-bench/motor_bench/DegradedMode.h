#pragma once
#include <stdint.h>
#include <string.h>

// Degraded (wheel-disabled) motion mode.
//
// A single wheel can be electrically dead, mechanically seized or simply unplugged. Running the
// remaining three (or two) is a legitimate bench mode as long as the disabled wheel is held at
// zero output everywhere and excluded from every check that would otherwise stop the car.
//
// Bit i of the mask set means wheel i is disabled. Wheel order is the firmware's fixed
// LF, LR, RF, RR = 0,1,2,3. This header is deliberately free of Arduino/Preferences so the host
// tests compile it unchanged; the firmware installs Preferences-backed persistence through the
// callbacks at the bottom, exactly like MotionParams.h.
//
// 2026-11-28, owner ruling (two layers):
//   * this USER mask is the first layer and the only one with authority. The operator selects the
//     bad wheel (WHEELMASK) and the car runs on the rest. No detection, no threshold involved.
//   * automatic detection is the second layer and runs in SHADOW MODE only (AutoDegrade.h): it may
//     report a suspicion, never write this mask, latch a wheel or stop the car.
//
// WHEELMASK semantics (2026-11-29, F2 hazard split):
//   * a WHEELMASK write changes and persists ONLY this USER mask. It does not clear the shadow
//     suspicion (autodegrade::Monitor::why[]) and does not reset the shadow sampler's windows or
//     dwell counters. Selecting which wheels are in service is not a fault-clear action.
//   * NONE is token 0: the user mask becomes 0, so all four wheels are in service again and the
//     degraded PWM ceiling no longer applies. It changes nothing in the shadow layer; the
//     auto-suspicion report survives NONE exactly as it survives any other user token.
//   * the shadow layer's own clear path is autodegrade::clearSuspicion(). It is the single
//     audited entry for dropping a suspicion (and, later, any latched verdict); nothing calls it
//     from the WHEELMASK path, and shadow mode still reports without latching.

namespace degraded {

inline constexpr unsigned kAllMask = 0xFu;
inline constexpr const char* kWheelNames[4] = {"LF", "LR", "RF", "RR"};

inline unsigned sanitize(unsigned mask) { return mask & kAllMask; }
inline bool wheelDisabled(unsigned mask, int wheel) {
  return wheel >= 0 && wheel < 4 && ((sanitize(mask) >> wheel) & 1u) != 0u;
}
inline bool allDisabled(unsigned mask) { return sanitize(mask) == kAllMask; }

// Every output path funnels through here: a disabled wheel is always zero.
inline int clampWheelOutput(unsigned mask, int wheel, int pwm) {
  return wheelDisabled(mask, wheel) ? 0 : pwm;
}

// Degraded driving is slower by policy: the remaining wheels carry the whole car, and the cause of
// a dead/seized neighbour is unknown. 120 of the 255/200 manual ceiling is the figure the App used
// (DEGRADED_PWM_LIMIT, branch 73fa3bc4); the firmware applies it at the last output gate so an
// older or different client cannot exceed it. Closed-loop PWM is capped by the same gate.
inline constexpr int kDegradedPwmCeiling = 120;
inline int pwmCeiling(unsigned mask, int normalCeiling) {
  return sanitize(mask) ? (kDegradedPwmCeiling < normalCeiling ? kDegradedPwmCeiling : normalCeiling)
                        : normalCeiling;
}
inline int clampPwm(int pwm, int ceiling) {
  if (pwm > ceiling) return ceiling;
  if (pwm < -ceiling) return -ceiling;
  return pwm;
}

// Token grammar matching the command line verbs: NONE, LF, LR, RF, RR, ALL, or a decimal mask
// 0..15. A single token, because bench frames are space-delimited. NONE == decimal 0: all four
// wheels in service. No token ever touches the shadow auto-suspicion report.
inline bool parseToken(const char* token, unsigned& mask) {
  if (!token || !*token) return false;
  if (!strcmp(token, "NONE")) { mask = 0; return true; }
  if (!strcmp(token, "ALL")) { mask = kAllMask; return true; }
  for (int i = 0; i < 4; ++i) {
    if (!strcmp(token, kWheelNames[i])) { mask = 1u << i; return true; }
  }
  // Strict decimal 0..15: digits only, no sign, no whitespace, no overflow.
  unsigned value = 0;
  for (const char* p = token; *p; ++p) {
    if (*p < '0' || *p > '9') return false;
    value = value * 10 + unsigned(*p - '0');
    if (value > kAllMask) return false;
  }
  mask = value;
  return true;
}

// Human-readable single-wheel name for a one-bit mask; "MASK" for combinations.
inline const char* tokenName(unsigned mask) {
  switch (sanitize(mask)) {
    case 0: return "NONE";
    case 1: return "LF";
    case 2: return "LR";
    case 4: return "RF";
    case 8: return "RR";
    case 15: return "ALL";
    default: return "MASK";
  }
}

// Persistence callbacks. The firmware installs Preferences-backed implementations; a host test
// installs an in-memory one and thereby exercises the same save/load path.
using Store = bool (*)(unsigned mask);
using Load = bool (*)(unsigned& mask);
static Store g_store = nullptr;
static Load g_load = nullptr;
static unsigned g_mask = 0;
static bool g_loaded = false;

inline void installStore(Store store, Load load) { g_store = store; g_load = load; }

inline void load() {
  unsigned mask = 0;
  if (g_load && g_load(mask)) g_mask = sanitize(mask);
  else g_mask = 0;
  g_loaded = true;
}
inline bool save(unsigned mask) {
  // USER layer only: persist and publish this mask. Deliberately no shadow/latch side effect - a
  // WHEELMASK write must never clear autodegrade's evidence or reset its sampler (see header).
  if (!g_store) return false;
  const unsigned next = sanitize(mask);
  if (!g_store(next)) return false;
  g_mask = next;
  g_loaded = true;
  return true;
}
inline unsigned mask() { if (!g_loaded) load(); return g_mask; }
inline void resetForTest() { g_mask = 0; g_loaded = true; }

} // namespace degraded
