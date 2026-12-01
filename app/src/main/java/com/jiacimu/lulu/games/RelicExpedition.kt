package com.jiacimu.lulu.games

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.random.Random

internal data class RelicExpeditionLayout(
    val crates: List<Int>, val promotions: List<Int>, val floors: Int, val guards: Int,
    val detail: String,
)

internal object RelicExpedition {
    const val floorHeight = 16
    val layouts = linkedMapOf(
        RelicDifficulty.EASY to RelicExpeditionLayout(listOf(4, 1, 0, 0, 0), listOf(8, 0, 0, 0), 1, 1, "一层外廊 · 短撤离路线"),
        RelicDifficulty.BASIC to RelicExpeditionLayout(listOf(5, 2, 0, 0, 0), listOf(14, 6, 0, 0), 1, 2, "一层双路 · 拉闸打开近路"),
        RelicDifficulty.NORMAL to RelicExpeditionLayout(listOf(6, 3, 1, 0, 0), listOf(22, 12, 3, 0), 2, 4, "地下侧室 · 双向楼梯"),
        RelicDifficulty.HARD to RelicExpeditionLayout(listOf(7, 4, 2, 1, 0), listOf(32, 20, 10, 2), 2, 6, "两层宝库 · 裂墙近路"),
        RelicDifficulty.NIGHTMARE to RelicExpeditionLayout(listOf(7, 5, 3, 2, 0), listOf(42, 30, 16, 5), 2, 9, "两层密室 · 楼梯与传送"),
        RelicDifficulty.HELL to RelicExpeditionLayout(listOf(7, 5, 4, 3, 0), listOf(52, 40, 24, 9), 3, 12, "三层禁地 · 裂墙、传送与传说宝库"),
    )

    val namesByGrade = listOf(
        RelicCollectibles.namesFor(RelicTier.COMMON),
        RelicCollectibles.namesFor(RelicTier.RARE),
        listOf("黄金天球仪", "冰魄竖琴", "王室密匣", "遗迹王印", "星河沙漏"),
        listOf("星穹冠冕", "永夜结晶", "黎明权杖"),
        listOf(RelicCollectibles.CROWN_JEWEL),
    )

    val powers = linkedMapOf(
        "月银胸针" to ("听辨" to "标出同层附近守卫的位置"),
        "黄金天球仪" to ("测绘" to "揭开撤离门附近的地形"),
        "冰魄竖琴" to ("引声" to "在身后放出声响，吸引附近巡逻守卫"),
        "王室密匣" to ("护身" to "回复2点生命，并格挡一次攻击"),
        "遗迹王印" to ("开锁" to "无需消耗道具，拆开附近的一道裂墙"),
        "星河沙漏" to ("迟滞" to "打断附近守卫正在准备的攻击"),
        "星穹冠冕" to ("缄默" to "关闭当层的警钟，阻止开箱引来的增援"),
        "永夜结晶" to ("退敌" to "让附近守卫暂时失去警觉"),
        "黎明权杖" to ("回春" to "回复3点生命，附近活着的队友各回复2点"),
        RelicCollectibles.CROWN_JEWEL to ("引路" to "揭开本层与撤离门附近的地形"),
    )

    // Basis points: only a physical red chest can yield a prismatic treasure.
    fun prismChance(difficulty: RelicDifficulty): Int = when(difficulty) {
        RelicDifficulty.HARD -> 50
        RelicDifficulty.NIGHTMARE -> 200
        RelicDifficulty.HELL -> 800
        else -> 0
    }

    fun prismValue(random: Random): Int = when(random.nextInt(100)) {
        in 0..64 -> random.nextInt(180000,280000)
        in 65..89 -> random.nextInt(280000,450000)
        in 90..96 -> random.nextInt(450000,800000)
        else -> random.nextInt(800000,1000001)
    }

