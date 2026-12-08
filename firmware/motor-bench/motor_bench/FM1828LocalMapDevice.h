#pragma once
// Included by motor_bench.ino AFTER mutex + odometry are defined.
// Serial1 and U1 RPC are serviced on the same Arduino loop, not the motor task.
// The evidence grid is RAM (PSRAM in the enabled build) and is never persisted. The measured mount
// geometry IS persisted (NVS "mibot-lmap"), because F4 (2026-12-01) proved that a Wi-Fi-only client
// could not set a mount at all: the gate needs one, the only writer was USB U1 LMAPCFG, and the
// RAM value was cleared on every start/stop/origin change. See FM1828MountConfig.h.
#include "FM1828LocalGrid.h"
#include "FM1828MountConfig.h"
#include "LidarMapHttp.h"
#include <Preferences.h>
#include <new>
#include <esp_heap_caps.h>

#if MIBOT_FM1828_ENABLED
// The grid and its frozen snapshots live in PSRAM, not in .bss. Reason (measured, 2026-11-27):
// the deployed build has only ~12,540 B of INTERNAL free heap after boot, and a 6,400 B grid +
// 6,400 B frozen buffer as static .bss would subtract 12,800 B from that pool the moment FM1828 is
// enabled - which is now the default in scripts/build-firmware.ps1. PSRAM=opi is already required
// by the build profile and NAV-HTTP already uses it, so this keeps the internal heap at the
// measured baseline. Allocation failure is reported as MAP_PSRAM_UNAVAILABLE, never as an empty
// "valid" map.
static fm1828map::LocalGrid* espLaserGrid = nullptr;
static fm1828map::Mount espLaserMount;
static int8_t* espLaserFrozen = nullptr;
static bool espLaserFrozenValid = false;
static uint32_t espLaserFrozenToken = 0;
static uint32_t espLaserFrozenOrigin = 0;
static uint32_t espLaserFrozenGeneration = 0;
static uint32_t espLaserFrozenAt = 0;
static uint32_t espLaserFrozenSweepAt = 0;
static uint32_t espLaserConfigRevision = 0;
static uint32_t espLaserFrozenConfigRevision = 0;
static uint32_t espLaserLastMappedRev = 0;

// HTTP snapshot (LIDAR-MAP/1). The USB RPC path already owns espLaserFrozen (LMAPBEGIN/PAGE
// tokens); overwriting it from HTTP would expire an in-flight USB page sequence. So HTTP gets its
// own copy, taken under a mutex while the loop integrates a sweep.
// One httpd task serializes handlers, so this copy has a single reader; the mutex only keeps the
// copy from racing the loop's LocalGrid::integrate().
static SemaphoreHandle_t espLaserMapLock = nullptr;
static int8_t* espLaserHttpFrozen = nullptr;
// Monotonic map revision for `rev`/`unchanged`. stats().generation restarts on an origin change,
// so it cannot be used as a wire revision: a fresh map at generation 3 would look "unchanged" to a
// client that had already seen generation 3 of the old origin.
static uint32_t espLaserMapRevision = 1;
// WP-D2: which lidar/evidence session this grid belongs to. RAM only (no NVS): it is a per-boot
// session id, and a client that holds a replica from before a reboot already has the boot id. Bumped
// on every evidence reset, which is where LIDARSTART, LIDARSTOP, a new ODOM origin and a mount
// change all land (see fm1828LocalMapReset callers). A client freezes its copy when this changes.
static uint32_t espLaserOriginEpoch = 1;

// ---- measured mount persistence (F4, 2026-12-02) ------------------------------------------------
// The NVS record keeps only installation geometry: four integers, no map, no motion state.
// A record that fails the same range rules as a live write is rejected whole (never half-applied).
// Its own namespace, so a mount write can never touch, migrate or erase mibot-cal / mibot-deg.
static Preferences fm1828MountNvs;
static bool fm1828MountNvsOpen = false;
static constexpr const char* kMountNvsNamespace = "mibot-lmap";
static constexpr const char* kMountNvsKey = "mount-v1";

