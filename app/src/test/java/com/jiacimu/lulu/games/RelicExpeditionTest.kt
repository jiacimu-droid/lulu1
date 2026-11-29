package com.jiacimu.lulu.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelicExpeditionTest {
    private fun run(seed:Int, difficulty:RelicDifficulty) = RelicExpedition.create(
        RelicEscapeWorld.create(seed,1,emptyList(),1,1,difficulty=difficulty),
    )

    @Test fun everyDifficultySpawnsItsReachableQuota() {
        for(seed in 1..32) for((difficulty, layout) in RelicExpedition.layouts) {
            val world=run(seed,difficulty)
            assertEquals(layout.crates, (2..6).map{grade -> world.chests.count{it.visibleGrade==grade}})
            assertEquals(layout.guards,world.mobs.size)
            assertEquals(layout.floors*RelicExpedition.floorHeight,world.h)
            val visited=mutableSetOf(world.hero.x to world.hero.y)
            val queue=ArrayDeque(visited)
            while(queue.isNotEmpty()) {
                val (x,y)=queue.removeFirst()
                val link=RelicExpedition.linkTarget(world,x,y)
                val steps=RelicEscapeRules.adjacentSteps(world,x,y)+listOfNotNull(link?.let{it.x to it.y})
                steps.filter(visited::add).forEach(queue::addLast)
            }
            assertTrue(world.chests.all{(it.x to it.y) in visited})
            assertTrue((world.exitX to world.exitY) in visited)
            assertEquals(world, RelicRun.read(world.json()))
        }
    }

    @Test fun appraisalPersistsAndLightModeCapsAtPurple() {
        for(seed in 1..120) {
            val light=run(seed,RelicDifficulty.EASY)
            val hell=run(seed,RelicDifficulty.HELL)
            for(world in listOf(light,hell)) for(chest in world.chests) {
                val loot=RelicEscapeRules.treasure(world,chest)
                assertTrue(loot.grade>=chest.visibleGrade)
                assertTrue(loot.name in RelicExpedition.namesByGrade[loot.grade-2])
                assertEquals(loot,RelicEscapeRules.treasure(requireNotNull(RelicRun.read(world.json())),chest))
                if(world==light)assertTrue(loot.grade<=3)
            }
        }
    }

    @Test fun prismOnlyFromRedChestAndAppraisalHasStableBounds() {
        for(difficulty in RelicDifficulty.entries) {
            val world=run(7,difficulty)
            assertTrue(world.chests.none{it.visibleGrade==6})
            assertEquals(1,world.lootRulesVersion)
            for(seed in 1..2000) for(chest in world.chests) {
                val loot=RelicExpedition.treasure(world.copy(seed=seed),chest)
                if(loot.grade==6) {
                    assertEquals(5,chest.visibleGrade)
                    assertTrue(loot.value in 180000..1000000)
                }
            }
        }
        assertEquals(50,RelicExpedition.prismChance(RelicDifficulty.HARD))
        assertEquals(200,RelicExpedition.prismChance(RelicDifficulty.NIGHTMARE))
        assertEquals(800,RelicExpedition.prismChance(RelicDifficulty.HELL))
    }

    @Test fun newBladeCanHitDiagonalAndDamagesArmor() {
        val world=run(12,RelicDifficulty.EASY)
        val h=world.hero
        val enemy=RelicMob(999,h.x+1,h.y+1,6,1)
        val s=world.copy(mobs=listOf(enemy))
        assertTrue(RelicArsenal.canHit(s,enemy.x,enemy.y))
        assertEquals(3,RelicArsenal.damage(s,enemy))
        assertTrue(RelicArsenal.sweepDamage(s,enemy)>=4)
    }

    @Test fun fractionalMovementAndStairTravelAreAuthoritative() {
        val world=run(12,RelicDifficulty.HELL).copy(mobs=emptyList())
        val partial=RelicExpedition.travel(world,100 to 100,emptySet())
        assertEquals(world.hero,partial.hero)
        assertTrue(partial.offsetX>0 && partial.offsetY>0)
        assertEquals(0,partial.turns)
        val moved=List(3){100 to 100}.fold(partial){state,direction ->
            RelicExpedition.travel(state,direction,emptySet())
        }
        assertEquals(world.hero.x+1,moved.hero.x)
        assertEquals(world.hero.y+1,moved.hero.y)
        assertEquals(1,moved.turns)
        val stairs=world.sites.first{it.kind=="stairs"}
        val top=world.copy(hero=world.hero.copy(x=stairs.x,y=stairs.y))
        val next=RelicEscapeRules.act(top,"traverse",stairs.x,stairs.y)
        assertEquals(1,next.hero.y/RelicExpedition.floorHeight)
        assertFalse(next.hero==top.hero)
    }

    @Test fun onePowerPerExpeditionAndCoverNeedsActualProximity() {
        val world=run(19,RelicDifficulty.HARD).copy(mobs=emptyList())
        val equipped=world.copy(relicPower=RelicCollectibles.CROWN_JEWEL)
        val reveal=RelicEscapeRules.act(equipped,"relic_power")
        assertTrue(reveal.relicPowerUsed)
        assertTrue(reveal.visible(world.exitX,world.exitY))
        assertEquals(reveal.turns,RelicEscapeRules.act(reveal,"relic_power").turns)
        val hero=world.hero
        val teammate=RelicActor("partner",hero.x+3,hero.y)
        val withAlly=world.copy(allies=listOf(teammate))
        val cover=requireNotNull(RelicActorPlay.apply(withAlly,"partner",IslandActorChoice("guard_player","")))
        assertEquals("",cover.guardedBy)
        assertEquals("cover",cover.coopPlans["partner"]?.kind)
        val arrived=(1..3).fold(cover){state,_ ->
            RelicEscapeRules.act(state,"companion_tick",autonomousIds=setOf("partner"))
        }
        assertEquals("partner",arrived.guardedBy)
    }
}
