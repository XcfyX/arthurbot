// AP batch 3 (2026-12-02, Gemini AP adjudication round 3) host coverage.
//
// The device side of this batch is WifiRemote.h (driver reads, scanNetworks, Serial). Everything that
// decides *whether* a hunt site may take the radio lives in motor_bench/StaHuntGate.h and is
// exercised here on the host: the four false terms of canRunStaHunt (OTA owns the radio, the AP is
// not running, a station is attached, the 5 s quiet window is not full), the "no empty-AP window
// seen yet" case, the millis wrap, and the deferred PC switch (arm, wait, switch, expire - expiry
// beats an open gate).
//
// No board, no radio: the WiFi calls behind these inputs and the actual profile switch have to run
// on the device and are NOT_RUN by this suite.
//
// A failure here is a defect report against the production header, not a reason to edit the test.

#include "../motor_bench/StaHuntGate.h"

#include <assert.h>
#include <stdio.h>
#include <string.h>

using namespace mibotap;

// Everything the gate asks for, satisfied: no OTA, AP up, empty, quiet for exactly the full window.
static HuntGateInputs open(uint32_t now) {
  HuntGateInputs in;
  in.nowMs = now;
  in.otaActive = false;
  in.apRunning = true;
  in.apStations = 0;
  in.apEmptyAtMs = now - kApQuietBeforeHuntMs;
  in.apUnrecoverable = false;
  return in;
}

static void gateOpen() {
  // Exactly the window is enough; one millisecond short is not. The boot hunt depends on that edge:
  // the window has to have finished before the first scan, not merely started.
  assert(canRunStaHunt(open(10000u)));
  HuntGateInputs in = open(10000u);
  in.apEmptyAtMs = 10000u - (kApQuietBeforeHuntMs - 1u);  // 4999 ms of quiet
  assert(!canRunStaHunt(in));
  in.apEmptyAtMs = 10000u - kApQuietBeforeHuntMs;  // 5000 ms, the exact boundary
  assert(canRunStaHunt(in));
}

static void gateFourFalseTerms() {
  // 1. An OTA owns the radio: nothing may pull it off the OTA channel, however quiet the AP is.
  HuntGateInputs in = open(20000u);
  in.otaActive = true;
  assert(!canRunStaHunt(in));

  // 2. The AP is not running (driver answer, not a latch). A hunt now would only look for a network
  //    while the rescue path is missing; the repair is what has to happen first.
  in = open(20000u);
  in.apRunning = false;
  assert(!canRunStaHunt(in));

  // 3. A station is attached: the scan takes the radio off the AP channel and drops it.
  in = open(20000u);
  in.apStations = 1;
  assert(!canRunStaHunt(in));
  in.apStations = 3;  // the count is only used as zero / not zero
  assert(!canRunStaHunt(in));

  // 4. The AP is empty but has not been empty long enough.
  in = open(20000u);
  in.apEmptyAtMs = 19999u;
  assert(!canRunStaHunt(in));

  // Each term refuses on its own; all four at once is still a refusal.
  in = open(20000u);
  in.otaActive = true;
  in.apRunning = false;
  in.apStations = 2;
  in.apEmptyAtMs = 20000u;
  assert(!canRunStaHunt(in));

  // A negative station count is not "empty" either: only exactly zero opens the gate.
  in = open(20000u);
  in.apStations = -1;
  assert(!canRunStaHunt(in));

  // 0 is the "no empty-AP window observed yet" sentinel, not "quiet since boot": a device that has
  // never seen the AP empty must not scan at t=5000 merely because that much time passed.
  in = open(5001u);
  in.apEmptyAtMs = 0;
  assert(!canRunStaHunt(in));
  // A clock that legitimately reads 0 after a wrap and a now inside the window is still the sentinel.
  in = open(0u);
  in.apEmptyAtMs = 0;
  assert(!canRunStaHunt(in));
}

static void gateMillisWrap() {
  // millis() wraps after 49 days. The window is taken as a uint32_t difference, so a quiet clock that
  // started just before the wrap opens exactly when 5 s of real time have passed.
  HuntGateInputs in = open(0xFFFFFFF0u);
  assert(canRunStaHunt(in));
  in = open(0x00001377u);  // 0xFFFFFFF0 + 4999, wrapped
  in.apEmptyAtMs = 0xFFFFFFF0u;
  assert(!canRunStaHunt(in));
  in.nowMs = 0x00001378u;  // exactly 5000 ms later
  assert(canRunStaHunt(in));
}

// The deferred PC switch is a request with a deadline, not a flag.
static void pendingSwitchArm() {
  PendingSwitch pending;
  assert(!pending.armed);
  assert(pendingSwitchStep(pending, open(30000u)) == SwitchStep::None);

  armPendingSwitch(pending, 30000u);
  assert(pending.armed);
  assert(pending.atMs == 30000u);
  assert(pending.expiryMs == 30000u + kPendingSwitchMs);

  // Re-arming restarts the deadline rather than keeping the older one.
  armPendingSwitch(pending, 31000u);
  assert(pending.atMs == 31000u && pending.expiryMs == 31000u + kPendingSwitchMs);
}

