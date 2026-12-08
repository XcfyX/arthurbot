#pragma once
// INA226 bidirectional current/power monitor driver (pure header, no Arduino dependency).
//
// Frozen contract: docs/leader/SENSOR_CONTRACT.md section 3 (namespace `inapower`, struct `Sample`,
// struct `Driver`, member names, reason tokens). Do not rename or add members to those types: the
// SensorBus / telemetry layer in Agent 3's files is written against exactly this shape.
//
// Design rules that are not negotiable (contract section 3 + section 5):
//   * CURRENT VALIDITY IS SEPARATE FROM VOLTAGE VALIDITY. When `currentValid` is false the four
//     current-derived quantities (`currentA`, `powerW`, `chargeMah`, `energyWh`) carry NO MEANING and
//     the consumer must publish JSON `null` for them -- never 0.00. A plausible-looking 0 A or 0 W
//     reads as "measured, and it is zero", which is a lie when the shunt path is simply not wired.
//   * The repo's design record says R002 (0.002 ohm), but the physical board may carry R010
//     (0.01 ohm) or another part. Using the wrong shunt in CAL multiplies the reported current by
//     the ratio of the two resistances, so a wrong shunt produces a plausible but false current.
//     That is strictly more dangerous than reporting "unavailable", which is why an unset or
//     unverified shunt must fail closed instead of defaulting.
//   * Nothing in this driver acts. Threshold flags are advisory only (contract section 5: no new
//     automatic action, no low-voltage shutdown, no gyro correction).
//
// Register references: TI SBOS547A (INA226 datasheet), section 7.5 "Programming" for CAL, and
// section 7.6 for the measurement register formats.

#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <math.h>

// The I2C accessor is declared here, by the lower-level header, so this file has no dependency on
// SensorBus.h at all. It used to include SensorBus.h when present, which made the two headers
// mutually inclusive: whichever was entered first guarded the other out and the second one then
// saw incomplete types. The table is three function pointers; owning it here removes the cycle.

// Same shape as docs/leader/SENSOR_CONTRACT.md section 3: a bool result, a static-string reason
// token on failure, and a millisecond clock. No Arduino, no Wire, no delay.
struct I2cBus {
  bool (*write)(uint8_t addr, const uint8_t* data, size_t len, const char*& reason);
  bool (*read)(uint8_t addr, uint8_t reg, uint8_t* out, size_t len, const char*& reason);
  uint32_t (*now)(void);
};

