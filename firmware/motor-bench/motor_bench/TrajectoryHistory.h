#pragma once
// ESP-local bounded trajectory history, built only from the authoritative odometry state.
// Host builds stay zero-heap and Arduino-free; ESP builds place the 1024-point ring in PSRAM
// to preserve internal DRAM for Wi-Fi/BLE DMA.
#include "Odometry.h"
#include <stdint.h>
#include <stddef.h>
#include <math.h>
#ifdef ESP_PLATFORM
#include <esp_heap_caps.h>
#endif

namespace mibottrail {

// Keep initial physical rollout at 1024 points: the known-good ESP reports only
// ~32 KiB free heap with both radios running. The 2048-point trial adds ~24 KiB
// static DRAM and was not yet qualified on hardware. Revisit PSRAM later.
static constexpr uint16_t kCapacity = 1024;   // ~24 KiB; idle never evicts active trail
static constexpr uint8_t kMaxPage = 64;       // bounded snapshot serialized off motor lock
static constexpr uint32_t kMinRecordMs = 100;  // at most 10 Hz while moving
static constexpr uint32_t kGapMs = 1500;

struct Point {
  uint32_t seq = 0;
  uint32_t atMs = 0;
  float xMm = 0;
  float yMm = 0;
  float headingDeg = 0;
  bool automatic = false;
  bool breakBefore = false;
};

// Short low-stack snapshot for the BLE GATT reply; avoids copying a 64-point HTTP page.
struct BlePage {
  Point points[6]{};
  uint32_t originId=1,oldestSeq=0,newestSeq=0,nextAfter=0,dropped=0;
  uint8_t count=0;
  bool truncated=false,hasMore=false;
};

struct Page {
  Point points[kMaxPage]{};
  uint32_t originId = 1;
  uint32_t oldestSeq = 0;
  uint32_t newestSeq = 0;
  uint32_t nextAfter = 0;
  uint32_t dropped = 0;
  uint16_t available = 0;
  uint8_t count = 0;
  bool truncated = false;
  bool hasMore = false;
};

class History {
 public:
  void reset(uint32_t originId) {
    head_ = 0;
    count_ = 0;
    nextSeq_ = 1;
    dropped_ = 0;
    seenAt_ = 0;
    nextBreak_ = true;
    originId_ = originId;
  }

  void record(const mibotodom::State& state, bool automatic) {
    if (originId_ != state.originId) reset(state.originId);
    if (!ensureStorage()) return;
    if (!state.valid || !state.initialized || !state.atMs ||
        !isfinite(state.xMm) || !isfinite(state.yMm) ||
        !isfinite(state.headingDeg)) {
      nextBreak_ = true;
      seenAt_ = 0;
      return;
    }
    if (seenAt_ == state.atMs) return; // duplicate encoder frame
    if (seenAt_ && uint32_t(state.atMs - seenAt_) > kGapMs) nextBreak_ = true;
    seenAt_ = state.atMs;
    if (count_) {
      const Point& last = points_[(head_ + kCapacity - 1) % kCapacity];
      const uint32_t elapsed = uint32_t(state.atMs - last.atMs);
      // A long idle with valid samples is not a loss of sensor tracking.
      const bool modeChanged = last.automatic != automatic;
      const bool moved = hypotf(state.xMm - last.xMm, state.yMm - last.yMm) >= 0.8f;
      const bool turned = fabsf(mibotodom::wrapDeg(state.headingDeg - last.headingDeg)) >= 0.7f;
      // Never let stationary heartbeats evict genuine motion history.
      if (!nextBreak_ && !modeChanged && !moved && !turned) return;
      if (!nextBreak_ && !modeChanged && elapsed < kMinRecordMs) return;
    }
    Point& point = points_[head_];
    point.seq = nextSeq_++;
    point.atMs = state.atMs;
    point.xMm = state.xMm;
    point.yMm = state.yMm;
    point.headingDeg = state.headingDeg;
    point.automatic = automatic;
    point.breakBefore = nextBreak_;
    nextBreak_ = false;
    head_ = (head_ + 1) % kCapacity;
    if (count_ < kCapacity) ++count_;
    else ++dropped_;
  }

  BlePage blePage(uint32_t after = 0) const {
    BlePage result{};
    result.originId=originId_;result.dropped=dropped_;result.nextAfter=after;
    if(!count_ || !hasStorage())return result;
    const uint16_t oldestIndex=(head_+kCapacity-count_)%kCapacity;
    result.oldestSeq=points_[oldestIndex].seq;
    result.newestSeq=points_[(head_+kCapacity-1)%kCapacity].seq;
    result.truncated=after!=0 && uint64_t(after)+1<result.oldestSeq;
    for(uint16_t i=0;i<count_ && result.count<6;++i) {
      const Point& item=points_[(oldestIndex+i)%kCapacity];
      if(item.seq<=after)continue;
      result.points[result.count++]=item;
      result.nextAfter=item.seq;
    }
    result.hasMore=result.count>0 && result.nextAfter<result.newestSeq;
    return result;
  }

  Page page(uint32_t after = 0, uint8_t limit = kMaxPage) const {
    Page result{};
    result.originId = originId_;
    result.available = count_;
    result.dropped = dropped_;
    result.nextAfter = after;
    if (!count_ || !hasStorage()) return result;
    const uint16_t oldestIndex = (head_ + kCapacity - count_) % kCapacity;
    result.oldestSeq = points_[oldestIndex].seq;
    result.newestSeq = points_[(head_ + kCapacity - 1) % kCapacity].seq;
    result.truncated = after != 0 && uint64_t(after) + 1 < result.oldestSeq;
    const uint8_t take = limit ? (limit > kMaxPage ? kMaxPage : limit) : 1;
    for (uint16_t i = 0; i < count_; ++i) {
      const Point& item = points_[(oldestIndex + i) % kCapacity];
      if (item.seq <= after) continue;
      result.points[result.count++] = item;
      result.nextAfter = item.seq;
      if (result.count == take) break;
    }
    result.hasMore = result.count > 0 && result.nextAfter < result.newestSeq;
    return result;
  }

 private:
#ifdef ESP_PLATFORM
  bool ensureStorage() {
    if (points_) return true;
    if (allocAttempted_) return false;
    allocAttempted_ = true;
    points_ = static_cast<Point*>(
        heap_caps_calloc(kCapacity, sizeof(Point), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    return points_ != nullptr;
  }
  bool hasStorage() const { return points_ != nullptr; }
  Point* points_ = nullptr;
  bool allocAttempted_ = false;
#else
  bool ensureStorage() { return true; }
  bool hasStorage() const { return true; }
  Point points_[kCapacity]{};
#endif
  uint16_t head_ = 0;
  uint16_t count_ = 0;
  uint32_t nextSeq_ = 1;
  uint32_t dropped_ = 0;
  uint32_t seenAt_ = 0;
  uint32_t originId_ = 1;
  bool nextBreak_ = true;
};

} // namespace mibottrail
