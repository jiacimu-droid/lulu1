// Artwork made for this room only: one repeating ceramic face and fine grout.
// Bake once at construction; mipmaps keep thin joints quiet on mobile.
const SIZE=64;
export function cornerFloorTexture(T) {
 const rgba=new Uint8Array(SIZE*SIZE*4);
 for(let z=0;z<SIZE;z++)for(let x=0;x<SIZE;x++){
  const i=(z*SIZE+x)*4,edge=Math.min(x,z,SIZE-1-x,SIZE-1-z);
  // Tile and grout are on one flat surface. The top/left edge catches light;
  // small stochastic variation breaks the digital flat color without grain flicker.
  const noise=((Math.imul(x+29,1013904223)^Math.imul(z+7,1664525))>>>11)%9-4;
  const bevel=edge===2?(x<3||z<3?10:-11):0;
  const base=edge<2?[133,124,112]:[197,187,170];
  rgba[i]=base[0]+noise+bevel;rgba[i+1]=base[1]+noise+bevel;rgba[i+2]=base[2]+noise+bevel;rgba[i+3]=255;
 }
 const tex=new T.DataTexture(rgba,SIZE,SIZE,T.RGBAFormat);
 tex.name='Corner shop ceramic and grout';
 tex.colorSpace=T.SRGBColorSpace;
 tex.wrapS=tex.wrapT=T.RepeatWrapping;
 tex.repeat.set(8,7);
 tex.minFilter=T.LinearMipmapLinearFilter;
 tex.magFilter=T.LinearFilter;
 tex.generateMipmaps=true;
 tex.needsUpdate=true;
 return tex;
}
