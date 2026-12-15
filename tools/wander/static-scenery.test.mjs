import {hideBlankJunctionDecals,hideBlankTofuForegroundDecal} from './street-road-marks.mjs';
import assert from 'node:assert/strict';
import test from 'node:test';
import * as T from '../live2d/node_modules/three/build/three.module.js';
import {lockSceneryMatrices,lockPackScenery,staticChunkBounds,createSceneryCuller} from './static-scenery.mjs';

function fixture(){
 const scene=new T.Scene(),root=new T.Group(),child=new T.Group();
 const mesh=new T.Mesh(new T.BoxGeometry(1.2,1.4,.9),new T.MeshBasicMaterial());
 scene.add(root);root.add(child);child.add(mesh);
 root.position.set(3,0,4);root.rotation.y=.34;child.position.set(-.8,.5,1.3);
 mesh.matrixAutoUpdate=false;mesh.matrix.makeTranslation(.17,.22,-.12);
 return {scene,root,child,mesh};
}
test('fixed GLB world matrices, bounding boxes and collision rays remain identical',()=>{
 const {scene,root,child,mesh}=fixture();
 scene.updateMatrixWorld(true);
 const before=mesh.matrixWorld.clone(),box=new T.Box3().setFromObject(mesh);
 const center=mesh.getWorldPosition(new T.Vector3());
 const ray=new T.Raycaster(center.clone().add(new T.Vector3(10,0,0)),new T.Vector3(-1,0,0));
 const hits=()=>ray.intersectObject(mesh).map(v=>[v.distance,v.point.toArray()]);
 const rawHits=hits();assert(rawHits.length);
 assert.equal(lockPackScenery('west','models/district_west.glb',{scene:root,animations:[]}),3);
 let work=0;
 for(const o of [root,child,mesh])o.updateMatrix=()=>{work++;};
 for(let n=0;n<33;n++)scene.updateMatrixWorld(true);
 assert.equal(work,0);assert(mesh.matrixWorld.equals(before));
 assert(new T.Box3().setFromObject(mesh).equals(box));assert.deepEqual(hits(),rawHits);
 mesh.material.color.set(0x668899);mesh.visible=false;assert(mesh.material.color.getHex()===0x668899);
 scene.remove(root);assert.equal(root.parent,null);
});
test('animated and unreviewed children, transformed scene, tea and vending never opt in',()=>{
 const {scene,root,child}=fixture();
 const pack={scene:root,animations:[]};
 assert.equal(lockPackScenery('vending_stop','models/vending-street.glb',pack),0);
 assert.equal(lockPackScenery('tea_room','models/tea-room.glb',pack),0);
 assert.equal(lockPackScenery('west','models/custom.glb',pack),0);
 assert.equal(lockPackScenery('west','models/district_west.glb',{...pack,animations:[{}]}),0);
 const bone=new T.Bone();child.add(bone);assert.equal(lockSceneryMatrices(root),0);child.remove(bone);
 const light=new T.PointLight();child.add(light);assert.equal(lockSceneryMatrices(root),0);child.remove(light);
 scene.position.x=3;assert.equal(lockSceneryMatrices(root),0);scene.position.x=0;
 const group=new T.Group();scene.add(group);group.add(root);assert.equal(lockSceneryMatrices(root),0);
 assert.equal(root.matrixAutoUpdate,true);assert.equal(child.matrixWorldAutoUpdate,true);
});