    fun treasure(run: RelicRun, chest: RelicChest): RelicLoot {
        val random = Random(run.seed xor (chest.id * 7919))
        val chances = layouts.getValue(run.difficulty).promotions
        var grade = chest.visibleGrade.coerceIn(2, 6)
        if(run.lootRulesVersion==0) {
            while (grade < 6 && random.nextInt(100) < chances[grade - 2]) grade++
        } else if(grade==5) {
            if(random.nextInt(10000)<prismChance(run.difficulty))grade=6
        } else {
            while (grade < 5 && random.nextInt(100) < chances[grade - 2]) grade++
        }
        val quality = RelicQuality.at(grade)
        val names = namesByGrade[grade - 2]
        return RelicLoot(run.id + ":chest:" + chest.id, names[random.nextInt(names.size)],
            quality.tier, if(grade==6) { if(run.lootRulesVersion==0)180000 else prismValue(random) }
            else quality.minimum + random.nextInt(quality.spread), grade)
    }

    fun mobMaxHp(kind: Int, difficulty: RelicDifficulty, level: Int = 1, newExpedition: Boolean = true): Int =
        if (newExpedition) {
            (4 + kind * 2 + when (difficulty) {
                RelicDifficulty.EASY -> -2
                RelicDifficulty.BASIC -> -1
                RelicDifficulty.NORMAL -> 0
                RelicDifficulty.HARD -> 1
                RelicDifficulty.NIGHTMARE -> 2
                RelicDifficulty.HELL -> 4
            }).coerceAtLeast(3)
        } else {
            ((if (kind == 3) 12 + level * 2 else 7 + kind * 3 + level) + difficulty.monsterHp).coerceAtLeast(3)
        }

