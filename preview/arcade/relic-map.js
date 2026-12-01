import { chestTierFrames, chestOpenFrame, reducedMotion } from './chest-show.js';

const grades = ['#b9bbb2','#b8c9a1','#72ccff','#c79eff','#ffd16b','#ff636b','#ffd4fb'];
const clamp = (n, a, b) => Math.min(Math.max(n,a),b);
const tileHash = (x,y) => ((x*2767 ^ y*1859) >>> 0) % 29 / 29;
const rect = (c, fill, x,y,w,h) => { c.fillStyle=fill; c.fillRect(x,y,w,h); };
function poly(c, fill, points, stroke=null, lw=1.2) {
  c.beginPath();
  points.forEach(([x,y],i)=>i?c.lineTo(x,y):c.moveTo(x,y));
  c.closePath();
  if(fill){c.fillStyle=fill;c.fill();}
  if(stroke){c.strokeStyle=stroke;c.lineWidth=lw;c.stroke();}
}
function ellipse(c, fill, x,y,rx,ry, stroke=null, lw=1.2) {
  c.beginPath(); c.ellipse(x,y,rx,ry,0,0,Math.PI*2);
  if(fill){c.fillStyle=fill;c.fill();}
  if(stroke){c.strokeStyle=stroke;c.lineWidth=lw;c.stroke();}
}
function glow(c, x,y,r, color) {
  const g=c.createRadialGradient(x,y,0,x,y,r);
  g.addColorStop(0,color);g.addColorStop(1,'transparent');
  rect(c,g,x-r,y-r,r*2,r*2);
}
function gem(c,x,y,k, tone) {
  poly(c,tone,[[x,y-k],[x+k*.68,y-k*.22],[x+k*.45,y+k*.57],[x,y+k],[x-k*.61,y+k*.17],[x-k*.68,y-k*.24]]);
  poly(c,'#fffae796',[[x,y-k],[x+k*.68,y-k*.22],[x,y-k*.02],[x-k*.68,y-k*.24]]);
  poly(c,'#14283175',[[x,y-k*.02],[x+k*.68,y-k*.22],[x+k*.45,y+k*.57],[x,y+k]]);
}

function drawWeaponProp(c,x,y,s,weapon){
  c.save();c.translate(x+s*.23,y-s*.02);
  if(weapon==='spear'){
    c.rotate(-.42);
    rect(c,'#a67c52',-s*.025,-s*.24,s*.05,s*.48);
    poly(c,'#e6f0f2',[[0,-s*.36],[s*.07,-s*.20],[-s*.07,-s*.20]],'#ffd894',1);
  } else if(weapon==='bow'){
    c.strokeStyle='#c99b62';c.lineWidth=Math.max(1.8,s*.045);
    c.beginPath();c.arc(-s*.04,0,s*.19,-1.25,1.25);c.stroke();
    c.strokeStyle='#f5e5c8aa';c.lineWidth=1;
    c.beginPath();c.moveTo(s*.02,-s*.18);c.lineTo(s*.02,s*.18);c.stroke();
  } else {
    c.rotate(.48);
    poly(c,'#edf4f6',[[0,-s*.23],[s*.055,-s*.05],[0,s*.05],[-s*.055,-s*.05]],'#d7b272',1);
    rect(c,'#d9ad62',-s*.08,s*.03,s*.16,s*.04);
  }
  c.restore();
}

