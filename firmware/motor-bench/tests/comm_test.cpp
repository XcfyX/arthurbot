#include "../motor_bench/Safety.h"
#include <assert.h>
static int l=0,r=0;
static int speedLeft=0,speedRight=0,speedWheel=-9;
static bool output(int a,int b,int){l=a;r=b;return true;}
static bool speedOutput(int a,int b,int w){speedLeft=a;speedRight=b;speedWheel=w;return true;}
static motorbench::Reply command(motorbench::Controller& c,const char* text,uint32_t at,int source){char data[129];strcpy(data,text);return c.execute(data,at,source!=3,source);}
static bool rejected(motorbench::Controller& c,const char* text,uint32_t at,int source,const char* reason){
  motorbench::Reply rep=command(c,text,at,source); return !rep.ok && !strcmp(rep.reason,reason);
}
int main(){
  // An anonymous network STOP cuts outputs but must never report the chassis armed.
  motorbench::Controller idleStop(output,true,200);
  assert(command(idleStop,"W1 99 1 1 STOP",0,1).ok && !idleStop.armed());
  assert(command(idleStop,"W1 99 2 2 STOP",1,2).ok && !idleStop.armed());
  // ---- lifecycle, ARM gate, transport-neutral PWM ceiling, Wi-Fi release, heartbeat -----------------------------
  motorbench::Controller c(output,true,200);
  assert(command(c,"W1 11 1 1 HELLO",0,1).ok && !c.armed());
  assert(command(c,"W1 11 1 2 ARM",1,1).ok);
  assert(command(c,"W1 11 1 3 DRIVE 120 120 250",2,1).ok && l==120);
  c.releaseWifi();assert(c.source()==1 && c.session()==11 && l==120);
  assert(command(c,"W1 11 1 4 HEARTBEAT",3,1).ok);

  // ---- owner separation (owner decision 2026-10-14) ------------------------------------------
  // Connecting, diagnostics and telemetry stay independent of motion ownership: any transport may
  // read state. Taking the *motion* session needs an explicit TAKEOVER or an already-freed session,
  // so a background reconnect or heartbeat can never steal the channel from a driving operator.
  assert(rejected(c,"W1 22 1 1 HELLO",3,2,"OWNER_BUSY") && c.source()==1 && l==120);
  assert(rejected(c,"W1 22 1 2 HEARTBEAT",3,2,"OWNER_BUSY") && c.source()==1);
  assert(rejected(c,"M1 22 1 3 HELLO",3,3,"OWNER_BUSY") && c.source()==1);
  assert(command(c,"W1 22 1 4 STATUS",3,2).ok && c.source()==1);
  assert(command(c,"M1 22 1 5 COMMSTATUS",3,3).ok && c.source()==1);
  // Refused while the incumbent still holds a live motion lease: that press is still running.
  assert(rejected(c,"W1 22 1 6 TAKEOVER",3,2,"OWNER_ACTIVE") && c.source()==1 && l==120);
  // The lease lapses (250 ms watchdog), the body is already stopping, and now the hand-over works.
  c.tick(260);assert(l==0 && !c.armed() && c.session()==11);
  assert(rejected(c,"W1 22 1 7 HEARTBEAT",261,2,"OWNER_BUSY") && c.source()==1); // never owns by heartbeat
  assert(command(c,"W1 22 2 8 TAKEOVER",261,2).ok && c.source()==2 && l==0 && !c.armed());
  // The retired session is dead: neither its identity nor its queued commands can revive it.
  assert(!command(c,"W1 11 2 10 DRIVE 60 60 250",262,1).ok && l==0);
  assert(rejected(c,"M1 11 2 11 HELLO",262,3,"OWNER_BUSY"));
  // The winner is blocked until it sends its own ARM, exactly like a fresh session.
  assert(rejected(c,"W1 22 2 12 DRIVE 40 40 250",263,2,"HALTED") && l==0);
  assert(command(c,"W1 22 2 13 ARM",264,2).ok);
  assert(command(c,"W1 22 2 14 DRIVE 40 40 250",265,2).ok && l==40);
  // An explicit RELEASE frees the session, after which any transport may establish a new one.
  assert(command(c,"W1 22 2 15 RELEASE",266,2).ok && c.source()==0);
  assert(command(c,"M1 33 2 1 HELLO",267,3).ok && l==0 && c.source()==3);
  assert(command(c,"W1 22 2 2 STATUS",268,2).ok && c.source()==3);
  assert(command(c,"M1 99 2 3 COMMSTATUS",268,3).ok && c.source()==3);
  assert(command(c,"M1 33 2 4 DRIVE 80 80 250",269,3).ok && l==80);
  assert(command(c,"M1 33 2 5 HEARTBEAT",200,3).ok);
  c.tick(519);assert(l==0 && !c.armed()); // Heartbeat never renews motion; only the lease does.
  assert(command(c,"M1 33 2 6 HEARTBEAT",1000,3).ok && !c.armed());
  c.tick(2500);assert(c.source()==0 && l==0);
  assert(!command(c,"M1 33 2 7 HELLO",2501,3).ok); // Retired identity cannot revive queued actions.
  assert(command(c,"W1 44 1 1 HELLO",2502,2).ok);
  assert(command(c,"W1 44 1 2 ARM",2503,2).ok);
  assert(command(c,"W1 44 1 3 DRIVE 100 100 250",2504,2).ok);
  // A global STOP is acknowledged for any session, even one that never owned the channel.
  // It cuts output, fences the controller, and leaves the incumbent identity present but halted.
  const auto stopBefore=c.stopCounter();
  const auto stop=command(c,"W1 11 9 9 STOP",2505,1);
  assert(stop.ok && !strcmp(stop.reason,"STOP") && l==0 && !c.armed() && !c.outputsLive());
  assert(c.stopCounter()==stopBefore+1 && c.source()==2 && c.session()==44);
  // OTA/maintenance inhibits ownership but leaves the read path open.
  c.maintenance(true);assert(!command(c,"M1 55 1 1 HELLO",2506,3).ok);
  assert(command(c,"M1 55 1 2 STATUS",2507,3).ok);
  c.maintenance(false);assert(command(c,"M1 55 1 3 HELLO",2508,3).ok);
  assert(command(c,"M1 55 1 4 RELEASE",2509,3).ok && c.source()==0);
  assert(!command(c,"M1 55 1 5 DRIVE 10 10 250",2510,3).ok);
  assert(!command(c,"M1 55 1 6 HELLO",2511,3).ok);

  // ---- dual transport hand-over in both directions ------------------------------------------
  motorbench::Controller dual(output,true,200);
  assert(command(dual,"W1 41 1 1 HELLO",0,2).ok);            // Wi-Fi owns the motion session
  assert(command(dual,"W1 41 1 2 ARM",1,2).ok);
  assert(command(dual,"W1 41 1 3 DRIVE 60 60 250",2,2).ok && l==60);
  assert(rejected(dual,"W1 55 1 1 HELLO",3,1,"OWNER_BUSY")); // a BLE reconnect cannot grab a live press
  assert(rejected(dual,"W1 55 1 2 TAKEOVER",3,1,"OWNER_ACTIVE"));
  assert(dual.source()==2 && l==60);
  dual.tick(260);assert(l==0 && dual.source()==2);           // Wi-Fi died: its lease lapsed
  assert(command(dual,"W1 55 2 3 TAKEOVER",261,1).ok && dual.source()==1 && l==0 && !dual.armed());
  assert(!command(dual,"W1 41 2 4 DRIVE 60 60 250",262,2).ok && l==0); // the old session is gone
  assert(command(dual,"W1 55 2 5 ARM",263,1).ok);
  assert(command(dual,"W1 55 2 6 DRIVE 40 40 250",264,1).ok && l==40); // BLE uses the same configured PWM ceiling
  dual.tick(600);assert(l==0);
  // The retired identity stays retired: the returning owner must present the new session the ESP
  // issued for it, not the one it lost.
  assert(rejected(dual,"W1 41 3 7 TAKEOVER",601,2,"RETIRED_SESSION"));
  assert(command(dual,"W1 42 3 8 TAKEOVER",601,2).ok && dual.source()==2); // and back, the same way
  assert(command(dual,"W1 42 3 9 ARM",602,2).ok);
  assert(command(dual,"W1 42 3 10 DRIVE 100 100 250",603,2).ok && l==100);

  // ---- tick wrap, disabled controller, PWM floor and per-source ceiling ---------------------
  motorbench::Controller wrap(output,true);
  assert(command(wrap,"M1 77 1 1 HELLO",0xffffff00u,3).ok);
  wrap.tick(0x4db);assert(wrap.source()==3);
  wrap.tick(0x4dc);assert(wrap.source()==0);
  motorbench::Controller disabled(output,false);
  motorbench::Controller floor(output,true,120,80);
  assert(command(floor,"W1 91 1 1 HELLO",0,1).ok);
  assert(command(floor,"W1 91 1 2 ARM",1,1).ok);
  assert(command(floor,"W1 91 1 3 DRIVE 1 -1 250",2,1).ok && l==80 && r==-80);
  assert(command(floor,"W1 91 1 4 DRIVE 0 0 250",3,1).ok && l==0 && r==0);
  assert(command(floor,"W1 92 2 5 TAKEOVER",4,2).ok);
  assert(command(floor,"W1 92 2 6 ARM",5,2).ok);
  assert(command(floor,"W1 92 2 7 DRIVE 1 -1 250",6,2).ok && l==80 && r==-80);
  floor.releaseWifi();assert(floor.source()==0 && l==0 && r==0);
  motorbench::Controller bleLease(output,true);
  assert(command(bleLease,"W1 101 1 1 HELLO",0,1).ok);
  assert(command(bleLease,"W1 101 1 2 ARM",0,1).ok);
  assert(command(bleLease,"W1 101 1 3 DRIVE 60 60 250",0,1).ok);
  bleLease.releaseWifi();bleLease.tick(250);
  assert(bleLease.source()==1 && !bleLease.armed() && l==0 && bleLease.watchdogExpired());
  assert(command(disabled,"M1 88 1 1 HELLO",0,3).ok && !disabled.armed());

  // ---- closed-loop parity (owner decision 2026-10-14) ---------------------------------------
  // The transport no longer decides whether the closed loop exists: the speed callback does, and it
  // carries the hardware qualification (encoder validity, fault, enable). Without a callback nothing
  // may claim closed-loop support, on either link.
  motorbench::Controller loop(output,true,200);
  assert(command(loop,"W1 201 1 1 HELLO",0,1).ok);
  assert(command(loop,"W1 201 1 2 ARM",1,1).ok);
  // The refusal halts and re-blocks, so the operator must ARM again once the capability appears.
  assert(rejected(loop,"W1 201 1 3 SPEED 200 200 200",2,1,"SPEED_UNAVAILABLE"));
  loop.speedInterface(speedOutput,5000);
  assert(command(loop,"W1 201 2 4 ARM",3,1).ok);
  assert(command(loop,"W1 201 2 5 SPEED 200 -200 200",4,1).ok && speedLeft==200 && speedRight==-200);
  assert(command(loop,"W1 201 2 6 SPEEDWHEEL RR 300 200",5,1).ok && speedWheel==3);
  assert(command(loop,"W1 201 2 7 DRIVE 60 60 250",6,1).ok && l==60); // leaving the loop is explicit
  motorbench::Controller peers(output,true);
  assert(command(peers,"W1 300 1 1 HELLO",0,1).ok);
  assert(command(peers,"W1 300 1 2 ARM",1,1).ok);
  assert(command(peers,"W1 300 1 3 DRIVE 40 40 250",2,1).ok);
  assert(rejected(peers,"W1 301 1 1 HELLO",3,1,"OWNER_BUSY") && l==40);
  assert(rejected(peers,"W1 301 1 2 TAKEOVER",4,1,"OWNER_ACTIVE") && l==40);
  assert(command(peers,"W1 301 1 3 STATUS",5,1).ok && peers.session()==300);
  assert(rejected(peers,"W1 300 1 3 TAKEOVER",5,1,"OWNER_ACTIVE") && l==40);
  assert(rejected(peers,"W1 300 1 3 HELLO",5,1,"STALE") && l==40);
  auto beforeStop=peers.stopCounter();
  auto peerStop=command(peers,"W1 301 2 4 STOP",6,1);
  assert(peerStop.ok && !strcmp(peerStop.reason,"STOP") && l==0 && !peers.armed() && !peers.outputsLive());
  assert(peers.stopCounter()==beforeStop+1);
  assert(command(peers,"W1 301 2 5 TAKEOVER",7,1).ok && !peers.armed());
  assert(rejected(peers,"W1 300 2 6 TAKEOVER",8,1,"RETIRED_SESSION"));
  assert(peers.retiredSession(1,300) && !peers.retiredSession(1,301));
  assert(!peers.retiredSession(0,300) && !peers.retiredSession(4,300));
  puts("comm PASS: owner-separated dual link, explicit TAKEOVER, global STOP, readers, heartbeat, timeout, retired sessions, OTA inhibit, shared PWM ceiling, closed-loop parity");
}
