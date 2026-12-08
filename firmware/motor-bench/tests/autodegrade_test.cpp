// Automatic runtime degradation — SHADOW MODE (owner ruling 2026-11-28).
//
// The monitor is the only piece that judges a wheel suspicious. This test pins the two things that
// matter for the second layer as it stands today:
//   * it must not even report a healthy wheel during normal driving (including a commanded reversal);
//   * it must report the faulty one for each criterion the operator cares about — runaway at a small
//     PWM, wrong direction, stall/seize and a vanished encoder — once, and keep that report for the
//     boot/user mode;
//   * it has NO authority: there is no latch, stop or mask API here, and the only mask the rest of
//     the firmware reads (`degraded::mask()`) is still the user's WHEELMASK.
#include "../motor_bench/AutoDegrade.h"
#include "../motor_bench/DegradedMode.h"
#ifdef NDEBUG
#error Tests require active assertions
#endif
#include <assert.h>
#include <stdio.h>
#include <string.h>

using autodegrade::Monitor;

// Same in-memory persistence shape the firmware installs, so the WHEELMASK side of the split can
// be exercised through the real degraded::save() path.
static unsigned gSavedMask = 0;
static bool gSaveOk = true;
static bool memoryStore(unsigned mask) { gSavedMask = degraded::sanitize(mask); return gSaveOk; }
static bool memoryLoad(unsigned& mask) { mask = gSavedMask; return true; }

struct Rig {
  Monitor m;
  int cmd[4]{};
  int32_t counts[4]{};
  bool valid[4] = {true, true, true, true};
  uint32_t now = 1000;

  // Advance one control tick with per-wheel count deltas (counts/second * dt).
  unsigned feed(int dtMs, int d0 = 0, int d1 = 0, int d2 = 0, int d3 = 0) {
    const int deltas[4] = {d0, d1, d2, d3};
    now += uint32_t(dtMs);
    for (int i = 0; i < 4; ++i) counts[i] += deltas[i];
    return m.update(cmd, counts, valid, now);
  }
  // Advance `ms` in 25 ms control steps at a steady counts/s per wheel.
  unsigned run(uint32_t ms, float cps0 = 0, float cps1 = 0, float cps2 = 0, float cps3 = 0) {
    const float cps[4] = {cps0, cps1, cps2, cps3};
    unsigned found = 0;
    for (uint32_t done = 0; done < ms; done += 25) {
      int d[4];
      for (int i = 0; i < 4; ++i) d[i] = int(lroundf(cps[i] * 0.025f));
      found |= feed(25, d[0], d[1], d[2], d[3]);
    }
    return found;
  }
};

static void healthyFourWheelIsNeverSuspected() {
  // Straight run and a pivot at the measured scale: PWM 60 -> ~3000 counts/s, PWM 120 -> ~6000.
  Rig r;
  r.cmd[0] = r.cmd[1] = r.cmd[2] = r.cmd[3] = 60;
  assert(r.run(3000, 3000, 3000, 3000, 3000) == 0u);
  r.cmd[0] = r.cmd[1] = -120; r.cmd[2] = r.cmd[3] = 120;
  assert(r.run(3000, -6000, -6000, 6000, 6000) == 0u);
  // Slow creep: PWM 30 is below the stall floor, so a slow/zero reading is not evidence.
  r.cmd[0] = r.cmd[1] = r.cmd[2] = r.cmd[3] = 30;
  assert(r.run(2000, 200, 200, 200, 200) == 0u);
  for (int i = 0; i < 4; ++i) assert(r.m.why[i] == nullptr);
  assert(r.m.suspectMask() == 0u);
}

static void commandedReversalIsNotAWrongDirectionWheel() {
  Rig r;
  r.cmd[0] = r.cmd[1] = r.cmd[2] = r.cmd[3] = 100;
  assert(r.run(1500, 5000, 5000, 5000, 5000) == 0u);
  // Reverse: the wheels keep turning forward while they brake. That coast must not count as a
  // wrong direction and the near-zero crossing must not count as a stall.
  r.cmd[0] = r.cmd[1] = r.cmd[2] = r.cmd[3] = -100;
  assert(r.run(400, 2500, 2500, 2500, 2500) == 0u);
  assert(r.run(300, 0, 0, 0, 0) == 0u);
  assert(r.run(1500, -5000, -5000, -5000, -5000) == 0u);
  for (int i = 0; i < 4; ++i) assert(r.m.why[i] == nullptr);
}

