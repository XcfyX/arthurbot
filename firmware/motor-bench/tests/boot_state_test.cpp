#include "../motor_bench/Config.h"
#include "../motor_bench/Safety.h"
#include "../motor_bench/BootHealth.h"
#include <assert.h>
#include <string.h>
#include <stdio.h>

using namespace motorbench;

// Guards the controller-state predicate that serviceBootHealth() uses. `armed()` answers "is a
// session authorized", not "could the outputs be moving": HELLO clears blocked_ and makes armed()
// true with every PWM still zero. Health needs the second question.
//
// The predicate is called through BootHealth.h, the same function BleRemote.h calls, with real
// Controller state and a real four-entry PWM snapshot. serviceBootHealth() itself still needs BLE
// and is not compiled here; the heap/watchdog/OTA half of its health test is not reachable host-side.
//
// History, so nobody re-derives a wrong cause: a 2026-10-19 boot-window OTA_BUSY report was first
// blamed on this predicate. It was later traced to clients reconnecting inside the 10 s
// maintenance latch - within that window the board does not answer HELLO at all. The predicate is
// still a real semantic error, but it is not the fix for that report, and the client-side retry is.
static int physical[4]{};
static bool output(int left,int right,int wheel) {
  for(int i=0;i<4;++i)physical[i]=motorValue(left,right,wheel,i);
  return true;
}
static bool speedOutput(int,int,int) {return true;}
static Reply request(Controller& c,const char* text,uint32_t now=0) {
  char line[129];assert(strlen(text)<=128);strcpy(line,text);return c.execute(line,now);
}

static void bootWindowTests() {
  Controller c(output,true,255,0,250);
  assert(request(c,"M1 1 1 1 HELLO").ok);
  // A client that speaks during boot is armed but idle. Both facts matter.
  assert(c.armed());
  assert(!c.outputsLive());
  // The shipped predicate accepts an armed-but-idle controller. If boot health regresses to the old
  // `!armed()` question this fails; if it ignores the PWM snapshot the next assertion fails.
  assert(motorbench::bootHealthControllerHealthy(c, physical));
  // The PWM half is independently load-bearing: an idle controller with one non-zero wheel is not
  // healthy even though `outputsLive()` cannot see it.
  int snapshot[4]{0,0,3,0};
  assert(!motorbench::bootHealthControllerHealthy(c, snapshot));
  for(int v:physical)assert(v==0);

  // A real output is different, and STOP makes it idle again.
  assert(request(c,"M1 1 1 2 DRIVE 60 60 100",10).ok);
  assert(c.outputsLive());
  assert(!motorbench::bootHealthControllerHealthy(c, physical));
  assert(request(c,"M1 1 2 3 STOP",20).ok); // STOP must advance the epoch
  assert(!c.outputsLive());
  assert(motorbench::bootHealthControllerHealthy(c, physical));

  // Closed loop counts as live even before the first PWM is written.
  Controller s(output,true,255,0,250);
  s.speedInterface(speedOutput);
  assert(request(s,"M1 2 1 1 HELLO").ok);
  assert(request(s,"M1 2 1 2 SPEED 100 100 50",10).ok);
  assert(s.outputsLive());
  assert(!motorbench::bootHealthControllerHealthy(s, physical));
  s.tick(60); // lease 50 ms expires
  assert(!s.outputsLive());
  assert(motorbench::bootHealthControllerHealthy(s, physical));

  // A latched fault refuses health even with the outputs idle.
  Controller f(output,true,255,0,250);
  assert(motorbench::bootHealthControllerHealthy(f, physical));
  f.fault();
  assert(f.faulted());
  assert(!motorbench::bootHealthControllerHealthy(f, physical));
}

static void maintenanceTests() {
  Controller m(output,true,255,0,250);
  m.maintenance(true); // what setup() and an OTA upload do
  Reply r=request(m,"M1 3 1 1 HELLO",0);
  assert(!r.ok&&!strcmp(r.reason,"OTA_BUSY"));
  // Read-only diagnostics stay available while maintenance is latched.
  assert(request(m,"M1 3 1 2 STATUS",10).ok);
  assert(request(m,"M1 3 1 3 COMMSTATUS",20).ok);
  assert(request(m,"M1 3 1 4 ENC",30).ok);
  assert(motorbench::bootHealthControllerHealthy(m, physical));
  // Leaving maintenance re-opens the session.
  m.maintenance(false);
  assert(request(m,"M1 3 1 5 HELLO",40).ok);
  assert(request(m,"M1 3 1 6 DRIVE 30 30 100",50).ok);
  assert(m.outputsLive());
  assert(!motorbench::bootHealthControllerHealthy(m, physical));
}

int main() {
  assert(pinConfigurationValid());
  bootWindowTests();
  maintenanceTests();
  puts("boot_state PASS");
  return 0;
}
