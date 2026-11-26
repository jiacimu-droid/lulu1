package com.jiacimu.lulu.games

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.jiacimu.lulu.ResidentPose
import com.jiacimu.lulu.data.DigitalWorldEconomy
import com.jiacimu.lulu.drawWorldItemSprite
import kotlin.math.abs

internal enum class WorldFacing { FRONT, BACK, LEFT, RIGHT }
internal fun worldFacing(dx:Float,dy:Float,previous:WorldFacing=WorldFacing.FRONT):WorldFacing =
    if(abs(dx)+abs(dy)<.04f) previous else if(abs(dx)>abs(dy)) {
        if(dx<0) WorldFacing.LEFT else WorldFacing.RIGHT
    } else if(dy<0) WorldFacing.BACK else WorldFacing.FRONT

/** A 40x58 cell, roughly three-and-a-half-head full body, not an avatar pasted on a torso.
 * Outfits remain independent owned layers. All four views have their own silhouette and eyes. */
internal fun DrawScope.drawWorldPixelPerson(identity: String, coat: Color,
    appearance: SkyfallLedger.WorldAppearance, walk: Float, pose: ResidentPose,
    player: Boolean = false, sip: Boolean = false, direction:WorldFacing=WorldFacing.FRONT) {
    val seed=identity.hashCode() and Int.MAX_VALUE
    val ink=Color(0xFF51424A)
    val hairStyle=appearance.hairStyle.takeIf{it in 0..7} ?: (seed/3)%4
    val faceStyle=appearance.faceStyle.takeIf{it in 0..4} ?: 0
    val hair=listOf(Color(0xFF473740),Color(0xFF78513E),Color(0xFFAB815F),Color(0xFF384B60),Color(0xFFCEA981))[appearance.hairColor.takeIf{it in 0..4} ?: seed%5]
    val skin=listOf(Color(0xFFF5D6BA),Color(0xFFE6BB9B),Color(0xFFD49C7F),Color(0xFFF1C2A6))[appearance.skinTone.takeIf{it in 0..3} ?: (seed/7)%4]
    fun shade(c:Color,f:Float)=c.copy(red=(c.red*f).coerceIn(0f,1f),green=(c.green*f).coerceIn(0f,1f),blue=(c.blue*f).coerceIn(0f,1f))
    fun part(slot:String)=DigitalWorldEconomy.byName(appearance.clothes[slot].orEmpty())
    fun tint(slot:String,fallback:Color)=part(slot)?.let{Color(it.tint)} ?: fallback
    fun p(c:Color,x:Int,y:Int,w:Int,h:Int){if(w>0&&h>0)drawRect(c,Offset(x.toFloat(),y.toFloat()),Size(w.toFloat(),h.toFloat()))}
    fun stepped(c:Color,x:Int,y:Int,w:Int,h:Int){
        if(w<5||h<5){p(c,x,y,w,h);return}
        p(c,x+2,y,w-4,h);p(c,x,y+2,w,h-4);p(c,x+1,y+1,w-2,h-2)
    }
    fun shape(c:Color,x:Int,y:Int,w:Int,h:Int){stepped(ink,x,y,w,h);stepped(c,x+1,y+1,w-2,h-2);p(shade(c,1.16f),x+2,y+2,w-4,1);p(shade(c,.82f),x+w-3,y+3,1,h-5)}
    val view=if(pose==ResidentPose.STAND)direction else WorldFacing.FRONT
    val side=view==WorldFacing.LEFT||view==WorldFacing.RIGHT
    val back=view==WorldFacing.BACK
    val shift=if(pose==ResidentPose.SIT)10 else 0
    val step=(walk*3).toInt()
    val dress=part("dress")
    val top=dress?.let{Color(it.tint)} ?: tint("top",coat)
    val bottom=dress?.let{Color(it.tint)} ?: tint("bottom",Color(0xFF637888))
    val shoe=tint("shoes",Color(0xFF594B50))
    val holding=appearance.held.isNotBlank()&&!back
    // Separate long-hair silhouette behind shoulders and fabric.
    if(side && hairStyle in listOf(2,3,5,7)){
        // Far-side hair is occluded by the skull. Nothing hangs in front of the nose.
        when(hairStyle){
            2 -> {shape(hair,-13,-52+shift,11,25);p(hair,-11,-30+shift,7,4);p(shade(hair,1.16f),-11,-45+shift,2,13)}
            3 -> {shape(hair,-15,-46+shift,9,8);shape(hair,-16,-40+shift,10,17);p(Color(0xFFC8988D),-14,-43+shift,5,2);p(shade(hair,1.16f),-14,-37+shift,2,10)}
            5 -> {shape(shade(hair,.85f),-15,-46+shift,7,19);p(shade(hair,.76f),-14,-30+shift,4,3)}
            7 -> {shape(hair,-13,-51+shift,11,26);p(shade(hair,1.18f),-11,-44+shift,2,14)}
        }
    }else if(hairStyle in listOf(2,3,5,7)){
        shape(hair,if(side)-7 else -10,-54+shift,if(side)14 else 20,27)
        p(shade(hair,.78f),-8,-35+shift,2,7)
        when(hairStyle){
            3->{shape(hair,7,-44+shift,7,20);p(Color(0xFFC8988D),8,-42+shift,5,2)}
            5->{shape(hair,-13,-51+shift,7,21);shape(hair,7,-51+shift,7,21);p(Color(0xFFF3BEBD),-12,-48+shift,5,2);p(Color(0xFFF3BEBD),8,-48+shift,5,2)}
            7->{shape(hair,-13,-48+shift,6,23);shape(hair,7,-48+shift,6,23);p(shade(hair,1.18f),-11,-44+shift,2,12);p(shade(hair,1.18f),9,-44+shift,2,12)}
        }
    }
    // Hips, knees and shoes, with actual step displacement.
    if(pose==ResidentPose.SIT){
        shape(bottom,-11,-12,22,8);shape(bottom,-9,-7,8,7);shape(bottom,2,-7,8,7)
        shape(shoe,-10,-3,9,4);shape(shoe,2,-3,10,4)
    }else{
        for(i in 0..1){
            val x=if(side) -4+(if(i==0)0 else 3) else if(i==0)-8 else 1
            val dy=if(i==0)step else -step
            val w=if(side)7 else 8
            shape(bottom,x,-20+dy,w,17);p(shade(bottom,1.12f),x+2,-16+dy,2,9)
            when(part("shoes")?.id){
                "boots"->{shape(shoe,x,-11+dy,w,10);p(shade(shoe,1.17f),x+2,-9+dy,w-4,2);shape(shoe,x-1,-5+dy,w+3,5)}
                "slippers"->{shape(shoe,x-1,-5+dy,w+3,5);p(shade(shoe,1.22f),x,-5+dy,w,2);p(skin,x+2,-6+dy,w-3,2)}
                else->{shape(shoe,x-1,-5+dy,w+3,5);p(Color(0xFFD8CBC0),x,-2+dy,w+1,1)}
            }
        }
        if(dress!=null||part("bottom")?.id=="skirt"){
            for(i in 0..10){val width=(if(side)13 else 20)+i/3;p(ink,-width/2,-25+i,width,1);p(bottom,1-width/2,-25+i,width-2,1)}
            p(shade(bottom,.78f),-10,-15,20,2);p(shade(bottom,1.16f),-6,-23,2,7);p(shade(bottom,.8f),3,-22,1,8)
        }
    }
    // Shoulders slope into a long waist, instead of a square little body.
    val tw=if(side)13 else 20
    val tx=-tw/2
    shape(top,tx,-40+shift,tw,23)
    p(shade(top,1.15f),tx+3,-35+shift,2,12);p(shade(top,.83f),tx+tw-4,-33+shift,2,14)
    p(shade(top,.75f),tx+2,-19+shift,tw-4,2)
    if(!back){
        when(part("top")?.id){
            "hoodie"->{p(shade(top,.74f),tx+2,-38+shift,tw-4,4);p(Color(0xFFF3E4D6),-3,-34+shift,1,7);p(Color(0xFFF3E4D6),3,-34+shift,1,7);shape(shade(top,1.05f),-5,-25+shift,10,6)}
            "sweater"->{repeat(4){i->p(shade(top,.86f),tx+3+i*3,-33+shift,1,12)};p(shade(top,1.12f),tx+2,-21+shift,tw-4,2)}
            "coat"->{p(Color(0xFFF1DFCB),-3,-37+shift,6,15);p(shade(top,.75f),-5,-37+shift,2,10);p(shade(top,.75f),3,-37+shift,2,10);p(shade(top,.77f),tx+2,-25+shift,4,4);p(shade(top,.77f),tx+tw-6,-25+shift,4,4);p(ink,0,-24+shift,1,1)}
            else->{p(Color(0xFFF8E9D9),-4,-39+shift,4,3);p(Color(0xFFF8E9D9),1,-39+shift,4,3);p(shade(top,.76f),0,-35+shift,1,13);repeat(3){p(ink,0,-32+shift+it*4,1,1)}}
        }
        if(dress!=null){p(Color(0xFFF5E2CF),-7,-31+shift,2,2);p(Color(0xFFF5E2CF),4,-25+shift,2,2)}
    }else{p(shade(top,.84f),tx+3,-36+shift,tw-6,2);p(shade(top,.9f),0,-34+shift,1,14)}
    if(side){
        shape(top,2,-38+shift,7,14);shape(skin,3,-26+shift,5,5)
    }else{
        shape(top,-14,-38+shift,6,15);shape(skin,-13,-25+shift,4,6)
        shape(top,8,-38+shift,6,15);shape(skin,9,-25+shift,4,6)
    }
    if(holding){shape(skin,if(side)5 else 9,if(sip)-40+shift else -32+shift,5,5)}
    p(ink,-3,-44+shift,6,6);p(skin,-2,-44+shift,4,5)
    // Head is only about 17 of the 56 body cells. All faces have a neck and shoulders.
    val hy=shift
    val fw=when(faceStyle){1->17;2->13;3->15;4->17;else->15}
    val hw=if(side)22 else maxOf(19,fw+4)
    val hx=if(side)-12 else -hw/2
    val hairLight=shade(hair,1.23f)
    val hairShadow=shade(hair,.78f)
    // Front and rear retain the existing art. Profile has its own cranial silhouette.
    if(!side){
    stepped(ink,hx-1,-58+hy,hw+2,19)
    stepped(hair,hx,-57+hy,hw,17)
    p(hairLight,hx+3,-56+hy,hw-8,1)
    p(hairLight,hx+2,-55+hy,3,1)
    p(hairShadow,hx+hw-3,-53+hy,2,10)
    if(hairStyle==6){
        val bx=if(side)-9 else -6
        stepped(ink,bx,-65+hy,12,10)
        stepped(hair,bx+1,-64+hy,10,8)
        p(hairLight,bx+3,-63+hy,5,1)
        p(hairShadow,bx+2,-58+hy,8,1)
        p(hair,-7,-48+hy,2,7)
    }
    }
    if(back){
        p(shade(hair,.83f),hx+hw-4,-51+hy,2,10);p(shade(hair,1.1f),hx+4,-49+hy,2,8)
        if(hairStyle==3)p(Color(0xFFE1C6A7),5,-43+hy,4,2)
    }else if(side){
        // Right-facing master; scene transforms mirror it for the left.
        fun line(c:Color,left:Int,right:Int,y:Int,h:Int=1)=p(c,left,y+hy,right-left+1,h)
        // Rounded bun attached to the rear crown, rather than a square perched on top.
        if(hairStyle==6){
            line(ink,-11,-6,-65);line(ink,-13,-4,-64,2);line(ink,-14,-3,-62,3)
            line(ink,-13,-4,-59,2);line(ink,-11,-5,-57)
            line(hair,-11,-6,-64);line(hair,-12,-5,-63,2);line(hair,-13,-4,-61,2)
            line(hair,-12,-5,-59);line(hairShadow,-11,-6,-58)
            line(hairLight,-11,-7,-63);line(hairLight,-12,-10,-62)
        }
        // Rounded occiput, maximum volume high on the skull and a tapered nape.
        line(ink,-7,2,-58);line(ink,-9,5,-57);line(ink,-11,7,-56)
        line(ink,-12,8,-55,2);line(ink,-13,9,-53,4)
        line(ink,-13,8,-49,2);line(ink,-12,7,-47,2)
        line(ink,-11,6,-45,2);line(ink,-10,5,-43)
        line(ink,-8,4,-42);line(ink,-6,3,-41);line(ink,-3,3,-40)
        line(hair,-7,2,-57);line(hair,-9,5,-56);line(hair,-11,7,-55,2)
        line(hair,-12,8,-53,4);line(hair,-12,7,-49,2)
        line(hair,-11,6,-47,2);line(hair,-10,5,-45,2)
        line(hair,-9,4,-43);line(hair,-7,3,-42);line(hair,-5,2,-41)
        line(hairLight,-7,0,-56);line(hairLight,-9,-5,-55);line(hairLight,-10,-8,-54,2)
        line(hairShadow,-11,-10,-49,3);line(hairShadow,-9,-7,-45,2)
        // Brow, nose bridge, tip, philtrum, lip and jaw: a skin-toned profile edge.
        val contour=shade(skin,.83f)
        val narrow=if(faceStyle==2)1 else 0
        line(skin,0,9,-51);line(skin,-2,9,-50,2)
        line(skin,-3,8,-48);line(skin,-4,9,-47)
        line(skin,-4,11,-46);line(contour,11,11,-46)
        line(skin,-4,9,-45);line(skin,-3,8,-44)
        line(skin,-3,9-narrow,-43);line(contour,9-narrow,9-narrow,-43)
        line(skin,-2,8-narrow,-42);line(skin,-1,7-narrow,-41)
        line(contour,0,5-narrow,-40)
        when(hairStyle){
            0->{line(hair,-8,6,-52);line(hair,-7,4,-51);line(hair,-6,1,-50);line(hair,-5,-3,-49,2)}
            1->{line(hair,-9,8,-52);line(hair,-7,7,-51);line(hair,-6,3,-50);line(hair,-6,-3,-49,2)}
            2->{line(hair,-9,7,-52);line(hair,-7,4,-51);line(hair,-7,-3,-50,3)}
            3->{line(hair,-9,6,-52);line(hair,-7,2,-51);line(hair,-6,-3,-50,2)}
            4->{line(hair,-8,8,-53,2);line(hair,-6,7,-51);line(hair,-4,5,-50);line(hair,-4,-2,-49)}
            5->{line(hair,-8,7,-52);line(hair,-6,5,-51);line(hair,-5,1,-50);line(hair,-5,-3,-49,2)}
            6->{line(hair,-8,4,-52);line(hair,-6,2,-51);line(hair,-5,-2,-50,3)}
            7->{line(hair,-8,5,-52);line(hair,-6,3,-51);line(hair,-5,-2,-50,3)}
        }
        // Near pigtail attaches behind the ear. Far tail only peeks behind it.
        if(hairStyle==5){
            line(ink,-10,-5,-49,2);line(ink,-12,-5,-47,3)
            line(ink,-13,-6,-44,8);line(ink,-13,-7,-36,3);line(ink,-12,-8,-33)
            line(hair,-10,-6,-48,2);line(hair,-11,-6,-46,2)
            line(hair,-12,-7,-44,8);line(hair,-12,-8,-36,3)
            line(hairLight,-11,-10,-43,9);line(hairShadow,-8,-7,-42,5)
            line(Color(0xFFE8AAA9),-11,-6,-47,2)
            line(Color(0xFFFFD4CD),-10,-8,-47)
        }
        // Ear is below the temple and behind the eye, not on the nose.
        line(contour,-4,-1,-47,4);line(skin,-3,-1,-46,2);line(skin,-3,-2,-44)
        val eyeH=when(faceStyle){1->3;2,4->1;else->2}
        line(ink,4,7,-49)
        line(ink,5,6,-47,eyeH)
        if(eyeH>1)line(Color(0xFFFFF7ED),5,5,-47)
        if(faceStyle!=2&&faceStyle!=4)line(Color(0xFFE6A39C).copy(alpha=.65f),3,5,-43)
        line(Color(0xFFAD706D),7-narrow,8-narrow,-43)
    }else{
        stepped(skin,-fw/2,-51+hy,fw,13)
        if(faceStyle==2){p(hair,-fw/2,-41+hy,2,2);p(hair,fw/2-1,-41+hy,2,2)}
        p(skin,-fw/2-2,-46+hy,2,4);p(skin,fw/2+1,-46+hy,2,4)
        p(hair,hx+2,-54+hy,hw-4,3)
        when(hairStyle){
            0->{p(hair,-7,-51+hy,5,2);p(hair,-5,-50+hy,4,2);p(hair,3,-51+hy,4,3);p(hairLight,-5,-53+hy,5,1)}
            4->{p(hair,-8,-52+hy,7,5);p(hair,1,-52+hy,7,3);p(shade(hair,1.18f),-5,-53+hy,8,1)}
            6,7->{p(hair,-8,-52+hy,6,2);p(hair,-7,-50+hy,3,2);p(hair,2,-52+hy,6,2);p(hair,4,-50+hy,3,2);p(hair,-9,-49+hy,2,6);p(hair,7,-49+hy,2,5);p(hairLight,-6,-54+hy,4,1);p(hairLight,3,-53+hy,3,1)}
            else->{p(hair,-7,-51+hy,14,2);p(hair,-6,-49+hy,4,1);p(hair,0,-49+hy,5,1);p(hair,-8,-49+hy,2,5);p(hair,7,-49+hy,2,5);p(hairLight,-5,-53+hy,5,1)}
        }
        val eyeW=if(faceStyle==1||faceStyle==4)3 else 2
        val eyeH=when(faceStyle){1->4;2,4->1;else->3}
        val eyeY=-46+hy
        for(x in listOf(-5,3)){
            p(ink,x,eyeY,eyeW,eyeH)
            if(eyeH>1)p(Color(0xFFFFF7ED),x,eyeY,1,1)
            if(faceStyle==3||faceStyle==4)p(ink,x-1,eyeY-2,eyeW+1,1)
        }
        val blush=Color(0xFFE6A39C).copy(alpha=if(faceStyle==2||faceStyle==4).42f else .85f)
        p(blush,-6,-42+hy,3,1);p(blush,4,-42+hy,3,1)
        p(Color(0xFFAD706D),-1,-40+hy,3,1)
        if(faceStyle==1||faceStyle==3)p(Color(0xFFAD706D),0,-39+hy,1,1)
    }
    part("hat")?.let{shape(Color(it.tint),hx-2,-60+hy,hw+4,6);p(shade(Color(it.tint),.77f),hx-3,-55+hy,hw+6,2)}
    part("hair")?.let{val k=Color(it.tint);shape(k,4,-55+hy,6,5);p(shade(k,1.2f),3,-53+hy,3,2)}
    if(!back)part("glasses")?.let{val k=Color(it.tint);if(side){p(k,3,-48+hy,7,1);p(k,9,-48+hy,1,4);p(k,3,-44+hy,7,1);p(k,-1,-47+hy,4,1)}else{p(k,-7,-48+hy,6,1);p(k,2,-48+hy,6,1);p(k,-7,-44+hy,6,1);p(k,2,-44+hy,6,1);p(k,-7,-47+hy,1,3);p(k,7,-47+hy,1,3);p(k,-1,-47+hy,3,1)}}
    part("neck")?.let{val k=Color(it.tint);shape(k,-8,-40+shift,16,5);shape(k,3,-36+shift,5,13)}
    part("bag")?.let{val k=Color(it.tint);if(back){shape(k,-8,-36+shift,16,17);p(shade(k,.8f),-5,-25+shift,10,4)}else{p(shade(k,.75f),-7,-37+shift,2,14);shape(k,-15,-29+shift,10,12);p(shade(k,1.12f),-13,-25+shift,6,2)}}
    if(holding)DigitalWorldEconomy.byName(appearance.held)?.let{ product ->
        drawWorldItemSprite(product,Offset(if(side)1f else 5f,(if(sip)-46f else -35f)+shift),15f,shadow=false)
    }
}
