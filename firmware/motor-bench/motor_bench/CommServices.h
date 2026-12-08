#pragma once
#include "FrameSend.h"
#include "HttpReply.h"
#include <esp_ota_ops.h>
#include <esp_app_desc.h>
#include <esp_system.h>
#include <esp_core_dump.h>
#include <esp_wifi.h>
#include <esp_attr.h>
#include <sdkconfig.h>
#include <mbedtls/sha256.h>
#include "NetworkConfig.h"
#include "BootHealth.h"
#include "LidarMapHttp.h"
#include "OtaGate.h"
#include "SpeedFields.h"
#include "CountFields.h"
#include "MotionParams.h"
#include "PowerFields.h"
static void closeRemote();
static SemaphoreHandle_t telemetryIo=nullptr;
static QueueHandle_t provisioningQueue=nullptr;
// B4-21: a brownout detector that is compiled out is a board that silently resets or browns out
// mid-flash. The shipped Arduino-ESP32 config has it enabled (CONFIG_ESP_BROWNOUT_DET=1,
// CONFIG_ESP_BROWNOUT_DET_LVL=0); this makes a future toolchain change a build error instead of a
// runtime surprise. The level is reported by /api/diag so the configured threshold is observable.
#if !defined(CONFIG_ESP_BROWNOUT_DET) || !CONFIG_ESP_BROWNOUT_DET
#error "ESP brownout detector is disabled in this build"
#endif
static std::atomic<bool> otaActive{false},networkChanged{false},bleReady{false};
static bool otaInProgress() {return otaActive.load();}
static std::atomic<int> bleConnections{0},networkProfile{-1},otaPercent{0};
static std::atomic<uint32_t> bleDisconnectedAtMs{0};
static std::atomic<unsigned> bleIntervalUnits[2]{};

