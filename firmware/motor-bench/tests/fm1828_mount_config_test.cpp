// Host test for the measured mount model (FM1828MountConfig.h): the rules the USB LMAPCFG path and
// POST /api/lidar/map/config share. No ESP headers, no HTTP, no NVS: this pins the range checks,
// last-write-wins, the NVS record round-trip, the five-gate readiness document and the POST body
// parser, plus the call sites that must no longer clear the mount (F4, 2026-12-01).
#include "../motor_bench/FM1828MountConfig.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
using namespace fm1828mount;

static bool sameMount(const fm1828map::Mount& a, const fm1828map::Mount& b) {
  return a.valid() == b.valid() &&
      a.forwardMm == b.forwardMm && a.leftMm == b.leftMm &&
      yawMilliDegOf(a) == yawMilliDegOf(b) && a.directionSign == b.directionSign;
}

static void checkBoundaries() {
  fm1828map::Mount mount{};
  uint32_t revision = 0;
  const char* reason = nullptr;
  // Inclusive limits are accepted, and the accepted document is the one the operator typed.
  assert(apply(mount, revision, 500, 500, 180000, 1, reason));
  assert(reason && !strcmp(reason, "MOUNT_ACCEPTED"));
  assert(mount.valid() && mount.forwardMm == 500 && mount.leftMm == 500 &&
         yawMilliDegOf(mount) == 180000 && mount.directionSign == 1);
  assert(apply(mount, revision, -500, -500, -180000, -1, reason));
  assert(mount.valid() && mount.forwardMm == -500 && mount.leftMm == -500 &&
         yawMilliDegOf(mount) == -180000 && mount.directionSign == -1);

  // One step outside each range is refused, and a refusal changes neither the mount nor the revision.
  struct Case { long forward, left, yaw; int direction; };
  const Case refused[] = {
      {501, 0, 0, 1}, {-501, 0, 0, 1},
      {0, 501, 0, 1}, {0, -501, 0, 1},
      {0, 0, 180001, 1}, {0, 0, -180001, 1},
      {0, 0, 0, 0}, {0, 0, 0, 2}, {0, 0, 0, -2},
  };
  for (const Case& c : refused) {
    const fm1828map::Mount before = mount;
    const uint32_t revisionBefore = revision;
    assert(!apply(mount, revision, c.forward, c.left, c.yaw, c.direction, reason));
    assert(reason && !strcmp(reason, "INVALID_MEASURED_MOUNT"));
    assert(revision == revisionBefore && sameMount(before, mount));
  }
}

static void checkLastWriteWins() {
  // Both transports call the same function on the same pair, so "the last accepted write wins"
  // is a property of this function rather than of either caller.
  fm1828map::Mount mount{};
  uint32_t revision = 0;
  const char* reason = nullptr;
  assert(apply(mount, revision, 30, -12, 1500, 1, reason));
  assert(revision == 1 && mount.forwardMm == 30 && mount.leftMm == -12 &&
         yawMilliDegOf(mount) == 1500 && mount.directionSign == 1);
  // A USB-style write afterwards replaces every field; nothing from the first write survives.
  assert(apply(mount, revision, -20, 40, -2500, -1, reason));
  assert(revision == 2 && mount.forwardMm == -20 && mount.leftMm == 40 &&
         yawMilliDegOf(mount) == -2500 && mount.directionSign == -1);
  // An HTTP-style write after that wins again.
  assert(apply(mount, revision, 5, 6, 0, 1, reason));
  assert(revision == 3 && mount.forwardMm == 5 && mount.leftMm == 6 &&
         yawMilliDegOf(mount) == 0 && mount.directionSign == 1);
}

static void checkNvsRecord() {
  fm1828map::Mount mount{};
  uint32_t revision = 0;
  const char* reason = nullptr;
  assert(apply(mount, revision, -12, 25, -8000, -1, reason));
  Record record{};
  assert(makeRecord(mount, record));
  assert(record.version == kRecordVersion && record.forwardMm == -12 &&
         record.leftMm == 25 && record.yawMilliDeg == -8000 && record.directionSign == -1);
  // A reboot reloads exactly the measured value (integer milli-degrees, not a float round trip).
  fm1828map::Mount reloaded{};
  assert(fromRecord(record, reloaded));
  assert(sameMount(mount, reloaded));

  // A record that fails any rule is rejected whole instead of installing half a calibration.
  Record bad = record;
  bad.version = 99;
  assert(!fromRecord(bad, reloaded));
  bad = record;
  bad.forwardMm = 5001;
  assert(!fromRecord(bad, reloaded));
  bad = record;
  bad.yawMilliDeg = 180500;
  assert(!fromRecord(bad, reloaded));
  bad = record;
  bad.directionSign = 0;
  assert(!fromRecord(bad, reloaded));
  // An unconfigured mount has no record to write.
  const fm1828map::Mount unset{};
  assert(!makeRecord(unset, record));
}

