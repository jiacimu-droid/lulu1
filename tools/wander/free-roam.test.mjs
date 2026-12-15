import assert from 'node:assert/strict';
import test from 'node:test';
import {roamLandmarks,roamOptions,roamReplyFits,enactRoamChoice} from './free-roam.mjs';
import {createWanderWorld,createWalkSurface,indexWanderWaypoints} from './world-core.mjs';

const point=(id,x,z=1)=>({id,x,y:0,z});
const layout={
 nodes:[point('you',2,3),point('start',0),point('s5',9),point('n9',2,3.5),
  point('s12',20),point('closed',27),point('lost',5,5)],
 edges:[['start','s5'],['s5','s12'],['s12','closed'],['s5','n9']],
 destinations:[{id:'closed',label:'关闭的入口'},{id:'lost',label:'无路的地标'},{id:'unknown',label:'旧地图无此处'}],
 spawn:{player:'you',companion:'start'},
 arcadeGate:[22,23,0,2],
 terrain:{walkable:[[-1,29,0,6]]},
};
const step=(world,n)=>{for(let i=0;i<n;i++)world.tick(.1);};

test('the companion can only pick an offered, currently accessible destination and only arrives after walking',()=>{
 const runtime=createWanderWorld(layout);
 runtime.command('companion',{type:'wait'});
 const options=roamOptions(roamLandmarks({layout}),runtime.routeMeters);
 assert.deepEqual(options.map(o=>o.node??o.id),['wait','follow','s5','s12']);
 assert.equal(runtime.routeMeters('companion','closed'),null);
 assert.equal(enactRoamChoice(runtime,options,'roam2'),null);
 assert.equal(enactRoamChoice(runtime,options,'roam0').node,'s5');
 assert.equal(runtime.snapshot().companion.target,'s5');
 assert.deepEqual(runtime.drainEvents(),[]);
 step(runtime,70);
 assert.deepEqual(runtime.drainEvents(),[{type:'arrived',role:'companion',node:'s5'}]);
 assert.equal(runtime.snapshot().companion.x,9);
});

test('a newly occupied destination invalidates the choice and stop keeps the avatar on the safe part of the route',()=>{
 const world=createWanderWorld(layout);
 world.command('companion',{type:'wait'});
 const spot=world.snapshot().companion;
 const options=roamOptions(roamLandmarks({layout}),world.routeMeters);
 assert(roamReplyFits(spot,world.snapshot().companion));
 enactRoamChoice(world,options,'roam0');
 step(world,10);
 const before=world.snapshot().companion;
 assert(!roamReplyFits(spot,before));
 assert(world.command('companion',{type:'halt'}));
 step(world,40);
 const after=world.snapshot().companion;
 assert.equal(after.x,before.x);
 assert.equal(after.target,null);
 assert.deepEqual(world.drainEvents(),[]);
 assert(world.command('companion',{type:'move',node:'s12'}));
 step(world,150);
 assert.equal(world.snapshot().companion.node,'s12');

 const occupied={...layout,spawn:{player:'s5',companion:'start'}};
 const changed=createWanderWorld(occupied);
 assert.equal(enactRoamChoice(changed,options,'roam0'),null);
 assert.equal(changed.snapshot().companion.target,null);
});

test('one jog setting can still creep and walk, with hysteresis before switching to run',()=>{
 const world=createWanderWorld(layout);
 world.command('companion',{type:'wait'});
 world.command('player',{type:'run'});
 world.command('player',{type:'drive',x:0,z:.4});
 step(world,1);
 assert.equal(world.snapshot().player.animation,'walk');
 assert(Math.abs(world.snapshot().player.gaitRate-(.4*3.1/1.65))<1e-9);
 function drive(z){
  world.command('player',{type:'drive',x:0,z});
  step(world,1);
  return world.snapshot().player;
 }
 assert.equal(drive(.65).animation,'walk');
 assert.equal(drive(.75).animation,'run');
 assert.equal(drive(.65).animation,'run');
 assert.equal(drive(.55).animation,'walk');
 assert.equal(drive(.04).animation,'walk');
 assert(drive(.04).gaitRate<.08);
 const sprint=drive(1);
 assert.equal(sprint.animation,'run');
 assert(Math.abs(sprint.gaitRate-1)<1e-9);
});