static bool fm1828LocalMapSaveMountToNvs(const fm1828map::Mount& mount) {
  fm1828mount::Record record{};
  if (!fm1828mount::makeRecord(mount, record)) return false;
  if (!fm1828MountNvsOpen)
    fm1828MountNvsOpen = fm1828MountNvs.begin(kMountNvsNamespace, false);
  if (!fm1828MountNvsOpen) return false;
  if (fm1828MountNvs.putBytes(kMountNvsKey, &record, sizeof record) != sizeof record) return false;
  // A successful put is not proof the record loads: read the stored bytes back.
  fm1828mount::Record readback{};
  return fm1828MountNvs.getBytes(kMountNvsKey, &readback, sizeof readback) == sizeof readback &&
      !memcmp(&readback, &record, sizeof record);
}
static bool fm1828LocalMapLoadMountFromNvs(fm1828map::Mount& mount, bool& rejected) {
  rejected = false;
  if (!fm1828MountNvsOpen)
    fm1828MountNvsOpen = fm1828MountNvs.begin(kMountNvsNamespace, false);
  if (!fm1828MountNvsOpen || !fm1828MountNvs.isKey(kMountNvsKey)) return false;
  if (fm1828MountNvs.getBytesLength(kMountNvsKey) != sizeof(fm1828mount::Record)) {
    rejected = true;
    return false;
  }
  fm1828mount::Record record{};
  if (fm1828MountNvs.getBytes(kMountNvsKey, &record, sizeof record) != sizeof record ||
      !fm1828mount::fromRecord(record, mount)) {
    rejected = true;
    return false;
  }
  return true;
}

