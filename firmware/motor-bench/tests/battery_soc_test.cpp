// Hybrid 3S LiPo SoC estimator: host tests, no Arduino or physical hardware required.
// Link with ../motor_bench/battery_percent.c (MIT voltage curve + stabilizer).
#include "../motor_bench/BatterySoc.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
using namespace mibotsoc;

static Reading r(uint32_t ms,float volts=11.46f,float amps=0.5f,
                 bool motorIdle=false,bool voltageOk=true,bool currentOk=true) {
  Reading v{};v.atMs=ms;v.busV=volts;v.currentA=amps;
  v.voltageValid=voltageOk;v.currentValid=currentOk;v.motorsIdle=motorIdle;
  return v;
}
static void firstBootVoltageIsApproximate() {
  Estimator x;
  x.update(r(1000,11.46f,0,true,true,false));
  const auto v=x.result();
  assert(v.valid && v.percent>=45 && v.percent<=55);
  assert(!strcmp(v.method,"VOLTAGE") && !strcmp(v.confidence,"LOW"));
  assert(!v.integrationHealthy);
}
static void coldStartUnderMotorLoadWaitsForRealEvidence() {
  Estimator x;
  x.update(r(1000,10.65f,3.0f,false));
  assert(!x.result().valid);
  assert(!x.result().integrationHealthy);
  x.update(r(1100,11.46f,0.0f,true));
  assert(x.result().valid && !strcmp(x.result().method,"VOLTAGE"));
  // A valid persisted state is better than dropping the battery to an
  // artificially low SoC when the motor depresses the voltage at reboot.
  Persist prior=x.persisted();assert(crediblePersist(prior));
  Estimator restarted;restarted.offerRestore(prior);
  restarted.update(r(2000,10.65f,3.0f,false));
  assert(restarted.result().valid && !strcmp(restarted.result().method,"RESTORED"));
  assert(fabsf(restarted.result().remainingMah-prior.remainingMah)<0.5f);
  assert(!strcmp(restarted.result().confidence,"LOW"));
}
static void dropoutDoesNotCountAsFiveMinutesRest() {
  Estimator x;
  x.update(r(1000,11.46f,0,true));
  Persist old=x.persisted();
  old.remainingMah=2700.0f;old.checksum=checksum(old);
  Estimator restored;restored.offerRestore(old);
  restored.update(r(2000,11.46f,0,true));
  restored.update(r(302000,11.46f,0,true)); // A silent 5-minute INA226 gap.
  assert(fabsf(restored.result().remainingMah-2700.0f)<0.01f);
  assert(!restored.result().integrationHealthy);
  // A genuine 5 minutes of continuous quiet readings can slowly pull toward OCV.
  for(uint32_t t=302100;t<=662100;t+=100)
    restored.update(r(t,11.46f,0,true));
  assert(restored.result().remainingMah<2700.0f);
}

