// AP batch 1 (2026-12-01, Gemini AP adjudication round 3) host coverage.
//
// The device side of this batch is WifiRemote.h (driver reads + Serial writes). Everything that
// decides what gets printed lives in motor_bench/ApObservability.h and is exercised here on the
// host: the event ring the Wi-Fi callback fills, the per-pass drain budget, the [AP] heartbeat
// schedule (10 s for the first 180 s, 60 s after; immediate on change, >=1 s apart), the change key
// (lfb is deliberately excluded) and the two capture line formats.
//
// No board, no radio, no NVS. The 4 minute bench run from the adjudication needs a flash and is
// therefore NOT_RUN by this suite - see the result note next to this file's task.
//
// A failure here is a defect report against the production header, not a reason to edit the test.

#include "../motor_bench/ApObservability.h"

#include <assert.h>
#include <stdio.h>
#include <string.h>

using namespace mibotap;

static void ringFifoAndCap() {
  EventQueue queue;
  for (uint8_t i = 0; i < kEventQueueCap; ++i) {
    assert(queue.push(1000u + i, Event(i % 3 == 0 ? 0 : i % 3)));
    assert(queue.pending() == uint32_t(i) + 1);
  }
  assert(queue.dropped() == 0);
  // One past the cap is refused, never overwritten: the lost line is counted, the queued ones stay.
  assert(!queue.push(99999u, Event::ApStop));
  assert(queue.dropped() == 1);
  assert(queue.pending() == kEventQueueCap);
  assert(!queue.push(99999u, Event::ApStop));
  assert(queue.dropped() == 2);
  // FIFO, in the order the callback saw them, timestamps included.
  Entry entry{};
  for (uint8_t i = 0; i < kEventQueueCap; ++i) {
    assert(queue.pop(entry));
    assert(entry.atMs == 1000u + i);
    assert(entry.event == Event(i % 3 == 0 ? 0 : i % 3));
  }
  assert(!queue.pop(entry));
  assert(queue.empty());
  // A free slot is usable again after the drain.
  assert(queue.push(5u, Event::StaGotIp));
  assert(queue.pending() == 1);
  assert(queue.dropped() == 2);
}

static void ringDrainBudget() {
  EventQueue queue;
  for (uint8_t i = 0; i < 10; ++i) assert(queue.push(i, Event::StaDisconnected));
  uint8_t seen[16]{};
  // 10 queued: 4, 4, 2 - never more than kEventsPerTick per pass, and the rest stays queued.
  assert(drain(queue, kEventsPerTick, [&](const Entry& entry) { seen[entry.atMs] = 1; }) == 4);
  assert(queue.pending() == 6);
  assert(drain(queue, kEventsPerTick, [&](const Entry& entry) { seen[entry.atMs] = 1; }) == 4);
  assert(queue.pending() == 2);
  assert(drain(queue, kEventsPerTick, [&](const Entry& entry) { seen[entry.atMs] = 1; }) == 2);
  assert(queue.pending() == 0);
  for (int i = 0; i < 10; ++i) assert(seen[i] == 1);
  assert(drain(queue, kEventsPerTick, [](const Entry&) {}) == 0);
  // A limit of zero is a legal "print nothing this pass" and must not consume an entry.
  assert(queue.push(40u, Event::ApStop));
  assert(drain(queue, 0, [](const Entry&) {}) == 0);
  assert(queue.pending() == 1);
}

static void ringCounterWrap() {
  // The free-running counters wrap at 2^32. cap (16) divides 2^32, so indexing and the full test
  // stay correct across the wrap; only an unsigned `head + 1` comparison would be wrong.
  EventQueue queue(0xFFFFFFF8u, 0xFFFFFFF8u);
  for (uint8_t i = 0; i < 8; ++i) assert(queue.push(i, Event::StaGotIp));
  assert(queue.pending() == 8);
  for (uint8_t i = 0; i < 8; ++i) assert(queue.push(100u + i, Event::ApStop));
  assert(queue.pending() == 16);
  assert(!queue.push(0u, Event::ApStop));
  assert(queue.dropped() == 1);
  Entry entry{};
  for (uint8_t i = 0; i < 8; ++i) {
    assert(queue.pop(entry) && entry.atMs == i && entry.event == Event::StaGotIp);
  }
  for (uint8_t i = 0; i < 8; ++i) {
    assert(queue.pop(entry) && entry.atMs == 100u + i && entry.event == Event::ApStop);
  }
  // The tail has wrapped too; a later push must land in a slot that is really free.
  assert(queue.push(7u, Event::StaDisconnected));
  assert(queue.pop(entry) && entry.atMs == 7u);
}