    fun create(base: RelicRun): RelicRun {
        val room = layouts.getValue(base.difficulty)
        val width = 23
        val height = room.floors * floorHeight
        val tiles = MutableList(width * height) { 1 }
        val random = Random(base.seed)
        val sites = mutableListOf<RelicSite>()
        fun carve(x1: Int, y1: Int, x2: Int, y2: Int, offset: Int) {
            for (y in y1..y2) for (x in x1..x2) tiles[(offset+y)*width+x] = 0
        }
        fun link(kind: String, x1: Int, y1: Int, x2: Int, y2: Int) {
            val id = sites.size
            sites += RelicSite(id,x1,y1,kind,linkId=id+1)
            sites += RelicSite(id+1,x2,y2,kind,linkId=id)
        }
        fun site(x: Int, y: Int, kind: String) { sites += RelicSite(sites.size,x,y,kind) }
        for (floor in 0 until room.floors) {
            val offset = floor * floorHeight
            val variant = ((base.seed xor (floor * 31 + 17)) and Int.MAX_VALUE) % 3
            carve(1,2,6,6,offset)
            carve(3,6,4,13,offset)
            carve(4,11,11,13,offset)
            carve(6,3,12,4,offset)
            carve(10,2,15,7,offset)
            carve(14,6,21,8,offset)
            carve(17,3,21,12,offset)
            // Seeded architectural variations keep routes fresh while guaranteeing connectivity.
            when (variant) {
                0 -> {
                    // Grand central sanctuary pillar hall + side colonnade
                    carve(6,6,9,10,offset)
                    tiles[(8+offset)*width+7] = 1
                    tiles[(8+offset)*width+8] = 1
                    carve(13,9,16,10,offset)
                }
                1 -> {
                    // Twin vault galleries + northern flank corridor
                    carve(7,2,10,3,offset)
                    carve(15,2,20,3,offset)
                    carve(5,8,8,10,offset)
                    carve(13,7,14,11,offset)
                }
                else -> {
                    // Crypt cross-bridge + southern side alcove
                    carve(6,7,11,8,offset)
                    carve(7,8,8,12,offset)
                    carve(16,9,20,10,offset)
                    tiles[(5+offset)*width+19] = 1
                }
            }
            if (floor > 0 || base.difficulty != RelicDifficulty.EASY) {
                carve(10,9,15,13,offset)
                carve(11,7,12,9,offset)
                carve(16,11,17,12,offset)
                link("seal_switch", 14,12+offset,15,12+offset)
                sites[sites.lastIndex] = sites.last().copy(kind="seal_gate")
                tiles[(12+offset)*width+15] = 1
            }
            if (floor > 0) {
                carve(6,10,9,12,offset)
                carve(9,7,10,11,offset)
                site(14,4+offset,"trap")
                site(18,9+offset,"alarm")
            }
            if (floor > 0 && base.difficulty.ordinal >= RelicDifficulty.HARD.ordinal) {
                carve(15,3,17,4,offset)
                tiles[(3+offset)*width+16] = 1
                tiles[(4+offset)*width+16] = 1
                site(16,4+offset,"breach")
            }
            if (floor + 1 < room.floors)
                link("stairs",19,11+offset,3,4+offset+floorHeight)
        }
        if (base.difficulty.ordinal >= RelicDifficulty.NIGHTMARE.ordinal) {
            link("portal",18,4+(room.floors-1)*floorHeight,7,12)
            sites[sites.lastIndex]=sites.last().copy(kind="portal_locked")
        }
        site(12,5,"lens")
        site(5,12,"supply")
        val entry = 3 to 4
        val exit = 4 to 12
        val allies = base.allies.mapIndexed { i, actor -> actor.copy(x=2+i,y=3) }
        val occupied = (sites.map { it.x to it.y } + allies.map { it.x to it.y } + listOf(entry,exit)).toMutableSet()
        // Distribute early boxes near entry and rare boxes deeper in the route.
        // Within a region, a run's seed picks among equally reachable positions.
        val vault = (0 until room.floors).flatMap { floor ->
            val offset=floor*floorHeight
            listOf(4 to 4,6 to 5,4 to 8,10 to 3,12 to 4,14 to 5,15 to 7,
                18 to 5,20 to 6,20 to 9,18 to 10,20 to 12).map { (x,y) -> x to y+offset }
        }.filter { it !in occupied && tiles[it.second*width+it.first]==0 }
        val remaining = vault.toMutableList()
        val chests = room.crates.flatMapIndexed { i, count -> List(count){i+2} }.mapIndexed { id, grade ->
            val (x,y) = if (grade==2) remaining.take(5).random(random)
                else remaining.takeLast(if(grade>=5) 4 else minOf(remaining.size,8)).random(random)
            remaining.remove(x to y)
            occupied += x to y
            RelicChest(id,x,y,RelicQuality.at(grade).tier,grade=grade)
        }
        val guardCells = tiles.indices.asSequence().filter { tiles[it]==0 }
            .map { it%width to it/width }.filter { (x,y) ->
                (x to y) !in occupied && abs(x-entry.first)+abs(y-entry.second)>7 &&
                    (y>=floorHeight || abs(x-exit.first)+abs(y-exit.second)>3)
            }.toList().shuffled(random)
        val guards = mutableListOf<RelicMob>()
        for (position in guardCells) {
            if (guards.size>=room.guards) break
            val (x,y)=position
            if (guards.any { abs(it.x-x)+abs(it.y-y) < 3 }) continue
            val kind = if (guards.size==room.guards-1 && room.guards>=6) 3 else guards.size%3
            guards += RelicMob(guards.size,x,y, mobMaxHp(kind, base.difficulty, base.level, true), kind)
        }
        return RelicEscapeRules.reveal(base.copy(
            w=width,h=height,tiles=tiles,hero=base.hero.copy(x=entry.first,y=entry.second),
            allies=allies,chests=chests,mobs=guards,exitX=exit.first,exitY=exit.second,
            sites=sites,seen=emptySet(),events=emptyList(),newExpedition=true,lootRulesVersion=1,
        )).log("player","enter","进入遗迹 · ${base.difficulty.label} · ${chests.size}个宝箱")
    }

