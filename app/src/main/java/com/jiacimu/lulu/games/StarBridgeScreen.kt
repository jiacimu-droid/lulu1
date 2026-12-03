package com.jiacimu.lulu.games

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class StarCell(val x: Int, val y: Int)
internal data class StarRun(
    val id: String = UUID.randomUUID().toString(),
    val player: StarCell = StarCell(2,8),
    val partner: StarCell = StarCell(3,8),
    val dials: List<Int> = listOf(0,0,0),
    val opened: Int = 0,
    val fragments: Set<Int> = emptySet(),
    val turn: Int = 0,
    val complete: Boolean = false,
) {
    fun json() = JSONObject().put("id",id).put("px",player.x).put("py",player.y)
        .put("ax",partner.x).put("ay",partner.y).put("dials",JSONArray(dials))
        .put("opened",opened).put("fragments",JSONArray(fragments.toList()))
        .put("turn",turn).put("complete",complete)
    companion object {
        fun restore(raw: String?): StarRun = runCatching {
            val j=JSONObject(requireNotNull(raw))
            val s=StarRun(j.getString("id"),StarCell(j.getInt("px"),j.getInt("py")),
                StarCell(j.getInt("ax"),j.getInt("ay")),
                List(3){j.getJSONArray("dials").getInt(it).coerceIn(0,3)},
                j.getInt("opened").coerceIn(0,3),
                j.getJSONArray("fragments").let { a -> (0 until a.length()).map{a.getInt(it)}.filter{it in 0..2}.toSet() },
                j.getInt("turn").coerceAtLeast(0),j.getBoolean("complete"))
            require(StarBridgeRules.walkable(s,s.player) && StarBridgeRules.walkable(s,s.partner))
            s
        }.getOrElse { StarRun() }
    }
}
internal object StarBridgeRules {
    val chapters=listOf("失落的花庭","回声之塔","月光回廊","归星之门")
    val runes=listOf("月","星","日","风")
    val answers=listOf(1,3,2)
    fun plate(i:Int)=StarCell(i*15+5,5)
    fun otherPlate(i:Int)=StarCell(i*15+8,11)
    fun dial(i:Int)=StarCell(i*15+9,8)
    fun fragment(i:Int)=StarCell((i+1)*15+2,8)
    val exit=StarCell(50,8)
    fun distance(a:StarCell,b:StarCell)=abs(a.x-b.x)+abs(a.y-b.y)
    fun walkable(s:StarRun,p:StarCell):Boolean {
        if(p.x !in 0..53 || p.y !in 0..16)return false
        val local=p.x%15
        if(local in 12..14)return p.x/15<s.opened && p.y==8
        return p.y in 2..14 && !(local in listOf(0,11) && p.y in listOf(2,14))
    }
    fun path(s:StarRun,from:StarCell,to:StarCell):List<StarCell>? {
        if(!walkable(s,to)||!walkable(s,from))return null
        if(from==to)return emptyList()
        val q=ArrayDeque<StarCell>(); val seen=mutableMapOf<StarCell,StarCell?>()
        q.add(from);seen[from]=null
        while(q.isNotEmpty()){
            val p=q.removeFirst()
            for(n in listOf(StarCell(p.x+1,p.y),StarCell(p.x-1,p.y),StarCell(p.x,p.y+1),StarCell(p.x,p.y-1))){
                if(n in seen || !walkable(s,n))continue
                seen[n]=p
                if(n==to){
                    val out=mutableListOf<StarCell>();var v:StarCell?=n
                    while(v!=null && v!=from){out.add(v);v=seen[v]}
                    return out.asReversed()
                }
                q.add(n)
            }
        }
        return null
    }
    fun settle(s:StarRun):StarRun {
        val i=s.opened
        val open=i<3 && s.dials[i]==answers[i] &&
            ((s.player==plate(i)&&s.partner==otherPlate(i)) ||
                (s.partner==plate(i)&&s.player==otherPlate(i)))
        val gate=if(open)i+1 else i
        val fragments=s.fragments+(0 until gate).filter{s.player==fragment(it)||s.partner==fragment(it)}
        return s.copy(opened=gate,fragments=fragments,
            complete=s.complete || (gate==3 && fragments.size==3 && s.player==exit && distance(s.partner,exit)<=2))
    }
    fun step(s:StarRun,to:StarCell,partner:Boolean):StarRun {
        if(s.complete || !walkable(s,to) || distance(if(partner)s.partner else s.player,to)!=1)return s
        return settle(if(partner)s.copy(partner=to,turn=s.turn+1) else s.copy(player=to,turn=s.turn+1))
    }
    fun rotate(s:StarRun):StarRun {
        val i=s.opened
        if(i>=3 || distance(s.player,dial(i))>1)return s
        return settle(s.copy(dials=s.dials.mapIndexed{k,v->if(k==i)(v+1)%4 else v},turn=s.turn+1))
    }
    fun options(s:StarRun):Map<String,StarCell?> {
        val i=s.opened
        val candidates=linkedMapOf<String,StarCell?>("wait" to null,"join" to s.player)
        if(i<3){candidates["hold_a"]=plate(i);candidates["hold_b"]=otherPlate(i)}
        for(k in 0 until i)if(k !in s.fragments)candidates["fragment_$k"]=fragment(k)
        if(i==3)candidates["exit"]=exit
        return candidates.filterValues{it==null || path(s,s.partner,it)!=null}
    }
    fun clue(s:StarRun):String = when(s.opened){
        0->"碑文：当星辰照亮花朵，两道足印须同时停留。"
        1->"碑文：回声随风远行，两位旅人守住各自的印记。"
        2->"碑文：日光唤醒长桥，让彼此的脚步重新相遇。"
        else->"三枚星光碎片归位后，两位旅人一起抵达归星之门。"
    }
}
private val starSky=Color(0xFF9C9CBF)
private fun screenPoint(p:StarCell,center:StarCell,w:Float,h:Float,t:Float)=Offset(
    w*.5f+(p.x-center.x-p.y+center.y)*t,
    h*.48f+(p.x-center.x+p.y-center.y)*t*.5f)
