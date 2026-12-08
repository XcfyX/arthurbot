"""Author LCEDA native library/page records from verified dimensions and net table.

No KiCad/Altium importer is used. Run only on the unconnected native skeleton;
subsequent wiring and schematic-to-PCB transfer use LCEDA's public API.
"""
import csv
import hashlib
import json
from pathlib import Path
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
SPEC = json.loads((ROOT/'design/backplane.json').read_text(encoding='utf8'))
PROJECT = Path(sys.argv[1])
PAGE = PROJECT / 'sch/Schematic1/P1.esch2'
compact = lambda o: json.dumps(o, ensure_ascii=False, separators=(',', ':'))
uid = lambda s: hashlib.sha256(('aether01-central-v1:' + s).encode()).hexdigest()[:16]
mil = lambda mm: round(mm / .0254, 5)

def read_rows(text):
    for line in text.splitlines():
        if not line.strip(): continue
        a, b = line.split('||', 1)
        if b.endswith('|'): b=b[:-1]
        yield json.loads(a), json.loads(b) if b else None

sections = {}
for h, b in read_rows(PAGE.read_text(encoding='utf8')):
    if h['type'] == 'DOCHEAD': section = (b['docType'], b['uuid']); sections.setdefault(section, [])
    sections[section].append((h, b))
fp_template=next(rows for (kind,key),rows in sections.items() if kind=='FOOTPRINT')
fp_shell = [(h,b) for h,b in fp_template if h['type'] not in ('DOCHEAD','META','PAD','POLY','ATTR')]
page_shell = [(h,b) for h,b in sections['SCH_PAGE','d05bd866b255cff1'] if h['type'] in ('META','CANVAS','NG_SETTING')]

class Doc:
    def __init__(self, kind, key, meta):
        self.rows=[]; self.ticket=0; self.key=key
        self.add('DOCHEAD',dict(docType=kind,uuid=key,version=str(int(time.time()*1000)),editVersion='4.1.78',user={}),None)
        self.add('META',meta,'META')
    def add(self, kind, body, key=None):
        self.ticket+=1
        key = key or uid(self.key+str(self.ticket))
        h=dict(type=kind,ticket=self.ticket)
        if kind != 'DOCHEAD': h['id']=key
        self.rows.append((h,body)); return key
    def text(self):return ''.join(compact(h)+'||'+compact(b)+'|\n' for h,b in self.rows)

def attr(doc, parent, key, value, x=None,y=None,show=False,part=None):
    b=dict(parentId=parent,key=key,value=value,keyVisible=False,valueVisible=show,x=x,y=y,
           rotation=0,color=None,fillColor=None,fontFamily=None,fontSize=7,strikeout=None,
           underline=None,italic=None,fontWeight=None,align='LEFT_MIDDLE',locked=False,zIndex=2,
           yAxisDirection='up')
    if part is not None:b['partId']=part
    return doc.add('ATTR',b)

def pad(doc,n,x,y,w,h,drill=None,square=False,plated=True):
    return doc.add('PAD',dict(partitionId='',groupId=0,layerId=12 if drill else 1,locked=False,zIndex=-1,
        netName='',num=str(n),centerX=mil(x),centerY=mil(y),padAngle=0,
        hole=dict(holeType='ROUND',width=mil(drill),height=mil(drill)) if drill else None,
        defaultPad=dict(padType='RECT' if square else 'ELLIPSE',width=mil(w),height=mil(h),**({'radius':0} if square else {})),
        specialPad=[],padOffsetX=0,padOffsetY=0,relativeAngle=0,plated=plated,padType='NORMAL',
        topSolderExpansion=None,bottomSolderExpansion=None,topPasteExpansion=None,bottomPasteExpansion=None,
        connectMode=None,spokeSpace=None,spokeWidth=None,spokeAngle=None,padLen=0,propagationDelay=0,attrsMap={}))

def rect(doc,x1,y1,x2,y2,layer=3):
    doc.add('POLY',dict(partitionId='',groupId=0,layerId=layer,locked=False,zIndex=-1,netName='',width=mil(.15),
        path=[mil(x1),mil(y1),'L',mil(x2),mil(y1),mil(x2),mil(y2),mil(x1),mil(y2),mil(x1),mil(y1)],polyType='NORMAL'))

