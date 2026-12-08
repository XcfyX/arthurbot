#pragma once
#include <stdint.h>
#include <math.h>

// Gyro-referenced heading regulation for the four-wheel differential chassis.
//
// Why this is a separate algorithm from wheelspeed::Chassis: the speed loop cannot steer. The
// 2026-10-27 ground trial drove a 600/1800 cps split and the inner wheels were back-driven through
// the gearbox, so the measured loop never reached its target and the controller faulted. What did
// work was an open-loop PWM differential (L-70/R+70, L60/R100, L40/R120 all rotated the car the
// commanded way). This file therefore regulates *differential PWM* against the gyro, and leaves the
// per-wheel speed loop out of the steering path entirely.
//
// Angle provenance: every angle here comes from the integrated gyro. No wheel diameter, track width
// or counts-per-revolution enters the calculation, because none of those is measured. The compiled
// 43 mm / 146 mm values stay where they are used for reporting only, and this file never reads them.
//
// ---------------------------------------------------------------- the plant, as measured
// A 2026-10-27 open-loop differential sweep on the real chassis (gyro rate over the second half of a
// 700 ms pulse, i.e. the kinetic regime) gave:
//
//     differential PWM   steady yaw rate
//          55                 1.0 dps
//          60                18.8 dps
//          65                37.7 dps
//          80                83.1 dps
//          90               138.7 dps
//
// Least squares through those five points is rate = 3.78 * (pwm - 55.2) dps. Two consequences shape
// this file:
//
//   * The 55 PWM offset is skid-steer scrubbing, not motor stiction: in a straight line the same
//     wheels hold ~1200 cps at 27 PWM, and an open-loop straight run drifts only ~1 deg in 3 s. Four
//     wheels fighting each other sideways cost far more torque than four wheels rolling forward.
//   * The slope is 3.8 dps per PWM, four times what the speed loop's plant would suggest. A rate loop
//     tuned like the speed loop would have a loop gain near 4 and oscillate.
//
// So the inner loop is inverse-plant feed-forward (rate * 0.265, plus the 55 PWM breakaway) with a
// small proportional trim, and the outer loop shapes the approach with a braking profile. HOLD runs
// on its own measured pair instead: rolling, ~1.18 dps/PWM above a ~7 PWM soft zone.

namespace yawctl {

struct Parameters {
  // Inner rate loop. `inverseGain` is PWM per dps, the reciprocal of the measured 4.0 dps/PWM.
  float inverseGain = 0.265f;
  float breakawayPwm = 55.2f;
  float kpRate = 0.12f;
  float kiRate = 0.35f;
  // Outer angle loop, dps per deg, plus the deceleration profile that shapes the approach.
  float kpAngle = 1.10f;
  float maxRateDps = 55.0f;
  // The plant cannot creep freely - below the ~55 PWM breakaway it barely turns - so a rate command
  // under about 16 dps risks stalling a few degrees short of the target.
  //
  // It was applied as a hard floor everywhere, which destroyed the proportional band: any error
  // under maxRateDps/kpAngle (14.5 deg with the shipped gains) asked for the same 16 dps, so the car
  // could not approach slowly. It would overshoot, reverse at the same 16 dps, overshoot back, and
  // rock across the target - a 30 deg turn took 12.8 s that way, in the operator's words "jittering
  // back and forth". The floor only applies outside minRateBandDeg; inside it the loop may ask for
  // less, and feedForward()'s breakaway term is what keeps the wheels turning at a creep.
  float minRateDps = 16.0f;
  float minRateBandDeg = 10.0f;
  float approachDps2 = 120.0f;
  float maxDiffPwm = 140.0f;
  // How close the turn has to be before it may call itself done. This is an acceptance criterion,
  // not a tuning knob: the residual it leaves is about equal to its own value, because arrival cuts
  // the drive and friction stops the car where it entered the band.
  float toleranceDeg = 3.0f;
  // What the car still turns after the drive is cut. Arrival used to test where the chassis *is*,
  // and the car then coasted past the bar it had just satisfied: a +20 deg turn landed at 0.07 deg
  // but the next landed at 0.51 against a 0.4 bar, and the difference is coast, not control. Testing
  // the predicted stopping point instead makes the bar a statement about where the car ends up.
  float turnStopTime = 0.10f;
  float settleRateDps = 4.0f;
  uint32_t settleMs = 250;
  uint32_t maxDurationMs = 15000;
  // Below this commanded rate the drive is cut outright. It exists so the loop cannot chase gyro
  // noise, but it also sets the finest correction the loop can make: with the plant's breakaway,
  // any command above it delivers about 1 dps, so the error the loop can still act on is
  // rateDeadbandDps / kpAngle. At 0.5 dps and kpAngle 1.10 that floor is 0.45 deg, and a tolerance
  // tighter than that is not a tolerance, it is a timeout - the loop sits just outside the band
  // asking for a correction it will not make. Measured: 0.4 deg never converged, 0.5 deg does.
  float rateDeadbandDps = 0.2f;
  // Optional compatibility pulse parameters. The default path is continuous rate control with
  // predictive stopping; the pulse path remains available only for an explicitly selected profile.
  float pulseBandDeg = 0.0f;
  int pulsePwm = 62;
  // The width is a *seed*, not a setting. A fixed width cannot work here: the same 150 ms pulse
  // moved the model 3.9 deg and would move a stiffer floor considerably more, and a step larger than
  // the bar is a bar that is never met. Each step therefore measures how far the last pulse actually
  // carried and rescales, aiming at `pulseAimDeg` or the remaining error, whichever is smaller.
  //
  // The amplitude is a seed too, because the breakaway it has to clear is the one number this file
  // keeps getting wrong: the shipped 55.2 comes from one sweep, and the floor under the car today
  // produced 42 dps on 49 PWM, i.e. a breakaway nearer 48. Steering the amplitude makes the stepper
  // work on either floor instead of encoding today's guess into the firmware.
  float pulseMs = 60.0f;
  // Aim big and let the rescale bring it down: the first steps of the band are there to cover
  // ground, not to be pretty, and a 2 deg aim turned the last 20 deg into ten separate twitches.
  // The operator's word for that was "一顿一顿的" - accurate, and unpleasant to watch.
  float pulseAimDeg = 3.0f;
  // Minimum quiet time between pulses. The gyro test below is what actually decides that a step is
  // over; this is only the floor, and 250 ms of it made every step feel like a stop.
  float pulseSettleMs = 120.0f;
  // A step is only measurable from rest, so the wait between pulses ends on the gyro being quiet,
  // not on a stopwatch. settleMs stays as the minimum (a pulse that never moved anything still gets
  // a full window), and this is the ceiling for a plant that keeps coasting.
  float pulseSettleMaxMs = 1500.0f;
  float pulseSettleRateDps = 1.5f;
  uint8_t pulseMaxSteps = 16;
  // The heading hold freezes its integral inside this band. Kept separate from toleranceDeg on
  // purpose: they answer different questions ("is the manoeuvre finished" versus "is this heading
  // worth correcting"), and sharing one number meant tightening the turn quietly made the hold
  // chase the last fraction of a degree.
  float holdBandDeg = 1.0f;
  // Heading hold (straight-line correction): dps of correction per degree of heading error, plus the
  // rate damping that stops a correction from becoming a weave. `holdInverseGain` is a second plant
  // gain on purpose: while the wheels are rolling forward there is no skid breakaway, so the PWM per
  // dps is a different (and, until it is measured, uncertain) number from the pivot value above.
  // HOLD is a cascade too, for the same reason TURN is: the rolling plant is only known to about a
  // factor of two and it is not linear (10 PWM yaws at 3.5 dps, 20 PWM at 15.3), so an open-loop
  // feed-forward on the angle error over-drives small corrections. The measured rate closes the inner
  // loop and absorbs both the gain error and the superlinearity.
  float kpHeading = 1.20f;      // dps of correction asked for per degree of heading error
  float holdMaxRateDps = 25.0f;
  float kpRateHold = 0.60f;     // PWM per dps of rate error
  float kiRateHold = 0.80f;
  // Measured rolling pair (2026-10-27, base 60 PWM): a differential of 10 PWM yaws at 3.5 dps and
  // 20 PWM at 15.3 dps, i.e. about 1.18 dps/PWM above a soft zone of roughly 7 PWM. That is four
  // times the pivot slope, because a rolling wheel needs no breakaway, so HOLD gets its own
  // feed-forward rather than borrowing the pivot one.
  float holdInverseGain = 1.60f;
  float holdDeadbandPwm = 7.0f;
  float maxHeadingDiffPwm = 50.0f;
  // Tight-radius arcs (R=200..350 mm) need >50 PWM differential to hold v/R without under-steering.
  float arcMaxDiffPwm = 95.0f;
  // A curve asks the chassis to yaw while it rolls, and the rate that needs is set by the speed and
  // the radius, not by a heading error: 39 dps for a 300 mm radius at 200 mm/s. The straight-line
  // hold ceiling of 25 dps is what turned the first real arc into a pivot, so arcs get their own.
  float arcRateMaxDps = 120.0f;

