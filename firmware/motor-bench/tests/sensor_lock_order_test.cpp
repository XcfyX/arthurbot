// Host coverage for the sensor-bus lock order (#536, follow-up to A3 / PR #535).
//
// Contract (motor_bench.ino:615-622): the two sensor-bus mutexes are taken in the order
// i2cMutex -> sensorMutex everywhere, and the motor mutex is never held across either. Three
// concurrent paths touch them: the sensor task (sampling, publish, module retry), the sensor
// command handler on the loop task, and the read-only snapshot copies the HTTP/BLE/USB tasks
// make. The encoder path feeds odometry through the same published snapshot, which is why a
// missing lock here would show up as encoder/odometry corruption rather than as a crash.
//
// Why this does not simply run the firmware: motor_bench.ino cannot be compiled on the host
// (Arduino core, FreeRTOS, PCNT driver) and this tree has no FreeRTOS semaphore model, so a
// host test cannot execute the real sensorTask/watchdog loops. What is verifiable here, and
// what this suite does, is:
//
//   A. Static contract check of the shipped sketch. Every i2cMutex/sensorMutex/motor-mutex
//      acquisition is located in motor_bench.ino and checked for order (no sensor->i2c), for
//      balance (every take has a give in the block that took it) and for the motor-mutex rule.
//      This reads the real code, so a reordering edit fails here.
//   B. Concurrency model. The three access patterns run against an in-process model of a
//      FreeRTOS mutex (owner-tracked binary semaphore, blocking waiters) with wait-for cycle
//      detection, so "no deadlock" is an assertion instead of an assumption. Deliberately
//      inverted and cyclic patterns prove the detector can see a violation, so a green run is
//      not green because nothing is checked.
//
// Not covered, and not claimed: the ESP32 binary itself, real FreeRTOS scheduling and mutex
// priority inheritance, and calls into other headers that could take the sensor locks
// indirectly (today the only such case is handleSensorCommand, called from inside loop()'s
// motor-mutex region - see the NOTE this suite prints, and a3-536-result.md).

#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <chrono>
#include <condition_variable>
#include <filesystem>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

int failures = 0;

std::string fmt(const char* pattern, ...) {
  char buffer[512];
  va_list args;
  va_start(args, pattern);
  vsnprintf(buffer, sizeof buffer, pattern, args);
  va_end(args);
  return std::string(buffer);
}

void expect(bool ok, const std::string& what) {
  if (!ok) {
    ++failures;
    std::printf("FAIL %s\n", what.c_str());
  }
}

// ---------------------------------------------------------------------------------------------
// Source helpers

std::string readText(const std::string& path) {
  FILE* file = std::fopen(path.c_str(), "rb");
  if (!file) return std::string();
  std::string text;
  char buffer[4096];
  size_t got = 0;
  while ((got = std::fread(buffer, 1, sizeof buffer, file)) > 0) text.append(buffer, got);
  std::fclose(file);
  return text;
}

