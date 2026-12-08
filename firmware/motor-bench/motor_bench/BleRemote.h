#pragma once
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLESecurity.h>
#include "BleOdomPacket.h"
#include "BleSecurityPolicy.h"
#include "BootHealth.h"
#include "HttpReply.h"
#include "BleJsonAppend.h"
#if !defined(CONFIG_NIMBLE_ENABLED)
#error This candidate is verified against Core 3.3.12 bundled NimBLE only.
#endif
static_assert(CONFIG_BT_NIMBLE_MAX_CONNECTIONS>=2,"Need two BLE central connections");
static_assert(MIBOT_BLE_PASSKEY>=100000 && MIBOT_BLE_PASSKEY<=999999,"Private six-digit BLE key required");
static BLEServer* bleServer=nullptr;
static BLECharacteristic *bleCommand,*bleResponse,*bleStatus,*bleProvision;
static uint32_t bleNavSequence=0;
// B4b-13: one BLE task upload must finish inside this window. The whole plan is <=384 bytes at
// <=64 per chunk, so 15 s is several times the worst 50 ms ATT cadence; a stalled or abandoned
// upload is dropped instead of holding a peer slot until disconnect.
static constexpr uint32_t kTaskUploadTimeoutMs=15000u;
// The Arduino NimBLE wrapper's getHandle() may remain 0xffff until the host
// starts its GATT database. Resolve from the live database, not at service->start().
static std::atomic<uint16_t> bleResponseValueHandle{0};
static std::atomic<uint32_t> bleResponseHandleResolveFailures{0};
static std::atomic<uint32_t> bleLastCommandAt{0};
static std::atomic<uint32_t> bleOdomNotifyAttempts{0},bleOdomNotifyAccepted{0},bleOdomNotifyDrops{0};
static uint16_t responseNotifyHandle() {
  const uint16_t cached=bleResponseValueHandle.load();
  if(cached)return cached;
  const uint16_t direct=bleResponse?bleResponse->getHandle():0xffff;
  if(direct && direct!=0xffff){bleResponseValueHandle.store(direct);return direct;}
  BLEUUID svc("d02b0001-91b0-4f11-a1b0-090000000001");
  BLEUUID chr("d02b0003-91b0-4f11-a1b0-090000000001");
  uint16_t valueHandle=0;
  const int rc=ble_gatts_find_chr(&svc.getNative()->u,&chr.getNative()->u,nullptr,&valueHandle);
  if(rc==0 && valueHandle && valueHandle!=0xffff) {
    bleResponseValueHandle.store(valueHandle);return valueHandle;
  }
  ++bleResponseHandleResolveFailures;
  return 0;
}
struct BlePeer {
  uint16_t handle=BLE_HS_CONN_HANDLE_NONE;
  bool responseSubscribed=false;
  int32_t session=0;
  char reply[512]="{\"result\":\"CONNECT_FIRST\"}";
  // The upload is a pending command, never an executing task until TASKCOMMIT is acknowledged.
  char taskUpload[385]{};
  int32_t uploadId=0;
  size_t uploadLength=0,uploadReceived=0;
  uint32_t uploadChecksum=0;
  unsigned uploadNext=0;
  uint32_t uploadStopCounter=0,lastFastRequestAt=0;
  // B4b-13/B4b-16: the upload is a pending command with a bounded life. A half packet must not
  // occupy the peer forever, and an upload that started under a manual authority must not be
  // executed after that authority expired.
  uint32_t uploadStartedAt=0;
  int32_t uploadOwnerSession=0;
  bool uploadOwnerAuthority=false;
  uint32_t uploadLeaseGeneration=0;
  // Freeze one firmware-authored read-only JSON snapshot across BLE pages.
  // Six trajectory points (or one power/odom/IMU snapshot) fit in 1280B.
  // Two 256B reductions pay for the shared 512B STATUS formatting scratch,
  // keeping static DRAM flat while removing a large NimBLE callback stack frame.
  // Serializers already return BLE_PAGE_OVERFLOW rather than truncating JSON.
  char dataJson[1280]{};
  char dataKind[8]{};
  size_t dataLength=0;
  uint32_t dataCapturedAt=0;
  uint32_t dataAfter=0;
};
static BlePeer blePeers[2];
// NimBLE calls connection callbacks on the host task (often only 4 KiB stack).
// Capture its low-water mark so we can distinguish stack pressure from a radio issue.
static std::atomic<uint32_t> nimbleHostStackMinBytes{UINT32_MAX};
static void noteNimbleHostStack() {
  const uint32_t remaining=uxTaskGetStackHighWaterMark(nullptr); // ESP-IDF reports bytes
  uint32_t old=nimbleHostStackMinBytes.load();
  while(remaining<old && !nimbleHostStackMinBytes.compare_exchange_weak(old,remaining)) {}
}
// Collect the true high-water mark of *read/write* callbacks, including every
// early-return branch (BLEPAGE, TASKBEGIN/CHUNK/COMMIT, STATUS and STOP). A
// connect/disconnect-only probe misses long-lived task traffic entirely.
struct BleCallbackStackProbe {
  BleCallbackStackProbe() { noteNimbleHostStack(); }
  ~BleCallbackStackProbe() { noteNimbleHostStack(); }
};
// In-place reset: BlePeer contains >2 KiB of char arrays, so *p=BlePeer{}
// may construct a giant temporary on the very small NimBLE host callback stack.
static void resetBlePeer(BlePeer& p) {
  p.handle=BLE_HS_CONN_HANDLE_NONE;p.responseSubscribed=false;p.session=0;
  memset(p.reply,0,sizeof p.reply);
  strlcpy(p.reply,"{\"result\":\"CONNECT_FIRST\"}",sizeof p.reply);
  memset(p.taskUpload,0,sizeof p.taskUpload);
  p.uploadId=0;p.uploadLength=0;p.uploadReceived=0;
  p.uploadChecksum=0;p.uploadNext=0;p.uploadStopCounter=0;p.lastFastRequestAt=0;
  p.uploadStartedAt=0;p.uploadOwnerSession=0;p.uploadOwnerAuthority=false;p.uploadLeaseGeneration=0;
  memset(p.dataJson,0,sizeof p.dataJson);
  memset(p.dataKind,0,sizeof p.dataKind);
  p.dataLength=0;p.dataCapturedAt=0;p.dataAfter=0;
}
// B4b-13/B4b-16: drop a pending upload without touching anything else. The peer keeps its session
// and subscriptions; only the half command is discarded.
static void resetBleUpload(BlePeer& p) {
  p.uploadId=0;p.uploadLength=0;p.uploadReceived=0;p.uploadChecksum=0;p.uploadNext=0;
  p.uploadStartedAt=0;p.uploadOwnerSession=0;p.uploadOwnerAuthority=false;p.uploadLeaseGeneration=0;
}

