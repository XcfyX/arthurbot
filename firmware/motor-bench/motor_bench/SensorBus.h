#pragma once
// Sensor integration: the I2C bus the two drivers share, a 10 Hz sampling task, and the process-wide
// snapshot that telemetry reads.
//
// Scope (docs/leader/SENSOR_CONTRACT.md sections 3-5). This file owns only three things:
//   1. the I2C accessor the driver headers are written against (`I2cBus`),
//   2. bringing up both drivers and sampling them at a fixed period,
//   3. publishing one snapshot for `SENSORSTATUS`.
//
// What it deliberately does NOT do, and must never start doing:
//   * It never calls `controller.fault()`. A sensor that stops answering leaves the four-wheel
//     control, the STOP path, the 250 ms lease and the CountGate exactly as they were. Sensor loss
//     is not a motion-safety event.
//   * It never acts on a reading. No low-voltage cut-off, no over-current cut-off, no gyro
//     correction. The thresholds in Config.h only set reportable flags.
//   * It never holds the motor mutex across an I2C transaction. A stuck bus must not be able to
//     delay the path that stops the motors; `SensorService::snapshot()` copies out under the lock,
//     the caller's lock scope stays sub-millisecond.
//
// The pin numbers are not known (Config.h: I2C_SDA_PIN / I2C_SCL_PIN default to -1). With -1 the
// service reports `bus:"DISABLED"` and `begin()` returns without touching Wire or any GPIO, so a
// board without sensors behaves exactly like the firmware before this file existed.

#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <math.h>
#include <atomic>

#include "Config.h"
#include "PowerINA226.h"
#include "ImuMPU6050.h"


// The transport table (::I2cBus) is declared by PowerINA226.h, the lower-level header, so this file
// and the drivers have no include cycle. Both drivers take the same three function pointers, so there
// is no alias here: their own spellings are converted at the one place the two drivers meet.



// The IMU driver is written in parallel (contract section 3, namespace `imumpu`). It is included
// when present so this file compiles and the telemetry contract is complete; `sensor_bus_test.cpp`
// exercises the scheduler and JSON with the fake bus and never needs it.
#if defined(__has_include)
#  if __has_include("ImuMPU6050.h")
#    include "ImuMPU6050.h"
#    define MIBOT_HAVE_IMU_DRIVER 1
#  endif
#endif

namespace motorbus {
// Stable reason tokens. They are the JSON `reason` field, so they must stay unique and short.
static const char* const kReasonNone = "NONE";
static const char* const kReasonI2cDisabled = "I2C_DISABLED";
static const char* const kReasonNotBegun = "NOT_BEGUN";
static const char* const kReasonNoDriver = "NO_DRIVER";
static const char* const kReasonNoDevice = "NO_DEVICE";
static const char* const kReasonReadFail = "READ_FAIL";
static const char* const kReasonShuntUnset = "SHUNT_UNSET";

// One published frame of both sensors.
//
// Everything that has not been measured this cycle is `false` / null-valued rather than zero. The
// fields below carry NaN for "no number", and the JSON writer turns NaN into `null`: a 0.00 V or
// 0.00 A reading and "we do not know" are different facts, and only one of them is safe to print.
struct Snapshot {
  uint32_t sampledAt = 0;
  uint32_t samples = 0;        // completed sample cycles since boot
  uint32_t i2cErrors = 0;      // transactions that returned false, cumulative

  bool imuPresent = false;
  bool imuValid = false;
  const char* imuReason = kReasonI2cDisabled;
  // W11: `imuAtMs` is the timestamp of the last *successful* IMU frame (not the snapshot time), so
  // a client can see how old the data really is while the frame stream is failing. `imuFaultToken`
  // is the driver's per-frame verdict ("OK" / "IMU_ZERO_FRAME" / "NACK" / ...). The two reinit
  // counters say whether a forced re-initialisation has been attempted and how the last one ended.
  uint32_t imuAtMs = 0;
  const char* imuFaultToken = kReasonI2cDisabled;
  uint32_t imuReinitCount = 0;
  bool imuLastReinitOk = false;
  uint8_t imuAddress = 0;      // the address that actually answered WHO_AM_I
  uint32_t imuSamples = 0;     // completed IMU frames since boot
  uint32_t imuErrors = 0;      // failed IMU transactions since boot
  float accelG[3] = {NAN, NAN, NAN};
  float gyroDps[3] = {NAN, NAN, NAN};
  float tempC = NAN;
  float pitchDeg = NAN;
  float rollDeg = NAN;
  float yawRateDps = NAN;
  float headingDeg = NAN;
  float yawAngleDeg = NAN;     // heading relative to the last resetHeading()
  bool headingIntegrated = true;
  bool biasCalibrated = false;
  float biasDps[3] = {NAN, NAN, NAN};

