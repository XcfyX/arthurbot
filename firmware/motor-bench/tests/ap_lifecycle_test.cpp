// AP batch 2 (2026-12-02, Gemini AP adjudication round 3) host coverage.
//
// The device side of this batch is WifiRemote.h (driver reads, softAP rebuild, Serial). Everything
// that decides *whether* to act lives in motor_bench/ApLifecycleLogic.h and is exercised here on
// the host: drift against an explicit expectation (one bit per field, unreadable == drifted),
// the 5 s ready grace, the TXPOWER-only and NETIF-only in-place paths, the MODE/CFG/STOPPED/
// DEGRADED escalation, the 3 s/6 s/15 s/60 s ladder, the client-attached deferral and the
// [APHEAL] line format.
//
// No board, no radio, no NVS: the 2 s tick and the actual softAPdisconnect()+set_config() have to
// run on the device and are NOT_RUN by this suite.
//
// A failure here is a defect report against the production header, not a reason to edit the test.

#include "../motor_bench/ApLifecycleLogic.h"

#include <assert.h>
#include <stdio.h>
#include <string.h>

using namespace mibotap;

// A healthy AP as the driver reports it: APSTA mode, channel 1 stored, 19.75 dBm, netif up,
// 192.168.4.1, DHCP server STARTED.
// Snapshot::ip is a uint8_t in ApObservability.h (batch 1 declares it uint8_t while the reader
// stores uint32_t(softAPIP())), so only the low byte survives: 192.168.4.1 reads as 192. That does
// not change the drift test (0 vs non-zero is what the check needs) but is noted in the result file.
static Snapshot healthy() {
  Snapshot snap{};
  snap.mode = 3;
  snap.rfCh = 1;
  snap.cfgCh = 1;
  snap.txpQuarter = 79;
  snap.ps = 0;
  snap.sta = 0;
  snap.netifUp = true;
  snap.ip = 192u;
  snap.dhcps = 1;
  snap.lfb = 100000u;
  return snap;
}

