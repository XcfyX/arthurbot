// Gemini Round-2 batch 1: the CLEARSTOP decision chain, on the real Controller.
//
// 2026-12-01 field evidence: the App's Wi-Fi CLEARSTOP was answered ERR SESSION every time while
// STATUS on the same link was answered ok. The chain below is the firmware half of the fix; the
// App half (re-hello before the tap) is a later batch. Seven scenarios, all host-level:
//
//  1. no latch                    -> ok=true NO_LATCH, nothing written
//  2. session checks still apply  -> SESSION / RETIRED_SESSION, no exemption for CLEARSTOP
//  3. optional latch_seq          -> LATCH_MISMATCH, and the matching seq clears
//  4. firmware self-proof of rest -> NOT_STATIONARY, latch kept
//  5. durable record first        -> NVS_FAIL keeps the RAM latch; RAM drops only after the write
//  6. identity across reboot      -> seq/source/atMs restored; a pre-reboot seq still names it
//  7. a repeat ESTOP is a new latch -> seq moves, an older observation is refused
//
// Nothing here touches serial, flash or an ESP; it compiles Safety.h directly.
#include "../motor_bench/Safety.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

using namespace motorbench;

static int physicalLeft = 0, physicalRight = 0;
static bool output(int l, int r, int) { physicalLeft = l; physicalRight = r; return true; }
static bool yawOk() { return true; }

static Reply frame(Controller& c, const char* text, uint32_t now) {
  char line[256];
  strcpy(line, text);
  return c.execute(line, now);
}
static Reply wifiFrame(Controller& c, const char* text, uint32_t now) {
  char line[256];
  strcpy(line, text);
  return c.executeWifi(line, now);
}

// Durable record, with per-direction failure injection. `watched` lets the clear callback assert
// the ordering rule from inside the write: the RAM latch must still be set when latched=false is
// committed, which is the whole point of "NVS first, RAM second".
struct Store {
  bool latched = false;
  char reason[20] = "NONE";
  char source[13] = "NONE";
  uint32_t seq = 0, atMs = 0;
  int sets = 0, clears = 0;
  bool failSet = false, failClear = false;
  bool sawRamLatchedDuringClear = false;
};
static Store store;
static Controller* watched = nullptr;

static bool saveLatch(bool latched, const char* reason, uint32_t seq, const char* source, uint32_t atMs) {
  if (latched) {
    if (store.failSet) return false;
    store.latched = true;
    snprintf(store.reason, sizeof store.reason, "%s", (reason && *reason) ? reason : "NONE");
    snprintf(store.source, sizeof store.source, "%s", (source && *source) ? source : "NONE");
    store.seq = seq;
    store.atMs = atMs;
    ++store.sets;
    return true;
  }
  if (store.failClear) return false;
  if (watched) store.sawRamLatchedDuringClear = watched->stopLatched();
  store.latched = false;
  snprintf(store.reason, sizeof store.reason, "NONE");
  ++store.clears;
  return true;
}
static bool loadLatch(bool& latched, const char*& reason, uint32_t& seq, const char*& source, uint32_t& atMs) {
  if (!store.latched) return false;
  latched = true;
  reason = store.reason;
  seq = store.seq;
  source = store.source;
  atMs = store.atMs;
  return true;
}

// Measured-rest probe stand-in for the sketch's chassisStationary().
static bool chassisMoving = false;
static bool probe() { return !chassisMoving; }

// 1. Nothing latched is a success, not an error, and no durable write is attempted.
static void noLatchIsIdempotent() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(yawOk);
  c.stopLatchInterface(saveLatch, loadLatch);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  const int saves = store.sets + store.clears;
  Reply r = frame(c, "M1 7 1 2 CLEARSTOP", 20);
  assert(r.ok && !strcmp(r.reason, "NO_LATCH"));
  assert(store.sets + store.clears == saves);
  Reply r2 = frame(c, "M1 7 1 3 CLEARSTOP 5", 30);   // even a seq-named no-op
  assert(r2.ok && !strcmp(r2.reason, "NO_LATCH"));
  assert(!c.stopLatched());
}

