#pragma once
// Measured FM1828 mount geometry: validation, the single RAM write path, the NVS record shape,
// the map-readiness gate and the diagnostics document.
//
// Why this is a separate pure header (F4, 2026-12-01/02): the mount used to be settable only through
// USB U1 LMAPCFG, so a Wi-Fi-only client could never satisfy the `espLaserMount.valid()` gate and
// /api/lidar/map answered MAP_UNAVAILABLE forever. The fix adds an HTTP write route and an NVS
// record. FM1828LocalMapDevice.h cannot be compiled for the host (PSRAM, FreeRTOS mutexes, NVS),
// so the parts that must be tested - range rules, last-write-wins, the NVS record, the five-gate
// readiness rule and the info document - live here and are exercised by
// tests/fm1828_mount_config_test.cpp. The firmware calls the same functions: there is no second
// copy of the rules.
//
// Nothing here reads or writes hardware, motors, STOP/ARM state or UART. The mount is installation
// geometry, not motion permission.
#include "FM1828LocalGrid.h"
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

namespace fm1828mount {
// Same bounds as fm1828map::Mount::valid(); duplicated here so the refusal token names the rule
// that failed before a Mount is built.
static constexpr long kMaxForwardMm = 500;
static constexpr long kMaxLeftMm = 500;
static constexpr long kMaxYawMilliDeg = 180000;   // +-180.000 deg
// A POST body is four small integers; anything longer is not this document.
static constexpr size_t kMaxBodyBytes = 256;

struct Config {
  int forwardMm = 0;
  int leftMm = 0;
  int yawMilliDeg = 0;
  int directionSign = 0;
};

// The measured values are operator-supplied; software cannot prove a calibration from them.
// direction is +1/-1 only: 0 means "no sample rotation direction known" and must not be accepted.
inline bool valid(long forwardMm, long leftMm, long yawMilliDeg, int directionSign) {
  return (directionSign == 1 || directionSign == -1) &&
      forwardMm >= -kMaxForwardMm && forwardMm <= kMaxForwardMm &&
      leftMm >= -kMaxLeftMm && leftMm <= kMaxLeftMm &&
      yawMilliDeg >= -kMaxYawMilliDeg && yawMilliDeg <= kMaxYawMilliDeg;
}

inline int yawMilliDegOf(const fm1828map::Mount& mount) {
  return int(mount.yawDeg * 1000.0f + (mount.yawDeg >= 0.0f ? 0.5f : -0.5f));
}

inline bool buildMount(long forwardMm, long leftMm, long yawMilliDeg, int directionSign,
                       fm1828map::Mount& out) {
  if (!valid(forwardMm, leftMm, yawMilliDeg, directionSign)) return false;
  fm1828map::Mount mount{};
  mount.measured = true;
  mount.forwardMm = forwardMm;
  mount.leftMm = leftMm;
  mount.yawDeg = float(yawMilliDeg) / 1000.0f;
  mount.directionSign = directionSign;
  if (!mount.valid()) return false;   // belt and braces: same ranges, one definition
  out = mount;
  return true;
}

// THE unified write. USB LMAPCFG and POST /api/lidar/map/config both call this, on the same
// espLaserMount + espLaserConfigRevision pair, under the map mutex. The last accepted write wins:
// a later request overwrites every field, and every accepted write bumps the revision so a page
// sequence or snapshot taken from the previous geometry cannot be mistaken for the new one.
// A refused write changes nothing, including the revision.
inline bool apply(fm1828map::Mount& mount, uint32_t& revision,
                  long forwardMm, long leftMm, long yawMilliDeg, int directionSign,
                  const char*& reason) {
  fm1828map::Mount next{};
  if (!buildMount(forwardMm, leftMm, yawMilliDeg, directionSign, next)) {
    reason = "INVALID_MEASURED_MOUNT";
    return false;
  }
  mount = next;
  ++revision;
  reason = "MOUNT_ACCEPTED";
  return true;
}

// ---- POST /api/lidar/map/config body ---------------------------------------------------------
// Deliberately tiny and strict: the document is exactly {"forwardMm":n,"leftMm":n,
// "yawMilliDeg":n,"direction":+1|-1}. Unknown, duplicate or missing keys are refused instead of
// silently ignored - a typo like "forward":30 must not leave the old value in place and answer ok.
inline bool readInteger(const char* body, size_t length, size_t& at, long& value) {
  bool negative = false;
  size_t i = at;
  if (i < length && (body[i] == '-' || body[i] == '+')) {
    negative = body[i] == '-';
    ++i;
  }
  if (i >= length || body[i] < '0' || body[i] > '9') return false;
  long magnitude = 0;
  unsigned digits = 0;
  while (i < length && body[i] >= '0' && body[i] <= '9') {
    if (++digits > 6) return false;   // |value| <= 999999 covers every legal field
    magnitude = magnitude * 10 + long(body[i] - '0');
    ++i;
  }
  // A fraction or exponent is not an integer field; refuse rather than truncate.
  if (i < length && (body[i] == '.' || body[i] == 'e' || body[i] == 'E')) return false;
  value = negative ? -magnitude : magnitude;
  at = i;
  return true;
}

inline void skipSpace(const char* body, size_t length, size_t& at) {
  while (at < length && (body[at] == ' ' || body[at] == '\t' ||
                         body[at] == '\r' || body[at] == '\n')) ++at;
}

inline bool parseBody(const char* body, size_t length, Config& out, const char*& reason) {
  Config config{};
  bool hasForward = false, hasLeft = false, hasYaw = false, hasDirection = false;
  size_t at = 0;
  skipSpace(body, length, at);
  if (at >= length || body[at] != '{') { reason = "MOUNT_BODY_NOT_OBJECT"; return false; }
  ++at;
  skipSpace(body, length, at);
  if (at < length && body[at] == '}') {
    ++at;
    skipSpace(body, length, at);
    reason = at == length ? "MOUNT_FIELD_MISSING" : "MOUNT_BODY_TRAILING";
    return false;
  }
  for (;;) {
    skipSpace(body, length, at);
    if (at >= length || body[at] != '"') { reason = "MOUNT_BODY_MALFORMED"; return false; }
    ++at;
    char key[24]{};
    unsigned keyLength = 0;
    while (at < length && body[at] != '"') {
      if (keyLength + 1 >= sizeof key) { reason = "MOUNT_FIELD_UNKNOWN"; return false; }
      key[keyLength++] = body[at++];
    }
    if (at >= length) { reason = "MOUNT_BODY_MALFORMED"; return false; }
    ++at;
    skipSpace(body, length, at);
    if (at >= length || body[at] != ':') { reason = "MOUNT_BODY_MALFORMED"; return false; }
    ++at;
    skipSpace(body, length, at);
    long value = 0;
    if (!readInteger(body, length, at, value)) { reason = "MOUNT_VALUE_NOT_INTEGER"; return false; }
    bool* seen = nullptr;
    int* target = nullptr;
    if (!strcmp(key, "forwardMm")) { seen = &hasForward; target = &config.forwardMm; }
    else if (!strcmp(key, "leftMm")) { seen = &hasLeft; target = &config.leftMm; }
    else if (!strcmp(key, "yawMilliDeg")) { seen = &hasYaw; target = &config.yawMilliDeg; }
    else if (!strcmp(key, "direction")) { seen = &hasDirection; target = &config.directionSign; }
    else { reason = "MOUNT_FIELD_UNKNOWN"; return false; }
    if (*seen) { reason = "MOUNT_FIELD_DUPLICATE"; return false; }
    *seen = true;
    *target = int(value);
    skipSpace(body, length, at);
    if (at >= length) { reason = "MOUNT_BODY_MALFORMED"; return false; }
    if (body[at] == ',') { ++at; continue; }
    if (body[at] == '}') { ++at; break; }
    reason = "MOUNT_BODY_MALFORMED";
    return false;
  }
  skipSpace(body, length, at);
  if (at != length) { reason = "MOUNT_BODY_TRAILING"; return false; }
  if (!(hasForward && hasLeft && hasYaw && hasDirection)) {
    reason = "MOUNT_FIELD_MISSING";
    return false;
  }
  if (!valid(config.forwardMm, config.leftMm, config.yawMilliDeg, config.directionSign)) {
    reason = "INVALID_MEASURED_MOUNT";
    return false;
  }
  out = config;
  reason = nullptr;
  return true;
}

// ---- NVS record ------------------------------------------------------------------------------
// yaw is stored as integer milli-degrees, never as the float, so a reload reproduces the value the
// operator typed instead of whatever a float round-trip produced.
struct Record {
  uint32_t version;
  int32_t forwardMm;
  int32_t leftMm;
  int32_t yawMilliDeg;
  int32_t directionSign;
};
static constexpr uint32_t kRecordVersion = 1;

inline bool makeRecord(const fm1828map::Mount& mount, Record& out) {
  if (!mount.valid()) return false;
  Record record{};
  record.version = kRecordVersion;
  record.forwardMm = int32_t(mount.forwardMm);
  record.leftMm = int32_t(mount.leftMm);
  record.yawMilliDeg = int32_t(yawMilliDegOf(mount));
  record.directionSign = int32_t(mount.directionSign);
  out = record;
  return true;
}

// A record that fails any rule is rejected whole: a boot must not install half a calibration.
inline bool fromRecord(const Record& record, fm1828map::Mount& out) {
  if (record.version != kRecordVersion) return false;
  // int32 -> int on this target is the same width; keep the conversion explicit.
  return buildMount(int(record.forwardMm), int(record.leftMm),
                    int(record.yawMilliDeg), int(record.directionSign), out);
}

// ---- diagnostics: GET /api/lidar/map/info ----------------------------------------------------
// The five gates that decide whether /api/lidar/map can produce a frame, all visible in one
// document so a missing mount cannot look like a stale sweep or a changed origin.
struct Info {
  bool configured = false;      // espLaserMount.valid()
  int forwardMm = 0;
  int leftMm = 0;
  int yawMilliDeg = 0;
  int directionSign = 0;
  bool startRequested = false;  // fm1828StartRequested
  uint32_t originId = 0;        // grid origin
  uint32_t odomOriginId = 0;    // current ODOM origin
  uint32_t acceptedSweeps = 0;
  uint32_t lastSweepAgeMs = 0;  // 0 when no sweep was ever accepted (guarded by acceptedSweeps)
};

static constexpr uint32_t kFreshSweepMs = 3000;

inline bool ready(const Info& info) {
  return info.configured && info.startRequested &&
      info.originId == info.odomOriginId && info.acceptedSweeps > 0 &&
      info.lastSweepAgeMs <= kFreshSweepMs;
}

inline const char* readyReason(const Info& info) {
  if (!info.configured) return "MOUNT_NOT_CONFIGURED";
  if (!info.startRequested) return "LIDAR_NOT_STARTED";
  if (info.originId != info.odomOriginId) return "ORIGIN_CHANGED";
  if (!info.acceptedSweeps) return "NO_SWEEP";
  if (info.lastSweepAgeMs > kFreshSweepMs) return "STALE_SWEEP";
  return "READY";
}

// `extra` is an optional pre-formatted object member (e.g. ,"persisted":true) appended before the
// closing brace; it is only ever built from literals in the firmware.
inline bool formatInfo(char* out, size_t capacity, uint32_t boot, bool ok, const char* reason,
                       const Info& info, const char* extra = nullptr) {
  char reasonField[96]{};
  if (reason) snprintf(reasonField, sizeof reasonField, ",\"reason\":\"%s\"", reason);
  const int n = snprintf(out, capacity,
                         "{\"ok\":%s,\"boot\":%lu,\"device\":\"FM1828\","
                         "\"mountValid\":%s,\"forwardMm\":%d,\"leftMm\":%d,"
                         "\"yawMilliDeg\":%d,\"direction\":%d,"
                         "\"startRequested\":%s,\"originId\":%lu,\"odomOriginId\":%lu,"
                         "\"acceptedSweeps\":%lu,\"lastSweepAgeMs\":%lu,"
                         "\"ready\":%s%s%s}",
                         ok ? "true" : "false", (unsigned long)boot,
                         info.configured ? "true" : "false",
                         info.forwardMm, info.leftMm, info.yawMilliDeg, info.directionSign,
                         info.startRequested ? "true" : "false",
                         (unsigned long)info.originId, (unsigned long)info.odomOriginId,
                         (unsigned long)info.acceptedSweeps, (unsigned long)info.lastSweepAgeMs,
                         ready(info) ? "true" : "false",
                         reasonField, extra ? extra : "");
  return n >= 0 && size_t(n) < capacity;
}
}  // namespace fm1828mount
