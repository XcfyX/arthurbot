// Finite goals: the 2026-10-28 authority model.
//
// What is pinned here is not the tuning but the contract the robot's usability rests on:
//
//   * a goal is accepted without a session and without a separate ARM, because it is bounded;
//   * losing the link does not stop it, and reconnecting does not restart it;
//   * the result outlives the goal, so a client that was away can still read what happened;
//   * STOP ends it from anywhere, immediately;
//   * a plan of several motions advances on the board, not on the host.
//
// Every one of these is a thing the previous firmware got wrong in a way that was visible as
// "the car stops halfway" or "it drove the same metre twice".
// The wrap case near the end of this file needs the goal execution counter placed one step before
// 2^32, which cannot be reached by accepting goals. That is done through a test-only access window:
// `private` is opened for this translation unit only. The standard headers are included first so the
// macro cannot reach them; the production header is untouched and every other suite still sees it
// with normal access control.
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <stdio.h>
#include <limits.h>
#define private public
#include "../motor_bench/Safety.h"
#include "../motor_bench/Config.h"
#undef private
#include <assert.h>

using namespace motorbench;

static int physicalLeft=0,physicalRight=0;
static bool output(int l,int r,int){physicalLeft=l;physicalRight=r;return true;}
static bool countOutput(const int32_t[4],int,int32_t,int32_t,int32_t,uint32_t){return true;}
static bool countRenew(int32_t){return true;}
static bool gateReady(const char*& reason){reason="NONE";return true;}
static bool hilCalled=false;
static bool hilOutput(int,const int32_t[4]){hilCalled=true;return true;}
static Reply request(Controller& c,const char* text,uint32_t now){
  char line[449];assert(strlen(text)<=448);strcpy(line,text);return c.execute(line,now);
}
static Reply wifiRequest(Controller& c,const char* text,uint32_t now){
  char line[449];assert(strlen(text)<=448);strcpy(line,text);return c.executeWifi(line,now);
}
static void stopped(Controller& c){
  assert(c.left()==0&&c.right()==0&&physicalLeft==0&&physicalRight==0);
}

