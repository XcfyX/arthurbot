#pragma once
// Ecovacs FM1828 read-only UART preview. No Arduino, I/O or motor dependency.
// 62-byte frame: FA A0..F9 speedLE16 dist[16]LE16 tail[24] sumLE16.
// A published scan contains only observations from ONE bounded revolution.
// Incoming partial revolutions must never silently mix with the previous scan.
#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <math.h>

namespace fm1828 {
static constexpr unsigned kBaud = 460800;
static constexpr size_t kPacketSize = 62;
static constexpr unsigned kSectors = 90;
static constexpr uint32_t kFreshMs = 1200;
static constexpr uint16_t kInvalidMm = 32000;
static constexpr unsigned kMinSweepPackets = 60;
static constexpr uint32_t kMaxSweepDurationMs = 800;

// One definition of the health token, shared by the live Preview and the
// task-safe status snapshot so both answer the same question the same way.
inline const char* healthToken(bool buildEnabled, bool started, uint32_t now,
                               uint32_t validFrames, uint32_t badFrames,
                               uint32_t lastFrameAt, uint32_t revolutions,
                               uint32_t completedAt) {
  if (!buildEnabled) return "BUILD_DISABLED";
  if (!started) return "PREVIEW_STOPPED";
  if (!validFrames) return badFrames
      ? "NO_VALID_FRAMES_CHECK_UART" : "WAITING_UART_FRAMES";
  if (uint32_t(now - lastFrameAt) > kFreshMs) return "UART_FRAMES_STALLED";
  if (!revolutions) return "WAITING_COMPLETE_SWEEP";
  return uint32_t(now - completedAt) <= kFreshMs
      ? "FRESH_COMPLETE_SWEEP" : "SWEEP_STALE_PARTIAL_INPUT";
}

struct Status;

// Pose paired with the published sweep (Q4 fusion).
struct TimedPose {
  bool valid = false;
  uint32_t originId = 0;
  uint32_t atMs = 0;
  float xMm = 0.0f;
  float yMm = 0.0f;
  float headingDeg = 0.0f;
  float linearMmS = 0.0f;
  float angularDps = 0.0f;
  const char* source = "UNAVAILABLE";
};

// Serializes one finished snapshot. Declared here so Preview::json() can hand
// its own result to exactly this formatter instead of keeping a second copy
// of the format string.
inline bool statusJson(char* out, size_t cap, uint32_t boot, uint32_t now,
                       const Status& s, uint32_t originId = 0);

// Task-safe copy of everything a reader needs. The owner task fills it while
// it is the only writer of Preview; other tasks read this copy under their own
// lock and never touch the live parser (a 62-byte frame can be mid-flight).
struct Status {
  // Historical naming: the device document's "enabled" has always meant the RUNTIME
  // start gate (it is false until LIDARSTART), not the build flag. Kept that way so
  // existing consumers see the same semantics; the build flag only feeds health.
  bool started = false;
  bool buildEnabled = false;
  uint32_t validFrames = 0;
  uint32_t badFrames = 0;
  uint32_t revolutions = 0;
  uint32_t lastFrameAt = 0;
  uint32_t completedAt = 0;
  uint32_t sweepDurationMs = 0;
  unsigned sweepPackets = 0;
  unsigned coveragePct = 0;
  unsigned currentSweepPackets = 0;
  uint32_t rejectedSweeps = 0;
  uint32_t rejectedShort = 0;
  uint32_t rejectedSlow = 0;
  uint32_t rejectedUnaligned = 0;
  const char* lastRejectReason = "NONE";
  uint32_t inferredMissingPackets = 0;
  uint32_t outOfOrderPackets = 0;
  uint32_t duplicateSectors = 0;
  unsigned uartBacklogBytes = 0;
  uint32_t uartBudgetHits = 0;
  uint16_t ranges[kSectors]{}; // committed sweep only; 0 means UNKNOWN
  uint32_t sweepStartAt = 0;
  int16_t sectorDtMs[kSectors]{};
  TimedPose pose;
  bool fresh(uint32_t now) const {
    return started && revolutions &&
        uint32_t(now - completedAt) <= kFreshMs;
  }
};

class Preview {
 public:
  void feed(uint8_t byte, uint32_t atMs) {
    if (count_ == 0 && byte != 0xFA) return; // skip idle/handshake bytes
    packet_[count_++] = byte;
    if (count_ != kPacketSize) return;
    const bool header = packet_[0] == 0xFA &&
        packet_[1] >= 0xA0 && packet_[1] <= 0xF9;
    // B4c-12: the module's own check is a 16-bit sum over the first 60 bytes. A two-byte
    // compensating error (or noise that happens to cancel) can pass it, and a corrupt range would
    // then be plotted as a real obstacle. Add an independent physical-range check over all 16
    // samples; a value outside the protocol's own sentinel is a damaged frame, not a measurement.
    bool rangesOk = true;
    for (unsigned j = 0; j < 16 && rangesOk; ++j) {
      const uint16_t raw = uint16_t(packet_[4 + j * 2]) |
          (uint16_t(packet_[5 + j * 2]) << 8);
      if (raw > kInvalidMm) rangesOk = false;
    }
    uint32_t sum = 0;
    for (size_t i = 0; i < 60; ++i) sum += packet_[i];
    const uint16_t expected = uint16_t(packet_[60]) |
        (uint16_t(packet_[61]) << 8);
    if (header && rangesOk && uint16_t(sum) == expected) {
      const unsigned sector = unsigned(packet_[1] - 0xA0);
      const size_t offset = 4 + 8 * 2; // j=8: 2 degrees inside packet
      const uint16_t mm = uint16_t(packet_[offset]) |
          (uint16_t(packet_[offset + 1]) << 8);
      const bool wrap = lastSector_ >= 70 && sector <= 15;
      if (wrap) {
        publishCompletedSweep();
        clearBuilding(atMs, true);
      } else if (lastSector_ >= 0 && int(sector) < lastSector_) {
        // Out-of-order sector, not a physical revolution boundary.
        ++outOfOrderPackets_;
        count_ = 0;
        return;
      } else if (lastSector_ < 0) {
        // An arbitrary middle-of-revolution startup is not an entire sweep.
        sweepStartAt_ = atMs;
        aligned_ = sector <= 15;
      }
      // Sector gaps are an estimate from valid frame headers, NOT a
      // measured UART packet-loss rate: errors/skip/reordering may all cause it.
      if (lastSector_ >= 0 && sector != unsigned(lastSector_)) {
        const unsigned delta = wrap
            ? sector + kSectors - unsigned(lastSector_)
            : sector - unsigned(lastSector_);
        if (delta > 1 && delta <= kSectors)
          inferredMissingPackets_ += delta - 1;
      }
      lastSector_ = int(sector);
      if (!seen_[sector]) {
        seen_[sector] = true;
        ++uniquePackets_;
        building_[sector] = (mm > 0 && mm < kInvalidMm) ? mm : 0;
        buildingAt_[sector] = atMs;
      } else {
        // A second packet for a sector already measured this lap is not a new observation. Keep the
        // first value: a late duplicate (or a checksum-colliding corruption) must not overwrite a
        // sector that is already part of the sweep.
        ++duplicateSectors_;
      }
      lastFrameAt_ = atMs;
      ++validFrames_;
      count_ = 0;
      return;
    }
    ++badFrames_;
    // Preserve an embedded FA suffix after bad checksums for resync.
    size_t next = 1;
    while (next < kPacketSize && packet_[next] != 0xFA) ++next;
    count_ = next < kPacketSize ? kPacketSize - next : 0;
    if (count_) memmove(packet_, packet_ + next, count_);
  }

