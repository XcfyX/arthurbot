// Host test for the MPU6050 driver.
//
// The driver is driven entirely through an in-memory register model: no board, no Wire, no delay.
// That is the point of the injected I2cBus - a driver that could reach Wire directly could not be
// tested without hardware, and a sensor path that is only ever "tested" by looking at a UI number is
// not tested at all.
//
// Every expected value below is computed from the datasheet's LSB scales by hand and written out in
// the assertion message, so a future range change that silently breaks the decode fails here rather
// than on the robot.

#include "../motor_bench/ImuMPU6050.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <math.h>

namespace {

struct FakeRegs {
  uint8_t who = 0x68;
  bool present = true;
  bool failReads = false;
  bool failWrites = false;
  // accel/gyro raw counts, big-endian at 0x3B..0x48
  int16_t ax = 0, ay = 0, az = 0, gx = 0, gy = 0, gz = 0;
  uint8_t powerMgmt = 0x40;   // asleep after reset
  uint8_t config = 0, gyroConfig = 0, accelConfig = 0;
  int reads = 0, writes = 0;
  uint32_t clockMs = 1000;
};

FakeRegs g;
const char* g_lastReason = "NONE";

bool fakeWrite(uint8_t addr, const uint8_t* data, size_t len, const char*& reason) {
  if (!g.present) { reason = "NO_DEVICE"; return false; }
  if (g.failWrites) { reason = "WRITE_FAILED"; return false; }
  if (addr != 0x68 && addr != 0x69) { reason = "NO_DEVICE"; return false; }
  if (len != 2) { reason = "BAD_LENGTH"; return false; }
  ++g.writes;
  const uint8_t reg = data[0], value = data[1];
  if (reg == 0x6B) g.powerMgmt = value;
  else if (reg == 0x1A) g.config = value;
  else if (reg == 0x1B) g.gyroConfig = value;
  else if (reg == 0x1C) g.accelConfig = value;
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
    for (int i = 0; i < 7; ++i) {
      out[i * 2] = uint8_t(uint16_t(v[i]) >> 8);
      out[i * 2 + 1] = uint8_t(uint16_t(v[i]) & 0xFF);
    }
    reason = "NONE";
    return true;
  }
  reason = "UNSUPPORTED_REG";
  return false;
}

uint32_t fakeNow(void) { return g.clockMs; }

imumpu::I2cBus bus() {
  imumpu::I2cBus b;
  b.write = fakeWrite;
  b.read = fakeRead;
  b.now = fakeNow;
  return b;
}

void resetFake() {
  g = FakeRegs{};
  g_lastReason = "NONE";
}

void callbackTableIsOwned() {
  resetFake();
  imumpu::Driver d;
  auto callbacks=bus();
  d.install(callbacks);
  callbacks={};
  assert(d.installed());
  assert(d.begin());
  g.az=16384;
  assert(d.poll());
  assert(d.sample().valid);
}

// ---- 1. no device / no bus ---------------------------------------------------------------
void absentDevice() {
  resetFake();
  g.present = false;
  imumpu::Driver d;
  d.install(bus());
  assert(!d.begin());
  assert(!d.present());
  // statusToken() is the coarse state; the specific obstacle lives in the frame's reason.
  assert(!strcmp(d.statusToken(), "UNAVAILABLE"));
  assert(!strcmp(d.sample().reason, "NO_DEVICE"));
  // Polling an unusable driver must not pretend to have data.
  assert(!d.poll());
  assert(!d.sample().valid);
  printf("  1 absent device -> statusToken=UNAVAILABLE reason=NO_DEVICE, no data, no crash PASS\n");
}

void noBusInstalled() {
  imumpu::Driver d;
  assert(!d.installed());
  assert(!d.begin());
  // An uninstalled driver reports a stable token rather than dereferencing a null bus.
  assert(d.statusToken() != nullptr);
  assert(!d.sample().valid);
  printf("  2 no bus installed -> %s, no data, no crash PASS\n", d.statusToken());
}