static void fm1828LocalMapInit() {
  if (!espLaserMapLock) espLaserMapLock = xSemaphoreCreateMutex();
  // Called once from setup(), before the loop can integrate or HTTP can be served.
  if (!espLaserGrid) {
    void* mem = heap_caps_malloc(sizeof(fm1828map::LocalGrid), MALLOC_CAP_SPIRAM);
    if (mem) espLaserGrid = new (mem) fm1828map::LocalGrid();
  }
  if (!espLaserFrozen)
    espLaserFrozen = static_cast<int8_t*>(
        heap_caps_malloc(fm1828map::kCells, MALLOC_CAP_SPIRAM));
  if (!espLaserHttpFrozen)
    espLaserHttpFrozen = static_cast<int8_t*>(
        heap_caps_malloc(fm1828map::kCells, MALLOC_CAP_SPIRAM));
  if (!espLaserGrid || !espLaserFrozen || !espLaserHttpFrozen)
    logEvent("LIDAR_MAP_PSRAM_FAIL", 0);
  // Restore the measured mount before anything can integrate or serve a snapshot. The start
  // request and the sweep gates still stay closed, so this is not an automatic motion/mapping
  // permission - it only removes the "set it over USB after every boot" step.
  bool rejected = false;
  fm1828map::Mount stored{};
  if (fm1828LocalMapLoadMountFromNvs(stored, rejected)) {
    espLaserMount = stored;
    ++espLaserConfigRevision;
    logEvent("MOUNT_LOADED_NVS", 0);
  } else if (rejected) {
    logEvent("MOUNT_RECORD_REJECTED", 1);
  }
}
static void fm1828MapRevisionBump() {
  ++espLaserMapRevision;
  if (!espLaserMapRevision) ++espLaserMapRevision;
}
static void fm1828LocalMapReset(uint32_t origin) {
  if (!espLaserGrid) return;
  if (espLaserMapLock) xSemaphoreTake(espLaserMapLock, portMAX_DELAY);
  espLaserGrid->reset(origin);
  espLaserFrozenValid = false;
  espLaserLastMappedRev = 0;
  fm1828MapRevisionBump();
  // WP-D2: every evidence reset is a new session for the map header. This is the single place
  // LIDARSTART / LIDARSTOP / a new ODOM origin / a mount change all pass through, so the counter
  // needs no second write path and can never disagree with the grid it describes.
  ++espLaserOriginEpoch;
  if (!espLaserOriginEpoch) ++espLaserOriginEpoch;
  if (espLaserMapLock) xSemaphoreGive(espLaserMapLock);
  // Local laser guard must reject old scan evidence after any geometry or
  // ODOM reset, even if the actual U1 command does not stop the sensor.
  fm1828GuardInvalidate();
}
static void fm1828LocalMapForgetMount() {
  // LMAPOFF only: drop the RAM mount for this session. The NVS record is deliberately kept, so
  // "disable mapping now" never destroys a measured calibration (a later boot restores it unless
  // LMAPOFF is sent again). LIDARSTART / LIDARSTOP / an ODOM origin change must NOT call this.
  fm1828LocalMapReset(0);
  if (espLaserMapLock) xSemaphoreTake(espLaserMapLock, portMAX_DELAY);
  espLaserMount = fm1828map::Mount{};
  ++espLaserConfigRevision;
  if (espLaserMapLock) xSemaphoreGive(espLaserMapLock);
}
static void fm1828LocalMapTick(uint32_t origin, uint32_t now) {
  if (!espLaserGrid) return;
  if (!espLaserMount.valid() || !fm1828StartRequested ||
      !fm1828Preview.fresh(now) ||
      !fm1828Preview.revolutions()) return;
  const uint32_t revolution = fm1828Preview.revolutions();
  if (origin == espLaserGrid->stats().originId &&
      revolution <= espLaserLastMappedRev) return;
  // When an origin changes during the short ODOM copy, discard this scan.
  mibotodom::State pose{};
  xSemaphoreTake(mutex,portMAX_DELAY);
  pose=odometry.state();
  xSemaphoreGive(mutex);
  if (origin != pose.originId || origin != fm1828BoundOrigin) return;
  fm1828map::Scan scan{};
  scan.originId = origin;
  scan.revolution = revolution;
  scan.capturedAtMs = fm1828Preview.completedAtMs();
  for (unsigned sector=0;sector<fm1828map::kRays;++sector)
    scan.mm[sector]=fm1828Preview.mm(sector,now);
  fm1828map::Pose odom{};
  odom.valid=pose.valid && pose.initialized;
  odom.originId=pose.originId;
  odom.atMs=pose.atMs;
  odom.xMm=pose.xMm; odom.yMm=pose.yMm;
  odom.headingDeg=pose.headingDeg;
  odom.linearMmS=pose.linearMmS; odom.angularDps=pose.angularDps;
  // Only retry when a new revolution arrives, never spin on one cached scan.
  espLaserLastMappedRev=revolution;
  if (espLaserMapLock) xSemaphoreTake(espLaserMapLock, portMAX_DELAY);
  const bool integrated=espLaserGrid->integrate(scan,odom,espLaserMount,now);
  if (integrated) fm1828MapRevisionBump();
  if (espLaserMapLock) xSemaphoreGive(espLaserMapLock);
}