  bool fresh(uint32_t now) const {
    return revolutions_ > 0 && uint32_t(now - completedAt_) <= kFreshMs;
  }
  uint32_t ageMs(uint32_t now) const {
    return revolutions_ ? uint32_t(now - completedAt_) : 0;
  }
  uint32_t validFrames() const { return validFrames_; }
  uint32_t badFrames() const { return badFrames_; }
  // This is the COUNT of coherent, accepted published revolutions, not raw
  // sector-zero encounters. Duplicate reads cannot create new evidence.
  uint32_t revolutions() const { return revolutions_; }
  uint32_t completedAtMs() const { return completedAt_; }
  unsigned sweepPackets() const { return completePackets_; }
  uint32_t sweepDurationMs() const { return completeDurationMs_; }
  unsigned lastSweepCoveragePct() const {
    return (completePackets_ * 100U) / kSectors;
  }
  uint32_t rejectedSweeps() const { return rejectedSweeps_; }
  uint32_t duplicateSectors() const { return duplicateSectors_; }
  uint32_t inferredMissingPackets() const { return inferredMissingPackets_; }
  void noteUartBacklog(unsigned bytes, bool budgetExhausted) {
    uartBacklogBytes_ = bytes;
    if (budgetExhausted) ++uartBudgetHits_;
  }
  const char* health(uint32_t now, bool connected, bool buildEnabled) const {
    return healthToken(buildEnabled, connected, now, validFrames_, badFrames_,
                       lastFrameAt_, revolutions_, completedAt_);
  }
  uint16_t mm(unsigned sector, uint32_t now) const {
    if (sector >= kSectors || !fresh(now)) return 0;
    return complete_[sector];
  }