  // Distance-terminated run. Steering is the hold above; what is new is only *when to stop*, and the
  // encoder counts are the only distance sensor on the car. The counts-per-metre is not calibrated -
  // 2800 counts per revolution against a 43 mm wheel is a placeholder - so a run is defined in counts
  // and the millimetres are reported, never used as the setpoint.
  //
  // Stopping is not the same problem as turning. A pivot at the target cuts the drive and friction
  // does the rest in under a tenth of a second; a car rolling at 430 mm/s coasts a good deal further,
  // so the arrival test predicts the coast from the measured speed instead of waiting to reach the
  // count. A braking ramp was tried here first and removed: it can only start inside a fixed
  // distance, the predicted cut is further out than that distance, so it never engaged before the
  // drive was cut, and on a plant where it did engage it moved the result by under 3%.
  // M1 (2026-12-01): the arrival bar is split from the control bar. A run stops when the wheel
  // counts are inside this window; the steering quality of an arc is judged separately by
  // arcArriveHeadingDeg. 240 counts is about 12 mm at the shipped 19.71 counts/mm.
  int32_t runArriveCounts = 160;
  // ARC distance and heading acceptance, separated on purpose. An arc's length is measured from
  // wheel counts whose slip grows with the sweep, so the distance bar is partly geometric: accept
  // the larger of a fixed count window and this fraction of the commanded arc. The heading bar
  // stays an angle, because that is what the gyro can actually measure at the endpoint.
  int32_t arcArriveCounts = 240;
  float arcArriveFrac = 0.08f;
  float arcArriveHeadingDeg = 4.5f;
  uint32_t runMaxDurationMs = 30000;
  // Low-profile obstacle contact inference (slippers, bathroom scales, cables below lidar plane):
  // detects sustained motor stall under real drive PWM or sudden asymmetric yaw deflection + drag.
  bool contactDetectEnabled = true;
  float contactStallPwm = 35.0f;
  float contactStallCps = 180.0f;
  uint32_t contactStallMs = 400;
  float contactDeflectDeg = 15.0f;
  float contactDeflectSpeedRatio = 0.50f;
  uint32_t contactDeflectMs = 380;
  uint32_t contactGraceMs = 500;
  // Coasting is the whole reason this mode needs a speed estimate. The first real run (2026-10-27,
  // target 20727 counts) cut the drive on the count and still finished 2385 counts past it: the
  // chassis glides for about 0.3 s after the PWM goes to zero, which at 7500 counts/s is 2250
  // counts. A fixed lead cannot absorb that - it changes with speed - so the arrival test predicts
  // the coast from the measured speed instead. The value is a first estimate from that run and is
  // re-measured, not trusted.
  float runCoastTau = 0.37f;
  float runSpeedFilterTau = 0.10f;
  // "Arrived" has to mean the car has stopped, not that 250 ms have passed. The settle window was
  // inherited from the turn, where friction ends the motion almost instantly; a run coasts for about
  // 300 ms, so the first version declared arrival mid-glide and reported 1259 counts less than the
  // car actually covered. The window now only counts once the wheels are quiet.
  float runSettleSpeedCps = 80.0f;
  // ---- approach profile -------------------------------------------------
  // The prediction above is the wrong thing to lean on, and the numbers say why. Coasting is
  // `speed * tau`, and tau is a property of the surface, not of the car: five runs today back out
  // 0.36/0.42/0.42/0.44/0.54 s against the 0.30 this file assumes, so every stop overshot by
  // `speed * (tau_real - 0.30)`. Retuning 0.30 to 0.44 would not fix it either - it would move the
  // error from this floor to the next one, and leave it exactly as large.
  //
  // The error is *proportional to the speed at arrival*, so the fix is to arrive slowly. A square
  // root profile, v = sqrt(2*a*s), is the standard way to do that: it decelerates at a constant
  // rate `a`, needs no schedule to tune, and its speed falls to zero at the target rather than at
  // some distance before it. At 400 counts/s a 0.14 s tau error is 56 counts; at the 2500-4400
  // counts/s these runs actually cruise at, it was 350-620.
  //
  // `runProfileAccel` is in counts/s^2. The default is deliberately gentle: the same 300 mm run
  // that now arrives at ~400 counts/s spends most of its length unaffected, and a short run does
  // not spend all of it on the ramp.
  float runProfileAccel = 900.0f;
  float runProfileMinCps = 120.0f;
  // Bounded PWM launch through static friction. Once encoders confirm rolling, the PI takes over
  // without a command jump; the independent velocity ramp already advances during launch.
  float runRampPwmPerSec = 180.0f;
  // Nominal command-to-speed ceiling; encoder feedback determines the PWM actually required.
  float runCruiseCpsPerPwm = 60.0f;
  // Position-form PI: Kp is PWM/(counts/s), Ki is PWM/count; stored integral is PWM.
  float runProfileKp = 0.01f;
  float runProfileKi = 0.035f;
  float runProfileSlewPwmPerSec = 180.0f;
  // Braking, as distinct from releasing. A coast is what the car does when the drive is simply
  // removed; a brake commands the wheels *against* their motion for a bounded time, which shortens
  // tau itself instead of predicting it. This is the part that helps when the surface changes,
  // because it does not need to know the surface: it only needs the wheels to stop sooner.
  //
  // Off by default. Reversing the drive on a rolling chassis at speed is a real electrical and
  // mechanical load, and it is not worth doing until the profile alone has been measured on the
  // floor - the profile is what makes the residual small, the brake only makes it smaller.
  bool runBrakeEnabled = false;
  int runBrakePwm = 90;
  float runBrakeBelowCps = 900.0f;   // only brake below this speed, never at cruise
  float runBrakeMaxMs = 220.0f;

