#include "../motor_bench/Config.h"
#include "../motor_bench/Safety.h"
#include "../motor_bench/Hil.h"
#include "../motor_bench/CountFields.h"
#include <assert.h>
#include <string.h>
#include <stdio.h>
#include <math.h>

using namespace motorbench;

// Same value as Encoders.h ENCODER_MAX_SAMPLE_AGE_MS, which cannot be included on the host.
static constexpr uint32_t ENCODER_MAX_SAMPLE_AGE_MS=50;

// The test rig mirrors motor_bench.ino: one encoder array, one Hil, one Chassis.
struct Rig {
  wheelspeed::Chassis chassis;
  Hil hil;
  int sampled[4]{};int32_t counts[4]{};
  bool sampledValid[4]{true,true,true,true}, valid[4]{true,true,true,true};
  int pwm[4]{};
  wheelspeed::Fault faultAtHilOn[4]{};
};
static Rig* rig=nullptr;

static bool output(int left,int right,int wheel) {
  rig->chassis.stop();
  for(int i=0;i<4;++i) rig->pwm[i]=motorValue(left,right,wheel,i);
  return true;
}
static bool speed(int left,int right,int wheel) {
  return wheel>=0?rig->chassis.singleTarget(wheel,float(left)):rig->chassis.targets(float(left),float(right));
}
// Mirrors motor_bench:ino rebaselineChassis() — HIL pauses the loop, so the control clock is
// re-based at both ends or the next tick would latch Fault::Timing over the >100 ms gap.
static void rebase(bool clearFaults) {
  rig->chassis.at=0;rig->chassis.started=false;
  for(auto& w:rig->chassis.wheel) {
    if(clearFaults)w.fault=wheelspeed::Fault::None;
    w.initialized=false;w.rawRate=0;w.measured=0;
  }
}
static bool injection(int op,const int32_t values[4]) {
  if(op==0) {
    // Mirrors motor_bench.ino: a first HILON snapshots the wheel faults, a re-entry keeps the
    // original snapshot so only faults latched inside the HIL session are cleared at HILOFF.
    const bool reentry=rig->hil.active;
    int32_t origin[4];for(int i=0;i<4;++i)origin[i]=rig->counts[i];
    if(!reentry) for(int i=0;i<4;++i)rig->faultAtHilOn[i]=rig->chassis.wheel[i].fault;
    rig->hil.begin(origin,0);rebase(reentry);return true;
  }
  if(op==1) {
    const bool was=rig->hil.active;
    rig->hil.end();
    if(was) {rebase(true);for(int i=0;i<4;++i)rig->chassis.wheel[i].fault=rig->faultAtHilOn[i];}
    return true;
  }
  return op==2 && rig->hil.feed(values,rig->hil.at+20);
}
static Reply request(Controller& c,const char* text,uint32_t now=0) {
  char line[129];assert(strlen(text)<=128);strcpy(line,text);return c.execute(line,now);
}
// One control tick of the firmware loop: read path, the HIL feed cadence gate, and the legal-gap
// re-base. Mirrors motor_bench.ino; the predicate itself lives in Hil.h and is tested directly.
static bool tick(uint32_t now) {
  effective(rig->counts,rig->valid,rig->hil,rig->sampled,rig->sampledValid);
  const bool due=!rig->hil.active || rig->hil.pending;
  if(!due)return true;
  rig->hil.pending=false;
  if(motorbench::controlGap(rig->hil.active,rig->chassis.started,rig->chassis.at,now)) {
    rig->chassis.at=now;rig->chassis.started=false;
    for(auto& w:rig->chassis.wheel){w.initialized=false;w.rawRate=0;w.measured=0;}
  }
  return rig->chassis.tick(rig->counts,rig->valid,now);
}

static void stateTests() {
  Hil h;
  const int32_t origin[4]={100,200,300,400};
  h.begin(origin,1000);
  assert(h.active && !h.fed && !h.timedOut && h.pending);
  for(int i=0;i<4;++i)assert(h.count(i)==origin[i]);
  const int32_t offsets[4]={5,-5,0,10};
  h.feed(offsets,1020);
  assert(h.count(0)==105&&h.count(1)==195&&h.count(2)==300&&h.count(3)==410);
  assert(!h.stale(1220));          // exactly 200 ms after the feed is still inside the window
  assert(h.stale(1221));           // 201 ms without a feed is feedback loss
  assert(h.timedOut);
  // A late feed cannot revive a latched timeout; only HILOFF can.
  const int32_t late[4]={1000,1000,1000,1000};
  h.feed(late,1250);
  assert(h.count(0)==105&&h.at==1020);
  h.end();
  assert(!h.active&&!h.timedOut);
  // Wire bounds are saturated, never wrapped.
  Hil s;const int32_t base[4]{};s.begin(base,0);
  const int32_t huge[4]={INT32_MAX,-INT32_MAX,0,0};
  s.feed(huge,10);
  assert(s.count(0)==Hil::maxOffset && s.count(1)==-Hil::maxOffset);
  // Count space saturates instead of wrapping near INT32 limits.
  const int32_t high[4]={INT32_MAX,INT32_MIN,0,0};
  Hil o;o.begin(high,0);const int32_t plus[4]={Hil::maxOffset,-Hil::maxOffset,0,0};o.feed(plus,10);
  assert(o.count(0)==INT32_MAX&&o.count(1)==INT32_MIN);
}

