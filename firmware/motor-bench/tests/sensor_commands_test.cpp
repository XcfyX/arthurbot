// Host test for the sensor command router.
//
// The router decides two things that matter and are easy to get wrong: whether a line belongs to the
// sensor block at all, and whether a write may proceed. Both are tested here against the real parser,
// with no board.
//
// The rule being protected: a mutating sensor command must not run while the robot is moving. Calibrating
// a gyro mid-turn bakes the turn into the bias, and a shunt change mid-goal silently rescales every amp
// reading the operator was about to trust.

#include "../motor_bench/SensorCommands.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

namespace {

using motorsensor::Command;

motorsensor::Route routeOf(const char* line) {
  char buf[160];
  strncpy(buf, line, sizeof buf - 1);
  buf[sizeof buf - 1] = 0;
  return motorsensor::route(buf, false);
}

// ---- 1. non-sensor lines are left completely alone --------------------------------------------
void foreignLinesIgnored() {
  assert(routeOf("M1 5 1 1 STATUS").command == Command::None);
  assert(routeOf("M1 5 1 1 MOVECOUNTS 100 100 100 100 400 250 270").command == Command::None);
  assert(routeOf("M1 5 1 1 GATEOPEN").command == Command::None);
  // A WiFi-prefixed sensor line must not be routed by the USB path: the prefix decides the transport.
  assert(routeOf("W1 5 1 1 SENSORSTATUS").command == Command::None);
  // Too few fields is not a sensor command either.
  assert(routeOf("M1 5 1 1").command == Command::None);
  printf("  1 foreign lines untouched, wrong transport prefix refused PASS\n");
}

// ---- 2. the four verbs are recognised ---------------------------------------------------------
void verbsRecognised() {
  assert(routeOf("M1 5 1 2 SENSORSTATUS").command == Command::Status);
  assert(!routeOf("M1 5 1 2 SENSORSTATUS").mutating);

  const auto cal = routeOf("M1 5 1 3 IMUCAL");
  assert(cal.command == Command::ImuCal);
  assert(cal.mutating);
  assert(cal.value == 400);   // contract default

  const auto cal2 = routeOf("M1 5 1 3 IMUCAL 200");
  assert(cal2.command == Command::ImuCal && cal2.value == 200);

  assert(routeOf("M1 5 1 4 POWERRESET").command == Command::PowerReset);
  assert(routeOf("M1 5 1 4 POWERRESET").mutating);

  const auto shunt = routeOf("M1 5 1 5 SENSORSHUNT 2 CONFIRM_SET_SHUNT");
  assert(shunt.command == Command::Shunt);
  assert(shunt.confirmed);
  assert(shunt.value == 2);
  printf("  2 SENSORSTATUS/IMUCAL/POWERRESET/SENSORSHUNT all routed PASS\n");
}

// ---- 3. the confirmation token is not optional -----------------------------------------------
void shuntNeedsConfirmation() {
  // This is the one command that can turn a wrong physical part into plausible-looking false current,
  // so a missing token must be answered as a refusal, never treated as an unknown command.
  const auto noToken = routeOf("M1 5 1 6 SENSORSHUNT 2");
  assert(noToken.command == Command::Shunt);
  assert(!noToken.confirmed);

  const auto wrongToken = routeOf("M1 5 1 6 SENSORSHUNT 2 CONFIRM");
  assert(wrongToken.command == Command::Shunt);
  assert(!wrongToken.confirmed);

  const auto confirmLast = routeOf("M1 5 1 6 SENSORSHUNT CONFIRM_SET_SHUNT");
  assert(!confirmLast.confirmed);
  assert(confirmLast.value == 0);
  printf("  3 SENSORSHUNT without the exact token is not confirmed PASS\n");
}

// ---- 4. malformed arguments are a range error, not an unknown command -------------------------
void malformedArgs() {
  const auto bad = routeOf("M1 5 1 7 IMUCAL abc");
  assert(bad.command == Command::None);   // neither a usable command nor a foreign line
  const auto low = routeOf("M1 5 1 7 IMUCAL 5");     // below the 16-sample floor
  assert(low.command == Command::None);
  const auto high = routeOf("M1 5 1 7 IMUCAL 9999"); // above the 4000-sample ceiling
  assert(high.command == Command::None);
  printf("  4 out-of-range sample counts refused at parse time PASS\n");
}

// ---- 5. the mutation gate ---------------------------------------------------------------------
void mutationGate() {
  const char* why = "NONE";
  // No session: every write refused.
  assert(!motorsensor::allowsMutation(false, false, Command::ImuCal, why));
  assert(!strcmp(why, "SESSION"));
  // Read-only is always allowed, even mid-move: reading changes nothing.
  assert(motorsensor::allowsMutation(false, true, Command::Status, why));
  assert(!strcmp(why, "NONE"));
  // Motion active: every write refused, not just calibration.
  assert(!motorsensor::allowsMutation(true, true, Command::ImuCal, why));
  assert(!strcmp(why, "TARGET_ACTIVE"));
  assert(!motorsensor::allowsMutation(true, true, Command::PowerReset, why));
  assert(!strcmp(why, "TARGET_ACTIVE"));
  assert(!motorsensor::allowsMutation(true, true, Command::Shunt, why));
  assert(!strcmp(why, "TARGET_ACTIVE"));
  // Standing still with a session: allowed.
  assert(motorsensor::allowsMutation(true, false, Command::ImuCal, why));
  assert(!strcmp(why, "NONE"));
  printf("  5 mutation gate: SESSION, TARGET_ACTIVE for every write, status still readable PASS\n");
}

// ---- 6. ACK shapes the existing client already parses ----------------------------------------
void ackShapes() {
  motorsensor::Route r;
  r.session = 5; r.epoch = 1; r.seq = 42;
  char out[128];
  assert(motorsensor::formatAck(out, sizeof out, r, true, "IMUCAL") > 0);
  assert(!strcmp(out, "M1 5 1 42 OK IMUCAL\n"));
  assert(motorsensor::formatAck(out, sizeof out, r, false, "TARGET_ACTIVE") > 0);
  assert(!strcmp(out, "M1 5 1 42 ERR TARGET_ACTIVE\n"));
  assert(motorsensor::formatStatus(out, sizeof out, r, "{\"a\":1}") > 0);
  assert(!strcmp(out, "M1 5 1 42 SENSORSTATUS {\"a\":1}\n"));
  // A buffer too small must be reported, not truncated into a broken line.
  char tiny[8];
  assert(motorsensor::formatAck(tiny, sizeof tiny, r, true, "IMUCAL") < 0);
  printf("  6 ACK/status framing matches the existing wire shape PASS\n");
}

// ---- 7. no duplicate STOP ---------------------------------------------------------------------
void noStopHere() {
  // STOP must keep working through the Controller. A second implementation here would be the kind of
  // duplicate that drifts, so the router must not claim it.
  assert(routeOf("M1 5 1 8 STOP").command == Command::None);
  printf("  7 STOP is not routed here, staying with the Controller PASS\n");
}

} // namespace

int main() {
  printf("Sensor command router host test\n");
  foreignLinesIgnored();
  verbsRecognised();
  shuntNeedsConfirmation();
  malformedArgs();
  mutationGate();
  ackShapes();
  noStopHere();
  printf("Sensor command router: all assertions PASS\n");
  return 0;
}