  bool valid() const {
    return isfinite(inverseGain) && inverseGain > 0 && inverseGain <= 2 &&
           isfinite(breakawayPwm) && breakawayPwm >= 0 && breakawayPwm <= 255 &&
           isfinite(kpRate) && kpRate >= 0 && kpRate <= 2 &&
           isfinite(kiRate) && kiRate >= 0 && kiRate <= 5 &&
           isfinite(kpAngle) && kpAngle > 0 && kpAngle <= 10 &&
           isfinite(maxRateDps) && maxRateDps > 0 && maxRateDps <= 150 &&
           isfinite(minRateDps) && minRateDps >= 0 && minRateDps <= maxRateDps &&
           isfinite(minRateBandDeg) && minRateBandDeg >= 0 && minRateBandDeg <= 180 &&
           isfinite(approachDps2) && approachDps2 > 0 &&
           isfinite(maxDiffPwm) && maxDiffPwm > 0 && maxDiffPwm <= 200 &&
           isfinite(toleranceDeg) && toleranceDeg > 0 && toleranceDeg <= 15 &&
           isfinite(turnStopTime) && turnStopTime >= 0 && turnStopTime <= 1 &&
           isfinite(rateDeadbandDps) && rateDeadbandDps >= 0 && rateDeadbandDps <= 5 &&
           isfinite(pulseBandDeg) && pulseBandDeg >= 0 && pulseBandDeg <= 90 &&
           pulsePwm >= 40 && pulsePwm <= 200 &&
           isfinite(pulseMs) && pulseMs > 0 && pulseMs <= 1000 &&
           isfinite(pulseAimDeg) && pulseAimDeg > 0 && pulseAimDeg <= 15 &&
           isfinite(pulseSettleMs) && pulseSettleMs >= 0 && pulseSettleMs <= 1000 &&
           isfinite(pulseSettleMaxMs) && pulseSettleMaxMs >= 0 && pulseSettleMaxMs <= 5000 &&
           isfinite(pulseSettleRateDps) && pulseSettleRateDps > 0 && pulseSettleRateDps <= 4 &&
           pulseMaxSteps >= 1 && pulseMaxSteps <= 120 &&
           isfinite(holdBandDeg) && holdBandDeg >= 0 && holdBandDeg <= 15 &&
           isfinite(settleRateDps) && settleRateDps >= 0 &&
           isfinite(kpHeading) && kpHeading >= 0 && kpHeading <= 10 &&
           isfinite(holdMaxRateDps) && holdMaxRateDps > 0 && holdMaxRateDps <= 100 &&
           isfinite(kpRateHold) && kpRateHold >= 0 && kpRateHold <= 5 &&
           isfinite(kiRateHold) && kiRateHold >= 0 && kiRateHold <= 5 &&
           isfinite(holdInverseGain) && holdInverseGain > 0 && holdInverseGain <= 5 &&
           isfinite(holdDeadbandPwm) && holdDeadbandPwm >= 0 && holdDeadbandPwm <= 40 &&
           isfinite(maxHeadingDiffPwm) && maxHeadingDiffPwm > 0 && maxHeadingDiffPwm <= 200 &&
           isfinite(arcMaxDiffPwm) && arcMaxDiffPwm > 0 && arcMaxDiffPwm <= 200 &&
           isfinite(arcRateMaxDps) && arcRateMaxDps > 0 && arcRateMaxDps <= 200 &&
           runArriveCounts >= 0 && runArriveCounts <= 5000 &&
           arcArriveCounts >= 0 && arcArriveCounts <= 5000 &&
           isfinite(arcArriveFrac) && arcArriveFrac >= 0 && arcArriveFrac <= 0.5f &&
           isfinite(arcArriveHeadingDeg) && arcArriveHeadingDeg > 0 && arcArriveHeadingDeg <= 45 &&
           runMaxDurationMs > 0 &&
           isfinite(runCoastTau) && runCoastTau >= 0 && runCoastTau <= 2 &&
           isfinite(runSpeedFilterTau) && runSpeedFilterTau >= 0.01f && runSpeedFilterTau <= 1 &&
           isfinite(runSettleSpeedCps) && runSettleSpeedCps >= 0 && runSettleSpeedCps <= 5000 &&
           isfinite(runProfileAccel) && runProfileAccel > 0 && runProfileAccel <= 1e6f &&
           isfinite(runProfileMinCps) && runProfileMinCps >= 0 && runProfileMinCps <= 5000 &&
           isfinite(runRampPwmPerSec) && runRampPwmPerSec > 0 && runRampPwmPerSec <= 5000 &&
           isfinite(runCruiseCpsPerPwm) && runCruiseCpsPerPwm > 0 && runCruiseCpsPerPwm <= 500 &&
           isfinite(runProfileKp) && runProfileKp >= 0 && runProfileKp <= 1 &&
           isfinite(runProfileKi) && runProfileKi >= 0 && runProfileKi <= 1 &&
           isfinite(runProfileSlewPwmPerSec) && runProfileSlewPwmPerSec > 0 && runProfileSlewPwmPerSec <= 5000 &&
           runBrakePwm >= 0 && runBrakePwm <= 255 &&
           isfinite(runBrakeBelowCps) && runBrakeBelowCps >= 0 && runBrakeBelowCps <= 20000 &&
           isfinite(runBrakeMaxMs) && runBrakeMaxMs >= 0 && runBrakeMaxMs <= 2000;
  }
};

// Output is the pair of side commands and a state token. `done` means the target has been reached
// and held for settleMs; the caller is responsible for zeroing the output at that point.
struct Command {
  int left = 0, right = 0;
  bool done = false;
  bool settled = false;
  const char* reason = "RUNNING";
};

inline float wrapDeg(float deg) {
  if (!isfinite(deg)) return 0;
  while (deg > 180.0f) deg -= 360.0f;
  while (deg < -180.0f) deg += 360.0f;
  return deg;
}

// A single slipping/stuck encoder must neither inflate the distance nor silently be ignored.
//
// The median of four already excludes one bad wheel, so the only thing worth refusing is a set of
// readings whose *middle pair* disagree: that is the case where the median itself is meaningless.
// The earlier version tested the extremes against the median and cancelled the run instead, which
// on 2026-10-28 threw away two valid 600 mm runs because the right-rear wheel was spinning up on
// the dusty half of the floor. A wheel that slips reads high; a wheel that is unplugged reads zero;
// neither is a reason to stop a car that is measuring its distance with the other three.
inline bool runTravel(const int32_t start[4], const int32_t current[4], int32_t& travel,
                      unsigned disabledMask = 0, bool* divergent = nullptr) {
  if (divergent) *divergent = false;
  int64_t d[4]; int n = 0;
  for (int i=0;i<4;++i) {
    // A disabled wheel is out of service: it contributes neither distance nor a veto.
    if (disabledMask & (1u<<i)) continue;
    d[n++] = int64_t(current[i]) - start[i];
  }
  if (n == 0) return false;
  for (int i=1;i<n;++i) for (int j=i;j>0 && d[j]<d[j-1];--j) {
    const int64_t tmp=d[j];d[j]=d[j-1];d[j-1]=tmp;
  }
  // The divergence test uses the two middle readings to exclude one bad wheel out of four. With
  // fewer wheels the median is already the estimator, so the test only applies in the full case.
  if (n == 4) {
    const int64_t middle=(d[1]+d[2])/2;
    const int64_t magnitude=middle<0?-middle:middle;
    const int64_t allowance=magnitude/3>600?magnitude/3:600; // TBD: unmeasured slip allowance
    if (d[2]-d[1]>allowance || d[1]-d[2]>allowance) {
      // B4c-08: the allowance is a guess (a third of travel, floored at 600 counts), not a measured
      // slip curve. With a report pointer the caller keeps the median and reports the divergence;
      // the old caller that does not ask still gets the conservative false.
      if (divergent) *divergent = true;
      else return false;
    }
  }
  const int64_t median = (n%2) ? d[n/2] : (d[n/2-1]+d[n/2])/2;
  if (median<INT32_MIN || median>INT32_MAX) return false;
  travel=int32_t(median);
  return true;
}

// The same question on a curve, where the four-wheel median is the wrong estimator.
//
// On a 300 mm-radius turn the inner pair is asked to run at about 61% of the outer, so a median of
// four lands near the inner side and under-counts the path: the first real ARC covered the sweep,
// reported 352 mm of a 471 mm arc and died on its deadline.
//
// The fix is a change of unit rather than a wider tolerance: each wheel's counts are projected onto
// the path the chassis centre travelled, using the ratio the commanded geometry implies, and the
// ordinary median of four is then applied to the projected values. Which side is the outer one is
// read from the data, not assumed, because the projection has to be right even for the first few
// hundred milliseconds when the car is still pivoting into its arc.
//
// Wheel order is the wiring in Config.h: 0,1 right; 2,3 left.
inline bool arcTravel(const int32_t start[4], const int32_t current[4],
                      float radiusMm, float trackMm, int32_t& travel,
                      unsigned disabledMask = 0, bool* divergent = nullptr) {
  if (divergent) *divergent = false;
  int64_t d[4];
  for (int i=0;i<4;++i) d[i]=int64_t(current[i])-start[i];
  // Side means over the enabled wheels only. Which side is outer is still read from the data, but a
  // side with no wheel left cannot be measured at all: the arc's centre line is unavailable.
  int64_t right=0, left=0;
  {
    int cnt=0; int64_t sum=0;
    if (!(disabledMask&(1u<<0))) {sum+=d[0];++cnt;}
    if (!(disabledMask&(1u<<1))) {sum+=d[1];++cnt;}
    if (!cnt) return false;
    right=sum/cnt;
  }
  {
    int cnt=0; int64_t sum=0;
    if (!(disabledMask&(1u<<2))) {sum+=d[2];++cnt;}
    if (!(disabledMask&(1u<<3))) {sum+=d[3];++cnt;}
    if (!cnt) return false;
    left=sum/cnt;
  }
  const int64_t magR=right<0?-right:right, magL=left<0?-left:left;
  const float half=0.5f*trackMm;
  float kR=1.0f, kL=1.0f;
  if (radiusMm>half+1.0f) {
    const float outer=radiusMm/(radiusMm+half), inner=radiusMm/(radiusMm-half);
    // The faster side is the outer one: it is the pair with the larger radius, wherever the car has
    // actually ended up pointing.
    if (magR>=magL) { kR=outer; kL=inner; } else { kR=inner; kL=outer; }
  }
  int64_t p[4]; int n=0;
  for (int i=0;i<4;++i) {
    if (disabledMask&(1u<<i)) continue;
    p[n++]=int64_t(lroundf(float(d[i])*(i<2?kR:kL)));
  }
  // Which fault still has a meaning on a curve is the one where a side stops existing. The ordinary
  // divergence tests do not: on a 300 mm radius the two sides are *expected* to disagree by 40-60%,
  // the inner command sits near the rolling deadband, and the achieved ratio moves with the floor.
  // Two attempts were cancelled by applying them anyway - at 340 ms and at 740 ms of real running -
  // so they are gone, and a single slipping or unplugged wheel is absorbed by the median exactly as
  // it is on a straight run. The projected median is also what measures the path.
  if ((magR>magL?magR:magL)>1500 && ((magR>100)!=(magL>100))) {
    // B4c-08: 1500/100 are bench guesses, not a measured slip model. Report rather than abort when
    // the caller asks for the report; the projected median below still measures the path.
    if (divergent) *divergent = true;
    else return false;
  }
  for (int i=1;i<n;++i) for (int j=i;j>0 && p[j]<p[j-1];--j) {
    const int64_t tmp=p[j];p[j]=p[j-1];p[j-1]=tmp;
  }
  const int64_t median = (n%2) ? p[n/2] : (p[n/2-1]+p[n/2])/2;
  if (median<INT32_MIN || median>INT32_MAX) return false;
  travel=int32_t(median);
  return true;
}

class Regulator {
 public:
  enum class Mode { Idle, Turn, Hold, Run };

  void configure(const Parameters& p) { p_ = p; }

  // Start a relative turn. `headingDeg` is the current integrated heading; the target is
  // heading + delta, wrapped, and the error is recomputed against the wrapped target every step so
  // a +/-180 crossing is not a discontinuity.
  bool beginTurn(float headingDeg, float deltaDeg, uint32_t now) {
    if (!p_.valid()) return false;
    if (!isfinite(deltaDeg) || fabsf(deltaDeg) < 1.0f || fabsf(deltaDeg) > 360.0f) return false;
    mode_ = Mode::Turn;
    startHeading_ = wrapDeg(headingDeg);
    targetHeading_ = wrapDeg(startHeading_ + deltaDeg);
    began_ = now;
    integral_ = 0;
    holdIntegral_ = 0;
    settledAt_ = 0;
    settling_ = false;
    retries_ = 0;
    done_ = false;
    elapsed_ = 0;
    lastErr_ = targetHeading_ - startHeading_;
    peakErrDeg_ = 0;
    turnSign_ = deltaDeg > 0 ? 1 : -1;
    turnRemaining_ = deltaDeg;
    turnLastHeading_ = headingDeg;
    pulsePhase_ = 0;
    pulseSteps_ = 0;
    pulseRunMs_ = 0;
    pulseSign_ = 0;
    pulseMs_ = p_.pulseMs;
    pulseErrBefore_ = 0;
    pulsePwm_ = p_.pulsePwm;
    return true;
  }

  // Re-acquisition keeps the original bearing even if the chassis coasts during a lost lease.
  bool beginTurnTo(float headingDeg, float targetDeg, int direction, uint32_t now) {
    if (!isfinite(headingDeg) || !isfinite(targetDeg) || fabsf(targetDeg) > 180 ||
        (direction != 1 && direction != -1)) return false;
    if (!beginTurn(headingDeg, float(direction), now)) return false;
    targetHeading_ = targetDeg;
    turnRemaining_ = wrapDeg(targetDeg-headingDeg);
    if (fabsf(turnRemaining_) > 179 && turnRemaining_*direction < 0) turnRemaining_ += 360.0f*direction;
    return true;
  }

