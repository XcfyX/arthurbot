#pragma once
// Compact ESP-origin BLE ODOM Notify v1. Transport only; uses the existing odometry estimator.
// 36 bytes, little-endian: magic,version,flags,reserved, boot,origin,seq,
// sampledAtMs,emittedAtMs, xMm,yMm,headingDeg (the last three are IEEE754 f32).
#include <stdint.h>
#include <stddef.h>
#include <string.h>

namespace mibotbleodom {
static constexpr size_t kPacketBytes=36;
static constexpr uint8_t kMagic=0x9b;
static constexpr uint8_t kVersion=1;
static constexpr uint8_t kValid=0x01;
static constexpr uint8_t kImuUsed=0x02;
struct Snapshot {
    uint32_t boot, originId, sequence, sampledAtMs, emittedAtMs;
    float xMm, yMm, headingDeg;
    bool valid, imuUsed;
};
inline void putU32(uint8_t* dst, uint32_t v) {
    for(int i=0;i<4;i++) dst[i]=uint8_t(v>>(8*i));
}
inline void putF32(uint8_t* dst,float value) {
    static_assert(sizeof(float)==4,"IEEE-754 float32 required");
    uint32_t bits=0;memcpy(&bits,&value,sizeof bits);putU32(dst,bits);
}
inline void encode(uint8_t* out,const Snapshot& p) {
    out[0]=kMagic;out[1]=kVersion;out[2]=(p.valid?kValid:0)|(p.imuUsed?kImuUsed:0);out[3]=0;
    putU32(out+4,p.boot);putU32(out+8,p.originId);putU32(out+12,p.sequence);
    putU32(out+16,p.sampledAtMs);putU32(out+20,p.emittedAtMs);
    putF32(out+24,p.valid?p.xMm:0.0f);
    putF32(out+28,p.valid?p.yMm:0.0f);
    putF32(out+32,p.valid?p.headingDeg:0.0f);
}
} // namespace mibotbleodom
