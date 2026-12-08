// TEST_DEPS: thirdparty/miniz/miniz_tinfl.c
// Host tests for NAV-HTTP/1 (docs/contracts/system-contract.md §16).
//
// These pin the firmware-side rules a console relies on: which routes exist when the build
// enables them (and that the same paths fail 404 when it does not), that a refused map never
// replaces a good one, that the byte-level MBT-MAP/1 rules match core's MapFileCodec, and that
// the gzip branch is real (magic, header fields, CRC32 and ISIZE all enforced).
//
// The deflate decoder here is a vendored miniz_tinfl compiled by run-fw-tests from the TEST_DEPS
// line above. On the device the same framing code is driven by the chip's ROM miniz, so the
// framing logic is what is under test, not a re-implementation.
//
// Scope: compile-time + host only. Nothing here ran on a board; see
// docs/audit/p1-http-routes-20261125.md.

#include "../motor_bench/NavHttp.h"
#include "thirdparty/miniz/miniz_tinfl.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

#ifdef NDEBUG
#error Assertions must be enabled
#endif

namespace mn = motornav;

// ----------------------------------------------------------------- fixture map
//
// 4x3 grid at 0.05 m, origin (-0.1,-0.1), pose (0.1,0.1,0.5 rad), boot 11, originId 3.
// Body (row-major): -1 0 0 100 / -1 0 100 100 / 0 -1 0 100  -> 3 unknown, 9 observed cells.
static const char kHeader[] =
    "{\"v\":\"MBT-MAP/1\",\"mapId\":\"nav-test\",\"createdAt\":\"2026-11-25T00:00:00Z\","
    "\"updatedAt\":\"2026-11-25T00:00:00Z\",\"session\":7,\"epoch\":2,\"resolution\":0.05,"
    "\"width\":4,\"height\":3,\"origin\":{\"x\":-0.1,\"y\":-0.1,\"yaw\":0},"
    "\"occupancyEncoding\":\"int8\",\"pose\":{\"x\":0.1,\"y\":0.1,\"yaw\":0.5},"
    "\"frontier\":[],\"boot\":11,\"originId\":3}";
static const uint8_t kBody[12] = {0xff, 0x00, 0x00, 0x64, 0xff, 0x00,
                                  0x64, 0x64, 0x00, 0xff, 0x00, 0x64};

// gzip made by Python 3 (gzip.compress(level=9, mtime=0)) from exactly kHeader + '\n' + kBody.
// Kept as bytes so the test never depends on a compressor being available at build time.
static const uint8_t kGzipMap[] = {
    0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0x0a, 0x85, 0x90, 0x4f, 0x4b, 0x03, 0x31,
    0x10, 0xc5, 0xf7, 0xdc, 0x8f, 0x31, 0xe7, 0x64, 0x4d, 0xb6, 0xae, 0x4a, 0x6e, 0x15, 0x3c, 0x78,
    0x28, 0x78, 0xe8, 0xc9, 0xe2, 0x21, 0x26, 0xe3, 0x6e, 0x40, 0x33, 0x21, 0xc9, 0xf6, 0x0f, 0xa5,
    0x9f, 0xbd, 0x1d, 0x8b, 0x15, 0x6f, 0x42, 0x08, 0xe1, 0xbd, 0xf7, 0x9b, 0x37, 0xe4, 0x00, 0x1b,
    0x30, 0xb0, 0x7c, 0x5c, 0xc9, 0xe5, 0xe2, 0xe5, 0x46, 0x83, 0x80, 0x2f, 0x9b, 0x9e, 0x3d, 0x6b,
    0xd1, 0x6e, 0x64, 0xc5, 0x52, 0x59, 0x72, 0x19, 0x6d, 0x45, 0xbf, 0xa8, 0x2c, 0x77, 0xaa, 0xbb,
    0x93, 0x5a, 0xcb, 0xae, 0x5f, 0x29, 0x65, 0x2e, 0xe7, 0x95, 0x23, 0x53, 0xf2, 0xff, 0x45, 0x0a,
    0x96, 0x12, 0x28, 0x82, 0xb9, 0x17, 0x80, 0x89, 0xdc, 0x08, 0xa6, 0x13, 0x90, 0xb1, 0xd0, 0xe7,
    0x54, 0x2f, 0x86, 0x6a, 0x55, 0x2f, 0x60, 0x1b, 0x7c, 0x65, 0xef, 0x56, 0xc0, 0x88, 0x61, 0x18,
    0x79, 0xe2, 0x5c, 0x00, 0xe5, 0x30, 0x04, 0x8e, 0x1c, 0x60, 0x07, 0x46, 0xaa, 0x56, 0x0b, 0xd8,
    0xff, 0x3e, 0xec, 0x96, 0xd9, 0x23, 0x87, 0x9c, 0x9b, 0x92, 0x8d, 0x6e, 0xff, 0x14, 0x1d, 0xf9,
    0x10, 0x07, 0x5e, 0x26, 0xc4, 0xfa, 0xc0, 0xe5, 0x89, 0x0a, 0xfe, 0xd0, 0x57, 0xf8, 0x0f, 0xdb,
    0xf6, 0x4c, 0x7f, 0x64, 0x8a, 0x35, 0x60, 0x06, 0xb3, 0x7e, 0x13, 0xf0, 0x4e, 0xc4, 0xcd, 0x5a,
    0x5f, 0xab, 0xbf, 0xff, 0x64, 0x7e, 0x9c, 0x9d, 0x9a, 0xc6, 0x9f, 0x1a, 0xef, 0x1b, 0xbe, 0xce,
    0x80, 0xbf, 0x67, 0xc5, 0x3c, 0x01, 0x00, 0x00};

