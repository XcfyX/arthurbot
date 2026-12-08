// Degraded (wheel-disabled) motion mode.
//
// A wheel can be electrically dead, seized or unplugged. Running the remaining wheels is a
// legitimate bench mode only if the disabled wheel is held at zero on every output path AND
// excluded from every check that would otherwise stop the car. This test pins both halves:
// the mask grammar and persistence, and the "a dead wheel can neither be driven nor veto" rules
// in Chassis/CountGoal, the odometry estimator, the yaw travel estimators and the command parser.
#include "../motor_bench/DegradedMode.h"
#include "../motor_bench/SpeedControl.h"
#include "../motor_bench/Odometry.h"
#include "../motor_bench/YawControl.h"
#include "../motor_bench/Safety.h"
#include "../motor_bench/Config.h"
#ifdef NDEBUG
#error Tests require active assertions
#endif
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

using namespace wheelspeed;

// ---- persistence: same callback shape the firmware installs, backed by one byte in memory ----
static unsigned gSavedMask = 0;
static bool gSaveOk = true, gLoadOk = true;
static bool memoryStore(unsigned mask) { gSavedMask = degraded::sanitize(mask); return gSaveOk; }
static bool memoryLoad(unsigned& mask) {
  if (!gLoadOk) return false;
  mask = gSavedMask;
  return true;
}

static void tokens() {
  unsigned mask = 99;
  assert(degraded::parseToken("NONE", mask) && mask == 0u);
  assert(degraded::parseToken("LF", mask) && mask == 1u);
  assert(degraded::parseToken("LR", mask) && mask == 2u);
  assert(degraded::parseToken("RF", mask) && mask == 4u);
  assert(degraded::parseToken("RR", mask) && mask == 8u);
  assert(degraded::parseToken("ALL", mask) && mask == 15u);
  for (unsigned i = 0; i <= 15; ++i) {
    char text[4];
    snprintf(text, sizeof text, "%u", i);
    assert(degraded::parseToken(text, mask) && mask == i);
  }
  // Anything that is not a wheel name or a strict decimal 0..15 must be refused, not guessed at:
  // a typo that silently disabled no wheel would look like the mode never engaged.
  const char* bad[] = {"", "16", "99", "-1", " 1", "LF ", "lf", "LFX", "1F", "0x1", "+1",
                       "4294967296", "1.0"};
  for (const char* text : bad) assert(!degraded::parseToken(text, mask));
  assert(!degraded::parseToken(nullptr, mask));

  // Output clamp is the last gate before the pins.
  assert(degraded::clampWheelOutput(0u, 2, -120) == -120);
  assert(degraded::clampWheelOutput(4u, 2, -120) == 0);
  assert(degraded::clampWheelOutput(4u, 1, 120) == 120);
  assert(degraded::clampWheelOutput(15u, 3, 255) == 0);
  assert(!degraded::wheelDisabled(15u, -1));
  assert(!degraded::wheelDisabled(15u, 4));
  assert(degraded::allDisabled(15u) && !degraded::allDisabled(14u));
  assert(!strcmp(degraded::tokenName(0), "NONE"));
  assert(!strcmp(degraded::tokenName(1), "LF"));
  assert(!strcmp(degraded::tokenName(8), "RR"));
  assert(!strcmp(degraded::tokenName(15), "ALL"));
  assert(!strcmp(degraded::tokenName(5), "MASK"));
  // The last output gate caps the remaining wheels when the mode is degraded; four-wheel mode keeps
  // the normal manual ceiling. The App's DEGRADED_PWM_LIMIT (120) is no longer the only guard.
  assert(degraded::pwmCeiling(0u, 200) == 200);
  assert(degraded::pwmCeiling(1u << 3, 200) == 120);
  assert(degraded::pwmCeiling(15u, 100) == 100); // never above the call site's own ceiling
  assert(degraded::clampPwm(-250, 120) == -120 && degraded::clampPwm(250, 120) == 120);
  assert(degraded::clampPwm(60, 120) == 60);
}

