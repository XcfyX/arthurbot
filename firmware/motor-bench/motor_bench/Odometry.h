#pragma once
// MiBot 9 local dead reckoning. No Arduino, motor control, Wire or dynamic allocation.
// The encoder stream owns distance; the fresh gyro supplies the primary relative yaw.
// 4WD skid-steer wheels slip during pivots, so their differential is not a compass.
// All values are LOCAL estimates relative to reset/boot, never world coordinates.
#include <stdint.h>
#include <stddef.h>
#include <math.h>
#include <stdio.h>

namespace mibotodom {

static constexpr float kPi = 3.14159265358979323846f;
static constexpr uint32_t kMaxGapMs = 250;
static constexpr uint32_t kFreshMs = 250;

inline float wrapDeg(float degrees) {
  while (degrees > 180.0f) degrees -= 360.0f;
  while (degrees <= -180.0f) degrees += 360.0f;
  return degrees;
}

struct Input {
  int32_t counts[4]{};  // LF, LR, RF, RR; forward is positive after encoder polarity correction
  bool encoderValid[4]{};
  unsigned disabledMask = 0; // bit i set means wheel i is out of service; excluded from the pose
  uint32_t atMs = 0;    // actual encoder sample timestamp, never the HTTP request timestamp
  bool imuValid = false;
  float imuHeadingDeg = NAN; // already mapped to the chassis yaw convention
  bool hil = false;    // HIL counts are not physical position
};

struct State {
  bool valid = false;
  bool initialized = false;
  bool imuUsed = false;
  uint32_t atMs = 0;
  uint32_t updates = 0;
  uint32_t originId = 1; // distinguishes manual reset from normal position updates
  float xMm = 0.0f;        // X forward at the local origin
  float yMm = 0.0f;        // Y left at the local origin
  float headingDeg = 0.0f; // CCW positive, relative to first sample/reset
  float distanceMm = 0.0f; // cumulative absolute center-line travel
  float linearMmS = 0.0f;
  float angularDps = 0.0f;
  const char* source = "UNAVAILABLE";
  const char* reason = "NOT_STARTED";
};

class Estimator {
 public:
  Estimator(float countsPerMm, float trackWidthMm)
      : countsPerMm_{countsPerMm,countsPerMm,countsPerMm,countsPerMm},
        trackWidthMm_(trackWidthMm) {}

  void reset() {
    // A client must not connect points from different local coordinate origins.
    uint32_t nextOrigin = state_.originId + 1;
    if (nextOrigin == 0) nextOrigin = 1;
    state_ = State{};
    state_.originId = nextOrigin;
    baselined_ = false;
    lastImuValid_ = false;
  }

  const State& state() const { return state_; }

  // Use per-wheel scale only after the operator has calibrated all four wheels.
  // Switching coordinate scale invalidates old history, so start a new origin.
  // Returns true only when a scale actually changed.
  bool setWheelCountsPerMm(const float (&next)[4]) {
    for (float value : next)
      if (!isfinite(value) || !(value > 0.0f)) return false;
    bool changed = false;
    for (int i=0;i<4;++i)
      if (fabsf(countsPerMm_[i] - next[i]) > 0.001f) changed = true;
    if (changed) {
      for (int i=0;i<4;++i) countsPerMm_[i] = next[i];
      reset();
    }
    return changed;
  }