static std::atomic<const char*> otaResult{"IDLE"};
// Boot-health latch state, written by serviceBootHealth() (BleRemote.h) and read by /api/status.
// Initialized to the pre-10-second state so a client that connects during the maintenance latch
// can tell "still waiting" from "failed a condition".
static std::atomic<const char*> bootHealthCode{boothealth::kReasonWait};
#if __has_include("BuildInfo.h")
#include "BuildInfo.h"
#else
// Behavior-distinguishing identity, not cosmetic: a board without HIL must not answer this
// string. Bump whenever the wire behaviour changes so an evidence run can pin it.
#define MIBOT_BUILD_ID "comm-1.2.0-hil"
#endif
static_assert(sizeof(MIBOT_BUILD_ID)<=65,"Firmware identity must fit bounded telemetry");
static const char* firmwareVersion=MIBOT_BUILD_ID;
static const char* buildInfo=__DATE__ " " __TIME__;
struct EventLog {uint32_t seq=0,at=0;int level=0;const char* code="BOOT";};
static EventLog eventLogs[32];static uint32_t logSeq=0;
static portMUX_TYPE logLock=portMUX_INITIALIZER_UNLOCKED;
static void logEvent(const char* code,int level=2) {
  portENTER_CRITICAL(&logLock);uint32_t seq=++logSeq;eventLogs[seq%32]={seq,millis(),level,code};portEXIT_CRITICAL(&logLock);
}
static bool adminAuthorized(httpd_req_t* req) {
  char auth[96]{},expected[96];snprintf(expected,sizeof expected,"Bearer %s",MIBOT_ADMIN_TOKEN);
  if(httpd_req_get_hdr_value_str(req,"Authorization",auth,sizeof auth)!=ESP_OK)return false;
  unsigned diff=0;for(size_t i=0;i<sizeof auth;++i)diff|=uint8_t(auth[i])^uint8_t(i<strlen(expected)?expected[i]:0);
  return diff==0;
}
// Read crash addresses only; never expose task memory or erase the retained dump.
static esp_err_t apiCrashSummary(httpd_req_t* req) {
  if(!adminAuthorized(req))return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH_REQUIRED");
  esp_core_dump_summary_t crash{};
  const esp_err_t rc=esp_core_dump_get_summary(&crash);
  char out[768]{};
  int used=snprintf(out,sizeof out,"{\"ok\":%s,\"error\":%d,\"boot\":%lu,\"resetReason\":%d,\"task\":\"%.15s\",\"pc\":%lu,\"cause\":%lu,\"address\":%lu,\"elfSha256\":\"%.64s\",\"backtrace\":[",
    rc==ESP_OK?"true":"false",int(rc),(unsigned long)encoderBoot,int(esp_reset_reason()),
    crash.exc_task,(unsigned long)crash.exc_pc,(unsigned long)crash.ex_info.exc_cause,
    (unsigned long)crash.ex_info.exc_vaddr,crash.app_elf_sha256);
  for(unsigned n=0;rc==ESP_OK && n<crash.exc_bt_info.depth && n<16;++n)
    used+=snprintf(out+used,sizeof out-size_t(used),"%s%lu",n?",":"",(unsigned long)crash.exc_bt_info.bt[n]);
  snprintf(out+used,sizeof out-size_t(used),"]}");
  httpd_resp_set_type(req,"application/json");httpd_resp_set_hdr(req,"Cache-Control","no-store");
  return httpd_resp_send(req,out,HTTPD_RESP_USE_STRLEN);
}
// ---- reset cause bookkeeping ------------------------------------------------------------------
// esp_reset_reason() reports WHY THIS BOOT STARTED, i.e. how the previous session ended, and is
// lost at the next reset. Every boot therefore appends its own cause to an RTC-memory ring, which
// survives software/WDT resets but is cleared by a real power cycle. This is what makes a
// spontaneous reboot (like the unexplained one at 2026-11-25 19:04, whose cause could not be read
// back because the board was reset again by a later COM11 open) diagnosable after the fact.
static const char* resetReasonToken(int reason) {
  switch(reason) {
    case 1:return "RESET_POWERON";case 2:return "RESET_EXT";case 3:return "RESET_SW";
    case 4:return "RESET_PANIC";case 5:return "RESET_INT_WDT";case 6:return "RESET_TASK_WDT";
    case 7:return "RESET_WDT";case 8:return "RESET_DEEPSLEEP";case 9:return "RESET_BROWNOUT";
    case 10:return "RESET_SDIO";case 11:return "RESET_USB";case 12:return "RESET_JTAG";
    case 14:return "RESET_PWR_GLITCH";case 15:return "RESET_CPU_LOCKUP";
    default:return "RESET_UNKNOWN";
  }
}
struct ResetRecord {uint32_t reason,boot,uptimeMs;};
RTC_DATA_ATTR static uint32_t resetRingSeq=0;
RTC_DATA_ATTR static ResetRecord resetRing[8]{};
static void recordBootResetCause(uint32_t bootId) {
  const uint32_t reason=uint32_t(esp_reset_reason());
  logEvent(resetReasonToken(int(reason)),2);
  const uint32_t slot=(resetRingSeq++)%8;
  resetRing[slot]={reason,bootId,millis()};
}
// ---- GET /api/diag: reset history and Wi-Fi power-save state (read-only) ----------------------
static const char* wifiPsName() {
  // Arduino-ESP32 3.3.12 exposes the Arduino spelling (wifi_ps_type_t), not IDF's wifi_ps_t.
  wifi_ps_type_t ps=WIFI_PS_NONE;
  if(esp_wifi_get_ps(&ps)==ESP_OK)
    return ps==WIFI_PS_NONE?"NONE":(ps==WIFI_PS_MIN_MODEM?"MIN_MODEM":"MAX_MODEM");
  return "QUERY_FAILED";
}
static esp_err_t apiDiag(httpd_req_t* req) {
  // Static, not on the handler stack: with the http/uart blocks below the document no longer fits
  // 1 KiB, and the httpd task stack is shared with the nested status formatters.
  static char out[3328];
  const int reason=int(esp_reset_reason());
  // Counting lwip's free sockets means opening up to 12 of them, so it happens only when the caller
  // asks for it. Otherwise the field says -1 ("not measured") instead of reporting a made-up 0.
  char query[32]={},probeValue[8]={};
  const bool probe=httpd_req_get_url_query_str(req,query,sizeof query)==ESP_OK &&
                   httpd_query_key_value(query,"probe",probeValue,sizeof probeValue)==ESP_OK &&
                   atoi(probeValue)>0;
  int freeSockets=-1;
  if(probe){freeSockets=diagFreeSockets();diagSnap.freeSockets=uint32_t(freeSockets);}
  const uint32_t clientsNow=millis(),lastReply=httpLastActivity.load();
  const int clients=diagClientCount();
  uint32_t baud=0,baudDelta=0,baudPpm=0;
  diagBaud(&baud,&baudDelta,&baudPpm);
  const uint32_t mux43=diagIoMux43(),mux44=diagIoMux44();
  // The snapshot the previous boot wrote before it died; null when this boot started clean.
  char prev[420]="null";
  if(diagPrevValid) snprintf(prev,sizeof prev,
    "{\"uptimeMs\":%lu,\"heap\":%lu,\"minHeap\":%lu,\"largestBlock\":%lu,\"httpClients\":%lu,"
    "\"open\":%lu,\"peak\":%lu,\"sendFails\":%lu,\"idleMs\":%lu,\"freeSockets\":%ld}",
    (unsigned long)diagPrevSnap.uptimeMs,(unsigned long)diagPrevSnap.heap,
    (unsigned long)diagPrevSnap.minHeap,(unsigned long)diagPrevSnap.largest,
    (unsigned long)diagPrevSnap.clients,(unsigned long)diagPrevSnap.openSockets,
    (unsigned long)diagPrevSnap.peak,(unsigned long)diagPrevSnap.sendFails,
    (unsigned long)diagPrevSnap.idleMs,
    diagPrevSnap.freeSockets==DIAG_NOT_PROBED?-1L:long(diagPrevSnap.freeSockets));
  int used=snprintf(out,sizeof out,
    "{\"ok\":true,\"boot\":%lu,\"firmware\":\"%s\",\"protocol\":\"ESP-COMM/1.1\","
    "\"resetReason\":%d,\"resetReasonToken\":\"%s\","
    "\"wifiPowerSave\":\"%s\",\"apClients\":%d,\"staHunting\":%s,"
    "\"guardBuildApproved\":%s,\"guardMaxScanAgeMs\":%lu,"
    "\"motorTaskAgeMs\":%lu,\"motorTickGapMaxMs\":%lu,\"stackMinFreeBytes\":{\"motor\":%lu,\"loop\":%lu,\"encoder\":%lu,\"sensor\":%lu},"
    "\"i2cRecoveries\":%lu,\"brownout\":{\"enabled\":%d,\"level\":%d},"
    "\"httpSocketsOpen\":%lu,\"httpSocketsPeak\":%lu,\"httpSendFails\":%lu,"
    "\"httpClients\":%d,\"httpIdleMs\":%lu,\"freeSockets\":%d,"
    "\"heap\":%lu,\"minHeap\":%lu,\"largestBlock\":%lu,"
    "\"uart\":{\"driverInstalled\":%s,\"clkDiv\":%lu,\"txFifo\":%lu,\"baud\":%lu,"
    "\"baudDelta\":%lu,\"baudPpm\":%lu,\"ioMux43\":\"0x%lx\",\"ioMux44\":\"0x%lx\","
    "\"outSel43\":%lu,\"mcuSel43\":%lu,\"mcuSel44\":%lu},"
    "\"rtcSurvivesResetOnly\":true,\"prevBoot\":%s,\"records\":[",
    (unsigned long)encoderBoot,firmwareVersion,reason,resetReasonToken(reason),wifiPsName(),
    int(WiFi.softAPgetStationNum()),WiFi.status()==WL_CONNECTED?"false":"true",
    MIBOT_FM1828_GUARD_APPROVED?"true":"false",
    (unsigned long)fm1828guard::kMaxScanAgeMs,
    (unsigned long)(watchdogAt.load()?uint32_t(clientsNow-watchdogAt.load()):0UL),
    (unsigned long)motorTickGapMax.load(std::memory_order_relaxed),
    (unsigned long)motorStackMin.load(),(unsigned long)loopStackMin.load(),
    (unsigned long)encoderStackMin.load(),(unsigned long)sensorStackMin.load(),
    (unsigned long)i2cRecoveries.load(),int(CONFIG_ESP_BROWNOUT_DET),int(CONFIG_ESP_BROWNOUT_DET_LVL),
    (unsigned long)httpSocketsOpen.load(),(unsigned long)httpSocketsPeak.load(),
    (unsigned long)httpSendFails.load(),
    clients,lastReply?(unsigned long)(clientsNow-lastReply):0UL,freeSockets,
    (unsigned long)esp_get_free_heap_size(),(unsigned long)esp_get_minimum_free_heap_size(),
    (unsigned long)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL),
    uart_is_driver_installed(UART_NUM_0)?"true":"false",(unsigned long)diagClkDiv(),
    (unsigned long)diagTxFifo(),(unsigned long)baud,(unsigned long)baudDelta,(unsigned long)baudPpm,
    (unsigned long)mux43,(unsigned long)mux44,(unsigned long)diagOutSel43(),
    (unsigned long)((mux43>>MCU_SEL_S)&MCU_SEL_V),(unsigned long)((mux44>>MCU_SEL_S)&MCU_SEL_V),
    prev);
  if(used<0 || size_t(used)>=sizeof out) {
    httpd_resp_set_type(req,"application/json");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"DIAG_OVERFLOW\"}");
  }
  const uint32_t total=resetRingSeq<8?resetRingSeq:8;
  for(uint32_t i=0;i<total;++i) {
    const ResetRecord& rec=resetRing[(resetRingSeq-1-i)%8]; // newest first
    const int n=snprintf(out+used,sizeof out-size_t(used),
      "%s{\"reason\":%lu,\"token\":\"%s\",\"boot\":%lu,\"uptimeMs\":%lu}",
      i?",":"",(unsigned long)rec.reason,resetReasonToken(int(rec.reason)),
      (unsigned long)rec.boot,(unsigned long)rec.uptimeMs);
    if(n<0 || size_t(n)>=sizeof out-size_t(used)) break; // keep the prefix valid
    used+=n;
  }
  strlcat(out,"]}",sizeof out);
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
// One capacity for every statusJson() caller. The frame grew past the old 2048-byte scratch (~2234 B
// in the pinned conservative case), and a truncated JSON object is not "mostly the status": the
// telemetry task was cutting the closing brace and appending fields to a broken object.
static constexpr size_t kStatusJsonCapacity=3072;
// ---- WP-C1 per-power-up identity for STOP/goal reconciliation ---------------------------------
// `boot` keeps its existing meaning (the encoder boot counter) and is not reused. This is a separate
// full-width random nonce, drawn once after power-up: a client that sent a goal compares prevBootId
// with this one, and a change means the board rebooted, so the goal must not be resumed. The lazy
// fallback keeps a non-zero value even if the explicit initialisation in setup() is ever removed.
static uint32_t firmwareBootId=0;
static uint32_t bootId() {
  if(!firmwareBootId) {firmwareBootId=esp_random();if(!firmwareBootId)firmwareBootId=1u;}
  return firmwareBootId;
}
static void statusJson(char* out,size_t capacity,const motorbench::Reply* r=nullptr,int32_t sid=0) {
  char speed[896];
  wheelspeed::Chassis speedSnapshot;bool speedMode,speedReady,countMode;
  int pwm[4],counts[4];unsigned mask=0;int source;bool armed,enabled,fault,expired,hilNow,hilFaultNow;int32_t epoch,ownerSession;uint32_t stopCounter;bool estopLatchedNow;const char* estopReasonNow;uint32_t estopSeqNow,estopAtMsNow;const char* estopSourceNow;
  motorbench::StopOrigin lastStopOriginNow;motorbench::StopPath lastStopPathNow;uint32_t lastStopUptimeMsNow;
  int32_t activeGoalIdNow,lastFinishedGoalIdNow;bool lastGoalSuccessNow;
  char lastStopDetailNow[24]="NONE",lastGoalReasonNow[20]="NONE";
  unsigned suspectMask=0;
  xSemaphoreTake(mutex,portMAX_DELAY);
  for(int i=0;i<4;++i){pwm[i]=previous[i];counts[i]=encoderCounts[i];if(encoderValid[i])mask|=1u<<i;}
  suspectMask=autoDegrade.suspectMask(); // shadow report only; grants nothing
  hilNow=hil.active;
  hilFaultNow=controller.hilFaulted();source=controller.source();armed=controller.armed();enabled=controller.enabled();fault=controller.faulted();expired=controller.watchdogExpired();epoch=controller.epoch();ownerSession=controller.session();stopCounter=controller.stopCounter();
  estopLatchedNow=controller.stopLatched();estopReasonNow=controller.stopLatchReason();
  estopSeqNow=controller.stopLatchSeq();estopSourceNow=controller.stopLatchSource();estopAtMsNow=controller.stopLatchAtMs();
  lastStopOriginNow=controller.lastStopOrigin();lastStopPathNow=controller.lastStopPath();
  lastStopUptimeMsNow=controller.lastStopUptimeMs();
  snprintf(lastStopDetailNow,sizeof lastStopDetailNow,"%s",controller.lastStopDetail());
  activeGoalIdNow=controller.activeGoalId();lastFinishedGoalIdNow=controller.lastFinishedGoalId();
  lastGoalSuccessNow=controller.lastFinishedGoalSuccess();
  snprintf(lastGoalReasonNow,sizeof lastGoalReasonNow,"%s",controller.lastFinishedGoalReason());
  speedSnapshot=chassis;speedMode=controller.speedMode();countMode=controller.countMode();speedReady=controller.enabled()&&speedAvailable();
  xSemaphoreGive(mutex);
  if(!speedFields(speed,sizeof speed,speedSnapshot,countMode?"COUNT":speedMode?"SPEED":"PWM",speedReady))
    snprintf(speed,sizeof speed,"\"controlMode\":\"UNKNOWN\",\"speedAvailable\":false,\"speedTelemetryError\":true");
  char ack[256]="null";if(r)snprintf(ack,sizeof ack,"{\"session\":%ld,\"epoch\":%ld,\"seq\":%ld,\"ok\":%s,\"result\":\"%s\",\"left\":%d,\"right\":%d}",long(r->session),long(r->epoch),long(r->seq),r->ok?"true":"false",r->reason,r->left,r->right);
  const char* owners[]={"NONE","BLE","WIFI","USB"};
  String ip=networkProfile==2?WiFi.softAPIP().toString():WiFi.localIP().toString();
  // Two-layer degraded reporting (2026-11-28): `degraded`/`wheelMask` are the USER mask with
  // authority; `autoSuspect` is the shadow monitor's suspicion bitmask and grants nothing. The
  // manual ceiling reported is the one the output gate actually applies, so a degraded car cannot
  // advertise 200 PWM while the firmware caps it at 120. `uptime` was dropped: it was always the
  // same millis() value as `at` (the two-layer branch made the same cut to keep 2048 bytes).
  const unsigned wheelMask=degraded::mask(); // B4c-07: USER mask is the single source; the chassis copy is only a mirror
  snprintf(out,capacity,"{%s,\"manualPwmCeiling\":%d,\"manualPwmMinimum\":%d,\"watchdogMs\":%u,\"ownerSession\":%ld,\"stopCounter\":%lu,\"ack\":%s,\"protocol\":\"ESP-COMM/1.1\",\"firmware\":\"%s\",\"build\":\"%s\",\"estop\":{\"latched\":%s,\"reason\":\"%s\",\"seq\":%lu,\"source\":\"%s\",\"atMs\":%lu},\"boot\":%lu,\"resetReason\":%d,\"online\":true,\"at\":%lu,\"heap\":%lu,\"maint\":%s,\"bh\":\"%s\",\"watchdogAt\":%lu,\"type\":\"%s\",\"session\":%ld,\"epoch\":%ld,\"seq\":%ld,\"ok\":%s,\"result\":\"%s\",\"armed\":%s,\"enabled\":%s,\"fault\":%s,\"watchdogExpired\":%s,\"owner\":\"%s\",\"ip\":\"%s\",\"rssi\":%d,\"network\":\"%s\",\"bleReady\":%s,\"bleConnections\":%d,\"bleIntervalUnits\":[%u,%u],\"ota\":\"%s\",\"otaPercent\":%d,\"targetPwm\":[%d,%d,%d,%d],\"pwm\":[%d,%d,%d,%d],\"counts\":[%d,%d,%d,%d],\"encoderValid\":%u,\"direction\":[%d,%d,%d,%d],\"hil\":%s,\"hilFault\":%s,\"degraded\":%s,\"wheelMask\":%u,\"autoSuspect\":%u,\"bootId\":%lu,\"lastStopPath\":\"%s\",\"lastStopOrigin\":\"%s\",\"lastStopDetail\":\"%s\",\"lastStopUptimeMs\":%lu,\"activeGoalId\":%ld,\"lastFinishedGoalId\":%ld,\"lastGoalSuccess\":%s,\"lastGoalReason\":\"%s\"}",
    speed,degraded::pwmCeiling(wheelMask,PWM_CEILING),PWM_MINIMUM,LEASE_CEILING_MS,long(ownerSession),(unsigned long)stopCounter,ack,firmwareVersion,buildInfo,estopLatchedNow?"true":"false",estopReasonNow?estopReasonNow:"NONE",(unsigned long)estopSeqNow,estopSourceNow?estopSourceNow:"NONE",(unsigned long)estopAtMsNow,(unsigned long)encoderBoot,int(esp_reset_reason()),(unsigned long)millis(),(unsigned long)ESP.getFreeHeap(),controller.maintenanceActive()?"true":"false",bootHealthCode.load(),(unsigned long)watchdogAt.load(),fault?"FAULT":"STATUS",long(sid),long(epoch),r?long(r->seq):0,r&&!r->ok?"false":"true",r?r->reason:"STATUS",armed?"true":"false",enabled?"true":"false",fault?"true":"false",expired?"true":"false",owners[source],ip.c_str(),WiFi.RSSI(),networkProfile<0?"CONNECTING":netNames[networkProfile],bleReady?"true":"false",bleConnections.load(),bleIntervalUnits[0].load(),bleIntervalUnits[1].load(),otaResult.load(),otaPercent.load(),MOTORS[0].inverted?-pwm[0]:pwm[0],MOTORS[1].inverted?-pwm[1]:pwm[1],MOTORS[2].inverted?-pwm[2]:pwm[2],MOTORS[3].inverted?-pwm[3]:pwm[3],pwm[0],pwm[1],pwm[2],pwm[3],counts[0],counts[1],counts[2],counts[3],mask,(pwm[0]>0)-(pwm[0]<0),(pwm[1]>0)-(pwm[1]<0),(pwm[2]>0)-(pwm[2]<0),(pwm[3]>0)-(pwm[3]<0),hilNow?"true":"false",hilFaultNow?"true":"false",wheelMask?"true":"false",wheelMask,suspectMask,(unsigned long)bootId(),motorbench::stopPathToken(lastStopPathNow),motorbench::stopOriginToken(lastStopOriginNow),lastStopDetailNow,(unsigned long)lastStopUptimeMsNow,long(activeGoalIdNow),long(lastFinishedGoalIdNow),lastGoalSuccessNow?"true":"false",lastGoalReasonNow);
}
// Count-goal gate state, read-only. Answers the two questions the operator asks at the bench: is the
// switch open, and if not, which precondition is unmet. The calibration numbers it was judged against
// are included because a refusal without them can be neither reproduced nor diagnosed.
static void gateJson(char* out,size_t capacity,const motorbench::Reply& reply) {
  xSemaphoreTake(mutex,portMAX_DELAY);
  const motionparams::Settings s=motionparams::settings();
  snprintf(out,capacity,"{\"ok\":true,\"result\":\"%s\",\"calibrationOnly\":%s,\"closedLoopRequested\":%s,\"latched\":%s,\"enabled\":%s,\"qualified\":%s,\"hil\":%s,\"refusal\":\"%s\",\"calibratedMask\":%u,\"cpr\":[%u,%u,%u,%u],\"diameterMm\":[%d,%d,%d,%d],\"compensation\":[%d,%d,%d,%d],\"calibrationSource\":\"%s\",\"geometryMeasured\":%s}",
    reply.reason,controller.countGateCalibration()?"true":"false",s.closedLoopRequested?"true":"false",
    controller.countGateLatched()?"true":"false",
    controller.countGateEnabled()?"true":"false",
    controller.countGateQualified()?"true":"false",
    controller.hilActive()?"true":"false",
    controller.countGateRefusal(),
    motionparams::calibratedMask(s),
    s.cpr[0],s.cpr[1],s.cpr[2],s.cpr[3],
    int(s.diameterM[0]*1000+.5f),int(s.diameterM[1]*1000+.5f),
    int(s.diameterM[2]*1000+.5f),int(s.diameterM[3]*1000+.5f),
    int(s.compensation[0]*1000+.5f),int(s.compensation[1]*1000+.5f),
    int(s.compensation[2]*1000+.5f),int(s.compensation[3]*1000+.5f),
    motionparams::calibrationSource(),motionparams::allWheelsCalibrated(s)?"true":"false");
  xSemaphoreGive(mutex);
}
static void goalJson(char* out,size_t capacity,const motorbench::Reply& reply) {
  wheelspeed::CountGoal goal;bool available;
  xSemaphoreTake(mutex,portMAX_DELAY);goal=chassis.goal;
  // Runtime gate, not the retired compile-time constant: GOALSTATUS must report the same
  // availability the command path actually enforces.
  available=controller.countGateAllowsMotion() && controller.enabled() && speedAvailable();
  xSemaphoreGive(mutex);
  if(!countGoalFields(out,capacity,goal,encoderBoot,reply,available,millis()))
    snprintf(out,capacity,"{\"ok\":false,\"result\":\"TARGET_STATUS_OVERFLOW\"}");
}
static esp_err_t apiStatus(httpd_req_t* req) {char out[kStatusJsonCapacity];statusJson(out,sizeof out);httpd_resp_set_type(req,"application/json");httpd_resp_set_hdr(req,"Cache-Control","no-store");return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);}
 // Implemented in BleRemote.h after its BLE peer state; routes need this declaration.
 static esp_err_t apiBleNotify(httpd_req_t* req);

 
