#pragma once
// Must be included after FM1828LocalMapDevice.h, mutex and odometry declarations.
// The motor lease task only copies a tiny critical-section snapshot. All UART
// decoding and 90-ray trigonometry remain in the low-priority Arduino loop.
#include "FM1828ObstacleGuard.h"

#ifndef MIBOT_FM1828_GUARD_APPROVED
#define MIBOT_FM1828_GUARD_APPROVED 0
#endif
static_assert(MIBOT_FM1828_GUARD_APPROVED == 0 ||
              MIBOT_FM1828_GUARD_APPROVED == 1,
              "Explicit FM1828 guard build approval must be boolean");
static_assert(!MIBOT_FM1828_GUARD_APPROVED || MIBOT_FM1828_ENABLED,
              "Obstacle guard requires an explicitly enabled UART1 sensor");

#if MIBOT_FM1828_GUARD_APPROVED
static portMUX_TYPE fm1828GuardMux = portMUX_INITIALIZER_UNLOCKED;
static fm1828guard::SweepEvidence fm1828GuardEvidence{};
static bool fm1828GuardArmed = false;  // NO NVS; boot always OFF
static bool fm1828GuardPendingStop = false;
static fm1828guard::Reason fm1828GuardLastReason = fm1828guard::Reason::Off;
static uint32_t fm1828GuardTrips = 0;
static uint32_t fm1828GuardRevision = 1; // changes on rearm, disable, geometry epoch
static uint32_t fm1828GuardLastRevolution = 0;
// P5 reverse-escape window. Opened when a FRONT obstacle vetoes, so a pure-reverse crawl (bounded
// magnitude and duration) can back away without a re-ARM. Closed by a clear frame, an operator
// stop, a non-front veto, or the expiry check in fm1828GuardShouldLatch.
static fm1828guard::Escape fm1828GuardEscape{};
static uint32_t fm1828GuardEscapeReverses = 0;

static void fm1828GuardInvalidate() {
  portENTER_CRITICAL(&fm1828GuardMux);
  fm1828GuardEvidence=fm1828guard::SweepEvidence{};
  ++fm1828GuardRevision;
  // A new mount can invalidate geometry without resetting Preview. Skip its
  // already-completed old scan rather than reprojecting it with new yaw/sign.
  // Resetting the UART session sets Preview revolutions to zero beforehand.
  fm1828GuardLastRevolution=fm1828Preview.revolutions();
  // Keep active until STOP is latched; never silently unguard a live goal.
  portEXIT_CRITICAL(&fm1828GuardMux);
}
static uint32_t fm1828GuardEpoch() {
  portENTER_CRITICAL(&fm1828GuardMux);
  const uint32_t revision=fm1828GuardRevision;
  portEXIT_CRITICAL(&fm1828GuardMux);
  return revision;
}
static bool fm1828GuardIsArmed() {
  portENTER_CRITICAL(&fm1828GuardMux);
  const bool armed=fm1828GuardArmed;
  portEXIT_CRITICAL(&fm1828GuardMux);
  return armed;
}
// Captures the same source-of-truth evidence as L1 without decoding UART
// under the motor mutex. Pending L1 STOP always takes precedence over L2.
static void fm1828GuardSnapshot(fm1828guard::SweepEvidence& e,
                                bool& armed,bool& pending) {
  portENTER_CRITICAL(&fm1828GuardMux);
  e=fm1828GuardEvidence;
  armed=fm1828GuardArmed;
  pending=fm1828GuardPendingStop;
  portEXIT_CRITICAL(&fm1828GuardMux);
}
static void fm1828GuardSensorTick() {
  if (!fm1828StartRequested || !espLaserMount.valid() ||
      !fm1828Preview.fresh(millis())) return;
  const uint32_t rev=fm1828Preview.revolutions();
  if (rev == 0 || rev == fm1828GuardLastRevolution) return;
  const uint32_t origin=fm1828ReadOdomOrigin();
  if (!origin || origin != fm1828BoundOrigin) return;
  uint16_t ranges[90]{};
  // Existing ESP Preview keeps only one 4-degree point per sector.
  for(unsigned i=0;i<90;++i) ranges[i]=fm1828Preview.mm(i,millis());
  const auto evidence=fm1828guard::analyze(
      ranges,origin,rev,fm1828Preview.completedAtMs(),
      espLaserMount.yawDeg,espLaserMount.directionSign);
  if (origin != fm1828ReadOdomOrigin()) {
    fm1828GuardInvalidate();return;
  }
  portENTER_CRITICAL(&fm1828GuardMux);
  fm1828GuardEvidence=evidence;
  fm1828GuardLastRevolution=rev;
  portEXIT_CRITICAL(&fm1828GuardMux);
}

