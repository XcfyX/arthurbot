#pragma once
// `SENSORSTATUS`, `IMUCAL`, `POWERRESET` and `SENSORSHUNT` on the wire.
//
// These commands are dispatched in the sketch's line handler, NOT in
// `controller.execute()`: `Safety.h` is frozen for this task, and the sensor block needs the
// session/epoch/sequence rules anyway. Those rules are therefore re-applied over exactly the values
// the Controller already publishes - `Reply.session`, `Reply.epoch`, `Reply.seq`, which execute()
// fills with its own - and no separate sequence bookkeeping is kept here.
//
// Sequence freshness is decided by the Controller itself: the sketch hands the same line to
// execute(), which parses it, finds no verb of its own, consumes the sequence and returns
// RANGE_OR_COMMAND. "The sequence advanced" therefore proves the frame was fresh and in session, and
// this header never has to compare a number against internal state it cannot see.
//
// What the validator must keep true, mirroring `Controller::execute()`:
//   * a frame with the wrong transport prefix, session, epoch or an already-used sequence is stale;
//   * a *rejected* fresh frame still consumes its sequence (`Safety.h`: "Rejected fresh requests
//     also consume sequence; never retry execution"), so the client learns immediately instead of
//     retrying a frame the body will never accept;
//   * STOP is not implemented here at all. STOP must keep working through the Controller, and a
//     second STOP implementation is exactly the kind of duplicate that drifts.
//
// None of these commands can move a wheel, open the CountGate, touch a lease or clear a fault: the
// only state they change is the sensor service's own.

#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <stdio.h>

#include "Config.h"
#include "SensorBus.h"

