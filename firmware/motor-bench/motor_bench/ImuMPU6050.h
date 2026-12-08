#pragma once
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <math.h>

// MPU6050 / GY-521 six-axis driver.
//
// Deliberately free of Arduino, Wire, Preferences and delay(): the I2C transport is injected as the
// function-pointer table from docs/leader/SENSOR_CONTRACT.md section 3, so the host test drives this
// driver against an in-memory register model and the firmware drives it against a real bus. A driver
// that could reach Wire directly could not be tested without a board, which is the whole point.
//
// Nothing here invents a reading. When the bus fails, the previous frame is kept but marked
// `valid=false` with a stable `reason`; a failed or absent device never yields zeros that a caller
// could mistake for "the robot is level and still".
//
// ---------------------------------------------------------------- coordinate frame & units
// Axes follow the GY-521 silkscreen: X = board right, Y = board forward, Z = up (right-handed).
// After mounting, "forward" is whichever axis the installer aligned with the chassis nose; this
// driver makes no mounting assumption and applies no axis remap.
//
//   accel : +/-2 g full scale, sensitivity 16384 LSB/g   -> accelG = raw / 16384.0
//   gyro  : +/-250 deg/s full scale, sensitivity 131 LSB/(deg/s) -> dps = raw / 131.0
//   temp  : raw / 340.0 + 36.53 degC (reported for diagnostics only, not part of Sample)
//
// Attitude from the accelerometer (gravity only, valid while not accelerating):
//   pitchDeg = atan2(-ax, sqrt(ay*ay + az*az)) * 180/pi
//   rollDeg  = atan2( ay, az)                  * 180/pi
// These are the standard GY-521 conventions; pitch is positive nose-up, roll is positive
// right-side-down.
//
// headingDeg is NOT a measurement. MPU6050 has no magnetometer, so heading is the integral of the
// bias-corrected gyro Z rate. It drifts, and it is reported with `headingIntegrated=true` so no
// downstream consumer can present it as an absolute compass bearing.

namespace imumpu {

// ---- injected I2C transport (frozen by the sensor contract) ---------------------------------
struct I2cBus {
  bool (*write)(uint8_t addr, const uint8_t* data, size_t len, const char*& reason);
  bool (*read)(uint8_t addr, uint8_t reg, uint8_t* out, size_t len, const char*& reason);
  uint32_t (*now)(void);
};

struct Sample {
  float accelG[3]{};        // X,Y,Z in g
  float gyroDps[3]{};       // X,Y,Z in deg/s, bias-corrected
  float pitchDeg=0, rollDeg=0;   // accelerometer-derived
  float yawRateDps=0;            // gyro Z, bias-corrected
  float headingDeg=0;            // integrated, unwrapped, within +/-180
  float tempC=0;                 // die temperature, diagnostics only
  uint32_t atMs=0;
  bool valid=false;
  const char* reason="UNAVAILABLE";
  // Explicit provenance for heading: always true, because there is nothing else it could be.
  // A caller that wants a measured bearing must not read headingDeg.
  bool headingIntegrated=true;
};

// Register map (only the ones this driver touches).
static constexpr uint8_t kRegSampleStart=0x3B;   // ACCEL_XOUT_H .. GYRO_ZOUT_L, 14 bytes
static constexpr uint8_t kRegConfig=0x1A;        // DLPF_CFG
static constexpr uint8_t kRegGyroConfig=0x1B;    // FS_SEL
static constexpr uint8_t kRegAccelConfig=0x1C;   // AFS_SEL
static constexpr uint8_t kRegPowerMgmt=0x6B;     // PWR_MGMT_1
static constexpr uint8_t kRegWhoAmI=0x75;
static constexpr uint8_t kWhoAmIValue=0x68;
static constexpr uint8_t kDefaultAddress=0x68;   // AD0 low
static constexpr uint8_t kAlternateAddress=0x69; // AD0 high

// Full-scale choices actually configured by begin(). Kept as named constants rather than magic
// numbers so a future range change has exactly one place to change and one place to document.
static constexpr float kAccelLsbPerG=16384.0f;   // AFS_SEL=0 -> +/-2 g
static constexpr float kGyroLsbPerDps=131.0f;    // FS_SEL=0 -> +/-250 deg/s
static constexpr float kRadToDeg=57.29577951308232f;

// Heading history depth. turnDeltaDeg() needs a past heading, and a bounded ring keeps the driver
// allocation-free and re-entrancy-free.
static constexpr int kHistory=16;

struct Driver {
  // ---- lifecycle -----------------------------------------------------------------------------
  void install(const I2cBus& bus) {bus_=bus;}
  bool installed() const {return bus_.read && bus_.write && bus_.now;}

