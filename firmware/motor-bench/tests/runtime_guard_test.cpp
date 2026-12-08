// Host checks for the B4 output-gate and interlock policies: pack-voltage compensation, thermal
// derating, I2C recovery cadence and the OTA precondition gate. These are pure functions; the pin
// and partition side of each is in motor_bench.ino / CommServices.h and needs hardware verification.
#include "../motor_bench/DriveProtection.h"
#include "../motor_bench/I2cHealth.h"
#include "../motor_bench/OtaGate.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

static void powercompTest() {
  // No fresh reading is no correction; a high pack is never reduced; a sagging pack is boosted but
  // capped, and the caller (output gate) still clamps to the PWM ceiling.
  assert(powercomp::factor(false, NAN) == 1.0f);
  assert(powercomp::factor(false, 8.0f) == 1.0f);
  assert(powercomp::factor(true, NAN) == 1.0f);
  assert(powercomp::factor(true, 12.6f) == 1.0f);
  assert(powercomp::factor(true, 11.1f) == 1.0f);
  assert(fabsf(powercomp::factor(true, 8.0f) - powercomp::kMaxBoost) < 1e-6f);
  assert(fabsf(powercomp::factor(true, 9.0f) - 1.23333f) < 1e-3f);
  assert(fabsf(powercomp::factor(true, 10.0f) - 1.11f) < 1e-4f);
  assert(powercomp::factor(true, -1.0f) == 1.0f);
}

static void thermalTest() {
  assert(thermal::pwmCeiling(NAN, 255) == 255);
  assert(thermal::pwmCeiling(20.0f, 255) == 255);
  assert(thermal::pwmCeiling(64.9f, 255) == 255);
  assert(thermal::pwmCeiling(65.0f, 255) == 150);
  assert(thermal::pwmCeiling(79.9f, 255) == 150);
  assert(thermal::pwmCeiling(80.0f, 255) == 0);
  // A degraded (120) ceiling is already lower than the warn ceiling; derating must not raise it.
  assert(thermal::pwmCeiling(70.0f, 120) == 120);
  assert(!thermal::stopRequired(NAN));
  assert(!thermal::stopRequired(79.9f));
  assert(thermal::stopRequired(80.0f));
}

static void i2cHealthTest() {
  i2chealth::Policy p;
  for (int i = 0; i < 4; ++i) assert(!p.failed(0)); // four failures are a hiccup, not a hang
  assert(p.failed(0));                              // fifth failure triggers the first reset
  assert(p.recoveries == 1);
  p.ok();
  for (int i = 0; i < 5; ++i) assert(!p.failed(1000)); // five more failures inside the 5 s cooldown
  assert(!p.failed(4999));
  assert(p.failed(5000));                              // cooldown elapsed; the pending reset runs
  assert(p.recoveries == 2);
  p.ok();
  for (int i = 0; i < 4; ++i) assert(!p.failed(10000)); // a fresh streak still needs five
  assert(p.failed(10000));
  assert(p.recoveries == 3);
}

static void otaGateTest() {
  otagate::Inputs in{};
  assert(!strcmp(otagate::check(in), "NONE"));
  in.uploadActive = true; assert(!strcmp(otagate::check(in), "OTA_BUSY"));
  in.uploadActive = false; in.motionOrOwnerActive = true;
  assert(!strcmp(otagate::check(in), "OTA_MOTION_OR_OWNER_ACTIVE"));
  in.motionOrOwnerActive = false;
  in.voltageFresh = true; in.voltageValid = true; in.busV = 6.5f;
  assert(!strcmp(otagate::check(in), "OTA_BATTERY_LOW"));
  in.busV = 6.6f; assert(!strcmp(otagate::check(in), "NONE"));
  in.voltageValid = false; assert(!strcmp(otagate::check(in), "NONE")); // unknown is not low
  in.voltageFresh = false; in.voltageValid = true; in.busV = 5.0f;
  assert(!strcmp(otagate::check(in), "NONE")); // a stale reading cannot veto an upload forever
}

int main() {
  powercompTest();
  thermalTest();
  i2cHealthTest();
  otaGateTest();
  puts("runtime_guard_test PASS: voltage compensation, thermal derate, I2C recovery, OTA interlock");
}
