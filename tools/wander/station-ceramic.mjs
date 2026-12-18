// The original glazing and joints stay on their baked UVs. Treat only the
// surveyed platform tile, never stairs, threshold, sign, or other map art.
const ceramic='image/jpeg:99f5fb03133a30a12511681fc43d59ebbc6708add0fb30fd71a62e8559c162f6';
export function surveyStationCeramic(targets,images,root){
 if(!targets||!images)return null;
 const body=root?.getObjectByName?.('Box597');
 if(!body||Math.hypot(body.position.x-140.37,body.position.y-.277,body.position.z-17.27)>.005)return null;
 const matched=body.children.filter(o=>{
  const g=o.geometry,m=o.material,t=m?.map;
  return o.isMesh&&!o.isSkinnedMesh&&!o.isInstancedMesh&&m?.isMeshStandardMaterial&&
   m.name==='Metro floor • original ceramic'&&!m.transparent&&Math.abs(m.roughness-.71)<.001&&m.metalness===0&&
   m.color.r===1&&m.color.g===1&&m.color.b===1&&g?.index?.count===492&&
   g.attributes.position?.count===104&&g.attributes.uv1?.count===104&&
   t?.isTexture&&t.channel===1&&!t.flipY&&images.has(t.image);
 });
 if(matched.length!==1)return null;
 const floor=matched[0]; let uses=0;
 root.traverse(o=>{if(o.material===floor.material||
  Array.isArray(o.material)&&o.material.includes(floor.material))uses++;});
 if(uses!==1)return null;
 return floor;
}
// GLTFLoader clones non-default texture coordinates. The cloned Texture
// need not have a parser association, but it shares its decoded image with
// the exact original dependency identified by the rendered primitive.
export async function stationCeramicKey(floor,parser,subtle=globalThis.crypto?.subtle){
 if(!floor||!parser?.associations||!parser.json||!parser.getDependency||!subtle)return null;
 const ref=parser.associations.get(floor);
 const primitive=parser.json.meshes?.[ref?.meshes]?.primitives?.[ref?.primitives];
 const tex=parser.json.materials?.[primitive?.material]?.pbrMetallicRoughness?.baseColorTexture;
 if(!Number.isSafeInteger(tex?.index)||tex.texCoord!==1||tex.extensions)return null;
 const def=parser.json.textures?.[tex.index],im=parser.json.images?.[def?.source];
 if(!def||def.extensions||im?.mimeType!=='image/jpeg'||im.uri||
    !Number.isSafeInteger(im.bufferView)||parser.json.bufferViews?.[im.bufferView]?.byteLength!==37500)return null;
 const original=await parser.getDependency('texture',tex.index);
 if(!original?.image||original.image!==floor.material.map.image)return null;
 const bytes=await parser.getDependency('bufferView',im.bufferView);
 const hash=await subtle.digest('SHA-256',bytes);
 return 'image/jpeg:'+Array.from(new Uint8Array(hash),n=>n.toString(16).padStart(2,'0')).join('');
}
export function finishStationCeramic(floor,key){
 const m=floor?.material;
 if(!m||key!==ceramic)return false;
 // Linear reflectance, not baked illumination: slightly blue-grey porcelain
 // leaves the real warm pools of light legible instead of a blanket of white.
 m.color.setRGB(.61,.67,.71);m.roughness=.82;
 return true;
}