test('whole out-of-frame street is skipped only during draw and stops skipping at the frustum edge',()=>{
 const {root,child,mesh}=fixture();
 assert.equal(lockSceneryMatrices(root),3);
 const boundsForDraw=staticChunkBounds(T,'west',root);
 assert(boundsForDraw);
 assert.equal(staticChunkBounds(T,'tea_outside',root),null);
 mesh.frustumCulled=false;
 assert.equal(staticChunkBounds(T,'west',root),null);
 mesh.frustumCulled=true;
 const camera=new T.PerspectiveCamera(50,1,.1,60),api=createSceneryCuller(T);
 const live={root,boundsForDraw};
 const originalVisibility=root.visible;
 camera.position.set(0,3,0);camera.lookAt(-15,3,0);
 api.hide(camera,[live]);assert.equal(root.visible,false);api.restore();assert.equal(root.visible,originalVisibility);
 camera.lookAt(mesh.getWorldPosition(new T.Vector3()));
 api.hide(camera,[live]);assert.equal(root.visible,true);api.restore();
 root.visible=false;camera.lookAt(-15,3,0);
 api.hide(camera,[live]);api.restore();assert.equal(root.visible,false);
});

test('immutable outdoor world matrices skip traversal until a child is added or the root moves',()=>{
 const {scene,root,child,mesh}=fixture();
 scene.updateMatrixWorld(true);
 const expected=mesh.matrixWorld.clone();
 let visits=0;
 const raw=mesh.updateMatrixWorld;
 mesh.updateMatrixWorld=function(force){visits++;return raw.call(this,force);};
 assert.equal(lockPackScenery('west','models/district_west.glb',{scene:root,animations:[]}),3);
 for(let i=0;i<50;i++)scene.updateMatrixWorld(true);
 assert.equal(visits,0);
 assert(mesh.matrixWorld.equals(expected));
 const added=new T.Object3D();added.position.set(2,3,.5);child.add(added);
 scene.updateMatrixWorld(true);
 assert.equal(visits,1);
 assert(added.matrixWorld.equals(new T.Matrix4().multiplyMatrices(child.matrixWorld,added.matrix)));
 const x=fixture();
 lockPackScenery('west','models/district_west.glb',{scene:x.root,animations:[]});
 x.scene.remove(x.root);x.scene.add(x.root);
 assert.equal(Object.hasOwn(x.root,'updateMatrixWorld'),false);
});

test('fixed indoor room keeps ordinary traversal for local interactions',()=>{
 const {scene,root,child}=fixture();
 assert.equal(lockPackScenery('metro_hall','models/metro-hall.glb',{scene:root,animations:[]}),3);
 let visits=0;const raw=child.updateMatrixWorld;
 child.updateMatrixWorld=function(force){visits++;return raw.call(this,force);};
 scene.updateMatrixWorld(true);assert.equal(visits,1);
});

test('only the two proven textureless decals are skipped, leaving road and custom art inside the fixed tile',()=>{
 const f=joinDecalFixture(),loc='models/new_street_join.glb';
 assert.equal(hideBlankJunctionDecals('another',loc,f),0);
 assert.equal(hideBlankJunctionDecals('next_street_join',loc,f),2);
 assert.equal(hideBlankJunctionDecals('next_street_join',loc,f),0);
 assert.equal(f.scene.children[2].visible,true);
 assert(f.scene.children.slice(0,2).every(o=>!o.visible&&o.geometry.index.count===6&&o.parent===f.scene));
 const restored=joinDecalFixture();restored.scene.children[1].material.map=new T.Texture();
 assert.equal(hideBlankJunctionDecals('next_street_join',loc,restored),0);
 const textured=joinDecalFixture();textured.parser.json.materials[0].pbrMetallicRoughness.baseColorTexture={index:0};
 assert.equal(hideBlankJunctionDecals('next_street_join',loc,textured),0);
 const misplaced=joinDecalFixture();misplaced.scene.children[1].position.x+=.1;
 assert.equal(hideBlankJunctionDecals('next_street_join',loc,misplaced),0);
 for(const x of [restored,textured,misplaced])assert(x.scene.children.every(o=>o.visible));
});
function joinDecalFixture(){
 const scene=new T.Group(),associations=new Map();
 const mat=new T.MeshStandardMaterial({color:0x999999});mat.name='Street_M_road_decals';
 const type=(p)=>{const geometry=new T.PlaneGeometry(150,120);geometry.rotateX(-Math.PI/2);
  const q=new T.Mesh(geometry,mat);q.position.set(...p);const i=scene.children.length;scene.add(q);associations.set(q,{nodes:i});return q;};
 type([78.15,0,-.46]);type([77.88,-.04,10.81]);type([76,.11,12.3]);
 const nodes=[{name:'Plane058',mesh:0},{name:'Plane058.001',mesh:0},{name:'PaintedCrossing',mesh:0}];
 const parser={associations,json:{nodes,meshes:[{primitives:[{material:0}]}],
   materials:[{pbrMetallicRoughness:{baseColorFactor:[.61,.55,.42,1]}}]}};
 return {scene,parser};
}

