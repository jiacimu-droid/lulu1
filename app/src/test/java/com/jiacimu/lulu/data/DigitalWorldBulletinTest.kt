package com.jiacimu.lulu.data

import org.junit.Assert.*
import com.jiacimu.lulu.games.LuluGameRecord
import com.jiacimu.lulu.games.LuluGameType
import org.junit.Test
import java.time.Instant

class DigitalWorldBulletinTest {
    @Test fun onlyConfirmedResidentAndPlaceAppearAsWorldNews() {
        val earlier = Instant.parse("2026-10-10T08:00:00Z")
        val later = Instant.parse("2026-10-11T08:00:00Z")
        val resident = DigitalWorldResident(
            id = "r1", name = "阿澈", identity = "在阅读馆整理藏书的常住居民",
            homeLocationCode = DigitalWorldStore.CLOUD_MEADOW, createdAt = later,
        )
        val place = DigitalWorldDiscoveredPlace(
            code = "shared:discovered:library",
            label = "青檐书廊", subtitle = "书廊",
            purpose = "书籍收藏与交流", connectedTo = listOf(DigitalWorldStore.CLOUD_MEADOW),
            createdByCharacterId = "role", createdAt = earlier,
        )
        val notices = DigitalWorldBulletin.collect(DigitalWorldState(), listOf(resident), listOf(place))
        assertEquals(listOf("resident:r1", "place:shared:discovered:library"), notices.map { it.id })
        assertTrue(notices[0].detail.contains("在阅读馆整理藏书"))
        assertTrue(notices[1].detail.contains("书籍收藏"))
    }

    @Test fun privateFriendRequestsAreNotPublicWorldNews() {
        val acceptedAt = Instant.parse("2026-11-02T06:00:00Z")
        val accepted = CharacterFriendRequest(
            id = "confirmed-a", fromId = "a", toId = "b", greeting = "",
            status = "accepted", createdAt = acceptedAt.minusSeconds(600),
            resolvedAt = acceptedAt,
        )
        val pending = CharacterFriendRequest(
            id = "pending-b", fromId = "b", toId = "c", greeting = "",
            status = "pending", createdAt = acceptedAt,
        )
        val receipts = DigitalWorldBulletin.collect(
            DigitalWorldState(), emptyList(), emptyList(), listOf(pending, accepted),
        )
        assertTrue(receipts.isEmpty())
    }

    @Test fun ambientAndOrdinaryMovementDoNotFloodTheAnnouncementBoard() {
        val at = Instant.parse("2026-10-11T08:00:00Z")
        val world = DigitalWorldState(events = listOf(
            DigitalWorldEvent("walk", "r", "walk", "普通走动", at),
            DigitalWorldEvent("furniture", "r", "build_home_item", "新建了一把椅子", at),
            DigitalWorldEvent("home", "r", "home_created", "建造了一处真正的家", at.minusSeconds(60)),
            DigitalWorldEvent("trip", "r", "visit_public_place", "个人行程", at),
            DigitalWorldEvent("place", "r", "new_location", "公共地点开放", at),
        ))
        // This test verifies ONLY the explicitly supplied persisted world
        // events. The default friendships argument reads a mutable global
        // store, so unrelated accepted friendships from earlier tests must
        // not inflate this isolated notice count.
        val notices = DigitalWorldBulletin.collect(
            world, emptyList(), emptyList(), friendships = emptyList())
        assertEquals(listOf("event:place"), notices.map { it.id })
        assertTrue(notices.single().detail.contains("公共地点"))
    }
    @Test fun personalGamesStayOutOfPublicBulletin() {
        val at = Instant.parse("2026-11-15T09:00:00Z")
        val physical = LuluGameRecord(
            id = "solo-relic-physical", type = LuluGameType.RelicEscape,
            title = "迷雾摸金", score = 0, rewardCoins = 0,
            characterId = "role-solo", playedWithCharacter = false,
            characterSolo = true,
            summary = "暂时结束本段游玩，背包战利品尚未撤离归仓；本段真实行动40回合。",
            createdAt = at,
        )
        val playedWithOwner = physical.copy(id = "not-solo", playedWithCharacter = true,
            characterSolo = false)
        val ownerOnly = physical.copy(id = "owner-only", characterId = "",
            characterSolo = false)
        val bulletins = DigitalWorldBulletin.collect(
            DigitalWorldState(), emptyList(), emptyList(),
            friendships = emptyList(),
            gameRecords = listOf(physical, playedWithOwner, ownerOnly),
        )
        assertTrue(bulletins.isEmpty())
    }

}
