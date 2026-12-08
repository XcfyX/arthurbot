// Native host test for the ESP local grid (run by scripts/run-fw-tests.ps1 and the ESP smoke key).
#include "../motor_bench/FM1828LocalGrid.h"
#include <assert.h>
#include <stdio.h>

int main() {
  using namespace fm1828map;
  static_assert(LocalGrid::bytes() == 6400, "RAM grid should be bounded");
  LocalGrid map;
  Mount mount{};
  Pose pose{};
  pose.valid=true; pose.originId=3; pose.atMs=1000;
  Scan scan{};
  scan.originId=3; scan.revolution=1; scan.capturedAtMs=1000;
  for (unsigned i=0;i<kRays;++i) scan.mm[i]=1000;
  assert(!map.integrate(scan,pose,mount,1005)); // unmeasured = no map
  assert(map.stats().acceptedSweeps==0);
  mount.measured=true; mount.directionSign=1;
  assert(map.integrate(scan,pose,mount,1010));
  assert(map.stats().originId==3 && map.stats().generation==1);
  assert(map.stats().freeCells>0 && map.stats().blockedCells>0);
  assert(map.cell(40,45)==1); // along +x sector, ray-free
  assert(map.cell(40,49)==2); // floor-grid endpoint at ~999mm in +x
  assert(!map.integrate(scan,pose,mount,1012)); // no repeated sweep vote
  assert(map.stats().skippedDuplicate==1);
  assert(map.stats().generation==1);
  scan.revolution=2; scan.capturedAtMs=1400; pose.atMs=1400;
  pose.linearMmS=250;
  assert(!map.integrate(scan,pose,mount,1410)); // moving: skip evidence, not STOP
  assert(map.stats().generation==1 && map.stats().skippedMoving==1);
  pose.linearMmS=0;
  assert(map.integrate(scan,pose,mount,1410));
  assert(map.stats().generation==2);
  scan.revolution=3; scan.capturedAtMs=1800; pose.atMs=1800;
  scan.originId=4; // mismatched pose must never bring old origin into new map
  assert(!map.integrate(scan,pose,mount,1810));
  assert(map.stats().originId==3);
  pose.originId=4;
  assert(map.integrate(scan,pose,mount,1810));
  assert(map.stats().originId==4 && map.stats().generation==1);
  assert(map.stats().acceptedSweeps==1);
  scan.revolution=4; scan.capturedAtMs=2300; pose.atMs=2300;
  for (unsigned i=0;i<kRays;++i) scan.mm[i]=0;
  assert(!map.integrate(scan,pose,mount,2305));
  assert(map.stats().generation==1);
  map.reset(5);
  assert(map.stats().freeCells==0 && map.stats().blockedCells==0);
  assert(map.cell(40,50)==0);

  // Stationary sweep cap: after 5 sweeps at the same pose, further stationary sweeps are skipped
  // until the robot actually moves (>=15mm or >=1.5 deg), preventing long-idle map smearing.
  for (unsigned i=0;i<kRays;++i) scan.mm[i]=1000;
  scan.originId=5; pose.originId=5; pose.xMm=0; pose.yMm=0; pose.headingDeg=0; pose.linearMmS=0; pose.angularDps=0;
  for (uint32_t r=10;r<20;++r) {
    scan.revolution=r; scan.capturedAtMs=3000+r*200;
    // Pose timestamp slightly older than scan.capturedAtMs (common when lidar finishes between 20ms odom ticks)
    pose.atMs=scan.capturedAtMs-15;
    const bool ok = map.integrate(scan,pose,mount,scan.capturedAtMs+10);
    assert(ok == (r < 15));
    // Even after the 5-sweep stationary cap skips grid writes, lastSweepAtMs stays fresh.
    assert(map.stats().lastSweepAtMs == scan.capturedAtMs);
  }
  assert(map.stats().acceptedSweeps==5);
  pose.xMm=25; // moved >15mm: resumes integration immediately
  scan.revolution=21; scan.capturedAtMs=8000; pose.atMs=7985;
  assert(map.integrate(scan,pose,mount,8010));
  assert(map.stats().acceptedSweeps==6);

  puts("FM1828 ESP local grid offline contract OK");
}