static bool securePeer(ble_gap_conn_desc* d) {return d && mibotble::linkSecure(d->sec_state.encrypted,d->sec_state.authenticated,d->sec_state.bonded);}
static BlePeer* peerFor(uint16_t handle) {for(auto& p:blePeers)if(p.handle==handle)return &p;return nullptr;}
class BleConnections:public BLEServerCallbacks {
  void onConnect(BLEServer* server,ble_gap_conn_desc* d) override {
    noteNimbleHostStack();
    BlePeer* free=nullptr;for(auto& p:blePeers)if(p.handle==BLE_HS_CONN_HANDLE_NONE){free=&p;break;}
    if(!free){server->disconnect(d->conn_handle);return;}
    resetBlePeer(*free);free->handle=d->conn_handle;free->session=int32_t(esp_random()&0x7fffffff);if(!free->session)free->session=1;
    bleIntervalUnits[free-blePeers]=d->conn_itvl;
    // Observable proof of the connect-time security policy in the event ring.
    logEvent(BLESecurity::getForceAuthentication()?"BLE_SEC_FORCE_ON":"BLE_SEC_PEER_DRIVEN");
    // A radio request only; the controller lease/watchdog remains 250ms.
    logEvent(server->requestConnParams(d->conn_handle,12,12,0,400)?"BLE_FAST_REQUEST":"BLE_FAST_REJECT");
    bleConnections.fetch_add(1);bleDisconnectedAtMs.store(0,std::memory_order_relaxed);logEvent("BLE_CONNECTED");if(bleConnections<2)server->startAdvertising();
    noteNimbleHostStack();
  }
  void onDisconnect(BLEServer* server,ble_gap_conn_desc* d) override {
    noteNimbleHostStack();
    auto p=peerFor(d->conn_handle);if(p){xSemaphoreTake(mutex,portMAX_DELAY);if(controller.source()==1 && controller.session()==p->session)controller.release();xSemaphoreGive(mutex);bleIntervalUnits[p-blePeers]=0;resetBlePeer(*p);if(bleConnections.fetch_sub(1)<=1){const uint32_t ts=millis();bleDisconnectedAtMs.store(ts?ts:1u,std::memory_order_relaxed);}}
    logEvent("BLE_DISCONNECTED");server->startAdvertising();
    noteNimbleHostStack();
  }
};
class BleSecurity:public BLESecurityCallbacks {
  void onPassKeyNotify(uint32_t) override {} // Private key read only from local ignored file.
  bool onSecurityRequest() override {return true;}
  void onAuthenticationComplete(ble_gap_conn_desc* d) override {logEvent(securePeer(d)?"BLE_BONDED":"BLE_AUTH_FAIL",securePeer(d)?2:1);}
};
class BleCommands:public BLECharacteristicCallbacks {
  void onSubscribe(BLECharacteristic* c,ble_gap_conn_desc* d,uint16_t subValue) override {
    if(c!=bleResponse || !d)return;
    auto* p=peerFor(d->conn_handle);
    if(p)p->responseSubscribed=(subValue&1u)!=0; // checked again before sending
  }
  void onRead(BLECharacteristic* c,ble_gap_conn_desc* d) override {
    BleCallbackStackProbe stackProbe;
    if(!securePeer(d)){c->setValue("AUTH_REQUIRED");return;}
    auto p=peerFor(d->conn_handle);if(!p)return;
    bleIntervalUnits[p-blePeers]=d->conn_itvl;
    if(c==bleResponse)c->setValue(p->reply);
    else {
      // NimBLE invokes characteristic callbacks serially on its host task.
      // Sharing this scratch is safe across its two centrals; setValue copies
      // it before the next callback. No heap allocation or new per-peer buffer.
      static char status[512];
      // Status values are also static: the frame is assembled by mibotjson::
      // writeBleStatus (literal copies and decimal integers only), replacing a
      // snprintf whose _svfprintf_r entry frame alone measured 800 B on the
      // 5120 B nimble_host task (WO-Q2A2). Same serial-callback premise as above.
      static mibotjson::BleStatusValues statusValues;
      unsigned wheelMask=0,suspectMask=0;bool estopLatched=false;uint32_t latchSeq=0;const char* estopReason="NONE";const char* latchSource="NONE";
      xSemaphoreTake(mutex,portMAX_DELAY);
      // The same two-layer wheel state /api/status reports, read under the same mutex: `wheelMask`
      // is the USER mask and the only layer with authority, `autoSuspect` is the shadow monitor's
      // report (it grants nothing), and `manualPwmCeiling` is the ceiling the output gate actually
      // applies — a degraded car must not advertise 200 PWM while the firmware caps it at 120.
      // Without these the App's wheel-mode panel stayed "unknown" on BLE and its acknowledgement
      // could never be confirmed. `faultReason`/`watchdogExpired` report why a fault latched and
      // whether a lease expired, so a client can distinguish a stop from a continuing hold.
      // Latch identity travels as three short keys because a characteristic value is capped at 512
      // bytes and the frame is already 445 in its pinned worst case: `lq` = latchSeq (uint32),
      // `lr` = estopReason (latch token), `ls` = latchSource (transport/FW token). Full names would
      // push the worst case to 521 and trip the overflow guard, which refuses the whole frame.
      wheelMask=chassis.disabledMask;
      suspectMask=autoDegrade.suspectMask();
      estopLatched=controller.stopLatched();
      latchSeq=controller.stopLatchSeq();estopReason=controller.stopLatchReason();latchSource=controller.stopLatchSource();
      statusValues.boot=encoderBoot;
      statusValues.firmware=firmwareVersion;
      statusValues.at=millis();
      statusValues.session=p->session;
      statusValues.epoch=controller.epoch();
      statusValues.source=controller.source();
      statusValues.ownerSession=controller.session();
      statusValues.stopCounter=controller.stopCounter();
      statusValues.enabled=controller.enabled();
      statusValues.armed=controller.armed();
      statusValues.faulted=controller.faulted();
      statusValues.faultReason=controller.faulted()?(estopReason?estopReason:"NONE"):"NONE";
      statusValues.watchdogExpired=controller.watchdogExpired();
      statusValues.network=networkProfile.load();
      statusValues.bleConnections=bleConnections.load();
      statusValues.manualPwmCeiling=degraded::pwmCeiling(wheelMask,PWM_CEILING);
      statusValues.estopLatched=estopLatched;
      statusValues.degraded=wheelMask!=0u;
      statusValues.wheelMask=wheelMask;
      statusValues.autoSuspect=suspectMask;
      statusValues.pwm[0]=previous[0];statusValues.pwm[1]=previous[1];
      statusValues.pwm[2]=previous[2];statusValues.pwm[3]=previous[3];
      statusValues.counts[0]=encoderCounts[0];statusValues.counts[1]=encoderCounts[1];
      statusValues.counts[2]=encoderCounts[2];statusValues.counts[3]=encoderCounts[3];
      statusValues.latchSeq=latchSeq;
      statusValues.estopReason=estopReason?estopReason:"NONE";
      statusValues.latchSource=latchSource?latchSource:"NONE";
      const bool statusFits=mibotjson::writeBleStatus(status,sizeof status,statusValues);
      xSemaphoreGive(mutex);
      if(!statusFits) {
        // Never hand a truncated object to a client that reads a wheel mask out of it: half a JSON
        // frame is not "mostly the status", it is a different observation. Same convention as
        // BLE_PAGE_OVERFLOW — an explicit ok=false frame, which EspBleProtocol.status() rejects as
        // STATUS_OR_AUTH_REJECTED so the previous observation and the pending mask stay unconfirmed.
        mibotjson::writeBleStatusOverflow(status,sizeof status,encoderBoot,millis());
      }
      c->setValue(status);}
  }
  void onWrite(BLECharacteristic* c,ble_gap_conn_desc* d) override {
    BleCallbackStackProbe stackProbe;
    auto p=peerFor(d->conn_handle);if(!p || !securePeer(d))return;
    if(bleServer->getPeerMTU(d->conn_handle)<247){strlcpy(p->reply,"MTU_247_REQUIRED",sizeof p->reply);return;}
    String value=c->getValue();if(!value.length() || value.length()>128 || strlen(value.c_str())!=value.length()){snprintf(p->reply,sizeof p->reply,"{\"ok\":false,\"result\":\"LENGTH\"}");return;}
    char data[129];strlcpy(data,value.c_str(),sizeof data);
    // Goal feedback uses a <=512B receipt. Never accept motion on a link that cannot carry it.
    bool goalCommand=strstr(data," MOVECOUNTS ") || strstr(data," RENEWCOUNTS ") || strstr(data," GOALSTATUS");
    if(goalCommand && bleServer->getPeerMTU(d->conn_handle)<517){strlcpy(p->reply,"MTU_517_REQUIRED",sizeof p->reply);return;}
    if(c==bleProvision){bool ok=provisioningQueue && !otaActive && xQueueSend(provisioningQueue,data,0)==pdPASS;snprintf(p->reply,sizeof p->reply,"{\"ok\":%s,\"result\":\"PROVISION_QUEUED\"}",ok?"true":"false");return;}
    // Android can settle back to a 50 ms interval after connecting. Manual control must
    // request the same fast radio parameters as navigation, without extending its lease.
    const bool manualDemand=strstr(data," TAKEOVER") || strstr(data," ARM") || strstr(data," DRIVE ");
    if(manualDemand && d->conn_itvl>12 && uint32_t(millis()-p->lastFastRequestAt)>=500u){
      p->lastFastRequestAt=millis();
      logEvent(bleServer->requestConnParams(d->conn_handle,12,12,0,400)?"BLE_FAST_MANUAL":"BLE_FAST_REJECT");
    }
    // Symmetric radio budget (D041, ruling #548 Q1): the 15 ms interval is requested for motion and
    // was never given back, so after one press the BLE link kept owning the shared 2.4 GHz front end
    // for the rest of the session. The measured cost was the Wi-Fi control ACK ageing past
    // TELEMETRY_FRESH_MS=2000 (ESP_LINK_HOLD telemetryAgeMs=2126) on an otherwise reachable link.
    // Releasing the press hands the airtime back at 30 ms; the next press re-requests 15 ms above.
    const bool motionStop=strstr(data," STOP") || strstr(data," RELEASE") || strstr(data," ESTOP");
    if(motionStop && d->conn_itvl<=12){
      p->lastFastRequestAt=millis();
      logEvent(bleServer->requestConnParams(d->conn_handle,24,24,0,400)?"BLE_SLOW_RELEASED":"BLE_SLOW_REJECT");
    }
    // Read-only, snapshotted BLE pages. Reuse the exact HTTP serializers: same validity,
    // calibration flags, SoC uncertainty and sample ages, even without ESP Wi-Fi.
    // A compact P1 envelope plus raw JSON slice keeps every ATT response under 247-byte MTU.
    if(!strncmp(data,"BLEPAGE ",8)){
      // Android may settle on a slower interval after the connect-time request.
      // Retry only during actual navigation demand, bounded to once per 5 seconds.
      const uint32_t now=millis();
      if(d->conn_itvl>12 && uint32_t(now-p->lastFastRequestAt)>=5000u){
        p->lastFastRequestAt=now;
        logEvent(bleServer->requestConnParams(d->conn_handle,12,12,0,400)?"BLE_FAST_RETRY":"BLE_FAST_REJECT");
      }
      char kind[8]{},extra=0;
      unsigned offset=0,after=0;
      const int parsed=sscanf(data,"BLEPAGE %7s %u %u %c",kind,&offset,&after,&extra);
      const bool trail=!strcmp(kind,"TRAIL");
      if((trail?parsed!=3:parsed!=2) ||
         (strcmp(kind,"ODOM") && strcmp(kind,"POWER") && strcmp(kind,"IMU") && !trail)){
        strlcpy(p->reply,"{\"ok\":false,\"result\":\"BAD_BLE_PAGE\"}",sizeof p->reply);
        return;
      }
      if(offset==0){
        p->dataLength=0;p->dataKind[0]=0;
        bool fits=false;
        // BLEPAGE snapshots live in static storage, not on the NimBLE host task stack, which
        // measured 68 bytes free with these frames in flight (onWrite entry frame was 688 B).
        // The three objects cost 448 B of callback frame together: State 56, Snapshot 224,
        // BlePage 168. One scratch per page kind is safe because NimBLE invokes characteristic
        // callbacks serially on its host task (same premise as onRead's `static char status`),
        // and nothing here survives the callback: each object is overwritten under the motor /
        // sensor lock and only read by the serializer before the reply is assembled. Static
        // rather than heap: no allocator lock, no fragmentation and no failure path in a callback
        // that has almost no stack left. The cost is 448 B of .bss, not of stack.
        if(!strcmp(kind,"ODOM")){
          static mibotodom::State pose;
          xSemaphoreTake(mutex,portMAX_DELAY);pose=odometry.state();xSemaphoreGive(mutex);
          fits=mibotodom::formatJson(p->dataJson,sizeof p->dataJson,pose,encoderBoot,millis(),false);
        }else if(!strcmp(kind,"POWER")){
          static motorbus::Snapshot sample;
          if(sensorMutex)xSemaphoreTake(sensorMutex,portMAX_DELAY);
          sample=sensors.snapshot();
          if(sensorMutex)xSemaphoreGive(sensorMutex);
          fits=motorfields::powerStatusFields(p->dataJson,sizeof p->dataJson,encoderBoot,millis(),sample);
        }else if(!strcmp(kind,"IMU")){
          imuJson(p->dataJson,sizeof p->dataJson);
          fits=strstr(p->dataJson,"\"ok\":true")!=nullptr;
        }else{
          static mibottrail::BlePage page;
          xSemaphoreTake(mutex,portMAX_DELAY);
          page=trajectoryHistory.blePage(after);
          xSemaphoreGive(mutex);
          int written=snprintf(p->dataJson,sizeof p->dataJson,
            "{\"ok\":true,\"result\":\"TRAJECTORY\",\"boot\":%lu,"
            "\"originId\":%lu,\"oldestSeq\":%lu,\"newestSeq\":%lu,"
            "\"nextAfter\":%lu,\"dropped\":%lu,\"truncated\":%s,"
            "\"hasMore\":%s,\"points\":[",
            (unsigned long)encoderBoot,(unsigned long)page.originId,
            (unsigned long)page.oldestSeq,(unsigned long)page.newestSeq,
            (unsigned long)page.nextAfter,(unsigned long)page.dropped,
            page.truncated?"true":"false",page.hasMore?"true":"false");
          fits=written>0 && size_t(written)<sizeof p->dataJson;
          for(unsigned i=0;fits && i<page.count;++i){
            const auto& pt=page.points[i];
            // Integer-only point formatting: no %f/%g conversion in a NimBLE callback. xMm/yMm
            // print as whole millimetres and headingDeg stays a degrees literal with three
            // decimals, assembled from an integer millidegree value, so every field name, unit
            // and decimal position the App already parses is unchanged (only two decimals of
            // position resolution are dropped). Rounding is half away from zero, not printf's
            // tie-to-even; that differs only at an exact 0.0005 / 0.005 tie.
            const long xMm=lroundf(pt.xMm),yMm=lroundf(pt.yMm);
            const long headingMdeg=lroundf(pt.headingDeg*1000.0f);
            const long headingWhole=headingMdeg/1000;
            long headingFrac=headingMdeg%1000;if(headingFrac<0)headingFrac=-headingFrac;
            const int n=snprintf(p->dataJson+written,sizeof p->dataJson-size_t(written),
              "%s{\"seq\":%lu,\"atMs\":%lu,\"xMm\":%ld,\"yMm\":%ld,"
              "\"headingDeg\":%s%ld.%03ld,\"auto\":%s,\"breakBefore\":%s}",
              i?",":"",(unsigned long)pt.seq,(unsigned long)pt.atMs,
              xMm,yMm,(headingMdeg<0 && headingWhole==0)?"-":"",headingWhole,headingFrac,
              pt.automatic?"true":"false",pt.breakBefore?"true":"false");
            if(n<0 || size_t(n)>=sizeof p->dataJson-size_t(written))fits=false;
            else written+=n;
          }
          if(fits){
            const int n=snprintf(p->dataJson+written,sizeof p->dataJson-size_t(written),"]}");
            fits=n>0 && size_t(n)<sizeof p->dataJson-size_t(written);
          }
        }
        if(fits){
          p->dataLength=strlen(p->dataJson);
          if(p->dataLength==0 || p->dataLength>=sizeof p->dataJson)fits=false;
        }
        if(!fits){
          p->dataLength=0;
          strlcpy(p->reply,"{\"ok\":false,\"result\":\"BLE_PAGE_OVERFLOW\"}",sizeof p->reply);
          return;
        }
        strlcpy(p->dataKind,kind,sizeof p->dataKind);
        p->dataCapturedAt=millis();
        p->dataAfter=after;
      }
      if(strcmp(kind,p->dataKind) || (trail && after!=p->dataAfter) ||
         p->dataLength==0 || offset>=p->dataLength ||
         uint32_t(millis()-p->dataCapturedAt)>10000u){
        strlcpy(p->reply,"{\"ok\":false,\"result\":\"BLE_PAGE_EXPIRED\"}",sizeof p->reply);
        return;
      }
      const unsigned chunk=bleServer->getPeerMTU(d->conn_handle)>=517?360u:160u;
      const unsigned bytes=std::min(chunk,unsigned(p->dataLength-offset));
      const int written=snprintf(p->reply,sizeof p->reply,
        "P1 %s %lu %u %u %.*s",kind,(unsigned long)encoderBoot,
        unsigned(p->dataLength),offset,int(bytes),p->dataJson+offset);
      if(written<=0 || size_t(written)>=sizeof p->reply)
        strlcpy(p->reply,"{\"ok\":false,\"result\":\"BLE_PAGE_OVERFLOW\"}",sizeof p->reply);
      return;
    }
    // BLE-only finite tasks share the same ESP goal executor as HTTP /api/motion.
    // The serial GATT command lane accepts bounded 64-byte chunks, one ACK per chunk.
    if(!strncmp(data,"TASKBEGIN ",10)){
      long id=0;unsigned len=0;unsigned long checksum=0;
      const bool range=sscanf(data,"TASKBEGIN %ld %u %lu",&id,&len,&checksum)==3 &&
        id>0 && id<=INT32_MAX && len>=3 && len<=384;
      bool manual=false;int32_t owner=0;uint32_t stopCounter=0,leaseGeneration=0;
      const uint32_t now=millis();
      xSemaphoreTake(mutex,portMAX_DELAY);
      manual=controller.outputsLive();
      owner=controller.session();
      stopCounter=controller.stopCounter();
      leaseGeneration=controller.leaseGeneration();
      xSemaphoreGive(mutex);
      // B4b-16: an upload that begins with a manual output/lease live would be committed after
      // that lease expired. Refuse at the beginning instead of leaving a queued motion that waits
      // for the operator's authority to disappear.
      const bool valid=range && !manual;
      if(valid){
        p->uploadId=int32_t(id);p->uploadLength=len;p->uploadReceived=0;
        p->uploadChecksum=uint32_t(checksum);p->uploadNext=0;p->taskUpload[0]=0;
        p->uploadStopCounter=stopCounter;
        p->uploadStartedAt=now;
        p->uploadOwnerSession=owner;
        p->uploadOwnerAuthority=owner!=0;
        p->uploadLeaseGeneration=leaseGeneration;
      } else if(range) {
        resetBleUpload(*p);
      }
      snprintf(p->reply,sizeof p->reply,"{\"ok\":%s,\"result\":\"%s\",\"id\":%ld,\"next\":0}",
        valid?"true":"false",valid?"TASKBEGIN":range?"TASK_MANUAL_ACTIVE":"TASK_RANGE",id);
      return;
    }
    if(!strncmp(data,"TASKCHUNK ",10)){
      long id=0;unsigned index=0;int offset=0;
      const int found=sscanf(data,"TASKCHUNK %ld %u :%n",&id,&index,&offset);
      const size_t bytes=offset>0?strlen(data+offset):0;
      // B4b-13: expire a half upload instead of letting a peer slot hold it forever.
      bool expired=p->uploadId>0 && uint32_t(millis()-p->uploadStartedAt)>kTaskUploadTimeoutMs;
      bool stopped=false;
      if(p->uploadId>0) {
        xSemaphoreTake(mutex,portMAX_DELAY);
        stopped=p->uploadStopCounter!=controller.stopCounter();
        xSemaphoreGive(mutex);
      }
      if(expired || stopped) {
        resetBleUpload(*p);
        snprintf(p->reply,sizeof p->reply,"{\"ok\":false,\"result\":\"%s\",\"id\":%ld,\"next\":0}",
          expired?"TASK_UPLOAD_EXPIRED":"TASK_UPLOAD_STOPPED",id);
        return;
      }
      const bool valid=found==2 && offset>0 && id==p->uploadId &&
        index==p->uploadNext && bytes>=1 && bytes<=64 &&
        p->uploadReceived+bytes<=p->uploadLength && p->uploadId>0;
      if(valid){
        memcpy(p->taskUpload+p->uploadReceived,data+offset,bytes);
        p->uploadReceived+=bytes;p->taskUpload[p->uploadReceived]=0;++p->uploadNext;
      }
      snprintf(p->reply,sizeof p->reply,"{\"ok\":%s,\"result\":\"%s\",\"id\":%ld,\"next\":%u}",
        valid?"true":"false",valid?"TASKCHUNK":"TASK_CHUNK_REJECTED",id,p->uploadNext);
      return;
    }
    if(!strncmp(data,"TASKQUERY ",10)){
      long id=0;const bool valid=sscanf(data,"TASKQUERY %ld",&id)==1 && id>0 && id<=INT32_MAX;
      struct {bool ok;uint32_t execution;uint8_t segments,completed;char reason[20];} goal{};bool found=false;
      if(valid){xSemaphoreTake(mutex,portMAX_DELAY);
        if(const auto* stored=controller.findGoal(int32_t(id))){
          goal.ok=stored->ok;goal.segments=stored->segments;goal.completed=stored->completed;
          goal.execution=stored->execution;
          memcpy(goal.reason,stored->reason,sizeof goal.reason);found=true;
        }
        xSemaphoreGive(mutex);}
      if(found)snprintf(p->reply,sizeof p->reply,
        "{\"ok\":true,\"boot\":%lu,\"found\":true,\"id\":%ld,\"execution\":%lu,\"state\":\"%s\",\"success\":%s,\"segments\":%u,\"completed\":%u,\"reason\":\"%s\"}",
        (unsigned long)encoderBoot,id,(unsigned long)goal.execution,!strcmp(goal.reason,"RUNNING")?"RUNNING":"FINISHED",goal.ok?"true":"false",
        unsigned(goal.segments),unsigned(goal.completed),goal.reason);
      else snprintf(p->reply,sizeof p->reply,"{\"ok\":%s,\"boot\":%lu,\"found\":false,\"id\":%ld}",
        valid?"true":"false",(unsigned long)encoderBoot,id);
      return;
    }
    if(!strcmp(data,"TASKSTATUS")){
      goalStateJson(p->reply,sizeof p->reply);
      return;
    }
    if(!strncmp(data,"TASKCOMMIT ",11)){
      long id=0;const bool same=sscanf(data,"TASKCOMMIT %ld",&id)==1 &&
        id>0 && id==p->uploadId && p->uploadReceived==p->uploadLength;
      if(p->uploadId>0 && (uint32_t(millis()-p->uploadStartedAt)>kTaskUploadTimeoutMs)) {
        resetBleUpload(*p);
        snprintf(p->reply,sizeof p->reply,"{\"ok\":false,\"result\":\"TASK_UPLOAD_EXPIRED\",\"id\":%ld}",id);
        return;
      }
      // B4b-16: if a manual authority existed when the upload began, the commit may only run while
      // that same authority is still the controller's session. A lease that expired (or a hand-over)
      // must not let the queued task start a new motion after the operator left. The lease
      // generation catches a lease that came and went entirely during the upload.
      if(same) {
        bool lost=false;
        xSemaphoreTake(mutex,portMAX_DELAY);
        lost=controller.leaseGeneration()!=p->uploadLeaseGeneration;
        if(p->uploadOwnerAuthority)
          lost=lost || controller.session()==0 || controller.session()!=p->uploadOwnerSession;
        xSemaphoreGive(mutex);
        if(lost) {
          resetBleUpload(*p);
          snprintf(p->reply,sizeof p->reply,
            "{\"ok\":false,\"result\":\"MANUAL_LEASE_LOST\",\"id\":%ld}",id);
          return;
        }
      }
      uint32_t a=1,b=0;
      if(same)for(size_t i=0;i<p->uploadLength;++i){
        a=(a+uint8_t(p->taskUpload[i]))%65521u;b=(b+a)%65521u;
      }
      const bool integrity=same && ((b<<16)|a)==p->uploadChecksum;
      if(!integrity){
        snprintf(p->reply,sizeof p->reply,
          "{\"ok\":false,\"result\":\"TASK_INCOMPLETE_OR_CHECKSUM\",\"id\":%ld}",id);
        return;
      }
      // The task grammar itself, idempotency, STOP/fault and motion bounds remain the
      // existing firmware's responsibility. No second BLE task executor is created.
      // Reuse the per-peer reply buffer for the mutable frame; it is replaced by the ACK below.
      // Keeping a 449-byte local here reserves that stack in every GATT write callback.
      snprintf(p->reply,sizeof p->reply,"W1 %ld 1 1 %s",long(p->session),p->taskUpload);
      xSemaphoreTake(mutex,portMAX_DELAY);
      const motorbench::Reply r=p->uploadStopCounter==controller.stopCounter()
        ?controller.executeWifi(p->reply,millis(),1)
        :motorbench::Reply{p->session,0,0,false,"STOP_FENCE"};
      const uint32_t execution=controller.goalExecutionToken();
      xSemaphoreGive(mutex);
      snprintf(p->reply,sizeof p->reply,
        "{\"ok\":%s,\"boot\":%lu,\"result\":\"%s\",\"id\":%ld,\"execution\":%lu}",
        r.ok?"true":"false",(unsigned long)encoderBoot,r.reason,id,(unsigned long)execution);
      if(r.ok){resetBleUpload(*p);}
      return;
    }
    if(!strcmp(data,"SESSION")){
      xSemaphoreTake(mutex,portMAX_DELAY);
      if(controller.retiredSession(1,p->session)) {
        int32_t old=p->session;
        do {p->session=int32_t(esp_random()&0x7fffffff);} while(!p->session || p->session==old || p->session==controller.session());
      }
      xSemaphoreGive(mutex);
      snprintf(p->reply,sizeof p->reply,"{\"boot\":%lu,\"ok\":true,\"result\":\"SESSION\",\"session\":%ld,\"epoch\":1,\"at\":%lu,\"navNotify\":true}",(unsigned long)encoderBoot,long(p->session),(unsigned long)millis());return;}
    long sid=0;bool ascii=true;for(size_t i=0;i<value.length();++i)if(data[i]<32 || data[i]>126)ascii=false;
    xSemaphoreTake(mutex,portMAX_DELAY);motorbench::Reply r;
    if(!ascii || sscanf(data,"W1 %ld",&sid)!=1 || sid!=p->session)r={p->session,0,0,false,"SESSION"};
    else r=controller.executeWifi(data,millis(),1);
    int32_t epoch=controller.epoch();xSemaphoreGive(mutex);
    // The generic ACK keeps the old frame, assembled without the printf stack chain
    // (WO-Q2A2 item 3); the GATESTATUS/GOALSTATUS receipts still win above.
    if(r.ok && !strcmp(r.reason,"GATESTATUS"))gateJson(p->reply,sizeof p->reply,r);
    else if(r.ok && !strcmp(r.reason,"GOALSTATUS"))goalJson(p->reply,sizeof p->reply,r);
    else if(!mibotjson::writeBleAck(p->reply,sizeof p->reply,encoderBoot,p->session,epoch,r.seq,millis(),r.ok,r.reason?r.reason:"NONE"))
      mibotjson::writeBleAckOverflow(p->reply,sizeof p->reply);
    // Target this central only; never broadcast another owner's ACK to both centrals.
    // Prioritize command ACK above best-effort position telemetry. Reading
    // RESPONSE still returns the original p->reply if Notify cannot be sent.
    bleLastCommandAt.store(millis());
    if(p->responseSubscribed && securePeer(d)) {
      const uint16_t handle=responseNotifyHandle();
      if(handle) {
        auto buffer=ble_hs_mbuf_from_flat(p->reply,strlen(p->reply));
        if(buffer) {
          if(ble_gatts_notify_custom(d->conn_handle,handle,buffer)!=0)logEvent("BLE_ACK_DROP",1);
        } else logEvent("BLE_ACK_DROP",1);
      } else logEvent("BLE_ACK_HANDLE_UNAVAILABLE",1);
    }
  }
};
// BLE runtime diagnostics are intentionally separate from the already crowded /api/status.
// Counters are read-only and do not contain BLE passkeys or client identifiers.
static esp_err_t apiBleNotify(httpd_req_t* req) {
  unsigned subscribed=0;
  for(const auto& p:blePeers)if(p.responseSubscribed && p.handle!=BLE_HS_CONN_HANDLE_NONE)++subscribed;
  char json[384];
  const uint32_t nimbleMin=nimbleHostStackMinBytes.load();
  snprintf(json,sizeof json,
    "{\"ok\":true,\"boot\":%lu,\"channel\":\"RESPONSE\",\"responseHandle\":%u,"
    "\"handleResolveFailures\":%lu,\"subscribedPeers\":%u,\"odomAttempts\":%lu,"
    "\"odomAccepted\":%lu,\"odomDropped\":%lu,\"nimbleStackMinFreeBytes\":%ld}",
    (unsigned long)encoderBoot,unsigned(bleResponseValueHandle.load()),
    (unsigned long)bleResponseHandleResolveFailures.load(),subscribed,
    (unsigned long)bleOdomNotifyAttempts.load(),
    (unsigned long)bleOdomNotifyAccepted.load(),
    (unsigned long)bleOdomNotifyDrops.load(),
    nimbleMin==UINT32_MAX?-1L:long(nimbleMin));
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  return httpSendOrClose(req,json,HTTPD_RESP_USE_STRLEN);
}
static void startBleRemote() {

  BLEDevice::init("MiBot9-ESP");BLEDevice::setMTU(517);
  BLESecurity::setAuthenticationMode(true,true,true);BLESecurity::setCapability(ESP_IO_CAP_OUT);BLESecurity::setPassKey(true,MIBOT_BLE_PASSKEY);
  // 2026-11-26, Android test device: the App pairs with BluetoothDevice.createBond(). The
  // BLEServer default also starts SMP at connect, so two negotiations ran inside one
  // connection; the second went unanswered, ended as HCI 0x66, and the phone kept
  // le_authenticated=T with le_linkkey_known=F - no bond was ever stored. One
  // initiator per connection: the peer. Every characteristic keeps ENC/AUTHEN, so an
  // unencrypted access is still refused, and a subscribe on an unencrypted link can
  // still start security from the stack.
  BLESecurity::setForceAuthentication(mibotble::forceSecurityOnConnect(mibotble::kPeerDrivenSecurity));
  // Static security setters do not run the constructor's identity-key defaults.
  BLESecurity::setInitEncryptionKey(ESP_BLE_ENC_KEY_MASK|ESP_BLE_ID_KEY_MASK);
  BLESecurity::setRespEncryptionKey(ESP_BLE_ENC_KEY_MASK|ESP_BLE_ID_KEY_MASK);
  BLEDevice::setSecurityCallbacks(new BleSecurity());
  bleServer=BLEDevice::createServer();bleServer->setCallbacks(new BleConnections());
  auto service=bleServer->createService("d02b0001-91b0-4f11-a1b0-090000000001");
  auto make=[&](const char* uuid,uint32_t properties){auto c=service->createCharacteristic(uuid,properties);c->setCallbacks(new BleCommands());return c;};
  bleCommand=make("d02b0002-91b0-4f11-a1b0-090000000001",BLECharacteristic::PROPERTY_WRITE|BLECharacteristic::PROPERTY_WRITE_ENC|BLECharacteristic::PROPERTY_WRITE_AUTHEN);
  bleResponse=make("d02b0003-91b0-4f11-a1b0-090000000001",BLECharacteristic::PROPERTY_READ|BLECharacteristic::PROPERTY_NOTIFY|BLECharacteristic::PROPERTY_READ_ENC|BLECharacteristic::PROPERTY_READ_AUTHEN);
  bleStatus=make("d02b0004-91b0-4f11-a1b0-090000000001",BLECharacteristic::PROPERTY_READ|BLECharacteristic::PROPERTY_READ_ENC|BLECharacteristic::PROPERTY_READ_AUTHEN);
  bleProvision=make("d02b0005-91b0-4f11-a1b0-090000000001",BLECharacteristic::PROPERTY_WRITE|BLECharacteristic::PROPERTY_WRITE_ENC|BLECharacteristic::PROPERTY_WRITE_AUTHEN);
  // Preserve the four deployed characteristics; no GATT cache invalidation needed.
  const bool started=service->start();
  if(!started)logEvent("BLE_SERVICE_START_FAILED",0);
  auto advertising=bleServer->getAdvertising();advertising->addServiceUUID(service->getUUID());advertising->setScanResponse(true);bleServer->startAdvertising();bleReady=true;logEvent("BLE_READY");
}

