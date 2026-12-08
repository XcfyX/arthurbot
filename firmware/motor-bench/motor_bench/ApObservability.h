#pragma once
// AP batch 1 (2026-12-01, Gemini AP adjudication round 3): the observation half of the softAP
// diagnostics, kept out of WifiRemote.h so a host test can drive the policy without Arduino.
//
// What lives here is exactly the part that has no driver in it: the lock-free event ring the Wi-Fi
// event callback fills, the counter block, the [AP] heartbeat schedule and its change key, and the
// two line formats. WifiRemote.h owns the driver reads (esp_wifi_get_*), the Serial writes and the
// consumption from the Arduino loop.
//
// Rules the caller must keep (they are why this is a separate file and not just comments):
//  * the Wi-Fi event callback only increments these counters and pushes into EventQueue (cap 16).
//    No Serial, no mutex, no allocation - the callback runs on the driver's event task.
//  * the loop drains at most kEventsPerTick entries per pass, so an event burst cannot flood the
//    115200 wire ahead of the heartbeat.
//  * nothing here stops, starts or reconfigures the radio. Observation only.
//
// 2026-12-01 night, on-device: the ESP's own AP data path did not work and a serial capture could
// not say when the AP dropped or came back, because AP_STOP / STA_DISCONNECTED / STA_IP_ASSIGNED
// were not logged at all and the [AP] line stopped after 18 samples. This layer is the answer to
// both gaps.

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <atomic>

namespace mibotap {

// ---- events -----------------------------------------------------------------------------------
// Event tokens are the capture vocabulary from the adjudication; keep them stable, a host tool
// greps for them.
enum class Event : uint8_t {ApStop, StaDisconnected, StaGotIp};

inline const char* eventToken(Event event) {
  switch (event) {
    case Event::ApStop: return "AP_STOP";
    case Event::StaDisconnected: return "STADISCONNECTED";
    case Event::StaGotIp: return "STAIPASSIGNED";
  }
  return "UNKNOWN";
}

// One lost event is one line that will never be printed; the count rides on every [APEV] and [AP]
// line so a burst bigger than the ring is visible instead of silent.
struct Entry {
  uint32_t atMs;
  Event event;
};

constexpr uint8_t kEventQueueCap = 16;
constexpr uint8_t kEventsPerTick = 4;

// Single producer (Wi-Fi event task) / single consumer (Arduino loop) wait-free ring. The counters
// are free-running and wrap; cap divides 2^32, so `head % cap` stays correct across the wrap.
class EventQueue {
 public:
  EventQueue() = default;
  // Test seam: a ring that starts with a chosen pair of counters, used to exercise the wrap. The
  // production default is always (0, 0).
  EventQueue(uint32_t head, uint32_t tail) : head_(head), tail_(tail) {}

  bool push(uint32_t atMs, Event event) {
    const uint32_t head = head_.load(std::memory_order_relaxed);
    const uint32_t tail = tail_.load(std::memory_order_acquire);
    if (uint32_t(head - tail) >= kEventQueueCap) {
      dropped_.fetch_add(1, std::memory_order_relaxed);
      return false;
    }
    slots_[head % kEventQueueCap] = Entry{atMs, event};
    head_.store(head + 1, std::memory_order_release);
    return true;
  }

  bool pop(Entry& out) {
    const uint32_t tail = tail_.load(std::memory_order_relaxed);
    const uint32_t head = head_.load(std::memory_order_acquire);
    if (tail == head) return false;
    out = slots_[tail % kEventQueueCap];
    tail_.store(tail + 1, std::memory_order_release);
    return true;
  }

  bool empty() const { return head_.load(std::memory_order_acquire) == tail_.load(std::memory_order_acquire); }
  uint32_t pending() const { return head_.load(std::memory_order_acquire) - tail_.load(std::memory_order_acquire); }
  uint32_t dropped() const { return dropped_.load(std::memory_order_relaxed); }