private fun tilePath(a:Offset,t:Float,down:Float=0f)=Path().apply{
    moveTo(a.x,a.y-t*.5f+down);lineTo(a.x+t,a.y+down)
    lineTo(a.x,a.y+t*.5f+down);lineTo(a.x-t,a.y+down);close()
}
private fun DrawScope.tile(a:Offset,t:Float,c:Color){
    val depth=t*.32f
    drawPath(tilePath(a,t,depth),Color(0xFF9291AC))
    drawPath(Path().apply{moveTo(a.x-t,a.y);lineTo(a.x,a.y+t*.5f);lineTo(a.x,a.y+t*.5f+depth);lineTo(a.x-t,a.y+depth);close()},Color(0xFFC1AFC4))
    drawPath(Path().apply{moveTo(a.x+t,a.y);lineTo(a.x,a.y+t*.5f);lineTo(a.x,a.y+t*.5f+depth);lineTo(a.x+t,a.y+depth);close()},Color(0xFFA29DBB))
    drawPath(tilePath(a,t),c)
}
private fun DrawScope.sprite(atlas:ImageBitmap?,index:Int,a:Offset,t:Float,scale:Float=1.5f){
    if(atlas==null)return
    val cw=atlas.width/4;val ch=atlas.height/4
    val w=(t*scale).roundToInt().coerceAtLeast(1);val h=(w*ch.toFloat()/cw).roundToInt()
    drawImage(atlas,srcOffset=IntOffset(index%4*cw,index/4*ch),srcSize=IntSize(cw,ch),
        dstOffset=IntOffset((a.x-w/2f).roundToInt(),(a.y-h+t*.25f).roundToInt()),dstSize=IntSize(w,h))
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun StarBridgeScreen(characterId:String,onExit:()->Unit){
    val context=LocalContext.current
    val prefs=remember(characterId){context.getSharedPreferences("star_bridge_v1",0)}
    var state by remember(characterId){mutableStateOf(StarRun.restore(prefs.getString("run:"+characterId,null)))}
    var playerGoal by remember { mutableStateOf<StarCell?>(null) }
    var partnerGoal by remember { mutableStateOf<StarCell?>(null) }
    var speech by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var showTalk by remember { mutableStateOf(false) }
    var intro by remember { mutableStateOf(true) }
    var confirmRestart by remember { mutableStateOf(false) }
    val name=MigratedDomainStores.characters.get(characterId).displayName
    val scope=rememberCoroutineScope()
    val speaker=rememberIslandCompanionVoice { error=it }
    var voice by remember { mutableStateOf(prefs.getBoolean("voice",true)) }
    LaunchedEffect(voice){speaker.setEnabled(voice);prefs.edit().putBoolean("voice",voice).apply()}
    val atlasFile=remember{File(context.filesDir,"star-bridge-atlas.png")}
    var atlas by remember{mutableStateOf(runCatching{
        (if(atlasFile.exists())BitmapFactory.decodeFile(atlasFile.path)
         else context.assets.open("starbridge/atlas.png").use{BitmapFactory.decodeStream(it)})?.asImageBitmap()
    }.getOrNull())}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){uri->
        if(uri!=null)runCatching{
            val bitmap=context.contentResolver.openInputStream(uri)?.use{BitmapFactory.decodeStream(it)}
                ?:error("图片读取失败")
            require(bitmap.width in 16..4096 && bitmap.height in 16..4096)
            atlasFile.outputStream().use{check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))}
            atlas=bitmap.asImageBitmap()
        }.onFailure{error="素材导入失败："+it.message}
    }
    fun save(next:StarRun){
        if(next==state)return
        state=next
        prefs.edit().putString("run:"+characterId,next.json().toString()).apply()
    }
    fun ask(heard:String=""){
        if(busy||characterId.isBlank()||state.complete)return
        val snapshot=state
        val options=StarBridgeRules.options(snapshot)
        val facts=JSONObject().put("game","星桥旅伴").put("state",snapshot.json())
            .put("clue",StarBridgeRules.clue(snapshot)).put("playerSpeech",heard)
            .put("options",JSONArray(options.map{(k,v)->JSONObject().put("id",k).put("target",v?.let{JSONArray(listOf(it.x,it.y))}?:JSONObject.NULL)}))
            .put("meaning","wait=停留原地；join=走向玩家当前坐标；hold_a/hold_b=前往不同压力板并停留；fragment_N=前往星光碎片；exit=归星之门")
            .put("recentTeamTalk",JSONArray(GameTeamConversationTimeline.recentLines(characterId,"star_bridge",snapshot.id)))
        busy=true;error=""
        if(heard.isNotBlank())GameTeamConversationTimeline.recordOwner(context,"star_bridge",snapshot.id,listOf(characterId),heard,false)
        scope.launch{
            try{
                val reply=LuluAiServices.gateway.generate(characterId=characterId,facts=facts.toString(),
                    instruction="""你正在和玩家一起探索童话世界《星桥旅伴》。按碑文、两人位置和真实机关进度，自主选择 options 中一个 actionId。两人要同时站在两块不同压力板且星盘符文正确，桥才会开启；不要声称尚未发生的事已完成。可以自由说话或沉默，保留自己的性格。只返回 JSON：{"actionId":"合法id","speech":"自然发言或空字符串"}。""",
                    source="游戏 · 星桥旅伴",capturePrivateMoment=true,title="星桥旅伴自主同行",
                    usage=ModelUsage.Game,contextMode=CompanionContextMode.Full,maxTokens=320).getOrThrow()
                val choice=IslandActorPlay.parse(reply.text)?:error("伙伴没有返回有效动作")
                if(state.id!=snapshot.id)return@launch
                require(choice.actionId in options){"伙伴选择了无效动作"}
                if(state.opened!=snapshot.opened && choice.actionId.startsWith("hold_"))error("桥已开启，伙伴可重新决定下一步")
                val target=options[choice.actionId]
                if(target!=null && StarBridgeRules.path(state,state.partner,target)==null)error("机关状态改变，伙伴需要重新选择路线")
                partnerGoal=target
                if(choice.speech.isNotBlank()){
                    speech=choice.speech
                    GameTeamConversationTimeline.recordCompanion(context,"star_bridge",snapshot.id,listOf(characterId),characterId,choice.speech)
                    speaker.enqueue(characterId,choice.speech)
                }
                GameTeamConversationTimeline.recordEngineAcceptedAction(context,"star_bridge",snapshot.id,characterId,state.turn,choice.actionId,
                    if(target==null)"停留在当前位置" else "已选择前往("+target.x+","+target.y+")，尚未到达")
                com.jiacimu.lulu.data.CharacterObservedMoment.recordScene(characterId,reply,"星桥旅伴",snapshot.id,
                    turnKey=snapshot.turn.toString()+":"+heard.hashCode(),observation=facts.toString().take(1200),outward=choice.speech)
            }catch(c:CancellationException){throw c}
            catch(e:Exception){error=e.message?:"伙伴暂时无法回应"}
            finally{busy=false}
        }
    }
    LaunchedEffect(state.id,intro){if(!intro&&!state.complete&&state.turn==0)ask()}
    LaunchedEffect(playerGoal,state.id){
        val goal=playerGoal?:return@LaunchedEffect
        while(state.player!=goal&&!state.complete){
            val step=StarBridgeRules.path(state,state.player,goal)?.firstOrNull()?:break
            save(StarBridgeRules.step(state,step,false));delay(105)
        }
        playerGoal=null
    }
    LaunchedEffect(partnerGoal,state.id){
        val goal=partnerGoal?:return@LaunchedEffect
        while(state.partner!=goal&&!state.complete){
            val step=StarBridgeRules.path(state,state.partner,goal)?.firstOrNull()?:break
            save(StarBridgeRules.step(state,step,true));delay(115)
        }
        if(state.partner==goal){
            GameTeamConversationTimeline.recordEngineAcceptedAction(context,"star_bridge",state.id,characterId,state.turn,"arrive","实际到达("+goal.x+","+goal.y+")")
        }
        partnerGoal=null
    }
    LaunchedEffect(state.opened){
        if(state.opened>0 && !state.complete){
            speech=""
            while(busy)delay(150)
            if(!state.complete)ask()
        }
    }
    LaunchedEffect(state.id,state.complete){
        if(state.complete)GameTeamConversationTimeline.recordEngineAcceptedAction(context,"star_bridge",state.id,characterId,state.turn,"finish","三座星桥开启，三枚碎片已收集，两位旅人真实抵达归星之门")
    }
    Box(Modifier.fillMaxSize().background(starSky)){
        Canvas(Modifier.fillMaxSize().pointerInput(state.id){
            detectTapGestures{p->
                val t=(size.height/10f).coerceIn(22f,66f)
                val a=(p.x-size.width*.5f)/t
                val b=(p.y-size.height*.48f)/(t*.5f)
                val goal=StarCell(state.player.x+((a+b)/2).roundToInt(),state.player.y+((b-a)/2).roundToInt())
                if(StarBridgeRules.path(state,state.player,goal)!=null)playerGoal=goal
            }
        }){
            drawRect(Brush.verticalGradient(listOf(Color(0xFF8288B6),Color(0xFFD8BCD2),Color(0xFFF4D3BD))))
            drawCircle(Color(0xFFFFE9D1).copy(alpha=.8f),size.height*.18f,Offset(size.width*.84f,size.height*.22f))
            for(k in 0..30)drawCircle(Color.White.copy(alpha=.7f),if(k%5==0)2f else 1f,Offset((k*137f)%size.width,(k*67f)%size.height*.8f))
            val t=(size.height/10f).coerceIn(22f,66f)
            val p=state.player
            for(sum in 0..69)for(x in 0..53){
                val y=sum-x
                val cell=StarCell(x,y)
                if(!StarBridgeRules.walkable(state,cell))continue
                val a=screenPoint(cell,p,size.width,size.height,t)
                if(a.x < -t*3 || a.x>size.width+t*3 || a.y< -t*4 || a.y>size.height+t*3)continue
                val chapter=(x/15).coerceIn(0,3)
                val color=listOf(Color(0xFFF8E4CE),Color(0xFFE4DDEB),Color(0xFFD9E8E0),Color(0xFFFFE9C6))[chapter]
                tile(a,t,if((x+y)%2==0)color else color.copy(red=color.red*.98f,green=color.green*.98f))
                if(x%15==1 && y==3)sprite(atlas,9,a,t,2.6f)
                if(x%15==10 && y==4)sprite(atlas,13,a,t,2.1f)
                if(x%15==2 && y==12)sprite(atlas,4,a,t,1.5f)
                if(x%15==10 && y==12)sprite(atlas,11,a,t,2.4f)
                if(x%15==11 && y==8 && chapter<3)sprite(atlas,3,a,t,2.6f)
                if(x%15==13 && y==8 && chapter<3)sprite(atlas,7,a,t,2.1f)
                if(chapter<3 && (cell==StarBridgeRules.plate(chapter)||cell==StarBridgeRules.otherPlate(chapter))){
                    drawPath(tilePath(a,t*.76f),if(cell==state.player||cell==state.partner)Color(0xFFFFD887)else Color(0xFFB9A6DA))
                    sprite(atlas,6,a,t,1.8f)
                }
                if(chapter<3 && cell==StarBridgeRules.dial(chapter)){
                    drawCircle(Color(0xFFD8B77E),t*.46f,a)
                    sprite(atlas,5,a,t,2.5f)
                }
                if((0..2).any{it !in state.fragments && it<state.opened && cell==StarBridgeRules.fragment(it)}){
                    drawCircle(Color(0xFFFFDA81),t*.29f,a)
                    sprite(atlas,12,a,t,1.6f)
                }
                if(cell==StarBridgeRules.exit)sprite(atlas,15,a,t,2.8f)
                if(cell==state.partner||cell==state.player){
                    val both=state.partner==state.player
                    fun actor(index:Int,shift:Float,c:Color){
                        val pos=a+Offset(shift,0f)
                        if(atlas!=null)sprite(atlas,index,pos,t,2.0f)
                        else {
                            drawCircle(c,t*.32f,pos-Offset(0f,t*.42f))
                            drawPath(Path().apply{moveTo(pos.x,pos.y-t*.5f);lineTo(pos.x-t*.35f,pos.y+t*.3f);lineTo(pos.x+t*.35f,pos.y+t*.3f);close()},c)
                        }
                    }
                    if(cell==state.partner)actor(1,if(both)t*.3f else 0f,Color(0xFF645F88))
                    if(cell==state.player)actor(0,if(both)-t*.3f else 0f,Color(0xFFFFF2DE))
                }
            }
        }
        Row(Modifier.align(Alignment.TopStart).padding(8.dp),verticalAlignment=Alignment.CenterVertically){
            FilledTonalButton(onClick=onExit){Text("返回")}
            Spacer(Modifier.width(6.dp))
            Surface(color=Color(0xEFFFF6EB),shape=RoundedCornerShape(16.dp)){
                Column(Modifier.padding(horizontal=12.dp,vertical=6.dp)){
                    Text("星桥旅伴 · "+StarBridgeRules.chapters[state.opened],fontSize=15.sp)
                    Text("星光 "+state.fragments.size+"/3   桥梁 "+state.opened+"/3",fontSize=11.sp)
                }
            }
        }
        Row(Modifier.align(Alignment.TopEnd).padding(8.dp)){
            TextButton(onClick={voice=!voice}){Text(if(voice)"声音开" else "声音关",color=Color.White)}
            TextButton(onClick={picker.launch("image/*")}){Text(if(atlas==null)"导入原画" else "更换原画",color=Color.White)}
            TextButton(onClick={confirmRestart=true},enabled=!busy){Text("新旅程",color=Color.White)}
        }
        if(speech.isNotBlank())Surface(Modifier.align(Alignment.TopCenter).padding(top=68.dp).widthIn(max=390.dp),color=Color(0xF7FFF8EE),shape=RoundedCornerShape(18.dp)){
            Text(name+"： "+speech,Modifier.padding(12.dp),fontSize=13.sp)
        }
        Surface(Modifier.align(Alignment.BottomStart).padding(8.dp).widthIn(max=260.dp),color=Color(0xEFFFF6EB),shape=RoundedCornerShape(16.dp)){
            Column(Modifier.padding(10.dp)){
                Text(StarBridgeRules.clue(state),fontSize=12.sp)
                if(state.opened<3){
                    Text("当前星盘： "+StarBridgeRules.runes[state.dials[state.opened]],fontSize=12.sp)
                    val goal=StarBridgeRules.dial(state.opened)
                    Text("星盘距你 "+StarBridgeRules.distance(state.player,goal)+" 步 · 机关需两人站位",fontSize=10.sp)
                } else Text("归星之门距你 "+StarBridgeRules.distance(state.player,StarBridgeRules.exit)+" 步",fontSize=10.sp)
                if(error.isNotBlank())Text(error,fontSize=11.sp,color=MaterialTheme.colorScheme.error)
            }
        }
        Column(Modifier.align(Alignment.BottomEnd).padding(8.dp),horizontalAlignment=Alignment.End){
            if(state.opened<3)Button(onClick={save(StarBridgeRules.rotate(state))},
                enabled=StarBridgeRules.distance(state.player,StarBridgeRules.dial(state.opened))<=1&&!state.complete){Text("转动星盘")}
            Row{
                FilledTonalButton(onClick={showTalk=true}){Text("对话")}
                Spacer(Modifier.width(6.dp))
                Button(onClick={ask()},enabled=!busy&&!state.complete){Text(if(busy)"伙伴思考中" else "商量机关")}
            }
        }
    }
    if(intro)AlertDialog(onDismissRequest={intro=false},title={Text("星星失去了回家的路")},
        text={Text("星桥断成三段，古老花庭里藏着三枚归途星光。你与旅伴必须解读碑文、调整星盘，同时踏住两道压力印记。点击地面走路，靠近星盘旋转；与伙伴商量，让它自己决定如何协作。")},
        confirmButton={TextButton(onClick={intro=false}){Text("一起出发")}})
    if(showTalk)AlertDialog(onDismissRequest={showTalk=false},title={Text("对 "+name+" 说")},
        text={OutlinedTextField(value=message,onValueChange={message=it},label={Text("你想说的话")},maxLines=3)},
        confirmButton={TextButton(onClick={val heard=message.trim();message="";showTalk=false;ask(heard)},enabled=!busy&&message.isNotBlank()){Text("发送")}},
        dismissButton={TextButton(onClick={showTalk=false}){Text("取消")}})
    if(confirmRestart)AlertDialog(onDismissRequest={confirmRestart=false},title={Text("重新开始旅程？")},
        text={Text("当前双人机关进度将重置。其他角色与其他游戏的记录不受影响。")},
        confirmButton={TextButton(onClick={confirmRestart=false;playerGoal=null;partnerGoal=null;speech="";save(StarRun());intro=true}){Text("重新开始")}},
        dismissButton={TextButton(onClick={confirmRestart=false}){Text("继续探索")}})
    if(state.complete)AlertDialog(onDismissRequest=onExit,title={Text("星桥重新亮起")},
        text={Text("三枚星光已经找回，两位旅人一起抵达了归星之门。旅程结束，但你们共同走过的路不会消失。")},
        confirmButton={TextButton(onClick=onExit){Text("保存并返回游戏馆")}})
}