static void readPathTests() {
  // Outside HIL the previous rule must survive: invalid channels keep their last count.
  Hil off;int32_t counts[4]={1,2,3,4};bool valid[4]={false,true,false,true};
  const int sampled[4]={9,9,9,9};const bool sampledValid[4]={false,true,false,true};
  effective(counts,valid,off,sampled,sampledValid);
  assert(counts[0]==1&&counts[1]==9&&counts[2]==3&&counts[3]==9);
  assert(!valid[0]&&valid[1]&&!valid[2]&&valid[3]);
  // In HIL the sample is replaced and validity follows the injection, not the PCNT wiring.
  Hil on;on.begin(sampled,0);
  effective(counts,valid,on,sampled,sampledValid);
  for(int i=0;i<4;++i){assert(counts[i]==sampled[i]);assert(valid[i]);}
}

static void commandTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);
  assert(request(c,"M1 40 1 1 HELLO").ok);

  // Feeding before HIL is on is refused and does not move anything.
  Reply q=request(c,"M1 40 1 2 HILFEED 10 10 10 10",100);
  assert(!q.ok&&!strcmp(q.reason,"HIL_OFF")&&!r.hil.active);
  // Sequence numbers are consumed by rejected fresh requests too.
  assert(!request(c,"M1 40 1 2 HILFEED 10 10 10 10",100).ok);

  q=request(c,"M1 40 1 3 HILON",120);
  assert(q.ok&&!strcmp(q.reason,"HILON")&&r.hil.active);
  for(int i=0;i<4;++i)assert(r.hil.origin[i]==0);

  assert(request(c,"M1 40 1 4 HILFEED 12 -12 0 3",140).ok);
  assert(r.hil.count(0)==12&&r.hil.count(1)==-12&&r.hil.count(3)==3);
  assert(c.left()==0&&c.right()==0&&r.pwm[0]==0);

  // Arity, range and syntax are the existing command validation, not a second parser.
  assert(!request(c,"M1 40 1 5 HILFEED 1 2 3",160).ok);
  assert(!request(c,"M1 40 1 6 HILFEED 100000001 0 0 0",170).ok);
  assert(!request(c,"M1 40 1 7 HILON 1",180).ok);
  // Unknown session may not switch the feedback source.
  assert(!request(c,"M1 41 1 8 HILON",190).ok&&r.hil.active);

  assert(request(c,"M1 40 1 9 ARM",200).ok);
  assert(request(c,"M1 40 1 10 SPEED 300 300 100",210).ok);
  assert(c.speedMode()&&r.chassis.active);
  // Negative test for the real bench: HILON while the loop is running must be refused AND must
  // halt the output, so a feedback-source switch can never happen under a live PI.
  q=request(c,"M1 40 1 11 HILON",220);
  assert(!q.ok&&!strcmp(q.reason,"TARGET_ACTIVE")&&!c.speedMode());
  assert(!r.chassis.active);
  assert(r.hil.active); // Rejected HILON leaves the source alone.
  // HILFEED is still the only target-independent command while faulted paths stay closed.
  assert(request(c,"M1 40 1 12 HILFEED 20 20 20 20",240).ok);

  assert(request(c,"M1 40 1 13 ARM",250).ok);
  assert(request(c,"M1 40 1 14 SPEED 300 300 100",260).ok);
  q=request(c,"M1 40 1 15 HILOFF",280);
  assert(q.ok&&!strcmp(q.reason,"HILOFF")&&!r.hil.active&&!c.speedMode());
  for(int i=0;i<4;++i)r.pwm[i]=0;
  assert(!request(c,"M1 40 1 16 HILFEED 20 20 20 20",300).ok);

  // Serial HIL first move: USB HELLO leaves blocked_=false and the HIL branch sits before ARM,
  // so HILON must succeed without ARM. This is how the bench actually opens a session.
  assert(request(c,"M1 40 2 17 STOP",320).ok);
  rig=&r;Controller bare(output,true,255,0,250);
  bare.speedInterface(speed);bare.hilInterface(injection);
  assert(request(bare,"M1 50 1 1 HELLO").ok);
  assert(bare.enabled()&&bare.armed()); // USB HELLO unblocks: no ARM command is ever sent here
  assert(request(bare,"M1 50 1 2 HILON",10).ok&&r.hil.active);
  assert(bare.hilActive());

  // No callback registered: fail closed instead of pretending to inject.
  Controller plain(output,true,255,0,250);
  assert(request(plain,"M1 60 1 1 HELLO").ok);
  q=request(plain,"M1 60 1 2 HILON",10);
  assert(!q.ok&&!strcmp(q.reason,"HIL_UNAVAILABLE"));
}

