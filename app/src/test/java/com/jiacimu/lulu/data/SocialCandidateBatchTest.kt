package com.jiacimu.lulu.data

import java.time.Instant
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SocialCandidateBatchTest {
    private fun message(id: String) = LuluChatMessage(
        id = id, conversationId = "chat", sender = LuluChatMessage.Sender.User,
        content = "fixture:$id", createdAt = Instant.EPOCH,
    )
    private fun event(id: String, role: String = "A", kind: EventEvidenceKind = EventEvidenceKind.UserStatement) =
        SharedTimelineEvent(id, role, "fixture", "user", id, Instant.EPOCH, evidenceKind = kind)

    @Test fun readsOnlyOneBoundedPageWhenLatestFiveAreWitnessedEvenIfSqlIsUnordered() {
        val messages = (1..2000).map { message("$it") }
        var reads = 0
        val got = CharacterSocialActionOpportunities.recentWitnessed("A", messages, emptySet()) { role, ids ->
            reads++
            assertEquals("A", role)
            assertEquals(120, ids.size)
            assertTrue("1941" in ids && "1940" !in ids)
            ids.reversed().map { event(it) }
        }
        assertEquals(1, reads)
        assertEquals(messages.takeLast(5), got)
    }

    @Test fun sparseAndMissingWitnessesKeepLookingUntilFiveOrEndWithoutExpandingSql() {
        val messages = (1..2000).map { message("$it") }
        for (divisor in listOf(100, 5000)) {
            var reads = 0
            val got = CharacterSocialActionOpportunities.recentWitnessed("A", messages, emptySet()) { _, ids ->
                reads++
                assertTrue(ids.size in 1..120)
                ids.filter { it.toIntOrNull()?.rem(divisor) == 0 }.map { event(it) }
            }
            assertEquals(if (divisor == 100) 7 else 34, reads)
            assertEquals(messages.filter { it.id.toInt() % divisor == 0 }.takeLast(5), got)
        }
    }

    @Test fun filterBeforeEvidenceAndNeverBorrowAnotherRolesGroupWitness() {
        val messages = listOf(
            message(" valid "), message("group"), message("blank").copy(content = "   "),
            message("actor").copy(sender = LuluChatMessage.Sender.Character),
            message("pending").copy(status = LuluChatMessage.Status.Sending),
            message("failed").copy(status = LuluChatMessage.Status.Failed),
            message("wrongRole"), message("revoked"), message("peer"), message("mine"), message("legacy"),
        )
        val favorites = setOf("message-legacy", "message-mine:role:A", "message-group:role:B")
        val got = CharacterSocialActionOpportunities.recentWitnessed("A", messages, favorites) { _, ids ->
            assertEquals(setOf("valid", "group", "wrongRole", "revoked", "peer"),
                ids.filter { ":group:" !in it }.toSet())
            listOf(event("group:group:A"), event("valid"), event("wrongRole:group:A", role = "B"),
                event("revoked:group:B", role = "B"), event("peer", kind = EventEvidenceKind.CharacterStatement))
        }
        assertEquals(messages.take(2), got)
    }

    @Test fun noWitnessCacheAfterRetractionAndNoLookupForNonCandidates() {
        val messages = listOf(message("first"), message("later"))
        val lookup = mutableSetOf("first", "later")
        fun read() = CharacterSocialActionOpportunities.recentWitnessed("A", messages, emptySet()) { _, ids ->
            ids.filter(lookup::contains).map { event(it) }
        }
        assertEquals(messages, read())
        lookup.remove("later")
        assertEquals(messages.take(1), read())
        val got = CharacterSocialActionOpportunities.recentWitnessed(
            "A", messages, setOf("message-first", "message-later:role:A"),
        ) { _, _ -> error("all candidates already favorited") }
        assertTrue(got.isEmpty())
    }

    @Test fun preservesTakeLastBeforeStableTimeSortAcrossPageBoundaries() {
        val random = Random(112)
        repeat(64) {
            val rows = (1..random.nextInt(80, 720)).map { i ->
                message("m$i").copy(createdAt = Instant.ofEpochSecond(random.nextLong(4)))
            }
            val witnesses = rows.mapNotNull {
                when (random.nextInt(58)) {
                    0 -> it.id
                    1 -> "${it.id}:group:A"
                    else -> null
                }
            }.toSet()
            val expected = rows.filter { it.id in witnesses || "${it.id}:group:A" in witnesses }.takeLast(5)
            val got = CharacterSocialActionOpportunities.recentWitnessed("A", rows, emptySet()) { _, ids ->
                ids.filter(witnesses::contains).shuffled(random).map { event(it) }
            }
            assertEquals(expected, got)
            assertEquals(expected.sortedByDescending { it.createdAt }.take(3),
                got.sortedByDescending { it.createdAt }.take(3))
        }
    }
}
