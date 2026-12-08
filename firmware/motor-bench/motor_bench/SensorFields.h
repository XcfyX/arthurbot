#pragma once
// `SENSORSTATUS` payload: one bounded, self-describing frame for both sensors.
//
// Why a separate response instead of adding fields to STATUS: the existing W1 STATUS is already at
// 1947 of its 2048 bytes (docs/leader/SENSOR_CONTRACT.md section 4). Adding eleven sensor numbers to
// it would either overflow the buffer or silently truncate the motion fields, and a truncated
// status frame is worse than no sensor data at all. The same reasoning produced `GOALSTATUS`, which
// this mirrors: an `snprintf` into a caller-supplied buffer, a `size_t` check on the result, and a
// compact refusal frame when it does not fit.
//
// The rule that shapes every branch here: **unknown is null, never zero.** A sensor that did not
// answer must not print 0.00 V / 0.00 A, because those read as measurements. Field names are frozen
// by the contract; extra fields may be added but none may be renamed.

#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <math.h>

#include "Config.h"
#include "SensorBus.h"

namespace motorfields {

// Bounded writer for one optional float. Prints `null` for NaN, which is how SensorBus.Snapshot
// says "no number", so every consumer sees the same three states: a value, or null.
inline int appendFloatOrNull(char* out, size_t size, int written, float value, int decimals) {
  if (written < 0) return written;
  if (size_t(written) >= size) return written;
  if (isnan(value)) return written + snprintf(out + written, size - size_t(written), "null");
  return written + snprintf(out + written, size - size_t(written), "%.*f", decimals, double(value));
}

// Optional double (the accumulators are accumulated in double). Same null rule.
inline int appendDoubleOrNull(char* out, size_t size, int written, double value, int decimals) {
  if (written < 0) return written;
  if (size_t(written) >= size) return written;
  if (isnan(value)) return written + snprintf(out + written, size - size_t(written), "null");
  return written + snprintf(out + written, size - size_t(written), "%.*f", decimals, value);
}

// `{ "accelG": [x,y,z] }`-style array of three optional floats.
inline int appendTriple(char* out, size_t size, int written, const float v[3], int decimals) {
  written = (written < 0 || size_t(written) >= size) ? written
                                                    : written + snprintf(out + written, size - size_t(written), "[");
  for (int i = 0; i < 3; ++i) {
    if (i) written = (written < 0 || size_t(written) >= size) ? written
                                                             : written + snprintf(out + written, size - size_t(written), ",");
    written = appendFloatOrNull(out, size, written, v[i], decimals);
  }
  return (written < 0 || size_t(written) >= size) ? written
                                                 : written + snprintf(out + written, size - size_t(written), "]");
}

// B4c-13: one token that answers "is the I2C sensor set actually healthy", instead of the old
// `enabled ? READY : DISABLED` which called a bus READY even when neither device answered.
// DOWN = enabled but neither module present; DEGRADED = one module or one invalid frame;
// READY = both present and both last frames valid.
inline const char* busToken(const motorbus::Snapshot& s) {
  if (!I2C_ENABLED) return "DISABLED";
  const bool imu = s.imuPresent, power = s.powerPresent;
  if (!imu && !power) return "DOWN";
  if (imu && power && s.imuValid && (s.powerValid || s.voltageValid)) return "READY";
  return "DEGRADED";
}

// Serialise one snapshot.
//
// Returns true when [out] holds a complete frame. Returns false when the frame did not fit, in which
// case the caller must send the refusal frame instead of a truncated one — the whole point of the
// bounded buffer is that a partial payload can never be mistaken for a whole one.
inline bool sensorStatusFields(char* out, size_t size, uint32_t boot, const motorbus::Snapshot& s,
                               uint32_t nowMs = 0) {
  if (!out || size < 256) return false;
  // Historical callers can use snapshot time; live firmware passes millis() so
  // an I2C task that stops publishing cannot keep a stale SoC alive forever.
  const uint32_t observedAt = nowMs ? nowMs : s.sampledAt;
  const bool hadPower = s.powerAtMs != 0 && (s.voltageValid || s.currentValid);
  const bool powerFresh = hadPower && uint32_t(observedAt - s.powerAtMs) <= 1000;
  const bool voltageLive = powerFresh && s.voltageValid;
  const bool currentLive = powerFresh && s.currentValid;
  const bool socLive = voltageLive && s.socValid && s.socPercent >= 0 && s.socPercent <= 100;
  const bool enabled = I2C_ENABLED;
  const char* bus = busToken(s);
  int n = snprintf(
      out, size,
      "{\"protocol\":\"ESP-COMM/1.1\",\"boot\":%lu,\"at\":%lu,\"ok\":true,\"result\":\"SENSORSTATUS\","
      "\"sampledAt\":%lu,\"samples\":%lu,"
      "\"i2c\":{\"sda\":%d,\"scl\":%d,\"enabled\":%s,\"bus\":\"%s\",\"samples\":%lu,\"errors\":%lu},",
      (unsigned long)boot, (unsigned long)s.sampledAt, (unsigned long)s.sampledAt,
      (unsigned long)s.samples, I2C_SDA_PIN, I2C_SCL_PIN, enabled ? "true" : "false", bus,
      (unsigned long)s.samples, (unsigned long)s.i2cErrors);
  if (n < 0 || size_t(n) >= size) return false;

  n = (n < 0 || size_t(n) >= size) ? n
                                   : n + snprintf(out + n, size - size_t(n),
                                                  "\"imu\":{\"present\":%s,\"valid\":%s,\"reason\":\"%s\",\"atMs\":%lu,\"accelG\":",
                                                  s.imuPresent ? "true" : "false", s.imuValid ? "true" : "false",
                                                  s.imuReason ? s.imuReason : "UNKNOWN", (unsigned long)s.sampledAt);
  n = appendTriple(out, size, n, s.accelG, 4);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"gyroDps\":");
  n = appendTriple(out, size, n, s.gyroDps, 3);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"pitchDeg\":");
  n = appendFloatOrNull(out, size, n, s.pitchDeg, 2);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"rollDeg\":");
  n = appendFloatOrNull(out, size, n, s.rollDeg, 2);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"yawRateDps\":");
  n = appendFloatOrNull(out, size, n, s.yawRateDps, 2);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"headingDeg\":");
  n = appendFloatOrNull(out, size, n, s.headingDeg, 2);
  if (n < 0 || size_t(n) >= size) return false;
  // headingIntegrated is always true: the heading is an integral of the gyro, not a measurement, and
  // a consumer that renders it as a measured bearing would be reading a guess as a fact.
  n = n + snprintf(out + n, size - size_t(n),
                   ",\"headingIntegrated\":true,\"biasCalibrated\":%s,\"biasDps\":",
                   s.biasCalibrated ? "true" : "false");
  n = appendTriple(out, size, n, s.biasDps, 4);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), "},");
  if (n < 0 || size_t(n) >= size) return false;

  n = n + snprintf(out + n, size - size_t(n),
                   "\"power\":{\"present\":%s,\"valid\":%s,\"reason\":\"%s\",\"atMs\":",
                   s.powerPresent ? "true" : "false", powerFresh && s.powerValid ? "true" : "false",
                   hadPower && !powerFresh ? "STALE" : (s.powerReason ? s.powerReason : "UNKNOWN"));
  if (n < 0 || size_t(n) >= size) return false;
  if (powerFresh)
    n += snprintf(out + n, size - size_t(n), "%lu", (unsigned long)s.powerAtMs);
  else n += snprintf(out + n, size - size_t(n), "null");
  if (n < 0 || size_t(n) >= size) return false;
  n += snprintf(out + n, size - size_t(n), ",\"busV\":");
  n = appendFloatOrNull(out, size, n, voltageLive ? s.busV : NAN, 3);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"shuntMv\":");
  n = appendFloatOrNull(out, size, n, currentLive ? s.shuntMv : NAN, 3);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"currentA\":");
  n = appendFloatOrNull(out, size, n, currentLive ? s.currentA : NAN, 3);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"powerW\":");
  n = appendFloatOrNull(out, size, n, currentLive ? s.powerW : NAN, 3);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"chargeMah\":");
  n = appendDoubleOrNull(out, size, n, currentLive ? s.chargeMah : NAN, 3);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"energyWh\":");
  n = appendDoubleOrNull(out, size, n, currentLive ? s.energyWh : NAN, 4);
  n = (n < 0 || size_t(n) >= size) ? n : n + snprintf(out + n, size - size_t(n), ",\"shuntOhm\":");
  n = appendFloatOrNull(out, size, n, s.shuntOhm, 6);
  if (n < 0 || size_t(n) >= size) return false;
  n = n + snprintf(out + n, size - size_t(n),
                   ",\"shuntVerified\":%s,\"currentCalibration\":\"%s\"",
                   s.shuntVerified ? "true" : "false",
                   s.shuntVerified ? "OPERATOR_CONFIRMED" : "CONFIG_DEFAULT_UNVERIFIED");
  if (n < 0 || size_t(n) >= size) return false;
  n = n + snprintf(out + n, size - size_t(n),
                   ",\"calibrationRegister\":%u,\"voltageValid\":%s,\"currentValid\":%s,"
                   "\"underVoltage\":%s,\"overCurrent\":%s,\"socValid\":%s,\"socPercent\":",
                   unsigned(s.calibrationRegister), voltageLive ? "true" : "false",
                   currentLive ? "true" : "false", powerFresh && s.underVoltage ? "true" : "false",
                   powerFresh && s.overCurrent ? "true" : "false", socLive ? "true" : "false");
  if (n < 0 || size_t(n) >= size) return false;
  if(socLive)
    n+=snprintf(out+n,size-size_t(n),"%d",s.socPercent);
  else n+=snprintf(out+n,size-size_t(n),"null");
  if (n < 0 || size_t(n) >= size) return false;
  n+=snprintf(out+n,size-size_t(n),",\"socMethod\":\"%s\",\"socConfidence\":\"%s\",\"remainingMah\":",
    socLive?s.socMethod:"UNAVAILABLE",socLive?s.socConfidence:"NONE");
  n=appendFloatOrNull(out,size,n,socLive?s.remainingMah:NAN,1);
  if(n<0 || size_t(n)>=size)return false;
  n+=snprintf(out+n,size-size_t(n),",\"estimatedCapacityMah\":");
  n=appendFloatOrNull(out,size,n,socLive?s.estimatedCapacityMah:NAN,0);
  if(n<0 || size_t(n)>=size)return false;
  n+=snprintf(out+n,size-size_t(n),",\"socIntegrationHealthy\":%s}}",
    socLive&&s.socIntegrationHealthy?"true":"false");
  return n > 0 && size_t(n) < size;
}

// The frame sent instead of a truncated one. Same shape as CountFields.h's overflow refusal so a
// client needs one code path for "the body could not compose the payload".
inline bool sensorStatusOverflow(char* out, size_t size) {
  const int n = snprintf(out, size, "{\"ok\":false,\"result\":\"SENSOR_STATUS_OVERFLOW\"}");
  return n > 0 && size_t(n) < size;
}

}  // namespace motorfields