static void persistence() {
  gSavedMask = 0;
  gSaveOk = gLoadOk = true;
  degraded::installStore(memoryStore, memoryLoad);
  degraded::load();
  assert(degraded::mask() == 0u);
  assert(degraded::save(1u << 2));
  assert(degraded::mask() == 4u && gSavedMask == 4u);
  // A reboot re-reads the stored byte and lands on the same mask.
  degraded::load();
  assert(degraded::mask() == 4u);
  // An absent/corrupt record is the normal four-wheel robot, never a guess.
  gLoadOk = false;
  degraded::load();
  assert(degraded::mask() == 0u);
  // A failed write must leave the live mask untouched.
  gLoadOk = true;
  gSaveOk = false;
  assert(!degraded::save(15u));
  assert(degraded::mask() == 0u);
  gSaveOk = true;
  // Out-of-range input is masked to the four wheels, never stored raw.
  assert(degraded::save(0xFFFFFFFFu) && degraded::mask() == 15u);
  // WHEELMASK NONE (token 0): the user layer is cleared, so every wheel is in service again.
  assert(degraded::save(0u) && degraded::mask() == 0u && gSavedMask == 0u);
  degraded::resetForTest();
}

struct Rig {
  Chassis c;
  uint32_t now = 100;
  int32_t counts[4]{};
  bool valid[4] = {true, true, true, true};
  Rig() {
    for (auto& w : c.wheel) { w.config.ki = 0; w.config.filterSeconds = 0; }
    assert(c.tick(counts, valid, now));
  }
  bool step(int a = 0, int b = 0, int d = 0, int e = 0) {
    const int changes[4] = {a, b, d, e};
    now += 25;
    for (int i = 0; i < 4; ++i) counts[i] = int32_t(uint32_t(counts[i]) + uint32_t(changes[i]));
    return c.tick(counts, valid, now);
  }
};

static void targetsRejectDisabled() {
  Rig r;
  r.c.setDisabledMask(1u << 2); // RF out of service
  assert(r.c.wheel[2].disabled && !r.c.wheel[1].disabled);
  const float bad[4] = {100, 100, 100, 100};
  // Commanding a disabled wheel is a frame bug, not a number to silently clamp.
  assert(!r.c.targets4(bad));
  assert(!r.c.active);
  const float ok[4] = {100, 100, 0, 100};
  assert(r.c.targets4(ok));
  assert(r.c.wheel[2].requested == 0 && r.c.wheel[2].target == 0);
  assert(r.c.wheel[0].requested == 100 && r.c.wheel[3].requested == 100);
  // A single-wheel bench test on the dead wheel is refused outright rather than "succeeding" at 0.
  assert(!r.c.singleTarget(2, 300));
  assert(!r.c.active);
  assert(r.c.singleTarget(3, 300));
  assert(r.c.wheel[3].requested == 300 && r.c.wheel[0].requested == 0);
  // All four out of service is not a mode: nothing may be accepted.
  const float all[4] = {0, 0, 0, 0};
  r.c.setDisabledMask(15u);
  assert(r.c.targets4(all));
  assert(!r.c.singleTarget(0, 100));
}

static void tickIgnoresDisabledWheel() {
  Rig r;
  r.c.setDisabledMask(1u << 0); // LF out of service
  const float ok[4] = {0, 400, 400, 400};
  assert(r.c.targets4(ok));
  // The dead wheel's encoder is not merely quiet, it is invalid. If the disabled wheel were still
  // sampled this would latch Fault::EncoderInvalid and stop the whole chassis.
  r.valid[0] = false;
  for (int n = 0; n < 4; ++n) {
    assert(r.step()); // no counts: the enabled wheels see a genuine tracking error
    assert(r.c.wheel[0].pwm == 0 && r.c.wheel[0].requested == 0);
    assert(r.c.wheel[1].pwm != 0); // the live wheels are actually being driven
  }
  // A fault latched on the dead wheel is not evidence about the car either.
  r.c.wheel[0].fault = Fault::Tracking;
  assert(r.step());
  assert(r.c.wheel[0].pwm == 0 && r.c.wheel[0].requested == 0);
  assert(r.c.wheel[2].pwm != 0);
  // Re-enabling restores the normal three-of-four behaviour: the stale fault then does matter.
  r.c.setDisabledMask(0);
  assert(!r.step());
  assert(!r.c.active);
}

