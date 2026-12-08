#pragma once
#include <stdint.h>
#include <math.h>
#include <limits.h>

// Bounded static retry budget, shared by the encoder-unit and sensor-begin recovery paths.
//
// The contract: a device/unit that failed to (re)initialise is retried at a fixed cadence, but only
// a bounded number of times, and only while the caller says it is safe (no live output). `due()`
// never returns true after the budget is exhausted, so a truly dead part stops consuming cycles;
// a successful retry resets the count, so a flaky part keeps its full allowance. Pure integer
// logic, host-testable, and it never touches a pin itself.
namespace fwretry {
struct Budget {
  uint32_t intervalMs = 0;
  uint8_t maxAttempts = 5;
  uint8_t attempts = 0;
  uint32_t lastAtMs = 0;
  bool anchored = false;
  bool exhausted() const { return attempts >= maxAttempts; }
  // Establish the cadence anchor; set once (at boot, or when a failure is first observed).
  void arm(uint32_t nowMs) { if(!anchored){ lastAtMs = nowMs ? nowMs : 1; anchored = true; } }
  bool due(bool failing, bool allowed, uint32_t nowMs) const {
    if(!failing || !allowed || exhausted()) return false;
    if(!anchored) return true;              // not yet anchored: retry now, then establish cadence
    return uint32_t(nowMs - lastAtMs) >= intervalMs;
  }
  // Call exactly once after an attempt. `ok` clears the failure count; a failure spends one slot.
  void record(bool ok, uint32_t nowMs) {
    lastAtMs = nowMs ? nowMs : 1; anchored = true;
    if(ok) attempts = 0; else if(attempts < 255) ++attempts;
  }
};
}