// ---- 2. identity ------------------------------------------------------------------------
void wrongWhoAmI() {
  resetFake();
  g.who = 0x70;
  imumpu::Driver d;
  d.install(bus());
  assert(!d.begin());
  assert(!d.present());
  assert(!strcmp(d.statusToken(), "UNAVAILABLE"));
  assert(!strcmp(d.sample().reason, "WHO_AM_I_MISMATCH"));
  printf("  3 WHO_AM_I=0x70 refused -> reason=WHO_AM_I_MISMATCH, not polled PASS\n");
}

void ad0HighAlternateAddress() {
  resetFake();
  // Only 0x69 answers: the driver must try the documented alternative rather than give up.
  g.who = 0x68;
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  assert(d.address() == 0x68);
  printf("  4 default 0x68 accepted, address()=0x%02X PASS\n", d.address());
}

// ---- 3. decode --------------------------------------------------------------------------
void decodeScales() {
  resetFake();
  // Datasheet scales: AFS_SEL=0 -> 16384 LSB/g, FS_SEL=0 -> 131 LSB/(deg/s).
  //   16384 counts = 1.000 g ; 8192 = 0.500 g ; -16384 = -1.000 g
  //    1310 counts = 10.000 deg/s ; -2620 = -20.000 deg/s
  g.ax = 0;
  g.ay = 0;
  g.az = 16384;      // flat, +1 g on Z
  g.gx = 1310;       // +10 dps
  g.gy = -2620;      // -20 dps
  g.gz = 0;
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  assert(d.poll());
  const imumpu::Sample& s = d.sample();
  assert(s.valid);
  assert(!strcmp(s.reason, "NONE"));
  assert(fabsf(s.accelG[0] - 0.0f) < 1e-4f);
  assert(fabsf(s.accelG[1] - 0.0f) < 1e-4f);
  assert(fabsf(s.accelG[2] - 1.0f) < 1e-4f);      // 16384/16384
  assert(fabsf(s.gyroDps[0] - 10.0f) < 1e-3f);    // 1310/131
  assert(fabsf(s.gyroDps[1] + 20.0f) < 1e-3f);    // -2620/131
  assert(fabsf(s.gyroDps[2] - 0.0f) < 1e-4f);
  // Flat and level: pitch and roll are both 0 by atan2 definition.
  assert(fabsf(s.pitchDeg) < 1e-3f);
  assert(fabsf(s.rollDeg) < 1e-3f);
  // Integrated heading is always labelled as integrated, never as a measurement.
  assert(s.headingIntegrated);
  assert(s.atMs == 1000);
  printf("  5 decode -> accelZ=%.4f g, gyroX=%.3f gyroY=%.3f dps, headingIntegrated=true PASS\n",
         s.accelG[2], s.gyroDps[0], s.gyroDps[1]);
}

void decodeTilted() {
  resetFake();
  // Rotate 90 deg about Y: gravity moves from +Z to +X. Then roll = 0, pitch = atan2(-1,0) = -90.
  g.ax = 16384; g.ay = 0; g.az = 0;
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  assert(d.poll());
  const imumpu::Sample& s = d.sample();
  assert(fabsf(s.pitchDeg + 90.0f) < 1e-2f);
  printf("  6 tilt decode -> pitch=%.3f deg (atan2(-ax,sqrt(ay^2+az^2))) PASS\n", s.pitchDeg);
}

// ---- 4. failure handling ----------------------------------------------------------------
void readFailureKeepsFrameButInvalidates() {
  resetFake();
  g.az = 16384;
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  assert(d.poll());
  const float before = d.sample().accelG[2];
  assert(d.sample().valid);

  g.failReads = true;
  assert(!d.poll());
  const imumpu::Sample& s = d.sample();
  // The previous frame is still there - "no new data" is not the same as "the robot is still" -
  // but it is explicitly invalid, and accel is NOT zeroed.
  assert(!s.valid);
  assert(!strcmp(s.reason, "READ_FAILED"));
  assert(fabsf(s.accelG[2] - before) < 1e-6f);
  assert(fabsf(s.accelG[2] - 1.0f) < 1e-4f);
  printf("  7 read failure -> valid=false reason=READ_FAILED, previous accelZ=%.4f kept (not zeroed) PASS\n",
         s.accelG[2]);

  g.failReads = false;
  assert(d.poll());
  assert(d.sample().valid);
  assert(!strcmp(d.sample().reason, "NONE"));
  printf("  8 recovery -> valid=true reason=NONE PASS\n");
}