  // Start holding an absolute bearing while the caller supplies the forward PWM.
  bool beginHold(float headingDeg, float targetDeg, uint32_t now) {
    if (!p_.valid()) return false;
    if (!isfinite(targetDeg) || fabsf(targetDeg) > 180.0f) return false;
    mode_ = Mode::Hold;
    startHeading_ = wrapDeg(headingDeg);
    targetHeading_ = wrapDeg(targetDeg);
    began_ = now;
    integral_ = 0;
    holdIntegral_ = 0;
    settledAt_ = 0;
    settling_ = false;
    done_ = false;
    elapsed_ = 0;
    lastErr_ = targetHeading_ - startHeading_;
    peakErrDeg_ = 0;
    turnSign_ = 0;
    return true;
  }

  // Drive on a held bearing until the wheels have turned `targetCounts` counts. The caller feeds the
  // travelled distance in each step: the sum of the four wheel deltas divided by four, so a skid that
  // makes one wheel lie is averaged rather than believed.
  //
  // A negative target reverses. That sign is the whole interface: the same hold steers, the same
  // count decides when to stop, and only the direction of travel changes. Everything below runs on
  // `runDir_`-normalised progress, so arrival, overshoot and the coast prediction keep one direction
  // of reasoning instead of growing a mirror image of themselves.
  bool beginRun(float headingDeg, float targetDeg, int32_t targetCounts, uint32_t now,
                bool carryMotion = false) {
    if (!p_.valid()) return false;
    if (!isfinite(targetDeg) || fabsf(targetDeg) > 180.0f) return false;
    const int64_t magnitude = targetCounts < 0 ? -int64_t(targetCounts) : int64_t(targetCounts);
    if (magnitude < 50 || magnitude > 500000) return false;
    mode_ = Mode::Run;
    runDir_ = targetCounts < 0 ? -1 : 1;
    startHeading_ = wrapDeg(headingDeg);
    targetHeading_ = wrapDeg(targetDeg);
    targetCounts_ = targetCounts;
    travel_ = 0;
    lastTravel_ = 0;
    overshoot_ = 0;
    if (!carryMotion) {
      runSpeed_ = 0;
      profilePwm_ = 0;
      profileTargetCps_ = 0;
      profileIntegral_ = 0;
      profileSeeded_ = false;
      profileSpeedActive_ = false;
      cutSpeed_ = 0;
      holdIntegral_ = 0;
    } else {
      profileSeeded_ = true;
      profileSpeedActive_ = true;
    }
    continuousExit_ = false;
    continuousExitCps_ = 0.0f;
    overflowCounts_ = 0;
    contactStallMs_ = 0;
    contactDeflectMs_ = 0;
    // Straight until beginArc() says otherwise, so an arc cannot leak its radius into the next run.
    // Straight and ARC coast scales survive between runs, but each direction owns its learned value.
    arcRadiusMm_ = 0;
    arcSign_ = 1;
    countsPerMm_ = 0;
    arcSweepDeg_ = 0;
    cutProgress_ = -1;
    cutPredicted_ = 0;
    brakeUntil_ = 0;
    began_ = now;
    integral_ = 0;
    settledAt_ = 0;
    settling_ = false;
    done_ = false;
    elapsed_ = 0;
    lastErr_ = wrapDeg(targetHeading_ - startHeading_);
    peakErrDeg_ = 0;
    turnSign_ = 0;
    return true;
  }

  // Cumulative counts travelled since beginRun(). Monotonic by contract; the caller accumulates.
  void setTravel(int32_t counts) { travel_ = counts; }

  // Enable non-stop handoff into a following same-direction rolling segment (MOVE/ARC).
  // When enabled, the segment transitions on progress >= goal without decelerating to rest.
  void setContinuousExit(bool enable, float exitCps = 0.0f) {
    continuousExit_ = enable;
    continuousExitCps_ = (enable && isfinite(exitCps) && exitCps > 0.0f) ? exitCps : 0.0f;
  }
  bool continuousExit() const { return continuousExit_; }
  int32_t overflowCounts() const { return overflowCounts_; }
  float plannedEndHeadingDeg() const {
    return arcRun() ? wrapDeg(startHeading_ + arcSweepDeg_) : targetHeading_;
  }

  // Drive an arc: a distance run whose bearing advances with the distance covered.
  //
  // `radiusMm` is the path radius at the chassis centre and `arcDeg` is signed with the same
  // convention as TURN (positive = left/CCW). The run ends on *arc length*, not on the gyro angle,
  // and that choice is deliberate: the wheels measure length, so a radius the operator asked for is
  // only honoured if length decides when to stop. The gyro still does the steering - it closes the
  // loop on the heading the car should have reached at the distance it has actually covered, which
  // is the difference between a curve and a straight line with a wish.
  //
  // The same arrival test, approach profile and settle window as a straight run apply unchanged:
  // an arc is not a second motion primitive, it is a run with a moving setpoint.
  bool beginArc(float headingDeg, float targetDeg, int32_t targetCounts,
                float radiusMm, float arcDeg, float countsPerMm, uint32_t now,
                bool carryMotion = false) {
    if (!isfinite(radiusMm) || radiusMm < 50.0f || radiusMm > 5000.0f) return false;
    if (!isfinite(arcDeg) || fabsf(arcDeg) < 5.0f || fabsf(arcDeg) > 359.0f) return false;
    if (!isfinite(countsPerMm) || countsPerMm < 1.0f || countsPerMm > 500.0f) return false;
    if (!beginRun(headingDeg, targetDeg, targetCounts, now, carryMotion)) return false;
    arcRadiusMm_ = radiusMm;
    arcSign_ = arcDeg > 0 ? 1 : -1;
    arcSweepDeg_ = arcDeg;
    countsPerMm_ = countsPerMm;
    // Anchor arc start heading to targetDeg when carrying motion from a previous segment so
    // chained MOVE->ARC->MOVE does not accumulate heading drift at segment boundaries.
    if (carryMotion) startHeading_ = wrapDeg(targetDeg);
    targetHeading_ = wrapDeg(startHeading_ + arcSweepDeg_);
    return true;
  }
  bool arcRun() const { return mode_ == Mode::Run && arcRadiusMm_ > 1.0f; }
  float arcRadius() const { return arcRadiusMm_; }
  int arcDirection() const { return arcSign_; }

  void abort(const char* why) {
    mode_ = Mode::Idle;
    done_ = false;
    reason_ = why ? why : "ABORTED";
    out_ = Command{};
    out_.reason = reason_;
  }
  void reset() { *this = Regulator{}; }

  // One control step. `headingDeg` and `rateDps` are the latest gyro frame; `dt` is the measured
  // interval. A non-finite or out-of-range input is a fault, never a number to be smoothed over.
  Command step(float headingDeg, float rateDps, float dt, uint32_t now) {
    if (mode_ == Mode::Idle) return out_;
    // Three distinct reasons rather than one: "the sensor said NaN", "the clock did not advance" and
    // "the control loop stalled for a quarter second" are different faults and only the first is the
    // sensor's. Collapsing them cost a whole bench run of guessing.
    if (!isfinite(headingDeg) || !isfinite(rateDps)) { abort("YAW_INPUT_NAN"); return out_; }
    if (!isfinite(dt) || dt <= 0.0f) { abort("YAW_INPUT_DT"); return out_; }
    // A long dt means the *scheduler* stalled, not the sensor: the heading and rate handed in are
    // the ones sampled for this step, and the gyro kept integrating on its own task throughout. So
    // the state is fresh even when the interval is not. Refusing to control here used to end a goal
    // that was already turning - the bench saw a dropped control socket stall the loop for 500 ms
    // and a hold died with the car at an arbitrary heading, which is worse than the stall itself.
    // Count it instead, clamp what gets integrated, and keep steering.
    if (dt > 0.5f) ++slowSteps_;
    const float step_dt = dt > 0.12f ? 0.12f : dt;
    lastDtMs_ = uint32_t(step_dt * 1000.0f + 0.5f);
    if (uint32_t(now - began_) > (mode_ == Mode::Run ? p_.runMaxDurationMs : p_.maxDurationMs)) {
      abort(mode_ == Mode::Run ? "RUN_TIMEOUT" : "YAW_TIMEOUT");
      return out_;
    }
    elapsed_ = uint32_t(now - began_);
    // The arc's setpoint, one step ahead of the look: the bearing the car should be on after the
    // distance it has already covered. Everything downstream - the heading hold, its gains, its
    // integral window - is the straight-line hold, unchanged, which is why an arc costs no new
    // tuning and cannot drift away from the behaviour that was measured.
    if (mode_ == Mode::Run && arcRadiusMm_ > 1.0f) {
      const float goal = float(runGoalCounts());
      const float progress = fminf(goal, fmaxf(0.0f, float(runDir_ > 0 ? travel_ : -travel_)));
      const float fraction = goal > 0.0f ? progress / goal : 0.0f;
      targetHeading_ = startHeading_ + arcSweepDeg_ * fraction;
    }
    float err = wrapDeg(targetHeading_ - headingDeg);
    if (mode_ == Mode::Turn) {
      turnRemaining_ -= wrapDeg(headingDeg-turnLastHeading_);
      turnLastHeading_ = headingDeg;
      err = turnRemaining_;
    }
    lastErr_ = err;
    // Worst excursion, in the sense that matters for the mode. A host polling the status page at a
    // few hertz cannot see a transient - the first hold run was judged on nine samples spread over
    // six seconds - so the number that decides whether the loop works has to be measured where the
    // loop runs.
    const float excursion = mode_ == Mode::Turn
        ? (err * turnSign_ < 0 ? fabsf(err) : 0.0f)   // overshoot past the target
        : fabsf(err);                                  // distance off the held line
    if (excursion > peakErrDeg_) peakErrDeg_ = excursion;
    if (mode_ == Mode::Turn) return turnStep(err, rateDps, step_dt, now);
    if (mode_ == Mode::Run) return runStep(err, rateDps, step_dt, now);
    return holdStep(err, rateDps, step_dt, basePwm_);
  }

