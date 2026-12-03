package com.jiacimu.lulu.games

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

// Review layouts feed the same production state and action rules as the regular map.
internal object ArcadeMaps {
    fun cloister(base: RelicRun, ambush: Boolean): RelicRun {
        val w=23; val h=17
        val cells=MutableList(w*h){1}
        fun room(x1:Int,y1:Int,x2:Int,y2:Int){ for(y in y1..y2)for(x in x1..x2)cells[y*w+x]=0 }
        room(1,2,6,6)     // approach and offering room
        room(3,6,4,14)    // outer cloister
        room(4,12,13,14)  // low-risk extraction route
        room(6,3,12,4)    // bell gallery
        room(10,3,15,8)   // atrium
        room(11,7,12,12)  // lift corridor
        room(14,7,20,8)   // causeway
        room(17,4,21,12)  // vault
        room(15,11,18,13) // side passage to the paired gate
        for ((x,y) in listOf(15 to 7, 16 to 7, 17 to 7, 17 to 10)) cells[y*w+x]=3
        cells[13*w+14]=1
        val chests=listOf(RelicChest(0,4,4,RelicTier.COMMON,grade=1),
            RelicChest(1,13,5,RelicTier.RARE,grade=3),RelicChest(2,20,6,RelicTier.PRECIOUS,grade=4),
            RelicChest(3,20,11,RelicTier.PRECIOUS,grade=5),
            RelicChest(4,6,5,RelicTier.COMMON,grade=0),
            RelicChest(5,11,4,RelicTier.RARE,grade=2))
        val mobs=buildList {
            if (ambush) add(RelicMob(90,3,7,5,0,alert=4))
            add(RelicMob(1,14,6,6+base.difficulty.monsterHp,1))
            if (base.difficulty!=RelicDifficulty.EASY) add(RelicMob(2,19,7,8+base.difficulty.monsterHp,2))
            if (base.difficulty==RelicDifficulty.HARD) add(RelicMob(3,18,11,9+base.difficulty.monsterHp,2))
        }
        val sites=listOf(RelicSite(0,9,3,"alarm"),RelicSite(1,12,9,"echo"),
            RelicSite(2,11,6,"lens"),RelicSite(3,13,13,"seal_switch",linkId=4),
            RelicSite(4,14,13,"seal_gate",linkId=3),RelicSite(5,20,9,"altar"),
            RelicSite(6,9,13,"supply"),RelicSite(7,19,8,"trap"))
        val run=base.copy(w=w,h=h,tiles=cells,hero=base.hero.copy(x=3,y=4),
            allies=base.allies.mapIndexed { index, a -> a.copy(x=2+index,y=3) },
            chests=chests,mobs=mobs,exitX=6,exitY=13,seen=emptySet(),sites=sites,
            notice="进了回声遗迹。近处有一只箱子，外廊通向撤离门。",
            events=emptyList())
        return RelicEscapeRules.reveal(run)
    }
}
