#pragma once
// Bounded ESP-side ODOM-frame horizontal lidar geometry; NOT complete SLAM,
// floor traversability, global localization, a motor controller or a STOP gate.
// Pure C++ so host tests can exercise the exact embedded implementation.
#include <stdint.h>
#include <stddef.h>
#include <math.h>
#include <string.h>

namespace fm1828map {
static constexpr unsigned kSide = 80;
static constexpr unsigned kCells = kSide * kSide; // 6400 bytes per evidence layer
static constexpr unsigned kResolutionMm = 100;
static constexpr int kHalfMm = 4000;
static constexpr unsigned kPageRows = 10;
static constexpr unsigned kPages = kSide / kPageRows;
static constexpr unsigned kRays = 90;
static constexpr unsigned kRayMaxMm = 3500;
static constexpr float kPi = 3.14159265358979323846f;

struct Mount {
  bool measured = false;
  int forwardMm = 0;
  int leftMm = 0;
  float yawDeg = 0;
  int directionSign = 0; // no assumed sample rotation direction
  bool valid() const {
    return measured && directionSign != 0 &&
        (directionSign == 1 || directionSign == -1) &&
        forwardMm >= -500 && forwardMm <= 500 &&
        leftMm >= -500 && leftMm <= 500 &&
        isfinite(yawDeg) && yawDeg >= -180 && yawDeg <= 180;
  }
};

struct Pose {
  bool valid = false;
  uint32_t originId = 0;
  uint32_t atMs = 0;
  float xMm = 0, yMm = 0, headingDeg = 0;
  float linearMmS = 0, angularDps = 0;
};

struct Scan {
  uint32_t originId = 0;
  uint32_t revolution = 0;
  uint32_t capturedAtMs = 0;
  uint16_t mm[kRays]{}; // 4-degree subsample of a coherent source revolution
};

struct Stats {
  uint32_t originId = 0, generation = 0, acceptedSweeps = 0;
  uint32_t lastSweepAtMs = 0, skippedMoving = 0, skippedPose = 0;
  uint32_t skippedGeometry = 0, skippedDuplicate = 0;
  unsigned freeCells = 0, blockedCells = 0;
};

class LocalGrid {
 public:
  void reset(uint32_t origin = 0) {
    memset(evidence_, 0, sizeof evidence_);
    stats_ = Stats{};
    stats_.originId = origin;
    lastRevolution_ = 0;
    hasAnchorPose_ = false;
    anchorXMm_ = 0;
    anchorYMm_ = 0;
    anchorHeadingDeg_ = 0;
    stationarySweepsAtAnchor_ = 0;
  }
  const Stats& stats() const { return stats_; }
  static constexpr size_t bytes() { return kCells; }
  const int8_t* evidence() const { return evidence_; }
  void copyEvidence(int8_t* out, size_t cap) const {
    if (out && cap >= kCells) memcpy(out, evidence_, kCells);
  }
  uint8_t cell(unsigned row, unsigned col) const {
    return row < kSide && col < kSide ? classify(evidence_[row*kSide+col]) : 0;
  }
  static uint8_t classify(int8_t v) {
    return v > 0 ? 2 : v < 0 ? 1 : 0; // 0 unknown, 1 ray-free, 2 hit
  }
  // Coordinates in the same ESP ODOM LOCAL_RESET frame, not fixed global Earth.
  static int gridCoord(float mm) {
    return int(floorf((mm + float(kHalfMm)) / float(kResolutionMm)));
  }

  // Unsigned wrap-safe absolute difference between two millisecond timestamps.
  static uint32_t absDiffMs(uint32_t a, uint32_t b) {
    const int32_t diff = int32_t(a - b);
    return diff < 0 ? uint32_t(-diff) : uint32_t(diff);
  }

