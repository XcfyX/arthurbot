#pragma once
#include <stdint.h>

// AT8236 H-bridge input PWM, independent of Arduino so the truth table is
// checked by the host compiler as well as the ESP firmware.
// IN1/IN2: 00 = coast, 10 = forward, 01 = reverse, 11 = low-side brake.
// With slow decay, PWM alternates DRIVE and BRAKE rather than DRIVE and COAST.
namespace motorpwm {
struct Duty { uint16_t in1; uint16_t in2; };

// Output changes are not all direction changes. In particular, adjusting an
// existing drive's magnitude MUST NOT clear the bridge to 00 and recreate a
// 11 slow-decay state on every regulator tick (100 Hz on the current ESP).
enum class Transition : uint8_t { Same, Start, Adjust, Coast, Reverse };
constexpr Transition transition(int prior, int next) {
  if(prior==next) return Transition::Same;
  if(next==0) return Transition::Coast;
  if(prior==0) return Transition::Start;
  return (prior>0)==(next>0) ? Transition::Adjust : Transition::Reverse;
}
static_assert(transition(23,23)==Transition::Same, "unchanged PWM must be stable");
static_assert(transition(20,24)==Transition::Adjust, "same-direction PWM is one duty update");
static_assert(transition(-20,-24)==Transition::Adjust, "reverse PWM can adjust without coast");
static_assert(transition(0,24)==Transition::Start, "start needs a fresh input state");
static_assert(transition(24,0)==Transition::Coast, "zero means coast");
static_assert(transition(24,-24)==Transition::Reverse, "only direction reversal needs interlock");

constexpr Duty encode(int signedPwm, bool slowDecay) {
  if (signedPwm == 0) return {0, 0};  // STOP/fault/idle stay fail-safe coast until brake is validated.
  const uint16_t amount = uint16_t(signedPwm < 0 ? -signedPwm : signedPwm);
  if (!slowDecay) return signedPwm > 0 ? Duty{amount, 0} : Duty{0, amount};
  // Arduino-ESP32 ledcWrite(255) is full-on at 8-bit resolution. The
  // complementary pin is PWM, with full-on meaning BRAKE (11) and its
  // low interval meaning DRIVE (10 or 01). 255 - amount avoids the
  // driver treating 255 as full-on for a nonzero, minimum command.
  return signedPwm > 0 ? Duty{255, uint16_t(255 - amount)}
                       : Duty{uint16_t(255 - amount), 255};
}

static_assert(encode(0, false).in1 == 0 && encode(0, true).in2 == 0, "zero is coast");
static_assert(encode(80, false).in1 == 80 && encode(80, false).in2 == 0, "forward fast decay");
static_assert(encode(-80, false).in1 == 0 && encode(-80, false).in2 == 80, "reverse fast decay");
static_assert(encode(80, true).in1 == 255 && encode(80, true).in2 == 175, "forward slow decay");
static_assert(encode(-80, true).in1 == 175 && encode(-80, true).in2 == 255, "reverse slow decay");
static_assert(encode(255, true).in2 == 0 && encode(-255, true).in1 == 0, "full drive");

// B4-07: bounded magnitude slew. Step changes of the full PWM range are mechanical shock on the
// gearbox and a current spike on the pack, while a stop or a release must never be delayed by a
// ramp. So three transitions bypass the ramp entirely:
//   * target == 0 (STOP, fault, gesture release): coast now;
//   * previous == 0 (start): the first command is applied as asked;
//   * a direction reversal: the output gate already switches through 00 first, and ramping a
//     reversal would mean driving the old direction while the operator asked for the opposite.
// Same-direction magnitude changes move by at most rate*dt. The rates are conservative first-pass
// values (not measured chassis tuning); they are listed for bench calibration in the report.
constexpr int slew(int previous, int target, uint32_t dtMs, int upPerSecond, int downPerSecond) {
  // A stop is immediate: a ramped stop is a stop that does not stop.
  if (target == 0) return 0;
  const int previousMagnitude = previous < 0 ? -previous : previous;
  const int targetMagnitude = target < 0 ? -target : target;
  const bool sameDirection = previous != 0 && (previous > 0) == (target > 0);
  // Acceleration, a start and a direction reversal all ramp the magnitude from zero; a reversal
  // still passes through the gate's 00 interlock first, so it cannot brake and drive the opposite
  // way in one frame. Only a same-direction magnitude *reduction* uses the faster deceleration rate.
  const int rate = (sameDirection && targetMagnitude < previousMagnitude) ? downPerSecond : upPerSecond;
  int64_t allowed = int64_t(rate) * int64_t(dtMs) / 1000;
  if (allowed < 1) allowed = 1;               // any elapsed tick makes progress
  if (dtMs > 250) allowed = 255;              // after a long gap there is no profile to ramp from
  const int currentMagnitude = sameDirection ? previousMagnitude : 0;
  const int64_t delta = int64_t(targetMagnitude) - int64_t(currentMagnitude);
  int nextMagnitude = targetMagnitude;
  if (delta > allowed) nextMagnitude = currentMagnitude + int(allowed);
  else if (delta < -allowed) nextMagnitude = currentMagnitude - int(allowed);
  return target > 0 ? nextMagnitude : -nextMagnitude;
}
} // namespace motorpwm