static void checkInfoDocument() {
  Info info{};
  info.configured = true;
  info.forwardMm = -12;
  info.leftMm = 25;
  info.yawMilliDeg = -8000;
  info.directionSign = -1;
  info.startRequested = true;
  info.originId = 7;
  info.odomOriginId = 7;
  info.acceptedSweeps = 3;
  info.lastSweepAgeMs = 1200;

  char doc[640];
  assert(formatInfo(doc, sizeof doc, 4242, true, nullptr, info));
  assert(strstr(doc, "\"ok\":true") != nullptr);
  assert(strstr(doc, "\"device\":\"FM1828\"") != nullptr);
  assert(strstr(doc, "\"mountValid\":true") != nullptr);
  assert(strstr(doc, "\"forwardMm\":-12") != nullptr);
  assert(strstr(doc, "\"leftMm\":25") != nullptr);
  assert(strstr(doc, "\"yawMilliDeg\":-8000") != nullptr);
  assert(strstr(doc, "\"direction\":-1") != nullptr);
  assert(strstr(doc, "\"startRequested\":true") != nullptr);
  assert(strstr(doc, "\"originId\":7") != nullptr);
  assert(strstr(doc, "\"odomOriginId\":7") != nullptr);
  assert(strstr(doc, "\"acceptedSweeps\":3") != nullptr);
  assert(strstr(doc, "\"lastSweepAgeMs\":1200") != nullptr);
  assert(strstr(doc, "\"ready\":true") != nullptr);
  assert(strstr(doc, "\"reason\"") == nullptr);  // ready documents carry no refusal token
  assert(ready(info));
  assert(!strcmp(readyReason(info), "READY"));

  // The freshness boundary is inclusive at 3000 ms, like /api/lidar/map.
  info.lastSweepAgeMs = 3000;
  assert(ready(info));
  info.lastSweepAgeMs = 3001;
  assert(!ready(info));
  assert(!strcmp(readyReason(info), "STALE_SWEEP"));

  // Each gate alone closes readiness and names itself, so MAP_UNAVAILABLE can be diagnosed.
  info.lastSweepAgeMs = 1200;
  info.configured = false;
  assert(!ready(info) && !strcmp(readyReason(info), "MOUNT_NOT_CONFIGURED"));
  info.configured = true;
  info.startRequested = false;
  assert(!ready(info) && !strcmp(readyReason(info), "LIDAR_NOT_STARTED"));
  info.startRequested = true;
  info.odomOriginId = 8;
  assert(!ready(info) && !strcmp(readyReason(info), "ORIGIN_CHANGED"));
  info.odomOriginId = 7;
  info.acceptedSweeps = 0;
  assert(!ready(info) && !strcmp(readyReason(info), "NO_SWEEP"));

  info.acceptedSweeps = 3;
  char post[640];
  assert(formatInfo(post, sizeof post, 4242, true, nullptr, info, ",\"persisted\":true"));
  assert(strstr(post, "\"persisted\":true") != nullptr);
  assert(strstr(post, "\"ready\":true") != nullptr);
}

