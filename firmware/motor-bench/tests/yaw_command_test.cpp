// HOLD and ROT through the real Controller: parsing, the IMU gate, lease renewal, the goal deadline,
// and the ways a yaw target can end (STOP from the operator, IMU loss from the tick).
//
// TURN and RUNTO used to live here too. They were deleted on 2026-11-28 (D-20261128-09) because no
// production sender used them and both motions exist as finite goals; their parser-door refusal is
// pinned in legacy_verbs_test.cpp. What this file keeps is the coverage that still has an owner:
// HOLD (the lease-bound yaw verb) and ROT (the finite turn whose deadline replaced the lease).
//
// The regulator itself is covered by yaw_test.cpp; this file only checks that the safety shell
// around it behaves like every other motion mode.
#include "../motor_bench/Safety.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <math.h>
#include <initializer_list>

using namespace motorbench;

struct Rig {
  Controller c;
  int left = 0, right = 0;
  int writes = 0;
  bool ok = true;
  bool imu = true;
  static Rig* self;
  static bool out(int l, int r, int) { self->left = l; self->right = r; ++self->writes; return self->ok; }
  static bool imuProbe() { return self->imu; }
  Rig() : c(out, true, 255, 0, 250) {
    self = this;
    c.yawInterface(imuProbe);
    c.halt();
  }
  Reply hello(int32_t s, int32_t e, int32_t q) {
    char b[129];
    snprintf(b, sizeof b, "W1 %ld %ld %ld HELLO", long(s), long(e), long(q));
    return c.executeWifi(b, now);
  }
  Reply arm(int32_t s, int32_t e, int32_t q) {
    char b[129];
    snprintf(b, sizeof b, "W1 %ld %ld %ld ARM", long(s), long(e), long(q));
    return c.executeWifi(b, now);
  }
  Reply cmd(int32_t s, int32_t e, int32_t q, const char* body) {
    char b[192];
    snprintf(b, sizeof b, "W1 %ld %ld %ld %s", long(s), long(e), long(q), body);
    return c.executeWifi(b, now);
  }
  uint32_t now = 1000;
};
Rig* Rig::self = nullptr;

static void gatedOnImu() {
  Rig rig;
  rig.imu = false;
  rig.hello(11, 2, 1);
  rig.arm(11, 2, 2);
  Reply r = rig.cmd(11, 2, 3, "HOLD 60 90 200 1200");
  assert(!r.ok && !strcmp(r.reason, "IMU_UNAVAILABLE"));
  assert(!rig.c.yawMode());
  // A refused motion frame halts, which advances the epoch; the operator re-arms.
  rig.imu = true;
  assert(rig.hello(11, 3, 4).ok);
  assert(rig.arm(11, 3, 5).ok);
  r = rig.cmd(11, 3, 6, "HOLD 60 90 200 1200");
  assert(r.ok && !strcmp(r.reason, "HOLD"));
  assert(rig.c.yawMode() && rig.c.yawHold());
  assert(fabsf(rig.c.yawTargetDeg() - 9.0f) < 1e-4f);
  assert(rig.c.yawGoalSeq() == 6);
}

static void rangeChecks() {
  Rig rig;
  rig.hello(12, 2, 1);
  rig.arm(12, 2, 2);
  int32_t q = 3;
  // A hold below the rolling floor, or with an out-of-range bearing, is refused at the door; a
  // refusal halts (no output left running).
  for (const char* body : {"HOLD 20 0 200 1200", "HOLD 90 2000 200 1200",
                           "HOLD 201 0 200 1200"}) {
    Reply r = rig.cmd(12, 2, q++, body);
    assert(!r.ok && !strcmp(r.reason, "RANGE_OR_COMMAND"));
    assert(!rig.c.yawMode());
  }
}

static void renewalAndStop() {
  Rig rig;
  rig.hello(13, 2, 1);
  rig.arm(13, 2, 2);
  Reply r = rig.cmd(13, 2, 3, "HOLD 60 -450 200 1200");
  assert(r.ok && rig.c.yawTargetDeg() == -45.0f);
  // The regulator owns the output.
  assert(rig.c.yawDrive(-40, 40));
  assert(rig.left == -40 && rig.right == 40);
  // A renewal with the wrong goal sequence is TARGET_LOST, and a HOLD that loses it is halted:
  // its lease is its only authority. A finite goal behaves the other way round - a failed renewal
  // does not end it, because its own deadline governs (see finiteGoalOutlivesTheLease). The
  // refusal still tells the client it is refreshing something that is not running.
  rig.now = 1100;
  r = rig.cmd(13, 2, 4, "RENEWHOLD 99 200 1300");
  assert(!r.ok && !strcmp(r.reason, "TARGET_LOST"));
  assert(!rig.c.yawMode());
}