left=['3V3','3V3','EN','GPIO4','GPIO5','GPIO6','GPIO7','GPIO15','GPIO16','GPIO17','GPIO18','GPIO8','GPIO3','GPIO46','GPIO9','GPIO10','GPIO11','GPIO12','GPIO13','GPIO14','5VIN','GND']
right=['GND','TX0','RX0','GPIO1','GPIO2','GPIO42','GPIO41','GPIO40','GPIO39','GPIO38','GPIO37','GPIO36','GPIO35','GPIO0','GPIO45','GPIO48','GPIO47','GPIO21','GPIO20','GPIO19','GND','GND']
driver=['AOUT2','AOUT1','BIN1','BIN2','VCC','VM','GND','GND','VM','VCC','AIN2','AIN1','BOUT1','BOUT2']

def footprint(name):
    d=Doc('FOOTPRINT',uid('fp:'+name),dict(title=name,description='MiBot native footprint; verified dimension constraints',tags=[],source=''))
    for h,b in fp_shell:d.add(h['type'],b,h.get('id'))
    if name=='ESP32_S3_44PIN_P25.40':
        for side,x in [('L',0),('R',25.4)]:
            for i in range(22):pad(d,side+str(i+1),x,-i*2.54,1.8,1.8,1,i==0)
        rect(d,-1.27,1.91,26.67,-55.25,9);rect(d,3.81,8.15,21.59,1.91,9)
        for x in (0,25.4):rect(d,x-1.27,1.27,x+1.27,-54.61)
    elif name=='PJ002AH_5A_24V_Slotted':
        # Manufacturer top view: pin1 center, pin2 sleeve, pin3 switched sleeve.
        for n,x,y,w,h in [('1',0,0,1,3.5),('2',-6,0,1,3),('3',-3,-4.7,3,1)]:
            pad(d,n,x,y,w+1,h+1,1,n=='1')
            d.rows[-1][1]['hole']=dict(holeType='SLOT',width=mil(max(w,h)),height=mil(min(w,h)))
            d.rows[-1][1]['relativeAngle']=90 if h>w else 0
        rect(d,-13.7,3.5,.7,-5.5,9)
        # Silk opens toward the left edge, clear of the three plated slots.
        for x1,y1,x2,y2 in [(-13.7,3.5,-2,3.5),(-13.7,-5.5,-5,-5.5),(-13.7,3.5,-13.7,-5.5)]:
            rect(d,x1,y1,x2,y2)
    elif name.startswith('MD_AT8236'):
        for side,x in enumerate((0,20.2)):
            for i in range(7):pad(d,str(i+1+side*7),x,-i*2.54,1.8,1.8,1,i==0)
        rect(d,-1.4,1.63,21.6,-16.87,9)
        for x in (0,20.2):rect(d,x-1.27,1.27,x+1.27,-16.51)
    elif name=='ZH_1x06_REVERSIBLE_P1.50mm':
        for i in range(6):pad(d,str(i+1),i*1.5,0,1.1,1.1,.7,i==0)
        # Single inline row accepts the housing rotated 180 degrees; reserve both bodies.
        rect(d,-1.5,2.2,9,-2.2);rect(d,-2,2.7,9.5,-2.7,9)
    elif name=='GY521_1x08_Down_P2.54':
        for i in range(8):pad(d,str(i+1),i*2.54,0,1.8,1.8,1,i==0)
        rect(d,-1.27,1.27,19.05,-1.27)
        rect(d,-1.31,14.35,19.09,-1.25,9)
    elif name=='INA226_R002_27x20_1x05_P2.54':
        for i in range(5):pad(d,str(i+1),i*2.54,0,1.8,1.8,1,i==0)
        rect(d,-1.27,1.27,11.43,-1.27)
        rect(d,-5.08,1.5,14.92,-25.5,9)
    elif name=='POWER_MODULE_59.5x25.8_M3_53.5x20.5':
        for i,(x,y) in enumerate([(0,0),(53.5,0),(0,-20.5),(53.5,-20.5)]):pad(d,str(i+1),x,y,3.5,3.5,3.5,plated=False)
        rect(d,-3,2.65,56.5,-23.15,9)
        for x,y in [(0,0),(53.5,0),(0,-20.5),(53.5,-20.5)]:rect(d,x-3.25,y+3.25,x+3.25,y-3.25,9)
    elif name=='R_Array_SIP9_P2.54':
        for i in range(9):pad(d,str(i+1),i*2.54,0,1.6,1.6,.8,i==0)
        rect(d,-1.245,1.245,21.565,-1.245)
    elif name.startswith('JST_'):
        n=2 if '_VH_' in name else int(name.split('_1x')[1][:2]);pitch=3.96 if '_VH_' in name else 2.5
        w,h,drill=(2.7,3.2,1.7) if pitch==3.96 else (1.7,2,1)
        for i in range(n):pad(d,str(i+1),i*pitch,0,w,h,drill,i==0)
        bounds=(-2.06,2.11,(n-1)*pitch+2.06,-4.91) if pitch==3.96 else (-2.45,2.35,(n-1)*pitch+2.45,-3.4)
        rect(d,*bounds);rect(d,*bounds,9)
    elif name.startswith('PinHeader'):
        n=int(name.split('_1x')[1][:2])
        for i in range(n):pad(d,str(i+1),i*2.54,0,1.8,1.8,1,i==0)
        rect(d,-1.27,1.27,(n-1)*2.54+1.27,-1.27)
    elif name.startswith(('R_','C_')):
        for n,x in [('1',-.9125),('2',.9125)]:pad(d,n,x,0,1.025,1.4,square=True)
        # Short silk end marks avoid pads.
        rect(d,-.4,.85,.4,.85);rect(d,-.4,-.85,.4,-.85)
    elif name.startswith('TSSOP'):
        for i in range(12):
            pad(d,str(i+1),-2.8625,3.575-i*.65,1.475,.4,square=True)
            pad(d,str(i+13),2.8625,-3.575+i*.65,1.475,.4,square=True)
        rect(d,-2.2,3.9,2.2,-3.9,9);rect(d,-1.8,4.1,1.8,-4.1)
    elif name.startswith('SolderJumper'):
        pad(d,'1',-.65,0,1,1.5,square=True);pad(d,'2',.65,0,1,1.5,square=True)
    elif name.startswith('MountingHole'):
        pad(d,'',0,0,3.5,3.5,3.5,plated=False)
        rect(d,-3.5,3.5,3.5,-3.5,9)
    else:raise ValueError(name)
    for h,b in d.rows:
        if h['type']!='PAD':continue
        if (name=='PJ002AH_5A_24V_Slotted' and b['num']=='2') or (name.startswith('MD_AT8236') and b['num'] in ('7','8')) or (name.startswith('JST_VH_') and b['num']=='2') or (name.startswith('JST_XH_B7') and b['num'] in ('3','4','5')):b['connectMode']='DIRECT'
    return d