  // The forward PWM for HOLD mode. Kept outside step() so the caller's base demand is never
  // silently replaced by the regulator.
  void setBasePwm(int pwm) { basePwm_ = pwm; }

  Mode mode() const { return mode_; }
  float targetHeadingDeg() const { return targetHeading_; }
  float errorDeg() const { return lastErr_; }
  // Worst excursion since the goal began: distance off the held line for HOLD, overshoot past the
  // target for TURN. Both start at zero, so neither is polluted by the error the goal began with.
  float peakErrorDeg() const { return peakErrDeg_; }
  // The gains this regulator is actually running. Exposed so telemetry can report the arrival bar
  // instead of a caller keeping its own copy of it: the 2.5 deg bar used to be written in the
  // firmware and again in the bench script, and when only one of them moves, the script congratulates
  // the car on being "aligned" against a number the controller is not using.
  const Parameters& parameters() const { return p_; }
  int32_t targetCounts() const { return targetCounts_; }
  // The target as a distance: always positive, so callers that only want to know "how far" do not
  // have to care which way it is being covered.
  int32_t runGoalCounts() const {
    return targetCounts_ < 0 ? int32_t(-int64_t(targetCounts_)) : targetCounts_;
  }
  int runDirection() const { return runDir_; }
  int32_t travelledCounts() const { return travel_; }
  int32_t remainingCounts() const { return targetCounts_ - travel_; }
  // Past-the-target counts actually seen, in the sense that matters for a distance run. Zero while
  // the car is short of the target, so a run that stops early does not report a tidy zero overshoot.
  int32_t overshootCounts() const { return overshoot_; }
  // What the arrival test is working from: the filtered speed and the lead it implies. Reported so a
  // run that stopped early or late can be explained by the numbers rather than guessed at.
  float runSpeedCountsPerSec() const { return runSpeed_; }
  // Compatibility getter: reports the active straight-run direction's learned scale.
  float coastScale() const { return straightCoastScale_[runDir_ > 0 ? 0 : 1]; }
  int32_t predictedCutCounts() const {
    const float scale = arcRun() ? arcCoastScale_[runDir_ > 0 ? 0 : 1]
                                 : straightCoastScale_[runDir_ > 0 ? 0 : 1];
    return int32_t(cutSpeed_ * p_.runCoastTau * scale);
  }
  float integral() const { return integral_; }
  uint32_t elapsedMs() const { return elapsed_; }
  uint32_t lastDtMs() const { return lastDtMs_; }
  // How many steps arrived with an interval a scheduler stall could explain (> 0.5 s). A non-zero
  // count is a transport or task-health signal, not a control failure, so it is reported rather
  // than acted on.
  uint32_t slowSteps() const { return slowSteps_; }
  const Command& output() const { return out_; }
  const char* reason() const { return reason_; }
  bool done() const { return done_; }

 private:
  // Differential PWM that produces `rate` dps on this chassis, once it is already turning.
  float feedForward(float rate) const {
    const float magnitude = fabsf(rate);
    if (magnitude < p_.rateDeadbandDps) return 0;
    // rate = gain * (u - breakaway), so u = breakaway + rate / gain at every rate, including small
    // ones. An earlier version faded the breakaway term in over the first 8 dps to avoid a lurch, on
    // the assumption that PWM is proportional to rate. It is not: below breakaway this chassis does
    // not turn gently, it does not turn. So the fade made every slow approach impossible - asking for
    // 7 dps delivered 53 PWM to a car that needs 55.2 to move at all - and the loop could only be
    // rescued by forcing a 16 dps floor, which then destroyed the proportional band and made the car
    // rock across the target. Full breakaway at every rate is both the correct inverse and the
    // gentler one.
    const float magnitudePwm = magnitude * p_.inverseGain + p_.breakawayPwm;
    return rate > 0 ? magnitudePwm : -magnitudePwm;
  }

  // Differential PWM that produces `rate` dps on a rolling chassis. No fade-in on the breakaway term:
  // the soft zone is 7 PWM wide and a half-applied kick would land inside it and do nothing at all.
  float holdFeedForward(float rate) const {
    if (fabsf(rate) < 0.25f) return 0;
    const float magnitude = fabsf(rate) * p_.holdInverseGain + p_.holdDeadbandPwm;
    return rate > 0 ? magnitude : -magnitude;
  }

  // One measurement per run: how far the car actually went after the drive was cut, against how far
  // the cut predicted it would go. Blended rather than assigned, because a single run's coast
  // includes whatever the floor did in that half second, and this scale has to survive the next one.
  void learnCoast(int32_t progress) {
    if (cutProgress_ < 0 || cutPredicted_ < 30) return;
    const int32_t coast = progress - cutProgress_;
    if (coast < 0) return;
    // cutPredicted_ already includes the active scale. Convert the measured ratio back to an
    // absolute scale target before blending; blending the ratio itself makes the learned scale
    // converge to sqrt(actual/base) instead of actual/base and can oscillate after short runs.
    const float observed = float(coast) / float(cutPredicted_);
    float& scale = arcRun() ? arcCoastScale_[runDir_ > 0 ? 0 : 1]
                            : straightCoastScale_[runDir_ > 0 ? 0 : 1];
    float next = scale + (scale * observed - scale) * 0.5f;
    if (next < 0.30f) next = 0.30f;
    if (next > 2.00f) next = 2.00f;
    scale = next;
    cutProgress_ = -1;
    cutPredicted_ = 0;
  }

