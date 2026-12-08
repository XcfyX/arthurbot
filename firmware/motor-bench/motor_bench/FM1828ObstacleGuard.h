#pragma once
// ESP-only veto policy. No I/O, Arduino, BLE, navigation, motor owner or
// actuator dependencies. This cannot produce a movement command.
// One coherent 90-sector FM1828 revolution, not the accumulated ODOM grid,
// is the sole source of short-range obstacle evidence.
#include <stdint.h>
#include <math.h>

namespace fm1828guard {
// The guard only authorises "slow, supervised" motion. Above this magnitude it refuses the frame
// AND latches a stop. 140 PWM matches the 2026-10-27 calibrated steering-differential ceiling
// (maxDiffPwm=140); the old 80 was a provisional value that made manual driving (output ceiling 255)
// effectively a "touch it and it locks" experience because the car could barely move under it.
static constexpr int kLowPwmCap = 140;
// P6 (owner review 2026-11-25): measured sweep rate ~5 Hz (30 revs / 30 s, 303 revs / 60 s,
// fresh-frame age normally <= 8 ms). 900 ms tolerated ~4.5 blind revolutions; 600 ms keeps a
// ~3-revolution blind window and still covers one full sweep plus UART jitter.
static constexpr uint32_t kMaxScanAgeMs = 600;
static constexpr uint16_t kFrontStopMm = 600;
static constexpr uint16_t kRearStopMm = 500;
static constexpr uint16_t kPivotStopMm = 450;
static constexpr uint8_t kMinFrontValid = 16; // ~26 sectors in front +/-52 deg
static constexpr uint8_t kMinRearValid = 16;
static constexpr uint8_t kMinAllValid = 55;
static constexpr uint16_t kNoHit = UINT16_MAX;

struct SweepEvidence {
  bool coherent = false;
  uint32_t originId = 0;
  uint32_t revolution = 0;
  uint32_t capturedAtMs = 0;
  uint16_t closestFrontMm = kNoHit;
  uint16_t closestRearMm = kNoHit;
  uint16_t closestAnyMm = kNoHit;
  // L2 candidate clearance is purely an observed horizontal laser side arc;
  // it does not imply traversable floor or a collision-free swept robot body.
  uint16_t closestLeftMm = kNoHit;
  uint16_t closestRightMm = kNoHit;
  uint8_t leftValid = 0;
  uint8_t rightValid = 0;
  uint8_t frontValid = 0;
  uint8_t rearValid = 0;
  uint8_t allValid = 0;
};

enum class Reason : uint8_t {
  Off, Idle, Clear, PwmOverCap, OriginMismatch, ScanStale,
  UnseenFront, UnseenRear, UnseenPivot,
  BlockedFront, BlockedRear, BlockedPivot,
};
static const char* name(Reason reason) {
  switch (reason) {
    case Reason::Off: return "OFF";
    case Reason::Idle: return "IDLE";
    case Reason::Clear: return "CLEAR";
    case Reason::PwmOverCap: return "PWM_ABOVE_CAP";
    case Reason::OriginMismatch: return "ODOM_ORIGIN_MISMATCH";
    case Reason::ScanStale: return "LASER_SCAN_STALE";
    case Reason::UnseenFront: return "FRONT_NOT_OBSERVED";
    case Reason::UnseenRear: return "REAR_NOT_OBSERVED";
    case Reason::UnseenPivot: return "PIVOT_NOT_OBSERVED";
    case Reason::BlockedFront: return "FRONT_OBSTACLE";
    case Reason::BlockedRear: return "REAR_OBSTACLE";
    case Reason::BlockedPivot: return "PIVOT_OBSTACLE";
  }
  return "UNKNOWN";
}
static bool cuts(Reason r) {
  return r != Reason::Off && r != Reason::Idle && r != Reason::Clear;
}
static int absolute(int a) { return a < 0 ? -a : a; }
static float normalized(float degrees) {
  while (degrees > 180.0f) degrees -= 360.0f;
  while (degrees <= -180.0f) degrees += 360.0f;
  return degrees;
}

/** Receives the 90 existing decimated ranges, not all 1440 sensor rays.
 * 0 and >=32000mm mean invalid; invalid != infinite clearance.
 * Sign and yaw MUST be user-measured, never guessed from sensor model.
 */
static SweepEvidence analyze(const uint16_t distanceMm[90],
                             uint32_t originId, uint32_t revolution,
                             uint32_t capturedAtMs,
                             float measuredYawDeg, int measuredSign) {
  SweepEvidence s{};
  if (!distanceMm || originId == 0 || revolution == 0 ||
      !isfinite(measuredYawDeg) || measuredYawDeg < -180.0f ||
      measuredYawDeg > 180.0f ||
      (measuredSign != -1 && measuredSign != 1)) return s;
  s.originId=originId;
  s.revolution=revolution;
  s.capturedAtMs=capturedAtMs;
  s.coherent=true; // caller only supplies an accepted frozen revolution
  for (unsigned i=0;i<90;++i) {
    const uint16_t mm=distanceMm[i];
    if (mm == 0 || mm >= 32000) continue;
    if (s.allValid < 90) ++s.allValid;
    if (mm < s.closestAnyMm) s.closestAnyMm=mm;
    const float angle=normalized(measuredYawDeg +
        float(measuredSign)*float(i*4+2));
    if (angle>=45.0f && angle<=115.0f) {
      ++s.leftValid;
      if (mm < s.closestLeftMm) s.closestLeftMm=mm;
    }
    if (angle<=-45.0f && angle>=-115.0f) {
      ++s.rightValid;
      if (mm < s.closestRightMm) s.closestRightMm=mm;
    }
    if (fabsf(angle) <= 52.0f) {
      ++s.frontValid;
      if (mm < s.closestFrontMm) s.closestFrontMm=mm;
    }
    if (fabsf(angle) >= 128.0f) {
      ++s.rearValid;
      if (mm < s.closestRearMm) s.closestRearMm=mm;
    }
  }
  return s;
}

enum class Direction : uint8_t { Forward, Reverse, Pivot };

static Reason evaluateDirection(Direction direction, const SweepEvidence& e,
                                uint32_t nowMs, uint32_t currentOdomOrigin);

/** Translation direction is derived from LOGICAL pre-inversion wheel demand:
 * the same i<2 left / i>=2 right ordering as the existing firmware.
 * Opposite wheel signs are pivoting; not an instruction to steer around.
 */
static Reason evaluate(bool enabled, const int requested[4],
                       const SweepEvidence& e, uint32_t nowMs,
                       uint32_t currentOdomOrigin) {
  if (!enabled) return Reason::Off;
  if (!requested) return Reason::ScanStale;
  bool positive=false,negative=false,any=false;
  for (int i=0;i<4;++i) {
    const int pwm=requested[i];
    if (pwm!=0) any=true;
    if (pwm>0) positive=true;
    if (pwm<0) negative=true;
    if (absolute(pwm)>kLowPwmCap) return Reason::PwmOverCap;
  }
  if (!any) return Reason::Idle;
  // P5: a veto is "this direction is blocked", not "any motion is blocked". When the requested
  // translation is a pure REVERSE, the EVIDENCE for the rear has to decide; the front gap is
  // irrelevant to the motion. That lets a blocked-forward car back out without a re-ARM, which is
  // exactly the escape path the operator needs when the laser sees a wall ahead. Pivot (mixed
  // signs) is its own case and never treated as reverse.
  return evaluateDirection(positive&&!negative ? Direction::Forward :
                           negative&&!positive ? Direction::Reverse :
                           Direction::Pivot, e, nowMs, currentOdomOrigin);
}

/** Evaluate a single travel direction against already-accepted evidence. Same rules as `evaluate`,
 *  factored out so a caller that has already decided the direction (e.g. the reverse escape
 *  window) does not have to reconstruct a PWM vector to ask the question. */
static Reason evaluateDirection(Direction direction, const SweepEvidence& e,
                                uint32_t nowMs, uint32_t currentOdomOrigin) {
  if (!e.coherent || e.originId == 0 || !currentOdomOrigin ||
      e.originId != currentOdomOrigin) return Reason::OriginMismatch;
  if (e.revolution == 0 || e.capturedAtMs == 0 ||
      uint32_t(nowMs-e.capturedAtMs)>kMaxScanAgeMs)
    return Reason::ScanStale;
  if (direction == Direction::Pivot) {
    if (e.allValid<kMinAllValid) return Reason::UnseenPivot;
    return e.closestAnyMm <= kPivotStopMm ? Reason::BlockedPivot : Reason::Clear;
  }
  if (direction == Direction::Forward) {
    if (e.frontValid<kMinFrontValid) return Reason::UnseenFront;
    return e.closestFrontMm <= kFrontStopMm ? Reason::BlockedFront : Reason::Clear;
  }
  if (e.rearValid<kMinRearValid) return Reason::UnseenRear;
  return e.closestRearMm <= kRearStopMm ? Reason::BlockedRear : Reason::Clear;
}

/** P5 bounded escape after a FRONT veto.
 *
 *  A front veto means "do not go forward", not "the car may never move again". Reversing away from a
 *  wall does not cross the front gap, so a pure-reverse frame is governed by the REAR evidence alone.
 *  This window lets that reverse run without a re-ARM, but only for kReverseEscapeMs after the veto:
 *  past it, the normal hard stop applies and the operator must re-ARM. The device opens the window on
 *  a front veto and closes it on any clear frame; this struct is the pure state machine for that. */
static constexpr uint32_t kReverseEscapeMs = 500;
static constexpr int kReverseEscapePwm = 80;   // conservative crawl bound for the escape itself
struct Escape {
  bool open = false;
  uint32_t openedAtMs = 0;
  void beginWindow(uint32_t nowMs) { if (!open) { open = true; openedAtMs = nowMs ? nowMs : 1; } }
  void closeWindow() { open = false; openedAtMs = 0; }
  bool expired(uint32_t nowMs) const {
    return open && uint32_t(nowMs - openedAtMs) > kReverseEscapeMs;
  }
  static bool isPureReverse(const int req[4]) {
    if (!req) return false;
    bool any = false;
    for (int i = 0; i < 4; ++i) {
      if (req[i] >= 0) return false;              // a zero wheel / forward wheel is not a reverse
      if (absolute(req[i]) > kReverseEscapePwm) return false;
      any = true;
    }
    return any;
  }
};
}  // namespace fm1828guard