// Blanks comments, string literals and character literals while keeping every byte offset, so a
// position found in the cleaned text still maps to the same line of the original. Braces inside
// the sketch's JSON format strings would otherwise be counted as blocks.
std::string stripCommentsAndLiterals(const std::string& text) {
  enum State { kCode, kLineComment, kBlockComment, kString, kChar };
  std::string out = text;
  State state = kCode;
  const size_t n = out.size();
  for (size_t i = 0; i < n;) {
    const char c = out[i];
    if (c == '\n') {  // newlines are kept in every state, so offsets map back to the original
      if (state == kLineComment || state == kString || state == kChar) state = kCode;
      ++i;
      continue;
    }
    switch (state) {
      case kCode:
        if (c == '/' && i + 1 < n && out[i + 1] == '/') { out[i] = out[i + 1] = ' '; state = kLineComment; i += 2; }
        else if (c == '/' && i + 1 < n && out[i + 1] == '*') { out[i] = out[i + 1] = ' '; state = kBlockComment; i += 2; }
        else if (c == '"') { out[i] = ' '; state = kString; ++i; }
        else if (c == '\'') { out[i] = ' '; state = kChar; ++i; }
        else ++i;
        break;
      case kLineComment:
        out[i] = ' ';
        ++i;
        break;
      case kBlockComment:
        if (c == '*' && i + 1 < n && out[i + 1] == '/') { out[i] = out[i + 1] = ' '; state = kCode; i += 2; }
        else { out[i] = ' '; ++i; }
        break;
      case kString:
      case kChar:
        if (c == '\\') { out[i] = ' '; if (i + 1 < n && out[i + 1] != '\n') out[i + 1] = ' '; i += 2; }
        else if ((state == kString && c == '"') || (state == kChar && c == '\'')) { out[i] = ' '; state = kCode; ++i; }
        else { out[i] = ' '; ++i; }
        break;
    }
  }
  return out;
}

size_t lineAt(const std::string& text, size_t pos) {
  size_t line = 1;
  for (size_t i = 0; i < pos && i < text.size(); ++i) {
    if (text[i] == '\n') ++line;
  }
  return line;
}

bool startsWith(const std::string& code, size_t at, const char* pattern) {
  const size_t len = std::strlen(pattern);
  return at + len <= code.size() && code.compare(at, len, pattern) == 0;
}

// Body of the function whose definition begins at `marker`, as offsets into the cleaned text.
// Returns false when the marker or its braces are not found.
bool functionBody(const std::string& text, const std::string& code, const char* marker,
                  size_t* begin, size_t* end) {
  const size_t at = text.find(marker);
  if (at == std::string::npos) return false;
  const size_t open = code.find('{', at);
  if (open == std::string::npos) return false;
  int depth = 0;
  for (size_t i = open; i < code.size(); ++i) {
    if (code[i] == '{') ++depth;
    else if (code[i] == '}' && --depth == 0) { *begin = open + 1; *end = i; return true; }
  }
  return false;
}

bool bodyMentions(const std::string& code, size_t begin, size_t end, const char* needle) {
  const size_t at = code.find(needle, begin);
  return at != std::string::npos && at < end;
}

// ---------------------------------------------------------------------------------------------
// A. Static check of the lock order in the shipped sketch

enum LockKind { kLockI2c, kLockSensor };

const char* lockName(int kind) { return kind == kLockI2c ? "i2cMutex" : "sensorMutex"; }

struct HeldLock {
  int kind;
  int depth;
  size_t line;
};

struct SketchScan {
  int i2cTakes = 0;
  int i2cGives = 0;
  int sensorTakes = 0;
  int sensorGives = 0;
  int sensorUnderI2c = 0;      // sensorMutex acquired with i2cMutex already held: the contract
  int motorBreaks = 0;         // direct sensor-bus lock inside a motor-mutex region
  std::vector<std::string> errors;
  std::vector<std::pair<size_t, size_t>> motorRegions;  // [take, give) offsets in cleaned text
};