  void update(const Input& in) {
    if (in.hil) { invalidate("HIL"); return; }
    if (!in.atMs) { invalidate("NO_ENCODER_SAMPLE"); return; }
    for (int i = 0; i < 4; ++i)
      if (!(in.disabledMask & (1u << i)) && !in.encoderValid[i]) {
        invalidate("ENCODER_INVALID");
        return;
      }
    if (!(trackWidthMm_ > 0.0f)) { invalidate("GEOMETRY_INVALID"); return; }
    for (float countScale : countsPerMm_) {
      if (!isfinite(countScale) || !(countScale > 0.0f)) {
        invalidate("GEOMETRY_INVALID");
        return;
      }
    }
    if (baselined_ && in.atMs == lastAt_) return; // no new encoder sample
    if (!baselined_) { baseline(in); state_.reason = "BASELINE"; return; }

    const uint32_t dtMs = uint32_t(in.atMs - lastAt_);
    if (dtMs == 0 || dtMs > kMaxGapMs) {
      baseline(in);
      state_.valid = false;
      state_.reason = "SAMPLE_GAP";
      return;
    }

    float delta[4]{};
    // At 5-10 ms normally < 100 counts; tolerate 40k cps with margin.
    const int64_t maxCount = 100 + int64_t(dtMs) * 40;
    for (int i = 0; i < 4; ++i) {
      // A disabled wheel is not sampled: its (possibly unplugged) counts must not invalidate the
      // pose while the remaining wheels are still measuring it.
      if (in.disabledMask & (1u << i)) continue;
      const int64_t d = int64_t(in.counts[i]) - int64_t(lastCounts_[i]);
      if (d < -maxCount || d > maxCount) {
        baseline(in);
        state_.valid = false;
        state_.reason = "ENCODER_JUMP";
        return;
      }
      delta[i] = float(d) / countsPerMm_[i];
    }

    // Left is wheels 0,1 and right is wheels 2,3. A side keeps working on its one remaining wheel;
    // a side with no wheel at all cannot be measured, and the pose is reported unavailable rather
    // than guessed from the other side.
    float left = 0.0f, right = 0.0f;
    if (!sideMean(delta, in.disabledMask, 0, 1, left) ||
        !sideMean(delta, in.disabledMask, 2, 3, right)) {
      invalidate("WHEEL_DISABLED_SIDE");
      return;
    }
    // A skid-steer pivot has opposing left/right wheel travel. Different grip on
    // the two sides can leave a large nonzero count sum although the chassis
    // predominantly rotates in place. Do not turn that wheel scrub into XY
    // translation or cumulative linear distance. Both sides rolling the same
    // direction (straight and ordinary forward/backward arcs) retain their
    // measured mean travel. Wheel/gyro heading integration is unchanged.
    const bool opposingSides = left * right < 0.0f;
    const float forward = opposingSides ? 0.0f : 0.5f * (left + right);
    const float wheelYawDeg = (right - left) / trackWidthMm_ * (180.0f / kPi);

    const bool imuNow = in.imuValid && isfinite(in.imuHeadingDeg);
    bool gyroDeltaAvailable = imuNow && lastImuValid_;
    float gyroDeltaDeg = 0.0f;
    if (gyroDeltaAvailable) {
      gyroDeltaDeg = wrapDeg(in.imuHeadingDeg - lastImuHeadingDeg_);
      // Reject an IMU reset/glitch, not a legitimate high-rate chassis turn.
      if (fabsf(gyroDeltaDeg) > 6.0f + 0.30f * dtMs)
        gyroDeltaAvailable = false;
    }

    const float seconds = float(dtMs) / 1000.0f;
    float dHeadingDeg = wheelYawDeg;
    const bool wheelsStationary = fabsf(left) < 0.02f && fabsf(right) < 0.02f;
    const bool rolling = left * right > 0.0f &&
                         fabsf(left) > 0.03f && fabsf(right) > 0.03f &&
                         fabsf(wheelYawDeg) < 15.0f;
    if (gyroDeltaAvailable) {
      // Zero-velocity yaw-drift gate (ZUPT): when all wheels are completely still
      // and gyro rate is below 1.5 deg/s (typical MPU6050 thermal bias drift),
      // suppress slow heading creep so stationary local maps never smear into rings.
      // Faster deliberate hand rotation (>1.5 deg/s) or any wheel movement still integrates.
      const float gyroRateDps = fabsf(gyroDeltaDeg) / seconds;
      if (wheelsStationary && gyroRateDps < 1.5f) {
        dHeadingDeg = 0.0f;
      } else {
        // Gyro dominates. Only rolling movement gets a tiny wheel-heading trim;
        // skid-steer pivots explicitly do not trust differential wheel yaw.
        dHeadingDeg = rolling ? 0.97f * gyroDeltaDeg + 0.03f * wheelYawDeg
                              : gyroDeltaDeg;
      }
    }

    const float midHeadingRad = (state_.headingDeg + 0.5f * dHeadingDeg) * (kPi / 180.0f);
    state_.xMm += forward * cosf(midHeadingRad);
    state_.yMm += forward * sinf(midHeadingRad);
    state_.headingDeg = wrapDeg(state_.headingDeg + dHeadingDeg);
    state_.distanceMm += fabsf(forward);
    state_.linearMmS = forward / seconds;
    state_.angularDps = dHeadingDeg / seconds;
    state_.valid = true;
    state_.imuUsed = gyroDeltaAvailable;
    state_.source = gyroDeltaAvailable ? (rolling ? "FUSED" : "GYRO") : "ENCODER";
    state_.reason = "NONE";
    state_.atMs = in.atMs;
    ++state_.updates;
    saveLast(in);
  }

