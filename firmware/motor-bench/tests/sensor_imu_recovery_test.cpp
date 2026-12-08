// W11 (2026-12-02): the IMU recovery path that the 2026-12-01 zero-frame fault exposed.
//
// Three separate facts are pinned here, each of which was wrong before this change:
//   1. A present part with one bad frame is still present. `imuPresent` is the lifecycle fact
//      (WHO_AM_I answered, registers configured), not "the last frame was valid"; deriving it
//      from statusToken() made a zero-frame fault read as an absent module.
//   2. `begin()` short-circuits on begun_ once it has succeeded, so it can never repair a part
//      that answered I2C but fell back to its reset state (PWR_MGMT_1=0x40 SLEEP, outputs zero).
//      `reinit()` must not short-circuit, must wake the part, and must only report success after it
//      has decoded a usable frame.
//   3. The retry budget: a sustained fault earns at most three repair attempts at 5 s / 15 s / 60 s,
//      a healthy frame clears the budget, and an exhausted budget stops retrying.
//
// Everything runs against the in-memory register model from sensor_imu_test.cpp; no board, no Wire.

#include "../motor_bench/Config.h"
#include "../motor_bench/SensorBus.h"
#include "../motor_bench/ImuMPU6050.h"
#ifdef NDEBUG
#error Tests require active assertions
#endif
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <math.h>

