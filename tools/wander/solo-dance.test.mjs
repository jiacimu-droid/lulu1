import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {bindDancePose,createSoloDance,danceFloor,dances,unpackDance} from './solo-dance.mjs';

const read=path=>readFileSync(new URL('../../app/src/main/'+path,import.meta.url),'utf8');
const files=Object.fromEntries(dances.map(s=>[s.id,JSON.parse(read('assets/wander/dance-'+s.id+'.json'))]));
const flat={heightAt:()=>.08,clearLine:()=>true,allowed:()=>true};
function fixture(options={}){
  let t=0;
  const player={x:4,z:1,y:.07,animation:'idle',moving:false,target:null};
  const frame={player,companion:{x:4,z:3}};
  const calls=[];
  const ctx=()=>({
    currentTime:2,state:'running',destination:{},
    async decodeAudioData(bytes){assert(bytes.byteLength>40000);return {};},
    createBufferSource:()=>({connect(){},disconnect(){},start(when){calls.push(['audio',when]);},stop(){calls.push(['stop']);}}),
    createGain:()=>({gain:{value:0},connect(){},disconnect(){}}),close(){calls.push(['close']);},
  });
  const pose={apply:(values,frame,weight,yaw)=>calls.push(['pose',frame,weight,yaw]),
    clear(){},restore(){calls.push(['restore']);}};
  const dance=createSoloDance({pose,now:()=>t,snapshot:()=>frame,allowed:()=>true,surface:flat,
    read:async key=>{calls.push(['read',key]);return files[key];},audio:ctx,...options});
  return {dance,calls,frame,tick:ms=>{t=ms;dance.clear();return dance.frame(frame);}};
}

test('only three fixed offline URLs are served by the Android host, with clip-level credits',()=>{
  const activity=read('java/com/jiacimu/lulu/games/PrivateWanderActivity.java');
  const whitelist=activity.split('APP_FILES =')[1].split('));')[0];
  assert.deepEqual([...whitelist.matchAll(/"([^"]+\.json)"/g)].map(m=>m[1]).sort(),
    ['dance-hands.json','dance-salsa.json','dance-turn.json']);
  assert(activity.includes('if(APP_FILES.contains(name))'));
  assert(activity.includes("new Event('wander-pause')"));
  const expected=['60_01','05_02','143_35'];
  for(const [i,s] of dances.entries()){
    const file=files[s.id];
    assert(file.source.endsWith('/cmu/'+expected[i]+'.motion.json'));
    assert(file.credit.includes('NSF EIA-0196217'));
    assert.equal(unpackDance(file,s).length,s.frames*83);
  }
});

test('an incomplete update cannot play a mismatched, truncated or unbounded take',()=>{
  const file=files.turn,s=dances[1];
  for(const change of [{key:'hands'},{pose:file.pose.slice(8)},{fps:0},{frames:1e6},{pose:'?'}])
    assert.throws(()=>unpackDance({...file,...change},s));
  const bytes=Buffer.from(file.pose,'base64');bytes.writeInt16LE(32767,0);
  assert.throws(()=>unpackDance({...file,pose:bytes.toString('base64')},s));
});

test('room for the actual sweep: rejects slopes, holes, a nearby wall or ambiguous flooring before loading',async()=>{
  const {frame}=fixture(),p=frame.player;
  assert(danceFloor(flat,p,1));
  for(const patch of [
    {heightAt:(x,z)=>.08+(z-1)*.11},
    {heightAt:x=>x>4.75?null:.08},
    {heightAt:()=>null},
    {clearLine:(a,b)=>b.x<=4.77},
    {allowed:()=>false},
  ]){
    const {dance,calls}=fixture({surface:{...flat,...patch}});
    assert.equal(await dance.start('turn',0,true),'blocked');
    assert.deepEqual(calls,[]);
  }
});

for(const spec of dances)test(spec.id+': one tap, one take; fractional frames, continuous time, return to idle',async()=>{
  const {dance,calls,tick,frame}=fixture(),before=JSON.stringify(frame);
  assert.equal(await dance.start(spec.id,.21,true),'playing');
  assert.equal(dance.audible(),true);
  assert.equal(tick(0),0);assert.equal(tick(670),1);
  assert(Math.abs(calls.at(-1)[1]-10.5)<1e-5);assert.equal(calls.at(-1)[3],.21);
  assert(tick(spec.frames*1000/30+480)>.48);
  tick(spec.frames*1000/30+641);dance.stop();
  assert.equal(dance.id(),null);assert.equal(JSON.stringify(frame),before);
  assert.deepEqual(calls.filter(x=>x[0]!=='pose'),[['read',spec.id],['audio',2.32],['stop'],['close'],['restore']]);
});

