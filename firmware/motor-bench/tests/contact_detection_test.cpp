#include <cmath>
#include <cstdio>
#include <cstring>
#include "../motor_bench/YawControl.h"

namespace {

int fail(const char* name, const char* msg) {
  std::fprintf(stderr, "FAIL [%s]: %s\n", name, msg);
  return 1;
}

int testFrontalSlipperStall() {
  yawctl::Regulator reg;
  yawctl::Parameters p{};
  reg.configure(p);
  uint32_t now = 1000;
  if (!reg.beginRun(0.0f, 0.0f, 12000, now)) return fail("frontal_stall", "beginRun failed");
  reg.setBasePwm(90);

  int32_t travel = 0;
  const char* endReason = "";
  uint32_t impactAt = 0;
  uint32_t stoppedAt = 0;
  yawctl::Command lastCmd{};

  for (int tick = 0; tick < 400; ++tick) {
    now += 10;
    if (tick < 80) {
      // Free rolling for 800 ms (~3000 cps)
      travel += 30;
    } else {
      // Hit a bathroom scale / heavy slipper head-on: wheels stop advancing.
      if (impactAt == 0) impactAt = now;
    }
    reg.setTravel(travel);
    lastCmd = reg.step(0.0f, 0.0f, 0.01f, now);
    if (lastCmd.done) {
      endReason = lastCmd.reason;
      stoppedAt = now;
      break;
    }
  }
  if (std::strcmp(endReason, "CONTACT_FRONT") != 0) {
    std::fprintf(stderr, "got reason=%s\n", endReason);
    return fail("frontal_stall", "expected CONTACT_FRONT");
  }
  if (lastCmd.left != 0 || lastCmd.right != 0) {
    return fail("frontal_stall", "motors not zeroed on contact");
  }
  const uint32_t reactMs = stoppedAt - impactAt;
  if (reactMs > 900) {
    std::fprintf(stderr, "reactMs=%u\n", unsigned(reactMs));
    return fail("frontal_stall", "reaction too slow");
  }
  std::printf("PASS [frontal_stall] reason=%s reactMs=%u travel=%d\n",
              endReason, unsigned(reactMs), int(travel));
  return 0;
}

int testSideDeflection(const char* name, float pushedHeadingDeg, const char* expectedReason) {
  yawctl::Regulator reg;
  yawctl::Parameters p{};
  reg.configure(p);
  uint32_t now = 2000;
  if (!reg.beginRun(0.0f, 0.0f, 12000, now)) return fail(name, "beginRun failed");
  reg.setBasePwm(90);

  int32_t travel = 0;
  float heading = 0.0f;
  const char* endReason = "";
  yawctl::Command lastCmd{};

  for (int tick = 0; tick < 400; ++tick) {
    now += 10;
    if (tick < 70) {
      travel += 32;
    } else {
      // One wheel catches a slipper / scale corner: speed drops and chassis yaws off course.
      travel += 6;  // ~600 cps dragged
      heading += (pushedHeadingDeg - heading) * 0.25f;
    }
    reg.setTravel(travel);
    lastCmd = reg.step(heading, 0.0f, 0.01f, now);
    if (lastCmd.done) {
      endReason = lastCmd.reason;
      break;
    }
  }
  if (std::strcmp(endReason, expectedReason) != 0) {
    std::fprintf(stderr, "expected=%s got=%s\n", expectedReason, endReason);
    return fail(name, "wrong contact side reason");
  }
  if (lastCmd.left != 0 || lastCmd.right != 0) {
    return fail(name, "motors not zeroed on side contact");
  }
  std::printf("PASS [%s] reason=%s heading=%.1fdeg\n", name, endReason, double(heading));
  return 0;
}

int testNormalRunNoFalseContact() {
  yawctl::Regulator reg;
  yawctl::Parameters p{};
  reg.configure(p);
  uint32_t now = 3000;
  if (!reg.beginRun(0.0f, 0.0f, 6000, now)) return fail("normal_run", "beginRun failed");
  reg.setBasePwm(90);

  float travelF = 0.0f;
  float speed = 0.0f;
  const char* endReason = "";
  for (int tick = 0; tick < 800; ++tick) {
    now += 10;
    reg.setTravel(int32_t(std::lround(travelF)));
    yawctl::Command cmd = reg.step(0.0f, 0.0f, 0.01f, now);
    const float avgPwm = 0.5f * float(cmd.left + cmd.right);
    const float targetSpeed = avgPwm > 7.0f ? (avgPwm - 7.0f) * 58.0f : 0.0f;
    const float tau = avgPwm > 7.0f ? 0.12f : 0.37f;
    speed += (targetSpeed - speed) * (0.01f / tau);
    travelF += speed * 0.01f;
    if (cmd.done) {
      endReason = cmd.reason;
      break;
    }
  }
  if (std::strcmp(endReason, "RUN_DONE") != 0) {
    std::fprintf(stderr, "got reason=%s\n", endReason);
    return fail("normal_run", "false positive contact on clean run");
  }
  std::printf("PASS [normal_run] reason=%s travel=%.0f\n", endReason, double(travelF));
  return 0;
}

}  // namespace

int main() {
  int rc = 0;
  rc |= testFrontalSlipperStall();
  // Right wheel hits slipper -> chassis yaws CW (negative heading) -> err = +18 deg -> CONTACT_RIGHT.
  rc |= testSideDeflection("right_snag", -18.0f, "CONTACT_RIGHT");
  // Left wheel hits scale edge -> chassis yaws CCW (positive heading) -> err = -18 deg -> CONTACT_LEFT.
  rc |= testSideDeflection("left_snag", +18.0f, "CONTACT_LEFT");
  rc |= testNormalRunNoFalseContact();
  if (rc == 0) std::printf("ALL CONTACT DETECTION TESTS PASSED\n");
  return rc;
}
