#pragma once
// NAV-HTTP/1 server core (contract docs/contracts/system-contract.md §16).
//
// This header is deliberately free of Arduino/ESP-IDF includes: the same code is compiled into the
// firmware (by NavHttpService.h) and into the host test suite (tests/nav_http_test.cpp). It owns
// route gating, MBT-MAP/1 parsing/validation, the gzip wrapper checks, the nav state snapshot and
// the JSON envelopes. Nothing here touches motors, the controller, NVS or the network.
//
// Two rules the code keeps:
//   * a path is a route suggestion — there is no motion authority in any response;
//   * nothing is ever faked green: without a map the state says so, and without a planner every
//     plan/explore/home request returns ok:false with a concrete code.

#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include <math.h>
#include <stdio.h>

#ifndef MIBOT_NAV_HTTP_ENABLED
#define MIBOT_NAV_HTTP_ENABLED 0
#endif
// Container bytes the device is willing to store: header line + row-major int8 body. 1 MiB holds
// about 1,048,000 cells (e.g. 1024x1024 at 0.05 m = 51 m x 51 m). The MBT-MAP/1 format itself
// allows 16,000,000 cells; a larger file is refused up front with TOO_LARGE instead of silently
// truncated. See docs/audit/p1-http-routes-20261125.md for the PSRAM budget.
#ifndef MIBOT_NAV_MAP_MAX_BYTES
#define MIBOT_NAV_MAP_MAX_BYTES 1048576u
#endif
static_assert(MIBOT_NAV_HTTP_ENABLED == 0 || MIBOT_NAV_HTTP_ENABLED == 1,
    "MIBOT_NAV_HTTP_ENABLED must be 0 or 1");
static_assert(MIBOT_NAV_MAP_MAX_BYTES >= 4096u, "MIBOT_NAV_MAP_MAX_BYTES must hold a small map");

