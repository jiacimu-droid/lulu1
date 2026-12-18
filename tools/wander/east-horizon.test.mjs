import test from 'node:test';
import assert from 'node:assert/strict';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {fillEastPlazaHorizon} from './east-horizon.mjs';

function pack(){
 const root=new T.Group();
 const groups=[
  ['Line182',[163.08,.00227,31.475],[3780,3828]],
  ['Line181',[162.87,-.01328,39.6],[3612,8190]],
  ['Line223',[161.97,.088,30.39],[1428]],
 ];
 for(const [name,pos,sizes] of groups){
  const source=new T.Group();source.name=name;source.position.fromArray(pos);
  for(const count of sizes){
   const m=new T.Mesh(new T.BufferGeometry(),new T.MeshStandardMaterial());
   m.geometry.setIndex(new T.BufferAttribute(new Uint16Array(count),1));
   source.add(m);
  }
  root.add(source);
 }
 const texture=new T.Texture();texture.wrapS=texture.wrapT=T.RepeatWrapping;
 const road=new T.Group();road.name='Plane044';
 const material=new T.MeshStandardMaterial({map:texture});material.name='Street_M_asphalt_01';
 road.add(new T.Mesh(new T.PlaneGeometry(5,5),material));root.add(road);
 return {root,material,texture};
}
const attach=root=>fillEastPlazaHorizon(T,'east_candidate','models/arcade-east.glb',root);

test('the distant planting reuses exact geometry and textures in five batches without picking or shadows',()=>{
 const {root,material,texture}=pack(),source=root.getObjectByName('Line182'),original=source.position.toArray();
 const scenery=attach(root);assert.ok(scenery);assert.equal(root.children.length,5);
 const [apron,...batches]=scenery.children;
 assert.equal(apron.material,material);assert.equal(apron.material.map,texture);
 assert.equal(Math.max(...apron.geometry.attributes.uv.array),24);assert.equal(apron.position.y,-.135);
 assert.equal(apron.raycast(new T.Raycaster(),[]),undefined);
 assert.deepEqual(source.position.toArray(),original);
 assert.deepEqual(batches.map(b=>b.count),[3,3,2,2,6]);
 source.children.forEach((m,i)=>{
  assert.equal(batches[i].geometry,m.geometry);assert.equal(batches[i].material,m.material);
  assert.notEqual(m.raycast,batches[i].raycast);
  assert.equal(batches[i].castShadow,false);assert.equal(batches[i].receiveShadow,false);
  assert.equal(batches[i].userData.eastSceneryInstance,true);
 });
 assert.equal(attach(root),null);assert.equal(root.children.length,5);
});

test('replacement pack, moved source tree, mismatched mesh or clamped texture is never decorated',()=>{
 let {root,texture}=pack();
 assert.equal(fillEastPlazaHorizon(T,'other','models/arcade-east.glb',root),null);
 assert.equal(fillEastPlazaHorizon(T,'east_candidate','models/custom.glb',root),null);
 texture.wrapS=T.ClampToEdgeWrapping;
 assert.equal(attach(root),null);assert.equal(root.children.length,4);
 ({root}=pack());
 root.getObjectByName('Line181').position.z+=.1;
 assert.equal(attach(root),null);assert.equal(root.children.length,4);
 ({root}=pack());
 root.getObjectByName('Line182').children[0].geometry.setIndex([]); 
 assert.equal(attach(root),null);assert.equal(root.children.length,4);
});
