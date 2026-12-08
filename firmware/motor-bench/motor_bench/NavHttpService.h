#pragma once
// Device side of NAV-HTTP/1 (docs/contracts/system-contract.md §16).
//
// The rules live in NavHttp.h, which is also compiled by the host test. This file only moves
// bytes: it registers the routes, pre-allocates PSRAM buffers before any request is read, decodes
// gzip with the chip's ROM miniz (tinfl is exported by esp32s3.rom.ld) and writes responses.
//
// Routes are registered only when MIBOT_NAV_HTTP_ENABLED=1. With the default 0 the paths stay
// unregistered, so the HTTP server answers 404 exactly as it did before this feature: a console
// pointed at an unmodified device must not receive a fabricated map or state.
//
// Memory (PSRAM=opi): 1 MiB map container + 1 MiB upload staging + 1 MiB inflate output + one
// tinfl decompressor (~11 KB), all allocated once in initNavHttp() before any request is accepted.
// Nothing is allocated per request, so a large upload cannot fragment the heap or fail halfway
// through after the body was already consumed; a missing buffer is a 507 before a byte is read.
//
// Timing: the CPU-heavy work (JSON parse, byte validation, CRC32, inflate) runs on a dedicated
// task pinned to core 0 at priority 1, the same priority as the 200 Hz sensor task and below the
// motor-lease task (3). The HTTP handler waits on a semaphore while that task computes, so the
// handler itself never holds the CPU for the decode. Bounds are in the audit report.
//
// Locking: navMutex guards the store and the gzip scratch buffer. The decode task takes it for the
// dispatch itself; the PUT handler releases it before blocking on navDone and takes it again only
// to write the response, so the two never deadlock and a GET cannot read the container while it is
// being replaced.
//
// Partitioning: this feature writes only RAM. No NVS call, no OTA call, no flash write is added;
// the app is flashed at 0x10000 and the NVS region 0x9000-0xDFFF is not in the write range.

#include "NavHttp.h"
#include "HttpReply.h"
#include <esp_http_server.h>
#include <esp32-hal-psram.h>
#include <miniz.h>

static motornav::MapStore navStore;
static uint8_t* navStaging = nullptr;
static uint8_t* navInflate = nullptr;
static tinfl_decompressor* navDecoder = nullptr;
static SemaphoreHandle_t navMutex = nullptr;   // store + scratch, one writer at a time
static SemaphoreHandle_t navGo = nullptr;      // handler -> decode task
static SemaphoreHandle_t navDone = nullptr;    // decode task -> handler
static bool navWorkerAlive = false;
static const bool navHttpOn = MIBOT_NAV_HTTP_ENABLED != 0;

// One job at a time. Its response and JSON live here, not on the waiting handler's frame, so
// nothing the decode task touches can go out of scope underneath it.
struct NavJob {
  motornav::Request in;
  uint8_t* scratch;
  size_t scratchCap;
};
static NavJob navJob;
static motornav::Response navJobRes;
static char navJobJson[1024];

// Raw-DEFLATE decode with the ROM tinfl. NON_WRAPPING means the destination must hold the whole
// stream, which is exactly what the gzip ISIZE check in NavHttp.h has already established.
static motornav::InflateResult navInflateDeflate(const uint8_t* src, size_t srcLen, uint8_t* dst,
                                                 size_t dstCap, size_t* outLen, void*) {
  if (!navDecoder) return motornav::InflateResult::Unavailable;
  tinfl_init(navDecoder);
  size_t in = srcLen, out = dstCap;
  const tinfl_status st = tinfl_decompress(navDecoder, src, &in, dst, dst, &out,
                                           TINFL_FLAG_USING_NON_WRAPPING_OUTPUT_BUF);
  if (st == TINFL_STATUS_DONE) { *outLen = out; return motornav::InflateResult::Ok; }
  if (st == TINFL_STATUS_HAS_MORE_OUTPUT) return motornav::InflateResult::TooSmall;
  return motornav::InflateResult::Corrupt;
}

