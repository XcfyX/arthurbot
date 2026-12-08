#include "Config.h"
#include "MotorPwm.h"
#include "DriveProtection.h"
#include "I2cHealth.h"
#include "CountWrap.h"
#include "MotionParams.h"
#include "SensorBus.h"
#include "SensorFields.h"
#include "SensorCommands.h"
#include "PowerGuard.h"
#include "BatterySoc.h"
#include "Odometry.h"
#include "TrajectoryHistory.h"
#include "GyroBias.h"
#include <Arduino.h>
#include <stddef.h>
#include <Wire.h>
#include <esp_task_wdt.h>
#include "FM1828Device.h"
// COMMSTATUS formats nested telemetry; the default 8 KiB loop stack overflows on UART.
SET_LOOP_TASK_STACK_SIZE(16384);
#include <driver/gpio.h>
#include "Safety.h"
#include "ImuFreshness.h"
#include "Encoders.h"
#include "Hil.h"
#include <atomic>
#include <Preferences.h>
#include "SpeedControl.h"
#include "AutoDegrade.h"
static wheelspeed::Chassis chassis;
// Second layer, SHADOW MODE (owner ruling 2026-11-28): the monitor only reports suspicions. It never
// latches a wheel, never writes the mask and never stops the car; see AutoDegrade.h.
static autodegrade::Monitor autoDegrade;
// P1: continuous-staleness latch shared by the encoder sampler and the motor watchdog.
static wheelspeed::StaleLatch encoderStale;
// P1 log edge: one line when the verdict starts, one when it clears, never one per 5 ms tick.
static bool encoderStaleLogged=false;
// HIL feedback source (docs/hil/HIL_CONTRACT.md §3). Declared before any output path so the
// isolation check cannot be bypassed by a later definition.
static motorbench::Hil hil;
static void logEvent(const char* code,int level);
static bool otaInProgress();

static SemaphoreHandle_t mutex;
static QueueHandle_t encoderSamples;
static bool encoderHasSample=false;
static bool attached[4][2]{};
static bool hardwareReady=false;
static std::atomic<bool> batteryMotorsIdle{true};
static int previous[4]{};
// Logical (pre-inversion) PWM actually applied last frame. B4-07 slew and the B4-08/B4-09 limits
// compare against this, not against the requested value.
static int lastApplied[4]{};
// Published by the I2C owner task so the 100 Hz output gate never blocks on sensorMutex.
static std::atomic<float> packVoltageV{NAN};
static std::atomic<uint32_t> packVoltageAt{0};
static std::atomic<float> boardTempC{NAN};
// B4-16: one recovery policy for the whole bus; only the sensor task calls the pin-level routine.
static i2chealth::Policy i2cPolicy;
static std::atomic<unsigned> i2cRecoveries{0};
// B4-23: low-water marks of the tasks whose stacks are only a few KiB; UINT32_MAX means "not measured".
static std::atomic<uint32_t> motorStackMin{UINT32_MAX},loopStackMin{UINT32_MAX},encoderStackMin{UINT32_MAX},sensorStackMin{UINT32_MAX};
// P1 (2026-12-05, Issue #547 B1): worst gap between two COMPLETED motor ticks since boot.
// MOTOR_TASK_STALL latches when that gap reaches 1000 ms (see the check further down), but
// the gap itself was unobservable: "starved for 1200 ms" and "wedged for 3 s" need different
// fixes and looked identical from /api/diag. This is read-only telemetry; it never feeds a
// decision, a threshold, or the stop path.
static std::atomic<uint32_t> motorTickGapMax{0};
static uint32_t motorTickLastAt=0;
static bool motorStackLowLogged=false,loopStackLowLogged=false;
// Logical (pre-inversion) PWM last written to each wheel. The shadow auto-degrade monitor needs the
// command as the operator/regulator meant it, not the pin's inverted value.
static int lastCommanded[4]{};
// Guard helpers are implemented after ODOM and motor Controller declarations.
// No hardware operation is allowed in these forward declarations.
static uint32_t fm1828GuardCurrentOrigin();
static void fm1828GuardFilter(const int wanted[4],int allowed[4],
                              uint32_t now,uint32_t currentOrigin);
static bool fm1828GuardShouldLatch(const int previous[4],
                                   uint32_t now,uint32_t currentOrigin);

