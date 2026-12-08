#pragma once
/*
 * MiBot 9 3S LiPo SoC estimator (pure C++, no Arduino/RTOS dependency).
 *
 * Uses MIT-licensed battery-percent voltage curves/display stabilizer by
 * Alix ANNERAUD (see third_party/battery-percent-LICENSE.txt) and adapts
 * the independent coulomb-counter + quiet-voltage correction approach of
 * Abashesh Ranabhat's ESP32-Based-Battery-Telemetry-Monitor
 * (see third_party/Alpha107-battery-model-LICENSE.txt).
 *
 * This is an estimate, not a cell-level BMS or a protection circuit.
 */
#include <stdint.h>
#include <math.h>
#include <algorithm>
#include "battery_percent.h"

namespace mibotsoc {

// Pack model: 3S LiPo, 3000 mAh nominal (docs/HARDWARE.md "Battery: 3S, 11.1 V nominal, 3000 mAh").
// These are the documented hardware spec, not a measured capacity/curve, so the SoC is reported with
// LOW/MEDIUM confidence and never as calibrated (see Result.confidence). A real capacity/OCV sweep is
// still an open calibration item; nothing here may be quoted as a measurement.
static constexpr float kCapacityMah = 3000.0f;
static constexpr uint8_t kSeriesCells = 3;
static constexpr uint32_t kMaxSampleGapMs = 1500;
static constexpr uint32_t kRestDurationMs = 60u * 1000u;
static constexpr uint32_t kRestCorrectionIntervalMs = 30u * 1000u;
static constexpr uint32_t kStoreIntervalMs = 10u * 60u * 1000u;

struct Reading {
  float busV = NAN;
  float currentA = NAN; // INA226 convention: positive means pack discharging
  uint32_t atMs = 0;
  bool voltageValid = false;
  bool currentValid = false;
  bool motorsIdle = false;
};
struct Result {
  bool valid = false;
  uint8_t percent = 0;
  float remainingMah = NAN;
  float capacityMah = kCapacityMah;
  const char* method = "UNAVAILABLE"; // VOLTAGE, RESTORED, HYBRID
  const char* confidence = "NONE"; // LOW or MEDIUM (never assert calibrated HIGH)
  bool integrationHealthy = false;
};
struct Persist {
  uint32_t version = 1;
  float remainingMah = NAN;
  float lastVoltage = NAN;
  float capacityMah = kCapacityMah;
  uint32_t checksum = 0;
};
inline uint32_t checksum(const Persist& p) {
  uint32_t hash = 2166136261u;
  auto mix = [&hash](const void* ptr,size_t len) {
    const uint8_t* data=static_cast<const uint8_t*>(ptr);
    for(size_t i=0;i<len;++i) hash=(hash^data[i])*16777619u;
  };
  mix(&p.version,sizeof p.version);
  mix(&p.remainingMah,sizeof p.remainingMah);
  mix(&p.lastVoltage,sizeof p.lastVoltage);
  mix(&p.capacityMah,sizeof p.capacityMah);
  return hash;
}
inline bool crediblePersist(const Persist& p) {
  return p.version == 1 && p.checksum == checksum(p) &&
    isfinite(p.capacityMah) && fabsf(p.capacityMah-kCapacityMah)<1.0f &&
    isfinite(p.remainingMah) && p.remainingMah>=0.0f && p.remainingMah<=kCapacityMah &&
    isfinite(p.lastVoltage) && p.lastVoltage>=8.0f && p.lastVoltage<=13.0f;
}

class Estimator {
 public:
  Estimator() {battery_percent_stabilizer_init(&display_,1,15000);}
  void offerRestore(const Persist& p) {
    stored_ = p; restoreReady_ = crediblePersist(p);
  }
  void update(const Reading& r) {
    if(!r.voltageValid || !isfinite(r.busV) || r.busV<8.0f || r.busV>13.0f ||
       r.atMs==0) {
      // Bad sensor data cannot advance the counter or become a new percentage.
      continuous_=false; haveCurrent_=false; restStarted_=false;
      result_.valid=false; result_.integrationHealthy=false;
      // Telemetry publishes null while invalid, but retain the last displayed
      // percent. Re-priming here would jump straight to the raw coulomb/OCV
      // estimate on recovery and bypass the 15-second display rate limit.
      // A genuinely new boot uses a fresh Estimator with an unprimed display.
      return;
    }
    const uint32_t packMv = uint32_t(lroundf(r.busV*1000.0f));
    const float ocvPercent = float(battery_percent_from_pack(
      &battery_percent_curve_lipo,packMv,kSeriesCells));
    if(!established_) {
      // A previously persisted SoC is usable only when this battery appears to
      // be the same pack. Battery swap/charge while powered off is not observable.
      // A pack charged while the robot was off can have higher voltage than
      // the last saved reading: do not resurrect an obviously old low SoC.
      const bool loaded = !r.motorsIdle ||
        (r.currentValid && isfinite(r.currentA) && fabsf(r.currentA)>0.25f);
      // Under motor load the pack can sag by >0.7 V. Keep a checksum-verified
      // previous estimate rather than replacing it with a false low-voltage SoC.
      const bool plausible = restoreReady_ &&
        r.busV<=stored_.lastVoltage+0.40f &&
        r.busV>=stored_.lastVoltage-(loaded?1.80f:0.70f);
      if(!plausible && loaded) {
        // No trustworthy persisted state: wait for motors to be idle before using
        // an OCV estimate. Otherwise a throttle spike looks like an empty battery.
        result_.valid=false;
        return;
      }
      remainingMah_ = plausible ? stored_.remainingMah :
        kCapacityMah*ocvPercent/100.0f;
      restored_ = plausible; established_=true;
    }
    // Reject a gap rather than pretending the last measured current held for minutes.
    const uint32_t dt = haveCurrent_ ? uint32_t(r.atMs-lastAt_) : 0;
    const bool goodCurrent = r.currentValid && isfinite(r.currentA) &&
      fabsf(r.currentA)<=8.0f; // R010/INA226 practical +/-8.19A shunt range
    // An unobserved current gap is not time at rest: reset the OCV settle clock.
    // In particular do not let five minutes of missing INA226 samples count as
    // five minutes of stable voltage for an immediate correction.
    if(haveCurrent_ && dt>kMaxSampleGapMs) {
      restStarted_=false;relaxed_=false;continuous_=false;
    }
    if(goodCurrent && haveCurrent_ && dt>0 && dt<=kMaxSampleGapMs) {
      remainingMah_ -= r.currentA*1000.0f*float(dt)/3600000.0f;
      remainingMah_ = std::max(0.0f,std::min(kCapacityMah,remainingMah_));
      continuous_=true; ++validSamples_;
    } else if(!goodCurrent || (haveCurrent_ && dt>kMaxSampleGapMs)) {
      continuous_=false;
    }
    haveCurrent_=goodCurrent;lastAt_=r.atMs; lastVoltage_=r.busV;
    // OCV is only approximated after an extended, quiet, light-load period.
    // ESP32-S3 + Wi-Fi + always-on FM1828 lidar draw ~0.18..0.35 A at idle, so 0.45 A is the idle ceiling.
    const bool rest = r.motorsIdle && goodCurrent &&
      fabsf(r.currentA)<=0.45f;
    // Self-heal large coulomb-vs-OCV divergence (e.g. stuck at 0% after off-shunt charging or stale NVS):
    // when idle and pack voltage clearly disagrees with remainingMah by >=25%, resync directly to OCV.
    const float currentPct = 100.0f * remainingMah_ / kCapacityMah;
    if (rest && fabsf(ocvPercent - currentPct) >= 25.0f &&
        (!restStarted_ || uint32_t(r.atMs - restStartAt_) >= 5000u)) {
      if (!restStarted_) {
        restStarted_ = true; restStartAt_ = r.atMs;
        lastCorrectionAt_ = r.atMs; restStartVoltage_ = r.busV;
      } else if (fabsf(restStartVoltage_ - r.busV) <= 0.12f) {
        remainingMah_ = kCapacityMah * ocvPercent / 100.0f;
        lastCorrectionAt_ = r.atMs;
        relaxed_ = true;
      }
    }
    if(rest) {
      if(!restStarted_) {
        restStarted_=true; restStartAt_=r.atMs;
        lastCorrectionAt_=r.atMs; restStartVoltage_=r.busV;
      } else if(fabsf(restStartVoltage_-r.busV)>0.09f) {
        relaxed_=false;
        restStartAt_=r.atMs;lastCorrectionAt_=r.atMs;
        restStartVoltage_=r.busV;
      } else if(uint32_t(r.atMs-restStartAt_)>=kRestDurationMs &&
               uint32_t(r.atMs-lastCorrectionAt_)>=kRestCorrectionIntervalMs) {
        // A 10% blend per minute, not an instantaneous voltage-percent jump.
        const float wanted=kCapacityMah*ocvPercent/100.0f;
        remainingMah_=remainingMah_*0.90f+wanted*0.10f;
        lastCorrectionAt_=r.atMs;
        relaxed_=true;
      }
    } else {restStarted_=false;relaxed_=false;}
    // voltage alone = LOW confidence; current-assisted = MEDIUM estimate.
    result_.valid=true;
    result_.remainingMah=remainingMah_;
    result_.capacityMah=kCapacityMah;
    result_.method=validSamples_>0?"HYBRID":restored_?"RESTORED":"VOLTAGE";
    result_.confidence=validSamples_>0 && continuous_?"MEDIUM":"LOW";
    result_.integrationHealthy=continuous_ && goodCurrent;
    const uint8_t raw=uint8_t(std::max(0.0f,std::min(100.0f,roundf(100.0f*remainingMah_/kCapacityMah))));
    // The vendor display stabilizer steps by at most 1 percent every 15 seconds.
    // Upward correction is allowed only with observed charge flow or after rest anchoring.
    const bool movingUp = r.currentValid && r.currentA < -0.05f;
    result_.percent=battery_percent_stabilizer_update(
      &display_,raw,movingUp || (relaxed_ && raw>display_.value),r.atMs);
  }
  Result result() const {return result_;}
  Persist persisted() const {
    Persist p{};p.remainingMah=remainingMah_;p.capacityMah=kCapacityMah;
    p.lastVoltage=lastVoltage_;p.checksum=checksum(p);return p;
  }
  bool shouldSave(uint32_t nowMs,float lastStoredMah,uint32_t lastStoredAt) const {
    if(!result_.valid || validSamples_<2) return false;
    if(!isfinite(lastStoredMah)) return true;
    return uint32_t(nowMs-lastStoredAt)>=kStoreIntervalMs ||
           fabsf(remainingMah_-lastStoredMah)>=kCapacityMah*0.02f;
  }
 private:
  Persist stored_{};
  battery_percent_stabilizer_t display_{};
  Result result_{};
  float remainingMah_=NAN,lastVoltage_=NAN,restStartVoltage_=NAN;
  uint32_t lastAt_=0,restStartAt_=0,lastCorrectionAt_=0;
  uint32_t validSamples_=0;
  bool restoreReady_=false,established_=false,restored_=false;
  bool haveCurrent_=false,continuous_=false,restStarted_=false,relaxed_=false;
};

} // namespace mibotsoc