static void oneHoldAtATime() {
  Rig rig;
  rig.hello(13, 2, 1);
  rig.arm(13, 2, 2);
  assert(rig.cmd(13, 2, 3, "HOLD 60 -450 200 1200").ok);
  assert(rig.c.yawMode());
  // A second yaw target cannot take the carriage while a HOLD owns it.
  Reply r = rig.cmd(13, 2, 4, "HOLD 60 450 200 1200");
  assert(!r.ok && !strcmp(r.reason, "TARGET_ACTIVE"));
  // The refusal is a halt: the hold and the arm are both gone, and the operator says ARM again.
  assert(!rig.c.yawMode());
  assert(rig.arm(13, 3, 5).ok);
  r = rig.cmd(13, 3, 6, "HOLD 60 450 200 1200");
  assert(r.ok);
  rig.now = 1150;
  r = rig.cmd(13, 3, 7, "RENEWHOLD 6 200 1350");
  assert(r.ok && !strcmp(r.reason, "RENEWHOLD"));
  assert(rig.c.yawMode());
  // STOP is the operator's way out and must zero the output through the same path. It carries a
  // fresh epoch by contract: a stop that reuses the running epoch is STALE, never a stop.
  rig.now = 1250;
  r = rig.cmd(13, 4, 8, "STOP");
  assert(r.ok && !strcmp(r.reason, "STOP"));
  assert(!rig.c.yawMode());
  assert(rig.left == 0 && rig.right == 0);
}

static void imuLossClosesTheLoop() {
  Rig rig;
  rig.hello(14, 2, 1);
  rig.arm(14, 2, 2);
  Reply r = rig.cmd(14, 2, 3, "HOLD 60 0 200 1200");
  assert(r.ok);
  assert(rig.c.yawDrive(-50, 50));
  assert(rig.left == -50 && rig.right == 50);
  // One stale tick stops the wheels but keeps the goal: a hole shorter than the grace is not a dead
  // sensor, and one of those ended a real turn that had already reached 90.05 deg of 90.
  rig.imu = false;
  rig.now = 1100;
  rig.c.tick(rig.now);
  assert(rig.c.yawMode());
  assert(rig.left == 0 && rig.right == 0);
  assert(rig.c.yawAborts() == 0);
  // P7 (2026-11-25): the output cut comes from IMU_STALE_MS (300 ms, Config.h) and the goal is only
  // abandoned after YAW_IMU_GRACE_MS (500 ms), so the two cannot disagree about when the car is blind.
  // The grace must be strictly longer than the output-cut window.
  static_assert(YAW_IMU_GRACE_MS > IMU_STALE_MS,
                "a yaw goal must never be abandoned before its output is already cut");
  assert(YAW_IMU_GRACE_MS == 500);
  // A lease is at most 250 ms, so a 500 ms grace needs renewals to stay meaningful. Each renewal
  // deadline must stay within the lease ceiling measured from now.
  rig.now = 1100;
  assert(rig.cmd(14, 2, 4, "RENEWHOLD 3 250 1350").ok);
  rig.now = 1330;
  assert(rig.cmd(14, 2, 5, "RENEWHOLD 3 250 1580").ok);
  rig.now = 1350;
  rig.c.tick(rig.now);
  assert(rig.c.yawMode() && rig.c.yawAborts() == 0);
  assert(rig.left == 0 && rig.right == 0);
  rig.now = 1550;
  assert(rig.cmd(14, 2, 6, "RENEWHOLD 3 250 1800").ok);
  rig.now = 1599;
  rig.c.tick(rig.now);                     // 499 ms blind: still inside the grace
  assert(rig.c.yawMode() && rig.c.yawAborts() == 0);
  rig.now = 1600;
  rig.c.tick(rig.now);                     // exactly 500 ms blind: a lost sensor, goal abandoned
  assert(!rig.c.yawMode());
  assert(rig.c.yawAborts() == 1);
  assert(!strcmp(rig.c.yawReason(), "IMU_LOST"));
  assert(rig.left == 0 && rig.right == 0);
  // Not a hardware latch: the next IMU-bearing command is accepted again.
  rig.imu = true;
  // Sequence numbers continue past the renewals: a re-arm that reuses one is refused as STALE, and a
  // refused HELLO leaves the controller halted, which is a confusing way to fail.
  assert(rig.hello(14, 3, 7).ok);
  assert(rig.arm(14, 3, 8).ok);
  r = rig.cmd(14, 3, 9, "HOLD 60 300 200 1850");
  if (!r.ok) printf("re-arm HOLD refused: %s\n", r.reason);
  assert(r.ok && rig.c.yawMode());
}

