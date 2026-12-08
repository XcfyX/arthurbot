// WO-Q2A2: the STATUS frame is assembled by the fixed-capacity appender in BleJsonAppend.h.
// Every frame below is compared byte-for-byte with the snprintf version it replaced. The old
// format strings are copied verbatim from BleRemote.h at 865d513e.
#include "../motor_bench/BleJsonAppend.h"
#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

namespace {

const char* const kOldStatusFormat=
  "{\"boot\":%lu,\"protocol\":\"ESP-COMM/1.1\",\"firmware\":\"%s\",\"at\":%lu,"
  "\"session\":%ld,\"epoch\":%ld,\"source\":%d,\"ownerSession\":%ld,\"stopCounter\":%lu,"
  "\"enabled\":%s,\"armed\":%s,\"fault\":%s,\"faultReason\":\"%s\",\"watchdogExpired\":%s,"
  "\"network\":%d,\"bleConnections\":%d,\"manualPwmCeiling\":%d,\"estopLatched\":%s,"
  "\"degraded\":%s,\"wheelMask\":%u,\"autoSuspect\":%u,"
  "\"pwm\":[%d,%d,%d,%d],\"counts\":[%d,%d,%d,%d],"
  "\"lq\":%lu,\"lr\":\"%s\",\"ls\":\"%s\"}";
const char* const kOldOverflowFormat=
  "{\"boot\":%lu,\"protocol\":\"ESP-COMM/1.1\",\"ok\":false,"
  "\"result\":\"STATUS_OVERFLOW\",\"at\":%lu}";
const char* const kOldAckFormat=
  "{\"boot\":%lu,\"protocol\":\"ESP-COMM/1.1\",\"session\":%ld,\"epoch\":%ld,"
  "\"seq\":%ld,\"at\":%lu,\"ok\":%s,\"result\":\"%s\"}";

std::string referenceStatus(const mibotjson::BleStatusValues& v,uint32_t overflowAt) {
  char buf[512];
  const int n=std::snprintf(buf,sizeof buf,kOldStatusFormat,
    (unsigned long)v.boot,v.firmware,(unsigned long)v.at,long(v.session),long(v.epoch),
    int(v.source),long(v.ownerSession),(unsigned long)v.stopCounter,
    v.enabled?"true":"false",v.armed?"true":"false",v.faulted?"true":"false",
    v.faulted?v.faultReason:"NONE",v.watchdogExpired?"true":"false",
    int(v.network),int(v.bleConnections),int(v.manualPwmCeiling),
    v.estopLatched?"true":"false",v.degraded?"true":"false",
    unsigned(v.wheelMask),unsigned(v.autoSuspect),
    int(v.pwm[0]),int(v.pwm[1]),int(v.pwm[2]),int(v.pwm[3]),
    int(v.counts[0]),int(v.counts[1]),int(v.counts[2]),int(v.counts[3]),
    (unsigned long)v.latchSeq,v.estopReason,v.latchSource);
  if(n<0 || size_t(n)>=sizeof buf)
    std::snprintf(buf,sizeof buf,kOldOverflowFormat,(unsigned long)v.boot,(unsigned long)overflowAt);
  return std::string(buf);
}

// Mirrors onRead: append the object, and if the append rejected any value replace the whole
// thing with the explicit overflow frame. Canaries prove nothing was written past `buf`.
std::string appendedStatus(const mibotjson::BleStatusValues& v,uint32_t overflowAt,bool* fitsOut=nullptr) {
  struct Guard {
    unsigned char pre[16];
    char buf[512];
    unsigned char post[16];
  } g;
  std::memset(&g,0xA5,sizeof g);
  const bool fits=mibotjson::writeBleStatus(g.buf,sizeof g.buf,v);
  if(!fits)mibotjson::writeBleStatusOverflow(g.buf,sizeof g.buf,v.boot,overflowAt);
  for(unsigned char c:g.pre)assert(c==0xA5);
  for(unsigned char c:g.post)assert(c==0xA5);
  if(fitsOut)*fitsOut=fits;
  return std::string(g.buf);
}

mibotjson::BleStatusValues baseValues() {
  mibotjson::BleStatusValues v{};
  v.boot=123456789u;
  v.firmware="esp-final-865d513e0000";
  v.at=987654u;
  v.session=12345;
  v.epoch=17;
  v.source=1;
  v.ownerSession=4242;
  v.stopCounter=3;
  v.enabled=true;
  v.armed=true;
  v.faulted=false;
  v.faultReason="NONE";
  v.watchdogExpired=false;
  v.network=2;
  v.bleConnections=1;
  v.manualPwmCeiling=200;
  v.estopLatched=false;
  v.degraded=false;
  v.wheelMask=0;
  v.autoSuspect=0;
  for(int i=0;i<4;++i){v.pwm[i]=0;v.counts[i]=0;}
  v.latchSeq=0;
  v.estopReason="NONE";
  v.latchSource="NONE";
  return v;
}

void expectEqual(const mibotjson::BleStatusValues& v,const char* label,uint32_t overflowAt=0) {
  const std::string want=referenceStatus(v,overflowAt);
  const std::string got=appendedStatus(v,overflowAt);
  if(want!=got) {
    std::fprintf(stderr,"FAIL %s\n  want %s\n  got  %s\n",label,want.c_str(),got.c_str());
    std::exit(1);
  }
}

uint32_t renderedLength(const mibotjson::BleStatusValues& v) {
  char big[4096];
  if(!mibotjson::writeBleStatus(big,sizeof big,v))return 0;
  return uint32_t(std::strlen(big));
}

} // namespace

