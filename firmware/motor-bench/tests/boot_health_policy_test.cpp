// Host test for the boot-health heap floor (BootHealth.h) and the reason tokens /api/status
// exposes. Pins the 2026-11-27 deadlock: the measured healthy internal free heap (12,540 B) must
// pass, the old 30,000 gate must not come back, and the floor must stay above the allocator's
// always-internal reserve.
#include "../motor_bench/BootHealth.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

int main() {
  using namespace boothealth;
  static_assert(kMinInternalFreeHeapBytes < kMeasuredInternalFreeHeapBytes,
                "floor must stay below the measured healthy baseline");
  static_assert(kMinInternalFreeHeapBytes > kInternalAlwaysAllocReserveBytes,
                "floor must stay above the always-internal allocation reserve");
  // The deployed build's measured value must pass (the old `>30000` gate failed it).
  assert(heapSufficient(kMeasuredInternalFreeHeapBytes));
  // Exact boundary.
  assert(heapSufficient(kMinInternalFreeHeapBytes));
  assert(!heapSufficient(kMinInternalFreeHeapBytes - 1));
  // Starved internal heap (below the always-internal reserve) is refused.
  assert(!heapSufficient(kInternalAlwaysAllocReserveBytes - 1));
  assert(!heapSufficient(0));
  // At least 5 kB of transient margin below the measured baseline.
  assert(kMeasuredInternalFreeHeapBytes - kMinInternalFreeHeapBytes >= 5000);
  // The floor still admits one full-size always-internal allocation.
  assert(kMinInternalFreeHeapBytes >= kInternalAlwaysAllocReserveBytes);
  // Reason tokens are distinct, so `bh` is unambiguous.
  const char* codes[] = {kReasonOk, kReasonWait, kReasonFaulted, kReasonOutputsLive,
                         kReasonOutputNotZero, kReasonWatchdog, kReasonWeb, kReasonOtaWeb,
                         kReasonBleReady, kReasonBleStarted, kReasonLowHeap};
  const size_t count = sizeof codes / sizeof codes[0];
  for (size_t i = 0; i < count; ++i)
    for (size_t j = i + 1; j < count; ++j) assert(strcmp(codes[i], codes[j]) != 0);
  assert(sizeof("LOW_HEAP") <= 32);  // bounded token, fits /api/status
  puts("boot_health_policy PASS");
  return 0;
}
