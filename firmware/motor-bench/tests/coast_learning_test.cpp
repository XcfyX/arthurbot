#include "../motor_bench/YawControl.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
using namespace yawctl;
static Regulator make(){Regulator r; r.configure(Parameters{}); return r;}
static void learnMeasuredCoast(Regulator& r,int direction,float trueFactor){
  assert(r.beginRun(0,0,direction*2000,0)); r.setBasePwm(60);
  const float initialScale=r.coastScale(); int32_t cutTravel=0,cutPrediction=0; Command c{};
  for(uint32_t now=0;now<5000;now+=100){
    const int32_t travel=direction*int32_t(now); r.setTravel(travel); c=r.step(0,0,0.1f,now);
    if(!strcmp(c.reason,"RUN_SETTLING")){cutTravel=direction>0?travel:-travel;cutPrediction=r.predictedCutCounts();break;}
  }
  assert(cutTravel>0&&cutPrediction>30);
  const int32_t coast=int32_t(lroundf(float(cutPrediction)/initialScale*trueFactor));
  for(uint32_t now=uint32_t(cutTravel)+100;now<12000&&!c.done;now+=100){
    r.setTravel(direction*(cutTravel+coast)); c=r.step(0,0,0.1f,now);
  }
  // The learning run may legitimately land short or overshoot while it measures coast, but only
  // inside a stated band. Before this bound, any RUN_SHORT counted as success and a regulator that
  // stopped metres early still "passed" the coast-learning suite.
  assert(c.done);
  assert(!strcmp(c.reason,"RUN_DONE") || !strcmp(c.reason,"RUN_SHORT"));
  assert(abs(int(r.travelledCounts()-r.targetCounts())) <= 200);
}
static void runDirection(Regulator& r,int direction,float trueFactor){for(int i=0;i<16;++i)learnMeasuredCoast(r,direction,trueFactor);}
static void terminalQuietWithinTolerance(){
  Parameters p{}; p.runCoastTau=0.01f; p.runArriveCounts=40;
  Regulator r; r.configure(p); assert(r.beginRun(0,0,2000,0)); r.setBasePwm(60);
  Command c{};
  for(uint32_t now=100; now<=1900; now+=100){
    r.setTravel(int32_t(now)); c=r.step(0,0,0.1f,now);
    assert(!c.done);
  }
  // The measured stop is 20 counts short, but the fast filter is still rolling.
  r.setTravel(1980); c=r.step(0,0,0.1f,2000); assert(!c.done);
  for(uint32_t now=2100; now<=5000 && !c.done; now+=100){
    r.setTravel(1980); c=r.step(0,0,0.1f,now);
  }
  assert(c.done && !strcmp(c.reason,"RUN_DONE"));
  assert(abs(r.travelledCounts()-r.targetCounts())<=40);
}
int main(){
  // A first encoder interval can show rolling before the fast filter reaches 200 cps. The
  // production latch must leave launch ramp in that case; later PI and cut logic still use filters.
  {
    Regulator delayed=make(); assert(delayed.beginRun(0,0,2000,0)); delayed.setBasePwm(60);
    delayed.setTravel(25); const Command c=delayed.step(0,0,0.1f,100);
    assert(delayed.runSpeedCountsPerSec()>0.0f);
    assert(abs(c.left)<=12 && abs(c.right)<=12);
  }
  Regulator r=make(); runDirection(r,1,0.50f); assert(fabsf(r.coastScale()-0.50f)<0.02f);
  assert(r.beginRun(0,0,-2000,0)); assert(fabsf(r.coastScale()-1.25f)<1e-6f);
  runDirection(r,-1,1.50f); assert(fabsf(r.coastScale()-1.50f)<0.02f);
  assert(r.beginRun(0,0,2000,0)); assert(fabsf(r.coastScale()-0.50f)<0.02f);
  Regulator arc=make(); assert(arc.beginArc(0,30,2000,200,30,19.7104f,0)); assert(fabsf(arc.coastScale()-1.0f)<1e-6f);
  terminalQuietWithinTolerance();
  puts("PASS: production Regulator coast learning converges and isolates straight directions");
}


