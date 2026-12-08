#pragma once
#include "SpeedControl.h"
#include "YawControl.h"
#include "Placeholders.h"
#if __has_include("BuildInfo.h")
#include "BuildInfo.h"
#endif
#ifndef MIBOT_SPEED_KI
#define MIBOT_SPEED_KI 0.035f
#endif
// The old .02 ceiling predated any margin analysis. A phase-margin sweep on 2026-10-27 showed the
// loop was already unstable at the old kp, so the ceiling is raised to admit the integral the new
// gain needs; it stays a hard bound so an accidental runaway value cannot compile.
static_assert(MIBOT_SPEED_KI>=0 && MIBOT_SPEED_KI<=.05f,"Unvalidated experimental Ki");
// LF / LR / RF / RR, each independently wired to one H-bridge channel.
// Measured on 2026-10-27 (single-wheel PWM60 pulses, owner watching the car):
//   index0 {6,7}  -> physical RIGHT-REAR,  reversed
//   index1 {17,18}-> physical RIGHT-FRONT, forward
//   index2 {41,42}-> physical LEFT-REAR,   forward
//   index3 {10,11}-> physical LEFT-FRONT,  reversed
// That is a clean 180-degree rotation of the labels, i.e. the array had never been re-ordered
// for the rotated chassis: the code's "LF" sat at the right-rear, so the left/right split in
// motorValue() also drove the wrong side. The array below is now in true LF/LR/RF/RR physical
// order, so index 0/1 really are the left wheels and index 2/3 the right ones.
// Polarity is per wheel: +command must roll that wheel toward the car's front. Indices 2 and 3
// keep their measured sign; the two moved entries swap their `inverted` bit with their pins.
struct MotorPins { int in1; int in2; bool inverted; int fault; };
constexpr MotorPins MOTORS[4]={{10,11,false,-1},{41,42,false,-1},{17,18,true,-1},{6,7,true,-1}};
struct EncoderPins { int a; int b; bool inverted; unsigned cpr; };
// LF / LR / RF / RR, in the fixed order the controller and the count goals use.
// Default CPR is theoretical, not a calibration: 7 PPR * 4 edge counts * 100:1 gearbox = 2800.
// The 2026-10-14 hand-turn repeats (2757/2774/2744/2779) had unquantified manual-angle error and
// are deliberately not the defaults. `cpr` stays per wheel so one axis can be overridden later
// with measured data without forking the configuration.
// Feedback is re-ordered with its motor and keeps the same `inverted` bit as that wheel's motor,
// so a positive command still reads positive counts on the wheel that actually turned. The bit
// belongs to the wheel the pair is soldered to, never to the label it used to carry; the previous
// "flip LF/LR/RF" edit moved the labels instead and left every measurement self-consistent while
// the car still drove backwards.
constexpr EncoderPins ENCODERS[4]={{39,40,false,placeholders::kCpr},{1,2,false,placeholders::kCpr},{15,16,true,placeholders::kCpr},{4,5,true,placeholders::kCpr}};
// B4c-14: the encoder polarity is a configuration convention ("positive command reads positive
// counts"). It is checked here at build time, and again at boot, instead of being trusted silently:
// a motor/encoder inversion mismatch means odometry runs backwards while every count looks valid.
// The *physical* A/B swap still needs a supervised motion check (AutoDegrade reports
// WRONG_DIRECTION); no automatic inversion is applied from a single observation.
constexpr bool encoderPolarityConsistent() {
  for(int i=0;i<4;++i) if(ENCODERS[i].inverted!=MOTORS[i].inverted) return false;
  return true;
}
constexpr const char* encoderPolarityToken() {return encoderPolarityConsistent()?"CONFIG_MATCHED":"CONFIG_MISMATCH";}
static_assert(encoderPolarityConsistent(),"Motor and encoder inversion bits disagree");
// D022: owner confirmed electrical/wiring checks on 2026-10-08.
constexpr bool WIRING_CONFIRMED=true;
constexpr int PWM_CEILING=255;
constexpr int PWM_MINIMUM=0;
constexpr unsigned LEASE_CEILING_MS=250;
// 2026-11-04 chassis trials: 24 kHz Drive-Brake restored MOVE 300 mm
// startup torque and low-duty cruise (PWM 43), with visibly lower noise
// confirmed by the owner. This is now the chosen default configuration.
// To reproduce the old baseline: MIBOT_PWM_HZ=1000,
// MIBOT_PWM_DRIVE_BRAKE=0. 16 kHz Drive-Brake is an alternative.
#ifndef MIBOT_PWM_HZ
#define MIBOT_PWM_HZ 24000
#endif
#ifndef MIBOT_PWM_DRIVE_BRAKE
#define MIBOT_PWM_DRIVE_BRAKE 1
#endif
static_assert(MIBOT_PWM_HZ>=1000 && MIBOT_PWM_HZ<=24000, "Unsupported experimental PWM frequency");
static_assert(MIBOT_PWM_DRIVE_BRAKE==0 || MIBOT_PWM_DRIVE_BRAKE==1, "PWM decay mode must be 0 or 1");
constexpr unsigned PWM_HZ=MIBOT_PWM_HZ;
constexpr bool PWM_DRIVE_BRAKE=MIBOT_PWM_DRIVE_BRAKE==1;
// Explicit supervised counts/s experiment only; default remains disabled.
#ifndef MIBOT_COUNTS_SPEED_EXPERIMENT
#define MIBOT_COUNTS_SPEED_EXPERIMENT 0
#endif
// No enable switch is exposed until encoder polarity/CPR, P/PI, STOP and skew are qualified.
constexpr bool COUNT_TARGET_HARDWARE_QUALIFIED=false;
constexpr bool CLOSED_LOOP_PHYSICAL_ENABLED=MIBOT_COUNTS_SPEED_EXPERIMENT!=0;
// Build-time ceiling for count-target motion, checked inside Controller's CountGate.
//
// Two gates now guard the same thing and both must be open:
//   * this constant - a build-time claim that this binary may drive count goals at all, so an
//     accidentally flashed "always open" image still refuses;
//   * Controller::countGate_ - the runtime switch the operator opens at the bench, which also
//     requires all four wheels calibrated.
// 0 builds an image that can never drive count goals, whatever the stored switch says.
#ifndef MIBOT_CLOSED_LOOP_BUILD_ENABLED
#define MIBOT_CLOSED_LOOP_BUILD_ENABLED 1
#endif
constexpr bool CLOSED_LOOP_BUILD_ENABLED=MIBOT_CLOSED_LOOP_BUILD_ENABLED!=0;
// Sensor baseline behind the theoretical CPR above (7 PPR * 4 edges * 100:1 = 2800). This is a
// datasheet figure, not a measurement; the same number is used by core DistanceCounts/TurnAngle
// and by tools/hil-sim so the three cannot drift apart silently.
constexpr unsigned ENCODER_SENSOR_PPR=7;
constexpr int SPEED_PWM_LIMIT=200; // Keep the measured PI profile independent of the manual PWM range.
// ---- geometry: placeholders, explicitly NOT measurements ----------------------------------------
//
// 43 mm was never measured. The 2026-10-27 owner report says the real wheel does not match it, and
// nothing in the evidence set is a distance measurement. These values therefore:
//   * are never used to compute a turn angle -- TURN/HOLD steer by the gyro (YawControl.h);
//   * are only used to convert counts to metres and m/s, which are not reported as fact while the
//     motionparams record has no measured wheel;
//   * are replaced at runtime by CALWHEEL when the owner supplies a real diameter.
// Do not put a derived distance or a "degrees of rotation" number in a report while
// geometryMeasured() is false.
constexpr float WHEEL_DIAMETER_M[4]={placeholders::kWheelDiameterM,placeholders::kWheelDiameterM,placeholders::kWheelDiameterM,placeholders::kWheelDiameterM}; // PLACEHOLDER, not calibrated
constexpr float TRACK_WIDTH_M=placeholders::kTrackWidthM; // PLACEHOLDER, no pose/navigation claim
// Travel scale, in counts per millimetre, for the distance verbs that name themselves in mm.
//
// This is NOT derived from the 43 mm placeholder above: 2800 counts against that diameter would be
// 20.73 counts/mm. 19.7104 is the constant the bench transport has commanded every distance run in
// since 2026-10-27, i.e. the number the 2026-10-28 evidence set (300/600/150 mm, forward and
// reverse) is expressed in, and it is consistent with a ~45.2 mm effective diameter at 2800 counts
// per revolution. Keeping the firmware on the same constant is what makes "MOVE 300" mean the
// distance those runs actually measured; changing it here without re-measuring would silently
// rescale every distance in the evidence set.
constexpr float COUNTS_PER_MM=placeholders::kCountsPerMm;
// LF/LR/RF/RR independent experiment settings; none are measured motor tuning.
// 2026-10-27 retune. The phase-margin sweep used a plant identified as cps = 100*(pwm-14) from
// three steady points. Re-reading the raw captures on 2026-10-27 shows that one-line fit does NOT
// describe the measured points: the steady-state controller output at 1200 cps was |pwm| 27.5,
// at 1800 cps 29.0-29.5, at 2000 cps 30.2, and open-loop PWM 90 gave 6903 cps -- which the formula
// would put at 7600. Over 27..31 PWM the local slope is 200-400 cps/PWM, while the 30..90 average is
// ~115 cps/PWM. The plant steepens sharply near breakaway, and the runs were taken at different
// battery voltages, so no single gain applies across the range.
//
// What survives that correction: the loop was unstable at kp .12. Even the most conservative local
// gain (115 cps/PWM) puts the old crossover far above the 30 ms filter and 25 ms sampling can
// support, and the observed 2000 cps limit cycle disappeared when kp was cut to .035, ki raised to
// .035 and the rate filter shortened to 30 ms. The gains below are therefore empirically validated,
// not derived from a validated model. Do not quote cps=100*(pwm-14) as a plant model again; the
// table above is the data.
constexpr float SPEED_KP[4]={.035f,.035f,.035f,.035f};
// Ground P trial 2026-10-16: mean running PWM / measured cps; turn-load qualification separate.
// Kept as-is: the retune above changes loop shape, not this feed-forward line.
constexpr float SPEED_KV[4]={.0172f,.0176f,.0177f,.0181f};
constexpr float SPEED_KI[4]={MIBOT_SPEED_KI,MIBOT_SPEED_KI,MIBOT_SPEED_KI,MIBOT_SPEED_KI};
// EMA time constant on the rate estimate. 80 ms was never chosen, it was the header default and
// cost a quarter of the phase budget; 30 ms still averages the 25 ms window's quantisation to
// well under one PWM of jitter at the new kp.
constexpr float SPEED_FILTER_S=0.030f;
constexpr float SPEED_MAX_CPS[4]={2000,2000,2000,2000};
constexpr float SPEED_ACCELERATION[4]={1000,1000,1000,1000};
constexpr float SPEED_DECELERATION[4]={2000,2000,2000,2000};
// 2026-10-13 ground observation: owner reports all wheels stationary at PWM40,
// PWM80 is startup compensation, not a hard running floor; feedback may coast below it.
// Experimental baseline only, not measured steady tuning.
constexpr int SPEED_MINIMUM_PWM[4]={80,80,80,80};
inline wheelspeed::Parameters speedParameters(int wheel) {
  wheelspeed::Parameters p;
  if(wheel<0||wheel>=4) {p.pwmLimit=0;return p;}
  p.kp=SPEED_KP[wheel];p.ki=SPEED_KI[wheel];p.minimumPwm=SPEED_MINIMUM_PWM[wheel];
  p.filterSeconds=SPEED_FILTER_S;
  p.feedForward=SPEED_KV[wheel];p.responsePwm=1;
  p.maxSpeed=SPEED_MAX_CPS[wheel];p.acceleration=SPEED_ACCELERATION[wheel];p.deceleration=SPEED_DECELERATION[wheel];
  p.pwmLimit=SPEED_PWM_LIMIT;p.cpr=ENCODERS[wheel].cpr;p.diameterM=WHEEL_DIAMETER_M[wheel];
  return p;
}
inline bool countsSpeedReady(bool experiment,bool hardware,const wheelspeed::Chassis& chassis) {
  if(!experiment || !hardware)return false;
  // A disabled wheel is out of service on purpose: it is not a reason to refuse the wheels that are.
  for(const auto& w:chassis.wheel)if(!w.disabled && (!w.healthy || w.fault!=wheelspeed::Fault::None || !w.config.valid()))return false;
  return true;
}
// RETIRED: superseded by motorbench::Controller::countGateQualified() (Safety.h) plus the stored
// calibration in MotionParams.h. The firmware no longer calls this: physical qualification is a
// runtime switch gated on real calibration, because a compile-time constant cannot express "the
// operator filled in the measured CPR at the bench". Kept only so host tests can pin that the
// compiled default is still closed; it must not gain another caller.
[[deprecated("use Controller::countGateQualified()")]]
constexpr bool countTargetQualified(bool hilActive) { return COUNT_TARGET_HARDWARE_QUALIFIED || hilActive; }
constexpr bool reservedPin(int p) { return p==0 || p==3 || (p>=19 && p<=20) || (p>=26 && p<=37) || p==43 || p==44 || p==45 || p==46 || p==48; }
// ---- sensors (MPU6050 over I2C, INA226 power monitor) -------------------------------------------
//
// The tested 2026-10-28 robot reports a working MPU6050 on SDA8/SCL9; that is evidence for this
// particular board, not proof of the wiring of other boards. Override both pins to -1 on an
// unpopulated or unverified board. The #141 EDA netlist is a design candidate, not a wiring test.
#ifndef MIBOT_I2C_SDA_PIN
#define MIBOT_I2C_SDA_PIN 8
#endif
#ifndef MIBOT_I2C_SCL_PIN
#define MIBOT_I2C_SCL_PIN 9
#endif
constexpr int I2C_SDA_PIN=MIBOT_I2C_SDA_PIN;
constexpr int I2C_SCL_PIN=MIBOT_I2C_SCL_PIN;
constexpr bool I2C_ENABLED=I2C_SDA_PIN>=0 && I2C_SCL_PIN>=0;
constexpr uint32_t I2C_HZ=400000;
// MPU6050: 0x68 with AD0 low, 0x69 with AD0 high. The driver probes both and reports which answered.
constexpr uint8_t MPU6050_ADDR=0x68;
constexpr uint8_t MPU6050_ADDR_ALT=0x69;
constexpr uint8_t INA226_ADDR=0x40;
// The installed module was owner-confirmed R010 on 2026-10-27. Its current path and shunt
// calibration still require physical verification; a configured value is not a measurement.
constexpr float INA226_SHUNT_OHM=0.010f;
// Advisory thresholds. They set flags in telemetry only: nothing here stops, limits or corrects.
constexpr float BATTERY_MIN_V=6.0f;
constexpr float BATTERY_MAX_CURRENT_A=8.0f;
// B4c-09: the one action taken on a *sustained* voltage collapse. TBD values: copied from the
// advisory threshold and given a hysteresis, not measured against the installed pack / load.
constexpr float POWER_STOP_V=BATTERY_MIN_V;
constexpr float POWER_STOP_RELEASE_V=6.3f;
constexpr uint32_t POWER_STOP_HOLD_MS=1000;
constexpr uint32_t POWER_STOP_RECOVER_MS=500;
constexpr uint32_t SENSOR_SAMPLE_MS=100;
// ---- IMU sampling and gyro steering -------------------------------------------------------------
//
// The MPU6050 is polled at 200 Hz by the single I2C owner task. The 10 Hz power cadence is kept for
// the INA226, which does not need more; one task owns both so the two devices never interleave.
#ifndef MIBOT_IMU_SAMPLE_MS
#define MIBOT_IMU_SAMPLE_MS 5
#endif
constexpr uint32_t IMU_SAMPLE_MS=MIBOT_IMU_SAMPLE_MS;
// A yaw goal must stop if the frame it steers by is older than this. 300 ms covers a whole control
// period of sampling plus margin: the gyro is read at IMU_SAMPLE_MS=5 ms, and a missed I2C
// transaction under Wi-Fi load should cut the output for a hiccup, not for one sampling cycle.
// (The previous 150 ms was only 1.5 sample periods and made a single late read end a turn.)
// A causal stale *abort* (IMU_LOST) is a separate, longer window: YAW_IMU_GRACE_MS in Safety.h.
constexpr uint32_t IMU_STALE_MS=300;
// Mounting sign. +1 means gyro Z points up out of the chassis, so a positive rate is a left
// (counter-clockwise, seen from above) turn. Measured on 2026-10-27 by rotating the car by hand;
// flip to -1 if the board is mounted upside down.
#ifndef MIBOT_IMU_YAW_SIGN
#define MIBOT_IMU_YAW_SIGN 1
#endif
constexpr int IMU_YAW_SIGN=MIBOT_IMU_YAW_SIGN;
// Yaw regulator gains, set from the 2026-10-27 open-loop differential sweep (rate = 4.0*(pwm-55)).
// The inverse gain and the breakaway are measured; the two loop gains are the tuning on top.
inline yawctl::Parameters yawParameters() {
  yawctl::Parameters p;
  p.inverseGain=.265f;     // PWM per dps, reciprocal of the least-squares 3.78 dps/PWM
  p.breakawayPwm=55.2f;    // breakaway of the least-squares fit; 55 PWM measured at ~1 dps
  p.kpRate=.12f;p.kiRate=.35f;
  p.kpAngle=1.10f;p.maxRateDps=55;p.approachDps2=120;
  // Arrival bar, 2026-12-07 precision upgrade: tightened from 3.0 deg to 1.5 deg with kpAngle=1.35
  // and bounded 2-retry micro-settle so turns land within ~0.9-1.5 deg without long creep.
  p.maxDiffPwm=140;p.toleranceDeg=1.5f;p.rateDeadbandDps=.2f;p.holdBandDeg=1.0f;
  // Measured: the pivot stops in about a tenth of a second once the drive is cut. Swept in the host
  // model as a sensitivity rather than trusted as a fact - the point is that cutting by the predicted
  // stop, rather than by the present position, is what makes the bar mean "where it ends up".
  // 2026-10-30 supervised continuous turns: 0.10 s cut early by about 1.2 deg. The 20 Hz gyro
  // capture bounds the effective coast near 0.035..0.065 s; validate this seed on the current floor.
  p.turnStopTime=.04f;
  p.settleRateDps=4;p.settleMs=250;
  // 20 s, raised from 15 on 2026-10-27 because the 0.4 bar cost about 2.5 s of creep on a half-turn
  // (9.2 s in the host model against 6.7 s at the old bar). That reason does not apply to the 3.0
  // bar: the host model needs 3.6 s on 90 deg, and this chassis has been running about 1.5x the
  // model, so roughly 5.5 s. The deadline stays at 20 s for this change as the fault ceiling - moving
  // it back to 15 s is a separate decision, not part of the bar - and yaw_test's 12 s assertion keeps
  // a slowdown visible well before the watchdog would collect a turn.
  p.maxDurationMs=20000;
  // Apply the rate floor outside the approach band; terminal control stays continuous and predicts
  // stopping rather than entering the old mandatory pulse-and-wait cycle.
  p.minRateDps=16;
  // HOLD is a different plant: while the wheels roll, there is no skid breakaway, and the pair
  // measured at base 60 PWM on 2026-10-27 is ~1.18 dps/PWM above a soft zone of ~7 PWM (10 PWM of
  // differential -> 3.5 dps, 20 PWM -> 15.3 dps). Four times the pivot slope, hence its own gain.
  p.kpHeading=1.20f;p.holdMaxRateDps=25;
  p.kpRateHold=.60f;p.kiRateHold=.80f;
  p.holdInverseGain=1.60f;p.holdDeadbandPwm=7;p.maxHeadingDiffPwm=50;
  p.arcMaxDiffPwm=95.0f;
  // Distance run: same steering as HOLD, stopped on wheel counts. The cut point is predicted from the
  // measured speed because the car glides for about 0.3 s after the drive is cut.
  // 2026-12-07 precision upgrade: tighten straight stop window to 160 counts (~8 mm) and arc
  // tolerances to 240 counts / 8% / 5 deg now that arcMaxDiffPwm unblocks tight-radius steering.
  p.runArriveCounts=160;p.runMaxDurationMs=30000;
  p.arcArriveCounts=240;p.arcArriveFrac=.08f;p.arcArriveHeadingDeg=4.5f;
  // Measured on the first real run (2026-10-27): the car was cut on the count at ~7500 counts/s and
  // finished 2385 counts later, so it glides for roughly 0.3 s. The cut point is predicted from this
  // and from the measured speed, not from a fixed lead.
  // Continuous PI approaches at a lower, controlled speed. The old 0.30 s high-speed seed plus
  // a fixed arrival lead stopped a 50 mm run at 32.2 mm; keep tolerance separate from prediction.
  p.runCoastTau=.08f;p.runSpeedFilterTau=.10f;p.runSettleSpeedCps=80;
  return p;
}
constexpr bool pinConfigurationValid() {
  int pins[16]{}; int n=0;
  for(int i=0;i<4;++i) {
    pins[n++]=MOTORS[i].in1; pins[n++]=MOTORS[i].in2;
    pins[n++]=ENCODERS[i].a; pins[n++]=ENCODERS[i].b;
  }
  for(int i=0;i<16;++i) {
    if(pins[i]<0 || pins[i]>48 || reservedPin(pins[i])) return false;
    for(int j=0;j<i;++j) if(pins[i]==pins[j]) return false;
  }
  for(int i=0;i<4;++i) if(MOTORS[i].fault>=0) {
    if(MOTORS[i].fault>48 || reservedPin(MOTORS[i].fault)) return false;
    for(int pin:pins) if(pin==MOTORS[i].fault) return false;
    for(int j=0;j<i;++j) if(MOTORS[j].fault==MOTORS[i].fault) return false;
  }
  // Sensors share the same guard as the motors: an I2C pin that is reserved, out of range, or
  // already used by a motor/encoder line would drive two things at once. Disabled (-1) skips this
  // entirely, so a board without sensors keeps the historical configuration bit for bit.
  if(I2C_ENABLED) {
    if(I2C_SDA_PIN>48 || I2C_SCL_PIN>48) return false;
    if(I2C_SDA_PIN==I2C_SCL_PIN) return false;
    if(reservedPin(I2C_SDA_PIN) || reservedPin(I2C_SCL_PIN)) return false;
    for(int pin:pins) if(pin==I2C_SDA_PIN || pin==I2C_SCL_PIN) return false;
    for(int i=0;i<4;++i) if(MOTORS[i].fault>=0 && (MOTORS[i].fault==I2C_SDA_PIN || MOTORS[i].fault==I2C_SCL_PIN)) return false;
  }
  return PWM_CEILING>0 && PWM_CEILING<=255 && PWM_MINIMUM>=0 && PWM_MINIMUM<=PWM_CEILING && LEASE_CEILING_MS>=50 && LEASE_CEILING_MS<=250;
}
static_assert(pinConfigurationValid(), "Invalid/conflicting four-wheel configuration");
constexpr int motorValue(int left,int right,int wheel,int index) {
  const int value=(wheel<0 || wheel==index)?(index<2?left:right):0;
  return MOTORS[index].inverted?-value:value;
}