test('player map guidance joins a farther connected road after free movement',()=>{
 const map={nodes:[point('start',1,1),point('dead',2,2),point('road',5,2),point('home',9,2),point('friend',1,5)],
  edges:[['road','home']],spawn:{player:'start',companion:'friend'},terrain:{walkable:[[0,12,0,7]]}};
 const world=createWanderWorld(map);
 world.command('companion',{type:'wait'});
 world.command('player',{type:'drive',x:1,z:0});
 step(world,6);world.command('player',{type:'drive',x:0,z:0});
 assert(world.routePreview('player','home'));
 assert(world.command('player',{type:'move',node:'home',requireClear:true}));
 step(world,90);
 assert.equal(world.snapshot().player.node,'home');
 assert(world.drainEvents().some(e=>e.type==='arrived'&&e.role==='player'&&e.node==='home'));
});

test('a following companion in the road does not disable player navigation',()=>{
 const map={nodes:[point('start',1,3),point('friend',4,3),point('home',9,3)],
  edges:[['start','friend'],['friend','home']],spawn:{player:'start',companion:'friend'},terrain:{walkable:[[0,12,0,7]]}};
 const world=createWanderWorld(map);
 assert(world.routePreview('player','home'));
 assert(world.command('player',{type:'move',node:'home',requireClear:true}));
 step(world,150);
 assert.equal(world.snapshot().player.node,'home');
 assert.equal(world.snapshot().player.target,null);
});

test('player halt cancels map guidance and allows a new destination',()=>{
 const map={nodes:[point('start',1,1),point('home',9,1),point('friend',1,5)],
  edges:[['start','home']],spawn:{player:'start',companion:'friend'},terrain:{walkable:[[0,12,0,7]]}};
 const world=createWanderWorld(map);
 world.command('companion',{type:'wait'});
 assert(world.command('player',{type:'move',node:'home',requireClear:true}));
 step(world,10);
 const before=world.snapshot().player;
 assert(world.command('player',{type:'halt'}));
 step(world,30);
 assert.equal(world.snapshot().player.x,before.x);
 assert.equal(world.snapshot().player.target,null);
 assert(world.command('player',{type:'move',node:'home',requireClear:true}));
 step(world,100);
 assert.equal(world.snapshot().player.node,'home');
});

test('guidance turns a walkable corner before rejoining the surveyed map network',()=>{
 const map={nodes:[point('start',1,1),point('bend',6,4),point('home',9,4),point('friend',9,6)],
  edges:[['bend','home']],spawn:{player:'start',companion:'friend'},
  terrain:{walkable:[[0,5,0,2],[3.4,5,1.3,5],[3.4,10,3.2,7]]}};
 const world=createWanderWorld(map);
 world.command('companion',{type:'wait'});
 world.command('player',{type:'drive',x:1,z:0});step(world,5);world.command('player',{type:'drive',x:0,z:0});
 const from=world.snapshot().player;
 if(world.routePreview){
  const line=world.routePreview('player','home');
  assert(line?.length>=4);assert.deepEqual(line[0],{x:from.x,y:from.y,z:from.z});
 }
 assert(world.routeMeters('player','home')>8);
 assert(world.command('player',{type:'move',node:'home',requireClear:true}));
 step(world,15);assert.equal(world.snapshot().player.target,'home');
 assert(world.command('player',{type:'halt'}));const paused=world.snapshot().player;
 step(world,8);assert.deepEqual(world.snapshot().player,paused);
 assert(world.command('player',{type:'move',node:'home',requireClear:true}));
 for(let i=0;i<145&&world.snapshot().player.target;i++){
  world.tick(.1);const p=world.snapshot().player;
  assert(p.x>=3.65||p.z<1.76,'must use the real bend rather than cut across the wall');
 }
 assert.equal(world.snapshot().player.node,'home');
 assert.deepEqual(world.drainEvents().filter(e=>e.role==='player'),[{type:'arrived',role:'player',node:'home'}]);
});

test('a real floor break or gate is not bypassed by local map guidance',()=>{
 const base={nodes:[point('start',1,1),point('road',5,1),point('home',8,1),point('friend',8,3)],
  edges:[['road','home']],spawn:{player:'start',companion:'friend'}};
 for(const law of [
  {terrain:{walkable:[[0,3,0,4],[4,9,0,4]]}},
  {terrain:{walkable:[[0,9,0,4]]},arcadeGate:[3,4,0,4]},
  {terrain:{walkable:[[0,9,0,4]],obstacles:[[3,4,0,4]]}},
 ]){
  const w=createWanderWorld({...base,...law});
  w.command('companion',{type:'wait'});w.command('player',{type:'drive',x:1,z:0});
  step(w,4);w.command('player',{type:'drive',x:0,z:0});
  assert.equal(w.routeMeters('player','home'),null);
  assert.equal(w.command('player',{type:'move',node:'home',requireClear:true}),false);
 }
});

