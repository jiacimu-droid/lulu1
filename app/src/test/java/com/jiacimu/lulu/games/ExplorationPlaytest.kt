package com.jiacimu.lulu.games

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class ExplorationPlaytest {
    @Test fun relicSurveyRevealsFogCostsTurnAndCannotBeFarmed() {
        val run=RelicEscapeWorld.create(431,2,emptyList(),2,1).copy(mobs=emptyList())
        assertTrue(RelicEscapeRules.canSurvey(run))
        val surveyed=RelicEscapeRules.act(run,"survey")
        assertEquals(run.turns+1,surveyed.turns)
        assertTrue(surveyed.seen.size>run.seen.size)
        assertEquals(run.chests,surveyed.chests)
        assertEquals(run.hero.bag,surveyed.hero.bag)
        val restored=RelicRun.read(JSONObject(surveyed.json().toString()))!!
        assertEquals(surveyed.seen,restored.seen)
        val explored=surveyed.copy(seen=surveyed.tiles.indices.toSet())
        assertFalse(RelicEscapeRules.canSurvey(explored))
        val rejected=RelicEscapeRules.act(explored,"survey")
        assertEquals(explored.turns,rejected.turns)
        assertEquals(explored.hero.bag,rejected.hero.bag)
    }
}
