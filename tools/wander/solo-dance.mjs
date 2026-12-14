// Local one-shots, never a locomotion/AI command or a saved world state.
// Source and mandatory acknowledgements: DANCE_CREDITS.md and each clip header.
export const dances=[
  {id:'salsa',title:'莎莎舞',frames:210,radius:1.01},
  {id:'turn',title:'现代舞 · 旋身',frames:193,radius:1.07},
  {id:'hands',title:'手势舞',frames:216,radius:.60},
];
const bones=['pelvis','spine_01','spine_02','spine_03','neck_01','head',
  ...['L','R'].flatMap(side=>['clavicle','thigh','calf','upperarm','lowerarm','foot','hand'].map(name=>name+'_'+side))];
const stride=3+4*bones.length;
const clamp=x=>Math.min(1,Math.max(0,x));
function smooth(x){x=clamp(x);return x*x*(3-2*x);}

// The radius covers the measured sweep of both soles and fingertips plus a margin.
// Reuse the same surveyed heights, locked areas and solids as paired walking.
// A clear edge on the navigation graph alone is not enough to spin on stairs.
export function danceFloor(surface,p,radius){
  if(!surface||!surface.allowed(p.x,p.z))return false;
  const y=surface.heightAt(p.x,p.z);
  if(!Number.isFinite(y)||Math.abs(y-p.y)>.15)return false;
  for(let i=0;i<32;i++){
    const dx=radius*Math.cos(Math.PI*i/16),dz=radius*Math.sin(Math.PI*i/16);
    if(!surface.clearLine(p,{x:p.x+dx,z:p.z+dz}))return false;
    for(let j=1;j<=5;j++){
      const h=surface.heightAt(p.x+dx*j/5,p.z+dz*j/5);
      if(!Number.isFinite(h)||Math.abs(h-y)>.045)return false;
    }
  }
  return true;
}
function bytes(text){
  if(typeof text!=='string'||text.length>85000)throw Error('dance data');
  const raw=atob(text),data=new Uint8Array(raw.length);
  for(let i=0;i<raw.length;i++)data[i]=raw.charCodeAt(i);
  return data;
}
export function unpackDance(data,spec){
  if(data?.version!==1||data.key!==spec.id||data.frames!==spec.frames||data.fps!==30)throw Error('dance header');
  const raw=bytes(data.pose);
  if(raw.length!==spec.frames*stride*2)throw Error('dance length');
  const src=new DataView(raw.buffer),values=new Float32Array(raw.length/2);
  for(let i=0;i<values.length;i+=stride){
    for(let k=0;k<stride;k++)values[i+k]=src.getInt16((i+k)*2,true)/(k<3?10000:32767);
    if(Math.hypot(values[i],values[i+2])>spec.radius-.4||Math.abs(values[i+1])>.32)throw Error('dance root');
    for(let j=i+3;j<i+stride;j+=4){
      const n=Math.hypot(values[j],values[j+1],values[j+2],values[j+3]);
      if(Math.abs(n-1)>.001)throw Error('dance rotation');
      for(let k=j;k<j+4;k++)values[k]/=n;
    }
  }
  return values;
}

