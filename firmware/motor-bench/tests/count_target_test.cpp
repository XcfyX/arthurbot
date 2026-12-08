#include "../motor_bench/Config.h"
#include "../motor_bench/Safety.h"
#include "../motor_bench/CountFields.h"
#ifdef NDEBUG
#error Tests require active assertions
#endif
#include <assert.h>
#include <string>
using namespace wheelspeed;
struct Rig {
  Chassis c;uint32_t now=100;int32_t counts[4]{};bool valid[4]={true,true,true,true};
  Rig() {for(auto& w:c.wheel){w.config.ki=0;w.config.filterSeconds=0;}assert(c.tick(counts,valid,now));}
  bool step(int a=0,int b=0,int d=0,int e=0) {
    int changes[4]={a,b,d,e};now+=25;
    for(int i=0;i<4;++i)counts[i]=int32_t(uint32_t(counts[i])+uint32_t(changes[i]));
    return c.tick(counts,valid,now);
  }
  bool start(const int32_t (&goals)[4],int cps=400) {return c.countTargets(goals,cps,now,7,1,3);}
  void zero() {for(auto& w:c.wheel)assert(w.pwm==0 && w.requested==0 && w.integral==0);}
};
static Rig* rig;
static bool raw(int,int,int) {rig->c.stop();return true;}
static bool move(const int32_t values[4],int cps,int32_t s,int32_t e,int32_t q,uint32_t now) {return rig->c.countTargets(values,cps,now,s,e,q);}
static bool renew(int32_t seq) {return rig->c.goal.live() && rig->c.goal.seq==seq;}
// Stand-in for the firmware's installed precondition check: this test exercises the wire protocol,
// not the calibration gate, so it reports "all prerequisites met".
static bool qualified(const char*& why) {why="NONE";return true;}
static motorbench::Reply command(motorbench::Controller& c,const std::string& text,uint32_t now,int source=2) {
  char buffer[129]{};assert(text.size()<=128);strcpy(buffer,text.c_str());return c.executeWifi(buffer,now,source);
}
static void completionAndSigns() {
  const int patterns[4][4]={{1,1,1,1},{-1,-1,-1,-1},{-1,-1,1,1},{1,1,-1,-1}};
  for(auto& sign:patterns) {
    Rig r;int32_t goal[4];for(int i=0;i<4;++i)goal[i]=sign[i]*100;
    assert(r.start(goal));assert(r.c.goal.state==GoalState::Running); // Acceptance is not completion.
    assert(r.step(sign[0]*10,sign[1]*10,sign[2]*10,sign[3]*10));
    assert(r.c.wheel[0].requested*sign[0]>0);
    for(int n=0;n<9;++n)assert(r.step(sign[0]*10,sign[1]*10,sign[2]*10,sign[3]*10));
    assert(r.c.goal.state==GoalState::Settling);r.zero();
    for(int n=0;n<4;++n){assert(r.step());assert(r.c.goal.state!=GoalState::Completed);}
    assert(r.step());assert(r.c.goal.state==GoalState::Completed && !r.c.active);r.zero();
    r.c.stop();assert(r.c.goal.state==GoalState::Completed);
  }
  Rig origin;int32_t fresh[4]={10,20,30,40},deltas[4]={100,100,100,100};
  assert(origin.c.countTargets(deltas,400,origin.now,7,1,3,fresh));
  for(int i=0;i<4;++i)assert(origin.c.goal.start[i]==fresh[i]);
  Rig moving;moving.c.wheel[0].rawRate=11;assert(!moving.start(deltas));
  Rig independent;int32_t goals[4]={100,200,-100,-200};assert(independent.start(goals));
  for(int n=0;n<10;++n)assert(independent.step(10,20,-10,-20));
  for(int n=0;n<5;++n)assert(independent.step());
  assert(independent.c.goal.state==GoalState::Completed);
  Rig ramp;int32_t longGoal[4]={1000,1000,1000,1000};assert(ramp.start(longGoal,2000));
  assert(ramp.step(10,10,10,10));float high=ramp.c.wheel[0].requested;
  for(int i=0;i<24;++i)assert(ramp.step(40,40,40,40));
  assert(ramp.c.wheel[0].requested<high); // Braking bound shrinks near target.
  Rig wrap;for(int i=0;i<4;++i){wrap.counts[i]=INT32_MAX-20;wrap.c.wheel[i].count=wrap.counts[i];}
  int32_t hundred[4]={100,100,100,100};assert(wrap.start(hundred));
  for(int i=0;i<10;++i)assert(wrap.step(10,10,10,10));
  for(int i=0;i<5;++i)assert(wrap.step());assert(wrap.c.goal.state==GoalState::Completed);
}
static void coupledPlant() {
  // Reuse the existing speed-test motor model, not a claim about the candidate hardware gains/floor.
  const float gains[4]={5.f,4.5f,5.f,4.5f};const float integrals[3]={0,.005f,.02f};
  const int signs[4][4]={{1,1,1,1},{-1,-1,-1,-1},{-1,-1,1,1},{1,1,-1,-1}};
  for(float ki:integrals)for(const auto& sign:signs) {
    Rig r;double position[4]{};float velocity[4]{};int32_t goals[4];
    for(int i=0;i<4;++i){r.c.wheel[i].config.ki=ki;goals[i]=sign[i]*1000;}
    assert(r.start(goals));bool ok=true;
    for(int n=0;n<1200 && r.c.goal.live() && ok;++n) {
      int change[4];for(int i=0;i<4;++i){velocity[i]+=(gains[i]*r.c.wheel[i].pwm-velocity[i])*.125f;
        position[i]+=velocity[i]*.025;change[i]=int32_t(llround(position[i]))-r.counts[i];}
      ok=r.step(change[0],change[1],change[2],change[3]);
    }
    assert(ok && r.c.goal.state==GoalState::Completed);r.zero();
    for(int i=0;i<4;++i)assert(abs(r.c.goal.progress[i]-goals[i])<=CountGoal::tolerance);
  }
  puts("coupled plant PASS: 12 P/small-PI forward/reverse/turn cases; synthetic minimumPwm=0, not real tuning");
}
static void injectedFaults() {
  int32_t g[4]={1000,1000,1000,1000};
  Rig range;int32_t bad[4]={INT32_MIN,0,0,0};assert(!range.start(bad));
  int32_t tiny[4]={7,0,0,0};assert(!range.start(tiny));assert(!range.start(g,2001));range.zero();
  Rig reverse;assert(reverse.start(g));assert(!reverse.step(-10,10,10,10));assert(reverse.c.goal.state==GoalState::Fault);reverse.zero();assert(!reverse.start(g));
  Rig missing;assert(missing.start(g));missing.valid[2]=false;assert(!missing.step());missing.zero();
  Rig gap;assert(gap.start(g));assert(!gap.c.tick(gap.counts,gap.valid,gap.now+101));assert(gap.c.goal.state==GoalState::Fault);gap.zero();
  Rig jump;assert(jump.start(g));assert(!jump.step(100000,0,0,0));jump.zero();
  Rig skew;assert(skew.start(g));bool ok=true;
  for(int i=0;i<30 && ok;++i)ok=skew.step(0,30,30,30);
  assert(!ok && skew.c.goal.state==GoalState::Fault);skew.zero();
  Rig stalled;assert(stalled.start(g));ok=true;for(int i=0;i<35 && ok;++i)ok=stalled.step();
  assert(!ok && stalled.c.goal.state==GoalState::Fault);stalled.zero();
  Rig over;int32_t small[4]={100,100,100,100};assert(over.start(small));assert(!over.step(125,125,125,125));over.zero();
  Rig settle;assert(settle.start(small));assert(settle.step(100,100,100,100));assert(!settle.step(5,5,5,5));settle.zero();
  Rig drift;int32_t one[4]={1000,0,0,0};assert(drift.start(one));assert(!drift.step(10,5,0,0));drift.zero();
  Rig deadline;assert(deadline.start(g));deadline.c.goal.began=deadline.now-30000;assert(!deadline.step());deadline.zero();
  Rig stopped;assert(stopped.start(g));stopped.c.stop();assert(stopped.c.goal.state==GoalState::Cancelled);stopped.zero();
  assert(stopped.step());assert(stopped.c.goal.state==GoalState::Cancelled);
}
static void wire() {
  Rig r;rig=&r;motorbench::Controller c(raw,true,120);c.countInterface(move,renew);
  // Physical count goals were a compile-time constant; they are now a runtime gate whose stored
  // value is supplied by the bench calibration path. This test owns the "operator calibrated and
  // opened it" fixture explicitly instead of relying on a build default.
  c.countGateInterface(qualified);
  {const char* why=nullptr;assert(c.setCountGate(true,why));}
  assert(command(c,"W1 7 1 1 HELLO",100).ok);assert(command(c,"W1 7 1 2 ARM",100).ok);
  assert(command(c,"W1 7 1 3 MOVECOUNTS 1000 1000 -1000 -1000 400 250 350",100).ok && c.countMode());
  assert(r.c.goal.state==GoalState::Running); // ACK is not success.
  assert(command(c,"W1 7 1 4 RENEWCOUNTS 3 250 450",200).ok);
  assert(!command(c,"W1 7 1 4 MOVECOUNTS -1000 -1000 1000 1000 400 250 450",200).ok);
  assert(r.c.goal.delta[0]==1000); // Duplicate/old seq cannot replace the goal.
  assert(command(c,"W1 7 1 5 HEARTBEAT",300).ok);c.tick(450);
  assert(!c.countMode() && !c.armed() && r.c.goal.state==GoalState::Cancelled);r.zero();
  assert(!command(c,"W1 7 1 6 RENEWCOUNTS 3 250 701",451).ok); // No post-timeout resumption.
  assert(command(c,"W1 7 2 7 GOALSTATUS",452).ok);
  c.release();assert(command(c,"W1 8 1 1 HELLO",500,1).ok);assert(command(c,"W1 8 1 2 ARM",500,1).ok);
  assert(command(c,"W1 8 1 3 MOVECOUNTS 1000 1000 1000 1000 400 250 750",500,1).ok);
  c.releaseWifi();assert(c.countMode() && c.source()==1); // Auxiliary network loss must not revoke BLE.
  assert(!command(c,"W1 9 1 1 TAKEOVER",501,2).ok && c.countMode());
  assert(command(c,"W1 9 1 2 STOP",502,2).ok && !c.countMode());r.zero();
  assert(!command(c,"W1 8 1 4 RENEWCOUNTS 3 250 753",503,1).ok);
  c.release();assert(command(c,"W1 10 1 1 HELLO",600).ok);assert(command(c,"W1 10 1 2 ARM",600).ok);
  assert(command(c,"W1 10 1 3 MOVECOUNTS 1000 1000 1000 1000 400 250 850",600).ok);
  assert(!command(c,"W1 10 1 4 RENEWCOUNTS 99 250 900",650).ok);r.zero();
  c.release();assert(command(c,"W1 11 1 1 HELLO",700).ok);assert(command(c,"W1 11 1 2 ARM",700).ok);
  assert(!command(c,"W1 11 1 3 MOVECOUNTS 1 0 0 0 400 250 950",700).ok);r.zero();
  // Default unqualified callback and stale server expiry always fail closed.
  motorbench::Controller disabled(raw,true,120);
  assert(command(disabled,"W1 12 1 1 HELLO",800).ok);assert(command(disabled,"W1 12 1 2 ARM",800).ok);
  assert(!command(disabled,"W1 12 1 3 MOVECOUNTS 100 100 100 100 400 250 1050",800).ok);r.zero();
  motorbench::Reply response{INT32_MAX,INT32_MAX,INT32_MAX,true,"GOALSTATUS"};
  CountGoal max;max.session=max.epoch=max.seq=INT32_MAX;max.state=GoalState::Cancelled;max.reason="TARGET_SETTLE_DRIFT";
  for(int i=0;i<4;++i){max.delta[i]=-20000;max.progress[i]=-20020;}
  char json[512];assert(countGoalFields(json,sizeof json,max,UINT32_MAX,response,false,UINT32_MAX));
  printf("GOALSTATUS max receipt bytes %zu <512\n",strlen(json));
  c.externalStop();assert(c.stopCounter()>0 && !c.countMode());r.zero();
  static_assert(!COUNT_TARGET_HARDWARE_QUALIFIED);
}
int main(){completionAndSigns();coupledPlant();injectedFaults();wire();puts("count_target PASS: signed goals / independent travel / braking / settling / wrap / faults / owner / fresh lease / STOP / disabled gate");}
