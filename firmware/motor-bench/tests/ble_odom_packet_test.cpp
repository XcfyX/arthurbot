#include "../motor_bench/BleOdomPacket.h"
#include <cassert>
#include <cmath>
#include <cstdio>
using namespace mibotbleodom;
static uint32_t read32(const uint8_t* p) {
  return uint32_t(p[0])|uint32_t(p[1])<<8|uint32_t(p[2])<<16|uint32_t(p[3])<<24;
}
static float readF32(const uint8_t* p) {
  uint32_t raw=read32(p);float x=0;memcpy(&x,&raw,sizeof x);return x;
}
int main() {
  static_assert(kPacketBytes==36,"BLE ODOM payload must fit one GATT notification");
  Snapshot state{456,7,9,1000,1010,12.5f,-4.0f,90.25f,true,true};
  uint8_t wire[kPacketBytes]{};
  encode(wire,state);
  assert(wire[0]==0x9b && wire[1]==1 && wire[2]==3 && wire[3]==0);
  assert(read32(wire+4)==456 && read32(wire+8)==7 && read32(wire+12)==9);
  assert(read32(wire+16)==1000 && read32(wire+20)==1010);
  assert(readF32(wire+24)==12.5f && readF32(wire+28)==-4.0f && readF32(wire+32)==90.25f);
  state.valid=false;encode(wire,state);
  assert(wire[2]==2 && readF32(wire+24)==0 && readF32(wire+32)==0);
  puts("ble_odom_packet PASS");
}
