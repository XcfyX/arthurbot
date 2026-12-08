#define MIBOT_I2C_SDA_PIN -1
#define MIBOT_I2C_SCL_PIN -1
#include "../motor_bench/Config.h"
#include "../motor_bench/SensorBus.h"
#include "../motor_bench/SensorFields.h"
#ifdef NDEBUG
#error Tests require active assertions
#endif
#include <assert.h>
#include <string.h>
#include <stdio.h>

// Sensor integration, exercised without a board.
//
// The firmware ships with the I2C pins unset (-1) because the V1 backplane's sensor wiring is not
// documented (docs/leader/SENSOR_CONTRACT.md section 1). Almost everything below therefore pins the
// **disabled** path: that it touches no bus, reports the fact instead of a zero, and leaves the four
// wheel configuration bit for bit as it was. That is the configuration the real board runs today, so
// it is the one that most needs a test.
//
// The frames are checked field by field rather than by whole-string comparison, so adding a field
// (which the contract allows) does not fail the suite while a renamed one does.

static int failures = 0;
static void expect(bool condition, const char* what) {
  if (!condition) {
    ++failures;
    printf("FAIL %s\n", what);
  }
}

// ---------------------------------------------------------------------------------------------
// The disabled configuration

static void disabledBusIsTheCompiledDefault() {
  // Not an assumption: if someone ever sets a pin by mistake, this is the first test that says so.
  expect(!I2C_ENABLED, "I2C must be disabled by default (unknown V1 backplane wiring)");
  expect(I2C_SDA_PIN == -1 && I2C_SCL_PIN == -1, "default pins must both be -1");
  expect(pinConfigurationValid(), "the four-wheel configuration must still validate with sensors off");
  expect(reservedPin(0), "the reserved-pin guard itself still rejects pin 0");
}

// With no bus the service must never call into it. The fake bus counts calls, so any touch is visible.
struct FakeBus {
  int writes = 0;
  int reads = 0;
  int nowCalls = 0;
  uint32_t clock = 1234;
  bool currentValid = true;
  bool voltageValid = true;
};

static FakeBus fake;

static bool fakeWrite(uint8_t, const uint8_t*, size_t, const char*& reason) {
  ++fake.writes;
  reason = "NONE";
  return true;
}
static bool fakeRead(uint8_t, uint8_t, uint8_t* out, size_t len, const char*& reason) {
  ++fake.reads;
  for (size_t i = 0; i < len; ++i) out[i] = 0;
  reason = "NONE";
  return true;
}
static uint32_t fakeNow() {
  ++fake.nowCalls;
  return fake.clock;
}

static void disabledServiceTouchesNoBusAndSaysSo() {
  fake = FakeBus();
  // The disabled path must not even need a bus: install nothing and sample.
  motorbus::SensorService service;
  I2cBus bus = {fakeWrite, fakeRead, fakeNow};
  service.beginPower(bus, INA226_SHUNT_OHM);
  const int writesAfterBegin = fake.writes;
  const int readsAfterBegin = fake.reads;
  service.sample();
  expect(fake.writes == writesAfterBegin && fake.reads == readsAfterBegin,
         "sampling must perform no I2C transaction while the bus is disabled");

  const motorbus::Snapshot& s = service.snapshot();
  expect(!s.imuPresent && !s.imuValid, "imu must report absent when disabled");
  expect(!s.powerPresent && !s.powerValid, "power must report absent when disabled");
  // "Reason is DISABLED" is the fact the operator needs; "0.00 V" would be a fabrication.
  expect(!strcmp(s.imuReason, "I2C_DISABLED"), "imu reason must be I2C_DISABLED");
  expect(!strcmp(s.powerReason, "I2C_DISABLED"), "power reason must be I2C_DISABLED");
}

static void disabledStatusFrameIsNullsNotZeros() {
  motorbus::SensorService service;
  char json[2048];
  expect(motorfields::sensorStatusFields(json, sizeof json, 42, service.snapshot()),
         "the disabled frame must fit the buffer");

  expect(strstr(json, "\"result\":\"SENSORSTATUS\"") != nullptr, "result token");
  expect(strstr(json, "\"enabled\":false") != nullptr, "i2c.enabled must be false");
  expect(strstr(json, "\"bus\":\"DISABLED\"") != nullptr, "i2c.bus must be DISABLED");
  expect(strstr(json, "\"sda\":-1") != nullptr && strstr(json, "\"scl\":-1") != nullptr, "pins reported as -1");
  expect(strstr(json, "\"headingIntegrated\":true") != nullptr, "heading is declared integrated");
  // The four current-derived quantities must be JSON null, not 0.000.
  expect(strstr(json, "\"currentA\":null") != nullptr, "currentA must be null when unavailable");
  expect(strstr(json, "\"powerW\":null") != nullptr, "powerW must be null");
  expect(strstr(json, "\"chargeMah\":null") != nullptr, "chargeMah must be null");
  expect(strstr(json, "\"energyWh\":null") != nullptr, "energyWh must be null");
  expect(strstr(json, "\"busV\":null") != nullptr, "busV must be null, never 0.000");
  expect(strstr(json, "\"shuntMv\":null") != nullptr, "shuntMv must be null");
  expect(strstr(json, "\"accelG\":[null,null,null]") != nullptr, "accelG must be three nulls");
  expect(strstr(json, "\"gyroDps\":[null,null,null]") != nullptr, "gyroDps must be three nulls");
  expect(strstr(json, "\"biasDps\":[null,null,null]") != nullptr, "biasDps must be three nulls");
  expect(strstr(json, "\"currentValid\":false") != nullptr, "currentValid must be false");
  expect(strstr(json, "\"voltageValid\":false") != nullptr, "voltageValid must be false");
  // A zero anywhere in the power block would be indistinguishable from a real measurement.
  expect(strstr(json, "\"currentA\":0") == nullptr, "no zero-current placeholder may be printed");
  expect(strstr(json, "\"busV\":0") == nullptr, "no zero-voltage placeholder may be printed");

  printf("SENSORSTATUS(disabled) bytes=%zu\n", strlen(json));
}

