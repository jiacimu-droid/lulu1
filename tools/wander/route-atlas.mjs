import {MAP_HOME,miniMapLocation} from './minimap.mjs';
import {EAST_AVENUE} from './east-avenue.mjs';
import {SHOP} from './corner-shop.mjs';
import {RECORD} from './record-shop.mjs';
import {MALL,MALL_NAME} from './mall.mjs';

const streetStops=[
 ['s5','西街灯','老街西侧第一盏灯。可以从这里开始找信纸。'],
 ['n9','东街灯','街的另一头。站近街灯就能照亮路面。'],
 ['n7','老街中央','两盏街灯之间的主街，可以沿路去鸟居或向西走。'],
 ['n12','旧鸟居','老街东端的鸟居，可以在这里把首段故事收入纪念册。'],
 ['tea_street','西边茶间','木门后有茶桌和相框。可以坐下，和同伴喝杯热茶。'],
 ['river_view','河畔步道','沿河往前走，尽头是能看水的观景台。'],
 [MAP_HOME,'家 · 河畔小屋','你们在这条街的家。可以歇脚、点灯，把买到的东西摆上书桌。'],
 [MALL.lobby.id,MALL_NAME,'穿过河畔的玻璃门厅，里面有衣饰、珠宝和家居三个柜台。'],
 [RECORD.points.foyer.id,'河畔唱片铺','沿河步行到店门，从门口走进去。'],
 [SHOP.points.inside.id,'街角食品饮品店','银灯街里的小店，进门可以挑饭团或一起补货。'],
 ['newstreet_0','银灯街口','从老街走进新街，街角有贩卖机和老屋信箱。'],
 ['vending_wait','街角贩卖机','西门常带着器材在这边歇脚。'],
 ['mail_front','老屋信箱','可以把街灯合影和一句话封在这里。'],
 ['next_street_15','灯下路口','新街尽头的长路，适合一起散步。'],
 ['metro_mouth','地铁西口','站外有黄色出口牌，叶言在这附近等人。'],
 ['arcade_entry','东广场街机房','东广场的两台街机。认完广场上的街牌就能进店。'],
 [EAST_AVENUE.id,EAST_AVENUE.label,'从地铁东口出来，沿广场北边的长街走到街尾，可以从另一侧绕回。'],
 ['south_rear_court','南街后巷','绕到灯町背面，一条更安静的旧街。'],
];
export function atlasPlaces(layout,residents=[]){
 const nodes=new Map(layout.nodes.map(n=>[n.id,n]));
 const destinations=Array.isArray(layout.destinations)?layout.destinations.filter(d=>typeof d?.label==='string'&&d.label.trim().length&&d.label.trim().length<=12):[];
 const seen=new Set();
 return [...streetStops,...destinations.map(d=>[d.id,d.label.trim(),'沿街步行到这个地点。']),
  ...residents.map(r=>[r.meet.id,r.name,'通常能在'+r.area+'遇见这位街坊。',true])]
  .filter(([id])=>nodes.has(id)&&!seen.has(id)&&seen.add(id))
  .map(([id,name,description,resident=false])=>({id,name,description,resident,point:nodes.get(id)}));
}
export function mountRouteAtlas(doc,{layout,places,runtime,walk,prepare}){
 const dialog=doc.getElementById('routeAtlas'),plot=doc.getElementById('atlasPlot');
 const canvas=doc.getElementById('atlasDrawing'),map=doc.getElementById('atlasMarkers');
 const list=doc.getElementById('atlasPlaces'),name=doc.getElementById('atlasPlaceName');
 const description=doc.getElementById('atlasDescription'),distance=doc.getElementById('atlasDistance');
 const go=doc.getElementById('atlasGo'),ctx=canvas.getContext('2d');
 const byNode=new Map(layout.nodes.map(n=>[n.id,n]));
 const roads=layout.edges.map(([a,b])=>[byNode.get(a),byNode.get(b)]);
 const keySpots=new Set([MAP_HOME,'n7','n12','river_view',MALL.lobby.id,RECORD.points.foyer.id,SHOP.points.inside.id,'metro_mouth','arcade_entry','south_rear_court',EAST_AVENUE.id]);
 const bounds=layout.nodes.reduce((b,n)=>({
  west:Math.min(b.west,n.x),east:Math.max(b.east,n.x),south:Math.min(b.south,n.z),north:Math.max(b.north,n.z),
 }),{west:Infinity,east:-Infinity,south:Infinity,north:-Infinity});
 const title=doc.getElementById('atlasTitle');title.textContent='街区地图';
 const currentPosition=doc.createElement('span');
 const legend=plot.querySelector('.atlasLegend');
 if(legend){legend.replaceChildren(doc.createElement('i'),currentPosition);}
 go.textContent='导航过去';
 let current=places[0],zoom=1,center=null,preview=null,player=null;
 function draw(){
  const w=plot.clientWidth,h=plot.clientHeight;
  if(!w||!h||!ctx)return;
  const scale=Math.min(Math.max(1,w-64)/Math.max(1,bounds.east-bounds.west),Math.max(1,h-50)/Math.max(1,bounds.north-bounds.south)*1.49)*zoom;
  const focus=center??{x:(bounds.west+bounds.east)/2,z:(bounds.south+bounds.north)/2};
  const xy=p=>[w/2+(p.x-focus.x)*scale,h/2+(p.z-focus.z)*scale*.67-(p.y??0)*scale];
  const dpi=Math.min(window.devicePixelRatio||1,2);
  if(canvas.width!==Math.round(w*dpi)||canvas.height!==Math.round(h*dpi)){
   canvas.width=Math.round(w*dpi);canvas.height=Math.round(h*dpi);
  }
  ctx.setTransform(dpi,0,0,dpi,0,0);ctx.clearRect(0,0,w,h);
  ctx.fillStyle='#9bb0d44d';
  for(let y=12;y<h;y+=10)for(let x=12;x<w;x+=10)ctx.fillRect(x,y,1,1);
  ctx.fillStyle='#b8bad25c';
  for(const [i,[a,b]] of roads.entries()){
   const length=Math.hypot(a.x-b.x,a.z-b.z);
   if(length<1.2)continue;
   for(let t=.08;t<.99;t+=2.25/length){
    const sway=Math.sin(i*14.17+t*7.12),side=i%2===0?1:-1;
    const [x,y]=xy({x:a.x+(b.x-a.x)*t+sway*.38,z:a.z+(b.z-a.z)*t+side*(1.5+Math.abs(sway)*1.5)});
    ctx.fillRect(x,y,1.5,1.5);
   }
  }
  ctx.strokeStyle='#aab8d083';ctx.lineWidth=1.15;ctx.beginPath();
  for(const [a,b] of roads){
   const p=xy(a),q=xy(b);ctx.moveTo(...p);ctx.lineTo(...q);
  }
  ctx.stroke();
  if(preview?.length>1){
   ctx.strokeStyle='#f5c1d4';ctx.lineWidth=2.6;ctx.lineJoin='round';ctx.beginPath();
   ctx.moveTo(...xy(preview[0]));for(const p of preview.slice(1))ctx.lineTo(...xy(p));
   ctx.stroke();
  }
  if(player){
   ctx.fillStyle='#81d3d5';ctx.beginPath();ctx.arc(...xy(player),4.5,0,Math.PI*2);ctx.fill();
  }
  const occupied=[];
  for(const [place,button] of points.slice().sort(([a],[b])=>Number(b.id===MAP_HOME)-Number(a.id===MAP_HOME)||Number(b===current)-Number(a===current))){
   const [x,y]=xy(place.point);
   button.hidden=x<15||x>w-15||y<15||y>h-15||
    (!keySpots.has(place.id)&&place!==current&&zoom===1);
   button.style.left=x+'px';button.style.top=y+'px';
   if(!button.hidden&&y<h-31&&x>=30&&x<=w-30&&
      (place.id===MAP_HOME||place===current||keySpots.has(place.id))&&
      !occupied.some(([a,b])=>Math.abs(x-a)<58&&Math.abs(y-b)<28)){
    button.dataset.mapLabel=place.id===MAP_HOME?'家':place.name;occupied.push([x,y]);
   }else delete button.dataset.mapLabel;
  }
 }
 function select(place){
  if(!place)return;
  current=place;player=runtime.snapshot().player;
  currentPosition.textContent='当前位置：'+miniMapLocation(player,places).name;
  preview=runtime.routePreview('player',place.id);
  const meters=preview?.slice(1).reduce((sum,p,i)=>sum+Math.hypot(p.x-preview[i].x,p.y-preview[i].y,p.z-preview[i].z),0);
  name.textContent=place.name;description.textContent=place.description;
  distance.textContent=meters===undefined?'当前位置暂时走不通':meters<.4?'你就在这里':'步行约 '+Math.ceil(meters)+' 米';
  go.disabled=meters===undefined||meters<.4;
  for(const [item,button] of [...points,...tabs])button.setAttribute('aria-pressed',String(item===place));
  if(zoom>1)center=place.point;
  draw();
 }
 function buttons(where,items,marker){
  return items.map(place=>{
   const button=doc.createElement('button');button.type='button';
   if(marker){button.className='atlas-pin';button.setAttribute('aria-label',place.name+' · 地图标记');button.title=place.name;button.dataset.atlasNode=place.id;
    if(place.id===MAP_HOME)button.classList.add('map-home-pin');}
   else button.textContent=place.name;
   button.onclick=()=>select(place);where.append(button);return [place,button];
  });
 }
 const points=buttons(map,places,true),tabs=buttons(list,places,false);
 function setZoom(value){zoom=Math.max(1,Math.min(3.5,value));center=zoom===1?null:current?.point;draw();}
 doc.getElementById('atlasZoomIn').onclick=()=>setZoom(zoom*1.45);
 doc.getElementById('atlasZoomOut').onclick=()=>setZoom(zoom/1.45);
 doc.getElementById('atlasClose').onclick=()=>dialog.close();
 doc.getElementById('atlasControls').onclick=()=>{dialog.close();prepare('controls');};
 plot.addEventListener('wheel',event=>{event.preventDefault();setZoom(zoom*(event.deltaY<0?1.2:1/1.2));},{passive:false});
 new ResizeObserver(draw).observe(plot);
 go.onclick=()=>{
  if(!current||go.disabled)return;
  const result=walk(current);
  if(result)dialog.close();
  else distance.textContent='路线被挡住了，挪到宽一点的地方再试。';
 };
 return {dialog,open(id){
  if(dialog.open||doc.querySelector('dialog[open]'))return;
  prepare();dialog.showModal();
  zoom=1;center=null;
  select(places.find(place=>place.id===id)??miniMapLocation(runtime.snapshot().player,places).place??current);
 }};
}