// STOP, loss of authority, initialization and a failed output write retain
// the original unambiguous 00 coast state. Only normal same-direction PWM
// updates avoid the old unconditional 8-channel low pulse.
static bool coastAllMotorPins() {
  bool ok=true;
  for(int i=0;i<4;++i)for(int p=0;p<2;++p) if(attached[i][p])
    ok=ledcWrite(p?MOTORS[i].in2:MOTORS[i].in1,0) && ok;
  for(int& value:previous)value=0;
  for(int& value:lastApplied)value=0;
  for(int& value:lastCommanded)value=0;
  batteryMotorsIdle.store(true,std::memory_order_relaxed);
  return ok;
}
static bool writeFourOutputs(const int values[4]) {
  // Degraded mode: a disabled wheel is forced to zero on every frame, whoever asked for it. This is
  // the last gate before the pins, so even a stale non-zero target cannot reach a dead wheel's bridge.
  // The remaining wheels are also capped to the degraded ceiling (user mask only; the shadow monitor
  // has no say here), so a client cannot outrun the three-wheel policy.
  const unsigned wheelMask=degraded::mask();
  const int baseCeiling=degraded::pwmCeiling(wheelMask,PWM_CEILING);
  // B4-09: the MPU6050 die temperature is a board-temperature proxy only (no motor thermistor is
  // fitted), so it can lower the ceiling and latch a clearable stop, never raise anything.
  const int thermalCeiling=thermal::pwmCeiling(boardTempC.load(std::memory_order_relaxed),baseCeiling);
  const int ceiling=(thermalCeiling<baseCeiling)?thermalCeiling:baseCeiling;
  if(hil.active) {
    batteryMotorsIdle.store(true,std::memory_order_relaxed);
    // HIL changes telemetry only; never touch any physical H-bridge pin.
    for(int i=0;i<4;++i) {
      const int value=degraded::clampWheelOutput(wheelMask,i,
        (values[i]<-PWM_CEILING||values[i]>PWM_CEILING)?0:degraded::clampPwm(values[i],ceiling));
      lastCommanded[i]=value;
      previous[i]=MOTORS[i].inverted?-value:value;
    }
    return true;
  }
  // The original PWM range check MUST precede the veto. An illegal 300
  // must still fault instead of being disguised as a laser-blocked zero.
  for(int i=0;i<4;++i) if(values[i]<-PWM_CEILING || values[i]>PWM_CEILING) {
    coastAllMotorPins();
    return false;
  }
  // B4-08 lives in writeOutputs(): manual PWM is open-loop, so a sagging pack changes the wheel
  // speed for the same duty. The closed-loop paths keep their own feedback and their own PWM limit.
  const uint32_t nowMs=millis();
  int commanded[4]{};
  for(int i=0;i<4;++i) commanded[i]=degraded::clampWheelOutput(wheelMask,i,
    degraded::clampPwm(values[i],ceiling));
  int guarded[4]{};
  fm1828GuardFilter(commanded,guarded,nowMs,fm1828GuardCurrentOrigin());
  // B4-07: slew only acceleration and same-direction magnitude changes downward. A zero target is
  // applied immediately (a ramped stop would be a stop that does not stop); a start or reversal
  // ramps up from zero, and the reversal interlock below still switches through 00 first.
  static uint32_t slewAt=0;
  const uint32_t slewDt=slewAt?uint32_t(nowMs-slewAt):uint32_t(1);
  slewAt=nowMs;
  static constexpr int kSlewUpPwmPerSecond=900, kSlewDownPwmPerSecond=1200; // first pass, to be calibrated
  int applied[4]{};
  for(int i=0;i<4;++i) {
    applied[i]=degraded::clampWheelOutput(wheelMask,i,
      degraded::clampPwm(motorpwm::slew(lastApplied[i],guarded[i],slewDt,
                                        kSlewUpPwmPerSecond,kSlewDownPwmPerSecond),ceiling));
    lastApplied[i]=applied[i];
  }
  // The shadow monitor compares this logical command with the measured encoder rate. It is
  // recorded before the pins are written so it always describes the frame actually applied.
  for(int i=0;i<4;++i) lastCommanded[i]=applied[i];
  int next[4]{};
  bool allZero=true;
  for(int i=0;i<4;++i) {
    next[i]=MOTORS[i].inverted?-applied[i]:applied[i];
    if(next[i])allZero=false;
  }
  // Repeated STOP and all-zero commands explicitly drive all inputs low.
  if(allZero)return coastAllMotorPins();
  if(!hardwareReady) {coastAllMotorPins();return false;}
  // A wheel disabled in this frame may still be holding the PWM it had before the mask was applied.
  // Coast it explicitly (both inputs low, cached value cleared) instead of leaving it to the generic
  // transition pass, so the mask is effective in the very frame it is written.
  for(int i=0;i<4;++i) {
    if(!(wheelMask&(1u<<i)) || previous[i]==0)continue;
    if(!ledcWrite(MOTORS[i].in1,0) || !ledcWrite(MOTORS[i].in2,0)) {coastAllMotorPins();return false;}
    previous[i]=0;
  }

  // For direction reversals only, switch the affected bridge to 00 first.
  // Other motors continue their existing PWM without being blanked.
  bool reversing=false;
  for(int i=0;i<4;++i) {
    if(motorpwm::transition(previous[i],next[i])!=motorpwm::Transition::Reverse)continue;
    if(!ledcWrite(MOTORS[i].in1,0) || !ledcWrite(MOTORS[i].in2,0)) {
      coastAllMotorPins();return false;
    }
    reversing=true;
  }
  if(reversing)delayMicroseconds(5);

  for(int i=0;i<4;++i) {
    const auto change=motorpwm::transition(previous[i],next[i]);
    if(change==motorpwm::Transition::Same)continue;
    const int in1=MOTORS[i].in1, in2=MOTORS[i].in2;
    const motorpwm::Duty duty=motorpwm::encode(next[i],PWM_DRIVE_BRAKE);
    bool ok=true;
    if(change==motorpwm::Transition::Coast) {
      // In drive-brake mode remove the PWM input first and the constant
      // high input second: this avoids a momentary opposite-direction pulse.
      if(PWM_DRIVE_BRAKE && previous[i]>0)
        ok=ledcWrite(in2,0) && ledcWrite(in1,0);
      else if(PWM_DRIVE_BRAKE && previous[i]<0)
        ok=ledcWrite(in1,0) && ledcWrite(in2,0);
      else ok=ledcWrite(in1,0) && ledcWrite(in2,0);
    } else if(change==motorpwm::Transition::Adjust) {
      // The critical fix: just update the existing PWM pin. Keep the
      // other pin HIGH continuously for AT8236 slow-decay drive-brake.
      // This also avoids resetting the LEDC phase every 100 Hz update.
      if(PWM_DRIVE_BRAKE)ok=next[i]>0?ledcWrite(in2,duty.in2):ledcWrite(in1,duty.in1);
      else ok=next[i]>0?ledcWrite(in1,duty.in1):ledcWrite(in2,duty.in2);
    } else {
      // Initial start or a completed direction-change interlock. An
      // instantaneous two-pin atomic update is unavailable with LEDC;
      // write the constant drive pin first to avoid a reverse kick.
      if(PWM_DRIVE_BRAKE) {
        if(next[i]>0)ok=ledcWrite(in1,255) && ledcWrite(in2,duty.in2);
        else ok=ledcWrite(in2,255) && ledcWrite(in1,duty.in1);
      } else {
        ok=next[i]>0?ledcWrite(in1,duty.in1):ledcWrite(in2,duty.in2);
      }
    }
    if(!ok){coastAllMotorPins();return false;}
    previous[i]=next[i];
  }
  batteryMotorsIdle.store(false,std::memory_order_relaxed);
  return true;
}
static bool writeOutputs(int left,int right,int wheel) {
  chassis.stop(); // All legacy PWM/STOP paths cancel closed-loop targets atomically.
  // B4-08: open-loop manual PWM is the one path whose wheel speed follows pack voltage directly.
  // Boost-only (never reduce duty for a healthy pack), capped at +25%, then hard-clamped to the
  // same PWM_CEILING, so this cannot raise the output ceiling. Stale/absent voltage means 1.0.
  const uint32_t nowMs=millis();
  const uint32_t voltageAt=packVoltageAt.load(std::memory_order_relaxed);
  const float factor=powercomp::factor(voltageAt!=0 && uint32_t(nowMs-voltageAt)<=1000,
                                       packVoltageV.load(std::memory_order_relaxed));
  int values[4];
  for(int i=0;i<4;++i) {
    int value=(wheel<0||wheel==i)?(i<2?left:right):0;
    if(value) {
      value=int(lroundf(float(value)*factor));
      if(value>PWM_CEILING)value=PWM_CEILING;
      if(value<-PWM_CEILING)value=-PWM_CEILING;
    }
    values[i]=value;
  }
  return writeFourOutputs(values);
}
static bool encoderSampleAvailable() {
  if(!encoderHasSample || !wheelspeed::sampleFresh(encoderAt,millis(),ENCODER_MAX_SAMPLE_AGE_MS))return false;
  const unsigned wheelMask=degraded::mask();
  for(int i=0;i<4;++i)
    if(!degraded::wheelDisabled(wheelMask,i) && !encoderValid[i])return false;
  return true;
}
// Declared before the callbacks below need it: the count-goal callback asks the controller's
// runtime gate, so the controller must be visible at that point.
static motorbench::Controller controller(writeOutputs,false,PWM_CEILING,PWM_MINIMUM,LEASE_CEILING_MS);
// ESP alone owns the local pose coordinate frame and bounded recorded history.
static mibotodom::Estimator odometry(COUNTS_PER_MM, TRACK_WIDTH_M*1000.0f);
static mibottrail::History trajectoryHistory;
// FM1828's observation epoch comes from the SAME estimator as /api/odom.
// UART1 never holds this mutex while parsing frames or serializing JSON.
static uint32_t fm1828ReadOdomOrigin() {
  if (!mutex) return 0;
  xSemaphoreTake(mutex, portMAX_DELAY);
  const uint32_t origin = odometry.state().originId;
  xSemaphoreGive(mutex);
  return origin;
}
// Pose paired with a sweep (P0 fusion, 2026-11-28). Same mutex discipline as
// fm1828ReadOdomOrigin: one State copy, the lock held for nothing else. Validity
// is exactly /api/odom's rule (valid && initialized && atMs && age<=kFreshMs), so
// a consumer can never get a pose here that /api/odom would already call stale.
static fm1828::TimedPose fm1828ReadTimedPose() {
  fm1828::TimedPose pose;
  if (!mutex) return pose; // valid=false, published as nulls, never (0,0)
  xSemaphoreTake(mutex, portMAX_DELAY);
  const mibotodom::State st = odometry.state();
  xSemaphoreGive(mutex);
  pose.atMs = st.atMs;
  pose.originId = st.originId;
  if (!(st.valid && st.initialized && st.atMs &&
        uint32_t(millis() - st.atMs) <= mibotodom::kFreshMs)) return pose;
  pose.valid = true;
  pose.xMm = st.xMm;
  pose.yMm = st.yMm;
  pose.headingDeg = st.headingDeg;
  pose.linearMmS = st.linearMmS;
  pose.angularDps = st.angularDps;
  pose.source = st.source;
  return pose;
}
// The map is defined AFTER the odometry estimator and its mutex. It never
// owns motor execution or a separate serial receiver.
#include "FM1828LocalMapDevice.h"
#include "FM1828GuardDevice.h"
// All existing physical write callbacks are invoked under motor mutex.
// The estimator itself is already protected by that same mutex here.
static uint32_t fm1828GuardCurrentOrigin() {
  return odometry.state().originId;
}
// Stored bench calibration. Preferences is not included by MotionParams.h so the host tests can
// compile it without Arduino; the firmware supplies the two persistence callbacks here instead.
// The object is safe to construct globally (it touches nothing until begin()); begin() runs in
// setup(), never here.
static Preferences calibrationStore;
static constexpr const char* kCalibrationNvs="mibot-cal";
static constexpr const char* kCalibrationKey="motion";
static bool calibrationStoreOpen=false;
struct StoredMotion {uint32_t version;motionparams::Settings value;uint32_t checksum;};
static uint32_t motionChecksum(const motionparams::Settings& value) {
  const auto* bytes=reinterpret_cast<const uint8_t*>(&value);uint32_t hash=2166136261u;
  for(size_t i=0;i<sizeof value;++i)hash=(hash^bytes[i])*16777619u;
  return hash;
}
static bool nvsStoreMotion(const motionparams::Settings& value) {
  if(!calibrationStoreOpen)calibrationStoreOpen=calibrationStore.begin(kCalibrationNvs,false);
  if(!calibrationStoreOpen)return false;
  StoredMotion record{};record.version=1;
  memcpy(&record.value,&value,sizeof value);record.checksum=motionChecksum(record.value);
  if(calibrationStore.putBytes("motion-v1",&record,sizeof record)!=sizeof record)return false;
  StoredMotion readback{};
  return calibrationStore.getBytes("motion-v1",&readback,sizeof readback)==sizeof readback &&
    readback.version==1 && readback.checksum==record.checksum &&
    !memcmp(&readback.value,&record.value,sizeof value);
}
static bool motionRecordRejected=false;
static bool nvsLoadMotion(motionparams::Settings& value) {
  if(!calibrationStoreOpen)calibrationStoreOpen=calibrationStore.begin(kCalibrationNvs,false);
  if(!calibrationStoreOpen)return false;
  if(calibrationStore.getBytesLength("motion-v1")) {
    StoredMotion record{};
    if(calibrationStore.getBytesLength("motion-v1")!=sizeof record ||
       calibrationStore.getBytes("motion-v1",&record,sizeof record)!=sizeof record || record.version!=1 ||
       record.checksum!=motionChecksum(record.value)) {motionRecordRejected=true;return false;}
    value=record.value;return true;
  }
  // Preserve and read the previous record without overwriting it during migration.
  const bool legacy=calibrationStore.getBytesLength(kCalibrationKey)==sizeof value &&
    calibrationStore.getBytes(kCalibrationKey,&value,sizeof value)==sizeof value;
  if(calibrationStore.getBytesLength(kCalibrationKey) && !legacy) {motionRecordRejected=true;return false;}
  return legacy;
}
// Degraded-mode mask. Its own Preferences namespace: writing the mask must never touch, migrate or
// erase the calibration record in mibot-cal. A missing or unreadable key loads as "all four wheels
// in service", which is exactly the behaviour of an image that had no degraded mode at all.
static Preferences degradedStore;
static constexpr const char* kDegradedNvs="mibot-deg";
static constexpr const char* kDegradedKey="mask";
static bool degradedStoreOpen=false;
static bool wheelMaskRecordRejected=false;
static bool nvsStoreWheelMask(unsigned mask) {
  if(!degradedStoreOpen)degradedStoreOpen=degradedStore.begin(kDegradedNvs,false);
  if(!degradedStoreOpen)return false;
  const uint8_t value=uint8_t(degraded::sanitize(mask));
  if(degradedStore.putUChar(kDegradedKey,value)!=1)return false;
  // Read back, because a putUChar that returns success is not proof the record is readable at boot.
  return degradedStore.getUChar(kDegradedKey,0xFFu)==value;
}
static bool nvsLoadWheelMask(unsigned& mask) {
  if(!degradedStoreOpen)degradedStoreOpen=degradedStore.begin(kDegradedNvs,false);
  if(!degradedStoreOpen)return false;
  // The mask is a U8 (NVS type 0x01). getBytesLength() asks for a blob and returns 0 on that type,
  // so a valid record would read as "absent" - the first flashed image did exactly that and lost
  // the mask on reboot while the record was still on flash. Read the scalar directly instead.
  if(!degradedStore.isKey(kDegradedKey))return false;
  const uint8_t value=degradedStore.getUChar(kDegradedKey,0xFFu);
  if(value>15) {wheelMaskRecordRejected=true;return false;}
  mask=value;
  return true;
}
static unsigned wheelMaskGet() {return degraded::mask();}
static bool wheelMaskSet(unsigned mask) {
  // WHEELMASK writes the USER layer only. It must not clear the shadow suspicion or reset the
  // monitor's sampling windows/dwell counters: choosing which wheels are in service and clearing a
  // fault are separate actions, and resetting here would destroy the evidence that a future
  // automatic latch has to be judged against. The shadow layer's own clear entry is
  // autodegrade::clearSuspicion(), currently uncalled because shadow mode only reports.
  if(!degraded::save(mask))return false;
  chassis.setDisabledMask(degraded::mask());
  return true;
}
// ---- e-stop latch persistence (B4b-07) -------------------------------------------------------
// The latch is an operator decision, not a boot-time fact: it survives a reboot until an explicit
// CLEARSTOP. The controller only calls the callback while it holds the motor mutex, so the flash
// write for a *set* is queued here and performed by the loop task (the same rule NVS writes already
// follow). A power cut before the loop flushes the queue loses at most the last few milliseconds.
//
// The clear is deliberately not queued: the controller may only drop its RAM latch after the durable
// record is gone, so `latched=false` is written synchronously and the real Preferences result is
// returned (2026-12-01: CLEARSTOP was answering SESSION while the App kept re-sending; a queued
// "success" would have been the same lie with a friendlier reply).
static Preferences stopLatchStore;
static constexpr const char* kStopLatchNvs="mibot-stop";
static constexpr const char* kStopLatchKey="latch";
static constexpr const char* kStopLatchReasonKey="reason";
static constexpr const char* kStopLatchSeqKey="seq";
static constexpr const char* kStopLatchSourceKey="source";
static constexpr const char* kStopLatchAtKey="at";
// Same lengths the controller copies into (Safety.h kLatchSourceChars / reason buffers). A token
// longer than this is clipped on the way in, so STATUS and BLE never carry an unbounded string.
static constexpr size_t kStopLatchReasonChars=16;
static constexpr size_t kStopLatchSourceChars=12;
static bool stopLatchStoreOpen=false;
static portMUX_TYPE stopLatchLock=portMUX_INITIALIZER_UNLOCKED;
static SemaphoreHandle_t stopLatchIo=nullptr; // serialises Preferences access across tasks
static bool stopLatchDirty=false;
static bool stopLatchPending=false;
static char stopLatchReasonBuf[kStopLatchReasonChars+1]="NONE";
static char stopLatchSourceBuf[kStopLatchSourceChars+1]="NONE";
static uint32_t stopLatchSeq=0,stopLatchAtMs=0;
static uint32_t stopLatchLoggedSeq=0; // loop task only: one LATCH_SET line per latch event
static bool stopLatchOpenStore() {
  if(!stopLatchStoreOpen)stopLatchStoreOpen=stopLatchStore.begin(kStopLatchNvs,false);
  return stopLatchStoreOpen;
}
// Bounded copy with an explicit length, never printf: this runs on the NimBLE host task, where a
// _svfprintf_r entry frame measured 800 B on a 5120 B stack (WO-Q2A2 removed the same call from the
// read path). `cap` counts the terminator.
static void latchTextCopy(char* dst,size_t cap,const char* src,const char* fallback) {
  if(!cap) return;
  const char* s=(src&&*src)?src:fallback;
  size_t i=0;
  for(;i+1<cap && s[i];++i) dst[i]=s[i];
  dst[i]=0;
}
static bool nvsStopLatchQueue(bool latched,const char* reason,uint32_t seq,const char* source,uint32_t atMs) {
  // BOTH directions are queued. This is called from NimBLE host callbacks (ESTOP/CLEARSTOP arrive on
  // the BLE characteristic write path), and the previous clear branch called stopLatchStore.put*
  // synchronously after blocking on stopLatchIo for up to portMAX_DELAY - while the loop task may be
  // holding that same semaphore for an NVS commit. Releasing an emergency stop therefore stalled the
  // BLE stack and panicked the device. The RAM latch stays the authority for the live session; the
  // loop's serviceStopLatchPersistence() writes the durable record and re-queues it on failure, so a
  // failed clear can at worst leave NVS saying "latched" - the safe direction.
  portENTER_CRITICAL(&stopLatchLock);
  stopLatchPending=latched;
  latchTextCopy(stopLatchReasonBuf,sizeof stopLatchReasonBuf,reason,latched?"ESTOP":"NONE");
  latchTextCopy(stopLatchSourceBuf,sizeof stopLatchSourceBuf,source,latched?"FW":"NONE");
  stopLatchSeq=seq;stopLatchAtMs=atMs;
  stopLatchDirty=true;
  portEXIT_CRITICAL(&stopLatchLock);
  return true; // the RAM latch is already authoritative; the loop flush reports the durable result
}
static bool nvsStopLatchLoad(bool& latched,const char*& reason,uint32_t& seq,const char*& source,uint32_t& atMs) {
  const bool haveLock=stopLatchIo && xSemaphoreTake(stopLatchIo,pdMS_TO_TICKS(200))==pdTRUE;
  if(!stopLatchOpenStore()) {if(haveLock)xSemaphoreGive(stopLatchIo);return false;}
  if(!stopLatchStore.isKey(kStopLatchKey)) {if(haveLock)xSemaphoreGive(stopLatchIo);return false;}
  const bool saved=stopLatchStore.getBool(kStopLatchKey,false);
  if(!saved) {if(haveLock)xSemaphoreGive(stopLatchIo);return false;}
  String why=stopLatchStore.getString(kStopLatchReasonKey,"ESTOP");
  String src=stopLatchStore.getString(kStopLatchSourceKey,"FW");
  snprintf(stopLatchReasonBuf,sizeof stopLatchReasonBuf,"%.*s",int(kStopLatchReasonChars),why.c_str());
  snprintf(stopLatchSourceBuf,sizeof stopLatchSourceBuf,"%.*s",int(kStopLatchSourceChars),src.c_str());
  stopLatchSeq=stopLatchStore.getUInt(kStopLatchSeqKey,1);
  stopLatchAtMs=stopLatchStore.getUInt(kStopLatchAtKey,0);
  if(haveLock)xSemaphoreGive(stopLatchIo);
  latched=true;reason=stopLatchReasonBuf;seq=stopLatchSeq;source=stopLatchSourceBuf;atMs=stopLatchAtMs;return true;
}
static void serviceStopLatchPersistence() {
  if(otaInProgress()) return; // never touch NVS while the OTA partition is being programmed
  bool dirty=false,pending=false;char why[kStopLatchReasonChars+1]="NONE";char src[kStopLatchSourceChars+1]="NONE";
  uint32_t seq=0,atMs=0;
  portENTER_CRITICAL(&stopLatchLock);
  dirty=stopLatchDirty;
  if(dirty){pending=stopLatchPending;snprintf(why,sizeof why,"%.*s",int(kStopLatchReasonChars),stopLatchReasonBuf);snprintf(src,sizeof src,"%.*s",int(kStopLatchSourceChars),stopLatchSourceBuf);seq=stopLatchSeq;atMs=stopLatchAtMs;stopLatchDirty=false;}
  portEXIT_CRITICAL(&stopLatchLock);
  if(!dirty) return;
  bool ok=false;
  if(stopLatchIo && xSemaphoreTake(stopLatchIo,pdMS_TO_TICKS(100))==pdTRUE) {
    ok=stopLatchOpenStore() && stopLatchStore.putBool(kStopLatchKey,pending) &&
      stopLatchStore.putString(kStopLatchReasonKey,pending?why:"NONE") &&
      stopLatchStore.putUInt(kStopLatchSeqKey,seq) &&
      stopLatchStore.putString(kStopLatchSourceKey,pending?src:"NONE") &&
      stopLatchStore.putUInt(kStopLatchAtKey,atMs);
    xSemaphoreGive(stopLatchIo);
  }
  if(!ok){portENTER_CRITICAL(&stopLatchLock);stopLatchDirty=true;portEXIT_CRITICAL(&stopLatchLock);logEvent("STOP_LATCH_SAVE_FAILED",1);}
  // One attribution line per latch event, on the serial console the bench operator is already
  // reading. It comes from the loop (not the caller's task) and only when the TX buffer can take it,
  // so a logging line can never block the loop behind a full UART.
  if(pending && seq!=stopLatchLoggedSeq) {
    stopLatchLoggedSeq=seq;
    char line[96];
    const int n=snprintf(line,sizeof line,"[LATCH_SET] seq=%lu src=%s why=%s at=%lu\n",
      (unsigned long)seq,src,why,(unsigned long)atMs);
    if(n>0 && size_t(n)<=size_t(Serial.availableForWrite()))Serial.write((const uint8_t*)line,size_t(n));
  }
}

