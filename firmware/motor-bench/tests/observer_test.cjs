const assert=require('node:assert/strict'),{summary}=require('../../../scripts/observe-wheel-window.cjs');
const base={firmware:'SYNTHETIC',boot:1,ownerSession:0,epoch:0,owner:'NONE',armed:false,pwm:[0,0,0,0],at:5,speedAt:0xfffffff0};
const records=[{hostMs:1,state:base},{hostMs:51,state:{...base,at:30,speedAt:25}},{hostMs:151,state:{...base,boot:2}}];
const r=summary(records);assert.equal(r.frames,3);assert.equal(r.longestGapMs,100);assert.equal(r.maxSampleAgeMs,21);assert.equal(r.identityChanges,1);
assert.equal(r.zeroObserved,true);assert.equal(r.canClaimDevicePass,false);assert.equal(r.pulseSafetyClaim,false);assert.equal(r.stopAck,'UNKNOWN');
assert.equal(summary([]).zeroObserved,false);assert.equal(summary([{hostMs:1,state:{...base,pwm:[]}}]).zeroObserved,false);
assert.equal(summary([{hostMs:1,state:{...base,armed:true}}]).zeroObserved,false);
console.log('observer PASS: reported sample wrap / gaps / identity / no invented STOP or pulse safety');