  // Probes the address, validates WHO_AM_I, then wakes the device and writes the range/filter
  // configuration. Returns false and leaves the driver unusable (statusToken()=="UNAVAILABLE")
  // if any step fails: a device that did not answer correctly must not be polled later.
  //
  // W11 (2026-12-02): `forceReinit` skips the `begun_` short-circuit. A part that browned out and
  // came back answers I2C at 0x68 but sits in its power-on default (PWR_MGMT_1=0x40 SLEEP, every
  // output register zero). The old begin() returned `present_` immediately for such a part, so no
  // later call could ever wake it again. The forced path re-probes, wakes and reconfigures, and -
  // because ACKing writes is not by itself evidence that the part is converting again - decodes the
  // first usable frame before it reports success. `reinit()` is the named entry point for that path.
  bool begin(bool forceReinit=false) {
    if(!installed()) {fail("I2C_UNAVAILABLE");return false;}
    if(begun_ && !forceReinit) return present_;
    const char* why="PROBE_FAILED";
    // AD0 floating/low is 0x68; with AD0 tied high the same die answers at 0x69. Try the documented
    // address first so a normal module never pays for the alternative.
    uint8_t who=0;
    bool answered=false;
    // A plain array rather than a brace-init list: this header is freestanding (no <initializer_list>),
    // so a range-for over an initializer list would not compile in the host-test toolchain.
    const uint8_t candidates[2]={kDefaultAddress,kAlternateAddress};
    for(uint8_t i=0;i<2;++i) {
      const uint8_t addr=candidates[i];
      why="PROBE_FAILED";
      if(!bus_.read(addr,kRegWhoAmI,&who,1,why)) continue;
      answered=true;
      if(who!=kWhoAmIValue) {fail("WHO_AM_I_MISMATCH");present_=false;return false;}
      address_=addr;
      break;
    }
    if(!answered) {fail(why);present_=false;return false;}
    // Wake from sleep. The reset value of PWR_MGMT_1 is 0x40 (SLEEP set); writing 0x00 is the
    // documented wake step (W11 needs it even when the part reset itself), and 0x01 then selects the
    // gyro X PLL as the clock source, because the internal oscillator drifts far more.
    if(!writeReg(kRegPowerMgmt,0x00,why)) {fail(why);present_=false;return false;}
    if(!writeReg(kRegPowerMgmt,0x01,why)) {fail(why);present_=false;return false;}
    // DLPF_CFG=3: accel 44 Hz / gyro 42 Hz bandwidth, 4.9 ms gyro delay. Enough to reject the
    // chassis motor vibration without adding latency the control loop cannot afford.
    if(!writeReg(kRegConfig,0x03,why)) {fail(why);present_=false;return false;}
    if(!writeReg(kRegGyroConfig,0x00,why)) {fail(why);present_=false;return false;}  // +/-250 dps
    if(!writeReg(kRegAccelConfig,0x00,why)) {fail(why);present_=false;return false;} // +/-2 g
    // M4: the raw-frame watchdog starts from a clean slate, so a re-begin cannot inherit a freeze
    // window that was opened by a previous session.
    hasLastRaw_=false;rawUnchangedSinceMs_=0;
    present_=true;begun_=true;
    // W11: every sample sets the fault token, and a successful bring-up has no fault to report.
    faultToken_="OK";
    if(!forceReinit) return true;
    // Verification frame. Clearing SLEEP does not make the output registers change on the next bus
    // clock, so a few polls are allowed, paced by the injected clock (the driver may not call
    // delay()). The retry count and the elapsed cap bound the call; the inner guard keeps a clock
    // stub that never advances (host test) from spinning here forever.
    const uint32_t startedMs=bus_.now();
    for(uint8_t attempt=0;attempt<4;++attempt) {
      if(poll()) return true;
      if(uint32_t(bus_.now()-startedMs)>=20u) break;
      const uint32_t waitStart=bus_.now();
      for(uint32_t guard=0;guard<50000u;++guard) {
        if(uint32_t(bus_.now()-waitStart)>=5u) break;
      }
    }
    // The part answered and accepted the configuration; what failed is the frame check. `poll()`
    // already left the specific cause in faultToken_ ("IMU_ZERO_FRAME", "READ_FAILED", ...). The
    // part stays present so the 200 Hz sampling loop keeps observing it and can recover on its own
    // the moment it does produce a usable frame.
    return false;
  }