static void piTests() {
  Rig r;rig=&r;
  const int32_t zero[4]{};
  r.hil.begin(zero,0);
  assert(tick(0));
  for(auto& w:r.chassis.wheel)assert(w.healthy);
  assert(r.chassis.targets(400,400));
  // 8 counts every 20 ms is 400 counts/s. A 40 ms control sample carries two feeds.
  for(int step=1;step<=15;++step) {
    int32_t offsets[4];for(int i=0;i<4;++i)offsets[i]=8*step;
    r.hil.feed(offsets,uint32_t(step*20));
    assert(tick(uint32_t(step*20)));
  }
  // Force a final sample so every wheel count reflects the last injection.
  int32_t offsets[4];for(int i=0;i<4;++i)offsets[i]=8*16;
  r.hil.feed(offsets,320);
  assert(tick(320));
  for(int i=0;i<4;++i)assert(r.chassis.wheel[i].count==offsets[i]);
  for(const auto& w:r.chassis.wheel) {
    assert(w.measured>250&&w.measured<550);
    assert(w.absPwm()>0);
    assert(fabsf(w.rawRate)<5000);
  }
  // The injected value never becomes a target: the PI's target stays the commanded 400.
  for(const auto& w:r.chassis.wheel)assert(fabsf(w.target-400)<1);

  // Feedback loss must stop the loop through the existing fault path, not a new one.
  assert(!r.hil.stale(520));
  assert(r.hil.stale(521));
  assert(r.hil.timedOut);
}

// M2 rehearsal without a board: open the loop on injected feedback until the PI follows, then
// lose the feed and prove the stop/recover sequence end to end.
static void timeoutRecoveryTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);
  assert(request(c,"M1 70 1 1 HELLO",0).ok);
  assert(request(c,"M1 70 1 2 HILON",0).ok);
  assert(request(c,"M1 70 1 3 ARM",1).ok);
  assert(request(c,"M1 70 1 4 SPEED 400 400 250",2).ok);
  int32_t seq=4,offset=0;uint32_t now=0;
  for(int frame=1;frame<=20;++frame) {
    now=uint32_t(frame*20);offset+=8; // 400 counts/s
    char line[129];
    snprintf(line,sizeof line,"M1 70 1 %d HILFEED %d %d %d %d",++seq,offset,offset,offset,offset);
    assert(request(c,line,now).ok);
    if(now%200==0) {
      char renew[129];
      snprintf(renew,sizeof renew,"M1 70 1 %d SPEED 400 400 250",++seq);
      assert(request(c,renew,now).ok);
    }
    assert(tick(now));
  }
  for(const auto& w:r.chassis.wheel)assert(w.measured>250&&w.measured<550);

  // The PC stops feeding. 201 ms after the last feed the firmware watchdog calls hilTimeout().
  assert(r.hil.stale(now+201));
  c.hilTimeout();
  assert(!c.enabled());
  assert(!c.faulted());          // Feedback loss must not take the permanent hardware latch.
  assert(c.hilFaulted());
  Reply q=request(c,"M1 70 1 100 ARM",now+210);
  assert(!q.ok&&!strcmp(q.reason,"HIL_TIMEOUT"));
  assert(!request(c,"M1 70 1 101 SPEED 300 300 100",now+220).ok);
  assert(!request(c,"M1 70 1 102 HILFEED 2 2 2 2",now+230).ok);
  q=request(c,"M1 70 1 103 HILOFF",now+240);
  assert(q.ok&&!strcmp(q.reason,"HILOFF"));
  assert(c.enabled()&&!c.hilFaulted()&&!c.faulted());
  // The loop was paused for >100 ms; the re-base must keep that from latching Fault::Timing.
  assert(tick(now+245));
  for(const auto& w:r.chassis.wheel)assert(w.fault==wheelspeed::Fault::None);
  assert(request(c,"M1 70 1 104 ARM",now+250).ok);
  assert(request(c,"M1 70 1 105 SPEED 300 300 100",now+260).ok);

  // A hardware fault still latches: the two severities do not share one flag.
  c.fault();
  assert(c.faulted()&&!c.enabled());
  q=request(c,"M1 70 1 106 HILOFF",now+270);
  assert(q.ok&&c.faulted()&&!c.enabled());
}