static void countersAreIndependent() {
  Counters counters;
  assert(read(counters).apStart == 0 && read(counters).staGotIp == 0);
  ++counters.apStart;++counters.apStop;++counters.probe;++counters.join;
  ++counters.staDisconnected;++counters.staGotIp;
  const Counts counts = read(counters);
  assert(counts.apStart == 1 && counts.apStop == 1 && counts.probe == 1 && counts.join == 1);
  assert(counts.staDisconnected == 1 && counts.staGotIp == 1);
  // The ring is not a counter: dropping an event must not change these.
  EventQueue queue;
  for (uint8_t i = 0; i < kEventQueueCap; ++i) queue.push(i, Event::ApStop);
  assert(!queue.push(0u, Event::ApStop));
  assert(read(counters).apStop == 1);
}

static void heartbeatSchedule() {
  assert(heartbeatIntervalMs(0) == kHeartbeatFastMs);
  assert(heartbeatIntervalMs(kHeartbeatFastWindowMs - 1) == kHeartbeatFastMs);
  assert(heartbeatIntervalMs(kHeartbeatFastWindowMs) == kHeartbeatSlowMs);
  assert(heartbeatIntervalMs(kHeartbeatFastWindowMs + 3600000u) == kHeartbeatSlowMs);
  // Change detection must sample faster than the >=1 s line throttle, or a short-lived change could
  // be missed entirely; it must still be far slower than the loop (which runs every ~1 ms).
  assert(kSnapshotSampleMs < kChangeMinGapMs && kSnapshotSampleMs >= 100);
  // First 180 s: every 10 s, counted from the previous line, not from boot.
  assert(!heartbeatDue(0, 0));
  assert(!heartbeatDue(0, 9999u));
  assert(heartbeatDue(0, 10000u));
  assert(!heartbeatDue(10000u, 19999u));
  assert(heartbeatDue(10000u, 20000u));
  // After 180 s: the next line is 60 s out, so a 10 s gap is silent.
  assert(!heartbeatDue(170000u, 180000u));
  assert(!heartbeatDue(170000u, 229999u));
  assert(heartbeatDue(170000u, 230000u));
  // Late is due.
  assert(heartbeatDue(0, 600000u));
  // The millis() wrap: a line 10000 ms (the fast interval) after a last print near 2^32 lands just
  // past 0, and the millis() comparison must still be a signed difference, not a plain >=.
  const uint32_t lateLast = 0xFFFFFFF0u;
  const uint32_t wrapDue = lateLast + kHeartbeatFastMs;  // wraps to 0x00002700
  assert(wrapDue == 0x2700u);
  assert(!heartbeatDue(lateLast, wrapDue - 1u));
  assert(heartbeatDue(lateLast, wrapDue));
}

static Key makeKey(uint8_t mode, uint8_t rfCh, uint8_t cfgCh, int8_t txp, uint8_t ps, uint8_t sta,
                   bool netifUp, uint32_t ip, uint8_t dhcps) {
  return Key{mode, rfCh, cfgCh, txp, ps, sta, netifUp, ip, dhcps};
}

static void changeDetection() {
  Snapshot base{};
  base.mode = 1;base.rfCh = 6;base.cfgCh = 6;base.txpQuarter = 79;base.ps = 0;base.sta = 0;
  base.netifUp = true;base.ip = 0x0104A8C0u;base.dhcps = 1;base.lfb = 111111u;
  const Key baseKey = keyOf(base);
  assert(!keyChanged(baseKey, baseKey));
  // Only the heap moves: not a key change, or every HTTP request would print an [AP] line.
  Snapshot heapOnly = base;
  heapOnly.lfb = 99999u;
  assert(!keyChanged(baseKey, keyOf(heapOnly)));
  // Each key field on its own must be a change.
  assert(keyChanged(baseKey, makeKey(3, 6, 6, 79, 0, 0, true, 0x0104A8C0u, 1)));
  assert(keyChanged(baseKey, makeKey(1, 1, 6, 79, 0, 0, true, 0x0104A8C0u, 1)));
  assert(keyChanged(baseKey, makeKey(1, 6, 11, 79, 0, 0, true, 0x0104A8C0u, 1)));
  assert(keyChanged(baseKey, makeKey(1, 6, 6, 78, 0, 0, true, 0x0104A8C0u, 1)));
  assert(keyChanged(baseKey, makeKey(1, 6, 6, 79, 2, 0, true, 0x0104A8C0u, 1)));
  assert(keyChanged(baseKey, makeKey(1, 6, 6, 79, 0, 1, true, 0x0104A8C0u, 1)));
  assert(keyChanged(baseKey, makeKey(1, 6, 6, 79, 0, 0, false, 0x0104A8C0u, 1)));
  assert(keyChanged(baseKey, makeKey(1, 6, 6, 79, 0, 0, true, 0u, 1)));
  assert(keyChanged(baseKey, makeKey(1, 6, 6, 79, 0, 0, true, 0x0104A8C0u, 0)));
  // Nothing is printed before the first line has established the baseline key.
  Snapshot joined = base;
  joined.sta = 1;
  assert(!changeDue(false, baseKey, keyOf(joined), 10000u, 20000u));
  // A client associates (sta moves): one immediate line, outside the 10 s heartbeat.
  assert(changeDue(true, baseKey, keyOf(joined), 10000u, 20000u));
  // The AP stops: mode/ip/netif all move and DHCP goes 1 (STARTED) -> 2 (STOPPED); still one line.
  Snapshot stopped = base;
  stopped.mode = 0;stopped.netifUp = false;stopped.dhcps = 2;stopped.ip = 0;
  assert(changeDue(true, baseKey, keyOf(stopped), 10000u, 11000u));
  // >= 1 s between change-triggered lines even while a station flaps.
  assert(changeDue(true, baseKey, keyOf(stopped), 10000u, 10999u) == false);
  assert(changeDue(true, baseKey, keyOf(stopped), 10000u, 11000u) == true);
  assert(changeDue(true, baseKey, keyOf(stopped), 0xFFFFFF00u, 0xFFFFFF00u + 1000u) == true);
}

