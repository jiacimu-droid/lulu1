export const WANDER_PREFS='wander-game-display-v1';
export function readWanderPrefs(raw){
 const base={frames:'auto',voice:true};
 if(typeof raw!=='string'||raw.length>256)return base;
 try{const data=JSON.parse(raw);return {frames:data?.frames==='battery'?'battery':'auto',voice:data?.voice!==false};}
 catch{return base;}
}
export function mountWanderMenu(doc,{runtime,voice,prefs,prepare,closeMenu,clean,outfits,storage=localStorage}){
 const q=id=>doc.getElementById(id),nav=q('hideHud').closest('nav'),panel=q('potionMenu');
 const make=(tag,where,label)=>{const e=doc.createElement(tag);if(label)e.textContent=label;where.append(e);return e;};
 const btn=(where,label)=>{const e=make('button',where,label);e.type='button';return e;};
 const head=make('div',panel);head.className='wanderMenuHead';
 const title=make('div',head);make('strong',title,'与你漫游');make('small',title,'街区手册');
 const dismiss=btn(head,'×');dismiss.className='wanderMenuClose';dismiss.setAttribute('aria-label','收起漫游菜单');dismiss.onclick=closeMenu;
 panel.prepend(head);
 const shortcuts=make('div',panel);shortcuts.className='wanderMenuGrid';
 for(const [id,label,icon] of [['routesToggle','街区地图','⌖'],['activityPotion','怎么玩','◇'],['bookPotion','纪念册','▤']]){
  const control=q(id);shortcuts.append(control);control.replaceChildren();
  const glyph=make('span',control,icon);glyph.className='wanderMenuGlyph';glyph.setAttribute('aria-hidden','true');
  make('span',control,label);
  control.addEventListener('click',closeMenu,{capture:true});
 }
 if(outfits){
  const wardrobe=btn(shortcuts);wardrobe.id='wanderWardrobeOpen';wardrobe.className='potionButton';
  wardrobe.setAttribute('aria-haspopup','dialog');wardrobe.setAttribute('aria-controls','wanderWardrobe');
  const glyph=make('span',wardrobe,'◇');glyph.className='wanderMenuGlyph';glyph.setAttribute('aria-hidden','true');
  make('span',wardrobe,'换装');
  wardrobe.onclick=()=>outfits.open(()=>{closeMenu();prepare();});
 }
 const wallet=q('streetWallet');shortcuts.append(wallet);wallet.classList.add('wanderMenuWallet');
 wallet.addEventListener('click',closeMenu,{capture:true});
 const company=make('details',panel);company.className='wanderMenuCompanion';make('summary',company,'同伴与操控');
 const companyInside=make('div',company);companyInside.className='wanderMenuControls';
 const actions=q('routes').querySelector('[data-role="player"]').parentElement;
 make('small',companyInside,'操控谁');
 companyInside.append(actions,q('follow'),q('gameRole'),q('apiPotion'));
 const api=q('apiPotion');api.replaceChildren();make('span',api,'角色连接');
 if(api.disabled)api.hidden=true;
 api.addEventListener('click',closeMenu,{capture:true});
 const playSettings=btn(nav,'⚙︎');playSettings.id='wanderSettingsOpen';playSettings.setAttribute('aria-label','游戏设置');playSettings.setAttribute('aria-haspopup','dialog');
 const shell=make('dialog',doc.body);shell.id='wanderSettings';shell.setAttribute('aria-labelledby','wanderSettingsTitle');
 const settingHead=make('header',shell);
 const h=make('h2',settingHead,'游戏设置');h.id='wanderSettingsTitle';
 const done=btn(settingHead,'返回');done.onclick=()=>shell.close();
 shell.addEventListener('close',()=>{if(!q('chrome').classList.contains('clean'))playSettings.focus({preventScroll:true});});
 const rows=make('div',shell);rows.className='wanderSettingRows';
 const addGroup=(name,tip)=>{
  const group=make('section',rows);make('h3',group,name);if(tip)make('p',group,tip);
  const buttons=make('div',group);buttons.className='wanderSettingActions';return buttons;
 };
 const visual=addGroup('画面','自动模式按手机性能提速，省电模式最高 30 帧。');
 const fps=btn(visual);fps.id='wanderFpsSetting';visual.append(q('lightProfile'),q('streetWeather'));
 const sound=addGroup('声音','对白仍显示字幕；开启时也只会在你点「听这句」后播放。');
 const speech=btn(sound);speech.id='wanderVoiceSetting';
 const controls=addGroup('操作','左手摇杆移动，右手拖动转镜头，双指可缩放。');
 controls.append(q('zoomIn'),q('zoomOut'));
 const hide=btn(controls,'隐藏界面');hide.onclick=()=>{shell.close();clean();};
 const feedback=make('p',shell);feedback.setAttribute('role','status');feedback.hidden=true;
 function paint(){
  fps.textContent=prefs.frames==='battery'?'帧率：省电 30':'帧率：自动';
  fps.setAttribute('aria-pressed',String(prefs.frames==='battery'));
  speech.textContent=prefs.voice?'场景对白朗读：开':'场景对白朗读：关';
  speech.setAttribute('aria-pressed',String(prefs.voice));
 }
 function save(change){
  const next={...prefs,...change};
  try{storage.setItem(WANDER_PREFS,JSON.stringify(next));}
  catch{feedback.textContent='设置没存住，保持原来的选项。';feedback.hidden=false;return;}
  prefs=next;feedback.hidden=true;
  runtime.setFramePreference(next.frames);voice.setEnabled(next.voice);paint();
 }
 fps.onclick=()=>save({frames:prefs.frames==='auto'?'battery':'auto'});
 speech.onclick=()=>save({voice:!prefs.voice});
 function open(){
  if(shell.open||doc.querySelector('dialog[open]:not(.sceneConversation)'))return;
  closeMenu();prepare();feedback.hidden=true;shell.showModal();shell.scrollTop=0;
 }
 playSettings.onclick=open;
 doc.addEventListener('pointerdown',event=>{if(!panel.hidden&&!nav.contains(event.target))closeMenu();},{passive:true});
 const css=make('style',doc.head);
 css.textContent=`
 #chromeContent .quick{top:var(--top);right:var(--right);display:grid;grid-template-columns:46px 38px;gap:5px;align-items:center;z-index:3}
 #chromeContent .quick #hideHud{width:46px;height:46px}
 #chromeContent .quick #hideHud img{width:39px;height:43px}
 #wanderSettingsOpen{width:38px;min-height:39px;padding:0;background:#272539e8;border-color:#efdbce72;color:#fff3e3;font-size:21px}
 #chrome.wander-menu-open :is(.primary,.bottomTools,.stick,.speechDock,#miniMap){visibility:hidden}
 #chrome.wander-menu-ready #journal{display:none!important}
 #potionMenu{position:absolute;right:0;top:50px;display:block;overflow:auto;overscroll-behavior:contain;width:clamp(205px,40vw,290px);
  max-height:calc(100dvh - 78px);padding:11px;border:1px solid #e1c3d77d;border-radius:13px;background:#1e1b2bec;color:#fff3e7;pointer-events:auto;box-shadow:0 5px 22px #0e09184d}
 .wanderMenuHead{display:flex;justify-content:space-between;align-items:center;margin-bottom:8px}
 .wanderMenuHead strong{font-size:17px;display:block;letter-spacing:.05em}
 .wanderMenuHead small,.wanderMenuControls small{display:block;color:#e3c5d7;font-size:11px}
 .wanderMenuHead .wanderMenuClose{min-height:32px;width:32px;padding:0;background:transparent;font-size:21px}
 #potionMenu .wanderMenuGrid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:6px}
 #potionMenu .potionButton,#potionMenu .wanderMenuWallet,#potionMenu .wanderMenuControls button{
  flex-direction:row;justify-content:flex-start;min-width:0;width:100%;min-height:42px;white-space:normal;text-align:left;
  padding:4px 8px;border:1px solid #ecd9df42;border-radius:8px;background:#322c40;color:#fff2e8;filter:none}
 #potionMenu .potionButton span{background:none;padding:0}
 #potionMenu .potionButton .wanderMenuGlyph{font-size:17px;margin-right:4px;color:#f2cbad}
 #potionMenu .wanderMenuWallet{font-size:12px}
 .wanderMenuCompanion{margin-top:7px;border-top:1px solid #e0bac74a}
 .wanderMenuCompanion summary{min-height:40px;padding:10px 4px;cursor:pointer}
 #potionMenu .wanderMenuControls{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:5px}
 .wanderMenuControls small,.wanderMenuControls .routeOptions,.wanderMenuControls #gameRole{grid-column:1/-1}
 .wanderMenuControls .routeOptions{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));margin:0}
 #potionMenu .wanderMenuControls button[aria-pressed=true]{background:#efd4b5;color:#322539}
 #potionMenu #gameRole{position:static;max-width:none;width:100%}
 #wanderSettings{inset:var(--top) var(--right) var(--bottom) auto;width:clamp(245px,50vw,380px);max-height:92dvh;margin:0;overflow:auto;
  padding:12px;border:1px solid #dcc3d498;border-radius:13px;background:#231f30f5;color:#fff3e7}
 #wanderSettings::backdrop{background:#120b1e3d}
 #wanderSettings header{position:sticky;top:0;z-index:1;padding:3px 0 7px;background:#231f30;display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:8px}
 #wanderSettings h2,#wanderSettings h3{margin:0 0 3px;font-size:16px}
 #wanderSettings h2{font-size:20px}
 #wanderSettings section{margin:8px 0;padding:7px 9px;border-radius:7px;background:#ffffff0a}
 #wanderSettings p{font-size:12px;color:#e0cddd}
 #wanderSettings button{min-height:37px;white-space:normal;background:#3b334a;color:#fff2e8;border-color:#e3bdd061}
 #wanderSettings .wanderSettingActions{display:flex;flex-wrap:wrap;gap:5px}
 @media(orientation:portrait){#wanderSettings{width:min(91vw,380px)}#potionMenu{width:min(66vw,290px)}}
 `;
 q('chrome').classList.add('wander-menu-ready');
 runtime.setFramePreference(prefs.frames);voice.setEnabled(prefs.voice);paint();
 return {open,close:closeMenu};
}