// Measured-rest probe installed into the Controller: CLEARSTOP may only release a latch on a
// chassis the firmware can see standing still. The tolerance is the per-wheel zero-speed deadband
// the speed regulator already uses to mean "stopped" (wheelspeed::Parameters::deadband, 2 counts/s
// by default), not a new number invented for this check. The filtered rate is used, not a single
// sample: one +1-count sample is not evidence of motion, and the filter is the same one the
// regulator acts on.
//
// A wheel that cannot supply a rate is skipped rather than treated as moving: a disabled wheel is
// held at zero by Chassis, a faulted wheel's sample() refuses by design, and a wheel that has not
// sampled yet has no evidence either way. Failing closed on those would make the visible latch
// unclearable for the whole life of a board with one dead encoder - and clearing the latch does not
// authorize motion (the arm gate, `fault_` and the lease are untouched), so a missing sensor must
// not become a permanent operator dead-end.
static bool chassisStationary() {
  for(int i=0;i<4;++i) {
    const wheelspeed::Wheel& w=chassis.wheel[i];
    if(w.disabled || !w.initialized || !w.healthy) continue;
    if(fabsf(w.measured)>w.config.deadband) return false;
  }
  return true;
}
static void applyMotionSettings() {
  const auto& value=motionparams::settings();
  const bool calibrated=motionparams::allWheelsCalibrated(value);
  float scales[4]{};
  for(int i=0;i<4;++i) {
    chassis.wheel[i].config.cpr=value.cpr[i];
    chassis.wheel[i].config.diameterM=value.diameterM[i];
    scales[i]=calibrated
      ? float(value.cpr[i])/(mibotodom::kPi*value.diameterM[i]*1000.0f)
      : COUNTS_PER_MM;
  }
  // A changed distance scale must never silently extend the old coordinate frame.
  if(odometry.setWheelCountsPerMm(scales))
    trajectoryHistory.reset(odometry.state().originId);
}
static bool writeCalibration(const char* command,int wheel,const int32_t values[4],const char*& reason) {
  auto next=motionparams::settings();
  if(!strcmp(command,"CALRESET"))next=motionparams::Settings{};
  else if(!strcmp(command,"CALMODE"))next.closedLoopRequested=values[0]!=0;
  else if(!strcmp(command,"CALWHEEL") && wheel>=0 && wheel<4) {
    next.cpr[wheel]=unsigned(values[0]);next.diameterM[wheel]=float(values[1])/1000;
    next.compensation[wheel]=float(values[2])/1000;
    next.wheelMask=values[3]?(next.wheelMask|(1u<<wheel)):(next.wheelMask&~(1u<<wheel));
  } else {reason="CALIBRATION_INVALID";return false;}
  if(!motionparams::save(next)){reason="CALIBRATION_SAVE_FAILED";return false;}
  applyMotionSettings();reason="CALIBRATION_SAVED";return true;
}
// The precondition check handed to Controller's CountGate. It never opens anything by itself: it only
// answers "would an open be accepted right now, and if not, why". An uncalibrated record, a fault or
// an expired watchdog all come back false, which is what keeps the gate closed until the operator has
// actually filled in the measurements. The reason is a string literal, so the pointer the gate keeps
// outlives this frame.
static bool countGateCheck(const char*& reason) {
  const char* why=motionparams::countGateRefusal(motionparams::settings(),hardwareReady,
                                                 controller.faulted(),controller.watchdogExpired(),
                                                 CLOSED_LOOP_BUILD_ENABLED);
  reason=why;
  return why[0]=='N'; // kOk is "NONE"
}
static bool calibrationGateCheck(const char*& reason) {
  if(!CLOSED_LOOP_BUILD_ENABLED)reason="COUNT_TARGET_UNSUPPORTED";
  else if(controller.faulted())reason="HARDWARE_FAULT";
  else if(controller.watchdogExpired())reason="WATCHDOG_EXPIRED";
  else if(!hardwareReady || !encoderSampleAvailable())reason="HARDWARE_NOT_READY";
  else if(!motionparams::valid(motionparams::settings()))reason="CALIBRATION_INVALID";
  else {reason="NONE";return true;}
  return false;
}
static bool speedTargets(int left,int right,int wheel) {
  if(!encoderSampleAvailable() || !countsSpeedReady(CLOSED_LOOP_PHYSICAL_ENABLED,hardwareReady,chassis))return false;
  const unsigned wheelMask=degraded::mask();
  float values[4]{};
  for(int i=0;i<4;++i) {
    // A disabled wheel is commanded exactly zero, which is also what Chassis::targets4 insists on.
    if(degraded::wheelDisabled(wheelMask,i))continue;
    values[i]=wheel<0 || wheel==i
      ?motionparams::compensatedTarget(motionparams::settings(),i,float(wheel>=0?left:(i<2?left:right))):0;
  }
  return chassis.targets4(values);
}
static bool speedAvailable() {
  return encoderSampleAvailable() &&
    countsSpeedReady(CLOSED_LOOP_PHYSICAL_ENABLED,hardwareReady,chassis);
}
static bool countTargets(const int32_t values[4],int cps,int32_t sid,int32_t epoch,int32_t seq,uint32_t now) {
  int32_t origin[4];for(int i=0;i<4;++i)origin[i]=encoderCounts[i];
  // The qualification decision lives in Controller::countGate_ (runtime switch + installed
  // preconditions), not in the old compile-time constant. Asking the controller here keeps one
  // single source of truth: whatever the gate says, this callback obeys.
  return controller.countGateAllowsMotion() && speedAvailable() && chassis.countTargets(values,cps,now,sid,epoch,seq,origin);
}
static bool renewCount(int32_t seq) {
  return controller.countGateAllowsMotion() && speedAvailable() && chassis.goal.live() && chassis.goal.seq==seq;
}
// Runs under the motor mutex from the serial/BLE/Wi-Fi command paths.
// HIL pauses the control loop by design (no feed, no tick), so the control clock must be
// re-based at both ends of a HIL session. Without this, the first tick after a >100 ms gap
// would latch Fault::Timing for all four wheels — a second, permanent fault path.
static void rebaselineChassis(bool clearFaults) {
  chassis.at=millis();chassis.started=false;
  for(auto& wheel:chassis.wheel) {
    // Only called at a HIL boundary. A sticky per-wheel control fault there came from the
    // simulated plant, so it must be clearable; the controller-level fault_ latch is never
    // touched, so a real hardware fault still disables the board and reports fault:true.
    if(clearFaults) wheel.fault=wheelspeed::Fault::None;
    wheel.initialized=false;wheel.rawRate=0;wheel.measured=0;
  }
}
// Wheel faults latched before HILON, snapshotted there and restored at HILOFF. Clearing every
// wheel on the way out erased a physical fault that had nothing to do with the HIL session.
static wheelspeed::Fault faultAtHilOn[4]{};
static bool hilInjection(int op,const int32_t values[4]) {
  if(op==0) {
    // Origin is the last known encoder counts, not a fresh measurement: with no encoder wired
    // encoderAt may already be stale. HILFEED is relative to this origin either way, so only an
    // absolute pose derived from it can be offset — velocity is unaffected.
    // A first HILON keeps any existing wheel reason visible; re-entering clears the previous
    // HIL session's leftover fault. Only a real entry snapshots: a re-entry must keep the original
    // pre-HIL snapshot, or a fault latched inside the first session would survive HILOFF.
    const bool reentry=hil.active;
    // HIL is a pin-isolated test mode. Explicitly ensure a zero physical
    // baseline before the virtual feedback begins (not on HIL reentry).
    if(!reentry && !coastAllMotorPins())return false;
    int32_t origin[4];for(int i=0;i<4;++i)origin[i]=encoderCounts[i];
    if(!reentry) for(int i=0;i<4;++i)faultAtHilOn[i]=chassis.wheel[i].fault;
    hil.begin(origin,millis());rebaselineChassis(reentry);logEvent("HIL_ON",1);return true;
  }
  if(op==1) {
    const bool was=hil.active; // A stray HILOFF must not clear a physical wheel fault.
    hil.end();
    // During HIL the previous[] values were virtual PWM only. Physical
    // bridge pins remained at 00, so clear the virtual cache before normal
    // output updates resume; otherwise identical PWM could be skipped.
    for(int& value:previous)value=0;
    for(int& value:lastApplied)value=0;
    batteryMotorsIdle.store(true,std::memory_order_relaxed);
    // Same re-base on the way out, so the first real sample is not a jump and not a timing fault.
    // Then put back what was already latched before HILON: only faults latched during the HIL
    // session are cleared, and the controller-level fault_ latch is never touched either way.
    if(was) {rebaselineChassis(true);for(int i=0;i<4;++i)chassis.wheel[i].fault=faultAtHilOn[i];}
    logEvent("HIL_OFF",1);return true;
  }
  if(op==2) return hil.feed(values,millis());
  return false;
}
// ---- sensors: MPU6050 + INA226 on one I2C bus --------------------------------------------------
//
// Everything below is inert unless Config.h was built with real pins. With I2C_ENABLED false the
// bus is never begun, no GPIO is touched, the sampling task is never created, and SENSORSTATUS
// still answers - with enabled:false and null for every quantity. That is what makes this feature
// additive: the shipped firmware behaves exactly as it did before sensors existed.
static motorbus::SensorService sensors;
static powerguard::Guard powerGuard{powerguard::Limits{POWER_STOP_V,POWER_STOP_RELEASE_V,POWER_STOP_HOLD_MS,POWER_STOP_RECOVER_MS}};
static std::atomic<bool> powerStopRequest{false};
static mibotsoc::Estimator batterySoc;
static Preferences batterySocPrefs;
static bool batterySocPrefsOpen=false;
static float batterySocLastSavedMah=NAN;
static uint32_t batterySocLastSaveAt=0;
static uint32_t batterySocLastAttemptAt=0;
static SemaphoreHandle_t sensorMutex=nullptr;
// B4c-10: the sensor task is the only owner of Wire, but mutation commands (SENSORSHUNT /
// POWERRESET) used to run on the Arduino loop task and touch the same driver/snapshot. Every
// transaction now also takes this bus mutex, so a command can never interleave with a poll. Lock
// order is i2cMutex -> sensorMutex everywhere; the motor mutex is never held across either.
static SemaphoreHandle_t i2cMutex=nullptr;
static inline bool i2cTake(){return !i2cMutex || xSemaphoreTake(i2cMutex,portMAX_DELAY)==pdTRUE;}
static inline void i2cGive(){if(i2cMutex)xSemaphoreGive(i2cMutex);}
static uint32_t sensorLogAt=0;
// Calibration is requested, never executed by the caller: the sensor task owns the bus.
static std::atomic<bool> imuCalRequest{false};
static std::atomic<const char*> imuCalResult{"IDLE"};
static void logEvent(const char* code,int level);

