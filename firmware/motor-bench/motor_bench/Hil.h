#pragma once
#include <stdint.h>
#include <limits.h>

// HIL encoder injection (docs/hil/HIL_CONTRACT.md v1 §3).
//
// The injected counters enter encoderCounts[] — the same array the PCNT sampler writes and
// wheelspeed::Chassis reads. Nothing here touches a wheel target, a measured rate or a fault.
// HIL is a feedback source, not a way to command motion.
namespace motorbench {
struct Hil {
  // Contract: >200 ms without HILFEED is a feedback interruption and takes the existing fault path.
  static constexpr uint32_t feedTimeoutMs=200;
  // Cumulative offset from the HILON origin; bounds only the wire value, never the count space.
  static constexpr int32_t maxOffset=100000000;
  bool active=false, fed=false, timedOut=false;
  // Set by HILFEED/HILON and consumed by the control tick: one control sample per injection,
  // so the PI never measures a zero delta between 50 Hz feeds.
  bool pending=false;
  int32_t origin[4]{}, offset[4]{};
  uint32_t at=0;
  void begin(const int32_t counts[4],uint32_t now) {
    active=true;fed=false;timedOut=false;pending=true;at=now;
    for(int i=0;i<4;++i){origin[i]=counts[i];offset[i]=0;}
  }
  void end() {active=false;fed=false;timedOut=false;pending=false;for(int i=0;i<4;++i)offset[i]=0;}
  bool feed(const int32_t values[4],uint32_t now) {
    if(!active || timedOut) return false;
    for(int i=0;i<4;++i) {
      int32_t value=values[i];
      offset[i]=value<-maxOffset?-maxOffset:(value>maxOffset?maxOffset:value);
    }
    at=now;fed=true;pending=true;return true;
  }
  int32_t count(int i) const {
    int64_t sum=int64_t(origin[i])+int64_t(offset[i]);
    return sum>INT32_MAX?INT32_MAX:(sum<INT32_MIN?INT32_MIN:int32_t(sum));
  }
  // Latches once; the operator must send HILOFF (or reboot) to restore the real encoders.
  bool stale(uint32_t now) {
    if(!active || timedOut || uint32_t(now-at)<=feedTimeoutMs) return false;
    timedOut=true;pending=false;return true;
  }
};
// Feed-driven HIL: Chassis samples only when a feed marks the tick pending, and it latches
// Fault::Timing permanently when more than 100 ms elapsed since its last sample. The contract
// allows up to 200 ms between feeds, so a gap in that band is a discontinuity (the rate across it
// is unknown), not a control-loop fault. Callers re-base the clock and the wheel baselines.
inline bool controlGap(bool hilActive,bool started,uint32_t at,uint32_t now) {
  return hilActive && started && uint32_t(now-at)>100;
}
// Single read path: in HIL the sampled PCNT values are replaced, never merged. Outside HIL the
// previous rule stands — an invalid channel keeps its last known count and only latches validity.
// The sampler's own representation is `int`; the control arrays are `int32_t`, so both widths
// are accepted instead of casting one onto the other.
template<class Count,class Sampled>
inline void effective(Count counts[4],bool valid[4],const Hil& hil,const Sampled sampled[4],const bool sampledValid[4]) {
  for(int i=0;i<4;++i) {
    if(hil.active) {counts[i]=Count(hil.count(i));valid[i]=!hil.timedOut;}
    else {if(sampledValid[i])counts[i]=Count(sampled[i]);valid[i]=sampledValid[i];}
  }
}
}
