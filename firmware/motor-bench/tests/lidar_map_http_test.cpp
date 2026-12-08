// Host test for LIDAR-MAP/1 serialization (LidarMapHttp.h) against a real fm1828map::LocalGrid.
// No HTTP/BLE is compiled: this pins the bytes the App parser (LidarMapModel.kt) accepts.
#include "../motor_bench/LidarMapHttp.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

using namespace fm1828map;

static LocalGrid makeMap() {
  LocalGrid map;
  Mount mount{};
  Pose pose{};
  pose.valid = true;
  pose.originId = 3;
  pose.atMs = 1000;
  Scan scan{};
  scan.originId = 3;
  scan.revolution = 1;
  scan.capturedAtMs = 1000;
  for (unsigned i = 0; i < kRays; ++i) scan.mm[i] = 1000;
  mount.measured = true;
  mount.directionSign = 1;
  assert(map.integrate(scan, pose, mount, 1005));
  return map;
}

static lidarmaphttp::View viewOf(const LocalGrid& map) {
  const Stats st = map.stats();
  lidarmaphttp::View v{};
  v.boot = 1234;
  v.rev = 7;
  v.originId = st.originId;
  v.configured = true;
  v.fresh = true;
  v.recovered = false;
  v.freeCells = st.freeCells;
  v.blockedCells = st.blockedCells;
  v.sweepAtMs = st.lastSweepAtMs;
  v.ageMs = 12;
  v.scanFresh = true;
  v.scanAgeMs = 12;
  v.acceptedSweeps = st.acceptedSweeps;
  v.originEpoch = 3;
  v.frameRotationDeg = 0.0f;
  v.mountValid = true;
  v.mountForwardMm = 30;
  v.mountLeftMm = -12;
  v.mountYawDeg = 1.5f;
  v.mountDirectionSign = 1;
  return v;
}