// ---- gyro-referenced steering ------------------------------------------------------------------
//
// The regulator itself lives in YawControl.h and is host-tested against a simulated plant. This
// block is only the glue: read the lock-free gyro frame, run one step, write the two sides. It runs
// inside the motor mutex on the watchdog task, which is the only task that writes PWM, so there is
// no second owner of the output to arbitrate with.
static yawctl::Regulator yawReg;
// Local pose and history are defined beside the controller above; the watchdog only updates them.
static bool yawStarted=false;
static bool yawCarryMotion=false;
static float yawCarryHeadingDeg=0.0f;
static int32_t yawCarryOverflow=0;
static int32_t yawGoalSeq=-1;
// Goal identity is the sequence number *and* the epoch. A sequence number is only unique inside one
// session: the bench script counts from 1 every run, and the controller's counter restarts with it.
// Two different turns can therefore arrive with the same number, and without the epoch the second one
// is mistaken for the first - which is how a 180 deg pivot was aborted as YAW_TIMEOUT 719 ms in,
// against a 15 s limit, because it inherited the start time of the turn before it.
static int32_t yawGoalEpoch=-1;
static uint32_t yawLastMs=0,yawTickedAt=0,yawLoops=0;
static const char* yawLastToken="IDLE";
// M4 (2026-12-01): encoder/gyro cross-check window. A frozen gyro frame cannot be seen by the
// regulator, because the heading it steers by simply stops moving. The encoders still see the
// chassis, so they are the independent witness. `yawFreezeWinAt == 0` means "no window open"; the
// window is re-opened from the current counts and heading every time a verdict is reached, so it
// always describes the last 400 ms rather than the whole goal.
static uint32_t yawFreezeWinAt=0;
static int32_t yawFreezeWinCounts[4]{};
static float yawFreezeWinHeading=0.0f;
// Distance goals measure from where the wheels were when the goal was accepted, not from zero: the
// encoders are cumulative for the life of the boot. Divergent wheel feedback cancels the run.
static int32_t yawStartCounts[4]{};
static int32_t yawTravelCounts=0;
// B4c-08: the old divergence check silently threw away a run when two middle wheels disagreed by
// more than an unmeasured allowance. Keep the number, report the suspicion; do not cancel motion
// on a guessed threshold.
static uint32_t yawDivergenceEvents=0,yawDivergenceLogAt=0;

// The probe the Controller installs. It answers "may a yaw goal run right now", and it is the same
// predicate tick() uses to close one, so acceptance and liveness cannot disagree.
// P7 (2026-11-25): the output cut here is IMU_STALE_MS (300 ms) while Controller::tick() only
// abandons the goal after YAW_IMU_GRACE_MS (500 ms). The order is deliberate and pinned by
// tests/sensor_threshold_test.cpp: a hole cuts the wheels long before it throws the goal away.
static bool imuReady() {
  imumpu::Sample s;
  return sensors.shared().read(s) && imumpu::frameUsable(s,millis());
}
static bool imuRead(imumpu::Sample& s) {
  return sensors.shared().read(s) && imumpu::frameUsable(s,millis());
}
static void yawStep(uint32_t now) {
  if(!controller.yawMode()) {yawStarted=false;yawCarryMotion=false;yawCarryOverflow=0;yawLastToken="IDLE";yawFreezeWinAt=0;return;}
  imumpu::Sample s;
  if(!imuRead(s)) {
    // Stop the wheels at once, but leave the decision to abandon the goal to the controller's tick:
    // it applies a grace window, and a single 300 ms hole in a 200 Hz stream is not a dead sensor.
    // Keeping the goal means a hiccup costs a pause, not a turn that ends where it happened to be.
    yawLastToken="IMU_STALE";
    controller.yawDrive(0,0);
    yawLastMs=now;
    return;
  }
  const float heading=IMU_YAW_SIGN>0?s.headingDeg:-s.headingDeg;
  const float rate=IMU_YAW_SIGN>0?s.yawRateDps:-s.yawRateDps;
  if(!yawStarted || yawGoalSeq!=controller.yawGoalSeq() || yawGoalEpoch!=controller.epoch()) {
    // A new goal starts with no history: a window opened under the previous goal would compare the
    // new goal's first steps against counts from a different manoeuvre.
    yawFreezeWinAt=0;
    auto params=yawParameters();
    if(controller.finiteGoalActive()) {
      // A legitimate long MOVE/ARC/TURN may exceed the legacy 30/15 s regulator
      // defaults; keep its own measured-motion budget, still capped by the goal.
      const uint32_t limit=controller.goalSegmentBudget();
      if(controller.yawRun()) params.runMaxDurationMs=limit;
      else params.maxDurationMs=limit;
    }
    yawReg.configure(params);
    // A MOVE names a distance, not a bearing; the bearing it holds is the one it starts on. HOLD and
    // the legacy RUNTO still carry an explicit target, and an ARC starts from here and then follows a
    // setpoint that advances with distance. When chaining continuous rolling segments (MOVE<->ARC),
    // anchor to the planned exit heading of the previous segment (clamped within +/-12 deg of live
    // gyro) so heading error never compounds across segments.
    const bool carry = yawCarryMotion && controller.yawRun();
    float target=controller.yawHeadingRelative()?yawctl::wrapDeg(heading):controller.yawTargetDeg();
    if(carry && controller.yawHeadingRelative() && fabsf(yawctl::wrapDeg(yawCarryHeadingDeg-heading))<=12.0f) {
      target=yawctl::wrapDeg(yawCarryHeadingDeg);
    }
    bool ok;
    if(controller.yawRun()) {
      // Captured under the same motor mutex this loop already holds, so the start line cannot drift
      // between the command being accepted and the first control step.
      for(int i=0;i<4;++i) yawStartCounts[i]=encoderCounts[i]-(carry?yawCarryOverflow:0);
      yawTravelCounts=carry?yawCarryOverflow:0;
      const motorbench::Segment& seg=controller.goalSegment();
      ok=controller.yawArc()
        ?yawReg.beginArc(heading,target,controller.yawTargetCounts(),float(seg.a),float(seg.b),COUNTS_PER_MM,now,carry)
        :yawReg.beginRun(heading,target,controller.yawTargetCounts(),now,carry);
      if(ok) {
        const bool contExit=controller.goalNextIsContinuousRolling();
        float exitCps=0.0f;
        const int32_t nextArcR=controller.goalNextArcRadiusMm();
        if(contExit && nextArcR>0) {
          exitCps=(params.arcRateMaxDps*0.85f/57.29578f)*float(nextArcR)*COUNTS_PER_MM;
        }
        yawReg.setContinuousExit(contExit,exitCps);
      }
    } else ok=controller.yawHold()
      ?yawReg.beginHold(heading,controller.yawTargetDeg(),now)
      :(controller.yawAbsolute()
        ?yawReg.beginTurnTo(heading,controller.yawTargetDeg(),controller.yawTurnDirection(),now)
        :yawReg.beginTurn(heading,controller.yawTargetDeg(),now));
    yawCarryMotion=false;
    yawCarryOverflow=0;
    if(!ok) {yawLastToken="YAW_BEGIN_FAILED";controller.yawAbort("YAW_BEGIN_FAILED");return;}
    if(controller.yawHold()||controller.yawRun()) yawReg.setBasePwm(controller.yawBasePwm());
    yawStarted=true;yawGoalSeq=controller.yawGoalSeq();yawGoalEpoch=controller.epoch();yawLastMs=now;yawLoops=0;
    return;
  }
  if(controller.yawRun()) {
    int32_t current[4];
    bool divergent=false;
    const unsigned wheelMask=degraded::mask();
    for(int i=0;i<4;++i) {
      // A disabled wheel has no encoder to believe in: it must not abort a run it cannot influence.
      if(!degraded::wheelDisabled(wheelMask,i) && !encoderValid[i]) {yawLastToken="ENCODER_INVALID";controller.yawAbort(yawLastToken);yawStarted=false;yawFreezeWinAt=0;return;}
      current[i]=encoderCounts[i];
    }
    // An arc measures its centre line from the two side means; a straight run measures from the
    // median of the enabled wheels. Using one estimator for both is what made the first real ARC
    // under-count its own path and time out. The mask keeps a dead wheel out of both.
    const bool travelled=(controller.yawArc()
      ?yawctl::arcTravel(yawStartCounts,current,yawReg.arcRadius(),TRACK_WIDTH_M*1000.0f,yawTravelCounts,wheelMask,&divergent)
      :yawctl::runTravel(yawStartCounts,current,yawTravelCounts,wheelMask,&divergent));
    if(travelled && divergent) {
      ++yawDivergenceEvents;
      if(uint32_t(now-yawDivergenceLogAt)>=2000) {
        yawDivergenceLogAt=now;
        logEvent("ENCODER_DIVERGENCE_SUSPECT",1);
      }
    }
    if(!travelled) {
      // Distinguish "there is no wheel left to measure this side" from a genuine encoder divergence;
      // both abort, but the token tells the operator which one to look at.
      const bool noMeteredSide=controller.yawArc()
        ?(((wheelMask&0x3u)==0x3u)||((wheelMask&0xCu)==0xCu))
        :degraded::allDisabled(wheelMask);
      yawLastToken=noMeteredSide?"WHEEL_DISABLED_SIDE":"ENCODER_DIVERGENCE";
      controller.yawAbort(yawLastToken);yawStarted=false;yawFreezeWinAt=0;return;
    }
    yawReg.setTravel(yawTravelCounts);
  }
  const float dt=float(uint32_t(now-yawLastMs))/1000.0f;
  yawLastMs=now;++yawLoops;
  const yawctl::Command cmd=yawReg.step(heading,rate,dt,now);
  yawLastToken=cmd.reason;
  // ---- M4: encoder/gyro cross-check ---------------------------------------------------------
  // A frozen gyro is invisible to the regulator: the heading it steers by stops advancing, so the
  // error looks steady and the loop reports a turn the wheels may never have made. The encoders do
  // still see the chassis, so while the steering command is large enough to be a real turn, compare
  // what the wheels say the chassis yawed over 400 ms with what the gyro says. A large wheel
  // differential beside a still gyro is a frozen frame, not a still car - a car that is not turning
  // does not have a differential command on the wheels for half a second.
  //
  // This runs for TURN, RUN and ARC, because all three steer by the same heading. For a run the
  // threshold is a fixed 20 PWM of differential: a straight MOVE's own heading hold does not ask for
  // enough to be a witness, and the check must not fire on a run that is driving straight. For a
  // pivot the threshold is the measured breakaway: below it the chassis barely turns at all, so the
  // window would measure noise.
  {
    const int diffPwm=abs(cmd.right-cmd.left)/2;
    const int minCheckDiff=controller.yawRun()?20:int(yawReg.parameters().breakawayPwm);
    if(diffPwm<minCheckDiff) {
      yawFreezeWinAt=0;
    } else if(yawFreezeWinAt==0) {
      yawFreezeWinAt=now;
      for(int i=0;i<4;++i) yawFreezeWinCounts[i]=encoderCounts[i];
      yawFreezeWinHeading=heading;
    } else if(uint32_t(now-yawFreezeWinAt)>=400u) {
      // Wheel order is the physical order in Config.h: 0,1 = left (LF,LR), 2,3 = right (RF,RR).
      // A disabled wheel and a wheel with no valid encoder are both skipped: neither can be a
      // witness, and neither is evidence that the other side did not move.
      const unsigned wheelMask=degraded::mask();
      float sumL=0,sumR=0;
      int nL=0,nR=0;
      for(int i=0;i<4;++i) {
        if(degraded::wheelDisabled(wheelMask,i)||!encoderValid[i]) continue;
        const float delta=float(encoderCounts[i]-yawFreezeWinCounts[i]);
        if(i<2) {sumL+=delta;++nL;} else {sumR+=delta;++nR;}
      }
      bool frozen=false;
      if(nL>0 && nR>0) {
        const float meanL=sumL/float(nL), meanR=sumR/float(nR);
        // Side-mean travel difference, expressed as the yaw it implies: d/track, in degrees.
        const float encYawDeg=fabsf((meanR-meanL)/(COUNTS_PER_MM*TRACK_WIDTH_M*1000.0f)*57.29578f);
        const float gyroYawDeg=fabsf(yawctl::wrapDeg(heading-yawFreezeWinHeading));
        // 10 deg of implied yaw is well clear of a straight line's scrub and of the counts a
        // disabled/degraded wheel can fake; 0.5 deg of gyro is below anything the gyro can resolve
        // while the chassis is genuinely rotating at the rate that differential asks for.
        frozen = encYawDeg>=10.0f && gyroYawDeg<0.5f;
      }
      if(frozen) {
        yawLastToken="YAW_FROZEN";
        controller.yawAbort("YAW_FROZEN");
        yawStarted=false;
        yawFreezeWinAt=0;
        return;
      }
      // No verdict: the window slides instead of staying anchored, so the next test covers the last
      // 400 ms of motion rather than everything since the goal began.
      yawFreezeWinAt=now;
      for(int i=0;i<4;++i) yawFreezeWinCounts[i]=encoderCounts[i];
      yawFreezeWinHeading=heading;
    }
  }
  // The regulator's numbers are latched into the controller every step: they are what the goal's
  // result is built from, and a client reading /api/goal after the goal is gone must see the same
  // measurements the loop used rather than a re-derivation from a count it cannot see.
  controller.goalProgress(yawReg.travelledCounts(),yawReg.errorDeg(),0,yawReg.elapsedMs());
  // The regulator names its own ending - TURN_DONE, RUN_DONE or ARC_DONE - so the reason token
  // cannot claim a turn finished when what finished was a distance run.
  if(cmd.done) {
    // A plan continues here, on the same 100 Hz path, with no host involved: the next motion's
    // target is already loaded and the next tick begins it. When transitioning between two rolling
    // segments (MOVE<->ARC), carry momentum, heading anchor, and count overflow seamlessly without
    // dropping PWM to zero.
    const bool segmentOk=!strcmp(cmd.reason,"TURN_DONE")||!strcmp(cmd.reason,"RUN_DONE")||!strcmp(cmd.reason,"ARC_DONE");
    const bool continuousHandoff=segmentOk && yawReg.continuousExit() && controller.goalNextIsContinuousRolling();
    const float plannedExitHeading=yawReg.plannedEndHeadingDeg();
    const int32_t carriedOverflow=yawReg.overflowCounts();
    if(controller.planAdvance(segmentOk,now,cmd.reason)) {
      if(continuousHandoff) {
        yawCarryMotion=true;
        yawCarryHeadingDeg=plannedExitHeading;
        yawCarryOverflow=carriedOverflow;
        // Keep current rolling PWM alive through the 10ms handoff tick.
        controller.yawDrive(cmd.left,cmd.right);
      } else {
        yawCarryMotion=false;
        yawCarryOverflow=0;
      }
      yawStarted=false;yawFreezeWinAt=0;return;
    }
    yawCarryMotion=false;yawCarryOverflow=0;
    controller.yawFinished(cmd.reason);yawStarted=false;yawFreezeWinAt=0;return;
  }
  if(yawReg.mode()==yawctl::Regulator::Mode::Idle) {controller.yawAbort(cmd.reason);yawStarted=false;yawFreezeWinAt=0;return;}
  if(!controller.yawDrive(cmd.left,cmd.right)) {yawStarted=false;yawFreezeWinAt=0;}
}