static void countGoalSkipsDisabled() {
  {
    Rig r;
    r.c.setDisabledMask(1u << 3); // RR out of service
    const int32_t goals[4] = {500, 500, 500, 500};
    assert(r.c.countTargets(goals, 400, r.now + 25, 1, 1, 1));
    // The disabled wheel is never asked to travel, even if the frame named it.
    assert(r.c.goal.delta[3] == 0 && r.c.goal.delta[0] == 500);
    for (int n = 0; n < 5; ++n) assert(r.step(10, 10, 10, 0));
    assert(r.c.goal.live() && r.c.goal.state == GoalState::Running);
    // The dead wheel's encoder now reports a wild jump. It must not become TARGET_OVERRUN.
    assert(r.step(10, 10, 10, 20000));
    assert(r.c.goal.live() && r.c.goal.state == GoalState::Running);
    assert(r.c.wheel[3].pwm == 0);
    r.c.stop();
  }
  {
    // A frame that only names the disabled wheel has, after masking, nothing to move.
    Rig r;
    r.c.setDisabledMask(1u);
    const int32_t goals[4] = {500, 0, 0, 0};
    assert(!r.c.countTargets(goals, 400, r.now + 25, 1, 1, 1));
    assert(r.c.goal.state == GoalState::Idle);
  }
  {
    // All four disabled: refuse, do not run a goal that can never finish.
    Rig r;
    r.c.setDisabledMask(15u);
    const int32_t goals[4] = {500, 500, 500, 500};
    assert(!r.c.countTargets(goals, 400, r.now + 25, 1, 1, 1));
  }
}

static void odometrySingleSide() {
  const float kCountsPerMm = 19.7104f;
  const float kTrackMm = 146.0f;
  mibotodom::Input in;
  for (int i = 0; i < 4; ++i) in.encoderValid[i] = true;

  {
    // One dead wheel with garbage counts and no encoder: the other three still measure the car.
    mibotodom::Estimator e(kCountsPerMm, kTrackMm);
    in.atMs = 1000; e.update(in);
    in.atMs = 1025;
    for (int i = 0; i < 4; ++i) in.counts[i] = 197; // 10 mm
    in.counts[0] = 123456;
    in.encoderValid[0] = false;
    in.disabledMask = 1u << 0;
    e.update(in);
    assert(e.state().valid);
    assert(fabsf(e.state().xMm - 10.0f) < 0.5f);
    assert(fabsf(e.state().distanceMm - 10.0f) < 0.5f);
  }
  {
    // Same data on an enabled wheel is still a hard failure: the mask is the only reason to skip.
    mibotodom::Estimator e(kCountsPerMm, kTrackMm);
    in.encoderValid[0] = false;
    in.disabledMask = 0;
    in.atMs = 2000; e.update(in);
    in.atMs = 2025; e.update(in);
    assert(!e.state().valid && !strcmp(e.state().reason, "ENCODER_INVALID"));
    in.encoderValid[0] = true;
  }
  {
    // A whole side out of service cannot be measured, and the pose says so instead of guessing.
    mibotodom::Estimator e(kCountsPerMm, kTrackMm);
    in.disabledMask = 0x3u;
    for (int i = 0; i < 4; ++i) in.counts[i] = 0;
    in.atMs = 3000; e.update(in);
    for (int i = 0; i < 4; ++i) in.counts[i] = 197;
    in.atMs = 3025; e.update(in);
    assert(!e.state().valid && !strcmp(e.state().reason, "WHEEL_DISABLED_SIDE"));
  }
  {
    // One wheel disabled on each side still leaves a usable estimator.
    mibotodom::Estimator e(kCountsPerMm, kTrackMm);
    in.disabledMask = 0x9u; // LF and RR
    for (int i = 0; i < 4; ++i) in.counts[i] = 0;
    in.atMs = 4000; e.update(in);
    for (int i = 0; i < 4; ++i) in.counts[i] = 394; // 20 mm, forward is positive
    in.atMs = 4025; e.update(in);
    assert(e.state().valid);
    assert(fabsf(e.state().xMm - 20.0f) < 0.5f);
  }
}