  uint32_t powerAtMs = 0;  // last INA226 sample, independent of the 200 Hz IMU snapshot
  bool powerPresent = false;
  bool powerValid = false;
  const char* powerReason = kReasonI2cDisabled;
  float busV = NAN;
  float shuntMv = NAN;
  float currentA = NAN;
  float powerW = NAN;
  double chargeMah = NAN;
  double energyWh = NAN;
  bool voltageValid = false;
  bool currentValid = false;
  float shuntOhm = INA226_SHUNT_OHM;
  uint16_t calibrationRegister = 0;
  // B4c-11: a shunt value that came from a compile-time default is not an operator calibration.
  // Only SENSORSHUNT ... CONFIRM_SET_SHUNT marks it verified (for this boot); the telemetry says
  // which of the two it is instead of presenting an unverified scale as a calibration.
  bool shuntVerified = false;
  bool underVoltage = false;
  bool overCurrent = false;
  int socPercent = -1;            // -1 means not estimable; no invented 0% value
  bool socValid = false;
  float remainingMah = NAN;
  float estimatedCapacityMah = NAN;
  const char* socMethod = "UNAVAILABLE";
  const char* socConfidence = "NONE";
  bool socIntegrationHealthy = false;
};

// How a command asked the service to change something. Returned as text for the ACK reason, so the
// caller never has to guess why a calibration or a shunt write did not happen.
struct CommandOutcome {
  bool ok = false;
  const char* reason = "REFUSED";
};

// W11: when the IMU should be force-reinitialised, and how many times.
//
// The old retry only fired while `imuPresent` was false, i.e. while the part had never answered.
// A part that answers I2C but returns nothing usable (the 2026-12-01 zero-frame fault) looked
// "present" and was therefore never repaired. The rule now covers both cases:
//   * absent                                  -> retry after the backoff,
//   * present but no usable frame for 2 s      -> retry after the backoff (a 300 ms hole is a stall,
//     not yet evidence the part reset itself).
// A failed attempt spends one of three slots and the next gap grows 5 s -> 15 s -> 60 s. A success
// clears the budget; the sketch also calls record(true) on every healthy frame, so a repair that
// needed a settling frame before it verified is not charged against a later, unrelated fault.
// Exhausted means the part is treated as dead for this boot and stops consuming cycles.
struct ImuRecovery {
  static constexpr uint32_t kInvalidHoldMs = 2000;  // present with no usable frame this long
  static constexpr uint8_t kMaxAttempts = 3;
  static uint32_t intervalMs(uint8_t attempts) {
    if (attempts == 0) return 5000;    // first repair soon after the glitch
    if (attempts == 1) return 15000;
    return 60000;                      // and then once a minute
  }
  void arm(uint32_t nowMs) { lastAtMs = nowMs ? nowMs : 1; armed = true; }
  bool due(bool present, bool valid, uint32_t invalidMs, bool allowed, uint32_t nowMs) const {
    if (!allowed || spent) return false;
    const bool failing = !present || (present && !valid && invalidMs >= kInvalidHoldMs);
    if (!failing) return false;
    if (!armed) return true;
    return uint32_t(nowMs - lastAtMs) >= intervalMs(attempts);
  }
  void record(bool ok, uint32_t nowMs) {
    lastAtMs = nowMs ? nowMs : 1; armed = true;
    if (ok) { attempts = 0; spent = false; }
    else if (attempts < kMaxAttempts) { ++attempts; if (attempts >= kMaxAttempts) spent = true; }
  }
  bool exhausted() const { return spent; }
  uint8_t attempts = 0;
  bool spent = false;
  bool armed = false;
  uint32_t lastAtMs = 0;
};

// Lock-free hand-off from the I2C task to the 40 Hz control loop.
//
// Why not read the driver directly from the motor task: Wire is not re-entrant, and an I2C
// transaction inside the motor mutex is exactly what SensorBus.h promises never to do. The sensor
// task owns the bus and publishes one frame; the control loop only ever reads these four atomics,
// so a wedged bus costs the yaw loop its data (and it stops), never the STOP path its lock.
//
// A seqlock, not a mutex: the writer is the only writer and the reader must never block. Sequence
// is odd while a write is in flight, so a torn frame is discarded rather than mixed.
class SharedImu {
 public:
  void publish(const imumpu::Sample& s) {
    const uint32_t seq = seq_.load(std::memory_order_relaxed) + 1;
    seq_.store(seq, std::memory_order_relaxed);
    heading_.store(s.headingDeg, std::memory_order_relaxed);
    rate_.store(s.yawRateDps, std::memory_order_relaxed);
    temp_.store(s.tempC, std::memory_order_relaxed);
    at_.store(s.atMs, std::memory_order_relaxed);
    valid_.store(s.valid, std::memory_order_relaxed);
    seq_.store(seq + 1, std::memory_order_release);
  }
  // Returns true only for a consistent frame. `out.valid` still says whether the driver had a good
  // read; a consistent frame can legitimately be invalid.
  bool read(imumpu::Sample& out) const {
    for (int attempt = 0; attempt < 4; ++attempt) {
      const uint32_t before = seq_.load(std::memory_order_acquire);
      if (before & 1u) continue;
      out.headingDeg = heading_.load(std::memory_order_relaxed);
      out.yawRateDps = rate_.load(std::memory_order_relaxed);
      out.tempC = temp_.load(std::memory_order_relaxed);
      out.atMs = at_.load(std::memory_order_relaxed);
      out.valid = valid_.load(std::memory_order_relaxed);
      if (seq_.load(std::memory_order_acquire) == before) return true;
    }
    return false;
  }
  uint32_t sequence() const { return seq_.load(std::memory_order_acquire); }