def symbol(name,names):
    d=Doc('SYMBOL',uid('sym:'+name),dict(title=name,description='MiBot native symbol',tags=[],docType=2,source=''))
    part=name+'.1';d.add('PART',dict(title=part),part)
    # 2-pin passives use horizontal pins; larger parts use two readable columns.
    rows=(len(names)+1)//2; half=rows if len(names)>6 else len(names)
    height=max(30,(half-1)*10+20);width=140 if len(names)>6 else 90
    for i,(n,label) in enumerate(names):
        side=i//half;idx=i%half;x=(-1 if side==0 else 1)*(width+20);y=(half-1)*10-idx*20
        pin=d.add('PIN',dict(partId=part,groupId='',locked=False,zIndex=i+1,display=True,x=x,y=y,length=20,
            rotation=0 if side==0 else 180,color=None,pinShape='NONE',yAxisDirection='up'))
        attr(d,pin,'Pin Number',n,x+(12 if side==0 else -12),y+3,True,part)
        attr(d,pin,'Pin Name',label,x+(25 if side==0 else -25),y,True,part)
        attr(d,pin,'Pin Type','Passive',x,y,False,part)
    d.add('RECT',dict(partId=part,groupId='',locked=False,zIndex=0,dotX1=-width,dotY1=height,dotX2=width,dotY2=-height,
        radiusX=0,radiusY=0,rotation=0,strokeColor=None,strokeStyle=None,fillColor='none',strokeWidth=1,fillStyle=None,yAxisDirection='up'))
    return d,part