test('ordinary walking makes the same safe progress at 5 FPS without catching up a suspended gap',()=>{
 const setup=()=>{
  const w=createWanderWorld(layout);
  assert(w.command('companion',{type:'move',node:'s5'}));
  return w;
 };
 const fast=setup(),slow=setup(),busy=setup(),paused=setup();
 for(let i=0;i<60;i++)fast.tickRoamFrame(1/30);
 for(let i=0;i<10;i++){
  assert.equal(slow.tickRoamFrame(.20),.20);
  assert.equal(busy.tickRoamFrame(.20,false),.10,'scripted motion must not be advanced by several frames');
 }
 assert(Math.abs(fast.snapshot().companion.x-slow.snapshot().companion.x)<1e-6);
 assert(slow.snapshot().companion.x>busy.snapshot().companion.x*1.9);
 assert.equal(paused.tickRoamFrame(180),.10);
 assert(paused.snapshot().companion.x<.2);
 for(let i=0;i<50;i++)slow.tickRoamFrame(.20);
 assert.deepEqual(slow.drainEvents(),[{type:'arrived',role:'companion',node:'s5'}]);
});

test('changing the map goal mid-street can turn back from where you stand',()=>{
 const map={nodes:[point('start',1,1),point('far',13,1),point('home',1,5),point('friend',13,5)],
  edges:[['start','far'],['start','home'],['far','friend']],
  spawn:{player:'start',companion:'friend'},terrain:{walkable:[[0,15,0,7]]}};
 const w=createWanderWorld(map);
 w.command('companion',{type:'wait'});
 assert(w.command('player',{type:'move',node:'far',requireClear:true}));
 step(w,20);
 const start=w.snapshot().player;
 assert(start.x>4&&start.x<5);
 const preview=w.routePreview('player','home');
 assert.deepEqual(preview.map(q=>[q.x,q.z]),[[start.x,1],[1,1],[1,5]]);
 assert(w.routeMeters('player','home')<8);
 assert(w.command('player',{type:'move',node:'home',requireClear:true}));
 step(w,1);
 assert(w.snapshot().player.x<start.x,'first step should be back toward home');
 step(w,55);
 assert.deepEqual(w.drainEvents(),[{type:'arrived',role:'player',node:'home'}]);
});

test('turning on a street does not bypass a stationary person or cut the corner',()=>{
 const map={nodes:[point('start',1,1),point('far',13,1),point('home',1,5),point('friend',4,1),point('bend',13,5)],
  edges:[['start','far'],['start','home'],['far','bend']],
  spawn:{player:'start',companion:'friend'},terrain:{walkable:[[0,15,0,2],[0,2,0,7],[12,15,0,7],[0,15,4,7]]}};
 const w=createWanderWorld(map);
 w.command('companion',{type:'wait'});
 // A model-directed route can queue a walk even if a waiting avatar blocks the junction.
 assert(w.command('player',{type:'move',node:'far'}));
 step(w,9);
 const p=w.snapshot().player;assert(p.x>2&&p.x<3);
 assert.deepEqual(w.routePreview('player','home').map(q=>[q.x,q.z]),[[p.x,1],[1,1],[1,5]]);
 assert(w.command('player',{type:'move',node:'home',requireClear:true}));
 for(let i=0;i<45;i++){w.tick(.1);const p=w.snapshot().player;assert(p.x<=2||p.z===1);}
 assert.deepEqual(w.drainEvents(),[{type:'arrived',role:'player',node:'home'}]);
});


