import {test} from 'node:test';
import assert from 'node:assert/strict';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {surveyStationCeramic,stationCeramicKey,finishStationCeramic} from './station-ceramic.mjs';
const key='image/jpeg:99f5fb03133a30a12511681fc43d59ebbc6708add0fb30fd71a62e8559c162f6';
function seeded(){
 const root=new T.Group(),body=new T.Group();body.name='Box597';body.position.set(140.37,.277,17.27);root.add(body);
 const map=new T.Texture({});map.flipY=false;map.channel=1;
 const g=new T.BufferGeometry();
 g.setAttribute('position',new T.Float32BufferAttribute(new Float32Array(104*3),3));
 g.setAttribute('uv1',new T.Float32BufferAttribute(new Float32Array(104*2),2));g.setIndex(Array(492).fill(0));
 const material=new T.MeshStandardMaterial({map,roughness:.71,metalness:0});material.name='Metro floor • original ceramic';
 const floor=new T.Mesh(g,material),other=new T.Mesh(g,material.clone());other.material.name='Threshold';body.add(floor,other);
 return {root,body,g,map,material,floor,other,images:new Set([map.image]),targets:new Set()};
}
test('one verified station floor gains contrast without touching original artwork, normal/UV, or neighbour materials',()=>{
 const f=seeded();
 assert.equal(surveyStationCeramic(f.targets,f.images,f.root),f.floor);assert.equal(f.targets.size,0);
 assert.equal(finishStationCeramic(f.floor,'image/jpeg:substitute'),false);
 assert.deepEqual(f.material.color.toArray(),[1,1,1]);assert.equal(finishStationCeramic(f.floor,key),true);
 assert.deepEqual(f.material.color.toArray(),[.61,.67,.71]);assert.equal(f.material.roughness,.82);
 assert.equal(f.material.map,f.map);assert.equal(f.floor.geometry,f.g);assert.equal(f.other.material.roughness,.71);
 assert.deepEqual(f.other.material.color.toArray(),[1,1,1]);
});
test('different art, a shared material, geometry, pose or UV channel are left untouched',()=>{
 for(const change of [
  f=>f.targets=null,f=>f.images.clear(),f=>f.body.position.x++,
  f=>f.other.material=f.material,f=>f.g.setIndex([0,1,2]),f=>f.map.channel=0,
  f=>f.material.name='Different wall',f=>f.material.color.setScalar(.6)
 ]){
  const f=seeded();change(f);
  assert.equal(surveyStationCeramic(f.targets,f.images,f.root),null);
  assert(!f.targets?.size);
 }
});

test('a UV1 texture clone verifies the exact embedded image using the associated primitive',async()=>{
 const f=seeded(),bytes=new Uint8Array(37500).buffer;
 const sameImage={image:f.map.image},calls=[];
 const parser={associations:new Map([[f.floor,{meshes:0,primitives:0}]]),
   json:{meshes:[{primitives:[{material:0}]}],materials:[{pbrMetallicRoughness:{baseColorTexture:{index:0,texCoord:1}}}],
     textures:[{source:0}],images:[{bufferView:0,mimeType:'image/jpeg'}],bufferViews:[{byteLength:37500}]},
   getDependency:async(type,index)=>{calls.push([type,index]);return type==='texture'?sameImage:bytes;}};
 const subtle={digest:async(type,body)=>{assert.equal(type,'SHA-256');assert.equal(body,bytes);
   return Uint8Array.from(key.slice(11).match(/../g),x=>parseInt(x,16)).buffer;}};
 assert.equal(await stationCeramicKey(f.floor,parser,subtle),key);
 assert.deepEqual(calls,[['texture',0],['bufferView',0]]);
 sameImage.image={};calls.length=0;
 assert.equal(await stationCeramicKey(f.floor,parser,subtle),null);
 assert.deepEqual(calls,[['texture',0]]);
});