netmap=json.loads((ROOT/'design/expected-netlist.json').read_text(encoding='utf8'))
pin_nets={(ref,p):net for net,nodes in netmap.items() for ref,p in nodes}
bom=SPEC['parts']
positions={c['ref']:c['position_mm'] for c in bom}
fplib={};symlib={};devlib=[];components=[]
page=Doc('SCH_PAGE','d05bd866b255cff1',next(b for h,b in page_shell if h['type']=='META'))
for h,b in page_shell:
    if h['type']!='META':page.add(h['type'],b,h.get('id'))
for k,row in enumerate(bom):
    ref=row['ref'];fpname=row['footprint']
    names=list(row['pin_names'].items())
    name='ESP32_S3_44PIN' if ref=='U1' else 'AT8236_SOCKET' if ref in ('U3','U4') else 'GY521_MODULE' if ref=='U5' else 'RN8_BUSSED' if ref=='RN1' else 'CONN_'+ref
    if ref in ('J9','J16','J17','J25','J26'):name+='_POWER2'
    if fpname not in fplib:fplib[fpname]=footprint(fpname)
    if name not in symlib:symlib[name]=symbol(name,names)
    sym,part=symlib[name];fp=fplib[fpname];device=Doc('DEVICE',uid('dev:'+ref+(':POWER2' if ref in ('J9','J16','J17','J25','J26') else '')),dict(title=row['value'],source='',tags=[],images=[],attributes={
        'Symbol':sym.key,'Footprint':fp.key,'Designator':ref,'Value':row['value'],'Name':'={Value}',
        'Add into BOM':'no' if ref.startswith('H') else 'yes','Convert to PCB':'yes',
        'SymbolName':compact(dict(uuid=sym.key,name=name,source='')),'FootprintName':compact(dict(uuid=fp.key,name=fpname,source=''))}))
    devlib.append(device)
    # Compact columns retain adequate room for pin labels and actual wire stubs.
    col=k%4;line=k//4;x=430+col*1050;y=1100-line*620
    cid=page.add('COMPONENT',dict(partId=part,x=x,y=y,rotation=0,isMirror=False,
        attrs=dict(Footprints='[]',Devices='[]',DeviceName=None,FootprintName=None,pinClass={},differentialPairClass={},Symbols='[]'),
        zIndex=k+1,yAxisDirection='up'),uid('component:'+ref))
    for key,value in device.rows[1][1]['attributes'].items():
        attr(page,cid,key,value,x-140 if key in ('Designator','Value') else None,
             y+max(30,((len(names)+1)//2-1)*10+20)+(30 if key=='Designator' else 15) if key in ('Designator','Value') else None,key in ('Designator','Value'))
    attr(page,cid,'Device',device.key)
    nets={n:pin_nets.get((ref,n)) for n,label in names}
    components.append(dict(ref=ref,id=cid,nets=nets,pin_names=dict(names),footprint=fpname,position_mm=positions[ref],rotation=row['rotation'],
        value=row['value'],dnp=False,pad_count=sum(h['type']=='PAD' for h,b in fp.rows)))

docs=[*fplib.values(),*(s for s,p in symlib.values()),*devlib,page]
source=''.join(d.text() for d in docs)
# Self-check exact associations and unique records before touching the engineering file.
for d in docs:
    ids=[h['id'] for h,b in d.rows if 'id' in h];assert len(ids)==len(set(ids)),d.key
assert len(components)==32,len(components)
assert sum(c['pad_count'] for c in components)==217
assert all(ref in {c['ref'] for c in components} for ref,p in pin_nets)
assert {tuple(n) for nodes in netmap.values() for n in nodes if not n[0].startswith('#')}==set(pin_nets)
(ROOT/'design/native-components.json').write_text(json.dumps(components,ensure_ascii=False,indent=2),encoding='utf8')
PAGE.write_text(source,encoding='utf8',newline='\n')
print(json.dumps(dict(components=len(components),symbols=len(symlib),footprints=len(fplib),bytes=len(source.encode()),connected_pins=len(pin_nets))))