  // W11: named forced re-initialisation. Unlike begin(), this never short-circuits on begun_ and
  // only returns true after a usable frame has been decoded (see begin(bool) above).
  bool reinit() {return begin(true);}

  // One non-blocking burst read. A 14-byte transfer at 400 kHz is ~0.4 ms of bus time; nothing here
  // waits, retries or delays, so a wedged device costs the caller one failed transaction, not a
  // stalled control loop.
  bool poll() {
    // Report the cause begin() actually found instead of a generic NOT_INITIALIZED. The sample
    // frame's reason is what SENSORSTATUS and /api/imu surface, so masking it here is what makes
    // "the IMU is not wired" and "the IMU answered with the wrong WHO_AM_I" look identical.
    if(!begun_ || !present_) {sample_.valid=false;sample_.reason=faultToken_;return false;}
    const char* why="READ_FAILED";
    uint8_t raw[14]{};
    if(!bus_.read(address_,kRegSampleStart,raw,14,why)) {
      // Keep the last frame in place but withdraw its validity: the caller must be able to tell
      // "no new data" from "the robot is still".
      sample_.valid=false;
      sample_.reason=why;
      faultToken_=why;
      return false;
    }
    const uint32_t at=bus_.now();
    // ---- M4: a frame that cannot have changed is not a measurement -----------------------------
    // Two failure modes the transport cannot report. (1) A device that answers but returns an
    // all-zero frame: every byte at 0x3B..0x48 zero means the part is not converting (still asleep,
    // stuck reset, or a bus that returns zeros instead of NAKing). Taken at face value that is a
    // perfectly level, perfectly still car - the one reading that lets a yaw loop or a heading hold
    // believe it is doing well. (2) A device or bus that keeps answering with the *same* 14 bytes:
    // a latched output register, a cache, or a slave holding the previous burst. Its integrated
    // heading stops advancing while the wheels keep turning.
    // Both are withdrawn as readings rather than smoothed over: the caller already treats
    // valid=false as "stop steering by this frame", and the reason names which fault it was.
    {
      bool allZero=true;
      for(int i=0;i<14;++i) if(raw[i]!=0) {allZero=false;break;}
      if(allZero) {sample_.valid=false;sample_.reason="IMU_ZERO_FRAME";faultToken_="IMU_ZERO_FRAME";return false;}
    }
    {
      bool same=hasLastRaw_;
      if(same) for(int i=0;i<14;++i) if(raw[i]!=lastRaw_[i]) {same=false;break;}
      if(same) {
        // The frame has not changed. It only becomes a fault once the repetition has lasted a while:
        // a genuinely still car still toggles the low bits of at least one axis most of the time,
        // and one repeated frame at 200 Hz is not evidence of anything.
        if(uint32_t(at-rawUnchangedSinceMs_)>=kRawFreezeMs) {
          sample_.valid=false;sample_.reason="IMU_FROZEN_RAW";faultToken_="IMU_FROZEN_RAW";return false;
        }
      } else {
        for(int i=0;i<14;++i) lastRaw_[i]=raw[i];
        hasLastRaw_=true;
        rawUnchangedSinceMs_=at;
      }
    }
    const int16_t ax=int16_t(uint16_t(raw[0])<<8|raw[1]);
    const int16_t ay=int16_t(uint16_t(raw[2])<<8|raw[3]);
    const int16_t az=int16_t(uint16_t(raw[4])<<8|raw[5]);
    // Bytes 6-7 are TEMP_OUT_H/L, inside the same 14-byte burst: the temperature costs no extra
    // transaction. It is reported for diagnostics only and never enters an attitude calculation.
    const int16_t temp=int16_t(uint16_t(raw[6])<<8|raw[7]);
    const int16_t gx=int16_t(uint16_t(raw[8])<<8|raw[9]);
    const int16_t gy=int16_t(uint16_t(raw[10])<<8|raw[11]);
    const int16_t gz=int16_t(uint16_t(raw[12])<<8|raw[13]);

    Sample next=sample_;
    next.accelG[0]=float(ax)/kAccelLsbPerG;
    next.accelG[1]=float(ay)/kAccelLsbPerG;
    next.accelG[2]=float(az)/kAccelLsbPerG;
    next.gyroDps[0]=float(gx)/kGyroLsbPerDps-bias_[0];
    next.gyroDps[1]=float(gy)/kGyroLsbPerDps-bias_[1];
    next.gyroDps[2]=float(gz)/kGyroLsbPerDps-bias_[2];
    next.yawRateDps=next.gyroDps[2];
    next.tempC=float(temp)/340.0f+36.53f;
    next.pitchDeg=atan2f(-next.accelG[0],sqrtf(next.accelG[1]*next.accelG[1]+next.accelG[2]*next.accelG[2]))*kRadToDeg;
    next.rollDeg=atan2f(next.accelG[1],next.accelG[2])*kRadToDeg;

    // M4: `at` was sampled immediately after the burst read, above; reuse it rather than reading
    // the clock a second time (two samples would put the freeze window and the heading integral on
    // slightly different clocks for the same frame).
    // Integrate heading over the real elapsed time. A gap longer than 1 s (sensor task starved,
    // board just booted) is not integrated: extrapolating a long interval would fabricate rotation.
    if(lastPollMs_!=0) {
      const uint32_t deltaMs=uint32_t(at-lastPollMs_);
      if(deltaMs>0 && deltaMs<=1000) heading_=wrapDeg(heading_+next.yawRateDps*float(deltaMs)/1000.0f);
    }
    lastPollMs_=at;
    next.headingDeg=heading_;
    next.headingIntegrated=true;
    next.atMs=at;
    next.valid=true;
    next.reason="NONE";
    faultToken_="OK";
    sample_=next;
    pushHistory(at,heading_);
    return true;
  }