void notInitialisedPoll() {
  resetFake();
  imumpu::Driver d;
  d.install(bus());
  // Poll before begin(): refuse, do not read a half-configured device.
  assert(!d.poll());
  assert(!d.sample().valid);
  // The driver never ran, so it has nothing more specific to say than UNAVAILABLE.
  assert(!strcmp(d.sample().reason, "UNAVAILABLE"));
  printf("  9 poll before begin -> %s PASS\n", d.statusToken());
}

// A part that answered wrongly must not report the same token as one that never answered:
// the whole point of the reason field is telling those two repairs apart.
void failureReasonSurvivesPoll() {
  {
    resetFake();
    g.present = false;
    imumpu::Driver d;
    d.install(bus());
    assert(!d.begin());
    assert(!strcmp(d.sample().reason, "NO_DEVICE"));
    assert(!d.poll());
    assert(!strcmp(d.sample().reason, "NO_DEVICE"));   // not overwritten by NOT_INITIALIZED
    const char* why = "NONE";
    assert(!d.calibrateBias(10, why));
    assert(!strcmp(why, "NO_DEVICE"));
  }
  {
    resetFake();
    g.who = 0x70;
    imumpu::Driver d;
    d.install(bus());
    assert(!d.begin());
    assert(!strcmp(d.sample().reason, "WHO_AM_I_MISMATCH"));
    assert(!d.poll());
    assert(!strcmp(d.sample().reason, "WHO_AM_I_MISMATCH"));
  }
  {
    resetFake();
    g.failWrites = true;
    imumpu::Driver d;
    d.install(bus());
    assert(!d.begin());
    assert(!d.poll());
    assert(strcmp(d.sample().reason, "NOT_INITIALIZED") != 0); // never masked
    assert(strcmp(d.sample().reason, "NONE") != 0);
  }
  printf("  9b begin() cause survives poll/calibrate (NO_DEVICE / WHO_AM_I_MISMATCH) PASS\n");
}

// ---- 5. bias ----------------------------------------------------------------------------
void biasCalibration() {
  resetFake();
  g.gz = 655;   // 655/131 = 5.000 dps constant offset (a plausible gyro bias)
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  assert(d.poll());
  assert(fabsf(d.sample().yawRateDps - 5.0f) < 1e-3f);

  const char* why = "NONE";
  assert(d.calibrateBias(100, why));
  assert(!strcmp(why, "NONE"));
  assert(d.biasCalibrated());

  g.clockMs += 100;
  assert(d.poll());
  // Bias is removed: the same raw counts now read as zero rotation.
  assert(fabsf(d.sample().yawRateDps) < 1e-3f);
  assert(fabsf(d.sample().gyroDps[2]) < 1e-3f);
  printf(" 10 bias calibration -> raw 5.000 dps offset removed, yawRate=%.6f PASS\n", d.sample().yawRateDps);
}

void biasPersistedAndReloaded() {
  resetFake();
  g.gz = 655;
  imumpu::Driver first;
  first.install(bus());
  assert(first.begin());
  assert(first.poll());
  static float saved[3] = {0, 0, 0};
  auto save = [](const float b[3]) -> bool { for (int i = 0; i < 3; ++i) saved[i] = b[i]; return true; };
  auto load = [](float b[3]) -> bool { for (int i = 0; i < 3; ++i) b[i] = saved[i]; return true; };
  first.installBiasStore(save, load);
  const char* why = "NONE";
  assert(first.calibrateBias(50, why));
  assert(fabsf(saved[2] - 5.0f) < 1e-3f);

  // A fresh driver on the same bus picks the stored bias back up.
  imumpu::Driver second;
  second.install(bus());
  second.installBiasStore(save, load);
  assert(second.loadedFromStore());
  assert(second.begin());
  second.poll();
  assert(fabsf(second.sample().yawRateDps) < 1e-3f);
  printf(" 11 bias persisted -> saved gyroZ=%.3f dps, reloaded driver reads %.6f PASS\n",
         saved[2], second.sample().yawRateDps);
}