// One pass over the sketch. Curly-brace depth is tracked so "released inside the block that took
// it" is checkable: a lock may not survive the closing brace of its own scope.
SketchScan scanSketch(const std::string& text) {
  const std::string code = stripCommentsAndLiterals(text);
  SketchScan r;
  std::vector<HeldLock> held;
  int depth = 0;
  bool motorHeld = false;
  size_t motorTakeAt = 0;

  auto anyHeld = [&](int kind) {
    for (const auto& h : held) if (h.kind == kind) return true;
    return false;
  };
  auto release = [&](int kind) {
    for (size_t i = held.size(); i > 0; --i) {
      if (held[i - 1].kind == kind) { held.erase(held.begin() + (i - 1)); return true; }
    }
    return false;
  };
  auto sensorHeldDeeperThan = [&](size_t i2cIndex) {
    for (size_t i = i2cIndex + 1; i < held.size(); ++i) if (held[i].kind == kLockSensor) return true;
    return false;
  };
  auto indexOf = [&](int kind) -> size_t {
    for (size_t i = held.size(); i > 0; --i) if (held[i - 1].kind == kind) return i - 1;
    return held.size();
  };

  for (size_t i = 0; i < code.size();) {
    const char c = code[i];
    if (c == '{') { ++depth; ++i; continue; }
    if (c == '}') {
      --depth;
      for (size_t h = 0; h < held.size();) {
        if (held[h].depth > depth) {
          r.errors.push_back(fmt("line %zu: %s is still held when its block closes",
                                 held[h].line, lockName(held[h].kind)));
          held.erase(held.begin() + h);
        } else {
          ++h;
        }
      }
      ++i;
      continue;
    }

    if (startsWith(code, i, "i2cTake();")) {
      ++r.i2cTakes;
      const size_t line = lineAt(text, i);
      if (anyHeld(kLockSensor)) {
        r.errors.push_back(fmt("line %zu: i2cMutex acquired while sensorMutex is held "
                               "(reverse of the documented order)", line));
      }
      if (motorHeld) {
        ++r.motorBreaks;
        r.errors.push_back(fmt("line %zu: i2cMutex acquired while the motor mutex is held", line));
      }
      held.push_back({kLockI2c, depth, line});
      i += std::strlen("i2cTake();");
      continue;
    }
    if (startsWith(code, i, "i2cGive();")) {
      ++r.i2cGives;
      const size_t line = lineAt(text, i);
      const size_t at = indexOf(kLockI2c);
      if (at == held.size()) {
        r.errors.push_back(fmt("line %zu: i2cGive() without a matching i2cTake()", line));
      } else {
        if (sensorHeldDeeperThan(at)) {
          r.errors.push_back(fmt("line %zu: i2cMutex released while sensorMutex is still held",
                                 line));
        }
        held.erase(held.begin() + static_cast<std::ptrdiff_t>(at));
      }
      i += std::strlen("i2cGive();");
      continue;
    }
    if (startsWith(code, i, "xSemaphoreTake(sensorMutex,")) {
      ++r.sensorTakes;
      const size_t line = lineAt(text, i);
      if (anyHeld(kLockSensor)) {
        r.errors.push_back(fmt("line %zu: sensorMutex taken twice in one region", line));
      }
      if (anyHeld(kLockI2c)) ++r.sensorUnderI2c;
      if (motorHeld) {
        ++r.motorBreaks;
        r.errors.push_back(fmt("line %zu: sensorMutex acquired while the motor mutex is held",
                               line));
      }
      held.push_back({kLockSensor, depth, line});
      i += std::strlen("xSemaphoreTake(sensorMutex,");
      continue;
    }
    if (startsWith(code, i, "xSemaphoreGive(sensorMutex);")) {
      ++r.sensorGives;
      if (!release(kLockSensor)) {
        r.errors.push_back(fmt("line %zu: sensorMutex given without being taken",
                               lineAt(text, i)));
      }
      i += std::strlen("xSemaphoreGive(sensorMutex);");
      continue;
    }
    if (startsWith(code, i, "xSemaphoreTake(mutex,")) {
      const size_t line = lineAt(text, i);
      if (anyHeld(kLockI2c) || anyHeld(kLockSensor)) {
        r.errors.push_back(fmt("line %zu: the motor mutex is taken while a sensor-bus lock is "
                               "held (the contract forbids either direction)", line));
      }
      if (motorHeld) ++r.motorBreaks;
      motorHeld = true;
      motorTakeAt = i;
      i += std::strlen("xSemaphoreTake(mutex,");
      continue;
    }
    if (startsWith(code, i, "xSemaphoreGive(mutex);")) {
      if (!motorHeld) {
        r.errors.push_back(fmt("line %zu: the motor mutex is given without being taken",
                               lineAt(text, i)));
      } else {
        r.motorRegions.push_back({motorTakeAt, i});
      }
      motorHeld = false;
      i += std::strlen("xSemaphoreGive(mutex);");
      continue;
    }
    ++i;
  }

  if (motorHeld) r.errors.push_back("the motor mutex is never released");
  for (const auto& h : held) {
    r.errors.push_back(fmt("line %zu: %s is never released", h.line, lockName(h.kind)));
  }
  return r;
}

