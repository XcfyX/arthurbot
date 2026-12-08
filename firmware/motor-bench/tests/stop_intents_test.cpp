// The three stop intents, on the real Controller (owner decision D-20261128-02).
//
//  ① gesture end   - manual only: the wheels stop, the arm and the latch are untouched.
//  ② target cancel - the running target goes away, nothing is latched.
//  ③ emergency stop- a real latch: nothing moves and nothing is re-authorised until the operator
//                    clears it, and only CLEARSTOP may clear it.
//
// The old firmware had one STOP that meant all three, and it also cleared the arm in passing. These
// cases pin the split: STOP stays compatible (② when a target is live, ① otherwise) and never
// touches the latch; the latch is entered by ESTOP, by a hardware fault and by the guard paths, and
// left only by an explicit authenticated CLEARSTOP.
#include "../motor_bench/Safety.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <initializer_list>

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
static Reply wifiFrame(Controller& c, const char* text, uint32_t now) {
  char line[192];
  assert(strlen(text) <= 190);
  strcpy(line, text);
  return c.executeWifi(line, now);
}

// ① A released stick stops the wheels and nothing else. This is the hold-to-drive release path:
// DRIVE 0 0 drops the output and the lease without a disarm, without a latch and without a goal
// cancel. STOP when no target is live lands in the same place.
static void gestureEndStopsOnlyTheStick() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ARM", 20).ok);
  assert(frame(c, "M1 7 1 3 DRIVE 40 40 150", 30).ok);
  assert(c.left() == 40 && c.right() == 40 && physicalLeft == 40);
  assert(frame(c, "M1 7 1 4 DRIVE 0 0 150", 40).ok);
  assert(c.left() == 0 && c.right() == 0 && physicalLeft == 0);
  assert(!c.stopLatched());
  assert(c.armed());                       // letting go was not a disarm
  assert(frame(c, "M1 7 1 5 DRIVE -40 -40 150", 50).ok);
  assert(c.left() == -40 && c.right() == -40);
  // And STOP with a manual lease live is the same intent, not an emergency: no latch.
  const uint32_t stops = c.stopCounter();
  assert(frame(c, "M1 7 1 6 STOP", 60).ok);
  assert(c.left() == 0 && c.right() == 0);
  assert(!c.stopLatched());
  assert(c.stopCounter() == stops + 1);    // it is still counted as a stop
}

// ② Cancelling a target cancels the target and nothing else. No latch, no stop counter, and a
// cancel with nothing to cancel must not de-authorise the operator who sent it.
static void cancelGoalOnlyCancelsTheTarget() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ROT 90 41", 20).ok);
  assert(c.goalActive() && c.yawMode() && c.yawDrive(-30, 30));
  assert(frame(c, "M1 7 1 3 CANCELGOAL", 30).ok);
  assert(!c.goalActive() && !c.yawMode());
  assert(c.left() == 0 && c.right() == 0 && physicalLeft == 0);
  assert(!c.stopLatched());
  assert(!strcmp(c.lastGoal().reason, "CANCELGOAL"));   // recorded as cut short
  assert(!c.lastGoal().ok);
  // The next goal needs no ARM and no latch release: cancellation is not an emergency.
  assert(frame(c, "M1 7 1 4 ROT 45 42", 40).ok);
  assert(c.goalActive());
  assert(frame(c, "M1 7 1 5 CANCELGOAL", 50).ok);
  assert(!c.goalActive());
  // ② with nothing live is a no-op. If it halted, an operator pressing "cancel" between two goals
  // would silently have to arm again.
  assert(frame(c, "M1 7 1 6 ARM", 60).ok);
  assert(c.armed());
  assert(frame(c, "M1 7 1 7 CANCELGOAL", 70).ok);
  assert(c.armed());
  assert(frame(c, "M1 7 1 8 DRIVE 60 60 150", 80).ok);
  assert(c.left() == 60 && c.right() == 60);
  assert(!c.stopLatched());
}

