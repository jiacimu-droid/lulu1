const lookup = id => document.getElementById(id);
const asset = name => new URL('./art/' + name, import.meta.url).href;
export const chestFrames = Array.from({length:9}, (_,i) => asset(`chest-${i}.webp`));
export const chestTierFrames = {
  2: asset('chest-tier-2.webp'),
  3: asset('chest-tier-3.webp'),
  4: asset('chest-tier-4.webp'),
  5: asset('chest-tier-5.webp'),
  6: asset('chest-tier-5.webp'),
};
export const chestOpenFrame = asset('chest-open.webp');
export const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
const clamp = (n,a=0,b=1) => Math.max(a,Math.min(b,n));
const mix = (a,b,t) => a+(b-a)*t;
const ease = t => t*t*(3-2*t);
const easeOutCubic = t => 1 - (1 - t) ** 3;
const appraisal = new Intl.NumberFormat('zh-CN');
export const lootValue = item => appraisal.format(item.value);
export const prismRank = item => gradeOf(item)!==6||!Number.isFinite(item.value)?'':item.value>=800000?'永恒幻彩':item.value>=450000?'无瑕幻彩':item.value>=280000?'璀璨幻彩':'寻常幻彩';

// Rank changes both the colour and the shape of the light.
const grades = [
  {name:'普通', light:['#d7caba'], beams:0, sparks:6, halo:0, height:.22},
  {name:'精良', light:['#9de5b5'], beams:2, sparks:10, halo:0, height:.30},
  {name:'稀有', light:['#72ccff','#b6e6ff'], beams:3, sparks:14, halo:1, height:.40},
  {name:'珍贵', light:['#c79eff','#f0c5ff'], beams:4, sparks:20, halo:1, height:.54},
  {name:'史诗', light:['#ffd16b','#fff2be'], beams:6, sparks:28, halo:2, height:.64},
  {name:'传说', light:['#ff5e66','#ffbe85'], beams:8, sparks:38, halo:3, height:.74},
  {name:'传世秘宝', light:['#ffd8ff','#8ef3e6','#adbcff','#fff0b2','#ffa8d5'], beams:10, sparks:48, halo:4, height:.82}
];
const palette = grade => grades[clamp(Number(grade)||0,0,6)];
export function gradeOf(item) {
  if (item.displayGrade >= 0) return Math.max(2,item.displayGrade);
  if (item.grade >= 0) return Math.max(2,item.grade);
  if (item.name==='晨星之核') return 6;
  if (item.name==='封印之心') return 5;
  if (item.tier==='PRECIOUS') return item.value>=460?4:3;
  return 2;
}

let audio;
let strikeBuffer;
let lastImpact = -Infinity;
export function primeGameSound() {
  try {
    const engine=window.AudioContext||window.webkitAudioContext;
    if(engine){audio??=new engine();if(audio.state==='suspended')audio.resume().catch(()=>{});}
  } catch { /* Audio is optional on this device. */ }
}

function note(freq,delay,duration,strength,type='sine') {
  if(audio?.state!=='running')return;
  const now=audio.currentTime+delay;
  const wave=audio.createOscillator(), vol=audio.createGain();
  wave.type=type;
  wave.frequency.value=freq;
  vol.gain.setValueAtTime(.0001,now);
  vol.gain.exponentialRampToValueAtTime(strength,now+.012);
  vol.gain.exponentialRampToValueAtTime(.0001,now+duration);
  wave.connect(vol).connect(audio.destination);
  wave.start(now);
  wave.stop(now+duration);
}

export function playHarp() {
  primeGameSound();
  [392,494,587,784].forEach((pitch,index)=>note(pitch,index*.15,.45,.085));
}