// ---- /api/odom: physical-only, relative local odometry -------------------------------
// Copy the state with the motor mutex held briefly; serialize and send outside it.
// /api/status is intentionally left unchanged because its bounded buffer is already full.
static esp_err_t apiOdometry(httpd_req_t* req) {
  mibotodom::State pose{};
  xSemaphoreTake(mutex,portMAX_DELAY);
  pose=odometry.state();
  xSemaphoreGive(mutex);
  char out[512]{};
  const bool fits=mibotodom::formatJson(out,sizeof out,pose,encoderBoot,millis(),false);
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(!fits) {
    httpd_resp_set_status(req,"500 Internal Server Error");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"ODOMETRY_OVERFLOW\"}");
  }
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
static esp_err_t apiOdometryReset(httpd_req_t* req) {
  if(!adminAuthorized(req)) return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  if(req->content_len!=0) return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"EMPTY_BODY_REQUIRED");
  xSemaphoreTake(mutex,portMAX_DELAY);
  odometry.reset();
  trajectoryHistory.reset(odometry.state().originId);
  xSemaphoreGive(mutex);
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  return httpSendStrOrClose(req,"{\"ok\":true,\"result\":\"ODOMETRY_RESET\"}");
}


// ---- /api/trajectory: paged ESP-held history, survives client disconnects --------------------
// The HTTP task copies one bounded page under the motor mutex and releases it
// BEFORE doing any float formatting or socket writes.
static bool trajectoryQueryUint(const char* str,uint32_t& out) {
  if(!str || !*str) return false;
  uint32_t value=0;
  for(const char* p=str;*p;++p) {
    if(*p<'0'||*p>'9'||value>(UINT32_MAX-uint32_t(*p-'0'))/10)return false;
    value=value*10+uint32_t(*p-'0');
  }
  out=value;return true;
}
static esp_err_t apiTrajectory(httpd_req_t* req) {
  uint32_t after=0,limit=64;
  const size_t queryLength=httpd_req_get_url_query_len(req);
  if(queryLength) {
    char query[96]{},value[16]{};
    if(queryLength>=sizeof query ||
       httpd_req_get_url_query_str(req,query,sizeof query)!=ESP_OK)
      return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_TRAJECTORY_QUERY");
    if(httpd_query_key_value(query,"after",value,sizeof value)==ESP_OK &&
       !trajectoryQueryUint(value,after))
      return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_AFTER");
    if(httpd_query_key_value(query,"limit",value,sizeof value)==ESP_OK &&
       (!trajectoryQueryUint(value,limit)||limit<1||limit>mibottrail::kMaxPage))
      return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_LIMIT");
  }
  mibottrail::Page page{};
  xSemaphoreTake(mutex,portMAX_DELAY);
  page=trajectoryHistory.page(after,uint8_t(limit));
  xSemaphoreGive(mutex);
  char out[320];
  snprintf(out,sizeof out,
    "{\"ok\":true,\"result\":\"TRAJECTORY\",\"boot\":%lu,\"originId\":%lu,"
    "\"frame\":\"LOCAL_RESET\",\"absolute\":false,\"oldestSeq\":%lu,"
    "\"newestSeq\":%lu,\"nextAfter\":%lu,\"available\":%u,\"dropped\":%lu,"
    "\"truncated\":%s,\"hasMore\":%s,\"points\":[",
    (unsigned long)encoderBoot,(unsigned long)page.originId,
    (unsigned long)page.oldestSeq,(unsigned long)page.newestSeq,
    (unsigned long)page.nextAfter,unsigned(page.available),
    (unsigned long)page.dropped,page.truncated?"true":"false",page.hasMore?"true":"false");
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(httpd_resp_send_chunk(req,out,strlen(out))!=ESP_OK)return ESP_FAIL;
  for(uint8_t i=0;i<page.count;++i) {
    const auto& p=page.points[i];
    snprintf(out,sizeof out,
      "%s{\"seq\":%lu,\"atMs\":%lu,\"xMm\":%.2f,\"yMm\":%.2f,"
      "\"headingDeg\":%.3f,\"auto\":%s,\"breakBefore\":%s}",
      i?",":"",(unsigned long)p.seq,(unsigned long)p.atMs,
      double(p.xMm),double(p.yMm),double(p.headingDeg),
      p.automatic?"true":"false",p.breakBefore?"true":"false");
    if(httpd_resp_send_chunk(req,out,strlen(out))!=ESP_OK)return ESP_FAIL;
  }
  if(httpd_resp_send_chunk(req,"]}",2)!=ESP_OK)return ESP_FAIL;
  return httpd_resp_send_chunk(req,nullptr,0);
}

