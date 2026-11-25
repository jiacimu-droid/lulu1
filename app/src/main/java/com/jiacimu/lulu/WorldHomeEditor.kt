package com.jiacimu.lulu

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jiacimu.lulu.games.WorldRectangle
import com.jiacimu.lulu.games.WorldVector
import kotlin.math.roundToInt

/** Entire room is always in view while decorating, independent from exploration camera. */
@Composable
internal fun WorldHomeEditor(props:List<DigitalRoomProp>,onDismiss:()->Unit,onSave:(String,String)->Unit) {
    var selected by remember { mutableStateOf<String?>(null) }
    var point by remember { mutableStateOf<WorldVector?>(null) }
    var rotation by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("点击选中，拖动到想放的位置") }
    var draggingNow by remember { mutableStateOf(false) }
    val latestProps by rememberUpdatedState(props)
    val config=LocalConfiguration.current
    val canvasWidth=minOf((config.screenWidthDp-36).coerceAtLeast(120).dp,(config.screenHeightDp-145).coerceAtLeast(110).dp*(1600f/1050f))
    val latestSave by rememberUpdatedState(onSave)
    fun pick(at:WorldVector):DigitalRoomProp?=roomPropHit(latestProps,at)
    fun select(p:DigitalRoomProp?) { selected=p?.item?.id;point=p?.bounds?.center;rotation=p?.rotation ?: 0 }
    fun commit() {
        val id=selected ?: return
        val raw=point ?: return
        val at=WorldVector(raw.x.roundToInt().toFloat(),raw.y.roundToInt().toFloat())
        val surface=giftSurfacePosition(latestProps,id,at)
        val valid=surface!=null || canPlaceOwnerFurniture(latestProps,id,at,rotation)
        if(!valid){
            select(latestProps.firstOrNull { it.item.id == id })
            status="这里没有足够空间，已恢复原位"
            return
        }
        val pos=surface ?: "xy:${at.x.roundToInt()},${at.y.roundToInt()},rot:$rotation"
        runCatching{latestSave(id,pos)}.onSuccess{status=if(surface!=null) "已放在家具表面" else "摆放已保存"; if(surface!=null) select(null) else point=at}.onFailure{select(latestProps.firstOrNull { prop -> prop.item.id == id });status=it.message.orEmpty()}
    }
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){
        Surface(Modifier.fillMaxWidth().padding(8.dp),shape=RoundedCornerShape(18.dp),color=Color(0xFFFFF4E4)){
            Column(Modifier.padding(10.dp)){
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){Text("我的家 · 布置",color=Color(0xFF624A40),modifier=Modifier.weight(1f));TextButton(onClick=onDismiss){Text("完成")}}
                Canvas(Modifier.align(Alignment.CenterHorizontally).width(canvasWidth).aspectRatio(1600f/1050f)
                    .background(Color(0xFF8FAD9B),RoundedCornerShape(12.dp))
                    .pointerInput(Unit){detectTapGestures{tap->val s=minOf(size.width/1600f,size.height/1050f);select(pick(WorldVector(tap.x/s,tap.y/s)))}}
                    .pointerInput(Unit){var dragging=false;var startPoint=WorldVector.Zero;var itemCenter=WorldVector.Zero
                        detectDragGestures(onDragStart={tap->val s=minOf(size.width/1600f,size.height/1050f);startPoint=WorldVector(tap.x/s,tap.y/s);val p=pick(startPoint);select(p);dragging=p!=null;draggingNow=dragging;itemCenter=p?.bounds?.center ?: startPoint},
                            onDragCancel={dragging=false;draggingNow=false;select(null)},onDragEnd={if(dragging)commit();dragging=false;draggingNow=false}){change,_->change.consume();if(dragging){val s=minOf(size.width/1600f,size.height/1050f);point=itemCenter+(WorldVector(change.position.x/s,change.position.y/s)-startPoint)}}
                    }){
                    val s=minOf(size.width/1600f,size.height/1050f)
                    withTransform({scale(s,s,pivot=Offset.Zero)}){
                        val original=props.firstOrNull{it.item.id==selected}
                        val at=point
                        val moving=original!=null && at!=null && draggingNow
                        val visible=if(moving && original!=null && at!=null) previewRoomFurniture(props,original.item.id,at,rotation) else props
                        drawDigitalHomeWorld(visible,.55f)
                        if(original!=null && at!=null){
                            val target=visible.firstOrNull{it.item.id==original.item.id}?.bounds ?: original.bounds
                            val valid=!moving || canPlaceOwnerFurniture(props,original.item.id,at,rotation)||giftSurfacePosition(props,original.item.id,at)!=null
                            drawRect(if(valid)Color(0xFF4F936F) else Color(0xFFCE6A6A),Offset(target.left,target.top),Size(target.width,target.height),style=Stroke(7f))
                        }
                    }
                }
                Text(latestProps.firstOrNull{it.item.id==selected}?.let{it.item.name+" · "+status} ?: status,fontSize=12.sp,color=Color(0xFF624A40),modifier=Modifier.padding(top=6.dp))
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    TextButton(enabled=selected!=null,onClick={
                        val prop=latestProps.firstOrNull{it.item.id==selected} ?: return@TextButton
                        val previous=rotation;rotation=(rotation+if(supportsSideFurniture(prop.style.kind))90 else 180)%360
                        val at=point
                        if(at!=null&&canPlaceOwnerFurniture(latestProps,prop.item.id,at,rotation))commit() else {rotation=previous;status="转向后空间不足"}
                    }){Text("旋转 / 转向")}
                    TextButton(enabled=selected!=null,onClick={commit()}){Text("保存位置")}
                    TextButton(enabled=selected!=null,onClick={select(null)}){Text("取消选中")}
                }
            }
        }
    }
}
