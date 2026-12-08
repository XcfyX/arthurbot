// P7/P8 pinning (2026-11-25).
//
// P7 has two halves and they are checked differently because they live in different places:
//   * the 500 ms yaw-abandon boundary is real Controller code (Safety.h), so it is driven here
//     through a Controller exactly as the firmware drives it;
//   * the 300 ms output cut is the production imumpu::frameUsable() in ImuFreshness.h, the exact
//     predicate the sketch's imuReady()/imuRead() call. It is driven here with a real
//     imumpu::Sample instead of being matched as source text.
// P8 is a policy object (fwretry::Budget) and is exercised directly.
//
// The device behaviour (a long I2C hole cutting the output, a rebind actually returning a sensor)
// is "仅经单测验证，待实车地面复测".
#include "../motor_bench/Safety.h"   // pulls in Config.h; both are Arduino-free and host-compilable
#include "../motor_bench/ImuFreshness.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

namespace {

// P7: the output cut must be strictly EARLIER than the goal abandonment, or a yaw goal would be
// thrown away while its wheels were already allowed to draw current on a frozen gyro frame.
void imuWindowsOrdered() {
  assert(IMU_STALE_MS == 300);                       // 150 -> 300
  assert(motorbench::YAW_IMU_GRACE_MS == 500);       // 300 -> 500
  assert(motorbench::YAW_IMU_GRACE_MS > IMU_STALE_MS);
  // The grace is long enough to survive a realistic Wi-Fi hole (the documented 150 ms hole plus one
  // more 100 ms sample period) and short enough that a slow crawl cannot travel far while blind.
  assert(motorbench::YAW_IMU_GRACE_MS >= 2 * IMU_STALE_MS - 100);
  // The output-cut window itself must cover at least several 5 ms IMU periods: 300 ms is 60 frames,
  // 150 ms was only 30 and a single late I2C transaction ended real turns.
  assert(IMU_STALE_MS >= 40 * 5u);
}

// The real output-cut predicate: imumpu::frameUsable() is what the sketch's imuReady()/imuRead()
// call. Driving it here (not matching source text) means editing the production rule reddens the
// suite, and the 300 ms / atMs==0 boundaries are evaluated by the same code the wheels trust.
void outputCutPredicateIsReal() {
  imumpu::Sample s;
  s.valid = true;
  s.atMs = 1000;
  assert(imumpu::frameUsable(s, 1299));
  assert(imumpu::frameUsable(s, 1300));              // exactly 300 ms: still usable
  assert(!imumpu::frameUsable(s, 1301));             // 301 ms: the output is cut
  // A frame with no sampled timestamp is never fresh, even when `valid` was set by a caller that
  // forgot to stamp it.
  s.atMs = 0;
  assert(!imumpu::frameUsable(s, 0));
  assert(!imumpu::frameUsable(s, 100));
  // A failed read must stay unusable regardless of age.
  s.atMs = 1000;
  s.valid = false;
  assert(!imumpu::frameUsable(s, 1000));
  // millis() wrap: age is unsigned and stays small across the wrap.
  s.valid = true;
  s.atMs = 0xFFFFFF00u;
  assert(imumpu::frameUsable(s, uint32_t(0xFFFFFF00u + 300)));   // "now" wrapped to 0x2C
}

// The Controller half: 499 ms of a silent probe keeps the goal (wheels already cut), 500 ms
// abandons it. This is the real tick(), not a copied comparison.
struct YawRig {
  motorbench::Controller c;
  int left = 0, right = 0;
  bool imu = true;
  uint32_t now = 1000;
  static YawRig* self;
  static bool output(int l, int r, int) { self->left = l; self->right = r; return true; }
  static bool probe() { return self->imu; }
  YawRig() : c(output, true, 255, 0, 250) {
    self = this;
    c.yawInterface(probe);
    c.halt();
  }
  motorbench::Reply cmd(int32_t s, int32_t e, int32_t q, const char* body) {
    char b[192];
    snprintf(b, sizeof b, "W1 %ld %ld %ld %s", long(s), long(e), long(q), body);
    return c.executeWifi(b, now);
  }
};
YawRig* YawRig::self = nullptr;

void yawGraceBoundaryIsReal() {
  YawRig rig;
  assert(rig.cmd(21, 2, 1, "HELLO").ok);
  assert(rig.cmd(21, 2, 2, "ARM").ok);
  assert(rig.cmd(21, 2, 3, "TURN 90 40 200 1200").ok);
  assert(rig.c.yawDrive(-50, 50));
  rig.imu = false;
  rig.now = 1100;
  rig.c.tick(rig.now);
  assert(rig.c.yawMode() && rig.c.yawAborts() == 0);
  assert(rig.left == 0 && rig.right == 0);            // output cut on the first stale tick
  rig.now = 1100; assert(rig.cmd(21, 2, 4, "RENEWTURN 3 250 1350").ok);
  rig.now = 1330; assert(rig.cmd(21, 2, 5, "RENEWTURN 3 250 1580").ok);
  rig.now = 1550; assert(rig.cmd(21, 2, 6, "RENEWTURN 3 250 1800").ok);
  rig.now = 1599;
  rig.c.tick(rig.now);                                // 499 ms blind: still inside the grace
  assert(rig.c.yawMode() && rig.c.yawAborts() == 0);
  rig.now = 1600;
  rig.c.tick(rig.now);                                // exactly 500 ms blind: IMU_LOST
  assert(!rig.c.yawMode() && rig.c.yawAborts() == 1);
  assert(!strcmp(rig.c.yawReason(), "IMU_LOST"));
  assert(rig.left == 0 && rig.right == 0);
  puts("PASS P7 IMU windows (stale 300 ms, grace 500 ms, real tick boundary, production predicate)");
}

// P8: the sensor rebind cadence. 30 s, five attempts, success clears the budget. The sketch owns the
// begin() calls; this pins the policy object they are gated on.
void sensorRebindCadence() {
  fwretry::Budget imu{30000, 5}, power{30000, 5};
  imu.arm(1000); power.arm(1000);
  // Present sensor: no retry, no attempt spent.
  assert(!imu.due(false, true, 60000));
  // Missing sensor while the car is idle: retry at the 30 s cadence.
  assert(!imu.due(true, true, 30999));
  assert(imu.due(true, true, 31000));
  imu.record(false, 31000);
  assert(imu.attempts == 1);
  assert(!imu.due(true, true, 60999));               // 29999 ms: just short of the cadence
  assert(imu.due(true, true, 61000));                // exactly 30 s: due (inclusive)
  // A moving car must never be poked: begin() takes the I2C bus.
  assert(!imu.due(true, false, 120000));
  // Success clears the streak so a later disconnect is retried again rather than ignored.
  imu.record(true, 61000);
  assert(!imu.exhausted() && imu.attempts == 0);
  assert(imu.due(true, true, 91002));
  // Five failures and the streak is spent: the sketch logs FAILED and stops poking the bus, and the
  // sensor simply stays absent (not fatal) until the next reboot or a successful read.
  power.record(false, 31000); power.record(false, 61000);
  power.record(false, 91000); power.record(false, 121000); power.record(false, 151000);
  assert(power.exhausted());
  assert(!power.due(true, true, 900000));
  puts("PASS P8 sensor rebind cadence (30 s, 5 attempts, success clears, never during motion)");
}

}  // namespace

int main() {
  imuWindowsOrdered();
  outputCutPredicateIsReal();
  yawGraceBoundaryIsReal();
  sensorRebindCadence();
  puts("P7/P8 threshold windows OK");
  return 0;
}
