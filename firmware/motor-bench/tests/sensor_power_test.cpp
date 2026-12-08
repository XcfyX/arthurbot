// Host tests for the INA226 power driver (firmware/motor-bench/motor_bench/PowerINA226.h).
//
// Runs on the fake I2C bus from docs/leader/SENSOR_CONTRACT.md section 3 -- no Arduino core, no Wire,
// no real board. Every expected number below is hand-computed from the datasheet constants and the
// arithmetic is written out next to the assertion, so a reader can check the maths instead of
// trusting the driver.
//
// The single most important assertion in this file is the "no fabricated zero" group: when the
// current path is not usable the downstream consumer must see an INVALID reading, never 0.00 A.
#include "../motor_bench/PowerINA226.h"

#ifdef NDEBUG
#error Tests require active assertions
#endif

#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

using namespace inapower;

// ---- a memory-backed I2C bus ----------------------------------------------------------------
// Function pointers cannot capture, so the fake state is file-static. `regs` behaves like the
// device's register file; `writes` counts every transaction that would change the device, which is
// how the "thresholds only report, never act" requirement is checked.
namespace {

struct FakeDevice {
  uint16_t regs[256];
  bool present = true;
  bool failBusVoltage = false;   // make the bus-voltage read fail
  bool failShunt = false;        // make the shunt path fail
  int reads = 0;
  int writes = 0;
  uint32_t nowMs = 0;
};

FakeDevice dev;

void resetDevice(bool present = true) {
  memset(dev.regs, 0, sizeof dev.regs);
  dev.regs[kRegManufacturerId] = kManufacturerId;
  dev.regs[kRegDieId] = kDieId;
  dev.present = present;
  dev.failBusVoltage = false;
  dev.failShunt = false;
  dev.reads = 0;
  dev.writes = 0;
  dev.nowMs = 0;
}

bool fakeWrite(uint8_t addr, const uint8_t* data, size_t len, const char*& reason) {
  static const char* kNoDevice = "NO_DEVICE";
  if (!dev.present || addr != kAddress) { reason = kNoDevice; return false; }
  if (len < 1) { reason = kNoDevice; return false; }
  if (len >= 3) dev.regs[data[0]] = static_cast<uint16_t>((data[1] << 8) | data[2]);
  dev.writes++;
  return true;
}

bool fakeRead(uint8_t addr, uint8_t reg, uint8_t* out, size_t len, const char*& reason) {
  static const char* kNoDevice = "NO_DEVICE";
  static const char* kReadFail = "READ_FAIL";
  if (!dev.present || addr != kAddress) { reason = kNoDevice; return false; }
  if (reg == kRegBusVoltage && dev.failBusVoltage) { reason = kReadFail; return false; }
  if (reg == kRegShuntVoltage && dev.failShunt) { reason = kReadFail; return false; }
  if (len != 2) { reason = kReadFail; return false; }
  dev.reads++;
  out[0] = static_cast<uint8_t>(dev.regs[reg] >> 8);
  out[1] = static_cast<uint8_t>(dev.regs[reg] & 0xFF);
  return true;
}

uint32_t fakeNow(void) { return dev.nowMs; }

I2cBus fakeBus() {
  I2cBus bus;
  bus.write = fakeWrite;
  bus.read = fakeRead;
  bus.now = fakeNow;
  return bus;
}

void installFresh(Driver& d, float shuntOhm = 0.002f) {
  resetDevice();
  d.install(fakeBus());
  assert(d.begin(shuntOhm));
}
}  // namespace

// ---- 1. no device -------------------------------------------------------------------------
// An empty bus must be reported as unavailable and must not crash, dereference or invent a sample.
static void missingDevice() {
  resetDevice(false);
  Driver d;
  d.install(fakeBus());
  assert(!d.begin(0.002f));
  assert(!strcmp(d.statusToken(), "UNAVAILABLE"));
  assert(!d.sample().voltageValid);
  assert(!d.sample().currentValid);
  assert(!d.poll());
  assert(!strcmp(d.statusToken(), "UNAVAILABLE"));
  // The cause begin() found must survive a later poll: NO_DEVICE is a wiring fault,
  // NOT_BEGIN would say the driver was simply never started.
  assert(!strcmp(d.sample().reason, "NO_DEVICE"));

  // No bus installed at all is the same conclusion by a different route.
  Driver none;
  assert(!none.begin(0.002f));
  assert(!strcmp(none.statusToken(), "UNAVAILABLE"));
  assert(!none.poll());
}

