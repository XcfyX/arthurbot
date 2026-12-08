#include "../motor_bench/ControlFrame.h"
#include <assert.h>
#include <stdio.h>
int main() {
 assert(!idleControlExpired(false,false,0,6000));
 assert(!idleControlExpired(true,true,0,6000)); // never evict a live owner
 assert(!idleControlExpired(true,false,0,4999));
 assert(idleControlExpired(true,false,0,5000));
 assert(idleControlExpired(true,false,UINT32_MAX-4000,1000));
 assert(!idleControlExpired(true,false,UINT32_MAX-100,1000));
 char wire[2052],text[2049];
 assert(packControlReply(wire,sizeof wire,"{}")==4);
 assert((unsigned char)wire[0]==0x81 && wire[1]==2 && !memcmp(wire+2,"{}",2));
 const size_t sizes[]={125,126,255,256,2047};
 for(size_t size: sizes) {
  memset(text,'x',size);text[size]=0;size_t header=size<=125?2:4;
  assert(packControlReply(wire,sizeof wire,text)==size+header);
  assert((unsigned char)wire[1]==(header==2?size:126));
  if(header==4)assert(((unsigned char)wire[2]*256u+(unsigned char)wire[3])==size);
  assert(!memcmp(wire+header,text,size));
  assert(packControlReply(wire,size+header-1,text)==0);
 }
 assert(packControlReply(wire,sizeof wire,"")==0);
 memset(text,'x',2048);text[2048]=0;assert(packControlReply(wire,sizeof wire,text)==0);
 puts("PASS: exact unmasked text frame, 125/126/255/256/2047 boundaries and oversized/short buffer rejection");
}
