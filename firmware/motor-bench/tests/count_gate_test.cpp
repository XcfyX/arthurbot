#include "../motor_bench/MotionParams.h"
#include "../motor_bench/Config.h"
#include "../motor_bench/Safety.h"
#ifdef NDEBUG
#error Tests require active assertions
#endif
#include <assert.h>
#include <string.h>

// The count-goal switch used to be a compile-time constant. These tests pin the runtime gates that
// replace it, and in particular the three safety facts the switch must NOT relax:
//   1. STOP still stops immediately while the switch is open,
//   2. an expired lease still halts,
//   3. closing the switch halts a goal that is already running,
// plus the "opened but not in HIL" combination (outputs stay owned by the firmware Controller).

using namespace motorbench;
namespace mp=motionparams;

static int physicalLeft=0,physicalRight=0;
static bool output(int l,int r,int w) {physicalLeft=l;physicalRight=r;return !(w<-1||w>3);}
static Reply request(Controller& c,const char* text,uint32_t now=0) {
  char line[129];assert(strlen(text)<=128);strcpy(line,text);return !strncmp(line,"W1 ",3)?c.executeWifi(line,now):c.execute(line,now);
}

// ---- calibration gate ------------------------------------------------------------------------
// The compiled CPR (2800) and diameter (43 mm) are datasheet placeholders. They are only
// "calibrated" once the operator asserts them, so a fresh Settings must refuse the closed loop.
static void calibrationGate() {
  mp::Settings fresh;
  assert(!mp::allWheelsCalibrated(fresh));
  assert(!strcmp(mp::closedLoopRefusal(fresh),"CLOSED_LOOP_DISABLED"));
  fresh.closedLoopRequested=true;
  assert(!strcmp(mp::closedLoopRefusal(fresh),"UNCALIBRATED"));

  // Asserting a wheel without plausible numbers is still uncalibrated, not silently accepted.
  fresh.wheelMask=0x0f;for(int i=0;i<4;++i){fresh.cpr[i]=0;fresh.compensation[i]=0;}
  assert(!mp::allWheelsCalibrated(fresh));
  fresh.diameterM[0]=.043f;
  assert(!mp::wheelCalibrated(fresh,0)); // CPR still 0
  fresh.cpr[0]=2800;
  assert(!mp::wheelCalibrated(fresh,0)); // compensation still 0 -> outside 0.5..2.0
  fresh.compensation[0]=1.f;
  assert(mp::wheelCalibrated(fresh,0));
  assert(!mp::wheelCalibrated(fresh,1));
  assert(mp::calibratedMask(fresh)==1u);

  // Out-of-range values are refused, not clamped into something plausible.
  mp::Settings bad;
  bad.wheelMask=0x0f;
  for(int i=0;i<4;++i) {bad.diameterM[i]=.043f;bad.cpr[i]=2800;bad.compensation[i]=1.f;}
  bad.diameterM[2]=0.f;
  assert(!mp::wheelCalibrated(bad,2));
  bad.diameterM[2]=1.f;assert(!mp::wheelCalibrated(bad,2));
  bad.diameterM[2]=.043f;bad.cpr[2]=0;assert(!mp::wheelCalibrated(bad,2));
  bad.cpr[2]=2800;bad.compensation[2]=3.f;assert(!mp::wheelCalibrated(bad,2));
  bad.compensation[2]=1.f;assert(mp::allWheelsCalibrated(bad));

  // sanitize() drops a corrupted record to "uncalibrated" rather than trusting it.
  mp::Settings corrupt=bad;
  corrupt.cpr[3]=0;
  mp::sanitize(corrupt);
  assert(!mp::wheelCalibrated(corrupt,3));
  assert(mp::calibratedMask(corrupt)==0x07u);
  // Steering cannot be requested without the loop.
  mp::Settings steer=bad;
  steer.closedLoopRequested=false;steer.steeringRequested=true;steer.steerKpPermille=250;
  mp::sanitize(steer);
  assert(!steer.steeringRequested);
  assert(!strcmp(mp::steeringRefusal(steer),"STEERING_DISABLED"));
  puts("PASS calibration gate: placeholders are uncalibrated, assertions are per wheel, ranges enforced");
}

