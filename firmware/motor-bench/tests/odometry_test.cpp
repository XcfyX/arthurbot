#include "../motor_bench/Odometry.h"
#include "../motor_bench/CountWrap.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

static mibotodom::Input point(int32_t lf,int32_t lr,int32_t rf,int32_t rr,
                              uint32_t t,float gyro=0.0f,bool imu=true) {
  mibotodom::Input r{};
  r.counts[0]=lf;r.counts[1]=lr;r.counts[2]=rf;r.counts[3]=rr;
  for(bool& valid:r.encoderValid)valid=true;
  r.atMs=t;r.imuValid=imu;r.imuHeadingDeg=gyro;
  return r;
}
static void near(float a,float b,float eps=0.03f) { if(fabsf(a-b)>eps) {fprintf(stderr,"%.4f != %.4f\n",a,b);abort();} }
int main() {
  // 20 counts/mm, 200mm wheel separation. Heading 0 is forward X.
  mibotodom::Estimator odom(20.0f,200.0f);
  auto first=point(0,0,0,0,100);
  odom.update(first);
  assert(!odom.state().valid && !strcmp(odom.state().reason,"BASELINE"));
  auto straight=point(200,200,200,200,200);
  odom.update(straight);
  assert(odom.state().valid && !strcmp(odom.state().source,"FUSED"));
  near(odom.state().xMm,10.0f);near(odom.state().yMm,0);near(odom.state().linearMmS,100);
  char json[512];
  assert(mibotodom::formatJson(json,sizeof json,odom.state(),42,220,false));
  assert(strstr(json,"\"valid\":true") && strstr(json,"\"xMm\":10.00"));
  // Repeated encoder timestamp must never integrate the same counts twice.
  odom.update(straight);near(odom.state().xMm,10);
  // A plausible 90-degree in-place turn in two 200ms steps, each within gyro range.
  odom.update(point(100,100,300,300,400,45));
  odom.update(point(0,0,400,400,600,90));
  assert(!strcmp(odom.state().source,"GYRO"));
  near(odom.state().headingDeg,90,0.05f);near(odom.state().xMm,10,0.05f);
  // Subsequent forward motion now moves in local +Y.
  odom.update(point(200,200,600,600,700,90));
  near(odom.state().xMm,10,0.05f);near(odom.state().yMm,10,0.05f);
  // Encoder-only fallback must work without claiming fused yaw.
  odom.update(point(400,400,800,800,800,90,false));
  assert(!strcmp(odom.state().source,"ENCODER"));
  near(odom.state().yMm,20,0.05f);
  // Invalid wheel sample: mark unknown, then rebaseline without jumping position.
  auto bad=point(1000,1000,1000,1000,900);
  bad.encoderValid[2]=false;
  odom.update(bad);
  assert(!odom.state().valid);
  assert(mibotodom::formatJson(json,sizeof json,odom.state(),42,905,false));
  assert(strstr(json,"\"xMm\":null"));
  odom.update(point(2000,2000,2000,2000,1000));
  assert(!odom.state().valid);
  odom.update(point(2200,2200,2200,2200,1100));
  near(odom.state().yMm,30,0.05f);
  // No position is invented from HIL injected encoder counts.
  auto hil=point(9000,9000,9000,9000,1200);
  hil.hil=true;odom.update(hil);
  assert(!odom.state().valid && !strcmp(odom.state().reason,"HIL"));
  odom.update(point(2300,2300,2300,2300,1300));
  assert(!odom.state().valid);
  odom.update(point(2500,2500,2500,2500,1400));
  near(odom.state().yMm,40,0.05f);
  // A lost HTTP producer must report stale/null, not freeze a live position.
  assert(mibotodom::formatJson(json,sizeof json,odom.state(),42,1800,false));
  assert(strstr(json,"\"reason\":\"STALE\"") && strstr(json,"\"xMm\":null"));
  // A broken/restarted counter cannot teleport the chassis.
  odom.update(point(-999999,-999999,-999999,-999999,1500));
  assert(!odom.state().valid && !strcmp(odom.state().reason,"ENCODER_JUMP"));
  // Relative origin reset is independent from motor modes.
  const uint32_t priorOrigin=odom.state().originId;
  odom.reset();
  assert(odom.state().originId == priorOrigin + 1);
  odom.update(point(0,0,0,0,1600,179));
  odom.update(point(0,0,0,0,1700,-179));
  near(odom.state().headingDeg,2,0.05f);
  odom.reset();
  assert(!odom.state().initialized);
  assert(odom.state().originId == priorOrigin + 2);
  assert(mibotodom::formatJson(json,sizeof json,odom.state(),42,1800,false));
  assert(strstr(json,R"("originId":3)"));
  // Physical regression from the 2026-11-03 skid-steer trial: the two sides
  // turn in opposing directions but have very different grip/count magnitudes.
  // That asymmetry must not manufacture linear travel during an in-place pivot.
  mibotodom::Estimator asymmetricPivot(20.0f,200.0f);
  asymmetricPivot.update(point(0,0,0,0,100,0));
  for(int i=1;i<=8;++i) {
    asymmetricPivot.update(point(-100*i,-250*i,220*i,250*i,100+100*i,float(i*8)));
    assert(asymmetricPivot.state().valid);
    assert(!strcmp(asymmetricPivot.state().source,"GYRO"));
    near(asymmetricPivot.state().xMm,0);
    near(asymmetricPivot.state().yMm,0);
    near(asymmetricPivot.state().distanceMm,0);
    near(asymmetricPivot.state().linearMmS,0);
  }
  // The gate must not erase ordinary forward arcs with both wheel sides rolling.
  asymmetricPivot.update(point(-700,-1900,1960,2200,1000,66));
  assert(asymmetricPivot.state().valid);
  assert(!strcmp(asymmetricPivot.state().source,"FUSED"));
  near(asymmetricPivot.state().distanceMm,7.5f);
  // Independently measured wheel ratios must be honored per wheel, not averaged
  // as one shared counts/mm number. A scale change starts a distinct origin.
  mibotodom::Estimator calibrated(20.0f,200.0f);
  const float scales[4]={10.0f,20.0f,10.0f,20.0f};
  const float invalidScales[4]={10.0f,0.0f,10.0f,20.0f};
  assert(!calibrated.setWheelCountsPerMm(invalidScales));
  assert(calibrated.setWheelCountsPerMm(scales));
  assert(calibrated.state().originId==2);
  assert(!calibrated.setWheelCountsPerMm(scales));
  calibrated.update(point(0,0,0,0,100,0));
  calibrated.update(point(100,200,100,200,200,0));
  near(calibrated.state().xMm,10);
  near(calibrated.state().yMm,0);
  assert(calibrated.state().valid);
  const float defaults[4]={20.0f,20.0f,20.0f,20.0f};
  assert(calibrated.setWheelCountsPerMm(defaults));
  assert(calibrated.state().originId==3);
  assert(!calibrated.state().valid);

  // B4-06: a single 16-bit counter wrap is a small real delta, not a chassis jump. A value that
  // does not normalise into the interval's plausible range is still a jump and must not integrate.
  assert(countwrap::unwrap16(-32000,32000,2000)==1536);      // 65536 wrap forwards
  assert(countwrap::unwrap16(32000,-32000,2000)==-1536);     // and backwards
  assert(countwrap::unwrap16(40000,0,300)==40000);           // real jump stays a jump
  assert(countwrap::unwrap16(32000,32000,300)==0);
  assert(countwrap::unwrap16(100,0,300)==100);

  // Stationary ZUPT yaw-drift gate: slow gyro bias drift (<1.5 deg/s) while all wheels
  // are completely still must not spin headingDeg over time; real rotation (>1.5 deg/s) still integrates.
  mibotodom::Estimator parked(20.0f,200.0f);
  parked.update(point(0,0,0,0,1000,0.0f));
  for (int i=1;i<=100;++i) {
    parked.update(point(0,0,0,0,1000 + uint32_t(i)*100, 0.02f * float(i))); // 0.2 deg/s drift
  }
  near(parked.state().headingDeg, 0.0f, 0.01f);
  parked.update(point(0,0,0,0,11100, 2.0f + 5.0f)); // 50 deg/s real hand turn
  assert(parked.state().headingDeg > 4.5f);

  puts("odometry_test PASS");
}
