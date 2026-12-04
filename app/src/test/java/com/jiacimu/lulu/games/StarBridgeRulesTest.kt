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
    @Test fun cameraQuarterTurnsRoundTripWithoutChangingWorldCoordinates(){
        for(q in 0..3)for(dx in -3..3)for(dy in -3..3){
            val (x,y)=cameraDelta(dx,dy,q)
            assertEquals(dx to dy,cameraDelta(x,y,(4-q) and 3))
        }
    }
    @Test fun traversableTerracesPreserveAllLandmarks(){
        val s=StarRun(opened=3)
        val cells=(0..53).flatMap{x->(2..14).map{y->StarCell(x,y)}}.filter{StarBridgeRules.walkable(s,it)}
        assertTrue(cells.any{StarBridgeRules.elevation(it)==2})
        for(p in cells)for(n in StarBridgeRules.neighbors(p).filter{StarBridgeRules.walkable(s,it)}){
            assertTrue("Disconnected terrace: $p -> $n",StarBridgeRules.canStep(s,p,n))
        }
        val targets=StarBridgeRules.bells+StarBridgeRules.relays+StarBridgeRules.memoryCells+
            listOf(StarBridgeRules.exit,StarBridgeRules.mirror,StarBridgeRules.echoAnchor,
                StarBridgeRules.plate(0),StarBridgeRules.otherPlate(0),StarBridgeRules.dial(0),StarBridgeRules.dial(2))+
            (0..2).map(StarBridgeRules::fragment)
        targets.forEach{assertNotNull("Unreachable: $it",StarBridgeRules.path(s,s.player,it))}
    }
    @Test fun allSixHighResolutionWebpSheetsAreBundled(){
        val roots=listOf(java.io.File("src/main/assets/starbridge"),java.io.File("app/src/main/assets/starbridge"))
        val root=roots.firstOrNull{it.isDirectory}?:error("Star Bridge assets directory not found")
        val sizes=mapOf("terrain" to 400058L,"mechanisms" to 438008L,"decor" to 515366L,
            "characters" to 383448L,"chapters" to 196994L,"atlas" to 171238L)
        for((name,expected) in sizes){
            val file=java.io.File(root,"$name.webp")
            assertEquals("$name bytes",expected,file.length())
            val header=file.inputStream().use{it.readNBytes(12)}
            assertEquals("RIFF",String(header.copyOfRange(0,4),Charsets.US_ASCII))
            assertEquals("WEBP",String(header.copyOfRange(8,12),Charsets.US_ASCII))
        }
    }
    @Test fun interpolationMatchesEveryQuarterTurn(){
        for(quarter in 0..3)for(dx in -2..2)for(dy in -2..2){
            val (x,y)=cameraDelta(dx,dy,quarter)
            val p=starVisualOffset(dx.toFloat(),dy.toFloat(),1f,20f,quarter)
            assertEquals((x-y)*20f,p.x,.001f)
            assertEquals((x+y)*10f-10.4f,p.y,.001f)
        }
    }
    @Test fun explorationWingsAreReachableButCannotBypassGates(){
        val s=StarRun()
        assertNotNull(StarBridgeRules.path(s,s.player,StarBridgeRules.overlooks[0]))
        assertNotNull(StarBridgeRules.path(s,s.player,StarBridgeRules.overlooks[1]))
        assertNull(StarBridgeRules.path(s,s.player,StarBridgeRules.overlooks[2]))
        val found=move(s,StarBridgeRules.overlooks[0])
        assertEquals(setOf(0),found.discovered)
        assertEquals(found,StarRun.restore(found.json().toString()))
    }
    @Test fun joystickMovesInAllFourCameraDirections(){
        val s=StarRun(player=StarCell(5,8))
        for(q in 0..3)for(d in listOf(StarCell(1,0),StarCell(-1,0),StarCell(0,1),StarCell(0,-1))){
            val next=StarBridgeRules.directionalStep(s,d.x,d.y,q)!!
            assertTrue(StarBridgeRules.canStep(s,s.player,next))
        }
        assertFalse(StarBridgeRules.canStep(StarRun(),StarCell(11,8),StarCell(12,8)))
    }
    @Test fun reachableSetMatchesRoutesAndRespectsLockedBridges(){
        for(opened in 0..3){
            val s=StarRun(opened=opened)
            val reachable=StarBridgeRules.reachable(s,s.player)
            for(p in StarBridgeRules.overlooks+StarBridgeRules.memoryCells+listOf(StarBridgeRules.exit)){
                assertEquals("Reachability $opened $p",StarBridgeRules.path(s,s.player,p)!=null,p in reachable)
            }
            assertTrue(reachable.all{StarBridgeRules.walkable(s,it)})
        }
    }
    @Test fun freeMovementCanStopBetweenCellCentersAndSlideAtLockedBridge(){
        val s=StarRun(player=StarCell(11,8))
        val start=androidx.compose.ui.geometry.Offset(11f,8f)
        val fractional=starFreeMove(s,start,androidx.compose.ui.geometry.Offset(.23f,.13f))
        assertEquals(11.23f,fractional.x,.001f)
        assertEquals(8.13f,fractional.y,.001f)
        assertEquals(s.player,starCellAt(fractional))
        val nearEdge=androidx.compose.ui.geometry.Offset(11.45f,8f)
        val blocked=starFreeMove(s,nearEdge,androidx.compose.ui.geometry.Offset(.2f,.1f))
        assertEquals(11.45f,blocked.x,.001f)
        assertEquals(8.1f,blocked.y,.001f)
        assertEquals(s.player,starCellAt(blocked))
    }
    @Test fun continuousJoystickUsesAllAnglesAndCameraRotations(){
        val screen=androidx.compose.ui.geometry.Offset(.73f,-.41f)
        for(q in 0..3){
            val world=starWorldDirection(screen,q)
            val projected=starVisualOffset(world.x,world.y,0f,1f,q)
            assertEquals(screen.x,projected.x,.001f)
            assertEquals(screen.y,projected.y,.001f)
        }
    }
    @Test fun precisePositionRestoreIsCompatibleWithOldSavesAndRejectsWrongCell(){
        val s=StarRun()
        val center=androidx.compose.ui.geometry.Offset(s.player.x.toFloat(),s.player.y.toFloat())
        assertEquals(center,starPrecisePosition(s.json().toString(),s))
        val raw=s.json().put("preciseX",2.2).put("preciseY",8.3)
        val restored=starPrecisePosition(raw.toString(),s)
        assertEquals(2.2f,restored.x,.001f)
        assertEquals(8.3f,restored.y,.001f)
        assertEquals(center,starPrecisePosition(raw.put("preciseX",30).toString(),s))
    }
    @Test fun continuousTerrainOnlyHasWallsAtRealBoundaryOrHeightChange(){
        val s=StarRun()
        assertEquals(0f,starCliffDepth(s,StarCell(3,8),StarCell(4,8)),.001f)
        assertEquals(.52f,starCliffDepth(s,StarCell(6,8),StarCell(5,8)),.001f)
        assertEquals(1.65f,starCliffDepth(s,StarCell(11,8),StarCell(12,8)),.001f)
        assertEquals(.28f,starCliffDepth(s.copy(opened=1),StarCell(12,8),StarCell(12,9)),.001f)
    }
    @Test fun partnerHoldSurvivesSaveAndRestore(){
        val s=StarRun(partner=StarBridgeRules.otherPlate(0),following=false)
        val restored=StarRun.restore(s.json().toString())
        assertFalse(restored.following)
        assertEquals(s.partner,restored.partner)
        val legacy=s.json().apply{remove("following")}
        assertTrue(StarRun.restore(legacy.toString()).following)
    }
}
