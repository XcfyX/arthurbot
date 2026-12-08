#pragma once
// AP batch 2 (2026-12-02, Gemini AP adjudication round 3, batch 2 of 3): the self-heal half of the
// rescue softAP. Batch 1 (ApObservability.h) answers "what is the driver doing"; this file answers
// "is that what we asked for, and what should be done about it". Deliberately no driver here: the
// snapshot is a plain struct, the decision is a plain function, so a host test can drive every
// branch without a radio.
//
// Rules the caller must keep:
//  * one call per kHealTickMs (2 s), from the Arduino loop, never from an event callback;
//  * the machine owns no state the driver also owns: `state` is only the repair history of this
//    object, never a claim about the radio. What the AP is really doing is read from the driver
//    every tick (ApObservability::Snapshot) - that is the single source of truth;
//  * a destructive repair (Rebuild) must not run while a station is attached to our own AP unless
//    the interface is actually stopped; the decision says `pendingRebuild` and the caller waits;
//  * STOPPED is a drift bit ("the AP interface is gone") and a state ("we know it is gone"); both
//    escalate to Rebuild, the state only carries it between ticks.
//
// 2026-12-01 night, on-device: the ESP's own AP data path did not work (F5), and the diag2 code
// that was supposed to cover it re-asserted a boot-time latch every 60 s while never asking the
// driver whether the AP still existed. Batch 2 replaces that with drift detection against an
// explicit expectation plus a bounded repair ladder.

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "ApObservability.h"