// ---- count-goal gate prerequisites -----------------------------------------------------------
static void gateRefusals() {
  mp::Settings s;
  for(int i=0;i<4;++i) {s.diameterM[i]=.043f;s.cpr[i]=2800;s.compensation[i]=1.f;}
  s.wheelMask=0x0f;s.closedLoopRequested=true;
  assert(!strcmp(mp::countGateRefusal(s,true,false,false,true),"NONE"));
  assert(!strcmp(mp::countGateRefusal(s,true,false,false,false),"COUNT_TARGET_UNSUPPORTED"));
  assert(!strcmp(mp::countGateRefusal(s,false,false,false,true),"HARDWARE_NOT_READY"));
  assert(!strcmp(mp::countGateRefusal(s,true,true,false,true),"HARDWARE_FAULT"));
  assert(!strcmp(mp::countGateRefusal(s,true,false,true,true),"WATCHDOG_EXPIRED"));
  s.wheelMask=0x0e; // LF uncalibrated
  assert(!strcmp(mp::countGateRefusal(s,true,false,false,true),"UNCALIBRATED"));
  puts("PASS gate refusals: unsupported/faulted/watchdog/not-ready/uncalibrated are distinguished");
}

// ---- CountGate itself ------------------------------------------------------------------------
static bool gateState=true;
static bool gateCheck(const char*& why) {why=gateState?"NONE":"UNCALIBRATED";return gateState;}static int checkCalls=0;
static bool countingCheck(const char*& why) {++checkCalls;why="NONE";return true;}

static void countGateClass() {
  // No check installed: the gate can never open, which is the historical closed behaviour.
  CountGate bare;
  const char* why=nullptr;
  assert(!bare.set(true,why));
  assert(!strcmp(why,"NO_CHECK_INSTALLED"));
  assert(!bare.enabled() && !bare.qualified(false));

  CountGate g;g.install(gateCheck);
  gateState=false;
  assert(!g.set(true,why));
  assert(!strcmp(why,"UNCALIBRATED"));
  assert(!g.enabled() && !g.latched());
  gateState=true;
  assert(g.set(true,why) && !strcmp(why,"ENABLED"));
  assert(g.enabled() && g.latched());
  // Preconditions that fail *after* the open must close it again: no stale true.
  gateState=false;
  assert(!g.enabled());
  assert(g.qualified(false)==false);
  // refusal() re-runs the installed check, so it reports the current obstacle even though the
  // latch is still set; enabled() is what actually withdraws the qualification. The obstacle is
  // the check's own reason, not a generic string: telling "uncalibrated" apart from "faulted" is
  // the whole point of the token.
  assert(!strcmp(g.refusal(),"UNCALIBRATED"));
  assert(g.set(false,why) && !strcmp(why,"DISABLED"));
  assert(!g.latched() && !g.enabled());

  // The HIL bypass is unchanged: qualified() is true during HIL even with the switch closed.
  CountGate closed;closed.install(gateCheck);
  assert(!closed.qualified(false));
  assert(closed.qualified(true));

  // enabled() re-runs the check on every query instead of caching it.
  CountGate counting;counting.install(countingCheck);
  assert(counting.set(true,why));
  checkCalls=0;
  for(int i=0;i<5;++i) (void)counting.enabled();
  assert(checkCalls==5);
  puts("PASS count gate class: no-check fails closed, open needs the check, enabled() re-evaluates, HIL bypass intact");
}

// ---- controller integration ------------------------------------------------------------------
static bool moveCounts(const int32_t[4],int,int32_t,int32_t,int32_t,uint32_t) {return true;}
static bool renewCounts(int32_t) {return true;}

static Controller& rig(Controller& c) {
  c.countInterface(moveCounts,renewCounts);
  c.countGateInterface(gateCheck);
  return c;
}

