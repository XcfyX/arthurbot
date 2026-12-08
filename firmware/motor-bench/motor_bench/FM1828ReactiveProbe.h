#pragma once
// Cooperative, bounded reactive detour PROBE for an already-accepted
// forward finite MOVE segment. Never creates a motor owner or starts motion.
// Does not claim to have bypassed an obstacle, complete the original MOVE,
// establish free floor, or resume the original target automatically.
#include "FM1828ObstacleGuard.h"
#include <math.h>
#include <stdint.h>

namespace fm1828l2 {
static constexpr uint32_t kMaxTotalMs = 7000;
static constexpr uint32_t kMaxPivotMs = 1700;
static constexpr uint32_t kMaxCreepMs = 1100;
static constexpr uint32_t kMaxWaitScanMs = 850;
static constexpr uint32_t kSettleMs = 100;
static constexpr float kTurnDeg = 60.0f;
static constexpr float kTargetTravelMm = 120.0f;
static constexpr int kPivotPwm = 75;  // lower than L1 fixed cap 80
static constexpr int kCreepPwm = 65;
static constexpr uint16_t kSideClearMm = 1000; // candidate only, not body clearance
static constexpr uint8_t kSideValid = 10;

enum class Phase : uint8_t { Idle, Outward, WaitCreepScan, Creep,
                             WaitReturnScan, Return };
enum class Outcome : uint8_t { NoAction, Drive, Stop };
enum class Why : uint8_t {
  None, Active, Completed, NoSideCandidate, MotionNotEligible,
  ScanOrPoseLost, PhaseTimedOut, GoalChanged, GuardDenied
};
inline const char* reason(Why w) {
  switch (w) {
    case Why::None: return "NONE";
    case Why::Active: return "ACTIVE";
    case Why::Completed: return "PROBE_DONE";
    case Why::NoSideCandidate: return "NO_SIDE_PATH";
    case Why::MotionNotEligible: return "GOAL_NOT_ELIGIBLE";
    case Why::ScanOrPoseLost: return "SCAN_OR_POSE_LOST";
    case Why::PhaseTimedOut: return "PROBE_TIMEOUT";
    case Why::GoalChanged: return "GOAL_CHANGED";
    case Why::GuardDenied: return "GUARD_DENIED";
  }
  return "UNKNOWN";
}

struct Input {
  bool finiteForwardMove = false; // only existing controller owns a live goal
  bool guardActive = false;
  uint32_t token = 0;             // stable Controller::goalExecutionToken
  uint32_t originId = 0;
  uint32_t nowMs = 0;
  uint32_t poseAtMs = 0;
  bool poseValid = false;
  bool gyroUsed = false;
  float headingDeg = 0;
  float traveledMm = 0;            // monotone ODOM absolute travel, local origin
  fm1828guard::SweepEvidence scan{};
};
struct Decision {
  Outcome outcome = Outcome::NoAction;
  Why why = Why::None;
  int leftPwm = 0;
  int rightPwm = 0;
  Phase phase = Phase::Idle;
};

class Probe {
public:
  bool active() const {return phase_!=Phase::Idle;}
  Phase phase() const {return phase_;}
  int side() const {return side_;}
  uint32_t attempts() const {return attempts_;}
  uint32_t completions() const {return completions_;}
  uint32_t failures() const {return failures_;}
  Why last() const {return last_;}
  void reset() { phase_=Phase::Idle;side_=0;token_=origin_=phaseRevolution_=0; }
  static bool fresh(const Input& in) {
    return in.guardActive && in.originId!=0 && in.poseValid && in.gyroUsed &&
        in.poseAtMs != 0 && in.nowMs-in.poseAtMs <= 120 &&
        isfinite(in.headingDeg) && isfinite(in.traveledMm) &&
        in.traveledMm >= 0 &&
        in.scan.coherent && in.scan.originId == in.originId &&
        in.scan.revolution!=0 && in.scan.capturedAtMs!=0 &&
        in.nowMs-in.scan.capturedAtMs <= fm1828guard::kMaxScanAgeMs &&
        in.scan.allValid>=fm1828guard::kMinAllValid;
  }
  // Called BEFORE the normal yaw regulator would command a blocked forward
  // output. No previously committed L1 STOP may be suppressed.
  bool begin(const Input& in) {
    if(active() || !in.finiteForwardMove || !in.token || !fresh(in))
      return false;
    const int forward[4]={kCreepPwm,kCreepPwm,kCreepPwm,kCreepPwm};
    if(fm1828guard::evaluate(true,forward,in.scan,in.nowMs,in.originId)
         != fm1828guard::Reason::BlockedFront) return false;
    // Obstacle <= pivot envelope cannot be approached by any detour; L1 STOP.
    if(in.scan.closestAnyMm<=fm1828guard::kPivotStopMm) {
      last_=Why::NoSideCandidate;return false;
    }
    const bool left=in.scan.leftValid>=kSideValid &&
        in.scan.closestLeftMm>=kSideClearMm;
    const bool right=in.scan.rightValid>=kSideValid &&
        in.scan.closestRightMm>=kSideClearMm;
    if(!left && !right) {
      last_=Why::NoSideCandidate;return false;
    }
    side_=(left && (!right || in.scan.closestLeftMm>=in.scan.closestRightMm)) ? 1 : -1;
    token_=in.token;origin_=in.originId;
    startAt_=phaseAt_=in.nowMs;startHeading_=in.headingDeg;
    phase_=Phase::Outward;last_=Why::Active;++attempts_;
    return true;
  }

