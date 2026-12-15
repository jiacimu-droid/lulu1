// Only authored outdoor chunks opt in. World bounds reject distant meshes
// before a triangle raycast, with no changes to movement or walkable terrain.
export function makeChaseOcclusion(THREE){
 const {Box3,Raycaster,Vector3}=THREE;
 if(!Box3||!Raycaster||!Vector3)return null;
 const ray=new Raycaster(),head=new Vector3(),end=new Vector3(),line=new Vector3(),sweep=new Box3(),probe=new Vector3(),hit=[],candidateIds=[],candidateNear=[];
 const near=.09,padding=.24,minEye=.055,cell=5;
 const boundary=v=>Math.floor(v/cell);
 const indexData=new WeakMap();
 const cellKey=(x,z)=>x+','+z;
 function buildGrid(meshes){
  const cells=new Map(),wide=[];
  meshes.forEach(({bounds},i)=>{
   const x0=boundary(bounds.min.x),x1=boundary(bounds.max.x),z0=boundary(bounds.min.z),z1=boundary(bounds.max.z);
   // A long building facade can overlap many cells; keep large bounds
   // once rather than duplicating them across the whole city.
   if(![x0,x1,z0,z1].every(Number.isFinite)||(x1-x0+1)*(z1-z0+1)>36){wide.push(i);return;}
   for(let z=z0;z<=z1;z++)for(let x=x0;x<=x1;x++){
    const key=cellKey(x,z),bucket=cells.get(key);
    if(bucket)bucket.push(i);else cells.set(key,[i]);
   }
  });
  return {cells,wide,seen:new Uint32Array(meshes.length),stamp:0};
 }
 const clean=m=>m&&!m.transparent&&!(m.alphaTest>.01)&&m.visible!==false;
 const makeIndex=(root,include=()=>true)=>{
  const meshes=[];
  root.updateMatrixWorld(true);
  root.traverseVisible(o=>{
   const mats=Array.isArray(o.material)?o.material:[o.material];
   if(!o.isMesh||!o.geometry||!include(o)||!mats.every(clean))return;
   o.geometry.computeBoundingBox?.();
   if(!o.geometry.boundingBox)return;
   const bounds=o.geometry.boundingBox.clone().applyMatrix4(o.matrixWorld);
   if(bounds.isEmpty()||bounds.max.y-bounds.min.y<.26)return;
   o.geometry.computeBoundingSphere?.();meshes.push({mesh:o,bounds});
  });
  ids.set(meshes,++serial);indexData.set(meshes,buildGrid(meshes));return meshes;
 };
 const key=Array(7).fill(null),position=new Vector3(),ids=new WeakMap();let clipped=false,serial=0;
 function clip(index,x,y,z,tx,ty,tz){
  if(!index?.length)return null;
  const id=ids.get(index);if(!id)return null;
  if(id===key[0]&&x===key[1]&&y===key[2]&&z===key[3]&&tx===key[4]&&ty===key[5]&&tz===key[6])return clipped?position:null;
  key[0]=id;key[1]=x;key[2]=y;key[3]=z;key[4]=tx;key[5]=ty;key[6]=tz;clipped=false;
  head.set(x,y,z);end.set(tx,ty,tz);line.subVectors(end,head);
  const d=line.length();if(d<=minEye)return null;line.multiplyScalar(1/d);
  sweep.min.copy(head).min(end);sweep.max.copy(head).max(end);
  ray.set(head,line);ray.near=near;ray.far=d;
  let first=d;
  const grid=indexData.get(index),x0=boundary(sweep.min.x),x1=boundary(sweep.max.x),
   z0=boundary(sweep.min.z),z1=boundary(sweep.max.z);
  const run=i=>{
   hit.length=0;ray.intersectObject(index[i].mesh,false,hit);
   if(hit.length&&hit[0].distance<first)first=hit[0].distance;
  };
  if(!grid||index.length<14||![x0,x1,z0,z1].every(Number.isFinite)||(x1-x0+1)*(z1-z0+1)>64){
   for(let i=0;i<index.length;i++)if(index[i].mesh.visible&&sweep.intersectsBox(index[i].bounds))run(i);
  }else{
   candidateIds.length=candidateNear.length=0;
   const consider=i=>{
    const item=index[i];
    if(!item.mesh.visible||!sweep.intersectsBox(item.bounds))return;
    let at=0;
    if(!item.bounds.containsPoint(head)){
     if(!ray.ray.intersectBox(item.bounds,probe))return;
     at=head.distanceToSquared(probe);
     if(at>(d+.0001)**2)return;
    }
    // Cast against the nearest possible blocker first so surfaces behind
    // an already hit wall never enter the expensive triangle check.
    let j=candidateIds.length;
    while(j>0&&at<candidateNear[j-1]){
     candidateIds[j]=candidateIds[j-1];candidateNear[j]=candidateNear[j-1];j--;
    }
    candidateIds[j]=i;candidateNear[j]=at;
   };
   grid.stamp=(grid.stamp+1)>>>0;
   if(!grid.stamp){grid.seen.fill(0);grid.stamp=1;}
   for(const i of grid.wide)consider(i);
   for(let z=z0;z<=z1;z++)for(let x=x0;x<=x1;x++){
    const bucket=grid.cells.get(cellKey(x,z));if(!bucket)continue;
    for(const i of bucket){
     if(grid.seen[i]===grid.stamp)continue;
     grid.seen[i]=grid.stamp;consider(i);
    }
   }
   for(let j=0;j<candidateIds.length&&candidateNear[j]<=(first+.0001)**2;j++)run(candidateIds[j]);
  }
  if(first===d)return null;
  clipped=true;
  return position.copy(head).addScaledVector(line,Math.max(minEye,first-padding));
 }
 return {makeIndex,clip};
}


