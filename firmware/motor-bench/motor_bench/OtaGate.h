#pragma once
// B4-12: the OTA interlock, as a pure decision so the host test pins it.
//
// This is the code gate that must be closed before a single byte is written to the update partition.
// Some of the original audit's requirements are not implementable on this board and are listed as
// open in the result report (signed image verification beyond the request's SHA-256, and a
// controlled shutdown on pack collapse); what is here is the part the firmware can actually enforce.
#include <stdint.h>
#include <math.h>

namespace otagate {
struct Inputs {
  bool uploadActive = false;          // a second POST arrived while one is writing
  bool motionOrOwnerActive = false;   // any live output, armed owner, or retained session
  bool voltageFresh = false;          // INA226 sample is live (<= 1 s)
  bool voltageValid = false;
  float busV = NAN;
};
// A flash write needs the pack to survive the whole upload. The documented 3S pack is ~9..12.6 V;
// 6.6 V is the conservative first-pass floor (2.2 V/cell) and is to be re-derived from a real
// upload run. An unknown voltage is allowed on purpose: OTA must remain possible on a board whose
// INA226 is absent, and this is not a motion-safety gate.
static constexpr float kMinUploadBusV = 6.6f;
static constexpr const char* kOk = "NONE";
inline const char* check(const Inputs& in) {
  if (in.uploadActive) return "OTA_BUSY";
  if (in.motionOrOwnerActive) return "OTA_MOTION_OR_OWNER_ACTIVE";
  if (in.voltageFresh && in.voltageValid && isfinite(in.busV) && in.busV < kMinUploadBusV)
    return "OTA_BATTERY_LOW";
  return kOk;
}
}  // namespace otagate
