#pragma once
#include <Preferences.h>
#include "WifiSecrets.h"
#include "CommSecrets.h"
// Stage 1 of the dual-online design (2026-12-01 verdict): AP and STA become two independent state
// machines and profile 1 (phone hotspot) leaves the automatic rotation. Default OFF; with this at 0
// the legacy profile rotation and the AP/STA interaction stay exactly as they were. Switch it on
// for an experiment with:
//   scripts/build-firmware.ps1 -ExtraFlags '-DMIBOT_WIFI_DUAL_ONLINE=1'
#ifndef MIBOT_WIFI_DUAL_ONLINE
#define MIBOT_WIFI_DUAL_ONLINE 0
#endif
static_assert(MIBOT_WIFI_DUAL_ONLINE == 0 || MIBOT_WIFI_DUAL_ONLINE == 1,
    "MIBOT_WIFI_DUAL_ONLINE must be 0 or 1");
static Preferences commNvs;
static String netSsid[3],netPassword[3];
static const char* netNames[]={"PC","PHONE","AP"};
static void loadNetworkConfig() {
  commNvs.begin("mibot-comm",false);
  const char* ssid[]={MIBOT_WIFI_SSID,MIBOT_PHONE_SSID,MIBOT_AP_SSID};
  const char* password[]={MIBOT_WIFI_PASSWORD,MIBOT_PHONE_PASSWORD,MIBOT_AP_PASSWORD};
  // key must hold "profile0".."profile2" (8 chars + NUL); the old char[8] truncated all three to "profile".
  for(int i=0;i<3;++i) {char key[16];snprintf(key,sizeof key,"profile%d",i);String value=commNvs.getString(key,"");int split=value.indexOf('\n');
    netSsid[i]=split>0?value.substring(0,split):String(ssid[i]);netPassword[i]=split>0?value.substring(split+1):String(password[i]);}
}
static bool saveNetworkConfig(char* data) {
  char* ssid=strchr(data,'\n');if(!ssid)return false;*ssid++=0;
  char* password=strchr(ssid,'\n');if(!password)return false;*password++=0;
  int profile=-1;for(int i=0;i<3;++i)if(!strcmp(data,netNames[i]))profile=i;
  if(profile<0 || !*ssid || strlen(ssid)>32 || strlen(password)<8 || strlen(password)>63 || strchr(password,'\n'))return false;
  char key[16];snprintf(key,sizeof key,"profile%d",profile);if(!commNvs.putString(key,String(ssid)+"\n"+password))return false;
  netSsid[profile]=ssid;netPassword[profile]=password;return true;
}
