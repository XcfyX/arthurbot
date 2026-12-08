#pragma once
// AP batch 3 (2026-12-02, Gemini AP adjudication round 3, batch 3 of 3): the one question every
// STA hunt site has to answer before it takes the radio - "may I scan / associate right now?".
//
// Batch 1 (ApObservability.h) reports what the driver does, batch 2 (ApLifecycleLogic.h) repairs it.
// This file is the third piece: permission. Before it, each hunt site carried its own copy of the
// conditions (`!otaActive`, the boot latch, `softAPgetStationNum()==0`, a local apQuiet clock), and
// the copies drifted apart - the boot hunt checked the station count but not the quiet window, the
// retry path checked the quiet window but nothing cleared it when a client attached, and the
// background scan checked neither while it could still pull the radio off the AP channel.
//
// Deliberately no driver here: the gate is a plain function of plain inputs, so the host test drives
// every false branch without a radio and the device passes only what it read from the driver.
//
// What the caller must keep:
//  * the AP-running input is the driver's answer, never a boot-time latch (see ApLifecycleLogic.h);
//  * apEmptyAtMs is the instant of the last observation that the AP had no station: 0 means "no such
//    observation yet" and is a closed gate, not "quiet since boot". A station on the AP clears it;
//    the caller re-starts it on the first pass that sees an empty AP;
//  * `now` is the same millis() the caller uses elsewhere; every difference is taken as a uint32_t
//    so a 49-day wrap cannot open the gate early.

#include <stdint.h>

namespace mibotap {

// 5000 ms: the deferred boot hunt and the rescue-AP pause share this window. A scan takes the radio
// off the AP channel and drops whatever client is mid-association, so five seconds without a station
// on the AP is the evidence that the AP has nothing to lose.
constexpr uint32_t kApQuietBeforeHuntMs = 5000;
// A PC discovered by the background scan is a profile-change request, not an action: it waits for
// the same gate. 30 s is long enough to outlive a client walking past the AP and short enough that
// a stale discovery cannot switch the car minutes later.
constexpr uint32_t kPendingSwitchMs = 30000;
// 12000 ms: bounded BLE reconnect protection window after a BLE disconnect (covers Android's 8 s
// connectGatt timeout plus retry margin). Active BLE (bleConnections > 0) never blocks STA hunt
// (D041: Wi-Fi must remain able to recover alongside an active BLE link).
constexpr uint32_t kBleReconnectQuietMs = 12000;

struct HuntGateInputs {
  uint32_t nowMs = 0;
  bool otaActive = false;    // an OTA owns the radio
  bool apRunning = false;    // the AP interface exists and is up (driver answer, not a latch)
  int apStations = 0;        // WiFi.softAPgetStationNum(): stations attached to our own AP
  uint32_t apEmptyAtMs = 0;  // last instant the AP was seen empty; 0 = not seen yet
  // AP batch 4 (2026-12-02): the self-heal ladder gave up on the AP. The rescue AP is not coming
  // back, so there is no AP channel to protect and the uplink hunt is the only path left to the
  // board. Every other term is still a refusal; this one is a permission, not a bypass of OTA.
  bool apUnrecoverable = false;
  int bleConnections = 0;          // live BLE peer count (>0 never blocks STA hunt)
  uint32_t bleDisconnectedAtMs = 0;  // millis() of last drop to 0 BLE peers; 0 = none
};

// The gate: no OTA, no active BLE reconnect protection window, and either the ladder has declared
// the AP unrecoverable, or a running AP, no client on it, and five seconds of quiet. Every other
// term is a refusal - nothing here may be "unknown, so try anyway".
inline bool canRunStaHunt(const HuntGateInputs& in) {
  if (in.otaActive) return false;
  if (in.bleConnections == 0 && in.bleDisconnectedAtMs != 0 &&
      uint32_t(in.nowMs - in.bleDisconnectedAtMs) < kBleReconnectQuietMs) {
    return false;
  }
  if (in.apUnrecoverable) return true;
  if (!in.apRunning) return false;
  if (in.apStations != 0) return false;
  if (in.apEmptyAtMs == 0) return false;
  return uint32_t(in.nowMs - in.apEmptyAtMs) >= kApQuietBeforeHuntMs;
}

// The background scan is issued only when the driver holds no result set. WiFiScan's values, pinned
// here so the host test needs no WiFi.h: -1 = a scan is still running, -2 = the last scan failed /
// nothing is held, >= 0 = a completed result set of that many networks. With >= 0 the previous
// sweep's results are still in place and a new scanNetworks() would drop them (2026-12-02 review).
constexpr int kScanRunning = -1;
constexpr int kScanFailed = -2;

inline bool scanMayIssue(int scanComplete) { return scanComplete == kScanFailed; }

// The deferred PC switch. It is deliberately not a bare bool: the deadline is part of the state, so
// a caller cannot keep a discovery armed forever by forgetting to look at it.
struct PendingSwitch {
  bool armed = false;
  uint32_t atMs = 0;      // when the discovery was recorded
  uint32_t expiryMs = 0;  // atMs + kPendingSwitchMs
};

inline void armPendingSwitch(PendingSwitch& pending, uint32_t nowMs) {
  pending.armed = true;
  pending.atMs = nowMs;
  pending.expiryMs = nowMs + kPendingSwitchMs;
}

enum class SwitchStep : uint8_t { None, SwitchNow, Expired };

// One pass of the consumer. Order is the contract:
//  1. nothing armed     -> nothing happens;
//  2. deadline passed   -> Expired, even if the gate is open now: a stale discovery is dropped,
//                          not acted on;
//  3. gate open         -> SwitchNow;
//  4. otherwise         -> keep it armed and wait.
inline SwitchStep pendingSwitchStep(const PendingSwitch& pending, const HuntGateInputs& in) {
  if (!pending.armed) return SwitchStep::None;
  if (int32_t(in.nowMs - pending.expiryMs) >= 0) return SwitchStep::Expired;
  if (canRunStaHunt(in)) return SwitchStep::SwitchNow;
  return SwitchStep::None;
}

}  // namespace mibotap