void checkSketchLockOrder() {
  const std::string path = "../motor_bench/motor_bench.ino";
  const std::string text = readText(path);
  expect(!text.empty(), "motor_bench.ino must be readable from the tests directory");
  if (text.empty()) return;

  // The contract this suite checks lives in prose next to the mutexes; if the sentence goes away
  // the check below has to be re-derived rather than silently kept.
  expect(text.find("order is i2cMutex -> sensorMutex everywhere") != std::string::npos,
         "the sketch must still document the i2cMutex -> sensorMutex order");

  const SketchScan scan = scanSketch(text);
  for (const auto& error : scan.errors) expect(false, "lock order: " + error);
  expect(scan.errors.empty(), "the sketch's lock acquisitions must all satisfy the contract");

  // Balanced pairs: a take without a give, or the reverse, means the region was rewritten and the
  // order it is checked in no longer describes the code.
  expect(scan.i2cTakes == scan.i2cGives,
         fmt("i2cMutex takes/gives must balance (%d/%d)", scan.i2cTakes, scan.i2cGives));
  expect(scan.sensorTakes == scan.sensorGives,
         fmt("sensorMutex takes/gives must balance (%d/%d)", scan.sensorTakes, scan.sensorGives));
  expect(scan.i2cTakes > 0 && scan.sensorTakes > 0,
         "both sensor-bus mutexes must actually be used by the sketch");

  // The contract is only exercised if some site nests sensorMutex inside the i2c transaction.
  expect(scan.sensorUnderI2c >= 3,
         fmt("at least three sites must take sensorMutex under i2cMutex, found %d "
             "(if locking moved into a helper, extend this suite)", scan.sensorUnderI2c));
  // The concurrency model below mirrors loop()'s motor-mutex region; if that region disappears
  // the model is modelling something that no longer exists.
  expect(!scan.motorRegions.empty(), "the sketch must still hold the motor mutex somewhere");

  std::printf("sketch: %d i2c takes, %d sensor takes, %d sensor-under-i2c, "
              "%zu motor-mutex regions\n",
              scan.i2cTakes, scan.sensorTakes, scan.sensorUnderI2c, scan.motorRegions.size());

  // A call into handleSensorCommand from inside a motor-mutex region means the sensor-bus locks
  // are taken while the motor mutex is held (a documented-contract deviation that is not a
  // deadlock: nothing that holds the bus waits for the motor mutex). The lock order checker
  // cannot see it through the call, so it is reported instead of asserted - see
  // a3-536-result.md. A new direct acquisition would already fail above.
  const std::string code = stripCommentsAndLiterals(text);
  for (const auto& region : scan.motorRegions) {
    const size_t call = code.find("handleSensorCommand(", region.first);
    if (call != std::string::npos && call < region.second) {
      std::printf("NOTE known deviation: motor_bench.ino:%zu calls handleSensorCommand inside a "
                  "motor-mutex region, so i2cMutex/sensorMutex are taken with the motor mutex "
                  "held (reported in a3-536-result.md, not fixed by this test)\n",
                  lineAt(text, call));
    }
  }
}

