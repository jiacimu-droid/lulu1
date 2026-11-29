package com.jiacimu.lulu.games

import org.junit.Assert.assertEquals
import org.junit.Test

class RelicTacticalDecisionTest {
    @Test fun choosesExactlyOneOfferedActionAndDoesNotExecuteUnknownOptions() {
        assertEquals("open:2", RelicActorPlay.selectTactic(
            mapOf("action:none" to .2, "action:open:2" to .83,
                "action:attack:3" to .7, "action:unknown" to 1.0),
            listOf("none", "open:2", "attack:3")))
    }

    @Test fun uncertaintyOrPreferredSilenceKeepsCurrentPlan() {
        assertEquals("none", RelicActorPlay.selectTactic(
            mapOf("action:none" to .8, "action:attack:3" to .7),
            listOf("none", "attack:3")))
        assertEquals("none", RelicActorPlay.selectTactic(
            mapOf("action:none" to .1, "action:attack:3" to .49),
            listOf("none", "attack:3")))
        assertEquals("none", RelicActorPlay.selectTactic(emptyMap(), listOf("none")))
    }
}