namespace inapower {

// ---- device identity -------------------------------------------------------------------------
// Both IDs are checked. MFG_ID is the manufacturer word (0x5449 = 'T','I' little-endian -> "TI"),
// DIE_ID is the die revision word for INA226 (0x2260). A part that answers the address but reports
// another DIE_ID is a different monitor (INA219/INA228/...): its register map and LSBs differ, so it
// must be refused rather than decoded with INA226 constants.
static const uint8_t kAddress = 0x40;
static const uint16_t kManufacturerId = 0x5449;  // reg 0xFE
static const uint16_t kDieId = 0x2260;           // reg 0xFF

// ---- register map (TI SBOS547A table 7-1) ----------------------------------------------------
static const uint8_t kRegConfig = 0x00;
static const uint8_t kRegShuntVoltage = 0x01;
static const uint8_t kRegBusVoltage = 0x02;
static const uint8_t kRegPower = 0x03;
static const uint8_t kRegCurrent = 0x04;
static const uint8_t kRegCalibration = 0x05;
static const uint8_t kRegManufacturerId = 0xFE;
static const uint8_t kRegDieId = 0xFF;

// Configuration word actually written: 0x4527 = AVG=16 samples, VBUSCT=1.1 ms, VSHCT=1.1 ms,
// continuous shunt+bus mode. One full update therefore takes 2 * 16 * 1.1 ms ~= 35 ms, inside the
// 100 ms sampling period the contract specifies, so `poll()` never reads a half-updated pair more
// than once per period.
static const uint16_t kConfigValue = 0x4527;

// ---- measurement LSBs (TI SBOS547A section 7.6) ----------------------------------------------
// Bus voltage: 1.25 mV per LSB -> volts = raw * 0.00125
// Shunt voltage: 2.5 uV per LSB -> millivolts = raw * 0.0025
static const float kBusVoltageLsbV = 0.00125f;
static const float kShuntVoltageLsbMv = 0.0025f;
// Current LSB is a choice, not a device constant. 1 mA/bit keeps the 16-bit range at +/-32.767 A,
// which covers the whole robot, and makes the current register read directly in milliamps.
static const double kCurrentLsbA = 0.001;
// Power LSB is fixed by the datasheet as 25 * Current LSB -> 25 mW per bit with the value above.
static const double kPowerLsbW = 25.0 * kCurrentLsbA;
// CAL = 0.00512 / (Current_LSB * Rshunt), 0.00512 being the datasheet's internal constant
// (TI SBOS547A section 7.5, equation 2). With Current_LSB = 1 mA: R002 -> 2560 = 0x0A00 and
// R010 -> 512 = 0x0200. Those two numbers are the *result* of this formula, never an input: a
// hardcoded 2560 would silently mis-scale a board that carries R010.

// Stable reason tokens (frozen: SensorBus maps them into the telemetry `reason` field).
static const char* const kReasonNone = "NONE";
static const char* const kReasonNoBus = "I2C_DISABLED";
static const char* const kReasonNotBegun = "NOT_BEGIN";
static const char* const kReasonNoDevice = "NO_DEVICE";
static const char* const kReasonIdMismatch = "ID_MISMATCH";
static const char* const kReasonShuntInvalid = "SHUNT_INVALID";
static const char* const kReasonReadFail = "READ_FAIL";

struct Sample {
  float busV;          // V, 0..36
  float shuntMv;       // mV across shunt
  float currentA;      // A, null-current-aware
  float powerW;        // V*A
  double energyWh;     // accumulated since boot
  double chargeMah;    // accumulated since boot
  uint32_t atMs;
  bool voltageValid;
  bool currentValid;   // false when the shunt path is not wired / not calibrated
  const char* reason;
};

struct Driver {
  void install(const I2cBus& bus);
  // shuntOhm: 0.002f for R002. Config reg computed from it, never hardcoded blind.
  bool begin(float shuntOhm);
  bool poll();
  const Sample& sample() const;
  void setShuntOhm(float ohm);          // 重新计算校准寄存器
  float shuntOhm() const;
  uint16_t calibrationRegister() const; // 便于遥测诊断
  // 阈值告警（只报告，不动作）
  struct Limits { float minBusV; float maxCurrentA; };
  void setLimits(Limits);
  bool underVoltage() const;
  bool overCurrent() const;
  const char* statusToken() const;      // UNAVAILABLE / OK / FAULT:<reason>
  void resetAccumulators();

  // ---- implementation detail below the frozen surface ----
  // `present` is not a member of the frozen Sample, so it is carried by `begin()`'s result and by
  // `statusToken()`: "UNAVAILABLE" means the device never answered, "FAULT:<reason>" means it did
  // answer earlier and the last transaction failed. SensorBus derives JSON `present` from that.
  I2cBus bus_ = {nullptr, nullptr, nullptr};
  Sample sample_ = makeEmpty();
  Limits limits_ = {0.0f, 0.0f};
  float shuntOhm_ = 0.0f;
  uint16_t calibration_ = 0;
  bool installed_ = false;
  bool begun_ = false;      // identity verified and calibration written
  bool lastReadOk_ = false;
  uint32_t lastSampleMs_ = 0;
  bool haveSample_ = false;
  // Scratch buffer for statusToken(): "FAULT:<token>" is bounded by the longest token above, and
  // mutable so a const inspection call does not have to allocate.
  mutable char statusBuffer_[40] = {0};

