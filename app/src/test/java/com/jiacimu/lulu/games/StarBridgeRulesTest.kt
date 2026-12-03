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
    private fun openGarden(initial:StarRun=StarRun()):StarRun {
        var s=move(initial,StarBridgeRules.dial(0))
        s=StarBridgeRules.rotate(s)
        s=move(s,StarBridgeRules.otherPlate(0),true)
        return move(s,StarBridgeRules.plate(0))
    }
    private fun openEcho(initial:StarRun):StarRun {
        var s=move(initial,StarBridgeRules.echoAnchor,true)
        for(i in StarBridgeRules.bellOrder){
            s=move(s,StarBridgeRules.bells[i])
            s=StarBridgeRules.ring(s,i)
        }
        return s
    }
    @Test fun bellSequenceNeedsPartnerAndWrongNoteResets(){
        var s=openGarden()
        s=move(s,StarBridgeRules.bells[0])
        s=StarBridgeRules.ring(s,0)
        assertEquals(0,s.bellProgress)
        s=move(s,StarBridgeRules.echoAnchor,true)
        s=StarBridgeRules.ring(s,0)
        assertEquals(1,s.bellProgress)
        s=move(s,StarBridgeRules.bells[1])
        s=StarBridgeRules.ring(s,1)
        assertEquals(0,s.bellProgress)
        assertEquals(1,s.opened)
        s=openEcho(s)
        assertEquals(2,s.opened)
        assertEquals(3,s.bellProgress)
    }
    @Test fun lightRelayNeedsMirrorAndBothLampsInOrder(){
        var s=openEcho(openGarden())
        s=move(s,StarBridgeRules.relays[0])
        s=StarBridgeRules.light(s,0)
        assertEquals(0,s.relayProgress)
        s=move(s,StarBridgeRules.mirror,true)
        s=move(s,StarBridgeRules.relays[1])
        s=StarBridgeRules.light(s,1)
        assertEquals(0,s.relayProgress)
        s=move(s,StarBridgeRules.relays[0])
        s=StarBridgeRules.light(s,0)
        s=move(s,StarBridgeRules.relays[1])
        s=StarBridgeRules.light(s,1)
        assertEquals(2,s.relayProgress)
        s=move(s,StarBridgeRules.dial(2))
        s=move(s,StarBridgeRules.relays[1],true)
        repeat(2){s=StarBridgeRules.rotate(s)}
        assertEquals(2,s.opened)
        s=move(s,StarBridgeRules.mirror,true)
        assertEquals(3,s.opened)
    }
    @Test fun threeBridgesAndThreeFragmentsAndBothAtExitAreRequired(){
        var s=openGarden()
        s=move(s,StarBridgeRules.fragment(0))
        s=openEcho(s)
        s=move(s,StarBridgeRules.fragment(1))
        s=move(s,StarBridgeRules.mirror,true)
        for(i in StarBridgeRules.relays.indices){
            s=move(s,StarBridgeRules.relays[i])
            s=StarBridgeRules.light(s,i)
        }
        s=move(s,StarBridgeRules.dial(2))
        repeat(2){s=StarBridgeRules.rotate(s)}
        assertEquals(3,s.opened)
        s=move(s,StarBridgeRules.fragment(2))
        s=move(s,StarBridgeRules.exit)
        assertFalse(s.complete)
        s=move(s,StarBridgeRules.exit,true)
        assertTrue(s.complete)
        assertEquals(3,s.fragments.size)
        assertEquals(s,StarRun.restore(s.json().toString()))
    }
    @Test fun optionalMemoriesAreIndependentAndSaved(){
        val s=move(StarRun(),StarBridgeRules.memoryCells[0])
        assertEquals(setOf(0),s.memories)
        assertEquals(0,s.opened)
        assertEquals(emptySet<Int>(),s.fragments)
        assertEquals(s,StarRun.restore(s.json().toString()))
    }
    @Test fun remoteRotationAndInvalidMoveCannotChangeState(){
        val s=StarRun()
        assertEquals(s,StarBridgeRules.rotate(s))
        assertEquals(s,StarBridgeRules.step(s,StarCell(-1,-1),false))
        assertFalse(StarBridgeRules.options(s).containsKey("exit"))
    }
}
