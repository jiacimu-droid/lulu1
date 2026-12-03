package com.jiacimu.lulu.data

import android.content.Context
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PerceptionStimulusLedgerTest {
    @Test fun oldUserMessageCannotRepeatEmotionUntilDeletedOrReset() {
        val context = RuntimeEnvironment.getApplication() as Context
        PerceptionStimulusLedger.initialize(context)
        val role = "perception-ledger-replay"
        val stimulus = PerceptionStimulus("original-msg-1", "用户真实说了一句话", setOf("user"))
        PerceptionStimulusLedger.clear(role)
        assertTrue(PerceptionStimulusLedger.claim(context, role, stimulus))
        assertFalse(PerceptionStimulusLedger.claim(context, role, stimulus))
        // The same message moves from "unread" to "awaiting reply", not a new stimulus.
        assertFalse(PerceptionStimulusLedger.claim(context, role,
            PerceptionStimulus("original-msg-1", "还没答复这条消息", setOf("user"))))
        PerceptionStimulusLedger.invalidate("original-msg-1")
        assertTrue(PerceptionStimulusLedger.claim(context, role, stimulus))
        PerceptionStimulusLedger.clear(role)
        assertTrue(PerceptionStimulusLedger.claim(context, role, stimulus))
        PerceptionStimulusLedger.clear(role)
    }

    @Test fun groupEventDeletionClearsTheOriginalObservedBubbleToo() {
        val context = RuntimeEnvironment.getApplication() as Context
        PerceptionStimulusLedger.initialize(context)
        val role = "perception-group-deleted-test"
        PerceptionStimulusLedger.clear(role)
        val seen = PerceptionStimulus("group-bubble-001", "用户群里说话")
        assertTrue(PerceptionStimulusLedger.claim(context, role, seen))
        assertFalse(PerceptionStimulusLedger.claim(context, role, seen))
        PerceptionStimulusLedger.invalidate("group-bubble-001:group:$role")
        assertTrue(PerceptionStimulusLedger.claim(context, role, seen))
        PerceptionStimulusLedger.clear(role)
    }

    @Test fun batchedCheckpointsKeepUnseenRevisionsAndPreserveOrderAcrossPages() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "perception-batch-checkpoints"
        fun event(id: String, revision: Long = 1L) =
            SharedTimelineEvent(id, role, "世界", "记录", "", Instant.EPOCH, revision = revision)

        PerceptionStimulusLedger.initialize(context)
        PerceptionStimulusLedger.clear(role)
        try {
            val seen = event("updated")
            val edited = event(seen.id, 2L)
            val later = event("later")
            assertTrue(PerceptionStimulusLedger.claim(context, role, PerceptionStimulus(seen.id, "第一版")))
            assertTrue(PerceptionStimulusLedger.claim(context, "$role-other", PerceptionStimulus(later.id, "另一个人")))
            val page = listOf(seen) + (1..256).map { event("new-$it") } + listOf(edited, later)
            assertEquals(page.drop(1), PerceptionStimulusLedger.notYetSeen(context, role, page))
            assertFalse(PerceptionStimulusLedger.peekSeen(context, role, edited.id, edited.revision))
        } finally {
            PerceptionStimulusLedger.clear(role)
            PerceptionStimulusLedger.clear("$role-other")
        }
    }

    @Test fun batchedClaimsKeepExactRevisionsAndRoleOwnership() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "batch-claim-role"
        PerceptionStimulusLedger.initialize(context)
        PerceptionStimulusLedger.clear(role)
        try {
            val a = PerceptionStimulus("a", "first")
            val b = PerceptionStimulus("b", "second", revision = 2L)
            PerceptionStimulusLedger.claimBatch(context, role, listOf(a, a, b))
            assertTrue(PerceptionStimulusLedger.hasSeen(context, role, "a"))
            assertTrue(PerceptionStimulusLedger.hasSeen(context, role, "b", 2L))
            assertFalse(PerceptionStimulusLedger.hasSeen(context, role, "b", 1L))
            val keys = listOf(SharedExperienceTimeline.PerceptionKey("a", Instant.EPOCH, 1L),
                SharedExperienceTimeline.PerceptionKey("a", Instant.EPOCH, 2L),
                SharedExperienceTimeline.PerceptionKey("b", Instant.EPOCH, 2L))
            assertEquals(listOf(keys[1]), PerceptionStimulusLedger.pendingPerceptionKeys(context, role, keys))
            assertEquals(keys, PerceptionStimulusLedger.pendingPerceptionKeys(context, "$role-other", keys))
        } finally {
            PerceptionStimulusLedger.clear(role)
        }
    }

    @Test fun samePersonCanNoticeAnActuallyDifferentNewEvent() {
        val context = RuntimeEnvironment.getApplication() as Context
        PerceptionStimulusLedger.initialize(context)
        val role = "perception-ledger-distinct"
        PerceptionStimulusLedger.clear(role)
        assertTrue(PerceptionStimulusLedger.claim(context, role,
            PerceptionStimulus("message-a", "聊天A")))
        assertTrue(PerceptionStimulusLedger.claim(context, role,
            PerceptionStimulus("message-b", "聊天B")))
        assertFalse(PerceptionStimulusLedger.claim(context, role,
            PerceptionStimulus("message-a", "聊天A")))
        PerceptionStimulusLedger.clear(role)
    }

    @Test fun hundredsOfEventsDoNotForgetEarlierExactCheckpoints() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "perception-many-events"
        PerceptionStimulusLedger.initialize(context)
        PerceptionStimulusLedger.clear(role)
        repeat(300) { index ->
            assertTrue(PerceptionStimulusLedger.claim(context, role,
                PerceptionStimulus("event-$index", "真实事件 $index")))
        }
        assertFalse(PerceptionStimulusLedger.claim(context, role, PerceptionStimulus("event-0", "最早的事件")))
        PerceptionStimulusLedger.clear(role)
    }

    @Test fun diagnosticPeekNeverMigratesOrClaimsLegacyCheckpoint() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "peek-no-write-person"
        val eventId = "peek-legacy-event"
        PerceptionStimulusLedger.initialize(context)
        PerceptionStimulusLedger.clear(role)
        val prefs = context.getSharedPreferences("lulu_perception_stimuli", Context.MODE_PRIVATE)
        prefs.edit().remove("migration_expires_at")
            .putString("seen:$role", eventId.hashCode().toString()).commit()
        assertFalse(PerceptionStimulusLedger.peekSeen(context, role, eventId))
        assertFalse(prefs.contains("migration_expires_at"))
        // No invisible claim: the ordinary intake may still claim the exact event.
        assertTrue(PerceptionStimulusLedger.claim(context, role,
            PerceptionStimulus(eventId, "可见事件", revision = 2L)))
        assertTrue(PerceptionStimulusLedger.peekSeen(context, role, eventId, 2L))
        assertFalse(PerceptionStimulusLedger.peekSeen(context, "another-person", eventId, 2L))
        PerceptionStimulusLedger.clear(role)
        prefs.edit().remove("migration_expires_at").commit()
    }

    @Test fun javaHashCollisionsAndSourceRevisionsRemainDistinct() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "perception-exact-id-and-revision"
        PerceptionStimulusLedger.initialize(context)
        PerceptionStimulusLedger.clear(role)
        // These two strings have the same Java String.hashCode().
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertTrue(PerceptionStimulusLedger.claim(context, role, PerceptionStimulus("Aa", "first")))
        assertTrue(PerceptionStimulusLedger.claim(context, role, PerceptionStimulus("BB", "second")))
        assertFalse(PerceptionStimulusLedger.claim(context, role, PerceptionStimulus("Aa", "replayed")))
        assertTrue(PerceptionStimulusLedger.claim(context, role,
            PerceptionStimulus("Aa", "edited", revision = 2L)))
        assertTrue(PerceptionStimulusLedger.hasSeen(context, role, "Aa", 2L))
        PerceptionStimulusLedger.invalidate("Aa")
        assertFalse(PerceptionStimulusLedger.hasSeen(context, role, "Aa", 1L))
        assertFalse(PerceptionStimulusLedger.hasSeen(context, role, "Aa", 2L))
        assertTrue(PerceptionStimulusLedger.hasSeen(context, role, "BB"))
        PerceptionStimulusLedger.clear(role)
    }
}