// 10 s of 50 Hz injection through the real command funnel and the real control tick. This is the
// question the M2 link depends on: can the firmware parse+HILFEED+sample at 50 Hz without a
// dropped frame, a STALE rejection or a false timeout?
static void feedStressTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);
  assert(request(c,"M1 80 1 1 HELLO",0).ok);
  assert(request(c,"M1 80 1 2 HILON",0).ok);
  assert(request(c,"M1 80 1 3 ARM",1).ok);
  assert(request(c,"M1 80 1 4 SPEED 300 300 250",2).ok);
  uint32_t now=0;int32_t seq=4,offset=0;
  uint32_t lastSample=r.chassis.at;int samples=0;
  for(int frame=0;frame<500;++frame) {
    now+=20;offset+=8; // 400 counts/s per wheel
    char line[129];
    snprintf(line,sizeof line,"M1 80 1 %d HILFEED %d %d %d %d",++seq,offset,offset,offset,offset);
    Reply q=request(c,line,now);
    assert(q.ok&&!strcmp(q.reason,"HILFEED"));
    if(now%200==0) {
      char renew[129];
      snprintf(renew,sizeof renew,"M1 80 1 %d SPEED 300 300 250",++seq);
      assert(request(c,renew,now).ok);
    }
    assert(tick(now));
    if(r.chassis.at!=lastSample) {
      // Chassis::tick() refuses to sample before 25 ms, so two 20 ms feeds collapse into one
      // 40 ms control sample. The first tick after the HILON re-base takes the started==false
      // branch and samples immediately. 40 ms is the fidelity number the M2 manual must state.
      const uint32_t period=r.chassis.at-lastSample;
      assert(period==(samples?40:20));
      lastSample=r.chassis.at;++samples;
    }
    assert(!r.hil.timedOut);
    assert(!c.hilFaulted()&&!c.faulted());
  }
  assert(samples==250);
  for(int i=0;i<4;++i)assert(r.hil.count(i)==offset&&r.counts[i]==offset);
  for(const auto& w:r.chassis.wheel)assert(w.measured>250&&w.measured<550);
  // The 200 ms rule still bites when the stream stops, even after 10 s of feeding.
  assert(!r.hil.stale(now+200));
  assert(r.hil.stale(now+201));
}

// A simulated plant that cannot reach the commanded speed must stop and be recoverable. In HIL
// the loop fault is the model's assertion, not a hardware failure: the firmware routes
// !speedOk to hilTimeout() and HILOFF clears the sticky wheel fault. Outside HIL the same
// fault stays permanent.
static void frozenPlantTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);
  assert(request(c,"M1 91 1 1 HELLO",0).ok);
  assert(request(c,"M1 91 1 2 HILON",0).ok);
  assert(request(c,"M1 91 1 3 ARM",1).ok);
  assert(request(c,"M1 91 1 4 SPEED 400 400 250",2).ok);
  int32_t seq=4;uint32_t now=0;bool ok=true;
  // Feeds keep arriving at 50 Hz but the offset never advances: the wheel is stalled.
  for(int frame=1;frame<=40&&ok;++frame) {
    now=uint32_t(frame*20);
    char line[129];
    snprintf(line,sizeof line,"M1 91 1 %d HILFEED 0 0 0 0",++seq);
    assert(request(c,line,now).ok);
    if(now%200==0) {
      char renew[129];
      snprintf(renew,sizeof renew,"M1 91 1 %d SPEED 400 400 250",++seq);
      assert(request(c,renew,now).ok);
    }
    ok=tick(now);
    if(!ok) break;
  }
  assert(!ok);
  assert(r.chassis.wheel[0].fault==wheelspeed::Fault::NoResponse);
  // Exactly what motor_bench.ino does with !speedOk under HIL.
  c.hilTimeout();
  assert(c.hilFaulted()&&!c.faulted()&&!c.enabled());

  char off[129];
  snprintf(off,sizeof off,"M1 91 1 %d HILOFF",++seq);
  Reply q=request(c,off,now+20);
  assert(q.ok);
  assert(r.chassis.wheel[0].fault==wheelspeed::Fault::None);
  assert(!c.hilFaulted()&&!c.faulted()&&c.enabled());
  assert(tick(now+40));
  for(const auto& w:r.chassis.wheel)assert(w.healthy&&w.fault==wheelspeed::Fault::None);

  char arm[129];
  snprintf(arm,sizeof arm,"M1 91 1 %d ARM",++seq);
  assert(request(c,arm,now+50).ok);
}

// The whole recovery ladder a real HIL window walks, in the order the operator types it:
// HIL_TIMEOUT -> HILOFF -> HALTED -> ARM -> TARGET_LOST. timeoutRecoveryTests covers the first
// four in isolation; this pins the last one, which had no coverage at all before.
//
// TARGET_LOST is the goal-lease equivalent of a stale speed command: the frame is well formed and
// the session is current, but the goal it renews is gone. It must be distinguishable from
// TARGET_UNAVAILABLE (no callback) and from RANGE_OR_COMMAND (gate closed), because a console
// tells the operator to re-issue MOVECOUNTS in the first case and to stop trying in the others.
static bool countOut(const int32_t deltas[4],int cps,int32_t sid,int32_t epoch,int32_t seq,uint32_t now) {
  return countTargetQualified(rig->hil.active) &&
    rig->chassis.countTargets(deltas,cps,now,sid,epoch,seq);
}
static bool renewOut(int32_t seq) {
  return countTargetQualified(rig->hil.active) && rig->chassis.goal.live() && rig->chassis.goal.seq==seq;
}