int main(){
  // A delayed goal submitted before STOP cannot start after that STOP.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    const uint32_t before=c.stopCounter();c.externalStop();
    char delayed[]="W1 1 1 1 MOVE 300 60 100";
    Reply r=c.executeWifiFenced(delayed,20,2,before,7,7);
    assert(!r.ok && !strcmp(r.reason,"STOP_FENCE") && !c.goalActive());stopped(c);
    char oldBoot[]="W1 1 1 1 MOVE 300 60 102";
    r=c.executeWifiFenced(oldBoot,25,2,c.stopCounter(),7,8);
    assert(!r.ok && !strcmp(r.reason,"BOOT_CHANGED") && !c.goalActive());
    char fresh[]="W1 1 1 1 MOVE 300 60 101";
    assert(c.executeWifiFenced(fresh,30,2,c.stopCounter(),8,8).ok && c.goalActive());
    c.externalStop();stopped(c);
  }
  // The four-entry result ring answers older IDs without repeating a completed motion.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    assert(request(c,"M1 1 1 1 MOVE 100 60 101",10).ok);c.yawFinished("RUN_DONE");
    assert(request(c,"M1 1 1 2 ROT 90 102",20).ok);c.yawFinished("TURN_DONE");
    const GoalResult* old=c.findGoal(101);
    assert(old && old->id==101 && old->execution==1 && old->ok && !strcmp(old->reason,"RUN_DONE"));
    Reply cached=request(c,"M1 1 1 3 MOVE 100 60 101",30);
    assert(cached.ok && !strcmp(cached.reason,"GOAL_CACHED") && !c.goalActive());
    assert(c.findGoal(999)==nullptr);
  }
  // Count targets own wheel output even though their Controller left/right fields are zero.
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});c.countInterface(countOutput,countRenew);c.countGateInterface(gateReady);
    const char* why=nullptr;assert(c.setCountGate(true,why));
    assert(wifiRequest(c,"W1 70 1 1 HELLO",10).ok);
    assert(wifiRequest(c,"W1 70 1 2 ARM",20).ok);
    assert(wifiRequest(c,"W1 70 1 3 MOVECOUNTS 100 100 100 100 200 200 230",30).ok);
    assert(c.countMode() && c.speedMode() && c.left()==0 && c.right()==0);
    Reply r=wifiRequest(c,"W1 1 1 1 MOVE 300 60 87",40);
    assert(!r.ok && !strcmp(r.reason,"OWNER_DRIVING") && c.countMode() && !c.goalActive());
    assert(wifiRequest(c,"W1 70 1 4 STOP",50).ok);stopped(c);
  }
  // HIL source switching may never bypass physical zeroing while a goal is active.
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});c.hilInterface(hilOutput);hilCalled=false;
    assert(wifiRequest(c,"W1 70 1 1 HELLO",10).ok);
    assert(wifiRequest(c,"W1 1 1 1 MOVE 300 60 88",20).ok);
    assert(c.yawDrive(40,40));
    assert(!c.tryMaintenance() && c.goalActive() && physicalLeft==40 && physicalRight==40);
    Reply r=wifiRequest(c,"W1 70 1 2 HILON",30);
    assert(!r.ok && !strcmp(r.reason,"TARGET_ACTIVE") && !hilCalled && !c.hilActive() && c.goalActive());
    assert(wifiRequest(c,"W1 70 1 3 STOP",40).ok);stopped(c);
    assert(wifiRequest(c,"W1 70 1 4 HILON",50).ok && c.hilActive());
    r=wifiRequest(c,"W1 1 1 1 MOVE 300 60 89",60);
    assert(!r.ok && !strcmp(r.reason,"HIL_ACTIVE") && !c.goalActive());
    assert(wifiRequest(c,"W1 70 1 5 ARM",70).ok);
    assert(wifiRequest(c,"W1 70 1 6 HOLD 60 90 200 290",90).ok);
    hilCalled=false;r=wifiRequest(c,"W1 70 1 7 HILOFF",100);
    assert(!r.ok && !strcmp(r.reason,"TARGET_ACTIVE") && !hilCalled && c.hilActive() && c.yawMode());
    assert(wifiRequest(c,"W1 70 1 8 STOP",110).ok);
    assert(wifiRequest(c,"W1 70 2 9 HILOFF",120).ok && !c.hilActive());
  }
  // Active, authenticated joystick motion preempts an AI goal; passive
  // ARM/reconnect and neutral DRIVE never preempt it.
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    assert(wifiRequest(c,"W1 70 1 1 HELLO",10).ok);
    assert(!c.armed());
    assert(wifiRequest(c,"W1 1 1 1 MOVE 300 60 77",20).ok);
    assert(c.goalActive() && !c.armed());
    assert(c.yawDrive(40,40));
    Reply arm=wifiRequest(c,"W1 70 1 2 ARM",30);
    assert(!arm.ok && !strcmp(arm.reason,"TARGET_ACTIVE") && c.goalActive());
    Reply idle=wifiRequest(c,"W1 70 1 3 DRIVE 0 0 200 240",40);
    assert(!idle.ok && !strcmp(idle.reason,"TARGET_ACTIVE") && c.goalActive());
    Reply drive=wifiRequest(c,"W1 70 1 4 DRIVE 40 40 200 250",50);
    assert(drive.ok && !strcmp(drive.reason,"DRIVE"));
    assert(!c.goalActive() && c.lastGoal().id==77);
    assert(!c.lastGoal().ok && !strcmp(c.lastGoal().reason,"MANUAL_PREEMPT"));
    assert(physicalLeft==40 && physicalRight==40);
    assert(wifiRequest(c,"W1 70 1 5 STOP",60).ok);
    stopped(c);
    assert(!c.goalActive()); // releasing the joystick never resumes the old AI task
  }
  // Explicit TAKEOVER from another authenticated control session may preempt
  // a finite goal but still requires the new session to ARM before DRIVE.
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    assert(wifiRequest(c,"W1 70 1 1 HELLO",10).ok);
    assert(wifiRequest(c,"W1 1 1 1 MOVE 300 60 79",20).ok);
    assert(c.yawDrive(50,50));
    Reply takeover=wifiRequest(c,"W1 80 2 1 TAKEOVER",30);
    assert(takeover.ok && !strcmp(takeover.reason,"TAKEOVER"));
    assert(!c.goalActive() && !strcmp(c.lastGoal().reason,"MANUAL_PREEMPT"));
    stopped(c);
    assert(!c.armed());
    assert(wifiRequest(c,"W1 80 2 2 ARM",40).ok);
    assert(wifiRequest(c,"W1 80 2 3 DRIVE 30 30 200 260",50).ok);
    assert(wifiRequest(c,"W1 80 2 4 STOP",60).ok);
    stopped(c);
  }
  // AI can omit the PWM ceiling and let the ESP use a measured-safe
  // default. Explicit PWM (including reverse arcs) remains supported.
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    assert(request(c,"M1 1 1 1 MOVE 300",10).ok);
    assert(c.goalActive() && c.yawBasePwm()==kDefaultGoalPwm);
    request(c,"M1 1 1 2 STOP",20);stopped(c);
    assert(request(c,"M1 1 1 3 ARC 300 90",30).ok);
    assert(c.yawArc() && c.yawBasePwm()==kDefaultGoalPwm);
    request(c,"M1 1 1 4 STOP",40);stopped(c);
    assert(request(c,"M1 1 1 5 TASK 82 3 M100 T90 A300/90",50).ok);
    assert(c.goalCount()==3 && c.yawBasePwm()==kDefaultGoalPwm);
    assert(c.planAdvance(true,60) && c.goalKind()==GoalTurn);
    assert(c.planAdvance(true,70) && c.goalKind()==GoalArc);
    assert(c.yawBasePwm()==kDefaultGoalPwm);
    request(c,"M1 1 1 6 STOP",80);stopped(c);
    // AUTO + explicit ID gives the default ceiling without losing
    // deduplication if a network retry arrives after completion.
    assert(request(c,"M1 1 1 7 MOVE 300 AUTO 4242",90).ok);
    assert(c.goalId()==4242 && c.yawBasePwm()==kDefaultGoalPwm);
    c.yawFinished("RUN_DONE");
    assert(request(c,"M1 1 1 8 MOVE 300 AUTO 4242",100).ok);
    assert(!c.goalActive() && c.lastGoal().id==4242);
    assert(request(c,"M1 1 1 9 ARC 300 90 AUTO 4243",110).ok);
    assert(c.goalId()==4243 && c.yawBasePwm()==kDefaultGoalPwm);
    request(c,"M1 1 1 10 STOP",120);stopped(c);
    assert(request(c,"M1 1 1 11 ARC 300 -90 -60",130).ok);
    assert(c.yawBasePwm()==-60 && c.yawTargetCounts()<0);
    request(c,"M1 1 1 12 STOP",140);stopped(c);
  }
  // ---- a distance goal needs no session and no ARM ---------------------------------------------
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    Reply r=request(c,"M1 1 1 1 MOVE 300 60 7",10);
    assert(r.ok&&!strcmp(r.reason,"MOVE"));
    assert(c.goalActive()&&c.goalKind()==GoalMove&&c.goalId()==7);
    // 300 mm at the measured 19.7104 counts/mm, and a positive base PWM for a forward move.
    assert(c.yawTargetCounts()==int32_t(lroundf(300.0f*COUNTS_PER_MM)));
    assert(c.yawBasePwm()==60);
    assert(c.yawRun()&&c.yawHeadingRelative());
    assert(c.goalCount()==1&&c.goalIndex()==0);
    // A second goal while one is running is refused, whatever its id.
    r=request(c,"M1 1 1 2 MOVE 100 60 8",20);
    assert(!r.ok&&!strcmp(r.reason,"TARGET_ACTIVE"));
    // The same id is not a second goal: it is a retry, and it is answered as one.
    r=request(c,"M1 1 1 3 MOVE 300 60 7",30);
    assert(r.ok&&!strcmp(r.reason,"GOAL_RUNNING"));
    assert(c.goalCount()==1);
    request(c,"M1 1 1 4 STOP",40);
    stopped(c);
  }
  // ---- a reverse move puts the sign on the base PWM, not on the counts -------------------------
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    assert(request(c,"M1 1 1 1 MOVE -500 60",10).ok);
    assert(c.yawTargetCounts()<0&&c.yawBasePwm()==-60);
    request(c,"M1 1 1 2 STOP",20);
  }
  // ---- the link dies; the goal does not --------------------------------------------------------
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    assert(request(c,"M1 70 1 1 HELLO",0).ok);
    assert(request(c,"M1 70 1 2 MOVE 1000 60 11",10).ok);
    // 1000 mm at 60 PWM is ~12 s of motion; the goal's own budget covers it.
    for(uint32_t t=20;t<=9000;t+=20) c.tick(t);
    assert(c.goalActive());
    assert(c.session()==0);            // the session was retired, not the goal
    // A reconnect is a new session and is accepted; it does not need a TAKEOVER and it does not
    // cancel anything.
    Reply r=request(c,"M1 80 1 1 HELLO",9010);
    assert(r.ok&&!strcmp(r.reason,"HELLO"));
    assert(c.goalActive());
    // Re-sending the same goal after the reconnect is the dangerous case: it must read the result,
    // not start the metre again.
    r=request(c,"M1 80 1 2 MOVE 1000 60 11",9020);
    assert(r.ok&&!strcmp(r.reason,"GOAL_RUNNING"));
    assert(c.goalIndex()==0&&c.goalCount()==1);
    // STOP still works, from the new session, and records that it was a stop.
    r=request(c,"M1 80 1 3 STOP",9030);
    assert(r.ok&&!strcmp(r.reason,"STOP"));
    assert(!c.goalActive());
    assert(!strcmp(c.lastGoal().reason,"STOPPED"));
    assert(c.lastGoal().id==11);
    stopped(c);
    // And the cached result is still readable afterwards - and is not ok, because it was cut.
    r=request(c,"M1 80 1 4 MOVE 1000 60 11",9040);
    assert(r.ok&&!strcmp(r.reason,"GOAL_CACHED"));
    assert(!c.lastGoal().ok);
  }
  // ---- the goal's own deadline still ends it ---------------------------------------------------
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    assert(request(c,"M1 1 1 1 ROT 90",10).ok);      // budget 4000 + 90*50 = 8500 ms
    for(uint32_t t=20;t<=8700;t+=20) c.tick(t);
    assert(!c.goalActive());
    assert(!strcmp(c.lastGoal().reason,"GOAL_EXPIRED"));
    stopped(c);
  }
  // ---- a plan advances on the board ------------------------------------------------------------
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    Reply r=request(c,"M1 1 1 1 TASK 42 3 M100/60 T-90 M50/60",10);
    assert(r.ok&&!strcmp(r.reason,"TASK"));
    assert(c.goalCount()==3&&c.goalIndex()==0);
    assert(c.goalKind()==GoalMove&&c.yawBasePwm()==60);
    assert(c.yawTargetCounts()==int32_t(lroundf(100.0f*COUNTS_PER_MM)));
    // Segment one ends: the board loads segment two by itself.
    assert(c.planAdvance(true,1000));
    assert(c.goalIndex()==1&&c.goalKind()==GoalTurn&&c.yawTargetDeg()==-90.0f);
    assert(c.planAdvance(true,2000));
    assert(c.goalIndex()==2&&c.goalKind()==GoalMove&&c.yawBasePwm()==60);
    assert(!c.planAdvance(true,3000));      // nothing left; the caller finishes the goal
    c.yawFinished("RUN_DONE");
    assert(!c.goalActive());
    assert(c.lastGoal().segments==3&&c.lastGoal().ok);
  }
  // Adjacent same-direction MOVE segments at one PWM run as one segment; boundaries and turns stay.
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    Reply r=request(c,"M1 1 1 20 TASK 42 5 M100/60 M100/60 M-50/60 M50/60 M150/61",10);
    assert(r.ok&&!strcmp(r.reason,"TASK"));
    assert(c.goalCount()==4);
    assert(c.goalKind()==GoalMove&&c.yawTargetCounts()==int32_t(lroundf(200.0f*COUNTS_PER_MM)));
    assert(c.planAdvance(true,1000));
    assert(c.goalKind()==GoalMove&&c.yawBasePwm()==-60);
    assert(c.planAdvance(true,2000));
    assert(c.goalKind()==GoalMove&&c.yawBasePwm()==60);
    assert(c.planAdvance(true,3000));
    assert(c.goalKind()==GoalMove&&c.yawBasePwm()==61);
    request(c,"M1 1 1 21 STOP",3010);
    stopped(c);
  }
  // Merge respects the original per-segment bound; a legal pair over 30000 remains two motions.
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    // Under the 10-minute whole-goal limit, two 15 m runs exceed the bound.
    // Do not let an accepted long-distance merge hide this deadline violation.
    assert(!request(c,"M1 1 1 22 TASK 42 2 M15000/60 M15000/60",10).ok);
    assert(!c.goalActive()); stopped(c);
    request(c,"M1 1 1 23 STOP",20); stopped(c);
    assert(request(c,"M1 1 1 24 TASK 43 2 M10000/60 M10000/60",30).ok);
    assert(c.goalCount()==1&&c.yawTargetCounts()==int32_t(lroundf(20000.0f*COUNTS_PER_MM)));
    request(c,"M1 1 1 25 STOP",40); stopped(c);
  }
  // ---- arcs and validation ---------------------------------------------------------------------
  {
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    // 500 mm radius, 90 deg: length = 0.7854 m, i.e. 785.4 mm of wheel travel.
    assert(request(c,"M1 1 1 1 ARC 500 90 60 21",10).ok);
    assert(c.yawArc()&&c.yawBasePwm()==60);
    assert(c.yawTargetCounts()==int32_t(lroundf(785.398f*COUNTS_PER_MM)));
    request(c,"M1 1 1 2 STOP",20);
    // Out-of-range requests are refused at the parser, and a refusal never leaves motion behind.
    struct { const char* line; } bad[]={
      {"M1 1 1 3 ARC 20 90 60"},        // radius below the floor
      {"M1 1 1 4 ARC 500 0 60"},        // no angle
      {"M1 1 1 5 MOVE 0 60"},           // no distance
      {"M1 1 1 6 MOVE 300 20"},         // below the rolling floor
      {"M1 1 1 7 ROT 400"},             // beyond one turn
      {"M1 1 1 8 TASK 42 2 M100/60"},   // plan arity disagrees with the count
      {"M1 1 1 10 TASK 42 1 X100/60"},  // unknown segment kind
      {"M1 1 1 11 TASK 0 1 M100/60"},   // zero id cannot be deduplicated
    };
    for(auto& b:bad){Reply r=request(c,b.line,30);assert(!r.ok);stopped(c);}
  }
  // ---- one slipping wheel is not a divergence --------------------------------------------------
  {
    // The right-rear wheel was measuring double on 2026-10-28; the median is still the distance.
    const int32_t start[4]={0,0,0,0};
    int32_t now[4]={1000,1010,1005,2000};int32_t travel=0;
    assert(yawctl::runTravel(start,now,travel));assert(travel>995&&travel<1015);
    // A dead wheel is the same story from the other end.
    now[0]=0;now[1]=1010;now[2]=1005;now[3]=1015;
    assert(yawctl::runTravel(start,now,travel));assert(travel>995&&travel<1015);
    // Two wheels on the same side disagreeing is the case where the median means nothing.
    now[0]=1000;now[1]=1010;now[2]=4000;now[3]=2000;
    assert(!yawctl::runTravel(start,now,travel));
  }
  // ---- the Wi-Fi framing is W1, and a goal says so ----------------------------------------------
  {
    // Found on hardware, not here: /api/motion synthesised "M1 ..." and executeWifi() refused it as
    // MALFORMED, because the transport tag is how the Wi-Fi parser keeps the two framings apart.
    // The mobile client therefore saw a board that accepted nothing while serial accepted the same
    // words. Both halves are pinned: W1 a goal, M1 the same goal, refused.
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    char m1[]="M1 1 1 1 MOVE 300 60 7";
    assert(!c.executeWifi(m1,10).ok);
    assert(!c.goalActive());
    char w1[]="W1 1 1 1 MOVE 300 60 8";
    assert(c.executeWifi(w1,20).ok);
    assert(c.goalActive()&&c.goalId()==8);
    char stop[]="W1 1 1 2 STOP";
    assert(c.executeWifi(stop,30).ok);
    stopped(c);
  }
  // ---- the two signs of an arc are independent --------------------------------------------------
  {
    // Sweep picks the side, PWM picks the direction of travel. Tying the count sign to the sweep
    // made a right-hand arc drive backwards, which is invisible until someone asks for one.
    Controller c(output,true,80,40,250);
    c.yawInterface([](){return true;});
    assert(request(c,"M1 1 1 1 ARC 500 -90 60 31",10).ok);
    assert(c.yawTargetCounts()>0);          // right sweep, forward travel
    assert(c.yawBasePwm()==60);
    request(c,"M1 1 1 2 STOP",20);
    assert(request(c,"M1 1 1 3 ARC 500 90 -60 32",30).ok);
    assert(c.yawTargetCounts()<0);          // left sweep, reverse travel
    assert(c.yawBasePwm()==-60);
    request(c,"M1 1 1 4 STOP",40);
    // A reverse arc is still bounded by the same budget as a forward one.
    assert(!request(c,"M1 1 1 5 ARC 500 90 -10 33",50).ok);
    stopped(c);
    assert(request(c,"M1 1 1 6 TASK 34 2 A500/90/-60 T-45",60).ok);
    assert(c.yawArc() && c.yawBasePwm()==-60);
    request(c,"M1 1 1 7 STOP",70);
  }
  // A 16-arc plan is longer than the legacy HTTP/serial control frame.
  // Its 16 independent results must be retained in order, without the host advancing them.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    char longTask[449]="M1 1 1 1 TASK 920 16";
    for(int i=0;i<16;++i) strcat(longTask," A500/15/60");
    assert(strlen(longTask)>192);
    assert(request(c,longTask,10).ok);
    assert(c.goalCount()==16 && c.goalIndex()==0);
    for(int i=0;i<16;++i) {
      c.goalProgress(1000+i*20,0.5f,0,1000);
      if(i<15) assert(c.planAdvance(true,1000+i*100,"ARC_DONE"));
      else assert(!c.planAdvance(true,2600,"ARC_DONE"));
    }
    c.yawFinished("ARC_DONE");
    const GoalResult& gr=c.lastGoal();
    assert(gr.ok && gr.segments==16 && gr.completed==16 && gr.recorded==16);
    assert(gr.failedSegment==0 && gr.detail[15].ok && gr.detail[15].kind==GoalArc);
  }
  // One failed segment terminates the whole plan; all later segments stay unrecorded.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    char plan[449]="M1 1 1 1 TASK 921 16";
    for(int i=0;i<16;++i) strcat(plan,i%2?" M100/60":" T90");
    assert(request(c,plan,10).ok);
    for(int i=0;i<4;++i) {
      c.goalProgress(500,0.1f,0,250);
      assert(c.planAdvance(true,100+i*250,"SEGMENT_DONE"));
    }
    c.goalProgress(100,4.0f,0,400);
    assert(!c.planAdvance(false,1250,"RUN_SHORT"));
    assert(c.goalIndex()==4);
    c.yawFinished("RUN_SHORT");stopped(c);
    const GoalResult& gr=c.lastGoal();
    assert(!gr.ok && gr.recorded==5 && gr.completed==4 && gr.failedSegment==5);
    assert(!gr.detail[4].ok && !strcmp(gr.detail[4].reason,"RUN_SHORT"));
    assert(gr.detail[5].kind==GoalNone);
  }
  // A goal ID is not a sufficient key for a different motion plan.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    assert(request(c,"M1 1 1 1 MOVE 100 60 800",10).ok);
    Reply conflict=request(c,"M1 1 1 2 MOVE 200 60 800",20);
    assert(!conflict.ok && !strcmp(conflict.reason,"GOAL_ID_CONFLICT"));
    assert(c.goalActive() && c.goalId()==800);
    Reply repeat=request(c,"M1 1 1 3 MOVE 100 60 800",30);
    assert(repeat.ok && !strcmp(repeat.reason,"GOAL_RUNNING"));
    c.externalStop();stopped(c);
  }
  // ---- the goal execution token: one accepted execution, nothing else --------------------------
  // goalExecutionToken() is what the on-board L2 probe records when it starts (FM1828ReactiveProbe
  // refuses token 0 as "no goal") and re-checks every tick, stopping with GOAL_CHANGED when the
  // board's token is no longer the one it began under. So what is pinned here is: 0 before the first
  // goal, exactly one advance per accepted MOVE/ROT/ARC/TASK, no advance for a retry, a refusal, a
  // STOP, manual traffic, a session/epoch change or a plan segment, and never 0 afterwards, the
  // uint32 wrap included.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    assert(sizeof c.goalExecutionToken()==sizeof(uint32_t)); // 2^32 acceptances before a wrap, not 2^16
    assert(c.goalExecutionToken()==0);                       // nothing accepted yet
    assert(request(c,"M1 1 1 1 MOVE 100 60 401",10).ok);
    assert(c.goalActive() && c.goalExecutionToken()==1);
    // The same id while it runs is a retry of that execution, not a second execution.
    Reply r=request(c,"M1 1 1 2 MOVE 100 60 401",20);
    assert(r.ok && !strcmp(r.reason,"GOAL_RUNNING") && c.goalExecutionToken()==1);
    // A refusal never reaches armGoalRing: an id conflict, a second id beside the running one and a
    // malformed motion all leave the token where it was.
    r=request(c,"M1 1 1 3 MOVE 200 60 401",30);
    assert(!r.ok && !strcmp(r.reason,"GOAL_ID_CONFLICT") && c.goalExecutionToken()==1);
    r=request(c,"M1 1 1 4 MOVE 200 60 402",40);
    assert(!r.ok && !strcmp(r.reason,"TARGET_ACTIVE") && c.goalActive() && c.goalExecutionToken()==1);
    r=request(c,"M1 1 1 5 MOVE 0 60 403",50);
    assert(!r.ok && c.goalActive() && c.goalExecutionToken()==1); // refused frame, running goal intact
    // STOP ends the execution; reading the cached result afterwards is a read, not a new execution.
    assert(request(c,"M1 1 1 6 STOP",60).ok && !c.goalActive() && c.goalExecutionToken()==1);
    r=request(c,"M1 1 1 7 MOVE 100 60 401",70);
    assert(r.ok && !strcmp(r.reason,"GOAL_CACHED") && c.goalExecutionToken()==1);
    // A plan longer than the whole-goal deadline is rejected by acceptGoal before armGoalRing.
    r=request(c,"M1 1 1 8 MOVE 30000 60 409",80);
    assert(!r.ok && !strcmp(r.reason,"GOAL_REJECTED") && c.goalExecutionToken()==1);
    // Manual authority is not an execution: HELLO, ARM, a DRIVE and the stick release all leave the
    // count alone, and a live manual lease turns a goal into an OWNER_DRIVING refusal without one.
    assert(request(c,"M1 70 1 1 HELLO",90).ok && c.goalExecutionToken()==1);
    assert(request(c,"M1 70 1 2 ARM",100).ok && c.goalExecutionToken()==1);
    assert(request(c,"M1 70 1 3 DRIVE 40 40 200",110).ok && c.goalExecutionToken()==1);
    assert(request(c,"M1 70 1 4 DRIVE 0 0 200",120).ok && c.goalExecutionToken()==1);
    assert(request(c,"M1 70 1 5 DRIVE 40 40 200",130).ok && c.goalExecutionToken()==1);
    r=request(c,"M1 1 1 6 MOVE 100 60 410",140);
    assert(!r.ok && !strcmp(r.reason,"OWNER_DRIVING") && c.goalExecutionToken()==1);
    assert(request(c,"M1 70 1 7 STOP",150).ok && c.goalExecutionToken()==1);
    // Every accepted kind advances exactly once; a TASK of three motions is one execution.
    assert(request(c,"M1 1 1 8 ROT 90 404",160).ok && c.goalExecutionToken()==2);
    assert(request(c,"M1 1 1 9 STOP",170).ok && c.goalExecutionToken()==2);
    assert(request(c,"M1 1 1 10 ARC 500 90 60 405",180).ok && c.goalExecutionToken()==3);
    assert(request(c,"M1 1 1 11 STOP",190).ok && c.goalExecutionToken()==3);
    assert(request(c,"M1 1 1 12 TASK 406 3 M100/60 T-90 M50/60",200).ok && c.goalExecutionToken()==4);
    assert(c.planAdvance(true,210) && c.goalExecutionToken()==4);
    assert(c.planAdvance(true,220) && c.goalExecutionToken()==4);
    assert(!c.planAdvance(true,230) && c.goalExecutionToken()==4);
    assert(request(c,"M1 1 1 13 STOP",240).ok && c.goalExecutionToken()==4);
    // A HELLO with a newer session epoch is a transport fact: it neither ends nor restarts the goal.
    assert(request(c,"M1 1 1 14 MOVE 100 60 407",250).ok && c.goalExecutionToken()==5);
    assert(request(c,"M1 70 2 15 HELLO",260).ok && c.goalActive() && c.goalExecutionToken()==5);
    assert(request(c,"M1 70 2 16 STOP",270).ok && c.goalExecutionToken()==5);
    stopped(c);
  }
  // ---- a long run of accepted goals advances the token strictly by one -------------------------
  // More than 2^16 acceptances: a token accidentally narrowed to 16 bits (or reset by a ring index)
  // would wrap or repeat inside this loop, and a reset on any of the paths above would show as a
  // repeated value.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    const uint32_t goals=70000;
    for(uint32_t i=0;i<goals;++i) {
      char line[48];snprintf(line,sizeof line,"M1 1 1 %u MOVE 100 60 %u",2*i+1,1000+i);
      assert(request(c,line,20+20*i).ok);
      assert(c.goalActive() && c.goalExecutionToken()==i+1);
      snprintf(line,sizeof line,"M1 1 1 %u STOP",2*i+2);
      assert(request(c,line,30+20*i).ok && !c.goalActive());
      assert(c.goalExecutionToken()==i+1 && c.goalExecutionToken()!=0);
    }
    assert(c.goalExecutionToken()==goals);
  }
  // ---- the uint32 wrap of the token skips 0 ---------------------------------------------------
  // 0 is the probe's "no goal", so armGoalRing must skip it when ++ lands on it. Accepting 2^32 goals
  // is not a runnable test, which is why the counter is placed just below the boundary through the
  // test-only access window opened at the top of this file.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    c.goalExecutionToken_=0xFFFFFFFFu;
    assert(request(c,"M1 1 1 1 MOVE 100 60 501",10).ok && c.goalActive());
    assert(c.goalExecutionToken()==1);                        // 0 skipped, never a "no goal" token
    assert(request(c,"M1 1 1 2 STOP",20).ok && c.goalExecutionToken()==1);
    c.goalExecutionToken_=0xFFFFFFFEu;
    assert(request(c,"M1 1 1 3 MOVE 100 60 502",30).ok);
    assert(c.goalExecutionToken()==0xFFFFFFFFu);               // the last ordinary value
    assert(request(c,"M1 1 1 4 STOP",40).ok && c.goalExecutionToken()==0xFFFFFFFFu);
    assert(request(c,"M1 1 1 5 MOVE 100 60 503",50).ok);
    assert(c.goalExecutionToken()==1);                        // wrap arrives and skips 0 again
    stopped(c);
  }
  // A plan with an estimated duration above 10 minutes is refused, not clamped.
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    assert(!request(c,"M1 1 1 1 MOVE 30000 60 950",10).ok);
    assert(!c.goalActive());stopped(c);
  }
  // ---- B4b-03: an id whose receipt has been evicted cannot restart after a late retry ----------
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    for(int i=0;i<5;++i) {
      char line[48];snprintf(line,sizeof line,"M1 1 1 %d MOVE 100 60 %d",i+1,700+i);
      assert(request(c,line,100+i*50).ok);c.yawFinished("RUN_DONE");
    }
    assert(c.findGoal(700)==nullptr); // four-entry ring: 700 was evicted by 704
    Reply replay=request(c,"M1 1 1 6 MOVE 100 60 700",400);
    assert(!replay.ok && !strcmp(replay.reason,"GOAL_REPLAY_EXPIRED") && !c.goalActive());
    Reply aba=request(c,"M1 1 1 7 MOVE 200 60 700",410);
    assert(!aba.ok && !strcmp(aba.reason,"GOAL_ID_CONFLICT") && !c.goalActive());
    // After the bounded window the id is free again (an App restart with a low counter must not be
    // blocked forever). The old result is still gone, so this is a genuinely new motion.
    Reply later=request(c,"M1 1 1 8 MOVE 100 60 700",11000);
    assert(later.ok && c.goalActive());c.yawFinished("RUN_DONE");
    stopped(c);
  }
  // ---- B4b-10: a second transport may not preempt a live owner with a finite goal --------------
  {
    Controller c(output,true,80,40,250);c.yawInterface([](){return true;});
    assert(wifiRequest(c,"W1 70 1 1 HELLO",10).ok && c.session()==70);
    Reply usb=request(c,"M1 1 1 1 MOVE 100 60 123",20); // source 3 while Wi-Fi owns
    assert(!usb.ok && !strcmp(usb.reason,"OWNER_BUSY") && !c.goalActive());
    assert(wifiRequest(c,"W1 70 1 2 MOVE 100 60 124",30).ok && c.goalActive()); // same transport
    assert(wifiRequest(c,"W1 70 1 3 STOP",40).ok);stopped(c);
  }
  puts("PASS: goal acceptance without a session, idempotent retry, link loss, STOP, deadline, plans, arcs, execution token");
}
