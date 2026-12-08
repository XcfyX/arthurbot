#include "../motor_bench/Safety.h"
#include "../motor_bench/Config.h"
#include "../motor_bench/MotionParams.h"
#include "../motor_bench/SpeedFields.h"
#include <assert.h>
#include <string.h>
static wheelspeed::Chassis c;
static bool raw(int,int,int){c.stop();return true;}
static bool speed(int l,int r,int wheel){return wheel<0?c.targets(float(l),float(r)):c.singleTarget(wheel,float(l));}
static motorbench::Reply run(motorbench::Controller& ctl,const char* text,uint32_t at,bool wifi=true,int source=2){char line[129];strcpy(line,text);return wifi?ctl.executeWifi(line,at,source):ctl.execute(line,at);}
int main(){
 static_assert(PWM_CEILING==255 && SPEED_PWM_LIMIT==200);
 static_assert(CLOSED_LOOP_PHYSICAL_ENABLED==(MIBOT_COUNTS_SPEED_EXPERIMENT!=0));
 int32_t counts[4]{};bool valid[4]={true,true,true,true};assert(c.tick(counts,valid,0));
  assert(countsSpeedReady(true,true,c));assert(!countsSpeedReady(false,true,c));assert(!countsSpeedReady(true,false,c));
 for(int i=0;i<4;++i){assert(c.wheel[i].config.cpr==0);auto p=speedParameters(i);assert(p.valid()&&p.pwmLimit==200&&p.ki==MIBOT_SPEED_KI&&p.maxSpeed==2000);}
  for(int i=0;i<4;++i){
  wheelspeed::Wheel w;w.config=speedParameters(i);assert(w.config.kp==SPEED_KP[i]&&w.config.minimumPwm==80&&w.config.filterSeconds==SPEED_FILTER_S);
  assert(w.sample(0,true,0));w.requested=100;w.step(.025f);assert(w.pwm==80&&w.pwm<=200);assert(MIBOT_SPEED_KI>0?w.integral>0:w.integral==0);
  w.resetControl();assert(w.pwm==0&&w.integral==0);w.requested=-100;w.step(.025f);assert(w.pwm==-80);
  w.measured=-10000;w.step(.025f);assert(w.pwm==0); // Never force minimum when coasting above target.
  w.fail(wheelspeed::Fault::EncoderInvalid);assert(w.pwm==0&&w.integral==0);
 }
 assert(!c.twist(.1f,0,.2f));assert(c.singleTarget(0,100));float rpm=0;assert(!c.wheel[0].rpm(rpm));c.stop();
 c.wheel[1].healthy=false;assert(!countsSpeedReady(true,true,c));c.wheel[1].healthy=true;
 c.wheel[1].fault=wheelspeed::Fault::CountJump;assert(!countsSpeedReady(true,true,c));c.wheel[1].fault=wheelspeed::Fault::None;
 motorbench::Controller ctl(raw,true,200);ctl.speedInterface(speed);
 assert(run(ctl,"W1 101 1 1 HELLO",0).ok);assert(run(ctl,"W1 101 1 2 ARM",0).ok);
 const char* names[4]={"LF","LR","RF","RR"};unsigned seq=2,at=0;
 for(int wheel=0;wheel<4;++wheel)for(int sign=-1;sign<=1;sign+=2){
  char line[129];snprintf(line,sizeof line,"W1 101 1 %u SPEEDWHEEL %s %d 250 %u",++seq,names[wheel],sign*200,at+250);
  assert(run(ctl,line,at).ok&&ctl.speedMode()&&ctl.wheel()==wheel);
  for(int i=0;i<4;++i)assert(c.wheel[i].requested==(i==wheel?sign*200:0));
  at+=25;assert(c.tick(counts,valid,at));
  for(int i=0;i<4;++i)if(i!=wheel)assert(c.wheel[i].pwm==0);
 }
 char line[129];snprintf(line,sizeof line,"W1 101 1 %u SPEEDWHEEL XX 100 250 %u",++seq,at+250);
 assert(!run(ctl,line,at).ok&&!c.active);
 motorbench::Controller usb(raw,true,200);usb.speedInterface(speed);
 assert(run(usb,"M1 102 1 1 HELLO",at,false).ok);
 assert(run(usb,"M1 102 1 2 SPEEDWHEEL RR 200 250",at,false).ok);
 assert(!run(usb,"M1 102 1 2 SPEEDWHEEL LF 400 250",at,false).ok&&c.wheel[3].requested==200);
 usb.tick(at+250);assert(!c.active&&!usb.speedMode());
 assert(run(usb,"M1 102 2 3 STOP",at+250,false).ok);
 assert(run(usb,"M1 102 2 4 SPEEDWHEEL LF 200 250",at+250,false).ok);
 usb.maintenance(true);assert(!c.active&&usb.source()==0);usb.maintenance(false);
 assert(run(usb,"W1 103 1 1 HELLO",at+300,true,1).ok);
 assert(run(usb,"W1 103 1 2 ARM",at+300,true,1).ok);
 assert(run(usb,"W1 103 1 3 SPEEDWHEEL LF 200 250 750",at+500,true,1).ok&&c.active);
 usb.tick(750);assert(!c.active);
 assert(!c.singleTarget(4,100));
 char fields[896];assert(speedFields(fields,sizeof fields,c,"PWM",false));
 assert(strstr(fields,"\"rpm\":[null,null,null,null]")&&strstr(fields,"\"speedFault\""));
 c.wheel[0].config.cpr=100;c.wheel[0].measured=10;assert(speedFields(fields,sizeof fields,c,"PWM",false));assert(strstr(fields,"\"rpm\":[6.000,null,null,null]"));
 c.wheel[1].fail(wheelspeed::Fault::CountJump);assert(speedFields(fields,sizeof fields,c,"PWM",false));assert(strstr(fields,"COUNT_JUMP"));
 assert(!speedFields(fields,16,c,"PWM",false));
 // Reproduce observed stalled LF startup using requested PWM, not a real plant.
 c=wheelspeed::Chassis{};for(int i=0;i<4;++i)c.wheel[i].config=speedParameters(i);
 c.wheel[0].config.kp=0;c.wheel[0].config.ki=0;c.wheel[0].config.feedForward=.02f;c.wheel[0].config.acceleration=100000;c.wheel[0].config.minimumPwm=40; // Force historical constant40 stimulus; preserve its exact fault/stop assertions.
 int32_t stalledCounts[4]{};assert(c.tick(stalledCounts,valid,0));
 motorbench::Controller blocked(raw,true,200);blocked.speedInterface(speed);
 assert(run(blocked,"W1 900 1 1 HELLO",0).ok);assert(run(blocked,"W1 900 1 2 ARM",0).ok);
 unsigned stalledSeq=2;uint32_t failedAt=0;
 for(uint32_t now=25;now<=1000;now+=25){
  if(now==25||now%100==0){char request[129];snprintf(request,sizeof request,"W1 900 1 %u SPEEDWHEEL LF -2000 200 %u",++stalledSeq,now+200);assert(run(blocked,request,now).ok);}
  blocked.tick(now);assert(!blocked.watchdogExpired());
  if(now>=50)stalledCounts[0]=-1; // One pulse, then continuous encoder silence.
  if(!c.tick(stalledCounts,valid,now)){blocked.fault();failedAt=now;break;}
  assert(c.wheel[0].pwm==-40);for(int i=1;i<4;++i)assert(c.wheel[i].pwm==0);
 }
 assert(failedAt==650&&c.wheel[0].fault==wheelspeed::Fault::NoResponse);
 assert(blocked.faulted()&&!blocked.armed()&&!c.active);
 for(auto& w:c.wheel)assert(w.pwm==0&&w.requested==0&&w.integral==0);
 assert(run(blocked,"W1 900 3 20 STOP",failedAt).ok);assert(blocked.faulted());
 auto deniedArm=run(blocked,"W1 900 3 21 ARM",failedAt);assert(!deniedArm.ok&&!strcmp(deniedArm.reason,"DISABLED_OR_FAULT"));
 auto deniedMotion=run(blocked,"W1 900 3 22 SPEEDWHEEL RR 2000 200 900",failedAt);assert(!deniedMotion.ok&&!strcmp(deniedMotion.reason,"HARDWARE_FAULT"));
 blocked.release();auto deniedHello=run(blocked,"W1 901 1 1 HELLO",failedAt);assert(!deniedHello.ok&&!strcmp(deniedHello.reason,"HARDWARE_FAULT"));assert(!run(blocked,"W1 901 1 2 ARM",failedAt).ok);
 puts("startup regression PASS: P/PI stays at floor40, one pulse then NO_RESPONSE at650ms, leases renewed, all-zero latched across STOP/ARM/other-wheel/reconnect");
 puts("calibration PASS: single-wheel targets/PWM, +/- four wheels, replay/expiry, OTA/BLE constraints, unknown/calibrated RPM, fault fields");
 // B4c-14 / B4c-15: the configuration consistency and the placeholder provenance are checkable.
 assert(encoderPolarityConsistent());
 assert(!strcmp(encoderPolarityToken(),"CONFIG_MATCHED"));
 motionparams::resetForTest();
 assert(motionparams::settings().cpr[0]==placeholders::kCpr);
 assert(motionparams::settings().diameterM[0]==placeholders::kWheelDiameterM);
 assert(!strcmp(motionparams::calibrationSource(),placeholders::kSource));
 puts("config PASS: motor/encoder polarity bits agree; uncalibrated defaults report their placeholder source");
}