  const Sample& sample() const {return sample_;}

  // ---- gyro bias -------------------------------------------------------------------------
  // Bias is whatever the gyro reads while the robot is standing still. Calibration must therefore
  // be requested by an operator who has confirmed the chassis is not moving; this driver cannot
  // verify that and does not pretend to.
  using Save = bool(*)(const float biasDps[3]);
  using Load = bool(*)(float biasDps[3]);
  void installBiasStore(Save save,Load load) {
    save_=save;load_=load;
    if(load_) {
      float stored[3]{};
      if(load_(stored)) {for(int i=0;i<3;++i)bias_[i]=stored[i];biasLoaded_=true;}
    }
  }
  bool loadedFromStore() const {return biasLoaded_;}
  bool biasCalibrated() const {return biasCalibrated_;}

  bool calibrateBias(uint16_t samples,const char*& reason) {
    // Same rule as poll(): hand the caller the cause begin() recorded, not a blanket
    // NOT_INITIALIZED that erases whether the part was absent, mis-identified or unwritable.
    if(!begun_ || !present_) {sample_.valid=false;sample_.reason=faultToken_;reason=faultToken_;return false;}
    if(samples<2 || samples>4000) {reason="RANGE";return false;}
    calibrating_=true;
    double sum[3]{};
    const char* why="READ_FAILED";
    for(uint16_t i=0;i<samples;++i) {
      uint8_t raw[14]{};
      if(!bus_.read(address_,kRegSampleStart,raw,14,why)) {
        calibrating_=false;reason=why;
        sample_.valid=false;sample_.reason=why;faultToken_=why;
        return false;
      }
      sum[0]+=double(int16_t(uint16_t(raw[8])<<8|raw[9]))/kGyroLsbPerDps;
      sum[1]+=double(int16_t(uint16_t(raw[10])<<8|raw[11]))/kGyroLsbPerDps;
      sum[2]+=double(int16_t(uint16_t(raw[12])<<8|raw[13]))/kGyroLsbPerDps;
    }
    float next[3];
    for(int i=0;i<3;++i) next[i]=float(sum[i]/double(samples));
    // A mean larger than the full-scale range means the device is returning garbage, not a bias.
    for(int i=0;i<3;++i) if(!isfinite(next[i]) || fabsf(next[i])>250.0f) {calibrating_=false;reason="BIAS_OUT_OF_RANGE";return false;}
    for(int i=0;i<3;++i) bias_[i]=next[i];
    biasCalibrated_=true;
    calibrating_=false;
    if(save_) biasLoaded_=save_(bias_);
    // The heading accumulated before calibration is the integral of the *uncalibrated* bias, so it
    // is not a pose the operator ever measured. Restart it at zero rather than leave a number that
    // looks like a measurement and is really the calibration error integrated over the boot.
    resetHeading(0);
    reason="NONE";
    return true;
  }