// B4b-04 (2026-11-28): the published odometry must measure an arc's CENTRE LINE, not the median of
// whatever wheels happen to be enabled. The old degraded branch replaced "mean of the two side
// means" with "median of the enabled wheels": on a 300 mm-radius arc with the inner-right wheel
// disabled that median is the OUTER travel, so /api/odom over-reported the path by ~25% while the
// MOVE controller's projected estimator reported the centre line. Both now use the side means.
static void odometryArcSingleWheelDisabled() {
  const float kCountsPerMm = 19.7104f;
  const float kTrackMm = 146.0f;
  // One 25 ms sample of a 300 mm-radius arc: outer pair 400 counts (20.29 mm), inner 243 (12.33 mm).
  // Centre-line travel = (outer + inner) / 2 = 16.31 mm for every mask below.
  const int32_t arc[4] = {400, 400, 243, 243}; // LF/LR outer, RF/RR inner
  const unsigned masks[] = {0u, 1u << 0, 1u << 1, 1u << 2, 1u << 3, 0x9u, 0xAu};
  float fullX = 0.0f, fullDistance = 0.0f;
  for (unsigned mask : masks) {
    mibotodom::Estimator e(kCountsPerMm, kTrackMm);
    mibotodom::Input in;
    for (int i = 0; i < 4; ++i) in.encoderValid[i] = true;
    in.disabledMask = mask; // only the enabled wheels are sampled
    in.atMs = 1000; e.update(in);
    in.atMs = 1025;
    for (int i = 0; i < 4; ++i) in.counts[i] = arc[i];
    e.update(in);
    assert(e.state().valid);
    const float expected = 16.31f;
    assert(fabsf(e.state().distanceMm - expected) < 0.35f);
    if (!mask) {
      fullX = e.state().xMm;
      fullDistance = e.state().distanceMm;
      continue;
    }
    // A single dead wheel on either side changes neither the centre-line distance nor the X step:
    // this is the regression that failed with the median-of-enabled estimator.
    assert(fabsf(e.state().distanceMm - fullDistance) < 0.25f);
    assert(fabsf(e.state().xMm - fullX) < 0.25f);
    // ...and in particular it is not the outer or inner wheel's own travel.
    assert(fabsf(e.state().distanceMm - 20.29f) > 3.5f);
    assert(fabsf(e.state().distanceMm - 12.33f) > 3.5f);
  }
  // Two wheels left, one per side, still define the centre line: with LF+RF taken out, LR (outer)
  // and RR (inner) remain, and their mean is the same centre-line travel.
  {
    mibotodom::Estimator e(kCountsPerMm, kTrackMm);
    mibotodom::Input in;
    for (int i = 0; i < 4; ++i) in.encoderValid[i] = true;
    in.disabledMask = 0x5u; // LF + RF disabled; LR (outer) + RR (inner) drive
    in.atMs = 2000; e.update(in);
    in.atMs = 2025;
    for (int i = 0; i < 4; ++i) in.counts[i] = arc[i];
    e.update(in);
    assert(e.state().valid);
    assert(fabsf(e.state().distanceMm - 16.31f) < 0.35f);
  }
}