// L2 is co-scheduled on the existing yaw control task, not a new motor owner.
#include "FM1828ReactiveDevice.h"
// Wire is reached only from here, so the drivers themselves stay host-testable.
// B4-16: the bus had no recovery path. Only the sensor task ever calls these, so a reset here can
// never race a motor-path user; a stuck slave that holds SDA/SCL low is cleared by nine clocks and
// a STOP before the peripheral is re-initialised. Rate-limited by i2chealth::Policy so a bus that
// stays dead is not re-initialised on every 5 ms sample.
static void recoverI2cBus(uint32_t nowMs) {
  (void)nowMs;
  pinMode(I2C_SDA_PIN,INPUT_PULLUP);
  pinMode(I2C_SCL_PIN,OUTPUT);
  for(int i=0;i<9;++i) {
    digitalWrite(I2C_SCL_PIN,LOW);delayMicroseconds(5);
    digitalWrite(I2C_SCL_PIN,HIGH);delayMicroseconds(5);
  }
  // A STOP condition: SDA falls while SCL is high, then SDA rises.
  pinMode(I2C_SDA_PIN,OUTPUT);digitalWrite(I2C_SDA_PIN,LOW);delayMicroseconds(5);
  digitalWrite(I2C_SCL_PIN,HIGH);delayMicroseconds(5);
  digitalWrite(I2C_SDA_PIN,HIGH);delayMicroseconds(5);
  pinMode(I2C_SDA_PIN,INPUT_PULLUP);pinMode(I2C_SCL_PIN,INPUT_PULLUP);
  Wire.end();
  Wire.begin(I2C_SDA_PIN,I2C_SCL_PIN,I2C_HZ);
  Wire.setClock(I2C_HZ);
  i2cRecoveries.fetch_add(1,std::memory_order_relaxed);
  logEvent("I2C_BUS_RECOVERY",1);
}
static void i2cTransactionOk() {i2cPolicy.ok();}
static void i2cTransactionFailed() {
  if(i2cPolicy.failed(millis())) recoverI2cBus(millis());
}
static bool wireWrite(uint8_t addr,const uint8_t* data,size_t len,const char*& reason) {
  Wire.beginTransmission(addr);
  if(Wire.write(data,len)!=len) {Wire.endTransmission();i2cTransactionFailed();reason="WRITE_SHORT";return false;}
  if(Wire.endTransmission()!=0) {i2cTransactionFailed();reason="NACK";return false;}
  i2cTransactionOk();reason="NONE";return true;
}
static bool wireRead(uint8_t addr,uint8_t reg,uint8_t* out,size_t len,const char*& reason) {
  Wire.beginTransmission(addr);
  Wire.write(reg);
  if(Wire.endTransmission(false)!=0) {i2cTransactionFailed();reason="NACK";return false;}
  const size_t got=Wire.requestFrom(int(addr),int(len));
  if(got!=len) {i2cTransactionFailed();reason="SHORT_READ";return false;}
  for(size_t i=0;i<len;++i) out[i]=uint8_t(Wire.read());
  i2cTransactionOk();reason="NONE";return true;
}
static uint32_t sensorNow(void) {return millis();}
static const I2cBus kSensorBus={wireWrite,wireRead,sensorNow};

// NVS-backed gyro bias, so an operator calibrates once rather than after every boot.
static Preferences biasStore;
static constexpr const char* kBiasNvs="mibot-imu";
static constexpr const char* kBiasKey="bias";
static bool biasStoreOpen=false;
// B4-11: StoredBias (version + checksum record) lives in GyroBias.h so the generated prototype of
// biasChecksum can see it; see the comment there.
static uint32_t biasChecksum(const StoredBias& r) {
  const uint8_t* bytes=reinterpret_cast<const uint8_t*>(&r);
  uint32_t hash=2166136261u;
  const size_t len=offsetof(StoredBias,checksum);
  for(size_t i=0;i<len;++i)hash=(hash^bytes[i])*16777619u;
  return hash;
}
static bool biasPlausible(const float* dps) {
  for(int i=0;i<3;++i) {
    if(!isfinite(dps[i])||dps[i]<-20.0f||dps[i]>20.0f)return false;
  }
  return true;
}
static bool biasSave(const float* biasDps) {
  if(!biasStoreOpen) biasStoreOpen=biasStore.begin(kBiasNvs,false);
  if(!biasStoreOpen) return false;
  StoredBias record{};record.version=2;
  memcpy(record.dps,biasDps,sizeof(record.dps));
  record.checksum=biasChecksum(record);
  if(biasStore.putBytes(kBiasKey,&record,sizeof record)!=sizeof record)return false;
  StoredBias readback{};
  return biasStore.getBytes(kBiasKey,&readback,sizeof readback)==sizeof readback &&
    readback.version==2 && readback.checksum==record.checksum &&
    !memcmp(readback.dps,record.dps,sizeof record.dps);
}
static bool biasLoad(float* biasDps) {
  if(!biasStoreOpen) biasStoreOpen=biasStore.begin(kBiasNvs,false);
  if(!biasStoreOpen) return false;
  const size_t len=size_t(biasStore.getBytesLength(kBiasKey));
  if(len==sizeof(StoredBias)) {
    StoredBias record{};
    if(biasStore.getBytes(kBiasKey,&record,sizeof record)!=sizeof record ||
       record.version!=2 || record.checksum!=biasChecksum(record) ||
       !biasPlausible(record.dps)) return false;
    memcpy(biasDps,record.dps,sizeof record.dps);return true;
  }
  if(len==sizeof(float)*3) { // legacy record, no checksum: accept only a plausible bias
    float legacy[3]{};
    if(biasStore.getBytes(kBiasKey,legacy,sizeof legacy)!=sizeof legacy ||
       !biasPlausible(legacy)) return false;
    memcpy(biasDps,legacy,sizeof legacy);return true;
  }
  return false;
}

// Separate low-priority task, so a bus that stops answering costs this task and nothing else.
// Priority 1 is below the control loop and the motor watchdog (3): the sensor bus must never
// delay the path that stops the wheels, which is also why the I2C transfer happens outside the
// motor mutex and only the snapshot copy takes it.
// Runs one routed sensor command. Called with the motor mutex released, because a calibration takes
// hundreds of milliseconds and must not hold the lock the watchdog path needs.
static void handleSensorCommand(const motorsensor::Route& r) {
  char out[2304];
  // "Did execute() consume the sequence" is the session test; a frame with no session never got here.
  const bool sessionOk=r.session!=0;
  const bool motionActive=controller.countMode() || controller.speedMode() || controller.yawMode();
  if(r.command==motorsensor::Command::Status) {
    char json[2048];
    if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
    const bool fits=motorfields::sensorStatusFields(json,sizeof json,encoderBoot,sensors.snapshot(),millis());
    if(sensorMutex) xSemaphoreGive(sensorMutex);
    if(!fits) motorfields::sensorStatusOverflow(json,sizeof json);
    if(motorsensor::formatStatus(out,sizeof out,r,json)>0) serialReply(out);
    return;
  }
  const char* why="NONE";
  if(!motorsensor::allowsMutation(sessionOk,motionActive,r.command,why)) {
    if(motorsensor::formatAck(out,sizeof out,r,false,why)>0) serialReply(out);
    return;
  }
  motorbus::CommandOutcome outcome{false,"REFUSED"};
  if(r.command==motorsensor::Command::ImuCal) {
    // Queued, not executed here: the sensor task owns the I2C bus and a calibration is a few
    // hundred back-to-back transactions. The mutation gate above already refused a live motion mode.
    imuCalRequest=true;
    outcome={true,"CALIBRATION_QUEUED"};
  } else if(r.command==motorsensor::Command::PowerReset) {
    // B4c-10: mutation commands run here on the loop task; the bus mutex makes the driver write
    // mutually exclusive with the sensor task, and sensorMutex publishes the result atomically.
    i2cTake(); if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
    outcome=sensors.resetPowerAccumulators();
    if(sensorMutex) xSemaphoreGive(sensorMutex); i2cGive();
  } else if(r.command==motorsensor::Command::Shunt) {
    // A missing confirmation is answered as such rather than as an unknown command, so the operator
    // learns what the command wanted. Nothing is written when it is absent.
    i2cTake(); if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
    outcome=sensors.setShunt(uint32_t(r.value>0?r.value:0),r.confirmed);
    if(sensorMutex) xSemaphoreGive(sensorMutex); i2cGive();
  }
  if(motorsensor::formatAck(out,sizeof out,r,outcome.ok,outcome.reason)>0) serialReply(out);
}