test('the route jam clock advances only in physics time against a real obstruction',()=>{
 const map={nodes:[point('start',1,1),point('end',12,1),point('friend',5,1),point('side',5,5)],
  edges:[['start','end'],['friend','side']],
  spawn:{player:'start',companion:'friend'},terrain:{walkable:[[0,13,0,7]]}};
 const w=createWanderWorld(map);
 w.command('companion',{type:'wait'});
 assert(w.command('player',{type:'move',node:'end'}));
 w.tickRoamFrame(8); // A long renderer gap advances just one ordinary physics step.
 assert.equal(w.routeBlockedSeconds('player'),0);
 step(w,28);
 assert(w.routeBlockedSeconds('player')>0&&w.routeBlockedSeconds('player')<2);
 const contact=w.snapshot().player;
 assert(Math.abs(contact.x-4.2)<.005);
 const before=w.routeBlockedSeconds('player');
 w.tickRoamFrame(8);
 assert(w.routeBlockedSeconds('player')-before<.101);
 step(w,70);
 assert(w.routeBlockedSeconds('player')>6.2);
 assert(w.command('companion',{type:'move',node:'side'}));
 step(w,16);
 assert.equal(w.routeBlockedSeconds('player'),0);
 assert(w.snapshot().player.x>contact.x);
 step(w,100);
 assert.equal(w.snapshot().player.node,'end');
 assert.equal(w.routeBlockedSeconds('player'),0);
});

test('when sliding along a wall, face actual motion without disabling collision',()=>{
 const map={nodes:[point('start',1.73,1),point('friend',-1,5),point('far',1,5)],
  edges:[['start','far']],spawn:{player:'start',companion:'friend'},
  terrain:{walkable:[[-2,7,0,7]],obstacles:[[2,2.5,0,4]]}};
 const world=createWanderWorld(map);
 world.command('companion',{type:'wait'});
 world.command('player',{type:'run'});
 world.command('player',{type:'drive',x:1,z:.38});
 step(world,5);
 const p=world.snapshot().player;
 assert(Math.abs(p.x-1.73)<1e-9&&p.z>1.4);
 assert.equal(p.yaw,0);
 assert.equal(p.animation,'walk');
 assert(p.gaitRate>.5&&p.gaitRate<.8);
});

test('indexed waypoints are identical to 3-D scan, including cross-floor and author-order ties',()=>{
 const nodes=Array.from({length:900},(_,i)=>({id:i,x:i%35,z:(i/35|0),y:i%3*.5}));
 nodes.unshift({id:'first',x:0,y:1,z:0},{id:'second',x:0,y:1,z:0});
 const nearest=indexWanderWaypoints(nodes);
 assert.equal(nearest({x:0,y:1,z:0}).id,'first');
 const distance=(a,b)=>Math.hypot(a.x-b.x,a.y-b.y,a.z-b.z);
 for(let i=0;i<500;i++){
  const origin={x:i*1.391%40-3,y:i*.133%2,z:i*3.57%31-3};
  const expected=nodes.reduce((best,n)=>distance(origin,n)<distance(origin,best)?n:best);
  assert.equal(nearest(origin),expected);
 }
});
test('ordinary motion does not revisit distant waypoint coordinates',()=>{
 let read=0;
 const nodes=Array.from({length:1024},(_,i)=>({id:i,get x(){read++;return (i%32)*2;},z:(i/32|0)*2,y:0}));
 const index=indexWanderWaypoints(nodes);read=0;
 for(let i=0;i<20;i++)assert(index({x:i+2.05,z:i+2.05,y:0}));
 assert(read<900,'must not read all 1024 waypoints for every motion tick');
});

test('local following search returns the full distance-filtered set on all floors',()=>{
 const nodes=Array.from({length:500},(_,i)=>({id:i,x:(i%26)*.45,y:i%5,z:(i/26|0)*1.2}));
 const search=indexWanderWaypoints(nodes);
 for(const p of [{x:4,y:1,z:6},{x:-1,y:2,z:8},{x:11,y:0,z:15}]){
  const want=nodes.filter(n=>Math.hypot(n.x-p.x,n.z-p.z)<=4.25).map(n=>n.id);
  const got=[];search.within(p,4.25,(n,order)=>got.push(order));
  assert.deepEqual(got.sort((a,b)=>a-b),want);
 }
});