static void yawTravelMask() {
  const int32_t start[4] = {0, 0, 0, 0};
  const int32_t same[4] = {100, 100, 100, 100};
  int32_t travel = 0;
  assert(yawctl::runTravel(start, same, travel, 0) && travel == 100);
  assert(yawctl::runTravel(start, same, travel, 1u << 0) && travel == 100);
  assert(yawctl::runTravel(start, same, travel, 0x3u) && travel == 100); // one side is enough
  assert(!yawctl::runTravel(start, same, travel, 0xFu));                 // no wheel left at all
  // A dead wheel reporting nonsense is excluded instead of dragging the median or the divergence
  // test: without the mask the two middle readings disagree and the run is refused.
  const int32_t bogus[4] = {90000, 100, 100, 100};
  assert(yawctl::runTravel(start, bogus, travel, 1u << 0) && travel == 100);
  const int32_t spread[4] = {0, 100, 1000, 2000};
  assert(!yawctl::runTravel(start, spread, travel, 0));
  assert(yawctl::runTravel(start, spread, travel, 1u << 1) && travel == 1000);

  // Arc: each side mean is taken over its enabled wheels, then projected onto the centre line.
  const int32_t arcCur[4] = {400, 400, 243, 243};
  assert(yawctl::arcTravel(start, arcCur, 300.0f, 146.0f, travel, 0));
  assert(travel >= 318 && travel <= 324);
  const int32_t full = travel;
  assert(yawctl::arcTravel(start, arcCur, 300.0f, 146.0f, travel, 1u << 0));
  assert(travel == full);
  // A side with no wheel left cannot define the arc's centre line.
  assert(!yawctl::arcTravel(start, arcCur, 300.0f, 146.0f, travel, 0x3u));
  assert(!yawctl::arcTravel(start, arcCur, 300.0f, 146.0f, travel, 0xCu));
  assert(!yawctl::arcTravel(start, arcCur, 300.0f, 146.0f, travel, 0xFu));
}

// ---- command path ----
static unsigned gMask = 0;
static bool gMaskSaveOk = true;
static unsigned maskGet() { return gMask; }
static bool maskSet(unsigned mask) {
  if (!gMaskSaveOk) return false;
  gMask = degraded::sanitize(mask);
  return true;
}
static int gLastLeft = 1, gLastRight = 1, gLastWheel = -9;
static bool output(int left, int right, int wheel) {
  gLastLeft = left; gLastRight = right; gLastWheel = wheel;
  return true;
}
static bool calOk(const char*, int, const int32_t*, const char*& why) {
  why = "CALIBRATION_SAVED";
  return true;
}

static motorbench::Reply request(motorbench::Controller& c, const char* text, uint32_t now = 0) {
  char line[129];
  assert(strlen(text) <= 128);
  strcpy(line, text);
  return c.execute(line, now);
}

static void wheelMaskCommand() {
  gMask = 0;
  gMaskSaveOk = true;
  motorbench::Controller c(output, true, 200, 0, 250);
  c.wheelMaskInterface(maskGet, maskSet);
  c.calibrationInterface(calOk);
  assert(request(c, "M1 30 1 1 HELLO").ok);

  // Setting the mask first drops the outputs to zero, then persists.
  motorbench::Reply r = request(c, "M1 30 1 2 WHEELMASK LF", 10);
  assert(r.ok && !strcmp(r.reason, "WHEELMASK"));
  assert(gMask == 1u);
  assert(gLastLeft == 0 && gLastRight == 0 && gLastWheel == -1);

  // A live motion refuses the change: output and mask may never disagree for a control cycle.
  assert(request(c, "M1 30 1 3 DRIVE 40 40 100", 20).ok);
  r = request(c, "M1 30 1 4 WHEELMASK NONE", 30);
  assert(!r.ok && !strcmp(r.reason, "TARGET_ACTIVE"));
  assert(gMask == 1u);
  assert(request(c, "M1 30 1 5 STOP", 40).ok);
  r = request(c, "M1 30 1 6 WHEELMASK NONE", 50);
  assert(r.ok && !strcmp(r.reason, "WHEELMASK") && gMask == 0u);

  // WHEEL on a disabled wheel never reaches the regulator; the other wheels still command.
  assert(request(c, "M1 30 1 7 WHEELMASK RR", 60).ok);
  gLastLeft = gLastRight = 1;
  r = request(c, "M1 30 1 8 WHEEL RR 120 50", 70);
  assert(!r.ok && !strcmp(r.reason, "WHEEL_DISABLED"));
  assert(gLastLeft == 1 && gLastRight == 1); // nothing was written to the bridge
  r = request(c, "M1 30 1 9 WHEEL LF 120 50", 80);
  assert(r.ok);
  assert(request(c, "M1 30 1 10 STOP", 90).ok);

  // Calibrating a wheel that is out of service would record a measurement for dead hardware.
  r = request(c, "M1 30 1 11 CALWHEEL RR 2800 43 1000 1", 100);
  assert(!r.ok && !strcmp(r.reason, "WHEEL_DISABLED"));
  r = request(c, "M1 30 1 12 CALWHEEL LF 2800 43 1000 1", 110);
  assert(r.ok && !strcmp(r.reason, "CALIBRATION_SAVED"));

  // A failed persist must not pretend the mask changed.
  gMaskSaveOk = false;
  r = request(c, "M1 30 1 13 WHEELMASK ALL", 120);
  assert(!r.ok && !strcmp(r.reason, "WHEELMASK_SAVE_FAILED"));
  assert(gMask == 8u);
  gMaskSaveOk = true;

  // No installed callbacks: fail closed, never apply a mask nobody can persist.
  motorbench::Controller bare(output, true, 200, 0, 250);
  assert(request(bare, "M1 40 1 1 HELLO").ok);
  r = request(bare, "M1 40 1 2 WHEELMASK ALL", 0);
  assert(!r.ok && !strcmp(r.reason, "WHEELMASK_UNAVAILABLE"));

  // An unparseable mask is a malformed frame, not a silently ignored one.
  motorbench::Controller strict(output, true, 200, 0, 250);
  assert(request(strict, "M1 41 1 1 HELLO").ok);
  assert(!request(strict, "M1 41 1 2 WHEELMASK 16", 0).ok);
}