  // Every field starts as NaN / invalid rather than 0, so a consumer that wrongly ignores the
  // validity flags cannot mistake "no measurement yet" for "measured zero".
  static Sample makeEmpty() {
    Sample s;
    s.busV = NAN;
    s.shuntMv = NAN;
    s.currentA = NAN;
    s.powerW = NAN;
    s.energyWh = NAN;
    s.chargeMah = NAN;
    s.atMs = 0;
    s.voltageValid = false;
    s.currentValid = false;
    s.reason = kReasonNotBegun;
    return s;
  }

  bool readWord(uint8_t reg, uint16_t& out, const char*& reason) {
    if (!bus_.read) { reason = kReasonNoBus; return false; }
    uint8_t raw[2] = {0, 0};
    const char* why = kReasonNone;
    if (!bus_.read(kAddress, reg, raw, sizeof raw, why)) {
      reason = why ? why : kReasonReadFail;
      return false;
    }
    out = static_cast<uint16_t>((static_cast<uint16_t>(raw[0]) << 8) | raw[1]);
    return true;
  }

  // Recomputes CAL from the shunt, writes it, and closes the current path when the value is not
  // expressible. Shared by begin() and setShuntOhm() so both paths enforce the same rule.
  bool setShuntInternal(float ohm, const char*& why);

  bool writeWord(uint8_t reg, uint16_t value, const char*& reason) {
    if (!bus_.write) { reason = kReasonNoBus; return false; }
    uint8_t frame[3] = {reg, static_cast<uint8_t>(value >> 8), static_cast<uint8_t>(value & 0xFF)};
    const char* why = kReasonNone;
    if (!bus_.write(kAddress, frame, sizeof frame, why)) {
      reason = why ? why : kReasonReadFail;
      return false;
    }
    return true;
  }

  // CAL = 0.00512 / (Current_LSB * Rshunt)  (TI SBOS547A 7.5). 0.00512 has units of volts, so the
  // quotient is dimensionless; it must fit the 16-bit register, otherwise the requested shunt is
  // outside the range this configuration can express and must be refused rather than clamped
  // (clamping would silently pick a different current scale).
  static uint16_t computeCalibration(float shuntOhm) {
    if (!(shuntOhm > 0.0f)) return 0;
    const double cal = 0.00512 / (kCurrentLsbA * static_cast<double>(shuntOhm));
    if (!(cal >= 1.0) || cal > 65535.0) return 0;
    return static_cast<uint16_t>(cal + 0.5);
  }