    /** Keep the fractional player pose in the save; spend a turn only after crossing floor space. */
    fun travel(run:RelicRun, direction:Pair<Int,Int>, allies:Set<String>, realtime:Boolean = false):RelicRun {
        if(run.phase !in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT))return run
        val (rawX,rawY)=direction
        val dx=rawX.coerceIn(-100,100)
        val dy=rawY.coerceIn(-100,100)
        val magnitude=hypot(dx.toDouble(),dy.toDouble()).coerceAtLeast(100.0)
        val stepScale = if (realtime) 40 else 28
        val sx=run.offsetX+(dx*stepScale/magnitude).roundToInt()
        val sy=run.offsetY+(dy*stepScale/magnitude).roundToInt()
        fun crossing(offset:Int)=when { offset>=50 -> 1; offset<=-50 -> -1; else -> 0 }
        val cx=crossing(sx); val cy=crossing(sy)
        if(cx==0 && cy==0)return run.copy(offsetX=sx,offsetY=sy)
        val x=run.hero.x; val y=run.hero.y
        fun pass(nx:Int,ny:Int)=RelicEscapeRules.canStep(run,x,y,nx,ny) &&
            run.mobs.none { it.hp>0 && it.x==nx && it.y==ny }
        val (tx,ty)=when {
            pass(x+cx,y+cy) -> cx to cy
            cx!=0 && pass(x+cx,y) -> cx to 0
            cy!=0 && pass(x,y+cy) -> 0 to cy
            else -> return run.copy(offsetX=sx.coerceIn(-34,34),offsetY=sy.coerceAtLeast(-34).coerceAtMost(34))
        }
        val next=RelicEscapeRules.act(run,"move",x+tx,y+ty,autonomousIds=allies,
            advanceExtraction=false, skipEnemyTurn=realtime)
        return next.copy(offsetX=(sx-tx*100).coerceIn(-49,49),offsetY=(sy-ty*100).coerceIn(-49,49))
    }

    fun linkTarget(run: RelicRun, x: Int, y: Int, stairsOnly: Boolean = false): RelicSite? {
        val link = run.sites.firstOrNull {
            it.x==x && it.y==y && (it.kind=="stairs" || (!stairsOnly && it.kind=="portal"))
        } ?: return null
        return run.sites.firstOrNull {
            it.id==link.linkId && it.linkId==link.id &&
                (it.kind==link.kind || link.kind=="portal" && it.kind=="portal_locked")
        }
    }

    fun usePower(run: RelicRun): RelicRun? {
        val name=run.relicPower
        val (label, _) = powers[name] ?: return null
        if (run.relicPowerUsed) return null
        val hero=run.hero
        fun near(x:Int,y:Int,range:Int=5)=RelicEscapeRules.distance(hero.x,hero.y,x,y)<=range
        fun reveal(radius:Int,aroundExit:Boolean=false): Set<Int> = run.seen+run.tiles.indices.filter { i ->
            (i/run.w/floorHeight==hero.y/floorHeight && near(i%run.w,i/run.w,radius)) ||
                (aroundExit && RelicEscapeRules.distance(i%run.w,i/run.w,run.exitX,run.exitY)<=5)
        }
        val next=when(name) {
            "月银胸针" -> run.copy(seen=run.seen+run.mobs.filter { it.hp>0 && near(it.x,it.y,7) }.map{run.index(it.x,it.y)})
            "黄金天球仪" -> run.copy(seen=reveal(0,true))
            "冰魄竖琴" -> {
                val lure=(listOf(hero.x-3 to hero.y,hero.x to hero.y-3,hero.x+3 to hero.y,hero.x to hero.y+3))
                    .firstOrNull { run.walk(it.first,it.second) } ?: return null
                run.copy(lureX=lure.first,lureY=lure.second,lureTurns=4)
            }
            "王室密匣" -> run.copy(hero=hero.copy(hp=(hero.hp+2).coerceAtMost(10)),guarding=true)
            "遗迹王印" -> {
                val wall=run.sites.firstOrNull { it.kind=="breach" && !it.spent && near(it.x,it.y,2) } ?: return null
                breach(run,wall)
            }
            "星河沙漏" -> run.copy(mobs=run.mobs.map{if(near(it.x,it.y))it.copy(windup=false,staggered=true) else it})
            "星穹冠冕" -> run.copy(sites=run.sites.map{if(it.kind=="alarm" && it.y/floorHeight==hero.y/floorHeight)it.copy(spent=true) else it})
            "永夜结晶" -> run.copy(mobs=run.mobs.map{if(near(it.x,it.y,6))it.copy(alert=0,windup=false,staggered=true) else it})
            "黎明权杖" -> run.copy(hero=hero.copy(hp=(hero.hp+3).coerceAtMost(10)),allies=run.allies.map{
                if(it.hp>0 && near(it.x,it.y,3)) it.copy(hp=(it.hp+2).coerceAtMost(10)) else it
            })
            else -> run.copy(seen=reveal(run.w+floorHeight,true))
        }
        return next.copy(relicPowerUsed=true).log("player","relic_power","$name · $label")
    }

    fun breach(run: RelicRun, wall: RelicSite): RelicRun {
        val tiles=run.tiles.toMutableList()
        tiles[run.index(wall.x,wall.y)]=0
        return run.copy(tiles=tiles,sites=run.sites.map{if(it.id==wall.id)it.copy(spent=true) else it})
    }
}
