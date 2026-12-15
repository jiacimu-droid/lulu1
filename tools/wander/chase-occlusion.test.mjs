import assert from 'node:assert/strict';
import test from 'node:test';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {makeChaseOcclusion,fixedRoomNearest,bindWestGatePost,bindNearPostPair,bindEastDoorPost,bindEastDoorDraw} from './chase-occlusion.mjs';
const mesh=(shape,x,y,z,opts={})=>{const a=new T.Mesh(new T.BoxGeometry(...shape),new T.MeshBasicMaterial(opts));a.position.set(x,y,z);return a;};

test('camera stops on player side of surveyed opaque wall and expands after the wall',()=>{
 const scene=new T.Group();scene.add(mesh([5,3,.2],0,1.5,2),mesh([8,.1,8],0,-.05,0),mesh([5,2,.05],0,1,1,{transparent:true}));
 const camera=makeChaseOcclusion(T),index=camera.makeIndex(scene);
 assert.equal(index.length,1);
 const hit=camera.clip(index,0,1.25,0,0,1.25,5);
 assert(hit&&Math.abs(hit.z-1.66)<.0001);
 assert.equal(camera.clip(index,0,1.25,0,0,1.25,-4),null);
});
test('a very near wall never pushes the eye through; invisible meshes are ignored',()=>{
 const scene=new T.Group(),wall=mesh([3,3,.15],0,1.5,.21);scene.add(wall);
 const camera=makeChaseOcclusion(T),index=camera.makeIndex(scene);
 const hit=camera.clip(index,0,1.3,0,0,1.3,4);
 assert(hit&&hit.z<.134);
 wall.visible=false;
 assert.equal(camera.clip(index,0,1.3,0,0,1.3,5),null);
});
test('camera index respects authored transforms and transparent foliage',()=>{
 const room=new T.Group();room.rotation.y=Math.PI/2;room.add(mesh([4,3,.15],0,1.5,2),mesh([4,3,.15],0,1.5,1,{alphaTest:.3}));
 const camera=makeChaseOcclusion(T),index=camera.makeIndex(room);
 assert.equal(index.length,1);
 const hit=camera.clip(index,0,1,0,4,1,0);
 assert(hit&&hit.x>1.6&&hit.x<1.8);
});

test('camera tests only overlapping spatial buckets without changing effective near-wall stop',()=>{
 const scene=new T.Group();
 scene.add(mesh([8,3,.2],0,1.5,2));
 for(let z=0;z<24;z++)for(let x=0;x<20;x++)scene.add(mesh([1,3,1],30+x*3,1.5,30+z*3));
 // An oversized facade is indexed once, but still blocks exactly when hit.
 scene.add(mesh([100,3,.2],0,1.5,-8));
 const camera=makeChaseOcclusion(T),index=camera.makeIndex(scene);
 const prototype=T.Box3.prototype,previous=prototype.intersectsBox;
 let tested=0;
 prototype.intersectsBox=function(box){tested++;return previous.call(this,box);};
 try{
  const front=camera.clip(index,0,1.2,0,0,1.2,5);
  assert(front&&Math.abs(front.z-1.66)<1e-4);
  const back=camera.clip(index,0,1.2,0,0,1.2,-12);
  assert(back&&Math.abs(back.z+7.66)<1e-4);
  assert(tested<12,'two camera queries should not scan '+index.length+' distant bounds');
 }finally{prototype.intersectsBox=previous;}
});

test('fixed room preserves precise nearest triangle and near/far clipping, caches only a repeated sight line',()=>{
 const scene=new T.Group(),top=mesh([6,.06,3],0,1.85,-1.9,{side:T.DoubleSide});
 const back=mesh([6,3,.12],0,1.6,-2.9),side=mesh([.15,3,3],.53,1.5,-.4),far=mesh([.8,3,.1],1,1.6,-40);
 const items=[top,back,far,side];scene.add(...items);scene.updateMatrixWorld(true);
 assert.equal(fixedRoomNearest(T,items),null);
 for(const item of items)item.matrixWorldAutoUpdate=false;
 const query=fixedRoomNearest(T,items),raycaster=new T.Raycaster();
 const origin=new T.Vector3(0,1.6,0);
 const cast=(x,y,z,near,range)=>{
   raycaster.set(origin,new T.Vector3(x,y,z).normalize());raycaster.near=near;raycaster.far=range;
   const exact=raycaster.intersectObjects(items,false)[0]?.distance??null;
   assert.equal(query(raycaster),exact);
   assert.equal(query(raycaster),exact);
   return exact;
 };
 assert(cast(0,0,-1,.12,4)>2);
 assert.equal(cast(0,0,-1,.12,1),null);
 assert(cast(.9,0,-1,.12,4)<2);
 assert.equal(cast(-1,0,0,.12,12),null);
 assert.equal(cast(0,0,-1,3,4),null);
});

