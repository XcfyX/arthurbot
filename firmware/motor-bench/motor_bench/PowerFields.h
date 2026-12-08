#pragma once
// Read-only INA226 HTTP telemetry. Reuses SensorBus's sampled snapshot: this file never talks
// directly to Wire, never touches the motor controller and never invents a battery SOC.
#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <math.h>
#include "SensorFields.h"

namespace motorfields {

// Intentionally bounded, with the same null semantics as SENSORSTATUS.
// atMs/ageMs belong to the last valid INA226 sample, not the faster IMU publish cycle.
inline bool powerStatusFields(char* out, size_t size, uint32_t boot, uint32_t nowMs,
                              const motorbus::Snapshot& sample) {
  if (!out || size < 256) return false;
  constexpr uint32_t kPowerStaleMs = 1000; // 10 Hz power sampling; >=1 s is not live.
  const bool haveSample = sample.powerAtMs != 0 && (sample.voltageValid || sample.currentValid);
  const bool fresh = haveSample && uint32_t(nowMs - sample.powerAtMs) <= kPowerStaleMs;
  const bool voltageValid = fresh && sample.voltageValid;
  const bool currentValid = fresh && sample.currentValid;
  const bool valid = voltageValid || currentValid;
  const char* reason = haveSample && !fresh ? "STALE"
                      : (sample.powerReason ? sample.powerReason : "UNKNOWN");
  const int ageMs = fresh ? int(uint32_t(nowMs - sample.powerAtMs)) : -1;
  int n = snprintf(out, size,
      "{\"ok\":true,\"protocol\":\"ESP-COMM/1.1\",\"result\":\"POWERSTATUS\","
      "\"boot\":%lu,\"at\":%lu,\"present\":%s,\"valid\":%s,\"reason\":\"%s\","
      "\"sampledAtMs\":",
      (unsigned long)boot,(unsigned long)nowMs,
      sample.powerPresent?"true":"false",valid?"true":"false",reason);
  if (n < 0 || size_t(n) >= size) return false;
  if (fresh) n += snprintf(out+n,size-size_t(n),"%lu",(unsigned long)sample.powerAtMs);
  else n += snprintf(out+n,size-size_t(n),"null");
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),",\"ageMs\":");
  if (n < 0 || size_t(n) >= size) return false;
  if (ageMs >= 0) n += snprintf(out+n,size-size_t(n),"%d",ageMs);
  else n += snprintf(out+n,size-size_t(n),"null");
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),
      ",\"voltageValid\":%s,\"currentValid\":%s,\"busV\":",
      voltageValid?"true":"false",currentValid?"true":"false");
  n=appendFloatOrNull(out,size,n,voltageValid?sample.busV:NAN,3);
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),",\"shuntMv\":");
  n=appendFloatOrNull(out,size,n,currentValid?sample.shuntMv:NAN,3);
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),",\"currentA\":");
  n=appendFloatOrNull(out,size,n,currentValid?sample.currentA:NAN,3);
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),",\"powerW\":");
  n=appendFloatOrNull(out,size,n,currentValid?sample.powerW:NAN,3);
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),",\"chargeMah\":");
  n=appendDoubleOrNull(out,size,n,currentValid?sample.chargeMah:NAN,3);
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),",\"energyWh\":");
  n=appendDoubleOrNull(out,size,n,currentValid?sample.energyWh:NAN,4);
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),",\"shuntOhm\":");
  n=appendFloatOrNull(out,size,n,sample.shuntOhm,6);
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),
      ",\"shuntVerified\":%s,\"currentCalibration\":\"%s\"",
      sample.shuntVerified?"true":"false",
      sample.shuntVerified?"OPERATOR_CONFIRMED":"CONFIG_DEFAULT_UNVERIFIED");
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out+n,size-size_t(n),
      ",\"calibrationRegister\":%u,\"underVoltage\":%s,\"overCurrent\":%s,"
      "\"socValid\":%s,\"socPercent\":",
      unsigned(sample.calibrationRegister),valid&&sample.underVoltage?"true":"false",
      valid&&sample.overCurrent?"true":"false",
      fresh&&sample.socValid?"true":"false");
  if(n<0||size_t(n)>=size)return false;
  if(fresh&&sample.socValid&&sample.socPercent>=0&&sample.socPercent<=100)
    n+=snprintf(out+n,size-size_t(n),"%d",sample.socPercent);
  else n+=snprintf(out+n,size-size_t(n),"null");
  if(n<0||size_t(n)>=size)return false;
  n+=snprintf(out+n,size-size_t(n),",\"socMethod\":\"%s\",\"socConfidence\":\"%s\",\"remainingMah\":",
    fresh&&sample.socValid?sample.socMethod:"UNAVAILABLE",
    fresh&&sample.socValid?sample.socConfidence:"NONE");
  n=appendFloatOrNull(out,size,n,fresh&&sample.socValid?sample.remainingMah:NAN,1);
  if(n<0||size_t(n)>=size)return false;
  n+=snprintf(out+n,size-size_t(n),",\"estimatedCapacityMah\":");
  n=appendFloatOrNull(out,size,n,fresh&&sample.socValid?sample.estimatedCapacityMah:NAN,0);
  if(n<0||size_t(n)>=size)return false;
  n+=snprintf(out+n,size-size_t(n),
    ",\"socModel\":\"3S_LIPO_3000MAH_SPEC\",\"socModelCalibrated\":false"
    ",\"socIntegrationHealthy\":%s,\"i2c\":{\"enabled\":%s,\"sda\":%d,\"scl\":%d}}",
    fresh&&sample.socValid&&sample.socIntegrationHealthy?"true":"false",
    I2C_ENABLED?"true":"false",I2C_SDA_PIN,I2C_SCL_PIN);
  return n > 0 && size_t(n) < size;
}

} // namespace motorfields
