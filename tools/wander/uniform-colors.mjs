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
 const add=(tag,parent,text)=>{
  const el=doc.createElement(tag);if(text)el.textContent=text;parent.append(el);return el;
 };
 const dialog=add('dialog',doc.body);dialog.id='wanderWardrobe';dialog.className='wander-sheet';
 dialog.setAttribute('aria-labelledby','wanderWardrobeTitle');
 const title=add('h2',dialog,'校服配色');title.id='wanderWardrobeTitle';
 const details=add('p',dialog,'目前可以换主角的校服颜色，还不能换衣服款式或同伴的装扮。');
 const label=add('label',dialog,'主角校服配色');label.htmlFor='wanderUniformColor';
 const select=add('select',dialog);select.id='wanderUniformColor';
 add('p',dialog,'雾汀百货衣饰柜台买到的配色，也会出现在这里。');
 const feedback=add('p',dialog);feedback.setAttribute('role','status');feedback.hidden=true;
 const back=add('button',dialog,'返回街景');back.type='button';back.onclick=()=>dialog.close();
 const style=add('style',doc.head);
 style.textContent=`
 #wanderWardrobe{inset:var(--top) var(--right) var(--bottom) auto;width:clamp(225px,46vw,340px);
  max-width:calc(100vw - 24px);max-height:calc(100dvh - 24px);height:max-content;margin:0;overflow:auto}
 #wanderWardrobe h2{margin:0 0 8px}#wanderWardrobe p{font-size:13px;line-height:1.5;margin:7px 0}
 #wanderWardrobe label,#wanderWardrobe select{display:block}#wanderWardrobe label{font-size:12px;margin-top:9px}
 #wanderWardrobe select{width:100%;min-height:42px;margin:4px 0;padding:4px 8px;border:1px solid #e3bdd061;
  border-radius:7px;color:#fff2e8;background:#3b334a}
 #wanderWardrobe button{margin-top:5px}
 `;
 function owned(){
  try{return readEconomy(storage).owned;}catch{return [];}
 }
 function options(id){
  const ownedColors=owned();
  const closet=[...swatches,...mallSwatches.filter(option=>ownedColors.includes(option.id))];
  select.replaceChildren(...closet.map(option=>{
   const el=doc.createElement('option');el.value=option.id;el.textContent=option.label;return el;
  }));
  select.value=closet.some(option=>option.id===id)?id:'original';
 }
 let stored;
 try{stored=storage.getItem(key);}catch{}
 options(stored);
 const supported=runtime.setUniformColor(select.value);
 let current=select.value;
 label.hidden=select.hidden=!supported;
 if(!supported)details.textContent='当前主角模型不支持校服配色；原有选择没有被改动。';
 function wear(id){
  if(!supported||!allSwatches.some(option=>option.id===id)||
     (mallSwatches.some(option=>option.id===id)&&!owned().includes(id)))return false;
  if(!runtime.setUniformColor(id))return false;
  try{storage.setItem(key,id);}catch{runtime.setUniformColor(current);return false;}
  current=id;options(id);return true;
 }
 select.onchange=()=>{
  const chosen=select.value;
  if(wear(chosen)){feedback.textContent='当前穿着：'+allSwatches.find(s=>s.id===current).label;}
  else{options(current);feedback.textContent='这款配色没能保存，已保留上一款。';}
  feedback.hidden=false;
 };
 return {
  wear,refresh:()=>options(current),
  label:()=>supported?allSwatches.find(s=>s.id===current)?.label??'':'',
  open(prepare){
   if(dialog.open||doc.querySelector('dialog[open]'))return false;
   prepare?.();options(current);feedback.hidden=true;dialog.showModal();return true;
  }
 };
}
