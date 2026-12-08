// Host-only contract tests for INA226's HTTP JSON representation (no Arduino/Wire).
#define MIBOT_I2C_SDA_PIN 8
#define MIBOT_I2C_SCL_PIN 9
#include "../motor_bench/PowerFields.h"
#ifdef NDEBUG
#error Assertions must be enabled
#endif
#include <assert.h>
#include <stdio.h>
#include <string.h>

static void absentIsNotZero() {
  motorbus::Snapshot s{};
  char out[768];
  assert(motorfields::powerStatusFields(out,sizeof out,11,3000,s));
  assert(strstr(out,"\"result\":\"POWERSTATUS\""));
  assert(strstr(out,"\"present\":false"));
  assert(strstr(out,"\"valid\":false"));
  assert(strstr(out,"\"busV\":null"));
  assert(strstr(out,"\"currentA\":null"));
  assert(strstr(out,"\"powerW\":null"));
  assert(strstr(out,"\"chargeMah\":null"));
  assert(strstr(out,"\"energyWh\":null"));
  assert(strstr(out,"\"socPercent\":null"));
  assert(strstr(out,"\"socValid\":false"));
  assert(strstr(out,"\"sampledAtMs\":null"));
  assert(strstr(out,"\"ageMs\":null"));
  printf("POWERSTATUS(absent) bytes=%zu\n",strlen(out));
}
static void validR010SampleAndAge() {
  motorbus::Snapshot s{};
  s.powerPresent=true;s.powerValid=true;s.powerReason="NONE";s.powerAtMs=1000;
  s.voltageValid=true;s.currentValid=true;
  s.busV=12.345f;s.shuntMv=12.34f;s.currentA=1.234f;s.powerW=15.235f;
  s.chargeMah=12.345;s.energyWh=0.15234;s.shuntOhm=.010f;
  s.calibrationRegister=512;s.overCurrent=true;
  char out[768];
  assert(motorfields::powerStatusFields(out,sizeof out,42,1050,s));
  assert(strstr(out,"\"boot\":42"));
  assert(strstr(out,"\"sampledAtMs\":1000"));
  assert(strstr(out,"\"ageMs\":50"));
  assert(strstr(out,"\"busV\":12.345"));
  assert(strstr(out,"\"currentA\":1.234"));
  assert(strstr(out,"\"powerW\":15.235"));
  assert(strstr(out,"\"chargeMah\":12.345"));
  assert(strstr(out,"\"energyWh\":0.1523"));
  assert(strstr(out,"\"calibrationRegister\":512"));
  assert(strstr(out,"\"shuntOhm\":0.010000"));
  // B4c-11: a config-default shunt is not a calibration; SENSORSHUNT confirmation flips the flag.
  assert(strstr(out,"\"shuntVerified\":false"));
  assert(strstr(out,"\"currentCalibration\":\"CONFIG_DEFAULT_UNVERIFIED\""));
  s.shuntVerified=true;
  assert(motorfields::powerStatusFields(out,sizeof out,42,1050,s));
  assert(strstr(out,"\"shuntVerified\":true"));
  assert(strstr(out,"\"currentCalibration\":\"OPERATOR_CONFIRMED\""));
  assert(strstr(out,"\"overCurrent\":true"));
  assert(strstr(out,"\"sda\":8"));
  assert(strstr(out,"\"scl\":9"));
  assert(strstr(out,"\"socPercent\":null"));
  // Published, fresh, confidence-qualified SoC is part of the same power frame.
  s.socValid=true;s.socPercent=73;s.remainingMah=2190;
  s.estimatedCapacityMah=3000;s.socMethod="HYBRID";
  s.socConfidence="MEDIUM";s.socIntegrationHealthy=true;
  assert(motorfields::powerStatusFields(out,sizeof out,42,1050,s));
  assert(strstr(out,"\"socValid\":true"));
  assert(strstr(out,"\"socPercent\":73"));
  assert(strstr(out,"\"remainingMah\":2190.0"));
  assert(strstr(out,"\"socMethod\":\"HYBRID\""));
  assert(strstr(out,"\"socConfidence\":\"MEDIUM\""));
  // Unified SENSORSTATUS must use the INA226 timestamp, not the faster IMU cycle.
  s.sampledAt=1040;
  char full[2048];
  assert(motorfields::sensorStatusFields(full,sizeof full,42,s,1050));
  const char* p=strstr(full,"\"power\":");
  assert(p && strstr(p,"\"atMs\":1000"));
  assert(p && strstr(p,"\"socPercent\":73"));
  assert(p && strstr(p,"\"socIntegrationHealthy\":true"));
  printf("POWERSTATUS(valid) bytes=%zu\n",strlen(out));
}
static void voltageWithoutCurrentIsAllowed() {
  motorbus::Snapshot s{};
  s.powerPresent=true;s.powerReason="READ_FAIL";s.powerAtMs=2000;
  s.powerValid=true;s.voltageValid=true;s.currentValid=false;
  s.busV=11.100f;s.shuntMv=10;s.currentA=2;s.powerW=22;
  s.chargeMah=55;s.energyWh=10;
  char out[768];
  assert(motorfields::powerStatusFields(out,sizeof out,77,2100,s));
  assert(strstr(out,"\"valid\":true"));
  assert(strstr(out,"\"voltageValid\":true"));
  assert(strstr(out,"\"currentValid\":false"));
  assert(strstr(out,"\"busV\":11.100"));
  assert(strstr(out,"\"shuntMv\":null"));
  assert(strstr(out,"\"currentA\":null"));
  assert(strstr(out,"\"powerW\":null"));
  assert(strstr(out,"\"chargeMah\":null"));
  assert(strstr(out,"\"energyWh\":null"));
}
static void staleFrameCannotMasqueradeAsLive() {
  motorbus::Snapshot s{};
  s.powerPresent=true;s.powerValid=true;s.powerReason="NONE";s.powerAtMs=1000;
  s.voltageValid=true;s.currentValid=true;s.busV=12;s.currentA=2;s.powerW=24;
  char out[768];
  assert(motorfields::powerStatusFields(out,sizeof out,77,2500,s));
  assert(strstr(out,"\"reason\":\"STALE\""));
  assert(strstr(out,"\"valid\":false"));
  assert(strstr(out,"\"busV\":null"));
  assert(strstr(out,"\"currentA\":null"));
  assert(strstr(out,"\"powerW\":null"));
  assert(strstr(out,"\"sampledAtMs\":null"));
  assert(strstr(out,"\"socPercent\":null"));
  assert(strstr(out,"\"socValid\":false"));
}
static void unifiedSensorStatusRejectsStaleBattery() {
  motorbus::Snapshot s{};
  s.sampledAt=1050;
  s.powerAtMs=1000;s.powerPresent=true;s.powerValid=true;
  s.voltageValid=true;s.currentValid=true;
  s.powerReason="NONE";s.busV=11.50f;s.currentA=0.50f;s.powerW=5.75f;
  s.chargeMah=25;s.energyWh=0.3;
  s.socValid=true;s.socPercent=67;s.remainingMah=2010;
  s.estimatedCapacityMah=3000;s.socMethod="HYBRID";
  s.socConfidence="MEDIUM";s.socIntegrationHealthy=true;
  char out[2048];
  assert(motorfields::sensorStatusFields(out,sizeof out,42,s,2501));
  const char* power=strstr(out,"\"power\":");
  assert(power);
  assert(strstr(power,"\"reason\":\"STALE\""));
  assert(strstr(power,"\"valid\":false"));
  assert(strstr(power,"\"atMs\":null"));
  assert(strstr(power,"\"voltageValid\":false"));
  assert(strstr(power,"\"currentValid\":false"));
  assert(strstr(power,"\"busV\":null"));
  assert(strstr(power,"\"currentA\":null"));
  assert(strstr(power,"\"powerW\":null"));
  assert(strstr(power,"\"socValid\":false"));
  assert(strstr(power,"\"socPercent\":null"));
  assert(strstr(power,"\"remainingMah\":null"));
  assert(strstr(power,"\"socMethod\":\"UNAVAILABLE\""));
  assert(strstr(power,"\"socIntegrationHealthy\":false"));
}
static void busHealthReflectsPresence() {
  motorbus::Snapshot s{};
  assert(!strcmp(motorfields::busToken(s),"DOWN")); // enabled but neither part answered
  s.imuPresent=true;
  assert(!strcmp(motorfields::busToken(s),"DEGRADED")); // one module only
  s.powerPresent=true;s.powerValid=true;s.voltageValid=true;
  assert(!strcmp(motorfields::busToken(s),"DEGRADED")); // IMU present but its frame is invalid
  s.imuValid=true;
  assert(!strcmp(motorfields::busToken(s),"READY"));
  char out[2048];
  assert(motorfields::sensorStatusFields(out,sizeof out,42,s,1010));
  assert(strstr(out,"\"i2c\":{\"sda\":8,\"scl\":9,\"enabled\":true,\"bus\":\"READY\""));
  assert(strstr(out,"\"errors\":0"));
}
static void boundedOutput() {
  motorbus::Snapshot s{};char tiny[64];
  assert(!motorfields::powerStatusFields(tiny,sizeof tiny,1,100,s));
}
int main(){
  absentIsNotZero();validR010SampleAndAge();
  busHealthReflectsPresence();
  voltageWithoutCurrentIsAllowed();staleFrameCannotMasqueradeAsLive();
  unifiedSensorStatusRejectsStaleBattery();boundedOutput();
  puts("PASS: HTTP INA226 power representation");
  return 0;
}
