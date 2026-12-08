"""BLEPAGE serializers: static scratch (no callback stack frame) and integer-only TRAIL points.

`BleRemote.h` cannot be compiled on the host (NimBLE/Arduino), so - like
`ble_status_fields_test.py` - this pins what the source says and checks the arithmetic it
prescribes. The measured facts behind it (WO-Q2A, boot 1872793162): the NimBLE host task had
`nimbleStackMinFreeBytes = 68` and the onWrite entry frame was 688 B, while the three BLEPAGE
snapshot objects cost 448 B of frame together (State 56, Snapshot 224, BlePage 168).

Section 1 locks those three locals in static storage, together with the reason it is safe.
Section 2 locks the integer-only point formatter: xMm/yMm as whole millimetres, headingDeg still
a degrees literal with three decimals built from an integer millidegree value, so every field
name and unit the App parses stays the same.
"""
from pathlib import Path
import json
import re

TESTS = Path(__file__).parent
source = (TESTS.parent / "motor_bench" / "BleRemote.h").read_text(encoding="utf-8")

start = source.index('if(!strncmp(data,"BLEPAGE ",8))')
end = source.index("// BLE-only finite tasks")
region = source[start:end]

# -----------------------------------------------------------------------------------------------
# 1. The three page snapshots are static, not stack, and the serial-safety premise is written down.

for declaration, stack_copy in (
    ("static mibotodom::State pose;", "mibotodom::State pose{}"),
    ("static motorbus::Snapshot sample;", "motorbus::Snapshot sample{}"),
    ("static mibottrail::BlePage page;", "mibottrail::BlePage page{}"),
):
    assert declaration in region, f"BLEPAGE scratch must be static: {declaration}"
    assert stack_copy not in region, f"BLEPAGE must not build {stack_copy} on the callback stack"

assert "serially on its host task" in region, "the serial-callback premise must stay documented"
for needle in ("pose=odometry.state()", "sample=sensors.snapshot()", "page=trajectoryHistory.blePage(after)"):
    assert needle in region, f"the static scratch must be filled under its lock: {needle}"
# Neither malloc nor a copy of the object afterwards: the scratch is the only copy.
assert "malloc" not in region and "new " not in region, "no heap allocation in a BLE page callback"

# -----------------------------------------------------------------------------------------------
# 2. TRAIL points use integer conversions only, and still print the same fields and units.

def without_comments(text: str) -> str:
    """Drop //-comments so prose about "%f" does not count as a conversion."""
    return "\n".join(line.split("//", 1)[0] for line in text.splitlines())


code = without_comments(region)
float_spec = re.compile(r"%(?:[-+ #0]*)(?:\d+|\*)?(?:\.(?:\d+|\*))?(?:hh|h|ll|l|z|j|t|L)?[eEfgGaA]")
assert not float_spec.search(code), f"float conversion left in BLEPAGE: {float_spec.search(code).group()}"

assert '\\"xMm\\":%ld,\\"yMm\\":%ld,' in region
assert '\\"headingDeg\\":%s%ld.%03ld,' in region
assert '\\"auto\\":%s,\\"breakBefore\\":%s}' in region

# The integer arithmetic that replaces %.2f / %.3f, pinned so the emulation below stays true.
for needle in ("lroundf(pt.xMm),yMm=lroundf(pt.yMm)",
               "headingMdeg=lroundf(pt.headingDeg*1000.0f)",
               "headingWhole=headingMdeg/1000",
               "headingFrac=headingMdeg%1000",
               "(headingMdeg<0 && headingWhole==0)"):
    assert needle in region, f"TRAIL integer formatting changed: {needle}"

# Emulation of the pinned arithmetic: the JSON numbers must equal the old %.2f / %.3f values
# within the documented display rounding, and the degrees literal must keep its unit.
def format_point(x: float, y: float, heading: float) -> tuple[int, int, str]:
    def lround(value: float) -> int:  # C lroundf: half away from zero
        return int(value + 0.5) if value >= 0 else -int(-value + 0.5)
    x_mm, y_mm = lround(x), lround(y)
    mdeg = lround(heading * 1000.0)
    whole = int(mdeg / 1000)                  # C: truncation toward zero
    frac = abs(mdeg - whole * 1000)           # C: abs(headingMdeg % 1000)
    prefix = "-" if mdeg < 0 and whole == 0 else ""
    return x_mm, y_mm, f"{prefix}{whole}.{frac:03d}"


points = [
    (123.4, -45.6, 12.3456), (0.4, -0.4, -0.0004), (-0.6, 0.6, -0.3454),
    (-999.5, 999.5, -179.9995), (0.0, 0.0, 0.0), (12.004, 12.006, 179.9994),
]
for x, y, heading in points:
    x_int, y_int, literal = format_point(x, y, heading)
    assert abs(x_int - x) <= 0.5 and abs(y_int - y) <= 0.5, "millimetre rounding bound"
    assert abs(float(literal) - heading) <= 0.0005 + 1e-9, f"heading {literal} drifts from {heading}"
    point = json.loads('{"seq":1,"atMs":1,"xMm":%d,"yMm":%d,"headingDeg":%s,"auto":true,"breakBefore":false}'
                       % (x_int, y_int, literal))
    assert set(point) == {"seq", "atMs", "xMm", "yMm", "headingDeg", "auto", "breakBefore"}
    assert isinstance(point["headingDeg"], float), "headingDeg must stay a JSON number in degrees"

# A negative heading below one degree must not collapse to "+0.xxx"; a negative sub-millimetre
# position rounds to 0, not to -0.
assert format_point(-0.4, -0.4, -0.3454) == (0, 0, "-0.345")
assert format_point(0.0, 0.0, -0.0004) == (0, 0, "0.000")
assert format_point(0.0, 0.0, 12.3456)[2] == "12.346"

# A single point is shorter than before: the old frame carried six float conversions per point.
old_point = ('{"seq":1,"atMs":1,"xMm":%.2f,"yMm":%.2f,"headingDeg":%.3f,"auto":true,"breakBefore":false}'
             % (123.4, -45.6, 12.3456))
new_point = ('{"seq":1,"atMs":1,"xMm":%ld,"yMm":%ld,"headingDeg":%s%ld.%03ld,"auto":true,"breakBefore":false}'
             % (123, -46, "", 12, 346))
assert len(new_point) <= len(old_point), "integer points must not grow the P1 page"
print(f"BLEPAGE stack PASS: State/Snapshot/BlePage static (448 B of frame removed), serial premise "
      f"documented; TRAIL points integer-only ({len(new_point)} B vs {len(old_point)} B for one point)")
