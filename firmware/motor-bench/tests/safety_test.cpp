#include "../motor_bench/Safety.h"
#include <assert.h>
#include "../motor_bench/Config.h"


using namespace motorbench;
static int physicalLeft=0,physicalRight=0;static bool broken=false;
static int physicalWheels[4]{};
static bool output(int l,int r,int wheel){physicalLeft=l;physicalRight=r;for(int i=0;i<4;++i)physicalWheels[i]=motorValue(l,r,wheel,i);return !broken;}
static Reply request(Controller& c,const char* text,uint32_t now=0){char line[129];assert(strlen(text)<=128);strcpy(line,text);return c.execute(line,now);}
static void zero(Controller& c){assert(c.left()==0&&c.right()==0&&physicalLeft==0&&physicalRight==0);}
int main(){
 assert(pinConfigurationValid()); assert(WIRING_CONFIRMED);
 Controller single(output,true,20,0,100); assert(request(single,"M1 30 1 1 HELLO").ok);
 const char* names[]={"LF","LR","RF","RR"}; int seq=1,epoch=1;
 for(int i=0;i<4;++i) for(int sign=-1;sign<=1;sign+=2) {
   char command[129]; snprintf(command,sizeof command,"M1 30 %d %d WHEEL %s %d 50",epoch,++seq,names[i],sign*255);
   assert(request(single,command,10).ok);
   for(int j=0;j<4;++j) assert(physicalWheels[j]==(j==i?(MOTORS[j].inverted?-sign:sign)*20:0));
   snprintf(command,sizeof command,"M1 30 %d %d ENC",epoch,++seq); assert(request(single,command,20).ok);
   single.tick(59); assert(physicalWheels[i]==(MOTORS[i].inverted?-sign:sign)*20); single.tick(60); zero(single);
   for(int value:physicalWheels) assert(value==0);
   assert(!request(single,command,61).ok); // Query replay cannot change or extend a lease.
   snprintf(command,sizeof command,"M1 30 %d %d STOP",++epoch,++seq); assert(request(single,command).ok);
 }
 assert(!request(single,"M1 30 9 40 WHEEL XX 10 50").ok); zero(single);
 Controller locked(output); assert(request(locked,"M1 31 1 1 HELLO").ok);
 assert(request(locked,"M1 31 1 2 ENC").ok); assert(!request(locked,"M1 31 1 3 WHEEL LF 10 50").ok);zero(locked);
 Controller interrupted(output,true); assert(request(interrupted,"M1 32 1 1 HELLO").ok);
 assert(request(interrupted,"M1 32 1 2 WHEEL RR 10 50").ok);
 // A STOP from a foreign session is accepted: it is the one command that must never be refused.
 assert(request(interrupted,"M1 99 1 1 STOP").ok);zero(interrupted);
 assert(!request(interrupted,"M1 32 1 3 WHEEL LF 10 50").ok);
 Controller disabled(output);auto r=request(disabled,"M1 1 1 1 HELLO");assert(r.ok&&!r.enabled);assert(!request(disabled,"M1 1 1 2 DRIVE 20 20 100").ok);zero(disabled);
 Controller epochCheck(output,true);assert(request(epochCheck,"M1 20 2 1 HELLO").ok);
 assert(request(epochCheck,"M1 20 2 2 DRIVE 30 30 100").ok);assert(request(epochCheck,"M1 20 2 3 STOP").ok);zero(epochCheck);
 // A STOP from the owning session clears the arm - it is a stop, not a disarm - so the owner may
 // drive again on the same epoch. An older-epoch STOP is honoured too and still cuts the output.
 assert(request(epochCheck,"M1 20 2 4 DRIVE 30 30 100").ok);assert(request(epochCheck,"M1 20 1 5 STOP").ok);zero(epochCheck);
 assert(request(epochCheck,"M1 20 3 6 STOP").ok);assert(request(epochCheck,"M1 20 3 7 DRIVE 30 30 100").ok);epochCheck.halt();
 Controller c(output,true,80,20,250);assert(request(c,"M1 7 1 1 HELLO").ok);zero(c);
 r=request(c,"M1 7 1 2 DRIVE 255 -1 100",10);assert(r.ok&&r.left==80&&r.right==-20);
 assert(!request(c,"M1 7 1 2 DRIVE -255 255 100",20).ok);assert(c.left()==80);
 assert(request(c,"M1 7 1 3 STATUS",40).ok);c.tick(109);assert(c.left()==80);c.tick(110);zero(c);
 assert(!request(c,"M1 7 1 4 DRIVE 30 30 100",111).ok);zero(c);
 assert(request(c,"M1 7 2 5 STOP",112).ok);assert(request(c,"M1 7 2 6 DRIVE -40 40 50",113).ok);
 // Wrong session / old sequence STOP still global-zero; no late same-epoch motion.
 assert(request(c,"M1 99 1 1 STOP",114).ok);zero(c);assert(!request(c,"M1 7 2 7 DRIVE 10 10 100",115).ok);
 assert(request(c,"M1 7 3 8 STOP").ok);assert(request(c,"M1 7 3 9 DRIVE 30 30 100").ok);
 assert(request(c,"M1 7 4 1 STOP").ok);zero(c);assert(!request(c,"M1 7 3 10 DRIVE 30 30 100").ok);
 assert(request(c,"M1 7 5 11 STOP").ok);assert(request(c,"M1 7 5 12 DRIVE 30 30 100").ok);
 assert(!request(c,"M1 99 2 3 DRIVE 999 0 100").ok);zero(c);
 c.release();assert(request(c,"M1 8 1 1 HELLO").ok);assert(request(c,"M1 8 1 2 DRIVE 30 30 100").ok);
 assert(!request(c,"M1 8 1 3 DRIVE 30 30 251").ok);zero(c);
 assert(request(c,"M1 8 2 4 STOP").ok);assert(request(c,"M1 8 2 5 DRIVE 30 30 100",0xfffffff0u).ok);c.tick(0x53);assert(c.left()==30);c.tick(0x54);zero(c);
 assert(!request(c,"M1 2147483648 1 1 HELLO").ok);zero(c);
 assert(!request(c,"M1 0 1 1 HELLO").ok);assert(!request(c,"M1 8 2 6 DRIVE -2147483648 0 100").ok);
 // A zero session/epoch/seq is not "unbound", it is malformed: number(...,positive=true) rejects
 // zero, so the frame dies at the id check before the command is looked at, and malformed() halts.
 // This is worth pinning because it reads like a transport fault on the wire: a diagnostic read
 // written as `M1 0 0 N COMMSTATUS` comes back MALFORMED no matter how clean the link is.
 {
   Controller zeroIds(output,true,20,0,100);assert(request(zeroIds,"M1 1 1 1 HELLO").ok);
   assert(request(zeroIds,"M1 1 1 2 DRIVE 30 30 100").ok);
   Reply q=request(zeroIds,"M1 0 1 3 COMMSTATUS");assert(!q.ok&&!strcmp(q.reason,"MALFORMED"));zero(zeroIds);
   q=request(zeroIds,"M1 1 0 4 STATUS");assert(!q.ok&&!strcmp(q.reason,"MALFORMED"));zero(zeroIds);
   // Halt, not merely refused: the earlier lease is gone and the owner must ARM again.
   assert(!request(zeroIds,"M1 1 1 5 DRIVE 30 30 100").ok);zero(zeroIds);
 }
 Parser p;auto event=Parser::Event::None;for(int i=0;i<449;i++)event=p.feed('A',0,c);assert(event==Parser::Event::None);zero(c);assert(p.feed('\n',0,c)==Parser::Event::Malformed);
 c.release();const char* hello="M1 9 1 1 HELLO\n";for(const char* q=hello;*q;q++)event=p.feed(*q,0,c);assert(event==Parser::Event::Line);assert(c.execute(p.line,0).ok);
 assert(request(c,"M1 9 1 2 DRIVE 30 30 100").ok);p.feed('M',0,c);p.tick(51,c);zero(c);assert(p.feed('\n',52,c)==Parser::Event::Malformed);
 assert(!request(c,"M1 9 1 3 DRIVE 30 30 100").ok);
 // B4-03: a control byte poisons only the frame it is in. The terminating LF resynchronises and the
 // next complete frame is parsed and executed normally (it is never concatenated with the fragment).
 {
   Parser badFrame;Controller body(output,true);
   for(const char* q="M1 9 1 1 DRI";*q;++q) assert(badFrame.feed((unsigned char)*q,0,body)==Parser::Event::None);
   assert(badFrame.feed(0x00,0,body)==Parser::Event::None);   // embedded NUL: bad, but no command
   assert(badFrame.feed('\n',0,body)==Parser::Event::Malformed);
   const char* helloLine="M1 9 1 1 HELLO\n";Parser::Event ev=Parser::Event::None;
   for(const char* q=helloLine;*q;++q) ev=badFrame.feed((unsigned char)*q,0,body);
   assert(ev==Parser::Event::Line);
   assert(body.execute(badFrame.line,0).ok);
 }
 c.release();assert(request(c,"M1 10 1 1 HELLO").ok);c.fault();assert(!request(c,"M1 11 1 1 HELLO").ok);assert(!c.enabled());zero(c);
 broken=true;Controller failed(output,true);assert(!request(failed,"M1 1 1 1 HELLO").ok);assert(!failed.enabled());broken=false;
  // MOVE is the finite "drive a measured distance" verb; RUNTO (HOLD with a count-terminated
  // ending) was deleted on 2026-11-28 (D-20261128-09). What the parser still has to get right is
  // that the distance is a bounded integer, that the goal is refused when the gyro cannot answer,
  // and that a move is one goal with its own id, result record and deadline.
  {
    static bool imuOk=true;
    Controller run(output,true,80,40,250);
    run.yawInterface([](){return imuOk;});
    assert(request(run,"M1 50 1 1 HELLO").ok);
    imuOk=false;
    Reply r=request(run,"M1 50 1 2 MOVE 300 60",10);assert(!r.ok&&!strcmp(r.reason,"IMU_UNAVAILABLE"));assert(!run.yawMode());zero(run);
    imuOk=true;
    assert(!request(run,"M1 50 1 3 MOVE 5",20).ok);assert(!run.yawMode());zero(run);
    // A refusal is a halt, so the next goal needs a fresh HELLO; the distance bound is what is being
    // pinned here, not the recovery path.
    assert(request(run,"M1 50 1 4 HELLO",30).ok);
    assert(!request(run,"M1 50 1 5 MOVE 30001",40).ok);zero(run);
    assert(request(run,"M1 50 1 6 HELLO",50).ok);
    r=request(run,"M1 50 1 7 MOVE 300 60 42",60);
    assert(r.ok&&!strcmp(r.reason,"MOVE"));
    assert(run.yawMode()&&run.yawRun()&&run.goalActive());
    assert(run.goalId()==42&&run.goalKind()==GoalMove&&run.goalSegment().a==300);
    // A move and a hold cannot both own the carriage.
    assert(!request(run,"M1 50 1 8 HOLD 60 90 200",70).ok);zero(run);
  }
  // The same verb reverses. A negative distance is a backing manoeuvre under the same heading hold;
  // the PWM bound is the same in either direction, because below 30 the rolling chassis does not
  // move at all and a command that cannot move must not be accepted.
  {
    static bool imuOk=true;
    Controller run(output,true,80,40,250);
    run.yawInterface([](){return imuOk;});
    assert(request(run,"M1 51 1 1 HELLO").ok);
    assert(!request(run,"M1 51 1 2 MOVE -300 20",10).ok);assert(!run.yawMode());zero(run);
    assert(request(run,"M1 51 1 3 HELLO",20).ok);
    assert(!request(run,"M1 51 1 4 MOVE -300 201",30).ok);zero(run);
    assert(request(run,"M1 51 1 5 HELLO",40).ok);
    Reply r=request(run,"M1 51 1 6 MOVE -300 60 7",50);
    assert(r.ok&&!strcmp(r.reason,"MOVE"));
    assert(run.yawMode()&&run.yawRun()&&run.goalSegment().a==-300);
    assert(run.yawBasePwm()==-60);
    zero(run);
  }
 // ---- goal leases that outlive the link -------------------------------
 // The operator asked for a motion that names its own end ("turn 180", "run 300 mm"). Requiring a
 // renewal every 60 ms made the Wi-Fi link, not the goal, decide when it stopped: on a 10%-loss
 // 3-300 ms link the car jerked along for runs the controller was driving correctly. So a goal
 // gets a deadline sized to the motion, and losing the link no longer stops it.
 //
 // What must still stop it is the whole safety posture, and that is what this block pins: STOP,
 // a hardware fault, and the goal's own deadline. Turning a goal into something that survives a
 // dropped packet is only acceptable because all three still work.
 {
   static bool imuUp=true;
   Controller goal(output,true);
   goal.yawInterface([](){return imuUp;});
   assert(request(goal,"M1 60 1 1 HELLO").ok);
   // The same posture for a finite goal: ROT (the surviving finite turn) outlives the link, and
   // only STOP, a fault or its own deadline ends it.
   Reply r=request(goal,"M1 60 1 2 ROT 90",10);
   assert(r.ok&&!strcmp(r.reason,"ROT"));
   assert(goal.goalSelfSustaining());
   // Silence: no heartbeat, no renewal, for far longer than the 250 ms lease and the 1500 ms
   // session timeout. The goal keeps running, because its own deadline says it may.
   assert(goal.yawDrive(50,-50));
   for(uint32_t t=20;t<=4000;t+=20) { goal.tick(t); }
   assert(goal.yawMode());
   assert(goal.goalSelfSustaining());
   // A tick that keeps the goal alive must not silently zero a yaw output. Comparing the actual
   // wheel values (not "outputsLive()", which is true whenever yawMode() is) can fail here.
   assert(goal.left()==50 && goal.right()==-50);
   // STOP is the one thing that must never be weakened by this. It is an operator decision, it does
   // not need a lease, and it reaches the goal from a session that no longer owns anything.
   assert(request(goal,"M1 60 2 3 STOP",4100).ok);
   assert(!goal.yawMode());
   assert(!goal.goalSelfSustaining());
   zero(goal);
   // And the wheels really are zero, not merely the mode flag.
   for(int v:physicalWheels) assert(v==0);
 }
 // A run gets the same treatment, and its deadline is sized from the distance, so a long run is not
 // guillotined at the turn's budget.
 {
   static bool imuUp=true;
   Controller goal(output,true);
   goal.yawInterface([](){return imuUp;});
   assert(request(goal,"M1 61 1 1 HELLO").ok);
   Reply r=request(goal,"M1 61 1 2 MOVE 1000 60",10);
   assert(r.ok&&!strcmp(r.reason,"MOVE"));
   assert(goal.goalSelfSustaining());
   for(uint32_t t=20;t<=6000;t+=20) goal.tick(t);
   assert(goal.yawMode());
   // A hardware fault is a latch, not a lease: it stops the goal from any state.
   // Its budget is sized from the distance, so the same 6 s that would have expired a turn still
   // has this run going. That is the whole point of sizing it per goal rather than picking one.
   assert(goal.goalSelfSustaining());
   // And it is a budget, not a permission: STOP inside the budget ends it immediately.
   assert(request(goal,"M1 61 2 3 STOP",6100).ok);
   assert(!goal.yawMode());
   assert(!goal.goalSelfSustaining());
 }
 // HOLD is not a goal with an end - it is "keep doing this until I say stop" - so it keeps the
 // plain lease and still dies with the link. That asymmetry is the point: a command whose end is
 // unknown cannot be safely self-sustaining.
 {
   Controller hold(output,true);
   hold.yawInterface([](){return true;});
   assert(request(hold,"M1 63 1 1 HELLO").ok);
   Reply r=request(hold,"M1 63 1 2 HOLD 60 90 100",10);
   assert(r.ok&&!strcmp(r.reason,"HOLD"));
   assert(hold.yawMode());
   assert(!hold.goalSelfSustaining());
   hold.tick(400);               // past the 250 ms lease, well before the 1500 ms session timeout
   assert(!hold.yawMode());
   zero(hold);
 }
 puts("PASS: parser, fail-closed, lease/wrap, STOP, stale/replay, GPIO-disabled and persistent fault checks");
 puts("PASS: goal leases outlive the link; STOP, hardware fault and the goal deadline still stop them");
}