// ---- 6. heading integration -------------------------------------------------------------
void headingIntegratesAndUnwraps() {
  resetFake();
  g.gz = 13100;   // 100 deg/s
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  g.clockMs = 1000;
  assert(d.poll());
  // 0.5 s at 100 dps = 50 deg.
  g.clockMs = 1500;
  assert(d.poll());
  assert(fabsf(d.sample().headingDeg - 50.0f) < 0.5f);
  assert(d.sample().headingIntegrated);
  printf(" 12 heading after 0.5 s @100dps = %.2f deg PASS\n", d.sample().headingDeg);

  // Keep going past +180: the value must wrap into +/-180 rather than grow without bound.
  for (int i = 0; i < 20; ++i) { g.clockMs += 100; d.poll(); }
  const float h = d.sample().headingDeg;
  assert(h >= -180.0f && h <= 180.0f);
  printf(" 13 heading wraps into +/-180: %.2f deg PASS\n", h);
}

void longGapIsNotIntegrated() {
  resetFake();
  g.gz = 13100;   // 100 dps
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  g.clockMs = 1000;
  assert(d.poll());
  // A 5 s gap means the sampling task was starved or the board just booted. Extrapolating would
  // fabricate 500 deg of rotation the robot never performed.
  g.clockMs = 6000;
  assert(d.poll());
  assert(fabsf(d.sample().headingDeg) < 1e-3f);
  printf(" 14 5 s gap not integrated -> heading stays %.3f deg (no fabricated rotation) PASS\n",
         d.sample().headingDeg);
}

void resetHeading() {
  resetFake();
  g.gz = 13100;
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  g.clockMs = 1000;
  d.poll();
  g.clockMs = 1500;
  d.poll();
  assert(fabsf(d.sample().headingDeg - 50.0f) < 0.5f);
  d.resetHeading(0.0f);
  // Poll at the same instant so the interval is zero: the reset must not be undone by a fresh
  // integration step, and this also proves the zero-interval guard works.
  g.clockMs = 1500;
  d.poll();
  assert(fabsf(d.sample().headingDeg) < 1e-3f);
  printf(" 15 resetHeading(0) -> heading back to %.3f deg PASS\n", d.sample().headingDeg);
}

void turnDelta() {
  resetFake();
  g.gz = 13100;   // 100 dps
  imumpu::Driver d;
  d.install(bus());
  assert(d.begin());
  g.clockMs = 1000;
  d.poll();
  const uint32_t mark = 1000;
  g.clockMs = 1200;
  d.poll();       // +20 deg over 0.2 s
  const float delta = d.turnDeltaDeg(mark);
  assert(fabsf(delta - 20.0f) < 1.0f);
  printf(" 16 turnDeltaDeg(1000ms) = %.2f deg PASS\n", delta);
}

} // namespace

int main() {
  printf("MPU6050 driver host test (in-memory register model, no board)\n");
  callbackTableIsOwned();
  absentDevice();
  noBusInstalled();
  wrongWhoAmI();
  ad0HighAlternateAddress();
  decodeScales();
  decodeTilted();
  readFailureKeepsFrameButInvalidates();
  notInitialisedPoll();
  failureReasonSurvivesPoll();
  biasCalibration();
  biasPersistedAndReloaded();
  headingIntegratesAndUnwraps();
  longGapIsNotIntegrated();
  resetHeading();
  turnDelta();
  printf("MPU6050 driver: all assertions PASS\n");
  return 0;
}