static size_t buildMap(uint8_t* out, size_t cap, const char* header, const uint8_t* body,
                       size_t cells) {
  const size_t h = strlen(header);
  if (h + 1 + cells > cap) return 0;
  memcpy(out, header, h);
  out[h] = '\n';
  memcpy(out + h + 1, body, cells);
  return h + 1 + cells;
}

// Host-side deflate: vendored miniz_tinfl with the same flags the device uses.
static mn::InflateResult hostInflate(const uint8_t* src, size_t srcLen, uint8_t* dst,
                                     size_t dstCap, size_t* outLen, void*) {
  tinfl_decompressor dec;
  tinfl_init(&dec);
  size_t in = srcLen, out = dstCap;
  const tinfl_status st = tinfl_decompress(&dec, src, &in, dst, dst, &out,
                                          TINFL_FLAG_USING_NON_WRAPPING_OUTPUT_BUF);
  if (st == TINFL_STATUS_DONE) {
    *outLen = out;
    return mn::InflateResult::Ok;
  }
  if (st == TINFL_STATUS_HAS_MORE_OUTPUT) return mn::InflateResult::TooSmall;
  return mn::InflateResult::Corrupt;
}

static mn::Platform hostPlatform() {
  mn::Platform p{hostInflate, nullptr};
  return p;
}

static uint8_t g_store[mn::kMapCapacity];
static uint8_t g_scratch[mn::kMapCapacity];

static mn::MapStore freshStore() {
  mn::MapStore s{};
  s.container = g_store;
  s.capacity = mn::kMapCapacity;
  return s;
}

// ----------------------------------------------------------------- 1. route table
static void routesEnabledWhenCompiled() {
  assert(mn::routeServed(true, mn::Method::Get, mn::Path::MapFile));
  assert(mn::routeServed(true, mn::Method::Put, mn::Path::MapFile));
  assert(mn::routeServed(true, mn::Method::Get, mn::Path::NavState));
  assert(mn::routeServed(true, mn::Method::Post, mn::Path::NavPlan));
  assert(mn::routeServed(true, mn::Method::Post, mn::Path::NavExplore));
  assert(mn::routeServed(true, mn::Method::Post, mn::Path::NavHome));
  // Nothing else: an unknown path or a wrong method is not silently accepted.
  assert(!mn::routeServed(true, mn::Method::Get, mn::Path::None));
  assert(!mn::routeServed(true, mn::Method::Post, mn::Path::MapFile));
  assert(!mn::routeServed(true, mn::Method::Get, mn::Path::NavPlan));
  assert(!mn::routeServed(true, mn::Method::Put, mn::Path::NavState));
  assert(mn::pathOf("/api/map/file") == mn::Path::MapFile);
  assert(mn::pathOf("/api/nav/state") == mn::Path::NavState);
  assert(mn::pathOf("/api/nav/plan") == mn::Path::NavPlan);
  assert(mn::pathOf("/api/nav/explore") == mn::Path::NavExplore);
  assert(mn::pathOf("/api/nav/home") == mn::Path::NavHome);
  assert(mn::pathOf("/api/status") == mn::Path::None);
  assert(mn::pathOf("/api/nav/") == mn::Path::None);  // no prefix matching
  printf("  1 enabled build serves 6 routes, rejects unknown path/method PASS\n");
}

