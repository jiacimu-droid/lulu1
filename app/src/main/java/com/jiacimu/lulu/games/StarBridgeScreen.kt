package com.jiacimu.lulu.games

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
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
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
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
    val bellProgress: Int = 0,
    val relayProgress: Int = 0,
    val memories: Set<Int> = emptySet(),
    val notice: String = "",
    val discovered:Set<Int> = emptySet(),
    val following:Boolean = true,
) {
    fun json() = JSONObject().put("id",id).put("px",player.x).put("py",player.y)
        .put("ax",partner.x).put("ay",partner.y).put("dials",JSONArray(dials))
        .put("opened",opened).put("fragments",JSONArray(fragments.toList()))
        .put("turn",turn).put("complete",complete)
        .put("bellProgress",bellProgress).put("relayProgress",relayProgress)
        .put("memories",JSONArray(memories.sorted())).put("notice",notice).put("discovered",JSONArray(discovered.sorted())).put("following",following)
    companion object {
        fun restore(raw: String?): StarRun = runCatching {
            val j=JSONObject(requireNotNull(raw))
            val s=StarRun(j.getString("id"),StarCell(j.getInt("px"),j.getInt("py")),
                StarCell(j.getInt("ax"),j.getInt("ay")),
                List(3){j.getJSONArray("dials").getInt(it).coerceIn(0,3)},
                j.getInt("opened").coerceIn(0,3),
                j.getJSONArray("fragments").let { a -> (0 until a.length()).map{a.getInt(it)}.filter{it in 0..2}.toSet() },
                j.getInt("turn").coerceAtLeast(0),j.getBoolean("complete"),
                j.optInt("bellProgress").coerceIn(0,3),j.optInt("relayProgress").coerceIn(0,2),
                j.optJSONArray("memories")?.let { a -> (0 until a.length()).map{a.optInt(it,-1)}.filter{it in 0..3}.toSet() }.orEmpty(),
                j.optString("notice"),j.optJSONArray("discovered")?.let{a->(0 until a.length()).map{a.optInt(it,-1)}.filter{it in 0..7}.toSet()}.orEmpty(),j.optBoolean("following",true))
            // Old saves predate the new pools. Move only an affected position to the
            // nearest valid tile in its original unlocked region; retain all progress.
            fun restorePosition(p:StarCell):StarCell {
                if(StarBridgeRules.walkable(s,p))return p
                require(!j.has("bellProgress") && p.x in 0..53 && p.y in 2..14 &&
                    p.x/15<=s.opened && p.x%15<12)
                return (0..11).flatMap{x->(2..14).map{y->StarCell(p.x/15*15+x,y)}}
                    .filter{StarBridgeRules.walkable(s,it)}
                    .minByOrNull{StarBridgeRules.distance(p,it)} ?: error("无可恢复位置")
            }
            s.copy(player=restorePosition(s.player),partner=restorePosition(s.partner))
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
    // Each region uses different cooperation rather than three copies of one lock.
    val bellNames=listOf("低音铃","中音铃","高音铃")
    val bellOrder=listOf(0,2,1)
    val bells=listOf(StarCell(18,6),StarCell(24,4),StarCell(24,12))
    val echoAnchor=StarCell(20,10)
    val mirror=StarCell(33,5)
    val relays=listOf(StarCell(35,12),StarCell(40,5))
    val memoryCells=listOf(StarCell(3,4),StarCell(17,13),StarCell(31,13),StarCell(51,12))
    val memoryTitles=listOf("花庭的信","听风的人","借来的光","没有寄出的明信片")
    val memoryStories=listOf(
        "第一位园丁把花种留在云端。他相信，总有一天会有人陪另一位旅人走过这座桥。",
        "塔里的守铃人忘记了归途，却记得另一人的脚步声。风将两种声音一同保存下来。",
        "月光原本不会停留。两位旅人用镜面互相借光，才让它照亮了前路。",
        "明信片背后没有地址，只写着：愿每一个走到这里的人，都可以选择自己的下一段旅程。")
    val chapterStories=listOf(
        "花庭的石碑还记得星光。这里需要两个人分别守住一枚印记。",
        "桥的另一侧传来三个不同音高的铃声。有人需要留在回声台，另一人才能让铃声传远。",
        "月光回廊的光束散落在两座灯塔中。一个人守镜，另一个人沿光路接续它。",
        "归星之门已经出现。带齐星光，再一起抵达门前。")
    const val minY=-12
    const val maxY=28
    val overlooks=(0..3).flatMap{listOf(StarCell(it*15+5,-9),StarCell(it*15+5,25))}
    val overlookNames=listOf("晨光花台","云端庭院","风铃旧径","回音观景台","月影花园","星光水岸","归途亭","晚星平台")
    fun locationName(p:StarCell):String {
        val i=(p.x/15).coerceIn(0,3)
        return when{p.y<=-5->overlookNames[i*2];p.y>=21->overlookNames[i*2+1];else->chapters[i]}
    }
    fun nearby(s:StarRun,p:StarCell,radius:Int=15)=buildList {
        for(y in maxOf(minY,p.y-radius)..minOf(maxY,p.y+radius))
            for(x in maxOf(0,p.x-radius)..minOf(53,p.x+radius)){
                val cell=StarCell(x,y)
                if(walkable(s,cell))add(cell)
            }
    }
    fun directionalStep(s:StarRun,sx:Int,sy:Int,quarter:Int):StarCell? {
        val (dx,dy)=cameraDelta((sx+sy).coerceIn(-1,1),(sy-sx).coerceIn(-1,1),(4-quarter) and 3)
        if(dx==0&&dy==0)return null
        val p=s.player
        val to=StarCell(p.x+dx,p.y+dy)
        if(canStep(s,p,to))return to
        if(dx!=0&&dy!=0)return listOf(StarCell(p.x+dx,p.y),StarCell(p.x,p.y+dy)).firstOrNull{canStep(s,p,it)}
        return null
    }
    val exit=StarCell(50,8)
    fun distance(a:StarCell,b:StarCell)=abs(a.x-b.x)+abs(a.y-b.y)
    /** Real traversable terraces: adjacent cells differ by at most one level.
     * Bridge mouths remain at level zero. Existing coordinates/saves stay valid. */
    fun elevation(p:StarCell):Int {
        val local=p.x%15
        if(local !in 1..10 || p.y !in 2..14)return 0
        return when(p.x/15){
            0 -> if(local in 6..9 && p.y in 5..11)1 else 0
            1 -> minOf(local,11-local,p.y-1,15-p.y,2)
            2 -> if(p.y in 2..5 || p.y in 11..14)1 else 0
            3 -> minOf(local,11-local,p.y-1,15-p.y,2)
            else -> 0
        }.coerceAtLeast(0)
    }
    fun neighbors(p:StarCell)=listOf(StarCell(p.x+1,p.y),StarCell(p.x-1,p.y),StarCell(p.x,p.y+1),StarCell(p.x,p.y-1))
    fun canStep(s:StarRun,from:StarCell,to:StarCell):Boolean{
        val dx=abs(from.x-to.x);val dy=abs(from.y-to.y)
        if(!walkable(s,from)||!walkable(s,to)||maxOf(dx,dy)!=1||abs(elevation(from)-elevation(to))>1)return false
        if(dx==1&&dy==1){
            val a=StarCell(to.x,from.y);val b=StarCell(from.x,to.y)
            return canStep(s,from,a)&&canStep(s,from,b)&&canStep(s,a,to)&&canStep(s,b,to)
        }
        return true
    }
    fun walkable(s:StarRun,p:StarCell):Boolean {
        if(p.x !in 0..53 || p.y !in minY..maxY)return false
        val local=p.x%15
        if(local in 12..14)return p.x/15<s.opened && p.y==8
        if(p.y !in 2..14){
            if(p.y in -4..1 || p.y in 15..20)return local in 4..6
            return local in 1..8 && !(local in listOf(1,8) && p.y in listOf(minY,-5,21,maxY)) &&
                !(local in 2..3 && p.y in listOf(-8,-7,23,24))
        }
        if(local in listOf(0,11) && p.y in listOf(2,14))return false
        // Small pools and gaps create distinct silhouettes but preserve connected routes.
        return when(p.x/15){
            0 -> !(local in 6..7 && p.y in 3..4)
            1 -> !(local in 5..7 && p.y in 6..7)
            2 -> !(local in 6..7 && p.y in 9..10)
            else -> !(local in 3..4 && p.y in 3..5)
        }
    }
    fun path(s:StarRun,from:StarCell,to:StarCell):List<StarCell>? {
        if(!walkable(s,to)||!walkable(s,from))return null
        if(from==to)return emptyList()
        val q=ArrayDeque<StarCell>(); val seen=mutableMapOf<StarCell,StarCell?>()
        q.add(from);seen[from]=null
        while(q.isNotEmpty()){
            val p=q.removeFirst()
            for(n in listOf(StarCell(p.x+1,p.y),StarCell(p.x-1,p.y),StarCell(p.x,p.y+1),StarCell(p.x,p.y-1))){
                if(n in seen || !canStep(s,p,n))continue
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

        val open=when(i){
            0 -> s.dials[0]==answers[0] &&
                ((s.player==plate(0)&&s.partner==otherPlate(0)) ||
                    (s.partner==plate(0)&&s.player==otherPlate(0)))
            1 -> s.bellProgress==bellOrder.size && s.partner==echoAnchor
            2 -> s.relayProgress==relays.size && s.partner==mirror &&
                distance(s.player,dial(2))<=1 && s.dials[2]==answers[2]
            else -> false
        }
        val gate=if(open)i+1 else i
        val fragments=s.fragments+(0 until gate).filter{s.player==fragment(it)||s.partner==fragment(it)}
        val memories=s.memories+memoryCells.indices.filter{s.player==memoryCells[it]||s.partner==memoryCells[it]}
        val found=s.discovered+overlooks.indices.filter{s.player==overlooks[it]||s.partner==overlooks[it]}
        val fresh=(found-s.discovered).firstOrNull()
        return s.copy(opened=gate,fragments=fragments,memories=memories,discovered=found,
            notice=if(open)chapterStories[gate] else if(fresh!=null)"发现："+overlookNames[fresh] else s.notice,
            complete=s.complete || (gate==3 && fragments.size==3 && s.player==exit && distance(s.partner,exit)<=2))
    }
    fun step(s:StarRun,to:StarCell,partner:Boolean):StarRun {
        if(s.complete || !canStep(s,if(partner)s.partner else s.player,to))return s
        return settle(if(partner)s.copy(partner=to,turn=s.turn+1) else s.copy(player=to,turn=s.turn+1))
    }
    fun rotate(s:StarRun):StarRun {
        val i=s.opened
        if(s.complete || i !in listOf(0,2) || distance(s.player,dial(i))>1)return s
        return settle(s.copy(dials=s.dials.mapIndexed{k,v->if(k==i)(v+1)%4 else v},turn=s.turn+1))
    }
    fun landmarks(s:StarRun):List<Pair<String,StarCell>> = buildList {
        when(s.opened){
            0->{add("星盘" to dial(0));add("花庭印记 A" to plate(0));add("花庭印记 B" to otherPlate(0))}
            1->{add("回声台" to echoAnchor);bells.forEachIndexed{i,p->add(bellNames[i] to p)}}
            2->{add("月镜" to mirror);add("南灯" to relays[0]);add("北灯" to relays[1]);add("太阳星盘" to dial(2))}
            3->add("归星之门" to exit)
        }
        for(i in 0 until s.opened)if(i !in s.fragments)add("遗失星光 "+(i+1) to fragment(i))
    }
    fun nearBell(s:StarRun):Int? = bells.indices.firstOrNull{distance(s.player,bells[it])<=1}
    fun ring(s:StarRun,bell:Int):StarRun {
        if(s.complete || s.opened!=1 || bell !in bells.indices || distance(s.player,bells[bell])>1)return s
        if(s.partner!=echoAnchor)return s.copy(notice="铃声散入云海，回声台还需要伙伴守住。")
        if(s.bellProgress>=bellOrder.size)return settle(s)
        val matched=bell==bellOrder[s.bellProgress]
        val next=if(matched)s.bellProgress+1 else if(bell==bellOrder.first())1 else 0
        return settle(s.copy(bellProgress=next,turn=s.turn+1,
            notice=if(matched)"${bellNames[bell]}的回声亮起 · $next/3" else "铃声次序不对，回声重新排列。"))
    }
    fun nearRelay(s:StarRun):Int? = relays.indices.firstOrNull{distance(s.player,relays[it])<=1}
    fun light(s:StarRun,relay:Int):StarRun {
        if(s.complete || s.opened!=2 || relay !in relays.indices || distance(s.player,relays[relay])>1)return s
        if(s.partner!=mirror)return s.copy(notice="光线没有源头，需要伙伴先守住月镜。")
        if(relay!=s.relayProgress)return s.copy(notice="先接续前一座灯塔的光线。")
        return settle(s.copy(relayProgress=s.relayProgress+1,turn=s.turn+1,
            notice="灯塔已接通 · ${s.relayProgress+1}/2"))
    }
    // One flood fill for all candidate destinations instead of a BFS per option.
    fun reachable(s:StarRun,from:StarCell):Set<StarCell>{
        if(!walkable(s,from))return emptySet()
        val seen=mutableSetOf(from)
        val queue=ArrayDeque<StarCell>();queue.add(from)
        while(queue.isNotEmpty()){
            val p=queue.removeFirst()
            for(n in neighbors(p))if(n !in seen && canStep(s,p,n)){
                seen.add(n);queue.add(n)
            }
        }
        return seen
    }
    fun options(s:StarRun):Map<String,StarCell?> {
        val i=s.opened
        val candidates=linkedMapOf<String,StarCell?>("wait" to null,"join" to s.player)
        when(i){
            0->{candidates["hold_a"]=plate(0);candidates["hold_b"]=otherPlate(0)}
            1->candidates["echo_anchor"]=echoAnchor
            2->candidates["mirror_anchor"]=mirror
        }
        for(k in 0..i)if(k !in s.memories)candidates["memory_$k"]=memoryCells[k]
        for(k in 0 until (i+1)*2)if(k !in s.discovered)candidates["overlook_$k"]=overlooks[k]
        for(k in 0 until i)if(k !in s.fragments)candidates["fragment_$k"]=fragment(k)
        if(i==3)candidates["exit"]=exit
        val reachable=reachable(s,s.partner)
        return candidates.filterValues{it==null || it in reachable}
    }
    fun clue(s:StarRun):String = when(s.opened){
        0->"碑文：当星辰照亮花朵，两道足印须同时停留。"

        1->"碑文：风先唤醒低音，再触高音，最后归于中音；回声台不可空置。"
        2->"碑文：月镜守光，先南灯后北灯，最后让星盘迎向太阳。"
        else->"三枚星光碎片归位后，两位旅人一起抵达归星之门。"
    }
}
// Free coordinates drive the actor and camera. Integer cells are retained only
// as invisible navigation and puzzle trigger regions for existing saves/rules.
internal fun starCellAt(p:Offset)=StarCell(p.x.roundToInt(),p.y.roundToInt())
internal fun starWorldDirection(screen:Offset,quarter:Int):Offset {
    val x=screen.x*.5f+screen.y
    val y=screen.y-screen.x*.5f
    return when(quarter and 3){
        1 -> Offset(y,-x)
        2 -> Offset(-x,-y)
        3 -> Offset(-y,x)
        else -> Offset(x,y)
    }
}
internal fun starFreeMove(s:StarRun,p:Offset,delta:Offset):Offset {
    if(s.complete || starCellAt(p)!=s.player)return p
    val length=delta.getDistance()
    val d=if(length>.45f)delta*(.45f/length)else delta
    fun allowed(q:Offset):Boolean {
        val to=starCellAt(q)
        return to==s.player || StarBridgeRules.canStep(s,s.player,to)
    }
    val target=p+d
    if(allowed(target))return target
    // Slide along a wall instead of stopping both axes at a blocked corner.
    val x=p+Offset(d.x,0f);val y=p+Offset(0f,d.y)
    return if(abs(d.x)>=abs(d.y)){
        when{allowed(x)&&x!=p->x;allowed(y)->y;else->p}
    }else{
        when{allowed(y)&&y!=p->y;allowed(x)->x;else->p}
    }
}
internal fun starPrecisePosition(raw:String?,run:StarRun):Offset {
    val center=Offset(run.player.x.toFloat(),run.player.y.toFloat())
    return runCatching{
        val json=JSONObject(requireNotNull(raw))
        if(json.optString("id")!=run.id)return center
        val p=Offset(json.getDouble("preciseX").toFloat(),json.getDouble("preciseY").toFloat())
        if(p.x.isFinite()&&p.y.isFinite()&&starCellAt(p)==run.player)p else center
    }.getOrDefault(center)
}
private fun starRunJson(run:StarRun,p:Offset):String {
    val position=if(p.x.isFinite()&&p.y.isFinite()&&starCellAt(p)==run.player)p
        else Offset(run.player.x.toFloat(),run.player.y.toFloat())
    return run.json().put("preciseX",position.x.toDouble()).put("preciseY",position.y.toDouble()).toString()
}
private val starSky=Color(0xFF9C9CBF)
internal fun cameraDelta(dx:Int,dy:Int,quarter:Int):Pair<Int,Int> = when(quarter and 3){
    1 -> -dy to dx
    2 -> -dx to -dy
    3 -> dy to -dx
    else -> dx to dy
}
internal fun starVisualOffset(dx:Float,dy:Float,dz:Float,t:Float,quarter:Int):Offset {
    val (x,y)=when(quarter and 3){
        1 -> -dy to dx
        2 -> -dx to -dy
        3 -> dy to -dx
        else -> dx to dy
    }
    return Offset((x-y)*t,(x+y)*t*.5f-dz*t*.52f)
}
private fun screenPoint(p:StarCell,center:StarCell,w:Float,h:Float,t:Float,quarter:Int=0):Offset{
    val (dx,dy)=cameraDelta(p.x-center.x,p.y-center.y,quarter)
    return Offset(w*.5f+(dx-dy)*t,h*.48f+(dx+dy)*t*.5f-(StarBridgeRules.elevation(p)-StarBridgeRules.elevation(center))*t*.52f)
}
private fun tilePath(a:Offset,t:Float,down:Float=0f)=Path().apply{
    moveTo(a.x,a.y-t*.5f+down);lineTo(a.x+t,a.y+down)
    lineTo(a.x,a.y+t*.5f+down);lineTo(a.x-t,a.y+down);close()
}
// Navigation cells are not visible tiles. Cache continuous terrain fills
// and exposed cliff faces in world units, then transform them with the camera.
private class StarTerrainLayer {
    val leftWall=Path()
    val rightWall=Path()
    val surfaces=linkedMapOf<Color,Path>()
}
internal fun starCliffDepth(s:StarRun,cell:StarCell,neighbor:StarCell):Float {
    if(!StarBridgeRules.walkable(s,neighbor))return if(cell.x%15 in 12..14) .28f else 1.65f
    return (StarBridgeRules.elevation(cell)-StarBridgeRules.elevation(neighbor)).coerceAtLeast(0)*.52f
}
private fun starTerrain(s:StarRun,camera:Int):List<StarTerrainLayer>{
    val layers=List(3){StarTerrainLayer()}
    val palette=listOf(Color(0xFFF1DCC5),Color(0xFFE0DAEE),Color(0xFFD3DCEB),Color(0xFFF8E5C8))
    val (ex,ey)=cameraDelta(1,0,(4-camera) and 3)
    val (fx,fy)=cameraDelta(0,1,(4-camera) and 3)
    fun wall(path:Path,a:Offset,b:Offset,depth:Float){
        if(depth<=0f)return
        path.moveTo(a.x,a.y);path.lineTo(b.x,b.y)
        path.lineTo(b.x,b.y+depth);path.lineTo(a.x,a.y+depth);path.close()
    }
    for(y in StarBridgeRules.minY..StarBridgeRules.maxY)for(x in 0..53){
        val cell=StarCell(x,y)
        if(!StarBridgeRules.walkable(s,cell))continue
        val z=StarBridgeRules.elevation(cell)
        val layer=layers[z]
        val a=starVisualOffset(x.toFloat(),y.toFloat(),z.toFloat(),1f,camera)
        val local=x%15
        val chapter=(x/15).coerceIn(0,3)
        val garden=chapter==0 && local<12 && (y in 2..4 || y in 12..14 || local in 0..2 || y<=-5 || y>=21)
        val color=if(garden)Color(0xFFCFD5A4) else palette[chapter]
        layer.surfaces.getOrPut(color){Path()}.addPath(tilePath(a,1f))
        val bottom=a+Offset(0f,.5f)
        wall(layer.rightWall,a+Offset(1f,0f),bottom,starCliffDepth(s,cell,StarCell(x+ex,y+ey)))
        wall(layer.leftWall,bottom,a-Offset(1f,0f),starCliffDepth(s,cell,StarCell(x+fx,y+fy)))
    }
    return layers
}
private fun DrawScope.drawStarTerrain(layers:List<StarTerrainLayer>,origin:Offset,t:Float){
    withTransform({
        translate(origin.x,origin.y)
        scale(t,t,pivot=Offset.Zero)
    }){
        for(layer in layers){
            drawPath(layer.leftWall,Color(0xFFC1AFC4))
            drawPath(layer.rightWall,Color(0xFFA29DBB))
            for((color,path) in layer.surfaces)drawPath(path,color)
        }
    }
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
    val savedRun=remember(characterId){prefs.getString("run:"+characterId,null)}
    var state by remember(characterId){mutableStateOf(StarRun.restore(savedRun))}
    var playerPosition by remember(state.id){mutableStateOf(starPrecisePosition(savedRun,state))}
    var playerGoal by remember { mutableStateOf<StarCell?>(null) }
    var partnerGoal by remember { mutableStateOf<StarCell?>(null) }
    var stick by remember{mutableStateOf(Offset.Zero)}
    val follow=state.following
    var showHint by remember{mutableStateOf(false)}
    var zoom by remember{mutableFloatStateOf(1f)}
    var speech by remember { mutableStateOf("") }
    var playerFrame by remember { mutableIntStateOf(0) }
    var partnerFrame by remember { mutableIntStateOf(0) }
    var playerPose by remember { mutableStateOf("idle") }
    var partnerPose by remember { mutableStateOf("idle") }
    var playerPoseKey by remember { mutableIntStateOf(0) }
    var partnerPoseKey by remember { mutableIntStateOf(0) }
    var portraitExpression by remember { mutableIntStateOf(0) }
    LaunchedEffect(playerPoseKey,playerGoal){
        if(playerGoal!=null || playerPose=="idle")return@LaunchedEffect
        for(i in 0..2){playerFrame=i;delay(220)}
        playerPose="idle"
    }
    LaunchedEffect(partnerPoseKey,partnerGoal){
        if(partnerGoal!=null || partnerPose=="idle")return@LaunchedEffect
        for(i in 0..2){partnerFrame=i;delay(220)}
        partnerPose="idle"
    }
    LaunchedEffect(state.player,playerGoal,playerPoseKey,state.id){
        if(playerGoal==null){delay(15000);if(playerGoal==null&&playerPose=="idle"){playerFrame=0;playerPose="rest"}}
    }
    LaunchedEffect(state.partner,partnerGoal,partnerPoseKey,state.id){
        if(partnerGoal==null){delay(15000);if(partnerGoal==null&&partnerPose=="idle"){partnerFrame=1;partnerPose="rest"}}
    }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var showTalk by remember { mutableStateOf(false) }
    var intro by remember { mutableStateOf(true) }
    var confirmRestart by remember { mutableStateOf(false) }
    var showJournal by remember { mutableStateOf(false) }
    var showMap by remember { mutableStateOf(false) }
    var camera by remember { mutableIntStateOf(prefs.getInt("camera",0) and 3) }
    // Player movement and camera share the actual continuous world position.
    // Partner path animation still uses committed navigation destinations.
    val playerX=playerPosition.x
    val playerY=playerPosition.y
    val playerZ by animateFloatAsState(StarBridgeRules.elevation(state.player).toFloat(),tween(95),label="star-player-z")
    val partnerX by animateFloatAsState(state.partner.x.toFloat(),tween(105),label="star-partner-x")
    val partnerY by animateFloatAsState(state.partner.y.toFloat(),tween(105),label="star-partner-y")
    val partnerZ by animateFloatAsState(StarBridgeRules.elevation(state.partner).toFloat(),tween(105),label="star-partner-z")
    fun project(cell:StarCell,w:Float,h:Float,t:Float):Offset =
        Offset(w*.5f,h*.60f)+starVisualOffset(cell.x-playerX,cell.y-playerY,
            StarBridgeRules.elevation(cell)-playerZ,t,camera)
    var playerDirection by remember { mutableStateOf(StarCell(1,0)) }
    var partnerDirection by remember { mutableStateOf(StarCell(0,1)) }
    var art by remember { mutableStateOf(runCatching{StarBridgeArt.load(context)}.getOrNull()) }
    val name=MigratedDomainStores.characters.get(characterId).displayName
    val labelPaint=remember{android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{
        color=0xFF594A70.toInt();textAlign=android.graphics.Paint.Align.CENTER
        typeface=android.graphics.Typeface.create("sans-serif",android.graphics.Typeface.BOLD)
    }}
    val scope=rememberCoroutineScope()
    val speaker=rememberIslandCompanionVoice { error=it }
    var voice by remember { mutableStateOf(prefs.getBoolean("voice",true)) }
    LaunchedEffect(voice){speaker.setEnabled(voice);prefs.edit().putBoolean("voice",voice).apply()}
    val atlasFile=remember{File(context.filesDir,"star-bridge-atlas.png")}
    fun loadBundledAtlas():ImageBitmap? = art?.atlas
    var atlas by remember{mutableStateOf(
        runCatching{if(atlasFile.exists())BitmapFactory.decodeFile(atlasFile.path)?.takeIf{
            it.width>=128 && it.height>=128 && it.width%4==0 && it.height%4==0
        }?.asImageBitmap() else null}.getOrNull() ?: loadBundledAtlas()
    )}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){uri->
        if(uri!=null)runCatching{
            val bitmap=context.contentResolver.openInputStream(uri)?.use{BitmapFactory.decodeStream(it)}
                ?:error("图片读取失败")
            require(bitmap.width in 128..4096 && bitmap.height in 128..4096 && bitmap.width%4==0 && bitmap.height%4==0){"需要完整的4×4原画图集"}
            atlasFile.outputStream().use{check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))}
            atlas=bitmap.asImageBitmap()
        }.onFailure{error="素材导入失败："+it.message}
    }
    fun save(next:StarRun){
        if(next==state)return
        val previous=state
        if(next.id==state.id && next.player==state.player && next.partner==state.partner &&
            (next.dials!=state.dials || next.bellProgress!=state.bellProgress || next.relayProgress!=state.relayProgress)){
            playerPose="mechanism";playerFrame=0;playerPoseKey++
        }
        if(next.id!=state.id){playerPose="idle";partnerPose="idle";playerFrame=0;partnerFrame=0}
        state=next
        if(next.turn%8==0||next.opened!=previous.opened||next.fragments!=previous.fragments||
            next.memories!=previous.memories||next.discovered!=previous.discovered||next.following!=previous.following||next.id!=previous.id||next.complete)
            prefs.edit().putString("run:"+characterId,starRunJson(next,playerPosition)).apply()
    }
    val latestRun=rememberUpdatedState(state)
    val latestPosition=rememberUpdatedState(playerPosition)
    DisposableEffect(prefs,characterId){
        onDispose{prefs.edit().putString("run:"+characterId,starRunJson(latestRun.value,latestPosition.value)).apply()}
    }
    LaunchedEffect(state,stick!=Offset.Zero,playerGoal){
        delay(450)
        prefs.edit().putString("run:"+characterId,starRunJson(state,playerPosition)).apply()
    }
    fun movePlayer(delta:Offset):Boolean{
        val before=playerPosition
        val next=starFreeMove(state,before,delta)
        if(next==before)return false
        val cell=starCellAt(next)
        val moved=if(cell==state.player)state else StarBridgeRules.step(state,cell,false)
        if(moved.player!=cell)return false
        playerPosition=next
        val d=next-before
        playerDirection=StarCell(if(abs(d.x)<.001f)0 else if(d.x>0)1 else -1,
            if(abs(d.y)<.001f)0 else if(d.y>0)1 else -1)
        playerPose="idle"
        save(moved)
        return true
    }
    LaunchedEffect(stick!=Offset.Zero,camera,intro,showMap,showJournal,showTalk,confirmRestart,state.id){
        if(stick==Offset.Zero||intro||showMap||showJournal||showTalk||confirmRestart)return@LaunchedEffect
        playerGoal=null
        var last=withFrameNanos{it}
        var animationTime=0f
        while(!state.complete&&stick!=Offset.Zero){
            val now=withFrameNanos{it}
            val dt=((now-last)/1_000_000_000f).coerceIn(0f,.04f);last=now
            if(movePlayer(starWorldDirection(stick,camera)*(7f*dt))){
                animationTime+=dt
                if(animationTime>=.1f){playerFrame=(playerFrame+1)%8;animationTime-=.1f}
            }
        }
    }
    LaunchedEffect(state.player,state.partner,partnerGoal,follow,state.id){
        if(follow&&!state.complete&&StarBridgeRules.distance(state.player,state.partner)>2&&
            (partnerGoal==null||StarBridgeRules.distance(partnerGoal!!,state.player)>4))partnerGoal=state.player
    }
    fun ask(heard:String=""){
        if(busy||characterId.isBlank()||state.complete)return
        val snapshot=state
        val options=StarBridgeRules.options(snapshot)
        val facts=JSONObject().put("game","星桥旅伴").put("state",snapshot.json())
            .put("clue",StarBridgeRules.clue(snapshot)).put("playerSpeech",heard)
            .put("options",JSONArray(options.map{(k,v)->JSONObject().put("id",k).put("target",v?.let{JSONArray(listOf(it.x,it.y))}?:JSONObject.NULL)}))
            .put("meaning","wait=停留原地；join=走向玩家当前坐标；hold_a/hold_b=花庭压力板；echo_anchor=留守回声台使玩家能敲铃；mirror_anchor=留守月镜使玩家接通灯塔；fragment_N=收集星光；memory_N=探索可选故事遗物；overlook_N=探索观景台；exit=归星之门")
            .put("partnerMode",if(snapshot.following)"同行" else "独立行动或留守")
            .put("chapter",StarBridgeRules.chapters[snapshot.opened])
            .put("mechanism",StarBridgeRules.chapterStories[snapshot.opened])
            .put("recentTeamTalk",JSONArray(GameTeamConversationTimeline.recentLines(characterId,"star_bridge",snapshot.id)))
        busy=true;error=""
        if(heard.isNotBlank())GameTeamConversationTimeline.recordOwner(context,"star_bridge",snapshot.id,listOf(characterId),heard,false)
        scope.launch{
            try{
                val reply=withTimeout(30_000L) { LuluAiServices.gateway.generate(characterId=characterId,facts=facts.toString(),
                    instruction="""你正在和玩家一起探索童话世界《星桥旅伴》。按碑文、两人位置和真实机关进度，自主选择 options 中一个 actionId。花庭需要双人压力板与星盘；回声之塔需要你守住回声台让玩家敲铃；月光回廊需要你守住月镜让玩家接续灯塔、旋转星盘。请根据当前章节选择，不要凭空行动；不要声称尚未发生的事已完成。可以自由说话或沉默，保留自己的性格。只返回 JSON：{"actionId":"合法id","speech":"自然发言或空字符串"}。""",
                    source="游戏 · 星桥旅伴",capturePrivateMoment=true,title="星桥旅伴自主同行",
                    usage=ModelUsage.Game,contextMode=CompanionContextMode.Full,maxTokens=320,
                    readTimeoutMillis=25_000).getOrThrow() }
                val choice=GameActorChoiceCodec.parse(reply.text)?:error("伙伴没有返回有效动作")
                if(state.id!=snapshot.id)return@launch
                require(choice.actionId in options){"伙伴选择了无效动作"}
                if(state.opened!=snapshot.opened && (choice.actionId.startsWith("hold_") || choice.actionId in setOf("echo_anchor","mirror_anchor")))error("桥已开启，伙伴可重新决定下一步")
                // Join follows the live player, not the position before the model request.
                val target=if(choice.actionId=="join")state.player else options[choice.actionId]
                if(target!=null && StarBridgeRules.path(state,state.partner,target)==null)error("机关状态改变，伙伴需要重新选择路线")
                save(state.copy(following=choice.actionId=="join"))
                partnerGoal=target
                if(choice.speech.isNotBlank()){
                    speech=choice.speech
                    partnerPose="talk";partnerFrame=0;partnerPoseKey++
                    portraitExpression=if(state.opened>snapshot.opened)4 else if(target!=null)3 else 1
                    GameTeamConversationTimeline.recordCompanion(context,"star_bridge",snapshot.id,listOf(characterId),characterId,choice.speech)
                    speaker.enqueue(characterId,choice.speech)
                }
                GameTeamConversationTimeline.recordEngineAcceptedAction(context,"star_bridge",snapshot.id,characterId,state.turn,choice.actionId,
                    if(target==null)"停留在当前位置" else "已选择前往("+target.x+","+target.y+")，尚未到达")
                com.jiacimu.lulu.data.CharacterObservedMoment.recordScene(characterId,reply,"星桥旅伴",snapshot.id,
                    turnKey=snapshot.turn.toString()+":"+heard.hashCode(),observation=facts.toString().take(1200),outward=choice.speech)
            }catch(c:TimeoutCancellationException){
                error="游戏伙伴请求超时，本轮未执行动作"
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source="游戏 · 星桥旅伴",title="伙伴请求超时",message=error)
            }catch(c:CancellationException){throw c}
            catch(e:Exception){error=e.message?:"伙伴暂时无法回应"}
            finally{busy=false}
        }
    }
    LaunchedEffect(state.id,intro,atlas!=null){if(atlas!=null&&!intro&&!state.complete&&state.turn==0)ask()}
    LaunchedEffect(playerGoal,state.id){
        val goal=playerGoal?:return@LaunchedEffect
        val route=StarBridgeRules.path(state,state.player,goal).orEmpty()
        var last=withFrameNanos{it}
        var animationTime=0f
        for(step in route){
            if(state.complete||stick!=Offset.Zero)break
            val target=Offset(step.x.toFloat(),step.y.toFloat())
            while(!state.complete&&stick==Offset.Zero){
                val remaining=target-playerPosition
                val distance=remaining.getDistance()
                if(distance<.0001f)break
                val now=withFrameNanos{it}
                val dt=((now-last)/1_000_000_000f).coerceIn(0f,.04f);last=now
                if(dt<=0f)continue
                if(!movePlayer(remaining*(minOf(distance,7f*dt)/distance)))break
                animationTime+=dt
                if(animationTime>=.1f){playerFrame=(playerFrame+1)%8;animationTime-=.1f}
            }
            if(state.player!=step)break
        }
        if(playerGoal==goal)playerGoal=null
    }
    LaunchedEffect(partnerGoal,state.id){
        val goal=partnerGoal?:return@LaunchedEffect
        var route=StarBridgeRules.path(state,state.partner,goal).orEmpty()
        var cursor=0
        while(state.partner!=goal&&!state.complete){
            if(state.following&&StarBridgeRules.distance(state.player,state.partner)<=2)break
            val step=route.getOrNull(cursor)?:break
            if(!StarBridgeRules.canStep(state,state.partner,step))break
            cursor++
            partnerDirection=StarCell(step.x-state.partner.x,step.y-state.partner.y)
            partnerPose="idle";partnerFrame=(partnerFrame+1)%8
            save(StarBridgeRules.step(state,step,true));delay(115)
        }
        if(state.partner==goal && !state.following){
            if(goal==StarBridgeRules.echoAnchor || goal==StarBridgeRules.mirror){
                partnerPose="mechanism";partnerFrame=0;partnerPoseKey++
            }
            GameTeamConversationTimeline.recordEngineAcceptedAction(context,"star_bridge",state.id,characterId,state.turn,"arrive","实际到达("+goal.x+","+goal.y+")")
        }
        if(partnerGoal==goal)partnerGoal=null
    }
    LaunchedEffect(state.id,state.opened){
        if(state.opened>0 && !state.complete){
            speech=""
            while(busy)delay(150)
            if(!state.complete && !intro)ask()
        }
    }
    LaunchedEffect(state.id,state.complete){
        if(state.complete)GameTeamConversationTimeline.recordEngineAcceptedAction(context,"star_bridge",state.id,characterId,state.turn,"finish","三座星桥开启，三枚碎片已收集，两位旅人真实抵达归星之门")
    }
    if(art==null || atlas==null){
        Box(Modifier.fillMaxSize().background(starSky),contentAlignment=Alignment.Center){
            Surface(shape=RoundedCornerShape(20.dp),color=Color(0xFFFFF6EB)){
                Column(Modifier.padding(24.dp).widthIn(max=320.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                    Text("星桥原画资源加载失败",style=MaterialTheme.typography.titleLarge)
                    Text("当前安装包的游戏素材不完整。已保留你的旅途进度，不再用棋子和空地图代替正式画面。")
                    Button(onClick={art=runCatching{StarBridgeArt.load(context)}.getOrNull();atlas=loadBundledAtlas()}){Text("重新加载内置资源")}
                    TextButton(onClick=onExit){Text("返回游戏馆")}
                }
            }
        }
        return
    }
    val assets=art ?: return
    val visibleCells=remember(state.player,state.opened,camera,zoom){
        StarBridgeRules.nearby(state,state.player,if(zoom<1f)18 else 14)
            .sortedBy{val (dx,dy)=cameraDelta(it.x,it.y,camera);dx+dy}
    }
    val terrain=remember(state.opened,camera){starTerrain(state,camera)}
    val scenicCells=remember(assets,state.player,camera){
        assets.scenicAssets.filter{StarBridgeRules.distance(it.cell,state.player)<=19}
            .sortedBy{val (dx,dy)=cameraDelta(it.cell.x,it.cell.y,camera);dx+dy}
    }
    val landmarks=remember(state.opened,state.fragments){StarBridgeRules.landmarks(state)}
    val mapReachable=remember(showMap,state.opened,state.player){if(showMap)StarBridgeRules.reachable(state,state.player) else emptySet()}
    Box(Modifier.fillMaxSize().background(starSky)){
        Canvas(Modifier.fillMaxSize().pointerInput(state.id,camera,zoom){
            detectTapGestures{p->
                val t=(size.height/5.6f*zoom).coerceIn(36f,180f)

                // Inverse projection by exact visible tile hit: accounts for terraces
                // and rotated camera, rather than guessing a flat-grid coordinate.
                val goal=StarBridgeRules.nearby(state,state.player,18)
                    .mapNotNull{cell->
                        val a=project(cell,size.width.toFloat(),size.height.toFloat(),t)
                        val score=abs(p.x-a.x)/t+abs(p.y-a.y)/(t*.5f)
                        if(score<=1.02f)cell to score else null
                    }.minByOrNull{it.second}?.first
                if(goal!=null&&stick==Offset.Zero&&StarBridgeRules.path(state,state.player,goal)!=null)playerGoal=goal
            }
        }){
            drawRect(Brush.verticalGradient(listOf(Color(0xFF8288B6),Color(0xFFD8BCD2),Color(0xFFF4D3BD))))
            for(k in 0..30)drawCircle(Color.White.copy(alpha=.7f),if(k%5==0)2f else 1f,Offset((k*137f)%size.width,(k*67f)%size.height*.8f))
            val t=(size.height/5.6f*zoom).coerceIn(36f,180f)
            val p=state.player
            // Terrain first, then depth-sorted props and actors. Previously later
            // ground tiles covered the lower portions of already drawn characters.
            val cells=visibleCells
            // The cut-out pools are deliberately non-walkable. Give them
            // authored water and waterfall surfaces rather than empty holes.
            for(y in maxOf(2,p.y-14)..minOf(14,p.y+14))for(x in maxOf(0,p.x-14)..minOf(53,p.x+14)){
                if(x%15 !in 1..10)continue
                val cell=StarCell(x,y)
                if(StarBridgeRules.walkable(state,cell))continue
                val point=project(cell,size.width,size.height,t)
                if(point.x < -t*3 || point.x>size.width+t*3 || point.y< -t*3 || point.y>size.height+t*3)continue
                with(assets){
                    ground(7,point,t*.95f)
                    if((x+y)%3==0)arch(56,point+Offset(0f,t*.5f),t*1.5f)
                }
            }
            val origin=Offset(size.width*.5f,size.height*.60f)-
                starVisualOffset(playerX,playerY,playerZ,t,camera)
            drawStarTerrain(terrain,origin,t)
            // Keep stair entrances; remove repeated procedural ground decorations.
            for(cell in cells){
                val x=cell.x;val y=cell.y
                val local=x%15
                if(y!=8 && local!=5 && local!=9)continue
                if(StarBridgeRules.neighbors(cell).any{
                    StarBridgeRules.walkable(state,it)&&StarBridgeRules.elevation(it)==StarBridgeRules.elevation(cell)-1
                }){
                    val a=project(cell,size.width,size.height,t)
                    if(a.x >= -t*3 && a.x<=size.width+t*3 && a.y>=-t*3 && a.y<=size.height+t*3)
                        with(assets){arch(if(camera%2==0)8 else 11,a,t*1.8f)}
                }
            }
            // Draw all indexed artwork on separate ornamental ledges. None of
            // these positions belongs to the pathfinder or the puzzle engine.
            for(asset in scenicCells){
                if(StarBridgeRules.walkable(state,asset.cell))continue
                val a=project(asset.cell,size.width,size.height,t)
                if(a.x < -t*2 || a.x>size.width+t*2 || a.y< -t*3 || a.y>size.height+t*2)continue
                with(assets){scenery(asset,a,t*.68f)}
            }
            if(state.relayProgress>0){
                val points=listOf(StarBridgeRules.mirror)+StarBridgeRules.relays.take(state.relayProgress)
                points.zipWithNext().forEach{(from,to)->
                    val start=project(from,size.width,size.height,t)-Offset(0f,t*.75f)
                    val end=project(to,size.width,size.height,t)-Offset(0f,t*.75f)
                    drawLine(Color(0xFFDDD1FF).copy(alpha=.45f),start,end,strokeWidth=t*.13f)
                    drawLine(Color(0xFFFFE8AD),start,end,strokeWidth=t*.035f)
                }
            }
            for(cell in cells){
                val x=cell.x;val y=cell.y
                val a=project(cell,size.width,size.height,t)
                if(a.x < -t*3 || a.x>size.width+t*3 || a.y< -t*4 || a.y>size.height+t*3)continue
                val chapter=(x/15).coerceIn(0,3)

                val local=x%15
                val reserved=landmarks.any{it.second==cell} ||
                    cell in StarBridgeRules.memoryCells || cell in StarBridgeRules.bells ||
                    cell in StarBridgeRules.relays || cell==StarBridgeRules.mirror ||
                    cell==StarBridgeRules.echoAnchor
                if(!reserved && local<12 && y in 2..14){
                    with(assets){
                        when(chapter){
                            0->when{
                                local in listOf(1,10)&&y in listOf(3,13)->decoration(if(y==3)0 else 1,a,t*4f)
                                local==10&&y==4->decoration(3,a,t*3.7f)
                                local==2&&y==4->decoration(9,a,t*2.8f)
                                local==2&&y==13->decoration(64,a,t*3.2f)
                                local==8&&y==13->decoration(11,a,t*2.7f)
                                local in listOf(3,9)&&y==3->decoration(13,a,t*2.2f)
                                (local*3+y)%9==0&&y in 2..5->decoration(33+(local+y)%13,a,t*1.45f)
                                (local+y)%7==0&&y in 12..14->decoration(33+(local+y)%13,a,t*1.4f)
                                else->Unit
                            }
                            1->when{
                                local in listOf(1,10)&&y in listOf(3,13)->arch(16+(local+y)%7,a,t*3f)
                                local in listOf(3,8)&&y==3->arch(4+(local%4),a,t*3.6f)
                                local==2&&y==11->decoration(6,a,t*3.5f)
                                local==10&&y==10->decoration(14,a,t*2.4f)
                                local==4&&y==13->decoration(23,a,t*2f)
                                (local+y)%6==0&&y in listOf(2,14)->puzzle(40+(local+y)%6,a,t*1.6f)
                                else->Unit
                            }
                            2->when{
                                local==1&&y==3->decoration(7,a,t*3.7f)
                                local in listOf(2,10)&&y in listOf(4,13)->decoration(18+(local+y)%3,a,t*2.8f)
                                local in listOf(1,10)&&y==11->arch(16+(local%7),a,t*3.1f)
                                local==5&&y==3->puzzle(46,a,t*3.1f)
                                local==10&&y==2->decoration(10,a,t*2.7f)
                                (local+y)%6==0&&y in listOf(2,14)->decoration(19+(local+y)%3,a,t*1.8f)
                                else->Unit
                            }
                            else->when{
                                local in listOf(1,7)&&y in listOf(3,13)->decoration(1,a,t*3.7f)
                                local in listOf(2,7)&&y==5->puzzle(49,a,t*2.9f)
                                local==6&&y==12->decoration(5,a,t*3.5f)
                                local in listOf(3,8)&&y==10->arch(21,a,t*3f)
                                local==2&&y==12->decoration(68,a,t*2.5f)
                                (local+y)%5==0&&y in listOf(2,14)->decoration(71+(local+y)%5,a,t*1.6f)
                                else->Unit
                            }
                        }
                    }
                }
                if(cell in StarBridgeRules.overlooks){
                    with(assets){arch(4+chapter,a,t*2.1f)}
                    drawPath(tilePath(a,t*.65f),Color(0xFFE8C995).copy(alpha=.55f))
                }else if(y !in 2..14 && local in listOf(1,8) && y%4==0){
                    with(assets){decoration((chapter*11+abs(y))%88,a,t*1.4f)}
                }
                if(local==11 && y==8 && chapter<3)with(assets){arch(6,a,t*3.2f)}
                if(local==13 && y==8 && chapter<3)with(assets){arch(2,a,t*2.8f)}
                if(cell==StarBridgeRules.plate(0)||cell==StarBridgeRules.otherPlate(0)){
                    drawPath(tilePath(a,t*.76f),if(cell==state.player||cell==state.partner)Color(0xFFFFD887)else Color(0xFFB9A6DA))
                    sprite(atlas,6,a,t,1.8f)
                    if(cell==state.player||cell==state.partner)drawPath(tilePath(a,t*.66f),Color(0xFFFFD887).copy(alpha=.35f))
                }
                if(chapter in listOf(0,2) && cell==StarBridgeRules.dial(chapter)){
                    drawCircle(Color(0xFFD8B77E),t*.46f,a)
                    with(assets){puzzle(listOf(2,1,6,3)[state.dials[chapter]],a,t*3.2f)}
                }
                if(cell==StarBridgeRules.echoAnchor || cell==StarBridgeRules.mirror){
                    drawPath(tilePath(a,t*.82f),if(cell==state.partner)Color(0xFFFFD887)else Color(0xFF9FA4D2))
                    with(assets){puzzle(if(cell==StarBridgeRules.mirror)11 else 10,a,t*2.8f)}
                }
                if(cell in StarBridgeRules.bells){
                    val index=StarBridgeRules.bells.indexOf(cell)
                    drawCircle(listOf(Color(0xFFDBAE82),Color(0xFFAC9CD9),Color(0xFF9CCDD5))[index],t*.38f,a)
                    with(assets){puzzle(16+index,a,t*2.8f)}
                    if(index in StarBridgeRules.bellOrder.take(state.bellProgress))drawCircle(Color(0xFFFFDA8B).copy(alpha=.65f),t*.15f,a-Offset(0f,t*.7f))
                }
                if(cell in StarBridgeRules.relays){
                    val index=StarBridgeRules.relays.indexOf(cell)
                    drawCircle(if(index<state.relayProgress)Color(0xFFFFDF91)else Color(0xFF98C0D5),t*.43f,a)
                    with(assets){puzzle(if(index<state.relayProgress)14 else 34,a,t*2.5f)}
                }
                if(StarBridgeRules.memoryCells.indices.any{it !in state.memories && cell==StarBridgeRules.memoryCells[it]}){
                    drawCircle(Color(0xFFF3AFC4),t*.28f,a)
                    with(assets){decoration(49,a,t*1.5f)}
                }
                if((0..2).any{it !in state.fragments && it<state.opened && cell==StarBridgeRules.fragment(it)}){
                    drawCircle(Color(0xFFFFDA81),t*.29f,a)
                    sprite(atlas,12,a,t,1.6f)
                }
                if(cell==StarBridgeRules.exit)with(assets){puzzle(30,a,t*4f)}
                if(cell==state.partner||cell==state.player){
                    val both=state.partner==state.player

                    fun actor(index:Int,shift:Float){
                        val who=if(index==1)state.partner else state.player
                        val dx=(if(index==1)partnerX else playerX)-who.x
                        val dy=(if(index==1)partnerY else playerY)-who.y
                        val dz=(if(index==1)partnerZ else playerZ)-StarBridgeRules.elevation(who)
                        val pos=a+starVisualOffset(dx,dy,dz,t,camera)+Offset(shift,0f)
                        drawOval(Color(0xFF625775).copy(alpha=.22f),
                            topLeft=pos-Offset(t*.33f,t*.08f),
                            size=androidx.compose.ui.geometry.Size(t*.66f,t*.26f))
                        val dir=if(index==1)partnerDirection else playerDirection
                        val (vx,vy)=cameraDelta(dir.x,dir.y,camera)
                        val moving=if(index==1)partnerGoal!=null else playerGoal!=null||stick!=Offset.Zero
                        val frame=if(index==1)partnerFrame else playerFrame
                        val pose=if(index==1)partnerPose else playerPose
                        with(assets){actor(index==1,pos,t*1.75f,vx-vy,vx+vy,moving,frame,pose)}
                    }
                    if(cell==state.partner)actor(1,if(both)t*1.35f else 0f)
                    if(cell==state.player)actor(0,0f)
                }
            }
            // Labels stay on the actual map positions, not a separate decoration.
            labelPaint.textSize=(t*.36f).coerceIn(12f,24f)
            for((label,cell) in landmarks){
                val a=project(cell,size.width,size.height,t)
                if(a.x in 0f..size.width && a.y in 0f..size.height){
                    drawContext.canvas.nativeCanvas.drawText(label,a.x,a.y+t*.55f,labelPaint)
                }
            }
        }
        Row(Modifier.align(Alignment.TopStart).padding(8.dp),verticalAlignment=Alignment.CenterVertically){
            FilledTonalButton(onClick=onExit){Text("返回")}
            Spacer(Modifier.width(6.dp))
            Surface(color=Color(0xEFFFF6EB),shape=RoundedCornerShape(16.dp)){
                Column(Modifier.padding(horizontal=12.dp,vertical=6.dp)){
                    Text(StarBridgeRules.locationName(state.player),fontSize=14.sp)
                    Text("星光 "+state.fragments.size+"/3 · 探索 "+state.discovered.size+"/8",fontSize=10.sp)
                }
            }
        }
        Row(Modifier.align(Alignment.TopEnd).padding(8.dp)){
            TextButton(onClick={showMap=true}){Text("地图",color=Color.White)}
            TextButton(onClick={zoom=if(zoom==1f).72f else 1f}){Text(if(zoom==1f)"远景" else "近景",color=Color.White)}
            TextButton(onClick={showJournal=true}){Text("手记 "+state.memories.size+"/4",color=Color.White)}
            TextButton(onClick={voice=!voice}){Text(if(voice)"声音开" else "声音关",color=Color.White)}
            TextButton(onClick={camera=(camera+1) and 3;prefs.edit().putInt("camera",camera).apply()}){Text("转视角",color=Color.White)}
            TextButton(onClick={confirmRestart=true},enabled=!busy){Text("新旅程",color=Color.White)}
        }
        if(speech.isNotBlank())Surface(Modifier.align(Alignment.TopCenter).padding(top=68.dp).widthIn(max=390.dp),color=Color(0xF7FFF8EE),shape=RoundedCornerShape(18.dp)){
            Row(Modifier.padding(8.dp),verticalAlignment=Alignment.CenterVertically){
                Canvas(Modifier.size(48.dp)){
                    with(assets){portrait(true,Offset(size.width*.5f,size.height),size.width,if(busy)2 else if(state.complete)4 else portraitExpression)}
                }
                Text(name+"： "+speech,Modifier.weight(1f).padding(6.dp),fontSize=13.sp)
            }
        }
        StarBridgeJoystick(Modifier.align(Alignment.BottomStart).padding(14.dp).size(110.dp),stick){stick=it}
        TextButton(onClick={showHint=!showHint},modifier=Modifier.align(Alignment.CenterEnd).padding(end=8.dp)){
            Text(if(showHint)"收起线索" else "线索",color=Color(0xFF554D6C))
        }
        if(showHint)Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp).widthIn(max=240.dp),color=Color(0xEFFFF6EB),shape=RoundedCornerShape(16.dp)){
            Column(Modifier.padding(10.dp)){
                Text(StarBridgeRules.clue(state),fontSize=12.sp)

                when(state.opened){
                    0 -> Text("星盘："+StarBridgeRules.runes[state.dials[0]]+" · 距离 "+StarBridgeRules.distance(state.player,StarBridgeRules.dial(0))+" 步",fontSize=11.sp)
                    1 -> Text("回声 "+state.bellProgress+"/3 · 回声台"+if(state.partner==StarBridgeRules.echoAnchor)"有人守候" else "无人守候",fontSize=11.sp)
                    2 -> Text("灯塔 "+state.relayProgress+"/2 · 星盘 "+StarBridgeRules.runes[state.dials[2]]+" · 月镜"+if(state.partner==StarBridgeRules.mirror)"已守候" else "未守候",fontSize=11.sp)
                    else -> Text("归星之门距你 "+StarBridgeRules.distance(state.player,StarBridgeRules.exit)+" 步",fontSize=10.sp)
                }
                if(state.notice.isNotBlank())Text(state.notice,fontSize=11.sp)
                if(error.isNotBlank())Text(error,fontSize=11.sp,color=MaterialTheme.colorScheme.error)
            }
        }
        Column(Modifier.align(Alignment.BottomEnd).padding(8.dp),horizontalAlignment=Alignment.End){

            if(state.opened in listOf(0,2)&&StarBridgeRules.distance(state.player,StarBridgeRules.dial(state.opened))<=1)Button(onClick={save(StarBridgeRules.rotate(state))},
                enabled=StarBridgeRules.distance(state.player,StarBridgeRules.dial(state.opened))<=1&&!state.complete){Text("转动星盘")}
            if(state.opened==1){
                val bell=StarBridgeRules.nearBell(state)
                if(bell!=null)Button(onClick={save(StarBridgeRules.ring(state,bell))}){Text(bell?.let{"敲响"+StarBridgeRules.bellNames[it]}?:"靠近风铃")}
            }
            if(state.opened==2){
                val relay=StarBridgeRules.nearRelay(state)
                if(relay!=null)Button(onClick={save(StarBridgeRules.light(state,relay))}){Text(relay?.let{"点亮"+if(it==0)"南灯" else "北灯"}?:"靠近灯塔")}
            }
            Text(if(follow)"旅伴同行" else if(partnerGoal!=null)"旅伴前往机关或探索点" else "旅伴留守",
                fontSize=11.sp,color=Color(0xFF554D6C))
            Row{
                FilledTonalButton(onClick={showTalk=true;playerPose="talk";playerFrame=0;playerPoseKey++}){Text("对话")}
                Spacer(Modifier.width(6.dp))
                Button(onClick={ask()},enabled=!busy&&!state.complete){Text(if(busy)"伙伴思考中" else "商量机关")}
            }
        }
    }
    if(intro)AlertDialog(onDismissRequest={intro=false},title={Text("星星失去了回家的路")},
        text={Text("星桥断成三段，古老花庭里藏着三枚归途星光。你与旅伴将经历双人星盘、回声铃阵和月光接力。左下摇杆自由移动，点击地面也可以寻路。靠近机关后操作；与伙伴商量，让它自己决定如何协作。途中还藏着四段可选的旅人手记。")},
        confirmButton={TextButton(onClick={intro=false}){Text("一起出发")}})
    if(showMap)AlertDialog(onDismissRequest={showMap=false},title={Text("旅途地图")},
        text={Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
            StarBridgeRules.chapters.forEachIndexed{index,title->
                Text((if(index<=state.opened)"◆ " else "◇ ")+title)
                if(index==state.opened)Text(StarBridgeRules.chapterStories[index],fontSize=12.sp)
            }
            Canvas(Modifier.fillMaxWidth().height(92.dp)){
                with(assets){
                    for(index in 0..3)chapter(index,Offset(size.width*(index+.5f)/4f,size.height),
                        size.width*.245f,if(index<=state.opened)1f else .55f)
                }
            }
            Text("已开启 "+state.opened+"/3 座桥 · 可返回已经解锁的区域",fontSize=12.sp)
            Canvas(Modifier.fillMaxWidth().height(64.dp)){
                val sx=size.width/54f;val sy=size.height/(StarBridgeRules.maxY-StarBridgeRules.minY+1)
                for(y in StarBridgeRules.minY..StarBridgeRules.maxY)for(x in 0..53){
                    val cell=StarCell(x,y)
                    if(StarBridgeRules.walkable(state,cell))drawRect(
                        Color(0xFFCDC3DD),Offset(x*sx,(y-StarBridgeRules.minY)*sy),
                        androidx.compose.ui.geometry.Size(sx.coerceAtLeast(1f),sy.coerceAtLeast(1f)))
                }
                for((_,p) in StarBridgeRules.landmarks(state))
                    drawCircle(Color(0xFFCA9854),4.dp.toPx(),Offset((p.x+.5f)*sx,(p.y-StarBridgeRules.minY+.5f)*sy))
                drawCircle(Color(0xFFFFB96E),4.dp.toPx(),Offset((state.player.x+.5f)*sx,(state.player.y-StarBridgeRules.minY+.5f)*sy))
                drawCircle(Color(0xFF6E649E),4.dp.toPx(),Offset((state.partner.x+.5f)*sx,(state.partner.y-StarBridgeRules.minY+.5f)*sy))
            }
            Text("金色：机关与星光　橙色：你　紫色：旅伴",fontSize=10.sp)
            Text("选择目的地（只移动，不自动破解机关）",fontSize=12.sp)
            StarBridgeRules.landmarks(state).chunked(2).forEach{row->
                Row(horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    row.forEach{(label,p)->TextButton(onClick={playerGoal=p;showMap=false},
                        enabled=p in mapReachable,modifier=Modifier.weight(1f)){Text(label,fontSize=12.sp)}}
                }
            }
        }},confirmButton={TextButton(onClick={showMap=false}){Text("继续探索")}})
    if(showJournal)AlertDialog(onDismissRequest={showJournal=false},title={Text("旅人的手记 · "+state.memories.size+"/4")},
        text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text("探索 "+state.discovered.size+"/8 · "+state.discovered.sorted().joinToString("、"){StarBridgeRules.overlookNames[it]},fontSize=11.sp)
            StarBridgeRules.memoryTitles.forEachIndexed{index,title->
                Text(if(index in state.memories)title else "尚未发现的手记 "+(index+1),fontSize=14.sp)
                if(index in state.memories)Text(StarBridgeRules.memoryStories[index],fontSize=12.sp)
            }
        }},confirmButton={TextButton(onClick={showJournal=false}){Text("合上手记")}})
    if(showTalk)AlertDialog(onDismissRequest={showTalk=false},title={Text("对 "+name+" 说")},
        text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Canvas(Modifier.fillMaxWidth().height(66.dp)){
                with(assets){
                    portrait(false,Offset(size.width*.25f,size.height),size.height*.86f,if(message.isBlank())0 else 2)
                    portrait(true,Offset(size.width*.75f,size.height),size.height*.86f,if(busy)2 else portraitExpression)
                }
            }
            OutlinedTextField(value=message,onValueChange={message=it},label={Text("你想说的话")},maxLines=3)
        }},
        confirmButton={TextButton(onClick={val heard=message.trim();message="";showTalk=false;ask(heard)},enabled=!busy&&message.isNotBlank()){Text("发送")}},
        dismissButton={TextButton(onClick={showTalk=false}){Text("取消")}})
    if(confirmRestart)AlertDialog(onDismissRequest={confirmRestart=false},title={Text("重新开始旅程？")},
        text={Text("当前双人机关进度将重置。其他角色与其他游戏的记录不受影响。")},
        confirmButton={TextButton(onClick={confirmRestart=false;playerGoal=null;partnerGoal=null;stick=Offset.Zero;speech="";save(StarRun());intro=true}){Text("重新开始")}},
        dismissButton={TextButton(onClick={confirmRestart=false}){Text("继续探索")}})
    if(state.complete)AlertDialog(onDismissRequest=onExit,title={Text("星桥重新亮起")},
        text={Text("三枚星光已经找回，两位旅人一起抵达了归星之门。旅程结束，但你们共同走过的路不会消失。")},
        confirmButton={TextButton(onClick=onExit){Text("保存并返回游戏馆")}})
}

