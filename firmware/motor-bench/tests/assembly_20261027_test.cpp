#include "../motor_bench/Config.h"
#include "../motor_bench/Safety.h"
#include <assert.h>
static bool output(int,int,int) {return true;}
int main() {
  const int motorA[4]={10,41,17,6},motorB[4]={11,42,18,7};
  const int encoderA[4]={39,1,15,4},encoderB[4]={40,2,16,5};
  const bool inverted[4]={false,false,true,true};
  for(int i=0;i<4;++i) {
    assert(MOTORS[i].in1==motorA[i] && MOTORS[i].in2==motorB[i]);
    assert(ENCODERS[i].a==encoderA[i] && ENCODERS[i].b==encoderB[i]);
    assert(MOTORS[i].inverted==inverted[i] && ENCODERS[i].inverted==inverted[i]);
    // Actual 2026-10-27 raw encoder signs match electrical PWM signs on all four channels.
    const int raw= motorValue(40,40,i,i);
    assert((ENCODERS[i].inverted?-raw:raw)>0);
  }
  assert(I2C_ENABLED && I2C_SDA_PIN==8 && I2C_SCL_PIN==9);
  assert(INA226_SHUNT_OHM==0.010f && pinConfigurationValid());
  assert(!COUNT_TARGET_HARDWARE_QUALIFIED);
  motorbench::Controller controller(output,true,80,0,250);
  char hello[]="M1 77 1 1 HELLO",arm[]="M1 77 1 2 ARM",drive[]="M1 77 1 3 WHEEL LF 40 250";
  assert(controller.execute(hello,1).ok && controller.execute(arm,2).ok);
  assert(controller.execute(drive,3).ok);
  char status[]="M1 99 1 4 SENSORSTATUS";
  auto reply=controller.execute(status,10);
  assert(reply.ok && !strcmp(reply.reason,"SENSORSTATUS"));
  assert(controller.armed() && controller.left()==40 && controller.session()==77);
}
