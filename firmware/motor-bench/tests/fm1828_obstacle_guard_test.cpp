#include "../motor_bench/FM1828ObstacleGuard.h"
#include <assert.h>
#include <stdio.h>

using namespace fm1828guard;
static SweepEvidence full(uint32_t at, uint32_t origin=7) {
  uint16_t mm[90];
  for (int i=0;i<90;++i) mm[i]=1500;
  return analyze(mm,origin,1,at,0.0f,1);
}
// P4/P5/P6 pinning (2026-11-25). Each case is host-only: it fixes the veto policy, not the device
// wiring or the motor path, so every line below still needs a real-car ground re-test.
int main() {
  const int forward[4]={60,60,60,60};
  const int reverse[4]={-60,-60,-60,-60};
  const int pivot[4]={60,60,-60,-60};
  const int tooFast[4]={141,141,141,141};   // one PWM above the raised cap
  const int atCap[4]={140,140,140,140};     // exactly the calibrated differential ceiling
  const int zero[4]={0,0,0,0};
  const auto open=full(1000);
  assert(open.coherent);
  assert(open.frontValid >= kMinFrontValid);
  assert(open.rearValid >= kMinRearValid);
  assert(open.allValid >= kMinAllValid);
  assert(evaluate(false,forward,open,1100,7)==Reason::Off);
  assert(evaluate(true,zero,SweepEvidence{},1100,7)==Reason::Idle);
  assert(evaluate(true,forward,open,1200,7)==Reason::Clear);
  assert(evaluate(true,reverse,open,1200,7)==Reason::Clear);
  assert(evaluate(true,pivot,open,1200,7)==Reason::Clear);
  // P4: cap raised 80 -> 140. 80 (the old provisional cap) and 140 (the calibrated ceiling) must both
  // pass; 141 must still latch. A manual drive at 80 used to lock after one frame.
  const int oldCap[4]={80,80,80,80};
  assert(evaluate(true,oldCap,open,1200,7)==Reason::Clear);
  assert(evaluate(true,atCap,open,1200,7)==Reason::Clear);
  assert(evaluate(true,tooFast,open,1200,7)==Reason::PwmOverCap);
  // P6 (owner review 2026-11-25): back to 600 ms — measured sweep ~5 Hz, normal fresh age <=8 ms.
  // Boundary is inclusive at 600 and stale at 601.
  assert(kMaxScanAgeMs == 600);
  assert(evaluate(true,forward,open,1600,7)==Reason::Clear);   // exactly 600 ms old
  assert(evaluate(true,forward,open,1601,7)==Reason::ScanStale);
  assert(evaluate(true,forward,open,2000,7)==Reason::ScanStale);
  assert(evaluate(true,forward,open,1200,8)==Reason::OriginMismatch);
  assert(evaluate(true,forward,SweepEvidence{},1200,7)==Reason::OriginMismatch);
  uint16_t mm[90];
  for(int i=0;i<90;++i) mm[i]=1500;
  mm[0]=300; // +2 deg, sensor-facing front
  auto blocked=analyze(mm,7,2,1300,0,1);
  assert(evaluate(true,forward,blocked,1301,7)==Reason::BlockedFront);
  assert(evaluate(true,reverse,blocked,1301,7)==Reason::Clear);
  assert(evaluate(true,pivot,blocked,1301,7)==Reason::BlockedPivot);
  // evaluateDirection must agree with the direction `evaluate` already derived from the wheel signs:
  // a blocked front is irrelevant to reverse, and that is exactly what the escape path relies on.
  assert(evaluateDirection(Direction::Forward,blocked,1301,7)==Reason::BlockedFront);
  assert(evaluateDirection(Direction::Reverse,blocked,1301,7)==Reason::Clear);
  assert(evaluateDirection(Direction::Pivot,blocked,1301,7)==Reason::BlockedPivot);
  mm[0]=1500; mm[45]=300; // 182 degrees behind
  blocked=analyze(mm,7,3,1300,0,1);
  assert(evaluate(true,reverse,blocked,1301,7)==Reason::BlockedRear);
  assert(evaluate(true,forward,blocked,1301,7)==Reason::Clear);
  assert(evaluateDirection(Direction::Reverse,blocked,1301,7)==Reason::BlockedRear);
  assert(evaluateDirection(Direction::Forward,blocked,1301,7)==Reason::Clear);
  // P5: with BOTH front and rear blocked, reverse is BlockedRear and the escape must not apply.
  mm[0]=300; mm[45]=300;
  auto both=analyze(mm,7,6,1300,0,1);
  assert(evaluate(true,forward,both,1301,7)==Reason::BlockedFront);
  assert(evaluateDirection(Direction::Reverse,both,1301,7)==Reason::BlockedRear);
  for(int i=0;i<90;++i) mm[i]=0;
  auto unknown=analyze(mm,7,4,1300,0,1);
  assert(evaluate(true,forward,unknown,1301,7)==Reason::UnseenFront);
  assert(evaluate(true,reverse,unknown,1301,7)==Reason::UnseenRear);
  assert(evaluate(true,pivot,unknown,1301,7)==Reason::UnseenPivot);
  // Rotated mechanical mounting: a sensor's 180-degree sector is chassis front.
  for(int i=0;i<90;++i) mm[i]=1500;
  mm[45]=290;
  auto inverted=analyze(mm,7,5,1300,180,1);
  assert(evaluate(true,forward,inverted,1301,7)==Reason::BlockedFront);

  // P5 state machine: the window is 500 ms, and only a bounded pure reverse may use it.
  assert(kReverseEscapeMs == 500);
  assert(kReverseEscapePwm == 80);
  const int escape[4]={-80,-80,-80,-80};
  const int escapeFast[4]={-81,-81,-81,-81};
  const int escapeZeroWheel[4]={-60,0,-60,0};
  assert(Escape::isPureReverse(escape));
  assert(!Escape::isPureReverse(escapeFast));
  assert(!Escape::isPureReverse(escapeZeroWheel));
  assert(!Escape::isPureReverse(forward));
  assert(!Escape::isPureReverse(pivot));
  assert(!Escape::isPureReverse(nullptr));
  Escape w{};
  assert(!w.expired(5000));            // closed window never expires
  w.beginWindow(1000);
  assert(w.open && !w.expired(1500));  // exactly 500 ms in: still inside
  assert(w.expired(1501));             // 501 ms: outside, normal stop applies
  w.closeWindow();
  assert(!w.open && !w.expired(9999));
  w.beginWindow(0);                    // a zero stamp is normalised to 1, never a silent "open forever"
  assert(w.open && !w.expired(501) && w.expired(502));
  puts("FM1828 obstacle veto core contract OK (P4 cap 140, P5 escape 500ms/80, P6 age 600ms)");
}
