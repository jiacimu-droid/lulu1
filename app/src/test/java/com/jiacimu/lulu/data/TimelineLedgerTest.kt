package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class TimelineLedgerTest {
    @Before fun before() { MemoryTestEnvironment.release() }
    @After fun after() { MemoryTestEnvironment.release() }
    @Test fun rawRecallSqlSkipsOnlyRoutineObservationBodiesWithoutChangingLedger() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val role = "raw-recall-project-test"
        val start = Instant.parse("2026-11-08T12:00:00Z")
        fun record(suffix: String, source: String, kind: EventEvidenceKind, seconds: Long, owner: String = role) {
            SharedExperienceTimeline.record("raw-recall-$suffix", owner, "监督", "执行器",
                "保留在原始台账里的正文 " + "字".repeat(1024), occurredAt = start.plusSeconds(seconds),
                triggerExtraction = false, source = source, evidenceKind = kind)
        }
        record("before", "message", EventEvidenceKind.UserStatement, -1)
        record("background", "background-awareness", EventEvidenceKind.Observation, 0)
        record("online", "online-awareness", EventEvidenceKind.Observation, 1)
        record("legacy", "background-awareness", EventEvidenceKind.Legacy, 1)
        record("real-result", "online-awareness", EventEvidenceKind.ToolResult, 2)
        record("real-observation", "screen-consent", EventEvidenceKind.Observation, 3)
        record("boundary", "message", EventEvidenceKind.UserStatement, 4)
        record("foreign", "message", EventEvidenceKind.UserStatement, 2, owner = "$role-other")

        val all = SharedExperienceTimeline.all(role)
        val range = start to start.plusSeconds(4)
        val ranged = SharedExperienceTimeline.eventsInRange(role, range.first, range.second)
        assertEquals(all.filterNot(MemoryEvidenceSelection::isRoutinePerceptionReceipt),
            SharedExperienceTimeline.rawRecallEvents(role, null))
        assertEquals(ranged.filterNot(MemoryEvidenceSelection::isRoutinePerceptionReceipt),
            SharedExperienceTimeline.rawRecallEvents(role, range))
        assertEquals(listOf("raw-recall-legacy", "raw-recall-real-result", "raw-recall-real-observation"),
            RawTimelineMemoryRecall.liveEvents(role, range = range).map { it.id })
        assertEquals(all, SharedExperienceTimeline.all(role))
        assertEquals(7, all.size)
    }

    @Test fun exactScreenResultWakeSurvivesAgeAndAcknowledgesOnlyItsOwnReceipt() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val role = "tool-result-wake-regression"
        val other = "tool-result-other-role"
        val old = Instant.now().minusSeconds(26 * 3600L)
        fun record(id: String, owner: String, status: String, at: Instant) {
            val result = org.json.JSONObject().put("success", true).put("status", status)
                .put("summary", "真实屏幕：阅读器").put("visibleDescription", "阅读器")
            SharedExperienceTimeline.record(id, owner, "实际工具执行", "执行器",
                org.json.JSONObject().put("tool", "capture_screen").put("status", status)
                    .put("result", result.toString()).toString(),
                occurredAt = at, triggerExtraction = false, source = "tool-router",
                evidenceKind = EventEvidenceKind.ToolResult)
        }
        val id = "screen-result-wake-old"
        val waiting = "screen-result-wake-pending"
        record(id, role, "observed", old)
        record(waiting, role, "pending", Instant.now())
        record("screen-result-wake-foreign", other, "observed", old)
        val actual = ProactivePerceptionScheduler.pendingToolResult(context, role, id)
        assertEquals(id, actual?.id)
        assertNull(ProactivePerceptionScheduler.pendingToolResult(context, role, waiting))
        assertNull(ProactivePerceptionScheduler.pendingToolResult(context, other, id))
        val event = requireNotNull(actual)
        PerceptionStimulusLedger.markInlineFeedbackDelivered(context, event)
        assertTrue(PerceptionStimulusLedger.hasInlineFeedbackDelivered(context, event))
        assertFalse(PerceptionStimulusLedger.hasSeen(context, role, event.id, event.revision))
        assertFalse(PerceptionStimulusLedger.hasInlineFeedbackDelivered(context, event.copy(revision = event.revision + 1)))
        assertNull(ProactivePerceptionScheduler.pendingToolResult(context, role, id))
        PerceptionStimulusLedger.claim(context, role, CharacterPerceptionContext.stimulus(event))
        assertNull(ProactivePerceptionScheduler.pendingToolResult(context, role, id))
    }

    @Test fun oldUnreadWebReceiptSurvivesManyAlreadyHandledReceiptsAndNewerChat() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val role = "durable-web-receipt-recovery"
        val at = Instant.now().minusSeconds(48 * 3600L)
        fun receipt(id: String, at: Instant, tool: String = "web_search", owner: String = role,
            success: Boolean = true) {
            val status = if (success) "succeeded" else "failed"
            val result = org.json.JSONObject().put("success", success).put("status", status)
                .put(if (success) "summary" else "error", "网页读取真实回执")
            SharedExperienceTimeline.record(id, owner, "实际工具执行", "执行器",
                org.json.JSONObject().put("tool", tool).put("status", status)
                    .put("result", result.toString()).toString(),
                occurredAt = at, triggerExtraction = false, source = "tool-router",
                evidenceKind = EventEvidenceKind.ToolResult)
        }

        // Same timestamps deliberately straddle page boundaries. Reading
        // acknowledged metadata must not load or re-inject its full body.
        repeat(130) { index ->
            val id = "arch-web-ack-${index.toString().padStart(3, '0')}"
            receipt(id, at)
            val event = SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()
            if (index % 2 == 0) PerceptionStimulusLedger.markInlineFeedbackDelivered(context, event)
            else PerceptionStimulusLedger.claim(context, role, CharacterPerceptionContext.stimulus(event))
        }
        val first = "arch-web-need-a"
        val second = "arch-web-need-b"
        receipt("arch-old-screen", at, "capture_screen")
        receipt("arch-old-failed", at, success = false)
        receipt("arch-old-other", at, owner = "some-other-role")
        receipt(first, at)
        receipt(second, at)
        repeat(161) { index ->
            SharedExperienceTimeline.record("arch-new-chat-$index", role, "私聊", "用户", "后来的聊天",
                occurredAt = at.plusSeconds(36 * 3600L + index), triggerExtraction = false,
                source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        }

        assertEquals(first, ProactivePerceptionScheduler.pendingToolResult(context, role)?.id)
        assertEquals(first, ProactivePerceptionScheduler.pendingToolResult(context, role, recoverableReadsOnly = true)?.id)
        assertEquals(second, ProactivePerceptionScheduler.pendingToolResult(context, role, preferredId = second)?.id)
        val source = SharedExperienceTimeline.eventsByIds(role, listOf(first)).single()
        // An old acknowledgement never processes a later revision, nor
        // changes the raw action. This check doesn't execute a tool.
        PerceptionStimulusLedger.markInlineFeedbackDelivered(context, source)
        val key = SharedExperienceTimeline.ToolResultKey(first, source.revision, source.occurredAt)
        assertTrue(PerceptionStimulusLedger.pendingToolResultKeys(context, role, listOf(key)).isEmpty())
        assertEquals(listOf(key.copy(revision = key.revision + 1)),
            PerceptionStimulusLedger.pendingToolResultKeys(context, role, listOf(key.copy(revision = key.revision + 1))))
        assertEquals(second, ProactivePerceptionScheduler.pendingToolResult(context, role)?.id)
        SharedExperienceTimeline.deleteEvent(second)
        assertNull(ProactivePerceptionScheduler.pendingToolResult(context, role))
        assertEquals(first, SharedExperienceTimeline.eventsByIds(role, listOf(first)).single().id)
    }

    @Test fun bootRecoveryOnlyFindsRecentSearchOnlyImageReceiptsForTheSameRole() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val role = "boot-image-lookup"
        val recent = Instant.now().minusSeconds(60)
        fun record(id: String, op: String?, at: Instant = recent, who: String = role,
            status: String = "succeeded", success: Boolean = true) {
            val result = org.json.JSONObject().put("success", success).put("status", status)
                .put("summary", "只取得候选标题，未查看图片。searchId=originalSearch")
            val envelope = org.json.JSONObject().put("tool", "image_search").put("status", status)
                .put("result", result.toString())
            if (op != null) envelope.put("fingerprint", ToolRouter.requestFingerprint("image_search",
                org.json.JSONObject().put("op", op).put("query", "候选资料")))
            SharedExperienceTimeline.record(id, who, "实际工具执行", "执行器", envelope.toString(),
                occurredAt = at, triggerExtraction = false, source = "tool-router",
                evidenceKind = EventEvidenceKind.ToolResult)
        }
        record("img-0-old", "search", at = recent.minusSeconds(26 * 3600L))
        record("img-1-send", "send")
        record("img-2-search-send", "search_send")
        record("img-3-legacy", null)
        record("img-4-pending", "search", status = "pending")
        record("img-5-failed", "search", status = "failed", success = false)
        record("img-6-foreign", "search", who = "other-image-role")
        val actualId = "img-7-actual"
        assertNull(ProactivePerceptionScheduler.pendingToolResult(context, role, recoverableReadsOnly = true))
        record(actualId, "search")
        val recovered = requireNotNull(ProactivePerceptionScheduler.pendingToolResult(
            context, role, recoverableReadsOnly = true))
        assertEquals(actualId, recovered.id)
        assertEquals(recent.toEpochMilli(), recovered.occurredAt.toEpochMilli())
        PerceptionStimulusLedger.claim(context, role, CharacterPerceptionContext.stimulus(recovered))
        assertNull(ProactivePerceptionScheduler.pendingToolResult(context, role, recoverableReadsOnly = true))
        assertEquals(actualId, SharedExperienceTimeline.eventsByIds(role, listOf(actualId)).single().id)
    }

    @Test fun ownerPreferenceAndHelpfulComfortMethodFollowRealDialogueEvidence() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        MigratedDomainStores.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        MigratedDomainStores.characters.initialize(context)
        val role = "comfort-evidence-role"
        val snapshot = CharacterRuntime.personaConstraintSnapshot(role)
        val conversation = MigratedDomainStores.chat.ensureConversation(role, "真实偏好反馈")
        fun say(words: String, fromUser: Boolean = true): String =
            if (fromUser) MigratedDomainStores.chat.sendUserMessage(conversation.id, words).id
            else MigratedDomainStores.chat.appendCharacterMessage(conversation.id, words, role).id

        val pref = say("我喜欢你主动想办法哄我，不喜欢一直反问我")
        assertTrue(CharacterDevelopmentStore.applyProposal(role, "user:comfort-style",
            DevelopmentKind.UserPreference, "主人喜欢我主动尝试，不喜欢总把答案推给她",
            listOf(pref), emptyList(), snapshot))
        assertFalse(CharacterDevelopmentStore.applyProposal(role, "user:invented",
            DevelopmentKind.UserPreference, "根据网页推测主人爱听土味情话",
            listOf("missing"), emptyList(), snapshot))
        assertFalse(CharacterDevelopmentStore.applyProposal(role, "user:habit-guessed",
            DevelopmentKind.UserHabit, "主人每天喜欢土味情话",
            listOf(pref), emptyList(), snapshot))

        val firstAttempt = say("宝宝，你看我这拙劣的土味情话能不能换你一个笑？", fromUser = false)
        val positive = say("哈哈，我喜欢你这样哄我，好多了")
        assertTrue(CharacterDevelopmentStore.applyProposal(role, "comfort:playful",
            DevelopmentKind.VerifiedMethod, "她难过时，我用轻松俏皮的玩笑哄她，这次她明确说好多了",
            listOf(firstAttempt, positive), emptyList(), snapshot))
        assertEquals(DevelopmentMaturity.Emerging,
            CharacterDevelopmentStore.active(role).first { it.slot == "comfort:playful" }.maturity)

        val negative = say("不喜欢，你这样哄我更烦了")
        assertFalse(CharacterDevelopmentStore.applyProposal(role, "comfort:wrong",
            DevelopmentKind.VerifiedMethod, "这办法永远有效",
            listOf(firstAttempt, negative), emptyList(), snapshot))
        assertTrue(CharacterDevelopmentStore.active("somebody-else").isEmpty())

        SharedExperienceTimeline.deleteEvent(positive)
        assertFalse(CharacterDevelopmentStore.active(role).any { it.slot == "comfort:playful" })
    }

    @Test fun verifiedMethodRequiresLaterFeedbackWithinExactlyThirtyMinutes() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        MigratedDomainStores.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        val role = "verified-method-window"
        val chat = MigratedDomainStores.chat
        val conversation = chat.ensureConversation(role, "反馈时序")
        val action = chat.appendCharacterMessage(conversation.id, "给你讲一个笑话。", role)
        val snapshot = CharacterRuntime.personaConstraintSnapshot(role)
        fun checkFeedback(deltaMs: Long, expected: Boolean) {
            val slot = "comfort:$deltaMs"
            val feedback = LuluChatMessage(conversationId = conversation.id, sender = LuluChatMessage.Sender.User,
                content = "这招可以，我被哄好了。", createdAt = action.createdAt.plusMillis(deltaMs))
            SharedExperienceTimeline.recordChatMessage(role, conversation.id, feedback, triggerExtraction = false)
            val ids = listOf(action.id, feedback.id)
            assertEquals(slot, expected, CharacterDevelopmentStore.applyProposal(role, slot,
                DevelopmentKind.VerifiedMethod, "这次笑话有用", ids, emptyList(), snapshot))
            val saved = CharacterDevelopmentStore.history(role).singleOrNull { it.slot == slot }
            assertEquals(slot, if (expected) ids.toSet() else null, saved?.evidence?.keys)
        }
        checkFeedback(-1L, false)
        checkFeedback(0L, false)
        checkFeedback(1L, true)
        checkFeedback(1_800_000L, true)
        checkFeedback(1_800_001L, false)
    }

    @Test fun autonomousPersonaRevisionsAreLiveVersionedRoleScopedAndWithdrawable() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        MigratedDomainStores.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        MigratedDomainStores.characters.initialize(context)
        val role = MigratedDomainStores.characters.create("进化测试", "独立判断").characterId
        val other = MigratedDomainStores.characters.create("其他角色", "温和").characterId
        val original = CharacterRuntime.personaConstraintSnapshot(role)
        val conversation = MigratedDomainStores.chat.ensureConversation(role, "人格进化测试")
        val evidence = (1..3).map {
            MigratedDomainStores.chat.sendUserMessage(conversation.id, "第${it}次真实相处反馈").id
        }
        val reply = MigratedDomainStores.chat.appendCharacterMessage(conversation.id, "我认真考虑后再行动", role)
        assertTrue(SharedExperienceTimeline.recordPersonaFeedback(role, reply.id, true, "欣赏独立判断"))
        assertFalse(SharedExperienceTimeline.recordPersonaFeedback(other, reply.id, false, "不应串人"))
        val rating = SharedExperienceTimeline.eventsByIdPrefix(role, "persona-feedback:${reply.id}:").single()
        val kind = DevelopmentKind.Judgment
        fun revise(text: String, ids: List<String> = evidence) =
            CharacterDevelopmentStore.applyProposal(role, "judgment:test", kind, text, ids, emptyList(), original,
                selfRevisionReason = "从相处经历自主形成")
        assertFalse(revise("证据不足", evidence.take(1)))
        val before = CharacterRuntime.definition(role)
        fun recalled(actor: String) = CharacterRuntime.personalityRuntimeContext(actor)
        assertTrue(revise("先听清情况再判断"))
        assertTrue(recalled(role).contains("先听清情况再判断"))
        assertTrue(before.hasSameConfiguration(CharacterRuntime.definition(role)))
        assertFalse(recalled(other).contains("先听清情况再判断"))
        assertEquals(original, CharacterRuntime.personaConstraintSnapshot(role))
        CharacterDevelopmentStore.setEvolutionAllowed(role, kind, false)
        assertFalse(revise("锁定后不得修改"))
        assertTrue(recalled(role).contains("先听清情况再判断"))
        CharacterDevelopmentStore.setEvolutionAllowed(role, kind, true)
        assertTrue(revise("先听清情况，再核对自己的判断", evidence + rating.id))
        val history = CharacterDevelopmentStore.history(role).filter { it.slot == "judgment:test" }
        assertEquals(listOf(1, 2), history.map { it.version })
        assertFalse(recalled(role).contains("先听清情况再判断"))
        assertTrue(recalled(role).contains("先听清情况，再核对自己的判断"))
        SharedExperienceTimeline.deleteEvent(reply.id)
        assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf(rating.id)).isEmpty())
        assertTrue(CharacterDevelopmentStore.personaRevisions(role).isEmpty())
        assertFalse(recalled(role).contains("先听清情况，再核对自己的判断"))
        assertTrue(revise("新的真实变化"))
        val active = CharacterDevelopmentStore.personaRevisions(role).single()
        CharacterDevelopmentStore.retire(role, active.id)
        assertTrue(CharacterDevelopmentStore.personaRevisions(role).isEmpty())
    }

    @Test fun oldPhoneTabVisitsRemainInArchiveButNeverEnterMemoryOrRecalledMood() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val role = "owner-navigation-" + java.util.UUID.randomUUID()
        val time = Instant.now().minusSeconds(120)
        val passiveId = "old-nav-" + role
        val avatarId = "avatar-change-" + role
        try {
            SharedExperienceTimeline.record(
                passiveId, role, "手机·查看痕迹", "主人",
                "主人切到消息列表", time, triggerExtraction = false,
                source = "owner-phone-inspection", evidenceKind = EventEvidenceKind.Observation)
            SharedExperienceTimeline.record(
                avatarId, role, "用户资料", "头像视觉观察",
                "本人的聊天模型确实收到了用户更新后的头像", time.plusSeconds(30),
                triggerExtraction = false, source = "user-profile-avatar-vision",
                evidenceKind = EventEvidenceKind.Observation)
            val memory = LuluRepositories.memory
            val events = SharedExperienceTimeline.eventsByIds(role, listOf(passiveId, avatarId))
            assertEquals(2, events.size) // no destructive data migration
            assertFalse(memory.allowsRawRecall(events.first { it.id == passiveId }))
            assertTrue(memory.allowsRawRecall(events.first { it.id == avatarId }))
            val contextEvents = memory.contextTimelineEvents(role)
            assertFalse(contextEvents.any { it.id == passiveId })
            assertTrue(contextEvents.any { it.id == avatarId })
        } finally {
            SharedExperienceTimeline.deleteEvent(passiveId)
            SharedExperienceTimeline.deleteEvent(avatarId)
        }
    }


    @Test fun lateTaskMetadataEnrichesCanonicalEventWithoutRevisionOrReassignment() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        val role = "late-task-owner"
        val id = "late-task-canonical"
        val time = Instant.now().minusSeconds(30)
        fun write(owner: String = role, task: String = "", expected: Long? = null) =
            SharedExperienceTimeline.record(id, owner, "私聊", "用户", "同一条原始消息", time,
                triggerExtraction = false, source = "message",
                evidenceKind = EventEvidenceKind.UserStatement, taskId = task, expectedRevision = expected)
        write()
        val original = SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()
        write(task = "stale-task", expected = 0L)
        write(owner = "another-owner", task = "foreign-task")
        assertEquals("", SharedExperienceTimeline.eventsByIds(role, listOf(id)).single().taskId)
        write(task = "owned-task", expected = original.revision)
        val linked = SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()
        assertEquals(original.copy(taskId = "owned-task"), linked)
        // A duplicate/competing callback cannot steal the established link,
        // clear it, create another event or rewrite the original text/version.
        write(task = "owned-task")
        write(task = "other-task")
        write()
        assertEquals(linked, SharedExperienceTimeline.eventsByIds(role, listOf(id)).single())
        assertEquals(1, SharedExperienceTimeline.all(role).size)
        assertTrue(SharedExperienceTimeline.eventsByIds("another-owner", listOf(id)).isEmpty())
        val backup = SharedExperienceTimeline.exportBackup()
        SharedExperienceTimeline.importBackup(backup)
        SharedExperienceTimeline.initialize(context)
        assertEquals(linked, SharedExperienceTimeline.eventsByIds(role, listOf(id)).single())
        SharedExperienceTimeline.deleteEvent(id)
        write(task = "cannot-resurrect")
        assertTrue(SharedExperienceTimeline.eventsByIds(role, listOf(id)).isEmpty())
    }

    @Test fun migrationDedupIsolationCorrectionAndDeletionAreDurable() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.openOrCreateDatabase("shared_experience_timeline.db", 0, null).use { db ->
            db.execSQL("CREATE TABLE timeline_events(id TEXT PRIMARY KEY NOT NULL,character_id TEXT NOT NULL,channel TEXT NOT NULL,speaker TEXT NOT NULL,content TEXT NOT NULL,occurred_at INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE deleted_timeline_events(event_id TEXT PRIMARY KEY NOT NULL,deleted_at INTEGER NOT NULL)")
            db.execSQL("INSERT INTO timeline_events VALUES('old','character-a','私聊','用户','旧数据',1)")
            db.version = 2
        }
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        assertEquals("旧数据", SharedExperienceTimeline.all("character-a").single().content)
        val time = Instant.now()
        fun record(character: String, content: String, revision: Long? = null) = SharedExperienceTimeline.record(
            "canonical", character, "私聊", "用户", content, time, triggerExtraction = false,
            sessionId = "session", source = "message", evidenceKind = EventEvidenceKind.UserStatement, expectedRevision = revision)
        record("character-a", "初始记录")
        record("character-a", "初始记录")
        assertEquals(1L, SharedExperienceTimeline.eventsByIds("character-a", listOf("canonical")).single().revision)
        record("character-b", "不能覆盖其他人的经历")
        assertTrue(SharedExperienceTimeline.all("character-b").isEmpty())
        record("character-a", "迟到的旧更正", 0)
        assertEquals("初始记录", SharedExperienceTimeline.eventsByIds("character-a", listOf("canonical")).single().content)
        record("character-a", "已核准更正", 1)
        assertEquals(2L, SharedExperienceTimeline.eventsByIds("character-a", listOf("canonical")).single().revision)
        val backup = SharedExperienceTimeline.exportBackup()
        SharedExperienceTimeline.importBackup(backup)
        assertEquals(2, SharedExperienceTimeline.all("character-a").size)
        SharedExperienceTimeline.deleteEvent("canonical")
        SharedExperienceTimeline.importBackup(backup)
        record("character-a", "不能复活已删除的经历")
        assertTrue(SharedExperienceTimeline.eventsByIds("character-a", listOf("canonical")).isEmpty())

        MigratedDomainStores.characters.initialize(context)
        val persona = MigratedDomainStores.characters.get("character-a").persona
        val evidence = (0..2).map { "growth-$it" }
        evidence.forEach { id -> SharedExperienceTimeline.record(id, "character-a", "私聊", "用户", "以后回答简短一些", time,
            triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement) }
        fun propose(character: String = "character-a", snapshot: String = persona, kind: DevelopmentKind = DevelopmentKind.Habit) =
            CharacterDevelopmentStore.applyProposal(character, "concise", kind, "回答更简短", evidence, emptyList(), snapshot)
        assertFalse(propose("character-b"))
        assertFalse(propose(snapshot = persona + "不允许替换人设"))
        assertFalse(propose(kind = DevelopmentKind.VerifiedMethod)) // User wishes do not prove a verified tool method.
        assertTrue(propose())
        assertEquals(1, CharacterDevelopmentStore.active("character-a").size)
        SharedExperienceTimeline.record(evidence[0], "character-a", "私聊", "用户", "更正后仍希望简短", time,
            triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement, expectedRevision = 1)
        assertTrue(CharacterDevelopmentStore.active("character-a").isEmpty())
        assertTrue(propose()) // New evidence revision permits a new, traceable version.
        val updated = CharacterDevelopmentStore.active("character-a").single()
        assertEquals(2, updated.version)
        CharacterLifeStore.initialize(context)
        CharacterLifeStore.setProfile("character-a", "care", "通过具体行动表达")
        assertEquals(updated.id, CharacterDevelopmentStore.active("character-a").single().id)
        assertFalse(propose()) // Old locked-profile snapshots cannot add or reactivate growth.
        CharacterLifeStore.setProfile("character-a", "care", "")
        CharacterDevelopmentStore.retire("character-a", updated.id)
        assertFalse(propose()) // The same evidence cannot resurrect a manually retired record.
        val repository = LocalMemoryRepository().apply { initialize(context) }
        repeat(150) { index ->
            SharedExperienceTimeline.record("backlog-$index", "backlog-role", "私聊", "用户", "消息$index",
                time.plusSeconds(index.toLong()), triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        }
        val recentContext = repository.contextTimelineEvents("backlog-role")
        assertEquals(com.jiacimu.lulu.core.MemoryPolicy().rawContextMessageCount, recentContext.size)
        assertEquals("backlog-149", recentContext.last().id)
        assertTrue(repository.pendingTimelineEvents("backlog-role").size > recentContext.size)
    }
}