function pawn(c,x,y,s,coat,hood,down,flash=false,opts={}) {
  const {label='', weapon='', shield=false, badge='', isHero=false} = opts;
  if(flash){coat='#fff6eb';hood='#fff6eb';}
  ellipse(c,'#0d1720b0',x,y+s*.24,s*.31,s*.12);
  if(shield){
    c.beginPath();c.arc(x,y-s*.02,s*.42,0,Math.PI*2);
    c.strokeStyle='#9ae9ffaa';c.lineWidth=Math.max(2,s*.05);c.stroke();
  }
  if(down){
    ellipse(c,coat,x,y+s*.05,s*.28,s*.13,'#ff8d96',1.5);
    return;
  }
  // Cloaked dark-fantasy explorer silhouette with gilded shoulder trim
  poly(c,coat,[[x-s*.17,y-s*.16],[x+s*.17,y-s*.16],[x+s*.27,y+s*.21],[x,y+s*.28],[x-s*.27,y+s*.19]],isHero?'#f2d291':'#88cdc2',1.2);
  poly(c,'#0d162044',[[x,y-s*.15],[x+s*.17,y-s*.16],[x+s*.27,y+s*.21],[x,y+s*.28]]);
  // Scarf / mantle rim
  poly(c,isHero?'#dfb56e':'#75b8b0',[[x-s*.18,y-s*.12],[x+s*.18,y-s*.12],[x+s*.14,y-s*.02],[x-s*.14,y-s*.02]]);
  // Head / hood crest
  ellipse(c,hood,x,y-s*.22,s*.165,s*.155,isHero?'#ffebb9':'#b4eee3',1.2);
  ellipse(c,flash?'#ffffff':'#f1cfb0',x,y-s*.19,s*.098,s*.085);
  if(badge&&!flash){
    c.font=`800 ${Math.max(9,s*.21)}px system-ui`;c.textAlign='center';c.textBaseline='middle';
    c.fillStyle='#14202b';c.fillText(badge,x,y+s*.10);c.textBaseline='alphabetic';
  }
  if(weapon)drawWeaponProp(c,x,y,s,weapon);
  if(label){
    c.font=`700 ${Math.max(10,Math.min(13,s*.23))}px system-ui`;c.textAlign='center';
    const w=c.measureText(label).width+10;
    rect(c,'#0d1520cc',x-w/2,y+s*.31,w,15);
    c.fillStyle=isHero?'#ffe2a6':'#9ce6d7';c.fillText(label,x,y+s*.31+11.5);
  }
}

function drawSpeechBubble(c,x,y,s,text){
  if(!text)return;
  const shown=text.length>16?text.slice(0,15)+'…':text;
  c.save();
  c.font='700 11px system-ui';c.textAlign='center';
  const tw=c.measureText(shown).width+16, bh=22;
  const bx=x-tw/2, by=y-s*.62-bh;
  c.fillStyle='#15212ef2';c.strokeStyle='#f0cf8e';c.lineWidth=1.3;
  c.beginPath();c.roundRect(bx,by,tw,bh,8);c.fill();c.stroke();
  c.fillStyle='#fff6e6';c.fillText(shown,x,by+14.5);
  c.restore();
}

function chest(c,x,y,s,grade,open,sprites,pulse) {
  const tone=grades[grade]||grades[2];
  ellipse(c,'#091119b8',x,y+s*.21,s*.39,s*.14);
  if(!open){
    glow(c,x,y,s*(grade>=4?1.05:.85),tone+(grade>=4?'55':'38'));
    if(grade>=5){
      c.beginPath();c.arc(x,y+s*.02,s*(.46+pulse*.05),0,Math.PI*2);
      c.strokeStyle=tone+'88';c.lineWidth=1.8;c.stroke();
    }
  }
  const sprite=open?sprites.open:(sprites[clamp(grade,2,5)]||sprites[2]);
  if(sprite?.complete&&sprite.naturalWidth){
    const lift=!open&&grade>=4?Math.sin(pulse*Math.PI)*s*.035:0;
    c.drawImage(sprite,x-s*.58,y-s*.58-lift,s*1.16,s*1.08);
    if(!open&&grade>=4){
      // Gilded crown glints for Gold/Crimson/Prismatic chests
      gem(c,x,y-s*.48-lift,s*.075,tone);
    }
    return;
  }
  poly(c,'#443829',[[x-s*.30,y],[x+s*.30,y],[x+s*.27,y+s*.19],[x-s*.27,y+s*.19]]);
  poly(c,open?'#4c534e':'#776043',[[x-s*.33,y],[x-s*.22,y-s*(open?.25:.16)],[x+s*.24,y-s*(open?.25:.16)],[x+s*.32,y]]);
  rect(c,tone,x-s*.32,y-s*.025,s*.64,s*.042);
  if(!open) gem(c,x,y+s*.055,s*.08,tone);
}

function gate(c,x,y,s,pulse) {
  glow(c,x,y,s*1.35,'#72e0cc66');
  c.beginPath(); c.moveTo(x-s*.36,y+s*.26);c.lineTo(x-s*.36,y-s*.08);
  c.arc(x,y-s*.08,s*.36,Math.PI,0);c.lineTo(x+s*.36,y+s*.26);c.closePath();
  c.fillStyle='#17383e';c.fill();c.strokeStyle='#b6d9ce';c.lineWidth=s*.072;c.stroke();
  for(let i=-2;i<=2;i++) rect(c,`rgba(130,242,216,${.45+pulse*.35})`,x+i*s*.099,y-s*.19,s*.024,s*.37);
  gem(c,x,y-s*.32,s*.09,'#98ffe8');
}

