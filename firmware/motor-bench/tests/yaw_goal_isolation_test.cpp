// B4b-01: a new finite goal must never inherit the previous goal's yaw regulator state.
//
// motor_bench.ino yawStep() starts a fresh regulator when this tuple changes:
//
//     !yawStarted || yawGoalSeq != controller.yawGoalSeq() || yawGoalEpoch != controller.epoch()
//
// So the tuple is the *only* isolation between two goals that arrive inside the same control
// period. Before the fix, applySegment()/acceptGoal() never touched yawGoalSeq_ and haltAll() only
// bumped epoch_ for a Wi-Fi owner that was still armed. A serial STOP therefore changed neither
// half of the key, and a ROT accepted in the same window continued the old turn's regulator (old
// target, old integrator, old step budget) instead of beginning a new motion.
//
// The test below is the pad's own rule: it asks "would the sketch re-begin?" and asserts yes.
#include "../motor_bench/Safety.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

using namespace motorbench;

static int physicalLeft = 0, physicalRight = 0;
static bool output(int l, int r, int) {
  physicalLeft = l; physicalRight = r; return true;
}

// Mirrors the start condition in motor_bench.ino yawStep().
struct Pad {
  int32_t seq = -1, epoch = -1;
  bool started = false;
  bool needsBegin(const Controller& c) const {
    return !started || seq != c.yawGoalSeq() || epoch != c.epoch();
  }
  void begin(const Controller& c) {
    seq = c.yawGoalSeq(); epoch = c.epoch(); started = true;
  }
};

static Reply serial(Controller& c, const char* body, uint32_t now) {
  char line[192];
  snprintf(line, sizeof line, "M1 7 1 %u %s", unsigned(now / 10 + 1), body);
  return c.execute(line, now);
}

// The claim from B4b-01: STOP, then a new ROT inside the same yawStep window.
// Serial source on purpose: no Wi-Fi epoch bump can hide the missing isolation.
static void stopThenNewGoalMustNotInheritTheRegulator() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface([]() { return true; });
  assert(serial(c, "HELLO", 10).ok);
  assert(serial(c, "ARM", 20).ok);
  assert(serial(c, "ROT 90", 30).ok);
  assert(c.yawMode() && c.yawDrive(-40, 40));

  Pad pad;
  pad.begin(c);
  const int32_t firstSeq = pad.seq, firstEpoch = pad.epoch;

  // The operator stops and immediately asks for a different rotation. The sketch's own flag is
  // still true here: its "goal went away" cleanup runs at most once per 10 ms, and this pair of
  // frames is well inside one 5 ms watchdog period.
  assert(serial(c, "STOP", 40).ok);
  assert(!c.yawMode() && c.left() == 0 && c.right() == 0);
  assert(serial(c, "ROT 45", 50).ok);
  assert(c.yawMode());

  const int32_t secondSeq = c.yawGoalSeq(), secondEpoch = c.epoch();
  if (!pad.needsBegin(c)) {
    printf("regulator key inherited: seq %ld -> %ld, epoch %ld -> %ld\n",
           long(firstSeq), long(secondSeq), long(firstEpoch), long(secondEpoch));
    fflush(stdout);
  }
  assert(pad.needsBegin(c));
  // Belt and braces: the new goal must not present the old goal's key at all.
  assert(!(secondSeq == firstSeq && secondEpoch == firstEpoch));
}

// Every accepted segment gets its own key too, so a plan that advances on the board cannot be
// mistaken for the previous step either.
static void eachAcceptedSegmentGetsItsOwnKey() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface([]() { return true; });
  assert(serial(c, "HELLO", 10).ok);
  assert(serial(c, "TASK 5 2 T90 T45", 20).ok);
  const int32_t first = c.yawGoalSeq();
  assert(c.planAdvance(true, 30, "TURN_DONE"));
  assert(c.yawGoalSeq() != first);
}

int main() {
  stopThenNewGoalMustNotInheritTheRegulator();
  eachAcceptedSegmentGetsItsOwnKey();
  printf("yaw_goal_isolation PASS\n");
  return 0;
}