static void holdParsesDecidegrees() {
  Rig rig;
  rig.hello(15, 2, 1);
  rig.arm(15, 2, 2);
  Reply r = rig.cmd(15, 2, 3, "HOLD 90 -123 200 1200");
  assert(r.ok && !strcmp(r.reason, "HOLD"));
  assert(rig.c.yawHold());
  assert(rig.c.yawBasePwm() == 90);
  assert(fabsf(rig.c.yawTargetDeg() + 12.3f) < 1e-4f);
}

static void drivePreempts() {
  Rig rig;
  rig.hello(16, 2, 1);
  rig.arm(16, 2, 2);
  assert(rig.cmd(16, 2, 3, "HOLD 60 900 200 1200").ok);
  assert(rig.c.yawDrive(-30, 30));
  rig.now = 1100;
  Reply r = rig.cmd(16, 2, 4, "DRIVE 60 60 200 1300");
  assert(r.ok && !strcmp(r.reason, "DRIVE"));
  assert(!rig.c.yawMode());
  assert(rig.left == 60 && rig.right == 60);
  // And a second yaw goal is refused while one is running. The DRIVE lease must lapse first.
  rig.now = 1400;
  assert(rig.hello(16, 3, 5).ok);
  assert(rig.arm(16, 3, 6).ok);
  assert(rig.cmd(16, 3, 7, "HOLD 60 100 200 1600").ok);
  r = rig.cmd(16, 3, 8, "HOLD 60 200 200 1600");
  assert(!r.ok && !strcmp(r.reason, "TARGET_ACTIVE"));
  assert(rig.c.yawTargetDeg() == 10.0f);
}

// A finite goal's ending, and what a dropped link does to it.
//
// This case used to assert that a TURN dies when its 250 ms lease expires. That was the old
// contract and it was wrong in practice: the command named its own end ("turn 180 deg"), so making
// the link the authority turned every lost packet into a stopped pivot. TURN is gone; the finite
// turn is ROT, and it carries the same rule: its own deadline bounds it, not the renewals.
//
// The rest of the safety posture carries the weight: STOP still ends it (checked below), a hardware
// fault still ends it, and the goal's own deadline still ends it.
static void finiteGoalOutlivesTheLease() {
  Rig rig;
  Reply r = rig.cmd(21, 2, 1, "ROT 180");
  assert(r.ok && !strcmp(r.reason, "ROT"));
  assert(rig.c.yawMode() && !rig.c.yawHold() && !rig.c.yawRun());
  assert(fabsf(rig.c.yawTargetDeg() - 180.0f) < .001f);
  assert(rig.c.yawDrive(-50, 50));
  // Past any lease, well inside the goal's own budget (4000 + 180*50 = 13000 ms): still turning.
  // Nothing was renewed, so this is exactly the case that used to stop the car.
  rig.now = 1250;
  rig.c.tick(rig.now);
  assert(rig.c.yawMode());
  // Past the goal deadline it stops, and it stops through the same halt() as everything else. That
  // deadline is the thing that replaced the lease: a turn is bounded by the motion it asked for.
  rig.now = 1000 + 14000;
  rig.c.tick(rig.now);
  assert(!rig.c.yawMode() && rig.left == 0 && rig.right == 0);
  assert(!strcmp(rig.c.yawReason(), "GOAL_EXPIRED"));
  // And the explicit STOP path is unchanged - it ends a live goal immediately, without waiting for
  // any deadline and without needing the goal to cooperate.
  Rig fresh;
  assert(fresh.cmd(31, 2, 1, "ROT 90").ok);
  assert(fresh.c.yawDrive(-50, 50));
  assert(fresh.cmd(31, 3, 2, "STOP").ok);
  assert(!fresh.c.yawMode() && fresh.left == 0 && fresh.right == 0);
  // Out-of-range rotations are still refused at the door.
  assert(!fresh.cmd(31, 4, 3, "ROT 400").ok);
  assert(!fresh.cmd(31, 4, 4, "ROT 0").ok);
}

int main() {
  finiteGoalOutlivesTheLease();
  gatedOnImu();
  rangeChecks();
  renewalAndStop();
  oneHoldAtATime();
  imuLossClosesTheLoop();
  holdParsesDecidegrees();
  drivePreempts();
  printf("yaw_command PASS\n");
  return 0;
}
