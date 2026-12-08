// Pure host check for AT8236 PWM transition classification. Physical
// ledcWrite ordering is in motor_bench.ino and needs ESP/HIL verification.
#include "../motor_bench/MotorPwm.h"
#include <cassert>
#include <cstdio>

int main() {
  using motorpwm::Transition;
  for(int previous=-255;previous<=255;++previous) {
    for(int next=-255;next<=255;++next) {
      const auto how=motorpwm::transition(previous,next);
      if(previous==next) assert(how==Transition::Same);
      else if(next==0) assert(how==Transition::Coast);
      else if(previous==0) assert(how==Transition::Start);
      else if((previous>0)==(next>0)) assert(how==Transition::Adjust);
      else assert(how==Transition::Reverse);
      if(how==Transition::Adjust) {
        // A same-direction update must preserve the constant-high bridge
        // input. Only the complementary PWM input is supposed to change.
        const auto before=motorpwm::encode(previous,true);
        const auto after=motorpwm::encode(next,true);
        if(next>0) {
          assert(before.in1==255 && after.in1==255);
          assert(before.in2!=after.in2);
        } else {
          assert(before.in2==255 && after.in2==255);
          assert(before.in1!=after.in1);
        }
      }
    }
  }
  assert(motorpwm::transition(20,-20)==Transition::Reverse);
  assert(motorpwm::transition(-20,20)==Transition::Reverse);
  assert(motorpwm::transition(20,0)==Transition::Coast);
  assert(motorpwm::transition(0,20)==Transition::Start);
  // B4-07 slew: a stop is immediate; acceleration, starts and reversals ramp from zero.
  assert(motorpwm::slew(0,120,5,900,1200)==4);
  assert(motorpwm::slew(0,120,100,900,1200)==90);
  assert(motorpwm::slew(4,120,5,900,1200)==8);
  assert(motorpwm::slew(120,0,5,900,1200)==0);
  assert(motorpwm::slew(120,-60,5,900,1200)==-4);
  assert(motorpwm::slew(-120,60,5,900,1200)==4);
  assert(motorpwm::slew(100,150,10,900,1200)==109);
  assert(motorpwm::slew(150,100,10,900,1200)==138);
  assert(motorpwm::slew(100,101,10,900,1200)==101);
  assert(motorpwm::slew(250,255,1000,900,1200)==255);
  assert(motorpwm::slew(0,-200,5,900,1200)==-4);
  std::puts("motor_pwm_update_test PASS: all 261121 signed PWM pairs, slew bounds");
}