 private:
  std::atomic<uint32_t> seq_{0};
  std::atomic<float> heading_{0}, rate_{0}, temp_{NAN};
  std::atomic<uint32_t> at_{0};
  std::atomic<bool> valid_{false};
};

// The sampling service. One instance, owned by the sketch.
//
// It is a plain struct with function pointers for the clock and the I2C transactions so that the
// host test can drive it with a fake bus and a fake clock; nothing here reads `millis()` or `Wire`
// directly except the two `begin()`/`sample()` bodies that the sketch installs real implementations
// into.
// The MPU6050 driver declares its own imumpu::I2cBus and the INA226 driver declares the global
// ::I2cBus. Both are the same three function pointers; the Arduino build sees both headers at once,
// which the per-driver host tests never did. Converting once here keeps the two drivers untouched.
inline imumpu::I2cBus toImuBus(const ::I2cBus& in) {
  imumpu::I2cBus out;
  out.write = in.write;
  out.read = in.read;
  out.now = in.now;
  return out;
}
class SensorService {
 public:
  // Wire-free helpers: both drivers are testable against any I2cBus.

  // Bring the power monitor up. Returns false (and records why) when the board has no bus, the
  // device does not answer, or the shunt value is unusable. A refusal is a state, not an error.
  bool beginPower(const I2cBus& bus, float shuntOhm) {
    bus_ = bus;
    power_.install(bus);
    inapower::Driver::Limits limits = {};
    limits.minBusV = BATTERY_MIN_V;
    limits.maxCurrentA = BATTERY_MAX_CURRENT_A;
    power_.setLimits(limits);
    shuntOhm_ = shuntOhm;
    const bool ok = power_.begin(shuntOhm);
    publish();
    return ok;
  }

