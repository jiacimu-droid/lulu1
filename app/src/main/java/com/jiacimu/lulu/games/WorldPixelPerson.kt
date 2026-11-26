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
    // Hair is built from tapered pixel locks, with front / three-quarter / back layering.
    // WorldFacing still controls movement; LEFT is mirrored by the calling canvas.
    fun line(c:Color,l:Int,r:Int,y:Int,h:Int=1)=p(c,l,y+shift,r-l+1,h)
    val hairLight=shade(hair,1.22f)
    val hairShadow=shade(hair,.79f)
    fun lock(c:Color,cx:Int,y:Int,widths:IntArray,lean:Int=0){
        widths.forEachIndexed { i,w ->
            val center=cx+lean*i/(widths.size-1).coerceAtLeast(1)
            val l=center-w/2
            line(ink,l,l+w-1,y+i)
            if(i>0&&i<widths.lastIndex&&w>=3){
                line(c,l+1,l+w-2,y+i)
                if(w>=6){
                    line(shade(c,1.15f),l+1,l+2,y+i)
                    line(shade(c,.83f),l+w-2,l+w-2,y+i)
                }
            }
        }
    }
    val tail=intArrayOf(3,5,7,8,9,9,9,9,9,8,8,8,7,7,6,5,4,3,1)
    val curtain=intArrayOf(5,7,8,9,9,10,10,10,10,10,9,9,9,9,8,8,8,7,7,6,5,3,1)
    val wave=intArrayOf(3,5,7,8,8,8,9,9,10,10,10,9,9,8,8,9,9,8,7,6,5,3,1)
    fun tie(cx:Int,y:Int,w:Int=5){
        val l=cx-w/2
        line(ink,l,l+w-1,y);line(Color(0xFFE8ABA9),l,l+w-1,y+1,2)
        line(Color(0xFFFFD4CD),l+1,l+w-2,y+1)
    }
    fun hairLengths(){
        when(hairStyle){
            2,7 -> {
                val widths=if(hairStyle==2)curtain else wave
                if(back){
                    lock(hair,-5,-52,widths,1);lock(hair,5,-52,widths,-1)
                    line(hair,-4,4,-48,12)
                    line(hairLight,-3,-2,-47,11);line(hairShadow,3,4,-45,10)
                }else if(side){
                    lock(hairShadow,7,-46,widths.copyOfRange(3,20),2)
                    lock(hair,-10,-52,widths,-2)
                }else{
                    lock(hair,-9,-52,widths,-3);lock(hair,9,-52,widths,3)
                }
            }
            3 -> {
                // The pony stays on the same anatomical side when turning.
                val cx=if(back)-10 else if(side&&view==WorldFacing.LEFT)-10 else if(side)8 else 10
                val far=side&&view==WorldFacing.RIGHT
                lock(if(far)hairShadow else hair,cx,if(far)-45 else -49,tail,if(cx<0)-3 else 3)
                if(!far)tie(cx, -47)
            }
            5 -> {
                if(side){
                    // Far pony is shorter and mostly hidden by face/shoulder; near pony has a full silhouette.
                    lock(hairShadow,8,-46,tail.copyOfRange(3,17),2)
                    lock(hair,-10,-50,tail,-3);tie(-10,-48)
                }else{
                    lock(hair,-10,-51,tail,-3);lock(hair,10,-51,tail,3)
                    tie(-10,-49);tie(10,-49)
                }
            }
        }
    }
    if(!back)hairLengths()
    // Hips, knees and shoes, with actual step displacement.
    if(pose==ResidentPose.SIT){
        shape(bottom,-11,-12,22,8);shape(bottom,-9,-7,8,7);shape(bottom,2,-7,8,7)
        shape(shoe,-10,-3,9,4);shape(shoe,2,-3,10,4)
    }else{
        for(i in 0..1){
            val x=if(side) (if(i==0)-6 else 0) else if(i==0)-8 else 1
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
            for(i in 0..10){val width=(if(side)17 else 20)+i/3;p(ink,-width/2,-25+i,width,1);p(bottom,1-width/2,-25+i,width-2,1)}
            p(shade(bottom,.78f),-10,-15,20,2);p(shade(bottom,1.16f),-6,-23,2,7);p(shade(bottom,.8f),3,-22,1,8)
        }
    }
    // Shoulders slope into a long waist, instead of a square little body.
    val tw=if(side)17 else 20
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
        shape(top,-10,-37+shift,5,13);shape(skin,-10,-25+shift,4,5)
        shape(top,5,-38+shift,6,14);shape(skin,6,-26+shift,4,5)
    }else{
        shape(top,-14,-38+shift,6,15);shape(skin,-13,-25+shift,4,6)
        shape(top,8,-38+shift,6,15);shape(skin,9,-25+shift,4,6)
    }
    if(holding){shape(skin,if(side)5 else 9,if(sip)-40+shift else -32+shift,5,5)}
    p(ink,-3,-44+shift,6,6);p(skin,-2,-44+shift,4,5)
    if(back)hairLengths()
    // Stylized 3/4 turn instead of a literal 90-degree profile. Two readable eyes,
    // asymmetric cheeks and rear cranial volume give direction without a flat nose cutout.
    val hy=shift
    val fw=when(faceStyle){1->17;2->13;3->15;4->17;else->15}
    val hw=if(side)22 else maxOf(19,fw+4)
    val hx=if(side)-12 else -hw/2
    val center=if(side)-1 else 0
    val crownHalf=if(side)11 else hw/2
    // Rounded crown: progressively narrower top and nape, no flat vertical rectangle.
    for(i in 0..18){
        val inset=when(i){0->5;1->3;2->2;3->1;14,15->1;16->2;17->3;18->5;else->0}
        // Haircuts differ in outline as well as fringe. Short swept styles rise
        // on one side; straight bangs keep a soft, balanced cap.
        val lift=when(hairStyle){
            0 -> if(i<=3)1 else 0
            4 -> if(i<=5)-2 else if(i<=8)-1 else 0
            7 -> if(i<=2)1 else 0
            else -> 0
        }
        val l=center-crownHalf+inset+lift
        val rr=center+crownHalf-inset+lift
        line(ink,l,rr,-58+i)
        if(i in 1..17)line(hair,l+1,rr-1,-58+i)
    }
    // Deliberately distinct outer crowns: a few airy locks, a sleek side sweep,
    // and a soft split part instead of one helmet for every haircut.
    when(hairStyle){
        0 -> {line(ink,center-5,center-3,-59);line(hair,center-5,center-4,-58);line(ink,center+2,center+4,-58)}
        4 -> {line(ink,center-7,center-1,-59);line(hair,center-6,center-1,-58);line(hairLight,center-5,center-2,-57)}
        7 -> {line(hairShadow,center,center,-57,4)}
    }
    // Bun sits behind the crown, then its rounded foreground rim is drawn here.
    if(hairStyle==6){
        val bx=if(side)-7 else 0
        lock(hair,bx,-65,intArrayOf(5,9,11,12,12,12,11,9,6,3))
        line(hairLight,bx-3,bx+1,-63);line(hairShadow,bx-3,bx+3,-58)
        line(hair,bx-3,bx+3,-57)
    }
    line(hairLight,center-4,center+3,-56)
    line(hairLight,center-7,center-5,-55,2)
    line(hairShadow,center-crownHalf+2,center-crownHalf+3,-50,5)
    if(back){
        // Parting and gathered hair are visible on the rear, not a second copy of the face.
        when(hairStyle){
            3,5,6 -> {
                line(hairLight,-6,-5,-53,5);line(hairLight,4,5,-53,5)
                line(hairShadow,-1,0,-52,9)
            }
            7 -> {line(hairShadow,0,0,-55,12);line(hairLight,-5,-4,-52,10);line(hairLight,5,6,-51,10)}
            2 -> {line(hairLight,-5,-4,-52,10);line(hairShadow,4,5,-51,9)}
            else -> {line(hairLight,-5,0,-54);line(hairShadow,3,4,-50,7)}
        }
    }else{
        val fc=if(side)2 else 0
        val cheek=if(side)8 else fw/2
        val near=if(side)7 else fw/2
        val jaw=if(faceStyle==2)3 else if(faceStyle==1)1 else 2
        // A soft jawline: far cheek narrows earlier; the near cheek remains rounded.
        for(i in 0..12){
            val inset=when(i){0->2;1->1;9->1;10->jaw;11->jaw+1;12->jaw+2;else->0}
            val l=fc-near+inset
            val rr=fc+cheek-inset-(if(side&&i>=9)1 else 0)
            line(if(i==12)shade(skin,.91f) else skin,l,rr,-51+i)
        }
        if(side){
            // Only the near ear is visible, rooted at the temple.
            line(shade(skin,.86f),-7,-5,-46,4);line(skin,-6,-5,-45,2)
        }else{
            line(skin,-fw/2-1,-fw/2,-46,3);line(skin,fw/2,fw/2+1,-46,3)
        }
        // Distinct bangs for all eight stable hairstyle IDs.
        // The small shifted center in 3/4 view keeps the hairline aligned with the face.
        val h=if(side)1 else 0
        fun bang(l:Int,r:Int,y:Int,n:Int=1)=line(hair,l+h,r+h,y,n)
        fun glow(l:Int,r:Int,y:Int)=line(hairLight,l+h,r+h,y)
        when(hairStyle){
            0 -> { // airy short hair, broken fringe
                bang(-8,7,-53,2);bang(-8,-4,-51,2);bang(-3,0,-51);bang(1,5,-51,2)
                bang(-8,-7,-49,2);glow(-5,1,-54);glow(3,5,-53)
            }
            1 -> { // straight bangs, gently curved edge
                bang(-8,8,-53,3);bang(-7,-3,-50);bang(-1,3,-50);bang(5,7,-50)
                bang(-8,-7,-49,4);bang(7,8,-49,3);glow(-5,4,-54)
            }
            2 -> { // long, side-swept fringe
                bang(-8,7,-53,2);bang(-8,2,-51);bang(-8,-1,-50);bang(-8,-3,-49)
                bang(-8,-7,-48,7);bang(7,8,-50,7);glow(-5,2,-54);glow(-7,-5,-52)
            }
            3 -> { // side pony with light parted fringe
                bang(-8,7,-53,2);bang(-8,1,-51);bang(-7,-2,-50);bang(5,8,-51,2)
                bang(-8,-7,-49,4);glow(-5,0,-54);glow(4,6,-53)
            }
            4 -> { // asymmetric short cut, swept lock
                bang(-8,8,-54,2);bang(-8,5,-52);bang(-7,3,-51);bang(-6,1,-50)
                bang(-5,-1,-49);bang(7,8,-52,4);glow(-4,4,-53);glow(-5,-2,-51)
            }
            5 -> { // twin tails, light segmented fringe and face-framing wisps
                bang(-8,8,-53,2);bang(-7,-4,-51,2);bang(-2,1,-51);bang(3,7,-51,2)
                bang(-8,-7,-49,5);bang(7,8,-49,4);glow(-5,0,-54);glow(3,6,-53)
            }
            6 -> { // bun with curtain bangs
                bang(-8,-1,-53,2);bang(1,8,-53,2);bang(-8,-3,-51,2);bang(3,8,-51,2)
                bang(-8,-7,-49,5);bang(7,8,-49,4);glow(-6,-2,-54);glow(2,5,-53)
            }
            7 -> { // middle part, longer face-framing layers
                bang(-9,-1,-53,2);bang(1,9,-53,2);bang(-9,-3,-51,2);bang(3,9,-51,2)
                bang(-9,-7,-49,5);bang(7,9,-49,5);bang(-8,-7,-44,3);bang(7,8,-44,3)
                glow(-6,-2,-54);glow(2,6,-54)
            }
        }
        // Eyes follow the turn: smaller far eye, normal near eye; no nose protrusion.
        val eyeH=when(faceStyle){1->4;2,4->1;else->3}
        val eyeW=if(faceStyle==1||faceStyle==4)3 else 2
        val eyeY=-46
        val eyes=if(side) listOf(-2 to eyeW,6 to (eyeW-1).coerceAtLeast(2))
            else listOf(-5 to eyeW,3 to eyeW)
        eyes.forEachIndexed{i,(x,w)->
            val eh=if(side&&i==1)(eyeH-1).coerceAtLeast(1) else eyeH
            line(ink,x,x+w-1,eyeY,eh)
            if(eh>1)line(Color(0xFFFFF7ED),x,x,eyeY)
            if(faceStyle==3||faceStyle==4)line(ink,x-1,x+w-1,eyeY-2)
        }
        val blush=Color(0xFFE6A39C).copy(alpha=if(faceStyle==2||faceStyle==4).42f else .70f)
        if(side){
            line(blush,-3,-1,-42);line(blush,7,8,-43)
            line(shade(skin,.87f),4,4,-43)
            line(Color(0xFFAD706D),2,4,-40)
        }else{
            line(blush,-6,-4,-42);line(blush,4,6,-42)
            line(Color(0xFFAD706D),-1,1,-40)
            if(faceStyle==1||faceStyle==3)line(Color(0xFFAD706D),0,0,-39)
        }
    }
    // Visible ties sit at the outer hair roots, above the face layer. A far-side
    // tie must never be painted across the cheek.
    if(hairStyle==5){
        if(side)tie(-12,-49,4) else {tie(-11,-49,4);tie(11,-49,4)}
    }
    if(hairStyle==3 && !back && (!side || view==WorldFacing.LEFT))tie(if(side)-12 else 11,-48,4)
    part("hat")?.let{shape(Color(it.tint),hx-2,-60+hy,hw+4,6);p(shade(Color(it.tint),.77f),hx-3,-55+hy,hw+6,2)}
    part("hair")?.let{val k=Color(it.tint);shape(k,4,-55+hy,6,5);p(shade(k,1.2f),3,-53+hy,3,2)}
    if(!back)part("glasses")?.let{val k=Color(it.tint);if(side){p(k,-4,-48+hy,6,1);p(k,5,-48+hy,4,1);p(k,-4,-44+hy,6,1);p(k,5,-44+hy,4,1);p(k,-4,-47+hy,1,3);p(k,8,-47+hy,1,3);p(k,2,-47+hy,3,1)}else{p(k,-7,-48+hy,6,1);p(k,2,-48+hy,6,1);p(k,-7,-44+hy,6,1);p(k,2,-44+hy,6,1);p(k,-7,-47+hy,1,3);p(k,7,-47+hy,1,3);p(k,-1,-47+hy,3,1)}}
    part("neck")?.let{val k=Color(it.tint);shape(k,-8,-40+shift,16,5);shape(k,3,-36+shift,5,13)}
    part("bag")?.let{val k=Color(it.tint);if(back){shape(k,-8,-36+shift,16,17);p(shade(k,.8f),-5,-25+shift,10,4)}else{p(shade(k,.75f),-7,-37+shift,2,14);shape(k,-15,-29+shift,10,12);p(shade(k,1.12f),-13,-25+shift,6,2)}}
    if(holding)DigitalWorldEconomy.byName(appearance.held)?.let{ product ->
        drawWorldItemSprite(product,Offset(if(side)1f else 5f,(if(sip)-46f else -35f)+shift),15f,shadow=false)
    }
}
