import {test} from 'node:test';
import assert from 'node:assert/strict';
import {behindTeaSkin,bindTeaShell,teaBacking} from './tea-chase-skin.mjs';

const eye={x:-47.313,y:1.893,z:-.031},actor={x:-45.963,y:1.42,z:-.86};
test('the original tea walk and tea pad both hit the exterior sheet right in front of the lens',()=>{
 assert(behindTeaSkin(eye,actor,.1));
 assert(behindTeaSkin({x:-47.313,y:1.873,z:-.586},{x:-46.02,y:1.42,z:-1.38},.1));
});
test('never remove shell when the real near plane already clears it or the eye is outside the two layers',()=>{
 for(const x of [-47.492,-48.43,-47.212,-47.089,-46.869])assert(!behindTeaSkin({...eye,x},actor,.1));
 assert(!behindTeaSkin(eye,actor,.14));
 assert(!behindTeaSkin({...eye,x:-47.46},actor,.1));
 assert(!behindTeaSkin({...eye,y:3.25},actor,.1));
});
test('keep the street, door jamb, outward view, and out-of-room actors opaque',()=>{
 assert(!behindTeaSkin({x:-48.43,y:2.268,z:1.565},{x:-45.98,y:1.41,z:.06},.1));
 assert(!behindTeaSkin({x:-47.303,y:1.807,z:-1.608},{x:-45.96,y:1.42,z:-.91},.1));
 assert(!behindTeaSkin({x:-47.325,y:1.864,z:-2.13},{x:-45.96,y:1.42,z:-1.05},.1));
 for(const q of [{x:-47.5},{z:-3.2},{z:6},{x:20}])assert(!behindTeaSkin(eye,{...actor,...q},.1));
});
test('foreign packages never bind from a similar name alone',()=>{
 const a={getObjectByName(){return {name:'Mesh',material:{name:'Street_M_wall_plater 2'}}}};
 assert.equal(bindTeaShell('tea_outside','models/tea-outside.glb',a),null);
 assert.equal(bindTeaShell('other','models/tea-outside.glb',a),null);
 assert.equal(teaBacking('tea_room','models/tea-room.glb',a),false);
 assert.equal(teaBacking('tea_room','models/anything.glb',a),false);
});


test('near-plane tea shell retracts only the obstructed chase eye along the same boom',async()=>{
 const {retractTeaChaseFraction}=await import('./tea-chase-skin.mjs');
 const head={x:-45.98,y:1.42,z:-.6};
 const clipped={x:-47.292320833,y:1.776821161,z:-.119780874};
 const t=retractTeaChaseFraction(clipped,head);
 assert.ok(t>0&&t<.08);
 const next={x:clipped.x+(head.x-clipped.x)*t,y:clipped.y+(head.y-clipped.y)*t,z:clipped.z+(head.z-clipped.z)*t};
 assert.ok(Math.abs(next.x+47.19874449826317)<1e-9);
 assert.equal(retractTeaChaseFraction(next,head),0);
 const originalDefault={x:-47.1761344,y:1.8388927,z:.1346674};
 assert.equal(retractTeaChaseFraction(originalDefault,head),0);
 assert.equal(retractTeaChaseFraction(clipped,{...head,z:0}),0); // backwards/outward orbit
 assert.equal(retractTeaChaseFraction({...clipped,z:.181},head),0); // protected jamb
 assert.equal(retractTeaChaseFraction({...clipped,x:-47.5},head),0); // outside surveyed shell
 assert.equal(retractTeaChaseFraction({...clipped,y:5},head),0);
});