static void checkBodyParser() {
  Config config{};
  const char* reason = nullptr;

  const char* ok = "{\"forwardMm\":30,\"leftMm\":-12,\"yawMilliDeg\":1500,\"direction\":1}";
  assert(parseBody(ok, strlen(ok), config, reason));
  assert(config.forwardMm == 30 && config.leftMm == -12 &&
         config.yawMilliDeg == 1500 && config.directionSign == 1);

  // Whitespace, CRLF, an explicit plus sign and field order are not significant.
  const char* spaced =
      " {\r\n \"direction\" : -1 ,\n \"yawMilliDeg\" : -180000 ,"
      " \"leftMm\" : +500 , \"forwardMm\" : -500 \n} ";
  assert(parseBody(spaced, strlen(spaced), config, reason));
  assert(config.forwardMm == -500 && config.leftMm == 500 &&
         config.yawMilliDeg == -180000 && config.directionSign == -1);

  struct Case { const char* body; const char* code; };
  const Case refused[] = {
      {"", "MOUNT_BODY_NOT_OBJECT"},
      {"[]", "MOUNT_BODY_NOT_OBJECT"},
      {"{\"forwardMm\":30,\"leftMm\":-12,\"direction\":1}", "MOUNT_FIELD_MISSING"},
      {"{\"forwardMm\":30,\"leftMm\":-12,\"yawMilliDeg\":1500}", "MOUNT_FIELD_MISSING"},
      {"{\"forwardMm\":30,\"leftMm\":-12,\"yawMilliDeg\":1500,\"direction\":1,\"x\":0}",
       "MOUNT_FIELD_UNKNOWN"},
      {"{\"forward\":30,\"leftMm\":-12,\"yawMilliDeg\":1500,\"direction\":1}",
       "MOUNT_FIELD_UNKNOWN"},
      {"{\"forwardMm\":30,\"forwardMm\":31,\"leftMm\":-12,\"yawMilliDeg\":1500,"
       "\"direction\":1}", "MOUNT_FIELD_DUPLICATE"},
      {"{\"forwardMm\":30.5,\"leftMm\":-12,\"yawMilliDeg\":1500,\"direction\":1}",
       "MOUNT_VALUE_NOT_INTEGER"},
      {"{\"forwardMm\":30,\"leftMm\":-12,\"yawMilliDeg\":1500,\"direction\":1} extra",
       "MOUNT_BODY_TRAILING"},
      {"{\"forwardMm\":501,\"leftMm\":0,\"yawMilliDeg\":0,\"direction\":1}",
       "INVALID_MEASURED_MOUNT"},
      {"{\"forwardMm\":0,\"leftMm\":0,\"yawMilliDeg\":180001,\"direction\":1}",
       "INVALID_MEASURED_MOUNT"},
      {"{\"forwardMm\":0,\"leftMm\":0,\"yawMilliDeg\":0,\"direction\":0}",
       "INVALID_MEASURED_MOUNT"},
      {"{\"forwardMm\":0,\"leftMm\":0,\"yawMilliDeg\":0,\"direction\":2}",
       "INVALID_MEASURED_MOUNT"},
  };
  for (const Case& c : refused) {
    assert(!parseBody(c.body, strlen(c.body), config, reason));
    assert(reason && !strcmp(reason, c.code));
  }
}

// The lifecycle reset paths live in FM1828Device.h, which cannot be compiled for the host (UART,
// PSRAM, FreeRTOS). Pin the call sites instead: LIDARSTART / restart / LIDARSTOP must reset evidence
// only, and the only remaining forget call is LMAPOFF. A regression that re-adds the clear fails
// here instead of silently returning the F4 behaviour.
static unsigned countCalls(const char* text, const char* needle) {
  unsigned count = 0;
  for (const char* at = text; (at = strstr(at, needle)) != nullptr; ++at) ++count;
  return count;
}
static void checkCallsites() {
  struct Probe { const char* path; };
  const Probe probes[] = {{"../motor_bench/FM1828Device.h"},
                          {"../motor_bench/UsbRpc.h"},
                          {"../motor_bench/WifiRemote.h"}};
  char text[96 * 1024];
  for (const Probe& probe : probes) {
    FILE* file = fopen(probe.path, "rb");
    if (!file) {
      printf("callsite check skipped: %s not readable\n", probe.path);
      continue;
    }
    size_t got = fread(text, 1, sizeof text - 1, file);
    fclose(file);
    text[got] = 0;
    const char* forget = "fm1828LocalMapForgetMount();";
    if (!strcmp(probe.path, "../motor_bench/FM1828Device.h")) {
      // The forward declaration is the only place this name may still appear in a call position.
      assert(countCalls(text, forget) == 1);
    }
    if (!strcmp(probe.path, "../motor_bench/UsbRpc.h")) {
      // LMAPOFF is the one path that may forget the RAM mount, and it must stay the only one.
      assert(countCalls(text, forget) == 1);
      assert(strstr(text, "fm1828LocalMapSetMount(") != nullptr);  // LMAPCFG shares the write path
    }
    if (!strcmp(probe.path, "../motor_bench/WifiRemote.h")) {
      assert(strstr(text, "\"/api/lidar/map/info\"") != nullptr);
      assert(strstr(text, "\"/api/lidar/map/config\"") != nullptr);
      assert(strstr(text, "max_uri_handlers=36") != nullptr);
    }
  }
}

int main() {
  checkBoundaries();
  checkLastWriteWins();
  checkNvsRecord();
  checkInfoDocument();
  checkBodyParser();
  checkCallsites();
  puts("fm1828 mount config PASS (ranges, last-write-wins, NVS record, five-gate info, POST body)");
  return 0;
}