// Count goals over serial exist only while HIL is on. The physical gate must be untouched: the
// same frame before HILON and after HILOFF has to stay RANGE_OR_COMMAND.
static void targetLostTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);c.countInterface(countOut,renewOut);
  assert(request(c,"M1 94 1 1 HELLO",0).ok);
  assert(request(c,"M1 94 1 2 HILON",5).ok);
  assert(request(c,"M1 94 1 3 ARM",10).ok);
  assert(request(c,"M1 94 1 4 MOVECOUNTS 100 100 100 100 200 200",15).ok);
  assert(c.countMode());

  // Feed stops. The firmware watchdog raises hilTimeout() on the next 200 ms boundary.
  const uint32_t lost=215;
  assert(r.hil.stale(lost));
  c.hilTimeout();
  assert(!c.enabled()&&c.hilFaulted()&&!c.faulted());
  // HIL_TIMEOUT: motion and ARM are refused, but the goal itself is only halted, not erased.
  Reply q=request(c,"M1 94 1 5 ARM",220);
  assert(!q.ok&&!strcmp(q.reason,"HIL_TIMEOUT"));
  assert(!request(c,"M1 94 1 6 RENEWCOUNTS 4 200",225).ok);

  // HILOFF clears the recoverable latch and halts count mode; the controller stays halted.
  q=request(c,"M1 94 1 7 HILOFF",230);
  assert(q.ok&&!strcmp(q.reason,"HILOFF"));
  assert(!c.countMode()&&c.enabled()&&!c.hilFaulted());

  // HALTED: a fresh session must ARM before anything else, and a bare HELLO is not enough.
  q=request(c,"M1 94 1 8 DRIVE 40 40 100",235);
  assert(!q.ok&&!strcmp(q.reason,"HALTED"));
  assert(request(c,"M1 94 1 9 ARM",240).ok);

  // Gate closed first: with HIL off, RENEWCOUNTS is not even parsed as a count frame, so the
  // refusal is RANGE_OR_COMMAND. TARGET_LOST is a different fact — the frame is legal and the
  // session current, only the goal is gone — so it cannot be reached from here. Asserting
  // TARGET_LOST at this point would be testing a state the firmware never enters.
  q=request(c,"M1 94 1 10 RENEWCOUNTS 4 200",245);
  assert(!q.ok&&!strcmp(q.reason,"RANGE_OR_COMMAND"));
  assert(!c.countMode());

  // TARGET_LOST needs HIL on again: the gate reopens, the session re-arms, and the goal that
  // HILOFF halted is still dead. This is the case a console must read as "re-issue MOVECOUNTS".
  assert(request(c,"M1 94 1 11 HILON",250).ok);
  assert(request(c,"M1 94 1 12 ARM",255).ok);
  q=request(c,"M1 94 1 13 RENEWCOUNTS 4 200",260);
  assert(!q.ok&&!strcmp(q.reason,"TARGET_LOST"));
  assert(!c.countMode());

  // And it is not sticky: a new goal is accepted and renews normally. The TARGET_LOST refusal
  // halted the controller like every other rejected frame, so ARM is required again first.
  assert(request(c,"M1 94 1 14 ARM",265).ok);
  assert(request(c,"M1 94 1 15 MOVECOUNTS 60 60 60 60 200 200",270).ok);
  char renew[129];
  snprintf(renew,sizeof renew,"M1 94 1 16 RENEWCOUNTS 15 200");
  q=request(c,renew,275);
  assert(q.ok&&!strcmp(q.reason,"RENEWCOUNTS"));
}

// GOALSTATUS must report the commanded target (delta) and the measured travel (progress) as
// separate numbers. The task brief asks for "target delta vs actual progress"; if these ever
// collapse into one field, a console can no longer tell a goal that has not started from one
// that has already arrived.
static void goalStatusFieldsTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);c.countInterface(countOut,renewOut);
  assert(request(c,"M1 95 1 1 HELLO",0).ok);
  assert(request(c,"M1 95 1 2 HILON",5).ok);
  assert(request(c,"M1 95 1 3 ARM",10).ok);
  assert(request(c,"M1 95 1 4 MOVECOUNTS 120 120 120 120 200 200",15).ok);

  char json[560];
  motorbench::Reply q=request(c,"M1 95 1 5 GOALSTATUS",20);
  assert(q.ok&&!strcmp(q.reason,"GOALSTATUS"));
  assert(countGoalFields(json,sizeof json,r.chassis.goal,0,q,true,20));
  // Target is the commanded delta; progress is zero before any injected travel.
  assert(strstr(json,"\"delta\":[120,120,120,120]"));
  assert(strstr(json,"\"progress\":[0,0,0,0]"));
  assert(strstr(json,"\"available\":true"));

  // 40 counts of injected travel: progress moves, delta stays the commanded target.
  char line[129];
  snprintf(line,sizeof line,"M1 95 1 6 HILFEED 40 40 40 40");
  assert(request(c,line,25).ok);
  assert(tick(25));
  q=request(c,"M1 95 1 7 GOALSTATUS",30);
  assert(countGoalFields(json,sizeof json,r.chassis.goal,0,q,true,30));
  assert(strstr(json,"\"delta\":[120,120,120,120]"));
  assert(strstr(json,"\"progress\":[40,40,40,40]"));

  // With the gate closed the same call reports available:false, which is what a console uses to
  // distinguish "no goal" from "goals not enabled on this build".
  assert(countGoalFields(json,sizeof json,r.chassis.goal,0,q,false,30));
  assert(strstr(json,"\"available\":false"));
}