// ---- /api/goal and /api/motion: one command, from a phone, with nothing to maintain -------------
//
// The WS control channel exists to stream 12 Hz manual driving and to keep a lease. A finite goal
// needs neither: it needs to be *said once* and then to be *asked about later*. So the goal surface
// is plain HTTP - a POST with the motion on one line, and a GET that answers "what is it doing and
// what did the last one achieve".
//
// Both handlers synthesise an ordinary control frame and push it through the same execute() every
// other transport uses. There is no second parser, no second set of limits and no second stop path;
// the only thing HTTP adds is the ability to send one frame without first negotiating a session.
static const char* goalKindName(uint8_t kind) {
  switch(kind) {
    case motorbench::GoalTurn: return "TURN";
    case motorbench::GoalMove: return "MOVE";
    case motorbench::GoalArc:  return "ARC";
    default: return "NONE";
  }
}
static void goalStateJson(char* out,size_t capacity) {
  bool active;uint8_t kind,index,count;int32_t id,travel,targetMm,deg,radiusMm;
  float headingErr;uint32_t elapsed,leftMs,nowMs;
  uint32_t execution=0;
  // GATT runs on a 5 KiB NimBLE stack. This serializer never uses detail[16].
  struct {int32_t id;uint32_t execution;uint8_t kind,segments;bool ok;float target,achieved,error,headingErrorDeg;
    uint32_t elapsedMs,at;char reason[20];} last{};
  float coastScale;
  nowMs=millis();
  xSemaphoreTake(mutex,portMAX_DELAY);
  active=controller.goalActive();kind=controller.goalKind();
  execution=controller.goalExecutionToken();
  index=controller.goalIndex();count=controller.goalCount();id=controller.goalId();
  travel=controller.goalTravel();headingErr=controller.goalHeadingError();elapsed=controller.goalElapsed();
  const motorbench::Segment& seg=controller.goalSegment();
  targetMm=active && seg.kind==motorbench::GoalMove?seg.a:
    (active && seg.kind==motorbench::GoalArc?int32_t(lroundf(float(controller.yawTargetCounts())/COUNTS_PER_MM)):0);
  deg=(active && seg.kind==motorbench::GoalTurn)?seg.a:((active && seg.kind==motorbench::GoalArc)?seg.b:0);
  radiusMm=(active && seg.kind==motorbench::GoalArc)?seg.a:0;
  leftMs=controller.goalDeadline()>nowMs?controller.goalDeadline()-nowMs:0;
  const auto& stored=controller.lastGoal();
  last.id=stored.id;last.execution=stored.execution;last.kind=stored.kind;last.segments=stored.segments;last.ok=stored.ok;
  last.target=stored.target;last.achieved=stored.achieved;last.error=stored.error;
  last.headingErrorDeg=stored.headingErrorDeg;last.elapsedMs=stored.elapsedMs;last.at=stored.at;
  memcpy(last.reason,stored.reason,sizeof last.reason);
  coastScale=yawReg.coastScale();
  xSemaphoreGive(mutex);
  snprintf(out,capacity,
    "{\"ok\":true,\"boot\":%lu,\"at\":%lu,\"active\":%s,\"id\":%ld,\"execution\":%lu,\"kind\":\"%s\",\"index\":%u,\"count\":%u,"
    "\"targetMm\":%ld,\"deg\":%ld,\"radiusMm\":%ld,\"travelCounts\":%ld,\"travelMm\":%.1f,"
    "\"headingErrDeg\":%.2f,\"elapsedMs\":%lu,\"deadlineLeftMs\":%lu,\"coastScale\":%.2f,"
    "\"last\":{\"id\":%ld,\"execution\":%u,\"kind\":\"%s\",\"ok\":%s,\"segments\":%u,\"target\":%.1f,\"achieved\":%.1f,"
    "\"error\":%.1f,\"headingErrorDeg\":%.2f,\"elapsedMs\":%lu,\"ageMs\":%lu,\"reason\":\"%s\"}}",
    (unsigned long)encoderBoot,(unsigned long)nowMs,active?"true":"false",long(id),(unsigned long)execution,goalKindName(kind),unsigned(index),unsigned(count),
    long(targetMm),long(deg),long(radiusMm),long(travel),double(travel)/double(COUNTS_PER_MM),
    double(headingErr),(unsigned long)elapsed,(unsigned long)leftMs,double(coastScale),
    long(last.id),unsigned(last.execution),goalKindName(last.kind),last.ok?"true":"false",unsigned(last.segments),
    double(last.target),double(last.achieved),double(last.error),double(last.headingErrorDeg),
    (unsigned long)last.elapsedMs,(unsigned long)(last.at?nowMs-last.at:0),last.reason);
}
static esp_err_t apiGoal(httpd_req_t* req) {
  const size_t queryLen=httpd_req_get_url_query_len(req);
  if(queryLen) {
    char query[48]{},value[16]{};
    if(queryLen>=sizeof query || httpd_req_get_url_query_str(req,query,sizeof query)!=ESP_OK ||
       httpd_query_key_value(query,"id",value,sizeof value)!=ESP_OK || !value[0])
      return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_GOAL_ID");
    int32_t id=0;
    for(const char* p=value;*p;++p) {
      if(*p<'0'||*p>'9'||id>(INT32_MAX-(*p-'0'))/10)
        return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_GOAL_ID");
      id=id*10+(*p-'0');
    }
    if(id<=0) return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_GOAL_ID");
    motorbench::GoalResult result{};bool found=false;
    xSemaphoreTake(mutex,portMAX_DELAY);
    if(const auto* entry=controller.findGoal(id)){result=*entry;found=true;}
    xSemaphoreGive(mutex);
    char out[512];
    httpd_resp_set_type(req,"application/json");
    httpd_resp_set_hdr(req,"Cache-Control","no-store");
    if(!found) {
      snprintf(out,sizeof out,"{\"ok\":true,\"boot\":%lu,\"found\":false,\"id\":%ld}",(unsigned long)encoderBoot,long(id));
      return httpSendStrOrClose(req,out);
    }
    // Chunk the bounded 16-result list rather than putting a kilobyte JSON document on
    // the HTTP handler stack. This endpoint is only read after copying controller state.
    if(!strcmp(result.reason,"RUNNING"))
      snprintf(out,sizeof out,
        "{\"ok\":true,\"boot\":%lu,\"found\":true,\"id\":%ld,\"execution\":%u,\"state\":\"RUNNING\",\"segments\":%u,\"completed\":%u,\"recorded\":%u,\"failedSegment\":%u,\"detail\":[",
        (unsigned long)encoderBoot,long(id),unsigned(result.execution),unsigned(result.segments),unsigned(result.completed),unsigned(result.recorded),unsigned(result.failedSegment));
    else
      snprintf(out,sizeof out,
        "{\"ok\":true,\"boot\":%lu,\"found\":true,\"id\":%ld,\"execution\":%u,\"state\":\"FINISHED\",\"kind\":\"%s\",\"success\":%s,\"segments\":%u,\"completed\":%u,\"recorded\":%u,\"failedSegment\":%u,\"target\":%.1f,\"achieved\":%.1f,\"error\":%.1f,\"headingErrorDeg\":%.2f,\"elapsedMs\":%lu,\"reason\":\"%s\",\"detail\":[",
        (unsigned long)encoderBoot,long(id),unsigned(result.execution),goalKindName(result.kind),result.ok?"true":"false",
        unsigned(result.segments),unsigned(result.completed),unsigned(result.recorded),unsigned(result.failedSegment),
        double(result.target),double(result.achieved),double(result.error),double(result.headingErrorDeg),
        (unsigned long)result.elapsedMs,result.reason);
    if(httpd_resp_send_chunk(req,out,strlen(out))!=ESP_OK) return ESP_FAIL;
    for(unsigned i=0;i<result.recorded && i<16;++i) {
      const auto& seg=result.detail[i];
      snprintf(out,sizeof out,
        "%s{\"index\":%u,\"kind\":\"%s\",\"success\":%s,\"target\":%.2f,\"actual\":%.2f,\"error\":%.2f,\"headingErrorDeg\":%.2f,\"elapsedMs\":%lu,\"reason\":\"%s\"}",
        i?",":"",i+1,goalKindName(seg.kind),seg.ok?"true":"false",
        double(seg.target),double(seg.achieved),double(seg.error),double(seg.headingErrorDeg),
        (unsigned long)seg.elapsedMs,seg.reason);
      if(httpd_resp_send_chunk(req,out,strlen(out))!=ESP_OK) return ESP_FAIL;
    }
    if(httpd_resp_send_chunk(req,"]}",2)!=ESP_OK) return ESP_FAIL;
    return httpd_resp_send_chunk(req,nullptr,0);
  }
  char out[768];
  goalStateJson(out,sizeof out);
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
// Body: the argument list of one goal verb, on one line.
//   MOVE 1000 60 7          walk 1 m forward at PWM 60, goal id 7
//   MOVE -500 60 8          back up 50 cm
//   ROT -90 9               turn 90 deg right
//   ARC 500 90 60 10        a 50 cm-radius quarter arc to the left
//   TASK 42 3 M1000/60 T-90 M500/60    walk, turn right, walk
//   STOP
static esp_err_t apiMotion(httpd_req_t* req) {
  if(!adminAuthorized(req)) return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  if(req->content_len<3 || req->content_len>384) return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"LENGTH");
  char body[400]{};
  int received=0;
  while(received<int(req->content_len)) {
    int n=httpd_req_recv(req,body+received,req->content_len-received);
    if(n<=0) return ESP_FAIL;
    received+=n;
  }
  if(strlen(body)!=size_t(received)) return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"ENCODING");
  for(int i=0;i<received;++i) if(body[i]<32 || body[i]>126) return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"ENCODING");
  const size_t fenceLength=strcmp(body,"STOP")?httpd_req_get_hdr_value_len(req,"X-Stop-Counter"):0;
  const size_t bootLength=strcmp(body,"STOP")?httpd_req_get_hdr_value_len(req,"X-ESP-Boot"):0;
  if((fenceLength==0)!=(bootLength==0)) return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"INCOMPLETE_STOP_FENCE");
  char fenceText[16]{},bootText[16]{};uint32_t expectedStop=0,expectedBoot=0;
  if(fenceLength) {
    if(fenceLength>=sizeof fenceText || bootLength>=sizeof bootText ||
       httpd_req_get_hdr_value_str(req,"X-Stop-Counter",fenceText,sizeof fenceText)!=ESP_OK ||
       httpd_req_get_hdr_value_str(req,"X-ESP-Boot",bootText,sizeof bootText)!=ESP_OK)
      return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_STOP_COUNTER");
    auto parse=[](const char* text,uint32_t& out) {
      if(!*text)return false;
      for(const char* p=text;*p;++p) {
        if(*p<'0'||*p>'9'||out>(UINT32_MAX-uint32_t(*p-'0'))/10)return false;
        out=out*10+uint32_t(*p-'0');
      }
      return true;
    };
    if(!parse(fenceText,expectedStop) || !parse(bootText,expectedBoot) || !expectedBoot)
      return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_STOP_COUNTER");
  }
  // W1, not M1: executeWifi() is the Wi-Fi parser and it rejects a frame whose transport tag does
  // not match, which is what keeps the two framings from being silently interchangeable. The
  // session/epoch/sequence are placeholders a goal never reads (it is not fenced by a lease).
  char line[449];
  snprintf(line,sizeof line,"W1 1 1 1 %s",body);
  motorbench::Reply r;int32_t activeGoalId=0,lastFinishedGoalId=0;bool lastGoalSuccess=false;
  char lastGoalReason[20]="NONE";
  xSemaphoreTake(mutex,portMAX_DELAY);
  r=fenceLength?controller.executeWifiFenced(line,millis(),2,expectedStop,expectedBoot,encoderBoot):controller.executeWifi(line,millis(),2);
  const uint32_t execution=controller.goalExecutionToken();
  activeGoalId=controller.activeGoalId();lastFinishedGoalId=controller.lastFinishedGoalId();
  lastGoalSuccess=controller.lastFinishedGoalSuccess();
  snprintf(lastGoalReason,sizeof lastGoalReason,"%s",controller.lastFinishedGoalReason());
  xSemaphoreGive(mutex);
  // WP-C1: a repeated goalId is answered with the current/terminal state, so the echo carries the
  // ids and the last result next to the result token. The full receipt is still read from /api/goal.
  char out[448];
  snprintf(out,sizeof out,"{\"ok\":%s,\"result\":\"%s\",\"left\":%d,\"right\":%d,\"execution\":%lu,\"activeGoalId\":%ld,\"lastFinishedGoalId\":%ld,\"lastGoalSuccess\":%s,\"lastGoalReason\":\"%s\"}",
    r.ok?"true":"false",r.reason,r.left,r.right,(unsigned long)execution,long(activeGoalId),long(lastFinishedGoalId),lastGoalSuccess?"true":"false",lastGoalReason);
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(!r.ok && !strcmp(r.reason,"RANGE_OR_COMMAND")) httpd_resp_set_status(req,"400 Bad Request");
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
static esp_err_t apiStopPost(httpd_req_t* req) {
  if(!adminAuthorized(req)) return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  uint32_t counter=0;
  xSemaphoreTake(mutex,portMAX_DELAY);
  controller.externalStop(motorbench::StopWifiHttp,"STOP");
  counter=controller.stopCounter();
  xSemaphoreGive(mutex);
  logEvent("REMOTE_STOP");
  char out[80];
  snprintf(out,sizeof out,"{\"ok\":true,\"result\":\"STOP\",\"stopCounter\":%lu}",(unsigned long)counter);
  return httpSendStrOrClose(req,out);
}
/**
 * E-stop latch for the direct HTTP consoles (Windows/iPad). The admin Bearer is the authentication
 * these routes already use for STOP; the W1 `ESTOP` semantics are identical, and only
 * /api/clearstop releases it. A plain /api/stop never touches the latch.
 */
