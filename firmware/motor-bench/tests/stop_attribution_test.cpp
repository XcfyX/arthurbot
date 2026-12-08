// WP-C1 (2026-12-02): STOP attribution and goal-id idempotent acceptance.
//
// The exploration verdict asked for observability before a root cause: every counted stop must say
// which path counted it (latch vs external) and who asked for it (USB / Wi-Fi / BLE / firmware
// reflex), and a repeated goalId must never re-enqueue a motion. These cases compile the real
// Safety.h and pin both halves of that contract.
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
  char line[192]; assert(strlen(text) <= 190); strcpy(line, text);
  return c.execute(line, now);
}
static Reply wifiFrame(Controller& c, const char* text, uint32_t now, int source) {
  char line[192]; assert(strlen(text) <= 190); strcpy(line, text);
  return c.executeWifi(line, now, source);
}

// Before any stop the attribution is unambiguous by its uptime: BOOT_INIT/LATCH_STOP/NONE/0.
static void attributionStartsAtBoot() {
  Controller c(output, true, 80, 40, 250);
  assert(c.stopCounter() == 0);
  assert(c.lastStopOrigin() == StopBootInit);
  assert(c.lastStopPath() == StopPathLatch);
  assert(!strcmp(c.lastStopDetail(), "NONE"));
  assert(c.lastStopUptimeMs() == 0);
  assert(!strcmp(stopOriginToken(c.lastStopOrigin()), "BOOT_INIT"));
  assert(!strcmp(stopPathToken(c.lastStopPath()), "LATCH_STOP"));
}

// The shared command funnel serves all three links. The origin is stated by the caller because
// latchStop()/externalStop() cannot see the transport.
static void stopOriginFollowsTheCommandLink() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  c.tick(100);
  assert(frame(c, "M1 1 1 1 STOP", 100).ok);
  assert(c.lastStopOrigin() == StopUsbCmd && c.lastStopPath() == StopPathExternal);
  assert(!strcmp(stopOriginToken(c.lastStopOrigin()), "USB_CMD"));
  assert(!strcmp(c.lastStopDetail(), "STOP") && c.lastStopUptimeMs() == 100);
  assert(wifiFrame(c, "W1 1 1 2 STOP", 200, 2).ok);
  assert(c.lastStopOrigin() == StopWifiHttp && c.lastStopPath() == StopPathExternal);
  assert(!strcmp(stopOriginToken(c.lastStopOrigin()), "WIFI_HTTP") && c.lastStopUptimeMs() == 200);
  assert(wifiFrame(c, "W1 1 1 3 STOP", 300, 1).ok);
  assert(c.lastStopOrigin() == StopBleCmd && !strcmp(stopOriginToken(c.lastStopOrigin()), "BLE_CMD"));
  assert(c.lastStopUptimeMs() == 300);
  // DISARM uses the same external path and keeps its own detail token.
  assert(frame(c, "M1 1 1 4 DISARM", 400).ok);
  assert(c.lastStopPath() == StopPathExternal && !strcmp(c.lastStopDetail(), "DISARM"));
  assert(c.lastStopUptimeMs() == 400);
}

// ESTOP is the session-exempt latch path; a firmware fault and a guard veto are latches too.
static void latchOriginIsStatedNotGuessed() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(wifiFrame(c, "W1 1 1 1 ESTOP", 50, 1).ok);
  assert(c.stopLatched());
  assert(c.lastStopOrigin() == StopBleCmd && c.lastStopPath() == StopPathLatch);
  assert(!strcmp(stopOriginToken(c.lastStopOrigin()), "BLE_CMD"));
  assert(!strcmp(stopPathToken(c.lastStopPath()), "LATCH_STOP"));
  assert(!strcmp(c.lastStopDetail(), "ESTOP") && c.lastStopUptimeMs() == 50);

  Controller f(output, true, 80, 40, 250);
  f.yawInterface(imuReady);
  f.tick(70);
  f.fault();
  assert(f.stopLatched() && f.faulted());
  assert(f.lastStopOrigin() == StopMotorFault && f.lastStopPath() == StopPathLatch);
  assert(!strcmp(f.lastStopDetail(), "HARDWARE_FAULT") && f.lastStopUptimeMs() == 70);

  Controller g(output, true, 80, 40, 250);
  g.yawInterface(imuReady);
  g.tick(90);
  g.latchStop("GUARD_VETO", "FW", StopObstacleReflex, "GUARD_VETO");
  assert(g.lastStopOrigin() == StopObstacleReflex && g.lastStopPath() == StopPathLatch);
  assert(!strcmp(stopOriginToken(g.lastStopOrigin()), "OBSTACLE_REFLEX"));
  assert(!strcmp(g.lastStopDetail(), "GUARD_VETO") && g.lastStopUptimeMs() == 90);
}

// A repeat of the running id or the last finished id is answered with its state and changes nothing.
static void repeatedGoalIdNeverReenqueues() {
  Controller c(output, true, 80, 40, 250);
  c.yawInterface(imuReady);
  assert(c.activeGoalId() == 0 && c.lastFinishedGoalId() == 0);

  Reply r = frame(c, "M1 1 1 1 MOVE 300 60 700", 10);
  assert(r.ok && c.goalActive() && c.activeGoalId() == 700 && c.lastFinishedGoalId() == 0);
  const uint32_t stops = c.stopCounter();
  r = frame(c, "M1 1 1 2 MOVE 300 60 700", 20);            // same id, same plan: still running
  assert(r.ok && !strcmp(r.reason, "GOAL_RUNNING"));
  assert(c.stopCounter() == stops && c.goalActive() && c.goalIndex() == 0);
  r = frame(c, "M1 1 1 3 MOVE 500 60 700", 30);            // same id, different plan: ABA conflict
  assert(!r.ok && !strcmp(r.reason, "GOAL_ID_CONFLICT") && c.goalActive());

  c.externalStop(StopWifiHttp, "STOP");
  assert(c.stopCounter() == stops + 1 && !c.goalActive() && c.activeGoalId() == 0);
  assert(c.lastFinishedGoalId() == 700 && !c.lastGoal().ok);
  assert(!strcmp(c.lastGoal().reason, "STOPPED"));

  r = frame(c, "M1 1 1 4 MOVE 300 60 700", 40);            // finished id: echo the result
  assert(r.ok && !strcmp(r.reason, "GOAL_CACHED") && !c.goalActive());
  assert(c.stopCounter() == stops + 1);                     // no new stop, no new enqueue
  r = frame(c, "M1 1 1 5 MOVE 500 60 700", 50);            // finished id, different plan
  assert(!r.ok && !strcmp(r.reason, "GOAL_ID_CONFLICT"));

  r = frame(c, "M1 1 1 6 MOVE 300 60 701", 60);            // a fresh id still starts
  assert(r.ok && c.goalActive() && c.activeGoalId() == 701);
  c.yawFinished("RUN_DONE");
  assert(!c.goalActive() && c.lastFinishedGoalId() == 701 && c.lastFinishedGoalSuccess());
  assert(!strcmp(c.lastFinishedGoalReason(), "RUN_DONE"));
  r = frame(c, "M1 1 1 7 MOVE 300 60 701", 70);
  assert(r.ok && !strcmp(r.reason, "GOAL_CACHED") && !c.goalActive());
}

int main() {
  attributionStartsAtBoot();
  stopOriginFollowsTheCommandLink();
  latchOriginIsStatedNotGuessed();
  repeatedGoalIdNeverReenqueues();
  puts("stop_attribution PASS");
  return 0;
}
