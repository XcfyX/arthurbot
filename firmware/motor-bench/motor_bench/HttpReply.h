#pragma once
// HTTP reply discipline + socket-table counters (ported 2026-11-26 from
// fix/com11-write-regress-20261126, where the behaviour was proven on the bench).
//
// A reply whose header already left the wire cannot be repaired: the client knows the
// Content-Length and will wait forever for a body that never arrives, and the session stays
// in httpd's table. With max_open_sockets=7 (only 4 usable client slots, see
// esp_http_server.h:196) a few such sessions make every later request time out. So every reply
// goes through here: on any non-OK send the session is closed instead of being left to time out.
//
// The counters exist to prove the table falls back: open_fn/close_fn are the only places that add
// or remove a socket, so httpSocketsPeak - httpSocketsOpen is what is left behind.
#include <atomic>
#include <Arduino.h>
#include <esp_http_server.h>

// Last time any reply actually left the board.
static std::atomic<uint32_t> httpLastActivity{0};
static inline void httpMarkActivity() { const uint32_t n = millis(); httpLastActivity.store(n ? n : 1); }

static std::atomic<uint32_t> httpSocketsOpen{0};
static std::atomic<uint32_t> httpSocketsPeak{0};
static std::atomic<uint32_t> httpSendFails{0};
// Set once httpd_start() succeeds; telemetryTask() needs it to close a broken WebSocket.
static httpd_handle_t httpServerHandle=nullptr;

static inline void httpSocketOpened() {
  const uint32_t now = ++httpSocketsOpen;
  uint32_t peak = httpSocketsPeak.load();
  while (now > peak && !httpSocketsPeak.compare_exchange_weak(peak, now)) {}
}
static inline void httpSocketClosed() {
  uint32_t now = httpSocketsOpen.load();
  while (now > 0 && !httpSocketsOpen.compare_exchange_weak(now, now - 1)) {}
}

// Closing the caller's own session from inside its handler is NOT safe: httpd_sess_trigger_close()
// frees the session and its aux block, which the running handler is still using through `req`. The
// use-after-free corrupts the session table, and from then on accept() fails on every connection:
// the server answers a handful of requests and then goes permanently silent while the AP stays
// up. That is exactly the 2026-11-26 failure ("one RST, dead until reset").
//
// So a failed reply only marks the socket here; the close itself is queued and runs on the httpd
// task after this handler has returned, when the request object is gone and only the fd matters.
// Returning ESP_FAIL also tells httpd to drop the session, so a lost work item cannot leak it.
static void httpDeferredCloseWork(void* arg) {
  if (httpServerHandle) httpd_sess_trigger_close(httpServerHandle, int(reinterpret_cast<intptr_t>(arg)));
}
static inline void httpDeferClose(httpd_handle_t handle, int fd) {
  if (handle && fd >= 0) httpd_queue_work(handle, httpDeferredCloseWork, reinterpret_cast<void*>(intptr_t(fd)));
}

static inline esp_err_t httpSendOrClose(httpd_req_t* req, const char* body, ssize_t length) {
  const esp_err_t r = httpd_resp_send(req, body, length);
  httpMarkActivity();
  if (r != ESP_OK) {
    ++httpSendFails;
    httpDeferClose(req->handle, httpd_req_to_sockfd(req));
  }
  return r;
}
static inline esp_err_t httpSendStrOrClose(httpd_req_t* req, const char* body) {
  const esp_err_t r = httpd_resp_sendstr(req, body);
  httpMarkActivity();
  if (r != ESP_OK) {
    ++httpSendFails;
    httpDeferClose(req->handle, httpd_req_to_sockfd(req));
  }
  return r;
}

// Chunked variant for bodies that are too large for one bounded buffer (e.g. the 6.4 kB
// LIDAR-MAP cells string). Same discipline: a failed chunk cannot be repaired, so mark the
// socket for deferred close instead of leaving a half-written body.
static inline esp_err_t httpChunkOrClose(httpd_req_t* req, const char* body, ssize_t length) {
  const esp_err_t r = httpd_resp_send_chunk(req, body, length);
  httpMarkActivity();
  if (r != ESP_OK) {
    ++httpSendFails;
    httpDeferClose(req->handle, httpd_req_to_sockfd(req));
  }
  return r;
}
