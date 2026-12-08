#include "../motor_bench/Config.h"
#include "../motor_bench/Safety.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
using namespace wheelspeed;
static void freshnessTests() {
  assert(sampleFresh(100,150,50));
  assert(!sampleFresh(100,151,50));
  assert(!sampleFresh(0,1,50));
  assert(sampleFresh(UINT32_MAX-3,5,10));
}
struct Simulation {
  Chassis c;double position[4]{};float velocity[4]{},gain[4]={5,5,5,5};
  uint32_t now=0;int32_t counts[4]{};bool valid[4]={true,true,true,true};
  Simulation() {assert(c.tick(counts,valid,now));}
  void step() {
    now+=25;
    for(int i=0;i<4;++i) {velocity[i]+=(gain[i]*c.wheel[i].pwm-velocity[i])*.125f;
      position[i]+=double(velocity[i])*.025;counts[i]=int32_t(llround(position[i]));}
    assert(c.tick(counts,valid,now));
    for(const auto& w:c.wheel)assert(isfinite(w.integral)&&isfinite(w.measured)&&w.absPwm()<=200);
  }
  void run(int n) {for(int j=0;j<n;++j)step();}
  void close(float value,float tolerance=12) {for(const auto& w:c.wheel)assert(fabsf(w.measured-value)<tolerance);}
};
static Simulation* sim=nullptr;
static bool raw(int,int,int) {sim->c.stop();return true;}
static bool speed(int l,int r,int wheel) {return wheel>=0?sim->c.singleTarget(wheel,float(l)):sim->c.targets(float(l),float(r));}
static motorbench::Reply request(motorbench::Controller& c,const char* text,uint32_t now=0,bool wifi=false) {
  char buffer[129];strcpy(buffer,text);return wifi?c.executeWifi(buffer,now):c.execute(buffer,now);
}
static void faultTests() {
  Simulation early;assert(early.c.targets(400,400));early.run(4);
  early.valid[1]=false;
  assert(!early.c.tick(early.counts,early.valid,early.now+1));
  assert(early.c.wheel[1].fault==Fault::EncoderInvalid&&!early.c.active);
  for(auto& w:early.c.wheel)assert(w.pwm==0&&w.integral==0&&w.requested==0);
  early.valid[1]=true;assert(!early.c.tick(early.counts,early.valid,early.now+2));
  Simulation config;assert(config.c.targets(400,400));config.run(4);
  config.c.wheel[2].config.kp=NAN;
  assert(!config.c.tick(config.counts,config.valid,config.now+1)&&!config.c.active);
  Simulation regular;assert(regular.c.targets(400,400));regular.run(4);
  auto previous=regular.c.wheel[0].pwm;
  assert(regular.c.tick(regular.counts,regular.valid,regular.now+1));
  assert(regular.c.wheel[0].pwm==previous&&regular.c.at==regular.now);
  Simulation s;assert(s.c.targets(400,400));s.run(100);
  s.valid[2]=false;s.now+=25;assert(!s.c.tick(s.counts,s.valid,s.now));
  assert(s.c.wheel[2].fault==Fault::EncoderInvalid);for(auto& w:s.c.wheel)assert(w.pwm==0&&w.requested==0);
  assert(!s.c.targets(400,400)); // Fault survives stop/renewal.
  Simulation jump;jump.now+=25;jump.counts[0]=100000;assert(!jump.c.tick(jump.counts,jump.valid,jump.now));
  assert(jump.c.wheel[0].fault==Fault::CountJump);
  Simulation timing;timing.now+=101;assert(!timing.c.tick(timing.counts,timing.valid,timing.now));
  assert(timing.c.timingGapMs==101&&timing.c.at==101);timing.c.stop();
  assert(!timing.c.tick(timing.counts,timing.valid,500)&&timing.c.timingGapMs==101);
  for(const auto& w:timing.c.wheel)assert(w.fault==Fault::Timing&&w.pwm==0);
  Simulation direction;assert(direction.c.targets(100,100));bool directionOk=true;
  for(int n=0;n<100&&directionOk;++n) {
    direction.now+=25;direction.counts[0]-=2;
    directionOk=direction.c.tick(direction.counts,direction.valid,direction.now);
  }
  assert(!directionOk&&direction.c.wheel[0].fault==Fault::Direction);
  Simulation wire;assert(wire.c.targets(400,400));
  for(int n=0;n<100&&wire.c.active;++n){wire.now+=25;wire.c.tick(wire.counts,wire.valid,wire.now);}
  assert(wire.c.wheel[0].fault==Fault::NoResponse&&!wire.c.active);
  Simulation track;track.gain[0]=.8f;track.c.wheel[0].config.trackingError=100;
  assert(track.c.targets(500,500));
  bool ok=true;for(int n=0;n<200&&ok;++n) {
    track.now+=25;for(int i=0;i<4;++i){track.position[i]+=(i==0?30:500)*.025;track.counts[i]=int32_t(track.position[i]);}
    ok=track.c.tick(track.counts,track.valid,track.now);
  }
  assert(!ok&&track.c.wheel[0].fault==Fault::Tracking);
  Wheel wrap;wrap.config.filterSeconds=0;
  assert(wrap.sample(INT32_MAX-3,true,0xfffffff0u));assert(wrap.sample(INT32_MIN+6,true,9));
  assert(fabsf(wrap.rawRate-400)<.01f); // Ten counts, 25ms, both counters wrap.
  assert(wrap.sample(INT32_MAX-3,true,34));assert(fabsf(wrap.rawRate+400)<.01f);
  float rpm;assert(!wrap.rpm(rpm));wrap.config.cpr=100;assert(wrap.rpm(rpm)&&rpm==-240);
}
static void protocols() {
  Simulation s;sim=&s;motorbench::Controller c(raw,true,200);c.speedInterface(speed);
  assert(request(c,"M1 4 1 1 HELLO").ok);
  assert(request(c,"M1 4 1 2 SPEED 400 300 250").ok&&c.speedMode());s.run(4);
  assert(s.c.wheel[0].requested==400&&s.c.wheel[3].requested==300);
  assert(!request(c,"M1 4 1 2 SPEED -400 -400 250").ok&&s.c.wheel[0].requested==400);
  assert(request(c,"M1 4 1 3 SPEEDSTATUS",249).ok);c.tick(250);
  for(auto& w:s.c.wheel)assert(w.pwm==0&&w.integral==0&&w.requested==0);
  assert(!request(c,"M1 4 1 4 SPEED 400 400 250",251).ok);
  assert(request(c,"M1 4 2 5 STOP",251).ok);
  assert(request(c,"M1 4 2 6 SPEED 400 400 250",251).ok);
  assert(request(c,"M1 4 2 7 DRIVE 30 30 250",252).ok&&!c.speedMode()&&!s.c.active);
  assert(request(c,"M1 4 2 8 SPEED 400 400 250",253).ok);
  assert(request(c,"M1 99 1 1 STOP",254).ok&&!s.c.active);
  assert(!request(c,"M1 4 2 9 SPEED 400 400 250",255).ok);
  motorbench::Controller w(raw,true,200);w.speedInterface(speed);
  assert(request(w,"W1 8 1 1 HELLO",0,true).ok);assert(request(w,"W1 8 1 2 ARM",0,true).ok);
  assert(request(w,"W1 8 1 3 SPEED 300 -300 250 200",0,true).ok);
  assert(!request(w,"M1 20 1 1 HELLO").ok&&s.c.active&&w.speedMode()); // A reconnect cannot steal a live speed owner.
  w.release();assert(!s.c.active&&!w.speedMode());
  w.releaseWifi();assert(!s.c.active);
  assert(request(w,"W1 9 1 1 HELLO",0,true).ok&&!s.c.active);
  assert(request(w,"W1 9 1 2 ARM",0,true).ok);
  assert(!request(w,"W1 9 1 3 SPEED 300 300 250 200",201,true).ok&&!s.c.active);
  motorbench::Controller unavailable(raw,true);assert(request(unavailable,"M1 22 1 1 HELLO").ok);
  assert(!request(unavailable,"M1 22 1 2 SPEED 100 100 250").ok&&!s.c.active);
  motorbench::Controller neutral(raw,true,200);neutral.speedInterface(speed);
  assert(request(neutral,"M1 23 1 1 HELLO").ok);
  assert(request(neutral,"M1 23 1 2 SPEED 300 300 250",0xfffffff0u).ok);
  assert(request(neutral,"M1 23 1 3 SPEED 0 0 250",0xfffffff0u).ok);
  neutral.tick(0xe9);assert(neutral.speedMode());neutral.tick(0xea);assert(!neutral.speedMode()&&!s.c.active);
  motorbench::Controller faulty(raw,true,200);faulty.speedInterface(speed);
  assert(request(faulty,"M1 24 1 1 HELLO").ok);assert(request(faulty,"M1 24 1 2 SPEED 300 300 250").ok);
  faulty.fault();assert(!s.c.active);assert(!request(faulty,"M1 25 1 1 HELLO").ok);
  assert(!request(faulty,"M1 25 1 2 SPEED 300 300 250").ok);
  puts("PASS protocol: shared owner/lease, STOP, mode switch, replay, reconnect, expiry, unavailable");
}
static void thresholdTests();
int main() {
  freshnessTests();
  for(int i=0;i<4;++i) {
    auto p=speedParameters(i);assert(p.valid()&&p.cpr==ENCODERS[i].cpr&&p.cpr>0&&p.diameterM==WHEEL_DIAMETER_M[i]&&p.pwmLimit==200&&p.minimumPwm==80);
    assert(p.kp==SPEED_KP[i]&&p.ki==SPEED_KI[i]&&p.minimumPwm==SPEED_MINIMUM_PWM[i]);
    assert(p.acceleration==SPEED_ACCELERATION[i]&&p.deceleration==SPEED_DECELERATION[i]&&p.maxSpeed==SPEED_MAX_CPS[i]);
  }
  assert(!speedParameters(-1).valid()&&!speedParameters(4).valid());
  Wheel pi;pi.config=speedParameters(0);pi.config.ki=.015f;pi.healthy=true;
  pi.requested=pi.target=2000;pi.measured=-4000; // Saturation must not accumulate integral.
  for(int n=0;n<20;++n)pi.step(.025f);
  assert(pi.pwm==200&&pi.integral==0&&pi.fault==Fault::None);
  pi.measured=1900;pi.step(.025f);assert(pi.integral>0&&pi.pwm>0&&pi.pwm<=200);
  pi.measured=10000;pi.step(.025f);assert(pi.pwm==0); // Coast, never force a minimum above target.
  auto independent=speedParameters(1);independent.ki=.012f;independent.acceleration=500;
  assert(independent.ki!=pi.config.ki);
  assert(speedParameters(0).ki==MIBOT_SPEED_KI&&speedParameters(0).acceleration==1000);
  for(int i=0;i<4;++i){
    Wheel measured;measured.config=speedParameters(i);measured.config.filterSeconds=0;
    assert(measured.sample(0,true,1));assert(measured.sample(int32_t(measured.config.cpr/10),true,101));
    float rpm=0;assert(measured.rpm(rpm)&&fabsf(rpm-60)<.3f);
    assert(measured.sample(0,true,201)&&measured.rpm(rpm)&&fabsf(rpm+60)<.3f);
  }
  puts("PASS experimental PI saturation/recovery/coast, independent configuration, invalid index");
  Simulation equal;assert(equal.c.targets(400,400));equal.run(600);equal.close(400);
  for(int i=1;i<4;++i)assert(equal.c.wheel[i].pwm==equal.c.wheel[0].pwm);
  puts("PASS identical wheels");
  Simulation ramp;assert(ramp.c.targets(400,400));float last=0;
  for(int i=0;i<20;++i){ramp.step();assert(ramp.c.wheel[0].target-last<=50.01f);last=ramp.c.wheel[0].target;}
  assert(ramp.c.targets(-400,-400));bool coast=false;
  for(int i=0;i<20;++i){ramp.step();float t=ramp.c.wheel[0].target;
    if(t==0){coast=true;assert(ramp.c.wheel[0].pwm==0&&ramp.c.wheel[0].integral==0);}
    if(t<0)assert(coast);
    last=t;}
  Wheel dead;dead.healthy=true;dead.config.minimumPwm=20;dead.requested=3;dead.step(.025f);assert(dead.pwm>=20);
  dead.resetControl();dead.requested=1;dead.step(.025f);assert(dead.pwm==0);
  dead.config.kp=NAN;assert(!dead.config.valid());puts("PASS ramp bounds, zero-cross coast, configurable deadzone/minimum PWM");
  dead.step(NAN);assert(dead.fault==Fault::Timing&&dead.pwm==0);
  Simulation mixed;mixed.gain[0]=3;mixed.gain[1]=4;mixed.gain[2]=5;mixed.gain[3]=6;
  assert(mixed.c.targets(400,400));mixed.run(600);mixed.close(400);
  assert(mixed.c.wheel[0].pwm>mixed.c.wheel[1].pwm&&mixed.c.wheel[1].pwm>mixed.c.wheel[2].pwm&&mixed.c.wheel[2].pwm>mixed.c.wheel[3].pwm);
  mixed.gain[2]=3;mixed.run(600);mixed.close(400);puts("PASS heterogeneous wheels and sudden single-wheel load");
  for(auto& g:mixed.gain)g*=.8f;
  mixed.run(600);mixed.close(400);puts("PASS battery response drop");
  assert(mixed.c.targets(-300,-300));mixed.run(600);mixed.close(-300);
  assert(mixed.c.targets(0,0));mixed.run(400);mixed.close(0);for(auto& w:mixed.c.wheel)assert(w.pwm==0&&w.integral==0);
  puts("PASS ramp/reverse/neutral");
  Simulation longrun;assert(longrun.c.targets(400,400));longrun.run(144000);longrun.close(400);puts("PASS one simulated hour stable");
  Simulation saturated;for(auto& w:saturated.c.wheel){w.config.trackingError=10000;w.config.trackingFraction=0;w.config.noResponseMs=10000;}
  assert(saturated.c.targets(3000,3000));saturated.run(400);
  for(auto& w:saturated.c.wheel)assert(w.pwm==200&&fabsf(w.integral)<=200);
  assert(saturated.c.targets(400,400));saturated.run(600);saturated.close(400);puts("PASS saturation/anti-windup recovery");
  Simulation physical;assert(!physical.c.twist(.1f,0,.2f));
  for(auto& w:physical.c.wheel){w.config.cpr=1000;w.config.diameterM=.1f;}
  assert(!physical.c.twist(.1f,0,0));assert(physical.c.twist(.1f,0,.2f));
  assert(physical.c.twist(0,1,.2f));assert(physical.c.wheel[0].requested<0&&physical.c.wheel[3].requested>0);
  assert(physical.c.twist(.2f,1,.2f)&&physical.c.wheel[0].requested<physical.c.wheel[3].requested);
  assert(!physical.c.targets(NAN,0)&&!physical.c.active);
  physical.c.wheel[1].config.cpr=2000;assert(physical.c.twist(.1f,0,.2f));
  assert(fabsf(physical.c.wheel[1].requested-2*physical.c.wheel[0].requested)<.01f);
  assert(!physical.c.twist(.1f,0,.2f,2)&&!physical.c.active);
  puts("PASS calibrated differential mixer, uncalibrated rejection");
  // Re-derived 2026-10-27 with the retuned profile (kp .035, feed-forward .0175). Each expectation
  // is feed + kp*error rounded: 35 + .035*(target-measured). The cases still cover saturation, the
  // mid range and the coast point; only the values that belonged to the old kp moved.
  const int signs[]={-1,1};for(int sign : signs) {
    Wheel w;w.config=speedParameters(0);w.config.ki=0;w.healthy=true;w.target=w.requested=sign*2000;
    // LF feed-forward is SPEED_KV[0]=.0172, so the line is 34.4 + .035*(target-measured).
    w.measured=0;w.step(.025f);assert(w.absPwm()==104);             // 34.4 + 70 = 104.4
    w.measured=sign*-3000;w.step(.025f);assert(w.absPwm()==200);    // 34.4 + 175 = 209.4, clamped
    w.measured=sign*500;w.step(.025f);assert(w.absPwm()==87);       // 34.4 + 52.5 = 86.9
    w.measured=sign*1800;w.step(.025f);assert(w.absPwm()==41);      // 34.4 + 7 = 41.4
    w.measured=sign*3000;w.step(.025f);assert(w.absPwm()==0);       // 34.4 - 35 = -0.6, coast
    w.measured=sign*10000;w.step(.025f);assert(w.pwm==0);
    w.resetControl();assert(w.pwm==0&&w.integral==0);
  }
  puts("PASS real-profile P range 0..200, reducible startup compensation, forward/reverse feedback");
  for(int sign : signs) {
    Simulation load;
    // ki used to be pinned to .02, which was the old static_assert ceiling rather than a value the
    // test chose; it now follows the profile so the load case exercises the shipped integral.
    for(int i=0;i<4;++i){load.c.wheel[i].config=speedParameters(i);load.c.wheel[i].config.ki=MIBOT_SPEED_KI;}
    assert(load.c.targets(sign*1500,0));
    for(int n=0;n<320;++n){
      load.now+=25;
      for(int i=0;i<4;++i){
        float pwm=load.c.wheel[i].pwm;
        // Placeholder constants replaced 2026-10-27: the old 65 PWM breakaway and 30 cps/PWM slope
        // were never matched to the car. Three independent steady points plus open-loop PWM90 fit
        // cps = 100*(pwm-14), so a 65 PWM breakaway was 4.6x the measured one and no loop that is
        // stable on the real plant could drive it inside the 2 s tracking guard. The wheel is still
        // loaded and still has to break away; only the scale follows the hardware.
        float drive=fabsf(pwm)>14?copysignf((fabsf(pwm)-14)*100,pwm):0;
        load.velocity[i]+=(drive-load.velocity[i])*.125f;
        load.position[i]+=load.velocity[i]*.025;load.counts[i]=int32_t(llround(load.position[i]));
      }
      assert(load.c.tick(load.counts,load.valid,load.now));
    }
    assert(fabsf(load.c.wheel[0].measured-sign*1500)<250);
    assert(fabsf(load.c.wheel[1].measured-sign*1500)<250);
    assert(load.c.wheel[2].pwm==0&&load.c.wheel[3].pwm==0);
  }
  puts("PASS synthetic ground-load friction without relaxing tracking/response protections; hardware separate");
  faultTests();puts("PASS disconnect/jump/timing/tracking/counter wrap/unknown RPM");protocols();
  thresholdTests();
}

