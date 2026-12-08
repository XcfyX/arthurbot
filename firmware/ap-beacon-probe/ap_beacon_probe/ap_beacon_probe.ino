// ap_beacon_probe — bare-AP beacon probe for esp-hang-diag3 (2026-12-01)
//
// Purpose: answer one question the product firmware cannot answer from inside its own
// state machine: "does this board's softAP actually put beacons on the air?"
//
// It is a standalone sketch. It does not include, link or modify anything from
// firmware/motor-bench/motor_bench, it needs no secrets, and it never writes NVS.
//
// Same FQBN as the product build (scripts/build-firmware.ps1):
//   arduino-cli compile --fqbn "esp32:esp32:esp32s3:CDCOnBoot=default,FlashSize=16M,PSRAM=opi,PartitionScheme=default" \
//       firmware/ap-beacon-probe/ap_beacon_probe
//
// Three phases, each one variable at a time:
//   A (t=0..30s)  radio is APSTA, power save off, exactly like WifiRemote.h:312-318, but
//                 softAP() is NOT called. The AP therefore runs on whatever config the WiFi
//                 driver restored from NVS at esp_wifi_init(). Arduino's softAP() is a no-op
//                 when the requested config equals the stored one (AP.cpp:250-262 in core
//                 3.3.12), so this phase is the state the product is really in at boot even
//                 though the product does call softAP().
//                 -> scan for the SSID printed in cfg{ssid=...} during this phase.
//   B (t=30s)     softAP("esp-probe","probe123456") is requested. Print whether the driver's
//                 stored config actually changed.
//   C (t=60s)     softAPdisconnect(false) + softAP() = a forced, real re-apply (softAPdisconnect
//                 clears the AP config, so the following set_config cannot be skipped).
//
// Build switches (all default 0, add with -DPROBE_xxx=1):
//   PROBE_STA_HUNT     start a STA connect to a non-existent SSID at t=5s and repeat every 25s
//                      (this is what the product does; it takes the radio off the AP channel).
//   PROBE_BLE          start a NimBLE server + advertising, like startBleRemote().
//   PROBE_HTTPD        start esp_http_server on port 80 with one trivial route.
//   PROBE_FM1828_UART  open Serial1 at 460800 on GPIO12/13 (the laser UART).
//
// Reading the output: every line starts with "[P] ". ev{start=..} counts AP_START events,
// probe= counts AP_PROBEREQRECVED (a scanning phone provokes these: probe>0 with the SSID
// invisible in the same scan means the receive path works and the transmit path does not).
#include <WiFi.h>
#include <esp_wifi.h>
#include <esp_system.h>

#ifndef PROBE_STA_HUNT
#define PROBE_STA_HUNT 0
#endif
#ifndef PROBE_BLE
#define PROBE_BLE 0
#endif
#ifndef PROBE_HTTPD
#define PROBE_HTTPD 0
#endif
#ifndef PROBE_FM1828_UART
#define PROBE_FM1828_UART 0
#endif

#if PROBE_BLE
#include <BLEDevice.h>
#endif
#if PROBE_HTTPD
#include <esp_http_server.h>
#endif

static volatile uint16_t evStart = 0, evStop = 0, evProbe = 0, evJoin = 0;
static int8_t lastProbeRssi = 0;
static bool haveProbe = false;

static bool sameAp(const wifi_config_t &a, const wifi_config_t &b) {
  return memcmp(a.ap.ssid, b.ap.ssid, 32) == 0 && strncmp((const char *)a.ap.password, (const char *)b.ap.password, 64) == 0 &&
         a.ap.ssid_len == b.ap.ssid_len && a.ap.channel == b.ap.channel && a.ap.authmode == b.ap.authmode &&
         a.ap.ssid_hidden == b.ap.ssid_hidden && a.ap.max_connection == b.ap.max_connection &&
         a.ap.beacon_interval == b.ap.beacon_interval;
}

