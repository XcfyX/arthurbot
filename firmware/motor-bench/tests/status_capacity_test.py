"""Bound the actual C status format against the shared statusJson() buffer."""
from pathlib import Path
import json
import re
source = (Path(__file__).parent.parent / "motor_bench/CommServices.h").read_text(encoding="utf-8")
# The W1/HTTP status frame is written into CommServices.h's kStatusJsonCapacity buffer (3072). The
# old 2048 limit here was the telemetry task's scratch, which had already started truncating the
# object (the pinned conservative frame is ~2155 B); telemetry now uses the same capacity.
CAPACITY = 3072
def literal(call):
    return json.loads('"' + re.search(call + r'"((?:\\.|[^"\\])*)"', source).group(1) + '"')
frame_format = literal(r'snprintf\(out,capacity,')
speed_source=(Path(__file__).parent.parent / "motor_bench/SpeedFields.h").read_text(encoding="utf-8")
speed_format=json.loads('"'+re.search(r'snprintf\(out,size,"((?:\\.|[^"\\])*)"',speed_source).group(1)+'"')
speed=speed_format.replace("%lu","%d") % tuple(["SPEED","false"]+[-20000.0]*4+[-5000.0]*8+[-85899345920.0]*4+[-25000.0]*4+['-1200000.000']*4+[15]+['ENCODER_INVALID']*4+['false']*4+[4294967295,4294967295])
assert len(speed.encode())<896
strings = [speed, '{"session":2147483647,"epoch":2147483647,"seq":2147483647,"ok":false,"result":"DISABLED_OR_FAULT","left":-5000,"right":-5000}', "x" * 64, "x" * 32]
args = []
index = 0
for match in re.finditer(r'%(?:l)?[sdu]', frame_format):
    spec = match.group()
    if spec == "%s":
        args.append(strings[index] if index < 4 else ("x" * 32 if frame_format[match.start()-1] == '"' else "false"))
        index += 1
    else:
        args.append(4294967295 if spec == "%lu" else -2147483648)
frame = frame_format.replace("%ld", "%d").replace("%lu", "%d") % tuple(args)
json.loads(frame)
assert len(frame.encode("utf-8")) < CAPACITY, "W1 bounded response would truncate"
print(f"status capacity PASS: conservative {len(frame.encode('utf-8'))} bytes < {CAPACITY}")

# The status frame gained the latch identity (Gemini Round-2 batch 1). It must stay inside the
# `estop` object rather than becoming three more top-level keys, and the capacity constant is what
# both callers (HTTP /api/status and the telemetry task) size their buffers from.
assert '"estop":{"latched":%s,"reason":"%s","seq":%lu,"source":"%s","atMs":%lu}' in frame_format, \
    "status estop object must carry latched/reason/seq/source/atMs"
assert "static constexpr size_t kStatusJsonCapacity=3072;" in source, "status capacity constant missing"
assert "char out[kStatusJsonCapacity];statusJson" in source, "HTTP /api/status must use the shared capacity"
assert "status[kStatusJsonCapacity];statusJson" in source, "telemetry status scratch must use the shared capacity"
print("status estop identity PASS: seq/source/atMs present, both callers share the 3072-byte buffer")

# The BLE STATUS frame has its own pinned test: per-field bounds, the 512-byte characteristic
# ceiling and the latch short keys. Importing it here (the module runs its checks on import) keeps
# CI's single `python status_capacity_test.py` step covering both frames without a second, looser
# duplicate model (the old block here used a 64-char firmware string that no build can produce).
import sys
sys.path.insert(0, str(Path(__file__).parent))
import ble_status_fields_test  # noqa: E402,F401

gate_source=source[source.index('static void gateJson'):source.index('static void goalJson')]
gate_format=json.loads('"'+re.search(r'snprintf\(out,capacity,"((?:\\.|[^"\\])*)"',gate_source).group(1)+'"')
gate_args=[]
for match in re.finditer(r'%(?:l)?[sdu]',gate_format):
    if match.group()=='%s':
        gate_args.append('x'*32 if gate_format[match.start()-1]=='"' else 'false')
    else: gate_args.append(100000)
gate=gate_format % tuple(gate_args)
json.loads(gate)
assert len(gate.encode())<512, 'GATESTATUS would truncate on BLE'
print(f'gate capacity PASS: conservative {len(gate.encode())} bytes < 512')