static void sensorTask(void*) {
  uint32_t powerAt=0;
  // P8: a module that was absent at boot (or answered with a bad ID) is retried on a backoff
  // cadence while no motor output is live. W11: a module that answers but yields no usable frame is
  // retried the same way, because "present" and "producing data" are different facts. Attempts are
  // bounded (3) with a 5 s -> 15 s -> 60 s gap, and a success (or any healthy frame) clears the
  // budget. Nothing here can produce motion.
  motorbus::ImuRecovery imuRecovery;
  fwretry::Budget powerRetry{30000,5};
  imuRecovery.arm(millis()); powerRetry.arm(millis());
  uint32_t imuInvalidSince=0;
  for(;;) {
    // One task owns the bus, so the IMU and the power monitor can never interleave a transaction.
    // The IMU runs at 200 Hz because the yaw loop steers by it; the INA226 keeps its 10 Hz cadence.
    i2cTake();sensors.sampleImu();i2cGive();
    const uint32_t now=millis();
    const bool powerTick=uint32_t(now-powerAt)>=SENSOR_SAMPLE_MS;
    if(powerTick) {powerAt=now;i2cTake();sensors.samplePower();i2cGive();}
    // Zero-rate calibration runs here, not in the HTTP/UART caller: it is hundreds of back-to-back
    // transactions and the bus has exactly one owner. Refused while any motion mode is live.
    if(imuCalRequest.exchange(false)) {
      const bool motion=controller.countMode()||controller.speedMode()||controller.yawMode();
      if(motion) {imuCalResult="TARGET_ACTIVE";}
      else {
        i2cTake();
        const motorbus::CommandOutcome cal=sensors.calibrateImu(400,false);
        i2cGive();
        imuCalResult=cal.ok?"DONE":(cal.reason?cal.reason:"CAL_FAILED");
        logEvent(cal.ok?"IMU_CAL_DONE":"IMU_CAL_FAILED",cal.ok?2:1);
      }
    }
    // P8 module recovery. "Absent" is read from the published frame — the same evidence telemetry
    // reports — not from a cached boot boolean, so a module that comes back is recognised on the
    // first successful poll. Retries are suppressed while any motor output is live.
    if(!hil.active) {
      const auto& snap=sensors.snapshot();
      const bool motorsIdle=!controller.outputsLive() && batteryMotorsIdle.load(std::memory_order_relaxed);
      // W11: how long the published frame has been continuously unusable. A valid frame clears it;
      // a single bad frame does not start a repair (the 300 ms freshness rule already refuses motion
      // at that point), only a sustained one does.
      if(snap.imuValid) imuInvalidSince=0;
      else if(!imuInvalidSince) imuInvalidSince=now?now:1;
      const uint32_t imuInvalidMs=imuInvalidSince?uint32_t(now-imuInvalidSince):0;
      if(imuRecovery.due(snap.imuPresent,snap.imuValid,imuInvalidMs,motorsIdle,now)) {
        i2cTake(); if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
        const bool ok=sensors.reinitImu(kSensorBus);
        if(sensorMutex) xSemaphoreGive(sensorMutex); i2cGive();
        imuRecovery.record(ok,now);
        logEvent(ok?"IMU_REBIND_OK":"IMU_REBIND_FAIL",ok?2:1);
      } else if(snap.imuValid) imuRecovery.record(true,now);
      if(powerRetry.due(!snap.powerPresent,motorsIdle,now)) {
        i2cTake(); if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
        const bool ok=sensors.beginPower(kSensorBus,INA226_SHUNT_OHM);
        if(sensorMutex) xSemaphoreGive(sensorMutex); i2cGive();
        powerRetry.record(ok,now);
        if(ok) logEvent("POWER_REBIND_OK",2);
        else logEvent("POWER_REBIND_FAILED",1);
      } else if(snap.powerPresent) powerRetry.record(true,now);
    }
    i2cTake();
    if(sensorMutex && xSemaphoreTake(sensorMutex,pdMS_TO_TICKS(5))==pdTRUE) {
      sensors.publish();
      // Publish the two slow quantities the 100 Hz output gate needs without making it take this
      // mutex: pack voltage for the B4-08 manual compensation and the IMU die temperature for the
      // B4-09 board-temperature proxy.
      {
        const auto& pub=sensors.snapshot();
        boardTempC.store(pub.imuValid?pub.tempC:NAN,std::memory_order_relaxed);
      }
      if(powerTick) {
        const auto& p=sensors.snapshot();
        packVoltageV.store(p.voltageValid&&isfinite(p.busV)?p.busV:NAN,std::memory_order_relaxed);
        packVoltageAt.store(p.powerAtMs,std::memory_order_relaxed);
        if(powerGuard.update(p.voltageValid,p.busV,now)) {
          powerStopRequest.store(true,std::memory_order_relaxed);
          logEvent("POWER_CUTOFF_REQUEST",1);
        }
        mibotsoc::Reading reading{};
        reading.busV=p.busV;reading.currentA=p.currentA;
        reading.atMs=p.powerAtMs;
        reading.voltageValid=p.voltageValid;
        reading.currentValid=p.currentValid;
        reading.motorsIdle=batteryMotorsIdle.load(std::memory_order_relaxed);
        batterySoc.update(reading);
        const auto estimate=batterySoc.result();
        sensors.setBatteryEstimate(int(estimate.percent),estimate.valid,
          estimate.remainingMah,estimate.capacityMah,estimate.method,
          estimate.confidence,estimate.integrationHealthy);
      }
      xSemaphoreGive(sensorMutex);
    }
    i2cGive();
    if(!sensors.lastCycleOk() && int32_t(now-sensorLogAt)>=5000) {
      sensorLogAt=now;
      logEvent("SENSOR_BUS_FAULT",1);
    }
    const uint32_t stackFree=uxTaskGetStackHighWaterMark(nullptr);
    uint32_t stackOld=sensorStackMin.load(std::memory_order_relaxed);
    while(stackFree<stackOld && !sensorStackMin.compare_exchange_weak(stackOld,stackFree)) {}
    vTaskDelay(pdMS_TO_TICKS(IMU_SAMPLE_MS));
  }
}

