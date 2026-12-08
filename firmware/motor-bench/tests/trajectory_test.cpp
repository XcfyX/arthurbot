#include "../motor_bench/TrajectoryHistory.h"
#include <assert.h>
#include <stdio.h>

static mibotodom::State sample(float x,float y,float h,uint32_t t,
                                uint32_t origin=1,bool valid=true) {
  mibotodom::State s{};
  s.valid=valid;s.initialized=true;s.atMs=t;s.originId=origin;
  s.xMm=x;s.yMm=y;s.headingDeg=h;
  return s;
}

int main() {
  mibottrail::History trail;
  trail.record(sample(0,0,0,100),false);
  assert(trail.page().count==1 && trail.page().points[0].breakBefore);

  // Windows semantics: mode changes are significant even before the 100ms rate limit.
  trail.record(sample(10,0,0,110),false);
  assert(trail.page().count==1);
  trail.record(sample(10,0,0,120),true);
  assert(trail.page().count==2 && trail.page().points[1].automatic);
  trail.record(sample(20,0,0,400),true);
  assert(trail.page().count==3);
  assert(trail.page(2).count==1 && trail.page(2).points[0].seq==3);
  assert(trail.page(0,2).count==2 && trail.page(0,2).hasMore);

  // Invalid data does not become a fabricated point or connect across dropout.
  trail.record(sample(0,0,0,450,1,false),false);
  trail.record(sample(25,0,0,550),false);
  assert(trail.page().count==4 && trail.page().points[3].breakBefore);
  // Same sample timestamp cannot be recorded twice.
  trail.record(sample(50,0,0,550),false);
  assert(trail.page().count==4);

  // Odom reset starts a new local origin and discards prior trajectory points.
  trail.record(sample(0,0,0,650,2),false);
  assert(trail.page().count==1 && trail.page().originId==2);
  assert(trail.page().points[0].seq==1 && trail.page().points[0].breakBefore);

  // Long valid idle periods never consume the bounded motion history.
  trail.reset(4);
  for(uint32_t at=1000;at<=251000;at+=250)
    trail.record(sample(0,0,0,at,4),false);
  assert(trail.page().count==1 && trail.page().dropped==0);
  trail.record(sample(5,0,0,251250,4),false);
  assert(trail.page().count==2 && !trail.page().points[1].breakBefore);
  // Real sample loss, unlike an idle, marks a break in the recorded history.
  trail.record(sample(8,0,0,254000,4),false);
  assert(trail.page().count==3 && trail.page().points[2].breakBefore);
  // Movement is recorded at most 10 times per second.
  trail.reset(5);
  for(uint32_t at=1000;at<2000;at+=20)
    trail.record(sample(float(at-1000),0,0,at,5),false);
  assert(trail.page().count==10);

  // The fixed buffer evicts old points, and cursors detect missed history.
  trail.reset(3);
  for(int i=0;i<mibottrail::kCapacity+20;++i)
    trail.record(sample(float(i),0,0,1000+uint32_t(i)*250,3),false);
  const auto first=trail.page(1);
  assert(first.available==mibottrail::kCapacity);
  assert(first.dropped==20 && first.truncated);
  assert(first.count==mibottrail::kMaxPage && first.hasMore);
  assert(first.oldestSeq==21 && first.points[0].seq==21 && first.nextAfter==84);
  const auto next=trail.page(first.nextAfter);
  assert(next.count==mibottrail::kMaxPage && !next.truncated && next.points[0].seq==85);
  const auto tail=trail.page();
  const auto pastEnd=trail.page(tail.newestSeq);
  assert(tail.newestSeq==uint32_t(mibottrail::kCapacity+20));
  assert(pastEnd.count==0 && !pastEnd.hasMore);

  // BLE transport pages are small-stack, sequential and preserve the ESP origin.
  trail.reset(5);
  for(int i=0;i<13;++i)
    trail.record(sample(float(i*3),0,0,5000+uint32_t(i)*250,5),false);
  const auto bleFirst=trail.blePage();
  assert(bleFirst.originId==5 && bleFirst.count==6 && bleFirst.hasMore);
  assert(bleFirst.points[0].seq==1 && bleFirst.nextAfter==6);
  const auto bleNext=trail.blePage(bleFirst.nextAfter);
  assert(bleNext.count==6 && bleNext.points[0].seq==7 && bleNext.nextAfter==12);
  const auto bleLast=trail.blePage(bleNext.nextAfter);
  assert(bleLast.count==1 && !bleLast.hasMore && bleLast.points[0].seq==13);

  // Fixed allocation: this remains bounded independent of uptime.
  assert(sizeof(mibottrail::History)<30000);
  puts("trajectory_test PASS");
}
