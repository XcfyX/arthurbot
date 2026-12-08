"""Check the saved native project and exported fabrication geometry."""
import hashlib
import json
from pathlib import Path
import re
import sys
import zipfile

root = Path(__file__).resolve().parents[1]
project = Path(sys.argv[1])
gerber = Path(sys.argv[2])
rows = {}
kind = None
for line in (project / 'pcb/PCB1.epcb2').read_text(encoding='utf8').splitlines():
    hs, bs = line.split('||', 1)
    h = json.loads(hs)
    bs = bs[:-1] if bs.endswith('|') else bs
    b = json.loads(bs) if bs else None
    if h['type'] == 'DOCHEAD':
        kind = b['docType']
        continue
    if kind == 'PCB' and (h['id'] not in rows or h.get('ticket', 0) >= rows[h['id']][0].get('ticket', 0)):
        rows[h['id']] = (h, b)
live = [(h, b) for h, b in rows.values() if b is not None]
get = lambda t: [(h, b) for h, b in live if h['type'] == t]
refs = {b['parentId']: b['value'] for h, b in get('ATTR') if b.get('key') == 'Designator'}
actual = {}
for h, b in get('PAD_NET'):
    if b.get('padNet'):
        _, cid, pin, pid = json.loads(h['id'])
        actual.setdefault(b['padNet'], []).append([refs[cid], pin])
expected = json.loads((root / 'design/expected-netlist.json').read_text())
expected = {n: [p for p in pins if not p[0].startswith('#')] for n, pins in expected.items()}
assert {n: sorted(p) for n, p in actual.items()} == {n: sorted(p) for n, p in expected.items()}
power = {'VM_LEFT', 'VM_RIGHT', '+5V_EXT', 'BAT_RAW', 'VBAT', *(w + '_OUT' + n for w in ['LF', 'LR', 'RF', 'RR'] for n in ['1', '2'])}
widths = {n: min(b['width'] * .0254 for h, b in get('LINE') if b.get('netName') == n) for n in power}
assert all(v >= 1.499 for v in widths.values()), widths
assert widths['BAT_RAW'] >= 1.999 and widths['VBAT'] >= 2.699
assert ['J28','2'] in actual['GND'] and ['J28','3'] not in actual['GND']
assert sorted(actual['BAT_RAW']) == [['J28','1'],['J29','1']]
assert sorted(actual['VBAT']) == [['J16','2'],['J17','2'],['J29','2'],['J30','1']]
assert {'JP3','J27'}.isdisjoint(refs.values())
assert ['J25','2'] in actual['+5V_EXT'] and ['J26','2'] in actual['+5V_EXT']
assert [n for n in actual if n in ('V_SERVO','EXT_SERVO_5V')] == []
assert len(get('COMPONENT')) == 32 and len(actual) == 55
assert len(get('POUR')) == len(get('POURED')) == 4
assert all(b['netName'] == 'GND' and b['keepIsland'] is False for h, b in get('POUR'))
assert len(get('VIA')) > 0
assert {b['layerId'] for h,b in get('POUR')} == {1,2,15,16}
assert all(b['layerId'] in (1,2) or (b['layerId']==15 and b['netName'] in ('LF_OUT1','VM_LEFT')) for h,b in get('LINE') if b.get('netName') in power)
assert all(b['width']*.0254>=2.999 for h,b in get('LINE') if b['layerId']==15 and b.get('netName')=='VM_LEFT')
assert all(b['holeDiameter']*.0254 >= .799 for h,b in get('VIA') if b['netName'] in power)
assert all(b['holeDiameter'] * .0254 >= .2999 and b['viaDiameter'] * .0254 >= .609 for h, b in get('VIA'))
assert all(b['mirror'] is False for h, b in get('STRING') if b['layerId'] == 4)
stack_mm = sum(b['thickness'] for h, b in get('LAYER_PHYS')) * .0254
assert abs(stack_mm - 1.6) < .001
with zipfile.ZipFile(gerber) as z:
    assert z.testzip() is None
    names = z.namelist()
    for suffix in ['GTL', 'GBL', 'G1', 'G2', 'GTS', 'GBS', 'GTO', 'GBO', 'GKO']:
        assert sum(n.endswith('.' + suffix) for n in names) == 1
    outline = z.read('Gerber_BoardOutlineLayer.GKO').decode()
    assert '%FSLAX45Y45*%' in outline
    points = {(int(x) / 1e5, int(y) / 1e5) for x, y in re.findall(r'X(-?\d+)Y(-?\d+)D0[12]', outline)}
    assert points == {(0, 0), (100, 0), (100, -100), (0, -100)}
    npth = z.read('Drill_NPTH_Through.DRL').decode()
    assert 'T01C3.50000' in npth
    holes = [(float(x), -float(y)) for x, y in re.findall(r'X(-?[\d.]+)Y(-?[\d.]+)', npth)]
    assert sorted(holes) == sorted([(7,5),(93,5),(7,63),(93,63),(43,10.65),(96.5,10.65),(43,31.15),(96.5,31.15)])
    pth=z.read('Drill_PTH_Through.DRL').decode()
    slot_lines=re.findall(r'^X[^\n]*G85[^\n]*',pth,re.M)
    assert len(slot_lines)==3
    assert 'X13.7Y-30.75G85X13.7Y-33.25' in pth
    assert 'X7.7Y-31.0G85X7.7Y-33.0' in pth
    assert 'X11.7Y-36.7G85X9.7Y-36.7' in pth
    assert not re.search(r'T\d+C3\.[05]0000',pth)
    via_drill = z.read('Drill_PTH_Through_Via.DRL').decode()
    assert len(re.findall(r'^X', via_drill, re.M)) == len(get('VIA'))
    assert set(re.findall(r'T\d+C([\d.]+)', via_drill)) == {f"{b['holeDiameter']*.0254:.5f}" for h,b in get('VIA')}
    copper_areas = {}
    for name in ['Gerber_TopLayer.GTL', 'Gerber_InnerLayer1.G1', 'Gerber_InnerLayer2.G2', 'Gerber_BottomLayer.GBL']:
        copper = z.read(name).decode()
        assert '%MOMM*%' in copper and '%FSLAX45Y45*%' in copper
        if name == 'Gerber_TopLayer.GTL':
            assert re.search(r'%ADD\d+C,1\.500\d*\*%', copper)
        areas = int(re.search(r'Copper Areas: (\d+)', copper)[1])
        assert areas > 0
        copper_areas[name] = areas