  // Bring the IMU up, independently of the power monitor: either module may be absent or faulty and
  // the other must still work. Returns false (and records why) rather than faulting anything.
  bool beginImu(const I2cBus& bus) {
    bus_ = bus;
#ifdef MIBOT_HAVE_IMU_DRIVER
    imu_.install(toImuBus(bus));   // the same function-pointer table; both drivers agree on its shape
    const bool ok = imu_.begin();
    publish();
    return ok;
#else
    (void)bus;
    publish();
    return false;
#endif
  }

  // W11: forced re-initialisation for a part that answers but yields no usable frame (or that
  // browned out and returned in its reset state). Counted, because "the firmware tried and failed"
  // and "nobody ever tried" are different diagnoses.
  bool reinitImu(const I2cBus& bus) {
    bus_ = bus;
#ifdef MIBOT_HAVE_IMU_DRIVER
    imu_.install(toImuBus(bus));
    ++imuReinitCount_;
    const bool ok = imu_.reinit();
    imuLastReinitOk_ = ok;
    publish();
    return ok;
#else
    (void)bus;
    return false;
#endif
  }

  // Bias persistence for the IMU. Installed before beginImu() so a stored bias is in force from the
  // first sample rather than after the next calibration.
  void installBiasStore(imumpu::Driver::Save save, imumpu::Driver::Load load) {
#ifdef MIBOT_HAVE_IMU_DRIVER
    imu_.installBiasStore(save, load);
#else
    (void)save; (void)load;
#endif
  }

  // ---- commands (contract section 4) ----------------------------------------------------------

  // POWERRESET: clear the mAh/Wh accumulators. Accumulators are a running sum, not a measurement
  // of this instant, so resetting them cannot invent a reading.
  CommandOutcome resetPowerAccumulators() {
    power_.resetAccumulators();
    publish();
    return {true, "POWERRESET"};
  }

  // SENSORSHUNT <milliohm> CONFIRM_SET_SHUNT.
  //
  // This is the one entry point in the firmware that can manufacture a plausible-looking but false
  // current: the calibration register is derived from the shunt, so a wrong shunt scales every
  // amp reading by the ratio of the two resistances. It therefore requires the exact confirmation
  // token and refuses an out-of-range value instead of clamping one.
  CommandOutcome setShunt(uint32_t milliohm, bool confirmed) {
    if (!confirmed) return {false, "CONFIRM_REQUIRED"};
    // 0.1 mOhm .. 1000 mOhm covers R002 (2) through R100 (100) without allowing 0 (division by
    // zero in the calibration maths) or a value so large the part could not be real.
    if (milliohm < 1 || milliohm > 1000) return {false, "RANGE_OR_COMMAND"};
    const float ohm = float(milliohm) / 1000.0f;
    shuntOhm_ = ohm;
    power_.setShuntOhm(ohm);
    // The range check above admits values the CAL formula cannot express (e.g. 1 mOhm); only a
    // written, non-zero calibration register is a verified current scale.
    if(power_.calibrationRegister()==0) {
      shuntVerified_=false;
      publish();
      return {false, "SHUNT_INVALID"};
    }
    shuntVerified_ = true;
    publish();
    return {true, "SENSORSHUNT"};
  }

  // IMUCAL <n>: zero-rate calibration. Refused while any motion mode or lease is live, because a
  // calibration sampled during a turn would bake the turn into the bias.
  CommandOutcome calibrateImu(uint16_t samples, bool motionActive) {
    if (motionActive) return {false, "TARGET_ACTIVE"};
    if (samples < 16 || samples > 4000) return {false, "RANGE_OR_COMMAND"};
#ifdef MIBOT_HAVE_IMU_DRIVER
    const char* why = kReasonNone;
    if (!imu_.calibrateBias(samples, why)) { publish(); return {false, why ? why : "CAL_FAILED"}; }
    publish();
    return {true, "IMUCAL"};
#else
    (void)samples;
    return {false, kReasonNoDriver};
#endif
  }

  // ---- sampling ------------------------------------------------------------------------------

