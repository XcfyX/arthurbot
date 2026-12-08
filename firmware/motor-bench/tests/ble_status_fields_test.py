"""BLE STATUS frame: F2 wheel fields, the degraded ceiling, and the 512-byte budget.

`BleRemote.h` cannot be compiled on the host (NimBLE/Arduino), so this pins its frame the same way
`status_capacity_test.py` pins `/api/status`. Since WO-Q2A2 the STATUS object is assembled by the
dependency-free appender in `BleJsonAppend.h` (the old onRead snprintf put an 800 B _svfprintf_r
entry frame on the 5120 B nimble_host task). This test reconstructs the frame template from that
appender's literal/integer/string/boolean calls and keeps the same per-field budget model.

The budget is per field type, not one global placeholder:

  * `boot` / `at` / `stopCounter` are uint32                        -> 10
  * `session` / `epoch` / `ownerSession` are positive int32         -> 10
    (`Safety.h`'s frame scanner refuses a zero or negative identity, so a sign never appears)
  * `source` is 0..3, `network` -1..3, `bleConnections` 0..2        -> 1 / 2 / 1
  * `manualPwmCeiling` is an 8-bit PWM ceiling                      -> 3
  * `wheelMask` / `autoSuspect` are 4-bit masks                     -> 2
  * `pwm` entries are 8-bit outputs (sign + 3 digits)               -> 4
  * `counts` entries are raw int32 encoder counts                   -> 11
  * `firmware` is `esp-final-` + 12 commit chars + optional `-dirty` + optional `-x######`
    (`scripts/build-firmware.ps1`)                                  -> 36
  * booleans print `true` / `false`                                 -> 5

A frame that cannot fit is never sent truncated: the appender rejects the whole value and
`writeBleStatus` returns false, so onRead replaces the object with the explicit `ok=false`
STATUS_OVERFLOW frame. `EspBleProtocol.status()` rejects that frame as
`STATUS_OR_AUTH_REJECTED`, so the App keeps its previous observation and an unconfirmed mask
stays unconfirmed. The guard and its frame are the last checks below.
"""
from pathlib import Path
import json
import re

LIMIT = 512
BOUNDS = {
    "boot": 10, "protocol": 12, "firmware": 36, "at": 10, "session": 10, "epoch": 10,
    "source": 1, "ownerSession": 10, "stopCounter": 10,
    "enabled": 5, "armed": 5, "fault": 5, "watchdogExpired": 5, "network": 2, "bleConnections": 1,
    "manualPwmCeiling": 3, "estopLatched": 5, "degraded": 5,
    "wheelMask": 2, "autoSuspect": 2, "pwm": 4, "counts": 11,
    # Latch identity (Gemini Round-2 batch 1). `lq` = latchSeq, `lr` = estopReason,
    # `ls` = latchSource; short keys because 512 bytes is a hard BLE characteristic limit (full names
    # were 521 in this same worst-case model). seq is a uint32 counter, the reason is the existing
    # latch token (longest "MOTOR_TASK_STALL" = 16) and the source is a short token ("SERIAL" = 6).
    # The sketch clips both strings to those lengths before they reach the controller.
    "lq": 10, "lr": 16, "ls": 6,
}

TESTS = Path(__file__).parent
MOTOR_BENCH = TESTS.parent / "motor_bench"
source = (MOTOR_BENCH / "BleRemote.h").read_text(encoding="utf-8")
header = (MOTOR_BENCH / "BleJsonAppend.h").read_text(encoding="utf-8")


def without_comments(text: str) -> str:
    return "\n".join(line.split("//", 1)[0] for line in text.splitlines())


def appender_format(start_marker: str, end_marker: str) -> str:
    """Rebuild a printf-like template from one write* function's appender chain."""
    begin = header.index(start_marker)
    region = header[begin:header.index(end_marker, begin)]
    parts: list[str] = []
    token = re.compile(r'\.lit\("((?:\\.|[^"\\])*)"\)|\.(u32|i32|string|boolean)\([^()]*\)')
    for match in token.finditer(region):
        if match.group(2) is None:
            parts.append(json.loads('"' + match.group(1) + '"'))
        else:
            parts.append({"u32": "%lu", "i32": "%ld", "string": "%s", "boolean": "%s"}[match.group(2)])
    return "".join(parts)


frame_format = appender_format("inline bool writeBleStatus(char* out",
                               "inline bool writeBleStatusOverflow")