static void countGoalTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  assert(!countTargetQualified(false)); // still closed on real hardware
  assert(countTargetQualified(true));

  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);c.countInterface(countOut,renewOut);
  assert(request(c,"M1 92 1 1 HELLO",0).ok);
  Reply q=request(c,"M1 92 1 2 MOVECOUNTS 100 100 100 100 200 200",10);
  assert(!q.ok&&!strcmp(q.reason,"RANGE_OR_COMMAND"));
  assert(request(c,"M1 92 1 3 HILON",20).ok);

  assert(request(c,"M1 92 1 4 ARM",25).ok); // a rejected frame above halted the controller
  q=request(c,"M1 92 1 5 MOVECOUNTS 100 100 100 100 200 200",30);
  assert(q.ok&&!strcmp(q.reason,"MOVECOUNTS"));
  assert(c.countMode()&&r.chassis.goal.live());
  char renew[129];
  snprintf(renew,sizeof renew,"M1 92 1 6 RENEWCOUNTS 5 200");
  q=request(c,renew,200);
  assert(q.ok&&!strcmp(q.reason,"RENEWCOUNTS"));
  q=request(c,"M1 92 1 7 GOALSTATUS",210);
  assert(q.ok&&!strcmp(q.reason,"GOALSTATUS"));

  // Three 20 ms injections of +20 counts each: the goal must see progress, not just a lease.
  for(int step=1;step<=3;++step) {
    int32_t offset=20*step;
    char line[129];
    snprintf(line,sizeof line,"M1 92 1 %d HILFEED %d %d %d %d",7+step,offset,offset,offset,offset);
    assert(request(c,line,uint32_t(210+step*20)).ok);
    assert(tick(uint32_t(210+step*20)));
  }
  assert(r.chassis.goal.live());
  for(int i=0;i<4;++i)assert(r.chassis.goal.progress[i]==60);

  q=request(c,"M1 92 1 11 HILOFF",330);
  assert(q.ok&&!strcmp(q.reason,"HILOFF"));
  assert(!c.countMode());
  q=request(c,"M1 92 1 12 MOVECOUNTS 100 100 100 100 200 200",340);
  assert(!q.ok&&!strcmp(q.reason,"RANGE_OR_COMMAND"));
  q=request(c,"M1 92 1 13 RENEWCOUNTS 5 200",350);
  assert(!q.ok&&!strcmp(q.reason,"RANGE_OR_COMMAND"));
}

// A feed gap between 100 and 200 ms is legal under the contract, but Chassis latches
// Fault::Timing permanently past 100 ms. The firmware re-bases instead; this proves the
// predicate's boundary and that the loop survives a 120 ms stall without a fault.
static void jitterTests() {
  assert(!motorbench::controlGap(false,true,0,1000));
  assert(!motorbench::controlGap(true,false,0,1000));
  assert(!motorbench::controlGap(true,true,100,200));
  assert(motorbench::controlGap(true,true,100,201));

  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);
  assert(request(c,"M1 93 1 1 HELLO",0).ok);
  assert(request(c,"M1 93 1 2 HILON",0).ok);
  assert(request(c,"M1 93 1 3 ARM",1).ok);
  assert(request(c,"M1 93 1 4 SPEED 400 400 250",2).ok);
  int32_t seq=4,offset=0;uint32_t now=0;
  for(int frame=1;frame<=10;++frame) {
    now=uint32_t(frame*20);offset+=8;
    char line[129];
    snprintf(line,sizeof line,"M1 93 1 %d HILFEED %d %d %d %d",++seq,offset,offset,offset,offset);
    assert(request(c,line,now).ok);
    if(now%200==0) {
      char renew[129];
      snprintf(renew,sizeof renew,"M1 93 1 %d SPEED 400 400 250",++seq);
      assert(request(c,renew,now).ok);
    }
    assert(tick(now));
  }
  // 120 ms stall: legal, must not latch CONTROL_TIMING on any wheel.
  now+=120;offset+=48;
  char gap[129];
  snprintf(gap,sizeof gap,"M1 93 1 %d HILFEED %d %d %d %d",++seq,offset,offset,offset,offset);
  assert(request(c,gap,now).ok);
  assert(tick(now));
  for(const auto& w:r.chassis.wheel)assert(w.fault==wheelspeed::Fault::None);
  // And the loop keeps following afterwards.
  for(int frame=1;frame<=5;++frame) {
    now+=20;offset+=8;
    char line[129];
    snprintf(line,sizeof line,"M1 93 1 %d HILFEED %d %d %d %d",++seq,offset,offset,offset,offset);
    assert(request(c,line,now).ok);
    if(now%200==0) {
      char renew[129];
      snprintf(renew,sizeof renew,"M1 93 1 %d SPEED 400 400 250",++seq);
      assert(request(c,renew,now).ok);
    }
    assert(tick(now));
    assert(!c.faulted()&&!c.hilFaulted());
  }
  for(const auto& w:r.chassis.wheel)assert(w.fault==wheelspeed::Fault::None);
}