/** Must run only at the existing physical output hook (HIL is bypassed there).
 * A veto is output zero, not a hardware write failure: Controller.fault()
 * must remain reserved for real faults. The watchdog immediately latches
 * the existing externalStop path for a veto.
 */
static void fm1828GuardFilter(const int wanted[4], int allowed[4],
                             uint32_t now, uint32_t odomOrigin) {
  fm1828guard::SweepEvidence evidence{};
  bool enabled=false;
  portENTER_CRITICAL(&fm1828GuardMux);
  enabled=fm1828GuardArmed;
  evidence=fm1828GuardEvidence;
  portEXIT_CRITICAL(&fm1828GuardMux);
  const auto reason=fm1828guard::evaluate(enabled,wanted,evidence,now,odomOrigin);
  for(int i=0;i<4;++i) allowed[i]=wanted[i];
  if (!fm1828guard::cuts(reason)) return;
  // P5: a pure reverse within the bounded escape window, with clear rear evidence, is not vetoed by
  // a FRONT block. This is the ONLY exemption; every other veto reason still zeroes the output.
  if (reason == fm1828guard::Reason::BlockedFront) {
    bool escapeOpen=false;
    portENTER_CRITICAL(&fm1828GuardMux);
    escapeOpen=fm1828GuardEscape.open && !fm1828GuardEscape.expired(now);
    portEXIT_CRITICAL(&fm1828GuardMux);
    if (escapeOpen && fm1828guard::Escape::isPureReverse(wanted)) {
      const auto rear=fm1828guard::evaluateDirection(
          fm1828guard::Direction::Reverse,evidence,now,odomOrigin);
      if (!fm1828guard::cuts(rear)) {
        portENTER_CRITICAL(&fm1828GuardMux);
        ++fm1828GuardEscapeReverses;
        portEXIT_CRITICAL(&fm1828GuardMux);
        return;
      }
    }
    // A front veto with no escape available opens the window for the NEXT frame: the operator's
    // next instruction can be the bounded reverse that actually gets the car out.
    portENTER_CRITICAL(&fm1828GuardMux);
    fm1828GuardEscape.beginWindow(now);
    fm1828GuardLastReason=reason;
    fm1828GuardPendingStop=true;
    portEXIT_CRITICAL(&fm1828GuardMux);
    for(int i=0;i<4;++i) allowed[i]=0;
    return;
  }
  for(int i=0;i<4;++i) allowed[i]=0;
  portENTER_CRITICAL(&fm1828GuardMux);
  fm1828GuardPendingStop=true;
  fm1828GuardLastReason=reason;
  portEXIT_CRITICAL(&fm1828GuardMux);
}

/** Called inside existing 5ms watchdog under motor mutex.
 * Checks unchanged output PWM even if no new DRIVE command arrives. This
 * matters when the latest scanner revolution ages out during a held drive.
 *
 * P5 escape: if the ONLY thing standing between the car and motion is a blocked FRONT, and the
 * current output is a pure reverse within the bounded escape magnitude, the reverse is allowed
 * for kReverseEscapeMs after the front veto opened the window. This is deliberately narrow: it does
 * not weaken any hard rule (blocked rear/pivot, stale scan, origin mismatch, over-cap, or the window
 * expiring all still latch the stop). See fm1828guard::Escape.
 */
