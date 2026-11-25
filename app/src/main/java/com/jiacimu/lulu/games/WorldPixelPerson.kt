package com.jiacimu.lulu.games

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.jiacimu.lulu.ResidentPose
import com.jiacimu.lulu.data.DigitalWorldEconomy

/** Original local pixel art, using one 32x44 body grid for player, role and resident.
 * All costume layers derive from committed inventory; no generated image or network needed. */
internal fun DrawScope.drawWorldPixelPerson(identity: String, coat: Color,
    appearance: SkyfallLedger.WorldAppearance, walk: Float, pose: ResidentPose, player: Boolean = false, sip: Boolean = false) {
    val seed = identity.hashCode() and Int.MAX_VALUE
    val ink = Color(0xFF47383C)
    val hairstyle=appearance.hairStyle.takeIf { it in 0..3 } ?: (seed/3)%4
    val hair = listOf(Color(0xFF3D3032), Color(0xFF664638), Color(0xFF9B745A), Color(0xFF343B49), Color(0xFFBB9577))[appearance.hairColor.takeIf { it in 0..4 } ?: seed%5]
    val skin = listOf(Color(0xFFF5D2B6), Color(0xFFE5B89B), Color(0xFFD8A286), Color(0xFFF3C4A6))[appearance.skinTone.takeIf { it in 0..3 } ?: (seed/7)%4]
    fun shade(c: Color, f: Float) = c.copy(red = (c.red * f).coerceIn(0f, 1f), green = (c.green * f).coerceIn(0f, 1f), blue = (c.blue * f).coerceIn(0f, 1f))
    fun part(slot: String) = DigitalWorldEconomy.byName(appearance.clothes[slot].orEmpty())
    fun tint(slot: String, fallback: Color) = part(slot)?.let { Color(it.tint) } ?: fallback
    fun px(c: Color, x: Int, y: Int, w: Int, h: Int) { drawRect(c, Offset(x.toFloat(), y.toFloat()), Size(w.toFloat(), h.toFloat())) }
    val dress = part("dress")
    val top = dress?.let { Color(it.tint) } ?: tint("top", coat)
    val pants = dress?.let { Color(it.tint) } ?: tint("bottom", Color(0xFF536473))
    val shoes = tint("shoes", Color(0xFF514147))
    val step = (walk * 2).toInt()
    val seated = pose == ResidentPose.SIT
    val shift = if (seated) 4 else 0
    // Legs, shoes and garment hem; separate joints keep clothing attached during steps.
    if (seated) {
        px(ink,-10,-10,20,6); px(pants,-9,-10,18,5); px(ink,-7,-5,6,5); px(ink,3,-5,6,5)
        px(shoes,-8,-2,7,2); px(shoes,3,-2,8,2)
    } else {
        for (i in 0..1) {
            val x = if (i == 0) -7 else 2
            val dy = if (i == 0) step else -step
            px(ink,x-1,-13+dy,7,12); px(pants,x,-12+dy,5,9); px(shade(pants,.82f),x+3,-11+dy,2,8)
            px(ink,x-2,-4+dy,9,4); px(shoes,x-1,-3+dy,7,2); px(shade(shoes,1.28f),x-1,-3+dy,3,1)
        }
        if (dress != null || part("bottom")?.id == "skirt") {
            px(ink,-10,-16,20,9); px(pants,-9,-16,18,8); px(shade(pants,.82f),-5,-13,1,5); px(shade(pants,.82f),4,-13,1,5)
        }
    }
    // Longer hair sits behind the clothing, never in front of the face.
    if(hairstyle==2 || hairstyle==3) { px(ink,-12,-37+shift,24,26);px(hair,-11,-36+shift,22,24); if(hairstyle==3){px(ink,8,-30+shift,7,19);px(hair,9,-29+shift,5,17)} }
    // Torso and sleeves, with visible hands and cloth seams.
    px(ink,-10,-25+shift,20,14); px(top,-9,-24+shift,18,13)
    px(shade(top,.82f),6,-23+shift,3,11); px(shade(top,1.18f),-7,-23+shift,3,8)
    px(ink,-13,-24+shift,5,11); px(top,-12,-23+shift,4,7); px(skin,-12,-16+shift,3,3)
    val holding = appearance.held.isNotBlank()
    val armY = if (holding && sip) -27+shift else if(holding) -21+shift else -15+shift
    px(ink,9,-24+shift,5,11); px(top,10,-23+shift,3,7); px(skin,10,armY,3,3)
    px(ink,-4,-28+shift,8,5); px(skin,-3,-28+shift,6,4)
    px(Color(0xFFF4E5D5),-3,-24+shift,6,2); px(shade(top,.72f),0,-21+shift,1,8)
    if (dress != null) { px(Color(0xFFF7E6D7),-7,-19+shift,2,2); px(Color(0xFFF7E6D7),4,-15+shift,2,2) }
    when(part("top")?.id){
        "hoodie" -> {px(shade(top,.72f),-7,-24+shift,14,3);px(Color(0xFFF5E8D8),-3,-21+shift,1,5);px(Color(0xFFF5E8D8),3,-21+shift,1,5);px(shade(top,.88f),-5,-15+shift,10,3)}
        "sweater" -> {repeat(4){i->px(shade(top,.88f),-6+i*4,-20+shift,1,7)};px(shade(top,.8f),-8,-13+shift,16,2)}
        "shirt" -> {px(Color(0xFFFFF7EB),-5,-24+shift,4,3);px(Color(0xFFFFF7EB),1,-24+shift,4,3);repeat(3){px(ink,0,-20+shift+it*3,1,1)}}
    }
    // Hair silhouette, neck, face, ears and fringe as one coherent head.
    val hy = shift
    px(ink,-9,-42+hy,18,2); px(ink,-11,-40+hy,22,16); px(hair,-10,-40+hy,20,14)
    px(hair,-12,-37+hy,24,10); px(skin,-8,-35+hy,16,10); px(skin,-6,-25+hy,12,2)
    px(skin,-10,-32+hy,2,4); px(skin,8,-32+hy,2,4)
    if (hairstyle!=0) { px(hair,-11,-29+hy,3,if(hairstyle==1) 7 else 12); px(hair,8,-29+hy,3,if(hairstyle==1) 7 else 12) }
    px(hair,-9,-38+hy,18,4); if(hairstyle==0){px(hair,-9,-34+hy,4,3);px(hair,4,-35+hy,5,2)} else {px(hair,-8,-34+hy,16,2);px(hair,-8,-32+hy,2,2)}
    px(shade(hair,1.35f),-6,-39+hy,10,1); px(shade(hair,1.20f),-8,-37+hy,6,1)
    px(ink,-5,-32+hy,2,3); px(ink,3,-32+hy,2,3); px(Color.White,-5,-32+hy,1,1); px(Color.White,3,-32+hy,1,1)
    px(Color(0xFFD89791),-7,-28+hy,2,1); px(Color(0xFFD89791),5,-28+hy,2,1)
    px(Color(0xFFAC6E6A),-1,-26+hy,3,1)
    part("hat")?.let { val c = Color(it.tint); px(ink,-11,-44+hy,21,5); px(c,-10,-44+hy,19,4); px(shade(c,.8f),-12,-40+hy,24,2) }
    part("hair")?.let { val c = Color(it.tint); px(ink,6,-39+hy,5,4); px(c,7,-40+hy,4,5); px(c,4,-38+hy,3,2); px(shade(c,1.2f),8,-39+hy,1,1) }
    part("glasses")?.let { val c = Color(it.tint); px(c,-7,-33+hy,6,1); px(c,2,-33+hy,6,1); px(c,-7,-30+hy,6,1); px(c,2,-30+hy,6,1); px(c,-7,-32+hy,1,2); px(c,7,-32+hy,1,2); px(c,-1,-32+hy,3,1) }
    part("neck")?.let { val c = Color(it.tint); px(c,-8,-25+shift,16,3); px(c,4,-22+shift,4,8); px(shade(c,.78f),4,-16+shift,4,2) }
    part("bag")?.let { val c = Color(it.tint); px(ink,-14,-17+shift,7,10); px(c,-13,-16+shift,6,8); px(shade(c,.8f),-13,-16+shift,6,2); px(c,-12,-22+shift,2,6) }
    DigitalWorldEconomy.byName(appearance.held)?.let { product ->
        val lift=if(sip) -4 else 2
        val c = Color(product.tint)
        if (product.id in setOf("cake", "bread", "sandwich", "biscuit")) { px(ink,8,-25+shift+lift,7,5); px(c,9,-25+shift+lift,5,4); px(Color(0xFFFFE6CD),9,-25+shift+lift,5,1) }
        else { px(ink,8,-29+shift+lift,7,10); px(c,9,-28+shift+lift,5,8); px(Color(0xFFFFE9D3),8,-29+shift+lift,7,2); px(ink,12,-33+shift+lift,1,4); if(product.id == "milk_tea") { px(ink,10,-22+shift+lift,1,1); px(ink,12,-21+shift+lift,1,1) } }
    }
}
