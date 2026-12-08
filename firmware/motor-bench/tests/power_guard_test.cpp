// B4c-09: a sustained power collapse has one controlled stop path; a dip does not.
#include "../motor_bench/PowerGuard.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>

int main() {
  powerguard::Limits lim;
  lim.minV = 6.0f;
  lim.releaseV = 6.3f;
  lim.holdMs = 1000;
  lim.recoverMs = 500;
  powerguard::Guard g(lim);
  // A single low frame and a short dip are not a collapse.
  assert(!g.update(true, 5.6f, 100));
  assert(!g.update(true, 5.6f, 700));
  assert(!g.update(true, 6.2f, 1200));   // recovered before the hold elapsed
  assert(g.armed());
  // Invalid / NaN voltage resets the window rather than counting as a low reading.
  assert(!g.update(false, NAN, 2000));
  assert(!g.update(true, NAN, 2100));
  // A continuous low run trips exactly once.
  assert(!g.update(true, 5.7f, 3000));
  assert(g.update(true, 5.7f, 4100));
  assert(!g.armed());
  assert(!g.update(true, 5.7f, 9000));   // already tripped, no repeated stop request
  // Hysteresis: a value between min and release is not a recovery.
  assert(!g.update(true, 6.15f, 9500));
  assert(!g.armed());
  // A stable recovery re-arms, and a later collapse can trip again.
  assert(!g.update(true, 6.5f, 10000));
  assert(!g.update(true, 6.5f, 10500));
  assert(g.armed());
  assert(g.update(true, 5.5f, 12000) == false);
  assert(g.update(true, 5.5f, 13100));
  puts("PASS: power guard ignores dips, trips once on a sustained collapse, and re-arms on recovery");
  return 0;
}
