// Camera geometry lives in model-local coordinates, independent of current zoom.
const finite = Number.isFinite
const average = a => a.reduce((x,y)=>x+y,0)/a.length
export function normalizeFraming(value) {
  return value === 'head' || value === 'portrait' ? value : 'full'
}
export function createFaceGeometry(model, profile) {
  const internal = model?.internalModel, core = internal?.coreModel?.getModel?.()
  const d = core?.drawables, parts = core?.parts
  const ids = parts?.ids, parents = parts?.parentIndices ?? parts?.parentPartIndices, drawableParents = d?.parentPartIndices
  const select = keys => {
    if (!Array.isArray(keys) || !ids || !drawableParents) return []
    const wanted = new Set(keys.slice(0,32).map(String))
    const selected = []
    for (let i=0;i<drawableParents.length;i++) {
      let p=drawableParents[i]
      for(let n=0; p>=0 && p<ids.length && n<64; n++) {
        if(wanted.has(String(ids[p]))) {selected.push(i);break}
        p=parents?.[p] ?? -1
      }
    }
    return selected
  }
  const faceIds=select(profile?.facePartIds), headIds=select(profile?.headPartIds)
  const bounds = indices => {
    let x0=Infinity,y0=Infinity,x1=-Infinity,y1=-Infinity
    for(const i of indices) {
      if(d?.opacities?.[i] <= .02) continue
      let v
      try { v=internal.getDrawableVertices?.(i) } catch (_) { continue }
      const m=internal.localTransform
      if(!v || !m) continue
      for(let j=0;j+1<v.length;j+=2) {
        const x=m.a*v[j]+m.c*v[j+1]+m.tx-model.pivot.x
        const y=m.b*v[j]+m.d*v[j+1]+m.ty-model.pivot.y
        if(!finite(x)||!finite(y))continue
        x0=Math.min(x0,x);x1=Math.max(x1,x);y0=Math.min(y0,y);y1=Math.max(y1,y)
      }
    }
    return x1>x0&&y1>y0 ? {x:x0,y:y0,width:x1-x0,height:y1-y0}:null
  }
  let previous=null, at=-Infinity
  return (calibration={}, now=0) => {
    if(previous && now-at<80)return previous
    const w=internal?.width,h=internal?.height
    if(!(w>0&&h>0))return null
    const pivot=model.pivot, valid=z=>finite(z?.u)&&finite(z?.v)&&z.u>=0&&z.u<=1&&z.v>=0&&z.v<=1
    const eyes=[calibration['eye-left'],calibration['eye-right']].filter(valid)
    const mouth=valid(calibration.mouth)?calibration.mouth:null
    const u=eyes.length?average(eyes.map(z=>z.u)):mouth?.u??.5
    const v=eyes.length?(average(eyes.map(z=>z.v))+(mouth?.v??average(eyes.map(z=>z.v))+.09))/2:mouth?mouth.v-.045:.22
    const f=bounds(faceIds), hd=bounds(headIds)
    const face=eyes.length && mouth ? {x:w*u-pivot.x,y:h*v-pivot.y} :
      f?{x:f.x+f.width*.5,y:f.y+f.height*.53}: {x:w*u-pivot.x,y:h*v-pivot.y}
    const hw=hd?.width??w*.55, hh=hd?.height??h*.36
    const head=hd?{x:hd.x+hw*.5,y:hd.y+hh*.5,width:hw,height:hh}:
      {x:face.x,y:face.y-hh*.15,width:hw,height:hh}
    previous={face,head};at=now;return previous
  }
}
export function headFramingScale(viewW,viewH,head) {
  return Math.min(viewW/(head.width*1.30),viewH/(head.height*1.38))
}
export function faceCameraPose(base,face,zoom,closeness,targetY=.5) {
  const x=base.x+face.x*base.scale,y=base.y+face.y*base.scale
  return {x:base.x+(1-zoom)*face.x*base.scale+closeness*(base.width*.5-x),
    y:base.y+(1-zoom)*face.y*base.scale+closeness*(base.height*targetY-y)}
}