// ③ An emergency stop is a latch. Every route to motion is refused with the latch's own reason; a
// reconnect, ARM, DISARM, STOP and the passage of time all leave it set; only an explicit,
// authenticated CLEARSTOP clears it - and clearing it does not arm anything.
static void emergencyStopLatchesUntilCleared() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ARM", 20).ok);
  assert(frame(c, "M1 7 1 3 DRIVE 40 40 150", 30).ok);
  const uint32_t stops = c.stopCounter();
  Reply r = frame(c, "M1 7 1 4 ESTOP", 40);
  assert(r.ok && !strcmp(r.reason, "ESTOP"));
  assert(c.stopLatched() && !strcmp(c.stopLatchReason(), "ESTOP"));
  assert(c.stopLatchSeq() == 1 && !strcmp(c.stopLatchSource(), "SERIAL") && c.stopLatchAtMs() == 40);
  assert(c.left() == 0 && c.right() == 0 && physicalLeft == 0);
  assert(c.stopCounter() == stops + 1);

  // Motion and authorisation are refused, and the reason names the latch rather than a generic halt.
  struct { const char* body; const char* reason; } refused[] = {
    {"ARM", "ESTOP_LATCHED"},
    {"DRIVE 40 40 150", "ESTOP_LATCHED"},
    {"ROT 90", "ESTOP_LATCHED"},
    {"HILON", "ESTOP_LATCHED"},
    {"GATEOPEN", "ESTOP_LATCHED"},
    {"CALWHEEL LF 2800 43 1000 1", "ESTOP_LATCHED"},
    {"CALMODE 1", "ESTOP_LATCHED"},
  };
  int32_t q = 5;
  for (const auto& item : refused) {
    char text[128];
    snprintf(text, sizeof text, "M1 7 1 %d %s", int(q++), item.body);
    Reply reply = frame(c, text, 50);
    if (reply.ok || strcmp(reply.reason, item.reason))
      printf("latched %s -> %s %s\n", item.body, reply.ok ? "OK" : "ERR", reply.reason);
    assert(!reply.ok && !strcmp(reply.reason, item.reason));
    assert(c.stopLatched());
  }
  // Diagnostics stay readable: a latched robot must still be inspectable.
  for (const char* body : {"ENC", "STATUS", "GOALSTATUS", "GATESTATUS", "COMMSTATUS"}) {
    char text[128];
    snprintf(text, sizeof text, "M1 7 1 %d %s", int(q++), body);
    assert(frame(c, text, 60).ok);
  }
  assert(c.left() == 0 && c.right() == 0);
  // A reconnect does not clear it: HELLO is accepted (so the operator can read the state) but it
  // does not hand back motion.
  Reply hello = frame(c, "M1 7 2 20 HELLO", 70);
  if (!hello.ok) { printf("reconnect HELLO -> %s\n", hello.reason); fflush(stdout); }
  assert(hello.ok);
  assert(c.stopLatched());
  // DISARM and STOP do not clear it either: the latch is not an arm flag.
  assert(frame(c, "M1 7 2 21 DISARM", 80).ok);
  assert(c.stopLatched());
  assert(frame(c, "M1 7 2 22 STOP", 90).ok);
  assert(c.stopLatched());
  assert(c.left() == 0 && c.right() == 0);
  // Nor a replayed one from the owner: the sequence is stale, which is how a duplicated frame dies.
  {
    char text[] = "M1 7 2 21 CLEARSTOP";
    Reply replay = frame(c, text, 95);
    assert(!replay.ok && !strcmp(replay.reason, "STALE"));
    assert(c.stopLatched());
  }
  // Time and the watchdog do not clear it. (60 s is past every session, lease and goal deadline -
  // which also retires the session, so the operator has to say HELLO again.)
  for (uint32_t t = 100; t <= 60000; t += 1000) c.tick(t);
  assert(c.stopLatched());
  // A stranger's CLEARSTOP is refused: releasing the latch is an owner action.
  {
    char text[] = "M1 9 1 1 CLEARSTOP";
    Reply stranger = frame(c, text, 60050);
    assert(!stranger.ok && !strcmp(stranger.reason, "SESSION"));
    assert(c.stopLatched());
  }
  // The session that owned the robot is retired; HELLO brings a new one and is accepted (so the
  // operator can read the state), without clearing anything.
  assert(frame(c, "M1 10 1 1 HELLO", 60100).ok);
  assert(c.stopLatched());
  // Disarmed, so the arm gate is known closed when the latch is released.
  assert(frame(c, "M1 10 1 2 DISARM", 60200).ok);
  assert(c.stopLatched());
  // The one manual tap. It clears the latch, and nothing more: the arm gate stays closed and the
  // output stays at zero until the operator arms and drives again.
  {
    char text[] = "M1 10 1 3 CLEARSTOP";
    Reply cleared = frame(c, text, 60300);
    assert(cleared.ok && !strcmp(cleared.reason, "STOPCLEARED"));
    assert(!c.stopLatched() && !strcmp(c.stopLatchReason(), "NONE"));
    assert(c.left() == 0 && c.right() == 0);
    assert(!c.armed());
  }
  {
    char text[] = "M1 10 1 4 CLEARSTOP";
    Reply again = frame(c, text, 60400);
    // Idempotent: nothing to clear is a success with its own token, not an error the client must
    // reconcile. The App's retry after a successful tap must converge, not oscillate.
    assert(again.ok && !strcmp(again.reason, "NO_LATCH"));
  }
  {
    char text[] = "M1 10 1 5 DRIVE 40 40 150";
    Reply halted = frame(c, text, 60500);
    assert(!halted.ok && !strcmp(halted.reason, "HALTED"));
    assert(c.left() == 0);
  }
  assert(frame(c, "M1 10 1 6 ARM", 60600).ok);
  assert(frame(c, "M1 10 1 7 DRIVE 60 60 150", 60700).ok);
  assert(c.left() == 60 && c.right() == 60);
  assert(!c.stopLatched());
}

