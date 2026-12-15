// These are the existing procedural workroom weaves. No external texture is
// needed. Each scene owns the textures it creates and disposes.
export const clothColors=Object.freeze([0xede1cc,0x708372,0x89718f,0xb47c83]);
export const clothRoughness=kind=>kind===2?.38:.93;
export function workroomTexture(T,kind,createCanvas=()=>globalThis.document?.createElement('canvas')){
 if(!Number.isInteger(kind)||kind<0||kind>=clothColors.length)return null;
 try{
  const canvas=createCanvas();
  if(!canvas)return null;
  canvas.width=canvas.height=96;
  const ctx=canvas.getContext('2d');
  if(!ctx)return null;
  ctx.fillStyle='#ededed';ctx.fillRect(0,0,96,96);
  ctx.fillStyle=kind===2?'#f9f9f9':'#d4d4d4';
  for(let y=0;y<96;y+=kind===0?4:3){
   if(kind===2){ctx.fillRect(0,y,96,1);continue;}
   for(let x=0;x<96;x+=kind===3?8:6){
    const u=(x+(kind===1?y:kind===3&&y%2?4:0))%96;
    ctx.fillRect(u,y,Math.min(kind===3?4:3,96-u),1);
   }
  }
  const map=new T.CanvasTexture(canvas);map.colorSpace=T.SRGBColorSpace;
  return map;
 }catch{return null;}
}
