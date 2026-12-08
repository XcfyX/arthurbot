#pragma once
#include <stdint.h>
// B4-11: the gyro bias record carries a version and a checksum. The legacy 12-byte blob is still
// accepted (with a plausibility gate) so an already-calibrated board does not silently lose its bias;
// a corrupted record is rejected and reported instead of being used as a real measurement.
//
// This lives in a header because biasChecksum() takes the record by reference: the Arduino
// preprocessor splices generated prototypes above the sketch's first function definition and moves
// the sketch's opening declarations below them, so a record type defined in motor_bench.ino itself
// is not visible to that prototype.
struct StoredBias {uint32_t version;float dps[3];uint32_t checksum;};