static void driftFields() {
  const Snapshot base = healthy();
  const Expectation expect;  // any channel, "txp readable and positive", netif/ip/dhcps required
  assert(apCheckDrift(base, expect) == DriftNone);
  assert(!apHasDrift(DriftNone));
  assert(apHasDrift(DriftMode));

  // MODE: the AP bit missing from a readable mode is both "wrong mode" and "the AP is gone".
  Snapshot staOnly = base;
  staOnly.mode = 1;
  assert(apCheckDrift(staOnly, expect) == (DriftMode | DriftStopped));
  // An unreadable mode is drift, but not STOPPED: nothing is known, so no destructive claim.
  Snapshot modeUnknown = base;
  modeUnknown.mode = 0xFF;
  assert(apCheckDrift(modeUnknown, expect) == DriftMode);
  // APSTA keeps the AP bit.
  Snapshot apOnly = base;
  apOnly.mode = 2;
  assert(apCheckDrift(apOnly, expect) == DriftNone);

  // CFG: unreadable or invalid channel, plus an exact expectation when one is set.
  Snapshot cfgUnknown = base;
  cfgUnknown.cfgCh = 0xFF;
  assert(apCheckDrift(cfgUnknown, expect) == DriftCfg);
  Snapshot cfgZero = base;
  cfgZero.cfgCh = 0;
  assert(apCheckDrift(cfgZero, expect) == DriftCfg);
  Snapshot cfgOnSix = base;
  cfgOnSix.cfgCh = 6;
  cfgOnSix.rfCh = 6;
  assert(apCheckDrift(cfgOnSix, expect) == DriftNone);  // any channel: APSTA follows the uplink
  Expectation expectCh1 = expect;
  expectCh1.cfgCh = 1;
  assert(apCheckDrift(base, expectCh1) == DriftNone);
  assert(apCheckDrift(cfgOnSix, expectCh1) == DriftCfg);

  // TXPOWER: the API returns 0 both for "0 dBm" and for a failed query; only "no usable power"
  // is acted on, and an exact expectation is honoured when the caller pins one.
  Snapshot txpZero = base;
  txpZero.txpQuarter = 0;
  assert(apCheckDrift(txpZero, expect) == DriftTxPower);
  Snapshot txpLow = base;
  txpLow.txpQuarter = 1;
  assert(apCheckDrift(txpLow, expect) == DriftNone);
  Expectation expectTxp = expect;
  expectTxp.txpQuarter = 78;
  assert(apCheckDrift(base, expectTxp) == DriftTxPower);  // 79 != 78
  assert(apCheckDrift(txpLow, expectTxp) == DriftTxPower);  // 1 != 78
  Snapshot txpExact = base;
  txpExact.txpQuarter = 78;
  assert(apCheckDrift(txpExact, expectTxp) == DriftNone);

  // NETIF: interface down, no address, DHCP server not STARTED, DHCP status unreadable.
  Snapshot netifDown = base;
  netifDown.netifUp = false;
  assert(apCheckDrift(netifDown, expect) == DriftNetif);
  Snapshot noIp = base;
  noIp.ip = 0;
  assert(apCheckDrift(noIp, expect) == DriftNetif);
  Snapshot dhcpsInit = base;
  dhcpsInit.dhcps = 0;
  assert(apCheckDrift(dhcpsInit, expect) == DriftNetif);
  Snapshot dhcpsUnknown = base;
  dhcpsUnknown.dhcps = 0xFF;
  assert(apCheckDrift(dhcpsUnknown, expect) == DriftNetif);
  // A caller that only cares about the address can switch the other requirements off.
  Expectation ipOnly = expect;
  ipOnly.requireNetifUp = false;
  ipOnly.requireDhcpStarted = false;
  assert(apCheckDrift(netifDown, ipOnly) == DriftNone);
  assert(apCheckDrift(noIp, ipOnly) == DriftNetif);

  // STOPPED: mode still claims AP, but the stack is fully torn down (DHCP STOPPED, no address,
  // interface down). That is the AP_STOP-without-mode-change case from the 2026-12-01 capture.
  Snapshot torn = base;
  torn.netifUp = false;
  torn.ip = 0;
  torn.dhcps = kDhcpStopped;
  assert(apCheckDrift(torn, expect) == (DriftNetif | DriftStopped));
  // Nothing here: DHCP STOPPED but the interface still has an address is misconfigured, not gone.
  Snapshot leaseOnly = base;
  leaseOnly.dhcps = kDhcpStopped;
  assert(apCheckDrift(leaseOnly, expect) == DriftNetif);

  // Every bit at once is the sum of the parts - drift is a mask, not a priority.
  Snapshot everything = torn;
  everything.mode = 1;
  everything.cfgCh = 0xFF;
  everything.txpQuarter = 0;
  assert(apCheckDrift(everything, expect) ==
         (DriftMode | DriftCfg | DriftTxPower | DriftNetif | DriftStopped));
}

static void driftFormat() {
  char word[64]{};
  assert(formatDrift(word, sizeof word, DriftNone) == 4 && !strcmp(word, "NONE"));
  assert(formatDrift(word, sizeof word, DriftMode) == 4 && !strcmp(word, "MODE"));
  assert(formatDrift(word, sizeof word, DriftMode | DriftNetif) == 10 && !strcmp(word, "MODE|NETIF"));
  assert(formatDrift(word, sizeof word, DriftMode | DriftCfg | DriftTxPower | DriftNetif | DriftStopped) ==
             30);
  assert(!strcmp(word, "MODE|CFG|TXPOWER|NETIF|STOPPED"));
  // Bit order, not argument order: CFG is always before STOPPED.
  assert(formatDrift(word, sizeof word, DriftStopped | DriftCfg) == 11 && !strcmp(word, "CFG|STOPPED"));
  // Too small a buffer is a format bug: no truncated word list.
  char tiny[4]{};
  assert(formatDrift(tiny, sizeof tiny, DriftNone) == 0);
  assert(formatDrift(tiny, sizeof tiny, DriftMode) == 0);
  assert(formatDrift(tiny, sizeof tiny, DriftMode | DriftCfg) == 0);

  assert(!strcmp(apStateToken(ApState::Starting), "STARTING"));
  assert(!strcmp(apStateToken(ApState::Running), "RUNNING"));
  assert(!strcmp(apStateToken(ApState::Recovering), "RECOVERING"));
  assert(!strcmp(apStateToken(ApState::Degraded), "DEGRADED"));
  assert(!strcmp(apStateToken(ApState::Stopped), "STOPPED"));
  assert(!strcmp(apActionToken(ApAction::None), "NONE"));
  assert(!strcmp(apActionToken(ApAction::FixTxPower), "TXP"));
  assert(!strcmp(apActionToken(ApAction::FixNetif), "NETIF"));
  assert(!strcmp(apActionToken(ApAction::Rebuild), "REBUILD"));

  char line[128]{};
  HealDecision decision;
  decision.drift = DriftMode | DriftNetif;
  decision.state = ApState::Recovering;
  decision.action = ApAction::Rebuild;
  decision.pendingRebuild = false;
  assert(formatHealLine(line, sizeof line, 12500u, decision, true) == strlen(line));
  assert(!strcmp(line, "[APHEAL] t=12s drift=MODE|NETIF state=RECOVERING action=REBUILD ok=1 pending=0"));
  char small[32]{};
  assert(formatHealLine(small, sizeof small, 12500u, decision, true) == 0);
}

