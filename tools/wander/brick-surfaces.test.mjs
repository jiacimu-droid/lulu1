import {test} from 'node:test';
import assert from 'node:assert/strict';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {fitBrickColumn,fitBrickPlanes,fitBrickSurfaces,stationBrickImages} from './brick-surfaces.mjs';
import {brickAtlas} from './old-street-detail.mjs';

function sample(points,uv,index){
 const g=new T.BufferGeometry();
 g.setAttribute('position',new T.Float32BufferAttribute(points,3));
 g.setAttribute('normal',new T.Float32BufferAttribute(points.map((_,i)=>i%3===2?1:0),3));
 g.setAttribute('uv',new T.Float32BufferAttribute(uv,2));
 g.setIndex(index);g.computeBoundingBox();g.computeBoundingSphere();
 return g;
}
function sameShape(before,after){
 assert.equal(after.index.count,before.index.count);
 assert.deepEqual(after.boundingBox,before.boundingBox);
 assert.deepEqual(after.boundingSphere,before.boundingSphere);
 for(let i=0;i<after.index.count;i++){
  const a=before.index.getX(i),b=after.index.getX(i);
  for(const k of ['position','normal'])for(const axis of ['getX','getY','getZ'])
   assert.equal(before.attributes[k][axis](a),after.attributes[k][axis](b));
  const uv=after.attributes.uv;
  assert.ok(uv.getX(b)>.02&&uv.getX(b)<.8&&uv.getY(b)>.45&&uv.getY(b)<.98);
 }
}
test('shop walls: keep coplanar joins, split corners, preserve the donor and shared trim',()=>{
 const pts=[0,0,0,210,0,0,210,130.03,0,0,130.03,0,210,270,0,0,270,0,210,0,240,210,130.03,240];
 const g=sample(pts,Array(16).fill(.7),[0,1,2,2,3,0,3,2,4,4,5,3,1,6,7,7,2,1,0,1,7]);
 const original=g.clone(),fixed=fitBrickPlanes(T,g,[[0,2],[4]],.0031);
 sameShape(g,fixed);
 assert.deepEqual(g.index.array,original.index.array);
 for(const k in g.attributes)assert.deepEqual(g.attributes[k].array,original.attributes[k].array);
 assert.equal(fixed.attributes.position.count,8+6+4);
 const ix=fixed.index.array,uv=fixed.attributes.uv;
 assert.equal(ix[2],ix[7]);assert.equal(ix[4],ix[6]); // two storeys, one edge
 assert.notEqual(ix[1],ix[12]);assert.equal(uv.getY(ix[1]),uv.getY(ix[12]));
 assert.equal(uv.getY(ix[2]),uv.getY(ix[16]));assert.equal(uv.getX(ix[2]),uv.getX(ix[8]));
 assert.deepEqual([...ix.slice(-3)],[0,1,7]); // untouched trim uses original indices
 assert.equal(uv.getX(0),g.attributes.uv.getX(0));
});

function ring(){
 const p=[],uv=[],indices=[];
 for(let i=0;i<=32;i++){
  const a=i*Math.PI/16;
  for(const j of [0,1]){
   p.push(Math.cos(a),j,Math.sin(a));
   uv.push(.00827636+(1.56199718-.00827636)*i/32,j?.09122878:1);
  }
  if(i){const k=i*2;indices.push(k-2,k-1,k,k,k-1,k+1);}
 }
 return sample(p,uv,indices);
}
test('station: half-turn has no pinch and both ends of a lap meet at the same grout phase',()=>{
 const g=ring(),saved=g.clone(),fixed=fitBrickColumn(g);
 sameShape(g,fixed);
 assert.deepEqual(g.attributes.uv.array,saved.attributes.uv.array);
 assert.deepEqual(fixed.index.array,g.index.array);
 const uv=fixed.attributes.uv;
 assert.equal(uv.count,66);
 for(const y of [0,1]){
  assert.equal(uv.getY(y),uv.getY(64+y));
  assert.ok(Math.abs((uv.getX(64+y)-uv.getX(y))*1024-768)<.001);
  for(let i=y;i<64;i+=2)assert.ok(Math.abs((uv.getX(i+2)-uv.getX(i))*1024-24)<.001);
 }
});

test('same names and counts are not evidence: skip replacement models, unknown images and altered UVs',()=>{
 const root=new T.Group(),post=new T.Group(),map=new T.Texture({}),g=ring();
 map.flipY=false;post.name='Object1284493';root.add(post);
 const mesh=new T.Mesh(g,new T.MeshStandardMaterial({map}));post.add(mesh);mesh.material.name='Street_M_walls_01';
 const id='metro_hall',path='models/metro-hall.glb',images=new Set([map.image,{}]);
 const keys=[[map.image,[map],brickAtlas]];
 assert.deepEqual([...stationBrickImages(id,path,root,images)],[map.image]);assert.equal(images.size,2);
 assert.equal(stationBrickImages(id,'custom.glb',root,images),null);
 assert.equal(stationBrickImages(id,path,root,new Set()),null);
 assert.equal(stationBrickImages('center',path,root,images),null);
 for(const k of [keys,null,[],[[map.image,[map],'image/jpeg:unknown']]])
  assert.equal(fitBrickSurfaces(T,id,path,root,k),0);
 assert.equal(fitBrickSurfaces(T,id,'custom.glb',root,keys),0);
 assert.equal(fitBrickSurfaces(T,'east_candidate','models/district_east.glb',root,keys),0);
 assert.equal(mesh.geometry,g);assert.equal(mesh.material.map,map);
});