static bool fm1828GuardShouldLatch(const int motorPrevious[4],
                                   uint32_t now,uint32_t odomOrigin) {
  fm1828guard::SweepEvidence evidence{};
  bool armed=false, pending=false;
  portENTER_CRITICAL(&fm1828GuardMux);
  evidence=fm1828GuardEvidence;
  armed=fm1828GuardArmed;
  pending=fm1828GuardPendingStop;
  fm1828GuardPendingStop=false;
  portEXIT_CRITICAL(&fm1828GuardMux);
  if (!armed) return false;
  if (pending) {
    portENTER_CRITICAL(&fm1828GuardMux);
    ++fm1828GuardTrips;
    portEXIT_CRITICAL(&fm1828GuardMux);
    return true;
  }
  int logical[4]{};
  for(int i=0;i<4;++i)
    logical[i]=MOTORS[i].inverted?-motorPrevious[i]:motorPrevious[i];
  const auto reason=fm1828guard::evaluate(armed,logical,evidence,now,odomOrigin);
  if (fm1828guard::cuts(reason)) {
    // A clean frame means there is no front obstacle to escape from any more: close the window so a
    // later drive cannot reuse a stale escape authorisation.
    if (reason == fm1828guard::Reason::Clear) {
      portENTER_CRITICAL(&fm1828GuardMux);
      fm1828GuardEscape.closeWindow();
      portEXIT_CRITICAL(&fm1828GuardMux);
    }
    portENTER_CRITICAL(&fm1828GuardMux);
    fm1828GuardLastReason=reason;
    if (reason == fm1828guard::Reason::BlockedFront) {
      fm1828GuardEscape.beginWindow(now);
    } else {
      fm1828GuardEscape.closeWindow();
    }
    ++fm1828GuardTrips;
    portEXIT_CRITICAL(&fm1828GuardMux);
    return true;
  }
  // reason == Clear (or Idle). The car is not blocked. Close the window.
  if (reason == fm1828guard::Reason::Clear || reason == fm1828guard::Reason::Idle) {
    portENTER_CRITICAL(&fm1828GuardMux);
    fm1828GuardEscape.closeWindow();
    portEXIT_CRITICAL(&fm1828GuardMux);
  }
  return false;
}

static bool fm1828GuardOperatorSet(bool enable,const char*& reason) {
  // USB UART0 diagnostic control is the explicit operator surface.
  // Do not create a second motor owner or grant ARM.
  xSemaphoreTake(mutex,portMAX_DELAY);
  const bool busy=controller.outputsLive() || hil.active ||
      !batteryMotorsIdle.load(std::memory_order_relaxed);
  xSemaphoreGive(mutex);
  if (busy) {reason="MOTION_OR_HIL_ACTIVE";return false;}
  if (enable && (!fm1828PortReady || !fm1828StartRequested ||
      !espLaserMount.valid())) {
    reason="MEASURED_MOUNT_AND_LASER_REQUIRED";return false;
  }
  if (enable) {
    fm1828guard::SweepEvidence evidence{};
    portENTER_CRITICAL(&fm1828GuardMux);
    evidence=fm1828GuardEvidence;
    portEXIT_CRITICAL(&fm1828GuardMux);
    // ON requires a valid fresh 360-degree observation but not that every
    // direction is CLEAR. Enabling protection near a real obstacle must work:
    // the forthcoming motion in that direction will be denied.
    const uint32_t origin=fm1828ReadOdomOrigin();
    const uint32_t now=millis();
    if (!evidence.coherent || !evidence.revolution ||
        !evidence.capturedAtMs || origin==0 ||
        evidence.originId!=origin ||
        uint32_t(now-evidence.capturedAtMs)>fm1828guard::kMaxScanAgeMs ||
        evidence.frontValid<fm1828guard::kMinFrontValid ||
        evidence.rearValid<fm1828guard::kMinRearValid ||
        evidence.allValid<fm1828guard::kMinAllValid) {
      reason="FRESH_COVERED_SCAN_REQUIRED";return false;
    }
  }
  portENTER_CRITICAL(&fm1828GuardMux);
  fm1828GuardArmed=enable;
  ++fm1828GuardRevision;
  fm1828GuardPendingStop=false;
  fm1828GuardLastReason=enable?
      fm1828guard::Reason::Clear:fm1828guard::Reason::Off;
  portEXIT_CRITICAL(&fm1828GuardMux);
  reason=enable?"GUARD_ON_EVERY_SOURCE":"GUARD_OFF";
  return true;
}

