package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.retractCharacterMessage
import com.jiacimu.lulu.system.LuluAlarmSystem
import kotlinx.coroutines.runBlocking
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

/** Actual declaration decoder -> task store -> workshop dispatcher -> chat/timeline -> settlement. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class WorkshopDeliveryTest {
    private lateinit var app: Context
    private lateinit var role: String
    private lateinit var room: String
    private val chat get() = MigratedDomainStores.chat

    @Before fun start() {
        MemoryTestEnvironment.release()
        app = RuntimeEnvironment.getApplication()
        try { androidx.work.WorkManager.getInstance(app) } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        MigratedDomainStores.initialize(app)
        CharacterLifeStore.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        UserInteractionPresenceStore.initialize(app)
        CompanionPresenceStore.initialize(app)
        CommitmentTaskStore.initialize(app)
        LuluAlarmSystem.initialize(app)
        role = MigratedDomainStores.characters.create("灯塔", "安静").characterId
        room = chat.ensureConversation(role, "灯塔").id
    }

    @After fun stop() {
        CommitmentTaskStore.clearCharacter(role)
        // Release this SDK singleton's binding to the old Robolectric Application.
        CommitmentTaskStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CommitmentTaskStore, null)
        MemoryTestEnvironment.release()
    }

    private fun ref(id: String, version: Int) = JSONObject().put("kind", "exact").put("id", id).put("version", version)
    private fun creation(body: String, publish: Boolean = false) = JSONObject().put("op", "work_create")
        .put("title", "航灯").put("text", body).put("publish", publish)
    private fun publish(id: String, version: Int) = JSONObject().put("op", "work_publish").put("id", id)
        .put("expectedVersion", version)
    private fun now(t: CommitmentTask) = CommitmentTaskStore.snapshot(role).single { it.id == t.id }
    private fun event(id: String) = SharedExperienceTimeline.eventsByIds(role, listOf(id)).single()
    private fun result(e: SharedTimelineEvent) = JSONObject(JSONObject(e.content).getString("result"))
    private fun card(e: SharedTimelineEvent) = result(e).getJSONArray("deliveredMessageIds").getString(0)

    private suspend fun duty(intent: Any?, goal: String, existing: CommitmentTask? = null): CommitmentTask {
        val id = UUID.randomUUID().toString()
        val changes = JSONArray().put(JSONObject().put("action", if (existing == null) "create" else "reschedule")
            .put("targetTaskId", existing?.id).put("promiseKind", "promise").put("goal", goal)
            .put("completionCondition", goal).put("verificationMode", "delivery").put("needsClarification", false)
            .put("deliveryAction", "send_private_message").put("workshopTarget", intent))
        val drafts = CommitmentDecisionProtocol.drafts(changes, CommitmentTaskStore.active(role))
        assertEquals(drafts, parseCommitmentTaskDrafts(commitmentDraftsToChanges(drafts).toString()))
        val taskId = applyCommitmentTaskDrafts(role, id, emptyList(), drafts).single().appliedTaskId
        return CommitmentTaskStore.snapshot(role).single { it.id == taskId }
    }

    private suspend fun work(args: JSONObject, task: CommitmentTask? = null,
        request: String = UUID.randomUUID().toString()): SharedTimelineEvent {
        if (task != null) args.put("commitmentTaskId", task.id).put("workshopRevision", task.workshopTarget?.revision)
        val receipt = JSONObject(ToolRouter.execute(app, role, "self_workshop", args, requestId = request))
        assertTrue(receipt.toString(), receipt.getBoolean("success"))
        return event(receipt.getString("evidenceId"))
    }

    private fun eligible(task: CommitmentTask, e: SharedTimelineEvent) =
        CommitmentOutcomeVerification.eligibleEvidence(now(task), e)

    private fun settle(task: CommitmentTask, e: SharedTimelineEvent, blocked: Set<String> = emptySet()): Boolean {
        val fresh = now(task)
        return CommitmentOutcomeVerification.settle(fresh, listOf(e.id), "查验约定作品的本次实际私聊送达",
            CommitmentProofView(listOf(fresh), listOf(e), blocked)).accepted
    }

    @Test fun resultModeAcceptsRealCardButNotDraftOrAnotherTypedDuty() = runBlocking {
        val task = CommitmentTaskStore.save(CommitmentTask(characterId = role,
            goal = "制作并发送一份作品", verificationMode = "outcome",
            status = CommitmentTaskStatus.WaitingForFeedback))
        val draft = work(creation("只保存草稿。"))
        assertFalse(eligible(task, draft))
        val other = duty(JSONObject().put("kind", "any"), "另一个明确绑定的作品")
        val bound = work(creation("另一项责任的作品。", true), other)
        assertFalse(eligible(task, bound))
        val delivered = work(creation("这项责任的实际作品。", true))
        assertTrue(eligible(task, delivered))
        assertTrue(settle(task, delivered))
        assertEquals(listOf(delivered.id, card(delivered)), now(task).completionEvidenceIds)
    }

    @Test fun originalGiftLedgerTimeAndRecipientAreRequiredForOutcome() {
        // The SDK sandbox reuses Kotlin objects between Applications. Bind
        // the reader and buyer to this test's same, fresh wallet preferences.
        DigitalWorldStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(DigitalWorldStore, null)
        DigitalWorldStore.initialize(app)
        val ledger = com.jiacimu.lulu.games.SkyfallLedger(app)
        val task = CommitmentTask(characterId = role, goal = "给佳辞买毛绒玩偶",
            completionCondition = "数字币礼物实际到账", verificationMode = "outcome",
            createdAt = Instant.now().minusSeconds(30))
        val key = ledger.buy("role:$role", "灯塔", "user", "毛绒玩偶", 150, UUID.randomUUID().toString())
        val request = UUID.randomUUID().toString()
        fun receipt(id: String, success: Boolean = true): SharedTimelineEvent =
            SharedTimelineEvent("tool-$role-$request", role, "实际工具执行", "执行器",
                JSONObject().put("characterId", role).put("requestId", request)
                    .put("tool", "digital_world_action").put("status", if (success) "succeeded" else "failed")
                    .put("result", JSONObject().put("success", success).put("evidenceId", id).toString())
                    .toString(), Instant.now(), source = "tool-router", taskId = request,
                evidenceKind = EventEvidenceKind.ToolResult)
        val actual = receipt(key)
        val purchase = ledger.receiptCard(key, "role:$role", "user")
        assertNotNull(purchase)
        assertEquals(purchase, DigitalWorldStore.commitmentGiftReceipt(role, key))
        assertNull(DigitalWorldStore.commitmentGiftReceipt("other", key))
        assertTrue(CommitmentOutcomeVerification.eligibleEvidence(task, actual))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(task, receipt(key, false)))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(task, receipt("purchase-role:$role-missing")))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(task.copy(
            createdAt = Instant.now().plusSeconds(30)), actual.copy(occurredAt = Instant.now().plusSeconds(60))))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(task.copy(
            goal = "监督按时入睡", completionCondition = "确认已经睡着"), actual))
    }

    @Test fun sameTitleDifferentVersionAndRevisionNeverBorrowTheOldCard() = runBlocking {
        val id = result(work(creation("暖红色的河岸。"))).getString("id")
        val first = duty(ref(id, 1), "把作品送给我")
        val next = duty(ref(id, 2), first.goal)
        assertNotEquals(first.id, next.id)
        assertNotEquals(first.lexiconEntryId, next.lexiconEntryId)
        val sent = work(publish(id, 1), first, "send-red")
        assertTrue(eligible(first, sent))
        assertFalse(settle(next, sent))
        val revised = duty(ref(id, 2), "把改成蓝色的版本送给我", first)
        assertEquals(first.id, revised.id)
        assertNotEquals(first.workshopTarget!!.revision, revised.workshopTarget!!.revision)
        assertEquals(sent, work(publish(id, 1), first, "send-red"))
        assertFalse(settle(revised, sent))
        val draft = work(creation("改成了浅蓝色。").put("op", "work_revise").put("id", id)
            .put("expectedVersion", 1), revised)
        assertFalse(eligible(revised, draft))
        val blue = work(publish(id, 2), revised)
        assertFalse(eligible(next, blue))
        assertFalse(settle(revised, blue, setOf(card(blue))))
        assertTrue(settle(revised, blue))
        assertEquals(setOf(blue.id, card(blue)), now(revised).completionEvidenceIds.toSet())
        assertTrue(now(next).status.isActive())
    }

    @Test fun soleV2AtSendCannotAuthorizeV1AnotherObjectOrUnboundSend() = runBlocking {
        val id = result(work(creation("第一份初稿。"))).getString("id")
        val only = duty(ref(id, 2), "把指定的版本送给我")
        val red = work(publish(id, 1), only)
        assertFalse(eligible(only, red))
        assertFalse(settle(only, red))
        val other = work(creation("同名的另外一份。", true), only)
        assertFalse(eligible(only, other))
        val unbound = work(creation("目标版本，但未关联。", true).put("op", "work_revise").put("id", id)
            .put("expectedVersion", 1))
        assertFalse(eligible(only, unbound))
        assertFalse(eligible(only, work(publish(id, 2), only)))
        assertTrue(now(only).status.isActive())
    }

    @Test fun newPinsItsOwnFirstCreationAndRecallWithdrawsOnlyItsProof() = runBlocking {
        val old = result(work(creation("旧草稿。"))).getString("id")
        val t = duty(JSONObject().put("kind", "new"), "做一份新的给我")
        val wrong = work(publish(old, 1), t)
        assertFalse(eligible(t, wrong))
        val draft = work(creation("第一份新草稿。"), t)
        assertFalse(eligible(t, draft))
        val id = result(draft).getString("id")
        val cold = decodeCommitmentTasks(encodeCommitmentTasks(listOf(now(t)))).single()
        assertEquals(id, cold.workshopTarget!!.workId)
        val other = work(creation("另一份新草稿。", true), t)
        assertFalse(eligible(t, other))
        val sent = work(publish(id, 1), cold)
        assertTrue(settle(t, sent))
        assertTrue(chat.retractCharacterMessage(card(wrong), "灯塔"))
        assertEquals(CommitmentTaskStatus.Completed, now(t).status)
        assertTrue(chat.retractCharacterMessage(card(sent), "灯塔"))
        assertTrue(now(t).status.isActive())
        assertEquals(sent, event(sent.id))
        assertFalse(settle(t, sent))
        val again = work(publish(id, 1), now(t))
        assertNotEquals(card(sent), card(again))
        assertTrue(settle(t, again))
    }

    @Test fun oldAndNewOpaqueRowsStayDistinctIncludingEditsAndRestart() = runBlocking {
        val old = CommitmentTaskStore.save(CommitmentTask(characterId = role, goal = "旧约定",
            verificationMode = "delivery", status = CommitmentTaskStatus.WaitingForFeedback))
        val normal = duty(null, "普通私信")
        val bad = duty(JSONObject().put("kind", "any").put("version", 3), "验收不清楚")
        val any = duty(JSONObject().put("kind", "any"), "任意一份成品")
        val sent = work(creation("已发送的作品。", true), any)
        val rewrote = CommitmentTaskStore.save(old.copy(goal = "旧条目改过"))
        val rows = decodeCommitmentTasks(encodeCommitmentTasks(listOf(rewrote, normal, bad, any)))
        assertNull(rows[0].workshopTarget)
        assertTrue(CommitmentOutcomeVerification.eligibleEvidence(rows[0], sent))
        assertNotNull(rows[1].workshopTarget)
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(rows[1], sent))
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(rows[2], sent))
        assertTrue(CommitmentOutcomeVerification.eligibleEvidence(rows[3], sent))
        val item = JSONArray(encodeCommitmentTasks(listOf(any))).getJSONObject(0)
        item.put("workshopTarget", JSONObject.NULL)
        val damaged = decodeCommitmentTasks(JSONArray().put(item).toString()).single()
        assertNotNull(damaged.workshopTarget)
        assertFalse(CommitmentOutcomeVerification.eligibleEvidence(damaged, sent))
        val actual = JSONObject(ToolRouter.execute(app, role, "send_private_message",
            JSONObject().put("text", "马上就到。"), requestId = "plain"))
        val plain = event("tool-$role-plain")
        assertTrue(actual.optBoolean("success"))
        assertTrue(eligible(normal, plain))
        assertTrue(settle(normal, plain))
        assertFalse(eligible(any, plain))
        assertFalse(eligible(bad, plain))
        assertTrue(settle(any, sent))
    }

    @Test fun proofIsLostOnCardEditRestoreAndRoomReplacement() = runBlocking {
        val t = duty(JSONObject().put("kind", "any"), "什么成品都可以")
        val sent = work(creation("寄给你的第一封。", true), t)
        assertTrue(eligible(t, sent))
        assertTrue(chat.editMessage(card(sent), "换掉了"))
        assertTrue(chat.editMessage(card(sent), result(sent).getString("chatCard")))
        assertFalse(eligible(t, sent))
        assertTrue(chat.deleteConversation(room))
        val replacement = chat.ensureConversation(role, "灯塔")
        assertNotEquals(room, replacement.id)
        val second = work(creation("另一间私聊里的第二封。", true), t)
        assertFalse(eligible(t, second))
        assertFalse(settle(t, second))
        val correction = duty(JSONObject().put("kind", "any"), "更正交付要求", now(t))
        val cold = decodeCommitmentTasks(encodeCommitmentTasks(listOf(correction))).single()
        assertEquals(room, cold.workshopTarget!!.room)
        val again = duty(JSONObject().put("kind", "any"), "再更正一次", cold)
        assertFalse(again.workshopTarget!!.bound)
        assertEquals(room, again.workshopTarget.room)
    }

    @Test fun recallingYesterdaysDeliveryUsesItsOwnRoomAndLeavesTodaysExecutionAndAuditAlone() = runBlocking {
        val base = duty(JSONObject().put("kind", "new"), "每天各送一份")
        val tick = Instant.now()
        val daily = CommitmentTaskStore.save(base.copy(repeat = "daily", dueAt = tick.minusSeconds(86400),
            dailyNextAlarmId = "next-work", dailyNextDueAt = tick))
        val proof = work(creation("第一份", true), daily)
        assertTrue(settle(daily, proof))
        val live = requireNotNull(CommitmentTaskStore.claimAlarmExecution("next-work", tick, tick))
        try {
            val archived = live.dailyAttempts.single()
            assertEquals(listOf(proof.id, card(proof)), archived.completionEvidenceIds)
            assertEquals(room, archived.workshopRoom)
            assertEquals(role, archived.workshopRole)
            assertEquals(live, decodeCommitmentTasks(encodeCommitmentTasks(listOf(live))).single())
            CommitmentTaskStore.invalidateCompletionEvidence(card(proof), room, "another-role")
            CommitmentTaskStore.invalidateCompletionEvidence(card(proof), "another-room", role)
            assertEquals(live, now(live))
            assertTrue(chat.retractCharacterMessage(card(proof), "灯塔"))
            val after = now(live)
            assertEquals(live.copy(dailyAttempts = after.dailyAttempts), after)
            assertEquals("WaitingForFeedback", after.dailyAttempts.single().status)
            assertTrue(after.dailyAttempts.single().completionEvidenceIds.isEmpty())
            assertEquals(proof, event(proof.id))
        } finally {
            CommitmentTaskStore.finishAlarmExecution(live.id, "next-work")
        }
    }

    @Test fun priorProofViewAndPriorOccurrenceCannotSupplyANewTarget() = runBlocking {
        val base = duty(JSONObject().put("kind", "new"), "每天都做份新作品")
        val tick = Instant.now()
        val daily = CommitmentTaskStore.save(base.copy(repeat = "daily", dueAt = tick.minusSeconds(86400),
            dailyNextAlarmId = "next-work", dailyNextDueAt = tick))
        val msg = work(creation("第一天作品", true), daily)
        val previous = now(base)
        assertTrue(eligible(previous, msg))
        val current = requireNotNull(CommitmentTaskStore.claimAlarmExecution("next-work", tick, tick))
        try {
            assertEquals(previous.id, current.id)
            assertNotEquals(previous.workshopTarget!!.revision, current.workshopTarget!!.revision)
            assertEquals("", current.workshopTarget.workId)
            assertFalse(eligible(current, msg))
            assertFalse(CommitmentOutcomeVerification.eligibleEvidence(previous, msg))
            val stale = creation("过期的选择", true).put("commitmentTaskId", current.id)
                .put("workshopRevision", current.workshopTarget.revision)
            val result = JSONObject(ToolRouter.execute(app, role, "self_workshop", stale,
                requestId = "using-yesterday", proofView = CommitmentProofView(listOf(previous), listOf(msg))))
            assertTrue(result.getBoolean("success"))
            assertFalse(eligible(current, event(result.getString("evidenceId"))))
            assertEquals("", now(current).workshopTarget!!.workId)
            assertTrue(settle(current, work(creation("第二天作品", true), current)))
        } finally {
            CommitmentTaskStore.finishAlarmExecution(current.id, "next-work")
        }
    }

    @Test fun unrelatedCitationsCannotTieWithdrawalToAnotherCard() = runBlocking {
        val t = duty(JSONObject().put("kind", "any"), "选一份作品就好")
        val extra = work(creation("另一份作品", true))
        val proof = work(creation("实际选定的作品", true), t)
        val actual = now(t)
        val result = CommitmentOutcomeVerification.settle(actual, listOf(card(extra), proof.id),
            "本次确实将所选作品送到了私聊中", CommitmentProofView(listOf(actual), listOf(event(card(extra)), proof)))
        assertTrue(result.accepted)
        assertEquals(listOf(proof.id, card(proof)), now(t).completionEvidenceIds)
        assertTrue(chat.retractCharacterMessage(card(extra), "灯塔"))
        assertEquals(CommitmentTaskStatus.Completed, now(t).status)
        assertTrue(chat.retractCharacterMessage(card(proof), "灯塔"))
        assertTrue(now(t).status.isActive())
    }

    private suspend fun deliverCardDuringPrivateTurn(primary: Boolean, stale: Boolean = false) {
        initializeBackgroundRuntime(app)
        DigitalLifeProfileStore.registerNewLife(role, "灯塔", "数字生命", Instant.now())
        val old = work(creation("试着把这段话做成卡片。", true))
        val payload = result(old)
        val promise = duty(ref(payload.getString("id"), 1), "请再发一次原先那张卡")
        assertTrue(chat.retractCharacterMessage(card(old), "灯塔"))
        val target = promise.workshopTarget!!
        val args = JSONObject().put("text", payload.getString("chatCard"))
            .put("commitmentTaskId", promise.id)
            .put("workshopRevision", if (stale) UUID.randomUUID().toString() else target.revision)
        val cardStep = JSONObject().put("action", "tool").put("tool", "send_private_message").put("args", args)
        val speech = JSONObject().put("action", "message").put("text", "请收好。")
        val decision = if (primary) cardStep.put("steps", JSONArray().put(speech))
            else speech.put("steps", JSONArray().put(cardStep))
        runPrivateAudienceTurn(app, role, room, decision.put("reason", "重新交付指定作品"))
        val deliveries = SharedExperienceTimeline.all(role).filter { it.channel == "实际工具执行" &&
            JSONObject(it.content).optString("tool") == "send_private_message" }
        assertEquals(2, deliveries.size)
        val gift = if (primary) deliveries.first() else deliveries.last()
        assertEquals(payload.getString("chatCard"), chat.recordedMessage(room, card(gift))!!.content)
        assertNotEquals(card(old), card(gift))
        assertEquals(!stale, eligible(promise, gift))
        assertFalse(eligible(promise, if (primary) deliveries.last() else deliveries.first()))
    }

    @Test(timeout = 60_000) fun mainPrivateGiftAndPlainStepKeepTheirOwnReceipts() = runBlocking {
        deliverCardDuringPrivateTurn(primary = true)
    }

    @Test(timeout = 60_000) fun privateGiftStepKeepsItsOriginalReceipt() = runBlocking {
        deliverCardDuringPrivateTurn(primary = false)
    }

    @Test(timeout = 60_000) fun staleVersionNeverBecomesAnImplicitCurrentVersion() = runBlocking {
        deliverCardDuringPrivateTurn(primary = true, stale = true)
    }

    @Test fun privateCardNeedsBothAuthenticReceiptAndTheCurrentGrant() = runBlocking {
        val old = work(creation("先发布给我，再按新的约定重发。", true))
        val payload = result(old)
        val id = payload.getString("id")
        val promise = duty(ref(id, 1), "把这版再发我一次")
        val ordinary = duty(null, "没有声明工坊目标的私信")
        val current = promise.workshopTarget!!
        val args = JSONObject().put("text", payload.getString("chatCard")).put("commitmentTaskId", promise.id)
            .put("workshopRevision", current.revision)
        val duplicate = JSONObject(ToolRouter.execute(app, role, "send_private_message", args, requestId = "deduped"))
        assertTrue(duplicate.optBoolean("success"))
        assertFalse(eligible(promise, event("tool-$role-deduped")))
        assertFalse(eligible(ordinary, event("tool-$role-deduped")))
        assertTrue(chat.retractCharacterMessage(card(old), "灯塔"))
        val direct = JSONObject(ToolRouter.execute(app, role, "send_private_message", args, requestId = "deliberate"))
        assertTrue(direct.optBoolean("success"))
        val actual = event("tool-$role-deliberate")
        assertNotEquals(card(old), card(actual))
        assertTrue(eligible(promise, actual))
        assertFalse(eligible(ordinary, actual))
        assertFalse(eligible(promise, actual.copy(content = actual.content + " ")))
        assertFalse(eligible(promise, actual.copy(characterId = "not-this-role")))
        assertFalse(eligible(promise, old))
        assertFalse(settle(promise, actual, setOf(card(actual))))
        assertTrue(settle(promise, actual))
    }

    @Test fun invalidGrantRemainsPendingAndCanBeClarifiedWithoutChangingLegacy() = runBlocking {
        val regular = duty(null, "答应把一个东西给你")
        val wrong = duty(JSONObject().put("kind", "new").put("id", UUID.randomUUID().toString()), "不可信的预定编号")
        val actor = MigratedDomainStores.characters.create("远岸", "安静").characterId
        chat.ensureConversation(actor, "远岸")
        val unowned = JSONObject(ToolRouter.execute(app, actor, "self_workshop", creation("另一人的同名作品"),
            requestId = "other"))
        val other = duty(ref(unowned.getString("id"), 1), "送我同名作品")
        assertFalse(now(other).workshopTarget!!.bound)
        val actual = work(creation("明确后才发的作品", true), regular)
        assertFalse(eligible(wrong, actual))
        assertFalse(eligible(other, actual))
        assertFalse(eligible(regular, actual))
        val clarified = duty(JSONObject().put("kind", "new"), "现在约定做新的再送来", regular)
        assertEquals(regular.id, clarified.id)
        assertTrue(clarified.workshopTarget!!.bound)
        assertFalse(eligible(clarified, actual))
        val fresh = work(creation("新做的小礼物", true), clarified)
        assertTrue(settle(clarified, fresh))
    }
}