  // One sampling cycle. Called from the 10 Hz task, never from the motor path.
  //
  // Deliberately does NOT publish: the copy into the shared snapshot happens in publish(), which the
  // caller runs under its own short-lived lock. Splitting the two is what keeps an I2C stall out of
  // the motor mutex entirely.
  // One IMU frame. Called from the 200 Hz sampling task; it does not publish, because the snapshot
  // copy takes the caller's lock and 200 Hz lock traffic on the motor mutex is exactly what this
  // file exists to avoid. The lock-free frame is published here instead.
  bool sampleImu() {
    if (!I2C_ENABLED) return false;
#ifdef MIBOT_HAVE_IMU_DRIVER
    const bool ok = imu_.poll();
    ++imuSamples_;
    if (!ok) ++imuErrors_;
    shared_.publish(imu_.sample());
    return ok;
#else
    return false;
#endif
  }

  // One power-monitor frame, at the slower 10 Hz cadence. Same bus, same task, so the two devices
  // never interleave a transaction.
  bool samplePower() {
    if (!I2C_ENABLED) return false;
    ++samples_;
    const bool ok = power_.poll();
    if (!ok) ++i2cErrors_;
    return ok;
  }

  // Legacy single cycle used by the host tests: both devices, one publish.
  void sample() {
    if (!I2C_ENABLED) return;
    sampleImu();
    samplePower();
    publish();
  }

  const SharedImu& shared() const { return shared_; }

  // Copy the published frame. The caller holds its own lock only for this copy, so the motor mutex
  // is never held across an I2C transaction.
  const Snapshot& snapshot() const { return snapshot_; }
  // Only sensorTask calls this, under sensorMutex; no I2C or motor-mutex use.
  void setBatteryEstimate(int percent, bool valid, float remainingMah, float capacityMah,
                          const char* method, const char* confidence, bool integrationHealthy) {
    snapshot_.socPercent=valid?percent:-1;
    snapshot_.socValid=valid;
    snapshot_.remainingMah=valid?remainingMah:NAN;
    snapshot_.estimatedCapacityMah=valid?capacityMah:NAN;
    snapshot_.socMethod=method?method:"UNAVAILABLE";
    snapshot_.socConfidence=confidence?confidence:"NONE";
    snapshot_.socIntegrationHealthy=integrationHealthy;
  }

  float shuntOhm() const { return shuntOhm_; }
  // True when the most recent cycle produced usable data from both devices. Used only to rate-limit
  // the sketch's SENSOR_BUS_FAULT log. W11: presence alone is not enough here - a part that answers
  // but yields no frame is exactly the fault that must keep logging.
  bool lastCycleOk() const { return snapshot_.imuValid && snapshot_.powerValid; }

  // The bus the drivers were given. The sketch fills it with Wire-backed functions; the host test
  // fills it with fakes.
  const I2cBus& bus() const { return bus_; }