static void routesDisabledGive404() {
  // The default build (MIBOT_NAV_HTTP_ENABLED=0) leaves every §16 path out of the table, so the
  // console keeps its documented HTTP_404 instead of a fabricated answer.
  assert(!mn::routeServed(false, mn::Method::Get, mn::Path::MapFile));
  assert(!mn::routeServed(false, mn::Method::Put, mn::Path::MapFile));
  assert(!mn::routeServed(false, mn::Method::Get, mn::Path::NavState));
  assert(!mn::routeServed(false, mn::Method::Post, mn::Path::NavPlan));
  assert(!mn::routeServed(false, mn::Method::Post, mn::Path::NavExplore));
  assert(!mn::routeServed(false, mn::Method::Post, mn::Path::NavHome));

  mn::MapStore s = freshStore();
  uint8_t buf[1024];
  const size_t n = buildMap(buf, sizeof buf, kHeader, kBody, 12);
  assert(n > 0);
  uint8_t scratch[256];
  char json[512];
  mn::Response res{};
  mn::Request put{};
  put.method = mn::Method::Put; put.path = mn::Path::MapFile; put.authorized = true;
  put.contentLength = n; put.body = buf; put.bodyLen = n;
  mn::dispatch(false, put, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json,
               res, 5000);
  assert(res.status == 404);
  assert(strstr(json, "\"ok\":false"));
  assert(strstr(json, "HTTP_404"));
  assert(!s.ready() && s.revision == 0);
  printf("  2 disabled build: all §16 paths 404, store untouched PASS\n");
}

// ----------------------------------------------------------------- 2. map round trip
static void mapRoundTrip() {
  mn::MapStore s = freshStore();
  uint8_t buf[1024];
  const size_t n = buildMap(buf, sizeof buf, kHeader, kBody, 12);
  assert(n > 0);
  uint8_t scratch[256];
  char detail[128] = {};
  const mn::InstallResult ir = mn::installMap(s, buf, n, scratch, sizeof scratch, hostPlatform(),
                                              detail, sizeof detail, 9000);
  assert(ir == mn::InstallResult::Stored);
  assert(s.ready());
  assert(s.revision == 1);
  assert(s.length == n);
  assert(s.info.width == 4 && s.info.height == 3);
  assert(s.info.cells == 12);
  assert(s.info.observed == 9);              // three 0xff unknowns, nine observed cells
  assert(s.info.resolution > 0.0499 && s.info.resolution < 0.0501);
  assert(s.info.originX > -0.1001 && s.info.originX < -0.0999);
  assert(s.info.hasBoot && s.info.boot == 11);
  assert(s.info.hasOriginId && s.info.originId == 3);
  assert(!memcmp(s.container, buf, n));      // stored container is the validated file, byte for byte

  char json[1024];
  assert(mn::buildState(json, sizeof json, s, 9500) > 0);
  assert(strstr(json, "\"ok\":true"));
  assert(strstr(json, "\"v\":\"NAV-HTTP/1\""));
  assert(strstr(json, "\"width\":4"));
  assert(strstr(json, "\"height\":3"));
  assert(strstr(json, "\"revision\":1"));
  assert(strstr(json, "\"pose\":null"));
  assert(strstr(json, "\"path\":null"));
  assert(strstr(json, "\"goal\":null"));
  assert(strstr(json, "\"navigationAuthority\":false"));
  assert(strstr(json, "\"observedFraction\":0.750"));
  assert(strstr(json, "\"boot\":11"));
  assert(strstr(json, "\"originId\":3"));
  assert(!strstr(json, "\"x\":0.000000"));
  printf("  3 MBT-MAP/1 round trip (4x3, 9 observed) + honest state PASS\n");
}