  // Entirely observational: a moving/uncertain pose causes SKIP, not STOP.
  bool integrate(const Scan& scan, const Pose& pose, const Mount& mount,
                 uint32_t nowMs) {
    if (!mount.valid()) { ++stats_.skippedGeometry; return false; }
    if (!scan.originId || !scan.revolution || !pose.valid ||
        pose.originId != scan.originId ||
        !isfinite(pose.xMm) || !isfinite(pose.yMm) ||
        !isfinite(pose.headingDeg) || !isfinite(pose.linearMmS) ||
        !isfinite(pose.angularDps) ||
        uint32_t(nowMs - scan.capturedAtMs) > 450 ||
        uint32_t(nowMs - pose.atMs) > 450 ||
        absDiffMs(pose.atMs, scan.capturedAtMs) > 450) {
      ++stats_.skippedPose; return false;
    }
    // No motion de-skew in v1: integrate stationary observations only.
    if (fabsf(pose.linearMmS) > 50.0f || fabsf(pose.angularDps) > 10.0f) {
      ++stats_.skippedMoving; return false;
    }
    if (stats_.originId != scan.originId) reset(scan.originId);
    if (scan.revolution <= lastRevolution_) {
      ++stats_.skippedDuplicate; return false;
    }
    // Cap redundant stationary re-integration at the same pose (max 5 sweeps):
    // prevents long-running parked robots (thousands of revolutions) from
    // smearing walls into concentric arcs due to residual gyro/lidar jitter.
    const bool samePose = hasAnchorPose_ &&
        fabsf(pose.xMm - anchorXMm_) < 15.0f &&
        fabsf(pose.yMm - anchorYMm_) < 15.0f &&
        fabsf(wrapDeg(pose.headingDeg - anchorHeadingDeg_)) < 1.5f;
    if (samePose && stationarySweepsAtAnchor_ >= 5) {
      lastRevolution_ = scan.revolution;
      // Keep sweep freshness alive while parked so /api/lidar/map stays ready
      // without re-integrating redundant stationary sweeps into the grid.
      stats_.lastSweepAtMs = scan.capturedAtMs;
      ++stats_.skippedDuplicate;
      return false;
    }
    const float yaw = pose.headingDeg * (kPi/180.0f);
    const float startX = pose.xMm + cosf(yaw)*mount.forwardMm -
        sinf(yaw)*mount.leftMm;
    const float startY = pose.yMm + sinf(yaw)*mount.forwardMm +
        cosf(yaw)*mount.leftMm;
    const int x0 = gridCoord(startX), y0 = gridCoord(startY);
    if (x0 < 0 || x0 >= int(kSide) || y0 < 0 || y0 >= int(kSide)) {
      ++stats_.skippedGeometry; return false;
    }
    // Pre-count IN-BOUNDS rays: a rejected sweep must never partially alter
    // the grid (e.g. 11 rays before discovering it lacks geometry).
    unsigned rays = 0;
    for (unsigned i = 0; i < kRays; ++i) {
      const unsigned range = scan.mm[i];
      if (!range || range >= kRayMaxMm) continue;
      const float theta = yaw + (mount.yawDeg +
          float(mount.directionSign) * float(i*4+2)) * (kPi/180.0f);
      const int x1 = gridCoord(startX + float(range)*cosf(theta));
      const int y1 = gridCoord(startY + float(range)*sinf(theta));
      if (x1 >= 0 && x1 < int(kSide) && y1 >= 0 && y1 < int(kSide))
        ++rays;
    }
    if (rays < 12) { ++stats_.skippedGeometry; return false; }
    for (unsigned i = 0; i < kRays; ++i) {
      const unsigned range = scan.mm[i];
      if (!range || range >= kRayMaxMm) continue;
      const float theta = yaw + (mount.yawDeg +
          float(mount.directionSign) * float(i*4+2)) * (kPi/180.0f);
      const int x1 = gridCoord(startX + float(range)*cosf(theta));
      const int y1 = gridCoord(startY + float(range)*sinf(theta));
      if (x1 < 0 || x1 >= int(kSide) || y1 < 0 || y1 >= int(kSide))
        continue;
      trace(x0,y0,x1,y1);
    }
    lastRevolution_ = scan.revolution;
    if (samePose) {
      ++stationarySweepsAtAnchor_;
    } else {
      hasAnchorPose_ = true;
      anchorXMm_ = pose.xMm;
      anchorYMm_ = pose.yMm;
      anchorHeadingDeg_ = pose.headingDeg;
      stationarySweepsAtAnchor_ = 1;
    }
    stats_.lastSweepAtMs = scan.capturedAtMs;
    ++stats_.acceptedSweeps;
    ++stats_.generation;
    stats_.freeCells = 0; stats_.blockedCells = 0;
    for (unsigned i=0; i<kCells; ++i) {
      if (evidence_[i] < 0) ++stats_.freeCells;
      else if (evidence_[i] > 0) ++stats_.blockedCells;
    }
    return true;
  }
 private:
  void adjust(int x, int y, int delta) {
    if (x < 0 || x >= int(kSide) || y < 0 || y >= int(kSide)) return;
    const unsigned at = unsigned(y)*kSide+unsigned(x);
    int next = int(evidence_[at]) + delta;
    if (next > 8) next=8; else if (next < -8) next=-8;
    evidence_[at] = int8_t(next);
  }
  void trace(int x0,int y0,int x1,int y1) {
    int dx=absInt(x1-x0), dy=absInt(y1-y0);
    const int sx=x0<x1?1:-1, sy=y0<y1?1:-1;
    int err=dx-dy;
    for (unsigned step=0; step < kSide*2; ++step) {
      if (x0 == x1 && y0 == y1) {
        adjust(x0,y0,3); // observed hit, never a free-floor proof
        return;
      }
      // Do not project the beam through its measured occupied endpoint.
      adjust(x0,y0,-1);
      const int doubled=err*2;
      if (doubled > -dy) {err-=dy;x0+=sx;}
      if (doubled <  dx) {err+=dx;y0+=sy;}
    }
  }
  static int absInt(int x) {return x<0?-x:x;}
  static float wrapDeg(float d) {
    while (d > 180.0f) d -= 360.0f;
    while (d <= -180.0f) d += 360.0f;
    return d;
  }
  int8_t evidence_[kCells]{};
  Stats stats_{};
  uint32_t lastRevolution_ = 0;
  bool hasAnchorPose_ = false;
  float anchorXMm_ = 0, anchorYMm_ = 0, anchorHeadingDeg_ = 0;
  uint32_t stationarySweepsAtAnchor_ = 0;
};
} // namespace fm1828map
