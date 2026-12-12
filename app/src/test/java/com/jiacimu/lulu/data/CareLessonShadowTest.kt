package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.data.CareLessonShadow.Assessment
import com.jiacimu.lulu.data.CareLessonShadow.Care
import com.jiacimu.lulu.data.CareLessonShadow.Medium
import com.jiacimu.lulu.data.CareLessonShadow.Ref
import com.jiacimu.lulu.data.CareLessonShadow.Scope
import com.jiacimu.lulu.data.CareLessonShadow.Witness
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CareLessonShadowTest {
    private val at = Instant.parse("2026-10-10T10:00:00Z")
    private fun time(s: Long) = at.plusSeconds(s)
    private fun Witness.ref() = Ref(event.id, event.revision)

    @Before fun setup() {
        MemoryTestEnvironment.release()
        val context = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        MigratedDomainStores.initialize(context)
    }

    @After fun teardown() = MemoryTestEnvironment.release()

    /** Effect and evaluation use the repository's actual result/concern/ledger shapes.
     * Only the test fixture seeds a temporary synthetic Robolectric timeline. */
    private inner class Trace {
        val role = "care-" + UUID.randomUUID()
        val scope = Scope(role, "subject-1", "reading-room")
        private val room = LuluConversation("room-$role", role, "合成会话")
        val witnesses = mutableListOf<Witness>()
        val rows = mutableListOf<JSONObject>()
        val basis = message("起因", "刚到图书馆，有点紧张。", 0, phone = true)
        val concern = CharacterOpenConcernRuntime.update(null, JSONObject().put("pendingConcern",
            JSONObject().put("focus", "想知道紧张有没有缓和").put("whyItMatters", "对方有点紧张")),
            basis.event.id, time(1)).getJSONObject(0)
        val care = Care(scope, concern.getString("id"), basis.ref())
        val voice = episode("voice", basis, 2, true, "这里听不了语音。", "unhelpful")
        val next = message("补充", "还是有点慌。", 6, phone = false)
        val plain = episode("text", next, 7, false, "写成文字我就能看了，有帮助。", "helped")
        val current = message("回看", "我还在这里。", 12, phone = true)

        private fun event(id: String) = SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()

        private fun message(label: String, text: String, seconds: Long,
            voice: Boolean = false, phone: Boolean = false, own: Boolean = false): Witness {
            val saved = LuluChatMessage(id = "$role-$label", conversationId = room.id,
                sender = if (own) LuluChatMessage.Sender.Character else LuluChatMessage.Sender.User,
                content = text, createdAt = time(seconds), voiceNote = voice,
                authorCharacterId = if (own) role else null)
            SharedExperienceTimeline.recordChatMessage(role, room.id, saved,
                channelOverride = if (phone) "电话" else "私聊", triggerExtraction = false)
            return Witness(scope, event(saved.id), room, saved).also(witnesses::add)
        }

        private fun episode(label: String, cause: Witness, second: Long,
            voiceNote: Boolean, reply: String, result: String): JSONObject {
            val sent = message(label, "先陪你一会儿。", second, voiceNote, own = true)
            val delivery = CompanionActionResult(true, "仅为送达", room.id, sent.event.id,
                deliveredMessageIds = listOf(sent.event.id))
            val payload = JSONObject().put("tool", "send_private_message").put("status", "succeeded")
                .put("characterId", role).put("requestId", label).put("concernId", care.threadId)
                .put("causeEvidenceId", cause.event.id).put("causeEvidenceRevision", cause.event.revision)
                .put("result", delivery.asJson())
            val actionId = "tool-$role-$label"
            SharedExperienceTimeline.record(actionId, role, "实际工具执行", "执行器", payload.toString(),
                time(second + 1), triggerExtraction = false, source = "tool-router",
                evidenceKind = EventEvidenceKind.ToolResult, taskId = label)
            witnesses += Witness(scope, event(actionId))
            val feedback = message("反馈-$label", reply, second + 2, phone = !voiceNote)
            val proposal = JSONObject().put("topic", "安抚尝试").put("situationEvidenceId", cause.event.id)
                .put("actionEvidenceId", actionId).put("understanding", "只记录这一次尝试")
                .put("applicableWhen", "仅当时情境").put("targetGoal", "缓和情绪")
                .put("goalOutcome", result).put("feedbackEvidenceId", feedback.event.id)
                .put("feedbackQuote", reply)
            return requireNotNull(CharacterExperienceLearning.prepare(role, proposal, time(second + 3)))
                .also(rows::add)
        }

        fun view(
            here: Scope = scope, viewer: String = role, anchor: Ref = current.ref(),
            link: Care = care, open: JSONObject = concern, ledger: List<JSONObject> = rows,
            facts: List<Witness> = witnesses, hidden: Set<String> = emptySet(),
        ) = CareLessonShadow.project(here, viewer, anchor, link, open, ledger, facts, hidden)
    }

    @Test fun phoneAndChatConnectByFactsNotByGlobalPreferences() {
        val t = Trace()
        val v = requireNotNull(t.view())
        assertEquals(listOf(Medium.VOICE_NOTE, Medium.PLAIN_MESSAGE), v.episodes.map { it.medium })
        assertEquals(Assessment.UNHELPFUL, v.counterexamples.single().assessment)
        assertEquals(Medium.PLAIN_MESSAGE, v.supported.single().medium)
        assertEquals(t.plain.getString("feedbackEvidenceId"), v.supported.single().feedback.id)
        assertFalse(v.toString().contains("刚到图书馆"))
        val home = t.scope.copy(situationId = "home")
        assertNull(t.view(here = home))
        // A different current place cannot inherit the original link by relabelling it.
        assertNull(t.view(here = home, link = t.care.copy(scope = home),
            facts = t.witnesses.map { if (it == t.current) it.copy(scope = home) else it }))
    }

    @Test fun hidingEachLinkRemovesSupportWithoutChangingTheSourceOrOtherRole() {
        val a = Trace()
        val b = Trace()
        val original = a.rows.map { it.toString() }
        val timeline = SharedExperienceTimeline.revisions.value
        val before = a.view()
        val other = b.view()
        val positive = requireNotNull(before).supported.single()
        for (id in listOf(positive.cause, positive.receipt, positive.bubble, positive.feedback).map { it.id }) {
            val scoped = requireNotNull(a.view(hidden = setOf(id)))
            assertTrue(scoped.supported.isEmpty())
            assertEquals(1, scoped.counterexamples.size)
            assertEquals(other, b.view(hidden = setOf(id)))
        }
        val reject = before.counterexamples.single().feedback.id
        assertTrue(requireNotNull(a.view(hidden = setOf(reject))).counterexamples.isEmpty())
        assertEquals(before, a.view())
        assertEquals(original, a.rows.map { it.toString() })
        assertEquals(timeline, SharedExperienceTimeline.revisions.value)
        assertEquals(a.witnesses.size,
            SharedExperienceTimeline.eventsByIds(a.role, a.witnesses.map { it.event.id }).size)
    }

    @Test fun noCrossRoleAudienceSubjectOrMissingSituationFallback() {
        val t = Trace()
        val b = Trace()
        assertNull(t.view(viewer = b.role))
        assertNull(t.view(here = t.scope.copy(subjectId = "different-person")))
        assertNull(t.view(here = t.scope.copy(situationId = "")))
        assertNull(t.view(anchor = t.current.ref().copy(revision = 2)))
        assertNull(t.view(hidden = setOf(t.basis.event.id)))
        assertNull(t.view(hidden = setOf(t.current.event.id)))
        assertTrue(requireNotNull(t.view(ledger = b.rows, facts = b.witnesses + t.witnesses)).episodes.isEmpty())
        val wrong = t.witnesses.map { if (it.event.id == t.plain.getString("feedbackEvidenceId"))
            it.copy(scope = t.scope.copy(subjectId = "someone-else")) else it }
        assertTrue(requireNotNull(t.view(facts = wrong)).supported.isEmpty())
    }

    @Test fun amendmentOrWithdrawalDisqualifiesRatherThanReinterpretsAnOldQuote() {
        val t = Trace()
        val id = t.plain.getString("feedbackEvidenceId")
        val original = t.witnesses.single { it.event.id == id }
        val amended = original.copy(event = original.event.copy(revision = 2))
        for (replacement in listOf(listOf(amended), emptyList(), listOf(original, amended))) {
            val facts = t.witnesses.filterNot { it == original } + replacement
            assertTrue(requireNotNull(t.view(facts = facts)).supported.isEmpty())
        }
        assertEquals(1, requireNotNull(t.view()).supported.size)
    }

    @Test fun successOrSilenceAloneNeverBecomesAHelpfulLesson() {
        val t = Trace()
        fun changed(edit: JSONObject.() -> Unit) {
            val row = JSONObject(t.plain.toString()).apply(edit)
            assertTrue(requireNotNull(t.view(ledger = listOf(row))).episodes.isEmpty())
        }
        changed { put("goalOutcome", "unknown") }
        changed { put("feedbackQuote", "对方并没有这么说") }
        changed { put("feedbackEvidenceId", "") }
        changed { put("feedbackEvidenceId", t.voice.getString("feedbackEvidenceId")) }
        changed { put("sourceRevision", 1.25) }
        changed { put("at", time(14).toString()) }
        changed { put("challenges", JSONArray().put(JSONObject())) }
        changed { getJSONObject("evidenceRevisions").put(t.next.event.id, 9) }
    }

    @Test fun aReceiptNeedsTheRightConcernAndOriginalAuthoredBubble() {
        val t = Trace()
        val v = requireNotNull(t.view()).supported.single()
        fun missing(id: String, change: (Witness) -> Witness) {
            val modified = t.witnesses.map { if (it.event.id == id) change(it) else it }
            assertTrue(requireNotNull(t.view(facts = modified)).supported.isEmpty())
        }
        missing(v.receipt.id) { it.copy(event = it.event.copy(content =
            JSONObject(it.event.content).put("concernId", "another").toString())) }
        missing(v.receipt.id) { it.copy(event = it.event.copy(content =
            JSONObject(it.event.content).put("status", "pending").toString())) }
        missing(v.bubble.id) { it.copy(message = it.message?.copy(onBehalfByOwner = true)) }
        missing(v.bubble.id) { it.copy(message = it.message?.copy(status = LuluChatMessage.Status.Failed)) }
        missing(v.bubble.id) { it.copy(message = it.message?.copy(authorCharacterId = "other")) }
        missing(v.bubble.id) { it.copy(room = it.room?.copy(characterId = "other")) }
        missing(v.feedback.id) { it.copy(message = it.message?.copy(sender = LuluChatMessage.Sender.Character)) }
    }

    @Test fun pausedThreadOrUntrustedSourceDoesNotReawakenAnything() {
        val t = Trace()
        val paused = CharacterOpenConcernRuntime.update(JSONArray().put(t.concern), JSONObject().put("pendingConcern",
            JSONObject().put("threadId", t.care.threadId).put("status", "pause")),
            t.next.event.id, time(6)).getJSONObject(0)
        assertNull(t.view(open = paused, link = t.care.copy(basis = t.next.ref())))
        assertNull(t.view(link = t.care.copy(threadId = "other")))
        assertNull(t.view(link = t.care.copy(basis = t.basis.ref().copy(revision = 2))))
        assertNull(t.view(open = JSONObject(t.concern.toString()).put("updatedAt", time(20).toString())))
        assertEquals("active", t.concern.getString("lifecycleState"))
    }

    @Test fun replayAndInputOrderCannotMultiplyOrResolveConflictingAttributions() {
        val t = Trace()
        val v = requireNotNull(t.view())
        assertEquals(v, t.view(ledger = t.rows.reversed() + t.rows, facts = t.witnesses.reversed()))
        val conflict = JSONObject(t.plain.toString()).put("goalOutcome", "unhelpful")
        val ambiguous = requireNotNull(t.view(ledger = t.rows + conflict))
        assertTrue(ambiguous.supported.isEmpty())
        assertEquals(v.counterexamples, ambiguous.counterexamples)
    }
}
