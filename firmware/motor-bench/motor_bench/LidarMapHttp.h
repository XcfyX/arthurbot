#pragma once
// LIDAR-MAP/1 serialization, shared by the firmware HTTP route and the host test.
//
// The format is frozen by the App parser (app/src/main/kotlin/dev/mibot/runtime/navigation/
// LidarMapModel.kt, LIDAR-MAP/1):
//   frame:       {ok:true, v, boot, rev, width, height, resolutionMm, originId, configured,
//                 fresh, recovered, free, blocked, sweepAt, ageMs, scanFresh, scanAgeMs,
//                 acceptedSweeps, originEpoch, frameRotationDeg, mount?, cells}
//   unchanged:   {ok:true, v, boot, rev, unchanged:true}
//   no map:      {ok:false, v, boot, reason:"MAP_UNAVAILABLE"}
//
// WP-D2 (2026-12-02): `gridValid` (a grid exists: mount measured + at least one accepted sweep)
// is now separate from `scanFresh` (the last accepted sweep is within kScanFreshMs). A stale but
// valid grid is still served, with scanFresh:false, so the UI can keep drawing the last frame.
// MAP_UNAVAILABLE is reserved for gridValid=false. The 3000 ms navigation gate itself is NOT
// relaxed here; it stays an App-side decision on the same scanAgeMs value.
// `cells` is row-major, row 0 first, `width` chars per row; '0' unknown, '1' ray-free, '2' hit.
// `mount` is optional: the App renders the map without it and just does not overlay the point
// cloud, so it is emitted only when the measured mount is valid.
//
// This header deliberately does NOT own any HTTP or map state: the caller streams the `cells`
// string in bounded chunks, because 80x80 chars do not fit in a small reply buffer and a
// truncated JSON body would be rejected whole by the App.
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "FM1828LocalGrid.h"