static void downloadServesStoredBytes() {
  mn::MapStore s = freshStore();
  uint8_t buf[1024];
  const size_t n = buildMap(buf, sizeof buf, kHeader, kBody, 12);
  uint8_t scratch[256];
  char json[512];
  mn::Response res{};
  mn::Request put{};
  put.method = mn::Method::Put; put.path = mn::Path::MapFile; put.authorized = true;
  put.contentLength = n; put.body = buf; put.bodyLen = n;
  mn::dispatch(true, put, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json, res, 1000);
  assert(res.status == 200);
  assert(strstr(json, "\"result\":\"MAP_STORED\""));

  mn::Request get{};
  get.method = mn::Method::Get; get.path = mn::Path::MapFile;
  mn::dispatch(true, get, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json, res, 2000);
  assert(res.status == 200);
  assert(strcmp(res.contentType, mn::kMapContentType) == 0);
  assert(res.file == s.container && res.fileLen == n);
  assert(!memcmp(res.file, buf, n));

  // Before any upload the same GET is an explicit 404, not an empty file.
  mn::MapStore empty = freshStore();
  mn::dispatch(true, get, empty, hostPlatform(), scratch, sizeof scratch, json, sizeof json,
               res, 2500);
  assert(res.status == 404);
  assert(strstr(json, "MAP_NOT_READY"));
  printf("  4 GET /api/map/file returns the uploaded bytes; 404 before upload PASS\n");
}

// ----------------------------------------------------------------- 3. refusal rules
static void rejectsInvalidOccupancyByte() {
  uint8_t bad[12];
  memcpy(bad, kBody, 12);
  bad[4] = 1;  // 1 is not a contract value (-1/0/100)
  uint8_t buf[1024];
  const size_t n = buildMap(buf, sizeof buf, kHeader, bad, 12);
  mn::MapStore s = freshStore();
  uint8_t scratch[256];
  char json[512];
  mn::Response res{};
  mn::Request put{};
  put.method = mn::Method::Put; put.path = mn::Path::MapFile; put.authorized = true;
  put.contentLength = n; put.body = buf; put.bodyLen = n;
  mn::dispatch(true, put, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json, res, 3000);
  assert(res.status == 400);
  assert(strstr(json, "\"result\":\"INVALID_MAP_FILE\""));
  assert(strstr(json, "invalid occupancy byte"));
  assert(!s.ready() && s.revision == 0);
  printf("  5 invalid occupancy byte 0x01 refused, store stays empty PASS\n");
}