// Cache a ray only for the studio's locked indoor structure, not rooms
// whose actual props can be moved. Keep original material, front/back face,
// layer and near-plane semantics; bounds only rule out impossible hits.
export function fixedRoomNearest(T,solids){
 if(!solids?.length||!T.Box3||!T.Vector3)return null;
 const bounds=[];
 for(const mesh of solids){
  if(mesh.matrixWorldAutoUpdate!==false||mesh.raycast!==T.Mesh.prototype.raycast||
     mesh.isSkinnedMesh||mesh.isInstancedMesh||mesh.isBatchedMesh||mesh.morphTargetInfluences?.length||
     !mesh.geometry?.attributes?.position)return null;
  const box=new T.Box3();
  if(mesh.geometry.boundingBox)box.copy(mesh.geometry.boundingBox);
  else box.setFromBufferAttribute(mesh.geometry.attributes.position);
  box.applyMatrix4(mesh.matrixWorld);
  if(!box||box.isEmpty()||![...box.min.toArray(),...box.max.toArray()].every(Number.isFinite))return null;
  bounds.push(box.expandByScalar(.0001));
 }
 const lastOrigin=new T.Vector3(),lastDir=new T.Vector3(),entry=new T.Vector3(),hits=[];
 let lastNear=NaN,lastFar=NaN,lastMask=NaN,cached=null;
 // The east gate has one outer skin in front of a separate solid frame.
 // Charge only that skin a minimum boom length, in this same ordered cast.
 // Still stop for every other surface, including the real frame behind it.
 let lastPost=null;
 const nearest=(raycaster,post=null)=>{
  const {ray,near,far}=raycaster,mask=raycaster.layers.mask;
  if(post===lastPost&&near===lastNear&&far===lastFar&&mask===lastMask&&lastOrigin.equals(ray.origin)&&lastDir.equals(ray.direction))return cached;
  lastOrigin.copy(ray.origin);lastDir.copy(ray.direction);lastNear=near;lastFar=far;lastMask=mask;
  lastPost=post;
  let first=Infinity,skin=Infinity;
  for(let i=0;i<solids.length;i++){
   const box=bounds[i],limit=Math.min(first,far);
   if(!box.containsPoint(ray.origin)&&(!ray.intersectBox(box,entry)||
     entry.distanceToSquared(ray.origin)>(limit+.0001)**2))continue;
   hits.length=0;raycaster.intersectObject(solids[i],false,hits);
   if(!hits.length)continue;
   if(solids[i]===post&&far>=1.18)skin=hits[0].distance;
   else first=Math.min(first,hits[0].distance);
  }
  nearest.cut=skin<first&&skin<1.18;
  first=Math.min(first,nearest.cut?1.18:skin); // minus .22 pad = .96 m
  cached=Number.isFinite(first)?first:null;
  return cached;
 };
 return nearest;
}

// Bind once, and only to the standalone, locked export. Its siblings also
// have the same material and index; neither of those alone identifies it.
export function bindEastDoorPost(T,chunk,east,solids){
 if(chunk?.id!=='metro_hall'||chunk.url!=='models/metro-hall.glb'||
    east?.chunk!=='east_candidate'||east.entrance?.id!=='east_test_0_06')return null;
 const mesh=solids.find(o=>o.name==='Box447001');
 if(!mesh?.isMesh||mesh.matrixWorldAutoUpdate!==false||
    mesh.onBeforeRender!==T.Object3D.prototype.onBeforeRender||
    mesh.onAfterRender!==T.Object3D.prototype.onAfterRender)return null;
 const g=mesh.geometry,m=mesh.material,p=g?.attributes?.position;
 if(!m?.isMeshStandardMaterial||m.name!=='Street_M_pillar_metal_metro'||m.transparent||m.alphaTest||
    m.side!==T.DoubleSide||g?.index?.count!==354||p?.count!==204||g.groups.length||
    g.drawRange.start!==0||g.drawRange.count!==Infinity||!p?.isBufferAttribute||
    !(p.array instanceof Float32Array)||!(g.index.array instanceof Uint16Array))return null;
 const known=[-.0254,0,0,0,0,.02631733,0,0,0,0,-.0254,0,152.34999,.17530,24.32,1];
 if(!known.every((n,i)=>Math.abs(n-mesh.matrixWorld.elements[i])<.00002))return null;
 const hash=a=>{
  let v=2166136261;
  for(const b of new Uint8Array(a.buffer,a.byteOffset,a.byteLength))v=Math.imul(v^b,16777619);
  return v>>>0;
 };
 if(hash(g.index.array)!==0x1d5f0a0e||hash(p.array)!==0x10115f09)return null;
 return bindEastDoorDraw(mesh);
}

