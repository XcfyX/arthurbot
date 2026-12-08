#include "../motor_bench/Safety.h"
#ifdef NDEBUG
#error Tests require active assertions
#endif
#include <assert.h>
static int writes=0;
static bool raw(int l,int r,int){assert(!l && !r);++writes;return true;}
static motorbench::Reply run(motorbench::Controller& c,int sid,int epoch,int seq,const char* op,uint32_t now,int source) {
  char data[129];snprintf(data,sizeof data,"W1 %d %d %d %s",sid,epoch,seq,op);return c.executeWifi(data,now,source);
}
int main(){
  motorbench::Controller c(raw,false);uint32_t base=UINT32_MAX-60000;
  assert(run(c,71,1,1,"HELLO",base,1).ok);
  int seq=1;
  // Two minutes across both the historical 40 s failure point and millis wrap. No ARM.
  for(uint32_t elapsed=250;elapsed<=120000;elapsed+=250) {
    c.releaseWifi(); // Wi-Fi outage/profile recovery must not release BLE.
    assert(run(c,72,1,++seq,"STATUS",base+elapsed,2).ok);
    assert(!run(c,72,1,seq,"HELLO",base+elapsed,2).ok);
    assert(run(c,71,1,++seq,"HEARTBEAT",base+elapsed,1).ok);
    assert(c.source()==1 && c.session()==71 && c.epoch()==1 && !c.armed());
    assert(!run(c,71,1,seq-1,"HEARTBEAT",base+elapsed,1).ok); // Delayed ACK/seq cannot refresh state.
  }
  c.tick(base+121500);assert(c.source()==0 && c.retiredSession(1,71));
  assert(!run(c,71,1,++seq,"HELLO",base+121501,1).ok);
  assert(run(c,73,1,1,"HELLO",base+121502,1).ok && !c.armed());
  assert(!run(c,71,1,++seq,"HEARTBEAT",base+121503,1).ok && c.session()==73);
  assert(writes>0);puts("long_link PASS: 120s synthetic / 480 WiFi losses / wrap / session idle retirement / old-seq rejection; device NOT_RUN");
}
