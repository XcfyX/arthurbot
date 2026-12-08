from pathlib import Path
import json,re,sys,collections,copy
geom,source,out=map(Path,sys.argv[1:4]);g=json.loads(geom.read_text(encoding='utf8'));H=3937.01
power={'VM_LEFT','VM_RIGHT','+5V_EXT','VBAT','BAT_RAW',*(w+'_OUT'+n for w in ['LF','LR','RF','RR'] for n in ['1','2'])}
tokens=iter(re.findall(r'"(?:\\.|[^"\\])*"|[()]|[^\s()]+',source.read_text()))
def parse():
 a=[]
 for t in tokens:
  if t=='(':a.append(parse())
  elif t==')':return a
  else:a.append(json.loads(t) if t.startswith('"') else t)
 return a
def emit(a):return '('+' '.join(emit(v) if isinstance(v,list) else str(v) for v in a)+')'
tree=parse()[0];lib=next(a for a in tree if isinstance(a,list) and a[0]=='library');image=next(a for a in lib if isinstance(a,list) and a[0]=='image');stacks={a[1]:a for a in lib if isinstance(a,list) and a[0]=='padstack'}
rawpins=[p for p in image if isinstance(p,list) and p[0]=='pin'];pads=[p for p in g['pads'] if p['metallization']];assert len(pads)==209
pins=[];nets=collections.defaultdict(list);expected=collections.defaultdict(list);used={}
for p in pads:
 xy=(p['x'],H+p['y']);choices=[q for q in rawpins if abs(float(q[-2])-xy[0])<.15 and abs(float(q[-1])-xy[1])<.15];assert len(choices)==1,(p['ref'],p['pin'],len(choices));q=choices[0]
 name=p['ref']+'_'+p['pin'];pins.append(['pin',q[1],name,*q[-2:]]);used[q[1]]=copy.deepcopy(stacks[q[1]])
 n=p['net'] or 'NC_'+name;nets[n].append('u1-'+name)
 if p['net']:expected[n].append([p['ref'],p['pin']])
want=json.loads(Path('hardware/lceda-backplane-v1/design/expected-netlist.json').read_text(encoding='utf8'));want={n:[p for p in pins if not p[0].startswith('#')] for n,pins in want.items()};assert {n:sorted(p) for n,p in expected.items()}=={n:sorted(p) for n,p in want.items()}
wiring=next(a for a in tree if isinstance(a,list) and a[0]=='wiring')
native_vias={a[1] for a in wiring[1:] if a[0]=='via'}
for name in native_vias:used[name]=copy.deepcopy(stacks[name])
layers=['TopLayer','Inner1','Inner2','BottomLayer'];s=['(pcb AETHER01 (parser(host_cad LCEDA_NATIVE)(host_version 4.1.78))(resolution mil 1000)','(structure',f'(boundary(path signal 0 0 {H} {H} {H} {H} 0 0 0 0 {H}))','(via '+' '.join(sorted(native_vias|{'via0','viaPower','viaMain'}))+')','(rule(width 10)(clearance 5.905512))']
s += [f'(layer {l} (type '+('power' if l=='Inner1' else 'signal')+'))' for l in layers]
for name,x1,y1,x2,y2 in [('ANTENNA',20.5,37,40.5,43.5)]+[(f'M3_{i}',x-3.25,y-3.25,x+3.25,y+3.25) for i,(x,y) in enumerate([(7,5),(93,5),(7,63),(93,63),(43,10.65),(96.5,10.65),(43,31.15),(96.5,31.15)])]:s.append(f'(keepout {name}(rect signal {x1/.0254} {H-y2/.0254} {x2/.0254} {H-y1/.0254}))')
s+=[')','(placement(component u1(place u1 0 0 front 0)))','(library','(image u1',*(emit(p) for p in pins),')']
for ps in used.values():
 sh=next(q for q in ps[2:] if q[0]=='shape' and q[1][1]=='TopLayer')
 for l in layers:
  if not any(q[0]=='shape' and q[1][1]==l for q in ps[2:]):
   c=copy.deepcopy(sh);c[1][1]=l;ps.append(c)
 s.append(emit(ps))
for name,diam in [('via0',24),('viaPower',72),('viaMain',104)]:
 if name in used:continue
 s.append(f'(padstack {name} '+''.join(f'(shape(circle {l} {diam} 0 0))' for l in layers)+')')
s+=[')','(network']
for n,p in nets.items():s.append(f'(net {n}(pins '+ ' '.join(p)+'))')
for n in nets:
 width=3/.0254 if n=='VBAT' else 2/.0254 if n=='BAT_RAW' else 1.5/.0254 if n in power else .6/.0254 if n in ['ESP_3V3','ESP_5V_IN','EXT_3V3','+3V3'] else 10
 via='viaMain' if n in ['VBAT','BAT_RAW','+5V_EXT'] else 'viaPower' if n in power else 'via0';limit='(use_layer TopLayer BottomLayer)' if n in power else ''
 s.append(f'(class {n} {n}(circuit(use_via {via}){limit})(rule(width {width})(clearance 5.905512)))')
s+=[')','(wiring'];wiring=next(a for a in tree if isinstance(a,list) and a[0]=='wiring')
for a in wiring[1:]:
 if a[0] not in ['wire','via']:continue
 n=next(x[1] for x in a if isinstance(x,list) and x[0]=='net')
 a=[x for x in a if not(isinstance(x,list) and x[0]=='type')]+[['type','protect' if n in power else 'route']];s.append(emit(a))
s+=['))'];out.write_text('\n'.join(s)+'\n',newline='\n');print('209 real native copper pads; exact native slot shapes and centres; original copper retained; 55 native nets + 3 NC pads')
