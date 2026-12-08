#include "../motor_bench/Config.h"
#include "../motor_bench/Safety.h"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>

using namespace yawctl;

// Bounded 2D kinematic plant for verifying continuous multi-segment MOVE<->ARC transitions
// and improved TURN / MOVE / ARC precision.
struct Plant2D {
  float xMm = 0, yMm = 0, headingDeg = 0, yawRateDps = 0;
  float counts = 0, speedCps = 0;
  static constexpr float kCountsPerMm = 19.7104f;
  static constexpr float kForwardDeadzone = 8.0f;
  static constexpr float kForwardGain = 160.0f;
  static constexpr float kForwardTau = 0.08f;
  static constexpr float kCoastTau = 0.08f;
  static constexpr float kRollYawGain = 1.18f;
  static constexpr float kRollDeadzone = 7.0f;
  static constexpr float kRollYawTau = 0.07f;

  void stepRolling(const Command& c, float dt) {
    const float mean = 0.5f * float(c.left + c.right);
    const float diff = 0.5f * float(c.right - c.left);
    const float drive = mean > kForwardDeadzone ? (mean - kForwardDeadzone)
                      : mean < -kForwardDeadzone ? (mean + kForwardDeadzone) : 0.0f;
    const float tau = fabsf(drive) > 0.0f ? kForwardTau : kCoastTau;
    const float targetCps = kForwardGain * drive;
    speedCps += (targetCps - speedCps) * (dt / (tau + dt));
    const float dCounts = speedCps * dt;
    counts += dCounts;

    const float diffEff = fabsf(diff) > kRollDeadzone
        ? (diff > 0 ? 1.0f : -1.0f) * (fabsf(diff) - kRollDeadzone) : 0.0f;
    const float targetYawRate = kRollYawGain * diffEff;
    yawRateDps += (targetYawRate - yawRateDps) * (dt / (kRollYawTau + dt));
    const float midHeadingRad = (headingDeg + 0.5f * yawRateDps * dt) * 0.0174532925f;
    headingDeg = wrapDeg(headingDeg + yawRateDps * dt);
    const float dMm = dCounts / kCountsPerMm;
    xMm += dMm * cosf(midHeadingRad);
    yMm += dMm * sinf(midHeadingRad);
  }
};

static bool dummyOutput(int, int, int) { return true; }

static void testSafetyContinuousRollingPredicate() {
  motorbench::Controller c(dummyOutput, true, 140, 40, 250);
  c.yawInterface([]() { return true; });
  char task[] = "M1 1 1 1 TASK 501 4 M400/90 A300/60/90 M300/90 T90";
  assert(c.execute(task, 10).ok);
  // Seg 0 (M400) -> Seg 1 (A300/60): continuous rolling, next arc R=300
  assert(c.goalNextIsContinuousRolling());
  assert(c.goalNextArcRadiusMm() == 300);
  assert(c.planAdvance(true, 20, "RUN_DONE"));
  // Seg 1 (A300/60) -> Seg 2 (M300): continuous rolling, next arc R=0
  assert(c.goalNextIsContinuousRolling());
  assert(c.goalNextArcRadiusMm() == 0);
  assert(c.planAdvance(true, 30, "ARC_DONE"));
  // Seg 2 (M300) -> Seg 3 (T90): NOT continuous rolling (next is pivot turn)
  assert(!c.goalNextIsContinuousRolling());
  assert(c.goalNextArcRadiusMm() == 0);
  assert(c.planAdvance(true, 40, "RUN_DONE"));
  // Seg 3 (T90) -> end: NOT continuous
  assert(!c.goalNextIsContinuousRolling());
  c.yawFinished("TURN_DONE");
  std::puts("PASS: Safety::goalNextIsContinuousRolling");
}

static void testContinuousMoveArcMoveChain() {
  const Parameters p = yawParameters();
  Regulator r;
  r.configure(p);
  Plant2D plant;
  const float dt = 0.01f;
  uint32_t now = 0;

  // Chained S-like trajectory: MOVE 400mm -> ARC R300 +60deg -> MOVE 400mm -> ARC R300 -60deg -> MOVE 300mm
  struct SegSpec { bool arc; float mm; float radiusMm; float deg; int pwm; };
  const SegSpec segs[5] = {
    {false, 400.0f, 0.0f,   0.0f, 80},
    {true,  314.16f, 300.0f, 60.0f, 80},
    {false, 400.0f, 0.0f,   0.0f, 80},
    {true,  314.16f, 300.0f, -60.0f, 80},
    {false, 300.0f, 0.0f,   0.0f, 80},
  };

  float anchorHeading = 0.0f;
  int32_t overflow = 0;
  float minTransitionSpeedCps = 1e9f;
  int zeroPwmTicksDuringChain = 0;

  for (int s = 0; s < 5; ++s) {
    const bool carry = (s > 0);
    const bool contExit = (s < 4);
    const int32_t targetCounts = int32_t(lroundf(segs[s].mm * Plant2D::kCountsPerMm));
    const float startCounts = plant.counts - float(overflow);
    bool ok = segs[s].arc
        ? r.beginArc(plant.headingDeg, anchorHeading, targetCounts,
                     segs[s].radiusMm, segs[s].deg, Plant2D::kCountsPerMm, now, carry)
        : r.beginRun(plant.headingDeg, anchorHeading, targetCounts, now, carry);
    assert(ok);
    r.setBasePwm(segs[s].pwm);
    float exitCps = 0.0f;
    if (contExit && segs[s + 1].arc) {
      exitCps = (p.arcRateMaxDps * 0.85f / 57.29578f) * segs[s + 1].radiusMm * Plant2D::kCountsPerMm;
    }
    r.setContinuousExit(contExit, exitCps);

    Command c{};
    for (int step = 0; step < 3000 && !c.done; ++step) {
      r.setTravel(int32_t(lroundf(plant.counts - startCounts)));
      c = r.step(plant.headingDeg, plant.yawRateDps, dt, now);
      if (contExit && c.left == 0 && c.right == 0) ++zeroPwmTicksDuringChain;
      plant.stepRolling(c, dt);
      now += 10;
    }
    assert(c.done);
    assert(segs[s].arc ? !strcmp(c.reason, "ARC_DONE") : !strcmp(c.reason, "RUN_DONE"));
    if (contExit) {
      if (plant.speedCps < minTransitionSpeedCps) minTransitionSpeedCps = plant.speedCps;
      anchorHeading = r.plannedEndHeadingDeg();
      overflow = r.overflowCounts();
    }
  }

  std::printf("CONTINUOUS 5-SEG CHAIN: minTransitionSpeed=%.1f cps zeroPwmTicks=%d finalHeading=%.2f deg (target 0.00)\n",
              double(minTransitionSpeedCps), zeroPwmTicksDuringChain, double(plant.headingDeg));
  assert(zeroPwmTicksDuringChain == 0);
  assert(minTransitionSpeedCps > 1500.0f); // Never stopped between segments!
  assert(fabsf(wrapDeg(plant.headingDeg - 0.0f)) <= 2.5f);
  std::puts("PASS: continuous 5-segment MOVE->ARC->MOVE->ARC->MOVE chain");
}

int main() {
  testSafetyContinuousRollingPredicate();
  testContinuousMoveArcMoveChain();
  std::puts("continuous_motion_test PASS");
  return 0;
}
