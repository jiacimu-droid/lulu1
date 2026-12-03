package com.jiacimu.lulu.games

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class StarBridgeRulesTest {
    private fun move(s:StarRun,to:StarCell,partner:Boolean=false):StarRun {
        val from=if(partner)s.partner else s.player
        val route=requireNotNull(StarBridgeRules.path(s,from,to))
        return route.fold(s){a,p->StarBridgeRules.step(a,p,partner)}
    }
    @Test fun gatesRequireBothDistinctPlatesAndCorrectRune(){
        val a=StarRun()
        assertNull(StarBridgeRules.path(a,a.player,StarBridgeRules.fragment(0)))
        assertEquals(a,StarBridgeRules.step(a,StarBridgeRules.fragment(0),false))
        var s=move(a,StarBridgeRules.plate(0))
        s=move(s,StarBridgeRules.otherPlate(0),true)
        assertEquals(0,s.opened)
        s=move(s,StarBridgeRules.dial(0))
        s=StarBridgeRules.rotate(s)
        assertEquals(0,s.opened)
        s=move(s,StarBridgeRules.plate(0))
        assertEquals(1,s.opened)
        assertNotNull(StarBridgeRules.path(s,s.player,StarBridgeRules.fragment(0)))
        assertNull(StarBridgeRules.path(s,s.player,StarBridgeRules.fragment(1)))
    }
    @Test fun threeBridgesAndThreeFragmentsAndBothAtExitAreRequired(){
        var s=StarRun()
        for(i in 0..2){
            s=move(s,StarBridgeRules.dial(i))
            repeat(StarBridgeRules.answers[i]){s=StarBridgeRules.rotate(s)}
            s=move(s,StarBridgeRules.otherPlate(i),true)
            s=move(s,StarBridgeRules.plate(i))
            assertEquals(i+1,s.opened)
            s=move(s,StarBridgeRules.fragment(i))
            assertTrue(i in s.fragments)
        }
        s=move(s,StarBridgeRules.exit)
        assertFalse(s.complete)
        s=move(s,StarBridgeRules.exit,true)
        assertTrue(s.complete)
        assertEquals(3,s.fragments.size)
        assertEquals(s,StarRun.restore(s.json().toString()))
    }
    @Test fun remoteRotationAndInvalidMoveCannotChangeState(){
        val s=StarRun()
        assertEquals(s,StarBridgeRules.rotate(s))
        assertEquals(s,StarBridgeRules.step(s,StarCell(-1,-1),false))
        assertFalse(StarBridgeRules.options(s).containsKey("exit"))
    }
}
