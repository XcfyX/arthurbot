#pragma once
#include <stddef.h>
#include <string.h>
#include <stdint.h>
inline bool idleControlExpired(bool attached,bool hasOwner,uint32_t lastActivity,uint32_t now) {
  return attached && !hasOwner && uint32_t(now-lastActivity)>=5000;
}
inline size_t packControlReply(char* wire,size_t capacity,const char* text) {
  size_t length=strlen(text),header=length<=125?2:4;
  if(!length || length>2047 || capacity<length+header)return 0;
  wire[0]=char(0x81);wire[1]=length<=125?char(length):char(126);
  if(header==4){wire[2]=char(length>>8);wire[3]=char(length);}
  memcpy(wire+header,text,length);return length+header;
}
