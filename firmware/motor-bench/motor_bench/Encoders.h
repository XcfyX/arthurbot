#pragma once
#include <driver/pulse_cnt.h>
#include <esp_random.h>
#include "Config.h"
#include "CountWrap.h"

// Read-only PCNT diagnostics. Never creates a motor permit or changes output leases.
static pcnt_unit_handle_t encoderUnits[4]{};
static bool encoderValid[4]{};
static bool encoderUnitReady[4]{};
static int encoderCounts[4]{};
// B4-06: continuous count per unit. `encoderRawLast` is the last raw PCNT value, `encoderTotal`
// is the unwrapped cumulative value that odometry and the count goal consume.
static int encoderRawLast[4]{};
static int64_t encoderTotal[4]{};
static bool encoderBaseline[4]{};
static uint32_t encoderAt=0, encoderBoot=0;
static unsigned encoderPhases=0;
// P1 freshness window: a sample older than this is invalidated at once (the output is cut). The
// *permanent* fault is the separate kEncoderFaultAfterStaleMs (250 ms of continuous staleness) in
// SpeedControl.h, so a short stall recovers instead of forcing a reboot.
static constexpr uint32_t ENCODER_MAX_SAMPLE_AGE_MS=50;
static bool initializeEncoder(int i) {
  pcnt_unit_config_t cfg{}; cfg.low_limit=-30000; cfg.high_limit=30000; cfg.flags.accum_count=1;
  if(pcnt_new_unit(&cfg,&encoderUnits[i])!=ESP_OK) return false;
  pcnt_glitch_filter_config_t filter{}; filter.max_glitch_ns=1000;
  if(pcnt_unit_set_glitch_filter(encoderUnits[i],&filter)!=ESP_OK) return false;
  for(int ch=0;ch<2;++ch) {
    pcnt_chan_config_t c{};
    c.edge_gpio_num=ch?ENCODERS[i].b:ENCODERS[i].a;
    c.level_gpio_num=ch?ENCODERS[i].a:ENCODERS[i].b;
    pcnt_channel_handle_t h=nullptr;
    if(pcnt_new_channel(encoderUnits[i],&c,&h)!=ESP_OK) return false;
    if(pcnt_channel_set_edge_action(h,ch?PCNT_CHANNEL_EDGE_ACTION_DECREASE:PCNT_CHANNEL_EDGE_ACTION_INCREASE,ch?PCNT_CHANNEL_EDGE_ACTION_INCREASE:PCNT_CHANNEL_EDGE_ACTION_DECREASE)!=ESP_OK) return false;
    if(pcnt_channel_set_level_action(h,PCNT_CHANNEL_LEVEL_ACTION_INVERSE,PCNT_CHANNEL_LEVEL_ACTION_KEEP)!=ESP_OK) return false;
  }
  return pcnt_unit_add_watch_point(encoderUnits[i],-30000)==ESP_OK &&
    pcnt_unit_add_watch_point(encoderUnits[i],30000)==ESP_OK &&
    pcnt_unit_enable(encoderUnits[i])==ESP_OK && pcnt_unit_clear_count(encoderUnits[i])==ESP_OK && pcnt_unit_start(encoderUnits[i])==ESP_OK;
}
static void initializeEncoders() {
  encoderBoot=esp_random() & 0x7fffffff; if(!encoderBoot) encoderBoot=1;
  if(!pinConfigurationValid()) return;
  for(int i=0;i<4;++i) encoderUnitReady[i]=initializeEncoder(i);
}
// P2: a unit whose read fails or whose accumulator overflows is stopped, not permanently abandoned.
// When no motor output is live the sampler may clear and restart it; five consecutive failures make
// it permanent until the next reboot. Retries are anchored per unit and never run while a motor is
// live (the sampler passes `allowed` = no live output). A successful restart clears the count.
static fwretry::Budget encoderRetryBudget[4]{{2000,5},{2000,5},{2000,5},{2000,5}};
static bool retryEncoderUnit(int i) {
  if(!encoderUnits[i]) return false;
  if(pcnt_unit_clear_count(encoderUnits[i])!=ESP_OK) return false;
  if(pcnt_unit_start(encoderUnits[i])!=ESP_OK) return false;
  encoderUnitReady[i]=true; encoderBaseline[i]=false; return true;
}
struct EncoderSample { int counts[4]{}; bool valid[4]{}; unsigned phases=0; uint32_t at=0; };
static void sampleEncoders(EncoderSample& sample) {
  for(int i=0;i<4;++i) sample.phases|=(unsigned(digitalRead(ENCODERS[i].a)!=LOW) | (unsigned(digitalRead(ENCODERS[i].b)!=LOW)<<1)) << (2*i);
  for(int i=0;i<4;++i) if(encoderUnitReady[i]) {
    int count=0;
    if(pcnt_unit_get_count(encoderUnits[i],&count)!=ESP_OK || count>1000000000 || count< -1000000000) {
      // Stop before the IDF signed accumulator can overflow; the watchdog retries this unit while
      // stopped (see retryEncoderUnit / fwretry::Budget). It stays invalid until one succeeds.
      encoderUnitReady[i]=false; encoderBaseline[i]=false; pcnt_unit_stop(encoderUnits[i]);
    } else {
      // B4-06: unwrap a single 16-bit counter wrap before the discontinuity check. The published
      // count stays continuous, so odometry integrates the real small delta instead of declaring a
      // jump. A value that does not normalise to something plausible is left alone and still fails
      // the existing jump checks downstream.
      if(!encoderBaseline[i]) {
        encoderTotal[i]=count; encoderBaseline[i]=true;
      } else {
        encoderTotal[i]+=countwrap::unwrap16(count,encoderRawLast[i],2000000000LL);
      }
      encoderRawLast[i]=count;
      if(encoderTotal[i]>1000000000LL || encoderTotal[i]< -1000000000LL) {
        encoderUnitReady[i]=false; encoderBaseline[i]=false; pcnt_unit_stop(encoderUnits[i]);
      } else {
        const int64_t signedTotal=ENCODERS[i].inverted?-encoderTotal[i]:encoderTotal[i];
        sample.counts[i]=int(signedTotal); sample.valid[i]=true;
      }
    }
  }
  sample.at=millis();
}
// Called once per control tick by the watchdog when no motor output is live. Returns how many
// units were successfully restarted this call (for the event log). A unit that exhausts its five
// attempts stays down until reboot.
static int retryEncoderUnitsIfSafe(bool motorsIdle,uint32_t nowMs) {
  int restored=0;
  for(int i=0;i<4;++i) {
    if(encoderUnitReady[i]) continue;
    if(!encoderUnits[i]) continue;
    if(!encoderRetryBudget[i].due(true,motorsIdle,nowMs)) continue;
    const bool ok=retryEncoderUnit(i);
    encoderRetryBudget[i].record(ok,nowMs);
    if(ok) ++restored;
  }
  return restored;
}
static void encoderReply(char* out,size_t size,const motorbench::Reply& r) {
  unsigned mask=0; for(int i=0;i<4;++i) if(encoderValid[i]) mask|=1u<<i;
  // Total <= 128 ASCII bytes, including maximum positive request IDs.
  snprintf(out,size,"M1 %ld %ld %ld ENC %lu %lu %u %d %d %d %d %u\n",
    long(r.session),long(r.epoch),long(r.seq),static_cast<unsigned long>(encoderBoot),
    static_cast<unsigned long>(encoderAt),mask,encoderCounts[0],encoderCounts[1],encoderCounts[2],encoderCounts[3],encoderPhases);
}
