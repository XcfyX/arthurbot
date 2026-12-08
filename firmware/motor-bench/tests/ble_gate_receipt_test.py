"""GATESTATUS keeps its gate receipt: the generic ACK must never overwrite it.

`BleRemote.h` cannot be compiled on the host (NimBLE/Arduino), so this pins its source the same
way `ble_status_fields_test.py` and `status_capacity_test.py` do: the text of the dispatch, and
the frame `gateJson` actually writes.

Regression guarded (WO-Q2A item 3, tightened by WO-Q2A2-FIX1): the last dispatch chain of `onWrite`
must be

    if (r.ok && GATESTATUS) gateJson(...) ; else if (r.ok && GOALSTATUS) goalJson(...) ;
    else if (!writeBleAck(...)) writeBleAckOverflow(...)

A successful `GATESTATUS` write is answered by `gateJson`; if that branch lost its `else` (or a
generic ACK was emitted after it), the short `{"boot":...,"result":"%s"}` frame would replace the
gate receipt in `p->reply` and the App would lose the gate state it just asked for. The firmware at
HEAD 09e29ff7 is already correct - this test locks the behaviour. WO-Q2A2-FIX1 added the ACK
overflow guard: a rejected `writeBleAck` object is replaced by the fixed ACK_OVERFLOW frame.
"""
from pathlib import Path
import json
import re

TESTS = Path(__file__).parent
MOTOR_BENCH = TESTS.parent / "motor_bench"
source = (MOTOR_BENCH / "BleRemote.h").read_text(encoding="utf-8")
services = (MOTOR_BENCH / "CommServices.h").read_text(encoding="utf-8")
header = (MOTOR_BENCH / "BleJsonAppend.h").read_text(encoding="utf-8")


def split_statements(text: str) -> list[str]:
    """Split on ';' at paren depth 0, skipping string/char literals."""
    out, buf, depth, i = [], [], 0, 0
    while i < len(text):
        ch = text[i]
        if ch == '"' or ch == "'":
            quote = ch
            buf.append(ch)
            i += 1
            while i < len(text):
                buf.append(text[i])
                if text[i] == "\\":
                    i += 1
                    if i < len(text):
                        buf.append(text[i])
                elif text[i] == quote:
                    i += 1
                    break
                i += 1
            continue
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        if ch == ";" and depth == 0:
            out.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
        i += 1
    if "".join(buf).strip():
        out.append("".join(buf).strip())
    return out


def flat(text: str) -> str:
    return re.sub(r"\s+", " ", text)


# -----------------------------------------------------------------------------------------------
# 1. The chain: gate first, goal second, generic ACK only through `else`.

start = source.index('if(r.ok && !strcmp(r.reason,"GATESTATUS"))')
end = source.index('// Target this central only')
region = source[start:end]
statements = [s for s in split_statements(region) if s]

assert len(statements) == 3, f"onWrite must end with exactly three reply writers, got {len(statements)}"
gate, goal, ack = (flat(s) for s in statements)

assert gate.startswith('if(r.ok && !strcmp(r.reason,"GATESTATUS"))'), gate[:80]
assert 'gateJson(p->reply,sizeof p->reply,r)'.replace(" ", "") in gate.replace(" ", "")
assert goal.startswith('else if(r.ok && !strcmp(r.reason,"GOALSTATUS"))'), goal[:80]
assert "goalJson(p->reply,sizeof p->reply,r)".replace(" ", "") in goal.replace(" ", "")
# The generic frame is `else if(!mibotjson::writeBleAck(...)) writeBleAckOverflow(...)`: it can only
# be reached after the two tests above fail, and its own condition guards the ACK append result.
assert ack.startswith("else if(!mibotjson::writeBleAck(p->reply,sizeof p->reply,"), ack[:90]
assert ack.endswith("mibotjson::writeBleAckOverflow(p->reply,sizeof p->reply)"), ack[-60:]
assert 'encoderBoot,p->session,epoch,r.seq,millis(),r.ok,r.reason?r.reason:"NONE"' in ack, \
    "generic ACK must keep boot/session/epoch/seq/at and fall back a null reason to NONE"

# Exactly one writer per statement (`f(p->reply,sizeof p->reply,..)` mentions it twice), and
# nothing else in the region touches p->reply. The guarded ACK statement holds both writers.
assert [w.count("p->reply") for w in [gate, goal, ack]] == [2, 2, 4], "unexpected extra p->reply writes"
assert region.count("snprintf(p->reply") == 0, "generic ACK must not use snprintf"
assert region.count("mibotjson::writeBleAck(p->reply") == 1
assert region.count("mibotjson::writeBleAckOverflow(p->reply") == 1
assert region.count("gateJson(p->reply") == 1 and region.count("goalJson(p->reply") == 1

# Branch selection derived from the parsed conditions, not from a second hand-written copy of the
# rule: first condition that holds wins, the generic ACK is the fallback.
def selected(reason: str, ok: bool) -> str:
    branches = [("gate", gate), ("goal", goal)]
    for name, statement in branches:
        match = re.match(r'(?:else )?if\(r\.ok && !strcmp\(r\.reason,"([A-Z_]+)"\)\)', statement)
        assert match, f"unrecognised branch condition: {statement[:60]}"
        if ok and reason == match.group(1):
            return name
    return "ack"


