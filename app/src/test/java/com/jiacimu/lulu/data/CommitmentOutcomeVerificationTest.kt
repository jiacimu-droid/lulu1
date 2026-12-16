package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CommitmentOutcomeVerificationTest {
    private val at = Instant.parse("2026-10-26T01:00:00Z")
    private val task = CommitmentTask(characterId = "roleA", goal = "监督按时入睡",
        createdAt = at.minusSeconds(1800), completionCondition = "确实开始睡眠")

    private fun event(id: String, kind: EventEvidenceKind, source: String = "message",
        role: String = "roleA", occurredAt: Instant = at) =
        SharedTimelineEvent(id, role, "私聊", "主人", "我已经睡了", occurredAt,
            source = source, evidenceKind = kind)

    @Test fun repeatedCandidateListsShareWireReferencesWithoutMixingTasks() {
        val common = (1..5).map { index ->
            event("long-original-evidence-id-for-test-$index", EventEvidenceKind.UserStatement,
                occurredAt = at.plusSeconds(index.toLong())).copy(content = "真实结果反馈 $index")
        }
        val duties = (1..4).map { index ->
            task.copy(id = "duty-$index", goal = "事项 $index", completionCondition = "核实事项 $index",
                verificationMode = "subjective_report")
        }
        val later = duties.first().copy(id = "late-duty", createdAt = at.plusSeconds(10))
        val otherRole = duties.first().copy(id = "foreign-duty", characterId = "roleB")
        val context = CommitmentOutcomeVerification.sharedCandidateContext(duties + later + otherRole, common)
        assertTrue(context.contains("候选组=E1；候选ID="))
        duties.forEach { duty ->
            assertTrue(context.contains("taskId=${duty.id}；模式=subjective_report；引用候选组=E1"))
        }
        assertTrue(context.contains("taskId=late-duty；模式=subjective_report；候选ID=本轮未展示"))
        assertTrue(context.contains("taskId=foreign-duty；模式=subjective_report；候选ID=本轮未展示"))
        common.forEach { evidence ->
            assertEquals(2, context.split(evidence.id).size - 1) // group + original evidence row
            assertTrue(context.contains(evidence.content))
        }
    }

    @Test fun claimedSleepAndSilenceAreNotProof() {
        assertFalse(CommitmentOutcomeVerification.evaluate(task, listOf("s"), "主人说睡了没有再回复",
            listOf(event("s", EventEvidenceKind.UserStatement))).accepted)
        assertFalse(CommitmentOutcomeVerification.evaluate(task, listOf("s"), "没有更多反馈",
            emptyList()).accepted)
    }

    @Test fun dueWakeGoalCanUseCurrentUserReportButNotAnEarlierOrForeignOne() {
        val wake = task.copy(goal = "上午十点叫醒我", completionCondition = "确认用户已经起床",
            deliveryAction = "start_call", dueAt = at.minusSeconds(60))
        val report = event("awake", EventEvidenceKind.UserStatement).copy(content = "我已经起床了")
        assertTrue(CommitmentOutcomeVerification.eligibleEvidence(wake, report))
        assertTrue(CommitmentOutcomeVerification.candidateContext(wake, listOf(report)).contains("id=awake"))
        assertTrue(CommitmentOutcomeVerification.evaluate(wake, listOf("awake"),
            "用户明确说明本次睡眠已经结束并起床", listOf(report)).accepted)
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(wake,
            report.copy(occurredAt = at.minusSeconds(61))))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(wake,
            report.copy(characterId = "roleB")))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(wake,
            report.copy(evidenceKind = EventEvidenceKind.CharacterStatement)))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(task, report))
    }

    @Test fun phoneWakeAnUndatedStandingDutyIsNotAnOccurrence() {
        val standing = task.copy(goal = "长期负责叫醒", completionCondition = "持续核实起床情况",
            promiseKind = "long_term_supervision", dueAt = null, repeat = "once")
        val report = event("morning", EventEvidenceKind.UserStatement).copy(content = "今天我起床了")
        fun accepted(t: CommitmentTask) = CommitmentOutcomeVerification.evaluate(t, listOf(report.id),
            "用户已经明确核实今早的反馈", listOf(report)).accepted
        assertFalse(accepted(standing))
        assertFalse(CommitmentOutcomeVerification.candidateContext(standing, listOf(report)).contains("id=morning"))
        val dated = standing.copy(dueAt = at.minusSeconds(60))
        assertTrue(accepted(dated))
        assertTrue(accepted(dated.copy(repeat = "daily")))
        assertTrue(accepted(standing.copy(startNow = true)))
        assertTrue(accepted(standing.copy(promiseKind = "responsibility")))
        assertTrue(accepted(standing.copy(promiseKind = "")))
        assertTrue(accepted(standing.copy(goal = "协助完成整套练习", completionCondition = "本人确认练习全部完成",
            verificationMode = "subjective_report")))
    }

    @Test fun phoneWakeRingingOrDeliveryDoesNotProveAwakeButTheDeliveryItselfCanBeVerified() {
        val wake = task.copy(goal = "电话叫醒", dueAt = at.minusSeconds(15),
            deliveryAction = "start_call", completionCondition = "确认已起床")
        val ring = event("ring", EventEvidenceKind.Observation, "call")
        val receipt = event("tool", EventEvidenceKind.ToolResult, "tool-router").copy(
            content = """{"status":"succeeded","tool":"start_call","result":"{\"success\":true}"}""")
        val delivery = wake.copy(goal = "只发起一次来电", completionCondition = "拨打一次即可",
            verificationMode = "delivery")
        assertTrue(CommitmentOutcomeVerification.evaluate(delivery, listOf(receipt.id),
            "已真实发起来电而不主张用户已醒", listOf(receipt)).accepted)
        for (candidate in listOf(ring, receipt,
                event("other", EventEvidenceKind.UserStatement).copy(taskId = "different"),
                event("note", EventEvidenceKind.UserStatement, "persona-feedback"))) {
            assertFalse(CommitmentOutcomeVerification.eligibleEvidence(wake, candidate))
            assertFalse(CommitmentOutcomeVerification.eligibleEvidence(
                wake.copy(verificationMode = "subjective_report"), candidate))
            assertFalse(CommitmentOutcomeVerification.candidateContext(wake, listOf(candidate))
                .contains("id=${candidate.id};"))
        }
    }

    @Test fun passiveDeviceCueCannotProveExternalOutcome() {
        val cue = event("device", EventEvidenceKind.Observation, "commitment-follow-up")
        assertFalse(CommitmentOutcomeVerification.evaluate(task, listOf("device"),
            "手机没有交互", listOf(cue)).accepted)
    }


    @Test fun focusPermissionAndEndReceiptsAreNotResultsEvenAcrossLocalMidnight() {
        val enrolledAt = Instant.parse("2026-12-15T15:45:00Z")
        val endedAt = Instant.parse("2026-12-15T16:05:00Z")
        val study = task.copy(goal = "长期协助监督学习", completionCondition = "核实实际完成原定练习",
            createdAt = enrolledAt, promiseKind = "long_term_supervision", timezone = "Asia/Shanghai")
        val consent = event("study-watch-approved-old", EventEvidenceKind.UserStatement,
            "study-watch-consent", occurredAt = enrolledAt.plusSeconds(60))
            .copy(channel = "屏幕监督授权", speaker = "手机", content = "主人接受了这次学习监督邀请，截图尚未发生")
        val stopped = event("study-watch-ended-old", EventEvidenceKind.Observation,
            "study-watch-consent", occurredAt = endedAt)
            .copy(channel = "屏幕监督结束", speaker = "手机", content = "本轮专注计时已结束")
        val actual = event("actual-progress", EventEvidenceKind.Observation, "study-watch",
            occurredAt = endedAt.minusSeconds(15))
            .copy(channel = "屏幕观察", speaker = "手机", content = "实际观察到最终练习的完成并核对环节")
        val report = event("direct-owner-report", EventEvidenceKind.UserStatement, occurredAt = endedAt)
            .copy(content = "我刚刚确实核对完了最后的练习。")
        val window = listOf(consent, stopped, actual, report)

        for (mode in listOf("outcome", "subjective_report")) {
            val matchingTask = study.copy(verificationMode = mode)
            assertTrue(CommitmentOutcomeVerification.eligibleEvidence(matchingTask, actual))
            val advertised = CommitmentOutcomeVerification.sharedCandidateContext(listOf(matchingTask), window)
            assertTrue(advertised.contains(actual.id))
            for (receipt in listOf(consent, stopped)) {
                assertFalse(advertised.contains(receipt.id))
                assertFalse(CommitmentOutcomeVerification.eligibleEvidence(matchingTask, receipt))
                assertFalse(CommitmentOutcomeVerification.evaluate(matchingTask, listOf(receipt.id),
                    "这是时段操作，不足以证明用户练习结果已达标", window).accepted)
            }
            val mixed = CommitmentOutcomeVerification.evaluate(matchingTask, listOf(stopped.id, actual.id, consent.id),
                "这次依据真实观察确认练习已经核对完，与计时是否结束无关", window)
            assertTrue(mixed.accepted)
            assertEquals(listOf(actual.id), mixed.evidenceIds)
        }
        assertTrue(CommitmentOutcomeVerification.evaluate(study.copy(verificationMode = "subjective_report"),
            listOf(report.id), "确系当前同角色、用户本人实际报告练习结果", window).accepted)
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(study, actual.copy(characterId = "other-role")))
        assertEquals(window, CommitmentOutcomeVerification.visibleEvidence(window, emptySet()))
    }

    @Test fun executedToolSupportsActionOnlyIfActuallySuccessful() {
        val completed = event("done", EventEvidenceKind.ToolResult, "tool-router")
            .copy(content = """{"status":"completed","result":"{\"success\":true}","tool":"create_alarm"}""")
        assertTrue(CommitmentOutcomeVerification.evaluate(task.copy(verificationMode = "delivery"),
            listOf("done"), "真实工具确实成功登记了闹钟", listOf(completed)).accepted)
        assertFalse(CommitmentOutcomeVerification.evaluate(task.copy(verificationMode = "delivery"),
            listOf("claim"), "角色说已创建闹钟", listOf(event("claim",
                EventEvidenceKind.CharacterStatement))).accepted)
    }

    @Test fun linkPromiseNeedsDeliveryFromTheCurrentAttempt() {
        val promise = task.copy(goal = "找另一篇帖子并发给她", startNow = true,
            verificationMode = "link_delivery", immediateRetryAt = at.minusSeconds(30))
        val delivered = event("link", EventEvidenceKind.ToolResult, "tool-router").copy(
            content = """{"status":"delivered","tool":"background_phone","result":"{\"success\":true,\"linkSent\":true}"}""")
        val launched = delivered.copy(id = "launch",
            content = """{"status":"succeeded","tool":"background_phone","result":"{\"success\":true}"}""")
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(promise, launched))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(promise,
            delivered.copy(occurredAt = at.minusSeconds(31))))
        assertTrue(CommitmentOutcomeVerification.evaluate(promise, listOf(delivered.id),
            "本次真实分享回执证明链接卡片已送达", listOf(delivered)).accepted)
    }

    @Test fun successfulPromiseMessageCannotBeReusedAsItsOwnDelivery() {
        val promise = task.copy(goal = "用户醒后补送作品", createdAt = at, promiseKind = "promise",
            sourceEventIds = listOf("initial-chat"), verificationMode = "delivery")
        fun toolReceipt(messageId: String) = org.json.JSONObject()
            .put("status", "completed")
            .put("result", org.json.JSONObject().put("success", true)
                .put("deliveredMessageIds", org.json.JSONArray().put(messageId)).toString())
            .toString()
        val original = event("tool-original", EventEvidenceKind.ToolResult, "tool-router")
            .copy(content = toolReceipt("initial-chat"))
        val delivered = original.copy(id = "tool-actual", occurredAt = at.plusSeconds(3600),
            content = toolReceipt("new-work-gift"))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(promise, original))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(promise,
            delivered.copy(occurredAt = at.minusSeconds(1))))
        assertTrue(CommitmentOutcomeVerification.evaluate(promise, listOf(delivered.id),
            "稍后真实发出了新作品，工具给出独立送达回执", listOf(delivered)).accepted)
    }

    @Test fun successfulToolCannotProveSeparateRealWorldOutcome() {
        val receipt = event("alarm-success", EventEvidenceKind.ToolResult, "tool-router")
            .copy(content = """{"status":"succeeded","result":"{\"success\":true}","tool":"create_alarm"}""")
        val checked = CommitmentOutcomeVerification.evaluate(
            task, listOf("alarm-success"),
            "已成功设置闹钟，主人肯定已经入睡",
            listOf(receipt),
        )
        assertTrue("Receipt fixture must prove the tool actually succeeded",
            CommitmentOutcomeVerification.evaluate(
                task.copy(verificationMode = "delivery"),
                listOf("alarm-success"), "闹钟已经真实保存成功", listOf(receipt)
            ).accepted)
        assertFalse("Tool execution is not sleep observation", checked.accepted)
    }

    @Test fun roleOwnershipAndChronologyAreRequired() {
        assertFalse(CommitmentOutcomeVerification.evaluate(task, listOf("x"), "其他角色看见了",
            listOf(event("x", EventEvidenceKind.Observation, "device", "roleB"))).accepted)
        assertFalse(CommitmentOutcomeVerification.evaluate(task, listOf("x"), "过去看见的东西",
            listOf(event("x", EventEvidenceKind.Observation, "device",
                occurredAt = at.minusSeconds(4000)))).accepted)
    }

    @Test fun subjectiveExperienceCanUseUserStatementOnlyWhenGoalIsSubjective() {
        assertTrue(CommitmentOutcomeVerification.evaluate(task.copy(verificationMode = "subjective_report"),
            listOf("s"), "本人正在评价自己是否觉得舒服", listOf(event("s",
                EventEvidenceKind.UserStatement))).accepted)
    }

    @Test fun evidenceCandidatesUseTheSameProvenanceGateAsVerification() {
        val action = event("executed", EventEvidenceKind.ToolResult, "tool-router")
            .copy(content = """{"status":"succeeded","result":"{\"success\":true}","tool":"start_call"}""")
        val observation = event("observed", EventEvidenceKind.Observation, "screen-consent")
            .copy(content = "本人真实看到一帧屏幕，仍需判断是否与目标有关")
        val followUp = event("review", EventEvidenceKind.Observation, "commitment-follow-up")
        val userClaim = event("claim", EventEvidenceKind.UserStatement)
        val foreign = event("foreign", EventEvidenceKind.Observation, "device", "roleB")
        val old = event("old", EventEvidenceKind.Observation, "device",
            occurredAt = at.minusSeconds(4000))
        val window = listOf(action, observation, followUp, userClaim, foreign, old)

        val outcome = CommitmentOutcomeVerification.candidateContext(task, window)
        assertTrue(outcome.contains("id=observed"))
        assertFalse(outcome.contains("id=executed"))
        assertFalse(outcome.contains("id=claim"))
        assertFalse(outcome.contains("id=review"))
        assertFalse(outcome.contains("id=foreign"))
        assertFalse(outcome.contains("id=old"))
        assertTrue(CommitmentOutcomeVerification.evaluate(task, listOf("observed"),
            "这帧确实是设备观察但仍需判断目标是否达成", listOf(observation)).accepted)

        val delivery = CommitmentOutcomeVerification.candidateContext(
            task.copy(verificationMode = "delivery"), window)
        assertTrue(delivery.contains("id=executed"))
        assertFalse(delivery.contains("id=observed"))

        val subjective = CommitmentOutcomeVerification.candidateContext(
            task.copy(verificationMode = "subjective_report"), window)
        assertTrue(subjective.contains("id=claim"))
        assertTrue(subjective.contains("id=observed"))
    }

    @Test fun completionDecisionSeesLateConditionsAndLateObservedCaveats() {
        val conditionEnd = "但只有用户亲口确认最终完成才算结案"
        val observationEnd = "屏幕仍显示正在学习，目标尚未完成"
        val longTask = task.copy(completionCondition = "依据双方原定目标继续核实。" + "阶段进度；".repeat(34) + conditionEnd)
        val observation = event("long-observation", EventEvidenceKind.Observation, "screen-consent")
            .copy(content = "实际设备观察：" + "已显示若干页面；".repeat(28) + observationEnd)
        val context = CommitmentOutcomeVerification.candidateContext(longTask, listOf(observation))
        assertTrue(context.contains(conditionEnd))
        assertTrue(context.contains(observationEnd))
        assertTrue(context.contains("id=${observation.id}"))
    }

    @Test fun noQualifiedCandidateMustNotBeAdvertisedAsCompletionProof() {
        val action = event("only-action", EventEvidenceKind.ToolResult, "tool-router")
            .copy(content = """{"status":"succeeded","result":"{\"success\":true}","tool":"create_alarm"}""")
        val shown = CommitmentOutcomeVerification.candidateContext(task, listOf(action))
        assertTrue(shown.contains("没有类型合格的结案候选"))
        assertFalse(shown.contains("id=only-action"))
        assertFalse(CommitmentOutcomeVerification.evaluate(task, listOf("only-action"),
            "已经发出了本机闹钟所以人肯定睡了", listOf(action)).accepted)
    }

    @Test fun previousDailyEvidenceCannotVerifyTheNewOccurrence() {
        val tomorrow = at.plusSeconds(86400)
        val daily = task.copy(repeat = "daily", dueAt = tomorrow,
            timezone = "Asia/Shanghai",
            status = CommitmentTaskStatus.WaitingForFeedback)
        val old = event("yesterday", EventEvidenceKind.Observation, "screen-consent", occurredAt = at)
        val current = event("today", EventEvidenceKind.Observation, "screen-consent",
            occurredAt = tomorrow.plusSeconds(300))
        val earlyToday = event("early-today", EventEvidenceKind.Observation,
            "screen-consent", occurredAt = tomorrow.minusSeconds(3600))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(daily, old))
        assertTrue(CommitmentOutcomeVerification.eligibleEvidence(daily, current))
        assertTrue("A real result earlier on the same local day can still count",
            CommitmentOutcomeVerification.eligibleEvidence(daily, earlyToday))
        assertFalse(CommitmentOutcomeVerification.evaluate(daily, listOf("yesterday"),
            "昨天的截图不能证明今天达标", listOf(old)).accepted)
        val candidates = CommitmentOutcomeVerification.candidateContext(daily, listOf(old, current))
        assertFalse(candidates.contains("id=yesterday"))
        assertTrue(candidates.contains("id=today"))
    }

    @Test fun followUpKindDoesNotMisrouteWakeRetries() {
        assertTrue(task.copy(attemptCount = 1, followUpKind = "verification").isOutcomeReview())
        assertFalse(task.copy(attemptCount = 1, followUpKind = "retry").isOutcomeReview())
        assertTrue(task.copy(attemptCount = 0, followUpKind = "verification").isOutcomeReview())
    }

    @Test fun wakeRoundHistoryPersistsAndLegacyTasksStayCompatible() {
        val wake = task.copy(goal = "明天早上叫醒我", deliveryAction = "start_call",
            attemptCount = 2, followUpKind = "retry",
            wakeAttemptHistory = listOf("第一轮铃声已启动", "第一轮说话已播完", "第二轮角色选择再说话"))
        val restored = decodeCommitmentTasks(encodeCommitmentTasks(listOf(wake))).single()
        assertEquals(wake.wakeAttemptHistory, restored.wakeAttemptHistory)
        assertEquals(2, restored.attemptCount)
        assertEquals("retry", restored.followUpKind)
        assertEquals(emptyList<String>(), decodeCommitmentTasks(
            encodeCommitmentTasks(listOf(task))).single().wakeAttemptHistory)
    }

    @Test fun persistedRecordsRetainEvidenceReviewAndPromiseKinds() {
        val old = task.copy(followUpKind = "verification", verificationMode = "delivery",
            completionEvidenceIds = listOf("ok"), lastVerificationReason = "actual result",
            promiseKind = "long_term_supervision")
        val restored = decodeCommitmentTasks(encodeCommitmentTasks(listOf(old))).single()
        assertEquals(old.completionEvidenceIds, restored.completionEvidenceIds)
        assertEquals(old.followUpKind, restored.followUpKind)
        assertEquals(old.verificationMode, restored.verificationMode)
        assertEquals(old.promiseKind, restored.promiseKind)
        assertEquals("", decodeCommitmentTasks("""[{"characterId":"roleA","goal":"监督按时入睡"}]""").single().promiseKind)
    }
}