// Decode task: core 0, priority 1. It never touches the motor controller, motors, NVS or the
// sensor bus, and it yields to the sensor sampler at the same priority on every tick.
static void navWorkerTask(void*) {
  for (;;) {
    xSemaphoreTake(navGo, portMAX_DELAY);
    motornav::Platform platform{navInflateDeflate, nullptr};
    navJobRes = motornav::Response{};
    xSemaphoreTake(navMutex, portMAX_DELAY);
    motornav::dispatch(true, navJob.in, navStore, platform, navJob.scratch, navJob.scratchCap,
                       navJobJson, sizeof navJobJson, navJobRes, millis());
    xSemaphoreGive(navMutex);
    xSemaphoreGive(navDone);
  }
}

static void initNavHttp() {
  if (!navHttpOn || navMutex) return;
  navMutex = xSemaphoreCreateMutex();
  navGo = xSemaphoreCreateBinary();
  navDone = xSemaphoreCreateBinary();
  navStore.capacity = motornav::kMapCapacity;
  navStore.container = static_cast<uint8_t*>(ps_malloc(navStore.capacity));
  navStaging = static_cast<uint8_t*>(ps_malloc(motornav::kMapCapacity));
  navInflate = static_cast<uint8_t*>(ps_malloc(motornav::kMapCapacity));
  navDecoder = static_cast<tinfl_decompressor*>(ps_malloc(sizeof(tinfl_decompressor)));
  bool ok = navStore.container && navStaging && navInflate && navDecoder && navMutex && navGo &&
            navDone;
  if (!ok) logEvent("NAV_PSRAM_FAIL", 0);
  if (!navStore.container) navStore.capacity = 0;
  // Without a decode task a PUT must fail with an explicit code instead of being posted to nobody.
  navWorkerAlive =
      xTaskCreatePinnedToCore(navWorkerTask, "nav-http", 12288, nullptr, 1, nullptr, 0) == pdPASS;
  if (!navWorkerAlive) logEvent("NAV_WORKER_FAIL", 0);
  logEvent("NAV_HTTP_ON", 0);
}

// Bytes of one request body, read fully or not at all.
static bool navReadBody(httpd_req_t* req, uint8_t* dst, size_t cap, size_t* got) {
  size_t received = 0;
  while (received < req->content_len) {
    const size_t want = req->content_len - received;
    const int n = httpd_req_recv(req, reinterpret_cast<char*>(dst + received),
                                 want > cap - received ? cap - received : want);
    if (n <= 0) return false;
    received += size_t(n);
    if (received > cap) return false;
  }
  *got = received;
  return true;
}

static esp_err_t navSend(httpd_req_t* req, const motornav::Response& res) {
  if (res.contentType) httpd_resp_set_type(req, res.contentType);
  httpd_resp_set_hdr(req, "Cache-Control", "no-store");
  switch (res.status) {
    case 200: break;
    case 400: httpd_resp_set_status(req, "400 Bad Request"); break;
    case 401: httpd_resp_set_status(req, "401 Unauthorized"); break;
    case 404: httpd_resp_set_status(req, "404 Not Found"); break;
    case 413: httpd_resp_set_status(req, "413 Payload Too Large"); break;
    case 503: httpd_resp_set_status(req, "503 Service Unavailable"); break;
    case 507: httpd_resp_set_status(req, "507 Insufficient Storage"); break;
    default:  httpd_resp_set_status(req, "500 Internal Server Error"); break;
  }
  if (res.file && res.fileLen) {
    return httpSendOrClose(req, reinterpret_cast<const char*>(res.file), int(res.fileLen));
  }
  return httpSendOrClose(req, res.json ? res.json : "", HTTPD_RESP_USE_STRLEN);
}

