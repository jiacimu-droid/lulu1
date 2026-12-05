import assert from 'node:assert/strict';
import test from 'node:test';
import {roamLandmarks,roamOptions,roamReplyFits,enactRoamChoice} from './free-roam.mjs';
import {createWanderWorld} from './world-core.mjs';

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

test('joystick travel reduces the walk or run clip rate, and full press restores it',()=>{
 const world=createWanderWorld(layout);
 world.command('companion',{type:'wait'});
 world.command('player',{type:'run'});
 world.command('player',{type:'drive',x:0,z:.4});
 step(world,1);
 assert.equal(world.snapshot().player.animation,'run');
 assert(Math.abs(world.snapshot().player.gaitRate-.4)<1e-9);
 world.command('player',{type:'drive',x:0,z:1});
 step(world,1);
 assert(Math.abs(world.snapshot().player.gaitRate-1)<1e-9);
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