function guard(c,x,y,s,m,flash=false,pulse=0) {
  ellipse(c,'#0d151db8',x,y+s*.24,s*.33,s*.12);
  if(m.windup){
    c.beginPath();c.arc(x,y,s*(.45+pulse*.06),0,Math.PI*2);
    c.strokeStyle='#ff6b72aa';c.lineWidth=2.2;c.stroke();
  }
  const hi=flash?'#fff6e6':null;
  if(m.kind===0){
    // 洞穴徘徊者 · 幽影潜伏者：尖帽暗紫披风 + 冰蓝双瞳 + 弯刃
    poly(c,hi||(m.windup?'#7e3d57':'#3c3356'),
      [[x,y-s*.40],[x+s*.28,y-s*.06],[x+s*.34,y+s*.24],[x+s*.08,y+s*.16],[x,y+s*.27],[x-s*.08,y+s*.16],[x-s*.34,y+s*.24],[x-s*.28,y-s*.06]],
      '#8f7db8',1.1);
    ellipse(c,hi||'#171324',x,y-s*.14,s*.15,s*.12);
    rect(c,m.windup?'#ffdd88':'#8df3ff',x-s*.09,y-s*.17,s*.05,s*.032);
    rect(c,m.windup?'#ffdd88':'#8df3ff',x+s*.04,y-s*.17,s*.05,s*.032);
    // Twin shadow daggers
    poly(c,'#cfdce6',[[x+s*.24,y+s*.02],[x+s*.40,y-s*.14],[x+s*.30,y+s*.10]]);
  } else if(m.kind===1){
    // 铠甲守卫 · 重甲盾卫：青铜重甲肩铠 + 塔盾 + 绯红面甲缝
    poly(c,hi||(m.windup?'#8f4844':'#594e56'),
      [[x-s*.30,y-s*.24],[x+s*.30,y-s*.24],[x+s*.26,y+s*.24],[x-s*.26,y+s*.24]],
      '#c7a26d',1.5);
    // Helmet crest
    poly(c,hi||'#75696c',[[x-s*.18,y-s*.36],[x+s*.18,y-s*.36],[x+s*.21,y-s*.14],[x-s*.21,y-s*.14]],'#d8b57c',1.2);
    rect(c,'#1a1418',x-s*.15,y-s*.26,s*.30,s*.065);
    rect(c,m.windup?'#ffea8a':'#ff6b6b',x-s*.11,y-s*.245,s*.22,s*.032);
    // Tower shield on left flank
    poly(c,hi||'#3f4e59',[[x-s*.39,y-s*.14],[x-s*.16,y-s*.14],[x-s*.16,y+s*.20],[x-s*.27,y+s*.30],[x-s*.39,y+s*.20]],'#dfbc7a',1.6);
  } else if(m.kind===2){
    // 狂热祭司 · 提灯祭司：高角兜帽长袍 + 悬浮灵火提灯
    poly(c,hi||(m.windup?'#7e3c50':'#49354d'),
      [[x,y-s*.44],[x+s*.19,y-s*.20],[x+s*.26,y+s*.25],[x-s*.26,y+s*.25],[x-s*.19,y-s*.20]],
      '#d9a574',1.2);
    poly(c,hi||'#d4aa72',[[x-s*.10,y-s*.20],[x+s*.10,y-s*.20],[x,y+s*.20]]);
    ellipse(c,hi||'#1a1420',x,y-s*.24,s*.11,s*.09);
    rect(c,'#ffca78',x-s*.06,y-s*.26,s*.12,s*.03);
    // Floating lantern staff
    rect(c,'#b8915c',x+s*.26,y-s*.28,s*.04,s*.52);
    glow(c,x+s*.28,y-s*.30,s*.26,'#ff9b6699');
    gem(c,x+s*.28,y-s*.30,s*.09,m.windup?'#ff5b62':'#ffca76');
  } else {
    // 遗迹哨兵 · 守墓精英：鎏金黑曜巨像 + 冠冕光环 + 巨剑
    glow(c,x,y-s*.08,s*.68,'#ffbe5a40');
    poly(c,hi||(m.windup?'#8a363e':'#362f3e'),
      [[x,y-s*.49],[x+s*.14,y-s*.33],[x+s*.36,y-s*.34],[x+s*.34,y+s*.26],[x,y+s*.33],[x-s*.34,y+s*.26],[x-s*.36,y-s*.34],[x-s*.14,y-s*.33]],
      '#f5ca79',1.8);
    rect(c,'#18121b',x-s*.19,y-s*.22,s*.38,s*.10);
    ellipse(c,'#ffdf8a',x-s*.09,y-s*.17,s*.045,s*.045);
    ellipse(c,'#ffdf8a',x+s*.09,y-s*.17,s*.045,s*.045);
    // Golden greatsword
    poly(c,'#ffe7b0',[[x+s*.34,y-s*.42],[x+s*.41,y-s*.16],[x+s*.36,y+s*.22],[x+s*.30,y-s*.16]],'#b87c2b',1.2);
  }
  // Weakness mark reticle (Scout pulse / Bow skill)
  if(m.marked){
    c.beginPath();
    c.moveTo(x,y-s*.58);c.lineTo(x+s*.12,y-s*.46);c.lineTo(x,y-s*.34);c.lineTo(x-s*.12,y-s*.46);c.closePath();
    c.strokeStyle='#7ef2ff';c.lineWidth=1.8;c.stroke();
    c.fillStyle='#ffe89c';c.fill();
  }
  // Accurate HP bar using authoritative maxHp
  const maxHp=Math.max(m.maxHp||12, m.hp, 1);
  const bw=s*.52, bh=Math.max(4,s*.07);
  rect(c,'#101822e0',x-bw/2,y-s*.52,bw,bh);
  rect(c,m.kind===3?'#ffb85c':m.windup?'#ff5c6a':'#e38a72',x-bw/2+1,y-s*.52+1,(bw-2)*clamp(m.hp/maxHp,0,1),bh-2);
}

