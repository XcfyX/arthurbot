#pragma once
#include <stdint.h>
#include <math.h>
#include <string.h>

// Automatic wheel-fault *suspicion* — SHADOW MODE (owner ruling 2026-11-28).
//
// A wheel that has lost its encoder, is wired so that a small PWM drives it at near full speed, spins
// against its command, or is seized would be worth taking out of service while the car keeps running
// on the remaining wheels. This monitor decides *that it looks faulty*; it deliberately has no power
// to act on it here.
//
// SHADOW MODE means exactly this:
//   * `update()` only returns the wheels it has just judged suspicious (a bitmask);
//   * nothing in this file writes an output, stops the car, or touches the wheel mask;
//   * the caller logs each new verdict and publishes the suspicion mask for the operator/App;
//   * the effective mask every control/odometry path reads is the USER mask (degraded::mask(),
//     written only by WHEELMASK), so a false verdict cannot lock a healthy wheel.
//
// Why shadow first: the thresholds below descend from a single measured point (PWM 60 on the ground
// gives ~3000 counts/s, i.e. ~50 counts/s per PWM step) and no true-failure data yet. The owner's
// concern is that a monotone extrapolation could latch a healthy wheel, so real verdicts are collected
// as evidence first. Granting latch authority later needs exactly one audited clear path
// (clearSuspicion() below); a WHEELMASK write is a user-mode change and must never clear a suspicion
// or reset this monitor. That split is enforced here and in the sketch's wheelMaskSet().
//
// It is deliberately a pure integer/float state machine with no Arduino, no pins and no persistence,
// so the host test can drive every criterion with synthetic samples.
namespace autodegrade {

// One wheel's detection budget. Every "for at least N ms" is a dwell time, so a one-tick glitch can
// never even be reported.
struct Limits {
  // Stall / seize: a real drive command that produces no encoder movement at all.
  int      stallPwm        = 80;    // only judged at or above this PWM (~4000 counts/s expected)
  float    stallCps        = 120;   // ...while the wheel turns slower than this
  uint32_t stallMs         = 450;   // < Chassis's own NO_RESPONSE (600 ms), which would fault the loop

  // Wrong direction: the wheel turns opposite to its command while clearly moving.
  int      wrongDirPwm     = 60;
  float    wrongDirCps     = 300;
  uint32_t wrongDirMs      = 400;   // < Chassis's own WRONG_DIRECTION (600 ms)
  uint32_t reversalGraceMs = 600;   // a commanded sign change may coast/brake through zero this long

  // Runaway ("nonzero PWM -> near full speed"): the command is small but the wheel is far faster
  // than that command could explain. Expected speed is a linear bound, not a measurement.
  int      runawayPwm      = 120;   // only judged at or below this PWM
  float    cpsPerPwm       = 50.f;  // measured: PWM 60 on the ground -> ~3000 counts/s
  float    runawayFactor   = 2.0f;  // twice the linear estimate is a wiring fault, not load
  float    runawayFloorCps = 4000.f;// ...and never below this, so PWM 1..10 is judged consistently
  uint32_t runawayMs       = 250;   // fastest verdict: a runaway wheel is the dangerous one

  // Encoder unit gone. `encoderValid` is sticky in the firmware (a failed PCNT unit stays down until
  // a retry succeeds), so this dwell only filters the boot-time attach window.
  uint32_t encoderInvalidMs = 300;

  // Auto-recovery: if a previously suspected wheel runs normally (valid encoder, commanded >= 40,
  // right direction, >= stallCps, not runaway) continuously for this duration, clear its suspicion.
  uint32_t healthyClearMs = 1500;
};

// Stable reason tokens for the event log and the operator's explanation string.
inline const char* reasonName(int why) {
  switch (why) {
    case 1: return "ENCODER_INVALID";
    case 2: return "RUNAWAY";
    case 3: return "WRONG_DIRECTION";
    case 4: return "STALL";
  }
  return "NONE";
}

struct Monitor {
  struct WheelState {
    int32_t  lastCount   = 0;
    uint32_t lastRateAt  = 0;
    float    rate        = 0;   // counts/s over the last >= 20 ms window
    bool     everValid   = false;
    int      lastCmdSign = 0;
    uint32_t graceUntil  = 0;
    uint32_t stallMs = 0, wrongMs = 0, runawayMs = 0, invalidMs = 0, healthyMs = 0;
  };

  Limits lim;
  WheelState w[4];
  // Per-wheel token of the verdict (suspicion, never a latch). nullptr: not suspected this boot/mode.
  const char* why[4] = {nullptr, nullptr, nullptr, nullptr};
  bool streamSeen = false;
  uint32_t at = 0;

  void reset() { *this = Monitor{}; }

  static uint32_t capMs(uint32_t delta) { return delta > 100 ? 100u : delta; }

  // The wheels currently suspected for this boot / user mode. This is a REPORT, not a control mask:
  // no consumer may feed it into degraded::save(), chassis.setDisabledMask() or Controller.
  unsigned suspectMask() const {
    unsigned mask = 0;
    for (int i = 0; i < 4; ++i) if (why[i]) mask |= 1u << i;
    return mask;
  }
  bool suspected(int wheel) const { return wheel >= 0 && wheel < 4 && why[wheel] != nullptr; }

