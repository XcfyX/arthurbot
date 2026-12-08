#include "../motor_bench/FM1828Preview.h"
#include <assert.h>
#include <string>
#include <stdio.h>

static void packet(fm1828::Preview& parser, unsigned sector,
                   uint16_t sampleMm, uint32_t at, bool bad = false) {
  uint8_t p[62]{};
  p[0] = 0xFA; p[1] = uint8_t(0xA0 + sector);
  p[2] = 0x34; p[3] = 0x12;
  for (unsigned j = 0; j < 16; ++j) {
    const uint16_t mm = j == 8 ? sampleMm : uint16_t(300 + j);
    p[4 + j * 2] = uint8_t(mm & 255);
    p[5 + j * 2] = uint8_t(mm >> 8);
  }
  uint16_t sum = 0;
  for (unsigned i = 0; i < 60; ++i) sum += p[i];
  if (bad) ++sum;
  p[60] = uint8_t(sum);
  p[61] = uint8_t(sum >> 8);
  for (uint8_t b : p) parser.feed(b, at);
}

int main() {
  fm1828::Preview scan;
  assert(!scan.fresh(1000));
  for (unsigned i = 0; i < 200; ++i)
    scan.feed(i % 2 ? 0xA5 : 0x5A, 1000);
  assert(scan.validFrames() == 0);

  // UART may attach in the MIDDLE of an active scan. A partial first lap
  // must never become a believable world-coordinate laser observation.
  for (unsigned i = 30; i < 90; ++i)
    packet(scan, i, 800, 1000 + (i-30)*3);
  packet(scan, 0, 610, 1200);
  assert(scan.revolutions() == 0);
  assert(!scan.fresh(1201));
  assert(scan.mm(50, 1201) == 0);
  char json[4096]{};
  assert(scan.json(json, sizeof json, 77, 1201, true));
  assert(std::string(json).find("\"sweepComplete\":false") != std::string::npos);
  assert(std::string(json).find("\"points\":[]") != std::string::npos);

  // Exactly one bounded revolution, with missing/invalid rays staying
  // UNKNOWN. Invalid CRC cannot add a sector or publish a bogus sweep.
  packet(scan, 1, 750, 1203, true);
  assert(scan.badFrames() >= 1);
  packet(scan, 1, 0, 1206);
  packet(scan, 2, 32000, 1209);
  for (unsigned i = 3; i < 90; ++i)
    packet(scan, i, i == 89 ? 1420 : 750, 1209 + i*3);
  assert(scan.revolutions() == 0); // in-progress: no published reading
  packet(scan, 0, 700, 1510); // next lap begins; publish previous
  assert(scan.revolutions() == 1);
  assert(scan.sweepPackets() == 90);
  assert(scan.sweepDurationMs() <= fm1828::kMaxSweepDurationMs);
  assert(scan.mm(0, 1510) == 610);
  assert(scan.mm(1, 1510) == 0);
  assert(scan.mm(2, 1510) == 0);
  assert(scan.mm(89, 1510) == 1420);
  assert(scan.json(json, sizeof json, 77, 1515, true));
  std::string response(json);
  assert(response.find("\"sweepComplete\":true") != std::string::npos);
  assert(response.find("\"revolutions\":1") != std::string::npos);
  assert(response.find("\"sweepAt\":") != std::string::npos);
  assert(scan.json(json, sizeof json, 77, 1515, true, 4));
  assert(std::string(json).find("\"originId\":4") != std::string::npos);
  assert(response.find("[2,610]") != std::string::npos);
  assert(response.find("[358,1420]") != std::string::npos);
  assert(response.find("[6,750]") == std::string::npos);
  assert(response.find("[10,32000]") == std::string::npos);

  // New partial packets must not alter the previously committed sweep.
  packet(scan, 1, 9999, 1520);
  assert(scan.mm(1, 1520) == 0);
  assert(scan.revolutions() == 1);
  assert(scan.json(json, sizeof json, 77, 1520, true));
  assert(std::string(json).find("[6,9999]") == std::string::npos);

  // A slow/broken lap must be rejected even if it eventually has 90 sectors.
  for (unsigned i = 2; i < 90; ++i)
    packet(scan, i, 830, 1550 + i*15);
  packet(scan, 0, 940, 3000);
  assert(scan.revolutions() == 1);
  assert(!scan.fresh(3000)); // expired committed sweep; no mix with partial

  assert(scan.json(json, sizeof json, 77, 3000, true));
  assert(std::string(json).find("\"fresh\":false") != std::string::npos);
  assert(std::string(json).find("\"points\":[]") != std::string::npos);
  assert(scan.json(json, sizeof json, 77, 3000, false));
  assert(std::string(json).find("\"enabled\":false") != std::string::npos);
  assert(!scan.json(json, 70, 77, 1500, true));
  // Read-only diagnostics should distinguish incomplete, slow, stale and
  // probable sector gaps; a sector gap is not a proven wire-level packet loss.
  assert(scan.rejectedSweeps() >= 2); // mid-lap startup + overlong lap
  assert(scan.lastSweepCoveragePct() == 100);
  assert(std::string(scan.health(5000, true, true)) == "UART_FRAMES_STALLED");
  assert(std::string(scan.health(5000, false, true)) == "PREVIEW_STOPPED");
  assert(std::string(scan.health(5000, false, false)) == "BUILD_DISABLED");
  scan.noteUartBacklog(102, true);
  assert(scan.json(json, sizeof json, 77, 3000, true, 4));
  assert(std::string(json).find("\"uartBacklogBytes\":102") != std::string::npos);
  assert(std::string(json).find("\"uartBudgetHits\":1") != std::string::npos);
  assert(std::string(json).find("\"coveragePct\":100") != std::string::npos);
  assert(std::string(json).find("\"rejectedSlow\":1") != std::string::npos);
  fm1828::Preview shortSweep;
  packet(shortSweep, 0, 500, 1000);
  packet(shortSweep, 80, 500, 1100);
  packet(shortSweep, 0, 500, 1110);
  assert(shortSweep.rejectedSweeps() == 1);
  assert(shortSweep.revolutions() == 0);
  assert(shortSweep.inferredMissingPackets() >= 79);
  assert(shortSweep.json(json, sizeof json, 77, 1200, true, 2));
  assert(std::string(json).find("\"lastRejectReason\":\"TOO_FEW_SECTORS\"") != std::string::npos);
  assert(std::string(json).find("\"health\":\"WAITING_COMPLETE_SWEEP\"") != std::string::npos);

  // The task-safe snapshot is what the HTTP and telemetry tasks serialize. It must carry
  // exactly the published numbers, and one formatter must produce one document for both.
  const fm1828::Status status = scan.snapshot(3000, true, true);
  assert(status.revolutions == scan.revolutions());
  assert(status.sweepPackets == 90);
  assert(status.ranges[0] == 610);
  assert(status.ranges[1] == 0);          // unknown sector stays unknown in the copy
  assert(status.ranges[89] == 1420);
  assert(!status.fresh(3000));            // the committed sweep has expired
  assert(status.fresh(1600));             // and was fresh inside its window
  char snapshotJson[4096]{},liveJson[4096]{};
  assert(scan.json(liveJson, sizeof liveJson, 77, 3000, true, 4));
  assert(fm1828::statusJson(snapshotJson, sizeof snapshotJson, 77, 3000, status, 4));
  // The snapshot the HTTP/telemetry tasks serialize must be the same document the
  // loop-task (USB) path produces: one formatter, one meaning.
  assert(std::string(snapshotJson) == std::string(liveJson));

  // P0 fusion (2026-11-28): per-sector sampling times and the paired pose are
  // additive. Absolute beam time = sweepStartAt + sectorDtMs[i]; -1 = no frame.
  // The accepted lap started at 1200 (its sector-0 frame) and ended at 1476.
  assert(status.sweepStartAt == 1200);
  assert(status.sectorDtMs[0] == 0);
  assert(status.sectorDtMs[1] == 6);
  assert(status.sectorDtMs[2] == 9);
  assert(status.sectorDtMs[89] == 276);
  assert(status.sweepDurationMs == 276); // equals the last sector's offset
  fm1828::TimedPose pose;
  pose.valid = true;
  pose.originId = 4;
  pose.atMs = 1590;
  pose.xMm = -12.5f;
  pose.yMm = 30.25f;
  pose.headingDeg = 1.234f;
  pose.linearMmS = 0.0f;
  pose.angularDps = 0.0f;
  pose.source = "GYRO";
  assert(scan.json(json, sizeof json, 77, 1600, true, 4, true, &pose));
  {
    const std::string fresh(json);
    assert(fresh.find("\"fresh\":true") != std::string::npos);
    assert(fresh.find("\"sweepStartAt\":1200") != std::string::npos);
    assert(fresh.find("\"sectorDtMs\":[0,6,9,18,21,") != std::string::npos);
    assert(fresh.find("\"pose\":{\"rev\":1,\"valid\":true,\"originId\":4,"
                      "\"atMs\":1590,\"ageMs\":10,\"xMm\":-12.50,\"yMm\":30.25,")
           != std::string::npos);
    assert(fresh.find("\"headingDeg\":1.234") != std::string::npos);
    assert(fresh.find("\"frame\":\"ODOM_LOCAL_RESET\"") != std::string::npos);
    assert(fresh.find("\"source\":\"GYRO\"") != std::string::npos);
    // Every pre-existing field and the points array keep their old shape.
    assert(fresh.find("\"points\":[]") == std::string::npos);
    assert(fresh.find("[2,610]") != std::string::npos);
    assert(fresh.find("[358,1420]") != std::string::npos);
  }
  // No pose available must read as null, never as a stationary origin.
  assert(scan.json(json, sizeof json, 77, 1600, true, 4));
  {
    const std::string noPose(json);
    assert(noPose.find("\"pose\":{\"rev\":1,\"valid\":false") != std::string::npos);
    assert(noPose.find("\"xMm\":null") != std::string::npos);
    assert(noPose.find("\"headingDeg\":null") != std::string::npos);
    assert(noPose.find("\"source\":\"UNAVAILABLE\"") != std::string::npos);
  }
  // A dashboard-less sector keeps the slot and reports -1 instead of shifting
  // the array, so a consumer can index sectorDtMs by sector directly.
  {
    fm1828::Preview gapSweep;
    for (unsigned i = 0; i < 90; ++i)
      if (i != 10) packet(gapSweep, i, 600, 1000 + i * 3);
    packet(gapSweep, 0, 600, 1300); // wraps: publishes the lap above
    assert(gapSweep.revolutions() == 1);
    const fm1828::Status gap = gapSweep.snapshot(1300, true, true);
    assert(gap.sweepStartAt == 1000);
    assert(gap.sectorDtMs[0] == 0);
    assert(gap.sectorDtMs[10] == -1);
    assert(gap.sectorDtMs[89] == 267);
    assert(gapSweep.json(json, sizeof json, 77, 1300, true, 1));
    assert(std::string(json).find("\"sectorDtMs\":[0,3,6,9,12,15,18,21,24,27,-1,")
           != std::string::npos);
  }
  // Worst-case capacity: the real /api/lidar buffer is 3072 B (CommServices.h).
  // 90 five-digit ranges, 90 offsets, 10-digit times and a full pose.
  {
    fm1828::Status worst{};
    worst.started = true;
    worst.buildEnabled = true;
    worst.revolutions = 4294967295UL;
    worst.completedAt = 4294967295UL;
    worst.lastFrameAt = 4294967295UL;
    worst.validFrames = 4294967295UL;
    worst.badFrames = 4294967295UL;
    worst.rejectedSweeps = 4294967295UL;
    worst.rejectedShort = 4294967295UL;
    worst.rejectedSlow = 4294967295UL;
    worst.rejectedUnaligned = 4294967295UL;
    worst.inferredMissingPackets = 4294967295UL;
    worst.outOfOrderPackets = 4294967295UL;
    worst.uartBudgetHits = 4294967295UL;
    worst.uartBacklogBytes = 4294967295UL;
    worst.sweepDurationMs = 4294967295UL;
    worst.sweepPackets = 90;
    worst.coveragePct = 100;
    worst.currentSweepPackets = 90;
    worst.lastRejectReason = "STARTED_MID_REVOLUTION";
    worst.sweepStartAt = 4294967295UL;
    for (unsigned i = 0; i < fm1828::kSectors; ++i) {
      worst.ranges[i] = 31999;
      worst.sectorDtMs[i] = 800;
    }
    worst.pose.valid = true;
    worst.pose.originId = 4294967295UL;
    worst.pose.atMs = 4294967295UL;
    worst.pose.xMm = -999999.99f;
    worst.pose.yMm = -999999.99f;
    worst.pose.headingDeg = -179.999f;
    worst.pose.linearMmS = -99999.99f;
    worst.pose.angularDps = -99999.99f;
    worst.pose.source = "ENCODER";
    char big[8192]{};
    assert(fm1828::statusJson(big, sizeof big, 4294967295UL, 4294967295UL, worst,
                              4294967295UL));
    const size_t worstLen = strlen(big);
    printf("worst-case /api/lidar document: %zu bytes (buffer 3072)\n", worstLen);
    assert(worstLen < 3060);
  }

  char summary[384]{};
  assert(fm1828::summaryJson(summary, sizeof summary, 3000, status));
  assert(std::string(summary).find("\"health\":\"SWEEP_STALE_PARTIAL_INPUT\"") !=
         std::string::npos);
  assert(std::string(summary).find("\"fresh\":false") != std::string::npos);
  assert(std::string(summary).find("\"device\":\"FM1828\"") != std::string::npos);
  // A build without the feature and a stopped runtime gate each report their own
  // real token; neither may look like a fresh empty sweep.
  fm1828::Status disabled{};
  char disabledJson[1024]{};
  assert(fm1828::statusJson(disabledJson, sizeof disabledJson, 9, 5, disabled, 0));
  assert(std::string(disabledJson).find("\"health\":\"BUILD_DISABLED\"") != std::string::npos);
  assert(std::string(disabledJson).find("\"points\":[]") != std::string::npos);
  disabled.buildEnabled = true;
  assert(fm1828::statusJson(disabledJson, sizeof disabledJson, 9, 5, disabled, 0));
  assert(std::string(disabledJson).find("\"health\":\"PREVIEW_STOPPED\"") != std::string::npos);
  // B4c-12: a frame that passes the module's 16-bit sum but carries an impossible 16-bit range
  // (40000 > kInvalidMm) must be discarded, not plotted. The counter is the operator's evidence.
  {
    fm1828::Preview corrupt;
    packet(corrupt, 0, 600, 1000);
    const uint32_t validBefore = corrupt.validFrames();
    packet(corrupt, 1, 40000, 1010);
    assert(corrupt.validFrames() == validBefore);
    assert(corrupt.badFrames() >= 1);
    packet(corrupt, 2, 700, 1020);
    assert(corrupt.validFrames() == validBefore + 1);
  }
  // A duplicate sector inside one lap keeps the first measured value and counts the duplicate.
  {
    fm1828::Preview dup;
    packet(dup, 0, 500, 1000);
    packet(dup, 0, 900, 1010);
    assert(dup.duplicateSectors() >= 1);
    for (unsigned i = 1; i < 90; ++i) packet(dup, i, 800, 1020 + i * 3);
    packet(dup, 0, 700, 1300); // wrap publishes the lap that started at sector 0
    assert(dup.revolutions() == 1);
    assert(dup.mm(0, 1300) == 500);
  }
  puts("FM1828 coherent sweep, checksum, wrap, expiry and JSON assertions OK");
}