// Tilt the existing uniform pleats with the thigh axes, evaluated in bind-pelvis
// space. No new surface, physics tick or material. Trousers never use this path.
function pleats(T,root,nodes){
  const uniform=root.getObjectByName('School_Uniform_cut'),pos=uniform?.geometry?.attributes.position;
  if(!uniform?.isSkinnedMesh||pos?.count!==3890||pos.itemSize!==3||!pos.array)return null;
  const rest=nodes.pelvis.matrixWorld.clone(),inv=new T.Matrix4(),a=new T.Vector3(),b=new T.Vector3(),v=new T.Vector3();
  let original=null;
  function axis(side,out){
    nodes['calf_'+side].getWorldPosition(out).applyMatrix4(inv);
    nodes['thigh_'+side].getWorldPosition(v).applyMatrix4(inv);
    out.sub(v).normalize();
  }
  function restore(){
    if(!original)return;
    pos.array.set(original);pos.needsUpdate=true;original=null;
  }
  function apply(weight){
    if(!uniform.visible)return restore();
    original??=pos.array.slice();
    nodes.pelvis.updateWorldMatrix(true,false);
    inv.copy(nodes.pelvis.matrixWorld).invert().premultiply(rest);
    axis('L',a);axis('R',b);
    const lx=a.x/Math.max(.73,-a.y),rx=b.x/Math.max(.73,-b.y);
    const lz=a.z/Math.max(.7,-a.y),rz=b.z/Math.max(.7,-b.y);
    for(let i=0;i<original.length;i+=3){
      const x=original[i],y=original[i+1],z=original[i+2];
      if(y>.843)continue;
      const l=clamp((x+.075)/.15),r=1-l,fall=clamp((.843-y)/.058),d=fall*(.817-y);
      const front=clamp((z+.069)/.123),bend=l*a.z+r*b.z,bias=Math.min(.93,Math.abs(bend));
      let dx=l*lx+r*rx,dz=l*lz+r*rz;
      dx*=dx*x>0?1.07:.50;dz*=dz*z>0?1.04:.36;
      dz+=Math.max(0,(.82-y)*1.56)*(Math.max(lz,rz)-dz)*front;
      pos.array[i]=x+weight*(dx*d+fall*x*(.15+.075*bias));
      pos.array[i+1]=y+weight*fall*(-.012+bend*bend*front*(.805-y)*.67);
      pos.array[i+2]=z+weight*(dz*d+(z-.009)*fall*(.19+.14*Math.max(0,rx-lx)+.15*bias));
    }
    pos.needsUpdate=true;
  }
  return {apply,restore};
}

// Bind once, before the idle mixer runs. Only deltas from the original bind pose
// are packaged; all saved idle/breathing transforms are restored on the next tick.
export function bindDancePose(T,root){
  const joints=bones.map(name=>root.getObjectByName(name));
  if(joints.some(b=>!b?.isBone)||joints[0].parent?.name!=='Root'||
     Math.abs(joints[0].position.y-.79)>.005||!root.getObjectByName('Body_cut')?.isSkinnedMesh)return null;
  root.updateMatrixWorld(true);
  const nodes=Object.fromEntries(joints.map(b=>[b.name,b])),cloth=pleats(T,root,nodes);
  const saved=joints.map(b=>b.quaternion.clone()),bind=saved.map(q=>q.clone());
  const hips=joints[0].position,base=hips.clone(),position=base.clone(),savedHips=base.clone();
  const q=new T.Quaternion(),r=new T.Quaternion(),target=root.quaternion.clone(),savedRoot=target.clone(),up=new T.Vector3(0,1,0);
  let applied=false;
  function clear(){
    if(!applied)return;
    root.quaternion.copy(savedRoot);hips.copy(savedHips);
    for(let k=0;k<joints.length;k++)joints[k].quaternion.copy(saved[k]);
    applied=false;
  }
  function apply(values,frame,weight,yaw){
    clear();
    savedRoot.copy(root.quaternion);savedHips.copy(hips);
    root.quaternion.slerp(target.setFromAxisAngle(up,yaw),weight);
    const i=Math.floor(frame)*stride,j=Math.min(i+stride,values.length-stride),t=frame%1;
    position.set(values[i]*(1-t)+values[j]*t,values[i+1]*(1-t)+values[j+1]*t,values[i+2]*(1-t)+values[j+2]*t);
    hips.lerp(position.add(base),weight);
    for(let k=0;k<joints.length;k++){
      const shift=3+4*k,rot=joints[k].quaternion;
      saved[k].copy(rot);
      q.fromArray(values,i+shift).slerp(r.fromArray(values,j+shift),t).premultiply(bind[k]);
      rot.slerp(q,weight);
    }
    applied=true;cloth?.apply(weight);
  }
  // The light renderer has one existing contact oval per actor. Follow each
  // actual planted shoe, not the stationary navigation origin, during turns.
  function sole(bone){
    const local=new T.Vector3(0,-.067,.04).applyQuaternion(bone.getWorldQuaternion(new T.Quaternion()).invert());
    const point=local.clone();
    return ()=>bone.localToWorld(point.copy(local));
  }
  const left=sole(nodes.foot_L),right=sole(nodes.foot_R),mark={};
  function contact(anchor){
    if(!applied)return anchor;
    const a=left(),b=right(),w=smooth(.5+(b.y-a.y)/.12);
    mark.x=a.x*w+b.x*(1-w);mark.z=a.z*w+b.z*(1-w);
    mark.y=anchor.y;mark.yaw=root.rotation.y;mark.animation='idle';
    return mark;
  }
  return {apply,clear,contact,restore(){clear();cloth?.restore();}};
}

