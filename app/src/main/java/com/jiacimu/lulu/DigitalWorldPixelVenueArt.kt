package com.jiacimu.lulu

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.jiacimu.lulu.data.DigitalWorldEconomy
import com.jiacimu.lulu.data.DigitalWorldPublicPlaces

/** Original grid-painted venue scenery, sharing the actual item sprite library. */
internal fun DrawScope.drawPixelVenue(code:String,phase:Float) {
    fun p(c:Long,x:Int,y:Int,w:Int,h:Int) { if(w>0&&h>0) drawRect(Color(c),Offset(x.toFloat(),y.toFloat()),Size(w.toFloat(),h.toFloat())) }
    fun step(c:Long,x:Int,y:Int,w:Int,h:Int) {
        p(c,x+8,y,w-16,h);p(c,x,y+8,w,h-16);p(c,x+4,y+4,w-8,h-8)
    }
    fun shadow(x:Int,y:Int,w:Int,h:Int)=step(0x33705A49,x+8,y+12,w,h)
    fun sprite(id:String,x:Int,y:Int,s:Int) {
        DigitalWorldEconomy.products.firstOrNull{it.id==id}?.let{drawWorldItemSprite(it,Offset(x.toFloat(),y.toFloat()),s.toFloat(),shadow=false)}
    }
    fun plant(x:Int,y:Int) {
        shadow(x,y+66,72,20)
        step(0xFF77584B,x+12,y+44,48,40);p(0xFFBD8D72,x+16,y+48,40,32);p(0xFFE3B39B,x+16,y+48,8,28)
        p(0xFF617B59,x+32,y+8,8,44)
        step(0xFF7C9C70,x,y+12,36,28);step(0xFF537C63,x+36,y,36,36);step(0xFFA9BE83,x+16,y-12,36,32)
        p(0xFFC8D39E,x+20,y-8,16,8);p(0xFF90AD77,x+40,y+4,16,8)
    }
    fun table(x:Int,y:Int) {
        shadow(x,y+56,150,40);p(0xFF79594B,x+24,y+36,12,52);p(0xFF79594B,x+112,y+36,12,52)
        step(0xFF8C6652,x,y,152,56);step(0xFFCC9F78,x+4,y+4,144,40);p(0xFFE5BE95,x+12,y+8,124,8)
        sprite("coffee",x+42,y-10,44);sprite("cake",x+88,y-4,36)
        for(dx in listOf(-56,164)){step(0xFF6B564D,x+dx,y+24,48,64);step(0xFFC49A85,x+dx+4,y+28,40,44);p(0xFFE3C1A8,x+dx+8,y+32,32,8)}
    }
    fun shelf(x:Int,y:Int,ids:List<String>) {
        shadow(x,y+112,240,32);p(0xFF795C50,x,y,240,132);p(0xFFF2DEC7,x+12,y+12,216,112)
        ids.take(6).forEachIndexed{i,id->sprite(id,x+18+(i%3)*72,y+8+(i/3)*56,52)}
        p(0xFFBB8F70,x+8,y+64,224,8);p(0xFFBB8F70,x+8,y+120,224,12);p(0xFFE8BD93,x+8,y+4,224,8)
    }
    fun counter(x:Int,y:Int,ids:List<String>) {
        shadow(x,y+92,360,36);step(0xFF795A4F,x,y,360,112);p(0xFFAB816B,x+8,y+44,344,60)
        repeat(5){i->p(0xFFCFAB8B,x+16+i*68,y+52,56,44);p(0xFFB88B70,x+16+i*68,y+88,56,8)}
        step(0xFFDDC4A4,x-8,y-4,376,52);p(0xFFFFE4C3,x+4,y+4,352,8)
        ids.take(5).forEachIndexed{i,id->sprite(id,x+20+i*66,y-12,56)}
    }
    fun window(x:Int,y:Int) {
        p(0xFF8D7365,x,y,296,128);p(0xFFE8D7C3,x+8,y+8,280,112);p(0xFFAAC8C6,x+16,y+16,264,96)
        p(0xFFCCDEDA,x+20,y+20,252,24)
        for(i in 0..4){val ht=24+(i*19)%48;p(0xFF7F9F98,x+20+i*48,y+108-ht,36,ht)}
        p(0xFF8D7365,x+144,y+12,8,104);p(0xFF8D7365,x+12,y+60,272,8)
        p(0xFFE4BD9A,x-8,y+120,312,12)
    }
    val arcade=code==DigitalWorldPublicPlaces.GAME_HALL
    val outside=code==DigitalWorldPublicPlaces.COURTYARD
    p(if(outside)0xFFC5DFAC else if(arcade)0xFFB5C6DF else 0xFFF2DFC4,0,0,1600,1000)
    if(outside){
        for(y in 0..15)for(x in 0..25)if((x*13+y*7)%9==0)p(0xFF9EB78A,x*64,y*64,24,12)
        for(y in 0..12){val x=560+(y%4)*20;p(0xFFE0C9A8,x-120,160+y*64,260,64)}
        step(0xFF709F9F,920,544,440,288);step(0xFFA9D1CB,936,560,408,256)
        repeat(8){i->p(0xFFD7E8D5,964+(i*49)%320,596+(i*73)%184,40,4)}
        for(x in listOf(100,250,1350,1450))for(y in listOf(180,460,760)){
            p(0xFF896B53,x+36,y+64,24,64);step(0xFF6B916C,x,y,100,84);step(0xFF91B17D,x+12,y-12,76,68)
        }
        shadow(620,740,160,40);p(0xFF765D50,636,728,12,60);p(0xFF765D50,756,728,12,60);p(0xFFBC9674,620,720,160,36);p(0xFFDBB792,620,720,160,8)
        repeat(5){i->plant(1190+(i%3)*80,300+(i/3)*88)}
    }else{
        for(y in 256..960 step 48)for(x in 48..1536 step 96) {
            p(if(arcade) {if((x/96+y/48)%2==0)0xFFD1DCEF else 0xFFC4D3E9} else {if((x/96+y/48)%2==0)0xFFF6DFBE else 0xFFF0D6B3},x,y,94,46)
        }
        p(if(arcade)0xFF32394B else 0xFFD6B89E,48,56,1504,196)
        p(if(arcade)0xFF8798AC else 0xFFFAE8D1,48,56,1504,8)
        p(if(arcade)0xFF2E374A else 0xFFB18A70,48,240,1504,16)
        drawDigitalCutawayEdges(48f,56f,1552f,256f,992f,Color(if(arcade)0xFFE4EAF8 else 0xFFFFEED9),Color(if(arcade)0xFFA7BAD9 else 0xFFE0BFA0),Color(if(arcade)0xFF8198BC else 0xFFB59073))
        window(116,88);window(450,88)
        if(arcade) {
            fun machine(x:Int,y:Int,i:Int){
                shadow(x,y+108,132,32);step(0xFF303849,x,y,132,148);step(if(i%2==0)0xFF8CAAA1 else 0xFFC19BAD,x+8,y+8,116,132)
                p(0xFF384757,x+20,y+24,92,64);p(0xFF9DE0D4,x+28,y+32,76,48)
                repeat(4){j->p(0xFF557E89,x+32+j*16,y+40+(j%2)*16,12,12)}
                p(0xFF544C62,x+16,y+96,100,24);p(0xFFF6C6AD,x+28,y+100,12,12);p(0xFFF3DE9A,x+84,y+100,12,12)
                p(0xFF526170,x+24,y+128,84,8)
            }
            repeat(3){i->machine(190+i*144,310,i);machine(1030+i*144,310,i+1)}
            p(0xFF333C4E,690,108,220,116);p(0xFFBCCBD6,702,120,196,92)
            repeat(4){i->p(0xFF738B9D,718,136+i*16,156-i*16,8)}
            step(0xFFB5C5BD,606,624,388,152);step(0xFF899F97,614,632,372,136)
            table(724,664)
        }else if(code==DigitalWorldPublicPlaces.SHOP){
            shelf(260,320,listOf("shirt","sweater","dress","hat","bow","glasses"));shelf(560,320,listOf("bag","handbag","shoes","boots","scarf","clip"))
            shelf(260,540,listOf("tea","milk_tea","coffee","bread","cake","plush"));shelf(560,540,listOf("flower","book","coat","slippers","hoodie","pants"))
            counter(990,330,listOf("book","flower","tea","plush"));plant(1370,720)
        }else{
            counter(990,330,listOf("coffee","tea","cake","bread","milk_tea"))
            shelf(1040,164,listOf("coffee","tea","milk_tea","cake","bread","coffee"))
            table(340,440);table(680,620);table(360,750)
            plant(1300,710);plant(105,690)
        }
        p(0xFFBD9B81,728,948,144,44);p(0xFFE7D2B7,736,952,128,12)
    }
    // A tiny warm/cool time-of-day tint, not a gradient replacing the pixel art.
    drawRect(Color(0xFF554666).copy(alpha=(1f-phase.coerceIn(0f,1f))*.018f),Offset.Zero,Size(1600f,1000f))
}
