package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class OnlineChatExperienceTest {
    @Test fun authoredOnlineTimeReplacesFiveMinuteBoundaryAndFreshMessageCanOverride() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("自主感知时间").characterId
        ProactivePerceptionPolicyStore.update(role) { it.copy(enabled = true, adaptiveFrequency = true) }
        val now = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity, "test", false, now)
        val old = CompanionOnlineStore.states.value.getValue(role).onlineUntil
        val chosen = now.plusSeconds(3600)
        assertEquals(now.plusSeconds(300), old)
        assertTrue(CompanionOnlineStore.chooseOnlineReviewAt(role, old.toEpochMilli(), chosen, now))
        assertEquals(chosen, CompanionOnlineStore.authoredOnlineReviewAt(role))
        assertFalse(CompanionOnlineStore.claimOnlineExpiry(role, old.toEpochMilli(), now.plusSeconds(300)))
        CompanionOnlineStore.recordActivity(role, now.plusSeconds(10))
        assertEquals(chosen, CompanionOnlineStore.authoredOnlineReviewAt(role))
        assertEquals(chosen.plusSeconds(900), ordinaryAfterAuthoredOnlineReview(old, chosen))
        val incoming = now.plusSeconds(60)
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity, "新消息", false, incoming)
        assertNull(CompanionOnlineStore.authoredOnlineReviewAt(role))
        assertEquals(incoming.plusSeconds(300), CompanionOnlineStore.states.value.getValue(role).onlineUntil)
        assertFalse(CompanionOnlineStore.chooseOnlineReviewAt(role, chosen.toEpochMilli(),
            now.plusSeconds(7200), incoming))
        val next = CompanionOnlineStore.states.value.getValue(role).onlineUntil
        val earlier = incoming.plusSeconds(60)
        assertTrue(CompanionOnlineStore.chooseOnlineReviewAt(role, next.toEpochMilli(), earlier, incoming))
        assertEquals(earlier, CompanionOnlineStore.authoredOnlineReviewAt(role))
        assertTrue(perceptionOutputGuide(true, false).contains("nextPerceptionAt"))
    }

    @Test fun concisePrivateOutputStillRequiresTheCompleteDecision() {
        val prompt = perceptionOutputGuide(true, false, concisePrivateReply = true)
        assertTrue(prompt.contains("一到几句"))
        assertTrue(prompt.contains("用户要详细说明或事情复杂时再展开"))
        assertTrue(prompt.contains("commitmentChanges 和 lifeChanges 两个数组必填"))
        assertTrue(prompt.contains("一个完整 JSON 对象"))
    }
    @Test fun failedPrivateTurnSurvivesSeenCursorAndMergesWithNextUserMessage() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("未完成私聊恢复回归").characterId
        val chat = MigratedDomainStores.chat.ensureConversation(role, "test")
        val first = MigratedDomainStores.chat.sendUserMessage(chat.id, "已经起来吃饭了")
        val second = MigratedDomainStores.chat.sendUserMessage(chat.id, "昨晚没有按时休息")
        val attempted = CompanionOnlineStore.unreadChatSnapshot(role)
        assertTrue(attempted.messageIds.containsAll(setOf(first.id, second.id)))
        CompanionOnlineStore.retainUnresolvedPrivateReplies(role, attempted)
        // A later unrelated observation must not consume the failed private turn.
        CompanionOnlineStore.markSeen(role, attempted)
        Thread.sleep(10)
        val latest = MigratedDomainStores.chat.sendUserMessage(chat.id, "啊")
        val recovered = CompanionOnlineStore.unreadChatSnapshot(role)
        assertEquals(setOf(first.id, second.id), recovered.unresolvedReplyIds)
        assertTrue(recovered.messageIds.containsAll(setOf(first.id, second.id, latest.id)))
        val dialogue = PrivateChatExpressionContext.unreadConversation(
            role, chat.id, MigratedDomainStores.chat.messages(chat.id).value, recovered)
        assertEquals("已经起来吃饭了\n昨晚没有按时休息\n啊", dialogue.last().content)
        // Only exact delivered evidence settles the original failed IDs.
        assertTrue(CompanionOnlineStore.acknowledgeDeliveredReply(role, chat.id, setOf(latest.id)))
        val remaining = CompanionOnlineStore.unreadChatSnapshot(role)
        assertEquals(setOf(first.id, second.id), remaining.unresolvedReplyIds)
        assertFalse(latest.id in remaining.messageIds)
        assertTrue(CompanionOnlineStore.acknowledgeDeliveredReply(role, chat.id, remaining.messageIds))
        assertTrue(CompanionOnlineStore.unreadChatSnapshot(role).messageIds.isEmpty())
    }

    @Test fun decisionEnvelopeExamplesAreRealJsonAndKeepAuthoredAgency() {
        val examples = decisionJsonEnvelopeGuide.lineSequence().map { it.trim() }
            .filter { it.startsWith("普通发言：") || it.startsWith("主动沉默：") }
            .map { JSONObject(it.substringAfter('：')) }.toList()
        assertEquals(2, examples.size)
        assertEquals("message", examples[0].getString("action"))
        assertTrue(examples[0].getString("text").isNotBlank())
        assertFalse(examples[0].has("bubbles"))
        assertTrue(examples[0].getString("innerThought").isNotBlank())
        assertTrue(decisionJsonEnvelopeGuide.contains("可选 innerThoughtBasis 为对象"))
        assertEquals(0, examples[0].getJSONArray("commitmentChanges").length())
        assertEquals(0, examples[0].getJSONArray("lifeChanges").length())
        assertEquals("silent", examples[1].getString("action"))
        assertFalse(examples[1].has("text"))
        examples.forEach { example ->
            assertTrue(example.getJSONObject("appraisal").getJSONArray("privateIdeas")
                .getString(0).isNotBlank())
        }
        assertTrue(decisionJsonEnvelopeGuide.contains("不要在对象外写分析"))
    }

    @Test fun finalPerceptionContractSeparatesExpansionFromTheActorsRequiredFields() {
        val plain = perceptionOutputGuide(false, false)
        assertTrue(plain.contains("本轮只允许返回正式人物决定，不得输出 expandCapabilities"))
        assertFalse(plain.contains("【本轮私聊附加必填】"))
        assertTrue(plain.contains("正式决定都写 innerThought 字符串"))
        assertTrue(plain.contains("选择不发言"))
        assertTrue(plain.contains("实质相同"))
        assertTrue(plain.contains("填空字符串"))
        assertTrue(plain.contains("不能代替心声"))
        assertFalse(plain.contains("【本轮在线到期附加必填】"))

        val expanded = perceptionOutputGuide(true, true,
            com.jiacimu.lulu.ai.ToolDecision.EXPANSION_INSTRUCTION)
        assertTrue(expanded.contains("下面所有 action、想法、责任及在线交接必填项均不适用于展开请求"))
        assertTrue(expanded.contains("【本轮私聊附加必填】"))
        assertTrue(expanded.contains("正式决定都写 innerThought 字符串"))
        assertTrue(expanded.contains("innerThoughtBasis 可用 focus、change、unsaidWhy"))
        assertTrue(expanded.contains("细小联想、犹豫或在意也算"))
        assertTrue(expanded.contains("填空字符串"))
        assertTrue(expanded.indexOf("均不适用于展开请求") < expanded.indexOf("正式决定都写 innerThought 字符串"))
        assertTrue(expanded.contains("【本轮在线到期附加必填】"))
        assertEquals(1, expanded.split("【唯一输出格式｜正式人物决定】").size - 1)
        val final = perceptionOutputGuide(true, false,
            com.jiacimu.lulu.ai.ToolDecision.FINAL_EXPANSION_INSTRUCTION)
        assertTrue(final.contains("本轮只允许返回正式人物决定，不得输出 expandCapabilities"))
        assertFalse(final.contains("【本轮在线到期附加必填】"))

        val instructions = proactiveDecisionInstruction("single-wire-contract", true, includeOutputGuide = false)
        assertFalse(instructions.contains("【唯一输出格式｜正式人物决定】"))
        assertEquals(1, (instructions + expanded).split("【唯一输出格式｜正式人物决定】").size - 1)
    }

    @Test fun condensedSharedRulesRetainAgencyAndKeepPrivateVoiceSeparateFromActions() {
        assertTrue(spontaneousInnerVoiceGuide.length < 1400)
        assertTrue(continuingLifeDecisionGuide.length < 550)
        assertTrue(sharedFullLifeDecisionGuide.length < 850)
        assertTrue(CharacterSpontaneityGuide.autonomousPrinciples.length < 400)
        for (direct in listOf(true, false)) {
            val prompt = proactiveDecisionInstruction("compact-actor", direct)
            for (field in listOf("appraisal.privateIdeas", "innerThoughtBasis", "innerLife.motives",
                "plan_personal_activity", "dueAt", "capture_screen", "start_study_watch",
                "requiresPreviousSuccess", "commitmentTaskId", "outcomeEvidenceId")) {
                assertTrue("Missing contract: $field", prompt.contains(field))
            }
            assertEquals(1, prompt.split(spontaneousInnerVoiceGuide).size - 1)
            assertTrue(prompt.contains("选择来自本人意愿与已授权能力"))
            assertTrue(prompt.contains("每次开启新的持续监督时段需取得该时段许可"))
        }
    }

    @Test fun actionFormatRepairCannotFlipChosenSleepOrLoseItsTaskHandoff() {
        val originalChecks = org.json.JSONArray()
            .put(JSONObject().put("taskId", "real-responsibility-id")
                .put("at", "2026-11-15T11:30:00+09:00")
                .put("reason", "本人约好到时核验"))
        val original = OnlineActionRepairHandoff("sleep", "已决定回复后休眠", originalChecks)
        val repair = OnlineActionRepairHandoff("continue", "修正了另一个工具参数",
            org.json.JSONArray())
        val carried = onlineHandoffAfterActionRepair(
            original, repair, onlyFixingActionFields = false)
        assertEquals("sleep", carried.choice)
        assertEquals(original.reason, carried.reason)
        assertSame("Handoff must retain the exact model-chosen responsible tasks",
            originalChecks, carried.nextChecks)
        assertEquals("sleep", onlineHandoffAfterActionRepair(
            original, repair, onlyFixingActionFields = true).choice)
        // Only when the first response made NO online choice may a
        // correction supply one (the normal online contract still validates it).
        val missing = OnlineActionRepairHandoff("", "", null)
        val corrected = onlineHandoffAfterActionRepair(
            missing, repair, onlyFixingActionFields = false)
        assertEquals("continue", corrected.choice)
        assertSame(repair.nextChecks, corrected.nextChecks)
        assertEquals("", onlineHandoffAfterActionRepair(
            missing, repair, onlyFixingActionFields = true).choice)
    }

    @Test fun explicitRestInOrdinaryChatClosesTheCurrentWindowAfterTheActualReply() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("聊天后立即休眠回归").characterId
        val instructions = proactiveDecisionInstruction(role, directPrivateChat = true)
        assertTrue(instructions.contains("本轮即时休眠"))
        assertTrue(instructions.contains("onlineDecision"))
        assertTrue(instructions.contains("不必等到五分钟结束"))
        fun eligible(
            delivered: Boolean = true, silent: Boolean = false,
            current: Boolean = true, reason: String = "想现在休息",
            expiry: Long = 0L, choice: String = "sleep",
        ) = shouldSettleImmediateOnlineSleep(
            awakeAtDecision = true, onlineExpiryAtMillis = expiry,
            onlineChoice = choice, onlineChoiceReason = reason,
            hasUnreadUserMessage = true, replyDelivered = delivered,
            explicitlySilent = silent, originalBatchCurrent = current,
        )
        assertTrue("An explicit same-turn choice may settle before the five-minute deadline", eligible())
        assertFalse("A failed reply cannot be mistaken for a delivered farewell", eligible(delivered = false))
        assertTrue("Silence must be consciously selected by the model", eligible(delivered = false, silent = true))
        assertFalse("A superseded old chat turn cannot put a new turn to sleep", eligible(current = false))
        assertFalse("An invalid online decision is never treated as consent", eligible(reason = ""))
        assertFalse("Continue is not a rest choice", eligible(choice = "continue"))
        assertFalse("Expiry sleep follows its existing separate settlement path", eligible(expiry = 1234L))
        assertFalse(shouldSettleImmediateOnlineSleep(
            awakeAtDecision = false, onlineExpiryAtMillis = 0L,
            onlineChoice = "sleep", onlineChoiceReason = "我想休息",
            hasUnreadUserMessage = false, replyDelivered = false,
            explicitlySilent = true, originalBatchCurrent = true))

        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity,
            "真实用户聊天", perceiveNow = false)
        val originalDeadline = CompanionOnlineStore.states.value.getValue(role).onlineUntil
        assertTrue(originalDeadline.isAfter(java.time.Instant.now()))
        // The same-turn decision executes the authoritative state transition,
        // not another online-expiry perception / model generation.
        assertTrue(CompanionOnlineStore.goOfflineByChoice(role))
        assertEquals(CompanionOnlineReason.SelfChosenSleep,
            CompanionOnlineStore.states.value.getValue(role).reason)
        assertFalse(CompanionOnlineStore.isOnline(role))
        assertTrue(CompanionOnlineStore.states.value.getValue(role).onlineUntil
            .isBefore(originalDeadline))
    }

    @Test fun actionableConcernSurvivesSleepWithOneGroundedRecoveryNotAnAuthoredAction() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        runCatching { androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build()) }
        CharacterInnerLifeStore.initialize(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("休眠交接保底").characterId
        val now = java.time.Instant.now()
        val event = "sleep-handoff-$role"
        SharedExperienceTimeline.record(event, role, "私聊", "用户", "目前还没有取得结果",
            now.minusSeconds(10), triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        CharacterInnerLifeStore.recordCausalTransition(role, event,
            JSONObject().put("pendingConcerns", org.json.JSONArray().put(JSONObject()
                .put("status", "open").put("topicKey", "unfinished")
                .put("focus", "想确认实际结果").put("whyItMatters", "仍在意实际效果")
                .put("possibleNextStep", "根据真实反馈重新考虑"))),
            null, null, "silent", "", "", now)
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity,
            "真实用户反馈", perceiveNow = false, now = now)
        assertTrue(CompanionOnlineStore.goOfflineByChoice(role, now))
        assertTrue(RoleDayScheduleStore.plans(context, role).isEmpty())
        assertTrue(CompanionSleepHandoff.ensure(context, role, null, now.plusSeconds(1)).ok)
        assertTrue(RoleDayScheduleStore.plans(context, role).isEmpty())
        assertEquals(1, CharacterOpenConcernRuntime.active(
            CharacterInnerLifeStore.snapshot(role).optJSONArray("openConcerns"), now.plusSeconds(300)).size)
    }

    @Test fun fiveMinuteReappraisalCanSaveANewConcernAndHandItOffBeforeRest() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        runCatching { androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build()) }
        CharacterInnerLifeStore.initialize(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("复查原挂心的时间归本人").characterId
        val now = java.time.Instant.ofEpochMilli(System.currentTimeMillis())
        val eventId = "hurt-attribution-$role"
        val observationId = "online-awareness-$role-reappraisal"
        SharedExperienceTimeline.record(eventId, role, "私聊", "用户", "你刚才那样说让我很难过",
            now.minusSeconds(300), triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        SharedExperienceTimeline.record(observationId, role, "在线感知", "实际观察", "窗口到期后读取了真实当前时间",
            now, triggerExtraction = false, source = "online-awareness", evidenceKind = EventEvidenceKind.Observation)
        CharacterInnerLifeStore.recordCausalTransition(
            role, eventId, JSONObject().put("meaning", "当时先听她说完"), null, null, "silent", "", "", now.minusSeconds(300),
        )
        CharacterInnerLifeStore.recordCausalTransition(
            role, eventId, JSONObject().put("pendingConcerns", org.json.JSONArray().put(
                JSONObject().put("status", "open").put("topicKey", "repair-trust")
                    .put("focus", "那句话让她受伤，我想找合适的时机弥补")
                    .put("whyItMatters", "她明确说难过，而我仍然在意我们是否理解了彼此")
            )), null, null, "silent", "", "", now, observationId = observationId,
        )
        val open = CharacterOpenConcernRuntime.active(
            CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns"), now).single()
        assertEquals(eventId, open.optString("evidenceId"))
        val threadId = open.getString("id")
        val due = now.plusSeconds(180)
        val checks = org.json.JSONArray().put(JSONObject().put("topicKey", "repair-trust")
            .put("at", due.toString()).put("reason", "在意"))
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity,
            "刚收到关系反馈", perceiveNow = false, now = now)
        assertNull(CompanionSleepHandoff.proposalIssue(context, role, checks, now))
        assertTrue(CompanionOnlineStore.goOfflineByChoice(role, now, checks))
        assertEquals(CompanionOnlineReason.SelfChosenSleep, CompanionOnlineStore.states.value.getValue(role).reason)
        val plan = RoleDayScheduleStore.plans(context, role).single()
        assertEquals(threadId, plan.concernId)
        assertEquals(due, plan.dueAt)
        assertTrue(plan.isConcernCheck())
        assertTrue(RoleDayScheduleStore.ownConcernChecksCoverActive(context, role, now))
        assertTrue(CompanionSleepHandoff.ensure(context, role, checks, now).ok)
        assertEquals(listOf(plan.id), RoleDayScheduleStore.plans(context, role).map { it.id })
        assertTrue(CharacterLifeVisibility.matters(role, now, plans = listOf(plan))
            .any { it.sourceId == threadId && "已安排回看" in it.detail })

        RoleDayScheduleStore.acknowledgeDueDecisions(context, role,
            at = due.plusSeconds(30), observedAt = due.minusSeconds(1))
        assertEquals("planned", RoleDayScheduleStore.plans(context, role).single().status)
        RoleDayScheduleStore.acknowledgeDueDecisions(context, role,
            at = due.plusSeconds(60), observedAt = due)
        assertEquals("completed", RoleDayScheduleStore.plans(context, role).single().status)
        assertTrue(CharacterOpenConcernRuntime.active(
            CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns"), due).any {
            it.optString("id") == threadId
        })
    }

    @Test fun groupPeerBubbleDoesNotOpenAnotherImmediateOnlineReplyButUserTurnDoes() {
        // Member A's actual group message remains witnessed by B, but never
        // becomes a synthetic NEW user request to B (which would ping-pong).
        val groupId = "peer-react-group"
        val peerMessage = LuluChatMessage(conversationId = groupId,
            sender = LuluChatMessage.Sender.Character, content = "我想喝水",
            authorCharacterId = "role-a")
        val ownerMessage = LuluChatMessage(conversationId = groupId,
            sender = LuluChatMessage.Sender.User, content = "你们在聊什么？")
        assertFalse(CompanionOnlineStore.startsImmediateChatReply(peerMessage))
        assertTrue(CompanionOnlineStore.startsImmediateChatReply(ownerMessage))
        assertFalse(CompanionOnlineStore.startsImmediateChatReply(
            peerMessage.copy(sender = LuluChatMessage.Sender.System)))
        assertFalse(CompanionOnlineStore.startsImmediateChatReply(
            ownerMessage.copy(status = LuluChatMessage.Status.Failed)))
        assertFalse(CompanionOnlineStore.startsImmediateChatReply(
            ownerMessage.copy(id = "voice-test-group-turn")))
        // Other members keep their own ability to speak when an actual person
        // initiates a new round; no per-role personality is imposed here.
        val privateMessage = ownerMessage.copy(conversationId = "private-role")
        assertTrue(CompanionOnlineStore.startsImmediateChatReply(privateMessage))
    }

    @Test fun tomorrowDailyAlarmDoesNotCountAsTonightUnverifiedOutcomeFollowUp() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        com.jiacimu.lulu.system.LuluAlarmSystem.initialize(context)
        val character = MigratedDomainStores.characters.create("隔夜复查交接回归")
        val role = character.characterId
        val now = java.time.Instant.now()
        val nextDailyAt = now.plusSeconds(24 * 3600)
        val previous = CommitmentTask(
            characterId = role,
            goal = "每晚监督睡前准备",
            repeat = "daily",
            status = CommitmentTaskStatus.WaitingForFeedback,
            dueAt = now.minusSeconds(600),
            nextCheckAt = null,
            completionCondition = "主人确实完成睡前准备",
            attemptCount = 1,
            dailyNextDueAt = nextDailyAt,
        )
        val dailyAlarm = com.jiacimu.lulu.system.LuluAlarmSystem.create(
            role, character.displayName, nextDailyAt, "明晚的独立定时行动",
            commitmentTaskId = previous.id,
        ).getOrThrow()
        CommitmentTaskStore.initialize(context)
        CommitmentTaskStore.save(previous.copy(dailyNextAlarmId = dailyAlarm.id))
        var reviewAlarmId: String? = null
        try {
            assertTrue("A future daily alarm cannot certify yesterday's result",
                com.jiacimu.lulu.system.LuluAlarmSystem.list().any { it.id == dailyAlarm.id })
            assertTrue("Tonight still needs its own chosen result check",
                CompanionSleepHandoff.uncovered(context, role, now).any { it.id == previous.id })
            assertTrue(OnlineContinuationPolicy.needsCommitmentRecovery(
                keptAwake = false, superseded = false,
                hasUncoveredCommitment = CompanionSleepHandoff.uncovered(context, role, now)
                    .isNotEmpty()))

            val reviewAt = now.plusSeconds(900)
            val reviewAlarm = com.jiacimu.lulu.system.LuluAlarmSystem.create(
                role, character.displayName, reviewAt, "今晚实际结果复查",
                silentCallback = true, commitmentTaskId = previous.id,
            ).getOrThrow()
            reviewAlarmId = reviewAlarm.id
            CommitmentTaskStore.update(previous.id) { current ->
                current.copy(status = CommitmentTaskStatus.WaitingForFeedback,
                    nextCheckAt = reviewAt, linkedAlarmId = reviewAlarm.id,
                    followUpKind = "verification")
            }
            assertFalse("One real review covers the original occurrence",
                CompanionSleepHandoff.uncovered(context, role, now).any { it.id == previous.id })
            assertFalse(OnlineContinuationPolicy.needsCommitmentRecovery(
                keptAwake = false, superseded = false,
                hasUncoveredCommitment = CompanionSleepHandoff.uncovered(context, role, now)
                    .isNotEmpty()))
        } finally {
            reviewAlarmId?.let(com.jiacimu.lulu.system.LuluAlarmSystem::cancel)
            com.jiacimu.lulu.system.LuluAlarmSystem.cancel(dailyAlarm.id)
            CommitmentTaskStore.remove(previous.id)
        }
    }

    @Test fun ongoingUndatedDutyPersistsWithoutCompulsoryAlarmAtSleep() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        com.jiacimu.lulu.system.LuluAlarmSystem.initialize(context)
        val role = MigratedDomainStores.characters
            .create("长期记挂不强制排期回归").characterId
        val now = java.time.Instant.now()
        val ongoing = CommitmentTask(characterId = role,
            goal = "长期关注主人的学习和休息",
            status = CommitmentTaskStatus.WaitingForFeedback,
            dueAt = null, completionCondition = "持续依据真实反馈调整关心")
        val timed = CommitmentTask(characterId = role,
            goal = "已答应在具体时刻执行的提醒",
            status = CommitmentTaskStatus.Scheduled,
            dueAt = now.plusSeconds(3600))
        CommitmentTaskStore.save(ongoing)
        try {
            CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity,
                "日常感知", perceiveNow = false)
            assertTrue(CompanionSleepHandoff.uncovered(context, role, now).isEmpty())
            assertTrue("The role can rest without inventing a review alarm for every care duty",
                CompanionOnlineStore.goOfflineByChoice(role, now))
            assertFalse(CompanionOnlineStore.isOnline(role, now))
            assertTrue("Sleep does not cancel or complete the responsibility",
                CommitmentTaskStore.active(role).any { it.id == ongoing.id })
            assertTrue("The next natural awake decision can recall it",
                PersistentResponsibilityAttention.select(CommitmentTaskStore.active(role), now)
                    .any { it.id == ongoing.id })
            assertFalse(com.jiacimu.lulu.system.LuluAlarmSystem.list()
                .any { it.commitmentTaskId == ongoing.id })

            // An explicitly chosen undated review must not be silently lost.
            val reviewAt = now.plusSeconds(180)
            val checks = org.json.JSONArray().put(org.json.JSONObject()
                .put("taskId", ongoing.id).put("at", reviewAt.toString())
                .put("reason", "此刻结果仍未知，稍后重新核实"))
            assertNull(CompanionSleepHandoff.proposalIssue(context, role, checks, now))
            assertTrue(CompanionSleepHandoff.ensure(context, role, checks, now).ok)
            val saved = CommitmentTaskStore.active(role).single { it.id == ongoing.id }
            assertNull(saved.dueAt)
            assertEquals(reviewAt, saved.nextCheckAt)
            assertEquals("verification", saved.followUpKind)
            assertTrue(CompanionSleepHandoff.ensure(context, role, checks, now).ok)
            assertEquals(1, com.jiacimu.lulu.system.LuluAlarmSystem.list()
                .count { it.commitmentTaskId == ongoing.id })
            saved.linkedAlarmId?.let(com.jiacimu.lulu.system.LuluAlarmSystem::cancel)

            // A concrete clock promise is different: without its real alarm
            // or linked plan the original sleep handoff remains mandatory.
            CommitmentTaskStore.save(timed)
            assertTrue(CompanionSleepHandoff.uncovered(context, role, now)
                .any { it.id == timed.id })
        } finally {
            CommitmentTaskStore.remove(ongoing.id)
            CommitmentTaskStore.remove(timed.id)
            CompanionOnlineStore.resetCharacter(role)
        }
    }

    @Test fun unfinishedSleepResponsibilityMustHaveDurableOwnFollowUpBeforeOffline() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        com.jiacimu.lulu.system.LuluAlarmSystem.initialize(context)
        val role = MigratedDomainStores.characters.create("睡前责任交接回归").characterId
        val now = java.time.Instant.now()
        val first = CommitmentTask(characterId = role, goal = "陪主人准备入睡",
            status = CommitmentTaskStatus.WaitingForFeedback, attemptCount = 1,
            completionCondition = "已经开始休息且不再玩手机",
            dueAt = now.minusSeconds(600))
        val second = CommitmentTask(characterId = role, goal = "核实睡前陪伴结果",
            status = CommitmentTaskStatus.WaitingForFeedback, attemptCount = 1,
            completionCondition = "有可靠反馈", dueAt = now.minusSeconds(400))
        CommitmentTaskStore.initialize(context)
        CommitmentTaskStore.save(first)
        CommitmentTaskStore.save(second)
        try {
            CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity,
                "睡前陪伴", perceiveNow = false)
            assertFalse(CompanionOnlineStore.goOfflineByChoice(role, now))
            assertTrue(CompanionOnlineStore.isOnline(role, now))
            val checkAt = now.plusSeconds(20 * 60L)
            val one = JSONObject().put("taskId", first.id)
                .put("at", checkAt.toString()).put("reason", "我想确认她是否真的休息")
            val two = JSONObject().put("taskId", second.id)
                .put("at", checkAt.plusSeconds(300).toString())
                .put("reason", "复查先前的陪伴效果")
            val wrongRole = org.json.JSONArray().put(one)
                .put(JSONObject().put("taskId", "another-role-task")
                    .put("at", checkAt.toString()).put("reason", "越权"))
            assertFalse(CompanionOnlineStore.goOfflineByChoice(role, now, wrongRole))
            assertTrue(CompanionOnlineStore.isOnline(role, now))
            assertFalse(com.jiacimu.lulu.system.LuluAlarmSystem.list()
                .any { it.commitmentTaskId in setOf(first.id, second.id) })
            assertTrue(CompanionOnlineStore.goOfflineByChoice(role, now,
                org.json.JSONArray().put(one).put(two)))
            assertFalse(CompanionOnlineStore.isOnline(role, now))
            assertEquals(CompanionOnlineReason.SelfChosenSleep,
                CompanionOnlineStore.states.value.getValue(role).reason)
            for (original in listOf(first, second)) {
                val saved = CommitmentTaskStore.snapshot(role).first { it.id == original.id }
                assertEquals(CommitmentTaskStatus.WaitingForFeedback, saved.status)
                assertEquals("verification", saved.followUpKind)
                assertTrue(saved.isOutcomeReview())
                assertNotNull(saved.nextCheckAt)
                assertTrue(com.jiacimu.lulu.system.LuluAlarmSystem.list().any {
                    it.id == saved.linkedAlarmId && it.characterId == role &&
                        it.commitmentTaskId == original.id && it.silentCallback
                })
            }
            // Existing successors must not create another batch of timers.
            assertTrue(CompanionSleepHandoff.uncovered(context, role, now).isEmpty())
        } finally {
            CommitmentTaskStore.remove(first.id)
            CommitmentTaskStore.remove(second.id)
            CompanionOnlineStore.resetCharacter(role)
        }
    }

    @Test fun roleCanGoOfflineImmediatelyWithoutErasingItsNextWake() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val characterId = MigratedDomainStores.characters.create("即时休眠工具测试").characterId
        val chat = MigratedDomainStores.chat.ensureConversation(characterId, "即时休眠工具测试")
        CompanionOnlineStore.wakeCharacter(characterId, CompanionOnlineReason.NewActivity,
            "角色进入聊天", perceiveNow = false)
        assertTrue(CompanionOnlineStore.isOnline(characterId))
        assertNotNull(CapabilityRegistry.find("go_offline"))

        val step = org.json.JSONArray()
            .put(JSONObject().put("tool", "go_offline")
                .put("args", JSONObject()).put("requiresPreviousSuccess", true))
        val result = OrderedCharacterActions.execute(context, characterId, step,
            requestId = "sleep-after-real-reply", initialCompleted = true)
        assertTrue(result.notes.toString(), result.anyAccepted)
        assertEquals(CompanionOnlineReason.SelfChosenSleep,
            CompanionOnlineStore.states.value.getValue(characterId).reason)
        assertFalse(CompanionOnlineStore.isOnline(characterId))

        // Idempotent replay cannot restart the five-minute window.
        val replay = OrderedCharacterActions.execute(context, characterId, step,
            requestId = "sleep-after-real-reply", initialCompleted = true)
        assertTrue(replay.anyAccepted)
        assertFalse(CompanionOnlineStore.isOnline(characterId))

        // An actual later message remains a valid reason to wake up again.
        MigratedDomainStores.chat.sendUserMessage(chat.id, "宝宝，回来一下")
        assertTrue(CompanionOnlineStore.isOnline(characterId))
        OnlineChatBatchStore.cancel(context, characterId)
    }

    @Test fun directlyNamedSideActionUsesTheSameToolReceiptAndMissingStepIsHonest() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val id = MigratedDomainStores.characters.create("副动作工具别名执行回归").characterId
        CompanionOnlineStore.wakeCharacter(id, CompanionOnlineReason.NewActivity,
            "本轮自主行动", perceiveNow = false)
        val steps = org.json.JSONArray()
            .put(JSONObject().put("action", "go_offline")
                .put("requiresPreviousSuccess", true))
            .put(JSONObject().put("why", "想领一杯水但没有选定任何工具"))
        val result = OrderedCharacterActions.execute(context, id, steps,
            requestId = "side-friendly-and-nameless", initialCompleted = true)
        assertTrue(result.notes.toString(), result.anyAccepted)
        assertTrue(result.notes.first().contains("go_offline"))
        assertTrue(result.notes[1].contains("未填写可执行的工具或动作名称"))
        assertFalse(CompanionOnlineStore.isOnline(id))
    }

    @Test fun malformedSideStepBlocksOnlyItsDependentEffectInTheRealRunner() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("错误步骤不能冒充成功").characterId
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity,
            "本人仍在线", perceiveNow = false)
        val decision = JSONObject().put("action", "silent")
            .put("sideActions", org.json.JSONArray().put("malformed")
                .put(JSONObject().put("tool", "go_offline").put("args", JSONObject())
                    .put("requiresPreviousSuccess", true)))
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        val blocked = OrderedCharacterActions.execute(context, role, steps,
            requestId = "malformed-before-sleep-$role", initialCompleted = true)
        assertTrue(blocked.notes.toString(), blocked.notes.any { it.contains("动作格式无效") })
        assertTrue(blocked.notes.toString(), blocked.notes.any { it.contains("前一步尚未成功") })
        assertFalse(blocked.anyAccepted)
        assertTrue(CompanionOnlineStore.isOnline(role))
        // Explicitly independent follow-up still runs, via its actual slot ID.
        steps.getJSONObject(1).put("requiresPreviousSuccess", false)
        val continued = OrderedCharacterActions.execute(context, role, steps,
            requestId = "independent-after-malformed-$role", initialCompleted = true)
        assertTrue(continued.notes.toString(), continued.anyCompleted)
        assertFalse(CompanionOnlineStore.isOnline(role))
    }

    @Test fun newerUserBubbleDefersOnlyUnstartedStepsInTheOriginalRunner() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("长任务后新消息回归").characterId
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity,
            "角色自己仍在线", perceiveNow = false)
        val first = OnlineChatBatchStore.onUserBubble(context, role)
        // A waiting burst extends its original revision; simulate the actual
        // model taking ownership before a later bubble opens a newer revision.
        assertTrue(OnlineChatBatchStore.claim(context, role, first.revision, first.dueAtMillis))
        val plan = org.json.JSONArray()
            .put(JSONObject().put("tool", "go_offline").put("args", JSONObject()))
            .put(JSONObject().put("tool", "go_offline").put("args", JSONObject()))
        var checked = false
        val result = OrderedCharacterActions.execute(
            context, role, plan, requestId = "defer-stale-steps-$role",
            shouldDeferRemaining = {
                if (!checked) {
                    checked = true
                    val newer = OnlineChatBatchStore.onUserBubble(context, role)
                    assertTrue(newer.revision > first.revision)
                }
                !OnlineChatBatchStore.isCurrent(context, role, first.revision)
            },
        )
        assertFalse(result.anyAccepted)
        assertFalse(result.anyCompleted)
        assertEquals(2, result.notes.size)
        assertTrue(result.notes.all { it.contains("暂缓") && it.contains("没有执行回执") })
        assertTrue("Deferred actions must never falsely put this role to sleep",
            CompanionOnlineStore.isOnline(role))
        assertNotNull("The actual newer user batch remains pending",
            OnlineChatBatchStore.pendingDueAt(context, role))
        OnlineChatBatchStore.cancel(context, role)
    }

    @Test fun rejectedPrimaryKeepsIndependentSecondaryToolExecutable() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("主工具错误与独立步骤回归").characterId
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity,
            "自主执行多动作", perceiveNow = false)
        val invalidName = "unregistered-action-for-multi-step-test"
        val rejection = JSONObject(ToolRouter.execute(context, role, invalidName, JSONObject(),
            requestId = "bad-primary-$role"))
        assertFalse(rejection.optBoolean("success"))
        assertTrue(SharedExperienceTimeline.all(role).any { it.content.contains(invalidName) &&
            it.channel == "工具请求未执行" })
        val step = org.json.JSONArray().put(JSONObject().put("tool", "go_offline")
            .put("args", JSONObject()).put("requiresPreviousSuccess", false))
        val report = OrderedCharacterActions.execute(context, role, step,
            requestId = "still-independent-$role",
            initialCompleted = ToolExecutionStatus.primaryAllowsDependentSteps(invalidName, rejection))
        assertTrue(report.notes.toString(), report.anyCompleted)
        assertFalse(CompanionOnlineStore.isOnline(role))
    }

    @Test fun failedPreviousStepDoesNotExecuteDependentSleep() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val characterId = MigratedDomainStores.characters.create("顺序依赖测试").characterId
        CompanionOnlineStore.wakeCharacter(characterId, CompanionOnlineReason.NewActivity,
            "开始行动", perceiveNow = false)
        val plan = org.json.JSONArray()
            .put(JSONObject().put("tool", "go_offline")
                .put("args", JSONObject()).put("requiresPreviousSuccess", true))
        val skipped = OrderedCharacterActions.execute(context, characterId, plan,
            requestId = "reply-not-delivered", initialCompleted = false)
        assertFalse(skipped.anyAccepted)
        assertTrue(skipped.notes.first().contains("前一步尚未成功"))
        assertTrue(CompanionOnlineStore.isOnline(characterId))
    }

    @Test
    @Config(sdk = [28]) // No Android 13 notification runtime permission in this UI dispatch test.
    fun verifiedReplyCanBeFollowedByRealCallInTheSameOrderedDecision() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        val character = MigratedDomainStores.characters.create("消息之后真实来电测试")
        val role = character.characterId
        MigratedDomainStores.characters.update(character.copy(contactPolicy =
            character.contactPolicy.copy(proactiveCallsEnabled = true)))
        val conversation = MigratedDomainStores.chat.ensureConversation(role, character.displayName)
        ProactiveIncomingCallStore.initialize(context)
        ProactiveIncomingCallStore.clear()
        try {
            // The first action really exists in the chat timeline. The follow-up
            // call depends on its delivery; model prose alone is not a dial command.
            val sent = MigratedDomainStores.chat.appendCharacterMessage(
                conversation.id, "我先回你这句，然后给你打过来。", role)
            val steps = org.json.JSONArray().put(JSONObject()
                .put("tool", "start_call")
                .put("args", JSONObject().put("text", "喂，宝宝，我真的打来了。"))
                .put("requiresPreviousSuccess", true))
            val actionId = "message-then-call-${sent.id}"
            val result = OrderedCharacterActions.execute(context, role, steps,
                requestId = actionId, initialCompleted = true)
            assertTrue(result.notes.toString(), result.anyAccepted)
            assertTrue(result.notes.toString(), result.notes.single().contains("start_call"))
            val pending = ProactiveIncomingCallStore.pending.value
            assertNotNull(pending)
            assertEquals(role, pending!!.characterId)
            assertEquals(conversation.id, pending.conversationId)
            assertEquals("喂，宝宝，我真的打来了。", pending.reason)
            // The old regression created only a pending call/ringtone for
            // nested steps; no full-screen incoming-call notification appeared.
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            val invites = org.robolectric.Shadows.shadowOf(manager).allNotifications.filter {
                it.category == android.app.Notification.CATEGORY_CALL &&
                    it.extras.getString(android.app.Notification.EXTRA_TITLE)
                        ?.contains(character.displayName) == true
            }
            assertEquals("A nested start_call must create the incoming-call invitation", 1, invites.size)
            assertEquals(sent.content, MigratedDomainStores.chat.messages(conversation.id)
                .value.first { it.id == sent.id }.content)
            // Replaying the same chosen action must not dial a second time.
            OrderedCharacterActions.execute(context, role, steps, requestId = actionId,
                initialCompleted = true)
            assertEquals(pending, ProactiveIncomingCallStore.pending.value)
        } finally {
            ProactiveIncomingCallStore.clear()
        }
    }

    @Test fun undeliveredReplyAndDisabledCallsNeverCreateAnIncomingCall() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        val character = MigratedDomainStores.characters.create("顺序来电失败隔离")
        val role = character.characterId
        ProactiveIncomingCallStore.initialize(context)
        ProactiveIncomingCallStore.clear()
        val steps = org.json.JSONArray().put(JSONObject()
            .put("tool", "start_call")
            .put("args", JSONObject().put("text", "接听后再说"))
            .put("requiresPreviousSuccess", true))
        try {
            val skipped = OrderedCharacterActions.execute(context, role, steps,
                requestId = "message-was-not-delivered", initialCompleted = false)
            assertFalse(skipped.anyAccepted)
            assertTrue(skipped.notes.first().contains("前一步尚未成功"))
            assertNull(ProactiveIncomingCallStore.pending.value)

            val denied = OrderedCharacterActions.execute(context, role, steps,
                requestId = "call-not-authorized", initialCompleted = true)
            assertFalse(denied.anyAccepted)
            assertNull(ProactiveIncomingCallStore.pending.value)
        } finally {
            ProactiveIncomingCallStore.clear()
        }
    }

    @Test fun aNewPrivateMessageWakesAnOfflineCharacterWithoutWaitingFiveMinutes() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create(
            "离线新消息主动感知测试", "即使离线也接得住用户的新消息",
        )
        val conversation = MigratedDomainStores.chat.ensureConversation(role.characterId, role.displayName)
        OnlineChatBatchStore.cancel(context, role.characterId)
        CompanionOnlineStore.resetCharacter(role.characterId)
        assertFalse(CompanionOnlineStore.isOnline(role.characterId))

        val sent = MigratedDomainStores.chat.sendUserMessage(conversation.id, "现在在吗？")
        val state = CompanionOnlineStore.states.value.getValue(role.characterId)
        assertTrue(state.onlineUntil.isAfter(sent.createdAt.plusSeconds(290)))
        assertEquals(CompanionOnlineReason.NewActivity, state.reason)
        val due = OnlineChatBatchStore.pendingDueAt(context, role.characterId)
        assertNotNull(due)
        assertEquals(sent.createdAt.toEpochMilli() + OnlineChatBatchStore.QUIET_MILLIS, due)
        assertTrue(CompanionOnlineStore.unreadChatSnapshot(role.characterId).text.contains("现在在吗"))
        OnlineChatBatchStore.cancel(context, role.characterId)
    }

    @Test fun photoFollowedByLaterTextMustRemainInTheSameVisionInputBatch() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create(
            "多消息识图回归", "收到图片再收到文字也要真正看图",
        )
        val chat = MigratedDomainStores.chat.ensureConversation(role.characterId, role.displayName)
        OnlineChatBatchStore.cancel(context, role.characterId)
        CompanionOnlineStore.resetCharacter(role.characterId)
        val source = java.io.File.createTempFile("photo-before-message-", ".png", context.cacheDir)
        val bitmap = android.graphics.Bitmap.createBitmap(
            32, 24, android.graphics.Bitmap.Config.ARGB_8888)
        java.io.FileOutputStream(source).use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
        val stable = com.jiacimu.lulu.QqChatPhotoAttachmentStore.import(
            context, android.net.Uri.fromFile(source))
        source.delete()
        val photo = MigratedDomainStores.chat.sendUserMessage(chat.id,
            com.jiacimu.lulu.encodeQqChatImage(stable, "宝宝你看"))
        // This later bubble has a newer timestamp, but must never replace the
        // image evidence attached to the SAME unread chat turn.
        val words = MigratedDomainStores.chat.sendUserMessage(chat.id,
            "别人对我声音的评价")
        val unread = CompanionOnlineStore.unreadChatSnapshot(role.characterId)
        assertTrue(unread.text.contains("别人对我声音的评价"))
        assertTrue(photo.id in unread.imageEvidenceIds)
        assertTrue(words.id !in unread.imageEvidenceIds)
        assertTrue(photo.id !in unread.newestIds || photo.createdAt == words.createdAt)
        val pixels = runBlocking {
            com.jiacimu.lulu.QqChatImageModelInput.prepare(
                context, role.characterId, unread.imageEvidenceIds)
        }
        assertEquals(1, pixels.count)
        assertEquals(0, pixels.failures)
        assertEquals(1, pixels.urls.size)
        assertTrue(pixels.urls.first().startsWith("data:image/jpeg;base64,"))
        assertTrue(com.jiacimu.lulu.QqChatImageModelInput.lastReadStatus(
            context, role.characterId).contains("1/1 张"))
        assertEquals("这个角色尚无图片读取记录",
            com.jiacimu.lulu.QqChatImageModelInput.lastReadStatus(
                context, role.characterId + "-unrelated"))
        OnlineChatBatchStore.cancel(context, role.characterId)
    }

    @Test fun groupUserMessageQueuesOneSerialRoundForAllParticipants() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        runCatching { androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build()) }
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val a = MigratedDomainStores.characters.create("群成员甲感知", "独立判断").characterId
        val b = MigratedDomainStores.characters.create("群成员乙感知", "独立判断").characterId
        val group = MigratedDomainStores.chat.createGroupConversation("来消息就醒的群聊", listOf(a, b))
        for (id in listOf(a, b)) {
            OnlineChatBatchStore.cancel(context, id)
            CompanionOnlineStore.resetCharacter(id)
            assertFalse(CompanionOnlineStore.isOnline(id))
        }
        val incoming = MigratedDomainStores.chat.sendUserMessage(group.id, "你们都在吗？")
        assertTrue(com.jiacimu.lulu.GroupChatRoundCoordinator.pendingGroup(context, group.id))
        for (id in listOf(a, b)) {
            assertFalse(CompanionOnlineStore.isOnline(id))
            assertTrue(CompanionOnlineStore.unreadChatSnapshot(id).text.contains("你们都在吗"))
            assertNull(OnlineChatBatchStore.pendingDueAt(context, id))
        }
        val observed = mutableListOf<String>()
        com.jiacimu.lulu.GroupChatRoundCoordinator.perceive(context, group.id) { id, source ->
            assertEquals(incoming.id, source.id)
            observed.add(id)
        }
        assertEquals(listOf(a, b), observed)
        assertFalse(com.jiacimu.lulu.GroupChatRoundCoordinator.pendingGroup(context, group.id))
        com.jiacimu.lulu.GroupChatRoundCoordinator.perceive(context, group.id) { _, _ ->
            fail("The same delivered owner bubble must not create a second round")
        }
    }

    @Test fun privateCallWithOneMemberDoesNotDropTheOtherMembersGroupTurn() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        runCatching { androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build()) }
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val busy = MigratedDomainStores.characters.create("正通话的群成员").characterId
        val available = MigratedDomainStores.characters.create("可感知的群成员").characterId
        val group = MigratedDomainStores.chat.createGroupConversation("成员在另一通电话", listOf(busy, available))
        CompanionPresenceStore.beginCall(busy)
        try {
            val incoming = MigratedDomainStores.chat.sendUserMessage(group.id, "看到请回我")
            assertTrue(com.jiacimu.lulu.GroupChatRoundCoordinator.pendingGroup(context, group.id))
            val observed = mutableListOf<String>()
            com.jiacimu.lulu.GroupChatRoundCoordinator.perceive(context, group.id) { id, source ->
                assertEquals(incoming.id, source.id)
                observed.add(id)
            }
            assertEquals(listOf(available), observed)
            assertTrue(incoming.id in CompanionOnlineStore.unreadChatSnapshot(busy).messageIds)
        } finally {
            CompanionPresenceStore.finishCall(busy)
        }
    }

    @Test fun alreadyOnlineRoleTreatsEachNewUserMessageAsItsOwnEvent() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create(
            "已在线消息感知回归", "有新消息就进行一次独立感知",
        ).characterId
        val conversation = MigratedDomainStores.chat.ensureConversation(role, "在线消息窗口")
        OnlineChatBatchStore.cancel(context, role)
        val sessionStart = java.time.Instant.now()
        CompanionOnlineStore.wakeCharacter(
            role, CompanionOnlineReason.PrivateWake,
            "主动上线测试", perceiveNow = false, now = sessionStart,
        )
        val previousUntil = CompanionOnlineStore.states.value.getValue(role).onlineUntil
        val incoming = MigratedDomainStores.chat.sendUserMessage(conversation.id, "你现在在做什么？")
        val deadline = OnlineChatBatchStore.pendingDueAt(context, role)
        assertNotNull(deadline)
        assertEquals(incoming.createdAt.toEpochMilli() + OnlineChatBatchStore.QUIET_MILLIS, deadline)
        assertTrue(deadline!! < previousUntil.toEpochMilli())
        assertTrue(CompanionOnlineStore.unreadChatSnapshot(role).text.contains("你现在在做什么"))
        // Online lease expiry is not a prerequisite for receiving the new turn.
        assertTrue(CompanionOnlineStore.isOnline(role))
        assertTrue(CompanionOnlineStore.states.value.getValue(role).onlineUntil
            .isAfter(incoming.createdAt))
        OnlineChatBatchStore.cancel(context, role)
    }

    @Test fun aDeliveredCharacterMessageDoesNotAutomaticallyBuyFiveMoreMinutes() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val character = MigratedDomainStores.characters.create(
            "正常回复不能自动续醒", "可以根据真实意愿决定何时休息",
        )
        val start = java.time.Instant.now()
        val role = character.characterId
        val conversation = MigratedDomainStores.chat.ensureConversation(
            role, character.displayName,
        )
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.PrivateWake,
            trigger = "打开私聊", perceiveNow = false, now = start)
        val before = CompanionOnlineStore.states.value.getValue(role).onlineUntil
        MigratedDomainStores.chat.appendCharacterMessage(conversation.id,
            "抱歉，我还想认真说清楚刚才的事。", role)
        assertEquals(before, CompanionOnlineStore.states.value.getValue(role).onlineUntil)
    }

    @Test fun roleMayChooseAnotherFiveMinutesButOnlyAtItsOwnExpiry() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val character = MigratedDomainStores.characters.create(
            "五分钟决定角色", "有自己的想法，能主动决定继续交流或休息",
        )
        val role = character.characterId
        val start = java.time.Instant.now()
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.PrivateWake,
            trigger = "用户唤醒", perceiveNow = false, now = start)
        val boundary = start.plusSeconds(300).toEpochMilli()

        // A scheduled worker cannot ask the model early and cannot steal a
        // second decision after foreground already claimed this deadline.
        assertFalse(CompanionOnlineStore.claimOnlineExpiry(
            role, boundary, start.plusSeconds(299)))
        assertTrue(CompanionOnlineStore.claimOnlineExpiry(
            role, boundary, start.plusSeconds(300).plusMillis(50)))
        assertFalse(CompanionOnlineStore.claimOnlineExpiry(
            role, boundary, start.plusSeconds(300).plusMillis(100)))
        // The UI may display "processing the actual expiry decision" while
        // the single claimed worker is running. This is NOT another lease.
        assertEquals(boundary, CompanionOnlineStore.expiryReviews.value[role])
        assertTrue("An in-flight expiry appraisal keeps the role awake",
            CompanionOnlineStore.states.value.getValue(role)
                .isOnline(start.plusSeconds(300).plusMillis(100)))

        // A reasoned, explicit role choice renews ONLY one five-minute window.
        val chosenAt = start.plusSeconds(301)
        assertFalse(CompanionOnlineStore.extendByOwnChoice(
            role, boundary, "", chosenAt))
        assertTrue(CompanionOnlineStore.extendByOwnChoice(
            role, boundary, "还想认真解决自己刚才的误解", chosenAt))
        val next = CompanionOnlineStore.states.value.getValue(role)
        assertEquals(CompanionOnlineReason.SelfChosenExtension, next.reason)
        assertEquals(chosenAt.plusSeconds(300), next.onlineUntil)
        CompanionOnlineStore.finishOnlineExpiryReview(role, boundary)
        assertFalse(role in CompanionOnlineStore.expiryReviews.value)

        // A stale expiry worker cannot erase or renew the new interval.
        assertFalse(CompanionOnlineStore.claimOnlineExpiry(
            role, boundary, chosenAt.plusMillis(100)))
        assertFalse(CompanionOnlineStore.extendByOwnChoice(
            role, boundary, "旧的一次判断", chosenAt.plusMillis(100)))
    }

    @Test fun realWorkAtFiveMinuteBoundaryCannotBecomeSleep() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create(
            "边执行边到期角色", "任务运行时不会睡着").characterId
        val now = java.time.Instant.now()
        val startedAt = now.minusSeconds(310)
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.PrivateWake,
            "真实工具开始前已醒着", perceiveNow = false, now = startedAt)
        val originalUntil = startedAt.plusSeconds(300).toEpochMilli()
        val lease = ChatGenerationActivity.begin(
            role, setOf("real-tool-execution"), awaitingModel = false)
        try {
            assertTrue(CompanionOnlineStore.isOnline(role))
            // The worker is doing the original task, so a clock boundary must
            // NOT start a competing expiry model or settle physical sleep.
            assertFalse(CompanionOnlineStore.claimOnlineExpiry(
                role, originalUntil, now))
            assertEquals(originalUntil,
                CompanionOnlineStore.states.value.getValue(role).onlineUntil.toEpochMilli())
        } finally { ChatGenerationActivity.end(lease) }

        val delayedUntil = CompanionOnlineStore.states.value.getValue(role).onlineUntil
        assertTrue("A very brief grace permits the SAME expiry decision after work",
            delayedUntil.isAfter(now))
        assertTrue("This must never invent another five-minute life session",
            delayedUntil.isBefore(now.plusSeconds(10)))
    }

    @Test fun lateDeliveryAndSlowModelCanStillRenewTheSameUnclaimedWindow() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("后台晚投递角色").characterId
        val start = java.time.Instant.now()
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.PrivateWake,
            "用户唤醒", perceiveNow = false, now = start)
        val expiry = start.plusSeconds(300).toEpochMilli()
        assertTrue(CompanionOnlineStore.claimOnlineExpiry(role, expiry, start.plusSeconds(540)))
        assertFalse(CompanionOnlineStore.claimOnlineExpiry(role, expiry, start.plusSeconds(541)))
        val finishedAt = start.plusSeconds(660)
        assertTrue(CompanionOnlineStore.extendByOwnChoice(role, expiry, "我还想想怎么跟她谈", finishedAt))
        CompanionOnlineStore.finishOnlineExpiryReview(role, expiry)
        assertEquals(finishedAt.plusSeconds(300), CompanionOnlineStore.states.value.getValue(role).onlineUntil)
    }

    @Test fun explicitSleepWaitsUntilTheLastRealActionLeaseEnds() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create(
            "真实任务后再休眠", "答应做事就先完成").characterId
        val now = java.time.Instant.now()
        CompanionOnlineStore.wakeCharacter(
            role, CompanionOnlineReason.PrivateWake,
            "主动开始任务", perceiveNow = false, now = now)
        val lease = ChatGenerationActivity.begin(role, setOf("work-chat"),
            awaitingModel = false)
        try {
            assertTrue(CompanionOnlineStore.goOfflineByChoice(role))
            assertEquals(CompanionOnlineReason.SelfChosenSleep,
                CompanionOnlineStore.states.value.getValue(role).reason)
            assertTrue("The character is still awake until this real tool ends",
                CompanionOnlineStore.isOnline(role))
        } finally { ChatGenerationActivity.end(lease) }
        assertFalse("Sleep begins only AFTER real execution is finished",
            CompanionOnlineStore.isOnline(role))
    }

    @Test fun anExpiryDecisionMustNotOverwriteANewerUserWake() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("续醒竞争角色", "保持自己的活动").characterId
        val start = java.time.Instant.now()
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.PrivateWake, "用户唤醒",
            perceiveNow = false, now = start)
        val oldUntil = start.plusSeconds(300).toEpochMilli()
        assertTrue(CompanionOnlineStore.claimOnlineExpiry(
            role, oldUntil, start.plusSeconds(301)))

        // While the LLM is responding, a new wake supersedes its old expiry.
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.PrivateWake, "用户新一次唤醒",
            perceiveNow = false, now = start.plusSeconds(303))
        assertFalse(CompanionOnlineStore.extendByOwnChoice(
            role, oldUntil, "旧决定不应该生效", start.plusSeconds(304)))
        assertEquals(start.plusSeconds(603),
            CompanionOnlineStore.states.value.getValue(role).onlineUntil)
        CompanionOnlineStore.finishOnlineExpiryReview(role, oldUntil)
        assertFalse(role in CompanionOnlineStore.expiryReviews.value)
    }

    @Test fun manyBubblesAndWakeSignalsCannotEnqueueTheSamePaidReplyFourTimes() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "one-paid-worker-per-real-batch"
        OnlineChatBatchStore.cancel(context, role)
        val first = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 1_000L)
        assertTrue(OnlineChatBatchStore.markEnqueued(context, role, first.revision))
        assertFalse(OnlineChatBatchStore.markEnqueued(context, role, first.revision))
        val second = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 2_000L)
        val third = OnlineChatBatchStore.next(context, role, true, now = 2_100L)
        assertEquals(first.revision, second.revision)
        assertEquals(first.revision, third.revision)
        assertFalse(OnlineChatBatchStore.markEnqueued(context, role, third.revision))
        assertFalse(OnlineChatBatchStore.claim(context, role, first.revision, now = 8_000L))
        assertTrue(OnlineChatBatchStore.claim(context, role, first.revision, now = 10_000L))
        // Another user bubble while generation is running gets a new revision.
        val next = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 11_000L)
        assertTrue(next.revision > first.revision)
        assertTrue(OnlineChatBatchStore.markEnqueued(context, role, next.revision))
        assertFalse(OnlineChatBatchStore.markEnqueued(context, role, next.revision))
        OnlineChatBatchStore.finish(context, role, first.revision)
        assertFalse(OnlineChatBatchStore.claim(context, role, next.revision, now = 18_999L))
        assertTrue(OnlineChatBatchStore.claim(context, role, next.revision, now = 19_000L))
        OnlineChatBatchStore.finish(context, role, next.revision)
        OnlineChatBatchStore.cancel(context, role)
    }

    @Test fun eightSecondsFollowLastBubbleAndEachNewTurnWaitsAgain() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "eight-second-last-bubble"
        OnlineChatBatchStore.cancel(context, role)
        val first = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 1_000L)
        val second = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 2_000L)
        val wake = OnlineChatBatchStore.next(context, role, true, now = 2_200L)
        val third = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 3_800L)
        assertEquals(9_000L, first.dueAtMillis)
        assertEquals(10_000L, second.dueAtMillis)
        assertEquals(second.dueAtMillis, wake.dueAtMillis)
        assertEquals(11_800L, third.dueAtMillis)
        assertEquals(first.revision, third.revision)
        assertFalse(OnlineChatBatchStore.claim(context, role, first.revision, now = 11_799L))
        assertTrue(OnlineChatBatchStore.claim(context, role, first.revision, now = 11_800L))
        // While that response is active, new user bubbles form their own turn.
        val fourth = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 12_100L)
        val fifth = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 13_300L)
        assertEquals(20_100L, fourth.dueAtMillis)
        assertEquals(21_300L, fifth.dueAtMillis)
        assertEquals(fourth.revision, fifth.revision)
        OnlineChatBatchStore.finish(context, role, first.revision)
        assertFalse(OnlineChatBatchStore.isCurrent(context, role, first.revision))
        assertFalse(OnlineChatBatchStore.claim(context, role, fifth.revision, now = 21_299L))
        assertTrue(OnlineChatBatchStore.claim(context, role, fifth.revision, now = 21_300L))
        OnlineChatBatchStore.finish(context, role, fifth.revision)
        // Already online, but a fresh conversation topic still gets its own quiet period.
        val nextTurn = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 22_000L)
        assertEquals(30_000L, nextTurn.dueAtMillis)
        assertFalse(OnlineChatBatchStore.claim(context, role, nextTurn.revision, now = 29_999L))
        OnlineChatBatchStore.cancel(context, role)
    }

    @Test fun independentReflectionCanObserveQuietWindowWithoutClaimingTheMessageBatch() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "parallel-reflection"
        OnlineChatBatchStore.cancel(context, role)
        val batch = OnlineChatBatchStore.next(context, role, collectMessages = true, now = 10_000L)
        assertEquals(18_000L, OnlineChatBatchStore.pendingDueAt(context, role))
        assertFalse(OnlineChatBatchStore.claim(context, role, batch.revision, now = 17_999L))
        assertTrue(OnlineChatBatchStore.claim(context, role, batch.revision, now = 18_000L))
        OnlineChatBatchStore.finish(context, role, batch.revision)
        assertNull(OnlineChatBatchStore.pendingDueAt(context, role))
        OnlineChatBatchStore.cancel(context, role)
    }

    @Test fun wakingBetweenTwoBubblesDoesNotShortenLatestBubbleDeadline() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "batch-wake-last"
        OnlineChatBatchStore.cancel(context, role)
        val first = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 1_000L)
        val wake = OnlineChatBatchStore.next(context, role, true, now = 1_300L)
        val secondBubble = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 1_500L)
        val unrelated = OnlineChatBatchStore.next(context, role, false, now = 1_900L)
        // The wake itself must not consume or shorten the last-bubble window.
        assertEquals(1_000L + OnlineChatBatchStore.QUIET_MILLIS, first.dueAtMillis)
        assertEquals(first.dueAtMillis, wake.dueAtMillis)
        assertEquals(1_500L + OnlineChatBatchStore.QUIET_MILLIS, secondBubble.dueAtMillis)
        assertEquals(secondBubble.dueAtMillis, unrelated.dueAtMillis)
        assertFalse(OnlineChatBatchStore.claim(context, role, wake.revision,
            now = secondBubble.dueAtMillis - 1L))
        assertTrue(OnlineChatBatchStore.claim(context, role, wake.revision,
            now = secondBubble.dueAtMillis))
        OnlineChatBatchStore.cancel(context, role)
    }

    @Test fun offlineFirstBubbleStartsDeadlineBeforeWakeButtonIsPressed() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create("八秒等待", "耐心读完用户的话")
        val conversation = MigratedDomainStores.chat.ensureConversation(role.characterId, role.displayName)
        OnlineChatBatchStore.cancel(context, role.characterId)
        val firstMessage = MigratedDomainStores.chat.sendUserMessage(conversation.id, "第一句话，等等我")
        val firstDeadline = firstMessage.createdAt.toEpochMilli() + OnlineChatBatchStore.QUIET_MILLIS
        val wake = OnlineChatBatchStore.next(context, role.characterId, true,
            now = firstMessage.createdAt.toEpochMilli() + 500L)
        assertEquals(firstDeadline, wake.dueAtMillis)
        val more = MigratedDomainStores.chat.sendUserMessage(conversation.id, "第二句话")
        val scheduled = OnlineChatBatchStore.next(context, role.characterId, true, now = more.createdAt.toEpochMilli())
        assertEquals(more.createdAt.toEpochMilli() + OnlineChatBatchStore.QUIET_MILLIS,
            scheduled.dueAtMillis)
        assertTrue(scheduled.dueAtMillis >= firstDeadline)
        assertFalse(OnlineChatBatchStore.claim(context, role.characterId, scheduled.revision,
            now = scheduled.dueAtMillis - 1L))
        OnlineChatBatchStore.cancel(context, role.characterId)
    }

    @Test fun autonomousImmediateBatchCannotMakeFirstChatMessageReadImmediately() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "batch-no-shortcut"
        OnlineChatBatchStore.cancel(context, role)
        val background = OnlineChatBatchStore.next(context, role, collectMessages = false, now = 1_000L)
        assertEquals(1_000L, background.dueAtMillis)
        val firstBubble = OnlineChatBatchStore.next(context, role, collectMessages = true, now = 1_100L)
        val wake = OnlineChatBatchStore.next(context, role, collectMessages = true, now = 1_500L)
        assertEquals(1_100L + OnlineChatBatchStore.QUIET_MILLIS, firstBubble.dueAtMillis)
        assertEquals(firstBubble.dueAtMillis, wake.dueAtMillis)
        assertFalse(OnlineChatBatchStore.claim(context, role, background.revision, now = 1_100L))
        assertFalse(OnlineChatBatchStore.claim(context, role, wake.revision,
            now = firstBubble.dueAtMillis - 1L))
        assertTrue(OnlineChatBatchStore.claim(context, role, wake.revision,
            now = firstBubble.dueAtMillis))
        OnlineChatBatchStore.finish(context, role, wake.revision)
        assertNull(OnlineChatBatchStore.dueAt(context, role, wake.revision))
        OnlineChatBatchStore.cancel(context, role)
    }

    @Test fun noUnreadDoesNotCallModelAndStillConsumesItsWakeWindow() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "empty-batch"
        val batch = OnlineChatBatchStore.next(context, role, true, now = 0L)
        assertEquals(0, ProactivePerceptionRuntime.runDueCycle(context, "在线输入", role, force = true,
            onlineRevision = batch.revision, requiresUnread = true))
        assertFalse(OnlineChatBatchStore.claim(context, role, batch.revision))
    }

    @Test fun interruptedReadingRetainsDeadlineAndCompletingOldReplyKeepsNewMessagesPending() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "resume-reading"
        val first = OnlineChatBatchStore.next(context, role, true, now = 100L)
        assertTrue(OnlineChatBatchStore.claim(context, role, first.revision))
        OnlineChatBatchStore.finish(context, role, first.revision, completed = false)
        assertEquals(100L + OnlineChatBatchStore.QUIET_MILLIS,
            OnlineChatBatchStore.dueAt(context, role, first.revision))
        assertTrue(OnlineChatBatchStore.claim(context, role, first.revision))
        // A genuinely NEW user bubble, not a passive wake, supersedes the claimed read.
        val next = OnlineChatBatchStore.onUserBubble(context, role, atMillis = 4_000L)
        OnlineChatBatchStore.finish(context, role, first.revision)
        assertEquals(4_000L + OnlineChatBatchStore.QUIET_MILLIS,
            OnlineChatBatchStore.dueAt(context, role, next.revision))
        assertFalse(OnlineChatBatchStore.claim(context, role, next.revision,
            now = 4_000L + OnlineChatBatchStore.QUIET_MILLIS - 1L))
        assertTrue(OnlineChatBatchStore.claim(context, role, next.revision,
            now = 4_000L + OnlineChatBatchStore.QUIET_MILLIS))
        OnlineChatBatchStore.finish(context, role, next.revision)
        assertNull(OnlineChatBatchStore.dueAt(context, role, next.revision))
    }

    @Test fun interleavedUserBubbleRemainsUnreadAfterEarlierReplyWasDelivered() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        // Robolectric disables AndroidX Startup; online message sends schedule a real worker.
        if (runCatching { androidx.work.WorkManager.getInstance(context) }.isFailure) {
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        }
        val character = MigratedDomainStores.characters.create("多气泡不漏读", "自然语速")
        val conversation = MigratedDomainStores.chat.ensureConversation(character.characterId, character.displayName)
        CompanionOnlineStore.wakeCharacter(character.characterId, CompanionOnlineReason.PrivateWake,
            "查看多气泡", perceiveNow = false)
        MigratedDomainStores.chat.sendUserMessage(conversation.id, "第一个气泡")
        MigratedDomainStores.chat.sendUserMessage(conversation.id, "第二个气泡")
        val readBeforeModel = CompanionOnlineStore.unreadChatSnapshot(character.characterId)
        assertTrue(readBeforeModel.text.contains("第一个气泡"))
        assertTrue(readBeforeModel.text.contains("第二个气泡"))
        MigratedDomainStores.chat.appendCharacterMessage(conversation.id, "角色第一条回复", character.characterId)
        // Exactly while the existing answer is being delivered, the user sends another bubble.
        Thread.sleep(10)
        val interleaved = MigratedDomainStores.chat.sendUserMessage(conversation.id, "第三个插队气泡")
        MigratedDomainStores.chat.appendCharacterMessage(conversation.id, "角色第二条回复", character.characterId)
        CompanionOnlineStore.markSeen(character.characterId, readBeforeModel)
        val next = CompanionOnlineStore.unreadChatSnapshot(character.characterId)
        assertTrue(next.text.contains("第三个插队气泡"))
        assertTrue(next.newestIds.contains(interleaved.id))
        assertFalse(next.text.contains("第一个气泡"))
    }

    @Test fun deliveredReplyAcknowledgesOnlyTheOriginalUserBubbles() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create(
            "已回复消息去重回归", "已聊完的照片不能在下一次主动上线时再次当新消息",
        )
        val chat = MigratedDomainStores.chat.ensureConversation(role.characterId, role.displayName)
        CompanionOnlineStore.resetCharacter(role.characterId)
        val photo = MigratedDomainStores.chat.sendUserMessage(chat.id, "这是我房间的照片")
        val frozen = CompanionOnlineStore.unreadChatSnapshot(role.characterId)
        assertTrue(photo.id in frozen.messageIds)
        val later = MigratedDomainStores.chat.sendUserMessage(chat.id, "还有一个新的问题")
        MigratedDomainStores.chat.appendCharacterMessage(chat.id, "我看见你的房间了", role.characterId)
        assertTrue(CompanionOnlineStore.acknowledgeDeliveredReply(
            role.characterId, chat.id, frozen.messageIds))
        val pending = CompanionOnlineStore.unreadChatSnapshot(role.characterId)
        assertFalse(pending.text.contains("这是我房间的照片"))
        assertTrue(pending.text.contains("还有一个新的问题"))
        assertTrue(later.id in pending.messageIds)
        assertFalse(CompanionOnlineStore.hasOriginalUnreadEvidence(frozen, pending))
        OnlineChatBatchStore.cancel(context, role.characterId)
    }

    @Test fun phoneAnswerOwnsOnlyTheFrozenPrivateTextAndNeverReplaysItAfterHangup() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val role = MigratedDomainStores.characters.create(
            "电话文字交接回归", "同一人物可以同时在电话中读私聊文字")
        val other = MigratedDomainStores.characters.create("另一个人", "独立角色")
        val chat = MigratedDomainStores.chat.ensureConversation(role.characterId, role.displayName)
        val group = MigratedDomainStores.chat.createGroupConversation(
            "另一场景未读消息", listOf(role.characterId, other.characterId))
        CompanionOnlineStore.resetCharacter(role.characterId)
        val first = MigratedDomainStores.chat.sendUserMessage(chat.id, "二十分钟后叫醒我")
        val groupMessage = MigratedDomainStores.chat.sendUserMessage(group.id, "群里另一个请求")
        val frozenCallText = CompanionOnlineStore.pendingPrivateCallTextIds(
            role.characterId, chat.id, first.createdAt.plusSeconds(1))
        assertEquals(setOf(first.id), frozenCallText)
        assertTrue(CompanionOnlineStore.pendingPrivateCallTextIds(
            role.characterId, group.id, first.createdAt.plusSeconds(1)).isEmpty())
        // Only actually played phone speech may commit this snapshot. If the
        // phone call drops before speaking, the old request stays pending.
        assertTrue(CompanionOnlineStore.unreadChatSnapshot(role.characterId)
            .messageIds.contains(first.id))
        val newer = MigratedDomainStores.chat.sendUserMessage(chat.id, "我现在已经醒了")
        assertTrue(CompanionOnlineStore.acknowledgeDeliveredReply(
            role.characterId, chat.id, frozenCallText))
        val stillPending = CompanionOnlineStore.unreadChatSnapshot(role.characterId)
        assertFalse(stillPending.messageIds.contains(first.id))
        assertTrue(stillPending.messageIds.contains(newer.id))
        assertTrue(stillPending.messageIds.contains(groupMessage.id))
        assertEquals(setOf(newer.id), CompanionOnlineStore.pendingPrivateCallTextIds(
            role.characterId, chat.id, newer.createdAt.plusSeconds(1)))
        OnlineChatBatchStore.cancel(context, role.characterId)
        OnlineChatBatchStore.cancel(context, other.characterId)
    }

    @Test fun deliveredGroupReplyDoesNotAcknowledgeAnotherCharactersMessage() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val first = MigratedDomainStores.characters.create("只确认自己已答", "群聊甲").characterId
        val second = MigratedDomainStores.characters.create("不吞别人未读", "群聊乙").characterId
        val group = MigratedDomainStores.chat.createGroupConversation("各自确认群聊消息", listOf(first, second))
        CompanionOnlineStore.resetCharacter(first)
        CompanionOnlineStore.resetCharacter(second)
        val sent = MigratedDomainStores.chat.sendUserMessage(group.id, "两位看一下")
        assertTrue(CompanionOnlineStore.acknowledgeDeliveredReply(first, group.id, setOf(sent.id)))
        assertFalse(CompanionOnlineStore.unreadChatSnapshot(first).messageIds.contains(sent.id))
        assertTrue(CompanionOnlineStore.unreadChatSnapshot(second).messageIds.contains(sent.id))
        OnlineChatBatchStore.cancel(context, first)
        OnlineChatBatchStore.cancel(context, second)
    }

    @Test fun timestampCollisionDoesNotLoseMessageIdsNotInEarlierSnapshot() {
        val instant = java.time.Instant.parse("2026-10-09T12:00:00Z")
        assertFalse(CompanionOnlineStore.isUnreadAtCursor(
            "old", instant, instant, instant, setOf("old")))
        assertTrue(CompanionOnlineStore.isUnreadAtCursor(
            "third", instant, instant, instant, setOf("old", "second")))
        assertTrue(CompanionOnlineStore.isUnreadAtCursor(
            "later", instant.plusMillis(1), instant, instant, setOf("old")))
        assertFalse(CompanionOnlineStore.isUnreadAtCursor(
            "before", instant.minusMillis(1), instant, instant, emptySet()))
    }

    @Test fun speechFingerprintsStayRoleSpecificAndCrossWorldScenesExcludeOriginalConversation() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CharacterLifeStore.initialize(context)
        val roleA = MigratedDomainStores.characters.create("说话有个性甲", "正常人设")
        val roleB = MigratedDomainStores.characters.create("说话有个性乙", "另一种人设")
        CharacterLifeStore.setProfile(roleA.characterId, "speechHabits", "紧张时用……拖长停顿")
        CharacterLifeStore.setProfile(roleB.characterId, "speechHabits", "爱说倒装句")
        val chatA = MigratedDomainStores.chat.ensureConversation(roleA.characterId, roleA.displayName)
        MigratedDomainStores.chat.appendCharacterMessage(chatA.id, "我、我先说一个事情……", roleA.characterId)
        val fullA = CharacterSpeechIdentity.promptSection(roleA.characterId)
        assertTrue(fullA.contains("紧张时用……拖长停顿"))
        assertFalse(fullA.contains("我、我先说一个事情")) // 旧模型原话不再用作语言样本
        assertFalse(fullA.contains("爱说倒装句"))
        val fullB = CharacterSpeechIdentity.promptSection(roleB.characterId)
        assertFalse(fullB.contains("我、我先说一个事情"))
        assertTrue(fullB.contains("爱说倒装句"))
        val isolatedA = CharacterSpeechIdentity.promptSection(roleA.characterId, includeObserved = false)
        assertTrue(isolatedA.contains("紧张时用……拖长停顿"))
        assertFalse(isolatedA.contains("我、我先说一个事情"))
        val groupStyle = CharacterSpeechIdentity.promptSection(roleA.characterId,
            includeObserved = true)
        assertTrue(groupStyle.contains("紧张时用……拖长停顿"))
        assertFalse(groupStyle.contains("我、我先说一个事情"))
    }

    @Test fun connectedCallRemainsAwakeBeyondTheWakeButtonDeadline() {
        val role = "online-call-hold"
        val now = java.time.Instant.now()
        val state = CompanionOnlineState(role, now.plusSeconds(300), CompanionOnlineReason.PrivateWake)
        assertTrue(state.isOnline(now.plusSeconds(299)))
        assertFalse(state.isOnline(now.plusSeconds(300)))
        CompanionPresenceStore.beginCall(role)
        try {
            assertTrue(state.isOnline(now.plusSeconds(3600)))
        } finally {
            CompanionPresenceStore.finishCall(role)
        }
        assertFalse(state.isOnline(now.plusSeconds(3600)))
    }

    @Test fun actualActivityRefreshesFiveMinutesWithoutStackingTime() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CompanionOnlineStore.initialize(context)
        val start = java.time.Instant.now()
        val role = "activity-refresh"
        CompanionOnlineStore.recordActivity(role, start)
        assertEquals(start.plusSeconds(300), CompanionOnlineStore.states.value.getValue(role).onlineUntil)
        CompanionOnlineStore.recordActivity(role, start.plusSeconds(290))
        assertEquals(start.plusSeconds(590), CompanionOnlineStore.states.value.getValue(role).onlineUntil)
        CompanionOnlineStore.recordActivity(role, start.plusSeconds(600))
        assertEquals(start.plusSeconds(900), CompanionOnlineStore.states.value.getValue(role).onlineUntil)
    }

    @Test fun realBackgroundAndDeliveryLeasesStayVisibleUntilBothFinishAndFailuresClearThem() = runBlocking {
        val old = ChatGenerationActivity.begin("typing-role", setOf("typing-conversation", "typing-group"))
        val delivery = ChatGenerationActivity.begin("typing-role", setOf("typing-conversation"))
        assertTrue(ChatGenerationActivity.isRunning("typing-conversation"))
        assertTrue(ChatGenerationActivity.isRunning("typing-group"))
        ChatGenerationActivity.end(old)
        assertTrue(ChatGenerationActivity.isRunning("typing-conversation"))
        assertFalse(ChatGenerationActivity.isRunning("typing-group"))
        ChatGenerationActivity.clearCharacter("typing-role")
        val newer = ChatGenerationActivity.begin("typing-role", setOf("typing-conversation"))
        ChatGenerationActivity.end(delivery)
        assertTrue(ChatGenerationActivity.isRunning("typing-conversation"))
        ChatGenerationActivity.end(newer)
        try {
            ChatGenerationActivity.during("typing-role", setOf("typing-conversation")) {
                assertTrue(ChatGenerationActivity.isRunning("typing-conversation"))
                error("API failure")
            }
        } catch (_: IllegalStateException) {}
        assertFalse(ChatGenerationActivity.isRunning("typing-conversation"))
    }

    @Test fun actualCallSpeechIsRememberedButNeverBecomesAnotherUnreadTextRequest() {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        val role = MigratedDomainStores.characters.create("通话角色", "自然口语")
        val conversation = MigratedDomainStores.chat.ensureConversation(role.characterId, role.displayName)
        CompanionOnlineStore.initialize(context)
        MigratedDomainStores.chat.appendVoiceMessage(conversation.id, "voice-test-user", "电话里刚说的话", false)
        // Phone and video share the live call session; speech must never enter
        // the eight-second text batch or spawn a second proactive chat reply.
        assertNull(OnlineChatBatchStore.pendingDueAt(context, role.characterId))
        assertFalse(CompanionOnlineStore.unreadChatSnapshot(role.characterId).text.contains("电话里刚说的话"))
        assertTrue(CompanionOnlineStore.isOnline(role.characterId))
        assertTrue(MigratedDomainStores.chat.messages(conversation.id).value.any { it.id == "voice-test-user" })
        assertTrue(SharedExperienceTimeline.all(role.characterId).any { it.channel.contains("电话") })
        // Config.NONE deliberately disables AndroidX Startup; initialize the real scheduler fixture.
        if (runCatching { androidx.work.WorkManager.getInstance(context) }.isFailure) {
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        }
        MigratedDomainStores.chat.sendUserMessage(conversation.id, "另外发来的聊天消息")
        val unread = CompanionOnlineStore.unreadChatSnapshot(role.characterId)
        assertTrue(unread.text.contains("另外发来的聊天消息"))
        assertTrue(conversation.id in unread.conversationIds)
    }

    @Test fun quickConcernCanUseRealDeviceEvidenceWithoutPrivateChat() {
        val context = RuntimeEnvironment.getApplication()
        initializeStores(context)
        runCatching { androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build()) }
        CharacterInnerLifeStore.initialize(context)
        val role = MigratedDomainStores.characters.create("独立安全挂心").characterId
        val now = java.time.Instant.now()
        val event = "observed-app-$role"
        SharedExperienceTimeline.record(event, role, "应用锁拦截", "手机",
            """{"app":"第五人格","confirmed":true}""", now,
            triggerExtraction = false, source = "app-lock-interception",
            evidenceKind = EventEvidenceKind.ToolResult)
        val appraisal = JSONObject().put("pendingConcerns", org.json.JSONArray().put(
            JSONObject().put("topicKey", "device-check").put("reviewSoon", true)
                .put("focus", "想稍后看她有没有继续打开").put("whyItMatters", "刚才实际有一次应用拦截"),
        ))
        CharacterTurnStateCommit.commit(
            context = context, characterId = role,
            perception = CharacterPerceptionInput(emptyList(), null), direct = emptyList(),
            claimDirect = true, evidenceId = event, appraisal = appraisal, innerLife = null,
            innerThoughtBasis = null, selectedAction = "silent", innerThought = "", reason = "", now = now,
        )
        val plan = RoleDayScheduleStore.plans(context, role).single()
        assertTrue(plan.quickConcernCheck)
        assertEquals(plan.createdAt.plusSeconds(60), plan.dueAt)
        assertTrue(RoleDayScheduleStore.hasImminentQuickConcernCheck(context, role, plan.dueAt, 10_000L))
        assertEquals(now.toEpochMilli(), SharedExperienceTimeline.latestQuickConcernAnchor(role, now)?.toEpochMilli())
        SharedExperienceTimeline.record("timer-$role", role, "临时强制监督", "手机", "周期回看",
            now.plusSeconds(30), triggerExtraction = false, source = "strict-mode",
            evidenceKind = EventEvidenceKind.Observation)
        assertEquals(now.toEpochMilli(), SharedExperienceTimeline.latestQuickConcernAnchor(role, now.plusSeconds(30))?.toEpochMilli())
    }

    @Test fun quickConcernReviewCanRepeatWithoutAnIncomingReplyAndStopsWhenPaused() {
        val context = RuntimeEnvironment.getApplication()
        initializeStores(context)
        runCatching { androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build()) }
        CharacterInnerLifeStore.initialize(context)
        val role = MigratedDomainStores.characters.create("主动关心的短时回看").characterId
        val now = java.time.Instant.now()
        val messageId = "tired-message-$role"
        SharedExperienceTimeline.record(messageId, role, "私聊", "用户", "今天真的好累，很难过",
            now, triggerExtraction = false, evidenceKind = EventEvidenceKind.UserStatement)
        val initial = JSONObject().put("pendingConcerns", org.json.JSONArray().put(
            JSONObject().put("topicKey", "check-how-they-feel").put("reviewSoon", true)
                .put("focus", "想知道她现在怎么样").put("whyItMatters", "她说很难过，我想关心她"),
        ))
        repeat(2) {
            CharacterTurnStateCommit.commit(
                context = context, characterId = role,
                perception = CharacterPerceptionInput(emptyList(), null), direct = emptyList(),
                claimDirect = true, evidenceId = messageId, appraisal = initial, innerLife = null,
                innerThoughtBasis = null, selectedAction = "message", innerThought = "", reason = "", now = now,
            )
        }
        val first = RoleDayScheduleStore.plans(context, role).single()
        assertTrue(first.quickConcernCheck)
        assertTrue(first.isConcernCheck())
        assertEquals(first.createdAt.plusSeconds(60), first.dueAt)
        assertTrue(RoleDayScheduleStore.awaitingDueDecision(context, role, first.id, first.dueAt, first.dueAt))

        val observationId = "quick-recheck-$role"
        SharedExperienceTimeline.record(observationId, role, "在线感知", "实际观察", "到点回看",
            first.dueAt, triggerExtraction = false, evidenceKind = EventEvidenceKind.Observation)
        val followUp = JSONObject().put("pendingConcerns", org.json.JSONArray().put(
            JSONObject().put("threadId", first.concernId).put("status", "revise").put("reviewSoon", true),
        ))
        RoleDayScheduleStore.arrangeQuickConcernCheck(
            context, role, followUp, observationId, first.dueAt, first.dueAt,
        )
        RoleDayScheduleStore.acknowledgeDueDecisions(context, role, first.dueAt, first.dueAt)
        val (completed, next) = RoleDayScheduleStore.plans(context, role)
        assertEquals("completed", completed.status)
        assertEquals(first.concernId, next.concernId)
        assertEquals(first.dueAt.plusSeconds(60), next.dueAt)
        assertTrue(RoleDayScheduleStore.awaitingDueDecision(context, role, next.id, next.dueAt, next.dueAt))

        val pause = JSONObject().put("pendingConcerns", org.json.JSONArray().put(
            JSONObject().put("threadId", first.concernId).put("status", "pause"),
        ))
        CharacterInnerLifeStore.recordCausalTransition(
            role, messageId, pause, null, null, "silent", "", "", first.dueAt,
            observationId = observationId,
        )
        assertFalse(RoleDayScheduleStore.awaitingDueDecision(context, role, next.id, next.dueAt, next.dueAt))
    }

    @Test
    @Config(sdk = [28])
    fun publishedWorkshopCardUsesActualPriorReceiptAndCannotBeGuessed() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        initializeStores(context)
        CharacterLifeStore.initialize(context)
        val role = MigratedDomainStores.characters.create("作品集顺序交付测试").characterId
        val chat = MigratedDomainStores.chat.ensureConversation(role, "作品集顺序交付测试")
        fun create(publish: Boolean, title: String) = JSONObject().put("tool","self_workshop")
            .put("args",JSONObject().put("op","work_create").put("title",title)
                .put("text","实际作品").put("publish",publish).put("reportToUser",false))
        fun card() = JSONObject().put("tool","send_private_message")
            .put("args",JSONObject().put("workCardFromPrevious",true))
            .put("requiresPreviousSuccess",true)
        val steps = org.json.JSONArray().put(create(true,"正式作品")).put(card())
        val request = "workshop-card-$role"
        val report = OrderedCharacterActions.execute(context,role,steps,requestId=request)
        assertEquals(report.notes.toString(),2,report.completedCount)
        val delivered = report.deliveredMessageRefs.single()
        val message = MigratedDomainStores.chat.messages(delivered.conversationId).value
            .single { it.id == delivered.messageId }
        val ref = requireNotNull(WorkshopHtmlWorks.giftRef(message.content))
        assertEquals("正式作品", WorkshopHtmlWorks.published(CharacterLifeStore.state(role),ref)?.getString("title"))
        assertEquals(chat.id,delivered.conversationId)
        OrderedCharacterActions.execute(context,role,steps,requestId=request)
        assertEquals(1,MigratedDomainStores.chat.messages(chat.id).value.count { it.content == message.content })
        // A later perception has a NEW request ID, e.g. after declined call.
        val repeated = OrderedCharacterActions.execute(context,role,
            org.json.JSONArray().put(JSONObject().put("tool","send_private_message")
                .put("args",JSONObject().put("text",message.content))),
            requestId="workshop-new-perception-$role")
        assertEquals(repeated.notes.toString(),1,repeated.completedCount)
        assertTrue(repeated.deliveredMessageRefs.isEmpty())
        assertEquals(1,MigratedDomainStores.chat.messages(chat.id).value.count { it.content == message.content })
        // Publishing alone must deliver a real card, even if the planner omits the old second step.
        val standalone = OrderedCharacterActions.execute(context, role,
            org.json.JSONArray().put(create(true, "单步赠送")),
            requestId = "workshop-standalone-$role")
        assertEquals(standalone.notes.toString(), 1, standalone.completedCount)
        val standaloneRef = standalone.deliveredMessageRefs.single()
        val standaloneMessage = MigratedDomainStores.chat.messages(standaloneRef.conversationId).value
            .single { it.id == standaloneRef.messageId }
        assertNotNull(WorkshopHtmlWorks.giftRef(standaloneMessage.content))
        val blocked = OrderedCharacterActions.execute(context,role,
            org.json.JSONArray().put(create(false,"私人草稿")).put(card()),
            requestId="workshop-draft-$role")
        assertEquals(1,blocked.completedCount)
        assertTrue(blocked.deliveredMessageRefs.isEmpty())
        val missing = OrderedCharacterActions.execute(context,role,
            org.json.JSONArray().put(card()),requestId="workshop-missing-$role")
        assertEquals(0,missing.completedCount)
        assertTrue(missing.deliveredMessageRefs.isEmpty())
    }

    @Test fun flippedEmotionalCausalityAndVividExpressionKeepFullPrivateChatProtocol() {
        val messageLine = decisionJsonEnvelopeGuide.lineSequence().map(String::trim)
            .first { it.startsWith("普通发言：") }
        val appraisalIndex = messageLine.indexOf("\"appraisal\"")
        val thoughtIndex = messageLine.indexOf("\"innerThought\"")
        val actionIndex = messageLine.indexOf("\"action\"")
        val textIndex = messageLine.indexOf("\"text\"")
        assertTrue(appraisalIndex in 0 until actionIndex)
        assertTrue(thoughtIndex in 0 until actionIndex)
        assertTrue(actionIndex in 0 until textIndex)
        assertTrue(decisionJsonEnvelopeGuide.contains("先动心，再开口"))

        val privatePrompt = privateConversationInstruction("你刚才在笑什么", "")
        assertTrue(privatePrompt.contains("appraisal 与 innerThought 简短真实"))
        val spoken = CharacterExpressionGuide.subtextPrinciples.lineSequence()
            .single { it.startsWith("【活人口语】") }
        assertTrue(spoken.contains("用自己的选词、语气与停顿承载情绪"))
        assertTrue(spoken.contains("不复制台词、reason、工具参数或回执"))

        val full = proactiveDecisionInstruction("vivid-role", directPrivateChat = true)
        assertTrue(full.contains("【私聊】"))
        assertTrue(full.contains("appraisal.pendingConcerns"))
        assertTrue(full.contains("onlineDecision"))
        assertTrue(full.contains("plan_personal_activity"))
    }

    private fun initializeStores(context: Context) {
        // Each Robolectric test owns fresh preferences; the singleton must use this app's context.
        CompanionOnlineStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }.set(CompanionOnlineStore, null)
        CompanionOnlineStore.javaClass.getDeclaredField("appContext").apply { isAccessible = true }.set(CompanionOnlineStore, null)
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        MigratedDomainStores.initialize(context)
        CharacterIdentityStore.initialize(context)
        DigitalLifeProfileStore.initialize(context)
    }
}