static void refusesBadGeometryAndVersion() {
  mn::MapStore s = freshStore();
  uint8_t scratch[256];
  char detail[160] = {};
  uint8_t buf[1024];

  // Body length mismatch (12 cells declared, 11 bytes present).
  const size_t n = buildMap(buf, sizeof buf, kHeader, kBody, 11);
  mn::InstallResult ir = mn::installMap(s, buf, n, scratch, sizeof scratch, hostPlatform(),
                                        detail, sizeof detail, 4000);
  assert(ir == mn::InstallResult::InvalidFile);
  assert(strstr(detail, "body length"));
  assert(!s.ready());

  // Unsupported version is reported as a version error, not a generic one.
  const char kOld[] =
      "{\"v\":\"MBT-MAP/0\",\"resolution\":0.05,\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0},\"occupancyEncoding\":\"int8\","
      "\"pose\":{\"x\":0,\"y\":0,\"yaw\":0}}";
  const size_t n2 = buildMap(buf, sizeof buf, kOld, kBody, 12);
  ir = mn::installMap(s, buf, n2, scratch, sizeof scratch, hostPlatform(), detail,
                      sizeof detail, 4100);
  assert(ir == mn::InstallResult::UnsupportedVersion);
  assert(!s.ready());

  // Unsupported encoding is a version error too (client maps it to UNSUPPORTED_MAP_VERSION).
  const char kEnc[] =
      "{\"v\":\"MBT-MAP/1\",\"resolution\":0.05,\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0},\"occupancyEncoding\":\"uint8\","
      "\"pose\":{\"x\":0,\"y\":0,\"yaw\":0}}";
  const size_t n2b = buildMap(buf, sizeof buf, kEnc, kBody, 12);
  ir = mn::installMap(s, buf, n2b, scratch, sizeof scratch, hostPlatform(), detail,
                      sizeof detail, 4150);
  assert(ir == mn::InstallResult::UnsupportedVersion);
  assert(!s.ready());

  // Non-zero origin yaw: only axis-aligned grids are addressable.
  const char kYaw[] =
      "{\"v\":\"MBT-MAP/1\",\"resolution\":0.05,\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0.5},\"occupancyEncoding\":\"int8\","
      "\"pose\":{\"x\":0,\"y\":0,\"yaw\":0}}";
  const size_t n3 = buildMap(buf, sizeof buf, kYaw, kBody, 12);
  ir = mn::installMap(s, buf, n3, scratch, sizeof scratch, hostPlatform(), detail,
                      sizeof detail, 4200);
  assert(ir == mn::InstallResult::InvalidFile);
  assert(strstr(detail, "origin yaw"));
  assert(!s.ready());

  // Resolution outside 0.02..1.0.
  const char kRes[] =
      "{\"v\":\"MBT-MAP/1\",\"resolution\":0.005,\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0},\"occupancyEncoding\":\"int8\","
      "\"pose\":{\"x\":0,\"y\":0,\"yaw\":0}}";
  const size_t n4 = buildMap(buf, sizeof buf, kRes, kBody, 12);
  ir = mn::installMap(s, buf, n4, scratch, sizeof scratch, hostPlatform(), detail,
                      sizeof detail, 4300);
  assert(ir == mn::InstallResult::InvalidFile);
  assert(strstr(detail, "resolution out of range"));

  // Missing pose: the client refuses such a file too, so the device must as well.
  const char kNoPose[] =
      "{\"v\":\"MBT-MAP/1\",\"resolution\":0.05,\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0},\"occupancyEncoding\":\"int8\"}";
  const size_t n5 = buildMap(buf, sizeof buf, kNoPose, kBody, 12);
  ir = mn::installMap(s, buf, n5, scratch, sizeof scratch, hostPlatform(), detail,
                      sizeof detail, 4400);
  assert(ir == mn::InstallResult::InvalidFile);
  assert(strstr(detail, "pose"));
  assert(!s.ready());
  printf("  6 body length / version / encoding / origin yaw / resolution / pose all refused PASS\n");
}

static void refusedFileKeepsPreviousMap() {
  mn::MapStore s = freshStore();
  uint8_t good[1024];
  const size_t n = buildMap(good, sizeof good, kHeader, kBody, 12);
  uint8_t scratch[256];
  char detail[128] = {};
  assert(mn::installMap(s, good, n, scratch, sizeof scratch, hostPlatform(), detail,
                        sizeof detail, 100) == mn::InstallResult::Stored);
  const uint32_t revisionAfterGood = s.revision;

  uint8_t bad[12];
  memcpy(bad, kBody, 12);
  bad[0] = 0x7f;
  uint8_t buf[1024];
  const size_t nb = buildMap(buf, sizeof buf, kHeader, bad, 12);
  assert(mn::installMap(s, buf, nb, scratch, sizeof scratch, hostPlatform(), detail,
                        sizeof detail, 200) == mn::InstallResult::InvalidFile);
  assert(s.revision == revisionAfterGood);
  assert(s.length == n);
  assert(!memcmp(s.container, good, n));   // still the first map, not the refused one
  printf("  7 a refused upload leaves the previous map and revision intact PASS\n");
}

// ----------------------------------------------------------------- 4. gzip branch
static void gzipAcceptedAndRoundTrips() {
  mn::MapStore s = freshStore();
  char detail[128] = {};
  const mn::InstallResult ir = mn::installMap(s, kGzipMap, sizeof kGzipMap, g_scratch,
                                              mn::kMapCapacity, hostPlatform(), detail,
                                              sizeof detail, 500);
  assert(ir == mn::InstallResult::Stored);
  assert(s.ready());
  uint8_t plain[1024];
  const size_t n = buildMap(plain, sizeof plain, kHeader, kBody, 12);
  assert(s.length == n);                   // gzip is transport only; the store holds plain bytes
  assert(!memcmp(s.container, plain, n));
  assert(s.info.width == 4 && s.info.height == 3);
  printf("  8 gzip upload inflates to the identical container (%zu B -> %zu B) PASS\n",
         sizeof kGzipMap, n);
}

