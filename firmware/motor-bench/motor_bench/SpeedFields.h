#pragma once
#include "SpeedControl.h"
#include <stdio.h>
// Compact optional fields shared by HTTP/W1/telemetry snapshots; no ownership changes.
inline bool speedFields(char* out,size_t size,const wheelspeed::Chassis& chassis,const char* mode,bool available) {
  char rpm[4][24];unsigned healthy=0;
  for(int i=0;i<4;++i) {
    float value=0;if(chassis.wheel[i].rpm(value))snprintf(rpm[i],sizeof rpm[i],"%.3f",double(value));
    else snprintf(rpm[i],sizeof rpm[i],"null");
    if(chassis.wheel[i].healthy)healthy|=1u<<i;
  }
  const auto& w=chassis.wheel;
  int n=snprintf(out,size,"\"controlMode\":\"%s\",\"speedAvailable\":%s,\"measuredCps\":[%.3f,%.3f,%.3f,%.3f],\"targetCps\":[%.3f,%.3f,%.3f,%.3f],\"requestedCps\":[%.3f,%.3f,%.3f,%.3f],\"rawCps\":[%.3f,%.3f,%.3f,%.3f],\"errorCps\":[%.3f,%.3f,%.3f,%.3f],\"rpm\":[%s,%s,%s,%s],\"speedHealthy\":%u,\"speedFault\":[\"%s\",\"%s\",\"%s\",\"%s\"],\"disabled\":[%s,%s,%s,%s],\"speedAt\":%lu,\"speedTimingGapMs\":%lu",
    mode,available?"true":"false",double(w[0].measured),double(w[1].measured),double(w[2].measured),double(w[3].measured),
    double(w[0].target),double(w[1].target),double(w[2].target),double(w[3].target),
    double(w[0].requested),double(w[1].requested),double(w[2].requested),double(w[3].requested),
    double(w[0].rawRate),double(w[1].rawRate),double(w[2].rawRate),double(w[3].rawRate),
    double(w[0].error),double(w[1].error),double(w[2].error),double(w[3].error),
    rpm[0],rpm[1],rpm[2],rpm[3],healthy,wheelspeed::reason(w[0].fault),wheelspeed::reason(w[1].fault),wheelspeed::reason(w[2].fault),wheelspeed::reason(w[3].fault),
    w[0].disabled?"true":"false",w[1].disabled?"true":"false",w[2].disabled?"true":"false",w[3].disabled?"true":"false",
    static_cast<unsigned long>(chassis.at),static_cast<unsigned long>(chassis.timingGapMs));
  return n>=0&&size_t(n)<size;
}
