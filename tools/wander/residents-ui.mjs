import {WALKING_RESIDENTS} from './resident-follow.mjs';
import {nearbyResident} from './residents.mjs';
import {NEIGHBOR_KEY,OLD_NEIGHBOR_KEY,NIGHT_MAP_TITLE,neighbors,heardResidentOpening,readNeighbors,residentConversation,
 changeNeighbors,nightMapNext,nightMapNotes} from './resident-stories.mjs';

export function mountResidents(doc,{plan,runtime,walk,notice,closeRoutes,pauseMovement,openBook,openSwatch,online,neighborhood,storage=localStorage}){
 if(!plan?.length)return null;
 function add(tag,parent,text){
  const e=doc.createElement(tag);e.textContent=text??'';parent.append(e);return e;
 }
 function button(text,parent){
  const b=add('button',parent,text);b.type='button';return b;
 }
 const deck=doc.querySelector('.routeButtons'),list=add('div',deck.parentElement);
 list.className='routeButtons';list.hidden=true;list.setAttribute('aria-label','街坊位置');
 const route=button('认识街坊',deck);route.id='residentRoute';route.hidden=true;
 const story=button(NIGHT_MAP_TITLE,deck);story.id='nightMapRoute';story.hidden=true;
 const greet=button('向街坊打招呼',doc.querySelector('.chapterControls'));greet.id='greetResident';greet.hidden=true;
 greet.setAttribute('aria-haspopup','dialog');
 const cast=new Map(plan.map(p=>[p.id,p]));
 let frame,active=null,record=readNeighbors(null);
 try{record=readNeighbors(storage.getItem(NEIGHBOR_KEY));}catch{}

 add('style',doc.head,`
 body.resident-talking #chrome,body.resident-talking #arcadePanel{visibility:hidden}
 #residentTalk{position:fixed;inset:auto 0 0;width:100%;max-width:none;max-height:min(54dvh,300px);
  margin:0;border:0;padding:14px max(18px,env(safe-area-inset-right)) max(9px,env(safe-area-inset-bottom)) max(18px,env(safe-area-inset-left));
  overflow:auto;overscroll-behavior:contain;background:linear-gradient(0deg,#15151afc 0%,#171821f0 72%,#1a1a209c 100%);color:#fff7ef}
 #residentTalk::backdrop{background:linear-gradient(180deg,transparent 56%,#10101534 100%)}
 #residentTalk .talkGrid{max-width:1000px;margin:auto;display:grid;grid-template-columns:minmax(0,1fr) minmax(150px,.76fr);gap:clamp(12px,3vw,30px);align-items:end}
 #residentTalk .talkCopy{min-width:0}
 #residentTalk .talkMeta{display:flex;justify-content:space-between;gap:8px;align-items:center;margin-bottom:4px}
 #residentTalk .ticketHeader{letter-spacing:.045em;color:#e8d8bb;font-size:11px}
 #residentTalk h2{font-size:clamp(17px,4.8dvh,23px);margin:0 0 3px;color:#ffdba8}
 #residentTalk p{margin:0;line-height:1.46}
 #residentTalkLine{outline:none;max-height:19dvh;overflow:auto;font-size:clamp(13px,3.5dvh,16px);scrollbar-width:thin}
 #residentTalk .talkActions{display:grid;gap:4px;max-height:min(34dvh,calc(54dvh - 62px));overflow:auto;overscroll-behavior:contain;padding:1px 4px 1px 1px;scrollbar-width:thin}
 #residentTalk .talkActions button{min-height:36px;padding:5px 11px;white-space:normal;text-align:left;line-height:1.25;
  border-radius:6px 13px 13px 6px;border:1px solid #ffffff48;background:#30313ed9;color:#fff8ee}
 #residentTalk .talkActions button[data-story]{border-left:3px solid #efd0a0;padding-left:9px}
 #residentTalk .talkActions button:focus-visible,#residentTalk .talkActions button:hover{background:#55485b}
 #residentTalk .talkFooter{max-width:1000px;margin:5px auto 0;display:flex;gap:8px;align-items:center;justify-content:space-between}
 #residentTalk .talkProgress{font-size:11px;color:#ddd1c1}
 #residentTalk .talkError{font-size:12px;color:#ffb9ae}
 #residentTalk .talkClose{min-height:32px;padding:3px 9px;border-radius:7px;background:transparent;color:#f9e8cf;border-color:#ffffff49}
 @media(orientation:portrait){
  #residentTalk{max-height:62dvh;padding-inline:max(15px,env(safe-area-inset-left))}
  #residentTalk .talkGrid{grid-template-columns:1fr;gap:9px}
  #residentTalk .talkActions{max-height:23dvh}
 }
 `);
 const dialog=add('dialog',doc.body);dialog.id='residentTalk';
 dialog.setAttribute('aria-labelledby','residentTalkName');
 const grid=add('div',dialog);grid.className='talkGrid';
 const copy=add('div',grid);copy.className='talkCopy';
 const meta=add('div',copy);meta.className='talkMeta';
 const place=add('small',meta);place.className='ticketHeader';
 const name=add('h2',copy);name.id='residentTalkName';
 const line=add('p',copy);line.id='residentTalkLine';line.setAttribute('aria-live','polite');line.tabIndex=-1;
 const error=add('p',copy);error.className='talkError';error.hidden=true;error.setAttribute('role','status');
 const actions=add('div',grid);actions.className='talkActions';actions.setAttribute('aria-label','对话选项');
 const footer=add('div',dialog);footer.className='talkFooter';
 const progress=add('p',footer);progress.className='talkProgress';
 const close=button('结束对话',footer);close.className='talkClose';
 close.onclick=()=>dialog.close();
 dialog.addEventListener('close',()=>{if(!dialog.open){active=null;runtime.focusResident?.(null);doc.body.classList.remove('resident-talking');}});

 const memo=add('section',doc.querySelector('#bookStory'));memo.id='nightMapMemo';
 doc.querySelector('#bookStory').prepend(memo);
 add('h3',memo,NIGHT_MAP_TITLE);
 const notes=add('ul',memo),ending=add('p',memo);
 try{
  const old=readNeighbors(storage.getItem(OLD_NEIGHBOR_KEY));
  if(old.ending)add('p',doc.querySelector('#bookStory'),
   '旧街坊手记 · 留给晚归人的地图：'+(old.ending==='wait'?'走散了，就在西口外等。':'沿着亮灯的路走。'));
 }catch{}
 function renderMemo(){
  memo.hidden=!record.ending;
  notes.replaceChildren();
  if(memo.hidden){ending.textContent='';return;}
  for(const note of nightMapNotes(record))add('li',notes,note);
  ending.textContent='这次选的试拍方案：'+neighbors.xiaohua.endings[record.ending].ask+'。';
 }
 renderMemo();

 const street=()=>frame?.visible&&!doc.hidden;
 const storyAvailable=()=>street()&&frame.chapter===4;
 function move(person){
  if(!street()||!person)return;
  const at=runtime.residentLocations().find(r=>r.id===person.id);
  if(at?.roaming&&runtime.followingResident()===person.id){notice(person.name+'现在在你附近走动，等停下再打招呼。');return;}
  if(walk(person.meet.id)){closeRoutes();list.hidden=true;}
  else notice('现在走不到'+person.name+'身边，先到宽一点的地方。');
 }
 for(const person of plan){
  const chip=button(person.name+' · '+person.area,list);chip.dataset.residentRoute=person.id;
  chip.onclick=()=>{if(storyAvailable())move(person);};
 }
 route.onclick=()=>{if(storyAvailable())list.hidden=!list.hidden;};
 function nearby(){
  const status=runtime.status(),view=runtime.snapshot();
  return street()&&nearbyResident(runtime.residentLocations(),view.player,status.residents);
 }
 function navigate(person){
  if(!person)return;
  if(nearby()?.id===person?.id)open(person);
  else move(person);
 }
 story.onclick=()=>{
  if(!storyAvailable())return;
  if(record.ending){closeRoutes();openBook();return;}
  navigate(cast.get(nightMapNext(record)));
 };
 function save(person,action){
  const latest=readNeighbors(storage.getItem(NEIGHBOR_KEY));
  const next=changeNeighbors(latest,person.id,action,storyAvailable());
  if(!next){record=latest;return false;}
  const data=JSON.stringify(next);
  if(data!==JSON.stringify(latest))storage.setItem(NEIGHBOR_KEY,data);
  record=next;renderMemo();return true;
 }
 function render(person,reply=null){
  const talk=residentConversation(record,person.id,storyAvailable());
  place.textContent=person.area+' · '+neighbors[person.id].role;
  name.textContent=person.name;line.textContent=reply??talk.intro;
  const hasStory=storyAvailable()&&record.started;
  const next=hasStory&&cast.get(nightMapNext(record));
  const opening=heardResidentOpening(record,person.id);
  progress.hidden=false;
  progress.textContent=record.ending?'试拍方案已收进纪念册。':
   next?nightMapNotes(record).length+' / 3 项确认 · 下一位 '+next.name:'初见话题 '+opening.length+' / 5';
  const scroll=actions.scrollTop;actions.replaceChildren();
  for(const choice of talk.choices){
   const b=button(choice.ask,actions);
   if(choice.id!=='everyday')b.dataset.story='';
   b.dataset.residentAction=choice.id;
   if(opening.some(o=>o.ask===choice.ask))b.setAttribute('aria-label',choice.ask+'（已聊过）');
   b.onclick=()=>{
    if(active?.id!==person.id||nearby()?.id!==person.id){dialog.close();return;}
    try{
     error.hidden=true;
     if(save(person,choice.id)){
      render(person,choice.reply);
      line.focus({preventScroll:true});
     }else render(person);
    }catch{error.textContent='这句话还没存进纪念册，可以再试一次。';error.hidden=false;}
   };
  }
  for(const choice of neighborhood?.residentChoices(person)??[]){
   const b=button(choice.ask,actions);b.dataset.residentAction=choice.id;
   b.onclick=()=>{
    if(active?.id!==person.id||nearby()?.id!==person.id)return;
    try{const reply=choice.run();error.hidden=true;render(person,reply);}
    catch{error.textContent='账本没存下来，请再试一次。';error.hidden=false;}
   };
  }
  const bound=online?.boundRole(person.id);
  const mayFollow=()=>Object.hasOwn(WALKING_RESIDENTS,person.id)&&!runtime.followingResident()&&!nearby()?.roaming;
  if(runtime.followingResident()===person.id){
   button('在这里道别',actions).onclick=()=>{
    if(nearby()?.id!==person.id)return;
    runtime.dismissResident();dialog.close();notice(person.name+'沿来路回去了。');
   };
  }else if(!bound&&mayFollow()){
   button('要不要一起走？',actions).onclick=()=>{
    if(active?.id!==person.id||nearby()?.id!==person.id)return;
    if(runtime.inviteResident(person.id)){dialog.close();notice(person.name+'：'+WALKING_RESIDENTS[person.id]);}
    else{error.textContent='这里暂时走不开，过一会儿再邀请。';error.hidden=false;}
   };
  }
  if(online){
   const more=button('发消息',actions);more.dataset.residentFreeChat='';
   more.onclick=()=>{
    if(active?.id!==person.id||nearby()?.id!==person.id)return;
    dialog.close();
    online.open({speaker:'resident',person:person.id,role:bound?.value,
     name:bound?person.name+' · '+bound.textContent:person.name,persona:neighbors[person.id].persona,seed:bound?[]:opening,
     current:()=>nearby()?.id===person.id&&online.boundRole(person.id)?.value===bound?.value,
     choices:()=>bound&&mayFollow()?[{id:'follow',label:'跟着玩家同行'}]:[],
     enact(choice,words){
      if(choice.id!=='follow'||!mayFollow()||!runtime.inviteResident(person.id))return false;
      notice(bound.textContent+'：'+words);return true;
     },
     scene:()=>person.area+'。'+(!record.started?'尚未接下试拍委托。':record.ending?
      '试拍方案已记录：'+neighbors.xiaohua.endings[record.ending].ask:'玩家已确认：'+nightMapNotes(record).join('；'))});
   };
  }
  if(next&&next.id!==person.id){
   const go=button('去找'+next.name,actions);go.dataset.residentNext=next.id;
   go.onclick=()=>{dialog.close();move(next);};
  }
  if(record.ending){
   if(typeof openSwatch==='function'){
    const next=button('带同伴去茶间试灯',actions);next.dataset.residentSwatch='';
    next.onclick=()=>{if(active?.id===person.id&&nearby()?.id===person.id){dialog.close();openSwatch();}};
   }
   button('翻开纪念册',actions).onclick=()=>{dialog.close();openBook();};
  }
  actions.scrollTop=scroll;line.scrollTop=0;
 }
 function open(person){
  if(!person||dialog.open||doc.querySelector('dialog[open]')||nearby()?.id!==person.id)return;
  pauseMovement();closeRoutes();active=person;error.hidden=true;
  // Render the first greeting before marking the introduction as heard.
  const intro=residentConversation(record,person.id,storyAvailable()).intro;
  try{save(person,'hello');}catch{}
  render(person,intro);runtime.greetResident?.(person.id);actions.scrollTop=0;dialog.showModal();
  runtime.focusResident?.(person.id);doc.body.classList.add('resident-talking');line.focus({preventScroll:true});
 }
 greet.onclick=()=>{const person=nearby();if(person)open(person);};

 return {dialog,navigate,done:()=>!!record.ending,refresh(nextFrame){
  frame=nextFrame;
  route.hidden=story.hidden=!storyAvailable();
  if(route.hidden||doc.querySelector('#routes').hidden)list.hidden=true;
  const person=street()&&nearbyResident(runtime.residentLocations(),frame.view.player,frame.status.residents);
  greet.hidden=!person;
  if(person){
   const label='和'+person.name+(residentConversation(record,person.id,false).known?'聊聊':'打招呼');
   if(greet.textContent!==label)greet.textContent=label;
  }
  if(active&&dialog.open&&person?.id!==active.id)dialog.close();
  doc.body.dataset.residents=(frame.status.residents??[]).join(',');
 }};
}
