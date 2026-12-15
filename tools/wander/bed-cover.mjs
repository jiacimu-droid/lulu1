// Bed covers are local decoration, not stock, rewards or a role's action.
export const OWN_COVERS=Object.freeze({
 original:Object.freeze({name:'原来的靛蓝床罩'}),
 linen:Object.freeze({name:'本色棉布',weave:0}),
 moss:Object.freeze({name:'苔绿斜纹',weave:1})
});
export const validOwnCover=id=>typeof id==='string'&&Object.hasOwn(OWN_COVERS,id);
export const ownCover=record=>record?.cover?.version===1&&
 validOwnCover(record.cover.style)&&record.cover.style!=='original'?record.cover.style:'original';

export function createBedCoverPreview(){
 let sequence=0,pending=null;
 return {
  get pending(){return pending;},
  choose(from,to){
   if(!validOwnCover(from)||!validOwnCover(to)||from===to)return false;
   pending=Object.freeze({version:1,id:++sequence,from,to,drawn:false});
   return true;
  },
  draw(id,to){
   if(!pending||pending.id!==id||pending.to!==to||pending.drawn)return false;
   pending=Object.freeze({...pending,drawn:true});return true;
  },
  cancel(){pending=null;}
 };
}