test('guide around a waiting body on wide ground, but not through a narrow doorway',()=>{
 const map={nodes:[point('start',1,3),point('friend',2.5,3),point('join',4,3),point('home',8,3)],
  edges:[['start','friend'],['friend','join'],['join','home']],
  spawn:{player:'start',companion:'friend'},terrain:{walkable:[[0,10,0,6]]}};
 const world=createWanderWorld(map);
 world.command('companion',{type:'wait'});
 const friend=world.snapshot().companion;
 const route=world.routePreview('player','home');
 assert(route?.some(n=>Math.abs(n.z-3)>.90),'there is a real sideways bypass');
 assert.equal(world.routePreview('player','friend'),null,'cannot end on the other body');
 assert(world.command('player',{type:'move',node:'home',requireClear:true}));
 assert.deepEqual(world.routePreview('player','home'),route,'atlas and movement share the route');
 let min=Infinity;
 for(let swap=0;swap<180&&world.snapshot().player.target;swap++){
  world.tick(.05);
  const {player,companion}=world.snapshot();
  min=Math.min(min,Math.hypot(player.x-companion.x,player.z-companion.z));
 }
 assert(min>=.8);
 assert.deepEqual(world.snapshot().companion,friend,'a waiting companion never gets moved by the guide');
 assert.equal(world.snapshot().player.node,'home');
 assert.deepEqual(world.drainEvents(),[{type:'arrived',role:'player',node:'home'}]);

 const narrow=createWanderWorld({...map,terrain:{walkable:[[0,10,2.4,3.6]]}});
 narrow.command('companion',{type:'wait'});
 assert.equal(narrow.routePreview('player','home'),null);
 assert.equal(narrow.command('player',{type:'move',node:'home',requireClear:true}),false);
 const locked=createWanderWorld({...map,arcadeGate:[4.8,5.3,.4,5.6]});
 locked.command('companion',{type:'wait'});
 assert.equal(locked.routePreview('player','home'),null,'never bypass a locked map gate');
});

const westNode=(id,x,y=.055,z=0)=>({id,x,y,z});
const westLayout=(obstacles=[])=>({
  nodes:[westNode('tea_join',-29.3,.14),westNode('n0',-27),westNode('n1',-23),westNode('n2',-19),westNode('n3',-15)],
  edges:[['tea_join','n0'],['n0','n1'],['n1','n2'],['n2','n3']],
  spawn:{player:'n1',companion:'n2'},
  terrain:{walkable:[[-31,-13,-2.4,2.4]],obstacles,
    sampled:{x:-30,z:-.35,step:.35,width:3,depth:3,cm:Array(9).fill(14)}},
  teaTraffic:{zone:[-48.4,-41.85,-3.1,7.6],room:[-47.55,-42.3,-3.02,.58],waitAt:'tea_partner_exit'}
});
const westGap=(a,b)=>Math.hypot(a.x-b.x,a.z-b.z);

function approachWest(layout,dt){
  const seed=createWanderWorld(layout).checkpoint();
  const w=createWanderWorld(layout,{savedCheckpoint:seed}),floor=createWalkSurface(layout.terrain);
  assert.deepEqual(w.checkpoint(),seed);
  assert(w.command('player',{type:'move',node:'n0'}));
  let lo=0,hi=0;
  for(let i=0;i<Math.ceil(15/dt);i++){
    const prev=w.snapshot();w.tickRoamFrame(dt);
    const {player:p,companion:c}=w.snapshot();
    assert(westGap(p,c)>=.7999);
    assert(westGap(prev.companion,c)<=1.65*dt+.00001);
    assert(floor.clearLine(prev.companion,c));
    if(prev.player.node==='n0')assert.equal(p.x,-27);
    if(c.target==='tea_join')assert.equal(w.checkpoint(),null);
    lo=Math.min(lo,c.z);hi=Math.max(hi,c.z);
  }
  return {w,lo,hi};
}

for(const dt of [1/30,1/60,.18])test('west junction: follow keeps its goal and restores both standing points at dt='+dt,()=>{
  const layout=westLayout(),{w,lo,hi}=approachWest(layout,dt);
  assert.equal(w.activeMovement(),false);
  assert(Math.max(-lo,hi)>.9);
  const cp=w.checkpoint();
  assert.equal(cp.player.node,'n0');assert.equal(cp.companion.node,'tea_join');
  assert.equal(cp.mode,'follow');
  assert.deepEqual(w.drainEvents().filter(e=>e.role==='companion'),[{type:'arrived',role:'companion',node:'tea_join'}]);
  const restored=createWanderWorld(layout,{savedCheckpoint:cp});
  restored.tick(.1);assert.deepEqual(restored.checkpoint(),cp);
});

test('west junction: blocked shoulder uses only the other walkable side; no side cannot fake an arrival',()=>{
  const wall=[-30,-24,.62,1.25],back=[-30,-24,-1.25,-.62];
  for(const block of [wall,back]){
    const {w,lo,hi}=approachWest(westLayout([block]),.1);
    assert.equal(w.checkpoint()?.companion.node,'tea_join');
    assert(block===wall?lo<-.9&&hi===0:hi>.9&&lo===0);
  }
  const {w}=approachWest(westLayout([wall,back]),.1);
  assert.equal(w.snapshot().companion.target,'tea_join');
  assert.equal(w.checkpoint(),null);
  assert(!w.drainEvents().some(e=>e.role==='companion'));
});