function strikeVector(hit) {
  const dx=hit.x-(hit.sourceX??hit.x),dy=hit.y-(hit.sourceY??hit.y);
  const length=Math.hypot(dx,dy);
  return length?[dx/length,dy/length]:[0,0];
}

function drawContact(c,hit,at,size,elapsed,reduced) {
  const [x,y]=at, [dx,dy]=strikeVector(hit);
  const age=clamp(elapsed/380,0,1);
  const isCombo=hit.style==='combo', isCrit=hit.style==='crit';
  const color=hit.style==='block'?'#9cecff':hit.style==='enemy'?'#ff7d85':isCombo?'#ffe47a':isCrit?'#ffbe6b':'#ffe6b2';
  if(!reduced){
    const angle=Math.atan2(dy,dx);
    const arc=hit.style==='blade'||hit.style==='sweep'||hit.style==='enemy'||isCombo||isCrit;
    const slash=clamp(1-elapsed/165,0,1);
    if(slash>0){
      c.save();c.translate(x,y);c.rotate(angle);c.globalAlpha=slash*.94;
      c.strokeStyle=color;c.lineWidth=size*(isCombo?.08:.055);c.lineCap='round';
      c.beginPath();
      if(arc){
        c.ellipse(-size*.24,0,size*.48,size*.50,0,-1.2,1.1);
        if(isCombo){
          c.stroke();c.beginPath();c.strokeStyle='#ffffff';c.lineWidth=size*.045;
          c.ellipse(size*.12,0,size*.46,size*.46,0,2.0,4.2);
        }
      } else if(hit.style==='block'){
        c.arc(0,0,size*.28,-1.3,1.3);
      } else {
        c.moveTo(-size*(hit.style==='bow'?1.18:.72),size*.02);c.lineTo(size*.22,0);
      }
      c.stroke();c.restore();
    }
    c.globalAlpha=(1-age)*.88;
    const count=isCombo?16:hit.defeated?14:hit.damage>=3?10:6;
    for(let i=0;i<count;i++){
      const direction=angle+(i-(count-1)/2)*.35;
      const rayX=Math.cos(direction),rayY=Math.sin(direction);
      const distance=size*(.08+age*(.30+i%4*.14));
      const px=x+rayX*distance,py=y+rayY*distance+age*age*size*.12;
      c.strokeStyle=i%3===0?'#fff9e8':color;
      c.lineWidth=1.3+i%2;
      c.beginPath();c.moveTo(px,py);
      c.lineTo(px+rayX*size*.10*(1-age),py+rayY*size*.10*(1-age));c.stroke();
    }
  }
  c.globalAlpha=clamp((1-age)*1.6,0,1);
  c.textAlign='center';
  const fontSize=Math.max(13,Math.min(26,size*(isCombo?.48:.40)));
  c.font=`900 ${fontSize}px system-ui`;
  c.lineWidth=3.5;c.strokeStyle='#12161e';c.fillStyle=color;
  const label=hit.style==='block'?'格挡':isCombo?`合击 −${hit.damage}`:isCrit?`暴击 −${hit.damage}`:`−${hit.damage}`;
  const rise=reduced?0:age*size*.42;
  c.strokeText(label,x,y-size*.58-rise);c.fillText(label,x,y-size*.58-rise);
  c.globalAlpha=1;
}

