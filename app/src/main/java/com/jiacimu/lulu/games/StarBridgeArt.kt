package com.jiacimu.lulu.games

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** Full-size generated art. Coordinates use the 724 x 543 contact-sheet reference,
 * not an assumed equal grid: the original items have different dimensions. */
internal class StarBridgeArt private constructor(
    private val terrain: ImageBitmap,
    private val mechanisms: ImageBitmap,
    private val decor: ImageBitmap,
    private val characters: ImageBitmap,
    private val chapters: ImageBitmap,
    val atlas: ImageBitmap,
) {
    private data class Crop(val x:Int,val y:Int,val w:Int,val h:Int)
    private fun c(x:Int,y:Int,w:Int,h:Int)=Crop(x,y,w,h)
    private val grounds=listOf(
        c(5,1,88,63),c(97,1,82,63),c(182,1,82,63),c(265,1,79,63),
        c(345,1,74,63),c(421,1,76,63),c(498,1,76,63),c(574,1,79,63),
        c(654,1,70,63)
    )
    private val architecture=listOf(
        c(2,186,93,73),c(102,185,124,74),c(229,186,112,74),c(345,189,84,71),
        c(432,174,109,86),c(544,179,61,83),c(607,166,61,94),c(668,174,54,87),
        c(2,256,76,59),c(80,258,49,57),c(134,259,48,56),c(187,251,90,64),
        c(276,243,73,72),c(351,249,86,66),c(440,248,99,67),c(542,257,73,58),
        c(321,379,45,81),c(368,376,43,83),c(415,378,39,81),c(457,374,73,84),
        c(531,376,60,82),c(593,370,63,88),c(658,376,64,83),
        c(5,63,66,68),c(74,65,61,66),c(137,65,67,66),c(208,65,61,66),
        c(232,466,78,74),c(654,462,68,80),
        c(270,63,68,68),c(338,63,67,68),c(406,63,67,68),
        c(475,66,42,65),c(517,66,38,65),c(556,66,39,65),c(595,66,82,65),c(678,66,44,65),
        c(5,132,60,53),c(66,132,63,53),c(130,132,59,53),c(190,132,68,53),
        c(260,132,62,53),c(324,132,44,53),c(369,132,66,53),c(436,132,55,53),
        c(493,132,29,53),c(522,132,36,53),c(557,132,61,53),c(618,132,35,53),
        c(654,132,29,53),c(684,132,39,53),c(617,257,69,58),c(688,257,35,58),
        c(3,317,74,52),c(77,317,67,52),c(144,317,73,52),c(221,317,71,63),
        c(294,317,62,63),c(357,317,75,52),c(434,317,64,52),c(498,317,53,52),
        c(551,317,47,52),c(599,317,43,52),c(646,317,77,57),
        c(3,370,59,44),c(66,370,60,44),c(134,370,63,44),c(203,370,66,44),c(273,370,47,44),
        c(4,415,37,66),c(42,415,39,66),c(81,415,38,66),c(119,415,40,66),
        c(160,415,31,66),c(192,415,37,66),c(229,415,42,45),c(275,421,42,45),
        c(4,486,31,55),c(36,486,48,55),c(85,486,55,55),c(140,481,42,60),
        c(183,481,49,60),c(309,476,42,65),c(352,473,48,68),c(400,473,55,68),
        c(456,466,46,75),c(502,466,39,75),c(541,466,38,75),c(580,466,35,75),c(615,466,38,75)
    )
    private val puzzles=listOf(
        c(3,2,97,98),c(103,2,85,98),c(193,2,81,98),c(280,2,81,98),
        c(365,2,78,98),c(447,3,81,96),c(534,3,92,97),c(629,2,90,98),
        c(3,110,126,67),c(130,113,103,64),c(237,99,96,85),c(333,96,78,86),
        c(413,103,108,83),c(523,100,112,85),c(638,94,81,92),
        c(1,182,99,83),c(101,183,65,80),c(168,183,65,80),c(236,185,72,79),
        c(310,183,50,77),c(363,182,50,80),c(416,188,68,73),c(486,187,70,73),
        c(558,190,88,69),c(648,193,72,65),c(5,271,80,75),c(89,269,80,75),
        c(173,269,79,75),c(252,269,74,75),c(328,270,133,75),c(472,262,84,83),
        c(571,259,148,84),c(9,350,59,76),c(71,350,49,75),c(120,349,49,75),
        c(192,344,102,80),c(300,348,108,76),c(413,345,108,78),c(523,345,104,79),
        c(627,344,88,80),c(7,429,45,99),c(54,429,46,98),c(101,429,47,98),
        c(149,429,47,98),c(197,429,45,98),c(243,429,45,98),c(292,430,66,97),
        c(361,430,68,97),c(431,430,83,97),c(515,428,111,99),c(627,425,94,103)
    )
    private val decorations=listOf(
        c(1,1,151,106),c(152,16,78,91),c(230,32,61,75),c(291,1,132,108),
        c(423,1,103,109),c(527,1,91,108),c(622,1,101,107),c(2,111,81,73),
        c(83,112,63,71),c(257,112,74,71),c(334,112,48,72),c(384,112,56,70),
        c(441,115,59,67),c(501,110,45,74),c(547,117,39,66),c(588,125,43,58),
        c(633,119,44,65),c(676,127,45,58),c(5,186,49,64),c(57,186,45,64),
        c(104,187,62,64),c(170,186,111,66),c(284,190,102,58),c(391,188,80,64),
        c(474,189,57,63),c(534,187,52,65),c(591,188,44,65),c(637,188,85,64),
        c(350,254,65,48),c(418,254,79,48),c(498,258,80,43),c(579,256,71,47),
        c(652,255,70,48),c(1,303,56,39),c(58,303,52,39),c(111,303,49,39),
        c(162,303,47,39),c(210,303,43,39),c(254,303,48,39),c(305,303,49,39),
        c(356,303,55,39),c(413,303,53,39),c(468,303,55,39),c(524,303,49,39),
        c(574,303,54,39),c(629,303,52,39),c(1,343,55,41),c(57,343,56,41),
        c(115,343,49,41),c(165,343,63,41),c(231,343,49,41),c(283,343,49,41),
        c(335,343,54,41),c(391,343,42,41),c(435,343,41,41),c(478,343,48,41),
        c(527,343,48,41),c(577,343,55,41),c(635,343,84,41),c(2,385,52,40),
        c(84,385,49,40),c(142,385,47,40),c(195,385,60,40),c(282,385,36,40),
        c(3,422,105,52),c(109,422,58,52),c(168,423,47,51),c(218,422,51,52),
        c(269,422,83,52),c(352,423,77,51),c(430,423,47,51),c(478,421,43,53),
        c(523,421,41,53),c(565,421,41,53),c(609,421,48,53),c(660,421,61,53),
        c(5,475,48,64),c(54,476,43,64),c(99,476,47,64),c(147,476,48,64),
        c(196,476,44,64),c(243,476,42,64),c(286,476,47,64),c(334,476,44,64),
        c(379,476,77,64),c(459,476,43,64),c(506,476,57,64),c(565,476,47,64),
        c(614,476,38,64),c(653,474,69,66),
        c(146,111,65,73),c(212,112,44,71),c(232,186,51,66),
        c(3,253,77,50),c(82,253,70,50),c(153,253,58,50),
        c(212,253,54,50),c(268,251,79,52),c(55,385,28,40),
        c(116,385,27,40),c(244,385,38,40)
    )
    // Every indexed crop has a stable scene position, not only the subset used
    // by the main puzzle. Scenic ruins sit outside the walkable platform; an
    // ornamental mechanism cannot masquerade as an executable puzzle.
    internal data class ScenicAsset(val family:Int,val index:Int,val cell:StarCell)
    init {
        for(crop in grounds+architecture+puzzles+decorations){
            require(crop.x>=0 && crop.y>=0 && crop.w>0 && crop.h>0 &&
                crop.x+crop.w<=724 && crop.y+crop.h<=543){"素材切片越界：$crop"}
        }
    }
    val scenicAssets:List<ScenicAsset> = buildList {
        val chapterAssets=Array(4){mutableListOf<Pair<Int,Int>>()}
        fun assign(family:Int,count:Int,offset:Int){
            for(i in 0 until count)chapterAssets[(i+offset)%4].add(family to i)
        }
        assign(0,grounds.size,0)
        assign(1,architecture.size,1)
        assign(2,puzzles.size,2)
        assign(3,decorations.size,0)
        // These original sprites are smaller variants of the new art and are
        // used as tiny details. The two people have their own full turnarounds.
        assign(4,14,3)
        for(chapter in 0..3){
            val width=if(chapter==3)9 else 12
            val slots=buildList {
                for(y in listOf(1,15,0,16,-1,17,-2,18,-3,19))for(x in 0 until width)
                    add(StarCell(chapter*15+x,y))
            }
            require(chapterAssets[chapter].size<=slots.size)
            chapterAssets[chapter].forEachIndexed{i,(family,index)->
                add(ScenicAsset(family,if(family==4)index+2 else index,slots[i]))
            }
        }
    }
    fun DrawScope.scenery(asset:ScenicAsset,point:Offset,t:Float){
        when(asset.family){
            0->ground(asset.index,point,t*.72f)
            1->arch(asset.index,point,t*1.55f)
            2->puzzle(asset.index,point,t*1.40f)
            3->decoration(asset.index,point,t*1.50f)
            4->{
                val cw=atlas.width/4;val ch=atlas.height/4
                val w=(t*1.15f).roundToInt().coerceAtLeast(1)
                val h=(w*ch.toFloat()/cw).roundToInt().coerceAtLeast(1)
                drawImage(atlas,srcOffset=IntOffset(asset.index%4*cw,asset.index/4*ch),
                    srcSize=IntSize(cw,ch),dstOffset=IntOffset((point.x-w*.5f).roundToInt(),(point.y-h).roundToInt()),
                    dstSize=IntSize(w,h))
            }
        }
    }
    fun DrawScope.portrait(isPartner:Boolean,point:Offset,width:Float,expression:Int=0){
        val centers=if(isPartner)intArrayOf(414,480,550,618,684) else intArrayOf(35,105,175,245,315)
        cut(characters,c(centers[expression.coerceIn(0,4)]-32,462,64,78),point,width)
    }
    private fun DrawScope.cut(image:ImageBitmap,crop:Crop,point:Offset,width:Float,foot:Float=0f,
                              alpha:Float=1f){
        val sx=(crop.x*image.width/724f).roundToInt()
        val sy=(crop.y*image.height/543f).roundToInt()
        val sw=(crop.w*image.width/724f).roundToInt().coerceIn(1,image.width-sx)
        val sh=(crop.h*image.height/543f).roundToInt().coerceIn(1,image.height-sy)
        val w=width.roundToInt().coerceAtLeast(1)
        val h=(w*sh.toFloat()/sw).roundToInt().coerceAtLeast(1)
        drawImage(image,srcOffset=IntOffset(sx,sy),srcSize=IntSize(sw,sh),
            dstOffset=IntOffset((point.x-w*.5f).roundToInt(),(point.y-h+foot).roundToInt()),
            dstSize=IntSize(w,h),alpha=alpha)
    }
    fun DrawScope.ground(index:Int,point:Offset,t:Float)=cut(terrain,grounds[index%grounds.size],point,t*2f,t*.70f)
    fun DrawScope.arch(index:Int,point:Offset,width:Float)=cut(terrain,architecture[index%architecture.size],point,width,width*.10f)
    fun DrawScope.puzzle(index:Int,point:Offset,width:Float)=cut(mechanisms,puzzles[index%puzzles.size],point,width,width*.10f)
    fun DrawScope.decoration(index:Int,point:Offset,width:Float)=cut(decor,decorations[index%decorations.size],point,width,width*.10f)
    fun DrawScope.actor(isPartner:Boolean,point:Offset,width:Float,dx:Int,dy:Int,moving:Boolean,frame:Int,pose:String="idle"){
        // Nine turnarounds per character; walking poses use the separate action row.
        val centers=intArrayOf(55,136,212,285,361,438,514,590,667)
        val direction=when{
            dx>0&&dy<0->3
            dx<0&&dy<0->5
            dx<0&&dy>0->7
            dx>0&&dy>0->1
            dx==0&&dy<0->4
            dx==0&&dy>0->0
            dx<0->6
            dx>0->2
            else->8
        }
        val frontWalk=moving&&dy>=0
        val actionY=if(isPartner)377 else 149
        val crop=if(!moving&&pose=="mechanism")c(29+frame.coerceIn(0,2)*86,actionY,90,74)
        else if(!moving&&pose=="talk")c(intArrayOf(317,384,454)[frame.coerceIn(0,2)],actionY,76,74)
        else if(!moving&&pose=="rest")c(if(frame%2==0)562 else 635,actionY,72,74)
        else if(frontWalk){
            val walks=intArrayOf(56,142,228,312,396,480,567,650)
            c(walks[(frame%8+8)%8]-33,if(isPartner)302 else 80,66,72)
        }else c(centers[direction]-34,if(isPartner)227 else 0,68,79)
        if(frontWalk&&dx<0)scale(-1f,1f,point){cut(characters,crop,point,width,width*.08f)}
        else { val w=if(!moving&&pose=="mechanism")width*1.4f else width;cut(characters,crop,point,w,w*.08f) }
    }
    fun DrawScope.chapter(index:Int,point:Offset,width:Float,alpha:Float=1f){
        cut(chapters,c(index%2*362,index/2*271,362,271),point,width,0f,alpha)
    }
    companion object {
        val required=listOf("terrain","mechanisms","decor","characters","chapters","atlas")
        fun load(context:Context):StarBridgeArt {
            fun read(name:String):ImageBitmap=context.assets.open("starbridge/$name.webp").use{
                val image=BitmapFactory.decodeStream(it)?:error("无法解码 $name")
                require(image.width>=1000 && image.height>=1000){"原画尺寸异常：$name"}
                image.asImageBitmap()
            }
            return StarBridgeArt(read("terrain"),read("mechanisms"),read("decor"),
                read("characters"),read("chapters"),read("atlas"))
        }
    }
}