  // Refresh the published frame from whichever drivers are installed. The caller runs this under
  // its own short-lived lock, after sample() has finished with the bus. Also called right after a
  // command so telemetry never shows a value from before the change.
  void publish() {
    Snapshot next = snapshot_;
    next.sampledAt = bus_.now ? bus_.now() : 0;
    next.samples = samples_;
    next.shuntOhm = shuntOhm_;
    next.shuntVerified = shuntVerified_;
    next.calibrationRegister = power_.calibrationRegister();

    if (!I2C_ENABLED) {
      next.imuPresent = false;
      next.imuValid = false;
      next.imuReason = kReasonI2cDisabled;
      next.imuFaultToken = kReasonI2cDisabled;
      next.imuAtMs = 0;
      next.powerPresent = false;
      next.powerValid = false;
      next.powerReason = kReasonI2cDisabled;
      snapshot_ = next;
      return;
    }

    const inapower::Sample& p = power_.sample();
    next.powerAtMs = p.atMs;
    // `present` is not a member of the frozen Sample: the token is the only evidence the part
    // answered. "UNAVAILABLE" = never answered, "OK" or "FAULT:<token>" = it did.
    const char* token = power_.statusToken();
    next.powerPresent = token && strcmp(token, "UNAVAILABLE") != 0;
    next.powerValid = p.voltageValid || p.currentValid;
    next.powerReason = p.reason ? p.reason : kReasonNotBegun;
    next.busV = p.voltageValid ? p.busV : NAN;
    next.shuntMv = next.powerPresent ? p.shuntMv : NAN;
    // Contract section 3: when the current path is not valid the four current-derived quantities
    // are null, never 0.00. NaN is how this struct says "no number".
    next.currentA = p.currentValid ? p.currentA : NAN;
    next.powerW = p.currentValid ? p.powerW : NAN;
    next.chargeMah = p.currentValid ? p.chargeMah : NAN;
    next.energyWh = p.currentValid ? p.energyWh : NAN;
    next.voltageValid = p.voltageValid;
    next.currentValid = p.currentValid;
    next.underVoltage = power_.underVoltage();
    next.overCurrent = power_.overCurrent();

#ifdef MIBOT_HAVE_IMU_DRIVER
    const imumpu::Sample& imu = imu_.sample();
    // W11: `present` is the lifecycle fact (WHO_AM_I answered and the registers were configured),
    // not "the last frame happened to be valid". Deriving it from statusToken() made one zero frame
    // report the whole part as absent, which in turn made every retry look like a successful rebind.
    next.imuPresent = imu_.begun() && imu_.present();
    next.imuValid = imu.valid;
    next.imuReason = imu.reason ? imu.reason : kReasonNotBegun;
    next.imuFaultToken = imu_.faultToken() ? imu_.faultToken() : kReasonNotBegun;
    next.imuAtMs = imu.atMs;
    next.imuReinitCount = imuReinitCount_;
    next.imuLastReinitOk = imuLastReinitOk_;
    // A failed poll keeps the last frame but marks it invalid (contract section 3). Publish the
    // numbers only for a valid frame, so a stale reading can never look live.
    for (int i = 0; i < 3; ++i) {
      next.accelG[i] = imu.valid ? imu.accelG[i] : NAN;
      next.gyroDps[i] = imu.valid ? imu.gyroDps[i] : NAN;
    }
    next.pitchDeg = imu.valid ? imu.pitchDeg : NAN;
    next.rollDeg = imu.valid ? imu.rollDeg : NAN;
    next.yawRateDps = imu.valid ? imu.yawRateDps : NAN;
    next.headingDeg = imu.valid ? imu.headingDeg : NAN;
    // yawAngleDeg is the same integral under the name the API contract uses. It is NOT an absolute
    // compass bearing and the frame says so with headingIntegrated.
    next.yawAngleDeg = next.headingDeg;
    next.tempC = imu.valid ? imu.tempC : NAN;
    next.imuAddress = imu_.address();
    next.imuSamples = imuSamples_;
    next.imuErrors = imuErrors_;
    next.headingIntegrated = true;
    // Calibrated *or* restored from NVS: both mean the operator has a bias in force. The bias
    // values themselves are a real measurement of the resting sensor, so they are published even
    // when the live frame is invalid - they describe the calibration, not the current reading.
    next.biasCalibrated = imu_.biasCalibrated() || imu_.loadedFromStore();
    const float* b = imu_.biasDps();
    for (int i = 0; i < 3; ++i) next.biasDps[i] = next.biasCalibrated ? b[i] : NAN;
#else
    next.imuPresent = false;
    next.imuValid = false;
    next.imuReason = kReasonNoDriver;
    next.imuFaultToken = kReasonNoDriver;
    next.imuAtMs = 0;
    for (int i = 0; i < 3; ++i) { next.accelG[i] = NAN; next.gyroDps[i] = NAN; }
    next.pitchDeg = next.rollDeg = next.yawRateDps = next.headingDeg = NAN;
    next.headingIntegrated = true;
    next.biasCalibrated = false;
#endif
    snapshot_ = next;
  }

 private:
  I2cBus bus_ = {nullptr, nullptr, nullptr};
  inapower::Driver power_;
  SharedImu shared_;
  uint32_t i2cErrors_ = 0;
#ifdef MIBOT_HAVE_IMU_DRIVER
  imumpu::Driver imu_;
  uint32_t imuSamples_ = 0, imuErrors_ = 0;
  uint32_t imuReinitCount_ = 0;
  bool imuLastReinitOk_ = false;
#endif
  float shuntOhm_ = INA226_SHUNT_OHM;
  bool shuntVerified_ = false;
  uint32_t samples_ = 0;
  Snapshot snapshot_;
};

}  // namespace motorbus
