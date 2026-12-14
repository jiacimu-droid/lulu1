import {test} from 'node:test';
import assert from 'node:assert/strict';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {fitWestLampWall,oldStreetBarrier} from './old-street-detail.mjs';

const digest='image/jpeg:22f0673661427a1cb6264eb78375afa83ca8776a0425c8a6577777193170e55e';
const path='models/district_center.glb';
function fixture(){
 const root=new T.Group(),house=new T.Group(),mesh=new T.BufferGeometry(),map=new T.Texture();
 const wall=new T.Mesh(mesh,new T.MeshStandardMaterial({map}));
 root.add(house);house.add(wall);house.name='Object1284833';wall.name='Mesh017_3';
 wall.material.name='Street_M_walls_01';
 // A synthetic, sparse grid; neighbouring triangles also use the corners.
 const p=new T.Float32BufferAttribute(new Float32Array(962*3),3);
 const n=new T.Float32BufferAttribute(new Float32Array(962*3),3);
 const u=new T.Float32BufferAttribute(new Float32Array(962*2),2);
 const ix=new Uint16Array(2196);
 const vertices=[[821,812,824],[939,936,937],[599,570,670]];
 vertices.forEach((line,y)=>line.forEach((i,x)=>{
  p.setXYZ(i,-117.822,[-.316,34.225,130.029][y]+(x===1?.317:0),[-140.619,25.259,104.748][x]);
  n.setXYZ(i,-.98,0,(x-1)*.16);
  u.setXY(i,[.0529,1.18361,1.85235][x],[-1.91536,-2.15081,-2.80386][y]-(x===1?.00216:0));
 }));
 ix.set([599,603,601],472*3);ix.set([939,599,597],581*3);
 ix.set([570,936,937,937,670,570],560*3);ix.set([599,939,936,936,570,599],564*3);
 ix.set([812,824,937,937,936,812],686*3);ix.set([821,812,936,936,939,821],690*3);
 mesh.setAttribute('position',p).setAttribute('normal',n).setAttribute('uv',u);
 mesh.setIndex(new T.BufferAttribute(ix,1));mesh.computeBoundingBox();mesh.computeBoundingSphere();
 return {root,wall,mesh,map,keys:[[{},[map],digest]]};
}
const apply=f=>fitWestLampWall(T,'center',path,f.root,f.keys);
test('west lamp: only the eight visible wall faces change UV, not bounds, contact, donor or neighbours',()=>{
 const f=fixture(),g=f.mesh,donor=f.wall.clone(),material=f.wall.material;
 const original=g.clone();
 assert.equal(apply(f),true);
 const fixed=f.wall.geometry;
 assert.equal(donor.geometry,g);assert.notEqual(g,fixed);assert.equal(f.wall.material,material);
 assert.equal(oldStreetBarrier(f.wall),true);assert.equal(f.root.children.length,1);
 assert.equal(fixed.index.count,g.index.count);assert.equal(fixed.attributes.position.count-g.attributes.position.count,9);
 assert.deepEqual(g.index.array,original.index.array);
 for(const name in g.attributes)assert.deepEqual(g.attributes[name].array,original.attributes[name].array);
 assert.deepEqual(g.boundingSphere,fixed.boundingSphere);assert.deepEqual(g.boundingBox,fixed.boundingBox);
 const faces=new Set([560,561,564,565,686,687,690,691]),unique=new Set();
 for(let i=0;i<fixed.index.count;i++){
  const j=fixed.index.getX(i),k=g.index.getX(i);
  for(const name of ['position','normal'])
   assert.deepEqual(new T.Vector3().fromBufferAttribute(fixed.attributes[name],j),
    new T.Vector3().fromBufferAttribute(g.attributes[name],k));
  const u=fixed.attributes.uv.getX(j),v=fixed.attributes.uv.getY(j);
  if(!faces.has(Math.floor(i/3))){
   assert.equal(j,k);assert.equal(u,g.attributes.uv.getX(k));assert.equal(v,g.attributes.uv.getY(k));
  }else{
   unique.add(j);assert.ok(u>.02&&u<.79&&v>.47&&v<.90);
  }
 }
 assert.equal(unique.size,9);assert.equal(apply(f),false);assert.equal(f.wall.geometry,fixed);
});
test('west lamp: unknown texture, unsupported decode, changed topology or custom unwrap must not change any UV',()=>{
 for(const mutate of [
  f=>f.keys=null,f=>f.keys[0][2]='image/jpeg:other',f=>f.keys[0][1]=[new T.Texture()],
  f=>f.wall.parent.name='other',f=>f.wall.name='other',f=>f.wall.material.name='other',
  f=>f.mesh.index.setX(564*3,602),f=>f.mesh.attributes.uv.setX(570,.42),
  f=>f.mesh.attributes.position.setY(599,700),f=>f.mesh.addGroup(0,3),
  f=>f.mesh.setAttribute('uv1',f.mesh.attributes.uv),f=>f.mesh.deleteAttribute('normal'),
 ]){
  const f=fixture();mutate(f);const before=f.mesh.attributes.uv.array.slice();
  assert.equal(apply(f),false);assert.equal(f.wall.geometry,f.mesh);assert.deepEqual(f.mesh.attributes.uv.array,before);
 }
 const f=fixture();
 assert.equal(fitWestLampWall(T,'west',path,f.root,f.keys),false);
 assert.equal(fitWestLampWall(T,'center','custom.glb',f.root,f.keys),false);
});