  // A consistent copy, taken by the ONE task that writes this parser. Anything
  // that runs on another task (HTTP, WebSocket telemetry) must use this and
  // never read the live members above.
  Status snapshot(uint32_t now, bool connected, bool buildEnabled) const {
    Status s;
    s.buildEnabled = buildEnabled;
    s.started = connected;
    s.validFrames = validFrames_;
    s.badFrames = badFrames_;
    s.revolutions = revolutions_;
    s.lastFrameAt = lastFrameAt_;
    s.completedAt = completedAt_;
    s.sweepDurationMs = completeDurationMs_;
    s.sweepPackets = completePackets_;
    s.coveragePct = lastSweepCoveragePct();
    s.currentSweepPackets = uniquePackets_;
    s.rejectedSweeps = rejectedSweeps_;
    s.rejectedShort = rejectedShort_;
    s.rejectedSlow = rejectedSlow_;
    s.rejectedUnaligned = rejectedUnaligned_;
    s.lastRejectReason = lastRejectReason_;
    s.inferredMissingPackets = inferredMissingPackets_;
    s.outOfOrderPackets = outOfOrderPackets_;
    s.duplicateSectors = duplicateSectors_;
    s.uartBacklogBytes = uartBacklogBytes_;
    s.uartBudgetHits = uartBudgetHits_;
    memcpy(s.ranges, complete_, sizeof(s.ranges));
    memcpy(s.sectorDtMs, completeDt_, sizeof(s.sectorDtMs));
    s.sweepStartAt = completeStartAt_;
    (void)now; // freshness is evaluated by the reader against its own clock
    return s;
  }

  // <= 2.9 KiB: 90 [angleDeg,rangeMm] samples, 90 per-sector arrival offsets,
  // and the pose paired with the sweep. Never raw UART0 output.
  bool json(char* out, size_t cap, uint32_t boot, uint32_t now,
            bool connected, uint32_t originId = 0,
            bool buildEnabled = true,
            const TimedPose* pose = nullptr) const {
    Status s = snapshot(now, connected, buildEnabled);
    if (pose) s.pose = *pose;
    return statusJson(out, cap, boot, now, s, originId);
  }

 private:
  void clearBuilding(uint32_t atMs, bool newRevolution) {
    memset(building_, 0, sizeof(building_));
    memset(buildingAt_, 0, sizeof(buildingAt_));
    memset(seen_, 0, sizeof(seen_));
    uniquePackets_ = 0;
    sweepStartAt_ = atMs;
    aligned_ = newRevolution;
  }
  void publishCompletedSweep() {
    const uint32_t duration = uint32_t(lastFrameAt_ - sweepStartAt_);
    if (!aligned_) {
      ++rejectedSweeps_; ++rejectedUnaligned_;
      lastRejectReason_ = "STARTED_MID_REVOLUTION"; return;
    }
    if (duration > kMaxSweepDurationMs) {
      ++rejectedSweeps_; ++rejectedSlow_;
      lastRejectReason_ = "SWEEP_TOO_SLOW"; return;
    }
    if (uniquePackets_ < kMinSweepPackets) {
      ++rejectedSweeps_; ++rejectedShort_;
      lastRejectReason_ = "TOO_FEW_SECTORS"; return;
    }
    memcpy(complete_, building_, sizeof(complete_));
    completeStartAt_ = sweepStartAt_;
    for (unsigned i = 0; i < kSectors; ++i) {
      completeDt_[i] = buildingAt_[i]
          ? int16_t(uint32_t(buildingAt_[i] - sweepStartAt_)) : int16_t(-1);
    }
    completePackets_ = uniquePackets_;
    completeDurationMs_ = duration;
    completedAt_ = lastFrameAt_;
    ++revolutions_;
  }

