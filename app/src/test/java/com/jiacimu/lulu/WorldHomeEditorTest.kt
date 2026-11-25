package com.jiacimu.lulu

import com.jiacimu.lulu.data.DigitalWorldItem
import com.jiacimu.lulu.games.WorldVector
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class WorldHomeEditorTest {
    private fun item(id:String,type:String,name:String,pos:String)=DigitalWorldItem(id,"__world_owner__",type,name,name,pos,Instant.EPOCH,Instant.EPOCH)
    @Test fun surfaceGiftFollowsItsFurnitureAndDoesNotBlockMovement() {
        val table=item("table","table","原木桌","xy:600,500")
        val gift=item("gift","world_gift_flower","鲜花","待布置")
        val original=buildDigitalRoomProps(listOf(table,gift))
        val surface=giftSurfacePosition(original,"gift",WorldVector(600f,500f))
        assertNotNull(surface)
        val arranged=buildDigitalRoomProps(listOf(table,gift.copy(position=surface!!)))
        val flower=arranged.first{it.item.id=="gift"}
        assertFalse(flower.blocksMovement)
        val moved=buildDigitalRoomProps(listOf(table.copy(position="xy:900,650"),gift.copy(position=surface)))
        assertEquals(300f,moved.first{it.item.id=="gift"}.bounds.center.x-flower.bounds.center.x,.01f)
    }
    @Test fun exactCoordinatesAndFacingArePreserved() {
        val sofa=item("sofa","sofa_cream","奶油沙发","xy:600,500,flip")
        val props=buildDigitalRoomProps(listOf(sofa))
        val prop=props.single()
        assertEquals(600f,prop.bounds.center.x,.01f)
        assertTrue(prop.flipped)
        assertFalse(canPlaceOwnerFurniture(props,"sofa",WorldVector(20f,50f)))
        assertTrue(canPlaceOwnerFurniture(props,"sofa",WorldVector(900f,650f)))
    }
}