static void switchSafety() {
  gateState=true;
  Controller c(output,true,255,0,250);
  rig(c);
  const char* why=nullptr;
  assert(c.setCountGate(true,why));
  assert(c.countGateEnabled() && c.countGateQualified());
  assert(request(c,"W1 5 1 1 HELLO",10).ok);
  assert(request(c,"W1 5 1 2 ARM",20).ok);
  // 1. STOP is unaffected by an open switch.
  assert(request(c,"W1 5 1 3 MOVECOUNTS 100 100 100 100 400 250 270",30).ok);
  assert(c.countMode());
  assert(request(c,"W1 5 2 4 STOP",40).ok);
  assert(!c.countMode() && !c.armed() && physicalLeft==0 && physicalRight==0);

  // 2. An expired lease still halts with the switch open.
  assert(request(c,"W1 5 2 5 ARM",50).ok);
  assert(request(c,"W1 5 2 6 MOVECOUNTS 100 100 100 100 400 250 300",60).ok);
  assert(c.countMode());
  c.tick(400); // 60 + 250 = 310 <= 400 -> watchdog
  assert(!c.countMode() && c.watchdogExpired());

  // 3. Closing the switch halts a running goal immediately.
  gateState=true;
  Controller d(output,true,255,0,250);
  rig(d);
  assert(d.setCountGate(true,why));
  assert(request(d,"W1 6 1 1 HELLO",10).ok);
  assert(request(d,"W1 6 1 2 ARM",20).ok);
  assert(request(d,"W1 6 1 3 MOVECOUNTS 100 100 100 100 400 250 270",30).ok);
  assert(d.countMode());
  assert(d.setCountGate(false,why) && !strcmp(why,"DISABLED"));
  assert(!d.countMode() && !d.countGateQualified() && physicalLeft==0);

  // Opening is refused while a goal is live, so the stored value cannot disagree with reality.
  gateState=true;
  Controller e(output,true,255,0,250);
  rig(e);
  assert(e.setCountGate(true,why));
  assert(request(e,"W1 7 1 1 HELLO",10).ok);
  assert(request(e,"W1 7 1 2 ARM",20).ok);
  assert(request(e,"W1 7 1 3 MOVECOUNTS 100 100 100 100 400 250 270",30).ok);
  assert(!e.setCountGate(true,why) && !strcmp(why,"TARGET_ACTIVE"));
  e.externalStop();

  // A preconditions failure after the open closes the goal on the next tick.
  gateState=true;
  Controller f(output,true,255,0,250);
  rig(f);
  assert(f.setCountGate(true,why));
  assert(request(f,"W1 8 1 1 HELLO",10).ok);
  assert(request(f,"W1 8 1 2 ARM",20).ok);
  assert(request(f,"W1 8 1 3 MOVECOUNTS 100 100 100 100 400 250 270",30).ok);
  assert(f.countMode());
  gateState=false;
  f.tick(40);
  assert(!f.countMode() && physicalLeft==0);
  gateState=true;

  // Closed switch: the command is refused with the exact reason and nothing moves.
  Controller g(output,true,255,0,250);
  rig(g);
  gateState=false;
  assert(request(g,"W1 9 1 1 HELLO",10).ok);
  assert(request(g,"W1 9 1 2 ARM",20).ok);
  Reply r=request(g,"W1 9 1 3 MOVECOUNTS 100 100 100 100 400 250 270",30);
  assert(!r.ok && !strcmp(r.reason,"UNCALIBRATED"));
  assert(!g.countMode() && physicalLeft==0 && physicalRight==0);
  gateState=true;

  // HIL bypass still works with the switch closed, and the combination switch-open + HIL-off keeps
  // the firmware Controller as the output owner (no HIL involvement at all).
  Controller h(output,true,255,0,250);rig(h);
  assert(!h.countGateQualified());          // closed, not in HIL
  assert(h.setCountGate(true,why));
  assert(h.countGateQualified() && !h.hilActive());
  assert(request(h,"W1 10 1 1 HELLO",10).ok);
  assert(request(h,"W1 10 1 2 ARM",20).ok);
  assert(request(h,"W1 10 1 3 MOVECOUNTS 50 50 50 50 400 250 270",30).ok);
  assert(h.countMode() && !h.hilActive());
  h.externalStop();
  puts("PASS switch safety: STOP, lease expiry, close-halts, no open under motion, no stale true, HIL bypass");
}

