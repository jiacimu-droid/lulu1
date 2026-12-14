import {brickAtlas} from './old-street-detail.mjs';

// The three authored shop variants and the station posts sample the padding
// ABOVE the brick island. No guessing from a material name on other packs.
// These are first triangle numbers of verified, planar two-triangle panels.
// Local wall order: front, right, left. Omit the recessed shop, door reveals,
// curved trim and roof; the short variant also has a separate plinth mesh.
const walls=[[2,30,44,320,446],[4,8,36,46,50,322,326,448,452],[6,10,38,48,52,324,328,450,454]];
const shops={
 Object1284783:{vertices:437,faces:492,signature:0x90641bcb,scale:.00275,baseV:.87,plinth:true},
 Object1284833:{vertices:962,faces:732,signature:0x457b14b1,scale:.0031,offset:236},
 Box54932566:{vertices:966,faces:732,signature:0x1080b9c6,scale:.003},
};
// Centre has already had its west-lamp return fixed. Keep all eight faces.
const lamp={...shops.Object1284833,vertices:971,signature:0xad6d4d1d,keepLamp:true};
const column={vertices:66,faces:64,signature:0xaf1687d3};
const columnNode=/^Object1284493(?:00[1-5])?$/;
const station=(id,url)=>id==='metro_hall'&&url==='models/metro-hall.glb';
const brick=m=>m?.isMeshStandardMaterial&&m.name==='Street_M_walls_01'&&m.map?.isTexture;

// The station does not participate in district image pooling. Hash just its
// one candidate image using the existing loader, without changing ownership.
export function stationBrickImages(id,url,root,images){
 if(!station(id,url)||!images)return null;
 const post=root?.getObjectByName?.('Object1284493');
 const face=post?.children?.find(o=>brick(o.material));
 const image=face?.material.map.image;
 return image&&images.has(image)?new Set([image]):null;
}

// Cheap per-load layout check on the small, named primitives, in addition
// to the SHA-256 of the original image. Re-authored unwraps are left alone.
function fingerprint(g){
 let hash=2166136261;
 for(const a of [g.index,g.attributes.position,g.attributes.normal,g.attributes.uv]){
  const x=a.array;
  for(const word of x instanceof Float32Array?new Uint32Array(x.buffer,x.byteOffset,x.length):x)
   hash=Math.imul(hash^word,16777619);
 }
 return hash>>>0;
}
function matches(mesh,spec,keys){
 const g=mesh.geometry,map=mesh.material.map;
 if(mesh.isInstancedMesh||mesh.isSkinnedMesh||!g?.isBufferGeometry||
    g.groups.length||Object.keys(g.morphAttributes).length||Object.keys(g.attributes).length!==3||
    !g.index?.isBufferAttribute||!(g.index.array instanceof Uint16Array)||g.index.count!==spec.faces*3||
    map.channel!==0||map.flipY||!map.matrixAutoUpdate||map.rotation!==0||
    map.offset.x!==0||map.offset.y!==0||map.repeat.x!==1||map.repeat.y!==1||
    !keys.some(([,textures,key])=>key===brickAtlas&&textures.includes(map)))return false;
 for(const name of ['position','normal','uv']){
  const a=g.attributes[name];
  if(!a?.isBufferAttribute||a.count!==spec.vertices||a.itemSize!==(name==='uv'?2:3)||
     a.normalized||!(a.array instanceof Float32Array))return false;
 }
 return fingerprint(g)===spec.signature;
}

// The cylinder is already unwrapped monotonically with two vertices at the
// seam on each ring. Keep those; map one lap to nine complete grout pitches
// (9 x 85 1/3 texels). A planar projection here would pinch at both sides.
export function fitBrickColumn(g){
 const fixed=g.clone(),uv=fixed.attributes.uv;
 for(let i=0;i<uv.count;i++){
  const u=(uv.getX(i)-.00827636)/(1.56199718-.00827636);
  const v=(uv.getY(i)-.09122878)/(1-.09122878);
  uv.setXY(i,(26+768*u)/1024,(481+449*v)/1024);
 }
 return fixed;
}

export function fitBrickPlanes(T,g,planes,scale,baseV=.895){
 // One coordinate per original corner per plane, not per triangle. Fold at
 // the existing horizontal storey break, away from the atlas padding. Both
 // sides of every shared edge therefore have identical mortar coordinates.
 const p=g.attributes.position,base=p.count,copies=[],indices=g.index.clone();
 for(const [axis,faces] of planes.entries()){
  const corners=new Map();
  let min=Infinity;
  for(const face of faces)for(let j=face*3;j<face*3+6;j++){
   const i=g.index.getX(j);
   if(!corners.has(i)){
    const u=axis===0?-p.getX(i):axis===1?-p.getZ(i):p.getZ(i);
    min=Math.min(min,u);
    corners.set(i,copies.length);copies.push({i,u});
   }
   indices.setX(j,base+corners.get(i));
  }
  for(const k of corners.values()){
   const c=copies[k],y=p.getY(c.i);
   c.u=.025+(c.u-min)*scale;
   c.v=baseV-((y>130.5?2*130.029-y:y)+.316)*scale;
  }
 }
 // Trim and bevels share source indices, as do the distant donor houses.
 // Give only the selected surfaces their own UVs, preserving all normals.
 const fixed=new T.BufferGeometry();
 for(const [name,a] of Object.entries(g.attributes)){
  const size=a.itemSize,data=new Float32Array((base+copies.length)*size);
  data.set(a.array);
  copies.forEach(({i,u,v},j)=>{
   const dst=(base+j)*size;
   if(name==='uv'){data[dst]=u;data[dst+1]=v;}
   else data.set(a.array.subarray(i*size,(i+1)*size),dst);
  });
  fixed.setAttribute(name,new T.BufferAttribute(data,size));
 }
 fixed.setIndex(indices);
 fixed.boundingBox=g.boundingBox?.clone()??null;fixed.boundingSphere=g.boundingSphere?.clone()??null;
 return fixed;
}

export function fitBrickSurfaces(T,id,url,root,keys){
 if(!keys?.length)return 0;
 const metro=station(id,url);
 if(!metro&&(!['center','west','east'].includes(id)||url!=='models/district_'+id+'.glb'))return 0;
 let changed=0;
 root.traverse(mesh=>{
  if(!mesh.isMesh||!brick(mesh.material))return;
  const node=mesh.parent?.name;
  const spec=metro?(columnNode.test(node)?column:null):
   id==='center'&&node==='Object1284833'?lamp:Object.hasOwn(shops,node)?shops[node]:null;
  if(!spec||!matches(mesh,spec,keys))return;
  const g=mesh.geometry;
  if(metro)mesh.geometry=fitBrickColumn(g);
  else{
   const planes=walls.map((list,side)=>list.filter(i=>
    !(spec.plinth&&i>=446)&&!(spec.keepLamp&&side===2&&i>=320)).map(i=>i+(spec.offset??0)));
   mesh.geometry=fitBrickPlanes(T,g,planes,spec.scale,spec.baseV);
  }
  changed++;
 });
 return changed;
}