// Portable algorithm: counts/second throughout; no inferred physical calibration.
namespace wheelspeed {
inline float clamp(float x,float lo,float hi) { return x<lo?lo:(x>hi?hi:x); }
enum class Fault { None, EncoderInvalid, CountJump, Timing, NoResponse, Tracking, Direction };
constexpr bool sampleFresh(uint32_t sampledAt,uint32_t now,uint32_t maxAgeMs) {
  return sampledAt!=0 && uint32_t(now-sampledAt)<=maxAgeMs;
}
// P1: a permanent encoder fault is only latched after the sample stream has been stale for this
// long *continuously*. A one-off late sample (flash/NVS write or a bus/mutex stall of a few tens of
// ms) invalidates the current sample and cuts the output, but must not require a reboot to recover.
// 250 ms is ~50 control ticks; anything shorter is treated as a hiccup, not a dead encoder.
static constexpr uint32_t kEncoderFaultAfterStaleMs = 250;
struct StaleLatch {
  uint32_t sinceMs = 0;
  // Feed once per control tick with the current freshness. Returns true once the stream has been
  // continuously stale for >= kEncoderFaultAfterStaleMs (the "dead encoder" verdict).
  bool update(bool fresh, uint32_t nowMs) {
    if(fresh) { sinceMs = 0; return false; }
    // First stale tick: start the window and never call it dead yet. The early return also keeps a
    // millis()==0 start from underflowing the subtraction into an instant "dead encoder".
    if(!sinceMs) { sinceMs = nowMs ? nowMs : 1; return false; }
    return uint32_t(nowMs - sinceMs) >= kEncoderFaultAfterStaleMs;
  }
  bool stale() const { return sinceMs != 0; }
  uint32_t staleMs(uint32_t nowMs) const { return sinceMs ? uint32_t(nowMs - sinceMs) : 0; }
};
inline const char* reason(Fault f) {
  switch(f) { case Fault::None:return "NONE"; case Fault::EncoderInvalid:return "ENCODER_INVALID";
    case Fault::CountJump:return "COUNT_JUMP"; case Fault::Timing:return "CONTROL_TIMING";
    case Fault::NoResponse:return "NO_RESPONSE"; case Fault::Tracking:return "TRACKING";
    case Fault::Direction:return "WRONG_DIRECTION"; }
  return "UNKNOWN";
}
struct Parameters {
  float kp=.18f,ki=.9f,feedForward=0; // PWM per count/s; defaults are simulation references.
  float maxSpeed=5000, maxCountRate=20000, acceleration=2000, deceleration=3000;
  float filterSeconds=.08f, deadband=2, trackingError=600,trackingFraction=.5f;
  int pwmLimit=200, minimumPwm=0, responsePwm=35;
  uint32_t noResponseMs=600, trackingMs=2000;
  unsigned cpr=0; float diameterM=0;
  bool valid() const {
    return isfinite(kp)&&kp>=0&&isfinite(ki)&&ki>=0&&isfinite(feedForward)&&feedForward>=0&&isfinite(maxSpeed)&&maxSpeed>0&&
      isfinite(maxCountRate)&&maxCountRate>=maxSpeed&&isfinite(acceleration)&&acceleration>0&&
      isfinite(deceleration)&&deceleration>0&&isfinite(filterSeconds)&&filterSeconds>=0&&
      isfinite(deadband)&&deadband>=0&&isfinite(trackingError)&&trackingError>0&&
      isfinite(trackingFraction)&&trackingFraction>=0&&trackingFraction<=1&&
      pwmLimit>0&&pwmLimit<=255&&minimumPwm>=0&&minimumPwm<=pwmLimit&&
      responsePwm>0&&responsePwm<=pwmLimit&&noResponseMs>0&&trackingMs>0&&
      isfinite(diameterM)&&diameterM>=0;
  }
};
struct Wheel {
  Parameters config;
  int32_t count=0;
  float rawRate=0, measured=0, requested=0,target=0,error=0,integral=0;
  int pwm=0; bool healthy=false, initialized=false;
  // Set by Chassis::setDisabledMask(). A disabled wheel is held at zero, never sampled and never
  // allowed to fault the chassis; see DegradedMode.h for the mask grammar.
  bool disabled=false;
  Fault fault=Fault::None;
  uint32_t at=0, quietMs=0, badTrackingMs=0, wrongDirectionMs=0;
  void resetControl() { requested=target=error=integral=0; pwm=0;quietMs=badTrackingMs=wrongDirectionMs=0; }
  void fail(Fault f) { fault=f; healthy=false; resetControl(); }
  bool sample(int32_t next,bool valid,uint32_t now) {
    if(fault!=Fault::None) return false;
    if(!valid || !config.valid()) { fail(Fault::EncoderInvalid);return false; }
    if(!initialized) {count=next;at=now;initialized=true;healthy=true;return true;}
    uint32_t ms=now-at;
    if(!ms) return healthy;
    if(ms>100) {fail(Fault::Timing);return false;}
    // Unsigned modular subtraction, then explicit signed widening: no signed overflow.
    uint32_t bits=uint32_t(next)-uint32_t(count);
    int64_t delta=bits<=uint32_t(INT32_MAX)?int64_t(bits):int64_t(bits)-int64_t(4294967296ULL);
    count=next;at=now;
    rawRate=float(delta)*1000.f/float(ms);
    if(fabsf(rawRate)>config.maxCountRate) {fail(Fault::CountJump);return false;}
    float dt=float(ms)/1000.f;
    measured+=(rawRate-measured)*(config.filterSeconds==0?1:dt/(config.filterSeconds+dt));
    healthy=true;
    // No pulse monitoring uses raw delta, so filter tails cannot conceal a disconnect.
    if(pwm && absPwm()>=config.responsePwm && fabsf(target)>config.deadband) {
      quietMs=delta==0?quietMs+ms:0;
      if(quietMs>=config.noResponseMs) {fail(Fault::NoResponse);return false;}
    } else quietMs=0;
    return true;
  }
  int absPwm() const {return pwm<0?-pwm:pwm;}
  void step(float dt) {
    if(!isfinite(dt)||dt<=0||dt>.1f) {fail(Fault::Timing);return;}
    if(!healthy||fault!=Fault::None) {resetControl();return;}
    // Ramp through zero; do not integrate braking effort into reverse drive.
    float destination=requested;
    bool reversing=target*requested<0;
    if(reversing) destination=0;
    float rate=(reversing||fabsf(destination)<fabsf(target))?config.deceleration:config.acceleration;
    float old=target;
    target+=clamp(destination-target,-rate*dt,rate*dt);
    if(reversing || old==0) wrongDirectionMs=0;
    if(old*target<0 || (old!=0&&target==0)) {integral=0;pwm=0;quietMs=badTrackingMs=0;}
    if(fabsf(target)<=config.deadband) {pwm=0;integral=error=0;badTrackingMs=quietMs=0;return;}
    error=target-measured;
    // Allow coast through reversal; persistent opposing pulses during driven motion fault.
    wrongDirectionMs=!reversing && pwm!=0 && target*measured<0 && fabsf(measured)>config.deadband
      ?wrongDirectionMs+uint32_t(lroundf(dt*1000)):0;
    if(wrongDirectionMs>=config.noResponseMs) {fail(Fault::Direction);return;}
    float candidate=clamp(integral+config.ki*error*dt,-float(config.pwmLimit),float(config.pwmLimit));
    float feed=config.feedForward*target;
    float trial=feed+config.kp*error+candidate;
    // Conditional integration + bounded integral, including direction-only coast constraint.
    float lo=target>0?0:-float(config.pwmLimit), hi=target>0?float(config.pwmLimit):0;
    if((trial>=lo&&trial<=hi)||(trial>hi&&error<0)||(trial<lo&&error>0)) integral=candidate;
    float output=clamp(feed+config.kp*error+integral,lo,hi);
    // Break static friction only while stopped; never impose the startup floor on running speed.
    if(fabsf(measured)<=config.deadband && fabsf(rawRate)<=config.deadband && fabsf(output)<config.minimumPwm)
      output=target>0?float(config.minimumPwm):-float(config.minimumPwm);
    pwm=int(lroundf(output));
    float threshold=config.trackingFraction>0
      ?fmaxf(config.deadband*2,fminf(config.trackingError,fabsf(target)*config.trackingFraction)):config.trackingError;
    badTrackingMs=fabsf(error)>threshold?badTrackingMs+uint32_t(lroundf(dt*1000)):0;
    if(badTrackingMs>=config.trackingMs) fail(Fault::Tracking);
  }
  bool rpm(float& value) const {if(!config.cpr||!healthy)return false;value=measured*60/config.cpr;return true;}
};
// Relative encoder goals only. These limits are software bounds, not measured motion tuning.
enum class GoalState { Idle, Running, Settling, Completed, Cancelled, Fault };
inline const char* goalStateName(GoalState state) {
  switch(state) {case GoalState::Idle:return "IDLE";case GoalState::Running:return "RUNNING";
    case GoalState::Settling:return "SETTLING";case GoalState::Completed:return "COMPLETED";
    case GoalState::Cancelled:return "CANCELLED";case GoalState::Fault:return "FAULT";}
  return "UNKNOWN";
}
struct CountGoal {
  static constexpr int32_t maxDelta=20000, maxCps=2000, tolerance=4, overshoot=20;
  static constexpr uint32_t maxDurationMs=30000, settleMs=100;
  GoalState state=GoalState::Idle;
  const char* reason="NONE";
  int32_t session=0,epoch=0,seq=0,start[4]{},delta[4]{},progress[4]{};
  int speed=0;uint32_t began=0,settledAt=0,skewMs=0,quietMs[4]{};
  bool live() const {return state==GoalState::Running || state==GoalState::Settling;}
  void cancel() {if(live()){state=GoalState::Cancelled;reason="REVOKED";}}
  void fail(const char* why) {state=GoalState::Fault;reason=why;}
  static bool valid(const int32_t values[4],int cps) {
    bool any=false;
    if(cps<25 || cps>maxCps)return false;
    for(int i=0;i<4;++i) {
      if(values[i]<-maxDelta || values[i]>maxDelta)return false;
      if(values[i] && values[i]>-2*tolerance && values[i]<2*tolerance)return false;
      any=any || values[i]!=0;
    }
    return any;
  }
  bool begin(const int32_t values[4],int cps,Wheel (&w)[4],uint32_t now,int32_t sid,int32_t ep,int32_t command) {
    int32_t wanted[4];bool any=false,all=true;
    for(int i=0;i<4;++i) {
      wanted[i]=w[i].disabled?0:values[i]; // a disabled wheel is never asked to travel
      if(!w[i].disabled) all=false;
      if(wanted[i]) any=true;
    }
    if(live() || state==GoalState::Fault || all || !any || !valid(wanted,cps))return false;
    *this=CountGoal{};state=GoalState::Running;reason="ACCEPTED";
    speed=cps;began=now;session=sid;epoch=ep;seq=command;
    for(int i=0;i<4;++i){start[i]=w[i].count;delta[i]=wanted[i];}
    return true;
  }
  bool update(Wheel (&w)[4],uint32_t now,uint32_t elapsed) {
    if(!live())return state!=GoalState::Fault;
    if(uint32_t(now-began)>=maxDurationMs){fail("TARGET_TIMEOUT");return false;}
    int32_t longest=0;for(int32_t d:delta)if(abs(d)>longest)longest=abs(d);
    bool arrived=true,rest=true;float low=1,high=0;
    for(int i=0;i<4;++i) {
      // A disabled wheel is not part of arrival, rest, skew, quiet or overrun: it was never asked to
      // move, so its counts must not be able to fail the goal for the wheels that were.
      if(w[i].disabled)continue;
      const uint32_t bits=uint32_t(w[i].count)-uint32_t(start[i]);
      const int64_t diff=bits<=uint32_t(INT32_MAX)?int64_t(bits):int64_t(bits)-4294967296LL;
      if(diff<-maxDelta-overshoot || diff>maxDelta+overshoot){fail("TARGET_OVERRUN");return false;}
      int32_t old=progress[i];progress[i]=int32_t(diff);
      const int sign=delta[i]<0?-1:1;
      int32_t remaining=abs(delta[i])-sign*progress[i];
      if(delta[i]==0) {
        if(abs(progress[i])>tolerance){fail("TARGET_DRIFT");return false;}
      } else {
        if(sign*progress[i]<-tolerance){fail("WRONG_DIRECTION");return false;}
        if(remaining<-overshoot){fail("TARGET_OVERSHOOT");return false;}
        float fraction=float(sign*progress[i])/float(abs(delta[i]));
        low=fminf(low,fraction);high=fmaxf(high,fraction);
      }
      bool atTarget=abs(remaining)<=tolerance;
      if(!atTarget)arrived=false;
      rest=rest && fabsf(w[i].rawRate)<=10 && fabsf(w[i].measured)<=10;
      quietMs[i]=delta[i] && !atTarget && old==progress[i]?quietMs[i]+elapsed:0;
      if(quietMs[i]>=750){fail("NO_RESPONSE");return false;}
      if(atTarget || remaining<0 || state==GoalState::Settling)w[i].resetControl();
      else {
        // Scale by individual travel, then brake with each wheel's existing deceleration limit.
        // Drop cruise integral near the goal; otherwise its residual drive can defeat settling.
        if(remaining<=fmaxf(20.f,float(speed)*.25f))w[i].integral=0;
        float limit=float(speed)*float(abs(delta[i]))/float(longest);
        w[i].requested=sign*fminf(limit,fminf(2.f*float(remaining),sqrtf(2*w[i].config.deceleration*float(remaining))));
      }
    }
    // Normalized progress compares independently-sized wheel goals, including in-place turns.
    skewMs=uint32_t(now-began)>300 && high-low>.25f?skewMs+elapsed:0;
    if(skewMs>=150){fail("TARGET_SKEW");return false;}
    if(arrived) {
      state=GoalState::Settling;reason="SETTLING";
      for(auto& wheel:w)wheel.resetControl();
      if(!rest)settledAt=0;
      else if(!settledAt)settledAt=now;
      else if(uint32_t(now-settledAt)>=settleMs){state=GoalState::Completed;reason="ENCODER_SETTLED";}
    } else if(state==GoalState::Settling) {fail("TARGET_SETTLE_DRIFT");return false;}
    return true;
  }
};
class Chassis {
public:
  Wheel wheel[4]; CountGoal goal; bool active=false; uint32_t at=0, timingGapMs=0; bool started=false;
  // Bit i set <=> wheel i is disabled. Mirrored into Wheel::disabled by setDisabledMask(), which is
  // the only supported way to change it: the per-wheel flag is what every loop actually reads.
  unsigned disabledMask=0;
  void setDisabledMask(unsigned mask) {
    disabledMask=mask&15u;
    for(int i=0;i<4;++i)wheel[i].disabled=((disabledMask>>i)&1u)!=0u;
  }
  bool wheelDisabled(int index) const {return index>=0&&index<4&&((disabledMask>>index)&1u)!=0u;}
  void stop() { goal.cancel(); active=false; for(auto& w:wheel) w.resetControl(); }
  bool reject() {stop();return false;}
  bool targets(float left,float right) {
    const float values[4]={left,left,right,right};return targets4(values);
  }
  bool singleTarget(int index,float value) {
    if(index<0||index>=4)return reject();
    // A single-wheel speed test names a wheel that is out of service; refuse it outright rather than
    // command it to zero and report success.
    if(wheel[index].disabled)return reject();
    float values[4]{};values[index]=value;return targets4(values);
  }
  bool targets4(const float values[4]) {
    for(int i=0;i<4;++i) {
      // A disabled wheel must be commanded exactly zero; anything else means the caller still
      // believes it is driving that wheel, which is a bug in the frame, not a number to clamp.
      if(wheel[i].disabled) {if(values[i]!=0)return reject();continue;}
      if(!isfinite(values[i])||!wheel[i].healthy||!wheel[i].config.valid()||wheel[i].fault!=Fault::None||
        fabsf(values[i])>wheel[i].config.maxSpeed)return reject();
    }
    for(int i=0;i<4;++i)wheel[i].requested=wheel[i].disabled?0:values[i];
    active=true;return true;
  }
  bool countTargets(const int32_t values[4],int cps,uint32_t now,int32_t sid,int32_t epoch,int32_t seq,const int32_t origin[4]=nullptr) {
    for(int i=0;i<4;++i) {
      const auto& w=wheel[i];
      if(w.disabled)continue; // a disabled wheel is not expected to be healthy or still
      if(!w.healthy || w.fault!=Fault::None || !w.config.valid() || cps>w.config.maxSpeed || fabsf(w.rawRate)>10 || fabsf(w.measured)>10)return false;
    }
    if(!goal.begin(values,cps,wheel,now,sid,epoch,seq))return false;
    if(origin)for(int i=0;i<4;++i)goal.start[i]=origin[i];
    active=true;return true;
  }
  // Future IMU correction enters as a bounded semantic angular-rate correction.
  bool twist(float linearMps,float angularRadps,float trackM,float headingCorrection=0) {
    if(!isfinite(linearMps)||!isfinite(angularRadps)||!isfinite(trackM)||trackM<=0||
      !isfinite(headingCorrection)||fabsf(headingCorrection)>1)return reject();
    float targets[4];
    for(int i=0;i<4;++i) {
      // A disabled wheel neither contributes to nor vetoes the twist: it is simply not driven.
      if(wheel[i].disabled) {targets[i]=0;continue;}
      const auto& c=wheel[i].config;
      if(!c.cpr||c.diameterM<=0||!c.valid()||!wheel[i].healthy||wheel[i].fault!=Fault::None)return reject();
      float speed=linearMps+(i<2?-1:1)*(angularRadps+headingCorrection)*trackM*.5f;
      targets[i]=speed*float(c.cpr)/(3.14159265358979323846f*c.diameterM);
      if(!isfinite(targets[i])||fabsf(targets[i])>c.maxSpeed)return reject();
    }
    for(int i=0;i<4;++i)wheel[i].requested=wheel[i].disabled?0:targets[i];
    active=true;return true;
  }
  bool tick(const int32_t counts[4],const bool valid[4],uint32_t now) {
    // A disabled wheel is forced to zero on every tick, including the early-return paths below.
    for(int i=0;i<4;++i) if(wheel[i].disabled){wheel[i].pwm=0;wheel[i].requested=0;}
    bool inputsOk=true;
    // Faults must revoke output even between scheduled control steps.
    for(int i=0;i<4;++i) {
      auto& w=wheel[i];
      if(w.disabled)continue; // out of service: neither its encoder nor its fault latch is evidence
      if(w.fault!=Fault::None)inputsOk=false;
      else if(!valid[i]||!w.config.valid()) {w.fail(Fault::EncoderInvalid);inputsOk=false;}
    }
    if(!inputsOk) {if(goal.live())goal.fail("ENCODER_INVALID");stop();return false;}
    if(started && uint32_t(now-at)<25)return true;
    uint32_t elapsed=started?now-at:25;at=now;started=true;
    if(elapsed>100)timingGapMs=elapsed; // Preserve the original latched gap; STOP never clears it.
    bool ok=elapsed<=100;
    for(int i=0;i<4;++i) {if(wheel[i].disabled)continue;if(!wheel[i].sample(counts[i],valid[i],now))ok=false;}
    if(!ok) {if(goal.live())goal.fail(elapsed>100?"CONTROL_TIMING":"ENCODER_FAULT");if(elapsed>100)for(auto& w:wheel)if(!w.disabled)w.fail(Fault::Timing);stop();return false;}
    if(active && goal.live()) {
      if(!goal.update(wheel,now,elapsed)){stop();return false;}
      if(goal.state==GoalState::Completed){stop();return true;}
    }
    if(active)for(auto& w:wheel) {if(w.disabled)continue;w.step(float(elapsed)/1000);if(w.fault!=Fault::None)ok=false;}
    // Re-assert zero after step(): a disabled wheel must never leave an output behind.
    for(int i=0;i<4;++i) if(wheel[i].disabled){wheel[i].pwm=0;wheel[i].requested=0;}
    if(!ok){if(goal.live())goal.fail("SPEED_FAULT");stop();}
    return ok;
  }
};
}