namespace {

// ---------------------------------------------------------------------------------------------
// Register model. `asleep` is the state the 2026-12-01 part was found in: it answers WHO_AM_I and
// ACKs writes, but every output register reads zero because PWR_MGMT_1 still has SLEEP set.
struct Fake {
  uint8_t who = 0x68;
  bool present = true;
  bool failReads = false;
  bool failWrites = false;
  bool asleep = false;          // reset state: outputs read zero
  bool stuckZero = false;      // answers and ACKs, but never converts (no wake can help)
  uint32_t nowMs = 1000;
  uint32_t wakeReadyAt = 0;     // first millisecond a conversion can be read after waking
  int16_t ax = 0, ay = 0, az = 16384, gx = 0, gy = 0, gz = 0;
  int writes = 0;
  int pwrWrites = 0;
  int reads = 0;
  const char* lastReason = "NONE";
};

Fake g;

bool fakeWrite(uint8_t addr, const uint8_t* data, size_t len, const char*& reason) {
  if (!g.present) { reason = "NO_DEVICE"; return false; }
  if (g.failWrites) { reason = "WRITE_FAILED"; return false; }
  if (addr != 0x68 && addr != 0x69) { reason = "NO_DEVICE"; return false; }
  if (len != 2) { reason = "BAD_LENGTH"; return false; }
  ++g.writes;
  const uint8_t reg = data[0], value = data[1];
  if (reg == 0x6B) {
    ++g.pwrWrites;
    if (value == 0x00 && g.asleep) {
      // The documented wake step: SLEEP clears and the first conversion is not immediate.
      g.asleep = false;
      g.wakeReadyAt = g.nowMs + 5;
    }
  }
  reason = "NONE";
  return true;
}

bool fakeRead(uint8_t addr, uint8_t reg, uint8_t* out, size_t len, const char*& reason) {
  if (!g.present) { reason = "NO_DEVICE"; return false; }
  if (g.failReads) { reason = "READ_FAILED"; return false; }
  if (addr != 0x68 && addr != 0x69) { reason = "NO_DEVICE"; return false; }
  ++g.reads;
  if (reg == 0x75) { out[0] = g.who; reason = "NONE"; return true; }
  if (reg == 0x3B && len == 14) {
    const int16_t v[7] = {g.ax, g.ay, g.az, 0, g.gx, g.gy, g.gz};
    const bool quiet = g.asleep || g.stuckZero || g.nowMs < g.wakeReadyAt;
    for (int i = 0; i < 7; ++i) {
      out[i * 2] = quiet ? 0 : uint8_t(uint16_t(v[i]) >> 8);
      out[i * 2 + 1] = quiet ? 0 : uint8_t(uint16_t(v[i]) & 0xFF);
    }
    reason = "NONE";
    return true;
  }
  reason = "UNSUPPORTED_REG";
  return false;
}

// millis() advances by one per call so the driver's bounded settle loop finishes quickly and
// deterministically. A stub that never advances is covered by the loop's iteration cap, not here.
uint32_t fakeNow() {
  ++g.nowMs;
  return g.nowMs;
}

imumpu::I2cBus bus() {
  imumpu::I2cBus b;
  b.write = fakeWrite;
  b.read = fakeRead;
  b.now = fakeNow;
  return b;
}

::I2cBus serviceBus() {
  ::I2cBus b = {fakeWrite, fakeRead, fakeNow};
  return b;
}

void resetFake() {
  g = Fake{};
}

// ---------------------------------------------------------------------------------------------
// 1. fault token / presence

void tokenFollowsTheLastFrameNotTheLifecycle() {
  resetFake();
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  assert(!strcmp(d.statusToken(), "OK"));
  assert(!strcmp(d.faultToken(), "OK"));         // begin() clears the default "UNAVAILABLE"

  assert(d.poll());
  assert(!strcmp(d.statusToken(), "OK"));
  assert(!strcmp(d.faultToken(), "OK"));

  // A present part that starts returning its reset-state zero frame.
  g.asleep = true;
  assert(!d.poll());
  assert(d.present());
  assert(!strcmp(d.statusToken(), "IMU_ZERO_FRAME"));
  assert(!strcmp(d.faultToken(), "IMU_ZERO_FRAME"));
  assert(!strcmp(d.sample().reason, "IMU_ZERO_FRAME"));

  // A transport failure names its own cause, and a good frame clears it again.
  g.asleep = false;
  g.failReads = true;
  assert(!d.poll());
  assert(!strcmp(d.statusToken(), "READ_FAILED"));
  assert(!strcmp(d.faultToken(), "READ_FAILED"));
  g.failReads = false;
  assert(d.poll());
  assert(!strcmp(d.statusToken(), "OK"));
  assert(!strcmp(d.faultToken(), "OK"));

  // Never answered at all is the only case that reports UNAVAILABLE.
  imumpu::Driver absent;
  absent.install(bus());
  resetFake();
  g.present = false;
  assert(!absent.begin());
  assert(!strcmp(absent.statusToken(), "UNAVAILABLE"));
  puts("PASS W11 fault token: present+invalid keeps the frame cause, UNAVAILABLE only when absent");
}

void publishedPresenceIsTheLifecycleFact() {
  resetFake();
  motorbus::SensorService service;
  assert(service.beginImu(serviceBus()));
  service.sampleImu();
  service.publish();
  assert(service.snapshot().imuPresent);
  assert(service.snapshot().imuValid);
  assert(!strcmp(service.snapshot().imuFaultToken, "OK"));
  assert(service.snapshot().imuAtMs != 0);
  const uint32_t firstAt = service.snapshot().imuAtMs;

  // The exact telemetry contradiction of 2026-12-01: imuPresent:false beside reason ZERO_FRAME.
  g.asleep = true;
  assert(!service.sampleImu());
  service.publish();
  const motorbus::Snapshot& s = service.snapshot();
  assert(s.imuPresent);
  assert(!s.imuValid);
  assert(!strcmp(s.imuReason, "IMU_ZERO_FRAME"));
  assert(!strcmp(s.imuFaultToken, "IMU_ZERO_FRAME"));
  // The frame timestamp stops advancing, so the frame age is a real age, not the snapshot's.
  assert(s.imuAtMs == firstAt);
  puts("PASS W11 publish: imuPresent stays true through a zero-frame fault (reason still ZERO_FRAME)");
}

// ---------------------------------------------------------------------------------------------
// 2. reinit releases the begun_ short-circuit

void reinitRepairsAResetPart() {
  resetFake();
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());

  // begin() is still allowed to short-circuit: calling it again must not touch the bus.
  const int writesAfterBegin = g.writes;
  const int pwrAfterBegin = g.pwrWrites;
  assert(d.begin());
  assert(g.writes == writesAfterBegin);
  assert(g.pwrWrites == pwrAfterBegin);

  // The part browns out: registers back to the reset state, outputs all zero.
  g.asleep = true;
  assert(!d.poll());
  assert(!strcmp(d.statusToken(), "IMU_ZERO_FRAME"));

  // begin() cannot help (that was the W11 bug) ...
  assert(d.begin());
  assert(g.writes == writesAfterBegin);
  assert(!strcmp(d.statusToken(), "IMU_ZERO_FRAME"));