static bool fm1828GuardStatus(char* out,size_t cap,uint32_t boot,uint32_t now) {
  fm1828guard::SweepEvidence scan{};
  fm1828guard::Reason reason{};
  uint32_t trips=0,escapeReverses=0;
  bool armed=false,escapeOpen=false;
  portENTER_CRITICAL(&fm1828GuardMux);
  scan=fm1828GuardEvidence;
  reason=fm1828GuardLastReason;
  armed=fm1828GuardArmed;
  trips=fm1828GuardTrips;
  escapeReverses=fm1828GuardEscapeReverses;
  escapeOpen=fm1828GuardEscape.open && !fm1828GuardEscape.expired(now);
  portEXIT_CRITICAL(&fm1828GuardMux);
  const uint32_t origin=fm1828ReadOdomOrigin();
  const bool same=scan.coherent && origin!=0 && scan.originId==origin;
  const bool fresh=same && scan.capturedAtMs!=0 &&
      uint32_t(now-scan.capturedAtMs)<=fm1828guard::kMaxScanAgeMs;
  const int n=snprintf(out,cap,
    "{\"ok\":true,\"boot\":%lu,\"buildApproved\":true,"
    "\"active\":%s,\"fresh\":%s,\"originId\":%lu,\"scanOriginId\":%lu,"
    "\"revolution\":%lu,\"scanAgeMs\":%lu,\"maxScanAgeMs\":%lu,\"frontValid\":%u,"
    "\"rearValid\":%u,\"allValid\":%u,"
    "\"frontClosestMm\":%u,\"rearClosestMm\":%u,\"anyClosestMm\":%u,"
    "\"pwmCap\":%d,\"frontStopMm\":600,\"rearStopMm\":500,"
    "\"pivotStopMm\":450,\"tripCount\":%lu,\"lastTrip\":\"%s\","
    "\"escapeOpen\":%s,\"escapeReverseCount\":%lu,\"escapeMaxPwm\":%d,"
    "\"ownsMotor\":false,\"autoResume\":false}",
    (unsigned long)boot,armed?"true":"false",fresh?"true":"false",
    (unsigned long)origin,(unsigned long)scan.originId,
    (unsigned long)scan.revolution,
    (unsigned long)(scan.capturedAtMs?uint32_t(now-scan.capturedAtMs):0),
    (unsigned long)fm1828guard::kMaxScanAgeMs,
    scan.frontValid,scan.rearValid,scan.allValid,
    unsigned(scan.closestFrontMm),unsigned(scan.closestRearMm),
    unsigned(scan.closestAnyMm),fm1828guard::kLowPwmCap,(unsigned long)trips,
    fm1828guard::name(reason),escapeOpen?"true":"false",
    (unsigned long)escapeReverses,fm1828guard::kReverseEscapePwm);
  return n>=0 && size_t(n)<cap;
}
#else
static void fm1828GuardInvalidate() {}
static uint32_t fm1828GuardEpoch() {return 0;}
static bool fm1828GuardIsArmed() {return false;}
static void fm1828GuardSnapshot(fm1828guard::SweepEvidence& e,
                                bool& armed,bool& pending) {
  e=fm1828guard::SweepEvidence{};
  armed=false;pending=false;
}
static void fm1828GuardSensorTick() {}
static void fm1828GuardFilter(const int wanted[4],int allowed[4],
                             uint32_t,uint32_t) {
  for(int i=0;i<4;++i)allowed[i]=wanted[i];
}
static bool fm1828GuardShouldLatch(const int[4],uint32_t,uint32_t) {
  return false;
}
static bool fm1828GuardOperatorSet(bool,const char*& reason) {
  reason="GUARD_NOT_HARDWARE_APPROVED_AT_BUILD";return false;
}
static bool fm1828GuardStatus(char* out,size_t cap,uint32_t boot,uint32_t) {
  const int n=snprintf(out,cap,
    "{\"ok\":true,\"boot\":%lu,\"buildApproved\":false,"
    "\"active\":false,\"fresh\":false,\"tripCount\":0,"
    "\"ownsMotor\":false,\"reason\":\"BUILD_GUARD_OFF\"}",
    (unsigned long)boot);
  return n>=0 && size_t(n)<cap;
}
#endif