// WHEELMASK is a configuration write, not a motion lease: D041 makes it reachable from any
// authenticated transport even while another link holds the stopped motion session. The mask itself
// still follows the same rules - no live output, user layer only, persisted or refused.
static void wheelMaskIsTransportIndependent() {
  gMask = 0;
  gMaskSaveOk = true;
  motorbench::Controller c(output, true, 200, 0, 250);
  c.wheelMaskInterface(maskGet, maskSet);

  char hello[] = "W1 30 1 1 HELLO";
  assert(c.executeWifi(hello, 0, 2).ok);                 // Wi-Fi owns the stopped session.

  char bleMask[] = "W1 40 1 1 WHEELMASK LR";
  motorbench::Reply r = c.executeWifi(bleMask, 10, 1); // same frame from BLE
  assert(r.ok && !strcmp(r.reason, "WHEELMASK") && gMask == 2u);
  assert(gLastLeft == 0 && gLastRight == 0 && gLastWheel == -1);

  // Only the config verb crosses ownership; motion from the same BLE session still does not.
  char bleArm[] = "W1 40 1 2 ARM";
  r = c.executeWifi(bleArm, 20, 1);
  assert(!r.ok && !strcmp(r.reason, "OWNER_BUSY"));

  // A live output refuses the change no matter which transport asks.
  char drive[] = "W1 30 1 3 DRIVE 40 40 100 110";
  assert(c.executeWifi(drive, 30, 2).ok);
  char bleNone[] = "W1 40 1 4 WHEELMASK NONE";
  r = c.executeWifi(bleNone, 40, 1);
  assert(!r.ok && !strcmp(r.reason, "TARGET_ACTIVE") && gMask == 2u);

  char stop[] = "W1 40 1 5 STOP";
  assert(c.executeWifi(stop, 50, 1).ok);
  char bleNoneAgain[] = "W1 40 1 6 WHEELMASK NONE";
  r = c.executeWifi(bleNoneAgain, 60, 1);
  assert(r.ok && !strcmp(r.reason, "WHEELMASK") && gMask == 0u);
}

int main() {
  assert(pinConfigurationValid());
  tokens();
  persistence();
  targetsRejectDisabled();
  tickIgnoresDisabledWheel();
  countGoalSkipsDisabled();
  odometrySingleSide();
  odometryArcSingleWheelDisabled();
  yawTravelMask();
  wheelMaskCommand();
  wheelMaskIsTransportIndependent();
  puts("PASS: wheel-disable mask grammar, output clamp, targets/tick/count-goal/odometry/yaw "
       "exclusion, WHEELMASK command, transport parity and persistence");
}