test('tofu shop hides only the measured blank square directly above its intact textured asphalt',()=>{
 const f=tofuDecalFixture(),call=f=>hideBlankTofuForegroundDecal(T,'tofu','models/tofu-game-space.glb',f);
 assert.equal(call(f),true);
 assert.equal(call(f),false);
 assert(!f.decal.visible);assert(f.ground.visible&&f.other.visible);
 assert.equal(f.decal.geometry.index.count,6);
 const noRoad=tofuDecalFixture();noRoad.ground.removeFromParent();assert.equal(call(noRoad),false);
 const cutRoad=tofuDecalFixture();cutRoad.ground.geometry.setIndex([0,1,2,0,1,3]);assert.equal(call(cutRoad),false);
 const movedRoad=tofuDecalFixture();movedRoad.ground.position.x+=.05;assert.equal(call(movedRoad),false);
 const noMap=tofuDecalFixture();noMap.ground.material.map=null;assert.equal(call(noMap),false);
 const noImage=tofuDecalFixture();noImage.ground.material.map=new T.Texture();assert.equal(call(noImage),false);
 const replacement=tofuDecalFixture();replacement.decal.material.map=new T.Texture();assert.equal(call(replacement),false);
 for(const a of [noRoad,cutRoad,movedRoad,noMap,noImage,replacement])assert(a.decal.visible&&a.other.visible);
});
function tofuDecalFixture(){
 const scene=new T.Group(),associations=new Map();
 new T.Scene().add(scene);
 const mat=new T.MeshStandardMaterial({color:0x999999});mat.name='Street_M_road_decals';
 const road=new T.MeshStandardMaterial({map:new T.Texture({width:16,height:16})});road.name='Street_M_asphalt_02';
 const make=(b,m)=>{
  const [x0,x1,y,z0,z1]=b,g=new T.BufferGeometry();
  g.setAttribute('position',new T.Float32BufferAttribute([x0,y,z0,x1,y,z0,x1,y,z1,x0,y,z1],3));
  g.setAttribute('uv',new T.Float32BufferAttribute([0,0,1,0,1,1,0,1],2));g.setIndex([0,1,2,0,2,3]);
  const n=new T.Mesh(g,m),i=associations.size;associations.set(n,{nodes:i});
  const folder=new T.Group();scene.add(folder);folder.add(n);
  return n;
 };
 const decal=make([99.69224,105.20776,.00310,49.34224,54.85776],mat);
 const ground=make([86.45,125.45,-.005,39.7,70.7],road);
 const other=make([93.06,93.84,.2277,56.57,60.43],mat);
 const nodes=[{name:'Plane058.002',mesh:0},{name:'Original asphalt ground (section)',mesh:1},{name:'Plane058.005',mesh:0}];
 const json={nodes,meshes:[{primitives:[{material:0}]},{primitives:[{material:1}]}],
  materials:[{pbrMetallicRoughness:{baseColorFactor:[.61,.55,.42,1]}},{pbrMetallicRoughness:{baseColorTexture:{index:0}}}]};
 return {scene,parser:{associations,json},decal,ground,other};
}