// Synthetic paired boxes only. The private street mesh is never a test asset.
function gate(){
 const posts=[2.411,-2.416].map(z=>new T.BoxGeometry(.224,3.107,.281).translate(-27,1.564,z));
 const g=new T.BufferGeometry();
 g.setAttribute('position',new T.Float32BufferAttribute(posts.flatMap(b=>[...b.attributes.position.array]),3));
 g.setIndex(posts.flatMap((b,i)=>[...b.index.array].map(j=>j+i*24)));
 const o=new T.Mesh(g,new T.MeshStandardMaterial({side:T.DoubleSide})),src=g.index;
 const mask=bindNearPostPair(T,o),actor={x:-23,y:.055,z:0};
 function chase(x=-23,yaw=-1.02,pitch=.37,range=5.05){
  const c=new T.PerspectiveCamera(49,2,.10,135);
  c.position.set(x+range*Math.sin(yaw)*Math.cos(pitch),1.285+range*Math.sin(pitch),range*Math.cos(yaw)*Math.cos(pitch));
  c.lookAt(x,1.285,0);return c;
 }
 const draw=c=>{o.onBeforeRender(null,null,c);const n=g.drawRange.count;o.onAfterRender(null,null,c);return n};
 return {g,o,src,mask,actor,chase,draw};
}

test('west gate: only the +Z post crossed by the normal near lens is clipped; the other post and shadow stay whole',()=>{
 const {g,o,src,mask,actor,chase,draw}=gate();
 const camera=chase();
 assert.deepEqual([...g.index.array],[...src.array.slice(36),...src.array.slice(0,36)]);
 assert(g.index!==src);
 const ray=new T.Raycaster(camera.position,camera.getWorldDirection(new T.Vector3()),camera.near,5);
 const hits=ray.intersectObject(o);
 assert.equal(hits.length,1);
 assert(hits[0].distance>.15&&hits[0].distance<.16);
 mask.begin(camera,actor,1.23);
 o.onBeforeShadow();
 assert.equal(g.drawRange.count,Infinity);
 assert.equal(draw(camera.clone()),Infinity);
 assert.equal(draw(camera),36);
 assert.equal(g.drawRange.count,Infinity);
 assert.equal(ray.intersectObject(o)[0].distance,hits[0].distance);
 assert.equal(o.visible,true);assert.equal(o.material.transparent,false);
 mask.end();assert.equal(draw(camera),Infinity);
});

test('west gate: near-plane, turn, zoom, opposite post, distant through-view and off-axis lenses remain uncut',()=>{
 const {g,o,mask,actor,chase,draw}=gate();
 const clipped=chase();clipped.near=.17;
 const lens=chase();lens.lookAt(-23,1.285,2);
 for(const c of [clipped,lens,chase(-23,-1.57),chase(-23,-1.02,.37,3),chase(-23,-Math.PI+1.02),chase(-23,-1.02,.37,6.5)]){
  mask.begin(c,actor,1.23);
  assert.equal(draw(c),Infinity);mask.end();
 }
 const c=chase();
 mask.begin(c,actor,1.23);
 o.onBeforeRender(null,null,c);
 assert.equal(g.drawRange.count,36);
 mask.end(); // renderer threw before onAfterRender
 assert.equal(g.drawRange.count,Infinity);
 assert.equal(draw(c),Infinity);
});

test('west gate: an eased eye on entry and repeated turns can reacquire the same exact post without changing movement',()=>{
 const {mask,actor,chase,draw}=gate();
 const p={...actor,x:-23.2},before={...p};
 const inSight=chase(p.x),clear=chase(p.x,-1.57);
 const m=inSight.matrix.clone();
 for(let i=0;i<4;i++){
  for(const c of [inSight,clear]){
   mask.begin(c,p,1.23);
   assert.equal(draw(c),c===inSight?36:Infinity);
   mask.end();
  }
 }
 assert.deepEqual(p,before);assert(inSight.matrix.equals(m));
});

test('west gate: a lookalike or alternate pack never binds from the name or count',()=>{
 const scene=new T.Scene(),root=new T.Group(),g=new T.BufferGeometry();
 scene.add(root);
 const m=new T.MeshStandardMaterial({side:T.DoubleSide});m.name='Street_M_beams_metal';
 const o=new T.Mesh(g,m);o.name='StreetBatch';root.add(o);
 g.setIndex(new T.BufferAttribute(new Uint16Array(9942),1));
 g.setAttribute('position',new T.BufferAttribute(new Float32Array(5732*3),3));
 const src=g.index;
 root.matrixWorldAutoUpdate=o.matrixWorldAutoUpdate=false;
 assert.equal(bindWestGatePost(T,'east','models/district_west.glb',root),null);
 assert.equal(bindWestGatePost(T,'west','models/custom.glb',root),null);
 assert.equal(bindWestGatePost(T,'west','models/district_west.glb',root),null);
 assert.equal(g.index,src);assert.equal(o.onBeforeRender,T.Object3D.prototype.onBeforeRender);
});

