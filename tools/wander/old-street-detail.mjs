// Surveyed fixtures from the original centre tile; never infer them from
// generic mesh/texture names in a replacement map.
const LANTERNS=new Map([
 ['Cylinder072',-2.90],['Cylinder072001',-1.90],
 ['Cylinder072002',3.50],['Cylinder072003',4.50],
]);
const center=(id,url)=>id==='center'&&url==='models/district_center.glb';
// Structural wall/rail primitives are ray blockers; paper and foliage are not.
export function oldStreetBarrier(mesh){
 const name=mesh?.material?.name??'';
 return /^(Street_M_walls_|Street_M_beams_metal$|Street_M_konbinientrance$|Street_M_storefronts_japan_01$)/.test(name);
}
function realLantern(mesh){
 const m=mesh?.material;
 return mesh?.isMesh&&LANTERNS.has(mesh.name)&&m?.name==='Street_M_storefront_traditional'&&
  m.isMeshStandardMaterial&&!m.transparent&&!m.alphaTest&&mesh.geometry?.attributes.position?.count===318;
}
export function keepStreetDetail(id,url,mesh){return center(id,url)&&realLantern(mesh);}
const smooth=v=>{const t=Math.max(0,Math.min(1,v));return t*t*(3-2*t);};
export function paperLanternOpacity(distance){
 // Only the nearest foreground softens, not the scenery across the street.
 return smooth((distance-.16)/.70);
}
export function shopWindowGlow(lightLevel){
 return .46*smooth((lightLevel-6)/25);
}
export function bindOldStreetDetail(T,id,url,root){
 if(!center(id,url)||!T.Box3||!T.Vector3)return null;
 root.updateWorldMatrix(true,true);
 const box=new T.Box3(),mid=new T.Vector3(),size=new T.Vector3(),lanterns=[],softened=[];
 let windowMesh=null,windowMaterial=null,windowSource=null;
 for(const [name,x] of LANTERNS){
  const item=root.getObjectByName(name);
  if(!realLantern(item)||!item.material.map)continue;
  box.setFromObject(item).getCenter(mid);box.getSize(size);
  if(Math.abs(mid.x-x)>.05||Math.abs(mid.y-2.91)>.05||Math.abs(mid.z-3.4)>.05||
   Math.abs(size.x-.33)>.06||Math.abs(size.y-.52)>.06||Math.abs(size.z-.33)>.06)continue;
  const source=item.material;
  const ghost=source.clone();ghost.transparent=true;ghost.depthWrite=false;
  lanterns.push({item,source,ghost,bounds:box.clone()});
 }
 const shop=root.getObjectByName('Mesh006_8');
 if(shop?.isMesh&&shop.parent?.name==='Object1284363'&&shop.material?.name==='Street_M_windows_residental'&&
    shop.material?.isMeshStandardMaterial&&shop.material.map&&shop.geometry?.attributes.position?.count===20){
  box.setFromObject(shop).getCenter(mid);box.getSize(size);
  if(Math.abs(mid.x+4.99)<.05&&Math.abs(mid.z+4.42)<.05&&Math.abs(size.x-4.13)<.07&&size.z<.02){
   windowMesh=shop;windowSource=shop.material;windowMaterial=windowSource.clone();
   windowMaterial.emissive.setHex(0xffdec1);windowMaterial.emissiveMap=windowSource.map;
   windowMaterial.emissiveIntensity=0;
   shop.material=windowMaterial;
  }
 }
 if(!lanterns.length&&!windowMesh)return null;
 return {
  setLight(level){if(windowMaterial&&Number.isFinite(level))windowMaterial.emissiveIntensity=shopWindowGlow(level);},
  beforeMainCamera(eye){
   for(const l of lanterns){
    if(!l.item.visible)continue;
    const d=l.bounds.distanceToPoint(eye);
    if(d>=.86)continue;
    const a=paperLanternOpacity(d);
    if(a<=.015)l.item.visible=false;
    else{l.ghost.opacity=a;l.item.material=l.ghost;}
    softened.push(l);
   }
  },
  afterMainCamera(){
   for(const l of softened){l.item.visible=true;l.item.material=l.source;}
   softened.length=0;
  },
  dispose(){
   this.afterMainCamera();
   for(const l of lanterns)l.ghost.dispose();
   if(windowMesh)windowMesh.material=windowSource;
   windowMaterial?.dispose(); // does not dispose the original shared texture
  },
 };
}

