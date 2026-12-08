"""Run the actual task bodies with a deterministic single-slot FreeRTOS stub."""
from pathlib import Path
import argparse
import os
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument("--compiler", required=True)
parser.add_argument("--build", required=True)
args = parser.parse_args()
root = Path(__file__).resolve().parent.parent
source = (root / "motor_bench/motor_bench.ino").read_text(encoding="utf-8")


def function(name):
    start = source.index(name + "(")
    opening = source.index("{", start)
    depth = 1
    end = opening + 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


# The watchdog and sampler bodies below are the shipped text, extracted verbatim and driven by the
# FreeRTOS stub. Behaviour is what is asserted; there are no whole-file literal or regex checks
# here, because those could be satisfied by a comment or by unreached text.
sampler = function("static void encoderSampler")
telemetry = function("static void speedTelemetry")
watchdog = function("static void watchdog")

support = r'''
#include "Safety.h"
#include "Config.h"
#include "Hil.h"
#include "Odometry.h"
#include "TrajectoryHistory.h"
#include "ImuMPU6050.h"
#include "DegradedMode.h"
#include "AutoDegrade.h"
#include "DriveProtection.h"
#include <assert.h>
#include <math.h>
#include <atomic>
#include <stdlib.h>
#include <string.h>
#include <setjmp.h>
using TickType_t=unsigned;
constexpr int pdPASS=1, portMAX_DELAY=-1, LOW=0;
#define pdMS_TO_TICKS(x) (x)
struct EncoderSample {int counts[4]{};bool valid[4]{};unsigned phases=0;uint32_t at=0;};
static EncoderSample latest;
static bool queued=false;
// #536: the motor mutex is modelled with an owner, not just a flag, and every acquisition is
// recorded in order. The encoder hand-off has one documented order - dequeue the sample, then take
// the motor mutex, publish the counts, release - and a reader (speedTelemetry) that was waiting on
// the lock must acquire it only after that release. `currentTask` is the task the harness is
// currently running; a take by a different task while the lock is held is a real deadlock and is
// rejected instead of silently nesting.
enum { TASK_NONE=0, TASK_MOTOR=1, TASK_READER=2, TASK_SAMPLER=3 };
static int lockedBy=TASK_NONE,currentTask=TASK_NONE;
enum { EV_QUEUE_RECV=1, EV_QUEUE_SEND=2, EV_TAKE=3, EV_GIVE=4, EV_SAMPLE=5 };
static int traceEvents[64],traceTasks[64],traceCount=0;
static bool traceOn=false;
static void record(int event){if(!traceOn)return;assert(traceCount<64);traceEvents[traceCount]=event;traceTasks[traceCount]=currentTask;++traceCount;}
static void resetTrace(){traceCount=0;traceOn=true;}
static int traceIndex(int event,int task){for(int i=0;i<traceCount;++i)if(traceEvents[i]==event&&traceTasks[i]==task)return i;return -1;}
// Formatting is not under the motor mutex: a slow JSON writer must never extend the lock that the
// stop path needs. Every snprintf in this harness (all of them are in the real speedTelemetry body)
// checks that.
static void assertNoLockAtFormat(){assert(lockedBy==TASK_NONE);}
#define snprintf(...) (assertNoLockAtFormat(), snprintf(__VA_ARGS__))
static void speedTelemetry(char* out,size_t size);
static bool readerArmed=false,readerRan=false;
static char readerJson[1024];
static int readerCounts[4]{-1,-1,-1,-1};
static void runReaderIfArmed();
static int mutex=1,encoderSamples=1;
static bool encoderHasSample=false,encoderValid[4]{};
static int encoderCounts[4]{};
static unsigned encoderPhases=0;
static uint32_t encoderAt=0,now=0;
static constexpr uint32_t ENCODER_MAX_SAMPLE_AGE_MS=50;
static uint32_t watchdogAt=0;
// The watchdog body also runs the B4-09 thermal latch and the B4-23 stack low-water report. Keep
// them inert: this fixture is about the encoder hand-off, and both are covered by their own suites.
static std::atomic<float> boardTempC{NAN};
static std::atomic<uint32_t> motorStackMin{UINT32_MAX};
static std::atomic<uint32_t> encoderStackMin{UINT32_MAX};
static bool motorStackLowLogged=false;
static bool speedAvailable(){return true;}
static uint32_t uxTaskGetStackHighWaterMark(void*){return 4096;}
static void esp_task_wdt_reset(){}
constexpr int ESP_OK=0;
static int esp_task_wdt_add(void*){return ESP_OK;}
static std::atomic<bool> powerStopRequest{false};
// The encoder fixture keeps yawMode false; these are the sketch watchdog's existing symbols.
// A call would indicate the fixture unexpectedly entered yaw control, so fail closed instead of
// silently simulating a yaw step.
static bool yawStarted=false;
static uint32_t yawTickedAt=0;
static const char* yawLastToken="IDLE";
static void yawStep(uint32_t){assert(false && "encoder fixture must not enter yaw control");}
// The watchdog body under test now runs the HIL read path and the feed timeout, so the stub needs
// the same two symbols the sketch has. HIL stays inactive for every step here: this harness is
// about the physical handoff, and an inactive Hil must leave it exactly as it was.
static motorbench::Hil hil;
static void logEvent(const char*,int){}
static wheelspeed::Chassis chassis;
// Second-layer automatic degradation runs inside this same watchdog body in SHADOW mode: it only
// reads the last commanded PWM / wheel counts and logs a suspicion. It has no mask, no latch and no
// stop path, so the handoff behaviour below is unchanged by it. The monitor itself is covered by
// tests/autodegrade_test.cpp.
static int lastCommanded[4]{};
static autodegrade::Monitor autoDegrade;
// P1 (2026-11-25) adds a stale-latch verdict and its one-line-per-edge log to the watchdog body.
static wheelspeed::StaleLatch encoderStale;
static bool encoderStaleLogged=false;
// P2: the watchdog restarts a stopped PCNT unit while nothing is live. The fixture has no PCNT, so
// no unit is ever stopped and this returns 0.
static int retryEncoderUnitsIfSafe(bool,uint32_t){return 0;}
// The watchdog also runs the FM1828 guard latch and the bounded reactive probe. Both are separate
// gate concerns covered by fm1828_obstacle_guard_test / fm1828_reactive_probe_test; this fixture
// keeps them inert so the handoff behaviour is what is measured.
static int previous[4]{};
static bool fm1828ReactiveControl(uint32_t){return false;}
static bool fm1828GuardShouldLatch(const int[4],uint32_t,uint32_t){return false;}
// Reuse the real estimator in the extracted watchdog. The fixture has no IMU
// device: return invalid instead of fabricating gyro data or yaw motion.
static mibotodom::Estimator odometry(COUNTS_PER_MM, TRACK_WIDTH_M*1000.0f);
static mibottrail::History trajectoryHistory;
static bool imuRead(imumpu::Sample&) {return false;}
static int outputs[4]{};static bool outputBroken=false;
static bool writeFourOutputs(const int values[4]) {for(int i=0;i<4;++i)outputs[i]=values[i];return true;}
static bool raw(int left,int right,int wheel) {
  chassis.stop();for(int i=0;i<4;++i)outputs[i]=(wheel<0||wheel==i)?(i<2?left:right):0;return !outputBroken;
}
static bool target(int left,int right,int wheel) {return wheel<0?chassis.targets(left,right):chassis.singleTarget(wheel,left);}
static bool countsTarget(const int32_t values[4],int cps,int32_t sid,int32_t epoch,int32_t seq,uint32_t at){return chassis.countTargets(values,cps,at,sid,epoch,seq);}
static bool countsRenew(int32_t seq){return chassis.goal.live() && chassis.goal.seq==seq;}
static motorbench::Controller controller(raw,true,200);
// Sampler tests provide qualification explicitly; production still requires its real callback.
static bool countQualified(const char*& why){why="NONE";return true;}
static void installCounts(){controller.countInterface(countsTarget,countsRenew);controller.countGateInterface(countQualified);const char* why;assert(controller.setCountGate(true,why));}
static motorbench::Parser parser;
static uint32_t millis(){return now;}
static unsigned xTaskGetTickCount(){return now;}
static int digitalRead(int){return 1;}
static void xSemaphoreTake(int,int){assert(lockedBy==TASK_NONE);lockedBy=currentTask;record(EV_TAKE);}
static void xSemaphoreGive(int){
  assert(lockedBy==currentTask);const int was=currentTask;lockedBy=TASK_NONE;record(EV_GIVE);
  // A reader that was blocked on the motor mutex wins it at the release instant. Running it here
  // makes "publish before release" observable: if the encoder counts were written after the give,
  // this reader would still see the previous frame.
  if(was==TASK_MOTOR)runReaderIfArmed();
}
static int xQueueReceive(int,EncoderSample* out,int timeout) {
  // A blocking queue read under the motor mutex would be a lock-order inversion; the shipped
  // watchdog only ever polls with timeout 0, before taking the lock.
  assert(timeout==0 && lockedBy==TASK_NONE);record(EV_QUEUE_RECV);
  if(!queued)return 0;*out=latest;queued=false;return pdPASS;
}
static void xQueueOverwrite(int,const EncoderSample* value){assert(lockedBy==TASK_NONE);record(EV_QUEUE_SEND);latest=*value;queued=true;}
static void sampleEncoders(EncoderSample& value){assert(lockedBy==TASK_NONE);record(EV_SAMPLE);value.at=now;for(auto& v:value.valid)v=true;}
static jmp_buf loopEnd;
static void vTaskDelayUntil(unsigned*,unsigned){assert(lockedBy==TASK_NONE);longjmp(loopEnd,1);}
'''
checks = r'''
// #536: a telemetry reader that was waiting on the motor mutex. It is run from the writer's give
// (above), i.e. at the earliest instant the lock could change hands, and it prints what the real
// speedTelemetry body sees. A torn or reordered publish shows up as a wrong count here.
static void runReaderIfArmed(){
  if(!readerArmed)return;
  readerArmed=false;
  const int saved=currentTask;currentTask=TASK_READER;
  speedTelemetry(readerJson,sizeof readerJson);
  static const char* names[4]={"LF","LR","RF","RR"};
  for(int i=0;i<4;++i){
    char needle[48];snprintf(needle,sizeof needle,"\"wheel\":\"%s\",\"count\":",names[i]);
    const char* p=strstr(readerJson,needle);assert(p);
    readerCounts[i]=atoi(p+strlen(needle));
  }
  currentTask=saved;readerRan=true;
}
static void step(uint32_t at){now=at;currentTask=TASK_MOTOR;if(!setjmp(loopEnd))watchdog(nullptr);currentTask=TASK_NONE;assert(lockedBy==TASK_NONE && watchdogAt==at);}
// HIL keeps the same watchdog body but replaces the sampled counts; feed on every step so the
// recoverable hil.stale() timeout cannot mask the encoder verdict under test.
static void stepHil(uint32_t at){int32_t values[4]{};hil.feed(values,at);step(at);}
static motorbench::Reply command(const char* text){char line[129];strcpy(line,text);return controller.executeWifi(line,now);}
static void publish(uint32_t at,int count,bool valid=true){EncoderSample sample;sample.at=at;for(int i=0;i<4;++i){sample.counts[i]=count;sample.valid[i]=valid;}xQueueOverwrite(encoderSamples,&sample);}
int main(){
  for(int i=0;i<4;++i)chassis.wheel[i].config=speedParameters(i);
  controller.speedInterface(target);
  step(100);assert(!encoderHasSample);for(auto& wheel:chassis.wheel)assert(wheel.fault==wheelspeed::Fault::None && !wheel.healthy);
  now=100;currentTask=TASK_SAMPLER;if(!setjmp(loopEnd))encoderSampler(nullptr);currentTask=TASK_NONE;assert(queued);
  publish(125,25);step(125);assert(encoderAt==125 && encoderCounts[0]==25 && !queued);
  for(auto& wheel:chassis.wheel)assert(wheel.healthy);
  assert(command("W1 1 1 1 HELLO").ok);assert(command("W1 1 1 2 ARM").ok);
  assert(command("W1 1 1 3 SPEED 300 300 250 375").ok);
  step(175);assert(controller.speedMode()); // Exactly 50ms is fresh.
  // P1 (2026-11-25): a stale frame pauses the loop and zeroes the output; it is no longer a fault.
  // Renew here with the maximum 250 ms lease so the mode survives the pause up to the verdict time.
  step(176);assert(!controller.faulted() && controller.speedMode());for(int pwm:outputs)assert(pwm==0);
  assert(command("W1 1 1 4 SPEED 300 300 250 426").ok);
  step(425);assert(!controller.faulted() && controller.speedMode()); // 249 ms stale: still a pause
  step(426);assert(controller.faulted() && !controller.speedMode()); // 250 ms continuous: dead verdict
  motorbench::Controller pwm(raw,true,200);controller=pwm;
  now=200;assert(command("W1 2 1 1 HELLO").ok);assert(command("W1 2 1 2 ARM").ok);
  assert(command("W1 2 1 3 DRIVE 40 40 250 450").ok);assert(outputs[0]==40);
  step(450);for(int output:outputs)assert(output==0);assert(controller.watchdogExpired());
  chassis=wheelspeed::Chassis{};for(int i=0;i<4;++i)chassis.wheel[i].config=speedParameters(i);
  controller=motorbench::Controller(raw,true,200);installCounts();
  publish(500,0);step(500);
  assert(command("W1 3 1 1 HELLO").ok);assert(command("W1 3 1 2 ARM").ok);
  // A motion frame's trailing expiry must sit inside the 250 ms lease ceiling, so an unrenewed
  // count goal is itself dead 250 ms after issue - the same window as the verdict. Issue it with the
  // maximum lease and renew once, so the goal outlives the 250 ms verdict and the verdict is what
  // ends it, not the lease.
  assert(command("W1 3 1 3 MOVECOUNTS 1000 1000 1000 1000 400 250 750").ok);
  step(550);assert(controller.countMode());
  // P1: a count goal steers by the same encoder data, so the 250 ms verdict applies to it too.
  step(551);assert(!controller.faulted() && controller.countMode()); // stale: a pause, not a fault
  now=700;assert(command("W1 3 1 4 RENEWCOUNTS 3 250 950").ok);
  step(800);assert(!controller.faulted() && controller.countMode()); // 249 ms stale: still paused
  step(801);assert(controller.faulted() && !controller.countMode() && chassis.goal.state!=wheelspeed::GoalState::Completed);
  for(int output:outputs)assert(output==0);
  chassis=wheelspeed::Chassis{};for(int i=0;i<4;++i)chassis.wheel[i].config=speedParameters(i);
  controller=motorbench::Controller(raw,true,200);installCounts();
  publish(600,0);step(600);assert(command("W1 4 1 1 HELLO").ok);assert(command("W1 4 1 2 ARM").ok);
  assert(command("W1 4 1 3 MOVECOUNTS 100 100 100 100 400 250 850").ok);
  chassis.goal.state=wheelspeed::GoalState::Completed;chassis.active=false;outputBroken=true;
  publish(625,100);step(625);assert(controller.faulted() && chassis.goal.state==wheelspeed::GoalState::Fault);
  assert(!strcmp(chassis.goal.reason,"OUTPUT_FAULT"));
  // PR #142 finding 1, mechanised: under HIL the "encoder" is the injected counts, so a stale PCNT
  // stream must not latch a hardware fault. With HIL active and fed, the 250 ms verdict only pauses;
  // HILOFF applies the same verdict to the same stale stream and latches.
  chassis=wheelspeed::Chassis{};for(int i=0;i<4;++i)chassis.wheel[i].config=speedParameters(i);
  outputBroken=false;
  controller=motorbench::Controller(raw,true,200);controller.speedInterface(target);
  publish(1000,0);step(1000);assert(command("W1 5 1 1 HELLO").ok);assert(command("W1 5 1 2 ARM").ok);
  assert(command("W1 5 1 3 SPEED 300 300 250 1250").ok);
  int32_t injected[4]{};hil.begin(injected,1000);
  stepHil(1100);assert(controller.speedMode());
  assert(command("W1 5 1 4 SPEED 300 300 250 1350").ok);
  stepHil(1349);assert(!controller.faulted() && controller.speedMode());
  assert(command("W1 5 1 5 SPEED 300 300 250 1599").ok);
  stepHil(1350);assert(!controller.faulted() && controller.speedMode()); // 250 ms, HIL gate holds
  hil.end();
  step(1351);assert(controller.faulted() && !controller.speedMode()); // same stale stream, no HIL
  // #536: encoder lock acquisition order, driven by the shipped watchdog/speedTelemetry bodies.
  // A fresh frame with four distinct counts is published; a telemetry reader is made to win the
  // motor mutex at the instant the control task releases it. The reader must see the COMPLETE new
  // frame, not a mix of old/new and not the previous frame: that fails if the counts are written
  // after the give (a reorder) or if the writer formats/reads around the lock. The trace pins the
  // acquisition order: dequeue first, then take, then publish, then give; the reader never
  // acquires before the writer releases and no queue call happens under the lock (the stubs above
  // reject both, so a deadlock-prone order asserts instead of hanging).
  chassis=wheelspeed::Chassis{};for(int i=0;i<4;++i)chassis.wheel[i].config=speedParameters(i);
  controller=motorbench::Controller(raw,true,200);controller.speedInterface(target);
  outputBroken=false;
  publish(2000,0);step(2000);
  { EncoderSample distinct;distinct.at=2100;
    for(int i=0;i<4;++i){distinct.counts[i]=10+i;distinct.valid[i]=true;}
    xQueueOverwrite(encoderSamples,&distinct); }
  resetTrace();readerArmed=true;readerRan=false;
  step(2100);
  assert(readerRan);
  for(int i=0;i<4;++i)assert(readerCounts[i]==10+i);   // one complete frame, no torn fields
  const int recv=traceIndex(EV_QUEUE_RECV,TASK_MOTOR);
  const int take=traceIndex(EV_TAKE,TASK_MOTOR);
  const int give=traceIndex(EV_GIVE,TASK_MOTOR);
  const int rtake=traceIndex(EV_TAKE,TASK_READER);
  const int rgive=traceIndex(EV_GIVE,TASK_READER);
  assert(recv>=0 && take>=0 && give>=0 && rtake>=0 && rgive>=0);
  assert(recv<take);                                   // poll the slot before locking
  assert(take<give);
  assert(give<rtake);                                  // reader waits for the writer's release
  assert(rtake<rgive);
  puts("encoder lock order PASS: sampler lock-free / dequeue-before-lock / publish-before-release / reader sees one complete frame / formatting outside the lock");
  puts("encoder handoff PASS: failed final write never completes / count target stale sampler cancels / startup unknown / latest only / stale speed fault / stalled sampler PWM lease / HIL gate");
}
'''
build = Path(args.build).resolve()
build.mkdir(parents=True, exist_ok=True)
harness = build / "encoder_handoff.cpp"
harness.write_text(support + sampler + telemetry + watchdog + checks, encoding="utf-8")
executable = build / "encoder_handoff.exe"
environment = dict(os.environ, ZIG_GLOBAL_CACHE_DIR=str(build / "zig-global"), ZIG_LOCAL_CACHE_DIR=str(build / "zig-local"), TEMP=str(build), TMP=str(build))
driver = ["c++", "-nostdlib++"] if Path(args.compiler).stem == "zig" else []
# The extracted production bodies keep their single-line `if(...)return;stmt;` style; g++'s
# -Wmisleading-indentation fires on that layout under -Werror. The warning is about layout, not
# the lock order under test.
subprocess.run([args.compiler, *driver, "-std=c++17", "-UNDEBUG", "-Wall", "-Wextra",
                "-Wno-misleading-indentation", "-Werror",
                "-I", str(root / "motor_bench"), str(harness), "-o", str(executable)], check=True, env=environment)
subprocess.run([str(executable)], check=True)