// 2. The general session checks are not bypassed: CLEARSTOP is authenticated like every other owner
// action. This is the firmware side of the 2026-12-01 SESSION answer.
static void sessionChecksStillApply() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(yawOk);
  c.stopLatchInterface(saveLatch, loadLatch);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ARM", 20).ok);
  assert(frame(c, "M1 7 1 3 DRIVE 40 40 150", 30).ok);
  assert(frame(c, "M1 7 1 4 ESTOP", 40).ok && c.stopLatched());
  {
    char text[] = "M1 9 1 1 CLEARSTOP";        // a different session while the owner is live
    Reply r = frame(c, text, 50);
    // The general gate still runs first: a second session is not the owner, and CLEARSTOP is not
    // exempt from it. (In the 2026-12-01 log the link had no session at all, which is why the
    // firmware answered plain SESSION; both refusals keep the latch.)
    assert(!r.ok && !strcmp(r.reason, "OWNER_BUSY") && c.stopLatched());
  }
  {
    char text[] = "M1 7 1 4 CLEARSTOP";        // a replay of the owner's seq
    Reply r = frame(c, text, 60);
    assert(!r.ok && !strcmp(r.reason, "STALE") && c.stopLatched());
  }
  // 1500 ms of silence retires the owner's session; the retired id is still not a free pass.
  c.tick(1700);
  assert(c.session() == 0 && c.retiredSession(3, 7));
  {
    char text[] = "M1 7 1 5 CLEARSTOP";
    Reply r = frame(c, text, 1800);
    assert(!r.ok && !strcmp(r.reason, "RETIRED_SESSION") && c.stopLatched());
  }
  {
    char text[] = "M1 9 1 1 CLEARSTOP";        // a stranger with no owner at all
    Reply r = frame(c, text, 1850);
    assert(!r.ok && !strcmp(r.reason, "SESSION") && c.stopLatched());
  }
  assert(frame(c, "M1 10 1 1 HELLO", 1900).ok);
  Reply cleared = frame(c, "M1 10 1 2 CLEARSTOP", 2000);
  assert(cleared.ok && !strcmp(cleared.reason, "STOPCLEARED"));
  assert(!c.stopLatched());
}

// 3. An optional latch_seq names the latch the client observed; a different one is refused before
// anything is written.
static void latchSeqMustMatch() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(yawOk);
  c.stopLatchInterface(saveLatch, loadLatch);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ARM", 20).ok);
  assert(frame(c, "M1 7 1 3 DRIVE 40 40 150", 30).ok);
  assert(frame(c, "M1 7 1 4 ESTOP", 40).ok && c.stopLatched());
  assert(c.stopLatchSeq() == 1);
  const int clears = store.clears;
  Reply mismatch = frame(c, "M1 7 1 5 CLEARSTOP 2", 50);
  assert(!mismatch.ok && !strcmp(mismatch.reason, "LATCH_MISMATCH") && c.stopLatched());
  assert(store.clears == clears);              // no durable write for a refusal
  Reply match = frame(c, "M1 7 1 6 CLEARSTOP 1", 60);
  assert(match.ok && !strcmp(match.reason, "STOPCLEARED") && !c.stopLatched());
}

// 4. The client's word is not evidence: the firmware must certify rest, and a latched board does not
// resume motion after the clear.
static void firmwareCertifiesRest() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(yawOk);
  c.stopLatchInterface(saveLatch, loadLatch);
  c.stationarityInterface(probe);
  chassisMoving = false;
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  // A latched board is stopped by construction, so the probe is what distinguishes "at rest" from
  // "still coasting"; here it reports motion.
  assert(frame(c, "M1 7 1 2 ESTOP", 20).ok && !c.armed());
  chassisMoving = false;
  assert(c.stationary());
  chassisMoving = true;
  const int clearsBefore = store.clears;
  Reply moving = frame(c, "M1 7 1 3 CLEARSTOP", 30);
  assert(!moving.ok && !strcmp(moving.reason, "NOT_STATIONARY") && c.stopLatched());
  assert(store.clears == clearsBefore);
  chassisMoving = false;
  Reply still = frame(c, "M1 7 1 4 CLEARSTOP", 40);
  assert(still.ok && !strcmp(still.reason, "STOPCLEARED") && !c.stopLatched());
  // Clearing released the latch only: the arm gate stays where HELLO left it and the wheels do not
  // move until the operator drives again.
  assert(c.left() == 0 && c.right() == 0);
  Reply halted = frame(c, "M1 7 1 5 DRIVE 40 40 150", 50);
  assert(!halted.ok && !strcmp(halted.reason, "HALTED"));
}

