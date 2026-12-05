import {MALL,MALL_NAME,inMall} from './mall.mjs';

export function buildMall(T){
 const m=MALL,group=new T.Group(),roof=new T.Group(),geometry=new T.BoxGeometry(),materials=[],textures=[];
 group.name='RiversideDepartmentStore';
 group.add(roof);
 function material(color,options={}){
  const value=new T.MeshStandardMaterial({color,roughness:.76,...options});
  materials.push(value);return value;
 }
 const terrazzo=material(0xe2d6c6),plinth=material(0x6c666a),ink=material(0x2c2932),oak=material(0x785e56);
 const brass=material(0xb79a6f,{metalness:.28}),rose=material(0xad7482),linen=material(0xe0b8a7),lilac=material(0x746378);
 const blue=material(0x8997a0),glass=material(0xa2b8c2,{transparent:true,opacity:.30,depthWrite:false});
 const lit=material(0xffe2bb,{emissive:0xffca99,emissiveIntensity:.68}),green=material(0x66806e);
 function box(mat,x,y,z,w,h,d,parent=group){
  const mesh=new T.Mesh(geometry,mat);
  mesh.position.set(x,y,z);mesh.scale.set(w,h,d);parent.add(mesh);return mesh;
 }
 function sign(words,x,y,z,width,height,angle=0,front=T.FrontSide){
  const canvas=document.createElement('canvas');canvas.width=512;canvas.height=128;
  const ctx=canvas.getContext('2d');
  ctx.fillStyle='#332a34';ctx.fillRect(0,0,512,128);
  ctx.strokeStyle='#b79a6f';ctx.strokeRect(7,7,498,114);
  ctx.font='48px "Noto Serif CJK SC", "Songti SC", serif';ctx.fillStyle='#fff0dc';
  ctx.textAlign='center';ctx.textBaseline='middle';ctx.fillText(words,256,66,460);
  const map=new T.CanvasTexture(canvas);map.colorSpace=T.SRGBColorSpace;textures.push(map);
  const mat=new T.MeshBasicMaterial({map,side:front});materials.push(mat);
  const plaque=box(mat,x,y,z,width,height,.012);plaque.rotation.y=angle;
 }
 box(plinth,-63.5,-.30,24,21,.62,20);
 box(terrazzo,-63.5,0,24,21,.10,20);
 box(terrazzo,-51.95,0,23,2.20,.10,4);
 box(ink,-63.5,4.65,24,21.3,.28,20.3,roof);
 for(const z of [14.11,33.89])box(oak,-63.5,2.28,z,21,4.56,.22);
 box(oak,-73.89,2.28,24,.22,4.56,20);
 for(const [lo,hi] of [[14,m.doorSouth],[m.doorNorth,34]]){
  const center=(lo+hi)/2;
  box(glass,-53.10,2.22,center,.12,4.2,hi-lo);
  box(ink,-53.08,3.99,center,.21,.2,hi-lo);
  for(let z=lo;z<=hi+.1;z+=1.75)box(brass,-53,2.22,z,.18,4.35,.115);
 }
 for(const z of [m.doorSouth,m.doorNorth])box(ink,-53.04,2.3,z,.28,4.6,.20);
 box(ink,-53.14,3.7,23,.30,1.24,4.05);
 box(brass,-52.65,3.26,23,1.70,.09,4.60);
 sign(MALL_NAME,-52.96,3.74,23,3.52,.89,Math.PI/2);
 for(const z of [17.2,20.1,26,30.8]){
  box(rose,-53.7,2.2,z,.025,2.46,1.34);
  box(linen,-53.63,2.30,z,.027,1.68,1.02);
 }
 for(const x of [-71,-67,-63,-59,-55]){
  box(brass,x,.057,24,.025,.006,19);
  box(lit,x,3.60,23,.68,.10,.68,roof);
  box(lit,x,3.60,18.4,.46,.08,.46,roof);
  box(lit,x,3.60,29.6,.46,.08,.46,roof);
 }
 for(const c of m.counters){
  box(ink,c.x,.51,c.z,4,1.02,1.28);
  box(brass,c.x,.99,c.z,4.03,.065,1.3);
  box(lit,c.x,.62,c.z,3.74,.045,1.29);
  sign(c.name,c.x,2.65,c.z,2.6,.63,0,T.DoubleSide);
  for(let i=0;i<5;i++){
   const x=c.x-1.50+i*.75;
   if(c.id==='fashion'){
    box(brass,x,1.26,c.z,.045,.50,.045);
    box([rose,lilac,linen,blue,green][i],x,1.50,c.z,.45,.36,.15).rotation.z=(i-2)*.1;
   }else if(c.id==='jewelry'){
    box(linen,x,1.06,c.z,.47,.10,.62);
    box(brass,x,1.23,c.z,.045,.27,.06).rotation.z=.48;
    box(lit,x+.058,1.26,c.z,.10,.10,.10).rotation.z=.48;
   }else{
    box([blue,lilac,linen,rose,green][i],x,1.18,c.z,.27,.34,.26);
    box(lit,x,1.38,c.z,.31,.09,.30);
   }
  }
 }
 const lamp=new T.PointLight(0xffdecb,45,17,2);
 lamp.position.set(-62,3.4,23);group.add(lamp);
 return {group,frame(player){
  group.visible=player.x<-35&&player.z>2&&player.z<53;
  const inside=inMall(player);roof.visible=!inside;lamp.visible=group.visible&&inside;
 },dispose(){
  group.removeFromParent();geometry.dispose();
  for(const mat of materials)mat.dispose();
  for(const map of textures)map.dispose();
 }};
}
