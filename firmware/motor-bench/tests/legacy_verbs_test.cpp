// Legacy yaw verbs, deleted by the 2026-11-28 owner decision (D-20261128-09).
//
// TURN and RUNTO were the pre-2026-10-28 spellings of "rotate" and "drive a measured distance".
// Both motions now exist as finite goals (ROT / MOVE / ARC / TASK) with their own deadline, result
// record and idempotent id, and no production sender sends the old forms. TURN's renewal verb
// RENEWTURN goes with it: ROT is not lease-renewable, and HOLD keeps RENEWHOLD.
//
// This suite pins the deletion at the parser door: the frames must be refused like any other
// unknown verb (RANGE_OR_COMMAND), must leave no yaw mode behind, and must leave the wheels at
// zero. A silent acceptance of a verb nothing implements would be worse than a refusal.
#include "../motor_bench/Safety.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

using namespace motorbench;

static int physicalLeft = 0, physicalRight = 0;
static bool output(int l, int r, int) {
  physicalLeft = l; physicalRight = r; return true;
}
static bool imuReady() { return true; }

static Reply frame(Controller& c, const char* text, uint32_t now) {
  char line[192];
  assert(strlen(text) <= 190);
  strcpy(line, text);
  return c.execute(line, now);
}

static void refused(const char* body) {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ARM", 20).ok);
  char text[192];
  snprintf(text, sizeof text, "M1 7 1 3 %s", body);
  Reply r = frame(c, text, 30);
  if (r.ok) printf("legacy verb still accepted: %s -> %s\n", body, r.reason);
  fflush(stdout);
  assert(!r.ok && !strcmp(r.reason, "RANGE_OR_COMMAND"));
  assert(!c.yawMode() && !c.goalActive());
  assert(c.left() == 0 && c.right() == 0 && physicalLeft == 0 && physicalRight == 0);
}

int main() {
  // The two wire forms TURN owned: delta/rate/lease and delta/rate/heading/lease.
  refused("TURN 90 45 200");
  refused("TURN 90 45 -900 200");
  refused("TURN -45 40 200");
  refused("RUNTO 60 0 20727 100");
  refused("RUNTO -60 0 -6218 100");
  // The Wi-Fi framing must not resurrect them either: they are no longer in executeWifi()'s
  // expiry-token pass, so the frame reaches the parser intact and dies there.
  {
    Controller c(output, true, 80, 40, 250);
    c.yawInterface(imuReady);
    char line[] = "W1 7 1 1 TURN 90 45 200 300";
    Reply r = c.executeWifi(line, 100);
    assert(!r.ok && !strcmp(r.reason, "RANGE_OR_COMMAND") && !c.yawMode());
  }
  // RENEWHOLD still works: the verb that still has an owner is untouched.
  {
    Controller c(output, true, 80, 40, 250);
    c.yawInterface(imuReady);
    char hello[] = "W1 70 1 1 HELLO";
    assert(c.executeWifi(hello, 10).ok);
    char arm[] = "W1 70 1 2 ARM";
    assert(c.executeWifi(arm, 20).ok);
    char hold[] = "W1 70 1 3 HOLD 60 90 200 230";
    Reply r = c.executeWifi(hold, 30);
    assert(r.ok && !strcmp(r.reason, "HOLD") && c.yawMode());
    assert(c.yawGoalSeq() == 3);
    char renewHold[] = "W1 70 1 4 RENEWHOLD 3 200 400";
    r = c.executeWifi(renewHold, 200);
    assert(r.ok && !strcmp(r.reason, "RENEWHOLD"));
  }
  // RENEWTURN was TURN's renewal verb and is gone with it. A client that still sends it must be
  // told so - and because a refused frame halts (the rule every unknown verb has always had), the
  // check gets its own controller rather than assuming the HOLD above survived the refusal.
  {
    Controller c(output, true, 80, 40, 250);
    c.yawInterface(imuReady);
    char hello[] = "W1 70 1 1 HELLO";
    assert(c.executeWifi(hello, 10).ok);
    char arm[] = "W1 70 1 2 ARM";
    assert(c.executeWifi(arm, 20).ok);
    char hold[] = "W1 70 1 3 HOLD 60 90 200 230";
    assert(c.executeWifi(hold, 30).ok && c.yawMode());
    char renew[] = "W1 70 1 4 RENEWTURN 3 200 430";
    Reply r = c.executeWifi(renew, 230);
    if (r.ok) printf("RENEWTURN still renews a HOLD: %s\n", r.reason);
    fflush(stdout);
    assert(!r.ok && !strcmp(r.reason, "RANGE_OR_COMMAND"));
    assert(!c.yawMode());
  }
  printf("legacy_verbs PASS\n");
  return 0;
}