// i2cMutex must not be reachable from another translation unit: the order check above covers
// exactly one file, so a second owner of that mutex would silently escape it.
void checkNoSecondI2cOwner() {
  namespace fs = std::filesystem;
  std::error_code ec;
  int otherOwners = 0;
  int headerSensorSites = 0;
  for (const auto& entry : fs::directory_iterator("../motor_bench", ec)) {
    if (!entry.is_regular_file(ec)) continue;
    const std::string name = entry.path().filename().string();
    if (name == "motor_bench.ino") continue;
    const std::string text = readText(entry.path().string());
    if (text.empty()) continue;
    const std::string code = stripCommentsAndLiterals(text);
    if (code.find("i2cMutex") != std::string::npos || code.find("i2cTake(") != std::string::npos) {
      ++otherOwners;
      expect(false, "only motor_bench.ino may touch i2cMutex (found in " + name + ")");
    }
    for (size_t at = code.find("xSemaphoreTake(sensorMutex,"); at != std::string::npos;
         at = code.find("xSemaphoreTake(sensorMutex,", at + 1)) {
      ++headerSensorSites;
    }
  }
  expect(ec.value() == 0, "the motor_bench directory must be listable");
  std::printf("other files: %d i2c owners, %d sensor-only snapshot takes\n", otherOwners,
              headerSensorSites);
}

// The encoder sampler and sampleEncoders() must stay lock-free: they run at 5 ms and are the
// producer for odometry, so a bus stall must never reach them.
void checkEncoderPathTakesNoLocks() {
  const std::string sketch = readText("../motor_bench/motor_bench.ino");
  const std::string encoders = readText("../motor_bench/Encoders.h");
  expect(!sketch.empty() && !encoders.empty(), "sketch and Encoders.h must be readable");
  if (sketch.empty() || encoders.empty()) return;

  const std::string sketchCode = stripCommentsAndLiterals(sketch);
  size_t begin = 0;
  size_t end = 0;
  const bool haveSampler =
      functionBody(sketch, sketchCode, "static void encoderSampler(void*)", &begin, &end);
  expect(haveSampler, "encoderSampler must still exist in the sketch");
  if (haveSampler) {
    expect(!bodyMentions(sketchCode, begin, end, "xSemaphoreTake"),
           "encoderSampler must not take a semaphore (a bus stall would stop encoder sampling)");
    expect(!bodyMentions(sketchCode, begin, end, "xQueueReceive"),
           "encoderSampler must not block on a queue receive");
  }

  const std::string encoderCode = stripCommentsAndLiterals(encoders);
  const bool haveSample = functionBody(encoders, encoderCode,
                                       "static void sampleEncoders(EncoderSample& sample)",
                                       &begin, &end);
  expect(haveSample, "sampleEncoders must still exist in Encoders.h");
  if (haveSample) {
    expect(!bodyMentions(encoderCode, begin, end, "Semaphore"),
           "sampleEncoders must not take a semaphore");
    expect(!bodyMentions(encoderCode, begin, end, "portMAX_DELAY"),
           "sampleEncoders must not contain an unbounded wait");
  }
}

// ---------------------------------------------------------------------------------------------
// B. Concurrent model of the three access patterns

namespace model {

constexpr int kI2c = 0;
constexpr int kSensor = 1;
constexpr int kMotor = 2;
constexpr int kLockCount = 3;
constexpr int kMaxTasks = 8;
constexpr int kIterations = 200;

struct Stats {
  int inversions = 0;        // i2cMutex taken while the same task holds sensorMutex
  int deadlocks = 0;         // a wait-for cycle was found
  int timeouts = 0;          // a wait exceeded the guard: a modelled hang
  int busUnderMotor = 0;     // sensor-bus lock taken while holding the motor mutex
  int steps = 0;             // acquisitions, for a "did anything run" sanity check
};

// Owner-tracked binary semaphore with blocking waiters, the properties a FreeRTOS mutex has that
// matter for this contract (one owner, only the owner gives, waiters block). Two additions a real
// kernel would express as a hang: a wait-for chain check that reports a cycle instead of
// blocking, and a 2 s guard on every wait.
class Locks {
 public:
  explicit Locks(Stats& stats) : stats_(stats) {
    for (int& waiting : waiting_) waiting = -1;
  }