// One bounded status line: the driver's real AP config, not our own variable.
static void dumpAp(const char *tag) {
  wifi_config_t cfg{};
  const esp_err_t err = esp_wifi_get_config(WIFI_IF_AP, &cfg);
  uint8_t ch = 0;
  wifi_second_chan_t sec = WIFI_SECOND_CHAN_NONE;
  esp_wifi_get_channel(&ch, &sec);
  int8_t txp = 0;
  esp_wifi_get_max_tx_power(&txp);
  wifi_ps_type_t ps = WIFI_PS_NONE;
  esp_wifi_get_ps(&ps);
  wifi_mode_t mode = WIFI_MODE_NULL;
  esp_wifi_get_mode(&mode);
  char ssid[33]{};
  memcpy(ssid, cfg.ap.ssid, 32);
  for (int i = 0; i < 32; ++i)
    if ((unsigned char)ssid[i] < 32 || (unsigned char)ssid[i] > 126) ssid[i] = '.';
  Serial.printf(
      "[P] t=%lus %s err=%d mode=%d ch=%u sec=%d sta=%d ip=%s ps=%d txp=%d.%02ddBm "
      "cfg{ssid='%s' len=%u hidden=%u auth=%d ch=%u bcn=%u maxc=%u csa=%u dtim=%u} "
      "ev{start=%u stop=%u probe=%u join=%u}\n",
      millis() / 1000, tag, (int)err, (int)mode, ch, (int)sec, WiFi.softAPgetStationNum(),
      WiFi.softAPIP().toString().c_str(), (int)ps, (int)(txp / 4), (int)((txp % 4) * 25),
      ssid, cfg.ap.ssid_len, cfg.ap.ssid_hidden, (int)cfg.ap.authmode, cfg.ap.channel,
      cfg.ap.beacon_interval, cfg.ap.max_connection, cfg.ap.csa_count, cfg.ap.dtim_period,
      evStart, evStop, evProbe, evJoin);
}

#if PROBE_HTTPD
static esp_err_t probeRoot(httpd_req_t *req) {
  return httpd_resp_send(req, "probe", HTTPD_RESP_USE_STRLEN);
}
#endif

void setup() {
  Serial.begin(115200);
  Serial.printf("\n[P] ap_beacon_probe reset=%d hunt=%d ble=%d httpd=%d fm=%d\n",
                (int)esp_reset_reason(), PROBE_STA_HUNT, PROBE_BLE, PROBE_HTTPD, PROBE_FM1828_UART);
  Serial.printf("[P] mac=%s heap=%lu\n", WiFi.macAddress().c_str(), (unsigned long)ESP.getFreeHeap());

  WiFi.onEvent([](WiFiEvent_t event, WiFiEventInfo_t info) {
    if (event == ARDUINO_EVENT_WIFI_AP_START) evStart = evStart + 1;
    else if (event == ARDUINO_EVENT_WIFI_AP_STOP) evStop = evStop + 1;
    else if (event == ARDUINO_EVENT_WIFI_AP_STACONNECTED) evJoin = evJoin + 1;
    else if (event == ARDUINO_EVENT_WIFI_AP_PROBEREQRECVED) {
      evProbe = evProbe + 1;
      lastProbeRssi = info.wifi_ap_probereqrecved.rssi;
      haveProbe = true;
    }
  });

  // Same radio setup as WifiRemote.h:312-318 (legacy, MIBOT_WIFI_DUAL_ONLINE=0).
  WiFi.mode(WIFI_AP_STA);
  WiFi.setSleep(false);
  WiFi.setAutoReconnect(false);
  esp_wifi_set_ps(WIFI_PS_NONE);

  // Phase A: no softAP() call. Whatever the driver restored from NVS is what is on the air.
  Serial.println("[P] phase A (t=0..30s): APSTA radio, NO softAP() call, NVS-restored AP config");
  dumpAp("phaseA");

  if (PROBE_FM1828_UART) {
    Serial1.begin(460800, SERIAL_8N1, 12, 13);
    Serial.println("[P] fm1828 uart open 460800 rx=12 tx=13");
  }
#if PROBE_HTTPD
  {
    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    cfg.max_uri_handlers = 4;
    httpd_handle_t web = nullptr;
    const bool ok = httpd_start(&web, &cfg) == ESP_OK;
    if (ok) {
      httpd_uri_t uri{};
      uri.uri = "/";
      uri.method = HTTP_GET;
      uri.handler = probeRoot;
      httpd_register_uri_handler(web, &uri);
    }
    Serial.printf("[P] httpd started=%d\n", ok ? 1 : 0);
  }
#endif
#if PROBE_BLE
  {
    BLEDevice::init("MiBot9-ESP-PROBE");
    BLEDevice::setMTU(517);
    BLEServer *server = BLEDevice::createServer();
    BLEService *service = server->createService("d02b0001-91b0-4f11-a1b0-090000000001");
    service->start();
    auto adv = server->getAdvertising();
    adv->addServiceUUID(service->getUUID());
    adv->setScanResponse(true);
    server->startAdvertising();
    Serial.println("[P] ble advertising started");
  }
#endif
}