static esp_err_t navReject404(httpd_req_t* req) {
  char body[160];
  motornav::buildError(body, sizeof body, "HTTP_404", "this firmware does not serve this path");
  motornav::Response res{};
  res.status = 404;
  res.contentType = motornav::kJsonContentType;
  res.json = body;
  return navSend(req, res);
}

// GET /api/map/file and GET /api/nav/state: no token, same policy as the other GET endpoints.
static esp_err_t apiNavGet(httpd_req_t* req, motornav::Path path) {
  if (!navHttpOn) return navReject404(req);
  char json[1024];
  motornav::Response res{};
  xSemaphoreTake(navMutex, portMAX_DELAY);
  motornav::Request in{};
  in.method = motornav::Method::Get;
  in.path = path;
  motornav::Platform platform{navInflateDeflate, nullptr};
  motornav::dispatch(true, in, navStore, platform, navInflate,
                     navInflate ? motornav::kMapCapacity : 0, json, sizeof json, res, millis());
  // The map body is sent while the lock is held: a concurrent upload must not overwrite the
  // container halfway through the download. The send is socket-bound, not a CPU loop.
  const esp_err_t rc = navSend(req, res);
  xSemaphoreGive(navMutex);
  return rc;
}

static esp_err_t apiNavMapGet(httpd_req_t* req) { return apiNavGet(req, motornav::Path::MapFile); }
static esp_err_t apiNavStateGet(httpd_req_t* req) { return apiNavGet(req, motornav::Path::NavState); }

// PUT /api/map/file: buffers were allocated at boot -> capacity check -> auth -> read body ->
// decode on the worker. No store change happens unless the whole file validates.
static esp_err_t apiNavMapPut(httpd_req_t* req) {
  if (!navHttpOn) return navReject404(req);
  // A locally owned result covers every refusal that happens before the decode task is involved;
  // the worker writes into navJobRes, never into this frame.
  char json[1024];
  motornav::Response local{};
  local.contentType = motornav::kJsonContentType;
  local.json = json;

  xSemaphoreTake(navMutex, portMAX_DELAY);
  if (!navStore.container || !navStaging || !navGo || !navDone || !navWorkerAlive) {
    local.status = 507;
    motornav::buildError(json, sizeof json, "MAP_STORE_UNAVAILABLE",
                         "map buffers or the decode task were not available at boot");
  } else if (!req->content_len) {
    local.status = 400;
    motornav::buildError(json, sizeof json, "INVALID_MAP_FILE", "empty map payload");
  } else if (req->content_len > motornav::kMapCapacity) {
    local.status = 413;
    char detail[96];
    snprintf(detail, sizeof detail, "map container is limited to %llu bytes on this device",
             (unsigned long long)motornav::kMapCapacity);
    motornav::buildError(json, sizeof json, "MAP_TOO_LARGE", detail);
  } else if (!adminAuthorized(req)) {
    local.status = 401;
    motornav::buildError(json, sizeof json, "UNAUTHORIZED", "Bearer token required for map upload");
  } else {
    size_t got = 0;
    if (!navReadBody(req, navStaging, motornav::kMapCapacity, &got)) {
      local.status = 400;
      motornav::buildError(json, sizeof json, "INVALID_MAP_FILE",
                           "request body was not read completely");
    } else {
      const bool gzip = got >= 2 && navStaging[0] == 0x1f && navStaging[1] == 0x8b;
      navJob.in = motornav::Request{};
      navJob.in.method = motornav::Method::Put;
      navJob.in.path = motornav::Path::MapFile;
      navJob.in.authorized = true;
      navJob.in.contentLength = got;
      navJob.in.body = navStaging;
      navJob.in.bodyLen = got;
      navJob.scratch = gzip ? navInflate : nullptr;
      navJob.scratchCap = gzip && navInflate ? motornav::kMapCapacity : 0;
      xSemaphoreGive(navGo);
      // Released before blocking so the decode task can take it for the store swap; a GET that
      // arrives meanwhile waits for the same lock and therefore never sees a half-written map.
      xSemaphoreGive(navMutex);
      // No timeout: the job is local computation over at most 1 MiB that the handler already
      // holds, and the task's existence was checked above. Measured bounds are in the report.
      xSemaphoreTake(navDone, portMAX_DELAY);
      xSemaphoreTake(navMutex, portMAX_DELAY);
      const esp_err_t rc = navSend(req, navJobRes);
      if (navJobRes.status == 200) logEvent("NAV_MAP_STORED", 0);
      xSemaphoreGive(navMutex);
      return rc;
    }
  }
  const esp_err_t rc = navSend(req, local);
  xSemaphoreGive(navMutex);
  return rc;
}