export function playImpact(hit) {
  if(audio?.state!=='running' || audio.currentTime-lastImpact<.07)return;
  lastImpact=audio.currentTime;
  if(!strikeBuffer){
    const rate=audio.sampleRate;
    strikeBuffer=audio.createBuffer(1,Math.ceil(rate*.24),rate);
    const pcm=strikeBuffer.getChannelData(0);
    let noise=71, fast=0, slow=0;
    const smoothing=1-Math.exp(-8200/rate), body=1-Math.exp(-1800/rate);
    for(let i=0;i<pcm.length;i++){
      const t=i/rate;
      noise=(Math.imul(noise,1664525)+1013904223)>>>0;
      const white=noise/2147483648-1;
      fast+=smoothing*(white-fast);slow+=body*(white-slow);
      const low=Math.sin(2*Math.PI*(104*t-185*t*t))*.62*Math.exp(-t*24);
      const crack=(fast-slow)*.77*Math.exp(-t*68);
      const wind=(white-fast)*.22*Math.exp(-t*27);
      pcm[i]=(low+crack+wind)*Math.min(1,i/40);
    }
  }
  const source=audio.createBufferSource(), gain=audio.createGain();
  source.buffer=strikeBuffer;
  source.playbackRate.value=({block:1.72,bow:1.32,enemy:.78,sweep:.91,spear:1.09,chest:.94,combo:1.18,crit:1.25})[hit.style]||1;
  gain.gain.value=hit.style==='block'?.26:hit.style==='chest'?.45:hit.style==='combo'?.52:hit.defeated||hit.target==='player'?.48:.36;
  source.connect(gain).connect(audio.destination);
  source.start();
  if(hit.style==='block')note(980,0,.11,.07,'triangle');
  if(hit.style==='combo'){note(587,0,.16,.09,'triangle');note(880,.05,.22,.085,'triangle');}
  if(hit.style==='crit')note(740,0,.14,.075,'triangle');
}