int main() {
  LocalGrid map = makeMap();
  assert(map.stats().freeCells > 0 && map.stats().blockedCells > 0);
  assert(lidarmaphttp::cellChar(0) == '0');
  assert(lidarmaphttp::cellChar(1) == '1');
  assert(lidarmaphttp::cellChar(2) == '2');
  assert(lidarmaphttp::cellChar(3) == '0');  // never invent a state

  lidarmaphttp::View v = viewOf(map);
  char head[640];
  assert(lidarmaphttp::formatFramePrefix(head, sizeof head, v));
  assert(strstr(head, "\"ok\":true"));
  assert(strstr(head, "\"v\":\"LIDAR-MAP/1\""));
  assert(strstr(head, "\"width\":80"));
  assert(strstr(head, "\"height\":80"));
  assert(strstr(head, "\"resolutionMm\":100"));
  assert(strstr(head, "\"rev\":7"));
  assert(strstr(head, "\"originId\":3"));
  assert(strstr(head, "\"configured\":true"));
  assert(strstr(head, "\"fresh\":true"));
  assert(strstr(head, "\"recovered\":false"));
  assert(strstr(head, "\"sweepAt\":1000"));
  assert(strstr(head, "\"ageMs\":12"));
  assert(strstr(head, "\"scanFresh\":true"));
  assert(strstr(head, "\"scanAgeMs\":12"));
  assert(strstr(head, "\"acceptedSweeps\":1"));
  assert(strstr(head, "\"originEpoch\":3"));
  assert(strstr(head, "\"free\":"));
  assert(strstr(head, "\"blocked\":"));
  assert(strstr(head, "\"frameRotationDeg\":0.000"));
  assert(strstr(head, "\"mount\":{"));
  assert(strstr(head, "\"forwardMm\":30"));
  assert(strstr(head, "\"leftMm\":-12"));
  assert(strstr(head, "\"yawDeg\":1.500"));
  assert(strstr(head, "\"directionSign\":1"));

  // Complete document: 80×80 ASCII cells, row-major, then the frozen suffix.
  char doc[7200];
  size_t used = strlen(head);
  memcpy(doc, head, used);
  for (unsigned row = 0; row < kSide; ++row)
    for (unsigned col = 0; col < kSide; ++col)
      doc[used++] = lidarmaphttp::cellChar(map.cell(row, col));
  const size_t suffix = strlen(lidarmaphttp::kCellsSuffix);
  assert(used + suffix < sizeof doc);
  memcpy(doc + used, lidarmaphttp::kCellsSuffix, suffix + 1);
  assert(strlen(doc) == used + suffix);
  const char* cells = strstr(doc, "\"cells\":\"");
  assert(cells != nullptr);
  cells += strlen("\"cells\":\"");
  assert(strlen(cells) == kCells + suffix);
  for (unsigned i = 0; i < kCells; ++i)
    assert(cells[i] >= '0' && cells[i] <= '2');
  assert(strcmp(cells + kCells, "\"}") == 0);
  // Row-major, row 0 first: first character is cell(0,0), the 81st is cell(1,0).
  assert(cells[0] == lidarmaphttp::cellChar(map.cell(0, 0)));
  assert(cells[kSide] == lidarmaphttp::cellChar(map.cell(1, 0)));
  assert(cells[kSide * 2] == lidarmaphttp::cellChar(map.cell(2, 0)));

  // A missing mount is omitted, not emitted with zeros (the App then skips only the point cloud).
  lidarmaphttp::View noMount = viewOf(map);
  noMount.mountValid = false;
  assert(lidarmaphttp::formatFramePrefix(head, sizeof head, noMount));
  assert(strstr(head, "\"mount\":") == nullptr);

  // WP-D2: gridValid (a grid exists) and scanFresh (young enough to be live) are separate answers.
  assert(lidarmaphttp::isGridValid(true, 1));
  assert(!lidarmaphttp::isGridValid(true, 0));   // no accepted sweep -> only then MAP_UNAVAILABLE
  assert(!lidarmaphttp::isGridValid(false, 9));  // no measured mount -> MAP_UNAVAILABLE
  assert(lidarmaphttp::isScanFresh(0));
  assert(lidarmaphttp::isScanFresh(3000));       // the 3000 ms gate boundary counts as fresh
  assert(!lidarmaphttp::isScanFresh(3001));

  // gridValid && !scanFresh: the last grid is still served, flagged stale, with the counters that
  // explain it. This is the case that used to collapse into MAP_UNAVAILABLE.
  lidarmaphttp::View stale = viewOf(map);
  stale.scanFresh = false;
  stale.scanAgeMs = 4200;
  stale.fresh = false;
  stale.ageMs = 4200;
  stale.acceptedSweeps = 17;
  stale.originEpoch = 5;
  assert(lidarmaphttp::formatFramePrefix(head, sizeof head, stale));
  assert(strstr(head, "\"ok\":true"));
  assert(strstr(head, "\"scanFresh\":false"));
  assert(strstr(head, "\"scanAgeMs\":4200"));
  assert(strstr(head, "\"acceptedSweeps\":17"));
  assert(strstr(head, "\"originEpoch\":5"));
  // `fresh`/`ageMs` are the keys the frozen App parser reads; they must agree with the new ones.
  assert(strstr(head, "\"fresh\":false"));
  assert(strstr(head, "\"ageMs\":4200"));

  // The worst-case header must still fit the route's 640-byte prefix buffer (CommServices.h).
  lidarmaphttp::View worst = stale;
  worst.boot = 4294967295u;
  worst.rev = 4294967295u;
  worst.sweepAtMs = 4294967295u;
  worst.ageMs = 4294967295u;
  worst.scanAgeMs = 4294967295u;
  worst.acceptedSweeps = 4294967295u;
  worst.originEpoch = 4294967295u;
  worst.freeCells = 6400;
  worst.blockedCells = 6400;
  worst.mountForwardMm = -500;
  worst.mountLeftMm = -500;
  worst.mountYawDeg = -180.0f;
  worst.mountDirectionSign = -1;
  char tight[640];
  assert(lidarmaphttp::formatFramePrefix(tight, sizeof tight, worst));
  assert(strstr(tight, "\"originEpoch\":4294967295"));
  // A buffer that cannot hold the header is refused whole, never truncated.
  char tiny[200];
  assert(!lidarmaphttp::formatFramePrefix(tiny, sizeof tiny, worst));

  // Unchanged and unavailable documents, byte-exact with LidarMapModel.kt.
  char out[160];
  assert(lidarmaphttp::formatUnchanged(out, sizeof out, 1234, 7));
  assert(strcmp(out, "{\"ok\":true,\"v\":\"LIDAR-MAP/1\",\"boot\":1234,\"rev\":7,"
                     "\"unchanged\":true}") == 0);
  assert(lidarmaphttp::formatUnavailable(out, sizeof out, 1234));
  assert(strcmp(out, "{\"ok\":false,\"v\":\"LIDAR-MAP/1\",\"boot\":1234,"
                     "\"reason\":\"MAP_UNAVAILABLE\"}") == 0);
  puts("lidar_map_http PASS");
  return 0;
}