// The single write path for installation geometry: USB U1 LMAPCFG and POST
// /api/lidar/map/config both land here, on the same espLaserMount/espLaserConfigRevision pair,
// under the map mutex. Last accepted write wins.
//
// Allowed before the laser is started: the mount is geometry, not a sensor command, and requiring
// LIDARSTART first is exactly what made a Wi-Fi-only setup impossible (F4). A successful write
// resets the evidence grid and its counters, drops the cached revolution and persists the record,
// so the next genuinely completed sweep is integrated with the new geometry.
static bool fm1828LocalMapSetMount(long forwardMm,long leftMm,long yawMilliDeg,
                                   long direction,const char*& reason,
                                   bool* persistedOut=nullptr) {
  if (!espLaserGrid || !espLaserFrozen) {reason="MAP_PSRAM_UNAVAILABLE";return false;}
  bool persisted=false;
  if (espLaserMapLock) xSemaphoreTake(espLaserMapLock, portMAX_DELAY);
  const bool accepted=fm1828mount::apply(espLaserMount,espLaserConfigRevision,
      forwardMm,leftMm,yawMilliDeg,int(direction),reason);
  // Saved under the same lock so two writers cannot leave NVS holding the earlier request.
  if (accepted) persisted=fm1828LocalMapSaveMountToNvs(espLaserMount);
  if (espLaserMapLock) xSemaphoreGive(espLaserMapLock);
  if (persistedOut) *persistedOut=persisted;
  if (!accepted) return false;
  // The operator is providing already measured coordinates; software cannot prove calibration from
  // pretty-looking numbers. This is not motion permission.
  reason=persisted?"MOUNT_RECEIVED_UNVERIFIED_BY_ESP":"MOUNT_ACCEPTED_RAM_ONLY_NVS_FAIL";
  if (!persisted) logEvent("MOUNT_NVS_SAVE_FAIL",1);
  else logEvent("MOUNT_CONFIG_ACCEPTED",0);
  fm1828LocalMapReset(fm1828ReadOdomOrigin());
  // The previously cached sweep predates this calibration message; require the next genuinely
  // completed revolution before mapping.
  espLaserLastMappedRev=fm1828Preview.revolutions();
  return true;
}
// Diagnostic snapshot of every input the readiness rule uses, so a client can tell the five
// possible causes apart instead of seeing only MAP_UNAVAILABLE (F4, 2026-12-01).
static void fm1828LocalMapInfoSnapshot(fm1828mount::Info& info,uint32_t now) {
  fm1828map::Stats st{};
  if (espLaserMapLock) xSemaphoreTake(espLaserMapLock,portMAX_DELAY);
  if (espLaserGrid) st=espLaserGrid->stats();
  info.configured=espLaserMount.valid();
  info.forwardMm=espLaserMount.forwardMm;
  info.leftMm=espLaserMount.leftMm;
  info.yawMilliDeg=fm1828mount::yawMilliDegOf(espLaserMount);
  info.directionSign=espLaserMount.directionSign;
  if (espLaserMapLock) xSemaphoreGive(espLaserMapLock);
  info.startRequested=fm1828StartRequested;
  info.originId=st.originId;
  info.odomOriginId=fm1828ReadOdomOrigin();
  info.acceptedSweeps=st.acceptedSweeps;
  info.lastSweepAgeMs=st.acceptedSweeps?uint32_t(now-st.lastSweepAtMs):0;
}
// GET /api/lidar/map/info: read-only, writes nothing, never resets a grid or binds an origin.
static bool fm1828MapDiagnosticsJson(char* out,size_t cap,uint32_t boot,uint32_t now) {
  fm1828mount::Info info{};
  fm1828LocalMapInfoSnapshot(info,now);
  if (!espLaserGrid || !espLaserFrozen)
    return fm1828mount::formatInfo(out,cap,boot,true,"MAP_PSRAM_UNAVAILABLE",info);
  return fm1828mount::formatInfo(out,cap,boot,true,
      fm1828mount::ready(info)?nullptr:fm1828mount::readyReason(info),info);
}
static bool fm1828MapJsonInfo(char* out,size_t cap,uint32_t boot,
                             uint32_t now) {
  if (!espLaserGrid) {
    const int n=snprintf(out,cap,
      "{\"ok\":false,\"boot\":%lu,\"reason\":\"MAP_PSRAM_UNAVAILABLE\"}",
      (unsigned long)boot);
    return n>=0 && size_t(n)<cap;
  }
  const auto st=espLaserGrid->stats();
  const bool fresh=espLaserMount.valid() && fm1828StartRequested &&
      st.acceptedSweeps>0 && uint32_t(now-st.lastSweepAtMs)<=3000;
  const int n=snprintf(out,cap,
    "{\"ok\":true,\"device\":\"FM1828\",\"mode\":\"ESP_ODOM_LOCAL_GRID\","
    "\"boot\":%lu,\"originId\":%lu,\"configured\":%s,\"fresh\":%s,"
    "\"generation\":%lu,\"configRevision\":%lu,\"acceptedSweeps\":%lu,"
    "\"sweepAt\":%lu,\"ageMs\":%lu,\"width\":80,\"height\":80,"
    "\"resolutionMm\":100,\"frame\":\"LOCAL_RESET\","
    "\"free\":%u,\"blocked\":%u,\"skippedMoving\":%lu,"
    "\"skippedPose\":%lu,\"skippedGeometry\":%lu,"
    "\"skippedDuplicate\":%lu,\"navigationAuthority\":false}",
    (unsigned long)boot,(unsigned long)st.originId,
    espLaserMount.valid()?"true":"false",fresh?"true":"false",
    (unsigned long)st.generation,(unsigned long)espLaserConfigRevision,
    (unsigned long)st.acceptedSweeps,(unsigned long)st.lastSweepAtMs,
    (unsigned long)(st.acceptedSweeps?uint32_t(now-st.lastSweepAtMs):0),
    st.freeCells,st.blockedCells,(unsigned long)st.skippedMoving,
    (unsigned long)st.skippedPose,(unsigned long)st.skippedGeometry,
    (unsigned long)st.skippedDuplicate);
  return n>=0 && size_t(n)<cap;
}
static bool fm1828MapBegin(char* out,size_t cap,uint32_t boot,uint32_t now) {
  const uint32_t origin=fm1828ReadOdomOrigin();
  if (!espLaserGrid || !espLaserFrozen) {
    espLaserFrozenValid=false;
    const int n=snprintf(out,cap,
      "{\"ok\":false,\"boot\":%lu,\"reason\":\"MAP_PSRAM_UNAVAILABLE\"}",
      (unsigned long)boot);
    return n>=0 && size_t(n)<cap;
  }
  const auto st=espLaserGrid->stats();
  if (!espLaserMount.valid() || !fm1828StartRequested ||
      st.originId!=origin || !st.acceptedSweeps ||
      uint32_t(now-st.lastSweepAtMs)>3000) {
    espLaserFrozenValid=false;
    const int n=snprintf(out,cap,
      "{\"ok\":false,\"boot\":%lu,\"reason\":\"MAP_UNAVAILABLE_OR_STALE\"}",
      (unsigned long)boot);
    return n>=0 && size_t(n)<cap;
  }
  espLaserGrid->copyEvidence(espLaserFrozen,fm1828map::kCells);
  espLaserFrozenOrigin=st.originId;
  espLaserFrozenGeneration=st.generation;
  espLaserFrozenConfigRevision=espLaserConfigRevision;
  espLaserFrozenSweepAt=st.lastSweepAtMs;
  espLaserFrozenAt=now;
  ++espLaserFrozenToken;
  if (!espLaserFrozenToken) ++espLaserFrozenToken;
  espLaserFrozenValid=true;
  const int n=snprintf(out,cap,
    "{\"ok\":true,\"boot\":%lu,\"originId\":%lu,\"token\":%lu,"
    "\"generation\":%lu,\"configRevision\":%lu,\"sweepAt\":%lu,"
    "\"ageMs\":%lu,\"width\":80,\"height\":80,\"resolutionMm\":100,"
    "\"pages\":8,\"encoding\":\"ASCII_0_UNKNOWN_1_RAY_FREE_2_HIT\"}",
    (unsigned long)boot,(unsigned long)espLaserFrozenOrigin,
    (unsigned long)espLaserFrozenToken,
    (unsigned long)espLaserFrozenGeneration,
    (unsigned long)espLaserFrozenConfigRevision,
    (unsigned long)espLaserFrozenSweepAt,
    (unsigned long)uint32_t(now-espLaserFrozenSweepAt));
  return n>=0 && size_t(n)<cap;
}
static bool fm1828MapPage(char* out,size_t cap,uint32_t boot,uint32_t token,
                          unsigned page,uint32_t now) {
  const uint32_t origin=fm1828ReadOdomOrigin();
  if (!espLaserFrozen || !espLaserFrozenValid || token!=espLaserFrozenToken ||
      page>=fm1828map::kPages ||
      origin!=espLaserFrozenOrigin ||
      espLaserConfigRevision!=espLaserFrozenConfigRevision ||
      uint32_t(now-espLaserFrozenAt)>12000) {
    const int n=snprintf(out,cap,
      "{\"ok\":false,\"boot\":%lu,\"reason\":\"MAP_SNAPSHOT_CHANGED_OR_EXPIRED\"}",
      (unsigned long)boot);
    return n>=0 && size_t(n)<cap;
  }
  int used=snprintf(out,cap,
    "{\"ok\":true,\"boot\":%lu,\"originId\":%lu,\"token\":%lu,"
    "\"generation\":%lu,\"configRevision\":%lu,\"page\":%u,\"rows\":[",
    (unsigned long)boot,(unsigned long)espLaserFrozenOrigin,
    (unsigned long)token,(unsigned long)espLaserFrozenGeneration,
    (unsigned long)espLaserFrozenConfigRevision,page);
  if (used<0 || size_t(used)>=cap) return false;
  for(unsigned row=0;row<fm1828map::kPageRows;++row) {
    if (size_t(used)+fm1828map::kSide+8>=cap) return false;
    if (row) out[used++]=',';
    out[used++]='"';
    for(unsigned col=0;col<fm1828map::kSide;++col) {
      const unsigned index=(page*fm1828map::kPageRows+row)*
          fm1828map::kSide+col;
      out[used++]=char('0'+fm1828map::LocalGrid::classify(
          espLaserFrozen[index]));
    }
    out[used++]='"';
  }
  return snprintf(out+used,cap-size_t(used),"]}")==2;
}