static void pendingSwitchStep() {
  PendingSwitch pending;
  armPendingSwitch(pending, 40000u);

  // Gate shut: a station is on the AP. The request waits, it is not dropped.
  HuntGateInputs in = open(40001u);
  in.apStations = 1;
  assert(pendingSwitchStep(pending, in) == SwitchStep::None);
  in = open(40002u);
  in.otaActive = true;
  assert(pendingSwitchStep(pending, in) == SwitchStep::None);
  in = open(40003u);
  in.apRunning = false;
  assert(pendingSwitchStep(pending, in) == SwitchStep::None);
  // Still armed through every refused pass: refused != consumed.
  assert(pending.armed && pending.expiryMs == 40000u + kPendingSwitchMs);

  // 5 s later the AP is empty and quiet: the switch happens on that pass.
  in = open(40000u + 10000u);
  assert(pendingSwitchStep(pending, in) == SwitchStep::SwitchNow);

  // The deadline is exclusive in the other direction: one millisecond before it the gate still
  // decides, at the deadline instant the discovery is expired.
  in = open(40000u + kPendingSwitchMs - 1u);
  assert(pendingSwitchStep(pending, in) == SwitchStep::SwitchNow);
  in = open(40000u + kPendingSwitchMs);
  assert(pendingSwitchStep(pending, in) == SwitchStep::Expired);

  // Expiry beats an open gate: a discovery that is older than 30 s must not switch the car just
  // because the AP finally went quiet.
  in = open(40000u + kPendingSwitchMs + 1u);
  assert(canRunStaHunt(in));
  assert(pendingSwitchStep(pending, in) == SwitchStep::Expired);
}

// AP batch 4: the exhaustion latch is a permission, not a bypass of the radio owner.
static void rescueLatchOpensGate() {
  HuntGateInputs in;
  in.nowMs = 5000u;
  in.apRunning = false;      // the ladder gave up: the AP is not coming back
  in.apStations = 3;         // no AP at all, so this count is meaningless here
  in.apEmptyAtMs = 0;        // no quiet window will ever be observed
  in.apUnrecoverable = true;
  assert(canRunStaHunt(in));
  // An OTA owns the radio: the latch cannot override that.
  in.otaActive = true;
  assert(!canRunStaHunt(in));
  // Clearing the latch restores every AP term unchanged: the permission is only the latch bit.
  in.otaActive = false;
  in.apUnrecoverable = false;
  assert(!canRunStaHunt(in));
  in.apRunning = true;
  in.apStations = 0;
  in.apEmptyAtMs = 0;
  assert(!canRunStaHunt(in));  // still the "no window yet" sentinel
}

// AP batch 4: only WIFI_SCAN_FAILED may start the background scan.
static void scanGate() {
  assert(scanMayIssue(kScanFailed));    // -2: no results are held
  assert(!scanMayIssue(kScanRunning));  // -1: a scan is already running
  assert(!scanMayIssue(0));             // >= 0: a completed result set is still in place
  assert(!scanMayIssue(3));
}

static void bleReconnectQuietWindow() {
  // Drop to 0 BLE peers: protect 12 s so connectGatt is not starved by full-channel STA scans.
  HuntGateInputs in = open(50000u);
  in.bleConnections = 0;
  in.bleDisconnectedAtMs = 50000u;
  assert(!canRunStaHunt(in));
  in.nowMs = 50000u + kBleReconnectQuietMs - 1u;  // 11999 ms
  assert(!canRunStaHunt(in));
  in.nowMs = 50000u + kBleReconnectQuietMs;       // 12000 ms: window expired, hunt resumes
  assert(canRunStaHunt(in));

  // D041: an active BLE link never blocks STA hunt (Wi-Fi must remain able to recover).
  in = open(50000u);
  in.bleConnections = 1;
  in.bleDisconnectedAtMs = 50000u;
  assert(canRunStaHunt(in));

  // Wrap-around safety across 49-day millis() rollover.
  in = open(0x00001000u);
  in.bleConnections = 0;
  in.bleDisconnectedAtMs = 0xFFFFFFF0u;  // 0x1010 = 4112 ms elapsed < 12000 ms
  assert(!canRunStaHunt(in));
  in.nowMs = 0x00002EE0u;                // 0x2EF0 = 12016 ms elapsed >= 12000 ms
  assert(canRunStaHunt(in));
}

int main() {
  gateOpen();
  gateFourFalseTerms();
  gateMillisWrap();
  pendingSwitchArm();
  pendingSwitchStep();
  rescueLatchOpensGate();
  scanGate();
  bleReconnectQuietWindow();
  puts("AP batch 3/4 hunt gate: open at exactly the 5 s window (4999 refused, 5000 open), four "
       "independent false terms (OTA / AP not running / station attached / window not full), "
       "no-window sentinel, millis wrap, pending PC switch arm-wait-switch-expire (expiry beats an "
       "open gate), unrecoverable latch opens the gate but never over an OTA, scan issues only on "
       "WIFI_SCAN_FAILED (-2) PASS; WiFi calls and the real profile switch on device NOT_RUN");
}