namespace motornav {

constexpr const char* kVersion = "NAV-HTTP/1";
constexpr const char* kMapVersion = "MBT-MAP/1";
constexpr const char* kMapContentType = "application/vnd.mibot.mbtmap";
constexpr const char* kJsonContentType = "application/json; charset=utf-8";

// MBT-MAP/1 limits (contract §3 / §16.2).
constexpr int kMaxSide = 4096;
constexpr size_t kMaxFormatCells = 16000000u;
constexpr double kMinResolution = 0.02;
constexpr double kMaxResolution = 1.0;
constexpr size_t kMapCapacity = size_t(MIBOT_NAV_MAP_MAX_BYTES);

enum class Method { Get, Put, Post };
enum class Path { None, MapFile, NavState, NavPlan, NavExplore, NavHome };

inline Path pathOf(const char* p) {
  if (!p) return Path::None;
  if (!strcmp(p, "/api/map/file")) return Path::MapFile;
  if (!strcmp(p, "/api/nav/state")) return Path::NavState;
  if (!strcmp(p, "/api/nav/plan")) return Path::NavPlan;
  if (!strcmp(p, "/api/nav/explore")) return Path::NavExplore;
  if (!strcmp(p, "/api/nav/home")) return Path::NavHome;
  return Path::None;
}

inline bool methodMatches(Method m, Path p) {
  switch (p) {
    case Path::MapFile: return m == Method::Get || m == Method::Put;
    case Path::NavState: return m == Method::Get;
    case Path::NavPlan:
    case Path::NavExplore:
    case Path::NavHome: return m == Method::Post;
    default: return false;
  }
}

// Whether this build serves the request at all. Unregistered paths are answered by the HTTP
// server itself with 404; this predicate is the same rule and is what the host test pins.
inline bool routeServed(bool enabled, Method m, Path p) { return enabled && methodMatches(m, p); }

// ---------------------------------------------------------------- tiny strict JSON reader
//
// The header line is untrusted input, so values are scanned with a real (if minimal) JSON
// grammar rather than substring search: braces inside strings or nested objects cannot be
// mistaken for fields. Only the fields NAV-HTTP/1 needs are extracted; everything else is
// skipped with the same grammar, which is also what "ignoreUnknownKeys" does on the client.

inline void jSkipWs(const char*& p, const char* e) {
  while (p < e && (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r')) ++p;
}

inline bool jSkipString(const char*& p, const char* e) {
  if (p >= e || *p != '"') return false;
  ++p;
  while (p < e) {
    unsigned char c = (unsigned char)*p;
    if (c == '"') { ++p; return true; }
    if (c == '\\') {
      ++p;
      if (p >= e) return false;
      if (*p == 'u') {
        if (e - p < 5) return false;
        p += 5;
      } else {
        if (!strchr("\"\\/bfnrt", *p)) return false;
        ++p;
      }
    } else if (c < 0x20) {
      return false;
    } else {
      ++p;
    }
  }
  return false;
}

inline bool jSkipNumber(const char*& p, const char* e) {
  const char* s = p;
  if (p < e && *p == '-') ++p;
  if (p >= e || *p < '0' || *p > '9') return false;
  if (*p == '0') ++p; else while (p < e && *p >= '0' && *p <= '9') ++p;
  if (p < e && *p == '.') {
    ++p;
    if (p >= e || *p < '0' || *p > '9') return false;
    while (p < e && *p >= '0' && *p <= '9') ++p;
  }
  if (p < e && (*p == 'e' || *p == 'E')) {
    ++p;
    if (p < e && (*p == '+' || *p == '-')) ++p;
    if (p >= e || *p < '0' || *p > '9') return false;
    while (p < e && *p >= '0' && *p <= '9') ++p;
  }
  return p > s;
}

inline bool jSkipValue(const char*& p, const char* e, int depth) {
  if (depth > 16) return false;
  jSkipWs(p, e);
  if (p >= e) return false;
  char c = *p;
  if (c == '{') {
    ++p; jSkipWs(p, e);
    if (p < e && *p == '}') { ++p; return true; }
    while (p < e) {
      if (!jSkipString(p, e)) return false;
      jSkipWs(p, e);
      if (p >= e || *p != ':') return false;
      ++p;
      if (!jSkipValue(p, e, depth + 1)) return false;
      jSkipWs(p, e);
      if (p >= e) return false;
      if (*p == ',') { ++p; continue; }
      if (*p == '}') { ++p; return true; }
      return false;
    }
    return false;
  }
  if (c == '[') {
    ++p; jSkipWs(p, e);
    if (p < e && *p == ']') { ++p; return true; }
    while (p < e) {
      if (!jSkipValue(p, e, depth + 1)) return false;
      jSkipWs(p, e);
      if (p >= e) return false;
      if (*p == ',') { ++p; continue; }
      if (*p == ']') { ++p; return true; }
      return false;
    }
    return false;
  }
  if (c == '"') return jSkipString(p, e);
  if (c == 't') { if (e - p < 4 || memcmp(p, "true", 4)) return false; p += 4; return true; }
  if (c == 'f') { if (e - p < 5 || memcmp(p, "false", 5)) return false; p += 5; return true; }
  if (c == 'n') { if (e - p < 4 || memcmp(p, "null", 4)) return false; p += 4; return true; }
  return jSkipNumber(p, e);
}

// Iterates one JSON object's members. `done` is only set once the closing brace was consumed and
// nothing but whitespace followed, so trailing garbage fails `failed`.
struct JsonMembers {
  const char* p = nullptr;
  const char* end = nullptr;
  bool done = false;
  bool failed = false;

  bool begin(const char* text, size_t n) {
    p = text; end = text + n; done = false; failed = false;
    if (!p || n == 0) { failed = true; return false; }
    jSkipWs(p, end);
    if (p >= end || *p != '{') { failed = true; return false; }
    ++p;
    jSkipWs(p, end);
    if (p < end && *p == '}') {
      ++p; jSkipWs(p, end);
      done = true;
      if (p != end) failed = true;
      return !failed;
    }
    return true;
  }

  // Returns the raw key (with quotes) and the raw value slice. Caller must drain the iterator
  // (call next until it returns false) for structural errors to be reported.
  bool next(const char** key, size_t* keyLen, const char** val, size_t* valLen) {
    if (done || failed) return false;
    jSkipWs(p, end);
    if (p >= end || *p == '}') { failed = true; return false; }
    const char* k = p;
    if (!jSkipString(p, end)) { failed = true; return false; }
    *key = k; *keyLen = size_t(p - k);
    jSkipWs(p, end);
    if (p >= end || *p != ':') { failed = true; return false; }
    ++p;
    const char* v = p;
    if (!jSkipValue(p, end, 0)) { failed = true; return false; }
    *val = v; *valLen = size_t(p - v);
    jSkipWs(p, end);
    if (p >= end) { failed = true; return false; }
    if (*p == ',') { ++p; return true; }
    if (*p == '}') {
      ++p; jSkipWs(p, end);
      done = true;
      if (p != end) failed = true;
      return !failed;
    }
    failed = true;
    return false;
  }
};

inline bool keyIs(const char* key, size_t keyLen, const char* name) {
  const size_t n = strlen(name);
  return keyLen == n + 2 && key[0] == '"' && !memcmp(key + 1, name, n) && key[keyLen - 1] == '"';
}

inline bool jStringEq(const char* v, size_t n, const char* literal) {
  const size_t len = strlen(literal);
  return n == len + 2 && v[0] == '"' && !memcmp(v + 1, literal, len) && v[n - 1] == '"';
}

inline bool jNumber(const char* v, size_t n, double* out) {
  if (n == 0 || n > 32) return false;
  char buf[40];
  memcpy(buf, v, n);
  buf[n] = 0;
  char* stop = nullptr;
  const double d = strtod(buf, &stop);
  if (stop != buf + n || !isfinite(d)) return false;
  *out = d;
  return true;
}

inline bool jInteger(const char* v, size_t n, long long* out) {
  if (n == 0 || n > 20) return false;
  char buf[24];
  memcpy(buf, v, n);
  buf[n] = 0;
  char* stop = nullptr;
  const long long i = strtoll(buf, &stop, 10);
  if (stop != buf + n) return false;
  *out = i;
  return true;
}

inline bool isObjectSlice(const char* v, size_t n) {
  return n >= 2 && v[0] == '{' && v[n - 1] == '}';
}

// ---------------------------------------------------------------- gzip wrapper (RFC 1952)

struct GzipInfo {
  size_t deflateOff = 0;  // first raw-DEFLATE byte
  uint32_t crc = 0;       // trailer CRC32 of the uncompressed bytes
  uint32_t isize = 0;     // trailer ISIZE: uncompressed length, mod 2^32
};

// Validates the gzip framing and locates the raw deflate stream. The deflate decoder itself is
// injected as a callback so the firmware can use the chip's ROM miniz and the host test can use
// a vendored one while both exercise this exact framing code.
inline bool gzipInspect(const uint8_t* p, size_t n, GzipInfo* g) {
  if (!p || n < 18) return false;  // 10-byte header + >=1 deflate byte + 8-byte trailer
  if (p[0] != 0x1f || p[1] != 0x8b) return false;
  if (p[2] != 8) return false;     // CM=deflate is the only coding we accept
  const uint8_t flg = p[3];
  if (flg & 0xe0) return false;    // reserved flag bits must be zero
  size_t off = 10;
  if (flg & 0x04) {                // FEXTRA
    if (off + 2 > n) return false;
    const size_t xlen = size_t(p[off]) | (size_t(p[off + 1]) << 8);
    off += 2;
    if (off + xlen > n) return false;
    off += xlen;
  }
  if (flg & 0x08) {                // FNAME
    while (off < n && p[off]) ++off;
    if (off >= n) return false;
    ++off;
  }
  if (flg & 0x10) {                // FCOMMENT
    while (off < n && p[off]) ++off;
    if (off >= n) return false;
    ++off;
  }
  if (flg & 0x02) {                // FHCRC
    if (off + 2 > n) return false;
    off += 2;
  }
  if (off + 8 > n) return false;
  if (off >= n - 8) return false;  // empty deflate stream is not a map
  g->deflateOff = off;
  g->crc = uint32_t(p[n - 8]) | (uint32_t(p[n - 7]) << 8) |
           (uint32_t(p[n - 6]) << 16) | (uint32_t(p[n - 5]) << 24);
  g->isize = uint32_t(p[n - 4]) | (uint32_t(p[n - 3]) << 8) |
             (uint32_t(p[n - 2]) << 16) | (uint32_t(p[n - 1]) << 24);
  return true;
}

inline uint32_t crc32Ieee(const uint8_t* p, size_t n) {
  uint32_t c = 0xffffffffu;
  for (size_t i = 0; i < n; ++i) {
    c ^= p[i];
    for (int k = 0; k < 8; ++k) c = (c >> 1) ^ ((c & 1u) ? 0xedb88320u : 0u);
  }
  return ~c;
}

// ---------------------------------------------------------------- MBT-MAP/1 container

enum class MapCheck { Ok, Invalid, UnsupportedVersion };

struct ContainerInfo {
  char version[16] = {};
  char encoding[16] = {};
  double resolution = 0.0;
  int width = 0;
  int height = 0;
  double originX = 0.0;
  double originY = 0.0;
  double poseX = 0.0;
  double poseY = 0.0;
  double poseYaw = 0.0;
  long long boot = 0;
  bool hasBoot = false;
  long long originId = 0;
  bool hasOriginId = false;
  long long session = 0;
  long long epoch = 0;
  size_t bodyOffset = 0;
  size_t cells = 0;
  size_t observed = 0;
};

inline void detailf(char* detail, size_t cap, const char* text) {
  if (!detail || cap == 0) return;
  snprintf(detail, cap, "%s", text);
}

inline void detailf1(char* detail, size_t cap, const char* fmt, long long a) {
  if (!detail || cap == 0) return;
  snprintf(detail, cap, fmt, a);
}

// Strict reader of the whole container: header line, '\n', row-major int8 body. Any deviation is
// refused — a refused file leaves the previous map untouched (the caller copies only on Ok).
inline MapCheck parseContainer(const uint8_t* data, size_t n, ContainerInfo* info,
                               char* detail, size_t detailCap) {
  if (!data || n < 3) { detailf(detail, detailCap, "empty map payload"); return MapCheck::Invalid; }
  size_t newline = SIZE_MAX;
  for (size_t i = 0; i < n; ++i) if (data[i] == '\n') { newline = i; break; }
  if (newline == SIZE_MAX) { detailf(detail, detailCap, "missing header/body separator"); return MapCheck::Invalid; }
  if (newline == 0) { detailf(detail, detailCap, "empty header line"); return MapCheck::Invalid; }

  JsonMembers m;
  if (!m.begin((const char*)data, newline)) { detailf(detail, detailCap, "header is not a JSON object"); return MapCheck::Invalid; }

  bool haveVersion = false, haveEncoding = false, haveResolution = false, haveWidth = false,
       haveHeight = false, haveOrigin = false, havePose = false;
  bool versionSupported = false, encodingSupported = false;

  while (true) {
    const char* key = nullptr; size_t keyLen = 0;
    const char* val = nullptr; size_t valLen = 0;
    if (!m.next(&key, &keyLen, &val, &valLen)) break;
    if (keyIs(key, keyLen, "v")) {
      if (!jStringEq(val, valLen, kMapVersion)) {
        detailf(detail, detailCap, "unsupported map version (expected MBT-MAP/1)");
        return MapCheck::UnsupportedVersion;
      }
      haveVersion = true; versionSupported = true;
    } else if (keyIs(key, keyLen, "occupancyEncoding")) {
      if (!jStringEq(val, valLen, "int8")) {
        detailf(detail, detailCap, "unsupported occupancyEncoding (expected int8)");
        return MapCheck::UnsupportedVersion;
      }
      haveEncoding = true; encodingSupported = true;
    } else if (keyIs(key, keyLen, "resolution")) {
      if (!jNumber(val, valLen, &info->resolution)) {
        detailf(detail, detailCap, "resolution is not a finite number");
        return MapCheck::Invalid;
      }
      haveResolution = true;
    } else if (keyIs(key, keyLen, "width") || keyIs(key, keyLen, "height")) {
      long long side = 0;
      if (!jInteger(val, valLen, &side) || side < 1 || side > kMaxSide) {
        detailf(detail, detailCap, "grid side is not an integer in 1..4096");
        return MapCheck::Invalid;
      }
      if (keyIs(key, keyLen, "width")) { info->width = int(side); haveWidth = true; }
      else { info->height = int(side); haveHeight = true; }
    } else if (keyIs(key, keyLen, "origin")) {
      if (!isObjectSlice(val, valLen)) { detailf(detail, detailCap, "origin is not an object"); return MapCheck::Invalid; }
      JsonMembers o;
      if (!o.begin(val, valLen)) { detailf(detail, detailCap, "origin is not an object"); return MapCheck::Invalid; }
      bool haveX = false, haveY = false, haveYaw = false;
      while (true) {
        const char* k2 = nullptr; size_t k2Len = 0; const char* v2 = nullptr; size_t v2Len = 0;
        if (!o.next(&k2, &k2Len, &v2, &v2Len)) break;
        if (keyIs(k2, k2Len, "x")) {
          if (!jNumber(v2, v2Len, &info->originX)) { detailf(detail, detailCap, "origin.x is not finite"); return MapCheck::Invalid; }
          haveX = true;
        } else if (keyIs(k2, k2Len, "y")) {
          if (!jNumber(v2, v2Len, &info->originY)) { detailf(detail, detailCap, "origin.y is not finite"); return MapCheck::Invalid; }
          haveY = true;
        } else if (keyIs(k2, k2Len, "yaw")) {
          double yaw = 0.0;
          if (!jNumber(v2, v2Len, &yaw)) { detailf(detail, detailCap, "origin.yaw is not finite"); return MapCheck::Invalid; }
          if (fabs(yaw) > 1e-12) { detailf(detail, detailCap, "origin yaw is not 0 (axis-aligned grids only)"); return MapCheck::Invalid; }
          haveYaw = true;
        }
      }
      if (o.failed || !haveX || !haveY) { detailf(detail, detailCap, "origin.x/origin.y missing"); return MapCheck::Invalid; }
      (void)haveYaw;  // absent yaw means 0, same as the client's default
      haveOrigin = true;
    } else if (keyIs(key, keyLen, "pose")) {
      if (!isObjectSlice(val, valLen)) { detailf(detail, detailCap, "pose is not an object"); return MapCheck::Invalid; }
      JsonMembers o;
      if (!o.begin(val, valLen)) { detailf(detail, detailCap, "pose is not an object"); return MapCheck::Invalid; }
      bool haveX = false, haveY = false, haveYaw = false;
      while (true) {
        const char* k2 = nullptr; size_t k2Len = 0; const char* v2 = nullptr; size_t v2Len = 0;
        if (!o.next(&k2, &k2Len, &v2, &v2Len)) break;
        if (keyIs(k2, k2Len, "x")) { if (!jNumber(v2, v2Len, &info->poseX)) { detailf(detail, detailCap, "pose.x is not finite"); return MapCheck::Invalid; } haveX = true; }
        else if (keyIs(k2, k2Len, "y")) { if (!jNumber(v2, v2Len, &info->poseY)) { detailf(detail, detailCap, "pose.y is not finite"); return MapCheck::Invalid; } haveY = true; }
        else if (keyIs(k2, k2Len, "yaw")) { if (!jNumber(v2, v2Len, &info->poseYaw)) { detailf(detail, detailCap, "pose.yaw is not finite"); return MapCheck::Invalid; } haveYaw = true; }
      }
      if (o.failed || !haveX || !haveY || !haveYaw) { detailf(detail, detailCap, "pose.x/y/yaw missing"); return MapCheck::Invalid; }
      havePose = true;
    } else if (keyIs(key, keyLen, "boot") || keyIs(key, keyLen, "originId") ||
               keyIs(key, keyLen, "session") || keyIs(key, keyLen, "epoch")) {
      long long v = 0;
      if (jInteger(val, valLen, &v)) {
        if (keyIs(key, keyLen, "boot")) { info->boot = v; info->hasBoot = true; }
        else if (keyIs(key, keyLen, "originId")) { info->originId = v; info->hasOriginId = true; }
        else if (keyIs(key, keyLen, "session")) info->session = v;
        else info->epoch = v;
      }
    }
  }
  if (m.failed) { detailf(detail, detailCap, "header JSON is malformed"); return MapCheck::Invalid; }
  if (!haveVersion) { detailf(detail, detailCap, "missing 'v' in header"); return MapCheck::Invalid; }
  if (!haveEncoding) { detailf(detail, detailCap, "missing 'occupancyEncoding' in header"); return MapCheck::Invalid; }
  (void)versionSupported; (void)encodingSupported;
  if (!haveResolution) { detailf(detail, detailCap, "missing 'resolution' in header"); return MapCheck::Invalid; }
  if (!(info->resolution >= kMinResolution && info->resolution <= kMaxResolution)) {
    detailf(detail, detailCap, "resolution out of range 0.02..1.0 m");
    return MapCheck::Invalid;
  }
  if (!haveWidth || !haveHeight) { detailf(detail, detailCap, "missing 'width' or 'height' in header"); return MapCheck::Invalid; }
  if (!haveOrigin) { detailf(detail, detailCap, "missing 'origin' in header"); return MapCheck::Invalid; }
  if (!havePose) { detailf(detail, detailCap, "missing 'pose' in header"); return MapCheck::Invalid; }

  const size_t cells = size_t(info->width) * size_t(info->height);
  if (cells > kMaxFormatCells) {
    detailf1(detail, detailCap, "grid too large: %lld cells", static_cast<long long>(cells));
    return MapCheck::Invalid;
  }
  const size_t bodyLen = n - (newline + 1);
  if (bodyLen != cells) {
    detailf1(detail, detailCap, "body length does not match width*height (%lld cells)", static_cast<long long>(cells));
    return MapCheck::Invalid;
  }
  const uint8_t* body = data + newline + 1;
  size_t observed = 0;
  for (size_t i = 0; i < bodyLen; ++i) {
    const uint8_t b = body[i];
    if (b != 0xff && b != 0x00 && b != 0x64) {
      detailf1(detail, detailCap, "invalid occupancy byte at cell %lld (allowed -1/0/100)",
               static_cast<long long>(i));
      return MapCheck::Invalid;
    }
    if (b != 0xff) ++observed;
  }
  info->bodyOffset = newline + 1;
  info->cells = cells;
  info->observed = observed;
  snprintf(info->version, sizeof info->version, "%s", kMapVersion);
  snprintf(info->encoding, sizeof info->encoding, "int8");
  return MapCheck::Ok;
}

// ---------------------------------------------------------------- store and install

struct MapStore {
  uint8_t* container = nullptr;   // header line + '\n' + int8 body, exactly as validated
  size_t capacity = 0;
  size_t length = 0;
  ContainerInfo info{};
  uint32_t revision = 0;
  uint32_t storedAtMs = 0;

  // Last refused plan, kept so the state snapshot explains why path is null.
  bool hasPlanFailure = false;
  uint32_t planFailureAtMs = 0;
  char planFailureCode[24] = {};
  char planFailureDetail[96] = {};

  bool ready() const { return container != nullptr && length > 0; }
};

enum class InflateResult { Ok, Corrupt, TooSmall, Unavailable };
// Decodes one raw DEFLATE stream into `dst`. Implemented with the chip's ROM miniz on the
// device (NavHttpService.h) and with a vendored miniz_tinfl in the host test.
using InflateFn = InflateResult (*)(const uint8_t* src, size_t srcLen, uint8_t* dst,
                                    size_t dstCap, size_t* outLen, void* ctx);

struct Platform {
  InflateFn inflate = nullptr;
  void* inflateCtx = nullptr;
};

enum class InstallResult { Stored, InvalidFile, UnsupportedVersion, TooLarge, Empty, NoBuffer };

inline void rememberPlanFailure(MapStore& store, const char* code, const char* detail, uint32_t nowMs) {
  store.hasPlanFailure = true;
  store.planFailureAtMs = nowMs;
  snprintf(store.planFailureCode, sizeof store.planFailureCode, "%s", code);
  snprintf(store.planFailureDetail, sizeof store.planFailureDetail, "%s", detail);
}

// Validates a received MBT-MAP/1 file (optionally gzip-wrapped) and, only when everything passes,
// replaces the stored map. `scratch` is the inflate destination for a gzip body; it may be null
// when the body is not gzip.
inline InstallResult installMap(MapStore& store, const uint8_t* bytes, size_t n,
                                uint8_t* scratch, size_t scratchCap, const Platform& platform,
                                char* detail, size_t detailCap, uint32_t nowMs) {
  if (!bytes || n == 0) { detailf(detail, detailCap, "empty map payload"); return InstallResult::Empty; }
  if (!store.container || store.capacity == 0) {
    detailf(detail, detailCap, "map store buffer is not allocated");
    return InstallResult::NoBuffer;
  }

  const uint8_t* payload = bytes;
  size_t payloadLen = n;

  if (n >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b) {
    GzipInfo g{};
    if (!gzipInspect(bytes, n, &g)) {
      detailf(detail, detailCap, "gzip framing is invalid");
      return InstallResult::InvalidFile;
    }
    // ISIZE settles the size question before spending an inflate on it.
    if (size_t(g.isize) > store.capacity) {
      detailf1(detail, detailCap, "map is too large for this device (%lld bytes uncompressed)",
               static_cast<long long>(g.isize));
      return InstallResult::TooLarge;
    }
    if (!scratch || scratchCap < size_t(g.isize)) {
      detailf(detail, detailCap, "gzip inflate buffer is unavailable");
      return InstallResult::NoBuffer;
    }
    if (!platform.inflate) {
      detailf(detail, detailCap, "no deflate decoder on this build");
      return InstallResult::NoBuffer;
    }
    size_t outLen = 0;
    const InflateResult ir = platform.inflate(bytes + g.deflateOff, n - g.deflateOff - 8,
                                              scratch, scratchCap, &outLen, platform.inflateCtx);
    if (ir == InflateResult::TooSmall) {
      detailf(detail, detailCap, "map is too large for this device (inflate output exceeded)");
      return InstallResult::TooLarge;
    }
    if (ir == InflateResult::Unavailable) {
      detailf(detail, detailCap, "gzip decoder is unavailable on this build");
      return InstallResult::NoBuffer;
    }
    if (ir != InflateResult::Ok) {
      detailf(detail, detailCap, "gzip body is corrupt");
      return InstallResult::InvalidFile;
    }
    if (outLen != size_t(g.isize)) {
      detailf(detail, detailCap, "gzip body length does not match its ISIZE trailer");
      return InstallResult::InvalidFile;
    }
    if (crc32Ieee(scratch, outLen) != g.crc) {
      detailf(detail, detailCap, "gzip body fails its CRC32 trailer");
      return InstallResult::InvalidFile;
    }
    payload = scratch;
    payloadLen = outLen;
  }

  if (payloadLen > store.capacity) {
    detailf1(detail, detailCap, "map is too large for this device (%lld bytes)",
             static_cast<long long>(payloadLen));
    return InstallResult::TooLarge;
  }

  ContainerInfo info{};
  const MapCheck check = parseContainer(payload, payloadLen, &info, detail, detailCap);
  if (check == MapCheck::UnsupportedVersion) return InstallResult::UnsupportedVersion;
  if (check != MapCheck::Ok) return InstallResult::InvalidFile;

  memcpy(store.container, payload, payloadLen);
  store.length = payloadLen;
  store.info = info;
  store.revision += 1;
  store.storedAtMs = nowMs;
  return InstallResult::Stored;
}

// ---------------------------------------------------------------- envelopes and state

inline size_t buildError(char* out, size_t cap, const char* code, const char* detail) {
  if (!out || cap == 0) return 0;
  snprintf(out, cap, "{\"ok\":false,\"v\":\"NAV-HTTP/1\",\"result\":\"%s\",\"detail\":\"%s\"}",
           code ? code : "UNKNOWN", detail ? detail : "");
  return strlen(out);
}

inline size_t buildNavFailure(char* out, size_t cap, const char* code) {
  return buildError(out, cap, code,
                    "this firmware serves NAV-HTTP/1 map transport only; planning runs on the "
                    "console or the ESP USB RPC path");
}

inline size_t buildState(char* out, size_t cap, const MapStore& store, uint32_t /*nowMs*/) {
  if (!out || cap == 0) return 0;
  const char* frontierReason = store.ready() ? "NO_NAV_ENGINE" : "NO_MAP";
  char failure[160] = "null";
  if (store.hasPlanFailure) {
    snprintf(failure, sizeof failure,
             "{\"code\":\"%s\",\"detail\":\"%s\",\"atMs\":%lu}",
             store.planFailureCode, store.planFailureDetail,
             static_cast<unsigned long>(store.planFailureAtMs));
  }
  if (!store.ready()) {
    snprintf(out, cap,
             "{\"ok\":true,\"v\":\"NAV-HTTP/1\",\"nav\":{\"status\":\"IDLE\",\"pose\":null,"
             "\"poseAtMs\":null,\"map\":null,\"path\":null,\"goal\":null,\"frontier\":null,"
             "\"frontierReason\":\"%s\",\"blockage\":null,\"recovery\":\"CLEAR\","
             "\"lastPlanFailure\":%s,\"navigationAuthority\":false,\"engine\":\"NONE\"}}",
             frontierReason, failure);
    return strlen(out);
  }
  const ContainerInfo& i = store.info;
  const double observed = i.cells ? double(i.observed) / double(i.cells) : 0.0;
  char boot[24] = "null";
  if (i.hasBoot) snprintf(boot, sizeof boot, "%lld", i.boot);
  char originId[24] = "null";
  if (i.hasOriginId) snprintf(originId, sizeof originId, "%lld", i.originId);
  snprintf(out, cap,
           "{\"ok\":true,\"v\":\"NAV-HTTP/1\",\"nav\":{\"status\":\"IDLE\",\"pose\":null,"
           "\"poseAtMs\":null,\"map\":{\"width\":%d,\"height\":%d,\"resolution\":%.6f,"
           "\"origin\":{\"x\":%.6f,\"y\":%.6f,\"yaw\":0},\"observedFraction\":%.3f,"
           "\"revision\":%lu,\"boot\":%s,\"originId\":%s},"
           "\"path\":null,\"goal\":null,\"frontier\":null,\"frontierReason\":\"%s\","
           "\"blockage\":null,\"recovery\":\"CLEAR\",\"lastPlanFailure\":%s,"
           "\"navigationAuthority\":false,\"engine\":\"MAP_STORE_ONLY\"}}",
           i.width, i.height, i.resolution, i.originX, i.originY, observed,
           static_cast<unsigned long>(store.revision), boot, originId, frontierReason, failure);
  return strlen(out);
}

// ---------------------------------------------------------------- request dispatch

struct Request {
  Method method = Method::Get;
  Path path = Path::None;
  bool authorized = false;
  size_t contentLength = 0;
  const uint8_t* body = nullptr;
  size_t bodyLen = 0;
};

struct Response {
  int status = 404;
  const char* contentType = nullptr;
  const char* json = nullptr;          // points into the caller's JSON buffer
  const uint8_t* file = nullptr;       // stored container, when serving GET /api/map/file
  size_t fileLen = 0;
};

inline bool parsePlanRequest(const uint8_t* body, size_t n, double* x, double* y) {
  if (!body || n == 0) return false;
  JsonMembers m;
  if (!m.begin((const char*)body, n)) return false;
  bool haveX = false, haveY = false;
  while (true) {
    const char* k = nullptr; size_t kLen = 0; const char* v = nullptr; size_t vLen = 0;
    if (!m.next(&k, &kLen, &v, &vLen)) break;
    if (keyIs(k, kLen, "x")) { if (!jNumber(v, vLen, x)) return false; haveX = true; }
    else if (keyIs(k, kLen, "y")) { if (!jNumber(v, vLen, y)) return false; haveY = true; }
  }
  return !m.failed && haveX && haveY;
}

// Returns the index of the allowed literal the "action" field names, or -1.
inline int parseActionRequest(const uint8_t* body, size_t n, const char* const* allowed, size_t count) {
  if (!body || n == 0) return -1;
  JsonMembers m;
  if (!m.begin((const char*)body, n)) return -1;
  int found = -1;
  bool haveAction = false;
  while (true) {
    const char* k = nullptr; size_t kLen = 0; const char* v = nullptr; size_t vLen = 0;
    if (!m.next(&k, &kLen, &v, &vLen)) break;
    if (!keyIs(k, kLen, "action")) continue;
    haveAction = true;
    found = -1;
    for (size_t i = 0; i < count; ++i) if (jStringEq(v, vLen, allowed[i])) { found = int(i); break; }
  }
  return (!m.failed && haveAction) ? found : -1;
}

// The whole NAV-HTTP/1 surface behind one entry point. `json` is the caller's scratch buffer
// (>= 512 bytes on the device); small responses live there, the map download stays in the store.
inline void dispatch(bool enabled, const Request& req, MapStore& store, const Platform& platform,
                     uint8_t* scratch, size_t scratchCap, char* json, size_t jsonCap,
                     Response& res, uint32_t nowMs) {
  res = Response{};
  if (!routeServed(enabled, req.method, req.path)) {
    res.status = 404;
    res.contentType = kJsonContentType;
    res.json = json;
    buildError(json, jsonCap, "HTTP_404", "this firmware does not serve this path");
    return;
  }
  res.contentType = kJsonContentType;
  res.json = json;

  if (req.path == Path::MapFile && req.method == Method::Get) {
    if (!store.ready()) {
      res.status = 404;
      buildError(json, jsonCap, "MAP_NOT_READY", "no map has been uploaded to this device");
      return;
    }
    res.status = 200;
    res.contentType = kMapContentType;
    res.file = store.container;
    res.fileLen = store.length;
    res.json = nullptr;
    return;
  }

  if (req.path == Path::MapFile && req.method == Method::Put) {
    if (!req.authorized) {
      res.status = 401;
      buildError(json, jsonCap, "UNAUTHORIZED", "Bearer token required for map upload");
      return;
    }
    if (req.bodyLen != req.contentLength) {
      res.status = 400;
      buildError(json, jsonCap, "INVALID_MAP_FILE", "request body was not read completely");
      return;
    }
    char detail[128] = {};
    const InstallResult ir = installMap(store, req.body, req.bodyLen, scratch, scratchCap,
                                        platform, detail, sizeof detail, nowMs);
    switch (ir) {
      case InstallResult::Stored:
        res.status = 200;
        snprintf(json, jsonCap,
                 "{\"ok\":true,\"v\":\"NAV-HTTP/1\",\"result\":\"MAP_STORED\",\"size\":%llu,"
                 "\"revision\":%lu}",
                 (unsigned long long)store.length,
                 static_cast<unsigned long>(store.revision));
        break;
      case InstallResult::UnsupportedVersion:
        res.status = 400;
        buildError(json, jsonCap, "UNSUPPORTED_MAP_VERSION", detail);
        break;
      case InstallResult::TooLarge:
        res.status = 413;
        buildError(json, jsonCap, "MAP_TOO_LARGE", detail);
        break;
      case InstallResult::NoBuffer:
        res.status = 507;
        buildError(json, jsonCap, "MAP_STORE_UNAVAILABLE", detail);
        break;
      case InstallResult::Empty:
      case InstallResult::InvalidFile:
      default:
        res.status = 400;
        buildError(json, jsonCap, "INVALID_MAP_FILE", detail);
        break;
    }
    return;
  }

  if (req.path == Path::NavState && req.method == Method::Get) {
    res.status = 200;
    buildState(json, jsonCap, store, nowMs);
    return;
  }

  // plan / explore / home all need the Bearer token and an honest failure code: there is no
  // planner on this firmware, so none of them may ever answer ok:true.
  if (!req.authorized) {
    res.status = 401;
    buildError(json, jsonCap, "UNAUTHORIZED", "Bearer token required for navigation requests");
    return;
  }
  if (!store.ready()) {
    rememberPlanFailure(store, "MAP_NOT_READY", "no map has been uploaded to this device", nowMs);
    res.status = 200;
    buildError(json, jsonCap, "MAP_NOT_READY", "no map has been uploaded to this device");
    return;
  }

  if (req.path == Path::NavPlan) {
    double x = 0.0, y = 0.0;
    if (!parsePlanRequest(req.body, req.bodyLen, &x, &y)) {
      res.status = 400;
      buildError(json, jsonCap, "INVALID_REQUEST", "body must be {\"x\":<number>,\"y\":<number>}");
      return;
    }
  } else if (req.path == Path::NavExplore) {
    static const char* const actions[] = {"start", "stop"};
    const int choice = parseActionRequest(req.body, req.bodyLen, actions, 2);
    if (choice < 0) {
      res.status = 400;
      buildError(json, jsonCap, "INVALID_REQUEST", "body must be {\"action\":\"start\"|\"stop\"}");
      return;
    }
  } else if (req.path == Path::NavHome) {
    static const char* const actions[] = {"remember", "plan"};
    const int choice = parseActionRequest(req.body, req.bodyLen, actions, 2);
    if (choice < 0) {
      res.status = 400;
      buildError(json, jsonCap, "INVALID_REQUEST", "body must be {\"action\":\"remember\"|\"plan\"}");
      return;
    }
  }

  rememberPlanFailure(store, "NO_PLANNER",
                      "this firmware has no path planner; NAV-HTTP/1 here is map transport only",
                      nowMs);
  res.status = 200;
  buildNavFailure(json, jsonCap, "NO_PLANNER");
}

}  // namespace motornav
