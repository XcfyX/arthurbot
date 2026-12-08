"""Decode routing-only SPECCTRA output for LCEDA public LINE/VIA creation."""
import json
import math
from pathlib import Path
import re
import sys

board_height=json.loads((Path(__file__).parent/'backplane.json').read_text(encoding='utf8'))['board_mm'][1]

tokens=iter(re.findall(r'"(?:\\.|[^"\\])*"|[()]|[^\s()]+',Path(sys.argv[1]).read_text().replace('(string_quote ")', '')))
def parse():
    items=[]
    for t in tokens:
        if t=='(':items.append(parse())
        elif t==')':return items
        else:items.append(json.loads(t) if t.startswith('"') else t)
    return items
tree=parse()[0]
is_dsn = tree[0] == 'pcb'
container = tree if is_dsn else next(n for n in tree if isinstance(n,list) and n[0]=='routes')
resolution=next(n for n in container if isinstance(n,list) and n[0]=='resolution')
assert resolution[1:]==['mil','1000'],resolution
scale = 1 if is_dsn else 1000
network=next(n for n in container if isinstance(n,list) and n[0]==('wiring' if is_dsn else 'network_out'))
lines=[];vias=[]
power={'VM_LEFT','VM_RIGHT','+5V_EXT','BAT_RAW','VBAT',*(w+'_OUT'+n for w in ['LF','LR','RF','RR'] for n in ['1','2'])}
objects = [(next(n[1] for n in obj if isinstance(n,list) and n[0]=='net'),obj) for obj in network[1:]] if is_dsn else [(item[1],obj) for item in network[1:] for obj in item[2:]]
for net,obj in objects:
    if obj[0]=='wire':
        path=next(p for p in obj if isinstance(p,list) and p[0]=='path')
        layer={'TopLayer':1,'Inner1':15,'Inner2':16,'BottomLayer':2}[path[1]]
        width=float(path[2])/scale
        coords=[float(v)/scale for v in path[3:]]
        assert len(coords)>=4 and len(coords)%2==0
        coords=[v-board_height/.0254 if i%2 else v for i,v in enumerate(coords)]
        for i in range(2,len(coords),2):
            points=coords[i-2:i+2]
            length=math.hypot(points[2]-points[0],points[3]-points[1])*.0254
            if length<1e-8:continue
            lines.append(dict(net=net,layer=layer,width=width,points=points,locked=net in power))
    elif obj[0]=='via':
        size = {'via0':(.3/.0254,24),'viaPower':(32,72),'viaMain':(48,104)}
        assert obj[1] in size,obj
        hole,diameter=size[obj[1]]
        vias.append(dict(net=net,x=float(obj[2])/scale,y=float(obj[3])/scale-board_height/.0254,hole=hole,diameter=diameter))
    else:raise ValueError(obj[0])
for p in json.loads(Path(sys.argv[3]).read_text()):
    coords=[v for v in p['path'] if isinstance(v,(int,float))]
    for i in range(2,len(coords),2):
        points=coords[i-2:i+2]
        if points[:2]!=points[2:]:lines.append(dict(net=p['netName'],layer=p['layerId'],width=p['width'],points=points,locked=True))
assert all(l['width']>=(1.999 if l['net']=='BAT_RAW' else 2.699)/.0254 for l in lines if l['net'] in ('BAT_RAW','VBAT'))
assert lines and all(l['width']>0 for l in lines)
assert power <= {l['net'] for l in lines}
assert all(l['width']>=1.499/.0254 for l in lines if l['net'] in power)
assert all(l['layer'] in (1,2) or (l['layer']==15 and l['net'] in ('LF_OUT1','VM_LEFT')) for l in lines if l['net'] in power)
assert all(l['width']*.0254>=2.999 for l in lines if l['layer']==15 and l['net']=='VM_LEFT')
assert not any(l['layer']==15 and l['net'] not in ('LF_OUT1','VM_LEFT','EXT_3V3') for l in lines)
assert all(v['hole']*.0254>=.799 for v in vias if v['net'] in power)
out=dict(origin='LCEDA native schematic -> native PCB -> DSN routing; wide power and large power barrels retained',lines=lines,vias=vias)
Path(sys.argv[2]).write_text(json.dumps(out,indent=2))
print(json.dumps(dict(lines=len(lines),vias=len(vias),native_power_segments=sum(l['locked'] for l in lines))))
