// Run after native symbol placement. Coordinates always come from editor pins.
const args=__CLI__.args;
const report=[];
for(const c of args.components){
  const component=await eda.sch_PrimitiveComponent.get(c.id);
  const pins=await eda.sch_PrimitiveComponent.getAllPinsByPrimitiveId(c.id);
  if(pins.length!==Object.keys(c.nets).length)throw new Error(c.ref+': native pin count mismatch');
  let connected=0;
  for(const p of pins){
    if(!(p.pinNumber in c.nets))throw new Error(c.ref+': unexpected native pin '+p.pinNumber);
    const net=c.nets[p.pinNumber];
    if(net===null){p.noConnected=true;await p.done();continue;}
    const direction=p.x<component.getState_X()?-1:1;
    const wire=await eda.sch_PrimitiveWire.create([p.x,p.y,p.x+direction*210,p.y],net);
    if(!wire)throw new Error(c.ref+'.'+p.pinNumber+': wire creation failed');
    connected++;
  }
  report.push({ref:c.ref,pins:pins.length,connected});
}
for(const [i,s] of ['POWER: J28+ -> J29.1 -> INA IN+ -> R002 -> INA IN- -> J29.2 (VBAT)','J16/J17: 2A fuse loops (both pins positive). J30: VBAT/GND to DC-DC INPUT.','J9: 1,2=5V; 3,4,5=GND; 6,7=3V3. Seven independent wires; NO VIN feedback.'].entries())await eda.sch_PrimitiveText.create(1900,-3550-i*40,s,0,null,'Arial',14,false,false,false,5);
await eda.sch_Document.save();
return report;
