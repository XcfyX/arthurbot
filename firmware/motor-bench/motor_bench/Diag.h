#pragma once
// Connection health that can be read while it is failing (2026-11-26).
//
// Ported from fix/com11-write-regress-20261126 Diag.h, reduced to observation only. Left behind on
// purpose, because each one changes the thing it measures or is itself a prime suspect:
//  - the esp_log vprintf capture (it stopped forwarding a single byte to UART0),
//  - the UART0PROBE / ROM0PROBE write probes,
//  - the 1 Hz lwip socket probe (12 sockets a second) and the 6 s server rebuild / idle reaper:
//    the round-5 note on that branch records both branches wedging at boot while they ran, so a
//    shipped build must not open sockets on its own.
//
// What is kept is read-only:
//  - /api/diag http*: the socket counters from HttpReply.h, httpd's own client list, ms since the
//    last reply, and the lwip socket table. Counting the table means opening sockets, so it runs
//    only when the caller asks with ?probe=1; every other read costs nothing.
//  - /api/diag uart*: driver installed, clock divider, TX FIFO fill, baud rate and its divider
//    error, GPIO43/44 pin mux — all register reads, no byte is written.
//  - a 1 Hz snapshot in RTC memory so that after a reset the next /api/diag reports "prevBoot":
//    heap, socket counters, client count and idle time at the moment the previous boot died.
#include <atomic>
#include <unistd.h>
#include <esp_attr.h>
#include <esp_system.h>
#include <esp_heap_caps.h>
#include <driver/uart.h>
#include "soc/uart_reg.h"
#include "soc/io_mux_reg.h"
#include "soc/gpio_reg.h"

// Defined in CommServices.h, which is included after this file; same forward-declaration pattern as
// FM1828Device.h. Only a failed task creation reaches it.
static void logEvent(const char* code,int level);

// ---- RTC post-mortem snapshot ----------------------------------------------------------------
struct DiagSnap {
  uint32_t magic, uptimeMs, heap, minHeap, largest, clients, openSockets, peak, sendFails, idleMs,
      freeSockets, txFifo;
};
RTC_NOINIT_ATTR static DiagSnap diagSnap;
RTC_NOINIT_ATTR static DiagSnap diagPrevSnap;
RTC_NOINIT_ATTR static uint32_t diagPrevValid = 0;
#define DIAG_SNAP_MAGIC 0x5A5A5678u
// 0xFFFFFFFF means "not measured": no probe has run this boot.
#define DIAG_NOT_PROBED 0xFFFFFFFFu

// ---- UART0 probe (read-only) ------------------------------------------------------------------
static uint32_t diagTxFifo() { return (REG_READ(UART_STATUS_REG(0)) >> UART_TXFIFO_CNT_S) & UART_TXFIFO_CNT_V; }
static uint32_t diagClkDiv() { return REG_READ(UART_CLKDIV_REG(0)); }
// Divider rounding, not noise: the APB-derived divider cannot hit 115200 exactly.
static void diagBaud(uint32_t* baud, uint32_t* deltaAbs, uint32_t* ppm) {
  uint32_t b = 0;
  *baud = 0; *deltaAbs = 0; *ppm = 0;
  if (uart_get_baudrate(UART_NUM_0, &b) != ESP_OK) return;
  *baud = b;
  const long d = long(b) - 115200L;
  *deltaAbs = uint32_t(d < 0 ? -d : d);
  *ppm = uint32_t((uint64_t)(*deltaAbs) * 1000000ull / 115200ull);
}
// MCU_SEL is bits [14:12] on this chip; OUT_SEL 0x100 means "no peripheral drives this pad".
static uint32_t diagIoMux43() { return REG_READ(IO_MUX_GPIO43_REG); }
static uint32_t diagIoMux44() { return REG_READ(IO_MUX_GPIO44_REG); }
static uint32_t diagOutSel43() {
#ifdef GPIO_FUNC43_OUT_SEL_CFG_REG
  return REG_READ(GPIO_FUNC43_OUT_SEL_CFG_REG);
#else
  return 0;
#endif
}

// ---- httpd observation ------------------------------------------------------------------------
static httpd_handle_t diagServer = nullptr;
static void diagSetServer(httpd_handle_t h) { diagServer = h; }
// httpd_get_client_list() rejects a buffer smaller than max_open_sockets, so the array below must
// be at least as large as that field or the call never returns a count. The main :80 server now
// asks for 8 (WifiRemote.h), and the OTA :8080 server for 2, but the array is sized to
// CONFIG_LWIP_MAX_SOCKETS=16 instead of to either of them: 16 ints cost 64 bytes of stack and stay
// correct if max_open_sockets is ever raised again. The old 8 was written when the field held 7,
// which is why this call returned -1 for as long as it was raised to 12.
static int diagClientCount() {
  if (!diagServer) return 0;
  size_t n = 16; int fds[16];
  if (httpd_get_client_list(diagServer, &n, fds) != ESP_OK) return -1;
  return int(n);
}
// lwip's socket table, not httpd's session array, is what "error in accept (23)" complains about.
// Counting what can still be created says whether the table is exhausted. It opens sockets, so it
// is called only from a ?probe=1 request, never on a timer.
static int diagFreeSockets() {
  int fds[12]; int n = 0;
  for (int i = 0; i < 12; ++i) { const int fd = socket(AF_INET, SOCK_STREAM, 0); if (fd < 0) break; fds[n++] = fd; }
  for (int i = 0; i < n; ++i) close(fds[i]);
  return n;
}

static void diagMonitorTask(void*) {
  for (;;) {
    const uint32_t now = millis();
    const int clients = diagClientCount();
    const uint32_t last = httpLastActivity.load();
    diagSnap = {DIAG_SNAP_MAGIC, now, (uint32_t)esp_get_free_heap_size(),
                (uint32_t)esp_get_minimum_free_heap_size(),
                (uint32_t)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL),
                (uint32_t)(clients < 0 ? 99 : clients),
                httpSocketsOpen.load(), httpSocketsPeak.load(), httpSendFails.load(),
                last ? now - last : 0, diagSnap.freeSockets, diagTxFifo()};
    vTaskDelay(pdMS_TO_TICKS(1000));
  }
}

static void diagStart() {
  // A snapshot left by the previous boot is the only record of how it died.
  if (diagSnap.magic == DIAG_SNAP_MAGIC) { diagPrevSnap = diagSnap; diagPrevValid = 1; }
  else { diagPrevValid = 0; }
  memset(&diagSnap, 0, sizeof diagSnap);
  diagSnap.magic = DIAG_SNAP_MAGIC;
  diagSnap.freeSockets = DIAG_NOT_PROBED;
  if (!xTaskCreate(diagMonitorTask, "diagmon", 4096, nullptr, 1, nullptr)) logEvent("DIAGMON_FAIL", 1);
}