// In the original centre tile, the wall facing the west lamp samples the
// extruded margins of a packed atlas. Reuse the existing image digest, not
// just a filename: unknown packs and uncatalogued decodes remain untouched.
export const brickAtlas='image/jpeg:22f0673661427a1cb6264eb78375afa83ca8776a0425c8a6577777193170e55e';
const wallCorners=[821,812,824, 939,936,937, 599,570,670]; // bottom to eave
const wallPanels=[
 [560,7,4,5,5,8,7], [564,6,3,4,4,7,6],
 [686,1,2,5,5,4,1], [690,0,1,4,4,3,0],
];
export function fitWestLampWall(T,id,url,root,keys){
 if(!center(id,url)||!keys?.length)return false;
 const house=root.getObjectByName?.('Object1284833');
 const wall=house?.children?.find(o=>o.isMesh&&o.name==='Mesh017_3'&&o.material?.name==='Street_M_walls_01');
 const map=wall?.material.map,g=wall?.geometry;
 if(!map||!keys.some(([,textures,key])=>key===brickAtlas&&textures.includes(map))||
    !g?.isBufferGeometry||wall.isSkinnedMesh||wall.isInstancedMesh||g.groups.length||
    Object.keys(g.morphAttributes).length||Object.keys(g.attributes).length!==3||
    !g.index?.isBufferAttribute||g.index.count!==2196||!(g.index.array instanceof Uint16Array))return false;
 const {position,normal,uv}=g.attributes;
 for(const [a,size] of [[position,3],[normal,3],[uv,2]])
  if(!a?.isBufferAttribute||a.count!==962||a.itemSize!==size||a.normalized||!(a.array instanceof Float32Array))return false;
 for(const [face,...corners] of wallPanels)
  if(!corners.every((slot,i)=>g.index.getX(face*3+i)===wallCorners[slot]))return false;
 // Verify the original local grid and UVs. In particular, re-authored
 // maps with the same atlas and a corrected unwrap must not be remapped.
 const near=(a,b)=>Math.abs(a-b)<.001;
 for(const [slot,i] of wallCorners.entries()){
  const col=slot%3,row=Math.floor(slot/3),middle=col===1;
  if(!near(position.getX(i),-117.822)||!near(position.getZ(i),[-140.619,25.259,104.748][col])||
     !near(position.getY(i),[-.316,34.225,130.029][row]+(middle?.317:0))||
     !near(uv.getX(i),[.0529,1.18361,1.85235][col])||
     !near(uv.getY(i),[-1.91536,-2.15081,-2.80386][row]-(middle?.00216:0)))return false;
 }
 // Split only this UV seam. Adjacent bevels and upper floors share corner
 // indices; changing them in place would stretch their texture instead.
 const fixed=new T.BufferGeometry(),base=position.count;
 for(const [name,a] of Object.entries(g.attributes)){
  const size=a.itemSize,data=new Float32Array((base+wallCorners.length)*size);
  data.set(a.array);
  wallCorners.forEach((i,k)=>data.set(a.array.subarray(i*size,(i+1)*size),(base+k)*size));
  fixed.setAttribute(name,new T.BufferAttribute(data,size));
 }
 fixed.setIndex(g.index.clone());
 for(const [face,...corners] of wallPanels)
  corners.forEach((slot,i)=>fixed.index.setX(face*3+i,base+slot));
 // Isotropic scale within the intact rectangle, with room for filtering.
 wallCorners.forEach((i,k)=>fixed.attributes.uv.setXY(base+k,
  .025+(position.getZ(i)+140.619)*.0031, .895-(position.getY(i)+.316)*.0031));
 fixed.boundingBox=g.boundingBox?.clone()??null;
 fixed.boundingSphere=g.boundingSphere?.clone()??null;
 wall.geometry=fixed;
 return true;
}