// No licensed geometry in fixtures. These two independent surfaces model the
// near outer post and the inner jamb, which must still stop the camera.
function eastRay(frameZ,postZ=.7,reversed=false){
 const post=mesh([1,3,.2],0,1,-postZ),frame=mesh([1,3,.2],0,1,-frameZ);
 const walls=reversed?[frame,post]:[post,frame];
 for(const o of walls){o.updateMatrixWorld(true);o.matrixWorldAutoUpdate=false;}
 const ray=new T.Raycaster(new T.Vector3(0,1,0),new T.Vector3(0,0,-1),.12,4.2);
 const near=fixedRoomNearest(T,walls);
 const hit=o=>ray.intersectObject(o)[0].distance;
 return {post,frame,near,hit,ray};
}
test('east opening: only an eligible near post may give the normal lens room, never the next solid',()=>{
 for(const reversed of [false,true]){
  for(const z of [1.1,1.5]){
   const {post,frame,near,hit,ray}=eastRay(z,.7,reversed);
   assert.equal(near(ray),hit(post));assert.equal(near.cut,false);
   assert.equal(near(ray,post),Math.min(1.18,hit(frame)));
   assert.equal(near.cut,true);
   assert.equal(near(ray,post),Math.min(1.18,hit(frame)));
   assert.equal(near.cut,true);
   // Identical sight line, but the user switched camera context.
   assert.equal(near(ray),hit(post));assert.equal(near.cut,false);
   assert.equal(near(ray,post),Math.min(1.18,hit(frame)));assert.equal(near.cut,true);
   ray.far=1.1;
   assert.equal(near(ray,post),hit(post));assert.equal(near.cut,false);
   ray.far=4.2;ray.near=.9;
   assert.equal(near(ray,post),hit(frame));assert.equal(near.cut,false);
   ray.near=.12;ray.layers.set(2);
   assert.equal(near(ray,post),null);assert.equal(near.cut,false);
   ray.layers.set(0);ray.ray.direction.z=1;
   assert.equal(near(ray,post),null);assert.equal(near.cut,false);
  }
 }
});
test('east opening: nearer and coincident walls win, an ordinary distant post never retracts',()=>{
 for(const [z,p] of [[.5,.7],[.7,.7],[3,2]])for(const reversed of [false,true]){
  const {post,frame,near,hit,ray}=eastRay(z,p,reversed);
  assert.equal(near(ray,post),Math.min(hit(frame),hit(post)));
  assert.equal(near.cut,false);
 }
});
test('east post: draw cut only affects the active lens, survives a failed draw and preserves picking',()=>{
 const {post,ray,hit}=eastRay(1.35),g=post.geometry,idx=g.index,material=post.material;
 const active=new T.PerspectiveCamera(),photo=active.clone(),d=hit(post);
 const mask=bindEastDoorDraw(post);
 const draw=(cam,count)=>{
  post.onBeforeRender(null,null,cam);assert.equal(g.drawRange.count,count);
  post.onAfterRender(null,null,cam);assert.equal(g.drawRange.count,Infinity);
 };
 draw(active,Infinity);
 mask.begin(active);post.onBeforeShadow();assert.equal(g.drawRange.count,Infinity);
 draw(photo,Infinity);draw(active,0);assert.equal(hit(post),d);mask.end();
 mask.begin(active);
 try{post.onBeforeRender(null,null,active);assert.equal(g.drawRange.count,0);}
 finally{mask.end();} // renderer aborted without calling onAfterRender
 assert.equal(g.drawRange.count,Infinity);draw(active,Infinity);
 assert.equal(hit(post),d);assert.equal(g.index,idx);assert.equal(post.material,material);
});
test('east post: pack, pose, topology and identity must agree before a cut can be bound',()=>{
 const c={id:'metro_hall',url:'models/metro-hall.glb'};
 const east={chunk:'east_candidate',entrance:{id:'east_test_0_06'}};
 const g=new T.BufferGeometry(),m=new T.MeshStandardMaterial({side:T.DoubleSide});
 m.name='Street_M_pillar_metal_metro';
 const o=new T.Mesh(g,m);o.name='Box447001';o.matrixWorldAutoUpdate=false;
 g.setAttribute('position',new T.BufferAttribute(new Float32Array(204*3),3));
 g.setIndex(new T.BufferAttribute(new Uint16Array(354),1));
 o.matrixWorld.fromArray([-.0254,0,0,0,0,.02631733,0,0,0,0,-.0254,0,152.34999,.17530,24.32,1]);
 assert.equal(bindEastDoorPost(T,{...c,url:'models/custom.glb'},east,[o]),null);
 assert.equal(bindEastDoorPost(T,c,null,[o]),null);
 // Same name, topology, material and transform. The actual bytes differ.
 assert.equal(bindEastDoorPost(T,c,east,[o]),null);
 assert.equal(o.onBeforeRender,T.Object3D.prototype.onBeforeRender);
 assert.equal(o.onAfterRender,T.Object3D.prototype.onAfterRender);
});