  // ... reinit() must. It re-probes, wakes with PWR_MGMT_1=0x00, reconfigures, and only reports
  // success after decoding a usable frame.
  assert(d.reinit());
  assert(g.writes > writesAfterBegin);
  assert(g.pwrWrites >= pwrAfterBegin + 2);
  assert(d.sample().valid);
  assert(!strcmp(d.statusToken(), "OK"));
  assert(!strcmp(d.faultToken(), "OK"));
  assert(d.sample().atMs != 0);
  puts("PASS W11 reinit: begun_ no longer blocks the forced wake/reconfigure/verify path");
}

void reinitFailsWhenThePartNeverConverts() {
  resetFake();
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  g.stuckZero = true;              // answers I2C, never converts, and no wake will help
  assert(!d.poll());
  assert(!d.reinit());
  // The part answered and accepted the writes, so it is still present; what failed is the frame.
  assert(d.present());
  assert(!d.sample().valid);
  assert(!strcmp(d.faultToken(), "IMU_ZERO_FRAME"));
  puts("PASS W11 reinit: a part that never converts fails verification without being declared absent");
}

void reinitReportsAMissingPart() {
  resetFake();
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  g.present = false;               // unplugged after a good start
  assert(!d.reinit());
  assert(!d.present());
  assert(!strcmp(d.statusToken(), "UNAVAILABLE"));
  puts("PASS W11 reinit: a vanished part clears presence (statusToken UNAVAILABLE)");
}

// ---------------------------------------------------------------------------------------------
// 3. retry budget

void budgetBacksOffAndStops() {
  motorbus::ImuRecovery r;
  r.arm(1000);
  assert(!r.due(true, true, 0, true, 1000));                 // healthy: nothing to do
  assert(!r.due(true, false, 500, true, 1000));              // a 500 ms hole is not a repair trigger
  assert(!r.due(true, false, 1999, true, 1000));
  assert(!r.due(true, false, motorbus::ImuRecovery::kInvalidHoldMs, true, 5000));  // 4 s after arm: too soon
  assert(r.due(true, false, motorbus::ImuRecovery::kInvalidHoldMs, true, 6000));    // 5 s: first attempt
  assert(!r.due(true, false, 5000, false, 6000));            // never while output is live

  r.record(false, 6000);
  assert(r.attempts == 1);
  assert(!r.due(false, false, 0, true, 20000));              // 14 s after the failure: short of 15 s
  assert(r.due(false, false, 0, true, 21000));               // 15 s: second attempt

  r.record(false, 21000);
  assert(r.attempts == 2);
  assert(!r.due(false, false, 0, true, 80000));              // short of 60 s
  assert(r.due(false, false, 0, true, 81000));               // third attempt

  r.record(false, 81000);
  assert(r.attempts == 3);
  assert(r.exhausted());
  assert(!r.due(false, false, 0, true, 1000000));

  // A healthy frame clears the budget, so a repair that verified late is not charged later.
  r.record(true, 1000000);
  assert(!r.exhausted() && r.attempts == 0);
  assert(r.due(true, false, 5000, true, 1010000));
  puts("PASS W11 budget: 2 s hold, 5/15/60 s gaps, 3 failures exhaust, a good frame clears");
}

// ---------------------------------------------------------------------------------------------
// 4. frame age

void frameAgeIsTheFrameTimestamp() {
  uint32_t age = 0;
  assert(imumpu::frameAgeMs(1000, 1300, age));
  assert(age == 300);
  assert(!imumpu::frameAgeMs(0, 100000, age));   // never stamped: unknown, not "ms since boot"
  assert(imumpu::frameAgeMs(0xFFFFFFF0u, 0x10u, age));
  assert(age == 0x20u);                          // unsigned difference across the wrap

  imumpu::Sample s;
  s.atMs = 5000;
  assert(imumpu::frameAgeMs(s.atMs, 5120, age) && age == 120);
  puts("PASS W11 imuAgeMs: millis()-atMs incl. 32-bit wrap, null while never stamped");
}

}  // namespace

int main() {
  tokenFollowsTheLastFrameNotTheLifecycle();
  publishedPresenceIsTheLifecycleFact();
  reinitRepairsAResetPart();
  reinitFailsWhenThePartNeverConverts();
  reinitReportsAMissingPart();
  budgetBacksOffAndStops();
  frameAgeIsTheFrameTimestamp();
  puts("W11 IMU recovery suite OK");
  return 0;
}
