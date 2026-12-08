#include "../motor_bench/YawControl.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

using namespace yawctl;

static Regulator make() { Regulator r; r.configure(Parameters{}); return r; }

static Command sample(Regulator& r,int32_t travel,uint32_t now,float heading=0) {
  r.setTravel(travel);
  return r.step(heading,0.0f,0.1f,now);
}

static void prime(Regulator& r,bool arc) {
  if(arc) assert(r.beginArc(0,30,10000,200,30,10,0));
  else { assert(r.beginRun(0,0,10000,0)); r.setBasePwm(60); }
  sample(r,0,0);
  sample(r,1000,100);
}

static void finishArcWithMeasuredCoast(Regulator& r) {
  assert(r.beginArc(0,30,1000,200,30,10,0));
  for(int32_t travel=0;travel<=700;travel+=100) sample(r,travel,uint32_t(travel));
  const int32_t cutPrediction=r.predictedCutCounts();
  assert(cutPrediction>30);
  Command c{};
  for(uint32_t now=800;now<=3000&&!c.done;now+=100) c=sample(r,900,now,30);
  assert(c.done);
  assert(!strcmp(c.reason,"ARC_DONE"));
  assert(fabsf(r.errorDeg())<0.01f);
}

int main() {
  // The moving setpoint follows the requested sweep and clamps at the exact endpoint.
  {
    Regulator r=make();
    assert(r.beginArc(10.0f,40.0f,1000,200.0f,30.0f,10.0f,0));
    r.setTravel(500); r.step(10.0f,0.0f,0.1f,100);
    assert(fabsf(r.targetHeadingDeg()-25.0f)<0.01f);
    r.setTravel(2000); r.step(10.0f,0.0f,0.1f,200);
    assert(fabsf(r.targetHeadingDeg()-40.0f)<0.01f);
    Regulator reverse=make();
    assert(reverse.beginArc(10.0f,-20.0f,-1000,200.0f,-30.0f,10.0f,0));
    reverse.setTravel(-500); reverse.step(10.0f,0.0f,0.1f,100);
    assert(fabsf(reverse.targetHeadingDeg()+5.0f)<0.01f);
    reverse.setTravel(-2000); reverse.step(10.0f,0.0f,0.1f,200);
    assert(fabsf(reverse.targetHeadingDeg()+20.0f)<0.01f);
  }
  // ARC keeps integrating rate error inside the heading band; straight HOLD keeps its old freeze.
  {
    Regulator arc=make(); assert(arc.beginArc(0,30,10000,200,30,10,0));
    sample(arc,0,0);
    const Command arcCommand=sample(arc,1000,100);
    Regulator straight=make(); assert(straight.beginRun(0,0,1000,0));
    straight.setBasePwm(60); straight.setTravel(0); const Command straightCommand=straight.step(-1.0f,10.0f,0.1f,100);
    assert(arc.runSpeedCountsPerSec()>0.0f);
    assert(arc.predictedCutCounts()>0);
    assert(fabsf(float(arcCommand.right-arcCommand.left))>
           fabsf(float(straightCommand.right-straightCommand.left)));
    const int32_t fastBefore=arc.predictedCutCounts();
    sample(arc,1010,200);
    assert(arc.predictedCutCounts()<fastBefore);
    assert(float(arc.predictedCutCounts())<arc.runSpeedCountsPerSec()*Parameters{}.runCoastTau);
  }
  // Final ARC acceptance uses the exact requested endpoint, even after the dynamic setpoint clamps.
  {
    Regulator r=make(); assert(r.beginArc(0,30,1000,200,30,10,0));
    r.setTravel(1000);
    Command c=r.step(35.0f,0.0f,0.1f,100);
    for(uint32_t now=200;!c.done && now<5000;now+=100) c=r.step(35.0f,0.0f,0.1f,now);
    assert(c.done&&!strcmp(c.reason,"ARC_SHORT"));
    assert(fabsf(r.errorDeg()+5.0f)<0.01f);
  }
  // A completed ARC learns its own coast scale; a following straight run keeps its independent scale.
  {
    Regulator r=make();
    assert(fabsf(r.coastScale()-1.0f)<0.001f);
    finishArcWithMeasuredCoast(r);
    assert(fabsf(r.coastScale()-1.0f)<0.001f);

    Regulator learnedArc=r, freshArc=make();
    prime(learnedArc,true); prime(freshArc,true);
    assert(learnedArc.predictedCutCounts()<freshArc.predictedCutCounts());

    assert(learnedArc.beginRun(0,0,10000,0));
    learnedArc.setBasePwm(60);
    Regulator freshStraight=make(); assert(freshStraight.beginRun(0,0,10000,0));
    freshStraight.setBasePwm(60);
    sample(learnedArc,0,0); sample(freshStraight,0,0);
    sample(learnedArc,1000,100); sample(freshStraight,1000,100);
    assert(learnedArc.coastScale()==freshStraight.coastScale());
    assert(learnedArc.predictedCutCounts()==freshStraight.predictedCutCounts());
  }
  puts("PASS: arc fast prediction, in-band integral, clamped endpoint, final heading gate, separate learned coast state");
}
