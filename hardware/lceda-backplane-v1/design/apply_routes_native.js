const args=__CLI__.args;
for(const r of args.lines||[]){
 if(!await eda.pcb_PrimitiveLine.create(r.net,r.layer,...r.points,r.width,r.locked))throw Error('Native line failed');
}
for(const v of args.vias||[]){
 if(!await eda.pcb_PrimitiveVia.create(v.net,v.x,v.y,v.hole,v.diameter,0,null,null,false))throw Error('Native via failed');
}
if(args.save)await eda.pcb_Document.save();
return {lines:args.lines?.length||0,vias:args.vias?.length||0};
