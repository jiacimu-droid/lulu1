package com.jiacimu.lulu

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.DigitalWorldEconomy

@Composable
internal fun WorldItemArt(product:DigitalWorldEconomy.Product,modifier:Modifier=Modifier,edge:Dp=56.dp){
    Canvas(modifier.size(edge).background(Color(0xFFF5EFE7),RoundedCornerShape(12.dp))){
        val s=minOf(size.width,size.height)/32f
        val ink=Color(0xFF65504B);val c=Color(product.tint);val cream=Color(0xFFFFF0D9);val rose=Color(0xFFD68C9C)
        withTransform({translate((size.width-32*s)/2,(size.height-32*s)/2);scale(s,s,pivot=Offset.Zero)}){
            fun px(color:Color,x:Int,y:Int,w:Int,h:Int){drawRect(color,Offset(x.toFloat(),y.toFloat()),Size(w.toFloat(),h.toFloat()))}
            fun box(color:Color,x:Int,y:Int,w:Int,h:Int){px(ink,x,y,w,h);px(color,x+1,y+1,w-2,h-2)}
            drawOval(Color(0xFF876E5C).copy(alpha=.15f),Offset(5f,26f),Size(22f,3f))
            when(product.id){
                "tea","milk_tea","coffee","hot_coffee","flower_tea","cocoa","water"->{box(c,8,9,16,17);px(cream,8,8,16,3);px(ink,7,7,18,1);px(ink,19,3,2,6);px(cream,10,12,2,10);if(product.id=="milk_tea"){repeat(4){i->px(ink,10+i*3,22+i%2,2,2)}};if(product.id in setOf("coffee","hot_coffee","cocoa","flower_tea")){box(c,23,12,4,9)}}
                "cake"->{box(cream,6,12,20,14);px(rose,7,17,18,3);px(cream,7,13,18,3);px(rose,13,8,6,4);px(Color(0xFF7B9C72),15,6,2,2)}
                "sandwich"->{box(cream,5,9,22,17);px(Color(0xFF86A878),6,15,20,3);px(rose,6,18,20,2);px(c,6,21,20,3)}
                "biscuit"->{box(c,6,9,20,17);repeat(5){i->px(ink,9+i%3*5,12+i/3*6,2,2)}}
                "bread"->{box(c,5,13,22,11);box(c,9,9,14,11);px(cream,11,11,2,8);px(cream,17,11,2,8)}
                "flower"->{box(Color(0xFFEACDB1),10,18,12,10);px(Color(0xFF789A76),15,7,2,13);px(Color(0xFF789A76),9,14,6,2);box(rose,5,5,9,9);box(rose,18,4,9,9);px(cream,8,8,3,3);px(cream,21,7,3,3)}
                "plush"->{box(c,6,5,6,6);box(c,20,5,6,6);box(c,9,7,14,12);box(c,11,18,10,10);box(c,6,20,6,6);box(c,20,20,6,6);px(ink,12,11,2,2);px(ink,18,11,2,2);px(rose,14,18,4,2);px(ink,15,15,2,1)}
                "book"->{box(Color(0xFF91AF91),7,4,18,24);px(cream,9,25,14,2);px(cream,12,10,9,1);px(cream,12,13,6,1);px(rose,20,5,2,8)}
                "shirt","hoodie","sweater","dress"->{box(c,10,6,12,17);box(c,4,7,7,10);box(c,21,7,7,10);px(cream,13,6,6,3);if(product.id=="dress") {box(c,7,19,18,8);px(rose,11,22,2,2);px(rose,20,20,2,2)};if(product.id=="sweater")repeat(3){px(cream,12+it*3,13,1,7)};if(product.id=="hoodie"){px(ink,13,10,1,5);px(ink,18,10,1,5);box(c,12,17,8,4)}}
                "skirt"->{box(c,10,6,12,4);box(c,7,10,18,16);repeat(3){px(ink,10+it*5,14,1,10)}}
                "pants"->{box(c,8,5,16,8);box(c,8,12,7,15);box(c,17,12,7,15)}
                "shoes","boots"->{val y=if(product.id=="boots")8 else 15;box(c,5,y,9,26-y);box(c,18,y,9,26-y);px(cream,6,23,7,2);px(cream,19,23,7,2)}
                "hat"->{box(c,7,7,18,11);px(ink,4,18,24,3);px(c,5,18,22,2);px(c,16,5,3,3)}
                "bow","clip"->{if(product.id=="clip"){px(ink,8,15,16,3);px(c,14,6,4,19);px(c,7,13,18,5);px(c,10,9,12,13)}else{box(c,5,9,10,13);box(c,17,9,10,13);box(c,13,13,6,5);px(rose,10,23,4,4);px(rose,18,23,4,4)}}
                "glasses"->{box(cream,3,11,12,10);box(cream,17,11,12,10);px(ink,14,14,4,2)}
                "scarf"->{box(c,6,8,20,7);box(c,19,14,7,13);px(cream,20,24,5,1)}
                else->{box(c,7,12,18,15);px(ink,11,5,10,2);px(ink,10,7,2,6);px(ink,20,7,2,6);px(cream,10,15,12,2)}
            }
        }
    }
}