static void currentIntegrationAndDirection() {
  Estimator x;
  x.update(r(1000,11.46f,0.0f,true));
  const float initial=x.result().remainingMah;
  // 600 seconds at 1 A -> 166.67 mAh consumed.
  for(uint32_t i=1;i<=6000;++i)
    x.update(r(1000+i*100,11.46f,1.0f));
  const float afterDischarge=x.result().remainingMah;
  assert(fabsf(afterDischarge-(initial-166.6667f))<0.8f);
  assert(!strcmp(x.result().method,"HYBRID"));
  assert(!strcmp(x.result().confidence,"MEDIUM"));
  // Charging through the shunt adds capacity, with the configured polarity.
  for(uint32_t i=6001;i<=9000;++i)
    x.update(r(1000+i*100,11.46f,-1.0f));
  assert(fabsf(x.result().remainingMah-(afterDischarge+83.333f))<0.8f);
}
static void missingSampleAndGapNeverIntegrateOldAmps() {
  Estimator x;
  x.update(r(1000,11.46f,0.0f,true));
  x.update(r(1100));
  float before=x.result().remainingMah;
  x.update(r(3'600'000,11.46f,2.0f)); // 1h gap: not 2000mAh consumption
  assert(fabsf(x.result().remainingMah-before)<0.001f);
  assert(!x.result().integrationHealthy);
  x.update(r(3'600'100,11.46f,1.0f, false,false,false));
  assert(!x.result().valid);
  x.update(r(3'600'200,11.46f,1.0f));
  assert(fabsf(x.result().remainingMah-before)<0.001f);
  x.update(r(3'600'300,11.46f,1.0f));
  assert(x.result().integrationHealthy);
  assert(x.result().remainingMah<before);
}
static void savedStateSurvivesRebootButNotBatterySwap() {
  Estimator first;first.update(r(1000,11.46f,0.0f,true));first.update(r(1100));
  Persist saved=first.persisted();
  assert(crediblePersist(saved));
  Estimator restored;
  restored.offerRestore(saved);
  restored.update(r(2000,11.46f));
  assert(!strcmp(restored.result().method,"RESTORED"));
  assert(fabsf(restored.result().remainingMah-saved.remainingMah)<0.5f);
  // Same calibration record with a pack charged while off: voltage jumps by >0.4V.
  Estimator changed;
  changed.offerRestore(saved);
  changed.update(r(2000,12.50f,0,true,true,false));
  assert(!strcmp(changed.result().method,"VOLTAGE"));
  assert(changed.result().percent>restored.result().percent);
  saved.checksum^=0x1u;
  assert(!crediblePersist(saved));
  Estimator corrupted;
  corrupted.offerRestore(saved);
  // An untrusted record and motor voltage sag must not seed a false OCV.
  corrupted.update(r(2000,10.65f,3.0f,false));
  assert(!corrupted.result().valid);
  corrupted.update(r(2100,11.46f,0.0f,true));
  assert(corrupted.result().valid);
  assert(!strcmp(corrupted.result().method,"VOLTAGE"));
}
static void fiveMinutesStationaryBlendsRatherThanSnaps() {
  Estimator x;
  x.update(r(1000,11.46f,0.0f,true));
  const float original=x.result().remainingMah;
  // Valid but inconsistent SoC after an earlier calibration: should converge slowly.
  Persist old=x.persisted();
  old.remainingMah=2700;old.checksum=checksum(old);
  Estimator lowLoad;
  lowLoad.offerRestore(old);
  lowLoad.update(r(1000,11.46f,0,true));
  assert(fabsf(lowLoad.result().remainingMah-2700)<0.1f);
  for(uint32_t i=1;i<=3600;++i)
    lowLoad.update(r(1000+i*100,11.46f,0.0f,true));
  assert(lowLoad.result().remainingMah<2700);
  assert(lowLoad.result().remainingMah>original);
  // Real drive cancels resting correction.
  auto before=lowLoad.result().remainingMah;
  for(uint32_t i=3601;i<=4200;++i)
    lowLoad.update(r(1000+i*100,11.46f,0.5f,false));
  assert(lowLoad.result().remainingMah<before);
}
static void sensorRecoveryKeepsDisplayRateLimited() {
  Estimator seed;
  seed.update(r(1000,11.46f,0.0f,true));
  Persist old=seed.persisted();
  old.remainingMah=2700.0f;
  old.checksum=checksum(old);
  Estimator x;
  x.offerRestore(old);
  x.update(r(1000,11.46f,0.0f,true));
  // The five-minute OCV correction moves internal SoC by several percent,
  // while the screen advances just one percentage point at a time.
  for(uint32_t i=1;i<=3000;++i)
    x.update(r(1000+i*100,11.46f,0.0f,true));
  const auto before=x.result();
  const int internalPercent=int(lroundf(100.0f*before.remainingMah/kCapacityMah));
  assert(before.valid && int(before.percent)>internalPercent);
  x.update(r(301100,11.46f,0.0f,true,false,false));
  assert(!x.result().valid);
  x.update(r(301200,11.46f,0.0f,true));
  const auto recovered=x.result();
  assert(recovered.valid);
  // Recovery must not re-prime the screen and skip to the raw estimate.
  assert(int(recovered.percent)>=int(before.percent)-1);
  assert(int(recovered.percent)<=int(before.percent));
}
static void noFakeNumberAndBoundedFlashSaves() {
  Estimator x;
  assert(!x.result().valid);
  x.update(r(1000,11.46f,1.0f,false,false,false));
  assert(!x.result().valid);
  // First valid frame seeds the counter; two subsequent valid intervals
  // qualify the initial NVS snapshot. A single integrated interval is not enough.
  x.update(r(1100,11.46f,0.0f,true));
  x.update(r(1200,11.46f,0.5f,false));
  assert(!x.shouldSave(1200,NAN,0));
  x.update(r(1300,11.46f,0.5f,false));
  assert(x.shouldSave(1300,NAN,0));
  assert(!x.shouldSave(1300,x.result().remainingMah,1300));
}
int main() {
  firstBootVoltageIsApproximate();
  coldStartUnderMotorLoadWaitsForRealEvidence();
  dropoutDoesNotCountAsFiveMinutesRest();
  currentIntegrationAndDirection();
  missingSampleAndGapNeverIntegrateOldAmps();
  savedStateSurvivesRebootButNotBatterySwap();
  fiveMinutesStationaryBlendsRatherThanSnaps();
  sensorRecoveryKeepsDisplayRateLimited();
  noFakeNumberAndBoundedFlashSaves();
  puts("PASS: hybrid 3S SOC voltage, coulomb, charge, rest, bad readings, restart");
  return 0;
}