test('west junction: a request to wait or a separately commanded companion does not opt into follow',()=>{
  for(const action of [{type:'wait'},{type:'move',node:'tea_join'}]){
    const layout=westLayout();layout.spawn.player='n0';
    const w=createWanderWorld(layout);assert(w.command('companion',action));
    for(let i=0;i<120;i++)w.tick(.1);
    const s=w.snapshot();
    assert.equal(s.companion.z,0);
    assert.equal(s.companionMode,action.type==='wait'?'wait':'independent');
    assert(!w.drainEvents().some(e=>e.role==='companion'));
    if(action.type==='wait')assert.equal(w.checkpoint()?.companion.node,'n2');
    else assert.equal(s.companion.target,'tea_join');
  }
});

function nearWest(){
  const layout=westLayout();layout.spawn={player:'n0',companion:'n1'};
  return layout;
}

test('nudges near n0: small changes of direction yield in place, then settle and reload',()=>{
  for(const dt of [1/30,1/60,.18])for(const speed of ['walk','run'])for(const side of [-1,1]){
    const layout=nearWest(),seed=createWanderWorld(layout).checkpoint();
    const w=createWanderWorld(layout,{savedCheckpoint:seed}),floor=createWalkSurface(layout.terrain);
    w.command('companion',{type:speed});
    let turned=false;
    for(let i=0;i<14/dt;i++){
      const {player:p,companion:c}=w.snapshot(),t=i*dt;
      if(t<3.2)w.command('player',{type:'drive',x:t<.32 ? .25 : .10,z:(Math.floor(t/.32)%2?-.3:.3)*side});
      else if(t-dt<3.2)w.command('player',{type:'drive',x:0,z:0});
      w.tickRoamFrame(dt);
      const cur=w.snapshot();
      assert(westGap(cur.player,cur.companion)>=.7999);
      assert(westGap(cur.player,p)<=1.65*dt+.00001);
      assert(westGap(cur.companion,c)<=(speed==='walk'?1.65:3.1)*dt+.00001);
      assert(floor.clearLine(c,cur.companion));
      if(Math.abs(cur.companion.z)>.5)turned=true;
    }
    assert(turned);assert.equal(w.activeMovement(),false);
    const cp=w.checkpoint();assert.equal(cp.player.node,'n0');
    assert.equal(cp.companion.node,'tea_join');
    assert.deepEqual(createWanderWorld(layout,{savedCheckpoint:cp}).checkpoint(),cp);
  }
});

test('a mid-pass stop, wait, new command or interruption cannot replay a stored follow intent',()=>{
  for(const type of ['halt','wait','move','drive','interrupt']){
    const w=createWanderWorld(nearWest());
    // A manual destination requires the full .90 m planning margin. Stop can occur earlier.
    const bend=type==='move' ? .60 : .16;
    for(let i=0;i<130&&Math.abs(w.snapshot().companion.z)<bend;i++)w.tick(1/30);
    const {companion:c}=w.snapshot();
    assert.equal(c.target,'tea_join');assert(Math.abs(c.z)>=bend);
    if(type==='interrupt')w.interruptMotion();
    else if(type==='drive'){
      assert(w.command('companion',{type,x:.3,z:0}));w.tick(.1);
      w.command('companion',{type,x:0,z:0});
    }else assert(w.command('companion',type==='move'?{type,node:'n1',requireClear:true}:{type}));
    for(let i=0;i<100;i++)w.tick(.1);
    const s=w.snapshot();
    assert.equal(w.activeMovement(),false);assert.equal(s.companion.target,null);
    assert.equal(s.companionMode,type==='move'||type==='drive'?'independent':'wait');
    if(type==='halt'||type==='interrupt')assert.equal(westGap(c,s.companion),0);
    if(type==='move')assert.equal(w.checkpoint()?.companion.node,'n1');
    if(type==='halt')assert.equal(w.checkpoint(),null); // no safe distinct anchors mid-bend
    assert(!w.drainEvents().some(e=>e.node==='tea_join'));
  }
});