  // Accumulators integrate with the PREVIOUS sample over the elapsed interval (rectangular, left
  // endpoint) with `double` state. That choice is deliberate: a trapezoid rule would need the new
  // reading before it can be integrated, which would attribute the sample after a device dropout to
  // the gap that had no valid data. Drift: the rectangular rule is exact for a constant load and
  // underestimates a rising load / overestimates a falling one by (dt/2)*(dI/dt); it does not
  // accumulate a systematic bias, but a long dropout leaves one interval unintegrated by design.
  void integrate(const uint32_t nowMs) {
    if (!haveSample_) { lastSampleMs_ = nowMs; haveSample_ = true; return; }
    const uint32_t dtMs = nowMs - lastSampleMs_;   // unsigned subtraction survives millis() rollover
    lastSampleMs_ = nowMs;
    if (dtMs == 0) return;
    // Only a run of valid samples is integrated: after a dropout the first valid poll starts a new
    // interval, so no charge is invented for the time the shunt voltage was unknown.
    if (!sample_.currentValid) return;
    if (!(sample_.currentA == sample_.currentA)) return;   // NaN guard
    const double hours = static_cast<double>(dtMs) / 3600000.0;
    const double charge = static_cast<double>(sample_.currentA) * hours * 1000.0;  // Ah -> mAh
    const double energy = static_cast<double>(sample_.powerW) * hours;             // Wh
    if (!(sample_.chargeMah == sample_.chargeMah)) sample_.chargeMah = 0.0;
    if (!(sample_.energyWh == sample_.energyWh)) sample_.energyWh = 0.0;
    sample_.chargeMah += charge;
    sample_.energyWh += energy;
  }
};

// ---- inline definitions (header-only) --------------------------------------------------------

inline void Driver::install(const I2cBus& bus) {
  bus_ = bus;
  installed_ = (bus.read != nullptr);
  if (!installed_) sample_.reason = kReasonNoBus;
}

inline bool Driver::begin(float shuntOhm) {
  begun_ = false;
  lastReadOk_ = false;
  sample_ = makeEmpty();

  if (!installed_) { sample_.reason = kReasonNoBus; return false; }

  // Identity first: reading identity registers proves the address answers AND that the part is an
  // INA226 family member whose LSBs the rest of this file assumes.
  uint16_t mfg = 0, die = 0;
  const char* why = kReasonNone;
  if (!readWord(kRegManufacturerId, mfg, why)) { sample_.reason = why; return false; }
  if (mfg != kManufacturerId) { sample_.reason = kReasonIdMismatch; return false; }
  if (!readWord(kRegDieId, die, why)) { sample_.reason = why; return false; }
  if (die != kDieId) { sample_.reason = kReasonIdMismatch; return false; }

  if (!writeWord(kRegConfig, kConfigValue, why)) { sample_.reason = why; return false; }

  shuntOhm_ = 0.0f;
  calibration_ = 0;
  if (!setShuntInternal(shuntOhm, why)) {
    sample_.reason = why;
    // The device is present and its identity is verified, but without a usable shunt the current
    // path stays closed: voltage remains valid, current stays invalid.
    begun_ = true;
    return false;
  }
  begun_ = true;
  sample_.reason = kReasonNone;
  return true;
}

inline bool Driver::setShuntInternal(float ohm, const char*& why) {
  const uint16_t cal = computeCalibration(ohm);
  if (cal == 0) {
    // Rejecting is the safety requirement: an unusable shunt must close the current path, not
    // silently fall back to the design-record value.
    shuntOhm_ = 0.0f;
    calibration_ = 0;
    sample_.currentValid = false;
    sample_.currentA = NAN;
    sample_.powerW = NAN;
    sample_.chargeMah = NAN;
    sample_.energyWh = NAN;
    why = kReasonShuntInvalid;
    return false;
  }
  if (!writeWord(kRegCalibration, cal, why)) return false;
  shuntOhm_ = ohm;
  calibration_ = cal;
  return true;
}

inline void Driver::setShuntOhm(float ohm) {
  if (!installed_) return;
  const char* why = kReasonNone;
  if (!setShuntInternal(ohm, why)) {
    sample_.reason = why;
    return;
  }
  // A shunt change invalidates anything already accumulated with the previous scale.
  sample_.reason = kReasonNone;
}

inline float Driver::shuntOhm() const { return shuntOhm_; }

inline uint16_t Driver::calibrationRegister() const { return calibration_; }

inline void Driver::setLimits(Limits limits) { limits_ = limits; }

// Advisory only: these read flags, they never stop, latch or alter the sample.
inline bool Driver::underVoltage() const {
  if (!sample_.voltageValid || !(limits_.minBusV > 0.0f)) return false;
  return sample_.busV < limits_.minBusV;
}

inline bool Driver::overCurrent() const {
  if (!sample_.currentValid || !(limits_.maxCurrentA > 0.0f)) return false;
  return sample_.currentA > limits_.maxCurrentA;
}

inline const char* Driver::statusToken() const {
  if (!installed_ || !begun_) return "UNAVAILABLE";
  if (sample_.reason == kReasonNone) return "OK";
  // "FAULT:<reason>" is assembled into a per-instance buffer so the returned pointer stays valid
  // for the caller's inspection without allocating anything.
  const size_t cap = sizeof(statusBuffer_);
  size_t used = 0;
  const char* prefix = "FAULT:";
  for (; prefix[used] && used + 1 < cap; ++used) statusBuffer_[used] = prefix[used];
  const char* why = sample_.reason ? sample_.reason : kReasonReadFail;
  for (size_t i = 0; why[i] && used + 1 < cap; ++i) statusBuffer_[used++] = why[i];
  statusBuffer_[used] = '\0';
  return statusBuffer_;
}

inline void Driver::resetAccumulators() {
  // 0 is the correct total after an explicit reset; validity is untouched, so a consumer still
  // gates on currentValid rather than treating 0 mAh as a measurement.
  sample_.chargeMah = sample_.currentValid ? 0.0 : NAN;
  sample_.energyWh = sample_.currentValid ? 0.0 : NAN;
}

inline const Sample& Driver::sample() const { return sample_; }

inline bool Driver::poll() {
  if (!installed_) { sample_.reason = kReasonNoBus; sample_.voltageValid = false; sample_.currentValid = false; return false; }
  // Keep the cause begin() actually found (NO_DEVICE, ID_MISMATCH, SHUNT_INVALID, READ_FAIL).
  // Overwriting it with NOT_BEGIN here would turn every boot-time failure into one anonymous
  // token and hide which part of the chain is wrong. A driver that never ran begin() still gets
  // NOT_BEGIN from makeEmpty(), so that token is not lost where it is the true answer.
  if (!begun_) { sample_.voltageValid = false; sample_.currentValid = false; return false; }

  const uint32_t nowMs = bus_.now ? bus_.now() : 0;
  const char* why = kReasonNone;

  // Bus voltage is its own register and its own validity: it stays readable even with the shunt
  // path unwired, which is exactly the "voltage available, current unavailable" case.
  uint16_t rawBus = 0;
  const bool busOk = readWord(kRegBusVoltage, rawBus, why);
  if (!busOk) {
    // Keep the previous frame and mark it invalid (same rule as the IMU: never overwrite a reading
    // with a fabricated one).
    sample_.voltageValid = false;
    sample_.currentValid = false;
    sample_.reason = why;
    lastReadOk_ = false;
    return false;
  }

  uint16_t rawShunt = 0, rawCurrent = 0, rawPower = 0;
  bool currentOk = (calibration_ != 0);
  if (currentOk) {
    if (!readWord(kRegShuntVoltage, rawShunt, why) ||
        !readWord(kRegCurrent, rawCurrent, why) ||
        !readWord(kRegPower, rawPower, why)) {
      currentOk = false;
      why = why ? why : kReasonReadFail;
    }
  }

  // Integrate the PREVIOUS frame across the interval that just elapsed, before the new values land.
  integrate(nowMs);

  sample_.busV = static_cast<float>(rawBus) * kBusVoltageLsbV;
  sample_.voltageValid = true;
  sample_.atMs = nowMs;
  lastSampleMs_ = nowMs;
  haveSample_ = true;

  if (currentOk) {
    // INA226 shunt and current registers use signed 16-bit two's complement.
    // Treating them as uint16_t turns a charging/reversed current into a huge
    // positive value. Power is signed using the current direction; the device's
    // power register provides its magnitude and unit scale.
    const int16_t signedShunt = static_cast<int16_t>(rawShunt);
    const int16_t signedCurrent = static_cast<int16_t>(rawCurrent);
    sample_.shuntMv = static_cast<float>(signedShunt) * kShuntVoltageLsbMv;
    sample_.currentA = static_cast<float>(static_cast<double>(signedCurrent) * kCurrentLsbA);
    const float magnitudeW = static_cast<float>(static_cast<double>(rawPower) * kPowerLsbW);
    sample_.powerW = signedCurrent < 0 ? -magnitudeW : magnitudeW;
    sample_.currentValid = true;
    if (!(sample_.chargeMah == sample_.chargeMah)) sample_.chargeMah = 0.0;
    if (!(sample_.energyWh == sample_.energyWh)) sample_.energyWh = 0.0;
    sample_.reason = kReasonNone;
  } else {
    // Current-derived fields keep whatever they last held (NaN if they never held a reading) and
    // are flagged invalid. They are NOT zeroed: 0 A / 0 W would read as a real measurement.
    sample_.currentValid = false;
    sample_.reason = calibration_ == 0 ? kReasonShuntInvalid : why;
  }

  lastReadOk_ = true;
  return sample_.voltageValid;
}

}  // namespace inapower