static void eventLineFormat() {
  char line[96]{};
  assert(formatEventLine(line, sizeof line, Entry{12345u, Event::ApStop}, 0) == strlen(line));
  assert(!strcmp(line, "[APEV] t=12345ms ev=AP_STOP drop=0"));
  formatEventLine(line, sizeof line, Entry{0u, Event::StaDisconnected}, 3);
  assert(!strcmp(line, "[APEV] t=0ms ev=STADISCONNECTED drop=3"));
  formatEventLine(line, sizeof line, Entry{4294967295u, Event::StaGotIp}, 16);
  assert(!strcmp(line, "[APEV] t=4294967295ms ev=STAIPASSIGNED drop=16"));
  // Too small a buffer is a format bug; no truncated line is emitted.
  char small[16]{};
  assert(formatEventLine(small, sizeof small, Entry{1u, Event::ApStop}, 0) == 0);
}

static void snapshotLineFormat() {
  Snapshot snap{};
  snap.mode = 1;snap.rfCh = 6;snap.cfgCh = 6;snap.txpQuarter = 79;snap.ps = 0;snap.sta = 1;
  snap.netifUp = true;snap.ip = 0x0104A8C0u;snap.dhcps = 1;snap.lfb = 123456u;
  const Counts counts{0, 1, 0, 2, 3, 4};
  char line[512]{};
  assert(formatSnapshotLine(line, sizeof line, "AP", snap, 12500u, 1, 3, -1, 2500u, "192.168.4.1",
                            counts, 2, 0, 0) == strlen(line));
  assert(!strcmp(line,
                 "[AP] t=12s started=1 link=3 scan=-1 huntAge=2500 mode=1 rfCh=6 cfgCh=6 "
                 "txp=19.75dBm ps=0 sta=1 netifUp=1 ip=192.168.4.1 dhcps=1 lfb=123456 "
                 "ev{start=0 stop=1 probe=0 join=2 sd=3 sig=4} q=2 drop=0 apFail=0"));
  // AP batch 4: the latch reason rides at the end of both lines, so a capture can tell a healthy
  // board from one that gave up on its AP without waiting for the one [APHEAL] line.
  char latched[512]{};
  formatSnapshotLine(latched, sizeof latched, "AP", snap, 12500u, 1, 3, -1, 2500u, "192.168.4.1",
                     counts, 2, 0, 2);
  assert(strstr(latched, "drop=0 apFail=2"));
  // The APSTAT command prints the identical line with its own tag; only the tag differs.
  char stat[512]{};
  formatSnapshotLine(stat, sizeof stat, "APSTAT", snap, 12500u, 1, 3, -1, 2500u, "192.168.4.1",
                     counts, 2, 0, 0);
  assert(!strcmp(stat + 8, line + 4));
  // A failed driver query is visible as 255/false/- (never a plausible fake 0).
  Snapshot failed{};
  failed.txpQuarter = 0;
  char failedLine[512]{};
  assert(formatSnapshotLine(failedLine, sizeof failedLine, "APSTAT", failed, 0u, 0, 0, 0, 0u, "-",
                            Counts{0, 0, 0, 0, 0, 0}, 0, 0, 0) == strlen(failedLine));
  assert(strstr(failedLine, "mode=255") && strstr(failedLine, "rfCh=255") &&
         strstr(failedLine, "cfgCh=255") && strstr(failedLine, "ps=255") &&
         strstr(failedLine, "sta=255") && strstr(failedLine, "netifUp=0") &&
         strstr(failedLine, "dhcps=255") && strstr(failedLine, "ip=-"));
  char tiny[32]{};
  assert(formatSnapshotLine(tiny, sizeof tiny, "AP", snap, 12500u, 1, 3, -1, 2500u, "192.168.4.1",
                            counts, 2, 0, 0) == 0);
}

int main() {
  ringFifoAndCap();
  ringDrainBudget();
  ringCounterWrap();
  countersAreIndependent();
  heartbeatSchedule();
  changeDetection();
  eventLineFormat();
  snapshotLineFormat();
  puts("AP batch 1 observation: ring cap/FIFO/drop, 4-per-pass drain, counter wrap, 10 s->60 s "
       "heartbeat, change key (lfb excluded), [AP]/[APSTAT]/[APEV] formats PASS; device bench "
       "NOT_RUN");
}