static void gzipFramingRules() {
  mn::GzipInfo g{};
  const size_t plainLen = strlen(kHeader) + 1 + 12;
  assert(mn::gzipInspect(kGzipMap, sizeof kGzipMap, &g));
  assert(g.deflateOff == 10);              // FLG=0, MTIME=0, XFL=2, OS=10
  assert(size_t(g.isize) == plainLen);

  size_t inflated = 0;
  assert(hostInflate(kGzipMap + g.deflateOff, sizeof kGzipMap - g.deflateOff - 8, g_scratch,
                     mn::kMapCapacity, &inflated, nullptr) == mn::InflateResult::Ok);
  assert(inflated == plainLen);
  assert(mn::crc32Ieee(g_scratch, inflated) == g.crc);
  assert(g.crc == 0xc567bf80u);              // pinned so a decoder switch cannot hide a change

  // A gzip body that fails its CRC32 is refused even though its deflate stream decodes.
  uint8_t damaged[sizeof kGzipMap];
  memcpy(damaged, kGzipMap, sizeof kGzipMap);
  damaged[sizeof damaged - 8] ^= 0x01;
  mn::MapStore s = freshStore();
  char detail[128] = {};
  assert(mn::installMap(s, damaged, sizeof damaged, g_scratch, mn::kMapCapacity,
                        hostPlatform(), detail, sizeof detail, 600) ==
         mn::InstallResult::InvalidFile);
  assert(strstr(detail, "CRC32"));
  assert(!s.ready());

  // An ISIZE that promises more than the device can hold is TOO_LARGE before any inflate.
  uint8_t small[sizeof kGzipMap];
  memcpy(small, kGzipMap, sizeof kGzipMap);
  small[sizeof small - 4] = 0xff;            // ISIZE 316 -> 511
  small[sizeof small - 3] = 0x01;
  mn::MapStore tiny = freshStore();
  tiny.capacity = 64;
  const mn::InstallResult ir = mn::installMap(tiny, small, sizeof small, g_scratch,
                                              mn::kMapCapacity, hostPlatform(), detail,
                                              sizeof detail, 700);
  assert(ir == mn::InstallResult::TooLarge);
  assert(!tiny.ready());

  // Reserved flag bit set: not a gzip stream this firmware accepts.
  uint8_t reserved[sizeof kGzipMap];
  memcpy(reserved, kGzipMap, sizeof kGzipMap);
  reserved[3] |= 0x20;
  mn::GzipInfo bad{};
  assert(!mn::gzipInspect(reserved, sizeof reserved, &bad));

  // Truncated: too short to hold a header and a trailer.
  mn::GzipInfo trunc{};
  assert(!mn::gzipInspect(kGzipMap, 12, &trunc));

  // A non-gzip upload is not routed through the inflate path at all (scratch may be null).
  mn::MapStore plainStore = freshStore();
  uint8_t plain[1024];
  const size_t n = buildMap(plain, sizeof plain, kHeader, kBody, 12);
  assert(mn::installMap(plainStore, plain, n, nullptr, 0, hostPlatform(), detail,
                        sizeof detail, 800) == mn::InstallResult::Stored);
  printf("  9 gzip framing: CRC32 / ISIZE / reserved bit / truncation / plain body PASS\n");
}