// Restrict the cut to the actual normal scene draw. Shadow passes, picking,
// photo lenses and all subsequent frames see the original geometry.
export function bindEastDoorDraw(mesh){
 const g=mesh.geometry;
 let lens=null;
 mesh.onBeforeRender=(renderer,scene,camera)=>{
  if(lens&&lens===camera)g.setDrawRange(0,0);
 };
 mesh.onAfterRender=()=>{if(lens)g.setDrawRange(0,Infinity)};
 return {
  mesh,
  begin(camera){lens=camera},
  end(){if(lens){lens=null;g.setDrawRange(0,Infinity)}}
 };
}

// The west gate's two uprights share an opaque street batch with other beams.
// This is the *post-batch* signature, checked once when this fixed chunk loads.
// A different export, batching order or transform must keep its normal draw.
export function bindWestGatePost(T,id,url,root){
 if(id!=='west'||url!=='models/district_west.glb'||!root?.parent?.isScene||
    root.matrixWorldAutoUpdate!==false||!Array.isArray(root.children))return null;
 const matches=root.children.filter(o=>o.name==='StreetBatch'&&o.material?.name==='Street_M_beams_metal'&&
   o.geometry?.index?.count===9942);
 if(matches.length!==1)return null;
 const mesh=matches[0],g=mesh.geometry,m=mesh.material,p=g.attributes?.position;
 if(!mesh.isMesh||mesh.isInstancedMesh||mesh.isSkinnedMesh||mesh.matrixWorldAutoUpdate!==false||
   mesh.onBeforeRender!==T.Object3D.prototype.onBeforeRender||mesh.onAfterRender!==T.Object3D.prototype.onAfterRender||
   !m.isMeshStandardMaterial||m.transparent||m.alphaTest||m.side!==T.DoubleSide||
   !g.isBufferGeometry||g.groups.length||Object.keys(g.morphAttributes).length||
   g.drawRange.start!==0||g.drawRange.count!==Infinity||!g.index.isBufferAttribute||!(g.index.array instanceof Uint16Array)||
   !p?.isBufferAttribute||p.itemSize!==3||p.count!==5732||p.normalized||!(p.array instanceof Float32Array)||
   !mesh.matrixWorld.equals(new T.Matrix4()))return null;
 const hash=a=>{
  let v=2166136261;
  for(const b of new Uint8Array(a.buffer,a.byteOffset,a.byteLength))v=Math.imul(v^b,16777619);
  return v>>>0;
 };
 if(hash(g.index.array.subarray(-72))!==0x48a17f55||hash(p.array.subarray(-144))!==0x4fd4afa0)return null;
 return bindNearPostPair(T,mesh);
}

// The final two disjoint boxes use 36 indices each, +Z then -Z. Move the
// +Z box to the tail once on the renderer's private batch, never the GLB.
// All triangles remain present for shadows, picking and independent lenses.
export function bindNearPostPair(T,mesh){
 const g=mesh.geometry,index=g.index.clone(),end=index.count-36;
 index.array.copyWithin(end-36,end);
 index.array.set(g.index.array.subarray(end-36,end),end);
 g.setIndex(index);
 const ray=new T.Ray(),hit=new T.Vector3(),axis=new T.Vector3();
 const vertices=Array.from(index.array.subarray(end),i=>new T.Vector3().fromBufferAttribute(g.attributes.position,i));
 let lens=null;
 mesh.onBeforeRender=function(renderer,scene,camera){
  if(lens&&lens===camera)g.setDrawRange(0,end);
 };
 mesh.onAfterRender=function(){
  if(lens)g.setDrawRange(0,Infinity);
 };
 return {
  begin(camera,p,height){
   const e=camera.position;
   if(!camera.isPerspectiveCamera||camera.parent||!(camera.near>0)||
     !(p.x>-34&&p.x< -20&&Math.abs(p.z)<1.2&&Math.abs(e.x+27)<.8&&Math.abs(e.z-2.41)<.8))return;
   ray.origin.copy(e);
   ray.direction.set(p.x,p.y+height,p.z).sub(e).normalize();
   if(axis.set(0,0,-1).applyQuaternion(camera.quaternion).dot(ray.direction)<.999999)return;
   // Actual optical axis, including the eased eye and the real near plane.
   // Test only this post, never all the triangles in the batch or street.
   for(let i=0;i<36;i+=3){
    if(!ray.intersectTriangle(vertices[i],vertices[i+1],vertices[i+2],false,hit))continue;
    const d=hit.distanceToSquared(e);
    if(d>=camera.near**2&&d<.60**2){lens=camera;return}
   }
  },
  end(){
   if(lens){g.setDrawRange(0,Infinity);lens=null}
  },
 };
}