  bool take(int task, int lock) {
    std::unique_lock<std::mutex> guard(gate_);
    for (;;) {
      if (owner_[lock] < 0) {
        owner_[lock] = task;
        holds_[task][lock] = true;
        waiting_[task] = -1;
        if (lock == kI2c && holds_[task][kSensor]) ++stats_.inversions;
        if (lock != kMotor && holds_[task][kMotor]) ++stats_.busUnderMotor;
        ++stats_.steps;
        return true;
      }
      waiting_[task] = lock;
      if (wouldCycle(task, lock)) {
        ++stats_.deadlocks;
        waiting_[task] = -1;
        return false;
      }
      if (!freed_.wait_for(guard, std::chrono::seconds(2),
                           [&] { return owner_[lock] < 0; })) {
        ++stats_.timeouts;
        waiting_[task] = -1;
        return false;
      }
    }
  }

  void give(int task, int lock) {
    std::lock_guard<std::mutex> guard(gate_);
    if (owner_[lock] == task) {
      owner_[lock] = -1;
      holds_[task][lock] = false;
    }
    freed_.notify_all();
  }

  void releaseAll(int task) {
    for (int lock = 0; lock < kLockCount; ++lock) {
      if (holds(task, lock)) give(task, lock);
    }
  }

  bool holds(int task, int lock) {
    std::lock_guard<std::mutex> guard(gate_);
    return holds_[task][lock];
  }

  // Test hooks, used only to prove the cycle detector works: a real wait would hang the suite.
  void markWaiting(int task, int lock) {
    std::lock_guard<std::mutex> guard(gate_);
    waiting_[task] = lock;
  }
  bool waitWouldCycle(int task, int lock) {
    std::lock_guard<std::mutex> guard(gate_);
    const bool cycle = owner_[lock] >= 0 && wouldCycle(task, lock);
    if (cycle) ++stats_.deadlocks;
    return cycle;
  }

 private:
  bool wouldCycle(int task, int lock) {
    int owner = owner_[lock];
    for (int hop = 0; hop < kMaxTasks && owner >= 0; ++hop) {
      if (owner == task) return true;
      const int waiting = waiting_[owner];
      if (waiting < 0) return false;
      owner = owner_[waiting];
    }
    return false;
  }

  Stats& stats_;
  std::mutex gate_;
  std::condition_variable freed_;
  int owner_[kLockCount] = {-1, -1, -1};
  bool holds_[kMaxTasks][kLockCount] = {};
  int waiting_[kMaxTasks] = {};
};

// sensorTask(): sampleImu/samplePower/calibrate under i2c alone, publish and module retry under
// i2c then sensor (motor_bench.ino:1002-1079).
void sensorTask(Locks& locks, int me) {
  for (int i = 0; i < kIterations; ++i) {
    if (!locks.take(me, kI2c) || !locks.take(me, kSensor)) { locks.releaseAll(me); return; }
    locks.give(me, kSensor);
    locks.give(me, kI2c);
    if (i % 7 == 0) {  // module retry: reinitImu / beginPower
      if (!locks.take(me, kI2c) || !locks.take(me, kSensor)) { locks.releaseAll(me); return; }
      locks.give(me, kSensor);
      locks.give(me, kI2c);
    }
  }
}

// handleSensorCommand(): status copies the snapshot under sensor alone; POWERRESET/SENSORSHUNT
// take i2c then sensor. On the real board this runs inside loop()'s motor-mutex region.
void commandTask(Locks& locks, int me) {
  for (int i = 0; i < kIterations; ++i) {
    if (!locks.take(me, kMotor)) return;
    if (!locks.take(me, kI2c) || !locks.take(me, kSensor)) { locks.releaseAll(me); return; }
    locks.give(me, kSensor);
    locks.give(me, kI2c);
    locks.give(me, kMotor);
    if (!locks.take(me, kSensor)) return;
    locks.give(me, kSensor);
  }
}

// watchdog(): the only task that writes PWM, motor mutex only - it must never wait for the bus.
void watchdogTask(Locks& locks, int me) {
  for (int i = 0; i < kIterations; ++i) {
    if (!locks.take(me, kMotor)) return;
    locks.give(me, kMotor);
  }
}

// The HTTP/BLE/USB snapshot copies (CommServices.h, BleRemote.h, UsbRpc.h): sensorMutex alone.
void snapshotTask(Locks& locks, int me) {
  for (int i = 0; i < kIterations; ++i) {
    if (!locks.take(me, kSensor)) return;
    locks.give(me, kSensor);
  }
}

}  // namespace model

