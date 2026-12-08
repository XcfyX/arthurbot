#pragma once
#include <math.h>
#include <stdint.h>
#include <string.h>
#include "Placeholders.h"

// Runtime motion settings and the count-goal qualification gate.
//
// Why this file exists instead of more `constexpr` in Config.h: the owner has to calibrate and
// enable closed-loop motion at the bench without a rebuild, and the compiled CPR (2800) and wheel
// diameter (43 mm) are datasheet placeholders, never measurements. A value is therefore only
// "calibrated" when the operator asserted it *and* it passes the sanity gate; the compiled
// placeholders are not calibrated by construction.
//
// Deliberately free of Preferences/Arduino/FreeRTOS so the host tests compile it unchanged. The
// firmware supplies persistence through the callbacks at the bottom.

namespace motionparams {

struct Settings {
  float diameterM[4]={placeholders::kWheelDiameterM,placeholders::kWheelDiameterM,placeholders::kWheelDiameterM,placeholders::kWheelDiameterM};
  unsigned cpr[4]={placeholders::kCpr,placeholders::kCpr,placeholders::kCpr,placeholders::kCpr};
  float compensation[4]={1,1,1,1};
  unsigned wheelMask=0;          // bit i set <=> the operator asserted wheel i
  bool closedLoopRequested=false;
  bool steeringRequested=false;
  int steerKpPermille=0;
};

// Plausibility gates against typos, not measurements.
static constexpr float kMinDiameterM=.005f, kMaxDiameterM=.500f;
static constexpr unsigned kMinCpr=1, kMaxCpr=100000;
static constexpr float kMinCompensation=.50f, kMaxCompensation=2.00f;
static constexpr int kMaxSteerGainPermille=2000;

inline bool diameterOk(float m) {return isfinite(m)&&m>=kMinDiameterM&&m<=kMaxDiameterM;}
inline bool cprOk(unsigned c) {return c>=kMinCpr&&c<=kMaxCpr;}
inline bool compensationOk(float c) {return isfinite(c)&&c>=kMinCompensation&&c<=kMaxCompensation;}

inline bool wheelCalibrated(const Settings& s,int wheel) {
  return wheel>=0 && wheel<4 && (s.wheelMask&(1u<<wheel)) && diameterOk(s.diameterM[wheel]) &&
    cprOk(s.cpr[wheel]) && compensationOk(s.compensation[wheel]);
}
inline bool allWheelsCalibrated(const Settings& s) {
  for(int i=0;i<4;++i) if(!wheelCalibrated(s,i)) return false;
  return true;
}
inline unsigned calibratedMask(const Settings& s) {
  unsigned mask=0;
  for(int i=0;i<4;++i) if(wheelCalibrated(s,i)) mask|=1u<<i;
  return mask;
}
// Invalid stored values revert to explicit initial estimates and lose their measured bit.
inline bool valid(const Settings& s) {
  if(s.wheelMask>15 || s.steerKpPermille<0 || s.steerKpPermille>kMaxSteerGainPermille)return false;
  for(int i=0;i<4;++i)if(!diameterOk(s.diameterM[i]) || !cprOk(s.cpr[i]) || !compensationOk(s.compensation[i]))return false;
  return true;
}
inline void sanitize(Settings& s) {
  s.wheelMask&=15;
  for(int i=0;i<4;++i) {
    if(!diameterOk(s.diameterM[i]) || !cprOk(s.cpr[i]) || !compensationOk(s.compensation[i])) {
      s.wheelMask&=~(1u<<i);s.diameterM[i]=placeholders::kWheelDiameterM;s.cpr[i]=placeholders::kCpr;s.compensation[i]=1;
    }
  }
  if(s.steerKpPermille<0 || s.steerKpPermille>kMaxSteerGainPermille) s.steerKpPermille=0;
  if(!s.closedLoopRequested) s.steeringRequested=false;
  if(s.steeringRequested && s.steerKpPermille<=0) s.steeringRequested=false;
}

// Reasons are stable tokens so a host can tell "not calibrated" apart from "board is faulted".
static constexpr const char* kOk="NONE";

inline const char* closedLoopRefusal(const Settings& s) {
  if(!s.closedLoopRequested) return "CLOSED_LOOP_DISABLED";
  if(!allWheelsCalibrated(s)) return "UNCALIBRATED";
  return kOk;
}
inline const char* steeringRefusal(const Settings& s) {
  if(!s.steeringRequested) return "STEERING_DISABLED";
  if(!allWheelsCalibrated(s)) return "UNCALIBRATED";
  if(closedLoopRefusal(s)[0]!='N') return "NEEDS_CLOSED_LOOP";
  return kOk;
}
// The count-goal gate has its own prerequisites and is strictly narrower than the arm/lease path.
inline const char* countGateRefusal(const Settings& s,bool hardwareReady,bool faulted,
                                    bool watchdogExpired,bool buildEnabled) {
  if(!buildEnabled) return "COUNT_TARGET_UNSUPPORTED";
  if(faulted) return "HARDWARE_FAULT";
  if(watchdogExpired) return "WATCHDOG_EXPIRED";
  if(!hardwareReady) return "HARDWARE_NOT_READY";
  const char* loop=closedLoopRefusal(s);
  if(loop[0]!='N') return loop;
  return kOk;
}

// A wheel that travels further per count must be driven slower for the same command.
inline float compensatedTarget(const Settings& s,int wheel,float cps) {
  if(!wheelCalibrated(s,wheel)) return cps;
  return cps/s.compensation[wheel];
}

// Persistence callbacks. The firmware installs Preferences-backed implementations; a host test
// installs an in-memory one and thereby exercises the same save/load path.
using Store = bool(*)(const Settings& value);
using Load = bool(*)(Settings& value);
static Store g_store=nullptr;
static Load g_load=nullptr;
static Settings g_settings;
static bool g_loaded=false;

inline void installStore(Store store,Load load) {g_store=store;g_load=load;}

inline void load() {
  Settings s;
  if(g_load && g_load(s)) {sanitize(s);g_settings=s;}
  else g_settings=Settings{};
  g_loaded=true;
}
inline bool save(const Settings& in) {
  if(!valid(in) || !g_store)return false;
  Settings next=in;sanitize(next);
  if(!g_store(next))return false;
  g_settings=next;g_loaded=true;
  return true;
}
inline const Settings& settings() {if(!g_loaded) load();return g_settings;}
// B4c-15: one honest token for "where did these numbers come from". It is not a calibration
// measurement and must not be rendered as one.
inline const char* calibrationSource() {
  return allWheelsCalibrated(settings())?"OPERATOR_CALIBRATED":placeholders::kSource;
}
inline void resetForTest() {g_settings=Settings{};g_loaded=true;}

} // namespace motionparams
