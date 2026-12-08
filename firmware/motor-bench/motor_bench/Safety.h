#pragma once
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <stdio.h>
#include <limits.h>
// COUNTS_PER_MM, for the verbs that name a distance in millimetres. Config.h is header-only and
// Arduino-free, so the host tests that compile this file directly still build.
#include "Config.h"
// Wheel-disable mask grammar and persistence. Header-only and host-testable for the same reason.
#include "DegradedMode.h"

namespace motorbench {
struct Reply { int32_t session=0, epoch=0, seq=0; bool ok=false; const char* reason="MALFORMED"; int left=0,right=0; bool enabled=false; };
// ---- finite goals ------------------------------------------------------------------------------
// A finite goal is a motion that names its own end: a rotation, a distance, an arc, or a list of
// them. It differs from a manual DRIVE in every respect that matters for authority:
//
//   * it needs no renewal, because the end is already in the command;
//   * it survives the link, because losing the operator is not losing the goal;
//   * it is idempotent by id, because a client that reconnects must be able to ask "what became of
//     42" instead of starting 42 again - the one failure mode a self-sustaining goal introduces;
//   * its result outlives it, so a client that was away when it finished can still read the number.
//
// The lease model above is kept exactly as it was for everything that is *not* finite: DRIVE,
// WHEEL, SPEED, HOLD, MOVECOUNTS. Those are "keep doing this until I say otherwise", and a lost
// operator must stop them.
enum GoalKind : uint8_t { GoalNone=0, GoalTurn, GoalMove, GoalArc };
// Hardware-tested PWM ceiling for a MOVE/ARC that omits its speed parameter.
// AI may supply a different PWM ceiling without sending continuous PWM frames.
static constexpr int32_t kDefaultGoalPwm=80;
// One motion in a plan. `kind` decides which fields are meaningful, so the struct stays three
// integers instead of a union nobody can read.
//   GoalTurn: a = signed degrees
//   GoalMove: a = signed millimetres, b = pwm magnitude
//   GoalArc:  a = radius mm (>0), b = signed degrees, c = pwm magnitude
struct Segment { uint8_t kind=GoalNone; int32_t a=0,b=0,c=0; };
struct GoalSegmentResult {
  uint8_t kind=GoalNone; bool ok=false;
  float target=0, achieved=0, error=0, headingErrorDeg=0;
  uint32_t elapsedMs=0; char reason[20]="NONE";
};
struct GoalResult {
  int32_t id=0; uint8_t kind=GoalNone; uint8_t segments=0; bool ok=false;
  uint32_t execution=0; // the goalExecutionToken() value this receipt belongs to
  float target=0, achieved=0, error=0, headingErrorDeg=0;
  uint32_t elapsedMs=0, at=0;
  uint64_t signature=0;
  uint8_t recorded=0, completed=0, failedSegment=0;
  GoalSegmentResult detail[16]{};
  char reason[20]="NONE";
};
// ---- STOP attribution (WP-C1, 2026-12-02) ----------------------------------------------------
// Two facts per stop, recorded where the counter moves: which path counted it and who asked for it.
// The origin is a caller-supplied value, not a guess: the shared execute() branch serves the USB,
// Wi-Fi and BLE links, so latchStop()/externalStop() cannot derive the link from their own state.
// The vocabulary is the one fixed by the exploration verdict (section C); HEARTBEAT_TIMEOUT,
// BLE_DISCONNECT and HW_BUTTON are reserved values with no counter-bumping producer in this image.
enum StopOrigin : uint8_t {
  StopUsbCmd=0, StopWifiHttp, StopBleCmd, StopBleDisconnect, StopHeartbeatTimeout,
  StopObstacleReflex, StopMotorFault, StopHwButton, StopBootInit
};
enum StopPath : uint8_t { StopPathLatch=0, StopPathExternal };
inline const char* stopOriginToken(StopOrigin origin) {
  switch(origin) {
    case StopUsbCmd:return "USB_CMD";
    case StopWifiHttp:return "WIFI_HTTP";
    case StopBleCmd:return "BLE_CMD";
    case StopBleDisconnect:return "BLE_DISCONNECT";
    case StopHeartbeatTimeout:return "HEARTBEAT_TIMEOUT";
    case StopObstacleReflex:return "OBSTACLE_REFLEX";
    case StopMotorFault:return "MOTOR_FAULT";
    case StopHwButton:return "HW_BUTTON";
    case StopBootInit:return "BOOT_INIT";
    default:return "BOOT_INIT";
  }
}
inline const char* stopPathToken(StopPath path) {
  return path==StopPathExternal?"EXTERNAL_STOP":"LATCH_STOP";
}
// Count-goal qualification. Physical qualification used to be a compile-time constant; it is now a
// runtime switch so the bench operator can calibrate and enable it without a rebuild.
//
// Safety direction is unchanged:
//  * A Controller whose check was never installed can never leave the closed state.
//  * set(true) only latches after the installed check passes, and a refusal leaves it closed.
//  * enabled() re-runs the check on every query, so a fault or an expired watchdog latched *after*
//    the switch was opened closes the gate again instead of letting a stale "true" leak motion.
//  * qualified(hilActive) keeps the HIL bypass exactly as before.
using CountGateCheck = bool(*)(const char*& reason);
class CountGate {
public:
  void install(CountGateCheck check,CountGateCheck calibration=nullptr) {check_=check;calibration_=calibration;}
  // Clears the latch unconditionally. Every refusal path calls it: a rejected open must leave the
  // gate closed, never keep an older latch alive.
  bool set(bool wanted,const char*& reason) {
    if(!wanted) {close("DISABLED");reason="DISABLED";return true;}
    if(!check_) {close("NO_CHECK_INSTALLED");reason=why_;return false;}
    const char* why="REFUSED";
    if(!check_(why)) {close((why&&*why)?why:"REFUSED");reason=why_;return false;}
    calibrationMode_=false;latched_=true;why_="NONE";reason="ENABLED";return true;
  }
  // Re-evaluated on every query: no cached "qualified" can outlive its preconditions.
  bool enabled() const {
    if(!latched_ || !check_) return false;
    const char* why="REFUSED";
    return check_(why);
  }
  bool latched() const {return latched_;}
  bool setCalibration(const char*& reason) {
    close("DISABLED");const char* why="CALIBRATION_UNAVAILABLE";
    if(!calibration_ || !calibration_(why)){why_=why;reason=why;return false;}
    calibrationMode_=true;why_="CALIBRATION_ONLY";reason=why_;return true;
  }
  bool calibrating() const {const char* why="NONE";return calibrationMode_ && calibration_ && calibration_(why);}
  bool allows(bool hil) const {return qualified(hil) || calibrating();}
  void closeCalibration() {if(calibrationMode_)close("DISABLED");}
  // Re-evaluated on every query. A latched gate whose preconditions have since failed reports that
  // failure through refusal() instead of the stored success, so no stale "true" can leak motion.
  bool qualified(bool hilActive) const {return enabled() || hilActive;}
  // Reason a command would be refused right now.
  //
  // The installed check writes a string *literal* into its out-parameter, which is why returning a
  // pointer into it is safe: no frame-local storage dangles. Reporting the bare "REFUSED" that the
  // earlier version returned threw away the one piece of information the operator needs - "you have
  // not calibrated" and "the board is faulted" send them to completely different places.
  const char* refusal() const {
    if(!latched_ && !check_) return why_;
    if(!check_) return "NO_CHECK_INSTALLED";
    const char* why="REFUSED";
    return check_(why)?"NONE":((why&&*why)?why:"REFUSED");
  }
  bool accepted() const {
    const char* local="NONE";
    const bool ok=check_ && latched_ && check_(local);
    // The callback writes a literal into local; store that literal, or a healthy status.
    if(ok) why_="NONE";
    else why_=(local&&*local)?local:"REFUSED";
    return ok;
  }
private:
  void close(const char* why) {calibrationMode_=false;latched_=false;why_=(why&&*why)?why:"REFUSED";}
  mutable const char* why_="DISABLED";
  bool latched_=false;
  CountGateCheck check_=nullptr,calibration_=nullptr;bool calibrationMode_=false;
};
// How long a yaw goal survives a gap in the gyro stream before it is abandoned. The output is cut on
// the first stale tick, so this is not a window in which the car can move blind: it is the difference
// between "the stream hiccuped" and "the sensor is gone". Hole windows of 150 ms do occur under
// Wi-Fi load; the grace must be strictly longer than IMU_STALE_MS so a brief gap cuts the output
// without throwing the goal away. At the observed ~1 dps crawl a 500 ms grace moves the chassis by
// under ~0.5 deg, so a goal that has to wait for the stream to return cannot collide from this alone.
// Pairs with IMU_STALE_MS (Config.h: 300 ms output-cut window).
static constexpr uint32_t YAW_IMU_GRACE_MS = 500;

class Controller {
public:
  using Output = bool (*)(int,int,int);
  using SpeedOutput = bool (*)(int,int,int);
  Controller(Output output, bool enabled=false, int ceiling=80, int minimum=0, uint32_t maxLease=250)
    : output_(output), enabled_(enabled), ceiling_(ceiling), minimum_(minimum), maxLease_(maxLease) {
    if (ceiling<1 || ceiling>255 || minimum<0 || minimum>ceiling || maxLease<50 || maxLease>500) { enabled_=false; fault_=true; }
  }
  void speedInterface(SpeedOutput output,int limit=5000) {speedOutput_=output;speedLimit_=limit;}
  using CountOutput=bool (*)(const int32_t[4],int,int32_t,int32_t,int32_t,uint32_t);
  using CountRenew=bool (*)(int32_t);
  void countInterface(CountOutput output,CountRenew renew) {countOutput_=output;countRenew_=renew;}
  // Installing the check is mandatory before the gate can open; a host test that never installs one
  // keeps the historical "closed" behaviour.
  void countGateInterface(CountGateCheck check,CountGateCheck calibration=nullptr) {countGate_.install(check,calibration);}
  // Closing is always accepted and halts a running goal immediately, in the same place every other
  // authority loss halts. Opening is refused while motion is live: swapping the qualification
  // decision under an executing goal would make the stored value disagree with reality.
  bool setCountGate(bool wanted,const char*& reason) {
    if(wanted && (countMode_ || lease_ || speedMode_)) {reason="TARGET_ACTIVE";return false;}
    const bool ok=countGate_.set(wanted,reason);
    if((!wanted || !ok) && countMode_) halt();
    return ok;
  }
  bool setCalibrationGate(const char*& reason) {
    if(hil_){reason="HIL_ACTIVE";return false;}
    if(outputsLive()){reason="TARGET_ACTIVE";return false;}
    return countGate_.setCalibration(reason);
  }
  bool countGateCalibration() const {return countGate_.calibrating();}
  bool countGateAllowsMotion() const {return countGate_.allows(hil_);}
  using CalibrationOutput=bool(*)(const char*,int,const int32_t[4],const char*&);
  void calibrationInterface(CalibrationOutput output) {calibrationOutput_=output;}
  // IMU availability probe, installed by the sketch. HOLD and every finite yaw goal are refused
  // unless it answers true,
  // and tick() closes a running yaw loop the moment it stops answering: the gyro is the only sensor
  // those modes steer by, so losing it is loss of control authority, not a degraded reading.
  using YawCheck=bool(*)();
  void yawInterface(YawCheck check) {yawCheck_=check;}
  // ---- degraded (wheel-disabled) mode ---------------------------------------------------------
  // The sketch owns the chassis mask and its Preferences record, so the Controller asks it. The mask
  // is read for the WHEEL / SPEEDWHEEL / CALWHEEL refusals and written only by WHEELMASK.
  using WheelMaskGet=unsigned(*)();
  using WheelMaskSet=bool(*)(unsigned mask);
  void wheelMaskInterface(WheelMaskGet get,WheelMaskSet set) {wheelMaskGet_=get;wheelMaskSet_=set;}
  unsigned wheelMask() const {return wheelMaskGet_?wheelMaskGet_():0;}
  bool wheelDisabled(int wheel) const {return degraded::wheelDisabled(wheelMask(),wheel);}
  bool countGateEnabled() const {return countGate_.enabled();}
  bool countGateLatched() const {return countGate_.latched();}
  bool countGateQualified() const {return countGate_.qualified(hil_);}
  const char* countGateRefusal() const {return countGate_.refusal();}
  // op: 0=HILON, 1=HILOFF, 2=HILFEED. The firmware owns the encoder array and the pin isolation.
  using HilOutput=bool (*)(int,const int32_t[4]);
  void hilInterface(HilOutput output) {hilOutput_=output;}
  bool hilActive() const {return hil_;}
  bool countMode() const {return countMode_;}
  bool finishCount() {halt();return !fault_;} // Feedback recorded by Chassis survives this output/lease fence.
  bool speedMode() const {return speedMode_;}
  bool yawMode() const {return yawMode_;}
  bool yawHold() const {return yawHold_;}
  bool yawRun() const {return yawRun_;}
  bool yawArc() const {return yawArc_;}
  bool yawAbsolute() const {return yawAbsolute_;}
  // Whether a MOVE/ARC keeps the heading it had when it started, instead of steering to a number the
  // caller supplied. It is what separates "walk 1 m along the way I am pointing" from HOLD, and it
  // is why a move needs no heading argument on the wire.
  bool yawHeadingRelative() const {return yawRelative_;}
  int yawTurnDirection() const {return yawTurnDirection_;}
  float yawTargetDeg() const {return yawTargetDeg_;}
  int yawBasePwm() const {return yawBasePwm_;}
  int32_t yawTargetCounts() const {return yawTargetCounts_;}
  int32_t yawGoalSeq() const {return yawGoalSeq_;}
  const char* yawReason() const {return yawReason_;}
  uint32_t yawAborts() const {return yawAborts_;}
  // ---- finite-goal surface ---------------------------------------------------------------------
  // One goal at a time, up to MAX_SEGMENTS motions. A single ROT/MOVE/ARC is simply a plan of one,
  // so there is no second execution path to keep in step with the multi-step one.
  bool goalActive() const {return goalLease_ && goalKind_!=GoalNone && planCount_>0 && yawMode_;}
  bool finiteGoalActive() const {return finiteGoal_ && goalActive();}
  uint8_t goalKind() const {return goalKind_;}
  uint8_t goalCount() const {return planCount_;}
  uint8_t goalIndex() const {return planIndex_;}
  int32_t goalId() const {return goalId_;}
  // Stable execution instance, independent of transport/session epoch changes.
  uint32_t goalExecutionToken() const {return goalExecutionToken_;}
  // B4b-16: a monotonically increasing number for "a manual output lease was created". A queued
  // BLE task records this at TASKBEGIN and refuses to commit if any lease appeared or expired in
  // between; the session id alone cannot tell that a 250 ms lease came and went.
  uint32_t leaseGeneration() const {return leaseGeneration_;}
  const Segment& goalSegment() const {return plan_[planIndex_<planCount_?planIndex_:0];}
  const GoalResult& lastGoal() const {return last_;}
  // WP-C1: the two ids a reconciling client compares against the goalId it sent. `activeGoalId()` is
  // 0 when no goal is running; `lastFinishedGoalId()` is 0 until a goal has finished this boot.
  int32_t activeGoalId() const {return goalActive()?goalId_:0;}
  int32_t lastFinishedGoalId() const {return last_.id;}
  bool lastFinishedGoalSuccess() const {return last_.id && last_.ok;}
  const char* lastFinishedGoalReason() const {return last_.reason;}
  // Idempotency lookup over the four most recent goals, the running one included: its entry is
  // written when the goal is accepted (reason RUNNING) and rewritten in place when it ends. Four
  // entries is enough for a client that was disconnected across one or two goals and then retried.
  const GoalResult* findGoal(int32_t id) const {
    if(id==0) return nullptr;
    // Newest first: an ABA retry must be answered from the most recent matching receipt, never
    // from an older slot that happens to sit earlier in the array.
    for(int n=0;n<4;++n) {
      const int i=(int(ringHead_)-n+4)&3;
      if(ring_[i].id==id && ring_[i].segments) return &ring_[i];
    }
    return nullptr;
  }
  // A goal id that has already been used and has fallen out of the four-entry receipt ring is
  // remembered for a bounded window. A late retry of that old goal must not be mistaken for a new
  // motion (the classic ABA reuse): the same signature is answered REPLAY, a different signature
  // is answered CONFLICT. After kGoalReplayWindowMs the id is free again for a restarted client.
  static constexpr uint32_t kGoalReplayWindowMs=10000;
  static constexpr int kGoalHistory=24;
  struct GoalHistoryEntry {int32_t id=0; uint64_t signature=0; uint32_t at=0;};
  const GoalHistoryEntry* findGoalHistory(int32_t id,uint32_t now) const {
    if(id==0) return nullptr;
    for(int i=0;i<kGoalHistory;++i) {
      const GoalHistoryEntry& e=goalHistory_[i];
      if(e.id==id && e.signature && uint32_t(now-e.at)<=kGoalReplayWindowMs) return &e;
    }
    return nullptr;
  }
  // Live progress, written by the sketch once per control step. The controller cannot measure any of
  // it - the regulator holds the numbers - but the result has to be readable after the goal is gone,
  // and a client polling /api/goal must see the same numbers the regulator used.
  void goalProgress(int32_t travelCounts,float headingErrDeg,float distanceErrMm,uint32_t elapsedMs) {
    if(!goalActive()) return;
    travel_=travelCounts;errDeg_=headingErrDeg;distErrMm_=distanceErrMm;elapsed_=elapsedMs;
  }
  int32_t goalTravel() const {return travel_;}
  float goalHeadingError() const {return errDeg_;}
  uint32_t goalElapsed() const {return elapsed_;}
  uint32_t goalSegmentBudget() const {return goalActive()?budgetFor(plan_[planIndex_]):0;}
  // True when the active rolling segment (MOVE/ARC) is immediately followed by another rolling
  // segment in the same travel direction, allowing non-stop continuous blending without settling.
  bool goalNextIsContinuousRolling() const {
    if(!goalActive() || planIndex_+1>=planCount_) return false;
    const Segment& cur=plan_[planIndex_];
    const Segment& nxt=plan_[planIndex_+1];
    const bool curRoll=(cur.kind==GoalMove || cur.kind==GoalArc);
    const bool nxtRoll=(nxt.kind==GoalMove || nxt.kind==GoalArc);
    if(!curRoll || !nxtRoll) return false;
    const int curSign=(cur.kind==GoalMove)?(cur.a>=0?1:-1):(cur.c>=0?1:-1);
    const int nxtSign=(nxt.kind==GoalMove)?(nxt.a>=0?1:-1):(nxt.c>=0?1:-1);
    return curSign==nxtSign;
  }
  int32_t goalNextArcRadiusMm() const {
    if(!goalNextIsContinuousRolling()) return 0;
    const Segment& nxt=plan_[planIndex_+1];
    return nxt.kind==GoalArc ? nxt.a : 0;
  }
  // Advance to the next motion, or report that the plan is finished. Called from the sketch on the
  // step that ends a segment; it re-arms the yaw target for the next one so the car continues
  // without waiting for the host to send anything. A segment that ended short is remembered in the
  // overall result: continuing the plan is right (the square still has three sides to go), but
  // reporting the whole task as "done" would be a claim about accuracy the car did not make.
  bool planAdvance(bool segmentOk,uint32_t now,const char* reason=nullptr) {
    if(!goalActive()) return false;
    recordSegment(segmentOk,reason?reason:(segmentOk?"SEGMENT_DONE":"SEGMENT_FAILED"));
    if(!segmentOk) {goalOk_=false;return false;} // Never proceed after a failed motion.
    if(planIndex_+1>=planCount_) return false;
    ++planIndex_;
    applySegment(now);
    yawReason_="SEGMENT";
    return true;
  }
  // Drives the two sides while a yaw goal owns the output. The regulator lives in the sketch
  // because it needs the gyro sample; the Controller keeps ownership of the lease, the STOP path
  // and the fault latch, so a regulator bug cannot outlive a halt().
  bool yawDrive(int left,int right) {
    if(!yawMode_) return false;
    left_=left>255?255:(left<-255?-255:left);
    right_=right>255?255:(right<-255?-255:right);
    if(!output_(left_,right_,-1)) {fault();return false;}
    return true;
  }
  // Target reached (or an operator stop of just this goal): output zero, mode closed, lease
  // released. Deliberately does not touch blocked_: finishing a turn is not a re-arm.
  void yawFinished(const char* why) {
    if(!yawMode_) return;
    const bool ok = why && (!strcmp(why,"TURN_DONE") || !strcmp(why,"RUN_DONE") || !strcmp(why,"ARC_DONE"));
    recordGoal(ok, why?why:"NONE");
    planCount_=0; planIndex_=0; goalKind_=GoalNone;
    yawMode_=false;yawHold_=false;yawRun_=false;yawArc_=false;yawRelative_=false;left_=right_=0;lease_=false;goalLease_=false;finiteGoal_=false;
    if(!output_(0,0,-1)) fault_=true;
    yawReason_=why?why:"NONE";
  }
  // IMU loss or a regulator fault. Same output path as every other halt, plus a reason token the
  // operator can read back. It is not a hardware fault latch: the rest of the robot still works.
  void yawAbort(const char* why) {
    if(!yawMode_) return;
    ++yawAborts_;
    yawFinished(why?why:"YAW_ABORT");
  }
  // ---- the three stop intents (owner decision D-20261128-02) -----------------------------------
  // ① Gesture end - manual driving only. The operator let go: the wheels stop and the manual lease
  //    ends. The arm gate, the session, the e-stop latch and any automatic target are untouched;
  //    letting go of the stick is not a disarm. On the wire this is `DRIVE 0 0 <lease>` (the
  //    hold-to-drive release) and the transport-level RELEASE; STOP reaches it when nothing runs.
  // ② Target cancel - automatic motion only. The finite goal (or a live HOLD/count/speed target) is
  //    cancelled and recorded as cut short. No latch. `CANCELGOAL` on the wire, and STOP when a
  //    target is live. Cancelling nothing is a no-op: it must not de-authorise an idle operator.
  // ③ Emergency stop - a real latch. Nothing moves and nothing is re-authorised until the operator
  //    clears it with `CLEARSTOP`, which is the only operation that may clear it. A fault that has
  //    since gone away, a reconnect, ARM, DISARM, STOP, the watchdog and the passage of time all
  //    leave the latch exactly where it is.
  //
  // The old single STOP conflated all three. It stays on the wire for compatibility (App, consoles,
  // bench scripts) and means "whatever is running, stop now": ② when a target is live, ① otherwise.
  // It never sets and never clears the latch.
  void endGesture() {
    lease_=false; speedMode_=false; countMode_=false;
    left_=right_=0;
    if(!output_(0,0,-1)) fault_=true;
  }
  bool cancelGoal(const char* why="GOAL_CANCELLED") {
    const bool live=goalActive()||goalLease_||finiteGoal_||yawMode_||countMode_||speedMode_||lease_;
    if(!live) return false;
    const bool goalWasLive=goalActive()||goalLease_||finiteGoal_||yawMode_;
    // Same fence haltAll() applies: a frame that was already in flight must not drive on after the
    // target it belonged to is gone. Wi-Fi owner only, because that is the transport whose frames
    // carry an epoch; serial frames are fenced by their own session/sequence rules.
    if(wifiOwner_ && !blocked_) { if(epoch_<INT32_MAX) ++epoch_; else fault_=true; }
    lease_=false; goalLease_=false; finiteGoal_=false; speedMode_=false; countMode_=false;
    yawMode_=false; yawHold_=false; yawRun_=false; yawArc_=false;
    left_=right_=0;
    if(goalWasLive) recordGoal(false, why?why:"GOAL_CANCELLED");
    planCount_=0; planIndex_=0; goalKind_=GoalNone;
    if(!output_(0,0,-1)) fault_=true;
    return true;
  }
  void latchStop(const char* why="ESTOP",const char* source="FW",StopOrigin origin=StopMotorFault,const char* detail=nullptr) {
    // Every latch event gets a new identity: a client that observed seq N is telling the firmware
    // which latch it means to clear. A repeat ESTOP is a new event, so its seq moves too and an
    // older observation is refused as LATCH_MISMATCH instead of clearing something newer.
    if(latchSeq_<UINT32_MAX) ++latchSeq_;
    setLatchSource(source);
    latchAtMs_=now_;
    stopLatched_=true; stopLatchReason_=(why&&*why)?why:"ESTOP";
    ++stopCounter_;
    recordStop(StopPathLatch,origin,detail?detail:((why&&*why)?why:"ESTOP"));
    haltAll();
    if(latchSave_) latchSave_(true,stopLatchReason_,latchSeq_,latchSource_,latchAtMs_);
  }
  // The one way out. Deliberately not called from HELLO, ARM, DISARM, STOP, tick(), fault recovery
  // or release(): a latch that clears itself when its cause disappears is not a latch.
  //
  // The chain is fixed and ordered (Gemini Round-2 batch 1):
  //   1. no latch                 -> ok=true NO_LATCH (idempotent; a retried tap is not an error)
  //   2. optional latch_seq given -> LATCH_MISMATCH unless it names the current latch
  //   3. the firmware certifies its own rest -> otherwise NOT_STATIONARY
  //   4. the persisted record is cleared first -> NVS_FAIL leaves the RAM latch exactly as it was
  // Only then is the in-RAM latch dropped. Reporting STOPCLEARED for a write that did not happen
  // would resurrect the latch on the next boot while telling the operator it was gone.
  bool clearStopLatch(const char*& reason,int32_t expectedSeq=0) {
    if(!stopLatched_) {reason="NO_LATCH";return true;}
    if(expectedSeq!=0 && uint32_t(expectedSeq)!=latchSeq_) {reason="LATCH_MISMATCH";return false;}
    if(!stationary()) {reason="NOT_STATIONARY";return false;}
    // latched=false is the one write the controller cannot queue: the caller's next step is to
    // drop the RAM latch, so the sketch must answer with the real NVS result. A true on a queued
    // write here would be the 2026-12-01 failure again, only quieter.
    // latched=false used to be written synchronously here, on the reasoning that the caller's next
    // step is to drop the RAM latch and the sketch must answer with the real NVS result. That put a
    // flash commit (and an unbounded wait on the store semaphore) inside the NimBLE host callback and
    // panicked the device on every emergency-stop release. Both directions are queued now: the RAM
    // latch is authoritative for this session and the loop's flush re-queues on failure, so the worst
    // case is NVS still saying "latched" after a reboot - the safe direction.
    if(latchSave_) latchSave_(false,"NONE",latchSeq_,latchSource_,0);
    stopLatched_=false; stopLatchReason_="NONE"; setLatchSource("NONE"); latchAtMs_=0;
    reason="STOPCLEARED";
    return true;
  }
  // Firmware self-proof of rest, not the client's claim. Commanded evidence first: no lease, no
  // speed/count/yaw target and no PWM. (The arm gate is deliberately not part of this: HELLO opens
  // it in the existing protocol, so requiring !armed would make CLEARSTOP-after-HELLO - the exact
  // flow the App uses - answer NOT_STATIONARY.) The sketch installs a measured probe on top (all
  // four wheels inside their configured deadband), which is the evidence that actually covers a
  // coasting chassis; the Controller does not sample encoders itself.
  bool stationary() const {
    if(outputsLive()) return false;
    return !stationaryCheck_ || stationaryCheck_();
  }
  using StationaryCheck=bool(*)(void);
  void stationarityInterface(StationaryCheck check) {stationaryCheck_=check;}
  // B4b-07: persistence hooks. The sketch installs Preferences-backed callbacks; a host test
  // installs an in-memory one so the same save/load path is exercised. The controller never
  // writes NVS itself, so it stays Arduino-free; the sketch queues the latched=true write in its
  // own loop task and performs latched=false synchronously (see clearStopLatch above).
  using LatchStore=bool(*)(bool latched,const char* reason,uint32_t seq,const char* source,uint32_t atMs);
  using LatchLoad=bool(*)(bool& latched,const char*& reason,uint32_t& seq,const char*& source,uint32_t& atMs);
  void stopLatchInterface(LatchStore save,LatchLoad load) {latchSave_=save;latchLoad_=load;}
  // Restore a record read by the sketch before any motion is possible. The reason pointer must
  // outlive the controller (the sketch stores it in a static buffer).
  void restoreStopLatch(const char* why,uint32_t seq=1,const char* source="FW",uint32_t atMs=0) {
    stopLatched_=true; stopLatchReason_=(why&&*why)?why:"ESTOP";
    latchSeq_=seq?seq:1; setLatchSource(source); latchAtMs_=atMs;
  }
  bool loadStopLatch() {
    if(!latchLoad_) return false;
    bool latched=false; const char* why="NONE"; uint32_t seq=0,atMs=0; const char* source="FW";
    if(!latchLoad_(latched,why,seq,source,atMs) || !latched) return false;
    restoreStopLatch(why,seq,source,atMs); return true;
  }
  bool stopLatched() const {return stopLatched_;}
  const char* stopLatchReason() const {return stopLatchReason_;}
  // STATUS (HTTP and BLE) reads these so a client can name the latch it is clearing, and say where
  // and when it came from without guessing from a rebooted millis().
  uint32_t stopLatchSeq() const {return latchSeq_;}
  const char* stopLatchSource() const {return latchSource_;}
  uint32_t stopLatchAtMs() const {return latchAtMs_;}
  // WP-C1: attribution of the most recent counted stop. `lastStopUptimeMs()==0` means no stop has
  // been counted since power-up; before one, the path reads LATCH_STOP/BOOT_INIT with detail NONE.
  StopOrigin lastStopOrigin() const {return lastStopOrigin_;}
  StopPath lastStopPath() const {return lastStopPath_;}
  const char* lastStopDetail() const {return lastStopDetail_;}
  uint32_t lastStopUptimeMs() const {return lastStopUptimeMs_;}
  void externalStop(StopOrigin origin=StopUsbCmd,const char* detail="STOP") {
    ++stopCounter_;
    recordStop(StopPathExternal,origin,detail);
    haltAll();
  }
  // A hardware fault is a latch in both senses: `fault_` refuses motion until the board is
  // power-cycled, and the e-stop latch is what the operator sees and clears. Clearing the visible
  // latch does not clear `fault_`, so the robot still answers HARDWARE_FAULT afterwards.
  void fault() { fault_=true; latchStop("HARDWARE_FAULT","FW",StopMotorFault,"HARDWARE_FAULT"); }
  // HIL feedback loss is an operator-recoverable stop, not a hardware fault. It still halts and
  // refuses motion/ARM, but HILOFF clears it: a debugger pause must not require a power cycle, so it
  // writes neither `fault_` nor the e-stop latch.
  // Hardware faults (output failure, encoder invalid, driver nFAULT) keep using fault() above.
  void hilTimeout() {hilFault_=true;haltAll();}
  bool hilFaulted() const {return hilFault_;}
  // Authority loss, not a stop. Every path that means "the operator or the transport went away"
  // ends up here - a malformed frame, a HELLO from a reconnected client, a closed control socket,
  // an expired manual lease - and a finite goal keeps running through all of them, because none of
  // them is evidence that the goal should end. That is the point of the 2026-10-28 rework: the
  // previous single halt() made the *link*, not the command, decide when a 180 deg turn stopped,
  // and on this bench 3-10% packet loss cut every long turn into three to six pieces.
  void halt() {
    if(goalActive()) { lease_=false; speedMode_=false; countMode_=false; return; }
    haltAll();
  }
  // The real stop: everything, immediately, and the running goal is recorded as cut short so a
  // client that reconnects afterwards reads "STOPPED" rather than the previous goal's numbers.
  void haltAll() {
    countGate_.closeCalibration();
    if(wifiOwner_ && !blocked_) { if(epoch_<INT32_MAX) ++epoch_; else fault_=true; }
    left_=right_=0; lease_=false;goalLease_=false;finiteGoal_=false; blocked_=true; speedMode_=false; countMode_=false;
    yawMode_=false; yawHold_=false; yawRun_=false; yawArc_=false;
    recordGoal(false,"STOPPED");
    planCount_=0; planIndex_=0; goalKind_=GoalNone;
    if(!output_(0,0,-1)) fault_=true;
  }
  // An explicit RELEASE drops the session and, like every other authority loss, leaves a finite
  // goal alone: its own deadline is what bounds it, not the session that asked for it.
  void release() { if(session_ && source_>0)retired_[source_]=session_; halt(); session_=epoch_=seq_=0; wifiOwner_=false; source_=0; }
  // OTA is the one authority loss that must stop the wheels: the partition is about to be written
  // and the image that would have finished the goal is being replaced.
  void maintenance(bool active) { maintenance_=active; haltAll(); release(); }
  // Caller holds the controller mutex across this check and state transition.
  bool tryMaintenance() {
    if(outputsLive() || armed() || source()!=0) return false;
    maintenance(true);return true;
  }
  int source() const { return session_?source_:0; }
  // ---- self-sustaining goal leases ---------------------------------------
  // A 250 ms lease is the right authority for a manual DRIVE: the operator is watching, and a lost
  // link should stop the wheels. It is the wrong authority for "turn 180 deg" or "run 300 mm",
  // because those commands already name their own end. Requiring a renewal every 60 ms means the
  // link, not the goal, decides when the motion stops: on this bench a 10%-loss 3-300 ms link
  // expired the lease every few hundred milliseconds and the car visibly jerked along, stop-go,
  // for runs that the controller was driving correctly the whole time.
  //
  // So a goal with a defined end gets its own deadline, set when it is accepted and sized to the
  // motion it was asked for. Losing the link no longer stops it; STOP, a hardware fault, an IMU
  // that stops answering and the goal's own completion still do. Renewals extend it, which keeps
  // long goals alive, but they are no longer the thing that makes motion possible.
  //
  // `goalLease_` is deliberately not renewable by a different session, and it does not survive the
  // goal: halt() and yawFinished() clear it with everything else.
  static constexpr uint32_t GOAL_LEASE_MIN_MS = 1500;
  // A plan of eight motions over 50 cm is about 30 s of motion at the measured speeds; the bound has
  // to cover the longest thing the robot can actually be asked to do in one command (a 3 m walk or
  // an eight-segment square), and it is still a hard ceiling that a stuck goal cannot outlive.
  static constexpr uint32_t GOAL_LEASE_MAX_MS = 600000;
  static constexpr int MAX_SEGMENTS = 16;
  uint32_t goalDeadline() const { return goalDeadline_; }
  bool goalSelfSustaining() const { return goalLease_ && yawMode_; }
  void tick(uint32_t now) {
    now_=now;
    if(session_ && int32_t(now-lastOwnerAt_)>=1500) {
      // A goal running under its own deadline outlives the session that asked for it. The session is
      // retired rather than kept: keeping it would answer a reconnecting client OWNER_BUSY for the
      // whole length of its own goal, which is the opposite of "reconnect and read the result". What
      // survives is the goal; what dies is the authority to renew or to start something else.
      if(goalActive()) {
        if(source_>0) retired_[source_]=session_;
        session_=epoch_=seq_=0; wifiOwner_=false; source_=0; lease_=false;
      } else release();
    }
    // A self-sustaining goal is bounded by its own deadline, not by the renewals that used to keep
    // it alive. When that deadline passes the full stop runs, so there is still one stopping path.
    if (goalActive() && goalLease_) {
      // The reason is recorded on the goal, not just on the controller: "the deadline caught it" and
      // "the operator stopped it" are different facts, and a client reading GOALRESULT after the
      // fact has to be able to tell them apart.
      if(int32_t(now-goalDeadline_)>=0) { watchdogExpired_=true; yawAbort("GOAL_EXPIRED"); blocked_=true; return; }
    } else if (lease_ && int32_t(now-deadline_)>=0) { watchdogExpired_=true; halt(); }
    // A count goal must not outlive a latch or an expiry that happened after it was accepted. The
    // gate is re-evaluated every tick and closes through the same halt() as every other authority
    // loss, so there is no second cancellation path to keep in sync.
    if(countMode_ && !countGate_.allows(hil_)) halt();
    // A yaw goal has no second feedback source: if the probe stops answering, the loop would keep
    // steering on a frozen gyro frame. Close it here, in the same tick that owns the lease, so the
    // stop does not depend on the sketch's regulator task running.
    //
    // The output is cut on the first stale tick, but the goal is only abandoned after it has stayed
    // stale: a single gap in a 200 Hz stream is not a lost sensor, and treating it as one ended a
    // turn that had already reached 90.05 deg of 90. Stopping the wheels is the safe response to
    // being blind; throwing the goal away is only warranted if the blindness persists.
    if(yawMode_ && (!yawCheck_ || !yawCheck_())) {
      if(!yawStaleSince_) yawStaleSince_=now?now:1;
      if(left_||right_) if(!output_(0,0,-1)) fault_=true;
      if(uint32_t(now-yawStaleSince_)>=YAW_IMU_GRACE_MS) yawAbort("IMU_LOST");
    } else yawStaleSince_=0; }
  bool watchdogExpired() const { return watchdogExpired_; }
  bool armed() const { return enabled() && !blocked_ && !fault_; }
  bool faulted() const { return fault_; }
  // Read-only visibility for /api/status: whether the boot/OTA maintenance latch still holds.
  // Clearing it is still owned solely by serviceBootHealth() (BleRemote.h) and OTA completion.
  bool maintenanceActive() const { return maintenance_; }
  bool wifiOwner() const { return wifiOwner_; }
  int wheel() const { return wheel_; }
  int32_t session() const { return session_; }
  int32_t epoch() const { return epoch_; }
  uint32_t stopCounter() const { return stopCounter_; }
  bool retiredSession(int source,int32_t sid) const { return source>0 && source<4 && sid>0 && retired_[source]==sid; }
  // Whether any output could be moving right now. `armed()` is not that question: a plain HELLO
  // clears blocked_ and makes armed() true while every PWM is still zero. Boot health needs the
  // physical fact, not the authorization fact. (This is a semantic correction; it is not the
  // cause of the 2026-10-19 boot-window OTA_BUSY report, which came from clients reconnecting
  // inside the 10 s maintenance latch.)
  bool outputsLive() const { return lease_ || speedMode_ || countMode_ || yawMode_ || left_!=0 || right_!=0; }
  void releaseWifi() { if(source_==2)release(); }
  bool enabled() const { return enabled_ && !fault_ && !hilFault_; }
  int left() const { return left_; }
  int right() const { return right_; }
  Reply malformed() { halt(); return result(0,0,0,false,"MALFORMED"); }
  // Called under the same controller mutex as STOP and executeWifi.
  Reply executeWifiFenced(char* input,uint32_t now,int source,uint32_t expectedStopCounter,uint32_t expectedBoot,uint32_t currentBoot) {
    if(expectedBoot!=currentBoot) return result(0,0,0,false,"BOOT_CHANGED");
    if(stopCounter_!=expectedStopCounter) return result(0,0,0,false,"STOP_FENCE");
    return executeWifi(input,now,source);
  }
  Reply executeWifi(char* input,uint32_t now,int source=2) {
    // Motion carries a server-clock absolute expiry as the final token.
    // Strip it only after strict bounded decimal validation; old network buffers cannot renew.
    if(strstr(input," DRIVE ") || strstr(input," WHEEL ") || strstr(input," SPEED ") || strstr(input," SPEEDWHEEL ") || strstr(input," MOVECOUNTS ") || strstr(input," RENEWCOUNTS ") || strstr(input," HOLD ") || strstr(input," RENEWHOLD ")) {
      char* tail=strrchr(input,' '); uint32_t expiry=0; bool valid=tail && tail[1];
      if(valid) for(char* p=tail+1;*p;++p) { if(*p<'0'||*p>'9'||expiry>(UINT32_MAX-uint32_t(*p-'0'))/10) {valid=false;break;} expiry=expiry*10+uint32_t(*p-'0'); }
      int32_t remaining=int32_t(expiry-now);
      if(!valid || remaining<50 || remaining>250) return malformed();
      else {
        *tail=0; char* ttl=strrchr(input,' '); unsigned lease=0;
        bool ttlValid=ttl && ttl[1];
        if(ttlValid) for(char* p=ttl+1;*p;++p) {if(*p<'0'||*p>'9'||lease>500){ttlValid=false;break;}lease=lease*10+unsigned(*p-'0');}
        if(!ttlValid || lease<50 || lease>250) return malformed();
        else { snprintf(ttl+1,size_t(input+192-(ttl+1)),"%u",lease<unsigned(remaining)?lease:unsigned(remaining)); return execute(input,now,true,source,source==3); }
      }
    } else return execute(input,now,true,source,source==3);
  }
  Reply execute(char* line, uint32_t now, bool wifi=false,int source=3,bool serialW1=false) {
    tick(now); if(wifi && source==3 && !serialW1) source=2;
    // 24 tokens, not 12: a plan of eight motions is eleven tokens before any argument, and a frame
    // that is refused for arity would be refused for a reason the operator cannot see.
    char* t[24]; size_t n=0; char* cursor=line;
    while (*cursor) {
      if(n==24 || *cursor==' ') return malformed();
      t[n++]=cursor;
      while(*cursor && *cursor!=' ') ++cursor;
      if(*cursor) { *cursor++=0; if(!*cursor) return malformed(); }
    }
    int32_t s=0,e=0,q=0;
    if(n<5 || strcmp(t[0],wifi?"W1":"M1") || !number(t[1],s,true) || !number(t[2],e,true) || !number(t[3],q,true)) return malformed();
    const bool stop=strcmp(t[4],"STOP")==0;
    int32_t left=0,right=0,lease=0;
    bool singleSpeed=strcmp(t[4],"SPEEDWHEEL")==0;
    bool single=strcmp(t[4],"WHEEL")==0; int wheel=-1;
    if((single || singleSpeed) && n==8) { const char* names[]={"LF","LR","RF","RR"}; for(int i=0;i<4;++i) if(!strcmp(t[5],names[i])) wheel=i; }
    bool arm=!strcmp(t[4],"ARM");
    bool disarm=!strcmp(t[4],"DISARM");
    // ③ emergency stop and its single manual release; ② cancel-without-latch. ESTOP is stop-like on
    // purpose: any transport may send it, and it is never refused for session bookkeeping.
    bool estop=!strcmp(t[4],"ESTOP");
    bool clearStop=!strcmp(t[4],"CLEARSTOP");
    bool cancelGoalCmd=!strcmp(t[4],"CANCELGOAL");
    bool heartbeat=!strcmp(t[4],"HEARTBEAT"); bool releaseOwner=!strcmp(t[4],"RELEASE");
    bool takeover=!strcmp(t[4],"TAKEOVER");
    bool read=strcmp(t[4],"ENC")==0;
    bool commRead=strcmp(t[4],"COMMSTATUS")==0;
    bool sensorRead=!strcmp(t[4],"SENSORSTATUS");
    bool drive=strcmp(t[4],"DRIVE")==0;
    bool speed=strcmp(t[4],"SPEED")==0;
    bool telemetry=strcmp(t[4],"SPEEDSTATUS")==0;
    // Count goals are Wi-Fi-only on real hardware. HIL (hil_ set by HILON) may also use the
    // serial transport: no pin is driven and the qualification gate stays as it was. Serial
    // frames carry no expiry token — executeWifi() is the only path that strips one.
    bool countMove=(wifi||hil_) && !strcmp(t[4],"MOVECOUNTS");
    bool countRenew=(wifi||hil_) && !strcmp(t[4],"RENEWCOUNTS");
    // Gyro-referenced steering. Wi-Fi and serial both reach it for the same reason MOVECOUNTS does:
    // one command path, one set of epoch/sequence rules, no second motion surface to audit.
    bool yawHoldCmd=!strcmp(t[4],"HOLD");
    // TURN, RUNTO and RENEWTURN are gone (owner decision D-20261128-09): no production sender used
    // them, both motions exist as finite goals (ROT / MOVE / ARC / TASK), and ROT is not
    // lease-renewable. Every one of them now dies at the parser door as an unknown verb. HOLD keeps
    // its lease and its renewal verb, because "hold this bearing until I say stop" is not a finite
    // goal and is the only yaw command whose end the firmware cannot name.
    bool yawRenew=!strcmp(t[4],"RENEWHOLD");
    bool goalRead=!strcmp(t[4],"GOALSTATUS");
    // ---- finite-goal verbs ----------------------------------------------------------------------
    // ROT/MOVE/ARC/TASK are the 2026-10-28 spellings of "do this, then stop by yourself". They are
    // deliberately *not* in executeWifi()'s expiry-stripping list: they carry no lease, so there is
    // nothing to strip and nothing to renew. HOLD keeps its lease form untouched so existing bench
    // scripts and the App keep working against this image.
    bool goalRot=!strcmp(t[4],"ROT");
    bool goalMove=!strcmp(t[4],"MOVE");
    bool goalArc=!strcmp(t[4],"ARC");
    bool goalTask=!strcmp(t[4],"TASK");
    bool goalResultRead=!strcmp(t[4],"GOALRESULT");
    bool goalVerb=goalRot || goalMove || goalArc || goalTask;
    bool hilOn=!strcmp(t[4],"HILON");
    bool hilOff=!strcmp(t[4],"HILOFF");
    bool hilFeed=!strcmp(t[4],"HILFEED");
    bool gateOpen=!strcmp(t[4],"GATEOPEN");
    bool gateClose=!strcmp(t[4],"GATECLOSE");
    bool gateRead=!strcmp(t[4],"GATESTATUS") || !strcmp(t[4],"CALSTATUS");
    bool gateCal=!strcmp(t[4],"GATECAL");
    bool calWheel=!strcmp(t[4],"CALWHEEL"),calMode=!strcmp(t[4],"CALMODE"),calReset=!strcmp(t[4],"CALRESET");
    bool wheelMaskCmd=!strcmp(t[4],"WHEELMASK");
    int calIndex=-1;int32_t calValues[4]{};
    if(calWheel && n==10) {const char* names[]={"LF","LR","RF","RR"};for(int i=0;i<4;++i)if(!strcmp(t[5],names[i]))calIndex=i;}
    int32_t deltas[4]{},cps=0,goalSeq=0,hilValues[4]{},yawHeading=0,yawPwm=0,clearSeq=0;
    unsigned wheelMaskValue=0;
    int32_t goalArg1=0,goalArg2=kDefaultGoalPwm,goalArg3=kDefaultGoalPwm,goalId=0;
    Segment planSegs[MAX_SEGMENTS]; int planCount=0;
    const bool taskParsed=goalTask && parseTask(t,n,planSegs,planCount,goalId);
    // CLEARSTOP optionally carries the latch_seq the client observed. A malformed number is a
    // malformed frame; a well-formed one that names a different latch is answered below, so the
    // refusal is visible instead of silently clearing whatever latch is current.
    const bool clearStopValid=clearStop && (n==5 || (n==6 && number(t[5],clearSeq,true)));
    bool valid=(n==5 && (!strcmp(t[4],"HELLO") || stop || !strcmp(t[4],"STATUS") || read || telemetry || commRead || sensorRead || goalRead || arm || disarm || heartbeat || releaseOwner || takeover || hilOn || hilOff || gateOpen || gateClose || gateRead || gateCal || calReset || estop || cancelGoalCmd))
      || clearStopValid
      || (calWheel && n==10 && calIndex>=0 && number(t[6],calValues[0],true) && calValues[0]<=100000
          && number(t[7],calValues[1],true) && calValues[1]>=5 && calValues[1]<=500
          && number(t[8],calValues[2],true) && calValues[2]>=500 && calValues[2]<=2000
          && number(t[9],calValues[3],false) && calValues[3]>=0 && calValues[3]<=1)
      // WHEELMASK <token>: NONE / LF / LR / RF / RR / ALL / 0..15. NONE (== 0) puts all four
      // wheels back in service. This verb writes only the USER mask; it never clears the shadow
      // auto-suspicion report or the monitor's accumulated sampling state.
      || (wheelMaskCmd && n==6 && degraded::parseToken(t[5],wheelMaskValue))
      || (calMode && n==6 && number(t[5],calValues[0],false) && calValues[0]>=0 && calValues[0]<=1)
      || (hilFeed && n==9 && number(t[5],hilValues[0],false) && number(t[6],hilValues[1],false)
          && number(t[7],hilValues[2],false) && number(t[8],hilValues[3],false) && hilOffsets(hilValues))
      || (countMove && n==11 && number(t[5],deltas[0],false) && number(t[6],deltas[1],false)
          && number(t[7],deltas[2],false) && number(t[8],deltas[3],false) && number(t[9],cps,true)
          && number(t[10],lease,true) && lease>=50 && uint32_t(lease)<=maxLease_ && lease<=250
          && deltas[0]>=-20000 && deltas[0]<=20000 && deltas[1]>=-20000 && deltas[1]<=20000
          && deltas[2]>=-20000 && deltas[2]<=20000 && deltas[3]>=-20000 && deltas[3]<=20000 && cps<=2000)
      || (countRenew && n==7 && number(t[5],goalSeq,true) && number(t[6],lease,true) && lease>=50 && uint32_t(lease)<=maxLease_ && lease<=250)
      // ---- finite goals, lease-free -------------------------------------------------------------
      // The id is optional everywhere except TASK, where it is required because a multi-step plan is
      // the one command whose accidental repetition is both long and obvious.
      || (goalRot && (n==6 || n==7) && number(t[5],goalArg1,false) && goalArg1!=0
          && goalArg1>=-359 && goalArg1<=359 && (n==6 || number(t[6],goalId,false)))
      || (goalMove && (n==6 || n==7 || n==8) && number(t[5],goalArg1,false)
          && (goalArg1>=10 || goalArg1<=-10) && goalArg1>=-30000 && goalArg1<=30000
          && (n==6 || (n==8 && !strcmp(t[6],"AUTO")) ||
              (number(t[6],goalArg2,true) && goalArg2>=30 && goalArg2<=200))
          && (n!=8 || number(t[7],goalId,false)))
      || (goalArc && (n==7 || n==8 || n==9) && number(t[5],goalArg1,true) && goalArg1>=50 && goalArg1<=5000
          && number(t[6],goalArg2,false) && goalArg2!=0 && goalArg2>=-359 && goalArg2<=359
          // A negative PWM is a reverse arc. Omitted PWM means forward
          // at the same vetted ceiling as a default MOVE.
          && (n==7 || (n==9 && !strcmp(t[7],"AUTO")) ||
              (number(t[7],goalArg3,false) && goalArg3!=0 &&
               ((goalArg3>=30 && goalArg3<=200) || (goalArg3<=-30 && goalArg3>=-200))))
          && (n!=9 || number(t[8],goalId,false)))
      || (goalTask && taskParsed)
      || (goalResultRead && n==5)
      || (yawHoldCmd && n==8 && number(t[5],yawPwm,true) && yawPwm>=40 && yawPwm<=200
          && number(t[6],yawHeading,false) && yawHeading>=-1800 && yawHeading<=1800
          && number(t[7],lease,true) && lease>=50 && uint32_t(lease)<=maxLease_)
      || (yawRenew && n==7 && number(t[5],goalSeq,true) && number(t[6],lease,true) && lease>=50 && uint32_t(lease)<=maxLease_ && lease<=250)
      || (speed && n==8 && number(t[5],left,false) && number(t[6],right,false) && number(t[7],lease,true)
          && left>=-speedLimit_ && left<=speedLimit_ && right>=-speedLimit_ && right<=speedLimit_
          && lease>=50 && uint32_t(lease)<=maxLease_)
      || (singleSpeed && n==8 && wheel>=0 && number(t[6],left,false) && number(t[7],lease,true)
          && left>=-speedLimit_ && left<=speedLimit_ && lease>=50 && uint32_t(lease)<=maxLease_)
      || (drive && n==8 && number(t[5],left,false) && number(t[6],right,false) && number(t[7],lease,true)
          && left>=-255 && left<=255 && right>=-255 && right<=255 && lease>=50 && lease<=500 && uint32_t(lease)<=maxLease_)
      || (single && n==8 && wheel>=0 && number(t[6],left,false) && number(t[7],lease,true) && left>=-255 && left<=255 && lease>=50 && lease<=500 && uint32_t(lease)<=maxLease_);
    // ③ and ② are stop-like: they act before session, sequence and arity validation, because a stop
    // that is refused for bookkeeping is the worst answer this firmware could give. ESTOP is the
    // latch; CANCELGOAL cancels a target and leaves a manual arm alone; STOP/DISARM keep the
    // historic "stop whatever is running, never touch the latch" meaning.
    if(estop) latchStop("ESTOP",sourceToken(source),originForSource(source),"ESTOP");
    else if(stop || disarm) externalStop(originForSource(source),stop?"STOP":"DISARM");
    if(cancelGoalCmd) cancelGoal("CANCELGOAL");
    if(!valid){halt();return result(s,e,q,false,"RANGE_OR_COMMAND");}
    // STOP, DISARM, ESTOP and CANCELGOAL cannot be refused for bookkeeping reasons. The stop has
    // already happened above, so the output is cut whatever this returns; what is left is the
    // question of whether to answer. None of them needs the session, the epoch or the sequence: a
    // duplicated or replayed STOP is a second press of the same button, not an error.
    if(stop || disarm || estop || cancelGoalCmd) {
      if(e>epoch_) epoch_=e;        // never lowers the fence
      if(q>seq_) seq_=q;
      if(estop) return result(s,e,q,true,"ESTOP");
      if(cancelGoalCmd) return result(s,e,q,true,"CANCELGOAL");
      if(disarm) return result(s,e,q,true,"DISARM");
      // Clearing the arm is a privilege of the session that owns the robot, or of nobody owning it.
      // A STOP from a stranger is still honoured - that is the point of accepting it without a
      // session - but it must not hand the incumbent its motion authority back. This is the arm
      // gate, not the e-stop latch: STOP never clears the latch.
      if(!fault_ && source==3 && source_==3 && !wifiOwner_ && session_ && s==session_) blocked_=false;
      return result(s,e,q,true,"STOP");
    }
    if(sensorRead)return result(s,e,q,true,"SENSORSTATUS");
    if(gateRead)return result(s,e,q,true,"GATESTATUS");
    if(commRead)return result(s,e,q,true,"COMMSTATUS"); // Diagnostic query never changes any owner/sequence.
    if((read || telemetry || goalRead || !strcmp(t[4],"STATUS")) && (source!=source_ || s!=session_)) return result(s,e,q,true,read?"ENC":telemetry?"SPEEDSTATUS":goalRead?"GOALSTATUS":"STATUS");
    // A different transport may never take the motion session with a plain session/heartbeat/
    // status frame: a background reconnect or a heartbeat must not steal the control channel from an
    // operator who is driving. Connecting and diagnostics stay independent of ownership (telemetry is
    // broadcast, ENC/STATUS/COMMSTATUS are answered to any transport above), so switching owners is
    // only possible through an explicit TAKEOVER operation or after the incumbent session is gone.
    if(session_ && (source!=source_ || s!=session_) && !takeover && !goalVerb && !goalResultRead) return result(s,e,q,false,"OWNER_BUSY");
    if(maintenance_ && !stop && !read && !telemetry && !goalRead && strcmp(t[4],"STATUS")) return result(s,e,q,false,"OTA_BUSY");
    if(strcmp(t[4],"HELLO")==0 && n==5) {
      if(s==retired_[source])return result(s,e,q,false,"RETIRED_SESSION");
      if(source==source_ && s==session_ && (e<epoch_ || q<=seq_)) return result(s,e,q,false,"STALE");
      if(lease_)return result(s,e,q,false,"OWNER_ACTIVE");
      halt();
      session_=s; epoch_=e; seq_=q; source_=source; lastOwnerAt_=now; blocked_=wifi || finiteGoalActive(); wifiOwner_=wifi; watchdogExpired_=false;
      return result(s,e,q,!fault_,fault_?"HARDWARE_FAULT":"HELLO");
    }
    if(takeover) {
      if(s==retired_[source])return result(s,e,q,false,"RETIRED_SESSION");
      // Explicit, authorised hand-over of the motion session to this transport. `tick()` above already
      // halted any lease that had expired, so a lease that is still live really is running now: the
      // hand-over is refused and a reconnect racing a press cannot grab it. Once the lease has lapsed
      // the body is already stopping, so the hand-over can only apply to a stopped output.
      // An explicit takeover can replace a finite AI goal, but cannot steal a
      // live MANUAL or speed lease. The ordinary HELLO/reconnect path above
      // still leaves a finite goal running without interruption.
      if(lease_ && !finiteGoalActive()) return result(s,e,q,false,"OWNER_ACTIVE");
      // A rejected hand-over must not disturb the incumbent, so the epoch is validated before halt().
      // The winner states the epoch it will use; requiring e>=epoch_ keeps the safety epoch
      // monotonic across owners, and the reply carries that same epoch back so the client stays in
      // step. Retiring the old session id is what actually kills its in-flight commands.
      if(e<epoch_ || (source==source_ && s==session_ && q<=seq_)) return result(s,e,q,false,"STALE");
      if(session_ && (source!=source_ || s!=session_)) retired_[source_]=session_;
      if(finiteGoalActive()) yawFinished("MANUAL_PREEMPT");
      halt();
      session_=s; epoch_=e; seq_=q; source_=source; lastOwnerAt_=now; blocked_=true; wifiOwner_=wifi; watchdogExpired_=false;
      return result(s,e,q,!fault_,fault_?"HARDWARE_FAULT":"TAKEOVER");
    }
    // ---- finite goals: no session, no renewal, idempotent by id --------------------------------
    //
    // A goal is accepted from any transport that already authenticated at its own layer (the Wi-Fi
    // control socket checks the server-issued session id before this point, and serial is physical
    // access). It deliberately does not consume the session's epoch or sequence: it is not a lease
    // and must not be fenced by one, because a client that reconnects with a fresh session - or that
    // never had one at all, like a phone posting a single command - has to be able to say "walk 1 m"
    // once and then read what happened.
    if(goalVerb || goalResultRead) {
      if(maintenance_) return result(s,e,q,false,"OTA_BUSY");
      if(goalResultRead) return result(s,e,q,true,"GOALRESULT");
      // B4b-10: a finite goal is accepted without a session, but NOT by a second transport while
      // another transport owns a live control session. The old comment treated every goal frame as
      // already authenticated "at its own layer"; on the USB U1 channel and on a second BLE peer
      // there is no session check at all, so a local writer could preempt the operator. Same
      // transport (e.g. HTTP goal while the Wi-Fi socket owns) stays allowed: it is the same
      // authenticated link, and the App posts goals over HTTP while its WS session is live.
      if(session_ && source!=source_) return result(s,e,q,false,"OWNER_BUSY");
      if(!enabled()) {haltAll();return result(s,e,q,false,fault_?"HARDWARE_FAULT":"DISABLED");}
      // ③ The latch is reported after the more specific refusal on purpose: a latched board that is
      // also faulted says HARDWARE_FAULT, and a latched but healthy board says ESTOP_LATCHED.
      if(stopLatched_) return result(s,e,q,false,"ESTOP_LATCHED");
      // Idempotency first: a retry of a goal that is running or recently finished must be answered
      // with its state, never by starting it again. This is the one hazard a self-sustaining goal
      // creates - the client cannot tell "my frame was lost" from "the robot ignored me" - and the
      // id is the whole fix for it.
      if(goalMove) {planSegs[0]={GoalMove,goalArg1,goalArg2,0};planCount=1;}
      else if(goalRot) {planSegs[0]={GoalTurn,goalArg1,0,0};planCount=1;}
      else if(goalArc) {planSegs[0]={GoalArc,goalArg1,goalArg2,goalArg3};planCount=1;}
      // WP-C1 idempotent acceptance against the two states a reconciling client compares: the id
      // that is running now and the id that finished last. A repeat is answered with its state and
      // never enqueued again, even after the four-entry receipt ring has moved on (last_ still holds
      // the final numbers). A different plan under the same id is an ABA conflict, not a retry.
      if(goalId && (goalId==activeGoalId() || goalId==lastFinishedGoalId())) {
        const GoalResult* known=findGoal(goalId);
        const uint64_t signature=planSignature(planSegs,planCount);
        const bool samePlan=known?known->signature==signature:goalId==lastFinishedGoalId() && last_.signature==signature;
        if(!samePlan) return result(s,e,q,false,"GOAL_ID_CONFLICT");
        return result(s,e,q,true,goalActive()&&goalId==activeGoalId()?"GOAL_RUNNING":"GOAL_CACHED");
      }
      if(const GoalResult* known=findGoal(goalId)) {
        if(known->signature!=planSignature(planSegs,planCount)) return result(s,e,q,false,"GOAL_ID_CONFLICT");
        return result(s,e,q,true,!strcmp(known->reason,"RUNNING")?"GOAL_RUNNING":"GOAL_CACHED");
      }
      // B4b-03: the receipt ring is four deep, but a delayed retry can arrive after its entry has
      // been evicted. Remembering ids for a bounded window stops that retry from being executed as
      // a fresh motion. Same id + same plan = the old goal; same id + different plan = ABA conflict.
      if(const GoalHistoryEntry* older=findGoalHistory(goalId,now)) {
        if(older->signature!=planSignature(planSegs,planCount)) return result(s,e,q,false,"GOAL_ID_CONFLICT");
        return result(s,e,q,false,"GOAL_REPLAY_EXPIRED");
      }
      if(goalActive()) return result(s,e,q,false,"TARGET_ACTIVE");
      // Count and speed loops can own the wheels even when left_/right_ are zero.
      if(outputsLive()) return result(s,e,q,false,"OWNER_DRIVING");
      if(hil_) return result(s,e,q,false,"HIL_ACTIVE");
      if(!yawCheck_ || !yawCheck_()) {halt();return result(s,e,q,false,"IMU_UNAVAILABLE");}
      if(!output_(0,0,-1)) {fault();return result(s,e,q,false,"HARDWARE_FAULT");}
      // A finite goal is its own authorisation to move: it is bounded in distance, angle and time,
      // it was asked for on an authenticated channel, and requiring a separate ARM frame before it
      // is exactly the "continuous approval" this robot was drowning in. STOP, the hardware fault
      // latch, the IMU probe and the goal's own deadline are unchanged and still stop it.
      // A goal authorizes its own regulator only; it must not arm a separate manual session.
      blocked_=true; watchdogExpired_=false; lastOwnerAt_=now;
      if(!acceptGoal(planSegs,planCount,goalId,now)) {haltAll();return result(s,e,q,false,"GOAL_REJECTED");}
      return result(s,e,q,true,goalTask?"TASK":goalMove?"MOVE":goalArc?"ARC":"ROT");
    }
    if(s!=session_) return result(s,e,q,false,(s && s==retired_[source])?"RETIRED_SESSION":"SESSION");
    if(e!=epoch_ || q<=seq_) return result(s,e,q,false,"STALE");
    if(source!=source_) return result(s,e,q,false,"OWNER_BUSY");
    seq_=q; // Rejected fresh requests also consume sequence; never retry execution.
    // A single-wheel command that names an out-of-service wheel is refused before it can preempt a
    // goal or open the speed regulator: the wheel is held at zero, so "drive it" is not a real request.
    if((single || singleSpeed) && wheel>=0 && wheelDisabled(wheel)) return result(s,e,q,false,"WHEEL_DISABLED");
    if(releaseOwner) { release(); return result(s,e,q,true,"RELEASE"); }
    if(heartbeat) { lastOwnerAt_=now; return result(s,e,q,true,"HEARTBEAT"); }
    // ③ The only way out of an emergency stop: an authenticated owner asks for it, explicitly, once.
    // This sits after the session/epoch/sequence checks (so a stranger cannot release the latch) and
    // before every motion gate (so the answer is STOPCLEARED even when the board is also blocked).
    // Clearing it does not arm anything and does not resume the motion that was cut.
    if(clearStop) {
      lastOwnerAt_=now;   // an authenticated owner action: the session is demonstrably alive
      const char* why="NO_LATCH";
      const bool ok=clearStopLatch(why,n==6?clearSeq:0);
      return result(s,e,q,ok,why);
    }
    if(finiteGoalActive() && (arm || drive || speed || single || singleSpeed)) {
      // A validated, nonzero manual motion command is an explicit hand on
      // the joystick: cancel the AI goal first, then execute this frame.
      // Background ARM, neutral DRIVE and plain reconnect MUST NOT preempt.
      const bool manualIntent=(drive || speed || single || singleSpeed) &&
                              (left!=0 || right!=0);
      if(!manualIntent) return result(s,e,q,false,"TARGET_ACTIVE");
      yawFinished("MANUAL_PREEMPT");
      blocked_=false; // Authenticated active session now has manual authority.
    }
    if(hilOn || hilOff || hilFeed) {
      // Feedback-source switch, not motion: allowed while halted or unarmed so a bare board can
      // run HIL. It never creates a lease and never writes a target.
      // ③ HILON restores a feedback source and HILFEED keeps a simulated loop alive: neither is a
      // motion authorisation, but both are refused while the latch is on. HILOFF stays reachable -
      // refusing to leave HIL is the one thing an emergency stop must never do to the operator.
      if(stopLatched_ && !hilOff) return result(s,e,q,false,"ESTOP_LATCHED");
      lastOwnerAt_=now;
      if(!hilOutput_) {halt();return result(s,e,q,false,"HIL_UNAVAILABLE");}
      if(hilOn) {
        if(outputsLive()) {halt();return result(s,e,q,false,"TARGET_ACTIVE");}
        if(!hilOutput_(0,hilValues)) {halt();return result(s,e,q,false,"HIL_FAILED");}
        hil_=true;hilFault_=false;return result(s,e,q,true,"HILON");
      }
      if(hilOff) {
        if(yawMode_) return result(s,e,q,false,"TARGET_ACTIVE");
        // Never restore the real encoders underneath a live loop.
        if(lease_ || speedMode_ || countMode_) halt();
        if(!hilOutput_(1,hilValues)) {halt();return result(s,e,q,false,"HIL_FAILED");}
        hil_=false;hilFault_=false;return result(s,e,q,true,"HILOFF");
      }
      if(!hil_) {halt();return result(s,e,q,false,"HIL_OFF");}
      if(!hilOutput_(2,hilValues)) {halt();return result(s,e,q,false,"HIL_TIMEOUT");}
      return result(s,e,q,true,"HILFEED");
    }
    if(arm) { if(hilFault_) return result(s,e,q,false,"HIL_TIMEOUT"); if(!enabled()) return result(s,e,q,false,"DISABLED_OR_FAULT"); if(stopLatched_) return result(s,e,q,false,"ESTOP_LATCHED"); blocked_=false; watchdogExpired_=false; lastOwnerAt_=now; return result(s,e,q,true,"ARM"); }
    if(read) return result(s,e,q,true,"ENC");
    if(wheelMaskCmd) {
      if(!wheelMaskSet_) return result(s,e,q,false,"WHEELMASK_UNAVAILABLE");
      // Reconfiguring which wheels are in service under a live motion would leave the output and the
      // mask disagreeing for a cycle, so it is only taken from a stopped chassis.
      if(outputsLive()) return result(s,e,q,false,"TARGET_ACTIVE");
      // Drop the physical outputs to zero first, then persist, so a wheel that is being disabled is
      // already coasting by the time the mask changes. NONE persists 0 and re-enables all four wheels.
      if(!output_(0,0,-1)) {fault();return result(s,e,q,false,"HARDWARE_FAULT");}
      if(!wheelMaskSet_(wheelMaskValue)) return result(s,e,q,false,"WHEELMASK_SAVE_FAILED");
      lastOwnerAt_=now; // Setting the mask does not arm the robot; it only changes which wheels exist.
      return result(s,e,q,true,"WHEELMASK");
    }
    // Count-goal gate: the operator opens it at the bench once the wheels are calibrated.
    //
    // Deliberately modelled on HILON/HILOFF rather than a separate HTTP surface: GOALSTATUS and
    // MOVECOUNTS are command-path reads already reachable from serial, Wi-Fi and BLE, so putting the
    // switch here makes all three transports work with no second entry point to audit. The epoch and
    // sequence checks above still apply, so the switch is authenticated like any other command.
    //
    // Opening is refused while motion is live and the refusal reason is whatever the installed
    // precondition check says, because a stored "true" that disagrees with the calibration is
    // exactly the failure mode the gate exists to prevent.
    if(calWheel || calMode || calReset) {
      // ③ Wheel calibration moves the wheels and CALMODE changes what they are allowed to do; a
      // latched board refuses both. CALRESET only clears stored calibration, so it stays available.
      if(stopLatched_ && !calReset) return result(s,e,q,false,"ESTOP_LATCHED");
      // Calibrating a wheel that is out of service would write a measurement for hardware that is not
      // turning; refuse it rather than store a number nothing can be checked against.
      if(calWheel && calIndex>=0 && wheelDisabled(calIndex)) return result(s,e,q,false,"WHEEL_DISABLED");
      if(outputsLive())return result(s,e,q,false,"TARGET_ACTIVE");
      const char* why="CALIBRATION_UNAVAILABLE";
      const bool ok=calibrationOutput_ && calibrationOutput_(t[4],calIndex,calValues,why);
      if(ok) {const char* ignored;setCountGate(false,ignored);}
      return result(s,e,q,ok,why);
    }
    if(gateCal) {const char* why="REFUSED";bool ok=setCalibrationGate(why);return result(s,e,q,ok,why);}
    if(gateOpen || gateClose) {
      // ③ Opening the qualification gate is a motion authorisation; closing it is safety-direction.
      if(stopLatched_ && gateOpen) return result(s,e,q,false,"ESTOP_LATCHED");
      if(gateOpen && (countMode_ || lease_ || speedMode_)) {halt();return result(s,e,q,false,"TARGET_ACTIVE");}
      const char* why="REFUSED";
      const bool ok=setCountGate(gateOpen,why);
      // A refused open must leave the gate closed; setCountGate() already guarantees that, and the
      // halt() below makes the closed state effective for a goal that was somehow still running.
      if(!ok && countMode_) halt();
      return result(s,e,q,ok,why);
    }
    if(goalRead)return result(s,e,q,true,"GOALSTATUS");
    if(telemetry)return result(s,e,q,true,"SPEEDSTATUS");
    if(strcmp(t[4],"STATUS")==0 && n==5) return result(s,e,q,true,"STATUS");
    if(hilFault_) {halt();return result(s,e,q,false,"HIL_TIMEOUT");}
    if(!enabled()) { halt(); return result(s,e,q,false,fault_?"HARDWARE_FAULT":"DISABLED"); }
    // ③ Everything below this line can move the carriage or authorise it to move. The latch is
    // checked here, after the more specific hardware/authority refusals and before the generic
    // HALTED, so the operator reads "the e-stop is still latched" and not "you have not armed".
    if(stopLatched_) return result(s,e,q,false,"ESTOP_LATCHED");
    if(blocked_) return result(s,e,q,false,"HALTED");
    lastOwnerAt_=now;
    if(countMove || countRenew) {
      // Runtime qualification instead of the old compile-time constant. The refusal names the exact
      // obstacle so the operator can tell "you did not calibrate" from "the board is faulted"
      // without reading this source file.
      if(!countGate_.allows(hil_)) {
        halt();return result(s,e,q,false,countGate_.refusal());
      }
      if(!countOutput_ || !countRenew_) {halt();return result(s,e,q,false,"TARGET_UNAVAILABLE");}
      if(countMove) {
        if(countGate_.calibrating()) {
          bool bounded=cps>=25 && cps<=600;
          for(int32_t d:deltas)bounded=bounded && d>=-3000 && d<=3000;
          if(!bounded){halt();return result(s,e,q,false,"CALIBRATION_LIMIT");}
        }
        if(speedMode_ || yawMode_) {halt();return result(s,e,q,false,"TARGET_ACTIVE");}
        if(!output_(0,0,-1)) {fault();return result(s,e,q,false,"HARDWARE_FAULT");}
        if(!countOutput_(deltas,cps,s,e,q,now)) {halt();return result(s,e,q,false,"TARGET_UNAVAILABLE");}
        countMode_=speedMode_=true;left_=right_=0;wheel_=-1;
      } else if(!countMode_ || !countRenew_(goalSeq)) {halt();return result(s,e,q,false,"TARGET_LOST");}
      deadline_=now+uint32_t(lease);lease_=true;++leaseGeneration_;
      return result(s,e,q,true,countMove?"MOVECOUNTS":"RENEWCOUNTS");
    }
    if(countMode_) {halt();return result(s,e,q,false,"TARGET_ACTIVE");}
    if(yawRenew) {
      // Renewal is the only thing that keeps a multi-second turn alive, exactly like RENEWCOUNTS.
      // A renewal for a goal that already finished is TARGET_LOST rather than silently accepted:
      // the client must learn that the turn ended, not keep refreshing a dead loop.
      if(!yawMode_ || goalSeq!=yawGoalSeq_) {halt();return result(s,e,q,false,"TARGET_LOST");}
      deadline_=now+uint32_t(lease);lease_=true;
      return result(s,e,q,true,"RENEWHOLD");
    }
    if(yawHoldCmd) {
      if(yawMode_) {halt();return result(s,e,q,false,"TARGET_ACTIVE");}
      // No gyro, no yaw goal. The probe is the same one tick() uses, so "accepted" and "still
      // allowed" can never disagree.
      if(!yawCheck_ || !yawCheck_()) {halt();return result(s,e,q,false,"IMU_UNAVAILABLE");}
      if(!output_(0,0,-1)) {fault();return result(s,e,q,false,"HARDWARE_FAULT");}
      // HOLD is a hold: one steering path, one plant model, one renewal verb. It has no end, so it
      // keeps the plain lease instead of a goal deadline - a lost operator must stop it.
      yawMode_=true;yawHold_=true;yawRun_=false;
      yawAbsolute_=false;yawTurnDirection_=1;
      yawTargetDeg_=float(yawHeading)/10.0f;
      yawTargetRate_=0.0f;
      yawBasePwm_=int(yawPwm);
      yawTargetCounts_=0;
      yawGoalSeq_=q;yawReason_="ACCEPTED";
      left_=right_=0;wheel_=-1;
      deadline_=now+uint32_t(lease);lease_=true;++leaseGeneration_;
      planCount_=0; planIndex_=0; goalKind_=GoalNone; goalLease_=false;
      return result(s,e,q,true,"HOLD");
    }
    if(speed || singleSpeed) {
      // Both transports may drive the closed loop (owner decision 2026-10-14). Hardware qualification
      // is unchanged and still comes from the speed callback: encoder validity, fault, enabled and ARM
      // all gate it exactly as before, so this is a transport-parity change only.
      if(yawMode_) {halt();return result(s,e,q,false,"TARGET_ACTIVE");}
      if(!speedOutput_) {halt();return result(s,e,q,false,"SPEED_UNAVAILABLE");}
      if(!speedMode_ && !output_(0,0,-1)) {fault();return result(s,e,q,false,"HARDWARE_FAULT");}
      if(!speedOutput_(left,right,wheel)) {halt();return result(s,e,q,false,"SPEED_UNAVAILABLE");}
      speedMode_=true;wheel_=wheel;left_=left;right_=right;
      if(singleSpeed) {left_=wheel<2?left:0;right_=wheel>=2?left:0;}
      deadline_=now+uint32_t(lease);lease_=true;++leaseGeneration_;
      return result(s,e,q,true,singleSpeed?"SPEEDWHEEL":"SPEED");
    }
    if(speedMode_) {if(!output_(0,0,-1)) {fault();return result(s,e,q,false,"HARDWARE_FAULT");}speedMode_=false;}
    // A manual DRIVE preempts a yaw goal the same way it preempts the speed loop: explicitly, with
    // the output rewritten by this frame, never by leaving the regulator to fight it.
    if(yawMode_) yawFinished("DRIVE_PREEMPT");
    // ① A neutral DRIVE is the gesture end: the operator released the stick. It stops the output
    // and the manual lease and deliberately does not touch the arm, the session or the latch.
    if(!single && left==0 && right==0) { endGesture(); return result(s,e,q,true,"DRIVE"); }
    wheel_=wheel;
    left_=bounded(left); right_=bounded(right);
    if(single) { right_=wheel>=2?left_:0; left_=wheel<2?left_:0; }
    if(!output_(left_,right_,wheel)) { fault(); return result(s,e,q,false,"HARDWARE_FAULT"); }
    if(!lease_ && (left_||right_)) ++leaseGeneration_;
    deadline_=now+uint32_t(lease); lease_=left_!=0 || right_!=0; // Neutral releases output without revoking manual ARM.
    return result(s,e,q,true,single?"WHEEL":"DRIVE");
  }
private:
  // ---- plan storage and the result ring ---------------------------------------------------------
  Segment plan_[MAX_SEGMENTS]{};
  uint8_t planCount_=0, planIndex_=0;
  GoalKind goalKind_=GoalNone;
  int32_t goalId_=0;
  uint32_t goalExecutionToken_=0; // advances once per accepted task, not per HELLO
  bool goalOk_=true;
  GoalResult ring_[4]{};
  int8_t ringHead_=-1, activeRing_=-1;
  GoalHistoryEntry goalHistory_[kGoalHistory]{}; uint8_t goalHistoryNext_=0;
  GoalResult last_{};
  int32_t travel_=0; float errDeg_=0, distErrMm_=0; uint32_t elapsed_=0, now_=0, goalStartedAt_=0;