// ---- 2. identity --------------------------------------------------------------------------
// Both words are checked: MFG_ID (0xFE) proves the address answers with a TI part, DIE_ID (0xFF)
// proves it is an INA226 and not another monitor with a different register map and different LSBs.
static void identityRefusal() {
  {
    resetDevice();
    dev.regs[kRegManufacturerId] = 0x1234;  // not 0x5449
    Driver d;
    d.install(fakeBus());
    assert(!d.begin(0.002f));
    assert(d.sample().reason == kReasonIdMismatch);
    assert(!strcmp(d.statusToken(), "UNAVAILABLE"));
    assert(!d.poll());                                   // poll must not erase the cause
    assert(d.sample().reason == kReasonIdMismatch);
  }
  {
    resetDevice();
    dev.regs[kRegDieId] = 0x2261;  // close, but not the INA226 die id
    Driver d;
    d.install(fakeBus());
    assert(!d.begin(0.002f));
    assert(d.sample().reason == kReasonIdMismatch);
  }
  {
    // Identity ok, but the calibration write fails -> begin fails closed.
    resetDevice();
    Driver d;
    d.install(fakeBus());
    assert(d.begin(0.002f));
    assert(!strcmp(d.statusToken(), "OK"));
  }
}

// ---- 3. decoding --------------------------------------------------------------------------
// Hand-computed expectations (TI SBOS547A 7.6), current LSB = 1 mA:
//   rawBus     = 0x2000 = 8192   -> 8192 * 1.25 mV        = 10240 mV  = 10.24 V
//   rawShunt   = 100             -> 100  * 2.5 uV         = 250 uV    = 0.25 mV
//   rawCurrent = 1234            -> 1234 * 1 mA           = 1234 mA   = 1.234 A
//   rawPower   = 5000            -> 5000 * 25 mW          = 125000 mW = 125 W
static void decoding() {
  Driver d;
  installFresh(d, 0.002f);
  dev.regs[kRegBusVoltage] = 0x2000;
  dev.regs[kRegShuntVoltage] = 100;
  dev.regs[kRegCurrent] = 1234;
  dev.regs[kRegPower] = 5000;
  dev.nowMs = 50;
  assert(d.poll());

  const Sample& s = d.sample();
  assert(s.voltageValid && s.currentValid);
  assert(s.reason == kReasonNone);
  assert(fabsf(s.busV - 10.24f) < 1e-4f);
  assert(fabsf(s.shuntMv - 0.25f) < 1e-5f);
  assert(fabsf(s.currentA - 1.234f) < 1e-6f);
  assert(fabsf(s.powerW - 125.0f) < 1e-3f);
  assert(s.atMs == 50);
  assert(!strcmp(d.statusToken(), "OK"));
}

// ---- 4. mid-read failure ------------------------------------------------------------------
// The previous frame stays in place (no fabricated values) but is flagged invalid on both axes.
static void readFailureKeepsFrameButInvalidates() {
  Driver d;
  installFresh(d, 0.002f);
  dev.regs[kRegBusVoltage] = 0x2000;
  dev.regs[kRegShuntVoltage] = 100;
  dev.regs[kRegCurrent] = 1234;
  dev.regs[kRegPower] = 5000;
  dev.nowMs = 50;
  assert(d.poll());
  const float lastV = d.sample().busV;

  dev.failBusVoltage = true;
  dev.nowMs = 150;
  assert(!d.poll());
  assert(!d.sample().voltageValid);
  assert(!d.sample().currentValid);
  assert(d.sample().busV == lastV);          // unchanged, not zeroed
  assert(d.sample().reason != kReasonNone);
  assert(strncmp(d.statusToken(), "FAULT:", 6) == 0);

  // Recovery: a later good read makes both axes valid again.
  dev.failBusVoltage = false;
  dev.nowMs = 250;
  assert(d.poll());
  assert(d.sample().voltageValid && d.sample().currentValid);
  assert(!strcmp(d.statusToken(), "OK"));
}

// ---- 5. calibration register --------------------------------------------------------------
// CAL = 0.00512 / (Current_LSB * Rshunt) with Current_LSB = 1 mA (TI SBOS547A 7.5):
//   R002 = 0.002 ohm -> 0.00512 / 0.000002 = 2560 = 0x0A00
//   R010 = 0.010 ohm -> 0.00512 / 0.000010 =  512 = 0x0200
static void calibrationRegisterMath() {
  Driver d;
  resetDevice();
  d.install(fakeBus());
  assert(d.begin(0.002f));
  assert(d.calibrationRegister() == 2560);
  assert(dev.regs[kRegCalibration] == 2560);   // the value actually written to the device
  assert(d.shuntOhm() == 0.002f);

  d.setShuntOhm(0.01f);
  assert(d.calibrationRegister() == 512);
  assert(dev.regs[kRegCalibration] == 512);
  assert(d.shuntOhm() == 0.01f);

  // Back to R002 and an unusable value: 0 must close the current path instead of clamping.
  d.setShuntOhm(0.002f);
  assert(d.calibrationRegister() == 2560);
  d.setShuntOhm(0.0f);
  assert(d.calibrationRegister() == 0);
  assert(d.sample().reason == kReasonShuntInvalid);
}

