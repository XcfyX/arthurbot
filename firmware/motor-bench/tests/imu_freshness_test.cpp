// #537: edge coverage for the production IMU freshness predicate.
//
// The rule lives in firmware/motor-bench/motor_bench/ImuFreshness.h as
// `imumpu::frameUsable(sample, nowMs)` (sample.valid && sample.atMs != 0 && age <= IMU_STALE_MS),
// and the sketch's imuReady()/imuRead() call exactly that function. The existing
// sensor_threshold_test already pins one 300/301 boundary pair; this suite drives the edges that
// pair does not:
//   * exactly IMU_STALE_MS at more than one epoch, and one millisecond past it;
//   * the millis() wrap, including the wrap boundary itself, a stamp at 0xFFFFFFFF, and a stamp
//     whose +300 ms lands exactly on 0;
//   * a timestamp ahead of the clock (unsigned age is huge, not negative-small), by 1 ms and by
//     half the range;
//   * an invalid sample at fresh, boundary and stale ages;
//   * atMs == 0 ("never stamped") at every clock value, with valid true and false.
//
// Only the header is exercised; no device, no PCNT, no I2C. A change to the production predicate
// reddens this suite. A failure here is a real defect report, not a reason to edit the test.

#include "../motor_bench/ImuFreshness.h"

#include <assert.h>
#include <stdio.h>

namespace {

// A frame stamped `atMs` and read at `nowMs`, using the real production predicate.
bool usableAt(uint32_t atMs, uint32_t nowMs, bool valid = true) {
  imumpu::Sample sample;
  sample.valid = valid;
  sample.atMs = atMs;
  return imumpu::frameUsable(sample, nowMs);
}

void exactWindowAtTwoEpochs() {
  // The same rule must hold at any epoch, not only the 1000/1300 pair the other suite pins.
  assert(usableAt(5000, 5000 + IMU_STALE_MS));
  assert(!usableAt(5000, 5000 + IMU_STALE_MS + 1));
  assert(usableAt(5000, 5000));                     // age 0 is fresh
  assert(usableAt(0x10000u, 0x10000u + IMU_STALE_MS));
  assert(!usableAt(0x10000u, 0x10000u + IMU_STALE_MS + 1));
  puts("PASS IMU freshness: exactly IMU_STALE_MS is usable, +1 ms is cut (two epochs)");
}

void millisecondClockWrap() {
  // millis() is monotonic modulo 2^32. A frame stamped just before the wrap stays usable across
  // it, and the boundary arithmetic survives the wrap: age is the unsigned difference, not a
  // comparison of the two raw values.
  const uint32_t beforeWrap = 0xFFFFFFF0u;          // 16 ms before the wrap
  assert(usableAt(beforeWrap, uint32_t(beforeWrap + IMU_STALE_MS - 1)));
  assert(usableAt(beforeWrap, uint32_t(beforeWrap + IMU_STALE_MS)));          // exactly 300 ms
  assert(!usableAt(beforeWrap, uint32_t(beforeWrap + IMU_STALE_MS + 1)));

  // A frame stamped at the last millisecond of the range: 1 ms old across the wrap, and 301 ms one
  // millisecond past the boundary. 0xFFFFFFFF is a real stamp; only 0 means "never stamped".
  assert(usableAt(0xFFFFFFFFu, 0));
  assert(!usableAt(0xFFFFFFFFu, uint32_t(IMU_STALE_MS + 1)));

  // The boundary landing exactly on the wrap instant: stamped 300 ms before millis() rolls over
  // and read at 0. One millisecond later (stamp 299 ms before the wrap) the same read is stale.
  const uint32_t wrapsToZero = uint32_t(0u - IMU_STALE_MS);   // 0xFFFFFED4
  assert(usableAt(wrapsToZero, 0));
  assert(usableAt(uint32_t(wrapsToZero + 1), 0));
  assert(!usableAt(uint32_t(wrapsToZero - 1), 0));

  // Same boundary with the stamp at the last representable millisecond, read before the wrap so
  // only the stamp is extreme: age 300 is usable, age 301 is cut.
  assert(usableAt(0xFFFFFFFFu, IMU_STALE_MS - 1));
  assert(!usableAt(0xFFFFFFFFu, IMU_STALE_MS));

  // Wrap with a small age: stamped at 1 ms before the wrap, read 100 ms after it.
  assert(usableAt(0xFFFFFFFFu, 99));
  assert(usableAt(0xFFFFFFFEu, 0));
  puts("PASS IMU freshness: 32-bit wrap keeps the 300 ms boundary (incl. stamp 0xFFFFFFFF)");
}

void clockAheadOfStampIsStale() {
  // A timestamp ahead of the clock is not fresh. The unsigned subtraction turns it into a huge
  // age, so this must read as stale rather than as a small negative number.
  assert(!usableAt(1000, 999));
  assert(!usableAt(1000, 1));
  assert(!usableAt(0x80000000u, 0x7FFFFFFFu));

  // One millisecond ahead is already the largest possible unsigned age, so it is stale even at
  // the wrap, where the raw values are on opposite ends of the range. There is no small-negative
  // path in the predicate.
  assert(!usableAt(2, 1));
  assert(!usableAt(0xFFFFFF00u, 0xFFFFFEFFu));

  // Half the range ahead is still stale: the predicate only ever compares an unsigned age, never
  // a signed difference, so 2^31 ms ahead cannot masquerade as a fresh frame.
  assert(!usableAt(0x10u, 0x80000010u));
  puts("PASS IMU freshness: a future stamp reads stale, not fresh");
}

void invalidAndUnstampedFrames() {
  // An invalid sample stays unusable at every age, including a fresh one: `valid` is not implied
  // by a recent timestamp.
  assert(!usableAt(1000, 1000, false));
  assert(!usableAt(1000, 1000 + IMU_STALE_MS, false));
  assert(!usableAt(1000, 1000 + IMU_STALE_MS + 1, false));
  // `valid` wins over any timestamp, including a fresh age on an extreme stamp.
  assert(!usableAt(0xFFFFFFFFu, 0xFFFFFFFFu, false));

  // atMs == 0 is "no sample stamped yet", never fresh, even at millis() == 0 and even when a
  // caller set valid by mistake. A real frame stamped at millis()==0 is therefore dropped for
  // that one read (ImuFreshness.h states this explicitly); the mark is only read once, so the
  // conservative side is a single missed 5 ms sample, not a stalled output.
  assert(!usableAt(0, 0));
  assert(!usableAt(0, IMU_STALE_MS));
  assert(!usableAt(0, 0xFFFFFFFFu));
  assert(!usableAt(0, 0, false));
  puts("PASS IMU freshness: invalid samples and atMs==0 are never fresh");
}

}  // namespace

int main() {
  exactWindowAtTwoEpochs();
  millisecondClockWrap();
  clockAheadOfStampIsStale();
  invalidAndUnstampedFrames();
  puts("IMU freshness edge suite OK (production imumpu::frameUsable)");
  return 0;
}