  // cmd:   per-wheel output actually being applied right now, in logical units (pins' inversion
  //        already undone; 0 for a masked wheel). Manual DRIVE passes the clamped frame, closed-loop
  //        passes the regulator's PWM.
  // counts/valid: the same cumulative counts and per-unit validity the control loop uses.
  // All four wheels are observed. A wheel the operator has already masked is still commanded 0 by
  // every output path, so a healthy one produces no verdict while a dead/unplugged one is still
  // reported ENCODER_INVALID — which is exactly the true-fault sample this shadow run wants.
  // Returns the bitmask of wheels judged suspicious by THIS call (0 when nothing changed).
  unsigned update(const int cmd[4], const int32_t counts[4], const bool valid[4], uint32_t nowMs) {
    if (!at) {
      // First tick only anchors the rate windows; it never judges anything.
      at = nowMs ? nowMs : 1;
      for (int i = 0; i < 4; ++i) { w[i].lastCount = counts[i]; w[i].lastRateAt = at; }
      return 0;
    }
    const uint32_t delta = capMs(uint32_t(nowMs - at));
    at = nowMs;
    if (!delta) return 0;

    bool anyValid = false;
    for (int i = 0; i < 4; ++i) if (valid[i]) anyValid = true;
    if (anyValid) streamSeen = true;

    unsigned found = 0;
    for (int i = 0; i < 4; ++i) {
      WheelState& s = w[i];

      if (!valid[i]) {
        s.stallMs = s.wrongMs = s.runawayMs = s.healthyMs = 0;
        if (why[i]) continue;
        // Before any encoder of this board has ever reported, "invalid" only means "not started
        // yet". Once the stream is running, a silent unit is a failure.
        if (s.everValid || streamSeen) s.invalidMs += delta; else s.invalidMs = 0;
        if (s.invalidMs >= lim.encoderInvalidMs) { why[i] = reasonName(1); found |= 1u << i; }
        continue;
      }
      s.everValid = true;
      s.invalidMs = 0;

      if (!s.lastRateAt) { s.lastCount = counts[i]; s.lastRateAt = nowMs; continue; }
      const uint32_t sinceRate = uint32_t(nowMs - s.lastRateAt);
      if (sinceRate >= 20) {
        s.rate = float(counts[i] - s.lastCount) * 1000.f / float(sinceRate);
        s.lastCount = counts[i];
        s.lastRateAt = nowMs;
      }

      const int c = cmd[i];
      const int ac = c < 0 ? -c : c;
      const int sign = (c > 0) - (c < 0);
      const float absRate = fabsf(s.rate);
      const float escape = fmaxf(lim.runawayFloorCps, lim.runawayFactor * float(ac) * lim.cpsPerPwm);

      if (why[i]) {
        // Already suspected: monitor for sustained healthy rotation to auto-clear the alarm.
        const bool healthySpin = ac >= 40 && absRate >= lim.stallCps &&
            float(c) * s.rate > 0.f && !(ac <= lim.runawayPwm && absRate > escape);
        if (healthySpin) {
          s.healthyMs += delta;
          if (s.healthyMs >= lim.healthyClearMs) {
            why[i] = nullptr;
            s.stallMs = s.wrongMs = s.runawayMs = s.invalidMs = s.healthyMs = 0;
          }
        } else if (ac >= 40) {
          s.healthyMs = 0;
        }
        continue;
      }

      // A commanded sign change has to brake through zero first; that is not a wrong-direction
      // wheel, and the speed watching must not call a braking wheel "stalled" either.
      if (sign && s.lastCmdSign && sign != s.lastCmdSign) {
        s.graceUntil = nowMs + lim.reversalGraceMs;
        s.stallMs = s.wrongMs = 0;
      }
      if (sign) s.lastCmdSign = sign;
      const bool inGrace = s.graceUntil && int32_t(nowMs - s.graceUntil) < 0;

      // Stall: commanded well above the friction floor, no rotation at all.
      if (!inGrace && ac >= lim.stallPwm && absRate < lim.stallCps) s.stallMs += delta;
      else s.stallMs = 0;

      // Wrong direction: clearly rotating the other way than commanded. A braking wheel in grace is
      // excluded; outside grace it has had 600 ms to reverse and must have done so.
      if (!inGrace && ac >= lim.wrongDirPwm && absRate >= lim.wrongDirCps && float(c) * s.rate < 0)
        s.wrongMs += delta;
      else s.wrongMs = 0;

      // Runaway: a small command that cannot physically produce this much rotation.
      if (ac >= 1 && ac <= lim.runawayPwm && absRate > escape) s.runawayMs += delta;
      else s.runawayMs = 0;

      // Runaway first: it is the one verdict that keeps getting worse while we wait.
      if (s.runawayMs >= lim.runawayMs) { why[i] = reasonName(2); found |= 1u << i; }
      else if (s.wrongMs >= lim.wrongDirMs) { why[i] = reasonName(3); found |= 1u << i; }
      else if (s.stallMs >= lim.stallMs) { why[i] = reasonName(4); found |= 1u << i; }
    }
    return found;
  }
};

// The ONLY entry that may drop accumulated suspicions (and, once it exists, an automatic latch).
// Kept out of Monitor::update() and out of degraded::save(): a WHEELMASK write is a user-mode
// selection, not a fault clear. Shadow mode currently calls this nowhere - nothing latches - so the
// monitor keeps its report for the whole boot, until an explicit clear or reboot. When automatic
// latching is ever given authority, its clear button must call this function (and clear the
// persisted latch) rather than borrow the WHEELMASK write path.
inline void clearSuspicion(Monitor& m) { m.reset(); }

} // namespace autodegrade