assert selected("GATESTATUS", True) == "gate", "GATESTATUS must be answered by gateJson"
assert selected("GOALSTATUS", True) == "goal"
assert selected("GATESTATUS", False) == "ack", "a failed reply must stay on the generic ACK"
assert selected("DISABLED_OR_FAULT", True) == "ack"

# -----------------------------------------------------------------------------------------------
# 2. What gateJson writes for that reply is the gate frame, not the generic ACK.

gate_source = services[services.index("static void gateJson"):services.index("static void goalJson")]
gate_call = gate_source[gate_source.index("snprintf("):]
format_literal = re.search(r'snprintf\(out,capacity,"((?:\\.|[^"\\])*)"', gate_source).group(1)
gate_format = json.loads('"' + format_literal + '"')

assert gate_format.startswith('{"ok":true,"result":"%s"'), gate_format[:40]
# The first value after the format string is the reply's reason, so the receipt names itself.
first_arg = re.search(r'"\s*,\s*([A-Za-z0-9_.\->]+)', gate_call).group(1)
assert first_arg == "reply.reason", f"gateJson result must come from reply.reason, got {first_arg}"

def render(fmt: str, values: dict[str, list[str]]) -> tuple[str, dict]:
    """Fill a pinned frame from the source; `values['strings']` supplies %s conversions in order."""
    strings = iter(values["strings"])
    args: list[object] = [100000 if spec != "%s" else next(strings)
                          for spec in re.findall(r"%(?:l)?[sdu]", fmt)]
    text = fmt.replace("%lu", "%d").replace("%ld", "%d") % tuple(args)
    return text, json.loads(text)


gate_text, gate_frame = render(gate_format, {"strings": ["GATESTATUS", "false", "false", "false",
                                                          "false", "false", "false", "NONE",
                                                          "DEFAULT", "false"]})
assert gate_frame["result"] == "GATESTATUS", gate_frame
assert {"closedLoopRequested", "calibratedMask", "refusal", "qualified"} <= set(gate_frame), \
    "the gate receipt must carry the gate state, not just the ACK fields"

def appender_format(start_marker: str, end_marker: str) -> str:
    """Rebuild the printf-like template from one BleJsonAppend.h write* chain."""
    begin = header.index(start_marker)
    body = header[begin:header.index(end_marker, begin)]
    parts: list[str] = []
    token = re.compile(r'\.lit\("((?:\\.|[^"\\])*)"\)|\.(u32|i32|string|boolean)\([^()]*\)')
    for match in token.finditer(body):
        if match.group(2) is None:
            parts.append(json.loads('"' + match.group(1) + '"'))
        else:
            parts.append({"u32": "%lu", "i32": "%ld", "string": "%s", "boolean": "%s"}[match.group(2)])
    return "".join(parts)


ack_format = appender_format("inline bool writeBleAck(", "inline bool writeBleAckOverflow(")
assert ack_format == '{"boot":%lu,"protocol":"ESP-COMM/1.1","session":%ld,"epoch":%ld,' \
                     '"seq":%ld,"at":%lu,"ok":%s,"result":"%s"}', \
    f"generic ACK frame changed: {ack_format}"
assert re.findall(r"%(?:l)?[sdu]", ack_format) == ["%lu", "%ld", "%ld", "%ld", "%lu", "%s", "%s"]
ack_text, ack_frame = render(ack_format, {"strings": ["true", "GATESTATUS"]})
assert set(ack_frame) - set(gate_frame), "the two writers must write different frames"
assert "closedLoopRequested" not in ack_frame, "the generic ACK cannot carry the gate state"
assert len(gate_text.encode()) > len(ack_text.encode()), "the gate receipt is the larger frame"

# WO-Q2A2-FIX1: a rejected writeBleAck object is replaced by this fixed, literal-only frame.
ack_overflow_format = appender_format("inline bool writeBleAckOverflow(", "} // namespace mibotjson")
assert ack_overflow_format == '{"ok":false,"result":"ACK_OVERFLOW"}', \
    f"ACK_OVERFLOW frame changed: {ack_overflow_format}"
assert re.findall(r"%(?:l)?[sdu]", ack_overflow_format) == [], \
    "ACK_OVERFLOW must not carry any variable field"
assert json.loads(ack_overflow_format) == {"ok": False, "result": "ACK_OVERFLOW"}

# The chain selects `gate`, and that branch is the only writer of p->reply for this reply, so the
# final value is exactly the gate frame rendered above.
assert selected("GATESTATUS", True) == "gate"
print(f"gate receipt PASS: GATESTATUS -> gateJson ({len(gate_text.encode())} B, "
      f"gate keys pinned), generic ACK only via else ({len(ack_text.encode())} B, "
      f"ACK_OVERFLOW fallback {len(ack_overflow_format.encode())} B)")
