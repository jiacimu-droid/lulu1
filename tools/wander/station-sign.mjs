// A single baked albedo is shared by all 12 boards. The west exit sits
// under two very close lamps, while the line and interchange signs are
// normally in shade. No change to the lamps, letters, UVs or clue hit test.
const ink='image/jpeg:ebfef5b575081099aaea7f95505d406e1ec172ffc3ef1c33ce9c2984dd0dc37d';
const near=(p,x,y,z)=>p&&Math.hypot(p.x-x,p.y-y,p.z-z)<.01;
const fixed=(a,x,y,z)=>Array.isArray(a)&&a[0]===x&&a[1]===y&&a[2]===z;

// Only the original station has a local (non-pooled) brick survey.
// Add the 67 KB sign to the same digest batch, not the entire 4 MB hall.
export function stationSigns(targets,images,root,metro){
 if(!targets||!fixed(metro?.playerSign,137.45,4.16,13.27)||!fixed(metro.partnerSign,134.8,4.12,18.77)||
    !Array.isArray(metro.lights)||![134.5,138.6].every(x=>metro.lights.slice(0,20).some(p=>fixed(p,x,4.18,12.2))))return null;
 const exit=root.children.find(o=>o.name==='Object1284485002');
 const line=root.children.find(o=>o.name==='Object1284487001');
 const face=exit?.material,map=face?.map;
 if(!face?.isMeshStandardMaterial||face.name!=='Street_M_signs_metro'||line?.material!==face||
    face.color.r!==1||face.color.g!==1||face.color.b!==1||face.transparent||
    !map?.isTexture||map.channel!==0||map.flipY||!images?.has(map.image)||
    !near(exit.position,137.45,3.868,13.27)||!near(line.position,134.796,3.859,18.77))return null;
 const signs=root.children.filter(o=>o.material===face);
 if(signs.length!==12||signs.some(o=>!o.isMesh||o.geometry?.index?.count!==108||o.geometry?.attributes?.position?.count!==56))return null;
 targets.add(map.image);
 return exit;
}

export function bindStationSigns(exit,keys){
 const face=exit?.material;
 if(!face||!keys?.some(([,maps,key])=>key===ink&&maps.includes(face.map)))return null;
 // This view is explicitly entered/exited. Do not dim the yellow sign
 // while walking or shift the whole hall's exposure on every frame.
 // Preserve the white lettering on the dark half of the same board.
 const local=face.clone();
 exit.material=local;
 face.color.multiplyScalar(1.75);
 return sign=>local.color.setScalar(near(sign,137.45,4.16,13.27) ? .32 : 1);
}
