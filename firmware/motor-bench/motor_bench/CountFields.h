#pragma once
#include "SpeedControl.h"
#include "Safety.h"
#include <stdio.h>
// Dedicated bounded response: the existing full W1 STATUS is already near its 2048-byte limit.
inline bool countGoalFields(char* out,size_t size,const wheelspeed::CountGoal& g,uint32_t boot,
    const motorbench::Reply& reply,bool available,uint32_t now) {
  int n=snprintf(out,size,"{\"protocol\":\"ESP-COMM/1.1\",\"boot\":%lu,\"at\":%lu,\"session\":%ld,\"epoch\":%ld,\"seq\":%ld,\"ok\":true,\"result\":\"GOALSTATUS\",\"available\":%s,\"goal\":{\"session\":%ld,\"epoch\":%ld,\"seq\":%ld,\"state\":\"%s\",\"reason\":\"%s\",\"delta\":[%ld,%ld,%ld,%ld],\"progress\":[%ld,%ld,%ld,%ld]}}",
    (unsigned long)boot,(unsigned long)now,long(reply.session),long(reply.epoch),long(reply.seq),available?"true":"false",
    long(g.session),long(g.epoch),long(g.seq),wheelspeed::goalStateName(g.state),g.reason,
    long(g.delta[0]),long(g.delta[1]),long(g.delta[2]),long(g.delta[3]),
    long(g.progress[0]),long(g.progress[1]),long(g.progress[2]),long(g.progress[3]));
  return n>=0 && size_t(n)<size;
}