const treasureSilhouettes = {
  '晨星之核':'star','封印之心':'star','哨兵之核':'star',
  '永夜结晶':'crystal','幽蓝宝石':'crystal','暗影碎片':'crystal','深海珍珠':'pearl',
  '星穹冠冕':'crown','星河沙漏':'hourglass','冰魄竖琴':'harp','黎明权杖':'sceptre',
  '黄金天球仪':'orbit','王室密匣':'case','琥珀音匣':'case','锈蚀铜杯':'cup',
  '秘仪短杖':'sceptre','旅人哨笛':'sceptre','暮光戒指':'ring',
  '月银胸针':'pendant','月蚀吊坠':'pendant','猫眼胸章':'pendant',
  '石刻铭牌':'tablet','破损星图':'tablet','银线书签':'tablet','祭司秘纹':'tablet',
  '铜制罗盘':'orbit','旧日怀表':'orbit',
};
const artCache=new Map();
const illustrated1=['铜制罗盘','月银胸针','冰魄竖琴','星穹冠冕','晨星之核','石雕徽记'];
const illustrated2=['黄金天球仪','王室密匣','遗迹王印','星河沙漏','永夜结晶','黎明权杖'];
const collectionImage1=new Image();
const collectionImage2=new Image();
export function prepareTreasureArt(){
  if(!collectionImage1.getAttribute('src'))collectionImage1.src=asset('relic-treasures.webp');
  if(!collectionImage2.getAttribute('src'))collectionImage2.src=asset('relic-treasures-2.webp');
  return Promise.allSettled([collectionImage1.decode(),collectionImage2.decode()]);
}
export function lootAsset(item) {
  const grade=gradeOf(item), tier=prismRank(item), key=item.name+':'+grade+':'+tier;
  if(artCache.has(key))return artCache.get(key);
  const canvas=document.createElement('canvas');
  canvas.width=canvas.height=256;
  const c=canvas.getContext('2d');
  const plate1=illustrated1.indexOf(item.name);
  const plate2=illustrated2.indexOf(item.name);
  const img=plate1>=0?collectionImage1:plate2>=0?collectionImage2:null;
  const plate=plate1>=0?plate1:plate2;
  if(img&&plate>=0&&img.naturalWidth>0){
    const w=img.naturalWidth/3,h=img.naturalHeight/2;
    c.drawImage(img,plate%3*w,Math.floor(plate/3)*h,w,h,0,0,256,256);
    if(tier&&tier!=='寻常幻彩'){
      const count=tier==='永恒幻彩'?3:tier==='无瑕幻彩'?2:1;
      c.save();c.translate(128,128);c.globalCompositeOperation='screen';
      for(let i=0;i<count;i++){const g=c.createLinearGradient(-100,-100,100,100);['#ffd8ff','#8ef3e6','#adbcff','#fff0b2'].forEach((v,j)=>g.addColorStop(j/3,v));c.strokeStyle=g;c.lineWidth=2+i;c.beginPath();c.ellipse(0,0,85+i*11,53+i*12,-.7+i*.6,0,Math.PI*2);c.stroke();}c.restore();
    }
    const url=canvas.toDataURL('image/webp');
    artCache.set(key,url);
    return url;
  }
  const kind=treasureSilhouettes[item.name]||'medallion';
  const {light}=palette(grade), tint=light[0];
  c.translate(128,128);
  const metal=c.createLinearGradient(-65,-83,71,75);
  metal.addColorStop(0,grade>=4?'#fff4cd':'#edf4ee');
  metal.addColorStop(.24,grade>=4?'#bd8351':'#a4aaa8');
  metal.addColorStop(.43,'#e7cf9d');metal.addColorStop(.62,'#513c35');metal.addColorStop(.88,'#f0d2a2');
  const path=(points,fill,edge)=>{
    c.beginPath();points.forEach(([x,y],i)=>i?c.lineTo(x,y):c.moveTo(x,y));c.closePath();
    if(fill){c.fillStyle=fill;c.fill();}
    if(edge){c.strokeStyle=edge;c.lineWidth=2;c.stroke();}
  };
  const ellipse=(x,y,rx,ry,fill,stroke,w=2)=>{
    c.beginPath();c.ellipse(x,y,rx,ry,0,0,Math.PI*2);
    if(fill){c.fillStyle=fill;c.fill();}
    if(stroke){c.strokeStyle=stroke;c.lineWidth=w;c.stroke();}
  };
  const facet=(x,y,s,col=tint)=>{
    const points=[[x,y-s],[x+s*.75,y-s*.3],[x+s*.56,y+s*.57],[x,y+s],[x-s*.65,y+s*.40],[x-s*.75,y-s*.28]];
    path(points,col,'#ffefcf');
    const centre=[x-s*.09,y-s*.11];
    ['#ffffff9c','#fafafa38','#26346478','#26173485','#4a488944','#ffffff2c'].forEach((colour,i)=>
      path([points[i],points[(i+1)%6],centre],colour));
    path([[x,y-s],[x+s*.12,y-s*.21],[x+s*.40,y-s*.24],[x+s*.12,y+s*.02]],'#fff8e9bd');
  };
  const stroke=(points,colour,width)=>{
    c.beginPath();points.forEach(([x,y],i)=>i?c.lineTo(x,y):c.moveTo(x,y));
    c.strokeStyle=colour;c.lineWidth=width;c.lineJoin='round';c.stroke();
  };
  if(kind==='star'||kind==='orbit'){
    const star=kind==='star';
    for(const tilt of [-.68,.64]){
      c.save();c.rotate(tilt);ellipse(0,0,77,33,null,metal,4);c.restore();
    }
    ellipse(0,0,star?67:58,star?77:66,null,metal,star?5:3);
    if(star){
      const frame=Array.from({length:16},(_,i)=>{
        const a=i*Math.PI/8-Math.PI/2,r=i%2?39:i%4===0?95:71;
        return [Math.cos(a)*r,Math.sin(a)*r];
      });
      path(frame,metal,'#efd6a8');
      for(let i=0;i<8;i++){
        const a=i*Math.PI/4;
        facet(Math.cos(a)*66,Math.sin(a)*66,i%2?7:10,light[i%light.length]);
      }
    } else {
      for(let i=0;i<12;i++){
        const a=i*Math.PI/6;ellipse(Math.cos(a)*50,Math.sin(a)*57,2,2,'#f4d9ad');
      }
    }
    facet(0,0,star?45:27,light[grade===6?1:0]);
  } else if(kind==='crown'){
    path([[-79,-31],[-46,-12],[-43,-63],[-17,-29],[0,-85],[20,-28],[46,-62],[50,-11],[79,-33],[64,45],[-63,45]],metal,'#e4bf86');
    ellipse(0,46,65,15,'#624238',metal,6);
    for(let i=-2;i<=2;i++)facet(i*24,(Math.abs(i)-2)*9+17,i===0?26:12);
    ellipse(0,50,54,6,null,'#f6df9f',2);
  } else if(kind==='crystal'||kind==='pearl'||kind==='pendant'||kind==='ring'){
    const ring=kind==='ring';
    ellipse(0,ring?22:0,55,ring?42:60,null,metal,ring?13:5);
    if(kind==='pearl'){
      const frost=c.createRadialGradient(-16,-17,2,0,0,50);
      frost.addColorStop(0,'#fffdf0');frost.addColorStop(.5,tint);frost.addColorStop(1,'#54476c');
      ellipse(0,0,44,46,frost,metal);
    } else {
      facet(0,ring?-32:0,ring?30:49);
      [-1,1].forEach(sign=>facet(sign*43,24,11,light[1]||tint));
      if(kind==='pendant')ellipse(0,-75,11,13,null,metal,5);
    }
  } else if(kind==='hourglass'){
    path([[-52,-65],[52,-65],[24,-27],[9,0],[26,30],[52,65],[-52,65],[-26,30],[-9,0],[-27,-31]],tint+'47','#fff0bb');
    path([[-32,56],[0,21],[32,56]],tint);
    for(const x of [-56,56])stroke([[x,-64],[x*.86,-9],[x*.86,23],[x,64]],metal,7);
    for(const y of [-66,67])ellipse(0,y,64,9,metal,'#ecd7a1');
    facet(0,-11,13);
  } else if(kind==='harp'){
    path([[-55,67],[-51,-65],[-24,-45],[32,-16],[55,-28],[77,-51],[69,-1],[52,43],[36,72]],metal);
    path([[-35,43],[-34,-38],[43,-3],[31,35]],'#252739');
    for(let i=0;i<5;i++)stroke([[-26+i*13,-31+i*6],[-26+i*13,43-i*2]],'#ffedba',1.8);
    facet(-47,38,15);facet(47,44,12);
  } else if(kind==='sceptre'){
    c.rotate(.48);
    stroke([[0,78],[0,-29]],metal,15);
    ellipse(0,-45,30,30,null,metal,6);facet(0,-45,26);
    for(const y of [-12,19,58,78])ellipse(0,y,11,4,metal);
  } else if(kind==='case'||kind==='tablet'||kind==='cup'){
    const points=kind==='case'?[[-67,-30],[-38,-53],[65,-43],[75,-9],[57,44],[-66,39]]:
      kind==='cup'?[[-58,-54],[58,-54],[27,14],[12,20],[12,43],[44,62],[-44,62],[-12,43],[-12,20],[-27,14]]:
        [[-59,-55],[46,-63],[62,-39],[49,52],[-35,63],[-59,46]];
    path(points,metal,'#d6bb87');
    ellipse(0,kind==='cup'?-50:0,kind==='cup'?50:34,kind==='cup'?9:25,'#504038',metal,3);
    facet(0,0,19);
    if(kind==='tablet')for(const y of [-36,33,43])stroke([[-25,y],[19,y-5]],'#413938',3);
    if(kind==='case')for(const x of [-48,50])stroke([[x,-30],[x,36]],'#fff4c5',3);
  } else {
    ellipse(0,2,65,61,metal,'#e8c091',3);
    ellipse(0,1,52,48,'#4d4547',metal,4);
    for(let i=0;i<12;i++){
      const a=i*Math.PI/6;ellipse(Math.cos(a)*44,Math.sin(a)*42,2.1,2.1,'#e8d29e');
    }
    facet(0,0,31);
  }
  const specular=grade>=4?[[60,-44],[-43,35],[18,-74]]:[[39,-28]];
  for(const [x,y] of specular){
    stroke([[x-7,y],[x+7,y]],'#fff8e5',1.3);
    stroke([[x,y-6],[x,y+6]],'#fff8e5',1.3);
  }
  const url=canvas.toDataURL();
  if(artCache.size>=64)artCache.delete(artCache.keys().next().value);
  artCache.set(key,url);
  return url;
}

