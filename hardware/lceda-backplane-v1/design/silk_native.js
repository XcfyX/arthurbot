// Use editor pad positions and native bottom-layer mirroring.
const m=v=>v/.0254;
const text=async(layer,x,y,s,size=.9,rot=0)=>eda.pcb_PrimitiveString.create(layer,m(x),m(-y),s,'default',m(size),m(.12),5,rot,false,0,false,true);
const line=async(layer,x1,y1,x2,y2,w=.15)=>eda.pcb_PrimitivePolyline.create('',layer,eda.pcb_MathPolygon.createPolygon([m(x1),m(-y1),'L',m(x2),m(-y2)]),m(w),true);
const rect=async(layer,x1,y1,x2,y2)=>{await line(layer,x1,y1,x2,y1);await line(layer,x2,y1,x2,y2);await line(layer,x2,y2,x1,y2);await line(layer,x1,y2,x1,y1);};
const cs=await eda.pcb_PrimitiveComponent.getAll();
const spec=new Map(__CLI__.args.components.map(c=>[c.ref,c]));
const refs={U1:[30.5,69],U3:[62,75],U4:[86,75],U5:[64,48],U6:[70,21],J7:[25,9],RN1:[61,64.2],J1:[53.75,6.6],J2:[56.75,92.5],J18:[80.75,6.6],J19:[81.75,92.5],J16:[4.5,57.2],J17:[94,84.8],J9:[98,43],JP1:[6.2,92.8],JP2:[7.8,84],J20:[12.7,42.8],J21:[48.26,42.8],J22:[6.5,67.5],J23:[56.5,86.5],J11:[82.75,50],J15:[82.75,59],J24:[68,89.5],J25:[16.5,31],J26:[24.5,31],J28:[5,26],J29:[9.5,12],J30:[4.8,38.5],H1:[7,9.3],H2:[93,1],H3:[7,58.5],H4:[93,58.5]};
for(const a of await eda.pcb_PrimitiveAttribute.getAll()){
 if(a.getState_Key()==='Value')await eda.pcb_PrimitiveAttribute.modify(a.getState_PrimitiveId(),{valueVisible:false});
 if(a.getState_Key()!=='Designator')continue;
 const p=refs[a.getState_Value()];if(!p)continue;
 await eda.pcb_PrimitiveAttribute.modify(a.getState_PrimitiveId(),{x:m(p[0]),y:m(-p[1]),fontSize:m(.8),lineWidth:m(.12),alignMode:5,rotation:['J25','J26'].includes(a.getState_Value())?90:0,valueVisible:true,keyVisible:false});
}
await text(3,65.5,35.2,'AETHER-01',2);await text(3,64,37.4,'MiBot9 CENTRAL V1 / 4L',.75);
// Chamfered corners, bright eyes and a little smile stay clear of solder pads.
const face=[[79.6,60.3],[84.4,60.3],[85,60.9],[85,64],[84.4,64.6],[79.6,64.6],[79,64],[79,60.9],[79.6,60.3]];
for(let i=1;i<face.length;i++)await line(3,...face[i-1],...face[i],.18);
await line(3,82,60.3,82,59.7);await line(3,81.5,59.7,82.5,59.7);
for(const x of [80.5,83.5])await line(3,x,61.5,x,62.2,.4);
await line(3,80.8,63,81.4,63.5);await line(3,81.4,63.5,82.6,63.5);await line(3,82.6,63.5,83.2,63);
await line(3,79,62,78.2,61.6);await line(3,85,62,85.8,61.6);
await rect(3,12,6,39,26);await text(3,26,15,'INA226 R002',1.1);await text(3,26,18,'FACE DOWN / RAISED',.75);await text(3,26,21,'< SHUNT / PREWIRE',.7);
await rect(3,40,8,99.5,33.8);await text(3,70,18,'LU XIAO BAN DC-DC',1.1);await text(3,70,22,'4x M3 / 15mm STANDOFF',.85);await text(3,89,26,'DC INPUT >',.85);await text(3,70,29,'VIN IS BATTERY / NOT 5V',.7);
await rect(3,55.75,38.69,71.35,59.09);await text(3,64,50.3,'GY-521',1);await text(3,64,53,'PINS DOWN',.7);await text(3,64,56,'IMU X > Y ^ Z UP',.65);
await text(3,31,40,'ANTENNA - NO METAL',.85);await text(3,29.5,97,'USB EDGE v',1);
for(const [x,y,s] of [[53.75,1.2,'LF'],[56.75,99,'LR'],[80.75,1.2,'RF'],[81.75,99,'RR'],[5.5,59.5,'FUSE-L 2A'],[95,86.5,'FUSE-R 2A'],[86.5,41.5,'3V3x2 Gx3 5Vx2'],[83,43,'I2C 3V3'],[83,52,'UART 3V3'],[68,92,'GPIO / SERVO MON'],[8,88.5,'3V3 SEL'],[6,99,'JP1 OFF: USB'],[19,36.1,'YAW'],[27,36.1,'PITCH']])await text(3,x,y,s,.7);
for(const x of [19,27])for(const [y,t] of [[28.5,'G'],[31.04,'5V'],[33.58,'S']])await text(3,x+2.3,y,t,.65);await text(3,7,28,'BAT IN + CENTER',.65);await text(3,5.5,22,'INA SERIES',.65);await text(3,5,47.5,'TO DC-DC',.65);
await text(4,70,13,'M: MOTOR/ENC  I: I2C  U: UART',.75);await text(4,70,14.65,'P: SERVO PWM / REUSE IF UNPLUGGED',.7);await text(4,70,16.3,'S: SPECIAL  R: MEMORY  L: LED',.75);
const left=['E3V','E3V','EN S','4 M','5 M','6 M','7 M','15 M','16 M','17 M','18 M','8 I','3 S','46 S','9 I','10 M','11 M','12 U','13 U','14 P','5VI','GND'];
const right=['GND','TX0 S','RX0 S','1 M','2 M','42 M','41 M','40 M','39 M','38 I','37 R','36 R','35 R','0 S','45 S','48 L','47 I','21 P','20 S','19 S','GND','GND'];
for(const [ref,labels,x] of [['J20',left,15.24],['J21',right,45.72]]){
 const c=cs.find(c=>c.getState_Designator()===ref);
 for(const p of await eda.pcb_PrimitiveComponent.getAllPinsByPrimitiveId(c.getState_PrimitiveId())){
  const i=Number(p.getState_PadNumber());
  await text(3,x,-p.getState_Y()*.0254,labels[i-1],.63);
  await text(4,ref==='J20'?24:37,-p.getState_Y()*.0254,(ref==='J20'?'L':'R')+i+' '+labels[i-1],1);
 }
}
for(const c of cs){
 const ref=c.getState_Designator();if((!/^J\d+$/.test(ref)&&ref!=='U5')||['J20','J21'].includes(ref))continue;
 const row=spec.get(ref);
 for(const p of await eda.pcb_PrimitiveComponent.getAllPinsByPrimitiveId(c.getState_PrimitiveId())){
  const n=p.getState_PadNumber(),x=p.getState_X()*.0254,y=-p.getState_Y()*.0254;
  let label=row.pin_names[n]||n;
  if(['J16','J17'].includes(ref))label=n==='1'?'FUSED+':'VBAT+';
  if(ref==='J29')label=n==='1'?'IN+':'OUT+';
  if(ref==='J28')label=n==='1'?'BAT+':n==='2'?'GND':'NC';
  if(ref==='J30')label=n==='1'?'VBAT':'GND';
  if(ref==='J9')label=Number(n)<=2?'5V':Number(n)<=5?'GND':'3V3';
  if(['J1','J2','J18','J19'].includes(ref))label=['R2','K3V','YB','GA','BG','W1'][Number(n)-1];
  label=label.replace('MCU ','').replace(' EXT','');
  await text(4,['J25','J26'].includes(ref)?x-3:ref==='J17'?x-3.2:x+(row.rotation===90||row.rotation===270?3.2:0),ref==='J28'&&n!=='3'?28.5:y+(row.rotation===90||row.rotation===270?0:2.3),label,.7);
 }
}
await text(4,27,25.5,'MOTOR SOCKET: MATCH CABLE COLORS',.85);await text(4,27,27.3,'ROTATE LOOSE SOCKET BEFORE SOLDERING',.75);
await text(4,70,17.95,'3S <=12.6V / 4A MAIN / 2A DRIVER',.85);await text(4,70,19.6,'ZH CONTACT <=1A / MOTOR',.85);
await text(4,70,21.25,'INA SHUNT: EXTERNAL SERIES WIRING',.75);await text(4,70,22.9,'NEVER SEND 10A THROUGH PIN HEADER',.75);
await text(4,70,24.55,'JP2: ONE 3V3 SOURCE ONLY',.8);await text(4,70,26.2,'JP1 OFF BEFORE POWERED USB',.8);
await text(4,70,27.85,'SERVO: 3.3V SIGNAL / 5V POWER',.75);await text(4,70,29.5,'BAT -> INA SHUNT -> VBAT -> ALL LOADS',.7);
await eda.pcb_Document.save();return {components:cs.length,strings:(await eda.pcb_PrimitiveString.getAll()).length};