void checkConcurrentPatterns() {
  model::Stats stats;
  model::Locks locks(stats);
  std::vector<std::thread> tasks;
  tasks.emplace_back(model::sensorTask, std::ref(locks), 0);
  tasks.emplace_back(model::commandTask, std::ref(locks), 1);
  tasks.emplace_back(model::watchdogTask, std::ref(locks), 2);
  tasks.emplace_back(model::snapshotTask, std::ref(locks), 3);
  for (auto& task : tasks) task.join();

  std::printf("model: %d acquisitions, %d inversions, %d deadlocks, %d timeouts, "
              "%d sensor-bus takes under the motor mutex\n",
              stats.steps, stats.inversions, stats.deadlocks, stats.timeouts,
              stats.busUnderMotor);

  expect(stats.steps >= 4 * model::kIterations,
         "every modelled task must have made progress");
  expect(stats.inversions == 0, "no task may take i2cMutex while holding sensorMutex");
  expect(stats.deadlocks == 0, "the firmware's access patterns must not deadlock");
  expect(stats.timeouts == 0, "no acquisition may fail to complete (a modelled hang)");
}

// A green run above only means something if the model can report a violation at all.
void checkDetectorSeesViolations() {
  model::Stats stats;
  model::Locks locks(stats);
  // 1. Reverse acquisition in one task: sensor then i2c.
  expect(locks.take(1, model::kSensor), "control: sensorMutex is free");
  expect(locks.take(1, model::kI2c), "control: i2cMutex is free");
  expect(stats.inversions == 1, "the model must flag sensor -> i2c as an inversion");
  locks.releaseAll(1);

  // 2. A real cycle: task 1 holds sensor, task 2 holds i2c and waits for sensor; task 1 waiting
  //    for i2c would close the loop.
  expect(locks.take(1, model::kSensor), "control: sensorMutex is free");
  expect(locks.take(2, model::kI2c), "control: i2cMutex is free");
  locks.markWaiting(2, model::kSensor);
  expect(locks.waitWouldCycle(1, model::kI2c), "the model must detect an i2c <-> sensor cycle");
  locks.releaseAll(2);
  locks.releaseAll(1);
  // 3. A task that takes the bus while holding the motor mutex is counted, not fatal (the real
  //    sketch does this from loop(); it is reported, not asserted).
  expect(locks.take(3, model::kMotor), "control: motor mutex is free");
  expect(locks.take(3, model::kI2c), "control: i2cMutex is free");
  expect(stats.busUnderMotor == 1, "the model must count a sensor-bus take under the motor mutex");
  locks.releaseAll(3);
  std::printf("control: %d inversions, %d deadlocks detected by the same model\n",
              stats.inversions, stats.deadlocks);
}

}  // namespace

int main() {
  checkSketchLockOrder();
  checkNoSecondI2cOwner();
  checkEncoderPathTakesNoLocks();
  checkConcurrentPatterns();
  checkDetectorSeesViolations();
  if (failures) {
    std::printf("sensor_lock_order_test: %d failure(s)\n", failures);
    return 1;
  }
  std::printf("sensor_lock_order_test: all checks passed\n");
  return 0;
}
