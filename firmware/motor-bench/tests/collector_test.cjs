const assert=require('node:assert/strict'),{expiry,validTarget,checkMoving,motionCommand,checkManualFeedback}=require('../../../scripts/collect-wheel-speed.cjs');
assert.equal(expiry(100,900),1250);assert.equal(expiry(20,4294967280),254);
for(const wheel of ['LF','LR','RF','RR','ALL'])validTarget(wheel,400,4000);
validTarget('ALL',0,2500,'SPEED',1500);
assert.throws(()=>validTarget('ALL',0,2500,'SPEED',0));
for(const args of [['BAD',400,4000],['LF',NaN,4000],['LF',2001,4000],['LF',0,4000],['LF',1,9000]])assert.throws(()=>validTarget(...args));
const frame={pwm:[40,0,0,0],counts:[2,0,0,0],measuredCps:[20,0,0,0],targetCps:[400,0,0,0],fault:false,encoderValid:15,speedHealthy:15,speedFault:['NONE','NONE','NONE','NONE'],armed:true,owner:'WIFI',ownerSession:5};
checkMoving(frame,'LF',5);
for(const change of [{pwm:[40,40,0,0]},{pwm:[201,0,0,0]},{pwm:[40]},{encoderValid:14},{speedHealthy:14},{ownerSession:6},{armed:false},{ack:{ok:false}},{speedFault:['NO_RESPONSE','NONE','NONE','NONE']}])assert.throws(()=>checkMoving({...frame,...change},'LF',5));
console.log('PASS bounded targets, expiry, malformed/fault/session/other-wheel rejection; real transport NOT_ASSESSED');

validTarget('ALL',-200,1000,'PWM',200);assert.throws(()=>validTarget('ALL',201,1000,'PWM',-201));assert.throws(()=>validTarget('ALL',80,2000,'PWM',80));assert.throws(()=>validTarget('ALL',80,1000,'PWM',Infinity));
assert.equal(motionCommand('ALL',-100,100,'PWM'),'DRIVE -100 100');assert.equal(motionCommand('RR',80,80,'PWM'),'WHEEL RR 80');
checkMoving({...frame,pwm:[120,0,0,0]},'LF',5,120);
const turn={targetPwm:[-80,-80,80,80],counts:[-4,-5,6,7]},progress=[0,0,0,0].map(count=>({count,at:0}));checkManualFeedback(turn,turn.targetPwm,[0,0,0,0],600,progress);
assert.throws(()=>checkManualFeedback({...turn,counts:[0,-5,6,7]},turn.targetPwm,[0,0,0,0],600,progress));assert.throws(()=>checkManualFeedback({...turn,targetPwm:[80,80,80,80]},turn.targetPwm,[0,0,0,0],100,progress));
checkManualFeedback(turn,turn.targetPwm,[0,0,0,0],899,progress);
assert.throws(()=>checkManualFeedback(turn,turn.targetPwm,[0,0,0,0],900,progress),/stopped after startup/,'Startup counts cannot hide a later stall');
checkManualFeedback({...turn,counts:[-5,-6,7,8]},turn.targetPwm,[0,0,0,0],900,progress);
const oneWheel={targetPwm:[40,0,0,0],counts:[1,0,0,0]};checkManualFeedback(oneWheel,oneWheel.targetPwm,[0,0,0,0],600,[0,0,0,0].map(count=>({count,at:0})));
console.log('PASS bounded manual steering, signed independent feedback, stall rejection, speed path preserved');

const {renewalWindow}=require('../../../scripts/collect-wheel-speed.cjs');
validTarget('ALL',100,200,'PWM',100);
assert.throws(()=>validTarget('ALL',100,200,'SPEED',100));
assert.throws(()=>validTarget('ALL',100,99,'PWM',100));
assert.throws(()=>validTarget('ALL',100,NaN,'PWM',100));
assert.equal(renewalWindow(1000,1000,200),200);
assert.equal(renewalWindow(1000,1080,200),120);
assert.equal(renewalWindow(1000,1150,200),50);
assert.equal(renewalWindow(1000,1151,200),0);
assert.equal(renewalWindow(1000,1250,200),0,'Late timer never renews a finished pulse');
assert.equal(renewalWindow(1000,999,200),0);
assert.equal(expiry(20,4294967280,50),54);
console.log('PASS short PWM pulse / deadline-bounded renewal / late callback / TTL wrap; no physical timing proof');

assert.throws(()=>validTarget('ALL',100.5,200,'PWM',100));
assert.throws(()=>validTarget('ALL',100.5,1000,'SPEED',100));

checkMoving({...frame,pwm:[200,0,0,0]},'LF',5);
assert.throws(()=>checkMoving({...frame,pwm:[201,0,0,0]},'LF',5));
