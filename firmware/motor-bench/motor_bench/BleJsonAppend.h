#pragma once
// Fixed-capacity JSON assembly for the NimBLE host callbacks (WO-Q2A2).
//
// Why this exists: onRead used snprintf for the full STATUS object, and _svfprintf_r's
// entry frame alone measured 800 B on the 5120 B nimble_host task. The callback ran out
// of stack (SP 20 B from the bottom, CONFIG_FREERTOS_WATCHPOINT_END_OF_STACK hit). This
// header only copies literals, formats decimal integers, selects true/false, and appends
// with an explicit length check. It must never call printf/snprintf/sprintf.
//
// Overflow semantics match the format-string versions it replaces: a value is accepted
// only when the complete string, including its terminating NUL, fits. A rejected append
// marks the buffer failed and leaves the partial text in place; the caller then replaces
// the whole object with the explicit fallback frame (same decision as snprintf returning
// >= sizeof buffer). Never hand a truncated JSON object to a BLE client.
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace mibotjson {

class AppendBuffer {
 public:
  AppendBuffer(char* out,size_t capacity)
    :out_(out),capacity_(capacity),length_(0),failed_(false) {
    if(out_ && capacity_)out_[0]='\0';
  }

  void reset() {
    length_=0;failed_=false;
    if(out_ && capacity_)out_[0]='\0';
  }
  bool ok() const {return !failed_;}
  size_t length() const {return length_;}

  // Copy exactly `bytes` bytes; the trailing NUL also has to fit.
  AppendBuffer& raw(const char* text,size_t bytes) {
    if(failed_)return *this;
    if(!out_ || !capacity_ || !text){failed_=true;return *this;}
    if(bytes>=capacity_-length_){failed_=true;return *this;}
    memcpy(out_+length_,text,bytes);
    length_+=bytes;
    out_[length_]='\0';
    return *this;
  }

  // Compile-time literal: the array bound is the byte count, no strlen in a callback.
  template<size_t N> AppendBuffer& lit(const char (&text)[N]) {
    return raw(text,N-1);
  }

  // Runtime NUL-terminated text: firmware id, controller latch tokens.
  AppendBuffer& string(const char* text) {
    return raw(text,text?strlen(text):0);
  }

  AppendBuffer& boolean(bool value) {
    return value?raw("true",4):raw("false",5);
  }

  // Same digits as %u / %lu for a 32-bit unsigned value.
  AppendBuffer& u32(uint32_t value) {
    char reversed[10];
    size_t digits=0;
    do {
      reversed[digits++]=char('0'+value%10u);
      value/=10u;
    } while(value);
    char ordered[10];
    for(size_t i=0;i<digits;++i)ordered[i]=reversed[digits-1-i];
    return raw(ordered,digits);
  }

  // Same digits as %d / %ld for a 32-bit signed value, including INT32_MIN.
  AppendBuffer& i32(int32_t value) {
    if(value<0) {
      lit("-");
      return u32(uint32_t(0u-uint32_t(value)));
    }
    return u32(uint32_t(value));
  }

 private:
  char* out_;
  size_t capacity_;
  size_t length_;
  bool failed_;
};

// Values read by BleRemote.h onRead under the motor mutex. Kept as a plain aggregate so
// the frame itself can live in static storage and cost the NimBLE host task no stack.
struct BleStatusValues {
  uint32_t boot;
  const char* firmware;
  uint32_t at;
  int32_t session;
  int32_t epoch;
  int32_t source;
  int32_t ownerSession;
  uint32_t stopCounter;
  bool enabled;
  bool armed;
  bool faulted;
  const char* faultReason;
  bool watchdogExpired;
  int32_t network;
  int32_t bleConnections;
  int32_t manualPwmCeiling;
  bool estopLatched;
  bool degraded;
  uint32_t wheelMask;
  uint32_t autoSuspect;
  int32_t pwm[4];
  int32_t counts[4];
  uint32_t latchSeq;
  const char* estopReason;
  const char* latchSource;
};

// Byte-for-byte the object the old onRead snprintf produced.
inline bool writeBleStatus(char* out,size_t capacity,const BleStatusValues& v) {
  AppendBuffer json(out,capacity);
  json.lit("{\"boot\":").u32(v.boot)
    .lit(",\"protocol\":\"ESP-COMM/1.1\",\"firmware\":\"").string(v.firmware)
    .lit("\",\"at\":").u32(v.at)
    .lit(",\"session\":").i32(v.session)
    .lit(",\"epoch\":").i32(v.epoch)
    .lit(",\"source\":").i32(v.source)
    .lit(",\"ownerSession\":").i32(v.ownerSession)
    .lit(",\"stopCounter\":").u32(v.stopCounter)
    .lit(",\"enabled\":").boolean(v.enabled)
    .lit(",\"armed\":").boolean(v.armed)
    .lit(",\"fault\":").boolean(v.faulted)
    .lit(",\"faultReason\":\"").string(v.faultReason)
    .lit("\",\"watchdogExpired\":").boolean(v.watchdogExpired)
    .lit(",\"network\":").i32(v.network)
    .lit(",\"bleConnections\":").i32(v.bleConnections)
    .lit(",\"manualPwmCeiling\":").i32(v.manualPwmCeiling)
    .lit(",\"estopLatched\":").boolean(v.estopLatched)
    .lit(",\"degraded\":").boolean(v.degraded)
    .lit(",\"wheelMask\":").u32(v.wheelMask)
    .lit(",\"autoSuspect\":").u32(v.autoSuspect)
    .lit(",\"pwm\":[").i32(v.pwm[0]).lit(",").i32(v.pwm[1])
    .lit(",").i32(v.pwm[2]).lit(",").i32(v.pwm[3])
    .lit("],\"counts\":[").i32(v.counts[0]).lit(",").i32(v.counts[1])
    .lit(",").i32(v.counts[2]).lit(",").i32(v.counts[3])
    .lit("],\"lq\":").u32(v.latchSeq)
    .lit(",\"lr\":\"").string(v.estopReason)
    .lit("\",\"ls\":\"").string(v.latchSource)
    .lit("\"}");
  return json.ok();
}

// Explicit ok=false frame used when the full object does not fit; byte-for-byte the old
// STATUS_OVERFLOW snprintf. The caller passes the fresh at that the old code sampled.
inline bool writeBleStatusOverflow(char* out,size_t capacity,uint32_t boot,uint32_t at) {
  AppendBuffer json(out,capacity);
  json.lit("{\"boot\":").u32(boot)
    .lit(",\"protocol\":\"ESP-COMM/1.1\",\"ok\":false,\"result\":\"STATUS_OVERFLOW\",\"at\":").u32(at)
    .lit("}");
  return json.ok();
}

// Generic W1 completion ACK (onWrite's last else). Same appender, no printf dependency.
inline bool writeBleAck(char* out,size_t capacity,uint32_t boot,int32_t session,int32_t epoch,
                        int32_t seq,uint32_t at,bool ok,const char* result) {
  AppendBuffer json(out,capacity);
  json.lit("{\"boot\":").u32(boot)
    .lit(",\"protocol\":\"ESP-COMM/1.1\",\"session\":").i32(session)
    .lit(",\"epoch\":").i32(epoch)
    .lit(",\"seq\":").i32(seq)
    .lit(",\"at\":").u32(at)
    .lit(",\"ok\":").boolean(ok)
    .lit(",\"result\":\"").string(result)
    .lit("\"}");
  return json.ok();
}

// WO-Q2A2-FIX1: ACK fallback when writeBleAck rejects the object (a value that does not fit).
// The caller must never keep the partial frame, and this fallback carries no variable field at
// all, so it is two literal copies - no boot/session/seq text from the failed attempt.
inline bool writeBleAckOverflow(char* out,size_t capacity) {
  AppendBuffer json(out,capacity);
  json.lit("{\"ok\":false,\"result\":\"ACK_OVERFLOW\"}");
  return json.ok();
}

} // namespace mibotjson