int main() {
  // 1. Ordinary values, including a degraded wheel mask and a latched fault.
  mibotjson::BleStatusValues v=baseValues();
  expectEqual(v,"normal");
  v.degraded=true;v.wheelMask=5;v.autoSuspect=2;v.estopLatched=true;
  v.faulted=true;v.faultReason="WATCHDOG";v.latchSeq=77;
  v.estopReason="MOTOR_TASK_STALL";v.latchSource="SERIAL";
  v.pwm[0]=120;v.pwm[1]=-120;v.pwm[2]=0;v.pwm[3]=4;
  v.counts[0]=123;v.counts[1]=-456;v.counts[2]=0;v.counts[3]=7;
  expectEqual(v,"degraded latched");

  // 2. Negative pwm/counts at the int32 edges.
  v=baseValues();
  v.pwm[0]=-200;v.pwm[1]=200;v.pwm[2]=-1;v.pwm[3]=1;
  v.counts[0]=INT32_MIN;v.counts[1]=-1;v.counts[2]=0;v.counts[3]=INT32_MAX;
  expectEqual(v,"negative edges");

  // 3. Zero and maximum identities.
  v=baseValues();
  v.session=0;v.epoch=0;v.stopCounter=0;v.latchSeq=0;
  expectEqual(v,"zero identity");
  v.session=INT32_MAX;v.epoch=INT32_MAX;v.ownerSession=INT32_MAX;
  v.stopCounter=UINT32_MAX;v.latchSeq=UINT32_MAX;
  v.boot=UINT32_MAX;v.at=UINT32_MAX;v.network=-1;v.source=0;v.bleConnections=0;
  expectEqual(v,"max identity");

  // 4. Overflow boundary: 511 bytes fits, 512 bytes must become the fallback frame.
  //    Start from empty lr/ls strings so each added character adds exactly one byte.
  v=baseValues();
  v.estopReason="";
  v.latchSource="";
  const uint32_t base=renderedLength(v);
  if(base==0 || base>=511){std::fprintf(stderr,"FAIL boundary base length %u\n",base);return 1;}
  const std::string lr511(size_t(511-base),'x');
  v.estopReason=lr511.c_str();
  bool fits=true;
  std::string got511=appendedStatus(v,555,&fits);
  if(!fits || got511.size()!=511){std::fprintf(stderr,"FAIL 511-byte frame did not fit (%zu)\n",got511.size());return 1;}
  expectEqual(v,"511 byte boundary",555);
  const std::string lr512(size_t(512-base),'x');
  v.estopReason=lr512.c_str();
  fits=true;
  const std::string got512=appendedStatus(v,555,&fits);
  if(fits){std::fprintf(stderr,"FAIL 512-byte frame was accepted\n");return 1;}
  if(got512!=referenceStatus(v,555)){
    std::fprintf(stderr,"FAIL 512-byte fallback differs\n  want %s\n  got  %s\n",
      referenceStatus(v,555).c_str(),got512.c_str());
    return 1;
  }
  if(got512.find("STATUS_OVERFLOW")==std::string::npos){
    std::fprintf(stderr,"FAIL 512-byte fallback is not STATUS_OVERFLOW: %s\n",got512.c_str());
    return 1;
  }

  // 5. The fallback object itself is byte-identical to the old snprintf, including edges.
  const uint32_t boots[]={0u,1u,4294967295u};
  const uint32_t ats[]={0u,987654u,4294967295u};
  for(uint32_t boot:boots)for(uint32_t at:ats) {
    char got[512],want[512];
    if(!mibotjson::writeBleStatusOverflow(got,sizeof got,boot,at)){
      std::fprintf(stderr,"FAIL overflow frame did not fit\n");return 1;
    }
    std::snprintf(want,sizeof want,kOldOverflowFormat,(unsigned long)boot,(unsigned long)at);
    if(std::strcmp(got,want)!=0){
      std::fprintf(stderr,"FAIL overflow frame %u/%u\n  want %s\n  got  %s\n",boot,at,want,got);
      return 1;
    }
  }

  // 6. Item 3: the generic W1 ACK keeps the same bytes without snprintf.
  struct AckCase {uint32_t boot;int32_t session,epoch,seq;uint32_t at;bool ok;const char* result;};
  const AckCase ackCases[]={
    {123456789u,12345,17,42,987654u,true,"HELLO"},
    {0u,0,0,0,0u,false,"SESSION"},
    {4294967295u,INT32_MAX,INT32_MAX,-1,4294967295u,true,"STOP"},
  };
  for(const AckCase& a:ackCases) {
    char got[512],want[512];
    if(!mibotjson::writeBleAck(got,sizeof got,a.boot,a.session,a.epoch,a.seq,a.at,a.ok,a.result)){
      std::fprintf(stderr,"FAIL ack frame did not fit\n");return 1;
    }
    std::snprintf(want,sizeof want,kOldAckFormat,(unsigned long)a.boot,long(a.session),
      long(a.epoch),long(a.seq),(unsigned long)a.at,a.ok?"true":"false",a.result);
    if(std::strcmp(got,want)!=0){
      std::fprintf(stderr,"FAIL ack %s\n  want %s\n  got  %s\n",a.result,want,got);
      return 1;
    }
  }

  std::puts("ble_json_append PASS: STATUS 511B fits / 512B falls back, "
            "byte-identical to snprintf for normal, negative, zero/max, boundary and ACK frames");
  return 0;
}