drc = json.loads((root / 'reports/pcb-drc.json').read_text(encoding='utf8'))
physical_path = root / 'reports/physical-clearance.json'
physical = json.loads(physical_path.read_text(encoding='utf8')) if physical_path.exists() else {}
mechanical = json.loads((root / 'reports/mechanical-clearance.json').read_text(encoding='utf8'))
assert mechanical['hole_pitch_mm'] == [53.5, 20.5] and mechanical['hole_diameter_mm'] == 3.5
assert mechanical['source_pcb_sha256'] == hashlib.sha256((project / 'pcb/PCB1.epcb2').read_bytes()).hexdigest()
assert mechanical['ina_terminal_direction'] == 'LEFT'
assert mechanical['j7_top_to_bottom_nets'] == ['+3V3', 'GND', 'I2C_SDA', 'I2C_SCL', 'INA_ALERT_N']
assert mechanical['status'] == 'PASS_DESIGN_ENVELOPES_WITH_STATED_HARNESS_INSTALLATION'
physical_matches_source = physical.get('source_pcb_sha256') == hashlib.sha256((project / 'pcb/PCB1.epcb2').read_bytes()).hexdigest() and physical.get('dsn_sha256') == hashlib.sha256((root / 'reports/copper-check.dsn').read_bytes()).hexdigest()
production_ready = physical_matches_source and physical.get('unconnected_copper_groups') == 0 and physical.get('open_probe_detected') is True and physical.get('clearance_errors') == 0 and physical.get('short_probe_detected') is True and drc.get('final_drc_pass') is True and drc.get('live_drc') == [] and drc.get('cold_reopen_drc') == []
report = dict(date='2026-10-20', physical_clearance_errors=physical.get('clearance_errors'), saved_native_project=True, components=32, nets=55,
              connected_pins=sum(map(len, actual.values())), net_parity='PASS',
              power_min_width_mm=widths, stack_mm=stack_mm, vias=len(get('VIA')),
              via_hole_mm=sorted({round(b['holeDiameter']*.0254,4) for h,b in get('VIA')}), via_pad_mm=sorted({round(b['viaDiameter']*.0254,4) for h,b in get('VIA')}), ground_pours=4, copper_layers=4, outer_copper_oz=1, inner_copper_oz=.5,
              ground_islands_preserved=False, geometry_checks='PASS', production_ready=production_ready, pending=None if production_ready else drc.get('pending', 'DRC not passed'), bottom_silk_physical_readability='mirrored in top-view Gerber; reviewed',
              board_mm=[100, 100], mounting_holes_diameter_mm=3.5, mounting_holes_mm=holes,
              copper_areas=copper_areas, gerber_sha256=hashlib.sha256(gerber.read_bytes()).hexdigest(),
              native_line_records=len(get('LINE')), physical_assembly='NOT_RUN', total_continuous_design_A=4, dc_jack_rating_A=5,
              mechanical_envelopes='PASS_WITH_STATED_HARNESS_INSTALLATION',
              thermal_stall_vibration='NOT_RUN', order_submitted=False)
(root / 'reports/fabrication-check.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf8', newline='\n')
print(json.dumps(report, ensure_ascii=False))
