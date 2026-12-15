import {test} from 'node:test';
import assert from 'node:assert/strict';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {stationSigns,bindStationSigns} from './station-sign.mjs';
const ink='image/jpeg:ebfef5b575081099aaea7f95505d406e1ec172ffc3ef1c33ce9c2984dd0dc37d';
const player={x:137.45,y:4.16,z:13.27},mate={x:134.8,y:4.12,z:18.77};

function fixture(){
 const root=new T.Group(),g=new T.BufferGeometry();
 g.setAttribute('position',new T.Float32BufferAttribute(new Float32Array(56*3),3));
 g.setIndex(Array(108).fill(0));
 const map=new T.Texture({});map.flipY=false;
 const face=new T.MeshStandardMaterial({map});face.name='Street_M_signs_metro';
 for(let i=0;i<12;i++)root.add(new T.Mesh(g,face));
 const [exit,line]=root.children;
 exit.name='Object1284485002';exit.position.set(137.45,3.868,13.27);
 line.name='Object1284487001';line.position.set(134.796,3.859,18.77);
 const metro={playerSign:Object.values(player),partnerSign:Object.values(mate),lights:[[134.5,4.18,12.2],[138.6,4.18,12.2]]};
 const wall={},images=new Set([wall,map.image]),targets=new Set([wall]);
 const key=[map.image,[map],ink];
 return {root,exit,line,face,images,targets,metro,key,wall,map,g};
}
const survey=f=>stationSigns(f.targets,f.images,f.root,f.metro);

test('only the original west boards and nearby lamps extend the existing local image survey',()=>{
 for(const change of [
  f=>f.targets=null, f=>f.images.clear(), f=>f.metro.playerSign[0]++, f=>f.metro.partnerSign[1]++,
  f=>f.metro.lights.pop(),f=>f.exit.position.y+=1,f=>f.line.position.z+=1,
  f=>f.root.children.pop(),f=>f.map.flipY=true,f=>f.line.material=f.face.clone(),
  f=>f.g.setIndex([0,1,2]),f=>f.face.name='custom',f=>f.face.color.setScalar(.4)
 ]){
  const f=fixture();change(f);
  assert.equal(survey(f),null);
  if(f.targets)assert.deepEqual([...f.targets],[f.wall]);
  assert.equal(f.exit.material,f.face);
 }
 const f=fixture();assert.equal(survey(f),f.exit);
 assert.deepEqual([...f.targets],[f.wall,f.map.image]);assert.equal(f.images.size,2);
});

test('no digest, repainted sign or same digest on a different map keep original materials',()=>{
 const f=fixture();const sign=survey(f);
 for(const keys of [null,[],[[f.map.image,[f.map],'image/jpeg:other']],[[{},[new T.Texture()],ink]]]){
  assert.equal(bindStationSigns(sign,keys),null);
  assert.equal(sign.material,f.face);assert.equal(f.face.color.r,1);
 }
});

test('inspect, switch to partner, cancel and re-enter restore the original yellow board without changing geometry or maps',()=>{
 const f=fixture(),index=f.g.index,version=f.map.version;
 const inspect=bindStationSigns(survey(f),[f.key]);
 assert.equal(typeof inspect,'function');
 const local=f.exit.material;
 assert.notEqual(local,f.face);assert.equal(local.map,f.face.map);
 assert.equal(local.color.r,1);assert.equal(f.face.color.r,1.75);
 assert.equal(survey(f),null);
 for(const [view,expected] of [[player,.32],[player,.32],[mate,1],[null,1],[player,.32],[undefined,1]]){
  inspect(view);
  assert.deepEqual(local.color.toArray(),Array(3).fill(expected));
  assert.equal(f.exit.material,local);assert.equal(f.line.material,f.face);
  assert.equal(f.face.color.r,1.75);
  assert.equal(f.exit.geometry.index,index);assert.equal(f.map.version,version);assert.equal(f.images.size,2);
 }
});
