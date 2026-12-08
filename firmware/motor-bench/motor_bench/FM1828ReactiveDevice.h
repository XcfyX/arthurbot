#pragma once
// Included AFTER yawStep() and state declarations, BEFORE watchdog/UsbRpc.
// All commands use Controller::yawDrive while its finite MOVE still owns
// the existing goal. No extra motor task, ARM, owner or autonomous lease.
#include "FM1828ReactiveProbe.h"

#ifndef MIBOT_FM1828_REACTIVE_APPROVED
#define MIBOT_FM1828_REACTIVE_APPROVED 0
#endif
static_assert(MIBOT_FM1828_REACTIVE_APPROVED == 0 ||
              MIBOT_FM1828_REACTIVE_APPROVED == 1,
              "L2 reactive build approval must be boolean");
static_assert(!MIBOT_FM1828_REACTIVE_APPROVED ||
              MIBOT_FM1828_GUARD_APPROVED,
              "L2 requires independently approved L1 guard");

#if MIBOT_FM1828_REACTIVE_APPROVED
static fm1828l2::Probe fm1828ReactiveProbe;
static bool fm1828ReactiveEnabled=false; // boot OFF; never NVS
static uint32_t fm1828ReactiveGuardRevision=0;
static const char* fm1828ReactiveLastEvent="BOOT_OFF";

// Called on the EXISTING 100Hz yaw control slot, already inside motor mutex.
static bool fm1828ReactiveControl(uint32_t now) {
  const uint32_t guardEpoch=fm1828GuardEpoch();
  if(fm1828ReactiveEnabled &&
      (guardEpoch!=fm1828ReactiveGuardRevision ||
       !fm1828GuardIsArmed())) {
    // L1 deactivated or the measured mount changed. A previous L2 approval
    // never silently extends to new geometry or a newly enabled L1.
    fm1828ReactiveEnabled=false;
    fm1828ReactiveLastEvent="L1_SESSION_REVOKED";
    if(fm1828ReactiveProbe.active() && controller.goalActive()) {
      controller.latchStop("L1_SESSION_REVOKED","FW",motorbench::StopObstacleReflex,"L1_SESSION_REVOKED");
      fm1828ReactiveProbe.reset();
      return true;
    }
    fm1828ReactiveProbe.reset();
    return false;
  }
  if(!fm1828ReactiveEnabled) {
    fm1828ReactiveProbe.reset();
    return false;
  }

  fm1828guard::SweepEvidence scan{};
  bool guard=false,pending=false;
  fm1828GuardSnapshot(scan,guard,pending);
  const bool legal = controller.finiteGoalActive() &&
      controller.goalKind()==motorbench::GoalMove &&
      controller.yawRun() && !controller.yawArc() &&
      controller.goalSegment().a>0 &&
      controller.yawBasePwm()>0 &&
      controller.yawBasePwm()<=fm1828guard::kLowPwmCap &&
      controller.enabled() && !controller.faulted() &&
      !controller.watchdogExpired() && !hil.active;
  if(pending) {
    // An already-committed L1 veto always wins. The tail of the same
    // watchdog tick will consume it and latch the original STOP exactly once.
    fm1828ReactiveProbe.reset();
    if(controller.yawMode()) controller.yawDrive(0,0);
    return controller.yawMode();
  }
  if(!legal) {
    fm1828ReactiveProbe.reset();
    return false;
  }

  const auto pose=odometry.state(); // existing motor mutex held by caller
  fm1828l2::Input input{};
  input.finiteForwardMove=legal;
  input.guardActive=guard;
  input.token=controller.goalExecutionToken();
  input.originId=pose.originId;
  input.nowMs=now;
  input.poseAtMs=pose.atMs;
  input.poseValid=pose.valid && pose.initialized;
  input.gyroUsed=pose.imuUsed;
  input.headingDeg=pose.headingDeg;
  input.traveledMm=pose.distanceMm;
  input.scan=scan;

  if(!fm1828ReactiveProbe.active()) {
    if(!fm1828ReactiveProbe.begin(input)) return false;
    fm1828ReactiveLastEvent="STARTED";
    logEvent("FM1828_L2_START",0);
  }

  const auto decision=fm1828ReactiveProbe.tick(input);
  if(decision.outcome==fm1828l2::Outcome::Drive) {
    // This still goes through the SAME writeFourOutputs() L1 filter,
    // original PWM bounds, nFAULT, STOP and controller watchdog.
    if(!controller.yawDrive(decision.leftPwm,decision.rightPwm)) {
      fm1828ReactiveProbe.reset();
      fm1828ReactiveLastEvent="CONTROL_OUTPUT_FAILED";
      // Controller.yawDrive already takes the existing fault/zero path.
    }
    return true;
  }
  if(decision.outcome==fm1828l2::Outcome::Stop) {
    fm1828ReactiveLastEvent=fm1828l2::reason(decision.why);
    // Existing Controller owns both a failed finite-goal receipt and the
    // STOP latch. Never report original MOVE/TASK segment successful.
    controller.yawAbort(decision.why==fm1828l2::Why::Completed
        ? "L2_PROBE_DONE" : "L2_PROBE_FAILED");
    if(decision.why==fm1828l2::Why::Completed) {
      // A probe that finished its own manoeuvre is not an emergency: end the goal, do not latch.
      controller.externalStop(motorbench::StopObstacleReflex,"L2_PROBE_DONE");
    } else {
      // A probe that stopped the car for any other reason is a guard veto (③): it latches, so the
      // next frame cannot simply drive on.
      controller.latchStop("L2_PROBE_FAILED","FW",motorbench::StopObstacleReflex,"L2_PROBE_FAILED");
    }
    logEvent("FM1828_L2_STOP",1);
    // The current sketch keys the regulator on yawGoalSeq/yawGoalEpoch rather than the
    // removed mibotgoal::BeginIdentity, so clearing yawStarted is the whole reset here.
    yawStarted=false;
    return true;
  }
  return false;
}

