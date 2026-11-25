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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.DigitalWorldEconomy

/** Original 48-cell pixel sprites; the exact same silhouettes are drawn in
 * the shop, bag, gifts, and in the actor's hand. No remote art or vector icons. */
@Composable
internal fun WorldItemArt(product:DigitalWorldEconomy.Product,modifier:Modifier=Modifier,edge:Dp=56.dp){
    Canvas(modifier.size(edge).background(Color(0xFFF6F0E8),RoundedCornerShape(12.dp))){
        val unit=minOf(size.width,size.height)*.94f/48f
        drawWorldItemSprite(product,Offset((size.width-48*unit)/2,(size.height-48*unit)/2),48*unit)
    }
}

internal fun DrawScope.drawWorldItemSprite(product:DigitalWorldEconomy.Product,origin:Offset,edge:Float,shadow:Boolean=true){
    withTransform({translate(origin.x,origin.y);scale(edge/48f,edge/48f,pivot=Offset.Zero)}){
        val ink=Color(0xFF695049);val c=Color(product.tint)
        val cream=Color(0xFFFFF1DB);val white=Color(0xFFFFFAED)
        val pink=Color(0xFFD88F9E);val rose=Color(0xFFAD647B)
        val leaf=Color(0xFF789B77);val gold=Color(0xFFE9BB78)
        fun tint(k:Color,f:Float)=k.copy(red=(k.red*f).coerceIn(0f,1f),green=(k.green*f).coerceIn(0f,1f),blue=(k.blue*f).coerceIn(0f,1f))
        fun p(k:Color,x:Int,y:Int,w:Int,h:Int){if(w>0&&h>0)drawRect(k,Offset(x.toFloat(),y.toFloat()),Size(w.toFloat(),h.toFloat()))}
        fun soft(k:Color,x:Int,y:Int,w:Int,h:Int){
            if(w<5||h<5){p(k,x,y,w,h);return}
            p(k,x+2,y,w-4,h);p(k,x,y+2,w,h-4);p(k,x+1,y+1,w-2,h-2)
        }
        fun outlined(k:Color,x:Int,y:Int,w:Int,h:Int){
            soft(ink,x,y,w,h);soft(k,x+1,y+1,w-2,h-2)
            p(tint(k,1.17f),x+3,y+2,w-6,1);p(tint(k,.83f),x+3,y+h-3,w-6,2)
            p(tint(k,1.10f),x+2,y+4,1,h-8)
        }
        fun seam(k:Color,x:Int,y:Int,w:Int){repeat(w/3){p(k,x+it*3,y,1,1)}}
        fun sparkle(x:Int,y:Int){p(white,x,y-2,1,5);p(white,x-2,y,5,1)}
        fun petal(x:Int,y:Int,k:Color){soft(rose,x-4,y-4,9,9);soft(k,x-3,y-3,7,7);p(tint(k,1.15f),x-2,y-2,2,2);p(gold,x,y,2,2)}
        if(shadow){soft(Color(0xFFE2D7C9),7,41,34,4);p(Color(0xFFD6C8B9),13,42,22,2)}
        when(product.id){
            "coffee","hot_coffee","flower_tea","cocoa" -> {
                // Mug handle is open, not an attached solid block.
                soft(ink,33,19,11,17);soft(c,34,20,9,15);soft(cream,35,23,6,9);p(Color(0xFFF6F0E8),36,24,4,7)
                soft(ink,9,14,28,26);soft(cream,10,15,26,24);p(c,11,22,24,13);p(tint(c,.82f),31,22,4,13)
                p(white,13,20,3,14);p(tint(c,1.15f),17,34,13,2)
                soft(ink,9,12,28,11);soft(cream,10,13,26,9);soft(tint(c,.69f),13,15,20,5)
                if(product.id=="coffee"||product.id=="hot_coffee"){p(cream,19,16,8,2);p(cream,21,18,4,2);p(cream,22,15,2,1)}
                if(product.id=="flower_tea"){p(leaf,20,16,6,2);p(leaf,23,15,2,4);p(pink,28,16,2,2)}
                if(product.id=="cocoa"){p(cream,17,14,4,3);p(cream,24,15,4,3)}
                p(Color(0xFFD9BEA5),19,7,2,3);p(Color(0xFFD9BEA5),17,4,2,3);p(Color(0xFFD9BEA5),27,5,2,4);p(Color(0xFFD9BEA5),29,2,2,3)
            }
            "tea","milk_tea","water" -> {
                val drink=if(product.id=="water") Color(0xFFB9D9DE) else c
                // Tall tapered glass in stepped pixels, with a translucent highlight.
                p(ink,12,13,25,3);p(ink,13,16,23,10);p(ink,14,26,21,10);p(ink,16,36,17,5)
                p(cream,14,16,21,5);p(drink,15,21,19,6);p(drink,16,27,17,9);p(drink,18,36,13,4)
                p(tint(drink,.83f),29,24,3,13);p(white,16,19,2,16);p(tint(drink,1.14f),20,23,3,3);p(tint(drink,1.14f),25,26,4,3)
                if(product.id=="milk_tea"){repeat(6){i->soft(Color(0xFF765447),18+i%3*4,32+i/3*4,3,3)}}
                if(product.id=="tea"){soft(gold,17,23,8,8);soft(cream,19,25,4,4);p(leaf,28,19,4,3)}
                if(product.id!="water"){p(ink,27,5,3,12);p(white,28,4,2,11);p(ink,12,11,25,3);p(cream,13,10,23,3)}
                else {soft(white,13,12,23,7);p(Color(0xFFA3C6CB),15,14,19,2)}
            }
            "cake" -> {
                soft(ink,6,24,36,14);soft(Color(0xFFE5B67D),7,24,34,13)
                p(cream,8,26,32,4);p(pink,8,31,32,3);p(white,9,35,30,1)
                soft(ink,6,17,36,12);soft(cream,7,18,34,10);p(white,10,19,27,3)
                repeat(5){i->p(white,9+i*6,25,3,4-i%2)}
                petal(24,16,pink);p(leaf,24,10,4,3);p(gold,14,22,2,2);p(gold,33,23,2,2)
                p(Color(0xFFC6AAA0),7,39,35,2)
            }
            "bread" -> {
                val crust=Color(0xFFB87948);val baked=Color(0xFFE1AC68)
                soft(ink,5,20,38,15);soft(crust,6,20,36,14)
                outlined(baked,12,15,24,19);outlined(gold,18,11,13,22)
                p(cream,21,15,3,10);p(cream,15,18,3,10);p(tint(baked,.84f),31,21,3,10)
                p(gold,8,24,5,4);p(gold,35,24,5,4);seam(cream,17,30,15)
            }
            "sandwich" -> {
                for(i in 0..14){val w=4+i*2;p(ink,24-w/2,10+i,w,1)}
                for(i in 0..12){val w=3+i*2;p(cream,24-w/2,12+i,w,1)}
                p(Color(0xFFC8A16D),8,25,32,3);p(leaf,7,28,34,3);p(Color(0xFFD98D83),9,31,30,3)
                p(gold,8,34,32,2);p(ink,9,36,30,2);p(cream,12,20,3,2);p(cream,27,18,3,2)
            }
            "biscuit" -> {
                outlined(gold,8,12,24,24);outlined(Color(0xFFD5A069),17,17,24,24)
                repeat(7){i->p(Color(0xFF99663F),21+i%3*6,21+i/3*6,2,2)}
                seam(cream,21,19,15);p(cream,19,23,2,7)
            }
            "flower" -> {
                p(leaf,23,13,2,20);p(leaf,15,17,3,14);p(leaf,30,16,3,15)
                soft(leaf,10,23,11,5);soft(leaf,27,24,11,5)
                petal(15,12,pink);petal(30,10,Color(0xFFE3B1A4));petal(24,19,Color(0xFFF0C8BD))
                for(i in 0..13){val w=25-i;p(ink,24-w/2,26+i,w,1);if(w>2)p(cream,25-w/2,26+i,w-2,1)}
                p(gold,17,34,14,3);p(rose,21,33,6,3)
            }
            "plush" -> {
                val fur=Color(0xFFD0A47D);outlined(fur,10,6,11,12);outlined(fur,27,6,11,12)
                soft(pink,13,9,5,6);soft(pink,30,9,5,6)
                outlined(fur,11,11,26,21);outlined(fur,15,28,18,13)
                outlined(fur,8,27,10,12);outlined(fur,30,27,10,12);soft(cream,16,30,16,9)
                p(ink,18,19,2,3);p(ink,28,19,2,3);soft(cream,19,23,11,7);p(ink,23,24,3,2)
                p(ink,24,26,1,2);p(pink,19,30,10,3);p(rose,23,30,3,5)
            }
            "book" -> {
                outlined(Color(0xFF8EAD96),10,5,29,36);p(cream,13,36,24,3)
                p(tint(leaf,.79f),12,7,3,29);p(gold,17,11,15,1);p(gold,17,14,11,1)
                soft(cream,20,19,10,9);p(leaf,24,20,2,7);p(leaf,21,24,8,2);p(pink,32,7,3,10);seam(white,16,38,19)
            }
            "shirt","hoodie","sweater","dress","coat" -> {
                val dark=tint(c,.80f)
                outlined(c,6,11,12,19);outlined(c,30,11,12,19)
                outlined(c,14,8,20,28);p(dark,16,30,16,4);p(tint(c,1.18f),16,17,2,12)
                if(product.id=="dress"){
                    for(i in 0..12){val w=21+i;p(ink,24-w/2,25+i,w,1);p(c,25-w/2,25+i,w-2,1)}
                    p(tint(c,.82f),10,37,28,2);repeat(7){i->p(pink,15+i%3*7,29+i/3*3,2,2);p(cream,16+i%3*7,28+i/3*3,1,1)}
                }else if(product.id=="hoodie"){outlined(dark,15,6,18,11);p(cream,20,16,1,9);p(cream,27,16,1,9);outlined(c,18,25,12,7)}
                else if(product.id=="sweater"){repeat(5){i->p(tint(c,1.13f),17+i*3,15,1,15)};seam(dark,17,32,15)}
                else {p(cream,15,9,8,4);p(cream,25,9,8,4);p(dark,23,13,2,20);repeat(4){i->p(ink,24,16+i*4,1,1)}}
            }
            "skirt","pants" -> {
                if(product.id=="skirt"){
                    for(i in 0..22){val w=18+i/2;p(ink,24-w/2,12+i,w,1);p(c,25-w/2,12+i,w-2,1)}
                    p(tint(c,.78f),15,8,18,5);p(tint(c,.77f),11,35,26,3);repeat(5){i->p(tint(c,.82f),14+i*5,17,1,17)}
                }else{outlined(c,10,7,28,13);outlined(c,10,17,13,23);outlined(c,25,17,13,23);p(tint(c,1.15f),13,19,2,17);p(tint(c,.77f),35,19,2,17);p(gold,23,9,2,2);p(ink,23,12,1,7)}
            }
            "shoes","boots","slippers" -> {
                val top=if(product.id=="boots")10 else 20
                outlined(c,7,top,13,34-top);outlined(c,26,top,13,34-top)
                outlined(c,5,28,17,12);outlined(c,24,28,17,12)
                p(cream,7,36,13,2);p(cream,26,36,13,2)
                repeat(3){i->p(tint(c,.76f),10,25+i*2,7,1);p(tint(c,.76f),29,25+i*2,7,1)}
            }
            "hat" -> {outlined(c,10,11,28,21);p(ink,6,29,36,5);p(tint(c,.80f),7,29,34,3);p(tint(c,1.15f),14,14,16,2);p(ink,24,8,2,4);p(gold,31,24,4,3)}
            "bow" -> {outlined(c,5,13,16,18);outlined(c,27,13,16,18);outlined(tint(c,.88f),19,18,10,10);p(rose,12,29,5,8);p(rose,31,29,5,8);p(cream,9,16,7,2);p(cream,31,16,7,2)}
            "clip" -> {p(ink,8,24,32,5);p(gold,9,25,30,3);p(ink,21,9,6,27);p(ink,12,20,24,6);p(c,22,10,4,24);p(c,13,21,22,4);p(c,17,16,14,14);sparkle(22,17)}
            "glasses" -> {outlined(cream,3,15,19,17);outlined(cream,26,15,19,17);soft(Color(0xFFDCE8E1),6,18,13,11);soft(Color(0xFFDCE8E1),29,18,13,11);p(ink,21,20,6,3);p(white,8,19,7,1);p(white,31,19,7,1)}
            "scarf" -> {outlined(c,7,9,34,13);outlined(c,25,19,13,21);p(tint(c,.78f),27,21,2,15);repeat(4){i->p(cream,8+i*8,15,2,5)};repeat(4){i->p(tint(c,.78f),26+i*3,39,1,4)}}
            "bag","handbag" -> {outlined(tint(c,.76f),13,7,22,18);soft(Color(0xFFF6F0E8),17,10,14,13);outlined(c,6,18,36,23);p(tint(c,.82f),8,33,32,4);outlined(tint(c,1.12f),14,26,20,11);p(gold,22,23,4,4);seam(cream,10,39,29)}
            else -> {outlined(c,9,10,30,30);p(cream,12,13,24,3);p(gold,21,10,6,29);p(gold,10,23,28,5)}
        }
    }
}