// ----------------------------------------------------------------- 5. request envelopes
static void uploadNeedsTokenAndBoundedSize() {
  char json[512];
  uint8_t buf[1024];
  const size_t n = buildMap(buf, sizeof buf, kHeader, kBody, 12);
  mn::MapStore s = freshStore();
  uint8_t scratch[256];
  mn::Response res{};
  mn::Request put{};
  put.method = mn::Method::Put; put.path = mn::Path::MapFile; put.authorized = false;
  put.contentLength = n; put.body = buf; put.bodyLen = n;
  mn::dispatch(true, put, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json, res, 1000);
  assert(res.status == 401);
  assert(strstr(json, "UNAUTHORIZED"));
  assert(!s.ready());

  // Over the device cap: 413 with an explicit code, and the store is untouched.
  mn::MapStore tiny = freshStore();
  tiny.capacity = 64;
  put.authorized = true;
  mn::dispatch(true, put, tiny, hostPlatform(), scratch, sizeof scratch, json, sizeof json,
               res, 1100);
  assert(res.status == 413);
  assert(strstr(json, "MAP_TOO_LARGE"));
  assert(!tiny.ready());

  // A body that was not fully read (contentLength != bodyLen) is refused before parsing.
  put.contentLength = n + 1;
  mn::MapStore s2 = freshStore();
  mn::dispatch(true, put, s2, hostPlatform(), scratch, sizeof scratch, json, sizeof json,
               res, 1200);
  assert(res.status == 400);
  assert(strstr(json, "not read completely"));
  assert(!s2.ready());
  printf(" 10 unauth PUT 401 / over-cap 413 / short body 400, store untouched PASS\n");
}

static void planExploreHomeNeverClaimSuccess() {
  char json[1024];
  mn::MapStore s = freshStore();
  uint8_t buf[1024];
  const size_t n = buildMap(buf, sizeof buf, kHeader, kBody, 12);
  uint8_t scratch[256];
  assert(mn::installMap(s, buf, n, scratch, sizeof scratch, hostPlatform(), nullptr, 0, 1000) ==
         mn::InstallResult::Stored);

  const uint8_t goodPlan[] = "{\"x\":0.25,\"y\":-0.5}";
  const uint8_t goodStart[] = "{\"action\":\"start\"}";
  const uint8_t goodRemember[] = "{\"action\":\"remember\"}";
  mn::Request post{};
  post.method = mn::Method::Post;
  post.authorized = true;

  const mn::Path paths[3] = {mn::Path::NavPlan, mn::Path::NavExplore, mn::Path::NavHome};
  const uint8_t* const bodies[3] = {goodPlan, goodStart, goodRemember};
  const size_t bodyLens[3] = {sizeof(goodPlan) - 1, sizeof(goodStart) - 1,
                              sizeof(goodRemember) - 1};
  for (int i = 0; i < 3; ++i) {
    post.path = paths[i];
    post.body = bodies[i];
    post.bodyLen = bodyLens[i];
    post.contentLength = bodyLens[i];
    mn::Response res{};
    mn::dispatch(true, post, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json,
                 res, 2000);
    assert(res.status == 200);
    assert(strstr(json, "\"ok\":false"));
    assert(strstr(json, "NO_PLANNER"));
    assert(!strstr(json, "\"ok\":true"));
  }
  assert(s.hasPlanFailure);
  assert(!strcmp(s.planFailureCode, "NO_PLANNER"));

  assert(mn::buildState(json, sizeof json, s, 2100) > 0);
  assert(strstr(json, "\"lastPlanFailure\":{\"code\":\"NO_PLANNER\""));

  // A malformed plan body is INVALID_REQUEST, not a planner failure.
  const uint8_t badPlan[] = "{\"x\":0.2}";
  post.path = mn::Path::NavPlan;
  post.body = badPlan;
  post.bodyLen = sizeof(badPlan) - 1;
  post.contentLength = post.bodyLen;
  mn::Response res{};
  mn::dispatch(true, post, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json,
               res, 2200);
  assert(res.status == 400);
  assert(strstr(json, "INVALID_REQUEST"));

  // The contract does not define a body for explore/home that the console never sends, so a
  // literal outside {start,stop} / {remember,plan} must be refused rather than guessed at.
  const uint8_t badAction[] = "{\"action\":\"walk\"}";
  post.path = mn::Path::NavExplore;
  post.body = badAction;
  post.bodyLen = sizeof(badAction) - 1;
  post.contentLength = post.bodyLen;
  mn::dispatch(true, post, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json,
               res, 2300);
  assert(res.status == 400);
  assert(strstr(json, "INVALID_REQUEST"));
  printf(" 11 plan/explore/home never ok:true; bad bodies are INVALID_REQUEST PASS\n");
}

