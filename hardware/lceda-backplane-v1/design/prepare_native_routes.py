"""Prepare native LCEDA DSN for the local router; retain native power routes."""
from pathlib import Path
import re
import json
import sys

s=Path(sys.argv[1]).read_text()
power={'VM_LEFT','VM_RIGHT','+5V_EXT','BAT_RAW','VBAT',*(w+'_OUT'+n for w in ['LF','LR','RF','RR'] for n in ['1','2'])}
def end(text,start):
    depth=0;quoted=False;escape=False
    for i in range(start,len(text)):
        c=text[i]
        if escape:escape=False
        elif c=='\\' and quoted:escape=True
        elif c=='"':quoted=not quoted
        elif not quoted:
            depth+=(c=='(')-(c==')')
            if depth==0:return i+1
    raise ValueError('Unbalanced native DSN')

# LCEDA may emit two via0 definitions after a rule change. Keep the last one.
vias=list(re.finditer(r'\(padstack via0\b',s))
for match in vias[:-1][::-1]:s=s[:match.start()]+s[end(s,match.start()):]
s=re.sub(r'\(via via0(?: via0)*\s*\)','(via via0)',s)
s=s.replace('(rule(clear ', '(rule(clearance ')
# LCEDA quotes class members with apostrophes, which SPECCTRA treats as name text.
s=re.sub(r"(\(class\s+\S+\s+)'([^']+)'",lambda m:m[1]+m[2],s)
def clean_polygon(match):
    values=match[3].split()
    if len(values)%2:return match[0]
    points=[]
    for i in range(0,len(values),2):
        point=(values[i],values[i+1])
        if not points or point!=points[-1]:points.append(point)
    if len(points)>1 and points[0]==points[-1]:points.pop()
    assert len(points)>=3
    return '(polygon '+match[1]+' '+match[2]+' '+' '.join(v for p in points for v in p)+')'
s=re.sub(r'\(polygon\s+(\S+)\s+([\d.]+)\s+([^()]*)\)',clean_polygon,s)
# Keep the 1.5mm motor/current returns fixed; permit signal shove/rip-up.
for match in list(re.finditer(r'\((?:wire|via)\(',s))[::-1]:
    finish=end(s,match.start());part=s[match.start():finish]
    net=re.search(r'\(net ([^\s()]+)\)',part)
    if net and net[1] not in power:
        part=part.replace('(type protect)','(type route)')
        s=s[:match.start()]+part+s[finish:]
top=json.loads((Path(__file__).parent/'backplane.json').read_text(encoding='utf8'))['board_mm'][1]/.0254
rects=[('ANTENNA',20.5,37,40.5,43.5)]+[(f'M3_{i}',x-3.25,y-3.25,x+3.25,y+3.25)
    for i,(x,y) in enumerate([(7,5),(93,5),(7,63),(93,63),(43,10.65),(96.5,10.65),(43,31.15),(96.5,31.15)])]
keep=''
for name,x1,y1,x2,y2 in rects:
    keep+=f'    (keepout {name} (rect signal {x1/.0254:.5f} {top-y2/.0254:.5f} {x2/.0254:.5f} {top-y1/.0254:.5f}))\n'
via_list=re.search(r'    \(via via0(?: [^\s()]+)*\s*\)',s)
assert via_list, 'Missing through-via definition'
idx=via_list.start();s=s[:idx]+keep+s[idx:]
assert s.count('(padstack via0')==1
assert len(re.findall(r'^    \(net ',s,re.M))==55
assert s.count('(keepout ')==9
# Large plated barrels carry motor/return current; signal vias stay compact.
via='(padstack viaPower '+''.join(f'(shape(circle {l} 70.86614))' for l in ['TopLayer','Inner1','Inner2','BottomLayer'])+')\n'
s=s.replace('(padstack via0',via+'    (padstack via0',1)
s=re.sub(r'\(via via0(?: [^\s()]+)*\s*\)',lambda m:m[0][:-1].rstrip()+' viaPower)',s,count=1)
# Native DSN retains old via padstacks after adding copper layers. Through pads
# must have a shape on every active layer before the router can drill them.
for match in list(re.finditer(r'\(padstack\s+\S+',s))[::-1]:
    stop=end(s,match.start());part=s[match.start():stop]
    if 'TopLayer' not in part or 'BottomLayer' not in part:continue
    first=part.index('(shape(');shape=part[first:end(part,first)]
    for layer in ['Inner1','Inner2']:
        if layer not in part:part=part[:-1]+shape.replace('TopLayer',layer)+')'
    s=s[:match.start()]+part+s[stop:]
for match in list(re.finditer(r'\(class\s+(\S+)\s',s))[::-1]:
    stop=end(s,match.start());part=s[match.start():stop]
    if match[1] in power:
        if match[1] in ('BAT_RAW','VBAT'):
            part=re.sub(r'\(width [\d.]+\)', '(width '+('78.74016' if match[1]=='BAT_RAW' else '118.11024')+')', part)
        part=part.replace('(use_via via0)','(use_via viaPower) (use_layer TopLayer BottomLayer)')
    s=s[:match.start()]+part+s[stop:]
# L2 is an uninterrupted GND reference, except antenna and mounting exclusions.
s=s.replace('(layer Inner1\n      (type signal)','(layer Inner1\n      (type power)')
ground=re.search(r'\(net GND\s',s)
assert ground
stop=end(s,ground.start())
if '--keep-ground' not in sys.argv[3:]:
    s=s[:ground.start()]+'(net GND (pins))'+s[stop:]
else:
    assert re.search(r'\(net GND\s*\(pins \S',s)
Path(sys.argv[2]).write_text(s)
print('55 native nets; 1.5mm power rules; antenna/M3 keepouts restored.')
