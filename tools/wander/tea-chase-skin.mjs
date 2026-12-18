// Only the in-room, through-the-back-of-the-eye direction is allowed. The
// exterior sheet itself is 28cm in front of the interior plaster backing.
// The street-facing jamb and the return beyond the room remain opaque.
const X=-47.21074449826317;
const sheet=[807,808,871,872,874,875,876,939,979,980,1025,1026];
export function behindTeaSkin(eye,head,near){
 if(!(eye.x>X-.27&&eye.x<X&&head.x>X&&head.x<-42.30&&
      head.z> -3.02&&head.z<.58&&eye.z>-3.02&&eye.z<.18&&near>0))return false;
 const dx=head.x-eye.x,dy=head.y-eye.y,dz=head.z-eye.z;
 // The optical axis must point into the room, away from the open street.
 // No cut away for views returning to the street or grazing the doorpost.
 if(dz>=-.5*dx)return false;
 const k=(X-eye.x)/dx;
 const z=eye.z+dz*k,y=eye.y+dy*k;
 const distance2=k*k*(dx*dx+dy*dy+dz*dz);
 return y>=.148&&y<=2.54&&z> -3.02&&z<.18&&distance2>=near*near&&distance2<.24*.24;
}

// The center ray may clear the clipped near plane while a corner of the
// screen still sees the outer skin. Retract the actual interpolated chase
// eye along its own boom, just onto the interior side of the verified sheet.
export function retractTeaChaseFraction(eye,head){
 if(!(eye.x>X-.27&&eye.x<X&&head.x>X+.07&&head.x<-42.30&&
      head.z>-3.02&&head.z<.58&&eye.z>-3.02&&eye.z<.18&&head.z<eye.z))return 0;
 const dx=head.x-eye.x,at=(X-eye.x)/dx;
 const y=eye.y+(head.y-eye.y)*at,z=eye.z+(head.z-eye.z)*at;
 if(!(y>=.148&&y<=2.54&&z>-3.02&&z<.18))return 0;
 return (X+.012-eye.x)/dx;
}

function hash(a){
 let v=2166136261;
 for(const b of new Uint8Array(a.buffer,a.byteOffset,a.byteLength))v=Math.imul(v^b,16777619);
 return v>>>0;
}

// Limit clipping to the ordinary chase draw. The index remains complete
// for the shadow depth pass, raycasts, other lenses, and frozen frames.
export function bindTeaShell(id,url,root){
 if(id!=='tea_outside'||url!=='models/tea-outside.glb'||!root?.getObjectByName)return null;
 const mesh=root.getObjectByName('Mesh'),g=mesh?.geometry,m=mesh?.material;
 if(!mesh?.isMesh||mesh.isInstancedMesh||mesh.isSkinnedMesh||!m?.isMeshStandardMaterial||m.transparent||
  m.name!=='Street_M_wall_plater 2'||!g?.isBufferGeometry||g.groups.length||
  !g.index?.isBufferAttribute||g.index.count!==3114||!(g.index.array instanceof Uint16Array)||
  g.attributes.position?.count!==787||!(g.attributes.position.array instanceof Float32Array)||
  g.drawRange.start!==0||g.drawRange.count!==Infinity||Object.keys(g.morphAttributes).length)return null;
 mesh.updateWorldMatrix(true,false);
 const mat=mesh.matrixWorld.elements;
 if(mat.length!==16||[.0254,0,0,0,0,.0254,0,0,0,0,.0254,0,-44.86,.136349,-1.09,1].some((a,i)=>Math.abs(mat[i]-a)>.00001))return null;
 let users=0;
 root.traverse(o=>{if(o.isMesh&&(o.geometry===g||o.geometry?.index===g.index))users++});
 if(users!==1||hash(g.index.array)!==0x40638147||hash(g.attributes.position.array)!==0xebdeb810)return null;
 const src=g.index.array,next=new Uint16Array(src.length),end=src.length-3*sheet.length;
 let j=0,t=end,x=0;
 for(let i=0;i<src.length;i+=3){
  const omit=sheet[x]===i/3;
  if(omit)x++;
  for(let k=i;k<i+3;k++)next[omit?t++:j++]=src[k];
 }
 // A separate owned index (complete, just sorted), never modify the
 // accessor shared with loaders. Submit one subset in one existing draw.
 g.setIndex(g.index.clone().copyArray(next));
 let lens=null;
 const before=mesh.onBeforeRender,after=mesh.onAfterRender;
 mesh.onBeforeRender=function(renderer,scene,camera){
  before.apply(this,arguments);
  if(lens&&lens===camera)g.setDrawRange(0,end);
 };
 mesh.onAfterRender=function(){
  if(lens)g.setDrawRange(0,Infinity);
  after.apply(this,arguments);
 };
 return {
  begin(camera,head){
   if(behindTeaSkin(camera.position,head,camera.near))lens=camera;
  },
  end(){
   if(lens){g.setDrawRange(0,Infinity);lens=null}
  }
 };
}

export function teaBacking(id,url,root){
 if(id!=='tea_room'||url!=='models/tea-room.glb')return false;
 const o=root?.getObjectByName?.('Interior_batch_·_Sand_lime_plaster'),g=o?.geometry;
 if(!o?.isMesh||o.isSkinnedMesh||o.isInstancedMesh||o.material?.name!=='Sand lime plaster'||
   !o.material.isMeshStandardMaterial||o.material.transparent||!g?.isBufferGeometry||
   !g.index?.isBufferAttribute||g.index.count!==1944||!g.attributes.position?.isBufferAttribute||
   g.attributes.position.count!==1296||g.groups.length||
   hash(g.index.array)!==0x69983cae||hash(g.attributes.position.array)!==0xb0e8f5bd)return false;
 o.updateWorldMatrix(true,false);
 return [1,0,0,0,0,1,0,0,0,0,1,0,-47.56,1.54,-1.375,1].every((a,i)=>Math.abs(o.matrixWorld.elements[i]-a)<.00001);
}
