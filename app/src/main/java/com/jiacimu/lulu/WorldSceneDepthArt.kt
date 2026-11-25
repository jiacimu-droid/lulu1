package com.jiacimu.lulu

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.jiacimu.lulu.data.DigitalFurnitureKind
import com.jiacimu.lulu.games.SkyfallLedger
import com.jiacimu.lulu.games.WorldVector
import com.jiacimu.lulu.games.drawWorldPixelPerson
import com.jiacimu.lulu.games.WorldFacing

internal data class WorldSceneActor(val id:String,val position:WorldVector,val facing:Float,val pose:ResidentPose,
    val coat:Color,val appearance:SkyfallLedger.WorldAppearance,val moving:Boolean,val player:Boolean=false,val restingOn:String?=null,val direction:WorldFacing=WorldFacing.FRONT)

internal data class WorldDepthNode(val depth:Float,val prop:DigitalRoomProp?=null,val actor:WorldSceneActor?=null)
internal fun worldDepthNodes(props:List<DigitalRoomProp>,actors:List<WorldSceneActor>):List<WorldDepthNode>{
    val floor=props.filter{it.style.kind!=DigitalFurnitureKind.RUG}
    val roots=floor.associateBy{it.item.id}
    fun depth(prop:DigitalRoomProp):Float {
        val parent=if(prop.item.position.startsWith("surface:"))roots[prop.item.position.removePrefix("surface:").substringBefore(",")]else null
        return if(parent!=null)parent.bounds.bottom+.1f else prop.bounds.bottom
    }
    return (floor.map{WorldDepthNode(depth(it),prop=it)}+actors.map{actor->
        val parent=roots[actor.restingOn]
        WorldDepthNode(if(parent!=null)maxOf(actor.position.y,depth(parent)+.2f) else actor.position.y,actor=actor)
    }).sortedBy{it.depth}
}
internal fun DrawScope.drawWorldSceneDepth(props:List<DigitalRoomProp>,actors:List<WorldSceneActor>,walk:Float,light:Float){
    worldDepthNodes(props,actors).forEach{node->
        node.prop?.let{drawDigitalProp(it,light)}
        node.actor?.let{a->
            val x=a.position.x;val y=a.position.y;val unit=1.94f
            if(a.pose==ResidentPose.STAND)drawOval(Color(0xFF4A392F).copy(alpha=.19f),Offset(x-27f,y-5f),Size(54f,12f))
            withTransform({translate(x,y);scale(if(a.direction==WorldFacing.LEFT && a.pose==ResidentPose.STAND)-unit else unit,unit,pivot=Offset.Zero);if(a.pose==ResidentPose.LIE)rotate(-90f,pivot=Offset(0f,-27f))}){
                drawWorldPixelPerson(a.id,a.coat,a.appearance,if(a.moving&&a.pose==ResidentPose.STAND)walk else 0f,a.pose,a.player,a.appearance.held.isNotBlank()&&walk>.05f,a.direction)
            }
            if(a.player && a.pose==ResidentPose.STAND)drawOval(Color(0xFF7CA18A).copy(alpha=.7f),Offset(x-31f,y-8f),Size(62f,17f),style=androidx.compose.ui.graphics.drawscope.Stroke(2f))
        }
    }
}
