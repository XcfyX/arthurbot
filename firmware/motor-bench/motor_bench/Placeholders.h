#pragma once
// B4c-15: one place for the values that are still estimates rather than measurements.
//
// These numbers have been repeated in Config.h, MotionParams.h and the bench scripts. Repeating a
// placeholder in several files is how a "temporary" estimate starts to look like a calibration:
// one copy gets edited, another does not, and the difference is invisible. This header is the
// single declaration; every consumer includes it and no new value is invented here.
//
// Provenance:
//   * CPR 2800 = 7 PPR * 4 edges * 100:1 gearbox (datasheet arithmetic, never hand-measured);
//   * wheel diameter 43 mm = unreplaced placeholder; the 2026-10-27 owner report says the real
//     wheel does not match it;
//   * track width 146 mm = placeholder, no pose/navigation claim;
//   * COUNTS_PER_MM 19.7104 is the bench transport constant used by the 2026-10-28 evidence set,
//     consistent with ~45.2 mm effective diameter at CPR 2800 - still not a caliper measurement.
// Calibration entry point: docs/MOTION_CALIBRATION.md (CALWHEEL at the bench).
namespace placeholders {
constexpr float kWheelDiameterM = 0.043f;   // UNVERIFIED
constexpr float kTrackWidthM = 0.146f;      // UNVERIFIED
constexpr unsigned kCpr = 2800;             // datasheet-derived, not hand-measured
constexpr float kCountsPerMm = 19.7104f;    // evidence-set transport constant
constexpr const char* kSource = "DATASHEET_PLACEHOLDER_NOT_MEASURED";
constexpr const char* kCalibrationDoc = "docs/MOTION_CALIBRATION.md";
}  // namespace placeholders
