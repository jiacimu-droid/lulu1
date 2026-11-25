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
    @Test fun mixedRoomRendersEachOwnedObjectOnlyOnce() {
        val table=item("table","table","原木桌","xy:600,500")
        val gift=item("gift","world_gift_flower","鲜花","surface:table,0.5")
        val rug=item("rug","rug","地毯","xy:800,700")
        val art=item("art","wall_art","装饰画","xy:450,137")
        val stored=item("stored","chair","椅子","stored:xy:900,550")
        val props=buildDigitalRoomProps(listOf(table,gift,rug,art,stored))
        assertEquals(4,props.size)
        assertEquals(setOf("table","gift","rug","art"),props.map{it.item.id}.toSet())
        assertFalse(props.single{it.item.id=="gift"}.blocksMovement)
        assertFalse(props.single{it.item.id=="rug"}.blocksMovement)
        assertFalse(props.single{it.item.id=="art"}.blocksMovement)
    }
    @Test fun rotatedBedHasRotatedCollisionAndStoredFurnitureIsNotVisible() {
        val bed=item("bed","bed_cream","奶油软床","xy:600,500,rot:90")
        val props=buildDigitalRoomProps(listOf(bed))
        assertEquals(90,props.single().rotation)
        assertEquals(148f,props.single().bounds.width,.01f)
        assertEquals(245f,props.single().bounds.height,.01f)
        assertTrue(buildDigitalRoomProps(listOf(bed.copy(position="stored:"+bed.position))).isEmpty())
    }
    @Test fun attachedGiftHidesWithStoredTableAndReturnsAtOriginalPosition() {
        val table=item("table","table","原木桌","xy:600,500")
        val gift=item("gift","world_gift_plush","毛绒玩偶","surface:table,0.5")
        assertEquals(2,buildDigitalRoomProps(listOf(table,gift)).size)
        assertTrue(buildDigitalRoomProps(listOf(table.copy(position="stored:"+table.position),gift)).isEmpty())
    }
    @Test fun depthOrderingHonorsFurnitureAndRestingPerson() {
        val sofa=item("sofa","sofa_cream","奶油沙发","xy:600,500")
        val props=buildDigitalRoomProps(listOf(sofa))
        fun actor(id:String,y:Float,resting:String?=null)=WorldSceneActor(id,WorldVector(600f,y),1f,if(resting==null)ResidentPose.STAND else ResidentPose.SIT,androidx.compose.ui.graphics.Color.White,com.jiacimu.lulu.games.SkyfallLedger.WorldAppearance(),false,restingOn=resting)
        val order=worldDepthNodes(props,listOf(actor("behind",400f),actor("seated",500f,"sofa"),actor("front",650f))).map{it.actor?.id ?: it.prop?.item?.id}
        assertEquals(listOf("behind","sofa","seated","front"),order)
    }
    @Test fun rotatedBedCanBeUsedFromItsPhysicalEdge() {
        val bed=item("bed","bed_cream","奶油软床","xy:600,500,rot:90")
        val prop=buildDigitalRoomProps(listOf(bed)).single()
        val approach=digitalItemApproachPoint(prop,listOfNotNull(prop.obstacle))!!
        assertTrue(approach.distanceTo(prop.bounds.center)>142f)
        assertEquals(76f,roomPropDistance(approach,prop),.01f)
        assertNotNull(digitalItemApproachPoint(prop,listOfNotNull(prop.obstacle),WorldVector(400f,800f)))
    }
    @Test fun attachmentPreviewMatchesCommittedLayoutAndHitOrder() {
        val table=item("table","table","原木桌","xy:600,500")
        val gift=item("gift","world_gift_flower","鲜花","surface:table,0.5")
        val rug=item("rug","rug","地毯","xy:600,500")
        val props=buildDigitalRoomProps(listOf(table,gift,rug))
        val flower=props.single{it.item.id=="gift"}
        assertEquals("gift",roomPropHit(props,flower.bounds.center)?.item?.id)
        val moved=previewRoomFurniture(props,"table",WorldVector(900f,650f),90)
        val committed=buildDigitalRoomProps(listOf(table.copy(position="xy:900,650,rot:90"),gift,rug))
        assertEquals(committed.single{it.item.id=="gift"}.bounds,moved.single{it.item.id=="gift"}.bounds)
        assertEquals(committed.single{it.item.id=="table"}.bounds,moved.single{it.item.id=="table"}.bounds)
        assertEquals(3,moved.size)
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