static void backoffLadder() {
  assert(apBackoffMs(0) == 3000u);
  assert(apBackoffMs(1) == 3000u);
  assert(apBackoffMs(2) == 6000u);
  assert(apBackoffMs(3) == 15000u);
  assert(apBackoffMs(4) == 60000u);
  assert(apBackoffMs(9) == 60000u);
  assert(apBackoffMs(255) == 60000u);
  // The tick and the granularity have to be compatible: a 2 s tick cannot honour a probe that
  // is faster than the tick, and the grace must be longer than one tick.
  assert(kHealTickMs >= 1000u && kReadyGraceMs >= 2u * kHealTickMs);
  assert(kNetifFixThrottleMs >= kHealTickMs);
}

static void bootGraceAndLadder() {
  // Boot: softAP() was just called, the driver has not published the AP yet. Nothing to do for
  // 5 s, then it is a failure, not "still starting".
  HealMachine machine;
  apEnterState(machine, ApState::Starting, 1000u);
  HealInputs in;
  in.drift = DriftMode | DriftNetif | DriftStopped;  // mode readable, AP bit absent, netif down

  in.nowMs = 1000u;
  HealDecision d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Starting && !d.pendingRebuild);
  in.nowMs = 5999u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Starting);

  // 5 s expired: DEGRADED on the same tick, and the first rebuild is allowed immediately (the
  // gate starts at 0).
  in.nowMs = 6000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && d.state == ApState::Recovering);
  assert(machine.rebuildAttempts == 1u);
  assert(machine.nextRebuildAtMs == 6000u + 3000u);
  assert(d.drift == (DriftMode | DriftNetif | DriftStopped));

  // Still not healthy after another 5 s: second rebuild, the ladder moves to 6 s.
  in.nowMs = 10999u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Recovering);
  in.nowMs = 11000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && d.state == ApState::Recovering);
  assert(machine.rebuildAttempts == 2u);
  assert(machine.nextRebuildAtMs == 11000u + 6000u);

  // At 16 s the grace is over but the 6 s gate is not yet open: the rebuild is wanted, waits.
  // The state is STOPPED rather than DEGRADED because the snapshot says the interface is gone.
  in.nowMs = 16000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Stopped && d.pendingRebuild);
  in.nowMs = 16999u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.pendingRebuild);
  in.nowMs = 17000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && machine.rebuildAttempts == 3u);
  assert(machine.nextRebuildAtMs == 17000u + 15000u);

  // 15 s step.
  in.nowMs = 22000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Stopped && d.pendingRebuild);
  in.nowMs = 31999u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None);
  in.nowMs = 32000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && machine.rebuildAttempts == 4u);
  assert(machine.nextRebuildAtMs == 32000u + 60000u);

  // 60 s step, and it stays at 60 s.
  in.nowMs = 37000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.pendingRebuild);
  in.nowMs = 91999u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None);
  in.nowMs = 92000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && machine.rebuildAttempts == 5u);
  assert(machine.nextRebuildAtMs == 92000u + 60000u);
  in.nowMs = 152000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && machine.rebuildAttempts == 6u);

  // A healthy snapshot stops the escalation immediately but keeps the ladder: the AP has to stay
  // healthy for a full minute before the backoff starts over, or one lucky snapshot after every
  // rebuild would pin the machine at the 3 s entry forever.
  in.nowMs = 153000u;
  in.drift = DriftNone;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Running);
  assert(machine.rebuildAttempts == 6u && machine.healthySinceMs == 153000u);
  in.nowMs = 212999u;
  d = apHealStep(machine, in);
  assert(d.state == ApState::Running && machine.rebuildAttempts == 6u);
  in.nowMs = 213000u;  // 60 s of continuous health: the ladder starts over
  d = apHealStep(machine, in);
  assert(d.state == ApState::Running && machine.rebuildAttempts == 0u);
  in.drift = DriftMode;
  in.nowMs = 213001u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && machine.nextRebuildAtMs == 213001u + 3000u);

  // A single healthy tick between two failures does not clear the ladder.
  in.drift = DriftNone;
  in.nowMs = 213500u;
  d = apHealStep(machine, in);
  assert(d.state == ApState::Running && machine.rebuildAttempts == 1u);
  in.drift = DriftMode;
  in.nowMs = 213501u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.pendingRebuild);  // 216001 gate still shut
  assert(machine.healthySinceMs == 213500u);  // clock restarted by the drift tick
}