export function chestShow() {
  const scene=lookup('chest-scene'), game=lookup('game');
  const model=lookup('chest-model'), nextModel=lookup('chest-model-next'), loot=lookup('chest-loot');
  const meter=lookup('chest-meter'), stage=lookup('chest-stage'), threat=lookup('chest-threat');
  const quality=lookup('chest-quality'), visual=model.closest('.chest-visual'), map=lookup('map-2d');
  const holdButton=lookup('chest-hold'), message=lookup('chest-message');
  const rewardActions=lookup('chest-reward-actions'), swapBtn=lookup('chest-swap');
  const banner=lookup('chest-upgrade-banner'), allyBox=lookup('chest-ally-reaction');
  const valueEl=lookup('chest-value');
  const fx=lookup('chest-fx'), ctx=fx.getContext('2d');
  const tierImgs={};
  for(const [g,src] of Object.entries(chestTierFrames)){const img=new Image();img.src=src;tierImgs[g]=img;}
  const openImg=new Image();openImg.src=chestOpenFrame;
  const prepared=Promise.allSettled([...Object.values(tierImgs).map(i=>i.decode()),openImg.decode(),prepareTreasureArt()]);
  let animation=0, motion, saved=0, shown=0, rank=2, reward, began=0;
  let promotion=null, shellGrade=2, revealStart=0, revealFrom=0, bannerTimer=0;
  const promotionMs=1200;
  const revealDuration=()=>reducedMotion.matches?220:rank===6?2850:rank>=4?2250:1780;
  const tierSrc=g=>chestTierFrames[clamp(g,2,5)]||chestTierFrames[2];

  function flashBanner(text){
    if(!banner)return;
    clearTimeout(bannerTimer);
    banner.hidden=true;
    void banner.offsetWidth;
    banner.textContent=text;
    banner.hidden=false;
    bannerTimer=setTimeout(()=>{banner.hidden=true;},1050);
  }

  function colour(grade,confirmed=false) {
    grade=clamp(Number(grade)||2,2,6);
    const previous=rank;
    rank=grade;
    scene.style.setProperty('--gem',palette(rank).light[0]);
    quality.textContent=palette(rank).name+(rank>shellGrade?' · 升阶异光！':'宝箱');
    if(confirmed&&grade>previous){
      promotion={from:previous,at:performance.now(),lid:shown};
      playImpact({style:'chest'});
      const tag=grade===6?'✦ 传世幻彩苏醒！ ✦':grade===5?'✦ 升阶出红 · 传说降临！ ✦':`✦ 鉴宝升阶 · ${palette(previous).name} → ${palette(grade).name} ✦`;
      flashBanner(tag);
      const root=262*2**(rank/6);
      note(88,.0,.32,.12,'sine');
      [1,1.25,1.5,2].slice(0,rank>=5?4:3).forEach((r,i)=>note(root*r,.05+i*.085,.45,.10-i*.012,'triangle'));
      if(rank===6)[2.5,3,4].forEach((r,i)=>note(root*r,.44+i*.08,.75,.065));
    }
  }

  function drawChests(openBlend, shakeScale){
    const closedSrc=tierSrc(rank);
    if(model.src!==closedSrc)model.src=closedSrc;
    if(nextModel.src!==chestOpenFrame)nextModel.src=chestOpenFrame;
    if(openBlend<=0.02){
      model.style.opacity='1';
      nextModel.style.opacity='0';
      model.style.transform=`scale(${1 + shakeScale * 0.045})`;
    } else {
      const openOp=clamp(openBlend,0,1);
      model.style.opacity=String(clamp(1 - openOp * 1.25, 0, 1));
      nextModel.style.opacity=String(openOp);
      const pop=Math.sin(Math.min(1,openOp)*Math.PI)*0.06;
      nextModel.style.transform=`scale(${1 + pop})`;
    }
  }

  function drawLight(openAmt,seconds,release,pulse,age){
    if(!ctx)return;
    const w=fx.clientWidth,h=fx.clientHeight;
    if(!w||!h)return;
    const dpr=Math.min(1.75,devicePixelRatio||1), width=Math.round(w*dpr),height=Math.round(h*dpr);
    if(fx.width!==width||fx.height!==height){fx.width=width;fx.height=height;}
    ctx.setTransform(dpr,0,0,dpr,0,0);ctx.clearRect(0,0,w,h);
    const profile=palette(rank), [primary]=profile.light;
    const x=w*.50, y=h*(.58-openAmt*.06);
    const seam=clamp(.08+shown*.72+release*.42+pulse*.44);
    const radius=Math.min(w,h)*(.26+shown*.16+release*.16+pulse*.24);
    const glow=ctx.createRadialGradient(x,y,0,x,y,radius);
    glow.addColorStop(0,primary+'d8');glow.addColorStop(.42,primary+'58');glow.addColorStop(1,primary+'00');
    ctx.globalAlpha=seam*.95;
    ctx.fillStyle=glow;ctx.fillRect(x-radius,y-radius,radius*2,radius*2);

    // Glowing lock fissure along the chest lid seam
    const slit=ctx.createLinearGradient(x-w*.18,y,x+w*.18,y);
    slit.addColorStop(0,primary+'00');
    slit.addColorStop(.48,pulse>.65||openAmt>.2?'#fffaf0':primary);
    slit.addColorStop(1,primary+'00');
    ctx.globalAlpha=seam*.76;ctx.strokeStyle=slit;
    ctx.beginPath();ctx.moveTo(x-w*.18,y-h*.02);ctx.lineTo(x+w*.18,y+h*.03);
    ctx.lineWidth=2.5+seam*9+pulse*8;ctx.stroke();

    if(reducedMotion.matches){ctx.globalAlpha=1;return;}
    ctx.globalCompositeOperation='screen';
    for(let i=0;i<profile.beams;i++){
      const color=profile.light[i%profile.light.length];
      const spread=(i-(profile.beams-1)/2)*.075, height=profile.height*(.58+i%3*.20);
      const endX=x+w*spread*(.68+release*.58+pulse*.46),endY=y-h*height*(1+pulse*.48);
      const beam=ctx.createLinearGradient(x,y,endX,endY);
      beam.addColorStop(0,color+'cc');beam.addColorStop(.32,color+'58');beam.addColorStop(1,color+'00');
      ctx.fillStyle=beam;ctx.globalAlpha=seam*(.42+release*.48+pulse*.36);
      ctx.beginPath();ctx.moveTo(x+w*spread*.28-w*.016,y);
      ctx.lineTo(endX-w*.028,endY);ctx.lineTo(endX+w*.034,endY);
      ctx.lineTo(x+w*spread*.28+w*.018,y);ctx.fill();
    }
    for(let i=0;i<profile.sparks;i++){
      const t=(seconds*(.42+(i%5)*.09)+i*.618034)%1;
      const dx=Math.sin(i*2.9+seconds)*(.06+t*.32)*w,dy=t*h*profile.height;
      const r=1.2+(i%4)*.48;
      ctx.globalAlpha=Math.sin(t*Math.PI)*seam*(.56+release*.48);
      ctx.fillStyle=profile.light[i%profile.light.length];
      ctx.save();ctx.translate(x+dx,y-dy);ctx.rotate(i*.55+t*1.8);
      ctx.fillRect(-r*.6,-r,r*1.2,r*2.2);ctx.restore();
    }
    for(let i=0;i<profile.halo;i++){
      const rx=w*(.10+i*.035+release*.045),ry=rx*.39;
      ctx.globalAlpha=release*(.56-i*.10);
      ctx.strokeStyle=profile.light[i%profile.light.length];ctx.lineWidth=1.4;
      ctx.beginPath();ctx.ellipse(x,y-h*.15,rx,ry,-.22+i*.22+seconds*.18,0,Math.PI*2);ctx.stroke();
    }
    if(age<1)drawPromotion(x,y,w,h,profile,age);
    ctx.globalAlpha=1;ctx.globalCompositeOperation='source-over';
  }

  function drawPromotion(x,y,w,h,profile,age){
    const travel=1-(1-age)**2.8;
    const fade=(1-age)**1.8, scale=Math.min(w,h);
    const rays=rank===6?40:rank===5?30:rank>=4?22:14;
    ctx.lineCap='round';
    for(let i=0;i<rays;i++){
      const angle=-Math.PI*(.05+.90*i/(rays-1));
      const distance=scale*(.07+travel*(.33+i%4*.07));
      const dx=Math.cos(angle),dy=Math.sin(angle);
      const px=x+dx*distance,py=y+dy*distance+scale*.10*age*age;
      ctx.beginPath();
      ctx.moveTo(px,py);
      ctx.lineTo(px+dx*scale*.065*(1-age),py+dy*scale*.065*(1-age));
      ctx.strokeStyle=i%4===0?'#fff7e0':profile.light[i%profile.light.length];
      ctx.globalAlpha=fade*(.72+i%3*.12);
      ctx.lineWidth=1.5+i%3*.7;
      ctx.stroke();
    }
    for(let i=0;i<(rank>=5?3:2);i++){
      const rr=scale*(.09+travel*(.35+i*.09));
      ctx.globalAlpha=fade*(.9-i*.16);
      ctx.strokeStyle=profile.light[i%profile.light.length];ctx.lineWidth=3-i*.4;
      ctx.beginPath();ctx.arc(x,y,rr,0,Math.PI*2);ctx.stroke();
    }
    if(rank>=4){
      const flash=ctx.createRadialGradient(x,y,0,x,y,scale*.62);
      flash.addColorStop(0,'#fffaf0');flash.addColorStop(1,'#ffffff00');
      ctx.globalAlpha=Math.max(0,1-age*3.6)*.86;ctx.fillStyle=flash;
      ctx.fillRect(0,0,w,h);
    }
    ctx.lineCap='butt';
  }

  function paint(now){
    animation=0;
    const elapsed=promotion?Math.max(0,now-promotion.at):promotionMs;
    const age=clamp(elapsed/promotionMs);
    const pulse=reducedMotion.matches?0:(1-clamp(elapsed/320))**2;
    if(age===1)promotion=null;
    let openBlend=0, release=0;
    if(reward){
      const p=clamp((now-revealStart)/revealDuration());
      shown=mix(revealFrom,1,ease(clamp(p/.18)));
      openBlend=ease(clamp((p-.08)/.36));
      release=Math.sin(Math.PI*clamp((p-.08)/.92));
      const visible=ease(clamp((p-.38)/.42));
      loot.hidden=visible===0;
      loot.style.opacity=String(visible);
      loot.style.transform=`translateY(${(1-visible)*36}px) scale(${.50+visible*.66})`;
      message.hidden=p<.48;
      if(rewardActions)rewardActions.hidden=p<.78;
      // Rolling appraisal value count-up for dopamine hit!
      if(valueEl&&p>=.48){
        const roll=easeOutCubic(clamp((p-.48)/.44));
        valueEl.textContent='◇ '+appraisal.format(Math.round(reward.value*roll));
      }
      model.parentElement.style.opacity=String(1-.52*visible);
      model.parentElement.style.transform=`translateY(${visible*11}%) scale(${1-visible*.10})`;
      stage.textContent=p<.18?'封印崩裂！':p<.52?'珍宝现世':'鉴定完成';
    } else {
      if(motion){
        const p=clamp((now-motion.start)/motion.duration);
        shown=p===1?motion.to:mix(motion.from,motion.to,motion.linear?p:ease(p));
        if(p===1)motion=null;
      }
      stage.textContent=promotion?`${palette(promotion.from).name} → ${palette(rank).name}！`:
        shown<.08?'按住施加撬力':shown<.45?'第一道锁舌崩开':shown<.75?'封印松动 · 异光渗出':'即将开启！';
    }
    meter.value=shown;
    const fill=`${shown*100}%`;
    holdButton.style.setProperty('--hold',fill);
    scene.style.setProperty('--chest-fill',fill);
    scene.style.setProperty('--chest-spark',String(Math.min(1,pulse*1.55)));
    const kick=rank>=5?11:rank>=4?8:5;
    const holdBuzz=!reward&&motion&&!reducedMotion.matches?shown*1.8:0;
    const x=Math.cos(elapsed*.085)*pulse*kick + Math.sin(now*.045)*holdBuzz;
    const y=Math.sin(elapsed*.115)*pulse*kick*.6 + Math.cos(now*.055)*holdBuzz*.5;
    visual.style.translate=(pulse||holdBuzz)?`${x}px ${y}px`:'';
    map.style.translate=pulse?`${x*.55}px ${y*.55}px`:'';
    drawChests(openBlend, pulse + holdBuzz * 0.15);
    drawLight(openBlend,Math.min((now-began)/1000,reward?8:12),release,pulse,age);
    if ((reward&&now-revealStart<revealDuration()) ||
        (!reward&&motion)||promotion) {
      animation=requestAnimationFrame(paint);
    }
  }

  function redraw(){
    if(!animation)animation=requestAnimationFrame(paint);
  }

  function settle(){
    motion={start:performance.now(),from:shown,to:saved,duration:130};
    redraw();
  }

  return {
    prepare:()=>prepared,
    begin(box,progress,warning,guard) {
      primeGameSound();
      if(animation)cancelAnimationFrame(animation);
      animation=0;motion=null;reward=null;promotion=null;
      shown=saved=progress;began=performance.now();
      model.parentElement.style.opacity='1';
      model.parentElement.style.transform='';
      scene.hidden=false;game.dataset.chest='yes';scene.dataset.phase='opening';
      message.hidden=loot.hidden=true;
      if(rewardActions)rewardActions.hidden=true;
      if(swapBtn)swapBtn.hidden=true;
      if(banner)banner.hidden=true;
      if(allyBox)allyBox.hidden=true;
      lookup('chest-stop').hidden=holdButton.hidden=false;
      holdButton.textContent='按住撬锁';
      shellGrade=clamp(box.shellGrade??box.grade??2,2,5);
      rank=shellGrade;
      colour(box.glowGrade??shellGrade);
      threat.textContent=warning;lookup('chest-cover').hidden=!guard;
      redraw();
      note(212,0,.13,.068,'triangle');
    },
    hold(active,warning) {
      holdButton.textContent=active?'正在破锁…':'按住撬锁';
      if(!active){
        if(!reward)threat.textContent=warning;
        settle();
      }
    },
    charge(nextFraction,duration) {
      motion={start:performance.now(),from:shown,to:mix(saved,nextFraction,.975),duration,linear:true};
      redraw();
    },
    step(ratio,grade,warning,guard) {
      const advanced=ratio>saved, upgraded=advanced&&grade>rank;
      saved=ratio;
      colour(grade,advanced);
      threat.textContent=warning;
      lookup('chest-cover').hidden=!guard;
      redraw();
      if(advanced){
        settle();
        if(!upgraded){
          note(245+saved*250,0,.12,.072,'triangle');
          note(840+saved*360,.025,.09,.042);
        }
      }
    },
    reveal(receipt, swapOffer=null, onSwap=null) {
      motion=null;reward=receipt;revealStart=performance.now();revealFrom=shown;
      colour(gradeOf(receipt),true);
      scene.dataset.phase='reward';
      lookup('chest-stop').hidden=lookup('chest-cover').hidden=holdButton.hidden=true;
      threat.textContent='带着宝物安全撤离';
      lookup('chest-rank').textContent=prismRank(receipt)||palette(rank).name;
      lookup('chest-name').textContent=receipt.name;
      if(valueEl)valueEl.textContent='◇ 0';
      lookup('chest-effect').textContent=receipt.power||'';
      lookup('chest-location').textContent=receipt.inBag?'✓ 已装入行囊 · 成功撤离即永久收藏':'⚠ 行囊已满 · 宝物落在箱旁';
      if(swapBtn){
        if(!receipt.inBag && swapOffer && onSwap){
          swapBtn.hidden=false;
          swapBtn.textContent=`丢弃「${swapOffer.name} ◇${appraisal.format(swapOffer.value)}」换入`;
          swapBtn.onclick=()=>onSwap(receipt.id, swapOffer.id);
        } else {
          swapBtn.hidden=true;
          swapBtn.onclick=null;
        }
      }
      loot.src=lootAsset(receipt);loot.alt=receipt.name;
      redraw();
      const notes=rank===6?[262,392,523,659,784,1047,1319,1568]:rank>=4?[330,494,659,880,1047]:[294,440,587];
      if(rank>=4)note(65,.08,.68,.12);
      notes.forEach((f,i)=>note(f,.16+i*(rank===6?.17:.12),rank===6?.68:.44,Math.max(.028,.092-i*.007),'triangle'));
      if(prismRank(receipt)==='永恒幻彩') [784,1047,1319,1568].forEach(f=>note(f,1.65,.85,.05));
    },
    showAllyReaction(name, text) {
      if(!allyBox || scene.hidden || !text)return;
      lookup('chest-ally-name').textContent='✦ '+name;
      lookup('chest-ally-line').textContent=text;
      allyBox.hidden=false;
    },
    close() {
      if(animation)cancelAnimationFrame(animation);
      clearTimeout(bannerTimer);
      animation=0;motion=reward=promotion=null;
      visual.style.translate=map.style.translate='';
      if(banner)banner.hidden=true;
      if(allyBox)allyBox.hidden=true;
      scene.hidden=true;delete game.dataset.chest;
    }
  };
}
