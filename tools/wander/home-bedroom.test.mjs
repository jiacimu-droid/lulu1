import assert from 'node:assert/strict';
import test from 'node:test';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {createWalkSurface,createWanderWorld} from './world-core.mjs';
import {HOME,homeLayout} from './home-room.mjs';
import {BEDROOM as B,bedroomLayout,cabinFurnitureBlocks,changeBedroom,createBedroomRest,readBedroom,saveBedCover} from './home-bedroom.mjs';
import {buildBedroom} from './home-bedroom-scene.mjs';
import {createBedCoverPreview,ownCover} from './bed-cover.mjs';
import {fitBedroomAvatar,poseBedroomRest} from './home-bed-pose.mjs';

function floorplan(){
 const x=-51.25,z=7,width=51,depth=145,step=.25;
 const cm=Array.from({length:width*depth},(_,n)=>{
  const px=x+n%width*step,pz=z+Math.floor(n/width)*step;
  return (px>=-47.23&&px<=-44.73&&pz>=7.25&&pz<=13.25||px>=-50.75&&px<=-42.25&&pz>=13.25&&pz<=32)?5:null;
 });
 return homeLayout({riverWalk:true,nodes:[{id:'river_landing',x:-45.98,y:.05,z:12},{id:'river_path_1',x:-46.7,y:.05,z:16}],
   edges:[['river_landing','river_path_1']],spawn:{player:'river_landing',companion:'river_path_1'},chunks:[],
   terrain:{walkable:[[-48,-44,8,14]],riverSurvey:{x,z,width,depth,step,cm}}});
}
const stand=p=>({...p,moving:false,target:null});
test('the annex opens only the new connecting door and adds navigable bedroom floor beside two solid beds',()=>{
 const old=floorplan(),home=bedroomLayout(old);
 assert(home.bedroom);assert(!old.bedroom);assert.equal(bedroomLayout({...old,riverHome:false}).bedroom,undefined);
 const g=createWalkSurface(home.terrain);
 assert(g.clearLine(B.points.hall,B.points.door));
 assert(!createWalkSurface(old.terrain).allowed(B.west,10.4));
 assert(!g.allowed(B.west,9.0));
 assert(!g.allowed(-37,9.0));assert(!g.allowed(-37,11.7));
 assert(g.allowed(B.points.player.x,B.points.player.z));
 assert(g.allowed(B.points.companion.x,B.points.companion.z));
});
test('a single actual cabinet changes collision only after a legal write; failure and occupied slots do not move it',()=>{
 let raw=null,deny=false;
 const storage={getItem:()=>raw,setItem(_k,v){if(deny)throw Error('denied');raw=v;}};
 const v={player:stand(B.points.furnish),companion:stand(B.points.companion)};
 const [a,b,c,d]=B.slots.north;
 assert.equal(changeBedroom(storage,{slot:'north',view:{...v,companion:stand({x:(a+b)/2,z:(c+d)/2,y:.05})}}),null);
 deny=true;assert.throws(()=>changeBedroom(storage,{slot:'north',view:v}),/denied/);
 assert.equal(readBedroom(raw).cabinet,'south');
 deny=false;assert.equal(changeBedroom(storage,{slot:'north',view:v}).cabinet,'north');
 assert(cabinFurnitureBlocks(readBedroom(raw).cabinet,(a+b)/2,(c+d)/2));
 assert(!cabinFurnitureBlocks('south',(a+b)/2,(c+d)/2));
 const art=buildBedroom(T),furniture=art.group.getObjectByName('MoveableBedsideCabinet');
 const prior=furniture.position.z;art.set(readBedroom(raw).cabinet);
 assert.notEqual(furniture.position.z,prior);
 assert.equal(art.group.children.filter(o=>o.name==='MoveableBedsideCabinet').length,1);art.dispose();
});
test('rest is a reversible physical state at two distinct released standing waypoints',()=>{
 const rest=createBedroomRest(),v={player:stand(B.points.player),companion:stand(B.points.companion)};
 assert(!rest.toggle('player',{...v,player:v.companion}));
 assert(rest.toggle('player',v));assert(rest.toggle('companion',v));
 for(let i=0;i<7;i++)rest.step(v,.1);
 assert(!rest.complete());
 for(let i=0;i<5;i++)rest.step(v,.1);
 assert.equal(rest.complete(),3);assert(rest.stand('player'));
 for(let i=0;i<10;i++)rest.step(v,.1);
 assert.equal(rest.complete(),2);assert(!rest.busy('player'));
 rest.stand('companion',true);assert.equal(rest.complete(),0);
});
test('an appropriately sized avatar fits above the mattress and is not eligible if unusually tall',()=>{
 const root=new T.Group(),body=new T.Mesh(new T.BoxGeometry(.5,1.7,.42),new T.MeshBasicMaterial());
 root.add(body);body.position.y=.85;
 const fit=fitBedroomAvatar(T,root,0,'player');assert(fit);
 poseBedroomRest(T,{root,bedFit:fit},B.points.player,1);root.updateMatrixWorld(true);
 const q=new T.Box3().setFromObject(root,true);
 assert(q.min.y>B.bedTop);assert(q.min.x>B.footSouth[0]);assert(q.max.x<B.footSouth[1]);
 root.scale.setScalar(4);assert.equal(fitBedroomAvatar(T,root,0,'player'),null);
});