namespace lidarmaphttp {
static constexpr const char* kVersion = "LIDAR-MAP/1";

// Motion freshness window, in ms. The navigation gate is unchanged at 3000 ms; this constant only
// classifies the map header, it does not grant or withhold motion anywhere.
static constexpr uint32_t kScanFreshMs = 3000;

// A grid exists for the current session once the mount is measured and a sweep has been accepted.
// Freshness is deliberately absent from this predicate: a grid that stopped receiving sweeps is
// still a real, last-known grid and must not collapse into MAP_UNAVAILABLE.
inline bool isGridValid(bool mountValid, uint32_t acceptedSweeps) {
  return mountValid && acceptedSweeps > 0;
}

// scanFresh: the last accepted sweep is young enough to be treated as live evidence. A future or
// zero stamp is not fresh; unsigned subtraction of a later sweep age wraps without going negative.
inline bool isScanFresh(uint32_t scanAgeMs) { return scanAgeMs <= kScanFreshMs; }

// All lengths/values are in the units the App expects: mm for geometry/ages, ms for times.
struct View {
  uint32_t boot = 0;
  uint32_t rev = 0;
  uint32_t originId = 0;
  unsigned width = fm1828map::kSide;
  unsigned height = fm1828map::kSide;
  unsigned resolutionMm = fm1828map::kResolutionMm;
  bool configured = false;  // a measured mount is installed
  bool fresh = false;       // accepted sweep within the freshness window
  bool recovered = false;   // from flash after a reboot; this firmware keeps the grid in SRAM
  unsigned freeCells = 0;
  unsigned blockedCells = 0;
  uint32_t sweepAtMs = 0;
  uint32_t ageMs = 0;
  // WP-D2 header additions. `fresh`/`ageMs` above stay for the frozen App parser; these carry the
  // same values under the names the exploration work uses, plus the counters that explain a stale
  // frame: how many sweeps this grid has, and which lidar/origin session it belongs to.
  bool scanFresh = false;       // == isScanFresh(scanAgeMs)
  uint32_t scanAgeMs = 0;       // age of the last accepted sweep
  uint32_t acceptedSweeps = 0;  // sweeps integrated since the last reset (>0 is required here)
  uint32_t originEpoch = 0;     // RAM counter: ++ on lidar START/STOP and any origin/evidence reset
  float frameRotationDeg = 0.0f;
  bool mountValid = false;
  int mountForwardMm = 0;
  int mountLeftMm = 0;
  float mountYawDeg = 0.0f;
  int mountDirectionSign = 0;
};

// LocalGrid::classify() is already 0/1/2; never invent a fourth state for malformed evidence.
inline char cellChar(uint8_t classification) {
  return classification > 2 ? '0' : char('0' + classification);
}

inline bool formatUnavailable(char* out, size_t cap, uint32_t boot) {
  const int n = snprintf(out, cap,
                         "{\"ok\":false,\"v\":\"%s\",\"boot\":%lu,"
                         "\"reason\":\"MAP_UNAVAILABLE\"}",
                         kVersion, (unsigned long)boot);
  return n >= 0 && size_t(n) < cap;
}

inline bool formatUnchanged(char* out, size_t cap, uint32_t boot, uint32_t rev) {
  const int n = snprintf(out, cap,
                         "{\"ok\":true,\"v\":\"%s\",\"boot\":%lu,\"rev\":%lu,"
                         "\"unchanged\":true}",
                         kVersion, (unsigned long)boot, (unsigned long)rev);
  return n >= 0 && size_t(n) < cap;
}

// Writes the frame document up to and including the opening quote of `cells`. The caller appends
// width*height cell characters and then calls formatCellsSuffix(). Keeping the prefix separate is
// what lets the HTTP handler stream rows without a 6.4 kB stack buffer.
inline bool formatFramePrefix(char* out, size_t cap, const View& v) {
  char mount[144];
  mount[0] = 0;
  if (v.mountValid) {
    const int m = snprintf(mount, sizeof mount,
                           ",\"mount\":{\"forwardMm\":%d,\"leftMm\":%d,\"yawDeg\":%.3f,"
                           "\"directionSign\":%d}",
                           v.mountForwardMm, v.mountLeftMm, double(v.mountYawDeg),
                           v.mountDirectionSign);
    // A mount block that did not fit must not be half-written into the frame.
    if (m < 0 || size_t(m) >= sizeof mount) mount[0] = 0;
  }
  const int n = snprintf(out, cap,
                         "{\"ok\":true,\"v\":\"%s\",\"boot\":%lu,\"rev\":%lu,"
                         "\"width\":%u,\"height\":%u,\"resolutionMm\":%u,"
                         "\"originId\":%lu,\"configured\":%s,\"fresh\":%s,"
                         "\"recovered\":%s,\"free\":%u,\"blocked\":%u,"
                         "\"sweepAt\":%lu,\"ageMs\":%lu,"
                         "\"scanFresh\":%s,\"scanAgeMs\":%lu,\"acceptedSweeps\":%lu,"
                         "\"originEpoch\":%lu,\"frameRotationDeg\":%.3f"
                         "%s,\"cells\":\"",
                         kVersion, (unsigned long)v.boot, (unsigned long)v.rev,
                         v.width, v.height, v.resolutionMm,
                         (unsigned long)v.originId,
                         v.configured ? "true" : "false",
                         v.fresh ? "true" : "false",
                         v.recovered ? "true" : "false",
                         v.freeCells, v.blockedCells,
                         (unsigned long)v.sweepAtMs, (unsigned long)v.ageMs,
                         v.scanFresh ? "true" : "false", (unsigned long)v.scanAgeMs,
                         (unsigned long)v.acceptedSweeps, (unsigned long)v.originEpoch,
                         double(v.frameRotationDeg), mount);
  return n >= 0 && size_t(n) < cap;
}

static constexpr const char* kCellsSuffix = "\"}";  // close the string, close the object
}  // namespace lidarmaphttp
