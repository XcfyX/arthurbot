// Native host test for the bounded reactive probe (run by scripts/run-fw-tests.ps1 and the ESP smoke key).
#include "../motor_bench/FM1828ReactiveProbe.h"
#include <assert.h>
#include <stdio.h>
using namespace fm1828l2;
static fm1828guard::SweepEvidence scan(int frontMm,uint32_t ms,uint32_t rev) {
  uint16_t d[90];for(int i=0;i<90;++i)d[i]=1300;
  d[0]=uint16_t(frontMm); // measured front 2°
  return fm1828guard::analyze(d,1,rev,ms,0.0f,1);
}
static Input observed(int front=550,uint32_t now=1000) {
  Input in{};in.finiteForwardMove=true;in.guardActive=true;
  in.token=9;in.originId=1;in.nowMs=now;in.poseAtMs=now;
  in.poseValid=true;in.gyroUsed=true;in.headingDeg=0;
  in.traveledMm=100;in.scan=scan(front,now,1);
  return in;
}
int main() {
  Probe p;
  Input in=observed();
  assert(!p.active());
  assert(p.begin(in));
  assert(p.active()&&p.side()==1);
  auto d=p.tick(in);
  assert(d.outcome==Outcome::Drive&&d.leftPwm==-kPivotPwm&&d.rightPwm==kPivotPwm);
  in.nowMs=1450;in.poseAtMs=1450;in.scan=scan(1300,1450,2);
  in.headingDeg=61;
  d=p.tick(in);
  assert(d.outcome==Outcome::Drive&&d.leftPwm==0&&d.rightPwm==0);
  assert(d.phase==Phase::WaitCreepScan);
  // Reusing a sweep captured before the turn settled cannot authorize creep.
  in.nowMs=1500;in.poseAtMs=1500;
  d=p.tick(in);
  assert(d.outcome==Outcome::Drive&&d.leftPwm==0&&d.rightPwm==0);
  // One fresh completed revolution is insufficient: may contain moving rays.
  in.nowMs=1650;in.poseAtMs=1650;in.scan=scan(1300,1650,3);
  d=p.tick(in);
  assert(d.outcome==Outcome::Drive&&d.leftPwm==0&&d.rightPwm==0);
  in.nowMs=1850;in.poseAtMs=1850;in.scan=scan(1300,1850,4);
  d=p.tick(in);
  assert(d.outcome==Outcome::Drive&&d.leftPwm==kCreepPwm&&d.rightPwm==kCreepPwm);
  in.nowMs=2150;in.poseAtMs=2150;in.scan=scan(1300,2150,5);in.traveledMm=225;
  d=p.tick(in);
  assert(d.outcome==Outcome::Drive&&d.leftPwm==0&&d.rightPwm==0);
  assert(d.phase==Phase::WaitReturnScan);
  in.nowMs=2350;in.poseAtMs=2350;in.scan=scan(1300,2350,6);
  d=p.tick(in);
  assert(d.outcome==Outcome::Drive&&d.leftPwm==0&&d.rightPwm==0);
  in.nowMs=2550;in.poseAtMs=2550;in.scan=scan(1300,2550,7);
  d=p.tick(in);
  assert(d.outcome==Outcome::Drive&&d.leftPwm==kPivotPwm&&d.rightPwm==-kPivotPwm);
  in.nowMs=3000;in.poseAtMs=3000;in.scan=scan(1300,3000,9);in.headingDeg=3;
  d=p.tick(in);
  assert(d.outcome==Outcome::Stop&&d.why==Why::Completed&&!p.active());
  assert(p.completions()==1&&p.attempts()==1);
  // Guard OFF, no lawful finite MOVE, stale/unknown scans cannot initiate.
  in=observed();in.guardActive=false;assert(!p.begin(in));
  in.guardActive=true;in.finiteForwardMove=false;assert(!p.begin(in));
  in.finiteForwardMove=true;in.scan.coherent=false;assert(!p.begin(in));
  in=observed(400);assert(!p.begin(in)); // too close to pivot
  in=observed();in.scan.leftValid=0;in.scan.rightValid=0;assert(!p.begin(in));
  // During a live detour, scanner loss is always STOP, not a blind turn.
  in=observed();assert(p.begin(in));in.nowMs=2000;
  d=p.tick(in);assert(d.outcome==Outcome::Stop&&d.why==Why::ScanOrPoseLost);
  // Original owner's goal replaced or STOPped => cannot continue maneuver.
  in=observed();assert(p.begin(in));in.token=10;
  d=p.tick(in);assert(d.outcome==Outcome::Stop&&d.why==Why::GoalChanged);
  // Timeout, no heading progress, cannot spin indefinitely.
  in=observed();assert(p.begin(in));
  in.nowMs=2800;in.poseAtMs=2800;in.scan=scan(550,2800,2);
  d=p.tick(in);assert(d.outcome==Outcome::Stop&&d.why==Why::PhaseTimedOut);
  puts("FM1828 bounded reactive-probe source contract OK");
}
