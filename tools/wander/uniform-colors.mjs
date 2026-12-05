import {MALL_GOODS} from './mall.mjs';
import {readEconomy} from './neighborhood-economy.mjs';

const swatches=[
 {id:'original',label:'原版校服',tint:null},
 {id:'navy',label:'藏蓝配色',tint:0x8fa9e7},
 {id:'tea',label:'茶棕配色',tint:0xe0b892},
];
const mallSwatches=Object.entries(MALL_GOODS).filter(([,good])=>good.uniform)
 .map(([id,good])=>({id,label:good.name,tint:good.uniform}));
const allSwatches=[...swatches,...mallSwatches];
const key='wander-uniform-color-v1';
const uniform='Mobile_M_School_Uniform';
export function createUniformColors(root,config){
 if(config.url!=='models/player.glb'||config.customAvatar)return null;
 const materials=new Map();
 root.traverse(o=>{
  for(const m of Array.isArray(o.material)?o.material:[o.material]){
   if(m?.name===uniform&&m.color&&!materials.has(m))materials.set(m,m.color.clone());
  }
 });
 if(!materials.size)return null;
 return id=>{
  const choice=allSwatches.find(o=>o.id===id);
  if(!choice)return false;
  for(const [m,base] of materials){
   m.color.copy(base);
   if(choice.tint!==null)m.color.multiply(base.clone().setHex(choice.tint));
  }
  return true;
 };
}
export function mountUniformColors(doc,runtime,storage=localStorage){
 const row=doc.getElementById('follow')?.parentElement??doc.querySelector('.routeButtons');
 const select=doc.createElement('select');
 select.setAttribute('aria-label','主角校服配色');select.hidden=true;
 function owned(){
  try{return readEconomy(storage).owned;}catch{return [];}
 }
 function options(id){
  const closet=[...swatches,...mallSwatches.filter(option=>owned().includes(option.id))];
  select.replaceChildren(...closet.map(option=>new Option(option.label,option.id)));
  if(closet.some(option=>option.id===id))select.value=id;
 }
 let stored;
 try{stored=storage.getItem(key);}catch{}
 options(stored);row.append(select);
 select.hidden=!runtime.setUniformColor(select.value);
 function wear(id){
  if(select.hidden||!allSwatches.some(option=>option.id===id)||
     (mallSwatches.some(option=>option.id===id)&&!owned().includes(id)))return false;
  if(!runtime.setUniformColor(id))return false;
  try{storage.setItem(key,id);}catch{
   runtime.setUniformColor(stored??'original');return false;
  }
  stored=id;options(id);return true;
 }
 select.onchange=()=>{if(!wear(select.value))options(stored??'original');};
 return {wear,refresh:()=>options(select.value),label:()=>select.hidden?'':allSwatches.find(s=>s.id===select.value)?.label??''};
}