  // Distance-terminated run: the hold above decides *how* to steer, this decides *when to stop*.
  Command runStep(float err, float rateDps, float dt, uint32_t now) {    // Counts per second, filtered. The caller supplies a cumulative count, so the speed is a
    // difference over the step interval; a single noisy frame would otherwise move the cut point by
    // hundreds of counts.
    const float interval = dt > 1e-3f ? dt : 1e-3f;
    // Progress is measured along the goal, not along the car: a reverse's counts fall away from
    // zero, and negating them here is what lets the arrival test, the overshoot and the cut
    // prediction be written once for both directions.
    const int32_t progress = runDir_ > 0 ? travel_ : -travel_;
    const float instant = float(progress - lastTravel_) / interval;
    lastTravel_ = progress;
    runSpeed_ += (instant - runSpeed_) * (interval / (p_.runSpeedFilterTau + interval));
    if (runSpeed_ < 0) runSpeed_ = 0;
    // The cut prediction needs a speed that does not lag, and the filtered one lags by design. At
    // cruise the lag is harmless - the speed is not changing - but the whole point of the approach
    // profile is that it changes, and it changes downward. A filtered estimate that is still reading
    // the speed from 100 ms ago is an *over*estimate during deceleration, so the predicted coast is
    // too long, the drive is cut too early, and the car stops short: on the model, 98 counts short
    // with a 40-count allowance. Use the fast filter for both speed feedback and stopping; taking
    // the lower of the two filters also underestimates rising launch speed on short moves.
    cutSpeed_ += (instant - cutSpeed_) * (interval / (0.03f + interval));
    if (cutSpeed_ < 0) cutSpeed_ = 0;
    const float cutSpeed = cutSpeed_;

    const int32_t goal = runGoalCounts();
    const int32_t remaining = goal - progress;
    if (remaining > 0 && progress < goal) {
      overshoot_ = 0;
    } else if (progress - goal > overshoot_) {
      overshoot_ = progress - goal;
    }
    // Cut early by the distance the car will cover while it coasts. The count is the command, but
    // the wheels keep turning after the drive is gone, and only a prediction that scales with speed
    // can put the stop where the count says.
    //
    // The prediction is then scaled by what the last run *actually* coasted. The unscaled prediction
    // was systematically early across the 2026-10-28 runs - every distance came in 0.8-4% short and
    // not one overshot - because tau belongs to the floor and the surface under it, not to the
    // firmware. Re-guessing tau would move that error to the next surface; measuring the last coast
    // and correcting removes it on whichever surface the car is on.
    // Arrival tolerance is an acceptance bound, not an extra lead distance. Adding it to the
    // stopping prediction deliberately parked every run short even when the coast model was right.
    const float activeCoastScale = arcRun() ? arcCoastScale_[runDir_ > 0 ? 0 : 1]
                                            : straightCoastScale_[runDir_ > 0 ? 0 : 1];
    const int32_t cutAt = int32_t(cutSpeed * p_.runCoastTau * activeCoastScale);
    // Once the drive is cut for arrival it stays cut. Re-opening the drive because the coast came up
    // short turns the last few centimetres into a stutter - cut, coast, resume, cut - and the earlier
    // version did exactly that and finished 1259 counts *short* of a target it had already passed the
    // prediction for. A residual distance is reported instead of being papered over.
    // A chassis already quiet inside the arrival window has arrived. Chasing the last encoder
    // ticks below rolling friction otherwise stalls in tolerance until the goal deadline expires.
    const bool quiet = runSpeed_ <= p_.runSettleSpeedCps;
    const bool arrivedQuiet = !continuousExit_ && remaining >= 0 && remaining <= p_.runArriveCounts && quiet;
    // Continuous rolling exit: hand off immediately to the next MOVE/ARC on progress >= goal
    // without decelerating to rest or zeroing motor PWM.
    if (continuousExit_ && remaining <= 0) {
      const bool wasArc = arcRun();
      overflowCounts_ = (progress - goal) * runDir_;
      const float baseMag = fabsf(float(basePwm_));
      const int holdBase = int(lroundf(profileSeeded_ ? profilePwm_ : baseMag)) * (basePwm_ < 0 ? -1 : 1);
      Command c = holdStep(err, rateDps, dt, holdBase, arcRateBias(), arcRateCeiling());
      done_ = true;
      mode_ = Mode::Idle;
      c.done = true;
      c.settled = false;
      c.reason = wasArc ? "ARC_DONE" : "RUN_DONE";
      out_ = c;
      reason_ = c.reason;
      return out_;
    }
    if (!continuousExit_ && (settling_ || remaining <= cutAt || arrivedQuiet)) {
      // Arrival is a window, not an instant: the wheels are still turning when the count lands on
      // the target, and a stop that calls itself done on the first crossing reports a distance the
      // car has not finished covering. Cut the drive, wait for the count to settle, then finish.
      if (!settling_) {
        settling_ = true; settledAt_ = now; brakeUntil_ = now + uint32_t(p_.runBrakeMaxMs);
        cutProgress_ = progress; cutPredicted_ = cutAt;
      }
      // Still rolling: hold the window open rather than letting the 250 ms run down against a car
      // that is plainly still moving.
      if (!quiet) settledAt_ = now;
      else if (uint32_t(now - settledAt_) >= p_.settleMs) {
        const bool wasArc = arcRun();
        learnCoast(progress);
        done_ = true;
        mode_ = Mode::Idle;
        out_ = Command{};
        out_.done = true;
        out_.settled = true;
        const int32_t residual = progress - goal;
        // M1: two separate acceptance criteria. Distance is judged against a run bar or, on an arc,
        // against the larger of a fixed count window and a fraction of the commanded arc length;
        // an arc's own bearing is judged against the gyro. A wheel-count miss and a heading miss are
        // different facts and used to collapse into one bar.
        const int32_t arcFracCounts = int32_t(lroundf(float(goal) * p_.arcArriveFrac));
        const int32_t distTol = wasArc
            ? (arcFracCounts > p_.arcArriveCounts ? arcFracCounts : p_.arcArriveCounts)
            : p_.runArriveCounts;
        const bool withinTarget = residual <= distTol && residual >= -distTol;
        bool withinArcHeading = true;
        if (wasArc) {
          const float finalTarget = startHeading_ + arcSweepDeg_;
          const float finalErr = wrapDeg(finalTarget - (targetHeading_ - err));
          targetHeading_ = finalTarget;
          lastErr_ = finalErr;
          withinArcHeading = fabsf(finalErr) <= p_.arcArriveHeadingDeg;
        }
        out_.reason = wasArc
            ? (withinTarget && withinArcHeading ? "ARC_DONE" : "ARC_SHORT")
            : (withinTarget ? "RUN_DONE" : "RUN_SHORT");
        reason_ = out_.reason;
        return out_;
      }
      // The brake is the part that does not need to know the surface. A coast is whatever friction
      // happens to give; driving the wheels backwards for a bounded window removes energy on
      // purpose, so tau stops being an unknown that the prediction has to guess. It is bounded in
      // both speed and time because a wheel commanded against a rolling chassis is a real load -
      // and it is skipped entirely when disabled.
      if (p_.runBrakeEnabled && !quiet && runSpeed_ <= p_.runBrakeBelowCps &&
          int32_t(brakeUntil_ - now) > 0) {
        const int brake = -runDir_ * p_.runBrakePwm;
        out_.left = brake;
        out_.right = brake;
        out_.done = false;
        out_.settled = false;
        out_.reason = "RUN_BRAKING";
        reason_ = out_.reason;
        return out_;
      }
      out_ = Command{};
      out_.settled = true;
      out_.reason = "RUN_SETTLING";
      reason_ = out_.reason;
      return out_;
    }
    // A square-root approach: the command falls with the distance still to run, so the car arrives
    // slow instead of arriving fast and hoping the coast prediction was right. `v = sqrt(2*a*s)` is
    // the constant-deceleration profile, and its virtue here is that the thing which actually
    // matters - speed at the moment the drive is cut - is a function of the remaining distance
    // rather than of the surface.
    //
    // The profile is a *speed* target and the loop chases it on measured speed. Two earlier versions
    // scaled the PWM directly and both were wrong for the same reason: PWM is not speed. The first
    // divided the wanted speed by counts-per-PWM and asked for 0.75, which is under the point where
    // the wheels turn, and the car stopped 101 counts short. The second scaled the base PWM by
    // `profile/cruise`, which ignores the deadband offset inside every PWM command: a 300 mm run
    // wanted 2932 counts/s, so 60 PWM became 37, and 37 PWM delivers 5415 counts/s rather than the
    // 2932 asked for - the car was still doing 2700 counts/s when the drive was cut and overshot by
    // 1195 counts. Tracking speed and integrating the error absorbs the offset instead of assuming
    // it away, and it also means the profile follows the surface rather than a nominal gain.
    //
    // `wantPwm` is a *magnitude* throughout and the sign is applied once, at the call. An earlier
    // version seeded it with the signed base and multiplied by the sign again, which on a reverse
    // meant -60 * -1 = +60: the car drove forward, `progress` went negative, the remaining distance
    // grew without bound and the run never cut. Keeping one representation is the fix.
    const float baseMagnitude = fabsf(float(basePwm_));
    float wantPwm = baseMagnitude;
    if (baseMagnitude > 0) {
      const float floorPwm = float(p_.holdDeadbandPwm) + 1.0f;
      // Seed at the rolling deadband, not at the base: the launch is then a ramp this loop controls
      // instead of a step it does not.
      if (!profileSeeded_) { profilePwm_ = floorPwm; profileSeeded_ = true; }
      // Acceleration and braking share a velocity envelope. Its ceiling is independent of the
      // first encoder samples: latching their small startup peak would prevent later acceleration.
      float cruiseCps = baseMagnitude * p_.runCruiseCpsPerPwm;
      // Keep arc linear speed within what the chassis can turn cleanly at arcRateMaxDps.
      if (arcRun() && countsPerMm_ > 0.0f && arcRadiusMm_ > 1.0f) {
        const float maxArcCps = (p_.arcRateMaxDps * 0.85f / 57.29578f) * arcRadiusMm_ * countsPerMm_;
        if (cruiseCps > maxArcCps) cruiseCps = maxArcCps;
      }
      float desiredCps;
      if (continuousExit_) {
        if (continuousExitCps_ > 0.0f && continuousExitCps_ < cruiseCps) {
          desiredCps = sqrtf(continuousExitCps_ * continuousExitCps_ +
                             2.0f * p_.runProfileAccel * fmaxf(0.0f, float(remaining)));
        } else {
          desiredCps = cruiseCps;
        }
      } else {
        desiredCps = sqrtf(2.0f * p_.runProfileAccel * fmaxf(0.0f, float(remaining)));
      }
      if (desiredCps > cruiseCps) desiredCps = cruiseCps;
      const float velocityStep = p_.runProfileAccel * dt;
      if (desiredCps > profileTargetCps_ + velocityStep) profileTargetCps_ += velocityStep;
      else profileTargetCps_ = desiredCps;
      const float targetCps = fmaxf(p_.runProfileMinCps, profileTargetCps_);
      // Static friction needs a bounded launch ramp. Once rolling, it never re-enters this mode.
      // Raw motion establishes rolling before the filtered speed catches up, so launch does not
      // keep adding breakaway PWM during the shortest moves.
      if (!profileSpeedActive_ && fmaxf(cutSpeed, instant) < 200.0f) {
        profilePwm_ += p_.runRampPwmPerSec * dt;
        if (profilePwm_ > baseMagnitude) profilePwm_ = baseMagnitude;
        wantPwm = profilePwm_;
      } else {
        const float error = targetCps - cutSpeed;
        if (!profileSpeedActive_) {
          profileIntegral_ = profilePwm_ - p_.runProfileKp * error;
          profileSpeedActive_ = true;
        }
        const float candidate = profileIntegral_ + p_.runProfileKi * error * dt;
        const float trial = p_.runProfileKp * error + candidate;
        // Conditional integration covers amplitude saturation. The integral is in PWM units;
        // adding an accumulated integral to the PWM every tick would introduce a second integrator.
        if ((trial >= floorPwm && trial <= baseMagnitude) ||
            (trial > baseMagnitude && error < 0) || (trial < floorPwm && error > 0))
          profileIntegral_ = fmaxf(-baseMagnitude, fminf(baseMagnitude, candidate));
        const float requestedDelta = p_.runProfileKp * error + profileIntegral_ - profilePwm_;
        const float maxDelta = p_.runProfileSlewPwmPerSec * dt;
        profilePwm_ += requestedDelta > maxDelta ? maxDelta
                     : requestedDelta < -maxDelta ? -maxDelta : requestedDelta;
        if (profilePwm_ > baseMagnitude) profilePwm_ = baseMagnitude;
        if (profilePwm_ < floorPwm) profilePwm_ = floorPwm;
        wantPwm = profilePwm_;
      }
    }
    if (p_.contactDetectEnabled && baseMagnitude >= p_.contactStallPwm &&
        elapsed_ >= p_.contactGraceMs && remaining > p_.runArriveCounts) {
      const uint32_t dtMs = uint32_t(lroundf(interval * 1000.0f));
      const uint32_t stepMs = dtMs > 0 ? dtMs : 1u;
      if (wantPwm >= p_.contactStallPwm && cutSpeed < p_.contactStallCps &&
          instant < p_.contactStallCps) {
        contactStallMs_ += stepMs;
      } else {
        contactStallMs_ = 0;
      }
      const float deflectDeg = arcRun() ? (p_.contactDeflectDeg + 3.0f) : p_.contactDeflectDeg;
      const bool speedDragged = (cutSpeed < profileTargetCps_ * p_.contactDeflectSpeedRatio) ||
                                (cutSpeed < 900.0f);
      if (wantPwm >= p_.contactStallPwm && fabsf(err) >= deflectDeg && speedDragged) {
        contactDeflectMs_ += stepMs;
      } else {
        contactDeflectMs_ = 0;
      }
      if ((p_.contactStallMs > 0 && contactStallMs_ >= p_.contactStallMs) ||
          (p_.contactDeflectMs > 0 && contactDeflectMs_ >= p_.contactDeflectMs)) {
        const char* contactReason = (err >= 8.0f) ? "CONTACT_RIGHT"
                                  : (err <= -8.0f) ? "CONTACT_LEFT"
                                                   : "CONTACT_FRONT";
        done_ = true;
        mode_ = Mode::Idle;
        out_ = Command{};
        out_.done = true;
        out_.settled = false;
        out_.reason = contactReason;
        reason_ = contactReason;
        return out_;
      }
    }
    Command c = holdStep(err, rateDps, dt, int(lroundf(wantPwm)) * (basePwm_ < 0 ? -1 : 1),
                         arcRateBias(), arcRateCeiling());
    c.reason = "RUNNING";
    reason_ = c.reason;
    return c;
  }