  // ---- heading feedback for encoder/gyro fusion -------------------------------------------
  // Heading change since a past poll. `sinceMs` older than the retained history returns the change
  // over the oldest retained frame, which is what a caller with a stale timestamp should get rather
  // than a silently wrong number.
  float turnDeltaDeg(uint32_t sinceMs) const {
    if(!haveHistory_) return 0;
    const Hist* pick=&history_[0];
    for(int i=0;i<kHistory;++i) {
      const Hist& h=history_[i];
      if(!h.used) continue;
      // Unsigned comparison so the millis() wrap stays correct.
      if(int32_t(h.atMs-sinceMs)<=0 && int32_t(h.atMs-pick->atMs)>0) pick=&h;
    }
    return wrapDeg(heading_-pick->headingDeg);
  }
  void resetHeading(float toDeg) {
    heading_=wrapDeg(toDeg);
    sample_.headingDeg=heading_;
    // The history belongs to the previous heading origin, so it is discarded rather than rebased.
    for (auto& frame : history_) frame = Hist{};
    haveHistory_=false;
    pushHistory(lastPollMs_?lastPollMs_:0,heading_);
  }
  float headingDeg() const {return heading_;}

  // ---- diagnostics ------------------------------------------------------------------------
  bool present() const {return present_;}
  bool begun() const {return begun_;}
  uint8_t address() const {return address_;}
  const float* biasDps() const {return bias_;}
  // W11: the token describing the most recent frame. "UNAVAILABLE" before the part has answered,
  // "OK" after a good frame, and the specific cause ("IMU_ZERO_FRAME", "NACK", ...) otherwise.
  // statusToken() must not be used to decide whether the part is there: a present part with one
  // bad frame is not an absent part.
  const char* faultToken() const {return faultToken_;}
  const char* statusToken() const {
    if(!begun_ || !present_) return "UNAVAILABLE";
    if(calibrating_) return "CALIBRATING";
    if(!sample_.valid) return faultToken_;
    return "OK";
  }

private:
  struct Hist {uint32_t atMs=0;float headingDeg=0;bool used=false;};
  void fail(const char* why) {
    // A fault token is a literal, so it stays valid for the caller to hold.
    faultToken_=why;
    sample_.valid=false;
    sample_.reason=why;
    if(why && strcmp(why,"I2C_UNAVAILABLE")==0) present_=false;
  }
  bool writeReg(uint8_t reg,uint8_t value,const char*& why) {
    const uint8_t data[2]={reg,value};
    return bus_.write(address_,data,2,why);
  }
  static float wrapDeg(float deg) {
    if(!isfinite(deg)) return 0;
    while(deg>180.0f) deg-=360.0f;
    while(deg<-180.0f) deg+=360.0f;
    return deg;
  }
  void pushHistory(uint32_t at,float heading) {
    // Overwrite the oldest slot: a bounded ring, no allocation.
    int victim=0;
    for(int i=0;i<kHistory;++i) {
      if(!history_[i].used) {victim=i;break;}
      if(int32_t(history_[i].atMs-history_[victim].atMs)<0) victim=i;
    }
    history_[victim]={at,heading,true};
    haveHistory_=true;
  }

  I2cBus bus_{};
  uint8_t address_=kDefaultAddress;
  bool begun_=false,present_=false,calibrating_=false;
  bool biasCalibrated_=false,biasLoaded_=false;
  float bias_[3]{};
  float heading_=0;
  uint32_t lastPollMs_=0;
  // ---- M4: raw-frame freeze detector --------------------------------------------------------
  // `lastRaw_` is the last burst that was actually different from the one before it, and
  // `rawUnchangedSinceMs_` is when that difference was seen. `hasLastRaw_` keeps the first frame
  // after begin() from being compared against a zero-filled buffer it never actually read.
  uint8_t lastRaw_[14]{};
  bool hasLastRaw_=false;
  uint32_t rawUnchangedSinceMs_=0;
  // How long the same 14 bytes may repeat before the frame is withdrawn. 300 ms at the 5 ms sensor
  // cadence is 60 identical bursts: long enough that a still car is never accused, short enough
  // that a frozen part cannot steer a whole turn.
  static constexpr uint32_t kRawFreezeMs=300;
  Hist history_[kHistory]{};
  bool haveHistory_=false;
  Sample sample_{};
  const char* faultToken_="UNAVAILABLE";
  Save save_=nullptr;
  Load load_=nullptr;
};

// W11: age of the last successful frame, from its own timestamp rather than the publish time.
// `frameAtMs == 0` means no frame has ever been stamped, which is not an age; the caller reports it
// as unknown rather than as "ms since boot". Returns true when `ageMs` was written.
inline bool frameAgeMs(uint32_t frameAtMs,uint32_t nowMs,uint32_t& ageMs) {
  if(frameAtMs==0) return false;
  ageMs=uint32_t(nowMs-frameAtMs);
  return true;
}

} // namespace imumpu
