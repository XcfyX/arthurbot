'use strict';
const assert=require('node:assert/strict');
const {Rig,turnProper,acquireGoal,distanceProgress,checkGoalFailure,dpsi}=require('../../../scripts/imu-bench.cjs');

async function stopDuringHandshake(phase,reboot=false) {
  const rig=new Rig('test','unused');
  const sent=[];rig.sid=11;
  rig.observeState({boot:1,epoch:1,stopCounter:0});
  rig.ws={readyState:1,send(text){
    const parts=text.split(' '),command=parts[4];sent.push(command);
    setImmediate(()=>rig.onFrame({boot:reboot&&command===phase?2:1,epoch:1,
      stopCounter:!reboot&&command===phase?1:0,
      ack:{session:11,seq:Number(parts[3]),ok:true,result:command}}));
  }};
  await assert.rejects(rig.handshake(),/CANCELLED/);
  assert.equal(sent.at(-1),phase);
  await assert.rejects(rig.motion('DRIVE 60 60'),/CANCELLED/);
  assert.throws(()=>rig.renew('DRIVE 60 60'),/CANCELLED/);
}

// A turn that ends short is re-dispatched on the *residual*, as a new ROT with a new goal id. The
// old version of this case tested a re-take after a lapsed lease; leases no longer decide when a
// turn ends, so what is left to test is the case that still exists - the device reporting TURN_SHORT
// (or running out its own budget) while the car is not on the bearing - and the thing that went
// wrong once already: a re-dispatch must continue the rotation, not start a fresh one from zero.
async function reacquiredTurn(start,first,last,deg) {
  const saved=global.fetch;
  const commands=[];
  // The device reports the goal as short: it stopped at `first`, short of the bearing, and says so
  // with TURN_SHORT. That is the state this loop is allowed to re-dispatch from.
  const rig={ip:'test',seq:0,cancelled:false,alive:true,rejected:new Map(),
    ensureArmed:async()=>{},
    goal(command){commands.push(command);return Promise.resolve({seq:++this.seq,ok:true})}};
  let phase=0;                         // 0 = pre-dispatch read, 1 = first goal, 2 = second goal
  global.fetch=async()=>({json:async()=>{
    if(phase===0){ phase=1; return {yawAngleDeg:start,yaw:{tolDeg:.4,token:'IDLE',mode:'IDLE',reason:'ACCEPTED'}}; }
    if(phase===1){ phase=2; return {yawAngleDeg:first,yaw:{tolDeg:.4,token:'TURN_SHORT',mode:'IDLE',reason:'TURN_SHORT'}}; }
    return {yawAngleDeg:last,yaw:{tolDeg:.4,token:'TURN_DONE',mode:'IDLE',reason:'TURN_DONE'}};
  }});
  try {
    const result=await turnProper(rig,deg);
    // Two dispatches, both ROT (the finite goal the firmware now accepts), and the second one is the
    // residual - not the original angle. Sending `deg` again would overshoot by exactly the shortfall,
    // which is the bug this case exists for.
    assert.equal(commands.length,2,'a short turn is re-dispatched once');
    assert.match(commands[0],/^ROT -?\d+ \d+$/,'a turn is a ROT with a goal id');
    assert.match(commands[1],/^ROT -?\d+ \d+$/,'the re-dispatch is a ROT with a goal id');
    assert.notEqual(commands[0].split(' ').at(-1),commands[1].split(' ').at(-1),'the re-dispatch uses a new id');
    assert.notEqual(commands[0],commands[1]);
    const firstAsk=Number(commands[0].split(' ')[1]);
    const secondAsk=Number(commands[1].split(' ')[1]);
    assert.equal(firstAsk,Math.round(deg));
    // Shortest-arc arithmetic: 170 -> -170 is 20 deg of travel, not -340.
    const moved=dpsi(start,first);
    assert(Math.abs(secondAsk-Math.round(deg-moved))<=1, `residual dispatch, got ${secondAsk} (moved ${moved})`);
    assert.equal(result.outcome,'TURN_DONE');
    assert(Math.abs(result.achieved-deg)<.5);
    assert(result.aligned);
  } finally {global.fetch=saved}
}
(async()=>{
  const evidence=new Rig('test','unused');
  evidence.samples=Array(20000).fill({old:true});
  evidence.onFrame({boot:1,epoch:1,stopCounter:0,at:123,armed:false,
    controlMode:'PWM',counts:[10,20,30,40],pwm:[0,0,0,0]});
  assert.equal(evidence.samples.length,20000);
  assert.deepEqual(evidence.samples.at(-1).counts,[10,20,30,40]);
  assert.equal(evidence.samples.at(-1).source,'control');
  evidence.onFrame({boot:1,epoch:1,stopCounter:0});
  assert.equal(evidence.samples.length,20000);
  const dispatched=performance.now(),renewed=[];
  const delayed={seq:0,alive:true,rejected:new Map(),motion(){const n=++this.seq;return new Promise(r=>setTimeout(()=>r({seq:n}),360))},
    renew(){renewed.push(performance.now()-dispatched);return ++this.seq}};
  // acquireGoal is now only used by the HOLD run (turn and distance are lease-free finite goals),
  // so exercise the lease path with the verb that still renews.
  const live=await acquireGoal(delayed,'HOLD 90 200','RENEWHOLD');live.renew.stop();
  assert(renewed.length>=4 && renewed[0]<150,'renewal waited for slow ACK');
  await reacquiredTurn(10,35,100,90);
  await reacquiredTurn(170,-170,-10,180);
  await reacquiredTurn(-170,170,10,-180);
  await stopDuringHandshake('HELLO');
  await stopDuringHandshake('HELLO',true);
  await stopDuringHandshake('ARM');
  for(const reason of ['IMU_LOST','YAW_TIMEOUT','YAW_INPUT_DT','ENCODER_DIVERGENCE','TURN_NOT_SETTLED'])
    assert.throws(()=>checkGoalFailure({yaw:{reason}}),new RegExp(reason));
  const clockRig=new Rig('test','unused');
  const setup=[];
  clockRig.request=async c=>{setup.push(c);return {ok:true}};
  await clockRig.handshake();
  assert.deepEqual(setup,['HELLO','ARM','HEARTBEAT','HEARTBEAT','HEARTBEAT','HEARTBEAT']);
  const stopped=new Rig('test','unused');
  stopped.observeState({boot:1,epoch:1,stopCounter:0});
  stopped.observeState({boot:1,epoch:2,stopCounter:1});
  await assert.rejects(stopped.ensureArmed(),/CANCELLED/);
  const rebooted=new Rig('test','unused');
  rebooted.observeState({boot:1,epoch:1,stopCounter:0});
  rebooted.observeState({boot:2,epoch:0,stopCounter:0});
  await assert.rejects(rebooted.ensureArmed(),/CANCELLED/);
  assert.equal(distanceProgress([1000,1005,995,1000]),1000);
  assert.equal(distanceProgress([-1000,-1005,-995,-1000]),-1000);
  assert.throws(()=>distanceProgress([10500,10500,10500,50876]),/DIVERGENCE/);
  assert.throws(()=>distanceProgress([1000,1000,1000,0]),/DIVERGENCE/);
  assert.throws(()=>distanceProgress(null),/UNAVAILABLE/);
  // One geometry for the goal and the report. The bench once converted a 300 mm target through the
  // operator's measured 19.710 counts/mm by hand, then printed the result through the nominal 20.727
  // and the two errors cancelled: 317 mm of travel was logged as 302. Whatever the calibration, the
  // forward and the reverse conversion have to agree, or the residual is a fiction.
  const {countsPerMm,setCountsPerMm,mmToCounts,countsToMm,NOMINAL_COUNTS_PER_MM}=require('../../../scripts/imu-bench.cjs');
  assert.ok(Math.abs(NOMINAL_COUNTS_PER_MM-2800/(Math.PI*43))<1e-9);
  assert.equal(countsPerMm(),NOMINAL_COUNTS_PER_MM);           // no override passed
  assert.equal(mmToCounts(300),Math.round(300*NOMINAL_COUNTS_PER_MM));
  assert.ok(Math.abs(countsToMm(mmToCounts(300))-300)<1);       // round trip closes
  // The measured sample: 6465 counts at 328 mm. With that calibration stated, a 300 mm goal is 5913
  // counts and a 6253-count run is 317 mm - the numbers the operator would have measured, not 302.
  const measured=6465/328;
  setCountsPerMm(measured);
  assert.ok(Math.abs(mmToCounts(300)-300*measured)<1);
  assert.ok(Math.abs(mmToCounts(300)-5913)<1);
  assert.ok(Math.abs(countsToMm(6253)-6253/measured)<0.01);
  assert.ok(Math.abs(countsToMm(6253)-317)<0.5);
  assert.throws(()=>setCountsPerMm(0),/out of range/);
  assert.throws(()=>setCountsPerMm(1e6),/out of range/);
  setCountsPerMm(null);                                          // restore for anything after this
  assert.equal(countsPerMm(),NOMINAL_COUNTS_PER_MM);
  console.log('imu_bench PASS: fixed target/reacquire, +/-180 unwrap, STOP/reboot fences, encoder skew, one geometry');
})().catch(e=>{console.error(e);process.exitCode=1});
