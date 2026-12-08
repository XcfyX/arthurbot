#pragma once
#include <WiFi.h>
#include <atomic>
#include <unistd.h>
#include <lwip/sockets.h>
#include <ESPmDNS.h>
#include <esp_http_server.h>
#include <esp_netif.h>
#include "WifiSecrets.h"
#include "RemotePage.h"
#include "HttpReply.h"
#include "Diag.h"          // read-only observation used by /api/diag; needs HttpReply.h counters
#include "CommServices.h"
#include "NavHttpService.h"
#include "ControlFrame.h"
#include "FrameSend.h"
#include "ApObservability.h"  // AP batch 1: event ring, snapshot policy and line formats (host-tested)
#include "ApLifecycleLogic.h" // AP batch 2: drift, self-heal state machine and backoff ladder (host-tested)
#include "StaHuntGate.h"      // AP batch 3: the single STA-hunt permission gate (host-tested)
static httpd_handle_t web=nullptr;
static std::atomic<int> remoteFd{-1};
static int32_t remoteSession=0;
static uint32_t remoteLastAt=0;
static std::atomic<bool> hadWifi{false};
static uint32_t retryAt=0;
static char sessionTicket[33]{};
static uint32_t ticketAt=0;
#if MIBOT_WIFI_DUAL_ONLINE
// Stage 1 dual-online: which interface the authenticated control socket arrived on. Only an STA-side
// session may be released by an uplink loss; a phone that holds the AP keeps its ownership. Declared
// here because closeRemote() resets it and the ticket/socket handlers own it.
static std::atomic<bool> remoteOnSta{false};
static uint32_t apIpNetOrder=0,staIpNetOrder=0;
#endif
static esp_err_t remoteOpened(httpd_handle_t,int fd) {
  // Small control/status frames must not wait for TCP packet coalescing.
  httpSocketOpened();
  int on=1;if(setsockopt(fd,IPPROTO_TCP,TCP_NODELAY,&on,sizeof on)!=0){httpSocketClosed();return ESP_FAIL;}
  return ESP_OK;
}
static void closeRemote() {
  xSemaphoreTake(mutex,portMAX_DELAY);
  controller.releaseWifi(); remoteFd=-1; remoteSession=0;
#if MIBOT_WIFI_DUAL_ONLINE
  remoteOnSta=false;
#endif
  xSemaphoreGive(mutex);
}
#if MIBOT_WIFI_DUAL_ONLINE
// Stage 1 dual-online: remember which interface the authenticated control socket arrived on. Only an
// STA-side session may be released by an uplink loss; a phone that holds the AP keeps its ownership.
// The addresses are kept in network byte order so they compare directly against sockaddr_in.
static void classifyRemoteInterface(int fd) {
  remoteOnSta=false;
  if(!staIpNetOrder) return;
  sockaddr_in local{};socklen_t length=sizeof local;
  if(getsockname(fd,reinterpret_cast<sockaddr*>(&local),&length)!=0) return;
  remoteOnSta=local.sin_addr.s_addr==staIpNetOrder && local.sin_addr.s_addr!=apIpNetOrder;
}
// Called from the STA_DISCONNECTED event. An uplink drop is not a control loss for the AP side: the
// phone's session stays authenticated and its 250 ms lease keeps enforcing motion. Only a session
// that itself arrived over the uplink is closed here, so a vanished PC cannot wedge CONTROL_BUSY.
static void closeRemoteOnStaLoss() {
  if(!remoteOnSta) return;
  const int fd=remoteFd;
  closeRemote();
  if(fd>=0) httpDeferClose(web,fd);
  logEvent("REMOTE_STA_DROPPED",1);
}
#endif
static esp_err_t remotePage(httpd_req_t* req) {
  httpd_resp_set_type(req,"text/html; charset=utf-8");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  return httpSendOrClose(req,REMOTE_PAGE,HTTPD_RESP_USE_STRLEN);
}
static const char* remoteDirection() {
  int l=controller.left(),r=controller.right();
  if(!l && !r)return "STOP";
  if(controller.wheel()>=0) {const char* names[]={"LF","LR","RF","RR"};return names[controller.wheel()];}
  if(l>0 && r>0)return "FORWARD";if(l<0 && r<0)return "BACKWARD";
  if(l<0 && r>0)return "LEFT";if(l>0 && r<0)return "RIGHT";
  if(!l)return r>0?"FORWARD_LEFT":"BACKWARD_LEFT";
  return l>0?"FORWARD_RIGHT":"BACKWARD_RIGHT";
}
// IDF 5.5.5 skips the URI handler on handshake; its bundled pre-handshake callback is disabled.
// A same-origin HTTP ticket binds the first frame without depending on that callback.
static esp_err_t remoteTicket(httpd_req_t* req) {
  char host[64]{},origin[96]{},expected[96]{};
  if(httpd_req_get_hdr_value_str(req,"Host",host,sizeof host)!=ESP_OK)return ESP_FAIL;
  if(httpd_req_get_hdr_value_len(req,"Origin")) {
    if(httpd_req_get_hdr_value_str(req,"Origin",origin,sizeof origin)!=ESP_OK)return ESP_FAIL;
    snprintf(expected,sizeof expected,"http://%s",host);
    if(strcmp(origin,expected))return ESP_FAIL;
  }
  char ticket[33]{};
  xSemaphoreTake(mutex,portMAX_DELAY);
  if(!adminAuthorized(req)) {xSemaphoreGive(mutex);return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");}
  // An expired owner must not leave a forgotten authenticated socket blocking every future ticket.
  if(idleControlExpired(remoteFd>=0,controller.session()!=0,remoteLastAt,millis())) {
    const int oldFd=remoteFd;remoteFd=-1;remoteSession=0;
#if MIBOT_WIFI_DUAL_ONLINE
    remoteOnSta=false;
#endif
    httpDeferClose(web,oldFd);
    logEvent("IDLE_REMOTE_RECLAIM",1);
  }
  if(remoteFd>=0) {
    xSemaphoreGive(mutex);httpd_resp_set_status(req,"503 Service Unavailable");
    return httpSendStrOrClose(req,"CONTROL_BUSY");
  }
  for(int i=0;i<4;++i)snprintf(sessionTicket+i*8,9,"%08lx",static_cast<unsigned long>(esp_random()));
  ticketAt=millis();memcpy(ticket,sessionTicket,sizeof ticket);
  xSemaphoreGive(mutex);
  httpd_resp_set_type(req,"text/plain");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  // No CORS: another website cannot read this 128-bit, single-use, five-second ticket.
  return httpSendOrClose(req,ticket,32);
}
static esp_err_t remoteSocket(httpd_req_t* req) {
  int fd=httpd_req_to_sockfd(req);
  httpd_ws_frame_t frame{}; frame.type=HTTPD_WS_TYPE_TEXT;
  if(httpd_ws_recv_frame(req,&frame,0)!=ESP_OK)return ESP_FAIL;
  if(frame.type==HTTPD_WS_TYPE_PING || frame.type==HTTPD_WS_TYPE_PONG)return websocketControl(req,frame);
  if(frame.type==HTTPD_WS_TYPE_CLOSE) {if(fd==remoteFd)closeRemote();return websocketControl(req,frame);}
  if(!frame.final || frame.type!=HTTPD_WS_TYPE_TEXT || frame.len>128 || !frame.len) {
    if(fd==remoteFd) {xSemaphoreTake(mutex,portMAX_DELAY);controller.halt();xSemaphoreGive(mutex);} return ESP_FAIL;
  }
  char input[129]{};frame.payload=(uint8_t*)input;
  if(httpd_ws_recv_frame(req,&frame,frame.len)!=ESP_OK)return ESP_FAIL;
  int noDelay=1;
  if(setsockopt(fd,IPPROTO_TCP,TCP_NODELAY,&noDelay,sizeof noDelay)!=0)return ESP_FAIL;
  char reply[2048];
  xSemaphoreTake(mutex,portMAX_DELAY);
  motorbench::Reply r;
  bool sessionRequest=!strncmp(input,"SESSION ",8);
  bool sessionRenewal=!strcmp(input,"SESSION_RENEW");
  // 2026-12-05: 5 s was too tight once the Wi-Fi stack got busy — GET /session, the WebSocket
  // handshake and the SESSION frame are three separate round trips, and a slow reply made the
  // ticket expire before it was used, so every reconnect died as CONNECT_FAILED with no ACK. The
  // ticket is single-use and cleared on acceptance, so a longer window costs no security.
  if(sessionRequest && remoteFd<0 && sessionTicket[0] && uint32_t(millis()-ticketAt)<15000 && !strcmp(input+8,sessionTicket)) {
    sessionTicket[0]=0;remoteFd=fd;remoteSession=int32_t(esp_random()&0x7fffffff);
#if MIBOT_WIFI_DUAL_ONLINE
    classifyRemoteInterface(fd);   // AP session vs uplink session decides who an STA loss may release
#endif
    if(!remoteSession)remoteSession=1;
    // SESSION authenticates the socket; HELLO separately requests control.
  } else if(sessionRequest) {xSemaphoreGive(mutex);return ESP_FAIL;}
  if(fd!=remoteFd) {xSemaphoreGive(mutex);return ESP_FAIL;}
  remoteLastAt=millis();
  // Server-issued session prevents cached frames from a previous socket being adopted.
  long sid=0; bool ascii=true;
  for(size_t i=0;i<frame.len;++i)if(input[i]<32 || input[i]>126)ascii=false;
  if(sessionRenewal) {
    if(controller.retiredSession(2,remoteSession)) {
      int32_t old=remoteSession;
      do {remoteSession=int32_t(esp_random()&0x7fffffff);} while(!remoteSession || remoteSession==old || remoteSession==controller.session());
    }
    r={remoteSession,1,0,true,"SESSION",0,0,controller.enabled()};
  } else if(sessionRequest) r={remoteSession,1,0,true,"SESSION",0,0,controller.enabled()};
  else if(!ascii || sscanf(input,"W1 %ld",&sid)!=1 || sid!=remoteSession) r=controller.malformed();
  else {
    r=controller.executeWifi(input,millis());
  }
  xSemaphoreGive(mutex);
  // Renewals are answered only when they fail. A renewal carries no information the client needs -
  // the collector and the bench harness both send it fire-and-forget, and the App does not renew at
  // all - but each successful one used to cost a ~750 byte status reply. At the 12.5 frames per second
  // a 250 ms lease requires, this device could not write that many ACKs on this link: a write ran out
  // of budget, the handler shut the socket (a partial WebSocket frame cannot be repaired), the session
  // was released, and the turn stopped in the middle with no reason on the wire. Measured ceiling was
  // between 6.7 and 8 frames per second; acknowledgement of renewals is what pushed it over.
  const bool renewal=!strcmp(r.reason,"RENEWTURN")||!strcmp(r.reason,"RENEWHOLD")||!strcmp(r.reason,"RENEWCOUNTS");
  if(renewal && r.ok) return ESP_OK;
  if(r.ok && !strcmp(r.reason,"GATESTATUS"))gateJson(reply,sizeof reply,r);
  else if(r.ok && !strcmp(r.reason,"GOALSTATUS"))goalJson(reply,sizeof reply,r);
  else statusJson(reply,sizeof reply,&r,remoteSession);
  // A blocked ACK must not prevent receiving the next 80ms control renewal, but 8 ms was too short to
  // be a real budget on this link: one round trip here is ~60 ms, so a ~750 byte ACK that needed a
  // second window failed the budget and the socket was shut down. That shutdown is what kept ending
  // turns in the middle - the operator saw TURNING, the car stopped, and nothing on the wire said why.
  // 40 ms is still bounded and still leaves room inside an 80 ms renewal period.
  char wire[2052];size_t wanted=packControlReply(wire,sizeof wire,reply);
  xSemaphoreTake(telemetryIo,portMAX_DELAY);
  size_t sent=wanted?sendBoundedFrame(wire,wanted,40,
    [fd](const char* data,size_t length){return send(fd,data,length,MSG_DONTWAIT);},
    [](){return millis();},[](){vTaskDelay(1);}):0;
  xSemaphoreGive(telemetryIo);
  if(!wanted || sent!=wanted) {
    logEvent(sent?"ACK_PARTIAL":((errno==EAGAIN||errno==EWOULDBLOCK)?"ACK_BACKPRESSURE":"ACK_SEND_FAIL"),1);
    closeRemote();httpDeferClose(web,fd);return ESP_FAIL;
  }
  return ESP_OK;
}
static void remoteClosed(httpd_handle_t,int fd) {
  // esp_http_server.h on close_fn: "The server will only close the socket if no custom session
  // closing callback is set. If a custom callback is used, close(sockfd) should be called in here
  // for most cases." :80 installs open_fn/close_fn, so httpd does NOT close for us; leaving this
  // out leaks one lwip socket per served request. :8080 uses the default config, hence no leak.
  httpSocketClosed();
  xSemaphoreTake(telemetryIo,portMAX_DELAY);
  if(fd==remoteFd)closeRemote();
  xSemaphoreTake(mutex,portMAX_DELAY);for(auto& peer:telemetryPeers)if(peer.fd==fd)peer=TelemetryPeer{};xSemaphoreGive(mutex);
  // httpd runs this for every terminated session, including ones the network stack already closed,
  // so the descriptor may be invalid here; close() then fails harmlessly with EBADF.
  if(fd>=0)close(fd);
  xSemaphoreGive(telemetryIo);
}
static uint32_t profileAt=0;static int attempt=0;static bool apStarted=false;
// AP batch 2 (2026-12-02): apStarted is only the latch "the rescue AP was asked for and has not
// been deliberately torn down" - it is never a health claim. Every read used to take the latch
// directly, so the [AP]/[APSTAT] started= field kept saying 1 while the driver had stopped the AP.
// All health questions now go through here and the driver answers: the mode must still carry the
// AP bit and the AP netif must be up. Writing the latch stays with the code that creates or tears
// the AP down; nothing else may set it.
static bool isApRunning() {
  if(!apStarted) return false;
  wifi_mode_t mode=WIFI_MODE_NULL;
  if(esp_wifi_get_mode(&mode)!=ESP_OK || !(mode&WIFI_MODE_AP)) return false;
  esp_netif_t* apNetif=esp_netif_get_handle_from_ifkey("WIFI_AP_DEF");
  return apNetif && esp_netif_is_netif_up(apNetif);
}
// AP batch 4 (2026-12-02, Gemini AP adjudication round 4): the rescue-AP latch. Two ways the AP
// stops being a rescuer at all - a configuration IDF will never accept, and three rebuilds in a
// row that did not end in a healthy AP. Both are terminal for the automatic ladder: another
// teardown is not what fixes the board, and it costs every client on the AP an association. The
// reason is printed once as [APHEAL] action=unrecoverable and mirrored on every [AP]/[APSTAT] line
// as apFail=<0|1|2>. Only an AP_START event confirmed by the driver clears it, never a timer.
static bool apUnrecoverable=false;
static mibotap::ApFailReason apFailReason=mibotap::ApFailReason::NONE;
static mibotap::RebuildGuard apRebuildGuard;
static std::atomic<bool> apStartPending{false};
static bool isApConfigValid(const String& ssid,const String& password) {
  return mibotap::apConfigValid(ssid.c_str(),ssid.length(),password.c_str(),password.length());
}
static void apLatchUnrecoverable(mibotap::ApFailReason reason,uint8_t failedRebuilds) {
  if(apUnrecoverable) return;   // one line per latch, not one per retry of the same decision
  apUnrecoverable=true;apFailReason=reason;
  apRebuildGuard.unrecoverable=true;apRebuildGuard.reason=reason;
  Serial.print("[APHEAL] action=unrecoverable reason=");
  Serial.print(mibotap::apFailReasonToken(reason));
  if(reason==mibotap::ApFailReason::REBUILD_EXHAUSTED) {Serial.print(" recTry=");Serial.print(unsigned(failedRebuilds));}
  Serial.println();
}
static void apClearUnrecoverable() {
  apUnrecoverable=false;apFailReason=mibotap::ApFailReason::NONE;apRebuildGuard=mibotap::RebuildGuard{};
}
// The event callback only records AP_START; this runs on the loop side and confirms it with the
// driver, so a start event that did not leave a live AP cannot clear the latch. The evidence is not
// consumed until the driver agrees: the netif can come up a pass after the event.
static void apServiceStartReset() {
  if(!apStartPending.load(std::memory_order_relaxed)) return;
  if(!isApRunning()) return;
  apStartPending.store(false,std::memory_order_relaxed);
  apClearUnrecoverable();
}
// STA association plus DHCP on a laptop/phone hotspot routinely needs longer than the old 12 s
// window; cancelling it mid-flight was the regression that left only the rescue AP usable. Each
// failed full attempt lengthens the next one, and a link that already reached GOT_IP only needs a
// short gap before it is retried (hotspot recovered, credential already proven).
static uint8_t attemptBackoff=0;
static uint32_t profileWindowMs(){return uint32_t(25000u<<(attemptBackoff<3?attemptBackoff:3));}
// ---- boot trace (2026-12-01) -------------------------------------------------------------------
// Before this, a boot printed exactly two lines ("AP SSID"/"AP IP") and every other diagnostic went
// to the in-RAM event ring through logEvent(), which can only be read over HTTP. A boot that never
// served HTTP therefore left no trace at all, and "no serial output" could not be told apart from
// "setup stalled". These lines are bounded - a handful during setup, four heartbeats - so the next
// serial capture names the step that stopped.
static void bootTrace(const char* step){Serial.print("[BOOT] ");Serial.println(step);}
// The rescue softAP is the phone's link and the only path back to the board. The STA hunt normally
// runs from the Arduino loop, where serviceWifiRemote() pauses it as soon as a client is on the AP.
// Armed at the end of setup() it started before the first loop() and before startBleRemote(), so any
// stall in the rest of setup left the radio hunting with nothing able to pause it: clients associate
// and get a DHCP lease, then ping/HTTP die and the AP drops out of scans. The hunt now starts from
// the first completed loop pass instead.
static bool staHuntPending=false;
// A profile attempt must not start inside a window where the AP may carry, or be about to receive,
// a client: the scan takes the radio off the AP channel and the client is dropped. This is the same
// gap the 2026-11-30 pause protects, widened to the empty-AP case that pause could never cover.
// AP batch 3 moved the number, the clock and the whole condition into StaHuntGate.h so one host-tested
// predicate answers it for every hunt site instead of four copies that had already drifted apart.
// ---- AP on-air evidence (2026-12-01, esp-hang-diag3) --------------------------------------------
// started=1 is not proof of a beacon. In core 3.3.12 WiFi.softAP() only calls
// esp_wifi_set_config(WIFI_IF_AP) when the requested config differs from the one the driver already
// holds (AP.cpp:250-262, softap_config_equal at AP.cpp:52-78), and that comparison ignores ssid_len
// and beacon_interval. The driver's AP config is itself persisted in NVS (esp_wifi.h, "The
// configuration will be stored in NVS for station and soft-AP"), so after a boot the AP can be
// running on a config this firmware never printed while softAP() still returns true. The counters
// come from driver events and the dump reads the driver's own config: a wrong SSID / hidden flag /
// beacon interval then looks different from "the radio never transmits".
#ifndef MIBOT_AP_REBUILD_PROBE_AT_S
// 0 = off (default: identical behaviour to the previous build). N>0 = once, N seconds after boot,
// with no client on the AP and OTA idle, stop and re-create the rescue AP and print both results.
#define MIBOT_AP_REBUILD_PROBE_AT_S 0
#endif
// Counters and the event ring are owned by ApObservability.h so the host test drives the same code.
// The Wi-Fi event callback is the only writer; here it does nothing else - no Serial, no mutex, no
// allocation. Everything the callback records is printed later by the Arduino loop.
static mibotap::Counters apCounts;
static mibotap::EventQueue apEvents;
static void apCounters(WiFiEvent_t event) {
  const uint32_t now=millis();
  if(event==ARDUINO_EVENT_WIFI_AP_START) {++apCounts.apStart;apStartPending.store(true);}
  else if(event==ARDUINO_EVENT_WIFI_AP_STOP) {++apCounts.apStop;apEvents.push(now,mibotap::Event::ApStop);}
  else if(event==ARDUINO_EVENT_WIFI_AP_STACONNECTED) ++apCounts.join;
  else if(event==ARDUINO_EVENT_WIFI_AP_PROBEREQRECVED) ++apCounts.probe;
  // AP batch 1 (2026-12-01): the three events whose absence left the AP dropout unlocatable. An
  // uplink disconnect and the following DHCP lease are what a capture needs to order against AP
  // STOP/START; the existing WIFI_LOST/STA_GOT_IP event-log entries stay exactly as they were.
  else if(event==ARDUINO_EVENT_WIFI_STA_DISCONNECTED) {++apCounts.staDisconnected;apEvents.push(now,mibotap::Event::StaDisconnected);}
  else if(event==ARDUINO_EVENT_WIFI_STA_GOT_IP) {++apCounts.staGotIp;apEvents.push(now,mibotap::Event::StaGotIp);}
}
// One bounded line about what the driver actually has, never about our own flag. evProbe counts
// probe requests seen from scanning neighbours: probe>0 while the SSID is invisible means the
// receive path works and the transmit path does not.
static void apConfigTrace() {
  wifi_config_t cfg{};
  const esp_err_t cfgErr=esp_wifi_get_config(WIFI_IF_AP,&cfg);
  char ssid[33]{};memcpy(ssid,cfg.ap.ssid,32);
  for(int i=0;i<32;++i)if((unsigned char)ssid[i]<32 || (unsigned char)ssid[i]>126)ssid[i]='.';
  int8_t txPower=0;esp_wifi_get_max_tx_power(&txPower);const int txQuarter=txPower;
  Serial.print("[APCFG] err=");Serial.print(int(cfgErr));
  Serial.print(" ssid='");Serial.print(ssid);
  Serial.print("' len=");Serial.print(cfg.ap.ssid_len);
  Serial.print(" hidden=");Serial.print(cfg.ap.ssid_hidden);
  Serial.print(" auth=");Serial.print(int(cfg.ap.authmode));
  Serial.print(" ch=");Serial.print(cfg.ap.channel);
  Serial.print(" bcn=");Serial.print(cfg.ap.beacon_interval);
  Serial.print(" maxc=");Serial.print(cfg.ap.max_connection);
  Serial.print(" txp=");Serial.print(txQuarter/4);Serial.print('.');Serial.print((txQuarter%4)*25);
  Serial.print("dBm evStart=");Serial.print(apCounts.apStart.load());
  Serial.print(" evStop=");Serial.print(apCounts.apStop.load());
  Serial.print(" evProbe=");Serial.print(apCounts.probe.load());
  Serial.print(" evJoin=");Serial.println(apCounts.join.load());
}
// ---- AP snapshot + [AP]/[APSTAT]/[APEV] output (2026-12-01, AP batch 1) --------------------------
// Every field is read from the driver right now; none of it is cached from our own latches, so "the
// AP was never created" and "the AP is up but unanswered" stay distinguishable. 0xFF in a field
// means the query failed - never a made-up 0.
static mibotap::Snapshot apReadSnapshot(char* ipText,size_t ipCap) {
  mibotap::Snapshot snap;
  wifi_mode_t mode=WIFI_MODE_NULL;
  if(esp_wifi_get_mode(&mode)==ESP_OK) snap.mode=uint8_t(mode);
  uint8_t rfChannel=0;wifi_second_chan_t second=WIFI_SECOND_CHAN_NONE;
  if(esp_wifi_get_channel(&rfChannel,&second)==ESP_OK) snap.rfCh=rfChannel;
  wifi_config_t cfg{};
  if(esp_wifi_get_config(WIFI_IF_AP,&cfg)==ESP_OK) snap.cfgCh=cfg.ap.channel;
  int8_t txPower=0;
  if(esp_wifi_get_max_tx_power(&txPower)==ESP_OK) snap.txpQuarter=txPower;
  wifi_ps_type_t ps=WIFI_PS_NONE;
  if(esp_wifi_get_ps(&ps)==ESP_OK) snap.ps=uint8_t(ps);
  snap.sta=uint8_t(WiFi.softAPgetStationNum());
  const IPAddress ip=WiFi.softAPIP();
  snap.ip=uint32_t(ip);
  if(ipText && ipCap)
    snprintf(ipText,ipCap,"%u.%u.%u.%u",unsigned(ip[0]),unsigned(ip[1]),unsigned(ip[2]),unsigned(ip[3]));
  esp_netif_t* apNetif=esp_netif_get_handle_from_ifkey("WIFI_AP_DEF");
  snap.netifUp=apNetif && esp_netif_is_netif_up(apNetif);
  esp_netif_dhcp_status_t dhcps=ESP_NETIF_DHCP_INIT;
  if(apNetif && esp_netif_dhcps_get_status(apNetif,&dhcps)==ESP_OK) snap.dhcps=uint8_t(dhcps);
  snap.lfb=(uint32_t)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL);
  return snap;
}
static uint32_t apBeatAt=0;   // last [AP] line (heartbeat or change-triggered)
static uint32_t apSampleAt=0;
static uint32_t apCfgDumpAt=0;
static uint8_t apCfgDumps=0;  // two bounded [APCFG] dumps, not a [AP] truncation
static mibotap::Key apLastKey{};
static bool apLastKeyValid=false;
static void serviceApEvents() {
  // At most four [APEV] lines per loop pass. The ring keeps the rest, so a burst cannot push the
  // heartbeat out of the capture window; drop= on every line says if it ever overflowed.
  mibotap::drain(apEvents,mibotap::kEventsPerTick,[](const mibotap::Entry& entry){
    char line[96];
    if(mibotap::formatEventLine(line,sizeof line,entry,apEvents.dropped()))Serial.println(line);
    else Serial.println("[APEV] line overflow");
  });
}
static void serviceApHeartbeat() {
  const uint32_t now=millis();
  const bool due=mibotap::heartbeatDue(apBeatAt,now);
  // A due line always samples; otherwise the change key is sampled at 2 Hz, not every loop pass.
  if(!due && uint32_t(now-apSampleAt)<mibotap::kSnapshotSampleMs) return;
  apSampleAt=now;
  char ipText[24]{};
  const mibotap::Snapshot snap=apReadSnapshot(ipText,sizeof ipText);
  const mibotap::Key key=mibotap::keyOf(snap);
  const bool changed=mibotap::changeDue(apLastKeyValid,apLastKey,key,apBeatAt,now);
  if(!due && !changed) return;
  apBeatAt=now;apLastKey=key;apLastKeyValid=true;
  char line[512];
  if(mibotap::formatSnapshotLine(line,sizeof line,"AP",snap,now,isApRunning()?1:0,int(WiFi.status()),
      WiFi.scanComplete(),uint32_t(now-profileAt),ipText,mibotap::read(apCounts),
      apEvents.pending(),apEvents.dropped(),uint8_t(apFailReason)))Serial.println(line);
  else Serial.println("[AP] line overflow");
  // The driver-config dump still happens twice (boot state, then the first state after the 60 s
  // rebuild window). It is separate from the heartbeat cadence, which is no longer truncated.
  if(apCfgDumps<2 && (apCfgDumps==0 || uint32_t(now-apCfgDumpAt)>=50000u)) {
    apConfigTrace();apCfgDumpAt=now;++apCfgDumps;
  }
}
// Serial command APSTAT: the same snapshot line, on demand, read-only. It never touches the
// controller, a session or the radio.
static void apStatDump() {
  const uint32_t now=millis();
  char ipText[24]{};
  const mibotap::Snapshot snap=apReadSnapshot(ipText,sizeof ipText);
  char line[512];
  if(mibotap::formatSnapshotLine(line,sizeof line,"APSTAT",snap,now,isApRunning()?1:0,int(WiFi.status()),
      WiFi.scanComplete(),uint32_t(now-profileAt),ipText,mibotap::read(apCounts),
      apEvents.pending(),apEvents.dropped(),uint8_t(apFailReason)))Serial.println(line);
  else Serial.println("[APSTAT] line overflow");
}
// ---- AP self-heal (2026-12-02, AP batch 2) --------------------------------------------------------
// The decision logic (drift against an expectation, the state machine, the 3/6/15/60 s ladder and
// the client-attached deferral) lives in ApLifecycleLogic.h and is host-tested. This block is the
// driver side only: read the snapshot, carry out the decision, print one [APHEAL] line.
//
// It replaces the esp-hang-diag2 60 s re-assert, which re-called softAP() gated by the boot-time
// latch and therefore could not see a stopped AP - softAP() with a matching config does not re-create
// the interface at all (AP.cpp:250-262), so "reassert" was a no-op exactly when it was needed.
//
// Legacy AP/STA rotation only: the dual-online lane raises its AP from dualStartAp() and keeps its
// own apState/AP_OFF/AP_DEFERRED ladder, which would be a second writer for the same interface.
// Wiring the self-heal into that lane belongs to the batch-3 gating decision, not to this batch.
#if !MIBOT_WIFI_DUAL_ONLINE
static_assert(int(mibotap::kApModeBit)==int(WIFI_MODE_AP), "AP drift expects the AP mode bit");
static mibotap::HealMachine apHeal;
static bool apHealPendingShown=false;
// 19.5 dBm: the highest level this PHY accepts, anything above is clamped by the driver. It is not
// used as an expected value - it is only re-asserted when the read says there is no usable power,
// because 0 dBm and a failed query are indistinguishable from the return value.
static constexpr int8_t kApTxpQuarter=78;
static bool apFixTxPower() {
  int8_t quarter=0;
  if(esp_wifi_get_max_tx_power(&quarter)==ESP_OK && quarter>0) return true;
  return esp_wifi_set_max_tx_power(kApTxpQuarter)==ESP_OK;
}
// Resume the AP's own stack without touching the radio configuration: interface up, DHCP server
// started. This is the in-place repair for "the AP is configured and on a channel, but nothing can
// get an address".
static bool apFixNetif() {
  esp_netif_t* apNetif=esp_netif_get_handle_from_ifkey("WIFI_AP_DEF");
  if(!apNetif) return false;
  bool ok=true;
  if(!esp_netif_is_netif_up(apNetif)) {
    esp_netif_action_start(apNetif,nullptr,0,nullptr);
    ok=esp_netif_is_netif_up(apNetif);
  }
  esp_netif_dhcp_status_t dhcps=ESP_NETIF_DHCP_INIT;
  if(esp_netif_dhcps_get_status(apNetif,&dhcps)!=ESP_OK || dhcps!=ESP_NETIF_DHCP_STARTED) {
    if(esp_netif_dhcps_start(apNetif)!=ESP_OK) ok=false;
  }
  return ok;
}
// Force-install the AP configuration. softAP() alone cannot: the core only calls esp_wifi_set_config
// when softap_config_equal() (AP.cpp:52-78) reports a difference, and that comparison ignores
// ssid_len and beacon_interval while the driver persists its AP config in NVS. So: clear the stored
// config, set it directly, then re-assert what that struct does not carry (TX power, power save).
// ok= reports whether the forced set_config was accepted; the interface itself is verified by the
// next 2 s snapshot (RECOVERING has a 5 s grace), not by this call.
static bool apForceRebuild() {
  if(netPassword[2].length()<8) return false;   // the same gate softAP() applies
  wifi_config_t conf{};
  if(esp_wifi_get_config(WIFI_IF_AP,&conf)!=ESP_OK) {
    memset(&conf,0,sizeof conf);
    conf.ap.channel=1;conf.ap.max_connection=4;conf.ap.beacon_interval=100;
  }
  // Identity fields always come from our own configuration: a cleared or foreign config read back
  // after softAPdisconnect() must not be re-installed by accident.
  const String& ssid=netSsid[2];const String& password=netPassword[2];
  size_t ssidLen=ssid.length();if(ssidLen>32)ssidLen=32;
  size_t passLen=password.length();if(passLen>64)passLen=64;
  memset(conf.ap.ssid,0,sizeof conf.ap.ssid);
  memcpy(conf.ap.ssid,ssid.c_str(),ssidLen);conf.ap.ssid_len=uint8_t(ssidLen);
  memset(conf.ap.password,0,sizeof conf.ap.password);
  memcpy(conf.ap.password,password.c_str(),passLen);
  conf.ap.authmode=WIFI_AUTH_WPA2_PSK;conf.ap.pairwise_cipher=WIFI_CIPHER_TYPE_CCMP;
  conf.ap.ssid_hidden=0;
  if(!(WiFi.getMode()&WIFI_MODE_AP)) WiFi.mode(WIFI_AP_STA);   // the interface must exist first
  // From here to set_config the AP carries an empty open config: this is why the machine only
  // reaches Rebuild while no station is attached (unless the interface is already gone).
  WiFi.softAPdisconnect(false);
  const esp_err_t err=esp_wifi_set_config(WIFI_IF_AP,&conf);   // forced, bypasses softap_config_equal
  apStarted=(err==ESP_OK);
  esp_wifi_set_max_tx_power(kApTxpQuarter);
  esp_wifi_set_ps(WIFI_PS_NONE);
  apFixNetif();
  logEvent(err==ESP_OK?"AP_HEAL_REBUILD":"AP_HEAL_REBUILD_FAIL",err==ESP_OK?2:1);
  return err==ESP_OK;
}
// Every 2 s, never from an event callback, and skipped while an OTA owns the radio.
static void apEnsureHealthy(uint32_t now) {
  static uint32_t nextAt=0;
  if(int32_t(now-nextAt)<0) return;
  nextAt=now+mibotap::kHealTickMs;
  // AP batch 4: once the ladder has given up, this function is done - no snapshot, no repair,
  // no rebuild. The one way out is an AP_START event, consumed by apServiceStartReset().
  if(apUnrecoverable) return;
  if(otaActive) return;
  char ipText[24]{};
  const mibotap::Snapshot snap=apReadSnapshot(ipText,sizeof ipText);
  mibotap::HealInputs input;
  input.nowMs=now;
  input.drift=mibotap::apCheckDrift(snap,mibotap::Expectation{});
  input.apClient=snap.sta>0 && snap.sta!=0xFF;
  const mibotap::HealDecision decision=mibotap::apHealStep(apHeal,input);
  // AP batch 4: judge the previous attempt before a new one is decided. A healthy tick ends the
  // run of failures; a grace window that ended with the AP still drifted (DEGRADED, or STOPPED
  // when the snapshot says the interface is gone) is exactly one failed attempt, counted once.
  if(!mibotap::apHasDrift(decision.drift)) mibotap::apGuardHealthy(apRebuildGuard);
  else if((decision.state==mibotap::ApState::Degraded || decision.state==mibotap::ApState::Stopped) &&
          mibotap::apGuardGraceExpired(apRebuildGuard)) {
    apLatchUnrecoverable(mibotap::ApFailReason::REBUILD_EXHAUSTED,apRebuildGuard.consecutiveFails);
    return;   // the latch replaces this tick's rebuild: nothing more may tear the AP down
  }
  bool ok=true;   // nothing attempted is not a failure; a failed action sets it to 0
  switch(decision.action) {
    case mibotap::ApAction::FixTxPower: ok=apFixTxPower();break;
    case mibotap::ApAction::FixNetif: ok=apFixNetif();break;
    case mibotap::ApAction::Rebuild:
      ok=apForceRebuild();
      if(mibotap::apGuardIssued(apRebuildGuard,ok))
        apLatchUnrecoverable(mibotap::ApFailReason::REBUILD_EXHAUSTED,apRebuildGuard.consecutiveFails);
      break;
    case mibotap::ApAction::None: break;
  }
  // One line per action, plus one when a rebuild starts waiting for the attached client to leave.
  // A plain "no drift" tick prints nothing: the [AP] heartbeat already carries the healthy state.
  if(decision.action!=mibotap::ApAction::None || (decision.pendingRebuild && !apHealPendingShown)) {
    char line[128];
    if(mibotap::formatHealLine(line,sizeof line,now,decision,ok)) Serial.println(line);
    else Serial.println("[APHEAL] line overflow");
  }
  apHealPendingShown=decision.pendingRebuild;
}
#endif  // !MIBOT_WIFI_DUAL_ONLINE
#if MIBOT_WIFI_DUAL_ONLINE
// ---- Stage 1: the AP and the uplink as two independent state machines -----------------------------
// The single profile scalar is gone as a control input. apState follows the softAP, staState follows
// the uplink, and neither machine may end the other: an uplink loss never reaches the phone's AP
// session, and a phone joining the AP never pauses a connected uplink. Profile 1 (phone hotspot) is
// deliberately not part of the rotation any more - the phone reaches the car over the AP, and using
// it as the uplink would take the STA away from the network the diagnostics and OTA path use.
enum : uint8_t {AP_DEFERRED=0,AP_UP=1,AP_OFF=2};
enum : uint8_t {STA_LEARNING=0,STA_CONNECTING=1,STA_CONNECTED=2,STA_BACKOFF=3,STA_PAUSED_FOR_AP=4};
static std::atomic<uint8_t> apState{AP_DEFERRED},staState{STA_LEARNING};
// 8-10 s of association/DHCP is what the STA needs to settle on the uplink channel. The AP is only
// raised after that (or after the window expires), so it is born on the channel the STA already
// uses instead of forcing a channel switch on clients that are already attached.
static constexpr uint32_t kDualStaLearnMs=9000;
// Pause/resume of a failing uplink is debounced in both directions: a phone that merely associates
// or disassociates must not flap the uplink, and a hunting STA must not starve the softAP.
static constexpr uint32_t kDualApClientDebounceMs=4000;
static constexpr uint32_t kDualApEmptyDebounceMs=4000;
// Retry cadence for a softAP that failed to start (no AP password) or a profile that names our own
// AP: both are persistent conditions, so the retry only exists to pick up a fixed configuration.
static constexpr uint32_t kDualApRetryMs=60000;
static uint32_t staStartedAt=0,apRetryAt=0,backoffAt=0;
static uint32_t apClientAt=0,apEmptyAt=0;
static bool apClientTracked=false,apEmptyTracked=false;
static void dualStartAp(uint32_t now) {
  // Add the AP interface only once the uplink channel is known: raising the softAP first is what
  // forces a channel switch (CSA) on every client already associated to it.
  // AP batch 4: validate before touching the radio; a config IDF rejects is latched, not retried.
  if(!isApConfigValid(netSsid[2],netPassword[2])) {
    apLatchUnrecoverable(mibotap::ApFailReason::BAD_CONFIG,0);
    apState=AP_OFF;apRetryAt=now+kDualApRetryMs;return;
  }
  if(!(WiFi.getMode()&WIFI_MODE_AP)) WiFi.mode(WIFI_AP_STA);
  const bool started=netPassword[2].length()>=8 && WiFi.softAP(netSsid[2].c_str(),netPassword[2].c_str());
  apStarted=started;
  logEvent(started?"AP_ON":"AP_FAIL",started?2:0);
  if(started) {
    apState=AP_UP;apIpNetOrder=inet_addr(WiFi.softAPIP().toString().c_str());
    Serial.print("AP SSID ");Serial.println(netSsid[2]);Serial.print("AP IP ");Serial.println(WiFi.softAPIP());
  } else {apState=AP_OFF;apRetryAt=now+kDualApRetryMs;}
}
// No closeRemote() here: an uplink re-association is not a control loss for the AP side.
static void dualBeginSta(int profile) {
  WiFi.disconnect();   // STA only; the softAP and its clients are untouched
  attempt=profile;profileAt=millis();networkProfile=-1;
  // STA cannot associate with this device's own AP; retrying such a profile forever is what
  // pinned the console at CONNECTING instead of reporting the rescue AP it is actually serving.
  if(netSsid[profile]==netSsid[2]) {logEvent("PROFILE_SELF_AP",1);networkProfile=isApRunning()?2:-1;staState=STA_BACKOFF;backoffAt=millis()+kDualApRetryMs;return;}
  WiFi.begin(netSsid[profile].c_str(),netPassword[profile].c_str());logEvent(profile?"PHONE_TRY":"PC_TRY");
  staState=STA_CONNECTING;
}
#else
static uint32_t stableAt=0,nextProbe=0;
static bool retryLostProfile=false;
// ---- AP batch 3: one quiet clock and one gate for every hunt site in this lane --------------------
// The AP-empty clock used to be a function-local static that only the "a client is attached" branch
// refreshed, so it held the instant of the last station and the hunt was free to start the moment
// that station left. It is file scope now: a station on the AP clears it (0 = no quiet window yet),
// the first pass that sees the AP empty starts it, and every hunt below asks the same gate.
//
// The dual-online lane's apState has no counterpart here - this lane creates the rescue AP once in
// setup() and repairs it in place - so the AP-running term is the driver-verified isApRunning()
// from batch 2, the same condition that guards the AP re-raise, never the boot-time latch.
static uint32_t apEmptyAt=0;
static mibotap::PendingSwitch pendingSwitchToPc;
static void beginProfile(int profile) {
  closeRemote();xSemaphoreTake(mutex,portMAX_DELAY);controller.releaseWifi();xSemaphoreGive(mutex);
  retryLostProfile=false;WiFi.disconnect();attempt=profile;profileAt=millis();networkProfile=-1;
  // STA cannot associate with this device's own AP; retrying such a profile forever is what
  // pinned the console at CONNECTING instead of reporting the rescue AP it is actually serving.
  if(netSsid[profile]==netSsid[2]) {logEvent("PROFILE_SELF_AP",1);networkProfile=isApRunning()?2:-1;return;}
  WiFi.begin(netSsid[profile].c_str(),netPassword[profile].c_str());logEvent(profile?"PHONE_TRY":"PC_TRY");
  // 2026-12-01 (esp-hang-diag2): each attempt takes the radio off the AP channel, so the serial
  // capture has to show its cadence next to the [AP] status lines. Twelve lines cover a long run.
  {static uint8_t hunts=0;
   if(hunts<12){++hunts;
     Serial.print("[HUNT] t=");Serial.print(millis()/1000);Serial.print("s profile=");
     Serial.print(profile);Serial.print(" ssid=");Serial.print(netSsid[profile]);
     Serial.print(" apSta=");Serial.println(WiFi.softAPgetStationNum());}}
}
// Every input the gate needs, read once per question: the driver answers whether the AP is really
// running and how many stations it carries, and the loop owns how long it has been empty.
static mibotap::HuntGateInputs huntGateInputs(uint32_t now) {
  mibotap::HuntGateInputs in;
  in.nowMs=now;
  in.otaActive=otaActive;
  in.apRunning=isApRunning();
  in.apStations=WiFi.softAPgetStationNum();
  in.apEmptyAtMs=apEmptyAt;
  in.apUnrecoverable=apUnrecoverable;   // the ladder gave up: the hunt is the only path back
  in.bleConnections=bleConnections.load();
  in.bleDisconnectedAtMs=bleDisconnectedAtMs.load(std::memory_order_relaxed);
  return in;
}
static bool canRunStaHunt(uint32_t now) {return mibotap::canRunStaHunt(huntGateInputs(now));}
// Consume a deferred PC switch at most once per loop pass. Returns true when it changed profiles so
// the caller can drop the `online` snapshot it took before the switch. Expiry is checked first: a
// discovery older than kPendingSwitchMs is dropped, never acted on, however good the gate looks now.
static bool servicePendingSwitchToPc(uint32_t now) {
  if(!pendingSwitchToPc.armed) return false;
  const mibotap::SwitchStep step=mibotap::pendingSwitchStep(pendingSwitchToPc,huntGateInputs(now));
  if(step==mibotap::SwitchStep::Expired) {
    pendingSwitchToPc=mibotap::PendingSwitch{};
    logEvent("PC_SWITCH_EXPIRED",1);
    return false;
  }
  if(step!=mibotap::SwitchStep::SwitchNow) return false;
  pendingSwitchToPc=mibotap::PendingSwitch{};
  logEvent("PC_SWITCH_DEFERRED_NOW",2);
  beginProfile(0);
  return true;
}
#endif
// ---- /api/lidar/map/info + /api/lidar/map/config: the measured mount over Wi-Fi -----------------
// F4 (2026-12-01 night): /api/lidar/map answered MAP_UNAVAILABLE while lidar coverage was 98% and
// explore goals worked, because the gate needs espLaserMount.valid() and the only writer was USB U1
// LMAPCFG (which no Wi-Fi-only client sends), with the RAM value cleared on start/stop/origin
// change. The read route exposes every gate input; the write route uses the same
// fm1828LocalMapSetMount() that LMAPCFG calls (one rule set, last write wins, NVS persisted).
// Read policy is the same as /api/lidar/map (no Bearer); every write route in this firmware takes
// the admin Bearer. Neither route starts the laser, arms motion, or clears a STOP latch.
static esp_err_t apiLidarMapInfo(httpd_req_t* req) {
  char out[512];
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(!fm1828MapDiagnosticsJson(out,sizeof out,encoderBoot,millis())) {
    httpd_resp_set_status(req,"500 Internal Server Error");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"MAP_INFO_OVERFLOW\"}");
  }
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
static esp_err_t apiLidarMapConfig(httpd_req_t* req) {
  if(!adminAuthorized(req)) return httpd_resp_send_err(req,HTTPD_401_UNAUTHORIZED,"AUTH");
  char out[512];
  httpd_resp_set_type(req,"application/json");
  httpd_resp_set_hdr(req,"Cache-Control","no-store");
  if(req->content_len==0)
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"MOUNT_BODY_REQUIRED\"}");
  if(req->content_len>fm1828mount::kMaxBodyBytes) {
    httpd_resp_set_status(req,"413 Payload Too Large");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"MOUNT_BODY_TOO_LARGE\"}");
  }
  char body[fm1828mount::kMaxBodyBytes+1]{};
  size_t got=0;
  while(got<req->content_len) {
    const int n=httpd_req_recv(req,body+got,req->content_len-got);
    if(n<=0)
      return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"MOUNT_BODY_READ_FAILED\"}");
    got+=size_t(n);
  }
  body[got]=0;
  fm1828mount::Config config{};
  const char* reason=nullptr;
  bool persisted=false;
  const bool accepted=
      fm1828mount::parseBody(body,got,config,reason) &&
      fm1828LocalMapSetMount(config.forwardMm,config.leftMm,config.yawMilliDeg,
                             config.directionSign,reason,&persisted);
  if(!accepted) {
    snprintf(out,sizeof out,"{\"ok\":false,\"boot\":%lu,\"result\":\"%s\"}",
      (unsigned long)encoderBoot,reason?reason:"INVALID_MEASURED_MOUNT");
    return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
  }
  fm1828mount::Info info{};            // re-read after the write: report what is actually installed
  fm1828LocalMapInfoSnapshot(info,millis());
  char extra[40];
  snprintf(extra,sizeof extra,",\"persisted\":%s",persisted?"true":"false");
  if(!fm1828mount::formatInfo(out,sizeof out,encoderBoot,true,nullptr,info,extra)) {
    httpd_resp_set_status(req,"500 Internal Server Error");
    return httpSendStrOrClose(req,"{\"ok\":false,\"result\":\"MAP_INFO_OVERFLOW\"}");
  }
  return httpSendOrClose(req,out,HTTPD_RESP_USE_STRLEN);
}
static void startWifiRemote() {
  telemetryIo=xSemaphoreCreateMutex();provisioningQueue=xQueueCreate(2,129);
  loadNetworkConfig();logEvent("BOOT");
  recordBootResetCause(encoderBoot); // RTC ring + event log: makes any spontaneous reboot diagnosable.
  WiFi.onEvent([](WiFiEvent_t event,WiFiEventInfo_t){
    apCounters(event);
#if MIBOT_WIFI_DUAL_ONLINE
    // Stage 1: an uplink drop releases only a session that itself arrived over the uplink. The
    // phone's AP-side session keeps its ownership and its 250 ms lease.
    if(event==ARDUINO_EVENT_WIFI_STA_DISCONNECTED) {logEvent("WIFI_LOST",1);closeRemoteOnStaLoss();}
    else if(event==ARDUINO_EVENT_WIFI_STA_GOT_IP) {logEvent("STA_GOT_IP");}
#else
    if(event==ARDUINO_EVENT_WIFI_STA_DISCONNECTED) {closeRemote();logEvent("WIFI_LOST",1);}
    // GOT_IP is the only proof that association AND DHCP completed for this profile.
    else if(event==ARDUINO_EVENT_WIFI_STA_GOT_IP) {logEvent("STA_GOT_IP");}
#endif
  });
#if MIBOT_WIFI_DUAL_ONLINE
  // STA-only during the learning window: in APSTA mode the driver would be broadcasting the default
  // AP configuration until softAP() ran, and that default AP is open. The AP interface is added by
  // dualStartAp() once the uplink channel is known.
  WiFi.mode(WIFI_STA);
#else
  WiFi.mode(WIFI_AP_STA);
#endif
  WiFi.setSleep(false);WiFi.setAutoReconnect(false);
  // Owner ask (2026-11-25): make the AP-side power-save state explicit. setSleep(false) already
  // maps to WIFI_PS_NONE for the STA interface; assert it for both interfaces so the AP never
  // enters modem sleep, and let /api/diag report the effective state.
  esp_wifi_set_ps(WIFI_PS_NONE);
#if !MIBOT_WIFI_DUAL_ONLINE
  // Keep a local rescue path independent of PC/phone hotspots; retain existing NVS profiles.
  // AP batch 4: a config IDF cannot accept is not retried by softAP(); it is the terminal
  // bad_config latch instead, because every later rebuild would fail the same way.
  const bool apCfgOk=isApConfigValid(netSsid[2],netPassword[2]);
  if(!apCfgOk) apLatchUnrecoverable(mibotap::ApFailReason::BAD_CONFIG,0);
  const bool apStartedNow=apCfgOk && netPassword[2].length()>=8 && WiFi.softAP(netSsid[2].c_str(),netPassword[2].c_str());
  apStarted=apStartedNow;
  logEvent(apStartedNow?"AP_ON":"AP_FAIL",apStartedNow?2:0);
  // AP batch 2: the self-heal machine starts its 5 s "STARTING" window here, next to the only call
  // that can create the AP, so a setup that takes longer than 5 s is counted, not hidden.
  mibotap::apEnterState(apHeal,mibotap::ApState::Starting,millis());
  // 2026-12-01 (esp-hang-diag2): this line used to print the SSID and 192.168.4.1 whether softAP()
  // succeeded or not, so a capture that showed it proved nothing about the AP being on the air.
  // Print the real result, and the password length that gates it (length only, never the value).
  Serial.print("AP SSID ");Serial.print(netSsid[2]);
  Serial.print(" started=");Serial.print(apStartedNow?1:0);
  Serial.print(" passLen=");Serial.print(netPassword[2].length());
  Serial.print(" IP ");Serial.println(WiFi.softAPIP());
#endif
  httpd_config_t cfg=HTTPD_DEFAULT_CONFIG();cfg.open_fn=remoteOpened;cfg.close_fn=remoteClosed;cfg.max_uri_handlers=36;
// B2 (2026-12-05): 7 sockets were exhausted by App polling (lidar + odom + status + telemetry)
// during exploration; /api/diag showed 5/5 open, peak 7 and 35 send failures, and every reply
// slowed from ~130 ms to ~3.4 s. Heap was 8.2 MB free at the time, so the ceiling was the
// configuration, not memory.
// R9 (#549): raising it to 12 fixed the visible symptom but over-committed lwIP. esp_http_server.h
// reserves 3 sockets per server for its own working set, so this :80 and OTA :8080 together hold 6
// of CONFIG_LWIP_MAX_SOCKETS=16 and only 10 remain for clients. Asking for 12 meant lwIP ran dry
// while httpd's session table still had 2 free slots, so lru_purge_enable could never fire and the
// half-open sessions of a restarted App stayed parked forever: open=10/peak=10 with zero live TCP
// peers on either end, and every request answered 52/56. 8 + 2 (OTA) = 10 stays inside the budget.
cfg.max_open_sockets=8;
// Nested float status formatting and frame buffers exceed the default task stack.
cfg.lru_purge_enable=true;cfg.stack_size=16384;cfg.send_wait_timeout=1;cfg.recv_wait_timeout=1;
// R9 (#549): a phone that loses Wi-Fi never sends FIN, so its session stayed in the table until a
// reconnect reused the slot. Keep-alive lets the stack reap it in ~10 + 5*3 s instead of never.
cfg.keep_alive_enable=true;cfg.keep_alive_idle=10;cfg.keep_alive_interval=5;cfg.keep_alive_count=3;
  const bool webOk=httpd_start(&web,&cfg)==ESP_OK;
  if(webOk) {
    httpServerHandle=web;
    diagSetServer(web); // /api/diag: httpd's own client list, never a socket probe here
    initNavHttp();
    registerNavRoutes(web);
    struct Route {const char* path;httpd_method_t method;esp_err_t(*handler)(httpd_req_t*);bool ws;};
    Route routes[]={{"/",HTTP_GET,remotePage,false},{"/session",HTTP_GET,remoteTicket,false},{"/ws",HTTP_GET,remoteSocket,true},{"/api/status",HTTP_GET,apiStatus,false},{"/api/crash",HTTP_GET,apiCrashSummary,false},{"/api/ble-notify",HTTP_GET,apiBleNotify,false},{"/api/odom",HTTP_GET,apiOdometry,false},{"/api/trajectory",HTTP_GET,apiTrajectory,false},{"/api/odom/reset",HTTP_POST,apiOdometryReset,false},{"/api/power",HTTP_GET,apiPower,false},{"/api/sensors",HTTP_GET,apiSensors,false},{"/api/imu",HTTP_GET,apiImu,false},{"/api/imu/cal",HTTP_POST,apiImuCal,false},{"/api/lidar",HTTP_GET,apiLidar,false},{"/api/lidar/start",HTTP_POST,apiLidarStart,false},{"/api/lidar/map",HTTP_GET,apiLidarMap,false},{"/api/lidar/map/info",HTTP_GET,apiLidarMapInfo,false},{"/api/lidar/map/config",HTTP_POST,apiLidarMapConfig,false},{"/api/diag",HTTP_GET,apiDiag,false},{"/telemetry",HTTP_GET,telemetrySocket,true},{"/api/network",HTTP_POST,provisionNetwork,false},{"/api/goal",HTTP_GET,apiGoal,false},{"/api/motion",HTTP_POST,apiMotion,false},{"/api/stop",HTTP_POST,apiStopPost,false},{"/api/estop",HTTP_POST,apiEstopPost,false},{"/api/clearstop",HTTP_POST,apiClearStopPost,false},{"/api/wheel/clear-fault",HTTP_POST,apiClearWheelFaultPost,false}};
    for(auto& r:routes){httpd_uri_t uri{};uri.uri=r.path;uri.method=r.method;uri.handler=r.handler;uri.is_websocket=r.ws;uri.handle_ws_control_frames=r.ws;if(httpd_register_uri_handler(web,&uri)!=ESP_OK)logEvent("HTTP_ROUTE_FAIL",0);}
  } else logEvent("HTTP_FAIL",0);
  bootTrace(webOk?"httpd up":"httpd FAIL");
  startOtaServer();
  bootTrace(otaWeb?"ota-server up":"ota-server FAIL");
  if(xTaskCreate(telemetryTask,"telemetry",16384,nullptr,1,nullptr)!=pdPASS)logEvent("TELEMETRY_FAIL",0);
  bootTrace("telemetry task up");
#if MIBOT_WIFI_DUAL_ONLINE
  // The 8-10 s learning window starts with the association attempt, not with the radio.
  staStartedAt=millis();logEvent("DUAL_STA_FIRST");
  dualBeginSta(0);
#else
  staHuntPending=true;bootTrace("sta hunt deferred to loop");
#endif
}
static void serviceWifiRemote() {
  // Bounded liveness trace: four lines in the first 20 s. This is the only way a serial capture can
  // tell a running loop from a stalled boot, which the previous build could not show at all.
  {
    static uint32_t beatAt=0;static uint8_t beats=0;
    if(beats<4 && uint32_t(millis()-beatAt)>=5000u) {
      beatAt=millis();++beats;
      Serial.print("[BOOT] loop up=");Serial.print(millis()/1000);Serial.print("s intHeap=");
      Serial.println((unsigned long)heap_caps_get_free_size(MALLOC_CAP_INTERNAL));
    }
  }
  // AP batch 1 (2026-12-01): the [AP] line is no longer truncated after 18 samples. It is printed
  // every 10 s for the first 180 s (boot and first-client window) and every 60 s afterwards, plus
  // immediately whenever a key field changes (>=1 s apart). AP_STOP / STADISCONNECTED /
  // STAIPASSIGNED arrive as their own [APEV] lines, four per pass at most. The fields are the
  // driver's real state (mode/channel/tx power/power save/netif/DHCP/largest block), so "AP up but
  // never on the air" and "AP never created" no longer look the same in a capture.
  serviceApEvents();
  serviceApHeartbeat();
  // AP batch 4: consume the AP_START evidence the callback recorded. The reset happens on the loop
  // side, where the driver can confirm the interface is really up, and before the self-heal tick.
  apServiceStartReset();
#if MIBOT_WIFI_DUAL_ONLINE
  const uint32_t now=millis();
  const bool online=WiFi.status()==WL_CONNECTED;
  if(!otaActive && networkChanged.exchange(false)){
    // New credentials rebuild both sides, but nothing is released: the AP is restarted with the new
    // credentials and a station using the old ones re-associates by itself.
    if(isApRunning()){WiFi.softAPdisconnect(false);apStarted=false;apIpNetOrder=0;apState=AP_DEFERRED;}
    dualBeginSta(0);
  }
  const bool apHasClient=WiFi.softAPgetStationNum()>0;
  if(apHasClient){apEmptyTracked=false;if(!apClientTracked){apClientTracked=true;apClientAt=now;}}
  else {apClientTracked=false;if(!apEmptyTracked){apEmptyTracked=true;apEmptyAt=now;}}
  // AP side: raised once the uplink has learned its channel, or after the learning window expired.
  if(!isApRunning() && !otaActive){
    const bool learned=online || uint32_t(now-staStartedAt)>=kDualStaLearnMs;
    if(apState==AP_DEFERRED && learned) dualStartAp(now);
    else if(apState==AP_OFF && int32_t(now-apRetryAt)>=0) dualStartAp(now);
  }
  // STA side.
  if(online) {
    if(!hadWifi.exchange(true)){staState=STA_CONNECTED;staIpNetOrder=inet_addr(WiFi.localIP().toString().c_str());
      networkProfile=attempt;profileAt=now;attemptBackoff=0;
      logEvent(attempt?"PHONE_CONNECTED":"PC_CONNECTED");Serial.print("WIFI IP ");Serial.println(WiFi.localIP());
      MDNS.end();if(MDNS.begin("mibot9")){MDNS.addService("mibot","tcp",80);MDNS.addServiceTxt("mibot","tcp","protocol","ESP-COMM/1.1");}}
    // No background scan at all. Profile 1 left the rotation, so there is no second uplink to promote,
    // and this also makes the stage-1 rule "no scan while the AP has clients" unconditional rather
    // than a check that could be forgotten at the next scan call site.
  } else {
    if(hadWifi.exchange(false)){staState=STA_BACKOFF;backoffAt=now+3000;profileAt=now;staIpNetOrder=0;
      logEvent("STA_LOST_RETRY",1);}   // the session release itself happens in the disconnect event
    if(staState==STA_BACKOFF && !otaActive && int32_t(now-backoffAt)>=0) dualBeginSta(0);
    if(staState==STA_CONNECTING && !otaActive && uint32_t(now-profileAt)>=profileWindowMs()){
      if(attemptBackoff<3)++attemptBackoff;
      WiFi.disconnect(false);staState=STA_BACKOFF;backoffAt=now+3000;profileAt=now;
      logEvent("STA_WINDOW_EXPIRED",1);
    }
    // Debounced AP protection (2026-11-25 starvation, owner ask). Only an uplink that has already
    // burned a full window may be paused, and only while the AP actually carries a client, so a
    // healthy dual link is never paused just because the phone joined. wifioff=false keeps the
    // softAP and its DHCP/HTTP sessions intact.
    if(staState==STA_CONNECTING && attemptBackoff && apHasClient && apClientTracked &&
       uint32_t(now-apClientAt)>=kDualApClientDebounceMs){
      WiFi.disconnect(false);staState=STA_PAUSED_FOR_AP;profileAt=now;logEvent("STA_PAUSE_AP",1);
    }
    if(staState==STA_PAUSED_FOR_AP){
      profileAt=now;                       // the connect window cannot mature while paused
      if(!apHasClient && apEmptyTracked && uint32_t(now-apEmptyAt)>=kDualApEmptyDebounceMs && !otaActive){
        logEvent("STA_RESUME",2);dualBeginSta(0);
      }
    }
  }
  if(!online)networkProfile=isApRunning()?2:-1;
  serviceLed();
#else
  uint32_t now=millis();bool online=WiFi.status()==WL_CONNECTED;
  if(!otaActive && networkChanged.exchange(false)){
    // AP batch 4: never tear the working AP down for a config the driver will reject. Validation
    // runs before softAPdisconnect(), and an invalid config latches instead of retrying.
    if(!isApConfigValid(netSsid[2],netPassword[2])) {
      apLatchUnrecoverable(mibotap::ApFailReason::BAD_CONFIG,0);
    } else {
      WiFi.softAPdisconnect(false);
      const bool started=netPassword[2].length()>=8 && WiFi.softAP(netSsid[2].c_str(),netPassword[2].c_str());
      apStarted=started;
      logEvent(started?"AP_ON":"AP_FAIL",started?2:0);
      mibotap::apEnterState(apHeal,mibotap::ApState::Starting,now);  // new credentials: new 5 s window
    }
    beginProfile(0);online=false;   // owner-explicit: a credential change is not a hunt, no gate
  }
  // AP batch 3 (2026-12-02): one AP-empty clock for the whole lane, refreshed before every consumer.
  // A station on the AP invalidates the quiet window (0); the first pass that finds the AP empty
  // starts it. The station count is read once so the gate, the pause/resume block below and the
  // pending switch cannot disagree about this pass.
  const int apStations=WiFi.softAPgetStationNum();
  if(apStations>0) apEmptyAt=0;
  else if(!apEmptyAt) apEmptyAt=now;
  // A deferred PC switch is consumed here, before the profile decisions below, and at most once per
  // pass. It switched profiles: the `online` snapshot taken above is stale, so drop it.
  if(servicePendingSwitchToPc(now)) online=false;
  if(online) {
    if(!hadWifi.exchange(true)){networkProfile=attempt;stableAt=now;profileAt=now;nextProbe=now+60000;
      attemptBackoff=0;retryLostProfile=false;
      logEvent(attempt?"PHONE_CONNECTED":"PC_CONNECTED");Serial.print("WIFI IP ");Serial.println(WiFi.localIP());
      MDNS.end();if(MDNS.begin("mibot9")){MDNS.addService("mibot","tcp",80);MDNS.addServiceTxt("mibot","tcp","protocol","ESP-COMM/1.1");}}
    // AP batch 3 (2026-12-02): this background scan is a hunt too - it takes the radio off the AP
    // channel for the whole sweep. It asks the same gate as every other attempt, only runs when no
    // scan is still running, and gives the radio 60 ms per channel instead of the 300 ms default so
    // a sweep no longer holds the AP channel for seconds. nextProbe moves only when a scan was
    // actually issued: a refused pass costs one pass, not the next 60 s.
    // Never pull the radio off-channel for a 5 s background PC scan while a live Wi-Fi control
    // socket is attached (`remoteFd >= 0`): that scan froze the active phone-hotspot control link
    // for >5 s every 60 s and triggered false WIFI->BLE failovers. When idle, probe every 5 min.
    if(attempt==1 && remoteFd.load()<0 && int32_t(now-nextProbe)>=0) {
      if(canRunStaHunt(now) && mibotap::scanMayIssue(WiFi.scanComplete())) {
        nextProbe=now+300000;WiFi.scanNetworks(true,false,false,60);
      }
    }
  } else {
    if(hadWifi.exchange(false)){retryLostProfile=true;profileAt=now;}
    // The AP-empty timing is owned above the whole lane now, before every consumer. The deferred boot
    // hunt used to check only softAPgetStationNum()==0, so the first full-channel STA scan started in
    // the same second the softAP was created, before the AP had one quiet window to beacon in.
    static bool staPausedForAp=false;
    // Consume the deferred boot hunt here and nowhere else: reaching this line is the first proof
    // that a loop() pass completed, and this is also the first point where the AP can be protected
    // from the scan. AP batch 3 routes it through the one gate, which carries !otaActive, the
    // driver-verified AP state, an empty AP and the full 5 s quiet window; while the gate is shut
    // the hunt simply stays pending.
    if(staHuntPending && canRunStaHunt(now)) {
      staHuntPending=false;profileAt=now;retryLostProfile=false;
      bootTrace("loop pass done, ap quiet, sta hunt armed");
      beginProfile(0);
      // beginProfile() updates profileAt = millis(), which can be later than `now` captured at
      // loop entry; refresh `now` so the profileWindowMs() check below never unsigned-underflows
      // and immediately fires profile 1 on top of profile 0 (`wifi:sta is connecting`).
      now=millis();
    }
    // AP batch 2 (2026-12-02): the esp-hang-diag2 60 s re-assert that stood here is gone. It was
    // guarded by the boot-time latch, only re-called softAP() (a no-op whenever the driver config
    // already matched) and never touched the TX power, the netif or the check for a station. Its
    // replacement runs every 2 s, compares the driver's snapshot against an explicit expectation
    // and repairs in place, defers while a client is attached, and escalates a rebuild on a
    // 3/6/15/60 s ladder. See apEnsureHealthy() above and ApLifecycleLogic.h.
    apEnsureHealthy(now);
#if MIBOT_AP_REBUILD_PROBE_AT_S > 0
    // Diagnostic switch, never part of the default build. softAP() alone cannot restart an AP whose
    // config already matches, so it cannot answer "is the interface wedged or is the config wrong".
    // softAPdisconnect() clears the AP config, which forces the following softAP() to call
    // esp_wifi_set_config() and therefore re-create the AP. Two dumps bracket the attempt, so a
    // capture shows whether the driver config changed at all.
    static bool apRebuildProbeDone=false;
    if(!apRebuildProbeDone && !otaActive && WiFi.softAPgetStationNum()==0 &&
       millis()>=uint32_t(MIBOT_AP_REBUILD_PROBE_AT_S)*1000u) {
      apRebuildProbeDone=true;
      Serial.println("[AP] rebuild probe: softAPdisconnect(false)+softAP()");
      apConfigTrace();
      const bool cleared=WiFi.softAPdisconnect(false);
      const bool restarted=netPassword[2].length()>=8 && WiFi.softAP(netSsid[2].c_str(),netPassword[2].c_str());
      apStarted=restarted;
      logEvent(restarted?"AP_REBUILD_PROBE_OK":"AP_REBUILD_PROBE_FAIL",restarted?2:1);
      Serial.print("[AP] rebuild probe cleared=");Serial.print(cleared?1:0);
      Serial.print(" started=");Serial.println(restarted?1:0);
      apConfigTrace();
    }
#endif
    // Rescue-AP stability (owner ask 2026-11-25, low-risk hardening of item 3). A station that keeps
    // hunting for a stored PC/phone hotspot scans and re-associates forever, and on ESP32 that starves
    // the softAP: clients associate, DHCP and HTTP never answer, then they are dropped. Observed
    // 2026-11-25 20:27-20:39 at 99% signal. While a client is on the AP, pause the STA driver state
    // machine too (wifioff=false keeps SoftAP intact); resume hunting once the AP is empty.
    // Stated as the batch-3 rule: a client on the AP is the pause, an empty AP that stays empty for
    // the full quiet window is the permission to resume (the gate), because the pause can only fire
    // once softAPgetStationNum() already reports a client, which a starving scan prevents.
    if(apStations>0){
      apEmptyAt=0;               // a client on the AP: the quiet window is invalid, not "starts now"
      if(!staPausedForAp){WiFi.disconnect(false);staPausedForAp=true;}
      profileAt=now;             // timers never mature while the AP has a client
      networkProfile=isApRunning()?2:-1;
    }
    else if(staPausedForAp){
      // AP batch 3: the resume is a hunt (full-channel scan, association) and waits for the gate.
      // The pause flag is cleared only when the resume really happens, so a refused pass leaves the
      // lane paused instead of pretending it resumed; with the flag still set, profileAt is left
      // alone and the connect window cannot mature meanwhile.
      if(canRunStaHunt(now)){
        staPausedForAp=false;
        beginProfile(0);if(isApRunning())networkProfile=2;
      }
    }
    else if(retryLostProfile && int32_t(now-profileAt)>=3000 && canRunStaHunt(now)){beginProfile(attempt);}
    else if(!retryLostProfile && int32_t(now-profileAt)>=int32_t(profileWindowMs())){
      if(attempt==0){if(canRunStaHunt(now))beginProfile(1);}
      else {
        // The AP re-raise below is the repair that makes the gate true again, so it is deliberately
        // outside the gate: gating it would leave a stopped AP stopped for ever.
        // AP batch 4: except after the ladder gave up. An unrecoverable AP is not re-raised by this
        // path either, or the latch would be a label without a consequence; the hunt below still
        // runs (the gate opens on the latch).
        if(!apUnrecoverable && !isApRunning()){closeRemote();xSemaphoreTake(mutex,portMAX_DELAY);controller.releaseWifi();xSemaphoreGive(mutex);
          const bool started=netPassword[2].length()>=8 && WiFi.softAP(netSsid[2].c_str(),netPassword[2].c_str());
          apStarted=started;logEvent(started?"AP_ON":"AP_FAIL",started?2:0);
          mibotap::apEnterState(apHeal,mibotap::ApState::Starting,now);}
        networkProfile=isApRunning()?2:-1;
        // AP batch 3: nextProbe and attemptBackoff are only advanced by an attempt that really
        // happens; a refused pass must not shorten the backoff or silence the next probe.
        if(int32_t(now-nextProbe)>=0 && canRunStaHunt(now)){nextProbe=now+60000;if(attemptBackoff<3)++attemptBackoff;
          // Retry order must not erase the AP state: beginProfile() resets it to CONNECTING.
          beginProfile(0);if(isApRunning())networkProfile=2;} }
    }
  }
  int found=WiFi.scanComplete();if(found>=0){
    bool pc=false;for(int i=0;i<found;++i)if(WiFi.SSID(i)==netSsid[0])pc=true;
    // AP batch 3: free the results first. A result set that was left in place is what kept the next
    // scan from being issued at all, and the decision below does not need the list any more.
    WiFi.scanDelete();
    if(pc && attempt==1 && online && !otaActive){
      // A PC on the air is a profile-change request, not an action. The gate that protects the AP
      // from the scan decides when it happens; a refused one is remembered for kPendingSwitchMs and
      // consumed at the top of the loop, never thrown away.
      if(canRunStaHunt(now)){logEvent("PC_FOUND_SWITCH",2);beginProfile(0);}
      else {mibotap::armPendingSwitch(pendingSwitchToPc,now);logEvent("PC_SWITCH_DEFERRED",1);}
    }
  }
  serviceLed();
#endif
}