static void netifPath() {
  // NETIF-only while the radio is known good: one in-place resume, no rebuild.
  HealMachine machine;
  apEnterState(machine, ApState::Running, 10000u);
  HealInputs in;
  in.drift = DriftNetif;
  in.nowMs = 10000u;
  HealDecision d = apHealStep(machine, in);
  assert(d.action == ApAction::FixNetif && d.state == ApState::Recovering);
  assert(machine.netifFixAtMs == 15000u);
  // Inside the grace nothing is repeated, even though the throttle would also hold.
  in.nowMs = 12000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Recovering);
  // The repair did not land within 5 s: escalate to a rebuild (that is the grace contract).
  in.nowMs = 15000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && d.state == ApState::Recovering);

  // A flapping netif that clears in between: the 5 s throttle is what stops a fix per tick.
  apEnterState(machine, ApState::Running, 20000u);
  machine.netifFixAtMs = 0;
  in.nowMs = 20000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::FixNetif);
  assert(machine.netifFixAtMs == 25000u);
  in.drift = DriftNone;
  in.nowMs = 20200u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Running);
  in.drift = DriftNetif;
  in.nowMs = 20400u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Running);  // throttled
  in.nowMs = 24999u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None);
  in.nowMs = 25000u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::FixNetif);

  // NETIF-only while NOT running is not in-place repairable: it waits out the grace, then rebuilds.
  HealMachine degraded;
  apEnterState(degraded, ApState::Degraded, 30000u);
  machine = degraded;
  in.nowMs = 30001u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild);
}

static void txPowerPath() {
  // TXPOWER alone is re-asserted every tick and never escalates: it is cheap and non-destructive,
  // and a wrong power level is not a reason to tear the interface down.
  HealMachine machine;
  apEnterState(machine, ApState::Running, 10000u);
  HealInputs in;
  in.drift = DriftTxPower;
  for (uint32_t t = 10000u; t <= 10000u + 10u * kHealTickMs; t += kHealTickMs) {
    in.nowMs = t;
    HealDecision d = apHealStep(machine, in);
    assert(d.action == ApAction::FixTxPower);
    assert(d.state == ApState::Running);
    assert(!d.pendingRebuild && machine.rebuildAttempts == 0u);
  }
  // Right after boot it must not degrade the machine either - the state simply keeps waiting.
  HealMachine boot;
  apEnterState(boot, ApState::Starting, 0u);
  in.nowMs = 10000u;
  HealDecision d = apHealStep(boot, in);
  assert(d.action == ApAction::FixTxPower && d.state == ApState::Starting);
  in.nowMs = 10001u;
  in.drift = DriftNone;
  d = apHealStep(boot, in);
  assert(d.state == ApState::Running);
}