static esp_err_t apiEstopPost(httpd_req_t* req) {
  if(!adminAuthorized(req)) return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  uint32_t counter=0;
  xSemaphoreTake(mutex,portMAX_DELAY);
  controller.latchStop("ESTOP","HTTP",motorbench::StopWifiHttp,"ESTOP");
  counter=controller.stopCounter();
  xSemaphoreGive(mutex);
  logEvent("REMOTE_ESTOP");
  char out[96];
  snprintf(out,sizeof out,"{\"ok\":true,\"result\":\"ESTOP\",\"stopCounter\":%lu}",(unsigned long)counter);
  return httpSendStrOrClose(req,out);
}
/**
 * The single explicit release of that latch. Bearer-authenticated like every other write route;
 * it does not ARM and does not resume the motion that was cut.
 */
static esp_err_t apiClearStopPost(httpd_req_t* req) {
  if(!adminAuthorized(req)) return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  const char* why="NO_LATCH";bool ok=false;
  xSemaphoreTake(mutex,portMAX_DELAY);
  ok=controller.clearStopLatch(why);
  xSemaphoreGive(mutex);
  // ok=true with NO_LATCH is the idempotent "already released", not a release that just happened.
  logEvent(!strcmp(why,"STOPCLEARED")?"REMOTE_STOPCLEARED":ok?"REMOTE_NO_LATCH":"REMOTE_STOPCLEAR_REFUSED");
  char out[96];
  snprintf(out,sizeof out,"{\"ok\":%s,\"result\":\"%s\"}",ok?"true":"false",why);
  return httpSendStrOrClose(req,out);
}

/** Explicit operator clear for wheel speed-loop / autoSuspect warning. */
static esp_err_t apiClearWheelFaultPost(httpd_req_t* req) {
  if(!adminAuthorized(req)) return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  xSemaphoreTake(mutex,portMAX_DELAY);
  autodegrade::clearSuspicion(autoDegrade);
  chassis.stop();
  rebaselineChassis(true);
  xSemaphoreGive(mutex);
  logEvent("REMOTE_WHEEL_FAULT_CLEARED",0);
  return httpSendStrOrClose(req,"{\"ok\":true,\"result\":\"WHEEL_FAULT_CLEARED\",\"autoSuspect\":0}");
}