// ③ A hardware fault writes both latches, and clearing the visible one does not pretend the
// hardware is healthy again: `fault_` keeps refusing motion until the board is power-cycled.
static void aHardwareFaultLatchesAndStaysFaulted() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ARM", 20).ok);
  assert(frame(c, "M1 7 1 3 DRIVE 40 40 150", 30).ok);
  c.fault();
  assert(c.faulted() && !c.enabled());
  assert(c.stopLatched() && !strcmp(c.stopLatchReason(), "HARDWARE_FAULT"));
  assert(c.left() == 0 && c.right() == 0 && physicalLeft == 0);
  const char* why = nullptr;
  assert(c.clearStopLatch(why) && !strcmp(why, "STOPCLEARED"));
  assert(!c.stopLatched());
  Reply r = frame(c, "M1 7 1 4 ARM", 40);
  assert(!r.ok && !strcmp(r.reason, "DISABLED_OR_FAULT"));
  char drive[] = "M1 7 1 5 DRIVE 40 40 150";
  r = frame(c, drive, 50);
  assert(!r.ok && !strcmp(r.reason, "HARDWARE_FAULT"));
  assert(c.left() == 0);
}

// ③ ESTOP is stop-like: any transport may send it, and it is never refused for bookkeeping. The
// Wi-Fi framing reaches the same verb.
static void anyTransportMayLatch() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ARM", 20).ok);
  assert(frame(c, "M1 7 1 3 DRIVE 40 40 150", 30).ok);
  Reply r = frame(c, "M1 99 1 1 ESTOP", 40);   // a stranger's emergency stop
  assert(r.ok && !strcmp(r.reason, "ESTOP"));
  assert(c.stopLatched());
  assert(c.left() == 0 && c.right() == 0 && physicalLeft == 0);
  // And the Wi-Fi path, with the transport tag it insists on.
  Controller w(output, true, 80, 40, 250);
  w.yawInterface(imuReady);
  assert(frame(w, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(w, "M1 7 1 2 ARM", 20).ok);
  assert(frame(w, "M1 7 1 3 DRIVE 40 40 150", 30).ok);
  Reply wifi = wifiFrame(w, "W1 7 1 4 ESTOP", 40);
  assert(wifi.ok && !strcmp(wifi.reason, "ESTOP") && w.stopLatched());
  assert(w.left() == 0 && w.right() == 0);
  // A frame with the wrong transport tag is not an ESTOP at all: the parser refuses the framing
  // before it reads the verb, exactly as it does for every other command, so nothing latches.
  Controller mismatch(output, true, 80, 40, 250);
  mismatch.yawInterface(imuReady);
  char wrong[] = "M1 7 1 1 ESTOP";
  Reply bad = mismatch.executeWifi(wrong, 10);
  assert(!bad.ok && !strcmp(bad.reason, "MALFORMED"));
  assert(!mismatch.stopLatched());
}

// ③ A CLEARSTOP from the session the 1500 ms idle timeout retired must answer RETIRED_SESSION, not
// plain SESSION: that name is what lets the App HELLO again and then clear the latch, instead of the
// "release the emergency stop" button failing forever. A stranger is still answered SESSION.
static void retiredSessionCanStillClearLatch() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(frame(c, "M1 7 1 1 HELLO", 10).ok);
  assert(frame(c, "M1 7 1 2 ARM", 20).ok);
  assert(frame(c, "M1 7 1 3 DRIVE 40 40 150", 30).ok);
  Reply estop = frame(c, "M1 7 1 4 ESTOP", 40);
  assert(estop.ok && !strcmp(estop.reason, "ESTOP") && c.stopLatched());
  // No keepalive: 1500 ms of silence retires the owner's session while the latch stays set.
  c.tick(1700);
  assert(c.stopLatched());
  assert(c.session() == 0);
  assert(c.retiredSession(3, 7));
  Reply retired = frame(c, "M1 7 1 5 CLEARSTOP", 1800);
  assert(!retired.ok && !strcmp(retired.reason, "RETIRED_SESSION"));
  assert(c.stopLatched());
  // The retirement is not a general "anyone may clear": a different session is still a stranger.
  Reply stranger = frame(c, "M1 9 1 1 CLEARSTOP", 1850);
  assert(!stranger.ok && !strcmp(stranger.reason, "SESSION"));
  assert(c.stopLatched());
  // The App's recovery: a new session says HELLO, then the same CLEARSTOP is the authenticated tap.
  assert(frame(c, "M1 10 1 1 HELLO", 1900).ok);
  assert(c.stopLatched());
  Reply cleared = frame(c, "M1 10 1 2 CLEARSTOP", 2000);
  assert(cleared.ok && !strcmp(cleared.reason, "STOPCLEARED"));
  assert(!c.stopLatched());
  assert(c.left() == 0 && c.right() == 0);
}

int main() {
  gestureEndStopsOnlyTheStick();
  cancelGoalOnlyCancelsTheTarget();
  emergencyStopLatchesUntilCleared();
  retiredSessionCanStillClearLatch();
  aHardwareFaultLatchesAndStaysFaulted();
  anyTransportMayLatch();
  printf("stop_intents PASS\n");
  return 0;
}