 private:
  // Mean of the enabled wheels of one side. Returns false when neither wheel of the side is enabled.
  static bool sideMean(const float (&delta)[4], unsigned mask, int a, int b, float& out) {
    int n = 0;
    float sum = 0.0f;
    if (!(mask & (1u << a))) { sum += delta[a]; ++n; }
    if (!(mask & (1u << b))) { sum += delta[b]; ++n; }
    if (!n) return false;
    out = sum / float(n);
    return true;
  }
  void invalidate(const char* why) {
    state_.valid = false;
    state_.imuUsed = false;
    state_.source = "UNAVAILABLE";
    state_.reason = why;
    state_.linearMmS = 0;
    state_.angularDps = 0;
    baselined_ = false; // never integrate unknown displacement across a sensor gap
    lastImuValid_ = false;
  }
  void saveLast(const Input& in) {
    for (int i=0;i<4;++i) lastCounts_[i] = in.counts[i];
    lastAt_ = in.atMs;
    lastImuValid_ = in.imuValid && isfinite(in.imuHeadingDeg);
    if (lastImuValid_) lastImuHeadingDeg_ = in.imuHeadingDeg;
  }
  void baseline(const Input& in) {
    saveLast(in);
    baselined_ = true;
    state_.initialized = true;
    state_.atMs = in.atMs;
    state_.valid = false;
    state_.imuUsed = false;
    state_.source = "UNAVAILABLE";
    state_.linearMmS = 0;
    state_.angularDps = 0;
  }

  float countsPerMm_[4];
  float trackWidthMm_;
  State state_{};
  bool baselined_ = false;
  bool lastImuValid_ = false;
  int32_t lastCounts_[4]{};
  uint32_t lastAt_ = 0;
  float lastImuHeadingDeg_ = 0;
};

// A dedicated endpoint keeps the already-full /api/status response unchanged.
// Unknown/stale pose is null, not a fictional stationary (0,0). The estimator
// retains last pose internally so brief dropouts don't erase the path.
inline bool formatJson(char* out, size_t capacity, const State& s,
                       uint32_t boot, uint32_t now, bool geometryCalibrated) {
  if (!out || !capacity) return false;
  const uint32_t age = s.atMs ? uint32_t(now - s.atMs) : 0;
  const bool valid = s.valid && s.initialized && s.atMs && age <= kFreshMs;
  const char* reason = valid ? "NONE" : (s.valid && age > kFreshMs ? "STALE" : s.reason);
  char x[24]="null",y[24]="null",heading[24]="null",distance[24]="null";
  char speed[24]="null",rate[24]="null";
  if (valid && isfinite(s.xMm) && isfinite(s.yMm) &&
      isfinite(s.headingDeg) && isfinite(s.distanceMm) &&
      isfinite(s.linearMmS) && isfinite(s.angularDps)) {
    snprintf(x,sizeof x,"%.2f",double(s.xMm));
    snprintf(y,sizeof y,"%.2f",double(s.yMm));
    snprintf(heading,sizeof heading,"%.3f",double(s.headingDeg));
    snprintf(distance,sizeof distance,"%.2f",double(s.distanceMm));
    snprintf(speed,sizeof speed,"%.2f",double(s.linearMmS));
    snprintf(rate,sizeof rate,"%.2f",double(s.angularDps));
  } else if (valid) return false;
  const int n = snprintf(out,capacity,
    "{\"ok\":true,\"result\":\"ODOMETRY\",\"boot\":%lu,\"at\":%lu,"
    "\"sampledAtMs\":%lu,\"ageMs\":%lu,\"valid\":%s,\"reason\":\"%s\","
    "\"frame\":\"LOCAL_RESET\",\"absolute\":false,\"originId\":%lu,\"geometryCalibrated\":%s,"
    "\"xMm\":%s,\"yMm\":%s,\"headingDeg\":%s,\"distanceMm\":%s,"
    "\"linearMmS\":%s,\"angularDps\":%s,\"imuUsed\":%s,"
    "\"source\":\"%s\",\"updates\":%lu}",
    (unsigned long)boot,(unsigned long)now,
    (unsigned long)s.atMs,(unsigned long)age,valid?"true":"false",reason,
    (unsigned long)s.originId,geometryCalibrated?"true":"false",
    x,y,heading,distance,speed,rate,
    valid && s.imuUsed?"true":"false",valid?s.source:"UNAVAILABLE",
    (unsigned long)s.updates);
  return n>=0 && size_t(n)<capacity;
}

} // namespace mibotodom