test('a surveyed raised band across the shoulder cannot be crossed by smoothing',()=>{
  const layout=westLayout(),width=31,depth=25,cm=Array(width*depth).fill(6);
  for(let row=0;row<depth;row++)cm[row*width+12]=83;
  layout.terrain.deck={x:-30,z:-2.4,dx:.20,dz:.20,width,depth,cm};
  const {w}=approachWest(layout,.1);
  assert.equal(w.snapshot().companion.target,'tea_join');
  assert.equal(w.checkpoint(),null);
  assert(!w.drainEvents().some(e=>e.role==='companion'));
});

test('a held stick against a trapped follower does not keep probing; moving clear releases the same route',()=>{
  for(const dt of [1/30,1/60,.18]){
    const layout=nearWest();
    layout.terrain.obstacles=[[-30,-22,.97,1.5],[-30,-22,-1.5,-.60]];
    // The dead end behind the follower can only be reached by the local
    // search, not by ordinary steps or a single shoulder yield.
    let probes=0;
    const w=createWanderWorld(layout,{extraPermit:(x,z)=>{
      if(x> -24.3&&z>.20)probes++;
      return true;
    }});
    const hold=()=>{w.command('player',{type:'drive',x:.035,z:.002});w.tickRoamFrame(dt);};
    for(let i=0;i<3/dt;i++)hold();
    const once=probes;
    assert(once>0);assert.equal(w.snapshot().companion.target,'tea_join');
    for(let i=0;i<2/dt;i++)hold();
    assert.equal(probes,once);assert.equal(w.checkpoint(),null);
    w.command('player',{type:'drive',x:0,z:-.25});
    for(let i=0;i<.7/dt;i++)w.tickRoamFrame(dt);
    w.command('player',{type:'drive',x:0,z:0});
    for(let i=0;i<10/dt;i++)w.tickRoamFrame(dt);
    assert.equal(w.checkpoint()?.companion.node,'tea_join');
  }
});

