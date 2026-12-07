package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ActorRecallSessionTest {
    @Before fun setup() {
        MemoryTestEnvironment.release()
        val context = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
    }

    @After fun cleanup() { MemoryTestEnvironment.release() }

    private val role = "role-recall-key"
    private fun key(
        request: UnifiedMemoryRequest = UnifiedMemoryRequest(),
        owner: String = role,
        unavailable: Set<String> = request.unavailableEventIds,
        recallLimit: Int = 96,
        evidenceLimit: Int = 32,
        evidenceCharacters: Int = 9_000,
        recentCharacters: Int = 7_000,
        memoryCharacters: Int = 9_000,
        paid: Boolean = false,
    ) = ActorRecallSession.RecallKey.of(owner, request.retrievalQuery(), unavailable,
        recallLimit, evidenceLimit, evidenceCharacters, recentCharacters, memoryCharacters, paid)

    @Test fun changedToolResultRecomputesRecallForItsNewTopic() = runBlocking {
        val session = ActorRecallSession()
        val request = UnifiedMemoryRequest(currentInput = "再看一下", sceneContext = "私聊")
        LuluRepositories.memory.save(MemoryEntry("tool-topic", role, "铃兰花瓶摆在窗边",
            MemoryKind.Fact, "手动", null, Instant.now().minusSeconds(1), 8, false, true))

        val planner = UnifiedMemoryOrchestrator.assemble(role, request, paidRanking = false, recallSession = session)
        assertFalse(planner.memories.any { it.id == "tool-topic" })
        assertSame(planner, session.reusable(key(request)))
        val final = request.copy(actionContext = "铃兰花瓶")
        assertNull(session.reusable(key(final)))
        val reply = UnifiedMemoryOrchestrator.assemble(role, final, paidRanking = false, recallSession = session)
        assertTrue(reply.memories.any { it.id == "tool-topic" })
        assertSame(reply, session.reusable(key(final)))
    }

    @Test fun visibilityAndAllBudgetInputsArePartOfAnImmutableExpiringKey() {
        val session = ActorRecallSession()
        val hidden = linkedSetOf("hidden", "retry")
        val saved = key(unavailable = hidden)
        val context = UnifiedMemoryContext(characterId = role)
        session.remember(saved, context)
        hidden.add("later")
        assertSame(context, session.reusable(key(unavailable = setOf("retry", "hidden"))))
        assertNull(session.reusable(key(unavailable = hidden)))
        val variants = listOf(
            key(owner = "other"),
            key(unavailable = saved.unavailable, recallLimit = 95),
            key(unavailable = saved.unavailable, evidenceLimit = 31),
            key(unavailable = saved.unavailable, evidenceCharacters = 8_999),
            key(unavailable = saved.unavailable, recentCharacters = 6_999),
            key(unavailable = saved.unavailable, memoryCharacters = 8_999),
            key(unavailable = saved.unavailable, paid = true),
        )
        variants.forEach { assertNull(session.reusable(it)) }
        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(180_001L))
        assertNull(session.reusable(saved))
    }

    @Test fun sourceRevisionInvalidatesEvenAnExactRecallKey() {
        val session = ActorRecallSession()
        val source = "seed-source-revision"
        val now = Instant.now().minusSeconds(1)
        fun record(text: String) {
            SharedExperienceTimeline.record(source, role, "私聊", "用户", text, occurredAt = now,
                triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        }
        record("铃兰花瓶在窗边")
        val saved = key()
        val context = UnifiedMemoryContext(characterId = role,
            sourceEvents = SharedExperienceTimeline.eventsByIds(role, listOf(source)))
        assertEquals(1, context.sourceEvents.size)
        session.remember(saved, context)
        assertSame(context, session.reusable(saved))
        record("铃兰花瓶已移到书桌上")
        assertNull(session.reusable(saved))
    }
}