static void frameFitsEveryBufferTheSketchUses() {
  motorbus::SensorService service;
  // The sketch serialises into data[2304] with a 2048-byte JSON buffer; a frame that only fits a
  // larger buffer would be silently truncated there.
  char json[2048];
  expect(motorfields::sensorStatusFields(json, sizeof json, 1545413599u, service.snapshot()), "frame fits 2048");
  expect(strlen(json) < 2048, "frame under the STATUS limit");
  expect(strlen(json) < 1900, "frame leaves headroom under the 2048 wire limit");
  // Too small a buffer is refused rather than truncated.
  char tiny[64];
  expect(!motorfields::sensorStatusFields(tiny, sizeof tiny, 1, service.snapshot()), "small buffer refused");
}

// ---------------------------------------------------------------------------------------------
// Commands

static void shuntChangeNeedsTheExactConfirmationToken() {
  motorbus::SensorService service;
  // The one call in this firmware that can manufacture a plausible but false current: without the
  // token nothing changes, and the refusal says why.
  auto refused = service.setShunt(2, false);
  expect(!refused.ok && !strcmp(refused.reason, "CONFIRM_REQUIRED"), "unconfirmed shunt must refuse");
  expect(service.shuntOhm() == INA226_SHUNT_OHM, "shunt unchanged after refusal");

  // Out of range is refused, not clamped: clamping would silently accept a wrong physical part.
  expect(!service.setShunt(0, true).ok, "0 mOhm must refuse");
  expect(!service.setShunt(1001, true).ok, "over-range shunt must refuse");

  auto applied = service.setShunt(10, true);
  expect(applied.ok && !strcmp(applied.reason, "SENSORSHUNT"), "confirmed shunt applies");
  expect(service.shuntOhm() > 0.0099f && service.shuntOhm() < 0.0101f, "shunt is now 0.010 ohm");
  expect(service.snapshot().shuntOhm > 0.0099f, "telemetry reflects the new shunt");
}

static void imuCalibrationIsRefusedWhileMotionIsLive() {
  motorbus::SensorService service;
  auto busy = service.calibrateImu(400, true);
  expect(!busy.ok && !strcmp(busy.reason, "TARGET_ACTIVE"), "calibration refused during motion");
  // With no motion the call reaches the driver layer; with no IMU driver built in it reports that
  // rather than pretending to have calibrated.
  auto idle = service.calibrateImu(400, false);
  expect(!idle.ok, "no IMU driver installed in this build: calibration must not claim success");
}

static void powerAccumulatorsCanBeCleared() {
  motorbus::SensorService service;
  auto outcome = service.resetPowerAccumulators();
  expect(outcome.ok && !strcmp(outcome.reason, "POWERRESET"), "POWERRESET accepted");
  expect(service.snapshot().samples == 0, "reset must not fabricate a sample");
}

// ---------------------------------------------------------------------------------------------
// Safety boundary

static void samplingNeverReachesTheMotionController() {
  // SensorBus.h must not include Safety.h: the sampling path has no handle on the Controller, so it
  // cannot fault, halt or reconfigure the four wheels. This is a structure check, because the type
  // system cannot express "this file may not call controller.fault()".
  FILE* f = fopen("../motor_bench/SensorBus.h", "rb");
  expect(f != nullptr, "SensorBus.h readable");
  if (f) {
    char text[65536];
    size_t got = fread(text, 1, sizeof text - 1, f);
    text[got] = 0;
    fclose(f);
    // Comments in this file discuss the Controller and the words to avoid; strip them so the check
    // is about code, not prose.
    char code[65536];
    size_t out = 0;
    bool inComment = false;
    for (size_t i = 0; text[i] && out + 1 < sizeof code; ++i) {
      if (!inComment && text[i] == '/' && text[i + 1] == '/') { inComment = true; ++i; continue; }
      if (inComment) { if (text[i] == '\n') inComment = false; continue; }
      code[out++] = text[i];
    }
    code[out] = 0;
    expect(strstr(text, "Safety.h") == nullptr, "SensorBus.h must not include Safety.h");
    expect(strstr(code, "controller.") == nullptr, "SensorBus.h must not touch the Controller");
    expect(strstr(code, "fault(") == nullptr, "SensorBus.h must not raise a motion fault");
  }
}

int main() {
  disabledBusIsTheCompiledDefault();
  disabledServiceTouchesNoBusAndSaysSo();
  disabledStatusFrameIsNullsNotZeros();
  frameFitsEveryBufferTheSketchUses();
  shuntChangeNeedsTheExactConfirmationToken();
  imuCalibrationIsRefusedWhileMotionIsLive();
  powerAccumulatorsCanBeCleared();
  samplingNeverReachesTheMotionController();
  if (failures) {
    printf("sensor_bus_test: %d failure(s)\n", failures);
    return 1;
  }
  printf("sensor_bus_test: all checks passed\n");
  return 0;
}
