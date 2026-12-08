#pragma once
#include "Config.h"
#include "ImuMPU6050.h"

// P7 (2026-11-25): the 300 ms output-cut rule shared by the sketch's imuReady()/imuRead() and the
// host test. Keeping it here, instead of duplicating the expression in the sketch and again in the
// test, is what makes tests/sensor_threshold_test.cpp read the production predicate rather than a
// copy of it. `atMs == 0` is "no sample stamped yet": the driver sets valid together with a sampled
// timestamp, but the first frame can legitimately be stamped at millis()==0, and an unstamped frame
// must never be treated as fresh.
namespace imumpu {

inline bool frameUsable(const Sample& sample, uint32_t nowMs) {
  return sample.valid && sample.atMs != 0 && uint32_t(nowMs - sample.atMs) <= IMU_STALE_MS;
}

}  // namespace imumpu