  // Wall-clock budget for one motion, sized to the motion rather than to a guess. Deliberately
  // generous: it exists to catch a car that is stuck or a regulator that stopped, not to race the
  // controller. The regulator's own per-mode timeout is the tighter bound.
  static uint32_t budgetFor(const Segment& s) {
    switch(s.kind) {
      case GoalTurn: {
        const int32_t deg = s.a<0?-s.a:s.a;
        return uint32_t(4000 + int64_t(deg)*50);                 // 20 dps worst case
      }
      case GoalMove: {
        const int32_t mm = s.a<0?-s.a:s.a;
        return uint32_t(1500 + int64_t(mm)*25);                  // ~40 mm/s worst case
      }
      case GoalArc: {
        const int32_t deg = s.b<0?-s.b:s.b;
        const int64_t len = int64_t(deg)*int64_t(s.a)*1745/100000; // |deg| * r (mm), pi/180
        return uint32_t(2000 + len*25);
      }
      default: return 4000;
    }
  }
  // Point the controller's yaw state at the segment at planIndex_. This is the only place that
  // decides what a goal means, so a single ROT and the third motion of a TASK arrive at the
  // regulator by the same door.
  void applySegment(uint32_t now) {
    const Segment& sg=plan_[planIndex_];
    goalKind_=GoalKind(sg.kind);
    // B4b-01: every accepted segment gets a fresh yaw goal number. The sketch starts a regulator
    // from (yawGoalSeq(), epoch()), and before this line a ROT/MOVE/ARC left the number untouched,
    // so a goal accepted right after a STOP could continue the previous goal's regulator (its
    // target, its integrator, its step budget) instead of beginning its own motion. The epoch is
    // not a substitute: haltAll() only advances it for an armed Wi-Fi owner.
    if(yawGoalGen_>=INT32_MAX-1) yawGoalGen_=0;
    yawGoalSeq_=++yawGoalGen_;
    yawMode_=true; yawHold_=false; yawRun_=false; yawArc_=false; yawAbsolute_=false; yawRelative_=false;
    yawTurnDirection_=1; yawTargetRate_=45.0f; yawBasePwm_=0; yawTargetCounts_=0; yawTargetDeg_=0;
    left_=right_=0; wheel_=-1;
    if(sg.kind==GoalTurn) {
      yawTargetDeg_=float(sg.a); yawTargetRate_=45.0f; yawTurnDirection_=sg.a>0?1:-1;
    } else if(sg.kind==GoalMove) {
      yawRun_=true; yawHold_=true; yawRelative_=true;
      // The base PWM carries the direction, exactly as a signed pwm does: the regulator's
      // profile and arrival test are written on a positive magnitude and apply the sign once.
      yawBasePwm_=sg.a>0?sg.b:-sg.b;
      yawTargetCounts_=int32_t(lroundf(float(sg.a)*COUNTS_PER_MM));
    } else if(sg.kind==GoalArc) {
      yawRun_=true; yawHold_=true; yawArc_=true; yawRelative_=true;
      yawBasePwm_=sg.c; yawTargetDeg_=float(sg.b);
      // Arc length in counts is the termination test; the angle is what the regulator steers to.
      // The sign of the counts is the direction of *travel*, which is the sign of the base PWM - not
      // the sign of the sweep. Tying it to the sweep made a right-hand arc (deg<0, pwm>0) run
      // backwards, which is the kind of thing that only shows up when someone finally asks for one.
      const float lenMm=fabsf(float(sg.b))*0.01745329f*float(sg.a);
      const int32_t counts=int32_t(lroundf(lenMm*COUNTS_PER_MM));
      yawTargetCounts_=(sg.c>0?counts:-counts);
    }
    yawReason_="ACCEPTED";
    deadline_=now+250; lease_=false;   // the goal's own deadline governs, not a renewal lease
  }
  // Compact deterministic fingerprint for idempotent goal retries: the same id with
  // different physical segments must not silently reuse a previous receipt.
  void recordGoalHistory(int32_t id,uint64_t signature,uint32_t now) {
    if(id==0 || !signature) return;
    for(int i=0;i<kGoalHistory;++i)
      if(goalHistory_[i].id==id) {goalHistory_[i].signature=signature;goalHistory_[i].at=now;return;}
    goalHistory_[goalHistoryNext_%kGoalHistory]={id,signature,now};
    goalHistoryNext_=uint8_t((goalHistoryNext_+1)%kGoalHistory);
  }
  static uint64_t planSignature(const Segment* segs,int count) {
    uint64_t hash=14695981039346656037ULL;
    auto mix=[&hash](uint32_t v) {for(int i=0;i<4;++i){hash^=uint8_t(v>>(i*8));hash*=1099511628211ULL;}};
    mix(uint32_t(count));
    for(int i=0;i<count;++i){mix(uint32_t(segs[i].kind));mix(uint32_t(segs[i].a));mix(uint32_t(segs[i].b));mix(uint32_t(segs[i].c));}
    return hash;
  }
  // Save each actually executed segment, not an inferred result for merged source steps.
  void recordSegment(bool ok,const char* why) {
    if(activeRing_<0 || planIndex_>=planCount_ || planIndex_>=MAX_SEGMENTS) return;
    GoalResult& goal=ring_[activeRing_];
    if(goal.recorded>planIndex_) return;
    const Segment& seg=plan_[planIndex_];
    GoalSegmentResult& item=goal.detail[planIndex_];
    item.kind=seg.kind; item.ok=ok; item.elapsedMs=elapsed_;
    item.headingErrorDeg=errDeg_;
    if(seg.kind==GoalTurn) {
      item.target=float(seg.a); item.achieved=item.target-errDeg_; item.error=errDeg_;
    } else if(seg.kind==GoalMove) {
      item.target=float(seg.a); item.achieved=float(travel_)/COUNTS_PER_MM;
      item.error=item.achieved-item.target;
    } else if(seg.kind==GoalArc) {
      item.target=fabsf(float(seg.b))*0.01745329252f*float(seg.a);
      item.achieved=fabsf(float(travel_))/COUNTS_PER_MM;
      item.error=item.achieved-item.target;
    }
    snprintf(item.reason,sizeof item.reason,"%s",why?why:"NONE");
    goal.recorded=uint8_t(planIndex_+1);
    if(ok) ++goal.completed;
    else if(!goal.failedSegment) goal.failedSegment=uint8_t(planIndex_+1);
  }
  // Latch the result of the goal that just ended. Called exactly once per goal: from yawFinished()
  // on a normal end, and from haltAll() on a STOP, which is why the ring entry is written at
  // acceptance and rewritten in place rather than appended.
  void recordGoal(bool ok,const char* why) {
    if(activeRing_<0) return;
    GoalResult& r=ring_[activeRing_];
    if(r.recorded<=planIndex_) recordSegment(ok && goalOk_,why);
    const Segment& sg=plan_[planIndex_<planCount_?planIndex_:0];
    r.ok=ok && goalOk_; r.elapsedMs=uint32_t(now_-goalStartedAt_); r.at=now_;
    if(goalKind_==GoalTurn) {
      r.target=float(sg.a); r.achieved=r.target-errDeg_; r.error=errDeg_; r.headingErrorDeg=errDeg_;
    } else if(goalKind_==GoalMove) {
      r.target=float(sg.a); r.achieved=float(travel_)/COUNTS_PER_MM;
      r.error=r.achieved-r.target; r.headingErrorDeg=errDeg_;
    } else if(goalKind_==GoalArc) {
      const float lenMm=fabsf(float(sg.b))*0.01745329f*float(sg.a);
      r.target=lenMm; r.achieved=fabsf(float(travel_))/COUNTS_PER_MM;
      r.error=r.achieved-lenMm; r.headingErrorDeg=errDeg_;
    }
    snprintf(r.reason,sizeof r.reason,"%s",why?why:"NONE");
    last_=r;
    activeRing_=-1;
  }
  // Bookkeeping shared by every finite goal: the plan's extent, the deadline sized from the plan,
  // and the ring entry the client will read afterwards. Kept separate from acceptGoal() so the
  // execution path has one place to write the receipt and the caller has one place to shape a plan.
  void armGoalRing(int count,int32_t id,uint32_t budget,uint32_t now) {
    // A renewed/retired session must not restart a still-running regulator.
    if(++goalExecutionToken_==0) ++goalExecutionToken_;
    finiteGoal_=false; planCount_=uint8_t(count); planIndex_=0; goalId_=id; goalOk_=true;
    goalStartedAt_=now;
    goalKind_=GoalKind(plan_[0].kind);
    if(budget<GOAL_LEASE_MIN_MS) budget=GOAL_LEASE_MIN_MS;
    if(budget>GOAL_LEASE_MAX_MS) budget=GOAL_LEASE_MAX_MS;
    goalDeadline_=now+budget; goalLease_=true;
    ringHead_=int8_t((ringHead_+1)&3); activeRing_=ringHead_;
    ring_[ringHead_]=GoalResult{};
    ring_[ringHead_].id=id; ring_[ringHead_].kind=GoalKind(plan_[0].kind);
    ring_[ringHead_].execution=goalExecutionToken_;
    ring_[ringHead_].segments=uint8_t(count); ring_[ringHead_].at=now;
    ring_[ringHead_].signature=planSignature(plan_,count);
    recordGoalHistory(id,ring_[ringHead_].signature,now);
    snprintf(ring_[ringHead_].reason,sizeof ring_[ringHead_].reason,"RUNNING");
    travel_=0; errDeg_=0; distErrMm_=0; elapsed_=0;
  }
  bool acceptGoal(const Segment* segs,int count,int32_t id,uint32_t now) {
    if(count<1 || count>MAX_SEGMENTS) return false;
    for(int i=0;i<count;++i) {
      plan_[i]=segs[i];
      if(plan_[i].kind!=GoalTurn && plan_[i].kind!=GoalMove && plan_[i].kind!=GoalArc) return false;
    }
    uint64_t budget=0;
    for(int i=0;i<count;++i) budget+=budgetFor(segs[i]);
    if(budget>GOAL_LEASE_MAX_MS) return false; // Host must batch; never truncate time.
    armGoalRing(count,id,uint32_t(budget),now);
    finiteGoal_=true;
    applySegment(now);
    return true;
  }
  CountGate countGate_;CalibrationOutput calibrationOutput_=nullptr;
  CountOutput countOutput_=nullptr;CountRenew countRenew_=nullptr;bool countMode_=false;
  HilOutput hilOutput_=nullptr;bool hil_=false,hilFault_=false;
  SpeedOutput speedOutput_=nullptr;int speedLimit_=5000;bool speedMode_=false;
  YawCheck yawCheck_=nullptr;
  WheelMaskGet wheelMaskGet_=nullptr; WheelMaskSet wheelMaskSet_=nullptr;
  bool yawMode_=false,yawHold_=false,yawRun_=false;
  bool yawAbsolute_=false;
  // ARC is a run whose target heading advances with distance; RELATIVE means "keep the heading you
  // had", which is what makes MOVE need no heading argument on the wire.
  bool yawArc_=false,yawRelative_=false;
  int yawTurnDirection_=1;
  float yawTargetDeg_=0,yawTargetRate_=0;
  int yawBasePwm_=0;
  int32_t yawTargetCounts_=0;
  // Monotonic source of yaw goal numbers for finite goals. Separate from the client's own frame
  // sequence: yawGoalSeq_ doubles as the renewal key for HOLD, so it must not borrow a number a
  // client could send.
  int32_t yawGoalGen_=0;
  int32_t yawGoalSeq_=0;
  const char* yawReason_="NONE";
  uint32_t yawAborts_=0;
  bool watchdogExpired_=false; bool wifiOwner_=false; int wheel_=-1;
  uint32_t stopCounter_=0; int32_t retired_[4]{}; int source_=0; uint32_t lastOwnerAt_=0; bool maintenance_=false;
  // WP-C1 stop attribution: the last counted stop's path, origin, caller detail and boot-relative
  // uptime. Before any stop the value is BOOT_INIT/LATCH_STOP/NONE/0, which the uptime field makes
  // unambiguous.
  StopOrigin lastStopOrigin_=StopBootInit; StopPath lastStopPath_=StopPathLatch;
  uint32_t lastStopUptimeMs_=0;
  static constexpr size_t kStopDetailChars=24;
  char lastStopDetail_[kStopDetailChars]="NONE";
  uint32_t leaseGeneration_=0;
  Output output_; bool enabled_=false,fault_=false,blocked_=true,lease_=false;
  // ③ The e-stop latch. Separate from `blocked_` (the arm gate) and from `fault_` (the permanent
  // hardware latch) because those two are cleared by ARM and a power cycle respectively, while this
  // one is cleared only by clearStopLatch() - an explicit operator command.
  bool stopLatched_=false; const char* stopLatchReason_="NONE";
  // Latch identity, persisted with the record. `latchSeq_` moves only on a latch *event*, the source
  // is a short token (the transport for an operator ESTOP, "FW" for guard/fault paths) and
  // `latchAtMs_` is the boot-relative millis of that event - STATUS pairs it with `boot`, so a
  // record restored after a reboot is not mistaken for "just now".
  uint32_t latchSeq_=0,latchAtMs_=0;
  static constexpr size_t kLatchSourceChars=12;
  char latchSource_[kLatchSourceChars]="NONE";
  StationaryCheck stationaryCheck_=nullptr;
  LatchStore latchSave_=nullptr; LatchLoad latchLoad_=nullptr;
  int ceiling_,minimum_,left_=0,right_=0;
  uint32_t maxLease_,deadline_=0;
  // Independent deadline for a goal that ends itself (ROT / MOVE / ARC / TASK). See tick().
  bool goalLease_=false,finiteGoal_=false; uint32_t goalDeadline_=0;
  int32_t session_=0,epoch_=0,seq_=0;
  uint32_t yawStaleSince_=0;
  // BLE and Wi-Fi share the same configured chassis PWM ceiling.
  int bounded(int value) const { int sign=value<0?-1:1; int a=value<0?-value:value; int limit=ceiling_; if(a && a<minimum_) a=minimum_; if(a>limit) a=limit; return sign*a; }
  Reply result(int32_t s,int32_t e,int32_t q,bool ok,const char* reason) const { return {s,e,q,ok,reason,left_,right_,enabled()}; }
  // Bounded copy: the sketch owns the static source token, and a NVS string may be shorter than the
  // buffer, so the controller keeps its own copy instead of a pointer into another task's storage.
  void setLatchSource(const char* source) {
    snprintf(latchSource_,sizeof latchSource_, "%s",(source&&*source)?source:"FW");
  }
  // Attribution for the latch record: the owner ids this firmware already uses (1 BLE, 2 Wi-Fi,
  // 3 serial/USB CDC). Short tokens on purpose - they travel in STATUS and in the LATCH_SET log.
  static const char* sourceToken(int source) {
    switch(source) {case 1:return "BLE";case 2:return "WIFI";case 3:return "SERIAL";default:return "FW";}
  }
  // The link a command frame arrived on, in the verdict's origin vocabulary. One command funnel
  // serves all three transports; this is the only place that knows which one framed this STOP.
  static StopOrigin originForSource(int source) {
    switch(source) {case 1:return StopBleCmd;case 2:return StopWifiHttp;case 3:return StopUsbCmd;default:return StopUsbCmd;}
  }
  void recordStop(StopPath path,StopOrigin origin,const char* detail) {
    lastStopPath_=path; lastStopOrigin_=origin; lastStopUptimeMs_=now_;
    snprintf(lastStopDetail_,sizeof lastStopDetail_, "%s",(detail&&*detail)?detail:"NONE");
  }
  static bool hilOffsets(const int32_t values[4]) {
    for(int i=0;i<4;++i) if(values[i]<-100000000 || values[i]>100000000) return false;
    return true;
  }
  static bool number(const char* text,int32_t& out,bool positive) {
    bool negative=false; if(*text=='-') {negative=true; ++text;} if(!*text) return false;
    uint32_t v=0;
    while(*text) { if(*text<'0'||*text>'9') return false; uint32_t d=uint32_t(*text++-'0'); if(v>(uint32_t(INT32_MAX)-d)/10) return false; v=v*10+d; }
    if(positive && (negative || v==0)) return false;
    out=negative?-int32_t(v):int32_t(v); return true;
  }
  // Inline integer scanner for the compact segment tokens. It shares number()'s strictness - digits
  // only, one optional sign, no whitespace - because these arrive inside a control frame that has
  // already been validated once.
  static bool scanInt(const char*& p,int32_t& out) {
    bool negative=false; if(*p=='-'){negative=true;++p;}
    if(*p<'0'||*p>'9') return false;
    int64_t v=0;
    while(*p>='0'&&*p<='9') {v=v*10+(*p++-'0'); if(v>INT32_MAX) return false;}
    out=int32_t(negative?-v:v); return true;
  }
  // A plan is written as a list of one-token motions:
  //   T<deg>            rotate         e.g. T-90
  //   M<mm>[/<pwm>]     drive          e.g. M1000, M-500/60
  //   A<r>/<deg>[/<pwm>] arc            e.g. A500/90, A500/90/60
  // One token per motion; 16-step tasks use a larger bounded frame.
  static bool scanSegment(const char* s,Segment& seg) {
    const char kind=*s++;
    if(kind!='T' && kind!='M' && kind!='A') return false;
    int32_t a=0,b=0,c=0;
    if(!scanInt(s,a)) return false;
    if(kind=='T') {
      if(*s || a==0 || a<-359 || a>359) return false;
      seg={GoalTurn,a,0,0}; return true;
    }
    if(kind=='M' && *s=='\0' && (a>=10 || a<=-10) && a>=-30000 && a<=30000) {
      seg={GoalMove,a,kDefaultGoalPwm,0}; return true;
    }
    if(*s++!='/') return false;
    if(!scanInt(s,b)) return false;
    if(kind=='M') {
      if(*s || a==0 || a<-30000 || a>30000 || b<30 || b>200) return false;
      seg={GoalMove,a,b,0}; return true;
    }
    if(kind=='A' && *s=='\0' && a>=50 && a<=5000 &&
       b!=0 && b>=-359 && b<=359) {
      seg={GoalArc,a,b,kDefaultGoalPwm}; return true;
    }
    if(*s++!='/') return false;
    if(!scanInt(s,c)) return false;
    if(*s || a<50 || a>5000 || b==0 || b<-359 || b>359 || !((c>=30 && c<=200)||(c<=-30 && c>=-200))) return false;
    seg={GoalArc,a,b,c}; return true;
  }
  // TASK <id> <n> <seg>... - the id is mandatory here because a plan is the one command whose
  // accidental repetition is both long and visible.
  static bool parseTask(char** t,size_t n,Segment* segs,int& count,int32_t& id) {
    count=0;
    if(n<8) return false;
    if(!number(t[5],id,false) || id<=0) return false;
    int32_t total=0;
    if(!number(t[6],total,true) || total<1 || total>MAX_SEGMENTS) return false;
    if(size_t(7)+size_t(total)!=n) return false;
    for(int i=0;i<total;++i) if(!scanSegment(t[7+i],segs[i])) return false;
    // Merge only adjacent, same-direction MOVE segments at the same PWM. Every source token was
    // already range-checked above; the merged distance must fit the same per-segment bound too.
    int compact=0;
    for(int i=0;i<total;++i) {
      Segment& current=segs[i];
      if(compact>0) {
        Segment& previous=segs[compact-1];
        const bool sameDirection=(previous.a>0)==(current.a>0);
        const int64_t sum=int64_t(previous.a)+int64_t(current.a);
        // Keep the merged MOVE inside YawControl::beginRun()'s existing 500000-count ceiling.
        // This local guard avoids coupling the parser to the engine header; each source segment
        // was already accepted under the legacy +/-30000 mm parser range above.
        const int64_t mergedCounts=int64_t(lroundf(float(sum)*COUNTS_PER_MM));
        if(previous.kind==GoalMove && current.kind==GoalMove && sameDirection
           && previous.b==current.b && sum>=-30000 && sum<=30000
           && mergedCounts>=-500000 && mergedCounts<=500000) {
          previous.a=int32_t(sum);
          continue;
        }
      }
      segs[compact++]=current;
    }
    count=compact;
    return true;
  }
};
// Own this parser under the same mutex as Controller. Overflow fails closed immediately,
// but emits one diagnostic at the terminating LF; tail bytes never become a new command.
class Parser {
public:
  enum class Event { None, Line, Malformed };
  // A 16-step TASK may exceed the old 192-byte line; preserve bounded input.
  char line[449]{};
  Event feed(unsigned char c,uint32_t now,Controller& controller) {
    if(size_ && uint32_t(now-start_)>lineDeadlineMs()) {bad_=true; controller.halt();}
    if(c=='\n') { line[size_]=0; Event e=bad_?Event::Malformed:Event::Line; size_=0;bad_=false;return e; }
    if(!size_ && !bad_) start_=now;
    if(bad_) return Event::None;
    if(c<32 || c>126 || size_==448) {bad_=true;controller.halt();return Event::None;}
    line[size_++]=char(c);return Event::None;
  }
  void tick(uint32_t now,Controller& controller) { if(size_ && uint32_t(now-start_)>lineDeadlineMs()) {bad_=true;controller.halt();} }
private:
  // A 448B USB U1 task envelope takes ~39ms of wire time at 115200 baud.
  // Its maximum total frame time must allow the ESP loop to service Wi-Fi/BLE
  // between 128-byte UART read batches. Manual M1/W1 retain their 50ms cap.
  uint32_t lineDeadlineMs() const {return size_>=2 && line[0]=='U' && line[1]=='1' ? 250u : 50u;}
  size_t size_=0; bool bad_=false; uint32_t start_=0;
};
}