// P1 (encoder sampling 50 -> 250 ms) and P2 (PCNT unit retry budget, host pinned). Both are pure
// state machines here: the device opens them through the watchdog and the PCNT driver, so every
// acceptance below is "仅经单测验证，待实车地面复测".
static void thresholdTests() {
  // P1: the invalidation window stays 50 ms (Encoders.h ENCODER_MAX_SAMPLE_AGE_MS, not host
  // includable), while the permanent-fault verdict needs 250 ms of CONTINUOUS staleness. A single
  // late sample must never latch a fault.
  assert(kEncoderFaultAfterStaleMs == 250);
  {
    StaleLatch latch;
    assert(!latch.update(true, 1000));                 // fresh start
    assert(latch.update(false, 1049) == false);        // 49 ms stale: a hiccup, not a dead encoder
    assert(!latch.update(true, 1050));                 // a fresh sample clears the window
    // One late sample: stale for 200 ms, then a sample arrives. Still no fault.
    assert(!latch.update(false, 2000));
    assert(!latch.update(true, 2200));                 // recovers, latch cleared
    // Continuous staleness: 249 ms is still a hiccup, 250 ms is the dead verdict.
    assert(!latch.update(false, 5000));
    assert(!latch.update(false, 5249));
    assert(latch.update(false, 5250));
    // A fresh sample after the verdict resets the latch (the caller decides whether to latch a fault).
    assert(!latch.update(true, 5251));
    assert(!latch.stale());
  }
  // P1 boundary: exactly at the window from a zero stamp (normalised to 1).
  {
    StaleLatch latch;
    assert(!latch.update(false, 0));
    assert(latch.stale());
    assert(!latch.update(false, 250));
    assert(latch.update(false, 251));
    assert(latch.staleMs(251) == 250);
  }
  puts("PASS P1 encoder stale latch (50 ms sample gate, 250 ms continuous dead-encoder verdict)");

  // P2: PCNT retry budget. Five attempts at a 2 s cadence; success clears the counter; the budget
  // never permanently disables the unit (a new failure after a success can retry again).
  {
    fwretry::Budget budget{2000, 5};
    budget.arm(1000);
    assert(!budget.due(false, true, 5000));             // not failing: nothing to retry
    assert(!budget.due(true, false, 5000));             // motors live: retry is unsafe
    assert(!budget.due(true, true, 2999));              // cadence not reached yet
    assert(budget.due(true, true, 3000));
    budget.record(false, 3000);                         // attempt 1 failed
    assert(budget.attempts == 1);
    assert(!budget.due(true, true, 4999));
    assert(budget.due(true, true, 5000));
    budget.record(false, 5000);                         // 2
    budget.record(false, 7000);                         // 3
    budget.record(false, 9000);                         // 4
    budget.record(false, 11000);                        // 5
    assert(budget.exhausted());
    assert(!budget.due(true, true, 60000));             // budget spent for this failure streak
    budget.record(true, 62000);                        // a later retry succeeded: counter cleared
    assert(!budget.exhausted() && budget.attempts == 0);
    assert(budget.due(true, true, 64000));             // and a NEW failure can retry again
  }
  // P2 anchor: an unanchored budget is due immediately, and arm() sets the cadence stamp.
  {
    fwretry::Budget budget{2000, 5};
    assert(budget.due(true, true, 0));
    budget.arm(0);
    assert(budget.anchored && budget.lastAtMs == 1);
    assert(!budget.due(true, true, 2000));             // 1999 ms since normalised stamp 1
    assert(budget.due(true, true, 2001));
  }
  puts("PASS P2 PCNT retry budget (2 s cadence, 5 attempts, success re-arms, never permanent)");
}