// 5 Hz best-effort sensor stream. No queue, no retransmits, and no ESP motion logic.
// When the radio cannot accept this frame, drop it rather than delay STOP/ACK handling.
static void serviceBleNavigationNotify() {
  static uint32_t lastAt=0;
  const uint32_t now=millis();
  if(uint32_t(now-lastAt)<200u)return;
  lastAt=now;
  if(!bleReady || !bleServer || !bleResponse || otaActive || bleConnections.load()==0)return;
  // A pending control command / STOP takes precedence over telemetry.
  if(uint32_t(now-bleLastCommandAt.load())<80u)return;
  bool any=false;
  for(const auto& p:blePeers)if(p.responseSubscribed && p.handle!=BLE_HS_CONN_HANDLE_NONE)any=true;
  if(!any)return;
  const uint16_t notifyHandle=responseNotifyHandle();
  if(!notifyHandle)return;
  mibotodom::State pose{};
  if(xSemaphoreTake(mutex,pdMS_TO_TICKS(1))!=pdTRUE)return;
  pose=odometry.state();
  xSemaphoreGive(mutex);
  const bool valid=pose.valid && pose.initialized && pose.atMs!=0 &&
    uint32_t(now-pose.atMs)<=mibotodom::kFreshMs &&
    isfinite(pose.xMm) && isfinite(pose.yMm) && isfinite(pose.headingDeg);
  mibotbleodom::Snapshot data{};
  data.boot=encoderBoot;data.originId=pose.originId;
  data.sequence=++bleNavSequence;
  if(!data.sequence)data.sequence=++bleNavSequence;
  data.sampledAtMs=pose.atMs;data.emittedAtMs=now;
  data.xMm=pose.xMm;data.yMm=pose.yMm;data.headingDeg=pose.headingDeg;
  data.valid=valid;data.imuUsed=valid && pose.imuUsed;
  uint8_t bytes[mibotbleodom::kPacketBytes]{};
  mibotbleodom::encode(bytes,data);
  for(auto& p:blePeers){
    if(!p.responseSubscribed || p.handle==BLE_HS_CONN_HANDLE_NONE)continue;
    ble_gap_conn_desc desc{};
    if(ble_gap_conn_find(p.handle,&desc)!=0 || !securePeer(&desc))continue;
    auto mb=ble_hs_mbuf_from_flat(bytes,sizeof bytes);
    if(!mb)continue;
    // The NimBLE host consumes mb on both success and failure.
    ++bleOdomNotifyAttempts;
    const int rc=ble_gatts_notify_custom(p.handle,notifyHandle,mb);
    if(rc){++bleOdomNotifyDrops;logEvent("BLE_ODOM_NOTIFY_DROP",1);}
    else ++bleOdomNotifyAccepted;
  }
}
static void serviceBleConfig() {
  if(otaActive)return;
  char data[129];if(provisioningQueue && xQueueReceive(provisioningQueue,data,0)==pdPASS){closeRemote();xSemaphoreTake(mutex,portMAX_DELAY);controller.release();xSemaphoreGive(mutex);if(saveNetworkConfig(data)){networkChanged=true;logEvent("BLE_PROVISIONED");}else logEvent("BLE_CONFIG_REJECT",1);}
}
// B4b-13 / B4c-04: the receive side is a bounded, abortable window. A STOP (which bumps
// stopCounter) or a timeout drops the pending upload before another chunk is accepted, so STOP does
// not merely set a flag while the rest of the packet keeps arriving. BLE ACK state on the client is
// out of scope here; this is only the firmware's half-command slot.
static void serviceBleTaskUploads() {
  if(!bleReady) return;
  uint32_t stop=0;
  xSemaphoreTake(mutex,portMAX_DELAY);stop=controller.stopCounter();xSemaphoreGive(mutex);
  const uint32_t now=millis();
  for(auto& p:blePeers) {
    if(p.handle==BLE_HS_CONN_HANDLE_NONE || p.uploadId<=0) continue;
    const bool expired=uint32_t(now-p.uploadStartedAt)>kTaskUploadTimeoutMs;
    const bool stopped=p.uploadStopCounter!=stop;
    if(!expired && !stopped) continue;
    resetBleUpload(p);
    snprintf(p.reply,sizeof p.reply,"{\"ok\":false,\"result\":\"%s\",\"id\":0,\"next\":0}",
      expired?"TASK_UPLOAD_EXPIRED":"TASK_UPLOAD_STOPPED");
    logEvent(expired?"BLE_TASK_UPLOAD_EXPIRED":"BLE_TASK_UPLOAD_STOPPED",1);
  }
}
static void serviceBootHealth() {
  static bool checked=false;static const char* lastBlocked=nullptr;
  if(checked)return;
  const uint32_t now=millis();
  if(now<10000){bootHealthCode.store(boothealth::kReasonWait);return;}
  // Health asks "could the outputs be moving", not "is a session armed". `armed()` is an
  // authorization fact: HELLO clears blocked_ and makes it true while every PWM is still zero.
  // That is the wrong question here regardless of the boot window. (2026-10-19: a boot-window
  // OTA_BUSY report was first blamed on this predicate; it was later traced to clients
  // reconnecting inside the 10 s maintenance latch, so this change is a semantic correction,
  // not the fix for that report.)
  //
  // 2026-11-27 heap deadlock: the old `ESP.getFreeHeap()>30000` was compared against an
  // internal-SRAM-only figure (~12,540 B on this PSRAM build), so the latch never cleared and
  // every finite target answered OTA_BUSY. The floor and its evidence live in BootHealth.h.
  // Every non-heap condition below is unchanged and still fail-closed; each one now names itself
  // in /api/status (`bh`) instead of requiring the operator to guess from a bare OTA_BUSY.
  const char* reason=boothealth::kReasonOk;
  auto fail=[&reason](const char* code){
    if(!strcmp(reason,boothealth::kReasonOk))reason=code;
  };
  bool faulted,outputsLive,outputsZero=true;
  xSemaphoreTake(mutex,portMAX_DELAY);
  faulted=controller.faulted();
  outputsLive=controller.outputsLive();
  for(int v:previous)if(v!=0)outputsZero=false;
  xSemaphoreGive(mutex);
  if(faulted)fail(boothealth::kReasonFaulted);
  if(outputsLive)fail(boothealth::kReasonOutputsLive);
  if(!outputsZero)fail(boothealth::kReasonOutputNotZero);
  if(uint32_t(now-watchdogAt)>=100)fail(boothealth::kReasonWatchdog);
  if(!web)fail(boothealth::kReasonWeb);
  if(!otaWeb)fail(boothealth::kReasonOtaWeb);
  if(!bleReady)fail(boothealth::kReasonBleReady);
  if(!bleServer||!bleServer->isStarted())fail(boothealth::kReasonBleStarted);
  if(!boothealth::heapSufficient(ESP.getFreeHeap()))fail(boothealth::kReasonLowHeap);
  const bool healthy=!strcmp(reason,boothealth::kReasonOk);
  esp_ota_img_states_t state;bool pending=esp_ota_get_state_partition(esp_ota_get_running_partition(),&state)==ESP_OK && state==ESP_OTA_IMG_PENDING_VERIFY;
  if(pending && !healthy){bootHealthCode.store(reason);logEvent("BOOT_HEALTH_FAIL",0);esp_ota_mark_app_invalid_rollback_and_reboot();return;}
  if(!healthy){
    bootHealthCode.store(reason);
    // Log once per distinct reason: this runs every loop until the latch clears.
    if(reason!=lastBlocked){lastBlocked=reason;logEvent("BOOT_HEALTH_BLOCKED",0);}
    return;
  }
  checked=true;
  esp_err_t rc=esp_ota_mark_app_valid_cancel_rollback();
  xSemaphoreTake(mutex,portMAX_DELAY);controller.maintenance(false);xSemaphoreGive(mutex);
  bootHealthCode.store(boothealth::kReasonOk);
  otaResult=(rc==ESP_OK || !pending)?"BOOT_HEALTH_CONFIRMED":"CONFIRM_FAILED";logEvent("BOOT_HEALTH");
}