// 5. Durable first: a failed clear leaves the RAM latch exactly as it was, and a working store is
// committed while the RAM latch is still set.
static void nvsFailureKeepsTheLatch() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(yawOk);
  c.stopLatchInterface(saveLatch, loadLatch);
  c.stationarityInterface(probe);
  chassisMoving = false;
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ESTOP", 20).ok && c.stopLatched());
  assert(store.latched);
  store.failClear = true;
  Reply failed = frame(c, "M1 7 1 3 CLEARSTOP", 30);
  assert(!failed.ok && !strcmp(failed.reason, "NVS_FAIL"));
  assert(c.stopLatched() && !strcmp(c.stopLatchReason(), "ESTOP"));
  assert(store.latched);                       // the durable copy still names the latch
  Reply blocked = frame(c, "M1 7 1 4 DRIVE 40 40 150", 40);
  assert(!blocked.ok && !strcmp(blocked.reason, "ESTOP_LATCHED"));
  // A reboot here must still find the latch, because nothing was dropped.
  Controller reboot(output, true, 80, 40, 250);
  reboot.yawInterface(yawOk);
  reboot.stopLatchInterface(saveLatch, loadLatch);
  assert(reboot.loadStopLatch() && reboot.stopLatched());
  store.failClear = false;
  watched = &c;
  Reply cleared = frame(c, "M1 7 1 5 CLEARSTOP", 50);
  assert(cleared.ok && !strcmp(cleared.reason, "STOPCLEARED"));
  assert(store.sawRamLatchedDuringClear);      // committed before the RAM latch was dropped
  assert(!c.stopLatched() && !store.latched);
}

// 6. Identity survives a reboot: the same latch can still be named, and the record says where it
// came from and when (boot-relative; STATUS pairs it with `boot`).
static void identitySurvivesReboot() {
  watched = nullptr;
  Controller w(output, true, 80, 40, 250);
  w.yawInterface(yawOk);
  w.stopLatchInterface(saveLatch, loadLatch);
  store = Store{};
  assert(wifiFrame(w, "W1 7 1 1 HELLO", 10).ok);
  assert(wifiFrame(w, "W1 7 1 2 ESTOP", 40).ok && w.stopLatched());
  assert(w.stopLatchSeq() == 1 && !strcmp(w.stopLatchSource(), "WIFI") && w.stopLatchAtMs() == 40);
  assert(store.seq == 1 && !strcmp(store.source, "WIFI") && store.atMs == 40);
  Controller r(output, true, 80, 40, 250);
  r.yawInterface(yawOk);
  r.stopLatchInterface(saveLatch, loadLatch);
  r.stationarityInterface(probe);
  chassisMoving = false;
  assert(r.loadStopLatch());
  assert(r.stopLatched() && r.stopLatchSeq() == 1 && !strcmp(r.stopLatchSource(), "WIFI") &&
         r.stopLatchAtMs() == 40);
  assert(frame(r, "M1 10 1 1 HELLO", 50).ok);
  Reply cleared = frame(r, "M1 10 1 2 CLEARSTOP 1", 60);
  assert(cleared.ok && !strcmp(cleared.reason, "STOPCLEARED") && !r.stopLatched());
}

// 7. A second ESTOP is a second latch event: the seq moves and an observation of the first one is
// refused, so a queued tap cannot clear a latch that arrived after the client looked.
static void repeatEstopMovesTheSeq() {
  watched = nullptr;
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(yawOk);
  c.stopLatchInterface(saveLatch, loadLatch);
  c.stationarityInterface(probe);
  chassisMoving = false;
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ESTOP", 20).ok);
  assert(c.stopLatchSeq() == 1 && c.stopLatchAtMs() == 20);
  assert(frame(c, "M1 7 1 3 ESTOP", 30).ok);
  assert(c.stopLatchSeq() == 2 && c.stopLatchAtMs() == 30);
  Reply staleTap = frame(c, "M1 7 1 4 CLEARSTOP 1", 40);
  assert(!staleTap.ok && !strcmp(staleTap.reason, "LATCH_MISMATCH") && c.stopLatched());
  Reply freshTap = frame(c, "M1 7 1 5 CLEARSTOP 2", 50);
  assert(freshTap.ok && !strcmp(freshTap.reason, "STOPCLEARED") && !c.stopLatched());
}

int main() {
  noLatchIsIdempotent();
  sessionChecksStillApply();
  latchSeqMustMatch();
  firmwareCertifiesRest();
  nvsFailureKeepsTheLatch();
  identitySurvivesReboot();
  repeatEstopMovesTheSeq();
  printf("stop_latch_clear PASS\n");
  return 0;
}