static void planBeforeMapIsMapNotReady() {
  char json[1024];
  mn::MapStore s = freshStore();
  uint8_t scratch[256];
  const uint8_t goodPlan[] = "{\"x\":0.1,\"y\":0.1}";
  mn::Request post{};
  post.method = mn::Method::Post; post.path = mn::Path::NavPlan; post.authorized = true;
  post.body = goodPlan; post.bodyLen = sizeof(goodPlan) - 1;
  post.contentLength = post.bodyLen;
  mn::Response res{};
  mn::dispatch(true, post, s, hostPlatform(), scratch, sizeof scratch, json, sizeof json,
               res, 3000);
  assert(res.status == 200);
  assert(strstr(json, "\"ok\":false"));
  assert(strstr(json, "MAP_NOT_READY"));
  assert(mn::buildState(json, sizeof json, s, 3100) > 0);
  assert(strstr(json, "\"map\":null"));
  assert(strstr(json, "\"status\":\"IDLE\""));
  printf(" 12 plan before upload is MAP_NOT_READY; state map:null PASS\n");
}

// ----------------------------------------------------------------- 6. JSON strictness
static void headerJsonMustBeStrict() {
  uint8_t buf[1024];
  char detail[160] = {};
  mn::MapStore s = freshStore();
  uint8_t scratch[64];

  const char kJunk[] =
      "{\"v\":\"MBT-MAP/1\",\"resolution\":0.05,\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0},\"occupancyEncoding\":\"int8\","
      "\"pose\":{\"x\":0,\"y\":0,\"yaw\":0}} trailing";
  size_t n = buildMap(buf, sizeof buf, kJunk, kBody, 12);
  assert(mn::installMap(s, buf, n, scratch, sizeof scratch, hostPlatform(), detail,
                        sizeof detail, 900) == mn::InstallResult::InvalidFile);

  // A value that is a string where a number belongs is refused, not coerced.
  const char kStr[] =
      "{\"v\":\"MBT-MAP/1\",\"resolution\":\"0.05\",\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0},\"occupancyEncoding\":\"int8\","
      "\"pose\":{\"x\":0,\"y\":0,\"yaw\":0}}";
  n = buildMap(buf, sizeof buf, kStr, kBody, 12);
  assert(mn::installMap(s, buf, n, scratch, sizeof scratch, hostPlatform(), detail,
                        sizeof detail, 950) == mn::InstallResult::InvalidFile);

  // A non-finite number is refused (isfinite after strtod).
  const char kInf[] =
      "{\"v\":\"MBT-MAP/1\",\"resolution\":0.05,\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0},\"occupancyEncoding\":\"int8\","
      "\"pose\":{\"x\":1e999,\"y\":0,\"yaw\":0}}";
  n = buildMap(buf, sizeof buf, kInf, kBody, 12);
  assert(mn::installMap(s, buf, n, scratch, sizeof scratch, hostPlatform(), detail,
                        sizeof detail, 980) == mn::InstallResult::InvalidFile);

  // Unknown keys are ignored, the same forward-compatible rule the client uses.
  const char kExtra[] =
      "{\"v\":\"MBT-MAP/1\",\"resolution\":0.05,\"width\":4,\"height\":3,"
      "\"origin\":{\"x\":0,\"y\":0,\"yaw\":0},\"occupancyEncoding\":\"int8\","
      "\"pose\":{\"x\":0,\"y\":0,\"yaw\":0},\"annotations\":[],\"mapId\":\"x\"}";
  n = buildMap(buf, sizeof buf, kExtra, kBody, 12);
  assert(mn::installMap(s, buf, n, scratch, sizeof scratch, hostPlatform(), detail,
                        sizeof detail, 990) == mn::InstallResult::Stored);
  printf(" 13 header JSON strict (trailing junk / string number / non-finite / unknown keys) PASS\n");
}

int main() {
  routesEnabledWhenCompiled();
  routesDisabledGive404();
  mapRoundTrip();
  downloadServesStoredBytes();
  rejectsInvalidOccupancyByte();
  refusesBadGeometryAndVersion();
  refusedFileKeepsPreviousMap();
  gzipAcceptedAndRoundTrips();
  gzipFramingRules();
  uploadNeedsTokenAndBoundedSize();
  planExploreHomeNeverClaimSuccess();
  planBeforeMapIsMapNotReady();
  headerJsonMustBeStrict();
  printf("nav_http_test: all checks passed (host-only; no board involved)\n");
  return 0;
}
