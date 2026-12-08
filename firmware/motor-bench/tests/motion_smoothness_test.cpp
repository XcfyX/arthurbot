#include "../motor_bench/Config.h"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <initializer_list>

using namespace yawctl;

// SOFTWARE_SIM only. These parameters are bounded plant-model values, not device evidence.
struct Plant {
  float heading=0, yawRate=0, counts=0, speed=0;
  float yawTau=.09f, forwardTau=.08f, coastTau=.08f;
  float forwardDeadzone=8.0f, forwardGain=160.0f;
  float yawGain=3.78f, yawDeadzone=55.2f;

  void step(float diff,float mean,float dt) {
    const float yawEff=fabsf(diff)>yawDeadzone
      ? (diff>0?1.0f:-1.0f)*(fabsf(diff)-yawDeadzone) : 0.0f;
    yawRate+=(yawGain*yawEff-yawRate)*dt/(yawTau+dt);
    heading=wrapDeg(heading+yawRate*dt);
    const float drive=mean>forwardDeadzone?mean-forwardDeadzone:
                      mean<-forwardDeadzone?mean+forwardDeadzone:0.0f;
    const float tau=fabsf(drive)>0.0f ? forwardTau : coastTau;
    speed+=(drive-speed)*dt/(tau+dt);
    counts+=forwardGain*speed*dt;
  }
};

struct TurnResult {
  bool done=false;
  const char* reason="";
  float error=999, finalRate=999;
  int transitions=0;
};

struct RunResult {
  bool done=false;
  const char* reason="";
  float residualCounts=0, finalSpeed=999;
  int transitions=0;
  bool wrongDirection=false, sawAcceleration=false, sawDeceleration=false;
};

static float appliedDiff(const Command& c) { return .5f*float(c.right-c.left); }
static float appliedMean(const Command& c) { return .5f*float(c.left+c.right); }
static bool reasonIs(const char* actual,const char* expected) {
  return actual && !strcmp(actual,expected);
}

static TurnResult turnCase(float target,const Parameters& p,Plant plant=Plant{},float initialRate=0) {
  Regulator r; r.configure(p);
  TurnResult out;
  plant.yawRate=initialRate;
  assert(r.beginTurn(plant.heading,target,0));
  bool wasZero=true;
  for(int i=0;i<5000;++i) {
    const Command c=r.step(plant.heading,plant.yawRate,.01f,uint32_t(i*10));
    const bool zero=c.left==0&&c.right==0;
    if(zero!=wasZero) ++out.transitions;
    wasZero=zero;
    if(c.done) {
      out.done=true;
      out.reason=c.reason;
      out.error=wrapDeg(plant.heading-target);
      out.finalRate=plant.yawRate;
      return out;
    }
    plant.step(appliedDiff(c),0,.01f);
  }
  out.reason=r.reason();
  out.error=wrapDeg(plant.heading-target);
  out.finalRate=plant.yawRate;
  return out;
}

static RunResult runCase(int mm,int sign,const Parameters& p,float plantCoastTau) {
  Plant plant;
  plant.coastTau=plantCoastTau;
  Regulator r; r.configure(p);
  RunResult out;
  const int32_t target=sign*int32_t(lroundf(float(mm)*19.7104f));
  assert(r.beginRun(0,0,target,0));
  r.setBasePwm(sign*60);
  bool wasZero=true;
  float previousSpeed=0, peakSpeed=0, previousMean=0, peakMean=0;
  bool hadPeak=false;
  for(int i=0;i<10000;++i) {
    r.setTravel(int32_t(lroundf(plant.counts)));
    const Command c=r.step(plant.heading,plant.yawRate,.01f,uint32_t(i*10));
    const float mean=appliedMean(c);
    const float meanMagnitude=fabsf(mean);
    const bool zero=c.left==0&&c.right==0;
    if(zero!=wasZero) ++out.transitions;
    wasZero=zero;
    if(sign>0 ? (c.left<0||c.right<0) : (c.left>0||c.right>0)) out.wrongDirection=true;
    if(meanMagnitude>peakMean+1.0f) {
      peakMean=meanMagnitude;
      out.sawAcceleration=true;
    }
    if((zero || meanMagnitude<previousMean-1.0f) && previousMean>p.holdDeadbandPwm)
      out.sawDeceleration=true;
    previousMean=meanMagnitude;
    if(c.done) {
      out.done=true;
      out.reason=c.reason;
      out.residualCounts=plant.counts-target;
      out.finalSpeed=fabsf(plant.speed);
      return out;
    }
    plant.step(appliedDiff(c),mean,.01f);
    const float speedNow=fabsf(plant.speed);
    if(speedNow>peakSpeed) {
      peakSpeed=speedNow;
      if(speedNow>100.0f) out.sawAcceleration=true;
    }
    if(zero && hadPeak && speedNow<previousSpeed-1.0f && previousSpeed>p.runSettleSpeedCps)
      out.sawDeceleration=true;
    hadPeak=hadPeak || peakSpeed>0.0f;
    previousSpeed=speedNow;
  }
  out.reason=r.reason();
  out.residualCounts=plant.counts-target;
  out.finalSpeed=fabsf(plant.speed);
  return out;
}