// 40 Hz feeding matches the Chassis gate exactly: every feed produces one 25 ms sample.
static void cadence25Tests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);
  assert(request(c,"M1 95 1 1 HELLO",0).ok);
  assert(request(c,"M1 95 1 2 HILON",0).ok);
  assert(request(c,"M1 95 1 3 ARM",1).ok);
  assert(request(c,"M1 95 1 4 SPEED 400 400 250",2).ok);
  uint32_t now=0,last=r.chassis.at;int32_t seq=4,offset=0;int samples=0;
  for(int k=1;k<=20;++k) {
    now=uint32_t(k*25);offset+=10; // 400 counts/s
    char line[129];
    snprintf(line,sizeof line,"M1 95 1 %d HILFEED %d %d %d %d",++seq,offset,offset,offset,offset);
    assert(request(c,line,now).ok);
    if(now%200==0) {
      char renew[129];
      snprintf(renew,sizeof renew,"M1 95 1 %d SPEED 400 400 250",++seq);
      assert(request(c,renew,now).ok);
    }
    assert(tick(now));
    if(r.chassis.at!=last) {assert(r.chassis.at-last==25);last=r.chassis.at;++samples;}
  }
  assert(samples==20);
  for(const auto& w:r.chassis.wheel) {
    assert(w.fault==wheelspeed::Fault::None);
    assert(w.measured>250&&w.measured<550);
  }
}

// A count goal must run to COMPLETED on injected counts, and STOP must cancel a live goal.
static void countCompletionTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);c.countInterface(countOut,renewOut);
  assert(request(c,"M1 96 1 1 HELLO",0).ok);
  assert(request(c,"M1 96 1 2 HILON",0).ok);
  assert(request(c,"M1 96 1 3 ARM",1).ok);
  assert(request(c,"M1 96 1 4 MOVECOUNTS 40 40 40 40 200 250",2).ok);
  int32_t seq=4,offset=0;uint32_t now=0;
  // Five feeds of +8 reach the goal exactly; the rest hold the position so it can settle.
  for(int k=1;k<=30;++k) {
    now=uint32_t(k*20);
    if(offset<40)offset+=8;
    char line[129];
    snprintf(line,sizeof line,"M1 96 1 %d HILFEED %d %d %d %d",++seq,offset,offset,offset,offset);
    assert(request(c,line,now).ok);
    if(now%200==0) {
      char renew[129];
      snprintf(renew,sizeof renew,"M1 96 1 %d RENEWCOUNTS 4 250",++seq);
      assert(request(c,renew,now).ok);
    }
    assert(tick(now));
    if(r.chassis.goal.state==wheelspeed::GoalState::Completed)break;
  }
  assert(r.chassis.goal.state==wheelspeed::GoalState::Completed);
  for(int i=0;i<4;++i)assert(r.chassis.goal.progress[i]==40);

  // The firmware calls finishCount() on completion, which halts the output. A second goal then
  // needs ARM again; that is existing lease semantics, not a HIL rule.
  assert(c.finishCount());
  char arm[129];
  snprintf(arm,sizeof arm,"M1 96 1 %d ARM",++seq);
  assert(request(c,arm,now+10).ok);
  // A fresh goal, then STOP: the goal must be cancelled, not left live.
  char move[129];
  snprintf(move,sizeof move,"M1 96 1 %d MOVECOUNTS 100 100 100 100 200 250",++seq);
  assert(request(c,move,now+20).ok&&r.chassis.goal.live());
  char stop[129];
  snprintf(stop,sizeof stop,"M1 96 2 %d STOP",++seq);
  assert(request(c,stop,now+40).ok);
  assert(!r.chassis.goal.live());
  assert(!c.countMode());
}

