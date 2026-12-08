const desired=__CLI__.args.components;
const report=[];
for(const component of await eda.pcb_PrimitiveComponent.getAll()){
  const ref=component.getState_Designator();
  const c=desired.find(c=>c.ref===ref);
  if(!c)continue;
  const [x,y]=c.position_mm;
  await eda.pcb_PrimitiveComponent.modify(component.getState_PrimitiveId(),{x:x/.0254,y:-y/.0254,rotation:c.rotation||0});
  report.push({ref,id:component.getState_PrimitiveId()});
}
await eda.pcb_Document.save();
return report;