test('movement, a queued route, nearby companion and leaving the foreground each cancel',async()=>{
  for(const change of ['moving','target','proximity','hide']){
    let ok=true;
    const {dance,calls,tick,frame}=fixture({allowed:()=>ok});
    await dance.start('turn',0,true);tick(600);
    if(change==='hide')ok=false;
    else if(change==='proximity')frame.companion.z=1.3;
    else frame.player[change]=change==='target'?'n8':true;
    tick(670);tick(700);
    assert(!dance.id());assert.deepEqual(calls.slice(-3),[['stop'],['close'],['restore']]);
    assert.equal(await dance.start('turn',0,false),'blocked');
    assert.equal(calls.filter(x=>x[0]==='read').length,1);
  }
});

test('replacement/stop during a fetch cannot revive a stale dance, including the same button',async()=>{
  const pending=[];
  const {dance,calls}=fixture({read:(key,signal)=>new Promise(resolve=>pending.push({signal,resolve}))});
  const a=dance.start('hands',0,true),b=dance.start('hands',0,false);
  assert(pending[0].signal.aborted);
  pending[1].resolve(files.hands);assert.equal(await b,'playing');assert(!dance.audible());
  pending[0].resolve(files.hands);assert.equal(await a,'cancelled');
  assert.equal(dance.id(),'hands');assert(!calls.some(x=>x[0]==='audio'));dance.stop();
  assert.equal(await dance.start('../file',0,true),'unavailable');
});

test('cancel while decoding, silent fallback, mute, and invalid files do not queue a replay',async()=>{
  let finish;const pending=new Promise(resolve=>{finish=resolve;});
  const f=fixture({audio:()=>({decodeAudioData:()=>pending,close(){}})});
  const a=f.dance.start('turn',0,true);await Promise.resolve();f.dance.stop();finish({});
  assert.equal(await a,'cancelled');assert.equal(f.tick(330),0);
  const g=fixture({audio:()=>null});
  assert.equal(await g.dance.start('turn',0,true),'silent');assert.equal(g.tick(600),1);
  const h=fixture();await h.dance.start('turn',0,true);h.dance.mute();h.dance.mute();
  assert(!h.dance.audible());assert.equal(h.tick(630),1);
  assert.equal(h.calls.filter(x=>x[0]==='stop').length,1);
  const broken=fixture({read:async()=>{throw Error('offline');}});
  assert.equal(await broken.dance.start('turn',0,true),'unavailable');assert(!broken.dance.playing());
});

test('a real Three overlay is reversible; inactive uniform and imported/incomplete rigs stay untouched',()=>{
  const root=new T.Group(),base=new T.Bone();base.name='Root';root.add(base);
  assert.equal(bindDancePose(T,root),null);
  const body=new T.SkinnedMesh(),skirt=new T.SkinnedMesh();body.name='Body_cut';skirt.name='School_Uniform_cut';root.add(body,skirt);
  const pos=new T.BufferAttribute(new Float32Array(3890*3).fill(.071),3);
  skirt.geometry.setAttribute('position',pos);
  const names=['pelvis','spine_01','spine_02','spine_03','neck_01','head',
    ...['L','R'].flatMap(side=>['clavicle','thigh','calf','upperarm','lowerarm','foot','hand'].map(n=>n+'_'+side))];
  for(const name of names){const b=new T.Bone();b.name=name;base.add(b);}
  const pelvis=base.children[0];pelvis.position.y=.79;
  const oldPos=pos.array.slice(),pose=bindDancePose(T,root),clip=unpackDance(files.salsa,dances[0]);
  const hand=root.getObjectByName('hand_L');hand.rotation.z=.27;const before=hand.quaternion.clone();
  pose.apply(clip,30.3,1,.2);assert.notDeepEqual(pos.array,oldPos);assert(!hand.quaternion.equals(before));
  const anchor={x:0,y:.07,z:0};
  const foot=root.getObjectByName('foot_L');foot.position.set(.28,-.5,.33);
  const shadow=pose.contact(anchor);
  assert.notEqual(shadow,anchor);assert(Math.hypot(shadow.x,shadow.z)>.27);
  assert.deepEqual(anchor,{x:0,y:.07,z:0});
  pose.clear();assert.equal(pose.contact(anchor),anchor);
  assert(hand.quaternion.equals(before));assert.equal(pelvis.position.y,.79);
  pose.restore();assert.deepEqual(pos.array,oldPos);assert(root.quaternion.equals(new T.Quaternion()));
  skirt.visible=false;pose.apply(clip,150,1,.2);assert.deepEqual(pos.array,oldPos);pose.restore();
});