@Composable private fun StarBridgeJoystick(modifier:Modifier,direction:Offset,onDirection:(Offset)->Unit){
    val callback by rememberUpdatedState(onDirection)
    Canvas(modifier.pointerInput(Unit){
        awaitEachGesture{
            val down=awaitFirstDown(requireUnconsumed=false)
            fun update(pos:Offset){
                val d=pos-Offset(size.width/2f,size.height/2f)
                val r=minOf(size.width,size.height)*.5f
                val length=d.getDistance()
                if(length<r*.16f||r<=0f){callback(Offset.Zero);return}
                val strength=((length/r-.16f)/.84f).coerceIn(0f,1f)
                callback(d*(strength/length))
            }
            down.consume();update(down.position)
            try{
                while(true){
                    val change=awaitPointerEvent().changes.firstOrNull{it.id==down.id}?:break
                    if(!change.pressed)break
                    update(change.position);change.consume()
                }
            }finally{callback(Offset.Zero)}
        }
    }){
        val r=size.minDimension/2f
        drawCircle(Color(0xFF766D91).copy(alpha=.30f),r)
        drawCircle(Color.White.copy(alpha=.75f),r-1.5f,style=androidx.compose.ui.graphics.drawscope.Stroke(1.5f))
        for(i in 0..3){
            val angle=i*Math.PI/2
            val d=Offset(kotlin.math.cos(angle).toFloat(),kotlin.math.sin(angle).toFloat())
            val p=center+d*r*.72f;val side=Offset(-d.y,d.x)*r*.10f
            drawPath(Path().apply{moveTo((p+d*r*.08f).x,(p+d*r*.08f).y)
                lineTo((p-d*r*.08f+side).x,(p-d*r*.08f+side).y)
                lineTo((p-d*r*.08f-side).x,(p-d*r*.08f-side).y);close()},Color.White)
        }
        drawCircle(Color(0xFFE8DDF4),r*.28f,center+direction*r*.48f)
    }
}