test('two avatars can clear the bedside bottleneck, and either cabinet placement keeps a real route',()=>{
 for(const slot of ['north','south']){
  const layout=bedroomLayout(floorplan()),surface=createWalkSurface(layout.terrain,(x,z)=>!cabinFurnitureBlocks(slot,x,z));
  // Along the bed edges, both widened lanes are physical wood, not wall/bed holes.
  for(const z of [9.83,11.05])assert(surface.clearLine({x:-38.65,z},{x:-36.1,z}));
  assert(!surface.allowed(-37,9.16));
  assert(!surface.allowed(-37,11.95));
  assert(surface.clearLine({x:-39.6,z:9.80},{x:-38.68,z:9.80}));
  const world=createWanderWorld({...layout,spawn:{player:B.points.mid.id,companion:B.points.companion.id}},
   {extraPermit:(x,z)=>!cabinFurnitureBlocks(slot,x,z)});
  assert(world.command('companion',{type:'wait'}));
  assert(world.command('companion',{type:'move',node:B.points.pulloutNorth.id,requireClear:true}));
  for(let i=0;i<80;i++){
   world.tick(.05);
   const {player,companion}=world.snapshot();
   assert(surface.allowed(companion.x,companion.z),'path stays on actual free floor');
   assert(Math.hypot(player.x-companion.x,player.z-companion.z)>=.7999,'does not phase through the other body');
  }
  assert.equal(world.snapshot().companion.node,B.points.pulloutNorth.id);
  assert(world.command('player',{type:'move',node:B.points.window.id,requireClear:true}));
  for(let i=0;i<100;i++)world.tick(.05);
  assert.equal(world.snapshot().player.node,B.points.window.id);
 }
});

test('companion can rejoin the authored route around a corner after taking the joystick',()=>{
 const layout=bedroomLayout(floorplan()),permit=(x,z)=>!cabinFurnitureBlocks('south',x,z);
 const surface=createWalkSurface(layout.terrain,permit);
 const world=createWanderWorld({...layout,spawn:{player:B.points.entryFar.id,companion:B.points.hall.id}},{extraPermit:permit});
 const player=world.snapshot().player;
 assert(world.command('companion',{type:'drive',x:0,z:1}));
 for(let i=0;i<8;i++)world.tick(.05);
 world.command('companion',{type:'drive',x:0,z:0});
 world.tick(.05);
 assert(world.snapshot().companion.z>B.points.hall.z+.5);
 assert(world.command('companion',{type:'move',node:B.points.pulloutNorth.id,requireClear:true}));
 for(let i=0;i<150;i++){
  world.tick(.05);
  const {companion}=world.snapshot();
  assert(surface.allowed(companion.x,companion.z));
  assert(Math.hypot(player.x-companion.x,player.z-companion.z)>=.7999);
 }
 assert.equal(world.snapshot().companion.node,B.points.pulloutNorth.id);
 assert.deepEqual(world.snapshot().player,player);
});