  Decision tick(const Input& in) {
    if(!active()) return {};
    if(!in.finiteForwardMove || in.token!=token_ || in.originId!=origin_)
      return stop(Why::GoalChanged);
    if(!fresh(in)) return stop(Why::ScanOrPoseLost);
    if(in.nowMs-startAt_>kMaxTotalMs) return stop(Why::PhaseTimedOut);
    // Never issue a maneuver the always-on L1 physical veto would forbid.
    // This includes a newly appeared obstacle during the short probe.
    const int pivotLeft=-side_*kPivotPwm, pivotRight=side_*kPivotPwm;
    if(phase_==Phase::Outward) {
      if(in.nowMs-phaseAt_>kMaxPivotMs) return stop(Why::PhaseTimedOut);
      const float turned=fm1828guard::normalized(
          in.headingDeg-startHeading_)*float(side_);
      if(turned>kTurnDeg+10.0f) return stop(Why::GuardDenied);
      if(turned>=kTurnDeg) {
        phase_=Phase::WaitCreepScan;phaseAt_=in.nowMs;
        phaseRevolution_=in.scan.revolution;
        return {Outcome::Drive,Why::Active,0,0,phase_};
      }
      return drive(in,pivotLeft,pivotRight);
    }
    if(phase_==Phase::WaitCreepScan) {
      if(in.nowMs-phaseAt_>kMaxWaitScanMs)
        return stop(Why::PhaseTimedOut);
      // A completed sweep captured after the pivot has settled must prove
      // the NEW forward heading clear. Waiting drives all wheels to zero.
      if(in.nowMs-phaseAt_>=kSettleMs &&
         int32_t(in.scan.capturedAtMs-phaseAt_)>int32_t(kSettleMs) &&
         uint32_t(in.scan.revolution-phaseRevolution_)>=2) {
        phase_=Phase::Creep;phaseAt_=in.nowMs;
        creepStart_=in.traveledMm;
        return drive(in,kCreepPwm,kCreepPwm);
      }
      return {Outcome::Drive,Why::Active,0,0,phase_};
    }
    if(phase_==Phase::Creep) {
      if(in.nowMs-phaseAt_>kMaxCreepMs) return stop(Why::PhaseTimedOut);
      if(in.traveledMm-creepStart_ >= kTargetTravelMm) {
        phase_=Phase::WaitReturnScan;phaseAt_=in.nowMs;
        phaseRevolution_=in.scan.revolution;
        return {Outcome::Drive,Why::Active,0,0,phase_};
      }
      return drive(in,kCreepPwm,kCreepPwm);
    }
    if(phase_==Phase::WaitReturnScan) {
      if(in.nowMs-phaseAt_>kMaxWaitScanMs)
        return stop(Why::PhaseTimedOut);
      if(in.nowMs-phaseAt_>=kSettleMs &&
         int32_t(in.scan.capturedAtMs-phaseAt_)>int32_t(kSettleMs) &&
         uint32_t(in.scan.revolution-phaseRevolution_)>=2) {
        phase_=Phase::Return;phaseAt_=in.nowMs;
        return drive(in,-pivotLeft,-pivotRight);
      }
      return {Outcome::Drive,Why::Active,0,0,phase_};
    }
    if(phase_==Phase::Return) {
      if(in.nowMs-phaseAt_>kMaxPivotMs) return stop(Why::PhaseTimedOut);
      const float residual=fm1828guard::normalized(
          in.headingDeg-startHeading_)*float(side_);
      if(fabsf(residual)<=5.0f) {
        ++completions_;
        return stop(Why::Completed);
      }
      // The return pivot already overshot the original heading; don't
      // keep spinning another 360 degrees to satisfy a sign-only test.
      if(residual<-5.0f) return stop(Why::GuardDenied);
      return drive(in,-pivotLeft,-pivotRight);
    }
    return stop(Why::GoalChanged);
  }
private:
  Decision drive(const Input& in,int left,int right) {
    if(in.scan.closestAnyMm<=fm1828guard::kPivotStopMm)
      return stop(Why::GuardDenied);
    const int proposed[4]={left,left,right,right};
    if(fm1828guard::evaluate(true,proposed,in.scan,in.nowMs,in.originId)
        != fm1828guard::Reason::Clear)
      return stop(Why::GuardDenied);
    return {Outcome::Drive,Why::Active,left,right,phase_};
  }
  Decision stop(Why why) {
    if(why!=Why::Completed) ++failures_;
    last_=why;
    reset();
    return {Outcome::Stop,why,0,0,Phase::Idle};
  }
  Phase phase_=Phase::Idle;
  int side_=0;
  uint32_t token_=0,origin_=0,startAt_=0,phaseAt_=0,phaseRevolution_=0;
  float startHeading_=0,creepStart_=0;
  uint32_t attempts_=0,completions_=0,failures_=0;
  Why last_=Why::None;
};
} // namespace fm1828l2
