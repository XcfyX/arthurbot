#include "../motor_bench/FrameSend.h"
#include <assert.h>
#include <string>
#include <vector>
#include <stdio.h>
int main() {
  const std::string payload="a complete websocket frame";
  for(const std::vector<int>& writes:std::vector<std::vector<int>>{{-1,3,100},{2,-1,100},{100},{-2},{0}}) {
    uint32_t clock=0;size_t call=0;std::string actual;
    auto send=[&](const char* p,size_t n){int r=writes[call<writes.size()?call++:writes.size()-1];if(r<0){errno=r==-1?EAGAIN:EPIPE;return -1;}if(size_t(r)>n)r=int(n);actual.append(p,size_t(r));return r;};
    size_t sent=sendBoundedFrame(payload.data(),payload.size(),8,send,[&](){return clock;},[&](){++clock;});
    assert(sent==actual.size());assert(payload.substr(0,sent)==actual);
    if(writes[0]>0||writes[0]==-1)assert(actual==payload);else assert(sent==0);
  }
  for(uint32_t start:{0u,UINT32_MAX-3u}) {
    uint32_t clock=start;unsigned calls=0;
    size_t sent=sendBoundedFrame(payload.data(),payload.size(),8,[&](const char*,size_t){++calls;errno=EAGAIN;return -1;},[&](){return clock;},[&](){++clock;});
    assert(sent==0&&calls==8&&uint32_t(clock-start)==8);
  }
  uint32_t clock=0;int calls=0;
  size_t sent=sendBoundedFrame(payload.data(),payload.size(),8,[&](const char*,size_t){if(++calls==1)return 3;errno=EAGAIN;return -1;},[&](){return clock;},[&](){++clock;});
  assert(sent==3&&clock==8);
  puts("PASS bounded frame writes: partial/EAGAIN/recovery/permanent failure/zero send/deadline/wrap; device NOT_RUN");
}
