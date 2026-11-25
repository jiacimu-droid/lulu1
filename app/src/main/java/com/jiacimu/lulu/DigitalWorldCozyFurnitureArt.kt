package com.jiacimu.lulu

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.jiacimu.lulu.data.DigitalFurnitureKind

/** Hand-drawn, orthographic pixel furniture. The visible footprint remains the actual collision box. */
internal fun DrawScope.drawCozyPixelFurniture(prop: DigitalRoomProp, base: Color): Boolean {
    val kind = prop.style.kind
    if (prop.style.pattern.startsWith("gift_")) {
        val b = prop.bounds
        withTransform({ translate(b.left,b.top); scale(b.width/24f,b.height/24f,pivot=Offset.Zero) }) {
            fun px(c:Color,x:Int,y:Int,w:Int,h:Int) { drawRect(c,Offset(x.toFloat(),y.toFloat()),Size(w.toFloat(),h.toFloat())) }
            val ink=Color(0xFF77564C); val cream=Color(0xFFF4D8B8);val rose=Color(0xFFD88FA1);val green=Color(0xFF789B78)
            when(prop.style.pattern) {
                "gift_flower" -> {px(ink,7,12,10,10);px(Color(0xFFE9C9A8),8,13,8,8);px(green,11,3,2,12);px(green,6,7,6,2);px(green,13,6,5,2);px(rose,4,1,7,7);px(rose,13,0,7,7);px(Color(0xFFF4D595),6,3,3,3);px(Color(0xFFF4D595),15,2,3,3)}
                "gift_plush" -> {px(ink,3,2,6,6);px(ink,15,2,6,6);px(ink,5,5,14,11);px(cream,6,6,12,9);px(ink,7,14,10,9);px(cream,8,15,8,7);px(cream,4,16,4,5);px(cream,16,16,4,5);px(ink,8,8,2,2);px(ink,14,8,2,2);px(rose,10,14,4,2);px(ink,11,11,2,1)}
                else -> {px(ink,4,2,16,20);px(green,5,3,14,17);px(cream,7,19,12,2);px(Color(0xFFF3D4A5),8,7,8,1);px(Color(0xFFF3D4A5),8,9,5,1);px(rose,15,2,2,7)}
            }
        }; return true
    }
    val b = prop.bounds
    val line = Color(0xFF6E554C)
    val wood = if(prop.style.colorKey in setOf("walnut","black","navy")) Color(0xFF96735C) else Color(0xFFAE815F)
    val lightWood = if(prop.style.colorKey=="walnut") Color(0xFFB68B69) else Color(0xFFDDB58B)
    fun shade(c: Color, k: Float) = c.copy(red=(c.red*k).coerceIn(0f,1f),green=(c.green*k).coerceIn(0f,1f),blue=(c.blue*k).coerceIn(0f,1f))
    val fabric = base.copy(red=(base.red*.75f+.23f).coerceAtMost(1f),green=(base.green*.75f+.20f).coerceAtMost(1f),blue=(base.blue*.75f+.16f).coerceAtMost(1f))
    val deep = shade(fabric,.76f); val pale = shade(fabric,1.16f)
    drawOval(Color(0xFF755B44).copy(alpha=.19f), Offset(b.left-5f,b.bottom-b.height*.16f),Size(b.width+10f,b.height*.23f))
    withTransform({ translate(b.left,b.top); scale(b.width/48f,b.height/32f,pivot=Offset.Zero) }) {
        fun px(c: Color,x:Int,y:Int,w:Int,h:Int) { drawRect(c,Offset(x.toFloat(),y.toFloat()),Size(w.toFloat(),h.toFloat())) }
        fun box(c:Color,x:Int,y:Int,w:Int,h:Int) { px(line,x,y,w,h); px(c,x+1,y+1,w-2,h-2); px(shade(c,1.12f),x+1,y+1,w-2,1); px(shade(c,.80f),x+1,y+h-2,w-2,1) }
        when(kind) {
            DigitalFurnitureKind.RUG -> {
                val edge=shade(fabric,.72f)
                if(prop.style.pattern in setOf("round","cloud","oval")) {
                    drawOval(edge,Offset(1f,1f),Size(46f,30f));drawOval(pale,Offset(3f,3f),Size(42f,26f));drawOval(fabric,Offset(5f,5f),Size(38f,22f))
                    drawOval(pale,Offset(11f,9f),Size(26f,14f),style=androidx.compose.ui.graphics.drawscope.Stroke(1f))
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
                drawOval(line,Offset(8f,0f),Size(32f,32f));drawOval(lightWood,Offset(10f,2f),Size(28f,28f));drawOval(Color(0xFFFFF4E1),Offset(12f,4f),Size(24f,24f))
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
                    "record" -> {box(wood,3,6,42,25);drawOval(Color(0xFF48454A),Offset(7f,9f),Size(24f,17f));drawOval(Color(0xFFD3A98D),Offset(15f,14f),Size(8f,6f));px(line,36,9,2,12);px(line,31,20,7,2)}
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
                box(Color(0xFFF3DCC6),9,1,9,9);box(Color(0xFFB4C1A3),30,1,9,9)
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
                box(Color(0xFFFFF9ED),6,4,16,8);box(Color(0xFFFFF9ED),26,4,16,8)
                box(fabric,3,14,42,15);px(pale,5,15,38,2)
                if(prop.style.pattern in setOf("stripe","check")) repeat(5){px(pale,7+it*7,18,1,8)}
                if(prop.style.pattern=="check") {px(pale,5,21,38,1);px(pale,5,25,38,1)}
                px(wood,3,29,42,2);px(line,3,31,4,2);px(line,41,31,4,2)
                if(prop.style.pattern=="canopy"){px(wood,2,-17,2,48);px(wood,44,-17,2,48);px(lightWood,2,-17,44,3)}
            }
            DigitalFurnitureKind.SHELF,DigitalFurnitureKind.CABINET -> {
                box(wood,1,-22,46,52);box(lightWood,3,-20,42,46)
                repeat(3) { row -> val y=-17+row*14; box(shade(wood,.82f),5,y,38,13)
                    if(kind==DigitalFurnitureKind.SHELF) repeat(7){i->val c=listOf(Color(0xFF9CBAAA),Color(0xFFCA9292),Color(0xFFE8C58D),Color(0xFF899AB3))[(row+i)%4]; px(c,7+i*5,y+2+i%3,4,9-i%3);px(shade(c,1.2f),7+i*5,y+3+i%3,1,6)}
                    else {box(fabric,6,y+1,18,11);box(fabric,24,y+1,18,11);px(line,21,y+6,2,1);px(line,25,y+6,2,1)}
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
                repeat(3){px(shade(lightWood,.92f),6,6+it*4,35,1)}
                if(kind==DigitalFurnitureKind.NIGHTSTAND||kind==DigitalFurnitureKind.DESK){box(fabric,4,19,15,10);px(line,10,23,3,1)}
                if(prop.style.pattern in setOf("glass","round_glass")){box(Color(0xFFABCAC1),3,1,42,16);px(Color(0xFFE5F0E8),6,4,15,1)}
            }
        }
    }
    return true
}