static motorbench::Parser parser;
static std::atomic<uint32_t> watchdogAt{0};
static BaseType_t encoderCore=tskNO_AFFINITY;
static void encoderSampler(void*) {
  TickType_t wake=xTaskGetTickCount();
  for(;;) {
    EncoderSample sample;sampleEncoders(sample);
    // A stalled PCNT reader or publisher cannot hold the motor safety lock.
    xQueueOverwrite(encoderSamples,&sample);
    const uint32_t stackFree=uxTaskGetStackHighWaterMark(nullptr);
    uint32_t old=encoderStackMin.load(std::memory_order_relaxed);
    while(stackFree<old && !encoderStackMin.compare_exchange_weak(old,stackFree)) {}
    vTaskDelayUntil(&wake,pdMS_TO_TICKS(5)>0?pdMS_TO_TICKS(5):1);
  }
}
static void speedTelemetry(char* out,size_t size) {
  wheelspeed::Chassis snapshot;int counts[4],pwm[4];bool speedMode,available,countMode;
  xSemaphoreTake(mutex,portMAX_DELAY);
  snapshot=chassis;speedMode=controller.speedMode();countMode=controller.countMode();available=controller.enabled()&&speedAvailable();
  for(int i=0;i<4;++i){counts[i]=encoderCounts[i];pwm[i]=previous[i];}
  xSemaphoreGive(mutex);
  size_t used=0;
  int n=snprintf(out,size,"\"controlMode\":\"%s\",\"speedAvailable\":%s,\"wheels\":[",
    countMode?"COUNT":speedMode?"SPEED":"PWM",available?"true":"false");
  if(n<0||size_t(n)>=size)return;used=size_t(n);
  const char* names[]={"LF","LR","RF","RR"};
  for(int i=0;i<4;++i) {
    const auto& w=snapshot.wheel[i];float rpm=0;char rpmText[32]="null";
    if(w.rpm(rpm))snprintf(rpmText,sizeof rpmText,"%.3f",double(rpm));
    n=snprintf(out+used,size-used,"%s{\"wheel\":\"%s\",\"count\":%ld,\"rawCps\":%.3f,\"cps\":%.3f,\"rpm\":%s,\"requestedCps\":%.3f,\"targetCps\":%.3f,\"errorCps\":%.3f,\"pwm\":%d,\"healthy\":%s,\"disabled\":%s,\"reason\":\"%s\"}",
      i?",":"",names[i],long(counts[i]),double(w.rawRate),double(w.measured),rpmText,
      double(w.requested),double(w.target),double(w.error),pwm[i],w.healthy?"true":"false",w.disabled?"true":"false",wheelspeed::reason(w.fault));
    if(n<0||size_t(n)>=size-used)return;used+=size_t(n);
  }
  snprintf(out+used,size-used,"]");
}
static void watchdog(void*) {
  // B4-14: subscribe this 5 ms safety task to the ESP task watchdog. The watchdog already monitors
  // the idle task, but a motor task blocked forever on the motor mutex still yields, so idle keeps
  // feeding and the board never resets. Feeding here, at the end of a completed tick, makes a
  // wedge in the only task that writes PWM a reset (panic, CONFIG_ESP_TASK_WDT_PANIC=1) instead of
  // a permanently frozen output. The feed is deliberately the last statement of the loop.
  if(esp_task_wdt_add(nullptr)!=ESP_OK) logEvent("MOTOR_WDT_ADD_FAILED",1);
  TickType_t wake=xTaskGetTickCount();
  for(;;) {
    EncoderSample sample;
    bool received=encoderSamples && xQueueReceive(encoderSamples,&sample,0)==pdPASS;
    xSemaphoreTake(mutex,portMAX_DELAY);
    if(received) {
      motorbench::effective(encoderCounts,encoderValid,hil,sample.counts,sample.valid);
      encoderPhases=sample.phases;encoderAt=sample.at;encoderHasSample=true;
    }
    for(const auto& motor:MOTORS) if(motor.fault>=0 && digitalRead(motor.fault)==LOW) controller.fault();
    uint32_t now=millis();
    // P1 (2026-11-25): the dead-encoder verdict is a physical fact, so it is evaluated BEFORE
    // controller.tick(). In speed mode a SPEED lease is at most 250 ms, i.e. exactly the verdict
    // window: if the verdict ran after tick, the lease expiry would always win and a genuinely dead
    // encoder would be recorded as a plain halt instead of the hardware fault it is. A stall shorter
    // than 250 ms still only pauses (below), never latches.
    {
      const bool fresh=wheelspeed::sampleFresh(encoderAt,now,ENCODER_MAX_SAMPLE_AGE_MS);
      if(!fresh) for(auto& valid:encoderValid)valid=false;
      const bool dead=encoderStale.update(fresh,now);
      if(dead) {
        // PR #142 review finding 1: the latch gate is unchanged by the 250 ms window - closed-loop
        // modes only, never under HIL, where the "encoder" is the injected counts. A count goal
        // steers by the same encoder data as a speed target, so it takes the same verdict.
        const bool closedLoop=controller.speedMode() || controller.countMode();
        if(closedLoop && !hil.active)controller.fault();
        if(!encoderStaleLogged) {
          logEvent(closedLoop && !hil.active ? "ENCODER_STALE_FAULT" : "ENCODER_STALE", 1);
          encoderStaleLogged=true;
        }
      } else encoderStaleLogged=false;
    }
    controller.tick(now);parser.tick(now,controller);
    // B4c-09: a sustained pack collapse requested a controlled stop on the sensor task. Consume it
    // here, under the one motor mutex, and use the existing STOP path (no latch, no auto-resume).
    // If nothing is live the request is simply dropped: it is not a persistent interlock.
    if(powerStopRequest.exchange(false)) {
      if(controller.outputsLive()) {
        controller.externalStop(motorbench::StopMotorFault,"POWER_CUTOFF_STOP");
        logEvent("POWER_CUTOFF_STOP",1);
      }
    }
    // 100 Hz gyro loop. The gyro itself is sampled at 200 Hz; 100 Hz here keeps the rate loop well
    // inside the 25 ms control period without spending the whole watchdog budget on floats.
    if(uint32_t(now-yawTickedAt)>=10) {
      yawTickedAt=now;
      // A bounded L2 probe may temporarily compute outputs for the SAME
      // finite MOVE goal. Otherwise the existing yaw regulator runs unchanged.
      const bool reactiveHandled=fm1828ReactiveControl(now);
      if(controller.yawMode() && !reactiveHandled) yawStep(now);
      // A goal can also end somewhere this loop cannot see: a lease expiry, a STOP, an operator halt.
      // Those clear the controller's mode but have no way to reach yawStarted, and a stale "started"
      // flag is indistinguishable from a live goal once the next one re-uses its number.
      else if(yawStarted) {yawStarted=false;yawLastToken="IDLE";yawFreezeWinAt=0;}
    }
    // Contract §3: 200 ms without HILFEED is feedback loss and takes the existing stop path.
    // It is recoverable through HILOFF, unlike a hardware fault latch.
    if(hil.stale(now)) {controller.hilTimeout();logEvent("HIL_TIMEOUT",0);}
    // P1: only a CONTINUOUS 250 ms without a fresh sample is a dead encoder, and that verdict (plus
    // the fact it must precede the lease expiry) is evaluated at the top of this loop. A flash/NVS
    // write or a mutex stall of a few tens of ms must recover by itself; it must not need a reboot.
    // Inside HIL the "encoder" is the injected counts: no HILFEED is already handled by hil.stale()
    // above (recoverable via HILOFF), and an unwired PCNT reader must not turn a HIL session into a
    // permanent HARDWARE_FAULT.
    // Physical local odometry is observational only. Read the published IMU atomics;
    // never touch Wire, block on the sensor task or introduce another motor owner.
    mibotodom::Input odomFrame{};
    odomFrame.atMs=encoderAt;
    odomFrame.hil=hil.active;
    odomFrame.disabledMask=degraded::mask();
    for(int i=0;i<4;++i) {
      odomFrame.counts[i]=encoderCounts[i];
      odomFrame.encoderValid[i]=encoderValid[i];
    }
    imumpu::Sample poseImu{};
    odomFrame.imuValid=imuRead(poseImu);
    if(odomFrame.imuValid)
      odomFrame.imuHeadingDeg=IMU_YAW_SIGN>0?poseImu.headingDeg:-poseImu.headingDeg;
    odometry.update(odomFrame);
    trajectoryHistory.record(odometry.state(),controller.goalActive());
    int32_t counts[4];for(int i=0;i<4;++i)counts[i]=encoderCounts[i];
    // P2: a PCNT unit stopped for an overflow/read failure is restarted while nothing can move.
    if(!hil.active && !controller.outputsLive()) {
      const int restored=retryEncoderUnitsIfSafe(true,now);
      if(restored>0) logEvent("ENCODER_UNIT_RESTORED",2);
    }
    // Missing startup data is unknown; only an observed invalid/stale sample latches a speed fault.
    // Under HIL the loop is sampled once per 50 Hz injection, so the PI never measures the zero
    // delta between two feeds; a suppressed tick keeps its counts for the next one.
    const bool due=!hil.active || hil.pending;
    // A legal feed gap (100-200 ms) must not take Chassis's permanent Timing latch. Re-base and
    // let the next sample start from the injected position; the rate across the gap is unknown.
    if(due && motorbench::controlGap(hil.active,chassis.started,chassis.at,now)) {
      chassis.at=now;chassis.started=false;
      for(auto& wheel:chassis.wheel) {wheel.initialized=false;wheel.rawRate=0;wheel.measured=0;}
      logEvent("HIL_GAP",1);
    }
    bool speedOk=true;
    // P1 (2026-11-25): a stale sample pauses the closed loop instead of faulting it. The output is
    // written as zero for this tick and the wheel baselines are dropped, so a returning stream starts
    // a fresh rate window instead of tripping the 100 ms Timing check on the pause. This does NOT
    // relax anything: the wheels are already at zero, and a continuous 250 ms streak is the
    // dead-encoder verdict latched above. Without it a single 50 ms scheduler hiccup bricked the
    // closed-loop mode until reboot (audit P1).
    const bool encFresh=encoderHasSample &&
        wheelspeed::sampleFresh(encoderAt,now,ENCODER_MAX_SAMPLE_AGE_MS);
    // ---- automatic degradation: SECOND LAYER, SHADOW MODE (owner ruling 2026-11-28) -------------
    // The monitor compares the command actually applied with the measured encoder rate and reports
    // a suspicion. It has no authority: no latch, no mask change, no setDisabledMask, no stop and no
    // output rewrite. `degraded::mask()` remains the user's (WHEELMASK) mask alone, so a false
    // verdict cannot lock a healthy wheel. Every newly suspected wheel is logged once per boot/mode
    // and the mask is published in /api/status (`autoSuspect`) for the evidence run. A stale encoder
    // stream is not evidence ("command vs encoder" cannot be observed), so it is skipped, not judged.
    if(!hil.active && encFresh) {
      const bool closedLoop=controller.speedMode()||controller.countMode();
      int cmd[4];
      for(int i=0;i<4;++i) cmd[i]=closedLoop?chassis.wheel[i].pwm:lastCommanded[i];
      const unsigned prevMask=autoDegrade.suspectMask();
      const unsigned suspicion=autoDegrade.update(cmd,counts,encoderValid,now);
      for(int i=0;i<4;++i) {
        if(suspicion&(1u<<i)) logEvent(autoDegrade.why[i],1);
        if((prevMask&(1u<<i)) && !(autoDegrade.suspectMask()&(1u<<i))) {
          if(chassis.wheel[i].fault!=wheelspeed::Fault::None) {
            chassis.wheel[i].fault=wheelspeed::Fault::None;
            chassis.wheel[i].initialized=false;
            chassis.wheel[i].rawRate=0;
            chassis.wheel[i].measured=0;
          }
          logEvent("WHEEL_FAULT_AUTO_CLEARED",0);
        }
      }
    }
    if(due && !encFresh && chassis.started) {
      chassis.at=now;chassis.started=false;
      for(auto& wheel:chassis.wheel) {wheel.initialized=false;wheel.rawRate=0;wheel.measured=0;}
    }
    if(due) {
      hil.pending=false;
      // A stale frame is a pause, not a fault: do not run the sampler or the PI on it.
      speedOk=encFresh?chassis.tick(counts,encoderValid,now):true;
    }
    if(due && controller.speedMode()) {
      // Under HIL every control fault is an assertion from the simulated plant, not a hardware
      // failure: no pin is driven and the operator already has to acknowledge by leaving HIL.
      // Route it to the recoverable latch; the driver nFAULT pin and output-write failures
      // above still take fault() and stay permanent.
      if(!speedOk) {if(hil.active) {controller.hilTimeout();logEvent("HIL_LOOP_FAULT",0);} else controller.fault();}
      else if(controller.countMode() && chassis.goal.state==wheelspeed::GoalState::Completed) {
        if(!controller.finishCount())chassis.goal.fail("OUTPUT_FAULT");
      }
      else if(!encFresh) {
        // Paused on a stale frame: the wheels must not keep the old PWM. A failed write here is still
        // a real fault, exactly like any other output error.
        const int values[4]={0,0,0,0};
        if(!writeFourOutputs(values))controller.fault();
      }
      else {int values[4];for(int i=0;i<4;++i)values[i]=chassis.wheel[i].pwm;
        if(!writeFourOutputs(values))controller.fault();}
    }
    // No new watchdog task or motion owner. Vetoes from any source take
    // the EXISTING full STOP latch, not an automatic reverse manoeuvre.
    // Evaluate continuously even for an unchanged manual PWM, because the
    // last laser revolution may become stale while the lease is still live.
    if (!hil.active &&
        fm1828GuardShouldLatch(previous,now,odometry.state().originId)) {
      // A guard veto is an emergency stop, not a mouse click: it latches (③) so the operator has to
      // clear it deliberately instead of the next frame quietly driving on.
      controller.latchStop("GUARD_VETO","FW",motorbench::StopObstacleReflex,"GUARD_VETO");
      logEvent("FM1828_GUARD_STOP",1);
    }
    // B4-09 hard branch: the output gate already clamps to zero at the stop threshold; the latch is
    // what makes the stop visible and keeps it from silently resuming after the board cools.
    if(controller.outputsLive() && thermal::stopRequired(boardTempC.load(std::memory_order_relaxed))) {
      controller.latchStop("THERMAL","FW",motorbench::StopMotorFault,"THERMAL");
      logEvent("THERMAL_STOP",1);
    }
    // B4-23: record the task's own stack low-water mark and report the first time it gets thin. The
    // FreeRTOS canary check catches an actual overflow (CONFIG_FREERTOS_CHECK_STACKOVERFLOW_CANARY);
    // this makes the margin observable before that happens.
    {
      const uint32_t stackFree=uxTaskGetStackHighWaterMark(nullptr);
      uint32_t old=motorStackMin.load(std::memory_order_relaxed);
      while(stackFree<old && !motorStackMin.compare_exchange_weak(old,stackFree)) {}
      if(stackFree<512 && !motorStackLowLogged) {logEvent("STACK_LOW_MOTOR",1);motorStackLowLogged=true;}
    }
    watchdogAt=millis();
    // Issue #547 B1: record the worst inter-tick gap before feeding, so a stall can be
    // classified afterwards (starved vs wedged) without adding anything to the control path.
    if(motorTickLastAt) {
      const uint32_t gap=now-motorTickLastAt;
      uint32_t old=motorTickGapMax.load(std::memory_order_relaxed);
      while(gap>old && !motorTickGapMax.compare_exchange_weak(old,gap)) {}
    }
    motorTickLastAt=now;
    esp_task_wdt_reset();
    xSemaphoreGive(mutex);
    vTaskDelayUntil(&wake,pdMS_TO_TICKS(5)>0?pdMS_TO_TICKS(5):1);
  }
}
static bool initializeOutputs() {
  if(!pinConfigurationValid())return false;
  int used[8];int count=0;
  for(const auto& motor:MOTORS) {
    for(int pin:{motor.in1,motor.in2}) {
      if(!GPIO_IS_VALID_OUTPUT_GPIO(pin))return false;
      for(int j=0;j<count;++j)if(used[j]==pin)return false;
      used[count++]=pin;
    }
    if(motor.fault>=0 && !GPIO_IS_VALID_GPIO(motor.fault))return false;
  }
  for(const auto& motor:MOTORS) if(motor.fault>=0) {
    for(int j=0;j<count;++j)if(used[j]==motor.fault)return false;
    pinMode(motor.fault,INPUT_PULLUP);
  }
  // Set all lows before attaching any PWM channel; external pull-downs required for reset.
  for(int pin:used){gpio_set_level(gpio_num_t(pin),0);pinMode(pin,OUTPUT);digitalWrite(pin,LOW);}
  if(!WIRING_CONFIRMED)return false; // Valid assigned inputs held low even in disabled candidate.
  bool ok=true;
  for(int i=0;i<4;++i)for(int p=0;p<2;++p){int pin=p?MOTORS[i].in2:MOTORS[i].in1;attached[i][p]=ledcAttach(pin,PWM_HZ,8);ok=attached[i][p]&&ok;if(attached[i][p])ok=ledcWrite(pin,0)&&ok;}
  return ok;
}
#include "WifiRemote.h"
#include "BleRemote.h"
void setup() {
  // UART0 through on-board CH343P. Compile with USB CDC On Boot disabled.
  // B4-03: a 449-byte U1 task frame used to compete with the driver's default 256-byte RX ring.
  // A mid-frame byte loss can mutate a legal command into a different legal one, which no line
  // parser can notice. The larger ring plus the loop's larger drain budget below removes the
  // overflow instead of trying to detect it after the bytes are gone.
  Serial.setRxBufferSize(2048);Serial.setTxBufferSize(4096);Serial.begin(115200);Serial.setDebugOutput(false);
  diagStart(); // 1 Hz RTC snapshot + read-only UART registers for /api/diag; no probe, no write
  fm1828Setup(); // Optional third UART. Never touches CH343 / UART0.
  mutex=xSemaphoreCreateMutex();
  if(!mutex) { for(;;)delay(1000); } // No GPIO configured, no output enabled.
  // WP-C1: one random per-power-up identity, drawn before any command path exists. The existing
  // `boot` (encoderBoot) keeps its meaning; clients reconcile a sent goal against this new bootId.
  firmwareBootId=esp_random();if(!firmwareBootId)firmwareBootId=1u;
  stopLatchIo=xSemaphoreCreateMutex(); // serialises the latch record between the loop and command tasks
  if(!stopLatchIo) { for(;;)delay(1000); }
  fm1828LocalMapInit(); // HTTP snapshot lock; the loop alone mutates the grid.
  encoderCore=xPortGetCoreID(); // PCNT interrupt affinity follows the core that enables each unit.
  initializeEncoders();
  logEvent(encoderPolarityConsistent()?"ENCODER_POLARITY_CONFIG_MATCHED":"ENCODER_POLARITY_CONFIG_MISMATCH",encoderPolarityConsistent()?2:1);
  // Stored bench calibration (wheel diameter / CPR / per-wheel trim). A missing or corrupt record
  // loads as "nothing calibrated", which is exactly what keeps the count-goal gate closed.
  motionparams::installStore(nvsStoreMotion,nvsLoadMotion);
  motionparams::load();
  if(motionRecordRejected) logEvent("CALIBRATION_RECORD_REJECTED",1);
  // A gate with no installed check can never open (fail-closed by construction), so this call is
  // what turns the runtime switch into something the operator can actually use at the bench.
  for(int i=0;i<4;++i)chassis.wheel[i].config=speedParameters(i);
  applyMotionSettings();
  // Degraded mode: restore which wheels are out of service before any motion can be commanded.
  // A failed or absent record reads as zero, i.e. all four wheels in service.
  degraded::installStore(nvsStoreWheelMask,nvsLoadWheelMask);
  degraded::load();
  if(wheelMaskRecordRejected) logEvent("WHEELMASK_RECORD_REJECTED",1);
  chassis.setDisabledMask(degraded::mask());
  if(degraded::mask())logEvent("DEGRADED_ON",1);
  hardwareReady=initializeOutputs();
#ifdef MIBOT_COMM_DIAGNOSTIC
  hardwareReady=false; // Non-motion communication window: output targets remain inhibited.
#endif
  controller=motorbench::Controller(writeOutputs,hardwareReady,PWM_CEILING,PWM_MINIMUM,LEASE_CEILING_MS);
  // B4b-07: restore the operator latch before any command path exists. A failed or absent record
  // simply leaves the board unlatched, exactly as an older image behaved.
  controller.stopLatchInterface(nvsStopLatchQueue,nvsStopLatchLoad);
  controller.stationarityInterface(chassisStationary);
  controller.loadStopLatch();
  controller.countGateInterface(countGateCheck,calibrationGateCheck);
  controller.calibrationInterface(writeCalibration);
  controller.speedInterface(speedTargets);
  controller.countInterface(countTargets,renewCount);
  controller.hilInterface(hilInjection);
  controller.yawInterface(imuReady);
  controller.wheelMaskInterface(wheelMaskGet,wheelMaskSet);
  controller.halt();
  #ifndef MIBOT_COMM_DIAGNOSTIC
  if(WIRING_CONFIRMED && !hardwareReady)controller.fault();
  #endif
  encoderSamples=xQueueCreate(1,sizeof(EncoderSample));
  if(!encoderSamples || xTaskCreatePinnedToCore(encoderSampler,"encoder-sample",4096,nullptr,1,nullptr,encoderCore)!=pdPASS) {
    for(auto& valid:encoderValid)valid=false;encoderAt=0;logEvent("ENCODER_TASK_FAIL",1);
  }
  if(xTaskCreatePinnedToCore(watchdog,"motor-lease",4096,nullptr,3,nullptr,0)!=pdPASS){controller.fault();for(;;)delay(1000);}
  controller.maintenance(true);
  // Sensors last and non-fatally: if the bus or a module is missing, the robot still boots, still
  // stops, and still drives. Nothing here can fault the controller.
  if(I2C_ENABLED) {
    // Restore only an integrity-checked value; a different pack may supersede it.
    batterySocPrefsOpen=batterySocPrefs.begin("mibot-soc",false);
    if(batterySocPrefsOpen && batterySocPrefs.getBytesLength("estimate")!=0 &&
       batterySocPrefs.getBytesLength("estimate")!=sizeof(mibotsoc::Persist))
      logEvent("SOC_RECORD_REJECTED",1);
    if(batterySocPrefsOpen && batterySocPrefs.getBytesLength("estimate")==sizeof(mibotsoc::Persist)) {
      mibotsoc::Persist saved{};
      if(batterySocPrefs.getBytes("estimate",&saved,sizeof saved)==sizeof saved &&
         mibotsoc::crediblePersist(saved)) {
        batterySoc.offerRestore(saved);
        batterySocLastSavedMah=saved.remainingMah;
        batterySocLastSaveAt=millis();
      } else {
        // B4-11: a present-but-unreadable SoC record must not be used as a measurement; refuse it
        // visibly (the estimator starts from a fresh voltage estimate instead).
        logEvent("SOC_RECORD_REJECTED",1);
      }
    }
    Wire.begin(I2C_SDA_PIN,I2C_SCL_PIN,I2C_HZ);
    sensorMutex=xSemaphoreCreateMutex();
    i2cMutex=xSemaphoreCreateMutex();
    if(!i2cMutex)logEvent("I2C_MUTEX_FAIL",1);
    sensors.installBiasStore(biasSave,biasLoad);
    sensors.beginPower(kSensorBus,INA226_SHUNT_OHM);
    // The IMU result is logged as its own event: the owner needs to know at boot whether the part
    // answered, at which address, and if not, why - without opening a serial console.
    const bool imuOk=sensors.beginImu(kSensorBus);
    if(imuOk) logEvent(sensors.snapshot().imuAddress==MPU6050_ADDR_ALT?"IMU_OK_69":"IMU_OK_68",2);
    else logEvent("IMU_ABSENT",1);
    if(sensorMutex && xTaskCreatePinnedToCore(sensorTask,"sensor-sample",4096,nullptr,1,nullptr,0)!=pdPASS) {
      logEvent("SENSOR_TASK_FAIL",1); // Sensors stay unavailable; motion is unaffected.
    }
  }
  // Boot trace (2026-12-01): the previous build printed nothing between "AP IP" and the first HTTP
  // reply, so a stall inside either of these two calls looked exactly like a healthy boot. Each line
  // below names the step that was reached, and the marker on both sides of startBleRemote() splits
  // "Wi-Fi/HTTP came up" from "the BLE stack came up".
  Serial.println("[BOOT] sensors done, comms start");
  startWifiRemote();
  Serial.println("[BOOT] wifi remote done");
  startBleRemote();
  Serial.println("[BOOT] ble remote done, setup complete");
}
static unsigned usbTxDrops=0;
static void serialReply(const char* text) {size_t size=strlen(text);if(size_t(Serial.availableForWrite())>=size)Serial.write((const uint8_t*)text,size);else{++usbTxDrops;logEvent("USB_TX_DROP",1);}}
#include "UsbRpc.h"
void loop() {
  // No serial I/O under mutex: a host which stops receiving ACKs cannot block lease expiry.
  // B4-03: drain 512 bytes per pass, not 128. At 115200 baud this is still far faster than the wire,
  // but it leaves room for a full U1 TASK envelope to be consumed without the RX ring overflowing.
  unsigned budget=512;while(Serial.available() && budget--) {
    unsigned char c=Serial.read();motorbench::Reply reply;bool send=false,legacy=false,usbW1=false,usbRpcRequest=false,apStatRequest=false;const char* legacyReply=nullptr;char rpcRequest[449]{};
    xSemaphoreTake(mutex,portMAX_DELAY);
    auto event=parser.feed(c,millis(),controller);
    if(event==motorbench::Parser::Event::Malformed){reply=controller.malformed();send=true;}
    else if(event==motorbench::Parser::Event::Line) {
      if(!strncmp(parser.line,"U1 ",3)){usbRpcRequest=true;strlcpy(rpcRequest,parser.line,sizeof rpcRequest);}
      else if(!strcmp(parser.line,"PING")){legacy=true;legacyReply="PONG\n";}
      else if(!strcmp(parser.line,"STATUS")){legacy=true;legacyReply="STATUS:OK\n";}
      // AP batch 1 (2026-12-01): read-only AP snapshot on demand. Answered outside the motor mutex
      // and with no reply envelope, exactly like PING/STATUS; it changes no state.
      else if(!strcmp(parser.line,"APSTAT")){apStatRequest=true;}
      else{
        usbW1=!strncmp(parser.line,"W1 ",3);
        reply=usbW1?controller.executeWifi(parser.line,millis(),3):controller.execute(parser.line,millis());
        send=true;
        // Sensor commands reach here as RANGE_OR_COMMAND: the Controller parsed the frame, consumed
        // the sequence and had no verb for it. That consumption is exactly the proof of a fresh,
        // in-session frame, so the sensor router reuses it instead of keeping a second counter.
        motorsensor::Route sensorRoute=motorsensor::route(parser.line,false);
        if(sensorRoute.command!=motorsensor::Command::None) {
          sensorRoute.session=reply.session;sensorRoute.epoch=reply.epoch;sensorRoute.seq=reply.seq;
          handleSensorCommand(sensorRoute);send=false;
        }
      }
    }
    xSemaphoreGive(mutex);
    if(apStatRequest){apStatDump();continue;}
    if(usbRpcRequest){handleUsbRpc(rpcRequest);continue;}
    const char* tag=usbW1?"W1":"M1";
    if(send && reply.ok && !strcmp(reply.reason,"HELLO"))logEvent("USB_OWNER");
    if(send && reply.ok && !strcmp(reply.reason,"STOP"))logEvent("USB_STOP");
    if(legacy)serialReply(legacyReply);
    if(send && reply.ok && !strcmp(reply.reason,"COMMSTATUS")) {
      char data[2304],json[2048];
      statusJson(json,sizeof json,&reply,reply.session);
      size_t jlen=strlen(json);
      if(jlen>1 && json[jlen-1]=='}') {
        json[jlen-1]='\0';
        snprintf(data,sizeof data,"%s %ld %ld %ld COMMSTATUS %s,\"intFree\":%lu,\"intLargest\":%lu,\"dmaFree\":%lu,\"dmaLargest\":%lu}\n",
          tag,long(reply.session),long(reply.epoch),long(reply.seq),json,
          (unsigned long)heap_caps_get_free_size(MALLOC_CAP_INTERNAL),
          (unsigned long)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL),
          (unsigned long)heap_caps_get_free_size(MALLOC_CAP_DMA),
          (unsigned long)heap_caps_get_largest_free_block(MALLOC_CAP_DMA));
      } else {
        snprintf(data,sizeof data,"%s %ld %ld %ld COMMSTATUS %s\n",tag,long(reply.session),long(reply.epoch),long(reply.seq),json);
      }
      serialReply(data);send=false;
    }
    if(send && reply.ok && !strcmp(reply.reason,"SPEEDSTATUS")) {
      char data[2304],fields[2048];speedTelemetry(fields,sizeof fields);
      snprintf(data,sizeof data,"%s %ld %ld %ld SPEEDSTATUS {%s}\n",tag,long(reply.session),long(reply.epoch),long(reply.seq),fields);serialReply(data);send=false;
    }
    if(send && reply.ok && !strcmp(reply.reason,"GATESTATUS")) {
      // Read-only: the operator needs to see the gate and the calibration it is judged against,
      // because "why did MOVECOUNTS refuse" is otherwise unanswerable from counts alone.
      char data[640],json[560];gateJson(json,sizeof json,reply);
      snprintf(data,sizeof data,"%s %ld %ld %ld GATESTATUS %s\n",tag,long(reply.session),long(reply.epoch),long(reply.seq),json);serialReply(data);send=false;
    }
    if(send && (reply.ok || !strcmp(reply.reason,"SENSORSTATUS")) && !strcmp(reply.reason,"SENSORSTATUS")) {
      // Read-only and always answerable: with the bus disabled this still reports the reason, so a
      // consumer has one parse path instead of guessing from a missing reply.
      char data[2304],json[2048];
      if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
      const bool fits=motorfields::sensorStatusFields(json,sizeof json,encoderBoot,sensors.snapshot(),millis());
      if(sensorMutex) xSemaphoreGive(sensorMutex);
      if(!fits) motorfields::sensorStatusOverflow(json,sizeof json);
      snprintf(data,sizeof data,"%s %ld %ld %ld SENSORSTATUS %s\n",tag,long(reply.session),long(reply.epoch),long(reply.seq),json);
      serialReply(data);send=false;
    }
    if(send && reply.ok && !strcmp(reply.reason,"GOALSTATUS")) {
      // Serial HIL needs the goal payload, not just the ACK: "did it arrive" is unanswerable from
      // counts alone when the target is a distance or a turn.
      char data[640],json[560];goalJson(json,sizeof json,reply);
      snprintf(data,sizeof data,"%s %ld %ld %ld GOALSTATUS %s\n",tag,long(reply.session),long(reply.epoch),long(reply.seq),json);serialReply(data);send=false;
    }
    if(send && reply.ok && !strcmp(reply.reason,"ENC")) { char data[512]; xSemaphoreTake(mutex,portMAX_DELAY); encoderReply(data,sizeof data,reply); xSemaphoreGive(mutex); serialReply(data); send=false; }
    if(send){char ack[128];snprintf(ack,sizeof ack,"%s %ld %ld %ld %s %s %d %d %d\n",tag,long(reply.session),long(reply.epoch),long(reply.seq),reply.ok?"OK":"ERR",reply.reason,reply.left,reply.right,reply.enabled?1:0);serialReply(ack);}
  }
  fm1828Tick(); // Existing bounded third-UART RX, independent of motor.
  fm1828PublishStatus(); // Loop publishes; HTTP/telemetry tasks only copy.
  fm1828GuardSensorTick(); // One new completed sweep only; no motor mutex held for math.
  serviceWifiRemote();serviceBleConfig();serviceBleTaskUploads();serviceBleNavigationNotify();
  serviceBootHealth();
  serviceStopLatchPersistence();
  // NVS writes happen in the low-priority Arduino loop, never the I2C/IMU or
  // 100 Hz motor task. Store only meaningful, checked changes.
  const uint32_t nowSoc=millis();
  if(batterySocPrefsOpen && uint32_t(nowSoc-batterySocLastAttemptAt)>=10000) {
    batterySocLastAttemptAt=nowSoc;
    motorbus::Snapshot snap{};
    if(sensorMutex && xSemaphoreTake(sensorMutex,pdMS_TO_TICKS(1))==pdTRUE) {
      snap=sensors.snapshot();xSemaphoreGive(sensorMutex);
      const bool fresh=snap.powerAtMs!=0 &&
        uint32_t(nowSoc-snap.powerAtMs)<=1000;
      const bool changed=!isfinite(batterySocLastSavedMah) ||
        fabsf(snap.remainingMah-batterySocLastSavedMah)>=60.0f;
      const bool interval=uint32_t(nowSoc-batterySocLastSaveAt)>=mibotsoc::kStoreIntervalMs;
      if(fresh && snap.socValid && snap.socIntegrationHealthy &&
         isfinite(snap.remainingMah) && (changed || interval)) {
        mibotsoc::Persist data{};
        data.remainingMah=snap.remainingMah;
        data.capacityMah=snap.estimatedCapacityMah;
        data.lastVoltage=snap.busV;
        data.checksum=mibotsoc::checksum(data);
        if(mibotsoc::crediblePersist(data) &&
           batterySocPrefs.putBytes("estimate",&data,sizeof data)==sizeof data) {
          batterySocLastSavedMah=data.remainingMah;
          batterySocLastSaveAt=nowSoc;
        }
      }
    }
  }
  // B4-14: the motor task feeds `watchdogAt` only after a completed tick, so an age well beyond the
  // 5 ms period is a stalled safety task. The task watchdog will reset the board at its own timeout
  // (the motor task is subscribed), but a clearable stop is the immediate, visible response.
  // Load `fedAt` BEFORE sampling `millis()` and compare signed delta: `motorTask` runs concurrently
  // on the other core and previously updated `watchdogAt` after `nowSoc` was taken at the top of
  // loop(), causing `uint32_t(nowSoc - fedAt)` to underflow to ~4.29e9 and fire false MOTOR_TASK_STALL.
  {
    const uint32_t fedAt=watchdogAt.load(std::memory_order_acquire);
    const uint32_t nowWdg=millis();
    if(fedAt && int32_t(nowWdg-fedAt)>=1000) {
      if(xSemaphoreTake(mutex,pdMS_TO_TICKS(5))==pdTRUE) {
        if(controller.outputsLive()) {
          controller.latchStop("MOTOR_TASK_STALL","FW",motorbench::StopMotorFault,"MOTOR_TASK_STALL");
          logEvent("MOTOR_TASK_STALL",0);
        }
        xSemaphoreGive(mutex);
      }
    }
  }
  // B4-23: same low-water reporting for the Arduino loop task (the one whose 16 KiB setting exists
  // because nested JSON formatting used to overflow the default 8 KiB).
  {
    const uint32_t stackFree=uxTaskGetStackHighWaterMark(nullptr);
    uint32_t old=loopStackMin.load(std::memory_order_relaxed);
    while(stackFree<old && !loopStackMin.compare_exchange_weak(old,stackFree)) {}
    if(stackFree<512 && !loopStackLowLogged) {logEvent("STACK_LOW_LOOP",1);loopStackLowLogged=true;}
  }
  delay(1);
}
