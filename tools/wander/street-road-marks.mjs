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