static void requireTurnDone(const TurnResult& r,const Parameters& p) {
  assert(r.done && reasonIs(r.reason,"TURN_DONE"));
  assert(fabsf(r.error)<=p.toleranceDeg);
  assert(r.finalRate<=p.settleRateDps);
  assert(r.transitions<=6);
}

static void requireRunDone(const RunResult& r,const Parameters& p) {
  assert(r.done && reasonIs(r.reason,"RUN_DONE"));
  assert(fabsf(r.residualCounts)<=float(p.runArriveCounts));
  assert(r.finalSpeed<=p.runSettleSpeedCps);
  assert(!r.wrongDirection);
  assert(r.transitions<=8);
}

int main() {
  const Parameters p=yawParameters();
  const float countsPerMm=19.7104f;
  std::printf("motion model: SOFTWARE_SIM bounded plant; tol=%.2fdeg arrive=%dcounts (%.2fmm) stopTime=%.2fs\n",
              double(p.toleranceDeg),int(p.runArriveCounts),double(p.runArriveCounts/countsPerMm),double(p.turnStopTime));

  // Long turns exercise cruise trim and both signs. A carried-in rate checks deceleration.
  for(float target:{90.0f,-90.0f}) {
    const TurnResult r=turnCase(target,p,Plant{},target>0?35.0f:-35.0f);
    std::printf("TURN %+g initialRate=%+.1f done=%d reason=%s error=%+.3f rate=%+.2f transitions=%d\n",
                double(target),double(target>0?35.0f:-35.0f),int(r.done),r.reason,double(r.error),double(r.finalRate),r.transitions);
    requireTurnDone(r,p);
  }
  for(float target:{1.0f,3.0f,5.0f,10.0f}) {
    const TurnResult r=turnCase(target,p);
    std::printf("TURN %+g done=%d reason=%s error=%+.3f transitions=%d\n",
                double(target),int(r.done),r.reason,double(r.error),r.transitions);
    requireTurnDone(r,p);
  }

  for(int mm:{50,300}) for(int sign:{1,-1}) {
    const RunResult r=runCase(mm,sign,p,p.runCoastTau);
    std::printf("MOVE %s%d done=%d reason=%s residual=%+.1fcounts (%+.2fmm) speed=%.1f transitions=%d accel=%d decel=%d\n",
                sign>0?"+":"-",mm,int(r.done),r.reason,double(r.residualCounts),
                double(r.residualCounts/countsPerMm),double(r.finalSpeed),r.transitions,
                int(r.sawAcceleration),int(r.sawDeceleration));
    requireRunDone(r,p);
    if(mm>=300) assert(r.sawAcceleration && r.sawDeceleration);
  }

  // Mismatch is a negative case: controller tau stays production, simulated floor coasts much longer.
  for(float plantTau:{.60f,.80f}) {
    const RunResult r=runCase(300,1,p,plantTau);
    std::printf("MISS_COAST plantTau=%.2f controllerTau=%.2f done=%d reason=%s residual=%+.1fcounts\n",
                double(plantTau),double(p.runCoastTau),int(r.done),r.reason,double(r.residualCounts));
    assert(r.done && reasonIs(r.reason,"RUN_SHORT"));
    assert(fabsf(r.residualCounts)>float(p.runArriveCounts));
  }

  std::puts("motion_smoothness_test PASS");
  return 0;
}