static void clientDeferral() {
  // A station is attached: a rebuild would drop it, so it waits. MODE drift is still a rebuild,
  // it just cannot happen yet.
  HealMachine machine;
  apEnterState(machine, ApState::Running, 10000u);
  HealInputs in;
  in.drift = DriftMode | DriftNetif;
  in.apClient = true;
  in.nowMs = 10000u;
  HealDecision d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.pendingRebuild && machine.pendingRebuild);
  assert(machine.state == ApState::Running);
  assert(machine.rebuildAttempts == 0u);  // nothing was attempted, so nothing was spent
  for (uint32_t t = 12000u; t <= 30000u; t += kHealTickMs) {
    in.nowMs = t;
    d = apHealStep(machine, in);
    assert(d.action == ApAction::None && d.pendingRebuild);
  }
  // Client leaves: the pending rebuild fires on the next tick, at the 3 s entry of the ladder.
  in.apClient = false;
  in.nowMs = 30002u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && !d.pendingRebuild);
  assert(machine.rebuildAttempts == 1u && machine.nextRebuildAtMs == 30002u + 3000u);

  // STOPPED is the exception: the interface is gone, there is nothing left to protect.
  HealMachine stopped;
  apEnterState(stopped, ApState::Running, 50000u);
  in.drift = DriftStopped | DriftMode;
  in.apClient = true;
  in.nowMs = 50000u;
  d = apHealStep(stopped, in);
  assert(d.action == ApAction::Rebuild && d.state == ApState::Recovering);
  assert(!d.pendingRebuild);

  // A pending rebuild does not survive a healthy tick in a way that would fire later by surprise.
  HealMachine healed;
  apEnterState(healed, ApState::Running, 60000u);
  in.drift = DriftMode;
  in.apClient = true;
  in.nowMs = 60000u;
  d = apHealStep(healed, in);
  assert(d.pendingRebuild);
  in.drift = DriftNone;
  in.nowMs = 60200u;
  d = apHealStep(healed, in);
  assert(!d.pendingRebuild && healed.state == ApState::Running && healed.rebuildAttempts == 0u);
}

// AP batch 4: the startup config check. Limits are IDF's: SSID 1-32 bytes, WPA2 password 8-63
// bytes, 0 = open AP. The caller passes String::length() so an embedded NUL is measured.
static void configValidation() {
  const char* ssid = "mibot9";
  char ssid32[33];
  for (int i = 0; i < 32; ++i) ssid32[i] = 's';
  ssid32[32] = 0;
  char pwd63[64];
  for (int i = 0; i < 63; ++i) pwd63[i] = 'p';
  pwd63[63] = 0;

  assert(apConfigValid(ssid, 6, "12345678", 8));
  assert(apConfigValid(ssid, 1, pwd63, 63));
  assert(apConfigValid(ssid32, 32, "12345678", 8));
  assert(apConfigValid(ssid, 6, "x", 0));       // 0 bytes: open AP, legal for IDF
  assert(apConfigValid(ssid, 6, nullptr, 0));   // no password pointer at all

  assert(!apConfigValid(nullptr, 6, "12345678", 8));
  assert(!apConfigValid(ssid, 0, "12345678", 8));    // empty SSID
  assert(!apConfigValid(ssid32, 33, "12345678", 8));  // one byte past the SSID limit
  assert(!apConfigValid(ssid, 1, "1234567", 7));      // one byte short of WPA2
  assert(!apConfigValid(ssid, 1, pwd63, 64));          // one byte past the password limit
  assert(!apConfigValid(ssid, 1, nullptr, 8));         // length without a buffer

  assert(!strcmp(apFailReasonToken(ApFailReason::NONE), "none"));
  assert(!strcmp(apFailReasonToken(ApFailReason::BAD_CONFIG), "bad_config"));
  assert(!strcmp(apFailReasonToken(ApFailReason::REBUILD_EXHAUSTED), "rebuild_exhausted"));
  assert(kApRebuildFailLimit == 3u);
}