static bool fm1828ReactiveOperatorSet(bool enable,const char*& reason) {
  // This RPC can never claim a motor owner or inject a drive command.
  xSemaphoreTake(mutex,portMAX_DELAY);
  const bool idle=!controller.outputsLive() && !controller.goalActive() &&
      batteryMotorsIdle.load(std::memory_order_relaxed) &&
      !hil.active && !fm1828ReactiveProbe.active();
  if(!idle) {
    xSemaphoreGive(mutex);
    reason="TARGET_OR_HIL_ACTIVE";return false;
  }
  if(enable && (!fm1828GuardIsArmed() || !espLaserMount.valid() ||
                !fm1828PortReady || !fm1828StartRequested)) {
    xSemaphoreGive(mutex);
    reason="L1_GUARD_AND_MEASURED_LASER_REQUIRED";return false;
  }
  fm1828ReactiveEnabled=enable;
  fm1828ReactiveGuardRevision=fm1828GuardEpoch();
  fm1828ReactiveLastEvent=enable?"OPERATOR_ON":"OPERATOR_OFF";
  fm1828ReactiveProbe.reset();
  xSemaphoreGive(mutex);
  reason=enable?"REACTIVE_ON_FORWARD_FINITE_MOVE_ONLY":"REACTIVE_OFF";
  return true;
}
static bool fm1828ReactiveJson(char* out,size_t cap,uint32_t boot) {
  xSemaphoreTake(mutex,portMAX_DELAY);
  const bool enabled=fm1828ReactiveEnabled &&
      fm1828ReactiveGuardRevision==fm1828GuardEpoch() &&
      fm1828GuardIsArmed();
  const auto phase=fm1828ReactiveProbe.phase();
  const auto last=fm1828ReactiveProbe.last();
  const unsigned long attempt=fm1828ReactiveProbe.attempts();
  const unsigned long complete=fm1828ReactiveProbe.completions();
  const unsigned long failure=fm1828ReactiveProbe.failures();
  const int side=fm1828ReactiveProbe.side();
  const char* event=fm1828ReactiveLastEvent;
  xSemaphoreGive(mutex);
  const char* phaseName=phase==fm1828l2::Phase::Outward?"OUTWARD":
      phase==fm1828l2::Phase::WaitCreepScan?"WAIT_CREEP_SCAN":
      phase==fm1828l2::Phase::Creep?"CREEP":
      phase==fm1828l2::Phase::WaitReturnScan?"WAIT_RETURN_SCAN":
      phase==fm1828l2::Phase::Return?"RETURN":"IDLE";
  const int n=snprintf(out,cap,
      "{\"ok\":true,\"boot\":%lu,\"buildApproved\":true,\"enabled\":%s,"
      "\"phase\":\"%s\",\"side\":%d,\"attempts\":%lu,"
      "\"completed\":%lu,\"failed\":%lu,\"last\":\"%s\","
      "\"lastEvent\":\"%s\",\"maxTotalMs\":7000,\"maxTravelMm\":120,"
      "\"maxPivotDeg\":60,\"pivotPwm\":75,\"creepPwm\":65,"
      "\"autoResume\":false,\"motorOwner\":\"EXISTING_FINITE_GOAL_ONLY\"}",
      (unsigned long)boot,enabled?"true":"false",phaseName,side,
      attempt,complete,failure,fm1828l2::reason(last),event);
  return n>=0&&size_t(n)<cap;
}
#else
static bool fm1828ReactiveControl(uint32_t) {return false;}
static bool fm1828ReactiveOperatorSet(bool,const char*& reason) {
  reason="L2_NOT_HARDWARE_APPROVED_AT_BUILD";return false;
}
static bool fm1828ReactiveJson(char* out,size_t cap,uint32_t boot) {
  const int n=snprintf(out,cap,
      "{\"ok\":true,\"boot\":%lu,\"buildApproved\":false,"
      "\"enabled\":false,\"phase\":\"IDLE\","
      "\"reason\":\"L2_BUILD_OFF\",\"autoResume\":false}",
      (unsigned long)boot);
  return n>=0&&size_t(n)<cap;
}
#endif
