// B4b-07: the emergency-stop latch survives a reboot and only CLEARSTOP releases it.
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <stdio.h>
#include "../motor_bench/Safety.h"
#include "../motor_bench/Config.h"
#include <assert.h>

using namespace motorbench;

static int physicalLeft = 0, physicalRight = 0;
static bool output(int l, int r, int) { physicalLeft = l; physicalRight = r; return true; }
static bool yawOk() { return true; }

struct FakeStore {
  bool latched = false;
  char reason[20] = "NONE";
  char source[13] = "NONE";
  uint32_t seq = 0, atMs = 0;
  int saves = 0;
  bool fail = false;
};
static FakeStore store;

static bool saveLatch(bool latched, const char* reason, uint32_t seq, const char* source, uint32_t atMs) {
  if (store.fail) return false;
  store.latched = latched;
  snprintf(store.reason, sizeof store.reason, "%s", (reason && *reason) ? reason : "NONE");
  snprintf(store.source, sizeof store.source, "%s", (source && *source) ? source : "NONE");
  store.seq = seq;
  store.atMs = atMs;
  ++store.saves;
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
static Reply frame(Controller& c, const char* text, uint32_t now) {
  char line[256]; strcpy(line, text); return c.execute(line, now);
}

int main() {
  {
    Controller c(output, true, 80, 40, 250);
    c.yawInterface(yawOk);
    c.stopLatchInterface(saveLatch, loadLatch);
    c.latchStop("GUARD_VETO");
    assert(c.stopLatched() && !strcmp(c.stopLatchReason(), "GUARD_VETO"));
    assert(store.saves == 1 && store.latched && !strcmp(store.reason, "GUARD_VETO"));
    // Identity travels with the record: a seq for the latch event, the attribution token and the
    // boot-relative time. A direct call has no tick yet, so its time is 0 rather than a guess.
    assert(c.stopLatchSeq() == 1 && !strcmp(c.stopLatchSource(), "FW") && c.stopLatchAtMs() == 0);
    assert(store.seq == 1 && !strcmp(store.source, "FW") && store.atMs == 0);
    Reply move = frame(c, "M1 1 1 1 MOVE 100 60 700", 10);
    assert(!move.ok && !strcmp(move.reason, "ESTOP_LATCHED") && !c.goalActive());
    // The latch is not cleared by HELLO, ARM, STOP or time.
    assert(frame(c, "M1 1 1 1 HELLO", 20).ok);
    Reply arm = frame(c, "M1 1 1 2 ARM", 30);
    assert(!arm.ok && !strcmp(arm.reason, "ESTOP_LATCHED"));
    assert(frame(c, "M1 1 1 3 STOP", 40).ok && c.stopLatched());
  }
  // A reboot creates a new controller; the sketch loads the persisted record before any motion.
  {
    Controller c(output, true, 80, 40, 250);
    c.yawInterface(yawOk);
    c.stopLatchInterface(saveLatch, loadLatch);
    assert(c.loadStopLatch());
    assert(c.stopLatched() && !strcmp(c.stopLatchReason(), "GUARD_VETO"));
    assert(c.stopLatchSeq() == 1 && !strcmp(c.stopLatchSource(), "FW") && c.stopLatchAtMs() == 0);
    assert(frame(c, "M1 2 1 1 HELLO", 10).ok);
    Reply move = frame(c, "M1 2 1 2 MOVE 100 60 701", 20);
    assert(!move.ok && !strcmp(move.reason, "ESTOP_LATCHED") && !c.goalActive());
    Reply clear = frame(c, "M1 2 1 3 CLEARSTOP 1", 30);
    assert(clear.ok && !strcmp(clear.reason, "STOPCLEARED") && !c.stopLatched());
    assert(!store.latched && store.saves == 2 && !strcmp(store.reason, "NONE"));
    // The seq after a clear is still the last latch's: the next latch event moves it, so an
    // observation cannot be replayed onto a later latch.
    assert(c.stopLatchSeq() == 1);
    // Clearing the latch does not arm; a goal has its own bounded authority and is accepted.
    Reply goal = frame(c, "M1 2 1 4 MOVE 100 60 702", 40);
    assert(goal.ok && c.goalActive());
  }
  puts("PASS: e-stop latch persists across reboot, blocks motion, and only CLEARSTOP clears it");
  return 0;
}
