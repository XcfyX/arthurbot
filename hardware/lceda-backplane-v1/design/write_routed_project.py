"""Write native LINE/VIA records using the documented LCEDA 3.0 file workflow.

Input libraries, schematic, components, board association and silk come from the
real native project. This writes routing data, not an imported KiCad/AD design.
"""
from pathlib import Path
import hashlib
import json
import shutil
import sys
import time

source,target,data_path=map(Path,sys.argv[1:4])
assert source.is_dir() and not target.exists()
data=json.loads(data_path.read_text())
def compact(v):return json.dumps(v,ensure_ascii=False,separators=(',',':'))
def uid(kind,index):return hashlib.sha256(f'aether01-power2-route-v1:{kind}:{index}'.encode()).hexdigest()[:16]
docs={};current=None
for line in (source/'pcb/PCB1.epcb2').read_text(encoding='utf8').splitlines():
    hs,bs=line.split('||',1);h=json.loads(hs);bs=bs[:-1] if bs.endswith('|') else bs
    b=json.loads(bs) if bs else None
    if h['type']=='DOCHEAD':
        current=(b['docType'],b['uuid']);docs.setdefault(current,dict(head=b,rows={}))
        continue
    previous=docs[current]['rows'].get(h['id'])
    if previous is None or h.get('ticket',0)>=previous[0].get('ticket',0):docs[current]['rows'][h['id']]=(h,b)
pcb=docs['PCB','f6d540a688a2dc4a']['rows']
pcb={k:(h,b) for k,(h,b) in pcb.items() if b is not None and h['type'] not in ('LINE','VIA','POURED')
     and not(h['type']=='POLY' and b.get('layerId') in (1,2))}
for i,r in enumerate(data['lines']):
    key=uid('line',i)
    pcb[key]=(dict(type='LINE',id=key),dict(partitionId='',groupId=0,layerId=r['layer'],locked=r['locked'],zIndex=-1,
        netName=r['net'],startX=r['points'][0],startY=r['points'][1],endX=r['points'][2],endY=r['points'][3],width=r['width']))
for i,v in enumerate(data['vias']):
    key=uid('via',i)
    pcb[key]=(dict(type='VIA',id=key),dict(partitionId='',groupId=0,netName=v['net'],ruleName='',centerX=v['x'],centerY=v['y'],
        holeDiameter=v['hole'],viaDiameter=v['diameter'],viaType='NORMAL',topSolderExpansion=None,bottomSolderExpansion=None,
        locked=False,unusedInnerLayers=[],propagationDelay=0))
docs['PCB','f6d540a688a2dc4a']['rows']=pcb
# Nominal finished stack only; use the fabricator's standard 1.6mm 4-layer
# process (no controlled-impedance or custom dielectric purchase requirement).
pcb={k:(h,b) for k,(h,b) in pcb.items() if h['type']!='LAYER_PHYS'}
stack=[(3,0,1,None),(7,0,2,None),(5,.01,3,''),(1,.035,1000,None),
       (361,.2,1001,'FR4'),(15,.0175,1002,None),(362,1.075,1003,'FR4'),
       (16,.0175,1004,None),(363,.2,1005,'FR4'),(2,.035,9000,None),
       (6,.01,10000,''),(8,0,10001,None),(4,0,10002,None)]
for layer,thickness,z,material in stack:
    key=compact(['LAYER_PHYS',layer]);pcb[key]=(dict(type='LAYER_PHYS',id=key),dict(material=material,thickness=thickness/.0254,permittivity=4.5 if material=='FR4' else 0,lossTangent=0,isKeepIsland=True,zIndex=z))
    if layer in (362,363):
        key=compact(['LAYER',layer]);pcb[key]=(dict(type='LAYER',id=key),dict(name=f'Dielectric{layer-360}',type='OTHER',color='#000000',transparency=0,inactiveColor='#000000',inactiveTransparency=50,layerStatus=0,locked=False))
assert abs(sum(v[1] for v in stack)-1.6)<1e-9
docs['PCB','f6d540a688a2dc4a']['rows']=pcb
assert sum(h['type']=='COMPONENT' for h,b in pcb.values())==32
assert sum(h['type']=='LINE' for h,b in pcb.values())==len(data['lines'])
power={'VM_LEFT','VM_RIGHT','+5V_EXT','BAT_RAW','VBAT',*(w+'_OUT'+n for w in ['LF','LR','RF','RR'] for n in ['1','2'])}
assert all(r['width']*.0254>=1.499 for r in data['lines'] if r['net'] in power)
assert all(v['hole']*.0254>=.29999 and v['diameter']*.0254>=.6 for v in data['vias'])
refs={b['parentId']:b['value'] for h,b in pcb.values() if h['type']=='ATTR' and b.get('key')=='Designator'}
actual={}
for h,b in pcb.values():
    if h['type']=='PAD_NET' and b.get('padNet'):
        _,cid,pin,pid=json.loads(h['id']);actual.setdefault(b['padNet'],[]).append([refs[cid],pin])
expected=json.loads((Path(__file__).resolve().parent/'expected-netlist.json').read_text())
expected={n:[p for p in nodes if not p[0].startswith('#')] for n,nodes in expected.items()}
assert {n:sorted(p) for n,p in actual.items()}=={n:sorted(p) for n,p in expected.items()}
target.mkdir()
for directory in ('sch','panel'):shutil.copytree(source/directory,target/directory)
index_file=next(source.glob('*.eprj3'));index=json.loads(index_file.read_text(encoding='utf8'))
now=int(time.time()*1000)
index['profile']['pcbs']['f6d540a688a2dc4a'].update(title='PCB1',version=str(now),updateTime=now)
pcb['META'][1]['title']='PCB1'
(target/'MiBot9_Backplane_V1.eprj3').write_text(json.dumps(index,ensure_ascii=False,indent=2),encoding='utf8')
output=[]
for (kind,key),doc in docs.items():
    rows=[(h,b) for h,b in doc['rows'].values() if b is not None]
    head=dict(doc['head']);head.update(version=str(now),updateTime=now)
    output.append(compact(dict(type='DOCHEAD',ticket=50001+len(rows)))+'||'+compact(head)+'|')
    for i,(h,b) in enumerate(rows,50000):
        if kind=='PCB' and h['type']=='D3_ATTRIBUTE':b['boardColor']='green'
        output.append(compact(dict(type=h['type'],ticket=i,id=h['id']))+'||'+compact(b)+'|')
(target/'pcb').mkdir();(target/'pcb/PCB1.epcb2').write_text('\n'.join(output)+'\n',encoding='utf8',newline='\n')
print(json.dumps(dict(project=str(target),components=32,nets=len(actual),connected_pins=sum(map(len,actual.values())),
                     lines=len(data['lines']),vias=len(data['vias']),power_min_mm=min(r['width']*.0254 for r in data['lines'] if r['net'] in power))))