 private:
  Entry slots_[kEventQueueCap]{};
  std::atomic<uint32_t> head_{0};
  std::atomic<uint32_t> tail_{0};
  std::atomic<uint32_t> dropped_{0};
};

// Consume at most `limit` entries, exactly the loop's per-pass budget. Returns how many were
// handed to `emit`; whatever does not fit stays queued for the next pass.
template <class Emit>
inline uint8_t drain(EventQueue& queue, uint8_t limit, Emit emit) {
  Entry entry{};
  uint8_t emitted = 0;
  while (emitted < limit && queue.pop(entry)) {
    emit(entry);
    ++emitted;
  }
  return emitted;
}

// ---- counters ---------------------------------------------------------------------------------
struct Counters {
  std::atomic<uint16_t> apStart{0}, apStop{0}, probe{0}, join{0}, staDisconnected{0}, staGotIp{0};
};

// Plain copy for formatting; reading the atomics once keeps one line internally consistent.
struct Counts {
  uint16_t apStart, apStop, probe, join, staDisconnected, staGotIp;
};

inline Counts read(const Counters& counters) {
  return Counts{counters.apStart.load(std::memory_order_relaxed),
                counters.apStop.load(std::memory_order_relaxed),
                counters.probe.load(std::memory_order_relaxed),
                counters.join.load(std::memory_order_relaxed),
                counters.staDisconnected.load(std::memory_order_relaxed),
                counters.staGotIp.load(std::memory_order_relaxed)};
}

// ---- snapshot ---------------------------------------------------------------------------------
// Every value is read from the driver at call time. 0xFF means "the query failed", never a made-up
// 0: an unreadable field must not look like a real "mode 0 / dhcp stopped".
struct Snapshot {
  uint8_t mode = 0xFF;        // esp_wifi_get_mode
  uint8_t rfCh = 0xFF;        // esp_wifi_get_channel: the channel the radio is actually on
  uint8_t cfgCh = 0xFF;       // esp_wifi_get_config(WIFI_IF_AP).ap.channel: what the AP asks for
  int8_t txpQuarter = 0;      // esp_wifi_get_max_tx_power, 0.25 dBm units (same as [APCFG])
  uint8_t ps = 0xFF;          // esp_wifi_get_ps
  uint8_t sta = 0xFF;         // WiFi.softAPgetStationNum()
  bool netifUp = false;       // esp_netif_is_netif_up(WIFI_AP_DEF)
  uint8_t ip = 0;            // softAP IPv4, host byte order
  uint8_t dhcps = 0xFF;       // esp_netif_dhcps_get_status: 0=INIT, 1=STARTED, 2=STOPPED
  uint32_t lfb = 0;           // heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL)
};

// The change key deliberately excludes lfb: the largest internal block moves with every HTTP
// request and would turn "print on change" into a flood. Everything that decides whether the AP
// can answer a client stays in.
struct Key {
  uint8_t mode, rfCh, cfgCh;
  int8_t txpQuarter;
  uint8_t ps, sta;
  bool netifUp;
  uint32_t ip;
  uint8_t dhcps;
};

inline Key keyOf(const Snapshot& snapshot) {
  return Key{snapshot.mode, snapshot.rfCh, snapshot.cfgCh, snapshot.txpQuarter,
             snapshot.ps, snapshot.sta, snapshot.netifUp, snapshot.ip, snapshot.dhcps};
}

inline bool keyChanged(const Key& previous, const Key& current) {
  return previous.mode != current.mode || previous.rfCh != current.rfCh ||
         previous.cfgCh != current.cfgCh || previous.txpQuarter != current.txpQuarter ||
         previous.ps != current.ps || previous.sta != current.sta ||
         previous.netifUp != current.netifUp || previous.ip != current.ip ||
         previous.dhcps != current.dhcps;
}

// ---- [AP] heartbeat schedule -------------------------------------------------------------------
// First 180 s: every 10 s (the boot / first-client window). After that: every 60 s, for the whole
// uptime. A key-field change is printed immediately, throttled to one extra line per second so a
// flapping station cannot turn the capture into a wall of [AP] lines.
constexpr uint32_t kHeartbeatFastWindowMs = 180000;
constexpr uint32_t kHeartbeatFastMs = 10000;
constexpr uint32_t kHeartbeatSlowMs = 60000;
constexpr uint32_t kChangeMinGapMs = 1000;
// Change detection samples the driver at 2 Hz. That is faster than the >=1 s line throttle but far
// cheaper than reading six esp_wifi/netif getters on every loop pass; a change is printed within
// half a second of happening, and the line throttle still wins if it flaps faster than that.
constexpr uint32_t kSnapshotSampleMs = 500;

inline uint32_t heartbeatIntervalMs(uint32_t uptimeMs) {
  return uptimeMs < kHeartbeatFastWindowMs ? kHeartbeatFastMs : kHeartbeatSlowMs;
}

inline bool heartbeatDue(uint32_t lastPrintAt, uint32_t nowMs) {
  return int32_t(nowMs - (lastPrintAt + heartbeatIntervalMs(nowMs))) >= 0;
}

inline bool changeDue(bool havePrevious, const Key& previous, const Key& current,
                      uint32_t lastPrintAt, uint32_t nowMs) {
  return havePrevious && keyChanged(previous, current) &&
         uint32_t(nowMs - lastPrintAt) >= kChangeMinGapMs;
}

// ---- line formats ------------------------------------------------------------------------------
// Kept here, not in the sketch, so the host test pins the exact field order a capture parser
// depends on. A line that does not fit returns 0 and prints nothing rather than a truncated line.
// apFail= (AP batch 4) is the self-heal latch reason, 0/1/2 = NONE/BAD_CONFIG/REBUILD_EXHAUSTED; it
// is the caller's state, not a driver field, and it is pinned at the end so existing parsers keep
// their field order.
inline size_t formatEventLine(char* out, size_t cap, const Entry& entry, uint32_t dropped) {
  if (!out || !cap) return 0;
  const int n = snprintf(out, cap, "[APEV] t=%lums ev=%s drop=%lu", (unsigned long)entry.atMs,
                         eventToken(entry.event), (unsigned long)dropped);
  return (n < 0 || size_t(n) >= cap) ? 0 : size_t(n);
}

inline size_t formatSnapshotLine(char* out, size_t cap, const char* tag, const Snapshot& snapshot,
                                 uint32_t uptimeMs, uint8_t started, int link, int scan,
                                 uint32_t huntAgeMs, const char* ipText, const Counts& counts,
                                 uint32_t pending, uint32_t dropped, uint8_t apFail) {
  if (!out || !cap || !tag) return 0;
  const int txWhole = int(snapshot.txpQuarter) / 4;
  const int txFrac = (int(snapshot.txpQuarter) % 4) * 25;
  const int n = snprintf(
      out, cap,
      "[%s] t=%lus started=%u link=%d scan=%d huntAge=%lu mode=%u rfCh=%u cfgCh=%u txp=%d.%02ddBm "
      "ps=%u sta=%u netifUp=%u ip=%s dhcps=%u lfb=%lu "
      "ev{start=%u stop=%u probe=%u join=%u sd=%u sig=%u} q=%lu drop=%lu apFail=%u",
      tag, (unsigned long)(uptimeMs / 1000u), unsigned(started), link, scan,
      (unsigned long)huntAgeMs, unsigned(snapshot.mode), unsigned(snapshot.rfCh),
      unsigned(snapshot.cfgCh), txWhole, txFrac, unsigned(snapshot.ps), unsigned(snapshot.sta),
      unsigned(snapshot.netifUp ? 1 : 0), ipText ? ipText : "-", unsigned(snapshot.dhcps),
      (unsigned long)snapshot.lfb, unsigned(counts.apStart), unsigned(counts.apStop),
      unsigned(counts.probe), unsigned(counts.join), unsigned(counts.staDisconnected),
      unsigned(counts.staGotIp), (unsigned long)pending, (unsigned long)dropped,
      unsigned(apFail));
  return (n < 0 || size_t(n) >= cap) ? 0 : size_t(n);
}

}  // namespace mibotap
