package com.jiacimu.lulu.data

import java.time.Instant
import com.jiacimu.lulu.games.LuluGameRecord

/** News is rendered exclusively from PERSISTED world objects and events.
 * Proposals, model descriptions and unverified resident ideas never appear.
 */
internal data class DigitalWorldNotice(
    val id: String,
    val title: String,
    val detail: String,
    val occurredAt: Instant,
    val category: String,
)

internal object DigitalWorldBulletin {
    fun collect(
        world: DigitalWorldState,
        residents: List<DigitalWorldResident>,
        places: List<DigitalWorldDiscoveredPlace>,
        friendships: List<CharacterFriendRequest> = CharacterFriendRequests.acceptedForWorld(),
        gameRecords: List<LuluGameRecord> = emptyList(),
    ): List<DigitalWorldNotice> {
        val notices = mutableListOf<DigitalWorldNotice>()
        residents.forEach { resident ->
            notices += DigitalWorldNotice(
                id = "resident:${resident.id}",
                title = "新居民 · ${resident.name}",
                detail = "数字世界迎来了有固定身份的居民「${resident.name}」：${resident.identity}。可以在世界里真正遇见这位居民。",
                occurredAt = resident.createdAt,
                category = "居民",
            )
        }
        places.forEach { place ->
            notices += DigitalWorldNotice(
                id = "place:${place.code}",
                title = "新地点 · ${place.label}",
                detail = "新增可持续探索的地点「${place.label}」。${place.purpose.take(150)}",
                occurredAt = place.createdAt,
                category = "地点",
            )
        }
        // Personal friendships and solo games have their own private histories.
        // They are not civic announcements, even when the records are committed.
        world.events.asSequence()
            .filter { event ->
                event.kind in setOf("location_discovered", "new_location") ||
                    event.kind.startsWith("world_expansion") ||
                    (event.characterId.startsWith("resident:") &&
                        event.kind == "native_resident_location")
            }
            .forEach { event ->
                notices += DigitalWorldNotice(
                    id = "event:${event.id}",
                    title = when {
                        event.kind == "home_created" -> "新家落成"
                        event.kind in setOf("go_home", "visit_cloud_meadow", "visit_public_place",
                            "visit_character_home", "visit_resident_home", "native_resident_location") ->
                            "世界行程 · " + (MigratedDomainStores.characters.settings.value[event.characterId]
                                ?.displayName ?: residents.firstOrNull { resident ->
                                "resident:${resident.id}" == event.characterId
                            }?.name ?: "数字人物")
                        event.kind.contains("resident") -> "世界居民动态"
                        event.kind.contains("location") -> "世界地点变化"
                        else -> "世界建设动态"
                    },
                    detail = event.summary.take(230),
                    occurredAt = event.occurredAt,
                    category = "世界",
                )
            }
        return notices.distinctBy(DigitalWorldNotice::id)
            .sortedWith(compareByDescending<DigitalWorldNotice> { it.occurredAt }.thenBy { it.id })
            .take(80)
    }
}