function eastboundWestStreet(){
  const layout=westLayout();
  layout.spawn={player:'n0',companion:'tea_join'};
  layout.terrain.walkable=[[-31,-13,-3,3]];
  for(const [prefix,z] of [['north_',-2.34],['s',2.34]]){
    layout.nodes.push(westNode(prefix+'1',-23,.155,z),westNode(prefix+'2',-19,.155,z));
    // The first sidewalk is only linked via its neighbour; both
    // sides require the occupied centre when arriving from n0.
    layout.edges.push([prefix+'1',prefix+'2'],['n2',prefix+'2']);
  }
  return layout;
}
const westSide=(i,id)=>id==='north_'+i||id==='s'+i;
for(const i of [1,2])test('west to n'+i+': keep the chosen sidewalk and restore two legal points',()=>{
  for(const dt of [1/30,1/60,.18]){
    const layout=eastboundWestStreet(),seed=createWanderWorld(layout).checkpoint();
    const w=createWanderWorld(layout,{savedCheckpoint:seed}),surface=createWalkSurface(layout.terrain);
    const goal='n'+i;
    assert(w.command('player',{type:'move',node:goal,requireClear:true}));
    let side=null;
    for(let f=0;f<15/dt&&w.activeMovement();f++){
      const prev=w.snapshot().companion;
      w.tickRoamFrame(dt);
      const {player:p,companion:c}=w.snapshot();
      if(p.node===goal&&!p.moving&&westSide(i,c.target))side??=c.target;
      assert(westGap(p,c)>=.7999&&westGap(prev,c)<=1.65*dt+.00001);
      assert(surface.clearLine(prev,c));
    }
    assert(side);
    const q=w.checkpoint();assert.equal(q?.player.node,goal);assert.equal(q.companion.node,side);
    assert.equal(q.mode,'follow');
    assert.deepEqual(w.drainEvents().filter(e=>e.role==='companion'&&e.node===side),
      [{type:'arrived',role:'companion',node:side}]);
    assert.deepEqual(createWanderWorld(layout,{savedCheckpoint:q}).checkpoint(),q);
  }
});
test('a slow eastward stick release resolves a shared centre once without switching an existing side',()=>{
  for(const i of [1,2])for(const dt of [1/30,1/60,.18])for(const offset of [-.7,0,.8]){
    const w=createWanderWorld(eastboundWestStreet());
    w.command('player',{type:'drive',x:.6,z:.004});
    for(let f=0;f<12/dt&&w.snapshot().player.x< -27+4*i+offset;f++)w.tickRoamFrame(dt);
    const dest=w.snapshot().companion.target;
    w.command('player',{type:'drive',x:0,z:0});
    for(let f=0;f<10/dt;f++)w.tickRoamFrame(dt);
    const q=w.checkpoint();
    assert.equal(q?.player.node,'n'+i);assert(westSide(i,q.companion.node));
    if(westSide(i,dest))assert.equal(q.companion.node,dest);
    w.drainEvents();for(let f=0;f<30;f++)w.tickRoamFrame(dt);
    assert.equal(w.checkpoint(),q);assert.deepEqual(w.drainEvents(),[]);
  }
});
test('west sidewalks: no invented arrival through a wall or replay after stopping or redirecting',()=>{
  for(const action of ['wall','halt','move','interrupt','wait']){
    const layout=eastboundWestStreet();
    if(action==='wall')layout.terrain.obstacles=[[-31,-13,.44,1.8],[-31,-13,-1.8,-.44]];
    const w=createWanderWorld(layout);
    if(action==='wait')w.command('companion',{type:'wait'});
    assert(w.command('player',{type:'move',node:'n1',requireClear:true}));
    for(let j=0;j<180&&Math.abs(w.snapshot().companion.z)<.7;j++)w.tick(1/30);
    if(action==='move'||action==='halt'||action==='interrupt'){
      assert(westSide(1,w.snapshot().companion.target));
      assert(Math.abs(w.snapshot().companion.z)>=.7);
      if(action==='interrupt')w.interruptMotion();
      else assert(w.command('companion',action==='move'?{type:'move',node:'n0',requireClear:true}:{type:action}));
    }
    for(let j=0;j<180;j++)w.tick(.1);
    assert(!w.drainEvents().some(e=>e.role==='companion'&&westSide(1,e.node)));
    if(action==='wall')assert.equal(w.checkpoint(),null);
    if(action==='wait')assert.equal(w.checkpoint()?.companion.node,'tea_join');
    if(action==='move')assert.equal(w.checkpoint()?.companion.node,'n0');
    if(action!=='wall')assert.equal(w.snapshot().companion.target,null);
  }
});
test('a shorter wall on the eastbound street is passed around its end, never through it',()=>{
  const layout=eastboundWestStreet();
  layout.terrain.obstacles=[[-26,-15,.44,1.8],[-26,-15,-1.8,-.44]];
  const w=createWanderWorld(layout),surface=createWalkSurface(layout.terrain);
  assert(w.command('player',{type:'move',node:'n1',requireClear:true}));
  let wentAround=false;
  for(let j=0;j<700&&w.activeMovement();j++){
    const from=w.snapshot().companion;
    w.tick(1/30);
    const {player,companion:c}=w.snapshot();
    assert(surface.clearLine(from,c));assert(westGap(from,c)<=1.65/30+.00001);
    assert(westGap(player,c)>=.7999);
    if(Math.abs(c.z)>.45&&Math.abs(c.z)<1.75&&c.x< -26.26)wentAround=true;
  }
  assert(wentAround);assert(westSide(1,w.checkpoint()?.companion.node));
});
test('n2 stick release keeps the near side of an old n2 to sidewalk to n1 return leg',()=>{
  for(const dt of [.08,.1,.25])for(const sign of [-1,1])for(const wait of [true,false]){
    const L=eastboundWestStreet(),w=createWanderWorld(L),prefix=sign<0?'north_':'s';
    assert(w.command('player',{type:'drive',x:.58165,z:sign*.00204}));
    for(let f=0;f<16/dt&&w.snapshot().player.x< -19.26;f++)w.tickRoamFrame(dt);
    assert.equal(w.snapshot().companion.target,prefix+'1');
    if(wait)assert(w.command('companion',{type:'halt'}));
    assert(w.command('player',{type:'drive',x:0,z:0}));
    for(let f=0;f<12/dt;f++)w.tickRoamFrame(dt);
    const cp=w.checkpoint(),s=w.snapshot();
    assert.equal(s.companion.target,null);
    if(wait){
      assert.equal(s.companionMode,'wait');assert(!w.drainEvents().some(e=>e.role==='companion'&&e.node===prefix+'2'));
    }else{
      assert.equal(cp?.player.node,'n2');assert.equal(cp.companion.node,prefix+'2');
      assert.deepEqual(createWanderWorld(L,{savedCheckpoint:cp}).checkpoint(),cp);
    }
  }
});