test('own canvas cover preview requires its current drawn choice and never changes the old bedroom fields',()=>{
 const v={player:stand(B.points.player),companion:stand(B.points.companion)};
 const previous={version:1,cabinet:'north',rested:3,curtain:true,ornament:true};
 let raw=JSON.stringify(previous),writes=0,fail=false;
 const storage={getItem:()=>raw,setItem(_k,b){if(fail)throw Error('not written');raw=b;writes++;}};
 const s=createBedCoverPreview();
 assert.equal(ownCover(readBedroom(raw)),'original');
 assert.equal(s.choose('original','constructor'),false);
 assert(s.choose('original','linen'));
 const late=s.pending;
 assert.equal(saveBedCover(storage,late,v,true),null);
 assert.equal(writes,0);
 assert(s.choose('original','moss'));
 assert.equal(s.draw(late.id,late.to),false);
 assert.equal(s.draw(s.pending.id,'linen'),false);
 assert(s.draw(s.pending.id,'moss'));
 const current=s.pending;
 assert.equal(saveBedCover(storage,current,{...v,player:stand(B.points.companion)},true),null);
 assert.equal(saveBedCover(storage,current,{...v,player:{...v.player,moving:true}},true),null);
 assert.equal(saveBedCover(storage,current,v,false),null);
 fail=true;assert.throws(()=>saveBedCover(storage,current,v,true),/not written/);
 assert.equal(raw,JSON.stringify(previous));fail=false;
 const next=saveBedCover(storage,current,v,true);
 assert.deepEqual(next,{...previous,cover:{version:1,style:'moss'}});
 assert.deepEqual(readBedroom(raw),next);assert.equal(writes,1);
 assert.equal(saveBedCover(storage,current,v,true),null);
 s.cancel();assert.equal(s.pending,null);
 assert(s.choose('moss','original'));assert(s.draw(s.pending.id,'original'));
 assert.deepEqual(saveBedCover(storage,s.pending,v,true),previous);assert.equal(writes,2);
 raw=JSON.stringify({...previous,cover:{version:2,style:'none'}});
 assert.deepEqual(readBedroom(raw),previous);
 assert(s.choose('original','linen'));assert(s.draw(s.pending.id,'linen'));
 assert.equal(saveBedCover(storage,s.pending,v,true),null);
 assert.equal(writes,2);
});

test('actual original player cover batch paints only its own material and witnesses the exact active preview lens',()=>{
 let builds=0,marks=[];
 const art=buildBedroom(T,(id,style)=>marks.push([id,style]),()=>({getContext:()=>({fillRect(){}})}));
 try{
   const own=art.group.getObjectByName('PlayerBed'),mate=art.group.getObjectByName('CompanionBed');
   const cover=own.children.find(o=>o.isInstancedMesh&&o.material.color.getHex()===0x507587);
   const companion=mate.children.find(o=>o.isInstancedMesh&&o.material.color.getHex()===0x889e86);
   assert(cover&&companion);
   assert.equal(cover.material.map,null);assert.equal(companion.material.map,null);
   const positions=cover.instanceMatrix.array.slice(),originalCam=new T.PerspectiveCamera(),other=new T.PerspectiveCamera();
   art.frame(stand(B.points.player));
   assert(art.setCover('linen',10));const linen=cover.material.map;assert.equal(linen.image.width,96);
   linen.addEventListener('dispose',()=>{builds++;});
   cover.onAfterRender(null,null,originalCam);assert.deepEqual(marks,[]);
   assert(art.coverLens(originalCam,10,'linen'));
   cover.onAfterRender(null,null,other);assert.deepEqual(marks,[]);
   cover.onAfterRender(null,null,originalCam);assert.deepEqual(marks,[[10,'linen']]);
   assert(art.setCover('moss',11));const moss=cover.material.map;assert.notEqual(moss,linen);
   moss.addEventListener('dispose',()=>{builds++;});
   coversStable(art,cover,originalCam,positions);
   assert.equal(companion.material.map,null);assert.equal(companion.material.color.getHex(),0x889e86);
   assert(art.setCover('original'));assert.equal(cover.material.map,null);
   assert.equal(cover.material.color.getHex(),0x507587);
   cover.onAfterRender(null,null,originalCam);assert.deepEqual(marks,[[10,'linen']]);
   assert(art.setCover('linen'));assert.equal(cover.material.map,linen);
 }finally{art.dispose();}
 assert.equal(builds,2);
});
function coversStable(art,cover,cam,positions){
 assert.equal(art.coverLens(cam,10,'linen'),false);
 assert.deepEqual(cover.instanceMatrix.array,positions);
}
