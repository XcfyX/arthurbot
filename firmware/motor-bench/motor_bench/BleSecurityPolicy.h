#pragma once
// BLE link-security policy (2026-11-26).
//
// Why this header exists: the Mi9 timeline showed two pairing negotiations inside
// one connection. The App calls BluetoothDevice.createBond(); the ESP also started
// its own SMP at GATT connect (the BLEServer default). The second request was never
// answered, ended as HCI 0x66 (connection timeout), and the phone reported
// le_authenticated=T with le_linkkey_known=F - authenticated, never bonded - so the
// bond could not survive the disconnect and every retry repeated the cycle.
//
// Policy: the peer drives pairing. The ESP does not start SMP on its own at connect.
// All four characteristics keep READ_ENC/WRITE_AUTHEN, so an unencrypted access is
// still refused by the stack, and BLEServer can still start security on demand from
// its subscribe path while the link is unencrypted.
//
// Pure functions only: no NimBLE and no Arduino headers, so the host test can pin
// them without a board.

namespace mibotble {

// One definition of "this link is properly secured", shared by the BLE callbacks.
// All three flags are required: encrypted and authenticated without a stored key
// (bonded) is exactly the 2026-11-26 failure and must not count as secure.
inline bool linkSecure(bool encrypted, bool authenticated, bool bonded) {
  return encrypted && authenticated && bonded;
}

// The peer (the App's createBond) is the single pairing initiator.
constexpr bool kPeerDrivenSecurity = true;

// true -> BLESecurity::setForceAuthentication(true) -> SMP starts at connect.
constexpr bool forceSecurityOnConnect(bool peerDriven) { return !peerDriven; }

}  // namespace mibotble