// ---- /api/imu: the one place a client can see the gyro ------------------------------------------
//
// Separate from /api/status for the same reason SENSORSTATUS is separate: the status frame is
// already at 1947 of 2048 bytes in its conservative case, and truncating the motion fields to make
// room for nine sensor numbers would be worse than a second endpoint. Read-only, no session, same
// as /api/status: looking cannot move a wheel.
//
// Nulls, not zeros: an absent IMU must not report 0.00 dps, because that reads as "the robot is
// still". `valid:false` plus a `reason` token is the only honest answer.
static void imuJson(char* out, size_t capacity) {
  motorbus::Snapshot s{};
  if (sensorMutex) xSemaphoreTake(sensorMutex, portMAX_DELAY);
  s = sensors.snapshot();
  if (sensorMutex) xSemaphoreGive(sensorMutex);
  const uint32_t nowMs = millis();
  char ax[16], ay[16], az[16], gx[16], gy[16], gz[16], bx[16], by[16], bz[16];
  char temp[16], yr[16], ya[16], pitch[16], roll[16];
  auto fmt = [](char* b, size_t n, float v, int decimals) {
    if (isnan(v)) snprintf(b, n, "null"); else snprintf(b, n, "%.*f", decimals, double(v));
  };
  fmt(ax, sizeof ax, s.accelG[0], 4); fmt(ay, sizeof ay, s.accelG[1], 4); fmt(az, sizeof az, s.accelG[2], 4);
  fmt(gx, sizeof gx, s.gyroDps[0], 2); fmt(gy, sizeof gy, s.gyroDps[1], 2); fmt(gz, sizeof gz, s.gyroDps[2], 2);
  fmt(bx, sizeof bx, s.biasDps[0], 4); fmt(by, sizeof by, s.biasDps[1], 4); fmt(bz, sizeof bz, s.biasDps[2], 4);
  fmt(temp, sizeof temp, s.tempC, 2); fmt(yr, sizeof yr, s.yawRateDps, 2); fmt(ya, sizeof ya, s.yawAngleDeg, 2);
  fmt(pitch, sizeof pitch, s.pitchDeg, 2); fmt(roll, sizeof roll, s.rollDeg, 2);
  const uint32_t age = s.imuValid && s.sampledAt ? uint32_t(nowMs - s.sampledAt) : 0;
  // W11: `ageMs` above is the age of the published snapshot; this one is the age of the last usable
  // IMU frame itself, which keeps growing while the frame stream is failing. Null when no frame has
  // ever been stamped (atMs == 0) rather than printing "ms since boot" as an age.
  uint32_t imuAge = 0;
  const bool imuAgeKnown = imumpu::frameAgeMs(s.imuAtMs, nowMs, imuAge);
  char imuAgeText[16];
  if (imuAgeKnown) snprintf(imuAgeText, sizeof imuAgeText, "%lu", (unsigned long)imuAge);
  else snprintf(imuAgeText, sizeof imuAgeText, "null");
  const auto settings = motionparams::settings();
  const bool geometryMeasured = motionparams::allWheelsCalibrated(settings);
  // Controller state is copied under its own lock, then the JSON is built outside it: formatting a
  // float must never be able to extend the motor mutex's hold time.
  bool yawActive = false, yawHolding = false, yawRunning = false;
  float yawTargetDeg = NAN, yawErrorDeg = NAN;
  int32_t yawSeq = 0;
  uint32_t yawAborts = 0;
  int yawHoldPwm = 0;
  int32_t yawTargetCounts = 0, yawTravelled = 0, yawRemaining = 0, yawOvershoot = 0;
  // Worst excursion the controller saw during the most recent goal, latched so it survives the goal
  // ending. The host cannot measure this itself: polling this page costs a few hundred milliseconds
  // a call, so a six second run gives under ten samples and a transient lived entirely between two
  // of them. HOLD reports distance off the held line; TURN reports overshoot past the target.
  float yawPeakErr = NAN;
  const char* yawToken = "IDLE";
  const char* yawReason = "IDLE";
  xSemaphoreTake(mutex, portMAX_DELAY);
  yawActive = controller.yawMode();
  yawHolding = controller.yawHold();
  yawRunning = controller.yawRun();
  yawTargetDeg = yawActive ? controller.yawTargetDeg() : NAN;
  yawErrorDeg = yawActive ? yawReg.errorDeg() : NAN;
  yawSeq = controller.yawGoalSeq();
  yawAborts = controller.yawAborts();
  yawHoldPwm = controller.yawBasePwm();
  // Distance numbers are latched from the regulator rather than recomputed here: the host cannot see
  // how far the car actually went, and an approximate millimetre derived from an uncalibrated wheel
  // would be a claim the evidence does not support. Counts only.
  yawTargetCounts = yawRunning ? yawReg.targetCounts() : 0;
  yawTravelled = yawRunning ? yawReg.travelledCounts() : 0;
  yawRemaining = yawRunning ? yawReg.remainingCounts() : 0;
  yawOvershoot = yawReg.overshootCounts();
  yawPeakErr = yawReg.peakErrorDeg();
  yawToken = yawLastToken;
  // The regulator's own reason says what the last control pass was doing; the controller's reason says
  // how the goal ended. They are different questions and only the second one explains a stopped turn.
  yawReason = controller.yawReason();
  xSemaphoreGive(mutex);
  const char* yawMode = yawActive ? (yawRunning ? "RUN" : (yawHolding ? "HOLD" : "TURN")) : "IDLE";
  char yawTarget[16], yawError[16], yawPeak[16];
  fmt(yawTarget, sizeof yawTarget, yawTargetDeg, 2);
  fmt(yawError, sizeof yawError, yawErrorDeg, 2);
  fmt(yawPeak, sizeof yawPeak, yawPeakErr, 2);
  const int n = snprintf(out, capacity,
           "{\"ok\":true,\"boot\":%lu,\"at\":%lu,\"firmware\":\"%s\","
           "\"imuValid\":%s,\"imuPresent\":%s,\"imuReason\":\"%s\",\"imuAddress\":%u,"
           "\"imuFaultToken\":\"%s\",\"imuAgeMs\":%s,"
           "\"imuReinitCount\":%lu,\"imuLastReinitOk\":%s,"
           "\"yawRateDps\":%s,\"yawAngleDeg\":%s,\"accelG\":[%s,%s,%s],\"gyroDps\":[%s,%s,%s],"
           "\"tempC\":%s,\"pitchDeg\":%s,\"rollDeg\":%s,\"headingIntegrated\":true,"
           "\"imuSamples\":%lu,\"imuErrors\":%lu,\"sampledAtMs\":%lu,\"ageMs\":%lu,"
           "\"biasCalibrated\":%s,\"biasDps\":[%s,%s,%s],\"calibration\":\"%s\","
           "\"yaw\":{\"mode\":\"%s\",\"goalSeq\":%ld,\"targetDeg\":%s,\"errorDeg\":%s,\"peakErrDeg\":%s,\"token\":\"%s\",\"reason\":\"%s\","
           "\"aborts\":%lu,\"divergences\":%lu,\"holdPwm\":%d,"
           "\"targetCounts\":%ld,\"travelledCounts\":%ld,\"remainingCounts\":%ld,\"overshootCounts\":%ld,"
           "\"tolDeg\":%.2f},"
           "\"geometry\":{\"measured\":%s,\"diameterMm\":[%d,%d,%d,%d],\"trackMm\":%d,"
           "\"cpr\":[%u,%u,%u,%u],\"source\":\"%s\",\"encoderPolarity\":\"%s\"},"
           "\"i2c\":{\"sda\":%d,\"scl\":%d,\"enabled\":%s}}",
           (unsigned long)encoderBoot, (unsigned long)nowMs, firmwareVersion,
           s.imuValid ? "true" : "false", s.imuPresent ? "true" : "false",
           s.imuReason ? s.imuReason : "UNKNOWN", unsigned(s.imuAddress),
           s.imuFaultToken ? s.imuFaultToken : "UNKNOWN", imuAgeText,
           (unsigned long)s.imuReinitCount, s.imuLastReinitOk ? "true" : "false",
           yr, ya, ax, ay, az, gx, gy, gz, temp, pitch, roll,
           (unsigned long)s.imuSamples, (unsigned long)s.imuErrors, (unsigned long)s.sampledAt, (unsigned long)age,
           s.biasCalibrated ? "true" : "false", bx, by, bz, imuCalResult.load(),
           yawMode, long(yawSeq), yawTarget, yawError, yawPeak, yawToken, yawReason,
           (unsigned long)yawAborts, (unsigned long)yawDivergenceEvents, yawHoldPwm,
           long(yawTargetCounts), long(yawTravelled), long(yawRemaining), long(yawOvershoot),
           double(yawReg.parameters().toleranceDeg),
           geometryMeasured ? "true" : "false",
           int(settings.diameterM[0] * 1000 + .5f), int(settings.diameterM[1] * 1000 + .5f),
           int(settings.diameterM[2] * 1000 + .5f), int(settings.diameterM[3] * 1000 + .5f),
           int(TRACK_WIDTH_M * 1000 + .5f),
           settings.cpr[0], settings.cpr[1], settings.cpr[2], settings.cpr[3],
           motionparams::calibrationSource(), encoderPolarityToken(),
           I2C_SDA_PIN, I2C_SCL_PIN, I2C_ENABLED ? "true" : "false");
  // A truncated frame is not valid JSON, and a client that parses it would read a fault as data.
  // Same rule as SENSORSTATUS: refuse whole rather than answer half.
  if (n < 0 || size_t(n) >= capacity) {
    snprintf(out, capacity, "{\"ok\":false,\"result\":\"IMU_STATUS_OVERFLOW\"}");
  }
}
static esp_err_t apiImu(httpd_req_t* req) {
  // Room for the yaw block plus the geometry block with every field populated, and the W11 frame
  // age/fault/reinit fields. The overflow guard below refuses the whole frame if this is too small,
  // which is safe but silent - so it is sized for the widest case rather than for what today's
  // fields happen to measure.
  char out[1536];
  imuJson(out, sizeof out);
  httpd_resp_set_type(req, "application/json");
  httpd_resp_set_hdr(req, "Cache-Control", "no-store");
  return httpSendOrClose(req, out, HTTPD_RESP_USE_STRLEN);
}
// ---- /api/lidar: the FM1828 sweep, read-only -----------------------------------------------
// Same reason /api/imu exists: statusJson's buffer is already at 1947 of 2048 bytes. The full
// point document is built from the loop-published snapshot, never from the live parser and never
// by rebinding an origin (that is a loop-owned map reset). A lidar that is absent, stopped or
// stale still answers 200 with its real tokens - enabled/started/fresh/health/reason - because
// that is the diagnosis, not a fabricated empty sweep.
static esp_err_t apiLidar(httpd_req_t* req) {
  // 3072 B: Q4 fusion fields (sweepStartAt, sectorDtMs[90], pose) push worst case past 2400 B.
  char out[3072];
  const bool fits=fm1828LidarJson(out,sizeof out,encoderBoot);
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(!fits) {
    httpd_resp_set_status(req,"500 Internal Server Error");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"LIDAR_STATUS_OVERFLOW\"}");
  }
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
// ---- GET /api/lidar/map: LIDAR-MAP/1 live grid snapshot --------------------------------------
// The App polls this once per second (NavHttpClient.fetchLidarMap, LidarMapModel.kt). A 404 means
// "this firmware does not serve the route" (NavFailureCodes.NOT_SERVED); it must NOT be used for
// "the device has no map", which is a 200 with ok:false + reason MAP_UNAVAILABLE so the App can
// show the two states separately.
//
// Read-only, like /api/status, /api/lidar and /api/odom: no Bearer, no control session, no motor
// mutex held across the send. It copies the loop-owned grid under the map mutex into the HTTP
// snapshot, then streams it; it never resets the grid or binds an origin.
static esp_err_t apiLidarMap(httpd_req_t* req) {
  uint32_t knownRev=0;
  bool hasRev=false;
  const size_t queryLength=httpd_req_get_url_query_len(req);
  if(queryLength) {
    char query[64]{},value[16]{};
    if(queryLength>=sizeof query ||
       httpd_req_get_url_query_str(req,query,sizeof query)!=ESP_OK)
      return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_MAP_QUERY");
    if(httpd_query_key_value(query,"rev",value,sizeof value)==ESP_OK) {
      if(!trajectoryQueryUint(value,knownRev))
        return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"BAD_REV");
      hasRev=true;
    }
  }
  char out[640];
  lidarmaphttp::View view{};
  if(!fm1828MapHttpSnapshot(view,millis())) {
    if(!lidarmaphttp::formatUnavailable(out,sizeof out,encoderBoot)) {
      httpd_resp_set_status(req,"500 Internal Server Error");
      return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"LIDAR_MAP_OVERFLOW\"}");
    }
    httpd_resp_set_type(req,"application/json");
    httpd_resp_set_hdr(req,"Cache-Control","no-store");
    return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
  }
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(hasRev && knownRev==view.rev) {
    if(!lidarmaphttp::formatUnchanged(out,sizeof out,encoderBoot,view.rev)) {
      httpd_resp_set_status(req,"500 Internal Server Error");
      return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"LIDAR_MAP_OVERFLOW\"}");
    }
    return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
  }
  if(!lidarmaphttp::formatFramePrefix(out,sizeof out,view)) {
    httpd_resp_set_status(req,"500 Internal Server Error");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"LIDAR_MAP_OVERFLOW\"}");
  }
  esp_err_t rc=httpChunkOrClose(req,out,HTTPD_RESP_USE_STRLEN);
  if(rc==ESP_OK) {
    char rows[fm1828map::kSide*fm1828map::kPageRows];
    for(unsigned page=0;page<fm1828map::kPages && rc==ESP_OK;++page) {
      unsigned used=0;
      for(unsigned row=0;row<fm1828map::kPageRows;++row) {
        const unsigned r=page*fm1828map::kPageRows+row;
        for(unsigned col=0;col<fm1828map::kSide;++col)
          rows[used++]=fm1828MapHttpCell(r,col);
      }
      rc=httpChunkOrClose(req,rows,ssize_t(used));
    }
    if(rc==ESP_OK) rc=httpChunkOrClose(req,lidarmaphttp::kCellsSuffix,
                                        ssize_t(strlen(lidarmaphttp::kCellsSuffix)));
    if(rc==ESP_OK) rc=httpChunkOrClose(req,nullptr,0);
  }
  return rc;
}
// ---- POST /api/lidar/start: wireless start for the FM1828 UART session ----------------------
// Step 2 (owner approved 2026-11-25). LIDARSTART exists only on the USB U1 channel; without USB
// the lidar cannot be restarted after a boot or a module-side stall. This route queues the SAME
// fm1828RequestStart() path for the loop task and never writes stoplds$: no HTTP surface may
// trigger the FM1828Device.h:150-160 power-cycle latch. Gates (owner-approved):
//   1. adminAuthorized() Bearer, empty body;
//   2. refuse while the module is actually framing (lastValidFrameAgeMs < 1200) — a re-handshake
//      then only produces STARTED_MID_REVOLUTION discards (observed 18:47, reproduced 20:2x);
//   3. >= 2500 ms between HTTP start requests (the handshake itself takes 2 s);
//   4. refuse while armed or outputs live: a restart clears Preview/origin evidence that a live
//      guard or session may depend on. armed=false is the operating rule for this phase.
// Started-but-stalled (UART_FRAMES_STALLED with frames on record) is answered as a RESTART: that
// is the one state a fresh handshake revives, and it never reaches stoplds$.
// The handler answers from the loop-published snapshot only and never touches UART1.
static esp_err_t apiLidarStart(httpd_req_t* req) {
  if(!adminAuthorized(req)) return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  if(req->content_len!=0) return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"EMPTY_BODY_REQUIRED");
  char out[256];
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
#if !MIBOT_FM1828_ENABLED
  return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"LIDAR_DISABLED_AT_BUILD\"}");