static void runawayAtSmallPwmIsReportedFast() {
  // The RR symptom: PWM 20, but the wheel is at near full speed. The other three are normal.
  Rig r;
  for (int i = 0; i < 4; ++i) r.cmd[i] = 20;
  const unsigned found = r.run(1200, 1000, 1000, 1000, 12000);
  assert(found == (1u << 3));
  assert(r.m.why[3] && !strcmp(r.m.why[3], "RUNAWAY"));
  assert(r.m.why[0] == nullptr && r.m.why[1] == nullptr && r.m.why[2] == nullptr);
  // 250 ms dwell, not seconds.
  Rig fast;
  for (int i = 0; i < 4; ++i) fast.cmd[i] = 20;
  unsigned when = 0;
  for (uint32_t ms = 0; ms < 400 && !when; ms += 25) when |= fast.run(25, 1000, 1000, 1000, 12000);
  assert(when == (1u << 3));
}

static void everyWheelCanBeSuspectedAndOnlyThatWheel() {
  // Whichever wheel runs away is the one reported; the three healthy ones are not touched. This is
  // the "do not lock RR forever" requirement applied to the shadow layer: the report follows the
  // faulty wheel, not a fixed one.
  for (int bad = 0; bad < 4; ++bad) {
    Rig r;
    for (int i = 0; i < 4; ++i) r.cmd[i] = 20;
    float cps[4] = {1000, 1000, 1000, 1000};
    cps[bad] = 12000;
    assert(r.run(600, cps[0], cps[1], cps[2], cps[3]) == (1u << bad));
    for (int i = 0; i < 4; ++i) assert((r.m.why[i] != nullptr) == (i == bad));
    assert(r.m.suspectMask() == (1u << bad));
  }
}

static void wrongDirectionIsReported() {
  Rig r;
  r.cmd[0] = 120; // LF commanded forward, encoder says it turns backwards
  const unsigned found = r.run(1000, -3000, 3000, 3000, 3000);
  assert(found == 1u);
  assert(!strcmp(r.m.why[0], "WRONG_DIRECTION"));
}

static void seizeOrStallIsReported() {
  Rig r;
  r.cmd[1] = 150; // LR driven, encoder never moves
  const unsigned found = r.run(1000, 3000, 0, 3000, 3000);
  assert(found == (1u << 1));
  assert(!strcmp(r.m.why[1], "STALL"));
}

static void missingEncoderIsReported() {
  Rig r;
  r.valid[2] = false; // RF unit is down; the other three report normally
  const unsigned found = r.run(800, 0, 0, 0, 0);
  assert(found == (1u << 2));
  assert(!strcmp(r.m.why[2], "ENCODER_INVALID"));
}

static void invalidWheelBeforeTheStreamExistsIsNotReported() {
  // At boot every unit may still be attaching. "Nothing valid yet" is not a dead wheel.
  Rig r;
  r.valid[0] = r.valid[1] = r.valid[2] = r.valid[3] = false;
  assert(r.run(1500) == 0u);
  for (int i = 0; i < 4; ++i) assert(r.m.why[i] == nullptr);
}

static void userMaskWriteDoesNotClearSuspicion() {
  degraded::installStore(memoryStore, memoryLoad);
  gSavedMask = 0; gSaveOk = true;
  degraded::load();
  Rig r;
  for (int i = 0; i < 4; ++i) r.cmd[i] = 20;
  assert(r.run(400, 1000, 1000, 1000, 12000) == (1u << 3));
  assert(r.m.why[3] && !strcmp(r.m.why[3], "RUNAWAY"));

  // The firmware's WHEELMASK path calls degraded::save() and mirrors the mask into the chassis; it
  // no longer resets the monitor. Pin both halves of that split here: the persisted user byte
  // changes, the suspicion and the sampler windows/dwell counters do not.
  const uint32_t sampledAt = r.m.at;
  const uint32_t runawayMs = r.m.w[3].runawayMs;
  assert(runawayMs >= r.m.lim.runawayMs);
  assert(degraded::save(1u << 3));
  assert(degraded::mask() == (1u << 3) && gSavedMask == (1u << 3));
  assert(r.m.suspectMask() == (1u << 3) && !strcmp(r.m.why[3], "RUNAWAY"));
  assert(r.m.at == sampledAt);
  assert(r.m.w[3].runawayMs == runawayMs);

  // WHEELMASK NONE: token 0 means all four wheels back in service. It clears the USER mask only;
  // the shadow suspicion and its sampling state stay exactly where they were.
  assert(degraded::save(0u));
  assert(degraded::mask() == 0u && gSavedMask == 0u);
  assert(r.m.suspectMask() == (1u << 3));
  assert(r.m.at == sampledAt);
  assert(r.m.w[3].runawayMs == runawayMs);

  // The wheel recovering physically does not erase the report either.
  assert(r.run(2000, 1000, 1000, 1000, 1000) == 0u);
  assert(r.m.why[3] && r.m.suspectMask() == (1u << 3));

  // Clearing is its own explicit path, not a side effect of a user-mode write.
  autodegrade::clearSuspicion(r.m);
  assert(r.m.suspectMask() == 0u);
  assert(r.m.at == 0u);
  assert(r.m.w[3].runawayMs == 0u);
  for (int i = 0; i < 4; ++i) assert(r.m.why[i] == nullptr);

  // After the clear the monitor observes from a fresh window again.
  for (int i = 0; i < 4; ++i) r.cmd[i] = 20;
  assert(r.run(400, 1000, 1000, 1000, 12000) == (1u << 3));
  assert(!strcmp(r.m.why[3], "RUNAWAY"));
  degraded::resetForTest();
}

