package com.jiacimu.lulu

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.jiacimu.lulu.data.DigitalFurnitureKind
import com.jiacimu.lulu.data.DigitalWorldEconomy

/** Hand-drawn, orthographic pixel furniture. The visible footprint remains the actual collision box. */
internal fun DrawScope.drawCozyPixelFurniture(prop: DigitalRoomProp, base: Color): Boolean {
    val kind = prop.style.kind
    if (prop.style.pattern.startsWith("gift_")) {
        val b=prop.bounds
        val sku=when(prop.style.pattern){"gift_flower"->"鲜花";"gift_plush"->"毛绒玩偶";else->"纪念手账"}
        DigitalWorldEconomy.byName(sku)?.let { product ->
            val edge=minOf(b.width,b.height)*1.24f
            drawWorldItemSprite(product,Offset(b.center.x-edge/2,b.bottom-edge),edge,shadow=false)
        }
        return true
    }
    val b = prop.bounds
    val line = Color(0xFF72564E)
    val wood = if(prop.style.colorKey in setOf("walnut","black","navy")) Color(0xFF96735C) else Color(0xFFAE815F)
    val lightWood = if(prop.style.colorKey=="walnut") Color(0xFFB68B69) else Color(0xFFDDB58B)
    fun shade(c: Color, k: Float) = c.copy(red=(c.red*k).coerceIn(0f,1f),green=(c.green*k).coerceIn(0f,1f),blue=(c.blue*k).coerceIn(0f,1f))
    val fabric = base.copy(red=(base.red*.75f+.23f).coerceAtMost(1f),green=(base.green*.75f+.20f).coerceAtMost(1f),blue=(base.blue*.75f+.16f).coerceAtMost(1f))
    val deep = shade(fabric,.76f); val pale = shade(fabric,1.16f)
    drawRect(Color(0xFF755B44).copy(alpha=.14f), Offset(b.left+3f,b.bottom-b.height*.12f),Size(b.width-6f,b.height*.16f))
    withTransform({ translate(b.left,b.top); scale(b.width/48f,b.height/32f,pivot=Offset.Zero) }) {
        fun px(c: Color,x:Int,y:Int,w:Int,h:Int) { if(w>0&&h>0)drawRect(c,Offset(x.toFloat(),y.toFloat()),Size(w.toFloat(),h.toFloat())) }
        fun soft(c:Color,x:Int,y:Int,w:Int,h:Int){
            if(w<5||h<5){if(w>0&&h>0)px(c,x,y,w,h);return}
            px(c,x+2,y,w-4,h);px(c,x,y+2,w,h-4);px(c,x+1,y+1,w-2,h-2)
        }
        fun box(c:Color,x:Int,y:Int,w:Int,h:Int) {
            if(w<3||h<3){if(w>0&&h>0)px(c,x,y,w,h);return}
            soft(line,x,y,w,h);soft(c,x+1,y+1,w-2,h-2)
            px(shade(c,1.15f),x+2,y+1,w-4,1);px(shade(c,.81f),x+2,y+h-2,w-4,1)
            if(h>7&&w>5)px(shade(c,1.08f),x+2,y+3,1,h-6)
        }
        fun pixelOval(c:Color,x:Int,y:Int,w:Int,h:Int){
            for(row in 0 until h){
                val v=(row+.5f-h/2f)/(h/2f)
                val half=(w/2f*kotlin.math.sqrt((1f-v*v).coerceAtLeast(0f))).toInt()
                if(half>0)px(c,x+w/2-half,y+row,half*2,1)
            }
        }
        fun grain(x:Int,y:Int,w:Int,h:Int){
            repeat(7){i->val gy=y+2+(i*7)%maxOf(1,h-3);val gx=x+2+(i*11)%maxOf(1,w-9);px(shade(lightWood,if(i%2==0)1.12f else .92f),gx,gy,minOf(8,w-(gx-x)-1).coerceAtLeast(1),1)}
        }
        fun stitches(x:Int,y:Int,w:Int){repeat(w/3){i->px(shade(fabric,.88f),x+i*3,y,1,1)}}
        fun pillow(x:Int,y:Int,w:Int,h:Int,c:Color){
            box(c,x,y,w,h);px(shade(c,.82f),x+w-2,y+2,1,h-4)
            px(shade(c,1.14f),x+3,y+2,w-6,1)
        }
        when(kind) {
            DigitalFurnitureKind.RUG -> {
                val edge=shade(fabric,.72f)
                if(prop.style.pattern in setOf("round","cloud","oval")) {
                    pixelOval(edge,1,1,46,30);pixelOval(pale,3,3,42,26);pixelOval(fabric,5,5,38,22)
                    pixelOval(pale,11,9,26,14);pixelOval(fabric,13,10,22,12)
                    repeat(8){i->px(shade(fabric,1.12f),11+i*3,14+i%3,1,1)}
                } else {
                    box(edge,1,2,46,28);box(fabric,3,4,42,24)
                    repeat(10){i->px(pale,4+i*4,0,2,2);px(pale,4+i*4,30,2,2)}
                    if(prop.style.pattern=="check"){repeat(5){i->px(pale,5+i*8,5,2,22)};repeat(3){i->px(pale,4,6+i*7,40,2)}}
                    else {repeat(4){i->px(pale,4,6+i*6,40,1)};px(edge,5,5,1,22);px(edge,42,5,1,22)}
                }
            }
            DigitalFurnitureKind.PLANT -> {
                val green=Color(0xFF729676);val bright=Color(0xFFA3BD87)
                box(wood,13,20,22,11);px(lightWood,15,22,18,6);px(Color(0xFF765945),14,20,20,3)
                px(green,22,-14,3,36);px(green,11,-6,12,3);px(green,25,3,13,3)
                fun leaf(x:Int,y:Int,w:Int,h:Int){px(green,x+2,y,w-4,h);px(green,x,y+2,w,h-4);px(bright,x+2,y+2,w-5,2)}
                leaf(15,-19,17,12);leaf(3,-11,17,13);leaf(27,-6,18,12);leaf(7,4,16,13);leaf(25,9,15,10)
            }
            DigitalFurnitureKind.FLOOR_LAMP,DigitalFurnitureKind.TABLE_LAMP -> {
                val top=if(kind==DigitalFurnitureKind.FLOOR_LAMP)-36 else -10
                box(wood,12,26,24,5);px(line,22,top+15,4,27-top);px(lightWood,23,top+15,2,25-top)
                px(line,13,top,22,4);px(line,9,top+4,30,12);px(line,6,top+16,36,4)
                px(Color(0xFFF5DCAD),14,top+1,20,4);px(Color(0xFFFFEBC5),10,top+5,28,11);px(Color(0xFFDBB882),7,top+17,34,2)
                px(Color(0xFFFFF8D9),15,top+5,2,11);px(Color(0xFFF2D5A0),31,top+5,2,11)
            }
            DigitalFurnitureKind.MIRROR -> {
                box(wood,8,-7,32,38);box(Color(0xFFB2D0CD),11,-4,26,32)
                px(Color(0xFFF1F4EB),14,0,2,18);px(Color(0xFFE1EAE2),17,2,2,12);px(Color(0xFF92B4B2),13,25,22,2)
            }
            DigitalFurnitureKind.WALL_ART -> {
                box(wood,2,0,44,31);box(Color(0xFFF7EBDD),5,3,38,25)
                px(Color(0xFFA9C9C2),8,6,32,18);px(Color(0xFFF2D4A5),29,8,5,5)
                px(Color(0xFF9DB28A),8,19,32,5);px(Color(0xFF77977D),10,15,12,7);px(Color(0xFF77977D),22,13,10,8)
                px(Color(0xFF526F62),12,18,2,6);px(Color(0xFF526F62),30,17,2,7)
            }
            DigitalFurnitureKind.CLOCK -> {
                pixelOval(line,8,0,32,32);pixelOval(lightWood,10,2,28,28);pixelOval(Color(0xFFFFF4E1),12,4,24,24)
                px(line,23,6,2,3);px(line,23,23,2,3);px(line,14,15,3,2);px(line,31,15,3,2)
                px(line,23,11,2,7);px(line,24,16,7,2);px(Color(0xFFC28F73),23,15,2,2)
            }
            DigitalFurnitureKind.CUSHION -> {
                box(deep,5,5,38,24);box(fabric,8,4,32,24);px(pale,10,7,28,2);px(pale,10,9,2,14)
                if(prop.style.pattern=="check") {repeat(4){i->px(pale,11+i*7,9,1,15)};repeat(3){i->px(pale,10,10+i*5,28,1)}}
                else {px(pale,22,12,4,9);px(pale,19,15,10,3)}
            }
            DigitalFurnitureKind.BASKET -> {
                box(wood,4,7,40,24);box(lightWood,5,6,38,22);box(Color(0xFF89664F),8,7,32,6)
                repeat(6){i->px(wood,7+i*6,14,2,13)};repeat(3){i->px(wood,6,16+i*4,36,1)}
                px(lightWood,14,0,20,3);px(wood,12,2,3,8);px(wood,33,2,3,8)
            }
            DigitalFurnitureKind.DECOR -> {
                when(prop.style.pattern){
                    "record" -> {box(wood,3,6,42,25);pixelOval(Color(0xFF48454A),7,9,24,17);pixelOval(Color(0xFF646268),9,11,20,13);pixelOval(Color(0xFFD3A98D),15,14,8,6);px(line,36,9,2,12);px(line,31,20,7,2)}
                    "candle" -> {box(Color(0xFFEAD9C4),9,13,12,17);box(Color(0xFFD6B6A5),27,8,12,22);px(Color(0xFFE9B96C),14,6,3,6);px(Color(0xFFF6D79A),32,0,3,7)}
                    "musicbox" -> {box(wood,5,9,38,21);box(lightWood,5,0,38,11);px(Color(0xFFC3A274),22,18,5,3);px(line,40,17,6,2)}
                    else -> {box(fabric,8,10,32,20);box(pale,10,5,28,10);px(Color(0xFFF7E8CC),22,6,4,23);px(Color(0xFFF7E8CC),8,12,32,3)}
                }
            }
            DigitalFurnitureKind.SOFA -> {
                if(prop.rotation%180!=0){
                    box(deep,0,0,15,31);box(pale,2,2,11,27);box(fabric,13,2,32,28)
                    box(deep,10,0,37,6);box(deep,10,26,37,6);box(pale,15,7,28,9);box(fabric,15,17,28,8)
                    box(Color(0xFFF3DCC6),12,8,12,7);box(Color(0xFFB4C1A3),12,18,12,7)
                    return@withTransform
                }
                px(line,3,27,5,4);px(wood,4,27,3,3);px(line,40,27,5,4);px(wood,41,27,3,3)
                box(deep,2,-6,44,22);box(fabric,4,-5,40,16)
                val n=if(prop.style.pattern=="modular") 3 else 2
                repeat(n) { i -> val w=36/n;box(pale,6+i*w,-3,w,14);box(fabric,6+i*w,10,w,14);px(shade(fabric,1.18f),8+i*w,12,w-4,1) }
                box(deep,0,7,8,20);box(deep,40,7,8,20);box(fabric,6,23,36,5)
                pillow(9,1,10,10,Color(0xFFF3DCC6));pillow(30,1,9,10,Color(0xFFB4C1A3));stitches(8,25,33)
                px(Color(0xFFC99589),13,4,1,3);px(Color(0xFFC99589),12,5,3,1)
            }
            DigitalFurnitureKind.BED -> {
                if(prop.rotation%180!=0){
                    box(wood,1,0,46,31);box(lightWood,0,-4,10,35);box(Color(0xFFFFF1DF),8,2,36,26)
                    box(Color(0xFFFFF9ED),9,4,12,10);box(Color(0xFFFFF9ED),9,17,12,9)
                    box(fabric,23,2,21,26);px(pale,24,4,2,22);if(prop.style.pattern in setOf("stripe","check"))repeat(4){i->px(pale,27,5+i*5,15,1)}
                    px(wood,3,29,42,2);return@withTransform
                }
                box(wood,1,-5,46,36);box(lightWood,2,-6,44,8);box(Color(0xFFFFF1DF),3,2,42,25)
                pillow(6,4,16,9,Color(0xFFFFF9ED));pillow(26,4,16,9,Color(0xFFFFF9ED))
                box(fabric,3,14,42,15);px(pale,5,15,38,2);stitches(5,27,38)
                repeat(5){i->px(shade(fabric,1.06f),7+i*7,17+i%3,2,5)}
                if(prop.style.pattern in setOf("stripe","check")) repeat(5){px(pale,7+it*7,18,1,8)}
                if(prop.style.pattern=="check") {px(pale,5,21,38,1);px(pale,5,25,38,1)}
                px(wood,3,29,42,2);px(line,3,31,4,2);px(line,41,31,4,2)
                if(prop.style.pattern=="canopy"){px(wood,2,-17,2,48);px(wood,44,-17,2,48);px(lightWood,2,-17,44,3)}
            }
            DigitalFurnitureKind.SHELF,DigitalFurnitureKind.CABINET -> {
                if(kind==DigitalFurnitureKind.CABINET && prop.style.pattern=="tall") {
                    box(wood,2,-30,44,60);box(lightWood,4,-28,40,55)
                    box(shade(lightWood,1.09f),6,-24,17,43);box(shade(lightWood,1.04f),25,-24,17,43)
                    grain(7,-22,15,38);grain(26,-22,15,38);px(line,20,-5,2,7);px(line,26,-5,2,7)
                    box(fabric,6,20,36,7);px(wood,20,23,8,1);px(line,5,29,5,3);px(line,38,29,5,3)
                    return@withTransform
                }
                box(wood,1,-22,46,52);box(lightWood,3,-20,42,46)
                repeat(3) { row -> val y=-17+row*14; box(shade(wood,.82f),5,y,38,13)
                    if(kind==DigitalFurnitureKind.SHELF) repeat(7){i->val c=listOf(Color(0xFF9CBAAA),Color(0xFFCA9292),Color(0xFFE8C58D),Color(0xFF899AB3))[(row+i)%4]; px(c,7+i*5,y+2+i%3,4,9-i%3);px(shade(c,1.2f),7+i*5,y+3+i%3,1,6)}
                    else {box(fabric,6,y+1,18,11);box(fabric,24,y+1,18,11);px(line,20,y+6,2,1);px(line,26,y+6,2,1);px(pale,8,y+3,13,1);px(pale,26,y+3,13,1)}
                };px(lightWood,2,28,44,2)
            }
            DigitalFurnitureKind.TV -> {
                box(wood,3,13,42,17);box(lightWood,5,15,18,11);box(lightWood,25,15,18,11)
                box(Color(0xFF52575D),1,-14,46,28);px(Color(0xFF7F9A99),4,-11,40,22);px(Color(0xFFC7D9D1),6,-9,16,1);px(Color(0xFF4C716F),5,8,38,2);px(line,20,12,8,3)
            }
            DigitalFurnitureKind.CHAIR -> {
                if(prop.rotation%180!=0){box(wood,3,-7,12,31);box(fabric,5,-5,8,25);box(pale,13,11,29,16);px(wood,15,25,3,6);px(wood,37,25,3,6);return@withTransform}
                box(wood,9,-10,30,25);box(fabric,11,-7,26,17);box(wood,7,10,34,17);box(pale,9,12,30,12)
                px(line,9,25,4,6);px(wood,10,25,2,5);px(line,35,25,4,6);px(wood,36,25,2,5)
            }
            else -> {
                px(line,4,17,4,14);px(wood,5,18,2,12);px(line,40,17,4,14);px(wood,41,18,2,12)
                box(wood,1,0,46,23);box(lightWood,2,0,44,19);px(Color(0xFFEBD0A8),5,3,38,1)
                grain(4,3,40,17);px(shade(lightWood,.85f),3,20,42,2)
                if(kind==DigitalFurnitureKind.NIGHTSTAND||kind==DigitalFurnitureKind.DESK){box(fabric,4,19,15,10);px(line,10,23,3,1)}
                if(kind==DigitalFurnitureKind.COFFEE_TABLE && prop.style.pattern.contains("round")){pixelOval(line,0,0,48,22);pixelOval(lightWood,2,1,44,19);pixelOval(shade(lightWood,1.1f),5,3,38,15)}
                if(prop.style.pattern in setOf("glass","round_glass")){box(Color(0xFFABCAC1),3,1,42,16);px(Color(0xFFE5F0E8),6,4,15,1)}
            }
        }
    }
    return true
}
