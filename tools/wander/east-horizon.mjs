// The east plaza deliberately ends outside the walk graph. At its station
// exit, however, the normal camera can look beyond that edge into the sky
// beneath the pavement. Continue the existing planted edge with its own
// already-loaded trees and paving. Distant scenery is never walkable.
const placements=[
 {name:'Line182',origin:[163.08,.00227,31.475],parts:[3780,3828],
  copies:[[170,-.135,15.8,1.08,.6],[177,-.135,10.5,1.30,-.7],[188,-.135,12.6,1.2,.4]]},
 {name:'Line181',origin:[162.87,-.01328,39.6],parts:[3612,8190],
  copies:[[174.7,-.135,12.5,1.04,.7],[185,-.135,11.8,1.22,-.30]]},
 {name:'Line223',origin:[161.97,.088,30.39],parts:[1428],
  copies:[[169.6,-.12,16.4,1.0,.15],[171.1,-.12,15.5,1.28,.8],
   [173.9,-.12,13.1,1.16,.26],[176.3,-.12,11.3,1.34,-.2],
   [184.8,-.12,12.6,1.08,.3],[187.8,-.12,13.0,1.42,.58]]},
];
export function fillEastPlazaHorizon(T,id,url,root){
 if(id!=='east_candidate'||url!=='models/arcade-east.glb'||typeof root?.getObjectByName!=='function'||
    root.getObjectByName('EastPlazaDistantVerge'))return null;
 const prepared=[];
 for(const spec of placements){
  const original=root.getObjectByName(spec.name);
  if(!original?.isObject3D||original.parent!==root||
     !spec.origin.every((n,i)=>Math.abs(n-original.position.getComponent(i))<.025))return null;
  const parts=[];
  let unsafe=false;
  original.traverse(o=>{
   if(o.isCamera||o.isLight||o.isSkinnedMesh||o.isInstancedMesh||o.morphTargetInfluences?.length||
      !(o.scale.x>0&&o.scale.y>0&&o.scale.z>0))unsafe=true;
   if(o.isMesh)parts.push(o.geometry?.index?.count??0);
  });
  parts.sort((a,b)=>a-b);
  if(unsafe||parts.join(',')!==spec.parts.join(','))return null;
  prepared.push([original,spec]);
 }
 // The original slope and sidewalk remain above this distant apron.
 // The existing road shader and repeatable map keep the far ground from
 // reading as either a floating block or a texture stretched to the horizon.
 const road=root.getObjectByName('Plane044');
 let asphalt=null;
 road?.traverse(o=>{
  const m=o.material;
  if(o.isMesh&&m?.name==='Street_M_asphalt_01'&&m.map&&
     m.map.wrapS===T.RepeatWrapping&&m.map.wrapT===T.RepeatWrapping)asphalt=m;
 });
 if(!asphalt)return null;
 const horizon=new T.Group();horizon.name='EastPlazaDistantVerge';
 const ground=new T.PlaneGeometry(98,90);
 const uv=ground.getAttribute('uv');
 for(let i=0;i<uv.count;i++)uv.setXY(i,uv.getX(i)*24,uv.getY(i)*22);
 const apron=new T.Mesh(ground,asphalt);
 apron.name='EastPlazaBackdrop_apron';apron.rotation.x=-Math.PI/2;
 apron.position.set(197,-.135,5);apron.raycast=()=>{};
 horizon.add(apron);
 // Share geometry and textures. Each species is batched into its
 // original trunk/canopy draw, not one additional draw per tree or tile.
 const pose=new T.Object3D(),world=new T.Matrix4(),inv=new T.Matrix4(),local=new T.Matrix4();
 for(const [original,spec] of prepared){
  original.updateWorldMatrix(true,true);
  inv.copy(original.matrixWorld).invert();
  original.traverse(o=>{
   if(!o.isMesh)return;
   local.multiplyMatrices(inv,o.matrixWorld);
   const batch=new T.InstancedMesh(o.geometry,o.material,spec.copies.length);
   batch.name='EastPlazaBackdrop_'+o.name;
   spec.copies.forEach(([x,y,z,scale,yaw],i)=>{
    pose.position.set(x,y,z);pose.rotation.copy(original.rotation);pose.rotateY(yaw);
    pose.scale.copy(original.scale).multiplyScalar(scale);pose.updateMatrix();
    world.multiplyMatrices(pose.matrix,local);batch.setMatrixAt(i,world);
   });
   batch.computeBoundingBox();batch.computeBoundingSphere();
   batch.castShadow=false;batch.receiveShadow=false;batch.raycast=()=>{};
   batch.userData.eastSceneryInstance=true;
   horizon.add(batch);
  });
 }
 root.add(horizon);
 return horizon;
}