static void maskedWheelIsStillObservedForTheEvidence() {
  // A wheel the operator already masked (the RR that is physically unplugged) is commanded 0 by
  // every output path. A healthy one produces no report; a dead/unplugged one is still reported
  // ENCODER_INVALID, which is the true-fault sample this shadow run is meant to collect.
  Rig r;
  r.cmd[3] = 0;      // RR masked: no command
  r.valid[3] = false; // and its encoder unit is gone
  const unsigned found = r.run(1200, 3000, 3000, 3000, 0);
  assert(found == (1u << 3));
  assert(!strcmp(r.m.why[3], "ENCODER_INVALID"));
  assert(r.m.suspectMask() == (1u << 3));
}

static void twoWheelModeObservesOnlyTheWheelsThatMove() {
  Rig r;
  // LR + RR out of service => LF/RF drive. Those two report normally and are never suspected.
  r.cmd[0] = r.cmd[2] = 60;
  r.valid[1] = r.valid[3] = false; // their units are down, which is expected in this mode
  assert(r.run(2000, 3000, 0, 3000, 0) == (1u << 1 | 1u << 3));
  // A runaway on LF is still caught in the remaining two-wheel mode.
  r.cmd[0] = 20;
  assert(r.run(400, 12000, 0, 3000, 0) == 1u); // bit 0 is new; bits 1/3 were already reported
  assert(r.m.suspectMask() == (1u << 0 | 1u << 1 | 1u << 3));
}

static void suspicionGrantsNoMaskAuthority() {
  // There is deliberately no latch/stop/mask function in the monitor or in DegradedMode.h. The only
  // mask the control paths read is the persisted USER mask; a suspicion cannot change it.
  degraded::installStore(nullptr, nullptr);
  degraded::load();
  assert(degraded::mask() == 0u);
  Rig r;
  for (int i = 0; i < 4; ++i) r.cmd[i] = 20;
  assert(r.run(600, 1000, 1000, 1000, 12000) == (1u << 3));
  assert(degraded::mask() == 0u); // still four wheels in service
  // And the user's own mode is not disturbed by a suspicion either.
  degraded::resetForTest();
  assert(degraded::mask() == 0u);
}

static void normalRotationAutoClearsSuspicion() {
  Rig r;
  // Trigger a stall on LF (wheel 0)
  r.cmd[0] = 150;
  assert(r.run(1000, 0, 3000, 3000, 3000) == 1u);
  assert(r.m.why[0] && !strcmp(r.m.why[0], "STALL"));
  assert(r.m.suspectMask() == 1u);
  // Short healthy spin (< 1500ms) does not clear yet
  r.cmd[0] = 80;
  r.run(800, 3000, 3000, 3000, 3000);
  assert(r.m.suspectMask() == 1u);
  // Sustained healthy spin (>= 1500ms total) auto-clears LF
  r.run(1000, 3000, 3000, 3000, 3000);
  assert(r.m.why[0] == nullptr);
  assert(r.m.suspectMask() == 0u);
}

int main() {
  healthyFourWheelIsNeverSuspected();
  commandedReversalIsNotAWrongDirectionWheel();
  runawayAtSmallPwmIsReportedFast();
  everyWheelCanBeSuspectedAndOnlyThatWheel();
  wrongDirectionIsReported();
  seizeOrStallIsReported();
  missingEncoderIsReported();
  invalidWheelBeforeTheStreamExistsIsNotReported();
  userMaskWriteDoesNotClearSuspicion();
  maskedWheelIsStillObservedForTheEvidence();
  twoWheelModeObservesOnlyTheWheelsThatMove();
  suspicionGrantsNoMaskAuthority();
  normalRotationAutoClearsSuspicion();
  puts("PASS: shadow auto-degrade reports suspicions (runaway / wrong direction / stall / missing "
       "encoder), auto-clears after sustained healthy rotation, stays silent on healthy wheels and "
       "reversals, and grants no mask/stop authority");
  return 0;
}