function stoneTile(c,tile,x,y,s,col,row) {
  const n=tileHash(col,row), warm=col>=16||row<=3, moss=tile===2||row>=11;
  if(tile===1){
    rect(c,'#1d252e',x,y,s,s);
    const cap=c.createLinearGradient(x,y,x,y+s*.81);
    cap.addColorStop(0,warm?'#756458':'#5d6870');
    cap.addColorStop(.8,warm?'#514641':'#3d4953');
    rect(c,cap,x+1,y,s-2,s*.82);
    rect(c,'#a0a6a129',x+1,y,s-2,2);
    const courses=4;
    for(let r=0;r<courses;r++){
      const line=y+1+r*s*.20, offset=(r%2)*s*.25;
      rect(c,'#141b23a0',x,line+s*.18,s,1);
      for(let k=0;k<3;k++){
        const joint=offset+k*s*.36;
        if(joint<s-1)rect(c,'#19232b93',x+joint,line,1,s*.19);
        if(joint+2<s-1)rect(c,'#d9cbb82c',x+joint+2,line+1,Math.min(s*.34,s-joint-2),1);
      }
    }
    rect(c,'#222930',x,y+s*.80,s,s*.20);
    if(n>.52) {
      rect(c,'#657d5c5f',x+s*.64,y+s*.59,s*.26,s*.19);
      rect(c,'#7f93623c',x+s*.73,y+s*.55,s*.16,s*.21);
    }
    return;
  }
  const slab=warm ? ['#4e4746','#51494a','#544b49'] : moss ? ['#343f43','#3d4844','#454a42'] : ['#414952','#434a51','#3c4650'];
  rect(c,tile===3?'#625348':slab[Math.floor(n*3)],x,y,s+.3,s+.3);
  for(let j=0;j<3;j++){
    const fy=y+s*j/3;
    rect(c,'#19243190',x,fy+s*.315,s,1);
    rect(c,'#d3c7ab24',x,fy+1,s,1);
    rect(c,'#17223268',x+(j%2?.35:.65)*s,fy,1,s*.33);
  }
  for(let j=0;j<7;j++){
    const dx=tileHash(col+j*13,row+.1),dy=tileHash(row+j*27,col+.7);
    rect(c,j%3?'#171c252a':'#d4c6aa26',x+dx*s*.87,y+dy*s*.9,1+dx*3,1+dy*2);
  }
  if(tile===3){
    poly(c,'#8c746055',[[x+3,y+s*.44],[x+s*.69,y+2],[x+s*.73,y+s*.37],[x+s*.92,y+s*.70]]);
    c.strokeStyle='#251e288d';c.beginPath();c.moveTo(x+s*.14,y+s*.69);
    c.lineTo(x+s*.35,y+s*.61);c.lineTo(x+s*.46,y+s*.26);c.lineTo(x+s*.83,y+s*.16);c.stroke();
  }
}
function lantern(c,x,y,s,tone){
  glow(c,x,y,s*1.06,tone+'61');
  ellipse(c,'#22232b91',x,y+s*.13,s*.21,s*.077);
  rect(c,'#473a38',x-s*.12,y+s*.10,s*.24,s*.08);
  poly(c,'#a48b57',[[x-s*.14,y-s*.14],[x+s*.14,y-s*.14],[x+s*.09,y+s*.14],[x-s*.09,y+s*.14]]);
  poly(c,tone,[[x-s*.06,y-s*.11],[x+s*.06,y-s*.11],[x+s*.05,y+s*.08],[x-s*.05,y+s*.08]]);
  rect(c,'#ffe2accc',x-s*.019,y-s*.117,s*.038,s*.16);
}