async function readClip(id,signal){
  const url=new URL('dance-'+id+'.json',location.href);
  const response=await fetch(url,{signal,credentials:'omit',mode:'same-origin',redirect:'error'});
  if(!response.ok)throw Error('dance not installed');
  return response.json();
}
function closeAudio(run){
  try{run.source?.stop();}catch{}
  try{run.source?.disconnect();run.gain?.disconnect();}catch{}
  try{run.context?.close()?.catch(()=>{});}catch{}
  run.context=run.source=run.gain=null;
}
function audioAtTap(){
  const Context=globalThis.AudioContext??globalThis.webkitAudioContext;
  if(!Context)return null;
  const ctx=new Context();
  try{ctx.resume().catch(()=>{});}catch{}
  return ctx;
}

// Only the current tap can start playback. One clock sampled by the normal game
// frame; no extra timer, animation loop, model call, recorder or persisted action.
export function createSoloDance({pose,surface,snapshot,allowed,now=()=>performance.now(),read=readClip,audio=audioAtTap}){
  let current=null;
  function valid(run,s){
    const p=s.player,c=s.companion;
    return allowed(s,run.spec.radius)&&!p.moving&&!p.target&&p.animation==='idle'&&
      Math.hypot(p.x-run.x,p.z-run.z, p.y-run.y)<.015&&
      Math.hypot(p.x-c.x,p.z-c.z)>run.spec.radius+.31;
  }
  function stop(){
    const run=current;
    if(!run)return;
    current=null;run.request.abort();closeAudio(run);pose.restore();
  }
  async function start(id,yaw,sound){
    const spec=dances.find(d=>d.id===id);
    if(!spec||!Number.isFinite(yaw))return 'unavailable';
    const snap=snapshot(),p=snap.player;
    const run={x:p.x,y:p.y,z:p.z,yaw,spec,request:new AbortController()};
    if(!valid(run,snap)||!danceFloor(surface,p,spec.radius))return 'blocked';
    stop();current=run;
    if(sound)try{run.context=audio();}catch{}
    try{
      const file=await read(id,run.request.signal);
      if(current!==run)return 'cancelled';
      const values=unpackDance(file,spec);
      if(run.context)try{
        const ctx=run.context,buffer=await ctx.decodeAudioData(bytes(file.track).buffer);
        if(current!==run)return 'cancelled';
        if(ctx.state!=='running')throw Error('muted');
        run.source=ctx.createBufferSource();run.source.buffer=buffer;
        run.gain=ctx.createGain();run.gain.gain.value=.56;
        run.source.connect(run.gain);run.gain.connect(ctx.destination);
      }catch{closeAudio(run);}
      if(current!==run)return 'cancelled';
      if(!valid(run,snapshot())||!danceFloor(surface,p,spec.radius)){stop();return 'cancelled';}
      run.values=values;run.start=now();
      if(run.source)try{run.source.start(run.context.currentTime+.32);}catch{closeAudio(run);}
      return sound&&!run.source?'silent':'playing';
    }catch{
      if(current!==run)return 'cancelled';
      stop();return 'unavailable';
    }
  }
  function frame(s){
    const run=current;
    if(!run)return 0;
    if(!valid(run,s)){stop();return 0;}
    if(!run.values)return 0;
    const elapsed=(now()-run.start)*.001-.32,duration=run.spec.frames/30;
    if(elapsed>=duration+.32){stop();return 0;}
    const weight=smooth(Math.min(1+elapsed/.32,1+(duration-elapsed)/.32));
    pose.apply(run.values,Math.min(run.spec.frames-1,Math.max(0,elapsed*30)),weight,run.yaw);
    return weight;
  }
  return {start,stop,frame,clear:pose.clear,contact:pose.contact,id:()=>current?.spec.id??null,playing:()=>!!current?.values,
    audible:()=>!!current?.source,mute:()=>{if(current)closeAudio(current);}};
}
