// Pins the BLE link-security policy behind the 2026-11-26 bond-loss report.
//
// The failure was not "pairing failed": the phone logged le_authenticated=T with
// le_linkkey_known=F, i.e. encrypted and authenticated but with no stored key, while
// a second pairing request (the ESP's connect-time SMP) was never answered. These
// cases lock in that a link without a stored key is never counted as secure, and
// that the shipped firmware does not start SMP on its own at connect.

#include "../motor_bench/BleSecurityPolicy.h"
#include <cstdio>

using namespace mibotble;

static unsigned checks = 0;
static unsigned failed = 0;

static void expect(bool condition, const char* what) {
  ++checks;
  if (!condition) {
    ++failed;
    std::printf("FAIL %s\n", what);
  }
}

int main() {
  // 1. The exact observed state: encrypted + authenticated, no stored key.
  expect(!linkSecure(true, true, false), "authenticated without bond is not secure");
  // 2. Plaintext link.
  expect(!linkSecure(false, false, false), "plaintext link is not secure");
  // 3. Partial combinations: any missing flag must fail closed.
  expect(!linkSecure(true, false, false), "encrypted-only link is not secure");
  expect(!linkSecure(true, false, true), "bonded without authentication is not secure");
  expect(!linkSecure(false, true, true), "authenticated+bonded without encryption is not secure");
  // 4. Only the full triple counts as secure.
  expect(linkSecure(true, true, true), "encrypted+authenticated+bonded is secure");
  // 5. Shipped policy: no SMP at connect; the App's createBond is the initiator.
  expect(!forceSecurityOnConnect(kPeerDrivenSecurity), "connect-time SMP must stay off");
  // 6. The helper still gates a peripheral-driven policy, so 5 is a choice, not a no-op.
  expect(forceSecurityOnConnect(false), "a non-peer-driven policy would force SMP");
  // 7. Exhaustive: every flag combination equals a plain AND.
  for (int mask = 0; mask < 8; ++mask) {
    const bool encrypted = (mask & 1) != 0;
    const bool authenticated = (mask & 2) != 0;
    const bool bonded = (mask & 4) != 0;
    ++checks;
    if (linkSecure(encrypted, authenticated, bonded) != (encrypted && authenticated && bonded)) {
      ++failed;
      std::printf("FAIL mask=%d\n", mask);
    }
  }

  std::printf("ble-security-policy %s checks=%u\n", failed ? "FAIL" : "PASS", checks);
  return failed ? 1 : 0;
}