  // The rate the arc's own geometry is asking for: a setpoint that slides forward with distance is a
  // command to yaw at v/R, and a hold loop fed only the heading error has to build that rate out of
  // error it is not allowed to have. On the first real ARC it never did - the turn rate was capped at
  // the straight-line ceiling of 25 dps, the car needed 39, the differential saturated, the inner
  // wheels were clamped near zero and the run crawled to its deadline. Handing the geometry to the
  // loop as a feed-forward is the fix; the correction stays exactly the hold that was tuned.
  float arcRateBias() const {
    if (!arcRun() || countsPerMm_ <= 0 || arcRadiusMm_ <= 1.0f || cutSpeed_ < 30.0f) return 0.0f;
    const float speedMm = cutSpeed_ / countsPerMm_;
    return float(arcSign_) * (speedMm / arcRadiusMm_) * 57.29578f;
  }
  float arcRateCeiling() const { return arcRun() ? p_.arcRateMaxDps : 0.0f; }

  Command holdStep(float err, float rateDps, float dt, int base, float rateBias = 0.0f,
                   float rateCeiling = 0.0f) {
    // Cascaded exactly like the turn: heading error asks for a correction rate, the measured rate
    // decides the differential. The outer stage is deliberately slow - this is a hold, not a pursuit.
    const bool inside = fabsf(err) <= p_.holdBandDeg;
    const float ceiling = rateCeiling > 0.0f ? rateCeiling : p_.holdMaxRateDps;
    // A moving arc needs to close tracking error during its short traversal; the slower
    // stationary heading hold otherwise carries a persistent error into the endpoint.
    const float headingGain = arcRun() ? 2.8f : p_.kpHeading;
    const float maxDiff = arcRun() ? p_.arcMaxDiffPwm : p_.maxHeadingDiffPwm;
    float rateCmd = headingGain * err + rateBias;
    if (rateCmd > ceiling) rateCmd = ceiling;
    if (rateCmd < -ceiling) rateCmd = -ceiling;

    const float rateErr = rateCmd - rateDps;
    // The integral is frozen inside the tolerance band so a held heading is not chased for the last
    // fraction of a degree, and it integrates rate error rather than angle error - angle windup is what
    // makes a hold swing wide after a disturbance.
    if (!inside || arcRun()) {
      float candidate = holdIntegral_ + p_.kiRateHold * rateErr * dt;
      if (candidate > maxDiff * 0.5f) candidate = maxDiff * 0.5f;
      if (candidate < -maxDiff * 0.5f) candidate = -maxDiff * 0.5f;
      const float probe = holdFeedForward(rateCmd) + p_.kpRateHold * rateErr + candidate;
      const bool saturated = (probe > maxDiff) || (probe < -maxDiff);
      if (!saturated || (probe > 0) != (rateErr > 0)) holdIntegral_ = candidate;
    }
    float diff = holdFeedForward(rateCmd) + p_.kpRateHold * rateErr + holdIntegral_;
    if (diff > maxDiff) diff = maxDiff;
    if (diff < -maxDiff) diff = -maxDiff;
    // Never let the correction reverse a wheel: a heading hold must not become a pivot, and a
    // reverse must not turn one wheel forward and drag the car sideways. The clamp therefore holds
    // the sign the base already has rather than clamping to zero - clamping to zero is what would
    // turn "back up 300 mm" into "drive forward 300 mm".
    int left = base - int(lroundf(diff));
    int right = base + int(lroundf(diff));
    if (base >= 0) {
      if (left < 0) left = 0;
      if (right < 0) right = 0;
    } else {
      if (left > 0) left = 0;
      if (right > 0) right = 0;
    }
    if (left > 255) left = 255;
    if (left < -255) left = -255;
    if (right > 255) right = 255;
    if (right < -255) right = -255;
    out_.left = left;
    out_.right = right;
    out_.done = false;
    out_.settled = inside;
    out_.reason = inside ? "HOLDING" : "CORRECTING";
    reason_ = out_.reason;
    return out_;
  }