  uint8_t packet_[kPacketSize]{};
  size_t count_ = 0;
  uint16_t building_[kSectors]{};
  uint32_t buildingAt_[kSectors]{};
  bool seen_[kSectors]{};
  uint16_t complete_[kSectors]{};
  int16_t completeDt_[kSectors]{};
  uint32_t completeStartAt_ = 0;
  uint32_t sweepStartAt_ = 0;
  uint32_t lastFrameAt_ = 0;
  uint32_t completedAt_ = 0;
  uint32_t completeDurationMs_ = 0;
  unsigned uniquePackets_ = 0;
  unsigned completePackets_ = 0;
  uint32_t validFrames_ = 0;
  uint32_t badFrames_ = 0;
  uint32_t revolutions_ = 0;
  uint32_t rejectedSweeps_ = 0;
  uint32_t rejectedShort_ = 0;
  uint32_t rejectedSlow_ = 0;
  uint32_t rejectedUnaligned_ = 0;
  uint32_t inferredMissingPackets_ = 0;
  uint32_t outOfOrderPackets_ = 0;
  uint32_t duplicateSectors_ = 0;
  uint32_t uartBudgetHits_ = 0;
  unsigned uartBacklogBytes_ = 0;
  const char* lastRejectReason_ = "NONE";
  int lastSector_ = -1;
  bool aligned_ = false;
};

// Serializes a finished Status. Same document for USB (from the loop task) and
// for HTTP/telemetry (from a snapshot), so a client cannot see two shapes.
inline bool statusJson(char* out, size_t cap, uint32_t boot, uint32_t now,
                       const Status& s, uint32_t originId) {
  if (!out || cap < 240) return false;
  const bool fresh = s.fresh(now);
  const uint32_t age = s.revolutions ? uint32_t(now - s.completedAt) : 0;
  int used = snprintf(out, cap,
      "{\"ok\":true,\"device\":\"FM1828\",\"enabled\":%s,"
      "\"fresh\":%s,\"boot\":%lu,\"originId\":%lu,\"at\":%lu,\"ageMs\":%lu,"
      "\"sweepComplete\":%s,\"sweepAt\":%lu,\"sweepPackets\":%u,"
      "\"sweepDurationMs\":%lu,\"coveragePct\":%u,"
      "\"currentSweepPackets\":%u,\"rejectedSweeps\":%lu,"
      "\"rejectedShort\":%lu,\"rejectedSlow\":%lu,"
      "\"rejectedUnaligned\":%lu,\"lastRejectReason\":\"%s\","
      "\"inferredMissingSectors\":%lu,\"outOfOrderPackets\":%lu,\"duplicateSectors\":%lu,"
      "\"lastValidFrameAgeMs\":%lu,\"uartBacklogBytes\":%u,"
      "\"uartBudgetHits\":%lu,\"health\":\"%s\","
      "\"validFrames\":%lu,\"badFrames\":%lu,\"revolutions\":%lu,"
      "\"angleCalibrated\":false,\"sweepStartAt\":%lu,\"sectorDtMs\":[",
      s.started ? "true" : "false", fresh ? "true" : "false",
      (unsigned long)boot, (unsigned long)originId, (unsigned long)now,
      (unsigned long)age, s.revolutions ? "true" : "false",
      (unsigned long)s.completedAt, s.sweepPackets,
      (unsigned long)s.sweepDurationMs, s.coveragePct,
      s.currentSweepPackets, (unsigned long)s.rejectedSweeps,
      (unsigned long)s.rejectedShort, (unsigned long)s.rejectedSlow,
      (unsigned long)s.rejectedUnaligned, s.lastRejectReason,
      (unsigned long)s.inferredMissingPackets,
      (unsigned long)s.outOfOrderPackets,
      (unsigned long)s.duplicateSectors,
      (unsigned long)(s.validFrames ? uint32_t(now - s.lastFrameAt) : 0),
      s.uartBacklogBytes, (unsigned long)s.uartBudgetHits,
      healthToken(s.buildEnabled, s.started, now, s.validFrames, s.badFrames,
                  s.lastFrameAt, s.revolutions, s.completedAt),
      (unsigned long)s.validFrames, (unsigned long)s.badFrames,
      (unsigned long)s.revolutions, (unsigned long)s.sweepStartAt);
  if (used < 0 || size_t(used) >= cap) return false;
  if (fresh) {
    for (unsigned i = 0; i < kSectors; ++i) {
      const int n = snprintf(out + used, cap - size_t(used), "%s%d",
          i ? "," : "", int(s.sectorDtMs[i]));
      if (n < 0 || size_t(n) >= cap - size_t(used)) return false;
      used += n;
    }
  }
  char px[24] = "null", py[24] = "null", ph[24] = "null",
       pl[24] = "null", pa[24] = "null";
  bool poseValid = false;
  if (s.pose.valid && isfinite(s.pose.xMm) && isfinite(s.pose.yMm) &&
      isfinite(s.pose.headingDeg) && isfinite(s.pose.linearMmS) &&
      isfinite(s.pose.angularDps)) {
    poseValid = true;
    snprintf(px, sizeof px, "%.2f", double(s.pose.xMm));
    snprintf(py, sizeof py, "%.2f", double(s.pose.yMm));
    snprintf(ph, sizeof ph, "%.3f", double(s.pose.headingDeg));
    snprintf(pl, sizeof pl, "%.2f", double(s.pose.linearMmS));
    snprintf(pa, sizeof pa, "%.2f", double(s.pose.angularDps));
  }
  {
    const int n = snprintf(out + used, cap - size_t(used),
        "],\"pose\":{\"rev\":%lu,\"valid\":%s,\"originId\":%lu,\"atMs\":%lu,"
        "\"ageMs\":%lu,\"xMm\":%s,\"yMm\":%s,\"headingDeg\":%s,"
        "\"linearMmS\":%s,\"angularDps\":%s,\"frame\":\"ODOM_LOCAL_RESET\","
        "\"source\":\"%s\"},\"points\":[",
        (unsigned long)s.revolutions, poseValid ? "true" : "false",
        (unsigned long)s.pose.originId, (unsigned long)s.pose.atMs,
        (unsigned long)(s.pose.atMs ? uint32_t(now - s.pose.atMs) : 0),
        px, py, ph, pl, pa, poseValid ? s.pose.source : "UNAVAILABLE");
    if (n < 0 || size_t(n) >= cap - size_t(used)) return false;
    used += n;
  }
  bool first = true;
  if (fresh) for (unsigned i = 0; i < kSectors; ++i) {
    const uint16_t range = s.ranges[i];
    if (!range) continue; // missing/invalid is UNKNOWN, never FREE
    const int n = snprintf(out + used, cap - size_t(used),
        "%s[%u,%u]", first ? "" : ",", i * 4 + 2, unsigned(range));
    if (n < 0 || size_t(n) >= cap - size_t(used)) return false;
    used += n;
    first = false;
  }
  return snprintf(out + used, cap - size_t(used), "]}") == 2;
}

// Compact form for the 20 Hz telemetry frame and for a refusal body. It always
// fits, carries every reason token, and never contains the 90 points.
inline bool summaryJson(char* out, size_t cap, uint32_t now, const Status& s) {
  if (!out || cap < 160) return false;
  const bool fresh = s.fresh(now);
  const uint32_t age = s.revolutions ? uint32_t(now - s.completedAt) : 0;
  return snprintf(out, cap,
      "{\"device\":\"FM1828\",\"enabled\":%s,\"buildEnabled\":%s,\"fresh\":%s,"
      "\"at\":%lu,\"ageMs\":%lu,\"sweepAt\":%lu,\"sweepPackets\":%u,"
      "\"coveragePct\":%u,\"revolutions\":%lu,\"validFrames\":%lu,"
      "\"badFrames\":%lu,\"lastRejectReason\":\"%s\",\"health\":\"%s\"}",
      s.started ? "true" : "false", s.buildEnabled ? "true" : "false",
      fresh ? "true" : "false", (unsigned long)now, (unsigned long)age,
      (unsigned long)s.completedAt, s.sweepPackets, s.coveragePct,
      (unsigned long)s.revolutions, (unsigned long)s.validFrames,
      (unsigned long)s.badFrames, s.lastRejectReason,
      healthToken(s.buildEnabled, s.started, now, s.validFrames, s.badFrames,
                  s.lastFrameAt, s.revolutions, s.completedAt)) < int(cap);
}
} // namespace fm1828