#else
  bool armed=false,live=false;
  xSemaphoreTake(mutex,portMAX_DELAY);
  armed=controller.armed();live=controller.outputsLive();
  xSemaphoreGive(mutex);
  if(armed || live)
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"MOTION_ACTIVE_REFUSED\"}");
  const uint32_t now=millis();
  uint32_t origin=0;
  const fm1828::Status s=fm1828CopyStatus(&origin);
  // Started-but-stalled is the one state a fresh handshake can recover (19:05 evidence); every
  // other started state keeps the old "already started" answer, so a healthy session is never
  // interrupted and the request is a restart only when no frame is arriving.
  const bool stalled=s.started && s.validFrames &&
      uint32_t(now-s.lastFrameAt)>=fm1828::kFreshMs;
  if(s.started && !stalled)
    return httpSendStrOrClose(req,"{\"ok\":true,\"result\":\"LIDAR_ALREADY_STARTED\"}");
  if(!s.started && s.validFrames && uint32_t(now-s.lastFrameAt)<fm1828::kFreshMs)
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"LIDAR_FRAMES_ACTIVE_REFUSED_RESTART\"}");
  if(fm1828HttpStartPending.load())
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"LIDAR_START_PENDING\"}");
  static uint32_t fm1828HttpLastStartMs=0; // HTTP task only; the route is the sole writer.
  const uint32_t last=fm1828HttpLastStartMs;
  if(last && uint32_t(now-last)<2500) {
    snprintf(out,sizeof out,"{\"ok\":false,\"result\":\"LIDAR_START_COOLDOWN\",\"retryAfterMs\":%lu}",
        2500lu-uint32_t(now-last));
    return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
  }
  fm1828HttpLastStartMs=now;
  fm1828HttpStartPending.store(true);
  snprintf(out,sizeof out,"{\"ok\":true,\"result\":\"LIDAR_START_QUEUED_HTTP\",\"boot\":%lu,"
      "\"mode\":\"%s\",\"gates\":{\"minFrameAgeMs\":%u,\"cooldownMs\":2500,\"motionRefused\":true}}",
      (unsigned long)encoderBoot,stalled?"RESTART_STALLED":"START",unsigned(fm1828::kFreshMs));
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
#endif
}
// ---- INA226 and full sensor read-only HTTP API -----------------------------------------------
// Read the already published frame, never an I2C register. The sensor task retains sole bus
// ownership. The motor mutex is never acquired for these endpoints.
static esp_err_t apiPower(httpd_req_t* req) {
  motorbus::Snapshot snap{};
  if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
  snap=sensors.snapshot();
  if(sensorMutex) xSemaphoreGive(sensorMutex);
  char out[768]{};
  const bool ok=motorfields::powerStatusFields(out,sizeof out,encoderBoot,millis(),snap);
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(!ok) {
    httpd_resp_set_status(req,"500 Internal Server Error");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"POWER_STATUS_OVERFLOW\"}");
  }
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
// Reuse the exact existing SENSORSTATUS serialization for clients that need power + IMU.
// No new data structures or control-plane identities, and no /api/status expansion.
static esp_err_t apiSensors(httpd_req_t* req) {
  motorbus::Snapshot snap{};
  if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
  snap=sensors.snapshot();
  if(sensorMutex) xSemaphoreGive(sensorMutex);
  char out[2048]{};
  const bool ok=motorfields::sensorStatusFields(out,sizeof out,encoderBoot,snap,millis());
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(!ok) {
    httpd_resp_set_status(req,"500 Internal Server Error");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"SENSOR_STATUS_OVERFLOW\"}");
  }
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
// Zero-rate calibration request. Queued for the I2C-owning task, refused while any motion mode is
// live, and idempotent: the operator polls /api/imu until biasCalibrated flips.
static esp_err_t apiImuCal(httpd_req_t* req) {
  if (!adminAuthorized(req)) return httpd_resp_send_err(req, HTTPD_401_UNAUTHORIZED, "AUTH");
  xSemaphoreTake(mutex, portMAX_DELAY);
  const bool busy = controller.countMode() || controller.speedMode() || controller.yawMode();
  xSemaphoreGive(mutex);
  // 409 is not in every esp_http_server version this firmware is built against; the token in the
  // body carries the reason, which is what the bench scripts read anyway.
  if (busy) return httpd_resp_send_err(req, HTTPD_400_BAD_REQUEST, "TARGET_ACTIVE");
  imuCalRequest = true;
  return httpSendStrOrClose(req, "CALIBRATION_QUEUED");
}
static esp_err_t provisionNetwork(httpd_req_t* req) {
  if(!adminAuthorized(req))return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  if(req->content_len<1 || req->content_len>128 || otaActive)return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"LENGTH_OR_OTA");
  char data[129]{};int received=0;while(received<req->content_len){int n=httpd_req_recv(req,data+received,req->content_len-received);if(n<=0)return ESP_FAIL;received+=n;}
  if(strlen(data)!=size_t(received))return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"ENCODING");
  closeRemote();xSemaphoreTake(mutex,portMAX_DELAY);controller.release();xSemaphoreGive(mutex);
  if(!provisioningQueue || xQueueSend(provisioningQueue,data,0)!=pdPASS)return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"QUEUE_BUSY");
  return httpSendStrOrClose(req,"PROVISION_QUEUED");
}
static void rebootAfterOta(void*) {vTaskDelay(pdMS_TO_TICKS(750));ESP.restart();}
static esp_err_t otaUpload(httpd_req_t* req) {
  if(!adminAuthorized(req))return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  char hash[65]{};uint8_t expected[32],actual[32];
  if(httpd_req_get_hdr_value_str(req,"X-SHA256",hash,sizeof hash)!=ESP_OK || strlen(hash)!=64)return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"HASH");
  for(char c:hash)if(c && !isxdigit(uint8_t(c)))return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"HASH");
  for(int i=0;i<32;++i){char byte[3]={hash[i*2],hash[i*2+1],0};char* end;long value=strtol(byte,&end,16);if(*end || value<0 || value>255)return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"HASH");expected[i]=uint8_t(value);}
  const esp_partition_t* part=esp_ota_get_next_update_partition(nullptr);
  if(!part || req->content_len<256 || size_t(req->content_len)>part->size)return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"PARTITION_OR_BUSY");
  // B4-12: the interlock is decided before otaActive is claimed and before tryMaintenance(), so a
  // refused upload never leaves a maintenance latch or a half-written partition behind.
  otagate::Inputs gate{};
  gate.uploadActive=otaActive.load();
  xSemaphoreTake(mutex,portMAX_DELAY);
  gate.motionOrOwnerActive=controller.outputsLive() || controller.armed() || controller.source()!=0;
  xSemaphoreGive(mutex);
  motorbus::Snapshot powerSnapshot{};
  if(sensorMutex && xSemaphoreTake(sensorMutex,pdMS_TO_TICKS(5))==pdTRUE) {
    powerSnapshot=sensors.snapshot();xSemaphoreGive(sensorMutex);
    gate.voltageFresh=powerSnapshot.powerAtMs!=0 && uint32_t(millis()-powerSnapshot.powerAtMs)<=1000;
    gate.voltageValid=powerSnapshot.voltageValid;
    gate.busV=powerSnapshot.busV;
  }
  const char* gateReason=otagate::check(gate);
  if(strcmp(gateReason,otagate::kOk)) {
    logEvent("OTA_REFUSED",1);
    return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,gateReason);
  }
  if(otaActive.exchange(true))return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"PARTITION_OR_BUSY");
  xSemaphoreTake(mutex,portMAX_DELAY);
  if(!controller.tryMaintenance()) {
    xSemaphoreGive(mutex);otaActive=false;
    httpd_resp_set_status(req,"503 Service Unavailable");return httpSendStrOrClose(req,"MOTION_OR_OWNER_ACTIVE");
  }
  xSemaphoreGive(mutex);closeRemote();
  otaResult="WRITING";otaPercent=0;logEvent("OTA_BEGIN");
  esp_ota_handle_t handle=0;esp_err_t rc=esp_ota_begin(part,req->content_len,&handle);
  mbedtls_sha256_context sha;mbedtls_sha256_init(&sha);mbedtls_sha256_starts(&sha,0);
  int received=0;char buffer[2048];
  while(rc==ESP_OK && received<req->content_len) {
    int n=httpd_req_recv(req,buffer,std::min(sizeof buffer,req->content_len-size_t(received)));
    if(n<=0){rc=ESP_FAIL;break;}
    mbedtls_sha256_update(&sha,(uint8_t*)buffer,n);rc=esp_ota_write(handle,buffer,n);received+=n;otaPercent=received*100/req->content_len;
  }
  mbedtls_sha256_finish(&sha,actual);mbedtls_sha256_free(&sha);
  if(rc==ESP_OK && memcmp(expected,actual,32))rc=ESP_FAIL;
  if(rc==ESP_OK) {rc=esp_ota_end(handle);handle=0;}if(handle)esp_ota_abort(handle);
  if(rc==ESP_OK)rc=esp_ota_set_boot_partition(part);
  if(rc!=ESP_OK) {otaResult="FAILED";logEvent("OTA_FAILED",0);otaActive=false;xSemaphoreTake(mutex,portMAX_DELAY);controller.maintenance(false);xSemaphoreGive(mutex);return httpd_resp_send_err(req,HTTPD_400_BAD_REQUEST,"IMAGE_OR_HASH_OR_TRANSFER");}
  otaResult="REBOOT_PENDING";logEvent("OTA_WRITTEN");httpSendStrOrClose(req,"IMAGE_VERIFIED_REBOOT_PENDING");
  if(xTaskCreate(rebootAfterOta,"ota-reboot",2048,nullptr,1,nullptr)!=pdPASS){otaResult="REBOOT_REQUIRED";}
  return ESP_OK;
}
static httpd_handle_t otaWeb=nullptr;
static void startOtaServer() {
  httpd_config_t cfg=HTTPD_DEFAULT_CONFIG();cfg.server_port=8080;cfg.ctrl_port=32769;cfg.max_uri_handlers=1;cfg.stack_size=8192;cfg.recv_wait_timeout=5;
  // R9 (#549): HTTPD_DEFAULT_CONFIG leaves 7 here, which together with the main :80 server asked
  // lwIP for more sockets than CONFIG_LWIP_MAX_SOCKETS=16 can supply once each server's 3 reserved
  // internal sockets are counted. An OTA upload needs one client, so 2 is enough and 8 + 2 = 10
  // leaves the reserved 6 inside the budget. Same keep-alive reaping as the main server.
  cfg.max_open_sockets=2;cfg.lru_purge_enable=true;
  cfg.keep_alive_enable=true;cfg.keep_alive_idle=10;cfg.keep_alive_interval=5;cfg.keep_alive_count=3;
  if(httpd_start(&otaWeb,&cfg)==ESP_OK){httpd_uri_t uri{};uri.uri="/ota";uri.method=HTTP_POST;uri.handler=otaUpload;httpd_register_uri_handler(otaWeb,&uri);}
}
struct TelemetryPeer {int fd=-1;bool auth=false;unsigned period=200;uint32_t at=0,seq=0,log=0;int level=0;int32_t last[4]{};};
static TelemetryPeer telemetryPeers[4];
static std::atomic<unsigned> telemetryDrops{0};
// Transport keepalive never renews a control session or motion lease.
static esp_err_t websocketControl(httpd_req_t* req,httpd_ws_frame_t& frame) {
  if(!frame.final || frame.len>125)return ESP_FAIL;
  uint8_t data[125]{};frame.payload=data;
  if(frame.len && httpd_ws_recv_frame(req,&frame,frame.len)!=ESP_OK)return ESP_FAIL;
  if(frame.type==HTTPD_WS_TYPE_PONG)return ESP_OK;
  bool closing=frame.type==HTTPD_WS_TYPE_CLOSE;
  if(!closing)frame.type=HTTPD_WS_TYPE_PONG;
  xSemaphoreTake(telemetryIo,portMAX_DELAY);esp_err_t rc=httpd_ws_send_frame(req,&frame);xSemaphoreGive(telemetryIo);return closing?ESP_FAIL:rc;
}
static esp_err_t telemetrySocket(httpd_req_t* req) {
  int fd=httpd_req_to_sockfd(req);httpd_ws_frame_t frame{};
  if(httpd_ws_recv_frame(req,&frame,0)!=ESP_OK)return ESP_FAIL;
  if(frame.type==HTTPD_WS_TYPE_PING || frame.type==HTTPD_WS_TYPE_PONG || frame.type==HTTPD_WS_TYPE_CLOSE)return websocketControl(req,frame);
  if(!frame.final || frame.type!=HTTPD_WS_TYPE_TEXT || frame.len>128 || !frame.len)return ESP_FAIL;
  char data[129]{};frame.payload=(uint8_t*)data;if(httpd_ws_recv_frame(req,&frame,frame.len)!=ESP_OK || strlen(data)!=frame.len)return ESP_FAIL;
  xSemaphoreTake(mutex,portMAX_DELAY);TelemetryPeer* peer=nullptr;
  for(auto& p:telemetryPeers)if(p.fd==fd)peer=&p;
  if(!peer)for(auto& p:telemetryPeers)if(p.fd<0){p=TelemetryPeer{};p.fd=fd;peer=&p;break;}
  if(!peer){xSemaphoreGive(mutex);return ESP_FAIL;}
  char auth[80];snprintf(auth,sizeof auth,"AUTH %s",MIBOT_ADMIN_TOKEN);
  bool ok=true;
  if(!peer->auth){ok=!strcmp(data,auth);peer->auth=ok;}
  else if(!strcmp(data,"STOP")){controller.externalStop(motorbench::StopWifiHttp,"STOP");logEvent("REMOTE_STOP");}
  else {unsigned value;char extra; if(sscanf(data,"SUB %u%c",&value,&extra)==1 && value>=50 && value<=5000)peer->period=value;
    else if(sscanf(data,"LOG %u%c",&value,&extra)==1 && value<=3)peer->level=int(value);else ok=false;}
  xSemaphoreGive(mutex);if(!ok)return ESP_FAIL;
  frame.type=HTTPD_WS_TYPE_TEXT;frame.payload=(uint8_t*)"{\"result\":\"SUBSCRIBED\"}";frame.len=strlen((char*)frame.payload);xSemaphoreTake(telemetryIo,portMAX_DELAY);esp_err_t sent=httpd_ws_send_frame(req,&frame);xSemaphoreGive(telemetryIo);return sent;
}
static void telemetryTask(void*) {
  for(;;){for(int i=0;i<4;++i) {
    TelemetryPeer copy;xSemaphoreTake(mutex,portMAX_DELAY);copy=telemetryPeers[i];
    bool due=copy.fd>=0 && copy.auth && uint32_t(millis()-copy.at)>=copy.period;
    if(due){telemetryPeers[i].at=millis();++telemetryPeers[i].seq;copy.seq=telemetryPeers[i].seq;for(int w=0;w<4;++w)telemetryPeers[i].last[w]=encoderCounts[w];}
    xSemaphoreGive(mutex);if(!due)continue;
    // Nonblocking socket writes: samples drop rather than queuing behind a slow reader.
    char data[3072],status[kStatusJsonCapacity];statusJson(status,sizeof status);status[strlen(status)-1]=0;
    // The gyro rides on the same 20 Hz stream as the wheels, from the same device clock: a turn can
    // be read as one time series instead of correlating two endpoints on different clocks.
    float imuRate=NAN,imuYaw=NAN;bool imuOk=false;
    if(sensorMutex) xSemaphoreTake(sensorMutex,portMAX_DELAY);
    {const motorbus::Snapshot& s=sensors.snapshot();imuOk=s.imuValid;imuRate=s.yawRateDps;imuYaw=s.yawAngleDeg;}
    if(sensorMutex) xSemaphoreGive(sensorMutex);
    char rateText[16],yawText[16],imuFields[96];
    if(isnan(imuRate)) snprintf(rateText,sizeof rateText,"null"); else snprintf(rateText,sizeof rateText,"%.2f",double(imuRate));
    if(isnan(imuYaw)) snprintf(yawText,sizeof yawText,"null"); else snprintf(yawText,sizeof yawText,"%.2f",double(imuYaw));
    snprintf(imuFields,sizeof imuFields,",\"imuValid\":%s,\"yawRateDps\":%s,\"yawAngleDeg\":%s",
             imuOk?"true":"false",rateText,yawText);
    // The lidar rides on the same stream so a host sees the sweep's health and age next to the
    // wheels it constrains - without polling a second endpoint. Summary only: the 90 points stay on
    // /api/lidar. Copied from the loop-published snapshot; this task never reads the live parser.
    char lidar[320],lidarField[340]=",\"lidar\":null";
    if(fm1828LidarSummaryJson(lidar,sizeof lidar))
      snprintf(lidarField,sizeof lidarField,",\"lidar\":%s",lidar);
    int counts[4];xSemaphoreTake(mutex,portMAX_DELAY);for(int w=0;w<4;++w)counts[w]=encoderCounts[w];xSemaphoreGive(mutex);
    EventLog logs[32];uint32_t latest;portENTER_CRITICAL(&logLock);memcpy(logs,eventLogs,sizeof logs);latest=logSeq;portEXIT_CRITICAL(&logLock);
    snprintf(data,sizeof data,"%s%s%s,\"sampleSeq\":%lu,\"sampleMs\":%lu,\"delta\":[%ld,%ld,%ld,%ld],\"dropped\":%u,\"logLost\":%lu,\"logs\":[",status,imuFields,lidarField,(unsigned long)copy.seq,(unsigned long)uint32_t(millis()-copy.at),long(counts[0]-copy.last[0]),long(counts[1]-copy.last[1]),long(counts[2]-copy.last[2]),long(counts[3]-copy.last[3]),telemetryDrops.load(),(unsigned long)(latest-copy.log>32?latest-copy.log-32:0));
    bool first=true;for(uint32_t s=(latest-copy.log>32?latest-31:copy.log+1);s<=latest;++s){auto& e=logs[s%32];if(e.seq!=s || e.level>copy.level)continue;char entry[128];int n=snprintf(entry,sizeof entry,"%s{\"seq\":%lu,\"at\":%lu,\"level\":%d,\"code\":\"%s\"}",first?"":",",(unsigned long)e.seq,(unsigned long)e.at,e.level,e.code);if(n<0 || size_t(n)>=sizeof entry || strlen(data)+size_t(n)+4>=sizeof data)break;strlcat(data,entry,sizeof data);first=false;}
    strlcat(data,"]}",sizeof data);
    uint8_t header[4]={0x81,126,uint8_t(strlen(data)>>8),uint8_t(strlen(data))};
    // Payload is always >125 bytes, requiring the 16-bit WebSocket length form.
    char wire[3076];memcpy(wire,header,4);memcpy(wire+4,data,strlen(data));int wanted=int(strlen(data)+4);
    xSemaphoreTake(telemetryIo,portMAX_DELAY);
    xSemaphoreTake(mutex,portMAX_DELAY);bool live=telemetryPeers[i].fd==copy.fd && telemetryPeers[i].auth;xSemaphoreGive(mutex);
    size_t sent=live?sendBoundedFrame(wire,size_t(wanted),8,
      [copy](const char* bytes,size_t length){return send(copy.fd,bytes,length,MSG_DONTWAIT);},
      [](){return millis();},[](){vTaskDelay(1);}):size_t(wanted);
    // No bytes sent: drop this sample. A partial WebSocket frame requires closing the stream.
    bool kill=false;
    if(sent!=size_t(wanted)){++telemetryDrops;if(sent || (errno!=EAGAIN && errno!=EWOULDBLOCK))kill=true;}
    xSemaphoreGive(telemetryIo);
    // The close must not run here: it would take telemetryIo again through close_fn while this task
    // holds it. Queued instead, it runs on the httpd task once both locks are released.
    if(kill && httpServerHandle)httpDeferClose(httpServerHandle,copy.fd);
    xSemaphoreTake(mutex,portMAX_DELAY);if(telemetryPeers[i].fd==copy.fd)telemetryPeers[i].log=latest;xSemaphoreGive(mutex);
  }vTaskDelay(pdMS_TO_TICKS(10));}
}
// ---- status LED -----------------------------------------------------------------------------
// Owner direction (2026-11-25): keep the 787cd5aa status duty at a visible level. The earlier
// 20/255 AP pattern was invisible in ambient light ("遮光能看到微弱亮光"), so every status colour
// runs at 60-80/255. Steady = connected/ready (green), flashing = still hunting (AP/red).
// The 3 s boot self-test and the operator pin test were extra tinkering and are retired: a WS2812
// write is only ever made to the board LED (GPIO48), and no HTTP LED route exists.
static void serviceLed() {
  static uint32_t at=0;if(uint32_t(millis()-at)<50)return;at=millis();
  bool fault;int source;xSemaphoreTake(mutex,portMAX_DELAY);fault=controller.faulted();source=controller.source();xSemaphoreGive(mutex);
  int r=0,g=0,b=0;bool flash=(at/400)%2;
  if(fault){r=flash?80:0;}else if(otaActive){r=g=b=flash?60:0;}else if(source==3)b=70;
  else if(networkProfile==0)g=70;else if(networkProfile==1){g=b=60;}else if(networkProfile==2){r=g=flash?60:0;}else r=flash?60:0;
  if(!fault && !otaActive && bleReady && at%3000<100){r=b=60;g=0;}
  rgbLedWrite(48,r,g,b);
}
