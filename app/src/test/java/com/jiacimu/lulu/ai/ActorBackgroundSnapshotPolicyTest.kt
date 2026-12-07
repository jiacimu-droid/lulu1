package com.jiacimu.lulu.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActorBackgroundSnapshotPolicyTest {
    private fun wake(
        clock: String = "20:01",
        current: String = "采样 ID=1",
        role: String = "角色:一",
        hidden: Set<String> = emptySet(),
        revisions: List<Pair<String, Long>> = listOf("m" to 1L),
        tools: Set<String>? = setOf("get_location"),
        systemFact: String = "记忆：一起约好了。",
        sceneFact: String = "事实：旧发言",
    ) = checkNotNull(ActorBackgroundSnapshotPolicy.project(
        listOf("角色人设" to "测试人设", "核心记忆" to systemFact, ActorBackgroundSnapshotPolicy.CLOCK_SECTION to clock),
        ActorSceneWirePolicy.history(WorldBookWireBoundary.asUserMessages("角色设定资料"), sceneFact, emptyList()),
        ActorSceneWirePolicy.autonomousTurn(), clock, role, hidden, revisions, tools, current,
    ))

    private fun ActorBackgroundSnapshotPolicy.Projection.split(): Pair<String, String> {
        val bytes = user.toByteArray(Charsets.UTF_8)
        return bytes.copyOfRange(0, bytes.size - tailBytes).toString(Charsets.UTF_8) to
            bytes.copyOfRange(bytes.size - tailBytes, bytes.size).toString(Charsets.UTF_8)
    }

    @Test fun repeatedWakeKeepsEveryProtectedByteAndSendsFreshClockAndObservation() {
        val first = wake()
        val second = wake(clock = "20:06", current = "采样 ID=新")
        assertEquals(first.guard, second.guard)
        assertEquals(first.sections, second.sections)
        assertEquals(first.split().first, second.split().first)
        assertTrue(second.split().first.contains("角色设定资料"))
        assertTrue(second.split().first.contains("事实：旧发言"))
        assertTrue(second.split().second.contains("20:06"))
        assertTrue(second.split().second.contains("采样 ID=新"))
        assertFalse(second.split().second.contains("20:01"))
        assertFalse(second.sections.any { it.second.contains("角色设定资料") })
    }

    @Test fun replacementsAndWithdrawalsCannotKeepTheSameProtectedSnapshot() {
        val first = wake()
        assertNotEquals(first.guard, wake(revisions = listOf("m" to 2L)).guard)
        assertNotEquals(first.guard, wake(hidden = setOf("m")).guard)
        assertNotEquals(first.guard, wake(role = "角色_一").guard)
        assertNotEquals(first.guard, wake(tools = emptySet()).guard)
        assertNotEquals(first.guard, wake(tools = null).guard)
        assertNotEquals(first.sections, wake(systemFact = "纠正：没有约好").sections)
        assertNotEquals(first.split().first, wake(sceneFact = "原发言已撤回").split().first)
        assertNull(ActorBackgroundSnapshotPolicy.project(
            listOf(ActorBackgroundSnapshotPolicy.CLOCK_SECTION to "now"),
            listOf(ModelConversationMessage(ModelConversationMessage.Role.ASSISTANT, "上轮正式回复")),
            "proceed", "now", "role", emptySet(), emptyList(), null, "",
        ))
    }

    @Test fun acpPhaseCountersKeepReplyAndPreloadSeparateAndDoNotInventZeros() {
        val measured = checkNotNull(ModelPostTransport.acpReplyDiagnostics(
            "prep_prompt_tokens=12000,prep_cached_tokens=1000,reply_prompt_tokens=18000," +
                "reply_cached_tokens=0,reply_completion_tokens=321,reply_reasoning_tokens=43,actor_session_replies=2",
            "full_text_bytes=220000,selected_text_bytes=931", "session_reused=1",
        ))
        assertEquals(18_000L, measured.input)
        assertEquals(0L, measured.cached)
        assertEquals(321L, measured.output)
        assertEquals(43L, measured.reasoning)
        assertEquals(931L, measured.submittedBytes)
        assertEquals(true, measured.reused)
        assertEquals(2L, measured.sessionReplies)
        assertNull(measured.total)
        val preloadOnly = checkNotNull(ModelPostTransport.acpReplyDiagnostics(
            "prep_prompt_tokens=12000,prep_cached_tokens=0", null, null,
        ))
        assertNull(preloadOnly.input)
        assertNull(preloadOnly.cached)
        assertNull(preloadOnly.output)
        assertNull(ModelPostTransport.acpReplyDiagnostics(null, null, null))
    }
}
