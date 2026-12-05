import {HOME,inHome} from './home-room.mjs';
import {inBedroom} from './home-bedroom.mjs';
import {MALL,MALL_NAME,inMall} from './mall.mjs';

export const MAP_HOME=HOME.points.player.id;
const RADIUS=23;
export function miniMapLocation(player,places){
 if(!player)return {name:'街区地图',place:null};
 const home=places.find(p=>p.id===MAP_HOME),mall=places.find(p=>p.id===MALL.lobby.id);
 if(home&&inBedroom(player))return {name:'家 · 卧室',place:home};
 if(home&&inHome(player))return {name:'家 · 河畔小屋',place:home};
 if(mall&&inMall(player))return {name:MALL_NAME,place:mall};
 let nearest=null,best=24;
 for(const p of places){
  if(p.resident)continue;
  const q=p.point;
  const d=Math.hypot(player.x-q.x,player.z-q.z,2*(player.y-q.y));
  if(d<best){best=d;nearest=p;}
 }
 return {name:nearest?(best<3?nearest.name:nearest.name+'附近'):'东京街区',place:nearest};
}
export function mapPoint(player,point,w,h){
 const scale=Math.min(w,h)/(2*RADIUS);
 return [w/2+(point.x-player.x)*scale,h/2+(point.z-player.z)*scale];
}
export function mountMiniMap(doc,{layout,places,open}){
 const host=doc.getElementById('chromeContent'),header=host?.querySelector('.top');
 if(!header||!places.length)return {refresh(){}};
 const create=(tag,parent,text)=>{const n=doc.createElement(tag);if(text)n.textContent=text;parent.append(n);return n;};
 const mini=create('div',host);mini.id='miniMap';mini.hidden=true;
 const map=create('button',mini);map.id='miniMapButton';map.type='button';map.setAttribute('aria-label','打开街区地图');
 map.setAttribute('aria-haspopup','dialog');map.setAttribute('aria-controls','routeAtlas');
 const canvas=create('canvas',map);canvas.setAttribute('aria-hidden','true');
 const label=create('span',map,'街区地图');label.id='miniMapLocation';
 const actions=create('div',mini);actions.className='miniActions';
 const home=places.find(p=>p.id===MAP_HOME);
 if(home){
  const button=create('button',actions,'⌂ 家');button.id='miniMapHome';button.type='button';
  button.setAttribute('aria-label','在地图上找家');button.onclick=()=>open(home.id);
 }
 const details=create('button',actions,'任务');details.id='miniMapTasks';details.type='button';
 header.id=header.id||'wanderTaskDetails';details.setAttribute('aria-controls',header.id);
 const toggle=shown=>{header.classList.toggle('map-task-collapsed',!shown);details.setAttribute('aria-expanded',String(shown));};
 const nodes=new Map(layout.nodes.map(node=>[node.id,node]));
 const roads=layout.edges.map(([a,b])=>[nodes.get(a),nodes.get(b)]).filter(([a,b])=>a&&b);
 const ctx=canvas.getContext('2d');
 let previous=null,near=null,seenW=0,seenH=0;
 map.onclick=()=>open(near?.id);
 details.onclick=()=>toggle(details.getAttribute('aria-expanded')!=='true');
 const css=create('style',doc.head);
 css.textContent=`
 #miniMap{position:absolute;z-index:2;top:var(--top);left:var(--left);width:clamp(104px,18vw,153px);pointer-events:auto}
 #miniMap #miniMapButton{display:block;width:100%;min-height:0;padding:0;border-radius:11px;overflow:hidden;
  border:1px solid #e6e0dda1;background:#182230e9;box-shadow:0 2px 7px #15162555;text-align:left}
 #miniMap canvas{display:block;width:100%;height:clamp(45px,17dvh,77px)}
 #miniMapLocation{display:block;padding:2px 6px 4px;font-size:11px;line-height:1.25;color:#fff5e5;overflow:hidden;text-overflow:ellipsis}
 #miniMap .miniActions{display:flex;gap:4px;margin-top:3px}
 #miniMap .miniActions button{flex:1;min-height:33px;padding:2px 5px;font-size:12px;border-radius:7px;background:#262535e8;color:#fff0da}
 #miniMapHome{border-color:#ead3a59c}
 body.wander-has-minimap #chromeContent .top{top:calc(var(--top) + clamp(45px,17dvh,77px) + 62px);left:var(--left);
  bottom:auto;width:min(37vw,290px);max-height:calc(100dvh - clamp(45px,17dvh,77px) - 90px);overflow:auto}
 body.wander-has-minimap #chromeContent .top.map-task-collapsed{padding:0;background:transparent;box-shadow:none;border:0}
 body.wander-has-minimap #chromeContent .map-task-collapsed>:is(h1,#goal,#status){display:none}
 body.wander-has-minimap #chromeContent .map-task-collapsed .topTools{margin:0}
 body.wander-has-minimap #chromeContent .map-task-collapsed .topTools button{font-size:11px;min-height:30px;padding:3px 7px}
 body.wander-has-minimap #chromeContent .map-task-collapsed #fault:not([hidden]){background:#282337;padding:5px}
 #atlasMarkers .atlas-pin.map-home-pin{z-index:2;color:#fff1c8}
 #atlasMarkers .atlas-pin.map-home-pin::before{content:'⌂';transform:none;display:grid;place-items:center;width:21px;height:21px;border-radius:5px;background:#6a4b31;color:#ffecc2;font-weight:700;border-color:#ffe6ab}
 #atlasMarkers .atlas-pin[data-map-label]::after{content:attr(data-map-label);position:absolute;top:31px;left:50%;transform:translateX(-50%);font-size:10px;line-height:1.2;white-space:nowrap;padding:2px 4px;border-radius:4px;background:#161c2be0;color:#fff0d3;pointer-events:none}
 @media(orientation:portrait){body.wander-has-minimap #chromeContent .top{width:min(71vw,305px)}}
 `;
 return {refresh(player,target,preview){
  if(!player||!ctx)return;
  const clean=doc.getElementById('chrome')?.classList.contains('clean');
  if(clean)return;
  if(mini.hidden){mini.hidden=false;doc.body.classList.add('wander-has-minimap');toggle(false);}
  const loc=miniMapLocation(player,places);near=loc.place;
  if(label.textContent!==loc.name)label.textContent=loc.name;
  const w=canvas.clientWidth,h=canvas.clientHeight;
  if(!w||!h)return;
  if(previous&&seenW===w&&seenH===h&&target===previous.target&&
    Math.hypot(player.x-previous.x,player.z-previous.z)<.42&&Math.abs(player.y-previous.y)<.35&&
    Math.abs((player.yaw??0)-previous.yaw)<.18)return;
  previous={x:player.x,y:player.y,z:player.z,yaw:player.yaw??0,target};seenW=w;seenH=h;
  const dpr=Math.min(1.5,globalThis.devicePixelRatio||1);
  if(canvas.width!==Math.round(w*dpr)||canvas.height!==Math.round(h*dpr)){
   canvas.width=Math.round(w*dpr);canvas.height=Math.round(h*dpr);
  }
  const xy=p=>mapPoint(player,p,w,h);
  const nearby=p=>Math.abs(p.y-player.y)<2.75;
  ctx.setTransform(dpr,0,0,dpr,0,0);ctx.clearRect(0,0,w,h);
  ctx.fillStyle='#212d40';ctx.fillRect(0,0,w,h);
  ctx.strokeStyle='#93a3bc9c';ctx.lineWidth=1.4;ctx.lineCap='round';ctx.beginPath();
  for(const [a,b] of roads){
   if(!(nearby(a)||nearby(b))||Math.min(Math.abs(a.x-player.x),Math.abs(b.x-player.x))>RADIUS*2||
    Math.min(Math.abs(a.z-player.z),Math.abs(b.z-player.z))>RADIUS*2)continue;
   ctx.moveTo(...xy(a));ctx.lineTo(...xy(b));
  }
  ctx.stroke();
  if(preview?.length>1){
   ctx.strokeStyle='#ffd590';ctx.lineWidth=2.2;ctx.beginPath();ctx.moveTo(...xy(preview[0]));
   for(const p of preview.slice(1))ctx.lineTo(...xy(p));
   ctx.stroke();
  }
  for(const place of places){
   if(place.resident||!nearby(place.point))continue;
   const [x,y]=xy(place.point);if(x<5||y<5||x>w-5||y>h-5)continue;
   ctx.fillStyle=place===home?'#ffdc9b':'#acc6df';ctx.beginPath();ctx.arc(x,y,place===home?3.4:2.2,0,Math.PI*2);ctx.fill();
  }
  ctx.save();ctx.translate(w/2,h/2);ctx.rotate(Math.PI-(player.yaw??0));ctx.fillStyle='#f4d8e8';
  ctx.strokeStyle='#171d2c';ctx.lineWidth=1.2;ctx.beginPath();ctx.moveTo(0,-6);ctx.lineTo(4.6,4.8);
  ctx.lineTo(0,2.6);ctx.lineTo(-4.6,4.8);ctx.closePath();ctx.stroke();ctx.fill();ctx.restore();
  ctx.fillStyle='#edf0ff';ctx.font='10px system-ui';ctx.fillText('北',w-18,12);
 }};
}