// POST /api/nav/{plan,explore,home}: tiny JSON bodies, Bearer required, never ok:true.
// These do no map scan (the body is <=320 B and the planner is absent), so they stay on the
// handler and their cost is a single small JSON parse.
static esp_err_t apiNavPost(httpd_req_t* req, motornav::Path path) {
  if (!navHttpOn) return navReject404(req);
  char json[1024];
  uint8_t body[320] = {};
  motornav::Response res{};
  res.contentType = motornav::kJsonContentType;
  res.json = json;
  motornav::Request in{};
  in.method = motornav::Method::Post;
  in.path = path;
  in.contentLength = req->content_len;
  motornav::Platform platform{navInflateDeflate, nullptr};

  xSemaphoreTake(navMutex, portMAX_DELAY);
  if (!adminAuthorized(req)) {
    res.status = 401;
    motornav::buildError(json, sizeof json, "UNAUTHORIZED",
                         "Bearer token required for navigation requests");
  } else if (req->content_len == 0 || req->content_len > sizeof body) {
    res.status = 400;
    motornav::buildError(json, sizeof json, "INVALID_REQUEST",
                         "navigation request body is missing or too large");
  } else {
    size_t got = 0;
    if (!navReadBody(req, body, sizeof body, &got)) {
      res.status = 400;
      motornav::buildError(json, sizeof json, "INVALID_REQUEST",
                           "request body was not read completely");
    } else {
      in.authorized = true;
      in.body = body;
      in.bodyLen = got;
      motornav::dispatch(true, in, navStore, platform, navInflate,
                         navInflate ? motornav::kMapCapacity : 0, json, sizeof json, res, millis());
    }
  }
  const esp_err_t rc = navSend(req, res);
  xSemaphoreGive(navMutex);
  return rc;
}

static esp_err_t apiNavPlanPost(httpd_req_t* req) { return apiNavPost(req, motornav::Path::NavPlan); }
static esp_err_t apiNavExplorePost(httpd_req_t* req) { return apiNavPost(req, motornav::Path::NavExplore); }
static esp_err_t apiNavHomePost(httpd_req_t* req) { return apiNavPost(req, motornav::Path::NavHome); }

// Registers the six NAV-HTTP/1 routes. Unregistered paths fall through to the server's own 404.
static void registerNavRoutes(httpd_handle_t server) {
  if (!navHttpOn) return;
  struct NavRoute { const char* path; httpd_method_t method; esp_err_t (*handler)(httpd_req_t*); };
  const NavRoute routes[] = {
      {"/api/map/file", HTTP_GET, apiNavMapGet},
      {"/api/map/file", HTTP_PUT, apiNavMapPut},
      {"/api/nav/state", HTTP_GET, apiNavStateGet},
      {"/api/nav/plan", HTTP_POST, apiNavPlanPost},
      {"/api/nav/explore", HTTP_POST, apiNavExplorePost},
      {"/api/nav/home", HTTP_POST, apiNavHomePost},
  };
  for (const auto& r : routes) {
    httpd_uri_t uri{};
    uri.uri = r.path;
    uri.method = r.method;
    uri.handler = r.handler;
    uri.is_websocket = false;
    uri.handle_ws_control_frames = false;
    if (httpd_register_uri_handler(server, &uri) != ESP_OK) logEvent("NAV_ROUTE_FAIL", 0);
  }
}