namespace mibotap {

// ---- expectation vs snapshot: drift ---------------------------------------------------------------
// The AP interface bit. WIFI_MODE_AP == 2 and WIFI_MODE_APSTA == 3, so the bit survives a mode
// change; WifiRemote.h static_asserts this against the real IDF constant.
constexpr uint8_t kApModeBit = 2;
// 0xFF = "any channel". In APSTA the driver moves the radio to the uplink channel and does not
// rewrite the stored AP config, so a fixed expected channel would flag a healthy AP as drifted.
constexpr uint8_t kAnyChannel = 0xFF;
// esp_netif_dhcps_get_status: 0 INIT, 1 STARTED, 2 STOPPED.
constexpr uint8_t kDhcpStarted = 1;
constexpr uint8_t kDhcpStopped = 2;

// The configuration the caller believes it installed. Every field is explicit so the caller can
// pin exactly what it means, and the host test can drive each one on its own.
struct Expectation {
  uint8_t modeMask = kApModeBit;  // bit(s) that must be present in Snapshot::mode
  uint8_t cfgCh = kAnyChannel;    // kAnyChannel, or an exact channel for Snapshot::cfgCh
  int8_t txpQuarter = 0;          // 0 = "readable and above zero"; else exact 0.25 dBm value
  bool requireNetifUp = true;
  bool requireIp = true;
  bool requireDhcpStarted = true;
};

enum Drift : uint8_t {
  DriftNone = 0,
  DriftMode = 1u << 0,      // the AP interface is not in the driver's mode, or the mode is unreadable
  DriftCfg = 1u << 1,       // the stored AP config channel is unreadable/invalid, or not the expected one
  DriftTxPower = 1u << 2,   // max TX power reads as zero (failed query) or is not the expected value
  DriftNetif = 1u << 3,     // interface down / no address / DHCP server not serving
  DriftStopped = 1u << 4,   // the AP is gone, not merely misconfigured: rebuild, do not patch
};

// An unreadable field (0xFF) counts as drift for its bit: an unreadable state must never be
// assumed healthy - the same rule batch 1 applied to its printed 0xFF.
inline uint8_t apCheckDrift(const Snapshot& snap, const Expectation& expect) {
  uint8_t drift = DriftNone;
  if (snap.mode == 0xFF || (snap.mode & expect.modeMask) != expect.modeMask) drift |= DriftMode;
  if (snap.cfgCh == 0xFF || snap.cfgCh == 0 ||
      (expect.cfgCh != kAnyChannel && snap.cfgCh != expect.cfgCh)) {
    drift |= DriftCfg;
  }
  if (expect.txpQuarter > 0 ? snap.txpQuarter != expect.txpQuarter : snap.txpQuarter <= 0) {
    drift |= DriftTxPower;
  }
  if ((expect.requireNetifUp && !snap.netifUp) ||
      (expect.requireIp && snap.ip == 0) ||
      (expect.requireDhcpStarted && snap.dhcps != kDhcpStarted)) {
    drift |= DriftNetif;
  }
  // Stopped means the interface is gone rather than misconfigured. Two shapes are enough:
  //  (a) the driver's mode no longer carries the AP bit at all;
  //  (b) the mode still claims AP, but the whole stack is torn down - interface down, DHCP server
  //      STOPPED and no address. This is the AP_STOP-without-mode-change case seen on device.
  if (snap.mode != 0xFF && (snap.mode & expect.modeMask) != expect.modeMask) {
    drift |= DriftStopped;
  } else if (snap.dhcps == kDhcpStopped && !snap.netifUp && snap.ip == 0) {
    drift |= DriftStopped;
  }
  return drift;
}

inline bool apHasDrift(uint8_t drift) { return drift != DriftNone; }

// ---- state machine --------------------------------------------------------------------------------
enum class ApState : uint8_t { Starting, Running, Recovering, Degraded, Stopped };
enum class ApAction : uint8_t { None, FixTxPower, FixNetif, Rebuild };

inline const char* apStateToken(ApState state) {
  switch (state) {
    case ApState::Starting: return "STARTING";
    case ApState::Running: return "RUNNING";
    case ApState::Recovering: return "RECOVERING";
    case ApState::Degraded: return "DEGRADED";
    case ApState::Stopped: return "STOPPED";
  }
  return "UNKNOWN";
}

inline const char* apActionToken(ApAction action) {
  switch (action) {
    case ApAction::None: return "NONE";
    case ApAction::FixTxPower: return "TXP";
    case ApAction::FixNetif: return "NETIF";
    case ApAction::Rebuild: return "REBUILD";
  }
  return "UNKNOWN";
}

constexpr uint32_t kHealTickMs = 2000;        // the caller's cadence
constexpr uint32_t kReadyGraceMs = 5000;      // STARTING/RECOVERING -> DEGRADED after this
constexpr uint32_t kNetifFixThrottleMs = 5000;  // two in-place netif resumes, never back to back
// The ladder only starts over after the AP has stayed healthy for a full minute. One healthy
// snapshot after a rebuild is not proof: clearing it there would let a flapping AP be torn down
// every 3 s forever instead of backing off. kLadderResetMs is the top ladder step for that reason.
constexpr uint32_t kLadderResetMs = 60000;

// 3 s / 6 s / 15 s / 60 s, then 60 s for every further attempt. attempt 0 is before the first
// rebuild (the 3 s entry), so the ladder is indexed by the number of rebuilds already issued.
inline uint32_t apBackoffMs(uint8_t attempt) {
  switch (attempt) {
    case 0:
    case 1: return 3000;
    case 2: return 6000;
    case 3: return 15000;
    default: return 60000;
  }
}

struct HealMachine {
  ApState state = ApState::Starting;
  uint32_t stateAtMs = 0;       // when `state` was entered
  uint8_t rebuildAttempts = 0;  // rebuilds since the ladder was last cleared
  uint32_t nextRebuildAtMs = 0; // backoff gate for the next Rebuild
  uint32_t netifFixAtMs = 0;    // throttle gate for FixNetif
  uint32_t healthySinceMs = 0;  // first tick of the current uninterrupted healthy stretch
  bool healthyTracked = false;
  bool pendingRebuild = false;  // a rebuild is wanted but a station is attached / the gate is shut
};

struct HealInputs {
  uint32_t nowMs = 0;
  uint8_t drift = DriftNone;
  bool apClient = false;  // a station is attached to our own AP right now
};

struct HealDecision {
  ApAction action = ApAction::None;
  ApState state = ApState::Starting;
  uint8_t drift = DriftNone;
  bool pendingRebuild = false;
};

inline void apEnterState(HealMachine& machine, ApState state, uint32_t nowMs) {
  machine.state = state;
  machine.stateAtMs = nowMs;
}

inline bool apWithinGrace(const HealMachine& machine, uint32_t nowMs) {
  return uint32_t(nowMs - machine.stateAtMs) < kReadyGraceMs;
}

// One tick. `machine` is the only state; the driver state arrives in `in`.
//
// Order matters and is the contract:
//  1. no drift   -> RUNNING; the ladder is cleared only after kLadderResetMs of continuous health;
//  2. TXPOWER alone -> one in-place assertion per tick, never escalates to a rebuild;
//  3. NETIF alone while RUNNING -> in-place netif resume, 5 s throttled (then RECOVERING);
//  4. STARTING / RECOVERING that is still not ready after 5 s -> DEGRADED;
//  5. STOPPED drift -> state STOPPED (the interface is gone, not merely misconfigured);
//  6. MODE / CFG / STOPPED drift, or DEGRADED / STOPPED state -> Rebuild, 3/6/15/60 s ladder;
//  7. any Rebuild is deferred (pendingRebuild) while a station is attached, unless STOPPED.
inline HealDecision apHealStep(HealMachine& machine, const HealInputs& in) {
  HealDecision out;
  out.drift = in.drift;
  out.state = machine.state;

  // 1. Healthy. RUNNING is immediate; the repair history is not, or a flapping AP would be rebuilt
  //    on the 3 s entry of the ladder forever.
  if (!apHasDrift(in.drift)) {
    if (!machine.healthyTracked) {
      machine.healthyTracked = true;
      machine.healthySinceMs = in.nowMs;
    }
    apEnterState(machine, ApState::Running, in.nowMs);
    machine.pendingRebuild = false;
    if (machine.rebuildAttempts && uint32_t(in.nowMs - machine.healthySinceMs) >= kLadderResetMs) {
      machine.rebuildAttempts = 0;
      machine.nextRebuildAtMs = 0;
    }
    out.state = machine.state;
    return out;
  }
  machine.healthyTracked = false;  // any drift restarts the "continuously healthy" clock

  // 2. Power only: cheap and non-destructive, so it is simply re-asserted.
  if (in.drift == DriftTxPower) {
    out.action = ApAction::FixTxPower;
    return out;
  }

  // 3. Netif only and the radio is known good: resume the stack in place, at most every 5 s.
  if (in.drift == DriftNetif && machine.state == ApState::Running) {
    if (int32_t(in.nowMs - machine.netifFixAtMs) >= 0) {
      machine.netifFixAtMs = in.nowMs + kNetifFixThrottleMs;
      apEnterState(machine, ApState::Recovering, in.nowMs);
      machine.pendingRebuild = false;
      out.action = ApAction::FixNetif;
      out.state = machine.state;
    }
    return out;
  }

  // 4. Grace: a start or a repair gets 5 s to land before it counts as failed.
  if ((machine.state == ApState::Starting || machine.state == ApState::Recovering) &&
      apWithinGrace(machine, in.nowMs)) {
    return out;
  }
  if (machine.state == ApState::Starting || machine.state == ApState::Recovering) {
    apEnterState(machine, ApState::Degraded, in.nowMs);
  }

  // 5. The interface is gone: say so, it changes what a rebuild may do with attached clients.
  if (in.drift & DriftStopped) apEnterState(machine, ApState::Stopped, in.nowMs);

  // 6. Escalation: a wrong configuration is only fixable by re-installing it.
  const bool rebuild = (in.drift & (DriftMode | DriftCfg | DriftStopped)) != 0 ||
                       machine.state == ApState::Degraded ||
                       machine.state == ApState::Stopped;
  out.state = machine.state;
  if (!rebuild) return out;

  // 7. Tears the AP down: never while a station is on it, unless it is already stopped.
  if (in.apClient && !(in.drift & DriftStopped)) {
    machine.pendingRebuild = true;
    out.pendingRebuild = true;
    return out;
  }
  if (int32_t(in.nowMs - machine.nextRebuildAtMs) < 0) {
    machine.pendingRebuild = true;  // wanted, waiting for the ladder
    out.pendingRebuild = true;
    return out;
  }
  if (machine.rebuildAttempts < 0xFF) ++machine.rebuildAttempts;
  machine.nextRebuildAtMs = in.nowMs + apBackoffMs(machine.rebuildAttempts);
  machine.pendingRebuild = false;
  apEnterState(machine, ApState::Recovering, in.nowMs);
  out.action = ApAction::Rebuild;
  out.state = machine.state;
  return out;
}

// ---- startup configuration -------------------------------------------------------------------------
// The rescue AP is created from profile 2's SSID and password. The limits are the ones IDF enforces:
// SSID 1-32 bytes, WPA2 password 8-63 bytes (0 = open AP). A config outside them is rejected by
// softAP()/set_config(), and re-raising it from the automatic ladder only drops every client on the
// AP once every few seconds. Lengths come from the caller (Arduino String::length()), not from a
// strlen on a buffer, so an embedded NUL is measured instead of silently truncating the identity.
constexpr size_t kApSsidMinBytes = 1;
constexpr size_t kApSsidMaxBytes = 32;
constexpr size_t kApPasswordMinBytes = 8;
constexpr size_t kApPasswordMaxBytes = 63;

inline bool apConfigValid(const char* ssid, size_t ssidLen, const char* password,
                          size_t passwordLen) {
  if (!ssid || ssidLen < kApSsidMinBytes || ssidLen > kApSsidMaxBytes) return false;
  if (!password && passwordLen) return false;
  if (passwordLen != 0 && (passwordLen < kApPasswordMinBytes || passwordLen > kApPasswordMaxBytes)) {
    return false;
  }
  return true;
}

// ---- rebuild exhaustion latch ---------------------------------------------------------------------
// The ladder can tear the AP down every 3/6/15/60 s for ever. A board whose AP did not come back
// after kApRebuildFailLimit attempts in a row is not fixed by the fourth, and every attempt costs
// whatever client is on the AP another association. The latch stops the automatic rebuild for good;
// the STA hunt then becomes the only path back to the board (the gate opens on the latch, see
// StaHuntGate.h). Only a real AP_START event clears it - never a timer, never a healthy read alone.
enum ApFailReason : uint8_t { NONE = 0, BAD_CONFIG = 1, REBUILD_EXHAUSTED = 2 };

inline const char* apFailReasonToken(ApFailReason reason) {
  switch (reason) {
    case ApFailReason::BAD_CONFIG: return "bad_config";
    case ApFailReason::REBUILD_EXHAUSTED: return "rebuild_exhausted";
    case ApFailReason::NONE: break;
  }
  return "none";
}

constexpr uint8_t kApRebuildFailLimit = 3;

struct RebuildGuard {
  uint8_t consecutiveFails = 0;  // attempts that did not end in a healthy AP, since the last healthy tick
  bool attemptOpen = false;      // a rebuild was accepted by the driver and is not judged yet
  bool unrecoverable = false;    // the latch: no automatic rebuild from now on
  ApFailReason reason = ApFailReason::NONE;
};

// One attempt failed: the forced config was rejected, or its grace window ended with the AP still
// drifted. Returns true only on the tick that closes the latch, so the caller prints exactly one line.
inline bool apGuardFail(RebuildGuard& guard) {
  guard.attemptOpen = false;
  if (guard.unrecoverable) return false;
  if (guard.consecutiveFails < 0xFF) ++guard.consecutiveFails;
  if (guard.consecutiveFails < kApRebuildFailLimit) return false;
  guard.unrecoverable = true;
  guard.reason = ApFailReason::REBUILD_EXHAUSTED;
  return true;
}

// A rebuild was issued. `accepted` is the driver's answer to the forced configuration: a rejection
// fails at once, an accepted one stays open until the grace window says whether the AP came back.
inline bool apGuardIssued(RebuildGuard& guard, bool accepted) {
  if (guard.unrecoverable) return false;
  if (!accepted) return apGuardFail(guard);
  guard.attemptOpen = true;
  return false;
}

// The grace window that followed an open rebuild ended with the AP still drifted. Judged once: the
// open flag is cleared, so a Degraded state that persists while the backoff gate is shut is not
// counted again.
inline bool apGuardGraceExpired(RebuildGuard& guard) {
  if (!guard.attemptOpen) return false;
  return apGuardFail(guard);
}

// The driver reports a healthy AP: the run of consecutive failures ends here.
inline void apGuardHealthy(RebuildGuard& guard) {
  guard.attemptOpen = false;
  guard.consecutiveFails = 0;
}

// ---- line format ----------------------------------------------------------------------------------
// Field order is pinned by the host test: a capture parser depends on it. A drift word list is
// built from the bits so one line says which fields disagreed, in bit order.
inline size_t formatDrift(char* out, size_t cap, uint8_t drift) {
  if (!out || !cap) return 0;
  if (drift == DriftNone) {
    if (cap < 5) return 0;
    memcpy(out, "NONE", 5);
    return 4;
  }
  static const struct {
    uint8_t bit;
    const char* word;
  } words[] = {{DriftMode, "MODE"}, {DriftCfg, "CFG"}, {DriftTxPower, "TXPOWER"},
               {DriftNetif, "NETIF"}, {DriftStopped, "STOPPED"}};
  size_t used = 0;
  for (size_t i = 0; i < sizeof words / sizeof words[0]; ++i) {
    if (!(drift & words[i].bit)) continue;
    const size_t n = strlen(words[i].word);
    const size_t sep = used ? 1 : 0;
    if (used + sep + n >= cap) return 0;
    if (sep) out[used++] = '|';
    memcpy(out + used, words[i].word, n);
    used += n;
  }
  out[used] = 0;
  return used;
}

inline size_t formatHealLine(char* out, size_t cap, uint32_t nowMs, const HealDecision& decision,
                             bool ok) {
  if (!out || !cap) return 0;
  char drift[64];
  if (!formatDrift(drift, sizeof drift, decision.drift)) return 0;
  const int n = snprintf(out, cap, "[APHEAL] t=%lus drift=%s state=%s action=%s ok=%u pending=%u",
                         (unsigned long)(nowMs / 1000u), drift, apStateToken(decision.state),
                         apActionToken(decision.action), unsigned(ok ? 1 : 0),
                         unsigned(decision.pendingRebuild ? 1 : 0));
  return (n < 0 || size_t(n) >= cap) ? 0 : size_t(n);
}

}  // namespace mibotap