// AP batch 4: three failed rebuilds in a row close the latch; a healthy tick ends the run and an
// open attempt is judged exactly once.
static void rebuildExhaustion() {
  RebuildGuard guard;
  assert(!guard.unrecoverable && guard.consecutiveFails == 0 && guard.reason == ApFailReason::NONE);
  assert(!apGuardIssued(guard, false));
  assert(guard.consecutiveFails == 1 && !guard.unrecoverable);
  assert(!apGuardIssued(guard, false));
  assert(guard.consecutiveFails == 2 && !guard.unrecoverable);
  assert(apGuardIssued(guard, false));  // the third: this is the tick that closes the latch
  assert(guard.unrecoverable && guard.reason == ApFailReason::REBUILD_EXHAUSTED);
  assert(guard.consecutiveFails == kApRebuildFailLimit);
  // Latched: nothing is issued or counted any more.
  assert(!apGuardIssued(guard, false));
  assert(!apGuardIssued(guard, true));
  assert(guard.consecutiveFails == kApRebuildFailLimit && !guard.attemptOpen);

  // An accepted rebuild that never comes back is one failure, judged when its grace expires.
  RebuildGuard slow;
  assert(!apGuardIssued(slow, true));
  assert(slow.attemptOpen && slow.consecutiveFails == 0);
  assert(!apGuardGraceExpired(slow));  // closes the attempt, below the limit
  assert(!slow.attemptOpen && slow.consecutiveFails == 1);
  assert(!apGuardGraceExpired(slow));  // no open attempt: never counted twice
  assert(slow.consecutiveFails == 1);

  // Accepted, expired, accepted, expired, accepted, expired: latched on the third timeout.
  RebuildGuard timeout;
  for (uint8_t i = 0; i < kApRebuildFailLimit; ++i) {
    assert(!apGuardIssued(timeout, true));
    assert(timeout.attemptOpen);
    assert(apGuardGraceExpired(timeout) == (uint8_t(i + 1) == kApRebuildFailLimit));
  }
  assert(timeout.unrecoverable && timeout.reason == ApFailReason::REBUILD_EXHAUSTED);

  // A healthy tick ends the run: a rejected rebuild, then a healthy AP, then a rejected rebuild is
  // one failure, not two.
  RebuildGuard flappy;
  assert(!apGuardIssued(flappy, false));
  assert(flappy.consecutiveFails == 1);
  apGuardHealthy(flappy);
  assert(flappy.consecutiveFails == 0 && !flappy.unrecoverable && !flappy.attemptOpen);
  assert(!apGuardIssued(flappy, false));
  assert(flappy.consecutiveFails == 1);
  // An accepted rebuild followed by healthy evidence is a success, not a failure.
  assert(!apGuardIssued(flappy, true));
  assert(flappy.attemptOpen);
  apGuardHealthy(flappy);
  assert(!flappy.attemptOpen && flappy.consecutiveFails == 0);
}

static void millisWrap() {
  // millis() wraps after 49 days. Every gate in the header is a signed difference, so a rebuild
  // scheduled just before the wrap opens exactly at that instant (not a tick early, and not only
  // after the counter has wrapped back around).
  HealMachine machine;
  apEnterState(machine, ApState::Degraded, 0xFFFFFF00u);
  machine.nextRebuildAtMs = 0xFFFFFFF0u;  // gate instant just before the wrap
  HealInputs in;
  in.drift = DriftMode;
  in.nowMs = 0xFFFFFFEFu;
  HealDecision d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.pendingRebuild);
  in.nowMs = 0xFFFFFFF0u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild);
  // 3 s later the instant has wrapped past zero. The 5 s grace still covers that tick, so move to
  // its end: the wrapped gate is open, and a tick one millisecond before the grace boundary is not.
  assert(machine.nextRebuildAtMs == 0x00000BA8u);
  in.nowMs = 0x00000BA7u;
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Recovering);
  in.nowMs = 0x00001377u;  // 0xFFFFFFF0 + 5000 - 1, wrapped
  d = apHealStep(machine, in);
  assert(d.action == ApAction::None && d.state == ApState::Recovering);
  in.nowMs = 0x00001378u;  // grace over; the wrapped 0xBA8 gate is long open
  d = apHealStep(machine, in);
  assert(d.action == ApAction::Rebuild && machine.rebuildAttempts == 2u);
  assert(machine.nextRebuildAtMs == 0x00001378u + 6000u);
}

int main() {
  driftFields();
  driftFormat();
  backoffLadder();
  bootGraceAndLadder();
  netifPath();
  txPowerPath();
  clientDeferral();
  millisWrap();
  configValidation();
  rebuildExhaustion();
  puts("AP batch 2/4 lifecycle: drift bits (mode/cfg/txp/netif/stopped), 5 s ready grace, "
       "TXP-only and NETIF-only in-place paths with 5 s throttle, MODE/CFG/STOPPED/DEGRADED rebuild, "
       "3/6/15/60 s ladder, client-attached deferral, millis wrap, [APHEAL] format, startup config "
       "bounds (SSID 1-32, password 0/8-63), three-failure exhaustion latch with healthy reset PASS; "
       "2 s tick and real rebuild on device NOT_RUN");
}
