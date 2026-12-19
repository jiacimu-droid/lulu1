package com.jiacimu.lulu.data

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CommitmentDecisionProtocolTest {
    @Test fun recoveryRendersEachTaskOnceWithoutMergingRepeatedTurnsOrReceipts() {
        val now = Instant.parse("2026-04-01T21:00:00Z")
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val words = "核对这笔到账，由你决定何时再查 📝"
        val past = "她：$words\n他：$words"
        val tasks = (1..12).map { n ->
            CommitmentTask(id = "row-$n", characterId = "role", goal = words, revision = n.toLong(),
                dueAt = now.plusSeconds(n * 3600L), deliveryAction = "send_private_message",
                status = CommitmentTaskStatus.WaitingForFeedback, lastActionResult = "已提交，仍待确认")
        }
        val facts = commitmentExtractionFacts(words, words, tasks, past, now, zone)
        assertTrue(facts.contains("此前真实对话：\n$past"))
        assertTrue(facts.contains("用户本轮：$words\n角色本轮完整回复：$words"))
        assertTrue(facts.contains("当前时间=$now"))
        assertTrue(facts.contains("当前当地时间=${now.atZone(zone)}"))
        assertTrue(facts.contains("时区=${zone.id}"))
        assertEquals(tasks.size, facts.lines().count { it.contains("lastReceipt=已提交，仍待确认") })
        for (task in tasks) {
            val row = facts.lines().single { it.contains("id=${task.id};") }
            assertTrue(row.contains("goal=$words;"))
            assertTrue(row.contains("dueAt=${task.dueAt};"))
            assertTrue(row.contains("action=${task.deliveryAction};"))
            assertTrue(row.contains("repeat=${task.repeat};"))
            assertTrue(row.contains("status=${task.status}; revision=${task.revision};"))
        }
        val empty = commitmentExtractionFacts(words, "", emptyList(), "", now, zone)
        assertTrue(empty.contains("暂无现有约定"))
        assertFalse(empty.contains("此前真实对话"))
    }

    @Test fun sleepingOwnerWakeUsesExistingIncomingCallRatherThanAlarmAudio() {
        val contract = CommitmentDecisionProtocol.instruction
        val recovery = CommitmentDecisionProtocol.deliveredReplyReconciliation
        val foreground = onlineTurnCommitmentInstruction()
        assertTrue(contract.contains("睡眠叫醒任务：统一选真实主动来电 start_call"))
        assertTrue(contract.contains("alarm_only、普通通知、聊天消息"))
        assertTrue(recovery.contains("补正为经授权的真实来电 start_call"))
        assertTrue(foreground.contains("睡眠叫醒必须选择 deliveryAction=start_call"))
        assertTrue(foreground.contains("不能因手机息屏或未回复"))
        assertEquals("start_call", CommitmentCallRetryPolicy.wakeContactAction(
            1, "start_call", null, callsEnabled = true))
    }
    @Test fun modelCanChooseObservationOnlyReviewOnTheOriginalTask() {
        val task = CommitmentTask(id = "wake", characterId = "role", goal = "叫醒")
        val draft = CommitmentDecisionProtocol.drafts(JSONArray(
            """[{"action":"review","targetTaskId":"wake","dueAt":"2026-10-30T10:00:00+08:00","verificationReason":"需要新的醒来证据"}]"""), listOf(task)).single()
        assertEquals("review", draft.action)
        assertEquals("wake", draft.targetTaskId)
        assertEquals(Instant.parse("2026-10-30T02:00:00Z"), draft.dueAt)
        assertEquals("需要新的醒来证据", draft.verificationReason)
    }

    @Test fun backgroundOutcomeUsesExistingIdsAndDoesNotInventNewOwnerRequests() {
        val wake = CommitmentTask(id = "wake", characterId = "role", goal = "叫醒",
            status = CommitmentTaskStatus.Blocked)
        val study = CommitmentTask(id = "study", characterId = "role", goal = "学习监督",
            status = CommitmentTaskStatus.WaitingForFeedback)
        val changes = JSONArray("""[
            {"action":"complete","targetTaskId":"wake","completionEvidenceIds":["real-user-event"],"verificationReason":"主人已明确确认实际起床"},
            {"action":"review","targetTaskId":"study","dueAt":"2026-12-10T12:00:00Z","verificationReason":"等待真实学习结果"},
            {"action":"complete","targetTaskId":"missing"},
            {"action":"create","goal":"未经新消息的约定"},
            {"action":"cancel","targetTaskId":"wake"}
        ]""")
        val drafts = CommitmentDecisionProtocol.drafts(
            CommitmentDecisionProtocol.backgroundOutcomeChanges(changes, listOf(wake, study)),
            listOf(wake, study))
        assertEquals(listOf("complete", "review"), drafts.map { it.action })
        assertEquals(listOf("wake", "study"), drafts.map { it.targetTaskId })
        assertEquals(listOf("real-user-event"), drafts.first().completionEvidenceIds)
        assertEquals(Instant.parse("2026-12-10T12:00:00Z"), drafts.last().dueAt)
    }

    @Test fun roleOwnDeliveredPromiseCannotImplyNewOwnerAuthorization() {
        val promise = """{"action":"create","selfAuthored":true,"goal":"睡醒后补送作品",
            "promiseKind":"promise","repeat":"once","deliveryAction":"send_private_message",
            "completionCondition":"真实送达作品","dueAt":"","needsClarification":false,"verificationMode":"delivery"}"""
        val changes = JSONArray().put(org.json.JSONObject(promise))
            .put(org.json.JSONObject(promise).put("deliveryAction", "start_call"))
            .put(org.json.JSONObject(promise).put("repeat", "daily"))
            .put(org.json.JSONObject(promise).put("action", "complete"))
            .put(org.json.JSONObject(promise).put("selfAuthored", false))
            .put(org.json.JSONObject(promise).put("needsClarification", true))
            .put(org.json.JSONObject(promise).put("dueAt", "2026-12-11T10:00:00Z"))
        assertEquals(0, CommitmentDecisionProtocol.deliveredPrivatePromiseChanges(
            changes, hasDeliveredPrimaryMessage = false).length())
        val allowed = CommitmentDecisionProtocol.deliveredPrivatePromiseChanges(
            changes, hasDeliveredPrimaryMessage = true)
        assertEquals(1, allowed.length())
        val draft = CommitmentDecisionProtocol.drafts(allowed, emptyList()).single()
        assertTrue(draft.isUntimedDeliveryPromise())
        assertNull(draft.dueAt)
        assertEquals("create", draft.action)
        assertTrue(perceptionOutputGuide(hasUnreadMessages = false, requiresOnlineDecision = true)
            .contains("selfAuthored=true"))
        assertTrue(perceptionOutputGuide(hasUnreadMessages = true, requiresOnlineDecision = false)
            .contains("没有约定钟点"))
    }

    @Test fun singleDailySkipIsAnExactOccurrenceNotAWholeSeriesCancellation() {
        val old = CommitmentTask(id = "bed", characterId = "role", goal = "督睡", repeat = "daily")
        val draft = CommitmentDecisionProtocol.drafts(JSONArray(
            """[{"action":"skip_occurrence","targetTaskId":"bed","dueAt":"2026-12-03T23:30:00+08:00"}]"""),
            listOf(old)).single()
        assertEquals("skip_occurrence", draft.action)
        assertEquals("bed", draft.targetTaskId)
        assertEquals(Instant.parse("2026-12-03T15:30:00Z"), draft.dueAt)
        assertTrue(CommitmentDecisionProtocol.instruction.contains("skip_occurrence"))
        assertTrue(onlineTurnCommitmentInstruction(compact = true).contains("skip_occurrence"))
        assertTrue(onlineTurnCommitmentInstruction(compact = false).contains("skip_occurrence"))
    }

    @Test fun interpreterChosenCalendarDateSurvivesWithoutProgramReinterpretation() {
        val changes = JSONArray("""[{"action":"create","goal":"这次睡醒时叫我","dueAt":"2026-10-16T09:00:00+08:00","timezone":"Asia/Shanghai"}]""")
        assertEquals(Instant.parse("2026-10-16T01:00:00Z"), CommitmentDecisionProtocol.drafts(changes, emptyList()).single().dueAt)
    }

    @Test fun incompleteOrUnknownTargetsCannotFallThroughToAnotherPromise() {
        val old = CommitmentTask(id = "study", characterId = "role", goal = "跟进进度")
        listOf("""[{"action":"reschedule","goal":"跟进进度"}]""",
            """[{"action":"cancel","targetTaskId":"someone-else"}]""",
            """[{"action":"made_up_action","goal":"跟进进度"}]""").forEach { raw ->
            assertTrue(runCatching { CommitmentDecisionProtocol.drafts(JSONArray(raw), listOf(old)) }.isFailure)
        }
    }

    @Test fun malformedClockIsNotSilentlyConvertedToAnUnscheduledPromise() {
        assertTrue(runCatching { CommitmentDecisionProtocol.drafts(JSONArray(
            """[{"action":"create","goal":"叫醒","dueAt":"明天九点"}]"""), emptyList()) }.isFailure)
    }

    @Test fun backgroundRecoveryKeepsValidCommitmentsWhenAnotherDateIsMalformed() {
        val drafts = parseCommitmentTaskDrafts(
            """{"changes":[
              {"action":"create","goal":"今夜叫醒","dueAt":"明天九点","deliveryAction":"alarm_only"},
              {"action":"create","goal":"记住继续监督学习","promiseKind":"long_term_supervision","needsClarification":false}
            ]}""")
        assertEquals(2, drafts.size)
        assertNull(drafts[0].dueAt)
        assertTrue(drafts[0].needsClarification)
        assertFalse(drafts[1].needsClarification)
        assertEquals("记住继续监督学习", drafts[1].goal)
        // Foreground must still reject an invalid actionable calendar value.
        assertTrue(runCatching {
            CommitmentDecisionProtocol.drafts(JSONArray(
                """[{"action":"create","goal":"今夜叫醒","dueAt":"明天九点"}]"""), emptyList())
        }.isFailure)
    }

    @Test fun mixedRoutineSupervisionIsNotManufacturedIntoAFailedWakeAlarm() {
        val draft = parseCommitmentTaskDrafts(
            """[{"action":"create","goal":"督促学习、睡觉、起床、按时吃饭",
               "promiseKind":"long_term_supervision","completionCondition":"根据真实生活进展持续跟进"}]"""
        ).single()
        assertNull(draft.dueAt)
        assertFalse("An undated responsibility has no missing wake alarm route", draft.needsClarification)
        assertEquals("send_private_message", draft.deliveryAction)

        val ongoing = CommitmentTask(
            characterId = "role",
            goal = draft.goal,
            status = CommitmentTaskStatus.WaitingForFeedback,
        )
        assertNull("A general responsibility is not a failed call",
            wakeScheduleReceipt(ongoing))
        assertNull(wakeScheduleReceipt(ongoing.copy(
            status = CommitmentTaskStatus.NeedsClarification,
            lastActionResult = "缺少必要条件，需要后续自然确认",
        )))
    }

    @Test fun explicitTimedWakeStillRequiresARealDeliveryChannel() {
        val dueAt = Instant.now().plusSeconds(90 * 60L)
        val draft = parseCommitmentTaskDrafts(
            """[{"action":"create","goal":"九十分钟后叫醒我起床",
               "dueAt":"$dueAt","deliveryAction":"send_private_message"}]"""
        ).single()
        assertEquals(dueAt, draft.dueAt)
        assertTrue("An actual timed wake cannot be quietly texted", draft.needsClarification)
        val pending = CommitmentTask(
            characterId = "role", goal = draft.goal, dueAt = draft.dueAt,
            status = CommitmentTaskStatus.NeedsClarification,
            lastActionResult = "未选出有声闹钟",
        )
        assertTrue(wakeScheduleReceipt(pending)?.contains("未选出有声闹钟") == true)
        assertNull(wakeScheduleReceipt(pending.copy(
            goal = "今晚监督睡觉", status = CommitmentTaskStatus.WaitingForFeedback,
        )))
    }

    @Test fun timedWakeReceiptSeparatesAlarmRegistrationFromExecutionFailure() {
        val task = CommitmentTask(
            characterId = "role", goal = "二十分钟后叫醒我",
            dueAt = Instant.now().minusSeconds(180),
            status = CommitmentTaskStatus.Blocked,
            lastActionResult = "系统闹钟 执行中断：Timed out waiting for 150000 ms；未确认目标完成",
        )
        val registrationFailure = wakeScheduleReceipt(task)
        assertTrue(registrationFailure?.contains("登记失败") == true)
        val executionFailure = wakeScheduleReceipt(task.copy(lastAlarmReceivedAt = Instant.now()))
        assertTrue(executionFailure?.contains("到点执行异常") == true)
        assertFalse(executionFailure.orEmpty().contains("登记失败"))
        assertTrue(executionFailure?.contains("尚未确认") == true)
        assertNull(wakeScheduleReceipt(task.copy(
            status = CommitmentTaskStatus.WaitingForFeedback,
            lastAlarmReceivedAt = Instant.now(),
        )))
    }

    @Test fun ongoingResponsibilityDoesNotRequireClockGuessingAndEmptyMeansNoTask() {
        val changes = JSONArray("""[{"action":"create","goal":"留意这个进展","promiseKind":"long_term_supervision","needsClarification":false}]""")
        val draft = CommitmentDecisionProtocol.drafts(changes, emptyList()).single()
        assertNull(draft.dueAt)
        assertFalse(draft.needsClarification)
        assertEquals("long_term_supervision", draft.promiseKind)
        assertTrue(CommitmentDecisionProtocol.drafts(JSONArray(), emptyList()).isEmpty())
    }
}