// ---- GET /api/lidar/map: read-only LIDAR-MAP/1 snapshot -------------------------------------
// WP-D2: two separate states.
//   gridValid = a grid exists for this session. Measured mount + at least one accepted sweep, and
//               the grid must still be in the CURRENT ODOM origin (an old-origin grid is a
//               different frame, not last-known evidence for this one). This term is not about
//               freshness; it was already part of the pre-WP-D2 gate and is kept so a grid from a
//               previous origin is never published as this session's map.
//   scanFresh = age of the last accepted sweep <= 3000 ms. Staleness no longer closes the route:
//               gridValid && !scanFresh still answers with the last grid, scanFresh:false and the
//               counters that explain it.
// MAP_UNAVAILABLE therefore remains the answer only when gridValid is false. The 3000 ms
// navigation gate itself is unchanged and lives on the App side.
// The 6,400-byte copy is taken under the map mutex; the caller then streams it without holding
// the lock. No motion/motor state is read or written here.
static bool fm1828MapHttpSnapshot(lidarmaphttp::View& view, uint32_t now) {
  if (!espLaserMapLock || !espLaserGrid || !espLaserHttpFrozen) return false;
  const uint32_t origin=fm1828ReadOdomOrigin();
  xSemaphoreTake(espLaserMapLock,portMAX_DELAY);
  const fm1828map::Stats st=espLaserGrid->stats();
  const uint32_t scanAgeMs=st.acceptedSweeps?uint32_t(now-st.lastSweepAtMs):0;
  const bool gridValid=lidarmaphttp::isGridValid(espLaserMount.valid(),st.acceptedSweeps) &&
      st.originId==origin;
  if (gridValid) {
    espLaserGrid->copyEvidence(espLaserHttpFrozen,fm1828map::kCells);
    view.boot=encoderBoot;
    view.rev=espLaserMapRevision;
    view.originId=st.originId;
    view.width=fm1828map::kSide;
    view.height=fm1828map::kSide;
    view.resolutionMm=fm1828map::kResolutionMm;
    view.configured=espLaserMount.valid();
    // `fresh` and `scanFresh` carry the same answer: the first key is frozen in the App parser,
    // the second is the WP-D2 name. Never let them disagree.
    view.scanFresh=lidarmaphttp::isScanFresh(scanAgeMs);
    view.fresh=view.scanFresh;
    view.recovered=false;
    view.freeCells=st.freeCells;
    view.blockedCells=st.blockedCells;
    view.sweepAtMs=st.lastSweepAtMs;
    view.ageMs=scanAgeMs;
    view.scanAgeMs=scanAgeMs;
    view.acceptedSweeps=st.acceptedSweeps;
    view.originEpoch=espLaserOriginEpoch;
    // The grid is already in the ODOM LOCAL_RESET frame; no rotation offset exists.
    view.frameRotationDeg=0.0f;
    view.mountValid=espLaserMount.valid();
    view.mountForwardMm=espLaserMount.forwardMm;
    view.mountLeftMm=espLaserMount.leftMm;
    view.mountYawDeg=espLaserMount.yawDeg;
    view.mountDirectionSign=espLaserMount.directionSign;
  }
  xSemaphoreGive(espLaserMapLock);
  return gridValid;
}
static char fm1828MapHttpCell(unsigned row,unsigned col) {
  if (row>=fm1828map::kSide || col>=fm1828map::kSide || !espLaserHttpFrozen)
    return '0';
  return lidarmaphttp::cellChar(fm1828map::LocalGrid::classify(
      espLaserHttpFrozen[row*fm1828map::kSide+col]));
}
#else
static void fm1828LocalMapInit() {}
static void fm1828LocalMapReset(uint32_t) {}
static void fm1828LocalMapForgetMount() {}
static void fm1828LocalMapTick(uint32_t,uint32_t) {}
static bool fm1828MapHttpSnapshot(lidarmaphttp::View&,uint32_t) {return false;}
static char fm1828MapHttpCell(unsigned,unsigned) {return '0';}
static bool fm1828LocalMapSetMount(long,long,long,long,const char*& reason,bool* =nullptr) {
  reason="LIDAR_DISABLED_AT_BUILD";return false;
}
static void fm1828LocalMapInfoSnapshot(fm1828mount::Info&,uint32_t) {}
static bool fm1828MapDiagnosticsJson(char* out,size_t cap,uint32_t boot,uint32_t) {
  fm1828mount::Info info{};
  return fm1828mount::formatInfo(out,cap,boot,true,"BUILD_DISABLED",info);
}
static bool fm1828MapJsonInfo(char* out,size_t cap,uint32_t boot,uint32_t) {
  const int n=snprintf(out,cap,
    "{\"ok\":true,\"boot\":%lu,\"configured\":false,"
    "\"fresh\":false,\"reason\":\"BUILD_DISABLED\"}",(unsigned long)boot);
  return n>=0&&size_t(n)<cap;
}
static bool fm1828MapBegin(char* out,size_t cap,uint32_t boot,uint32_t) {
  const int n=snprintf(out,cap,
    "{\"ok\":false,\"boot\":%lu,\"reason\":\"BUILD_DISABLED\"}",
    (unsigned long)boot);
  return n>=0&&size_t(n)<cap;
}
static bool fm1828MapPage(char* out,size_t cap,uint32_t boot,uint32_t,
                          unsigned,uint32_t) {
  const int n=snprintf(out,cap,
    "{\"ok\":false,\"boot\":%lu,\"reason\":\"BUILD_DISABLED\"}",
    (unsigned long)boot);
  return n>=0&&size_t(n)<cap;
}
#endif