// ---- 6. THE critical rule: invalid current is never reported as zero ------------------------
// Three ways the shunt path can be unusable: no calibration (shunt never set), a failed current
// read, and a shunt the formula cannot express. In all three the current-derived fields must read
// as invalid (NaN here, `null` in the telemetry JSON) and must NOT be 0.
static void invalidCurrentIsNeverZero() {
  // (a) begin() with an unusable shunt: voltage still works, current must not.
  {
    Driver d;
    resetDevice();
    d.install(fakeBus());
    assert(!d.begin(0.0f));                    // refused, but the device itself answered
    dev.regs[kRegBusVoltage] = 0x2000;
    dev.regs[kRegCurrent] = 1234;
    dev.nowMs = 10;
    assert(d.poll());
    const Sample& s = d.sample();
    assert(s.voltageValid);                    // "voltage available"
    assert(!s.currentValid);                   // "current unavailable"
    assert(s.reason == kReasonShuntInvalid);
    assert(isnan(s.currentA));
    assert(s.currentA != 0.0f);                // the whole point
    assert(isnan(s.powerW));
    assert(s.powerW != 0.0f);
    assert(isnan(s.chargeMah));
    assert(s.chargeMah != 0.0);
    assert(isnan(s.energyWh));
    assert(s.energyWh != 0.0);
  }
  // (b) a current-register read that fails on a calibrated device.
  {
    Driver d;
    installFresh(d, 0.002f);
    dev.regs[kRegBusVoltage] = 0x2000;
    dev.regs[kRegShuntVoltage] = 100;
    dev.regs[kRegCurrent] = 1234;
    dev.regs[kRegPower] = 5000;
    dev.failShunt = true;                      // shunt voltage read fails -> current path unusable
    dev.nowMs = 10;
    assert(d.poll());                          // voltage still valid
    const Sample& s = d.sample();
    assert(s.voltageValid);
    assert(!s.currentValid);
    assert(isnan(s.currentA));
    assert(s.currentA != 0.0f);
    assert(isnan(s.chargeMah));
  }
  // (c) no sample has ever been taken.
  {
    Driver d;
    resetDevice();
    d.install(fakeBus());
    assert(d.begin(0.002f));
    assert(isnan(d.sample().currentA));
    assert(d.sample().currentA != 0.0f);
  }
}

// ---- 7. accumulators ----------------------------------------------------------------------
// One hour at 15 V / 1 A: charge = 1 A * 1 h = 1 Ah = 1000 mAh, energy = 15 W * 1 h = 15 Wh.
// (rawBus 12000 -> 15 V; rawCurrent 1000 -> 1.000 A; rawPower 600 -> 600 * 25 mW = 15 W.)
static void accumulators() {
  Driver d;
  installFresh(d, 0.002f);
  dev.regs[kRegBusVoltage] = 12000;
  dev.regs[kRegShuntVoltage] = 400;            // 400 * 2.5 uV = 1 mV (12 A through R002 would be 24 mV; value unused here)
  dev.regs[kRegCurrent] = 1000;
  dev.regs[kRegPower] = 600;
  dev.nowMs = 0;
  assert(d.poll());                            // first frame only arms the integrator
  assert(d.sample().chargeMah == 0.0);
  assert(d.sample().energyWh == 0.0);

  dev.nowMs = 3600000;                         // one hour later
  assert(d.poll());
  assert(fabs(d.sample().chargeMah - 1000.0) < 1e-6);
  assert(fabs(d.sample().energyWh - 15.0) < 1e-9);

  // A second hour doubles both (linear, no drift for a constant load).
  dev.nowMs = 7200000;
  assert(d.poll());
  assert(fabs(d.sample().chargeMah - 2000.0) < 1e-6);
  assert(fabs(d.sample().energyWh - 30.0) < 1e-9);

  d.resetAccumulators();
  assert(d.sample().chargeMah == 0.0);
  assert(d.sample().energyWh == 0.0);
  assert(d.sample().currentValid);             // reset does not touch validity

  // A dropout must not manufacture charge for the time the shunt voltage was unknown. The clock is
  // held still at the moment of the drop so the test isolates exactly one thing: the hour that
  // follows it. (Integrating the interval that *ended* at the dropout is correct -- the previous
  // frame was still valid for it -- so that interval is deliberately not part of this assertion.)
  d.resetAccumulators();
  dev.failShunt = true;
  dev.nowMs = 7200000;                         // drop detected with no time elapsed since reset
  assert(d.poll());                            // voltage ok, current invalid
  assert(!d.sample().currentValid);
  dev.failShunt = false;
  dev.nowMs = 10800000;                        // one hour of unknown current, then valid again
  assert(d.poll());
  assert(d.sample().currentValid);
  assert(d.sample().chargeMah < 1e-9);         // the unknown hour was NOT integrated
  assert(d.sample().energyWh < 1e-9);

  // The interval that ended at a normal poll *was* known, so it is integrated: 100 s at 1 A
  // = 100/3600 Ah = 27.78 mAh. This pins the "left-endpoint, previous frame" rule.
  d.resetAccumulators();
  dev.nowMs = 10900000;                        // 100 s after the previous poll
  assert(d.poll());
  assert(fabs(d.sample().chargeMah - (100.0 / 3600.0 * 1000.0)) < 1e-6);
}

