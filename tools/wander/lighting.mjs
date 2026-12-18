// Scene colors are sRGB inputs; Three interpolates in linear light during a transition.
const tones={
 amber:{background:0x9faaca,fog:0xb5abbc,upper:0x596eab,horizon:0xf7baa7,sky:0xbdcff8,ground:0x8b685b,hemi:1.38,key:0xffd5a3,keyI:2.03,rim:0x9fbaff,rimI:.54,exposure:1.05,outsideLamp:0xffa84f,lampI:18,stars:.085,cloud:.56,water:.57},
 evening:{background:0x283557,fog:0x3f4969,upper:0x111d45,horizon:0x635678,sky:0xb5c3ff,ground:0x69506b,hemi:1.22,key:0x9db7ff,keyI:.72,rim:0xb7c0ff,rimI:.60,exposure:1.10,outsideLamp:0xffb050,lampI:31,stars:1,cloud:.40,water:.27},
 daylight:{background:0x9ebad3,fog:0xaebfcf,upper:0x6586bc,horizon:0xe2ede7,sky:0xdde9ff,ground:0x958677,hemi:1.88,key:0xfff0d5,keyI:2.12,rim:0x9fbded,rimI:.50,exposure:1.07,outsideLamp:0xffad5a,lampI:3,stars:0,cloud:.83,water:.95},
};
export const lightNames=Object.freeze(['daylight','amber','evening']);
export const lightLabels=Object.freeze({daylight:'白昼',amber:'暮色',evening:'夜灯'});
export const lightKey='wander-local-light-v1';
export const LIGHT_CLOCK_KEY='wander-local-light-clock-v1';
export const readLightClock=value=>value==='phone';
// Local civil time only: no location access, network or game-save changes.
// The warm preset also serves the brief dawn interval.
export function lightForMinute(minute){
 if(!Number.isInteger(minute)||minute<0||minute>=1440)return 'amber';
 if(minute<330||minute>=1170)return 'evening';
 if(minute<420||minute>=1020)return 'amber';
 return 'daylight';
}
export function phoneLight(date=new Date()){
 return lightForMinute(date.getHours()*60+date.getMinutes());
}
export const validLight=k=>lightNames.includes(k);
Object.values(tones).forEach(Object.freeze);
export const lightStudy=k=>validLight(k)?tones[k]:tones.amber;
export const savedLight=k=>validLight(k)?k:'amber';
export function advanceLight(elapsed,dt){
 // A suspended/struggling WebView does not suddenly fast-forward the palette.
 const base=Number.isFinite(elapsed)?Math.max(0,Math.min(1,elapsed)):0;
 return Math.min(1,base+(Number.isFinite(dt)?Math.max(0,Math.min(.10,dt)):0)/2.15);
}
// Blend local lighting through the real opening only. This is a visual
// envelope, not a collision test, weather mask, or gameplay boundary.
export function doorShelter(inside,inward,along,lo,hi,y,floor){
 const base=inside?1:0;
 if(!Number.isFinite(y)||Math.abs(y-floor)>=.20||
    !Number.isFinite(inward)||inward<=-.8||inward>=.9||!(along>lo&&along<hi))return base;
 const jamb=lightBlend(Math.min(along-lo,hi-along)/.26);
 return base+(lightBlend((inward+.8)/1.7)-base)*jamb;
}
export const nextLight=k=>lightNames[(lightNames.indexOf(savedLight(k))+1)%lightNames.length];
export function lightBlend(t){const x=Math.max(0,Math.min(1,t));return x*x*(3-2*x);}


// Blend only along the riverside cottage's real doorway. Connecting doors
// stay indoors; walking beside a closed wall leaves the street palette alone.
export function cottageShelter(p,home,bed,lounge,inside){
 if(!p||!home||Math.abs(p.y-home.floor)>=.16)return inside?1:0;
 if(p.z>=home.doorSouth&&p.z<=home.doorNorth&&Math.abs(p.x-home.west)<.76){
  const edge=lightBlend(Math.min(p.z-home.doorSouth,home.doorNorth-p.z)/.22);
  const base=inside?1:0;
  return base+(lightBlend((p.x-home.west+.68)/1.42)-base)*edge;
 }
 if(bed&&Math.abs(p.x-bed.west)<.19&&p.z>=bed.doorSouth&&p.z<=bed.doorNorth)return 1;
 if(lounge&&Math.abs(p.z-lounge.south)<.19&&p.x>=lounge.opening[0]&&p.x<=lounge.opening[1])return 1;
 return inside?1:0;
}

// Local desk lighting is visible from the two genuine openings, not through
// timber walls. Fade over a short walking distance to avoid an on/off flash.
export function cottageDeskLight(p,home,bed,inside){
 const base=inside?1:0;
 if(!p||Math.abs(p.y-home.floor)>=.16)return 0;
 function doorway(distance,lo,hi){
  if(distance<=-.65||distance>=.38||p.z<=lo||p.z>=hi)return base;
  const aperture=lightBlend(Math.min(p.z-lo,hi-p.z)/.30);
  return base+(lightBlend((distance+.65)/1.03)-base)*aperture;
 }
 if(Math.abs(p.x-home.west)<.66)return doorway(p.x-home.west,home.doorSouth,home.doorNorth);
 if(bed&&Math.abs(p.x-home.east)<.66)return doorway(home.east-p.x,bed.doorSouth,bed.doorNorth);
 return base;
}

// The installed Tokyo hall has its own rail of warm fixtures. Do not use
// open-air directional light through its roof or let it switch at a step.
// Bind only the surveyed pack; a different hall keeps its authored light.
export function metroHallLighting(m){
 const metro=m?.appearance?.metro,box=metro?.interior;
 if(metro?.chunk!=='metro_hall'||!Array.isArray(box)||box.length!==4||
    ![127.7,152,7.5,31.8].every((x,i)=>box[i]===x)||
    !m?.layout?.chunks?.some(c=>c.id==='metro_hall'&&c.url==='models/metro-hall.glb'))return null;
 return ({x,y,z}={})=>{
  if(!Number.isFinite(x)||!Number.isFinite(y)||!Number.isFinite(z)||y<.045||y>.69)return 0;
  // Actual threshold span from the bundled hall's brushed west plate
  // (11.64–14.55); east clearance lies between the two visible jambs.
  if(x>=126.75&&x<128.86&&z>11.64&&z<14.55)
    return lightBlend((x-126.75)/2.11);
  if(x>151&&x<=153.95&&z>21.57&&z<24.24)
    return lightBlend((153.95-x)/2.95);
  return x>=box[0]&&x<=box[1]&&z>=box[2]&&z<=box[3]?1:0;
 };
}