void loop() {
  static uint32_t lastLine = 0, lastHunt = 0, lines = 0;
  static bool phaseB = false, phaseC = false;
  const uint32_t now = millis();
  const uint32_t t = now / 1000;

#if PROBE_STA_HUNT
  // This is the product's hunt: an association attempt to an SSID that does not exist makes
  // the APSTA radio do a full-channel scan and then fail.
  if (t >= 5 && (lastHunt == 0 || now - lastHunt >= 25000u)) {
    lastHunt = now;
    WiFi.begin("no-such-ssid-probe-xyz", "probe123456");
    Serial.printf("[P] t=%lus STA hunt started (status before=%d)\n", t, (int)WiFi.status());
  }
#endif

  if (now - lastLine >= 5000u && lines < 40) {
    lastLine = now;
    ++lines;
    dumpAp(phaseC ? "C" : (phaseB ? "B" : "A"));
    if (haveProbe) Serial.printf("[P] last probe request rssi=%d\n", (int)lastProbeRssi);
  }

  if (!phaseB && t >= 30) {
    phaseB = true;
    wifi_config_t before{}, after{};
    esp_wifi_get_config(WIFI_IF_AP, &before);
    const bool ok = WiFi.softAP("esp-probe", "probe123456");
    esp_wifi_get_config(WIFI_IF_AP, &after);
    Serial.printf("[P] phase B: softAP(esp-probe) returned %d, driver config changed=%d\n", ok ? 1 : 0,
                  sameAp(before, after) ? 0 : 1);
    dumpAp("phaseB");
  }

  if (!phaseC && t >= 60) {
    phaseC = true;
    wifi_config_t before{}, after{};
    esp_wifi_get_config(WIFI_IF_AP, &before);
    const bool cleared = WiFi.softAPdisconnect(false);
    delay(20);
    const bool ok = WiFi.softAP("esp-probe", "probe123456");
    esp_wifi_get_config(WIFI_IF_AP, &after);
    Serial.printf("[P] phase C: softAPdisconnect(false)=%d then softAP()=%d changed=%d\n",
                  cleared ? 1 : 0, ok ? 1 : 0, sameAp(before, after) ? 0 : 1);
    dumpAp("phaseC");
  }

  if (t >= 90 && lines >= 40) {
    static bool done = false;
    if (!done) {
      done = true;
      Serial.printf("[P] summary ev{start=%u stop=%u probe=%u join=%u} heap=%lu\n", evStart, evStop,
                    evProbe, evJoin, (unsigned long)ESP.getFreeHeap());
    }
  }
  delay(20);
}