static mp::Settings stored;
static bool storeOk=true,hasStored=false;
static bool store(const mp::Settings& s) {if(!storeOk)return false;stored=s;hasStored=true;return true;}
static bool load(mp::Settings& s) {if(!hasStored)return false;s=stored;return true;}
static void persistence() {
  mp::installStore(store,load);mp::load();
  assert(mp::settings().cpr[0]==2800 && mp::settings().wheelMask==0);
  auto s=mp::settings();s.cpr[2]=2900;s.wheelMask=4;s.compensation[2]=1.1f;
  assert(mp::save(s));mp::resetForTest();mp::load();
  assert(mp::settings().cpr[2]==2900 && mp::settings().wheelMask==4);
  assert(mp::compensatedTarget(mp::settings(),2,110)==100);
  storeOk=false;s.cpr[2]=3000;assert(!mp::save(s));
  assert(mp::settings().cpr[2]==2900);mp::load();assert(mp::settings().cpr[2]==2900);
  storeOk=true;s.cpr[2]=0;assert(!mp::save(s));assert(stored.cpr[2]==2900);
  stored.cpr[2]=0;mp::load();assert(mp::settings().wheelMask==0 && mp::settings().cpr[2]==2800);
  puts("PASS persistence: restart, per-wheel application, failed save atomic, corrupt values unmeasured");
}
static bool calHealthy(const char*& why) {why="NONE";return true;}
static bool hilStub(int,const int32_t[4]) {return true;}
static int writes=0;
static bool writeCal(const char* op,int index,const int32_t values[4],const char*& why) {
  ++writes;assert(!strcmp(op,"CALWHEEL") && index==0 && values[0]==2800 && values[3]==0);
  why="CALIBRATION_SAVED";return true;
}
static void supervisedCalibration() {
  gateState=false;Controller c(output,true,255,0,250);
  c.countInterface(moveCounts,renewCounts);c.countGateInterface(gateCheck,calHealthy);c.calibrationInterface(writeCal);
  assert(request(c,"M1 50 1 1 GATESTATUS").ok && !c.armed());
  assert(request(c,"W1 50 1 1 HELLO",10).ok);
  assert(request(c,"W1 50 1 2 CALWHEEL LF 2800 43 1000 0",20).ok && writes==1);
  assert(!request(c,"W1 50 1 3 GATEOPEN",30).ok && !c.countGateQualified());
  assert(request(c,"W1 50 1 4 GATECAL",40).ok);
  assert(c.countGateCalibration() && !c.countGateQualified() && !c.hilActive());
  assert(request(c,"W1 50 1 5 ARM",50).ok);
  assert(request(c,"W1 50 1 6 MOVECOUNTS 100 100 100 100 400 250 310",60).ok);
  assert(!request(c,"W1 50 1 7 CALWHEEL LF 2800 43 1000 0",70).ok && writes==1);
  assert(request(c,"W1 50 2 8 STOP",80).ok);
  assert(!c.countMode() && !c.countGateCalibration() && !c.armed());
  assert(request(c,"W1 50 2 9 GATECAL",90).ok);
  assert(request(c,"W1 50 2 10 ARM",100).ok);
  auto r=request(c,"W1 50 2 11 MOVECOUNTS 3001 100 100 100 400 250 360",110);
  assert(!r.ok && !strcmp(r.reason,"CALIBRATION_LIMIT") && !c.countGateCalibration());
  assert(request(c,"W1 50 3 12 GATECAL",120).ok);
  assert(request(c,"W1 50 3 13 ARM",130).ok);
  r=request(c,"W1 50 3 14 MOVECOUNTS 100 100 100 100 601 250 390",140);
  assert(!r.ok && !strcmp(r.reason,"CALIBRATION_LIMIT"));
  assert(request(c,"W1 50 4 15 GATECAL",150).ok);
  assert(request(c,"W1 50 4 16 ARM",160).ok);
  assert(request(c,"W1 50 4 17 MOVECOUNTS 100 100 100 100 400 250 420",170).ok);
  c.tick(421);assert(!c.countGateCalibration() && !c.countMode() && c.watchdogExpired());
  CountGate noCheck;const char* why;assert(!noCheck.setCalibration(why));
  Controller simulated(output,true,255);simulated.hilInterface(hilStub);
  simulated.countGateInterface(gateCheck,calHealthy);
  assert(request(simulated,"W1 60 1 1 HELLO",10).ok);
  assert(request(simulated,"W1 60 1 2 HILON",20).ok);
  auto refused=request(simulated,"W1 60 1 3 GATECAL",30);
  assert(!refused.ok && !strcmp(refused.reason,"HIL_ACTIVE") && !simulated.countGateCalibration());
  puts("PASS supervised calibration: defaults separate from qualification, bounds, STOP, expiry, ownership");
}
int main() {
  // The compiled default stays closed; this is the property that made the switch safe to add.
  assert(!COUNT_TARGET_HARDWARE_QUALIFIED);
  calibrationGate();
  gateRefusals();
  countGateClass();
  switchSafety();
  persistence();
  supervisedCalibration();
  puts("count_gate PASS: calibration truth, refusal reasons, runtime switch, safety surface unchanged");
  return 0;
}
