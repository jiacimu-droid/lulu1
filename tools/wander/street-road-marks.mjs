// The current south junction export has two invalid *decal* quads: their
// source material has no base image and they draw as opaque tan rectangles.
// An authored white marking or a user pack with real decal artwork must stay.
const original=Object.freeze([
 {name:'Plane058',pos:[78.15,0,-.46]},
 {name:'Plane058.001',pos:[77.88,-.04,10.81]},
]);
const near=(a,b)=>Number.isFinite(a)&&Math.abs(a-b)<.002;
export function hideBlankJunctionDecals(id,url,gltf){
 const root=gltf?.scene,p=gltf?.parser;
 if(id!=='next_street_join'||url!=='models/new_street_join.glb'||!p?.json||!p.associations||!root?.isGroup)return 0;
 const hits=new Map();let duplicate=false;
 for(const o of root.children){
  if(!o.isMesh||o.isInstancedMesh||o.isSkinnedMesh)continue;
  const def=p.json.nodes?.[p.associations.get(o)?.nodes];
  const sign=original.find(s=>s.name===def?.name);
  if(!sign)continue;
  const entry=p.json.meshes?.[def.mesh]?.primitives;
  const mat=entry?.length===1?p.json.materials?.[entry[0].material]:null;
  const brdf=mat?.pbrMetallicRoughness,m=o.material,g=o.geometry;
  if(!brdf||brdf.baseColorTexture||mat.alphaMode&&mat.alphaMode!=='OPAQUE'||mat.extensions||
     !brdf.baseColorFactor||![.61,.55,.42,1].every((v,i)=>near(brdf.baseColorFactor[i],v))||
     !m?.isMeshStandardMaterial||m.name!=='Street_M_road_decals'||m.map||m.alphaMap||m.emissiveMap||
     m.transparent||m.alphaTest||m.opacity!==1||!['x','y','z'].every((k,i)=>near(o.position[k],sign.pos[i]))||
     g?.attributes?.position?.count!==4||g?.attributes?.uv?.count!==4||g?.index?.count!==6)continue;
  g.computeBoundingBox();
  if(!near(g.boundingBox.min.y,g.boundingBox.max.y)||g.boundingBox.max.x-g.boundingBox.min.x<30||
      g.boundingBox.max.z-g.boundingBox.min.z<30)continue;
  if(hits.has(sign.name))duplicate=true;
  hits.set(sign.name,o);
 }
 if(duplicate||hits.size!==original.length)return 0;
 let changed=0;
 for(const o of hits.values())if(o.visible){o.visible=false;changed++;}
 return changed;
}

// Separate authored footprint at the tofu shop, not the junction fallback.
// Only one foreground decal is proven visible here. Do not touch the two
// matching materials in the west service lane, or reveal a missing road.
const tofuBlank=[99.69224,105.20776,.00310,49.34224,54.85776];
const tofuRoad=[86.45,125.45,-.005,39.7,70.7];
function flatWorldQuad(T,mesh,bounds){
 const g=mesh.geometry,a=g?.attributes?.position,i=g?.index;
 if(a?.count!==4||a.itemSize!==3||i?.count!==6)return false;
 const [x0,x1,y,z0,z1]=bounds,v=new T.Vector3(),codes=[];
 for(let j=0;j<4;j++){
  v.fromBufferAttribute(a,j).applyMatrix4(mesh.matrixWorld);
  if(!near(v.y,y)||!(near(v.x,x0)||near(v.x,x1))||!(near(v.z,z0)||near(v.z,z1)))return false;
  codes.push((near(v.x,x1)?1:0)|(near(v.z,z1)?2:0));
 }
 if(new Set(codes).size!==4)return false;
 const tris=[0,3].map(k=>[i.getX(k),i.getX(k+1),i.getX(k+2)]);
 if(tris.some(t=>new Set(t).size!==3||!t.every(j=>Number.isInteger(j)&&j>=0&&j<4)))return false;
 const common=tris[0].filter(j=>tris[1].includes(j));
 return common.length===2&&(codes[common[0]]^codes[common[1]])===3;
}
export function hideBlankTofuForegroundDecal(T,id,url,gltf){
 const p=gltf?.parser,root=gltf?.scene;
 if(id!=='tofu'||url!=='models/tofu-game-space.glb'||!root?.parent?.isScene||!p?.json||!p.associations)return false;
 const hits=new Map();let duplicate=false;
 root.traverse(o=>{
  if(!o.isMesh||o.isInstancedMesh||o.isSkinnedMesh)return;
  const def=p.json.nodes?.[p.associations.get(o)?.nodes];
  if(!['Plane058.002','Original asphalt ground (section)'].includes(def?.name))return;
  if(hits.has(def.name))duplicate=true;
  const entry=p.json.meshes?.[def.mesh]?.primitives;
  const raw=entry?.length===1?p.json.materials?.[entry[0].material]:null;
  if(raw)hits.set(def.name,{o,raw});
 });
 if(duplicate||hits.size!==2)return false;
 const {o:decal,raw}=hits.get('Plane058.002'),{o:ground,raw:road}=hits.get('Original asphalt ground (section)');
 const d=decal.material,r=ground.material,b=raw.pbrMetallicRoughness;
 if(!decal.visible||!ground.visible||!b||b.baseColorTexture||raw.alphaMode&&raw.alphaMode!=='OPAQUE'||raw.extensions||
    ![.61,.55,.42,1].every((v,i)=>near(b.baseColorFactor?.[i],v))||
    !d?.isMeshStandardMaterial||d.name!=='Street_M_road_decals'||d.map||d.alphaMap||d.emissiveMap||
    d.transparent||d.alphaTest||d.opacity!==1||
    !r?.isMeshStandardMaterial||r.name!=='Street_M_asphalt_02'||!r.map?.isTexture||
    !(r.map.image?.width>0&&r.map.image?.height>0)||
    !road.pbrMetallicRoughness?.baseColorTexture||r.transparent||r.alphaTest||r.opacity!==1||
    ground.geometry?.attributes?.uv?.count!==4)return false;
 decal.updateWorldMatrix(true,false);ground.updateWorldMatrix(true,false);
 if(!flatWorldQuad(T,decal,tofuBlank)||!flatWorldQuad(T,ground,tofuRoad))return false;
 decal.visible=false;return true;
}
