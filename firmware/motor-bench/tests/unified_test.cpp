#include "../motor_bench/Safety.h"
#include "../motor_bench/Config.h"
#include <assert.h>
static bool active=false;
static bool raw(int,int,int){active=false;return true;}
static bool speed(int,int,int){active=true;return true;}
static motorbench::Reply run(motorbench::Controller& c,const char* text,uint32_t at,int source){char data[129];strcpy(data,text);return source==3?c.execute(data,at):c.executeWifi(data,at,source);}
int main(){
 static_assert(CLOSED_LOOP_PHYSICAL_ENABLED==(MIBOT_COUNTS_SPEED_EXPERIMENT!=0));
 static_assert(!COUNT_TARGET_HARDWARE_QUALIFIED);static_assert(TRACK_WIDTH_M>0);
 motorbench::Controller c(raw,true,200);c.speedInterface(speed);
 assert(run(c,"W1 71 1 1 HELLO",0,2).ok);assert(run(c,"W1 71 1 2 ARM",1,2).ok);
 assert(run(c,"W1 71 1 3 SPEED 300 300 250 252",2,2).ok&&active&&c.speedMode());
 assert(!run(c,"M1 72 1 1 HELLO",3,3).ok&&active);
 assert(!run(c,"M1 72 1 2 TAKEOVER",4,3).ok&&active);
 c.tick(252);assert(!active);
 assert(run(c,"M1 72 2 3 TAKEOVER",253,3).ok&&!active&&!c.armed());
 assert(run(c,"M1 72 2 4 ARM",254,3).ok);
 assert(!run(c,"W1 71 1 4 SPEED 300 300 250 254",4,2).ok&&!active);
 assert(run(c,"M1 72 2 5 SPEED 300 300 250",255,3).ok&&active);
 c.maintenance(true);assert(!active&&!c.speedMode()&&c.source()==0);
 assert(!run(c,"M1 73 1 1 SPEED 300 300 250",6,3).ok&&!active);
 c.maintenance(false);assert(run(c,"M1 73 1 1 HELLO",7,3).ok);
 assert(run(c,"M1 73 1 2 SPEED 300 300 250",8,3).ok&&active);
 assert(run(c,"M1 73 1 3 HEARTBEAT",200,3).ok);c.tick(258);assert(!active&&!c.speedMode());
 c.release();assert(run(c,"W1 74 1 1 HELLO",259,1).ok);assert(run(c,"W1 74 1 2 ARM",260,1).ok);
 assert(run(c,"W1 74 1 3 SPEED 300 300 250 511",261,1).ok&&active);
 c.tick(511);assert(!active&&!c.armed());
 puts("unified PASS: explicit USB speed takeover / OTA cancels targets / heartbeat does not extend SPEED / BLE SPEED software parity / capability never grants count qualification");
}