namespace motorsensor {

// The exact token that guards the shunt write (contract section 4). It is deliberately ugly: this is
// the one command that can turn a wrong physical part into plausible-looking false current.
static const char* const kShuntConfirmToken = "CONFIRM_SET_SHUNT";

enum class Command {
  None,
  Status,      // SENSORSTATUS [n]
  ImuCal,      // IMUCAL [n]
  PowerReset,  // POWERRESET
  Shunt,       // SENSORSHUNT <milliohm> CONFIRM_SET_SHUNT
};

// Result of routing one line. `plain` commands are read-only status reads, which the Controller
// answers to any transport (like ENC/STATUS/COMMSTATUS/GATESTATUS); everything else mutates sensor
// state and therefore requires the caller's session.
//
// `session`, `epoch` and `seq` are the Controller's own values, taken from the Reply it returned for
// the same line; the sketch never has to parse the frame twice.
struct Route {
  Command command = Command::None;
  bool mutating = false;
  int32_t session = 0, epoch = 0, seq = 0;
  int32_t value = 0;     // IMUCAL sample count, or shunt milliohm
  bool confirmed = false;
};

// Split a line into at most `max` space-separated tokens in place, like `Controller::execute()` does.
// Returns 0 (and leaves `out` untouched) on an empty field, too many fields, or a field that is the
// empty string: a doubled space is malformed rather than "the same thing".
inline size_t tokenize(char* line, char* out[], size_t max) {
  if (!line || !out || max == 0) return 0;
  size_t n = 0;
  char* cursor = line;
  while (*cursor) {
    if (n == max || *cursor == ' ') return 0;
    out[n++] = cursor;
    while (*cursor && *cursor != ' ') ++cursor;
    if (*cursor) {
      *cursor++ = 0;
      if (!*cursor) return 0;
    }
  }
  return n;
}

// Signed decimal, matching Controller's own small integer parser: optional '-', then digits, no
// sign-only, no overflow past int32.
inline bool parseInt(const char* text, int32_t& out) {
  if (!text || !*text) return false;
  bool negative = false;
  if (*text == '-') { negative = true; ++text; }
  if (!*text) return false;
  int64_t v = 0;
  for (const char* p = text; *p; ++p) {
    if (*p < '0' || *p > '9') return false;
    v = v * 10 + (*p - '0');
    if (v > 2147483647LL) return false;
  }
  out = int32_t(negative ? -v : v);
  return true;
}

// Does this line belong to the sensor block at all?
inline bool isSensorCommand(const char* verb) {
  return verb && (!strcmp(verb, "SENSORSTATUS") || !strcmp(verb, "IMUCAL") ||
                  !strcmp(verb, "POWERRESET") || !strcmp(verb, "SENSORSHUNT"));
}

// Route one line. Returns Route with `command==None` when the line is not a sensor command, so the
// caller can fall through to the Controller unchanged.
//
// A line that *is* a sensor command but is malformed still returns a sensor command with
// `value`/`confirmed` at their defaults and `seq` parsed when possible; `replyFor` then answers
// RANGE_OR_COMMAND. That keeps "the verb was ours" and "the arguments were wrong" distinguishable to
// the operator instead of both looking like an unknown command.
inline Route route(char* line, bool wifi) {
  Route r;
  if (!line) return r;
  // Work on a copy: tokenize() splits in place, and the sketch still needs the Controller's view of
  // the untouched line (it hands the same buffer to execute()).
  char copy[160];
  const size_t len = strlen(line);
  if (len >= sizeof copy) return r;
  memcpy(copy, line, len + 1);

  char* t[8] = {nullptr};
  const size_t n = tokenize(copy, t, 8);
  if (n < 5) return r;
  const char* prefix = wifi ? "W1" : "M1";
  if (strcmp(t[0], prefix) != 0) return r;
  if (!isSensorCommand(t[4])) return r;

  if (!strcmp(t[4], "SENSORSTATUS")) {
    // Optional repeat count: `SENSORSTATUS 3` is accepted (and answered once) so a client that
    // appends arguments is not locked out of the only read-only sensor probe. Wrong arguments are
    // still a range error rather than silently ignored.
    if (n == 5 || (n == 6 && parseInt(t[5], r.value) && r.value >= 0 && r.value <= 100)) {
      r.command = Command::Status;
      r.mutating = false;
    }
    return r;
  }
  r.mutating = true;
  if (!strcmp(t[4], "POWERRESET")) {
    if (n == 5) r.command = Command::PowerReset;
    return r;
  }
  if (!strcmp(t[4], "IMUCAL")) {
    // Default 400 per the contract; a bare `IMUCAL` is the common case.
    int32_t count = 400;
    if (n == 5 || (n == 6 && parseInt(t[5], count))) {
      if (count >= 16 && count <= 4000) { r.command = Command::ImuCal; r.value = count; }
    }
    return r;
  }
  // SENSORSHUNT <milliohm> CONFIRM_SET_SHUNT - exactly five or six fields, and three/six must be
  // the literal token. Without it nothing happens at all.
  if (n == 7 && !strcmp(t[6], kShuntConfirmToken) && parseInt(t[5], r.value)) {
    r.command = Command::Shunt;
    r.confirmed = true;
  } else if (n >= 6) {
    // Recognised verb, refused write: keep the command so the operator gets CONFIRM_REQUIRED rather
    // than "unknown command", but never mark it confirmed.
    r.command = Command::Shunt;
    r.confirmed = false;
    parseInt(t[5], r.value);
  }
  return r;
}

// One ACK line: `M1 <session> <epoch> <seq> OK|ERR <reason>`. Same shape the sketch already emits for
// Controller replies, so a client needs no new parser.
inline int formatAck(char* out, size_t size, const Route& r, bool ok, const char* reason) {
  const int n = snprintf(out, size, "M1 %ld %ld %ld %s %s\n", long(r.session), long(r.epoch), long(r.seq),
                         ok ? "OK" : "ERR", reason ? reason : "REFUSED");
  return (n > 0 && size_t(n) < size) ? n : -1;
}

// One SENSORSTATUS line: `M1 <session> <epoch> <seq> SENSORSTATUS {json}`.
inline int formatStatus(char* out, size_t size, const Route& r, const char* json) {
  const int n = snprintf(out, size, "M1 %ld %ld %ld SENSORSTATUS %s\n", long(r.session), long(r.epoch),
                         long(r.seq), json ? json : "{}");
  return (n > 0 && size_t(n) < size) ? n : -1;
}

// The gate the sketch applies before running a mutating sensor command.
//
// `sessionOk` is true when execute() consumed the frame's sequence (see the note at the top of this
// header). Motion liveness is checked for
// every mutating command, not just IMUCAL: a shunt change or an accumulator reset during a goal is
// harmless, but refusing all three keeps one rule instead of three - and the operator never has to
// remember which sensor write is allowed mid-move.
inline bool allowsMutation(bool sessionOk, bool motionActive, Command command, const char*& reason) {
  // Read-only first. A status read needs no session and is allowed mid-move: it changes nothing, and
  // refusing it would blind the operator exactly when they most want to look. The sketch therefore
  // answers SENSORSTATUS on any transport, the same way ENC and GATESTATUS are answered.
  if (command == Command::Status) { reason = "NONE"; return true; }
  if (!sessionOk) { reason = "SESSION"; return false; }
  if (motionActive) { reason = "TARGET_ACTIVE"; return false; }
  reason = "NONE";
  return true;
}

}  // namespace motorsensor