# 1. The two-layer degraded state travels in the frame, next to the ceiling the output gate applies.
for needle in ('"manualPwmCeiling":', '"estopLatched":', '"degraded":',
               '"wheelMask":', '"autoSuspect":'):
    assert needle in frame_format, f"BLE STATUS must carry {needle}"

# 1b. The latch identity is appended so the existing contiguous wheel/degraded keys stay untouched.
assert '"lq":%lu,"lr":"%s","ls":"%s"}' in frame_format, \
    "BLE STATUS must carry lq/lr/ls (latchSeq/estopReason/latchSource)"

# 2. Every value comes from the same source /api/status reads, not from a second copy of the state.
block = source[source.index("static char status[512];"):]
block = block[:block.index("c->setValue(status)")]
for needle in ("wheelMask=chassis.disabledMask", "suspectMask=autoDegrade.suspectMask()",
               "estopLatched=controller.stopLatched()", "latchSeq=controller.stopLatchSeq()",
               "estopReason=controller.stopLatchReason()", "latchSource=controller.stopLatchSource()"):
    assert needle in block, f"BLE STATUS must read {needle}"
assert "mibotjson::writeBleStatus(status,sizeof status,statusValues)" in block, \
    "BLE STATUS must be assembled by the fixed-capacity appender"
assert "statusValues.manualPwmCeiling=degraded::pwmCeiling(wheelMask,PWM_CEILING)" in block, \
    "manualPwmCeiling must report the ceiling the output gate applies"

# 3. Budget: every printed field has an explicit bound, and the worst case is under the buffer.
#    A conversion inside an array (`"pwm":[%d,%d,%d,%d]`) has no key of its own and belongs to the
#    field the array is named after.
TOKEN = re.compile(r'(?:"([A-Za-z]+)":)?(%(?:l)?[sdu])')
tokens, last_key = [], None
for match in TOKEN.finditer(frame_format):
    if match.group(1):
        last_key = match.group(1)
    tokens.append((match.start(2), match.end(2), last_key))
missing = sorted({key for _, _, key in tokens if key not in BOUNDS})
assert not missing, f"no length bound for BLE STATUS field(s): {missing}"


def token(key: str) -> str:
    """A worst-case value for one field, still valid JSON of exactly the budgeted length."""
    if key in ("protocol", "firmware", "lr", "ls"):
        return '"' + "x" * BOUNDS[key] + '"'
    if key in ("enabled", "armed", "fault", "estopLatched", "degraded"):
        return "false"
    return "9" * BOUNDS[key]


parts, pos = [], 0
for start, end, key in tokens:
    parts.append(frame_format[pos:start])
    parts.append(token(key))
    pos = end
parts.append(frame_format[pos:])
# The rendered worst case must still be a single complete JSON object, not a truncated one.
worst_frame = json.loads("".join(parts))
assert isinstance(worst_frame, dict)
worst = len("".join(parts).encode("utf-8"))
assert worst < LIMIT, f"BLE STATUS worst case {worst} bytes >= {LIMIT}"

# 4. A frame that does not fit is refused, never truncated.
assert "const bool statusFits=mibotjson::writeBleStatus(status,sizeof status,statusValues);" in source, \
    "BLE STATUS append result guard missing"
assert "if(!statusFits)" in source, "BLE STATUS overflow branch missing"
assert "mibotjson::writeBleStatusOverflow(status,sizeof status,encoderBoot,millis());" in source, \
    "BLE STATUS overflow frame missing"
overflow_format = appender_format("inline bool writeBleStatusOverflow", "inline bool writeBleAck")
assert overflow_format == '{"boot":%lu,"protocol":"ESP-COMM/1.1","ok":false,' \
                           '"result":"STATUS_OVERFLOW","at":%lu}', \
    f"STATUS_OVERFLOW frame changed: {overflow_format}"
# onRead itself must no longer run any printf-family conversion.
onread = without_comments(source[source.index("void onRead("):source.index("void onWrite(")])
for banned in ("snprintf", "sprintf", "printf("):
    assert banned not in onread, f"onRead still uses {banned}"
for banned in ("snprintf", "sprintf", "printf("):
    assert banned not in without_comments(header), f"BleJsonAppend.h must not use {banned}"

print(f"BLE status fields PASS: wheel fields present, degraded ceiling wired, "
      f"worst case {worst} bytes < {LIMIT} ({LIMIT - worst} bytes headroom), "
      f"appender guard + STATUS_OVERFLOW pinned")
