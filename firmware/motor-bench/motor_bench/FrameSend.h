#pragma once
#include <stddef.h>
#include <stdint.h>
#include <errno.h>

// Retry transient backpressure outside the safety lock; never wait past this frame's budget.
template<class Send,class Clock,class Yield>
size_t sendBoundedFrame(const char* data,size_t length,uint32_t budgetMs,Send send,Clock now,Yield yield) {
  const uint32_t start=now();size_t written=0;
  while(written<length) {
    const int n=send(data+written,length-written);
    if(n>0) {
      if(size_t(n)>length-written){errno=EINVAL;return written;}
      written+=size_t(n);
      if(written==length)return written;
    } else if(n==0){errno=0;return written;}
    else if(errno!=EAGAIN && errno!=EWOULDBLOCK && errno!=EINTR)return written;
    if(uint32_t(now()-start)>=budgetMs){errno=EAGAIN;return written;}
    yield();
    if(uint32_t(now()-start)>=budgetMs){errno=EAGAIN;return written;}
  }
  return written;
}