// A wheel fault latched before HILON is a physical fact. HILOFF may clear only what the HIL
// session itself latched, so the pre-HIL snapshot comes back. Before this, HILOFF cleared all
// four wheels unconditionally and a real fault vanished from telemetry without being fixed.
static void preHilFaultTests() {
  Rig r;rig=&r;
  assert(r.chassis.tick(r.counts,r.valid,0));
  Controller c(output,true,255,0,250);
  c.speedInterface(speed);c.hilInterface(injection);
  assert(request(c,"M1 97 1 1 HELLO",0).ok);
  // What a fault latched before HILON looks like: two wheels already carry a reason.
  r.chassis.wheel[0].fault=wheelspeed::Fault::Tracking;
  r.chassis.wheel[3].fault=wheelspeed::Fault::CountJump;
  assert(request(c,"M1 97 1 2 HILON",0).ok);
  for(int i=0;i<4;++i)assert(r.faultAtHilOn[i]==r.chassis.wheel[i].fault);
  int32_t seq=2;uint32_t now=0;
  for(int k=1;k<=10;++k) {
    now=uint32_t(k*20);
    char line[129];
    snprintf(line,sizeof line,"M1 97 1 %d HILFEED 0 0 0 0",++seq);
    assert(request(c,line,now).ok);
    if(now%200==0) {
      char renew[129];
      snprintf(renew,sizeof renew,"M1 97 1 %d HILON",++seq);
      assert(request(c,renew,now).ok); // A re-entry inside HIL must not re-snapshot.
    }
    tick(now);
  }
  // The HIL session latches its own fault on a third wheel.
  r.chassis.wheel[2].fault=wheelspeed::Fault::Timing;
  char off[129];
  snprintf(off,sizeof off,"M1 97 1 %d HILOFF",++seq);
  assert(request(c,off,now+20).ok);
  assert(r.chassis.wheel[0].fault==wheelspeed::Fault::Tracking);
  assert(r.chassis.wheel[1].fault==wheelspeed::Fault::None);
  assert(r.chassis.wheel[2].fault==wheelspeed::Fault::None); // Cleared: it was a HIL plant assertion.
  assert(r.chassis.wheel[3].fault==wheelspeed::Fault::CountJump);
  // Restoring a wheel reason is telemetry, not a latch: the controller state is untouched.
  assert(!c.faulted()&&!c.hilFaulted());
  // A stray HILOFF still touches nothing.
  assert(request(c,"M1 97 1 100 HILOFF",now+30).ok);
  assert(r.chassis.wheel[0].fault==wheelspeed::Fault::Tracking);
  assert(r.chassis.wheel[3].fault==wheelspeed::Fault::CountJump);
}

// Meaning of the stale-encoder gate. motor_bench.ino decides there whether a stale sample is a
// hardware fault. The `.ino` cannot be linked here (no Arduino core), so the decision is bound both
// ways: this harness runs the predictor below, and tests/encoder_handoff_test.py checks that the
// sketch's own line still gates controller.fault() on `speedMode() && !hil.active`.
static bool staleLatch(uint32_t sampleAt,uint32_t at,bool speedMode,bool hilActive) {
  // Encoders.h pulls in the ESP-IDF PCNT driver, so the shipped constant is bound by
  // encoder_handoff_test.py and written out here instead.
  return !wheelspeed::sampleFresh(sampleAt,at,ENCODER_MAX_SAMPLE_AGE_MS) && speedMode && !hilActive;
}

// A stale encoder is a hardware fact, not a HIL result. The recoverable side of the same situation
// (a HIL feed gap) is pinned through the command path: HILON must clear it and re-enable.
static void staleEncoderGateTests() {
  assert(staleLatch(0,200,true,false));
  assert(!staleLatch(0,200,true,true));   // Inside HIL a stale sample must not latch HARDWARE_FAULT.
  assert(!staleLatch(0,200,false,false)); // Not moving: nothing to latch.
  assert(!staleLatch(190,200,true,false));// 10 ms old: fresh (limit is 50 ms).
  assert(staleLatch(149,200,true,false)); // 51 ms old: stale.
  Hil hil;const int32_t base[4]{};hil.begin(base,0);
  assert(!hil.stale(200)&&hil.stale(201));
  Rig r;rig=&r;
  Controller c(output,true,255,0,250);
  c.hilTimeout();
  assert(c.hilFaulted()&&!c.faulted()&&!c.enabled());
  c.hilInterface(injection);
  assert(request(c,"M1 98 1 1 HELLO",0).ok);
  assert(request(c,"M1 98 1 2 HILON",0).ok);
  assert(!c.hilFaulted()&&!c.faulted()&&c.enabled());
}

int main() {
  assert(pinConfigurationValid());
  stateTests();
  readPathTests();
  commandTests();
  timeoutRecoveryTests();
  piTests();
  feedStressTests();
  frozenPlantTests();
  countGoalTests();
  targetLostTests();
  goalStatusFieldsTests();
  jitterTests();
  cadence25Tests();
  countCompletionTests();
  preHilFaultTests();
  staleEncoderGateTests();
  puts("hil PASS");
  return 0;
}