export function relicMap(canvas) {
  const c=canvas.getContext('2d',{alpha:false});
  let view, frame=0, focus=null, impact=null, lastArgs;
  const sprites={open:new Image()};
  sprites.open.src=chestOpenFrame;
  for(const [g,src] of Object.entries(chestTierFrames)){
    const img=new Image();img.src=src;sprites[g]=img;
  }
  const relayout=()=>{if(lastArgs)map.paint(...lastArgs);};
  for(const img of Object.values(sprites))img.addEventListener('load',relayout);
  function animate(){
    if(!frame)frame=requestAnimationFrame(()=>{
      frame=0;
      if(lastArgs)map.paint(...lastArgs);
    });
  }
  let movement=null;
  const map={
    hit(before,hits){
      if(!hits.length)return;
      const heavy=hits.some(hit=>hit.defeated||hit.target==='player'||hit.style==='sweep'||hit.style==='combo');
      impact={before,hits:hits.slice(-12),start:performance.now(),pause:heavy?58:38,heavy};
    },
    clear(){
      if(frame)cancelAnimationFrame(frame);
      frame=0;focus=impact=lastArgs=movement=null;
    },
    paint(s, selected, camera, overview, shot, meta={}) {
      const previous=lastArgs?.[0];
      if(previous&&previous!==s&&previous.floor===s.floor)movement={from:previous,at:performance.now()};
      else if(previous&&previous.floor!==s.floor)movement=null;
      lastArgs=[s,selected,camera,overview,shot,meta];
      const width=canvas.clientWidth, height=canvas.clientHeight;
      if(!width || !height)return;
      const dpr=Math.min(devicePixelRatio||1,1.75);
      if(canvas.width!==Math.round(width*dpr)||canvas.height!==Math.round(height*dpr)){canvas.width=Math.round(width*dpr);canvas.height=Math.round(height*dpr);}
      c.setTransform(dpr,0,0,dpr,0,0);
      const now=performance.now(), reduced=reducedMotion.matches;
      const pulse=reduced?.5:(.5+.5*Math.sin(now*.0045));
      if(impact&&now-impact.start>395)impact=null;
      const elapsed=impact?now-impact.start:0;
      const hits=impact?.hits||[];
      const pose=impact&&!reduced&&elapsed<impact.pause?impact.before:s;
      const regular=clamp(Math.min(width/10,height/6.5),34,76);
      if(shot?.id!==focus?.box?.id){
        const previous=focus?.box;
        focus={box:shot,anchor:shot||previous,started:now};
      }
      const transition=focus?(reduced?1:clamp((now-focus.started)/310,0,1)):1;
      const settle=1-(1-transition)**3, push=focus?.anchor?(shot?settle:1-settle):0;
      const anchor=focus?.anchor||s.hero;
      const size=regular*(1+push*.37), hero=pose.hero;
      const travel=movement&&!reduced?clamp((now-movement.at)/95,0,1):1;
      if(travel<1)animate();
      const blend=(a,b)=>a+(b-a)*travel;
      const heroX=blend((movement?.from.hero.x??s.hero.x)+(movement?.from.offsetX||0)/100,s.hero.x+(s.offsetX||0)/100);
      const heroY=blend((movement?.from.hero.y??s.hero.y)+(movement?.from.offsetY||0)/100,s.hero.y+(s.offsetY||0)/100);
      const aimX=heroX+(anchor.x-heroX)*push*.92;
      const aimY=heroY+(anchor.y-heroY)*push*.84;
      const recoil=impact&&!reduced?(1-clamp(elapsed/190,0,1))**2*(impact.heavy?6.2:3.0):0;
      const baseX=width*.50-(aimX+.5)*size, baseY=height*(.48+.07*push)-(aimY+.5)*size;
      const ox=baseX+Math.cos(elapsed*.12)*recoil, oy=baseY+Math.sin(elapsed*.18)*recoil*.64;
      view={size,ox:baseX,oy:baseY,w:s.w,h:s.h};
      if(impact||transition<1||s.mobs.some(m=>m.windup)||s.chests.some(b=>!b.opened&&(b.shellGrade??b.grade)>=4))animate();
      const air=c.createRadialGradient(width*.5,height*.45,4,width*.5,height*.45,Math.max(width,height)*.7);
      air.addColorStop(0,'#253944');air.addColorStop(.48,'#172630');air.addColorStop(1,'#101823');
      rect(c,air,0,0,width,height);
      for(let i=0;i<83;i++){
        const px=width*tileHash(i,i*19+9),py=height*tileHash(i*13,i+37);
        ellipse(c,i%5===0?'#a6b4ae22':'#91a9a01c',px,py,i%5===0?1.5:1,1);
      }
      const centre=(x,y)=>[ox+(x+.5)*size,oy+(y+.5)*size];
      for(let y=0;y<s.h;y++) for(let x=0;x<s.w;x++) {
        const tile=s.tiles[y*s.w+x];
        if(tile<0) continue;
        const tx=ox+x*size, ty=oy+y*size;
        if(tx+size<0||ty+size<0||tx>width||ty>height)continue;
        stoneTile(c,tile,tx,ty,size,x,y);
      }
      if(s.w===23) {
        for(const [x,y,tone] of [[2,2,'#ebba75'],[6,3,'#e7a881'],[3,9,'#bbd0c4'],[11,5,'#eec78a'],[17,8,'#e9ab75'],[19,11,'#c5b3ec'],[6,12,'#89c3bb']]){
          if(s.tiles[y*s.w+x]<0)continue;
          lantern(c,...centre(x,y),size*.76,tone);
        }
        for(const [x,y] of [[4,5],[12,5],[20,7],[20,10]]){
          if(s.tiles[y*s.w+x]<0)continue;
          const [cx,cy]=centre(x,y);
          ellipse(c,'#b2996550',cx,cy,size*.39,size*.40);
          ellipse(c,'#332c32a5',cx,cy,size*.32,size*.33);
          gem(c,cx,cy,size*.14,'#b6966d6d');
        }
      }
      if(s.tiles[2*s.w+2]>=0){
        const [cx,cy]=centre(2,2);
        c.beginPath();c.arc(cx,cy,size*.34,0,Math.PI*2);c.strokeStyle='#a5b9ad40';c.lineWidth=1.3;c.stroke();
        poly(c,'#c7bba268',[[cx,cy-size*.19],[cx+size*.11,cy],[cx,cy+size*.19],[cx-size*.11,cy]]);
      }
      const fog=c.createRadialGradient(width/2,height*.46,size*.48,width/2,height*.46,Math.max(width,height)*.68);
      fog.addColorStop(0,'#0b172500');fog.addColorStop(.72,'#0b17254a');fog.addColorStop(1,'#0b1725cd');
      rect(c,fog,0,0,width,height);
      for(const [x,y] of s.route){
        const [cx,cy]=centre(x,y);
        ellipse(c,'#c3d8b85f',cx,cy,size*.045,size*.045);
      }
      // Telegraph hazard zones: clear red pulsing fill + border so real-time dodging is instant!
      for(const m of s.mobs)if(m.windup){
        for(const [dx,dy] of [[0,0],[-1,0],[1,0],[0,-1],[0,1],...(m.kind>=2?[[-2,0],[2,0],[0,-2],[0,2]]:[])]){
          const x=m.x+dx,y=m.y+dy;
          if(x<0||x>=s.w||y<0||y>=s.h||![0,2,3].includes(s.tiles[y*s.w+x]))continue;
          const [cx,cy]=centre(x,y);
          rect(c,`rgba(235,84,96,${.22+pulse*.18})`,cx-size/2+2,cy-size/2+2,size-4,size-4);
          c.strokeStyle=`rgba(255,148,142,${.45+pulse*.35})`;c.lineWidth=1.4;
          c.strokeRect(cx-size/2+2,cy-size/2+2,size-4,size-4);
        }
      }
      if(s.exitX>=0) gate(c,...centre(s.exitX,s.exitY),size,pulse);
      for(const site of s.sites)if(!site.spent){
        const [x,y]=centre(site.x,site.y);
        const tone=({echo:'#b98c71',trap:'#cc8c77',stairs:'#e2af71',portal:'#c98be3',breach:'#bd7366',fountain:'#84c9bc',lens:'#9bbfe1',seal_switch:'#c3b981',altar:'#c099c7'})[site.kind]||'#a8ab9a';
        ellipse(c,'#16282f',x,y+size*.12,size*.29,size*.11);
        gem(c,x,y,size*.18,tone);
      }
      for(const site of s.sites)if(!site.spent&&['stairs','portal','breach'].includes(site.kind)){
        const [x,y]=centre(site.x,site.y);
        c.textAlign='center';c.font=`700 ${Math.max(12,size*.35)}px system-ui`;
        c.fillStyle='#fff3d5';c.fillText({stairs:'⇅',portal:'◎',breach:'✧'}[site.kind],x,y+size*.07);
      }
      for(const box of s.chests){
        c.globalAlpha=shot&&shot.id===box.id?Math.max(0,1-push*1.7):1;
        const g=box.glowGrade??box.shellGrade??box.grade??2;
        chest(c,...centre(box.x,box.y),size,g,box.opened,sprites,pulse);
      }
      c.globalAlpha=1;
      for(const drop of pose.drops) gem(c,...centre(drop.x,drop.y),size*.14,grades[drop.loot.grade]||grades[2]);
      function entity(target,tx,ty,draw){
        const hit=hits.find(event=>event.target===target&&event.damage>0);
        const [x,y]=centre(tx,ty);
        if(!hit||reduced||elapsed>=290){
          const swing=hits.find(event=>event.sourceX===tx&&event.sourceY===ty&&
            (target.startsWith('mob:')===(event.style==='enemy'||event.style==='block')));
          const lunge=swing&&!reduced?Math.sin(Math.PI*clamp(elapsed/150,0,1))*size*.18:0;
          const [dx,dy]=swing?strikeVector(swing):[0,0];
          draw(x+dx*lunge,y+dy*lunge,false);
          return;
        }
        const [dx,dy]=strikeVector(hit), t=clamp(elapsed/265,0,1);
        const bump=elapsed<(impact?.pause||0)?0:Math.sin(t*Math.PI)*(1-t);
        const strength=hit.defeated?.38:hit.target==='player'?.32:.26;
        const squash=(1-t)**3*.19, angle=Math.atan2(dy,dx);
        c.save();
        c.translate(x+size*bump*strength*dx,y+size*bump*strength*dy);
        c.rotate(angle);c.scale(1-squash,1+squash*.88);c.rotate(-angle);
        if(hit.defeated&&target.startsWith('mob:'))c.globalAlpha=1-clamp((elapsed-75)/190,0,1);
        draw(0,0,elapsed<72);
        c.restore();
      }
      const fallen=impact&&!reduced&&elapsed<265&&pose===s
        ?impact.before.mobs.filter(m=>hits.some(h=>h.defeated&&h.target==='mob:'+m.id)&&
          !s.mobs.some(current=>current.id===m.id)): [];
      for(const foe of [...pose.mobs,...fallen]) {
        const id='mob:'+foe.id, contact=hits.find(h=>h.target===id&&h.damage>0);
        const slide=contact&&!reduced?clamp((elapsed-180)/100,0,1):1;
        const from=movement?.from.mobs.find(m=>m.id===foe.id);
        const tx=contact?contact.x+(foe.x-contact.x)*slide:blend(from?.x??foe.x,foe.x);
        const ty=contact?contact.y+(foe.y-contact.y)*slide:blend(from?.y??foe.y,foe.y);
        entity(id,tx,ty,(x,y,flash)=>guard(c,x,y,size,foe,flash,pulse));
        if(shot&&foe.alert>0&&!contact?.defeated) {
          const [fx,fy]=centre(foe.x,foe.y);
          const edgeX=clamp(fx,20,width-20),edgeY=clamp(fy,20,height-20);
          const threatening=foe.windup?'#ffd29d':'#e69f81';
          c.font='600 '+Math.max(11,Math.min(size*.27,17))+'px system-ui';c.textAlign='center';
          c.strokeStyle='#25222a';c.lineWidth=4;
          const tag=foe.windup?'蓄力':'守卫';
          c.strokeText(tag,edgeX,edgeY-size*.46);c.fillStyle=threatening;c.fillText(tag,edgeX,edgeY-size*.46);
        }
      }
      const allyNames=meta.allyNames||{};
      const speeches=meta.speeches||{};
      const allyColors=[['#4e959c','#2c5360'],['#6f7eb8','#3a446d'],['#9a749e','#543a59']];
      pose.allies.forEach((mate,idx)=>{
        const [coat,hood]=allyColors[idx%allyColors.length];
        const name=allyNames[mate.id]||'伙伴';
        const guarding=s.guardedBy===mate.id;
        entity(mate.id,mate.x,mate.y,(x,y,flash)=>pawn(c,x,y,size,coat,hood,mate.hp===0,flash,{
          label:name, badge:name.slice(0,1), shield:guarding, weapon:'blade',
        }));
        const bubble=speeches[mate.id];
        if(bubble&&now-bubble.at<5200){
          const [ax,ay]=centre(mate.x,mate.y);
          drawSpeechBubble(c,ax,ay,size,bubble.text);
        }
      });
      const px=pose===s?heroX:hero.x;
      const py=pose===s?heroY:hero.y;
      const [x,y]=centre(px,py);
      glow(c,x,y,size*.98,'#ffe9a838');
      entity('player',px,py,(x,y,flash)=>pawn(c,x,y,size,'#9d7548','#e7c589',hero.hp===0,flash,{
        label:'你', weapon:s.equipped||'blade', shield:Boolean(s.guarding||s.guardedBy), isHero:true,
      }));
      for(const hit of hits)drawContact(c,hit,centre(hit.x,hit.y),size,elapsed,reduced);
      if(selected){
        const [sx,sy]=centre(...selected),t=size*.87;
        c.strokeStyle='#ecd09b';c.lineWidth=1.5;
        c.strokeRect(sx-t/2,sy-t/2,t,t);
      }
    },
    pick(px,py) {
      if(!view)return null;
      const x=Math.floor((px-view.ox)/view.size),y=Math.floor((py-view.oy)/view.size);
      return x>=0&&y>=0&&x<view.w&&y<view.h?[x,y]:null;
    }
  };
  return map;
}