  Command turnStep(float err, float rateDps, float dt, uint32_t now) {
    const float absErr = fabsf(err);

    // ---- terminal pulse stepping ----------------------------------------
    // Entered once, on the way in, and never left: the outer loop's continuous control is the right
    // thing at 180 deg out and the wrong thing at 12 deg out, because the plant it is driving has no
    // speed below 40 dps. Handing the last band to a stepper means every decision is made from a
    // standstill, where the gyro is quiet and the only unknown is how far one pulse carries.
    if (pulsePhase_ == 0 && p_.pulseBandDeg > 0.0f && absErr <= p_.pulseBandDeg) {
      pulsePhase_ = 1;
      pulseAt_ = now;
      pulseQuietAt_ = now;
      pulseSteps_ = 0;
    }
    if (pulsePhase_ == 1) {
      out_.left = out_.right = 0;
      out_.done = false;
      out_.settled = true;
      out_.reason = "PULSE_SETTLE";
      reason_ = out_.reason;
      if (uint32_t(now - pulseAt_) < uint32_t(p_.pulseSettleMs)) return out_;
      // Still moving? Keep waiting, up to the ceiling. Measuring a step while the car is coasting
      // reads the coast as part of the pulse and makes the next pulse too short - which on a plant
      // with a long stop tau turns the stepper into the same hunt it replaced.
      if (fabsf(rateDps) > p_.pulseSettleRateDps) {
        pulseQuietAt_ = now;
        if (uint32_t(now - pulseAt_) >= uint32_t(p_.pulseSettleMaxMs)) abort("TURN_NOT_SETTLED");
        return out_;
      }
      if (uint32_t(now - pulseQuietAt_) < uint32_t(p_.pulseSettleMs)) return out_;
      // Stop at 60% of the bar, not at the bar. The acceptance number is a ceiling on the residual,
      // and a stepper that turns itself off at the ceiling reports it every time - the same mistake
      // the continuous loop made when it aimed at toleranceDeg instead of inside it.
      if (absErr <= 0.6f * p_.toleranceDeg &&
          fabsf(err - rateDps * p_.turnStopTime) <= 0.6f * p_.toleranceDeg) {
        done_ = true;
        mode_ = Mode::Idle;
        out_.done = true;
        out_.settled = true;
        out_.reason = "TURN_DONE";
        reason_ = out_.reason;
        return out_;
      }
      // A step budget, not a time budget: the timeout is the last resort, this is the one that says
      // "this bar cannot be held on this floor" while there is still a lease to stop on.
      if (pulseSteps_ >= p_.pulseMaxSteps) {
        done_ = true;
        mode_ = Mode::Idle;
        out_.done = true;
        out_.settled = true;
        out_.reason = "TURN_SHORT";
        reason_ = out_.reason;
        return out_;
      }
      pulseSign_ = (err > 0) ? 1 : -1;
      // Rescale from what the last pulse actually did. `stepDeg` is measured along the direction of
      // travel, so a pulse that overshot still reports the angle it covered instead of a number that
      // shrinks as the error changes sign. Aim short of the remainder on purpose: a step that lands
      // exactly on the bar leaves the next decision with nothing to measure.
      if (pulseSteps_ > 0) {
        const float stepDeg = pulseErrBefore_ - err;
        float aim = fabsf(err) - 0.2f;
        if (aim < 0.15f) aim = 0.15f;
        if (aim > p_.pulseAimDeg) aim = p_.pulseAimDeg;
        const float minMs = 5.0f, maxMs = 400.0f;
        if (fabsf(stepDeg) > 0.05f) {
          float scale = aim / fabsf(stepDeg);
          if (scale < 0.35f) scale = 0.35f;
          if (scale > 2.50f) scale = 2.50f;
          pulseMs_ *= scale;
          // Already at the shortest pulse this loop can issue and still overshooting the aim: the
          // pulse is too strong, not too long, so back the amplitude off toward the breakaway.
          if (pulseMs_ <= minMs + 1.0f && fabsf(stepDeg) > 2.0f * aim && pulsePwm_ > 46) pulsePwm_ -= 2;
        } else {
          // Nothing moved: the pulse was too short to break the floor away, so lengthen it hard
          // rather than repeating a command the plant has already refused. If it is already at the
          // ceiling, the amplitude is what is short.
          pulseMs_ *= 1.80f;
          if (pulseMs_ >= maxMs && pulsePwm_ < 92) pulsePwm_ += 3;
        }
        if (pulseMs_ < minMs) pulseMs_ = minMs;
        if (pulseMs_ > maxMs) pulseMs_ = maxMs;
      }
      pulseErrBefore_ = err;
      pulsePhase_ = 2;
      pulseRunMs_ = 0;
    }
    if (pulsePhase_ == 2) {
      if (pulseRunMs_ < pulseMs_) {
        const int diff = pulseSign_ * pulsePwm_;
        out_.left = -diff;
        out_.right = diff;
        pulseRunMs_ += dt * 1000.0f;
        out_.done = false;
        out_.settled = false;
        out_.reason = "PULSING";
        reason_ = out_.reason;
        return out_;
      }
      ++pulseSteps_;
      pulsePhase_ = 1;
      pulseAt_ = now;
      pulseQuietAt_ = now;
      out_.left = out_.right = 0;
      out_.done = false;
      out_.settled = true;
      out_.reason = "PULSE_SETTLE";
      reason_ = out_.reason;
      return out_;
    }
    // Arrival is a latch, not a threshold, and it is tested against where the car will stop rather
    // than where it is: `err` closes at `rateDps`, so a chassis still turning at 1 dps ends up
    // turnStopTime*rate further along once friction is done with it, and testing the present
    // position let it coast straight out of a band it had just entered.
    //
    // Latching matters more than the prediction. If the band is re-tested every step, the predicted
    // stop walks back out of it as the rate decays: the loop cuts the drive, decides it has not
    // arrived after all, drives, cuts again. On the bench that was a 20 deg turn which covered its
    // angle in two seconds and then twitched around the target for 15 s until its lease expired -
    // clearly visible to the operator, and not visible at all in the arrival numbers. So: cut once,
    // stay cut until the car has stopped, then read the result.
    if (settling_) {
      out_.left = out_.right = 0;
      out_.done = false;
      out_.settled = true;
      out_.reason = "SETTLING";
      reason_ = out_.reason;
      if (uint32_t(now - settledAt_) < p_.settleMs) return out_;
      // Stopped. Accept what is inside the bar; a miss gets exactly one more attempt and is then
      // reported as a miss rather than hunted. Bounded retries are the difference between "this bar
      // is ambitious" and "this turn never ends".
      const bool inside = fabsf(err) <= p_.toleranceDeg;
      if (inside || retries_ >= 2) {
        done_ = true;
        mode_ = Mode::Idle;
        out_.done = true;
        out_.settled = true;
        out_.reason = inside ? "TURN_DONE" : "TURN_SHORT";
        reason_ = out_.reason;
        return out_;
      }
      ++retries_;
      settling_ = false;
    }

    // The cut point, aimed inside the bar rather than at it: a threshold arrival stops where it first
    // satisfies itself, so a 0.4 deg bar lands at 0.4 deg every time by construction, and "within
    // 0.4" ends up describing a machine that is always 0.4 out. How far inside is not free either -
    // a window narrower than the plant can repeat is a limit cycle, not a tighter turn.
    const float aimDeg = 0.60f * p_.toleranceDeg;
    const float predictedErr = err - rateDps * p_.turnStopTime;
    if (fabsf(predictedErr) <= aimDeg) {
      settling_ = true;
      settledAt_ = now;
      out_.left = out_.right = 0;
      out_.done = false;
      out_.settled = true;
      out_.reason = "SETTLING";
      reason_ = out_.reason;
      return out_;
    }

    // Outer stage: rate command from the remaining angle, shaped by the braking profile so the last
    // few degrees are approached slowly instead of at maxRateDps.
    float rateCmd = p_.kpAngle * err;
    const float brake = sqrtf(2.0f * p_.approachDps2 * absErr);
    if (rateCmd > brake) rateCmd = brake;
    if (rateCmd < -brake) rateCmd = -brake;
    if (rateCmd > p_.maxRateDps) rateCmd = p_.maxRateDps;
    if (rateCmd < -p_.maxRateDps) rateCmd = -p_.maxRateDps;
    // Only outside the approach band. Inside it a floor turns the last degrees into a bang-bang
    // loop, and the car rocks across the target instead of settling on it.
    if (absErr > p_.minRateBandDeg) {
      if (rateCmd > 0 && rateCmd < p_.minRateDps) rateCmd = p_.minRateDps;
      if (rateCmd < 0 && rateCmd > -p_.minRateDps) rateCmd = -p_.minRateDps;
    }

    // Inner stage: inverse-plant feed-forward plus proportional trim on the measured rate.
    const float rateErr = rateCmd - rateDps;
    float candidate = integral_ + p_.kiRate * rateErr * dt;
    // Cruise trim must not cancel skid breakaway in the approach. A negative cruise integral
    // otherwise leaves a large turn stalled just outside tolerance until its goal deadline.
    if (absErr <= p_.minRateBandDeg && candidate * rateCmd < 0) candidate = 0;
    if (candidate > p_.maxDiffPwm) candidate = p_.maxDiffPwm;
    if (candidate < -p_.maxDiffPwm) candidate = -p_.maxDiffPwm;
    float diff = feedForward(rateCmd) + p_.kpRate * rateErr + candidate;
    // A command the braking rule is about to discard is saturated too, and has to be treated as such.
    // Without this the integral keeps accumulating while the output is pinned at zero, and the loop
    // arrives at the target carrying a large negative offset. The differential then lands back on the
    // breakaway point: the chassis crept the last six degrees at 0.4 dps and a 90 deg turn never ended.
    const bool saturated = (diff > p_.maxDiffPwm) || (diff < -p_.maxDiffPwm)
        || (rateCmd >= 0 && diff < 0) || (rateCmd <= 0 && diff > 0);
    if (!saturated || (diff > 0) != (rateErr > 0)) integral_ = candidate;
    diff = feedForward(rateCmd) + p_.kpRate * rateErr + integral_;
    if (diff > p_.maxDiffPwm) diff = p_.maxDiffPwm;
    if (diff < -p_.maxDiffPwm) diff = -p_.maxDiffPwm;
    // Braking must not reverse the drivetrain: when the car is spinning faster than asked, drop the
    // drive to zero and let friction stop it rather than driving the other way.
    if (rateCmd >= 0 && diff < 0) diff = 0;
    if (rateCmd <= 0 && diff > 0) diff = 0;

    out_.left = -int(lroundf(diff));
    out_.right = int(lroundf(diff));
    out_.done = false;
    out_.settled = false;
    out_.reason = "TURNING";
    reason_ = out_.reason;
    return out_;
  }

  Parameters p_{};
  Mode mode_ = Mode::Idle;
  Command out_{};
  const char* reason_ = "IDLE";
  float startHeading_ = 0, targetHeading_ = 0, lastErr_ = 0;
  float integral_ = 0;
  float holdIntegral_ = 0;
  int basePwm_ = 0;
  int8_t runDir_ = 1;
  int32_t targetCounts_ = 0, travel_ = 0, overshoot_ = 0, lastTravel_ = 0;
  // Arc geometry. A zero radius is a straight run, so there is one Run mode rather than two.
  float arcRadiusMm_ = 0, countsPerMm_ = 0;
  int8_t arcSign_ = 1;
  float arcSweepDeg_ = 0;
  bool continuousExit_ = false;
  float continuousExitCps_ = 0.0f;
  int32_t overflowCounts_ = 0;
  uint32_t contactStallMs_ = 0;
  uint32_t contactDeflectMs_ = 0;
  // Learned coast, as a scale on the tau prediction. 1.0 is "the model was right"; the 2026-10-28
  // runs converged this below 1.0 because the shipped tau over-predicted on this floor.
  // Straight-run seeds are direction-specific because measured cut-to-stop response differs by
  // travel direction on the current floor. These are seeds, not universal calibration: forward
  // starts at 1.00 and reverse at 1.25 from the current 31 mm bench observations. Each direction
  // learns independently after its first settled run. ARC owns a persistent per-direction scale,
  // both directions seeded 1.0; these are not per-run values.
  float straightCoastScale_[2] = {1.0f, 1.25f};
  float arcCoastScale_[2] = {1.0f, 1.0f};
  int32_t cutProgress_ = -1, cutPredicted_ = 0;
  float runSpeed_ = 0;
  // The profile's running PWM command as a magnitude. Held across steps because it is integrated,
  // not computed from the geometry each time: the whole point is that it chases measured speed.
  float profilePwm_ = 0;
  float profileTargetCps_ = 0;
  float profileIntegral_ = 0;
  bool profileSeeded_ = false;
  bool profileSpeedActive_ = false;
  float cutSpeed_ = 0;         // fast filter, for the cut prediction only
  uint32_t brakeUntil_ = 0;
  uint32_t began_ = 0, settledAt_ = 0, elapsed_ = 0, lastDtMs_ = 0, slowSteps_ = 0;
  float peakErrDeg_ = 0;
  int8_t turnSign_ = 0;
  float turnRemaining_ = 0, turnLastHeading_ = 0;
  // 0 = continuous control, 1 = coasting to a stop before the next measurement, 2 = firing a pulse.
  uint8_t pulsePhase_ = 0;
  uint8_t pulseSteps_ = 0;
  int8_t pulseSign_ = 0;
  uint32_t pulseAt_ = 0;
  uint32_t pulseQuietAt_ = 0;
  float pulseRunMs_ = 0;
  float pulseMs_ = 0;          // width of the next pulse, rescaled by what the last one achieved
  float pulseErrBefore_ = 0;   // error at the moment the last pulse started
  int pulsePwm_ = 0;           // amplitude of the next pulse, steered toward the real breakaway
  bool settling_ = false;
  bool done_ = false;
  // How many times arrival has been abandoned and re-attempted. Capped at one: the point is to
  // distinguish a plant that needs a second go from a bar it cannot hold at all, not to grind the
  // car back and forth until the watchdog fires.
  uint8_t retries_ = 0;
};

}  // namespace yawctl