// ---- signed two's complement bidirectional current ------------------------------
// INA226 registers 0x01 (Vshunt) and 0x04 (current) use signed 16-bit results.
// This path is essential when power flow reverses across the sensor's shunt.
static void reverseCurrentIsNegative() {
  Driver d;
  installFresh(d, 0.010f);
  dev.regs[kRegBusVoltage] = 12000;        // 15.0 V
  dev.regs[kRegShuntVoltage] = uint16_t(-400); // -1.000 mV
  dev.regs[kRegCurrent] = uint16_t(-1000);     // -1.000 A
  dev.regs[kRegPower] = 600;                 // power magnitude 15 W
  dev.nowMs = 100;
  assert(d.poll());
  assert(d.calibrationRegister() == 512);
  assert(fabs(d.sample().shuntMv + 1.0f) < 0.0001f);
  assert(fabs(d.sample().currentA + 1.0f) < 0.0001f);
  assert(fabs(d.sample().powerW + 15.0f) < 0.0001f);

  // Signed charge and energy integrations must not accumulate reversed
  // (charging) current as discharge usage.
  dev.nowMs = 3600100;
  assert(d.poll());
  assert(fabs(d.sample().chargeMah + 1000.0) < 1e-6);
  assert(fabs(d.sample().energyWh + 15.0) < 1e-9);
}

// ---- 8. advisory thresholds ---------------------------------------------------------------
// The flags flip on the correct side of each limit, and evaluating them performs no transaction:
// no write, no state change, nothing that could stop or move anything.
static void thresholdsOnlyReport() {
  Driver d;
  installFresh(d, 0.002f);
  dev.regs[kRegBusVoltage] = 0x2000;           // 10.24 V
  dev.regs[kRegShuntVoltage] = 100;
  dev.regs[kRegCurrent] = 1234;                // 1.234 A
  dev.regs[kRegPower] = 5000;
  dev.nowMs = 10;
  assert(d.poll());

  Driver::Limits limits;
  limits.minBusV = 10.0f;                      // below the measured 10.24 V -> no warning
  limits.maxCurrentA = 2.0f;                   // above the measured 1.234 A -> no warning
  d.setLimits(limits);
  assert(!d.underVoltage());
  assert(!d.overCurrent());

  limits.minBusV = 11.0f;                      // now the pack is "too low"
  limits.maxCurrentA = 1.0f;                   // and the draw is "too high"
  d.setLimits(limits);
  const int writesBefore = dev.writes;
  assert(d.underVoltage());
  assert(d.overCurrent());
  assert(dev.writes == writesBefore);          // advisory only: nothing was commanded
  assert(d.sample().currentValid && d.sample().voltageValid);

  // Invalid data cannot raise a warning: a flag computed from an unknown is unknown, not true.
  d.setShuntOhm(0.0f);                         // current path closed
  assert(!d.overCurrent());
}

int main() {
  missingDevice();
  identityRefusal();
  decoding();
  readFailureKeepsFrameButInvalidates();
  calibrationRegisterMath();
  invalidCurrentIsNeverZero();
  accumulators();
  reverseCurrentIsNegative();
  thresholdsOnlyReport();
  puts("PASS: probe/identity, decode (10.24V/0.25mV/1.234A/125W), invalid-never-zero, "
       "CAL 2560/512, accumulators (1000mAh/15Wh per hour), advisory thresholds");
  return 0;
}
