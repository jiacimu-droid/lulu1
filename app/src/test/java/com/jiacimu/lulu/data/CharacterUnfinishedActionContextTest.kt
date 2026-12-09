package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.retractCharacterMessage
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class CharacterUnfinishedActionContextTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var origin: String
    private lateinit var motiveId: String
    private lateinit var concernId: String
    private lateinit var now: Instant

    @Before fun start() {
        MemoryTestEnvironment.release()
        context = RuntimeEnvironment.getApplication()
        // This suite creates real persistent schedules. Robolectric's manifest
        // excludes AndroidX Startup, so the WorkManager host must be initialized
        // before any role plan is registered for a wake-up.
        if (runCatching { androidx.work.WorkManager.getInstance(context) }.isFailure) {
            androidx.work.WorkManager.initialize(context,
                androidx.work.Configuration.Builder().build())
        }
        CharacterInnerLifeStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CharacterInnerLifeStore, null)
        LuluRepositories.initialize(context)
        MigratedDomainStores.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CharacterCuriosityRuntime.initialize(context)
        CharacterLifeFollowThroughStore.initialize(context)
        MomentsStore.initialize(context)
        CompanionOnlineStore.initialize(context)
        // This test checks the real persisted body-to-private-chat path. The
        // generic memory fixture does not initialize the optional life stores.
        CharacterLifeStore.initialize(context)
        DigitalLifeProfileStore.initialize(context)
        role = MigratedDomainStores.characters.create("未竟事回归").characterId
        MigratedDomainStores.chat.ensureConversation(role, "未竟事回归")
        now = Instant.now()
        origin = "unfinished-origin-$role"
        val old = now.minusSeconds(3 * 86400)
        SharedExperienceTimeline.record(origin, role, "数字世界观察", "执行器", "真实读到一段有趣的材料",
            old, triggerExtraction = false, source = "digital-world", evidenceKind = EventEvidenceKind.Observation)
        CharacterInnerLifeStore.observe(role, origin, "本人产生了想继续探索的愿望",
            JSONObject().put("motives", JSONArray().put(JSONObject().put("op", "start")
                .put("aim", "把自己真正喜欢的阅读片段分享出去").put("why", "这一段很有意思")
                .put("nextStep", "考虑公开表达自己的看法"))), now = old)
        motiveId = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0).getString("id")
        val appraisal = JSONObject().put("meaning", "这个问题还没想通")
            .put("pendingConcerns", JSONArray().put(JSONObject().put("status", "open")
                .put("focus", "怎样用自己的话表达这个阅读发现").put("whyItMatters", "想表达得更贴切")
                .put("possibleNextStep", "试着写一段自己的短感想")))
        CharacterInnerLifeStore.recordCausalTransition(role, origin, appraisal, null, null,
            "silent", "", "先保留这个未解的问题", old)
        concernId = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns").getJSONObject(0).getString("id")
        CharacterLifeFollowThroughStore.register(role, origin, "数字世界观察", "读到真实的阅读材料", old)
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject().put("experienceId", origin)
            .put("status", "held").put("why", "有一段自己的看法想公开分享"))
    }

    @After fun finish() {
        CompanionOnlineStore.goOfflineByChoice(role)
        MemoryTestEnvironment.release()
    }

    @Test fun lowDecisionAttentionNeverFoldsActiveConcerns() {
        val before = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns").toString()
        val compact = CharacterInnerLifeStore.compactContext(role, now, attention = emptySet())
        val full = CharacterInnerLifeStore.context(role, now, attention = emptySet())
        listOf(compact, full).forEach { view ->
            assertTrue(view, view.contains("仍在持续关注的心事"))
            assertTrue(view, view.contains("threadId=$concernId"))
            assertTrue(view, view.contains("怎样用自己的话表达这个阅读发现"))
            assertTrue(view, view.contains("想表达得更贴切"))
        }
        assertEquals(before, CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns").toString())
    }

    @Test fun dueConcernWakeAllowsIndependentObservationWithoutSettlingAnAppointment() {
        val plannedAt = now.minusSeconds(120)
        val wake = RoleDayScheduleStore.arrange(context, role, "回看挂心", "我想再了解这件事", now,
            now = plannedAt, concernId = concernId, selfInitiated = true)
        val appointment = RoleDayScheduleStore.arrange(context, role, "定时查看屏幕", "想在约定时间观察一次",
            now.plusSeconds(300), now = plannedAt, activityAction = "capture_screen")
        val screenArgs = JSONObject().put("planId", wake.id)
        fun screenPlanId(at: Instant = now, args: JSONObject = screenArgs) =
            RoleDayScheduleStore.screenObservationPlanId(context, role, wake.id, args, at)

        try {
            val dueContext = RoleDayScheduleStore.dueContext(context, role, now)
            assertTrue(dueContext, dueContext.contains("threadId=$concernId"))
            assertTrue(dueContext, dueContext.contains("planId=${wake.id}"))
            assertTrue(dueContext, dueContext.contains("cancel_personal_activity(planId,expectedDueAt,reason)"))
            assertTrue(dueContext, dueContext.contains("capture_screen(args={})"))
            val futureContext = RoleDayScheduleStore.plannedContext(context, role, now)
            assertFalse(futureContext, futureContext.contains(wake.id))
            assertTrue(futureContext, futureContext.contains(appointment.id))
            assertEquals("", screenPlanId())
            assertEquals(wake.id, screenPlanId(at = now.minusSeconds(1)))
            assertEquals(wake.id, screenPlanId(args = JSONObject().put("sendToChat", true)))
            assertEquals(wake.id, screenPlanId(args = JSONObject().put("saveToAlbum", true)))
            assertEquals(wake.id, RoleDayScheduleStore.screenObservationPlanId(
                context, "another-role", wake.id, screenArgs, now))
            assertEquals(appointment.id, RoleDayScheduleStore.screenObservationPlanId(
                context, role, appointment.id, JSONObject(), now))
            assertFalse(RoleDayScheduleStore.canBegin(context, role, appointment.id,
                "capture_screen", JSONObject(), now))
            assertFalse(RoleDayScheduleStore.canComplete(wake, role, "send_private_message", "message-id", now))
            assertTrue(RoleDayScheduleStore.cancel(context, role, wake.id, "结束这次回看"))
            assertEquals(wake.id, screenPlanId())
        } finally {
            RoleDayScheduleStore.clearCharacter(context, role)
        }
    }

    private fun learningTopic(topic: String) = JSONObject().put("topic", topic)
        .put("valueMotivation", "practical_method").put("why", "想让日常表达更清楚")
        .put("practicalUse", "在自己的日常聊天中使用并观察反馈")

    @Test fun oldConcernsFailedResearchCuriosityGoalsAndHeldSharesAllReachTheFirstDecision() {
        val research = CharacterLearningAgenda.start(role, learningTopic("表达方法")
            .put("question", "怎样让表达更有自己的特点").put("sourceEvidenceId", origin), now.minusSeconds(7200))
        CharacterLearningAgenda.failed(role, research.getString("id"), "connection closed", now.minusSeconds(3600))
        CharacterCuriosityRuntime.recordInquiry(role, JSONObject().put("topic", "阅读中的另一条线索")
            .put("question", "作者为何选用这个视角").put("why", "还没有弄清")
            .put("nextStep", "继续核对真实材料"), origin, "真实读到阅读材料", now.minusSeconds(60))
        repeat(10) { i ->
            CharacterInnerLifeStore.observe(role, origin, "另一种真实的个人愿望$i",
                JSONObject().put("motives", JSONArray().put(JSONObject().put("op", "start")
                    .put("aim", "探索第${i}种文学表达").put("why", "想看看不同可能"))), now = now)
        }
        assertTrue(CharacterOpenConcernRuntime.recent(
            CharacterInnerLifeStore.snapshot(role).optJSONArray("openConcerns"), now).isEmpty())
        val before = CharacterInnerLifeStore.snapshot(role).toString()
        val choices = CharacterUnfinishedActionContext.candidates(context, role, now)
        assertEquals(setOf("持续目标", "挂心", "正在琢磨", "好奇", "想分享"), choices.map { it.kind }.toSet())
        assertTrue(choices.any { it.kind == "挂心" && it.detail.contains(concernId) })
        assertTrue(choices.any { it.kind == "正在琢磨" && it.detail.contains("learn_topic") && it.detail.contains("connection closed") })
        assertEquals(before, CharacterInnerLifeStore.snapshot(role).toString())
        assertTrue(CharacterUnfinishedActionContext.candidates(context, "unrelated-role", now).isEmpty())
        SharedExperienceTimeline.deleteEvent(origin)
        assertTrue(CharacterUnfinishedActionContext.candidates(context, role, now.plusSeconds(1)).isEmpty())
    }

    @Test fun newlyHeldPersonalWishCanBeRevisitedWithoutBecomingAnAutomaticPurchase() {
        val text = "看见一件适合自己的小东西，有点想要，也许先问问主人愿不愿意"
        val evidence = "fresh-private-idea-$role"
        SharedExperienceTimeline.record(evidence, role, "独自探索", "本人",
            "自己看过的真实展示页面", now.minusSeconds(20), triggerExtraction = false,
            source = "self-exploration", evidenceKind = EventEvidenceKind.Observation)
        CharacterInnerLifeStore.observe(role, evidence, "真实页面引发本人念头",
            JSONObject().put("thoughts", JSONArray().put(
                JSONObject().put("thought", text)
                    .put("impulse", "想了解")
                    .put("hesitation", "还没确定是否值得买"))),
            now = now.minusSeconds(10))
        val before = CharacterInnerLifeStore.snapshot(role).toString()
        val options = CharacterUnfinishedActionContext.candidates(context, role, now)
        assertTrue("a private wish is a normal decision cue",
            options.any { it.kind == "私人念头" && it.title == text })
        assertEquals("context projection must never create or promote a motive",
            before, CharacterInnerLifeStore.snapshot(role).toString())
        assertTrue(CharacterUnfinishedActionContext.render(options)
            .contains("不代表已经决定联系、购买或安排"))

        val changed = "wish-dismissed-$role"
        SharedExperienceTimeline.record(changed, role, "独自探索", "本人",
            "本人重新考虑暂且放下", now, triggerExtraction = false,
            source = "self-exploration", evidenceKind = EventEvidenceKind.Observation)
        CharacterInnerLifeStore.observe(role, changed, "本人重新考虑暂且放下",
            JSONObject().put("thoughtUpdates", JSONArray().put(
                JSONObject().put("thought", text).put("op", "discard"))),
            now = now.plusSeconds(1))
        assertFalse("discarded thoughts must stop competing for attention",
            CharacterUnfinishedActionContext.candidates(context, role, now.plusSeconds(2))
                .any { it.kind == "私人念头" && it.title == text })
    }

    @Test fun oldFocusUsesEvidenceTimeEvenWhenShortListStartsWithOldest() {
        val older = CharacterUnfinishedActionContext.Cue(
            "好奇", "old-question", "一直想核对的资料", "", Instant.parse("2026-10-01T00:00:00Z"))
        val newer = CharacterUnfinishedActionContext.Cue(
            "想分享", "new-story", "刚刚发生的趣事", "", Instant.parse("2026-10-26T00:00:00Z"))
        val rendered = CharacterUnfinishedActionContext.render(listOf(older, newer))
        assertTrue(rendered.contains("【本轮可独立回看的旧主题】好奇：一直想核对的资料；引用ID=old-question"))
        assertFalse(rendered.contains("【本轮可独立回看的旧主题】想分享"))
        assertEquals("", CharacterUnfinishedActionContext.render(emptyList()))
    }

    @Test fun saturatedSharingWithoutHeldStatusStillReachesAutonomousAttention() {
        CharacterLifeFollowThroughStore.recordShareWish(role, JSONObject()
            .put("experienceId", origin).put("status", "released")
            .put("why", "这件先不公开"))
        val ids = (1..9).map { "open-sharing-$role-$it" }
        ids.forEach { id ->
            SharedExperienceTimeline.record(id, role, "数字世界", "执行器",
                "亲自经历的具体生活小事 $id", now, triggerExtraction = false,
                source = "digital-world", evidenceKind = EventEvidenceKind.Observation)
            assertTrue(CharacterLifeFollowThroughStore.register(
                role, id, "数字世界", "真实生活小事 $id", now))
        }
        assertTrue(CharacterLifeFollowThroughStore.sharingUrge(role, now) >= 99.0)
        val choices = CharacterUnfinishedActionContext.candidates(context, role, now)
        assertTrue("high-urge real events must reach the common decision",
            choices.any { it.kind == "想分享" && it.id in ids &&
                it.detail.contains("experienceId=") })
        assertFalse("Accumulated experiences must not be mistaken for an authored wish",
            choices.any { it.kind == "想分享" && it.id in ids && it.attentionPriority >= 35 })
        val privateChat = CharacterLifeFollowThroughStore.briefContext(role, now)
        assertTrue("private chat must receive the same concrete urge as proactive decisions",
            privateChat.contains("未分享经历只是素材"))
        assertTrue(privateChat.contains("experienceId="))
        // The existing sender still owns execution; perception cannot mark anything shared.
        assertTrue(CharacterLifeFollowThroughStore.auditSnapshot(role)
            .filter { it.optString("id") in ids }
            .all { it.optString("shareStatus") == "open" })
        ids.forEach { SharedExperienceTimeline.deleteEvent(it) }
    }

    @Test fun saturatedBoredomReachesThePrivateChatActionHandoffWithoutInventingAWorldAction() {
        if (!DigitalLifeProfileStore.isResolved(role)) {
            DigitalLifeProfileStore.registerNewLife(role, "未竟事回归", "测试创建者",
                now.minusSeconds(7 * 86400))
        }
        CharacterLifeStore.saveBodyState(role,
            EmbodiedBodyPhysics.fresh(now).copy(boredom = 96.0).toJson())
        val before = SharedExperienceTimeline.all(role).map { it.id }
        val input = CharacterUnfinishedActionContext.context(context, role, now)
        assertTrue(input.contains("【此刻单调感与实际选择】"))
        assertTrue(input.contains("当前单调感≈96/100"))
        assertTrue(input.contains("直接在同一决策选择真实 action/steps"))
        assertEquals("a simulated urge cannot perform any real action",
            before, SharedExperienceTimeline.all(role).map { it.id })
    }

    @Test fun researchCanBeScheduledInTheExistingDecisionWithoutLosingItsGoal() = runBlocking {
        val goal = CharacterLearningAgenda.start(role, learningTopic("文学表达")
            .put("question", "怎样理解这段材料").put("sourceEvidenceId", origin), now.minusSeconds(60))
        val choices = CharacterUnfinishedActionContext.candidates(context, role, now)
        val research = choices.first { it.kind == "正在琢磨" && it.id == goal.getString("id") }
        assertTrue(research.detail.contains("activityAction=learn_topic"))
        assertTrue(research.detail.contains("activityArgs="))
        assertTrue(research.detail.contains(goal.getString("id")))
        val rendered = CharacterUnfinishedActionContext.render(choices)
        assertTrue(rendered.contains("【本轮可独立回看的旧主题】"))
        assertTrue(rendered.contains("这是思考机会，不是要强行行动"))
        assertTrue(rendered.contains("tool=plan_personal_activity"))
        assertTrue(rendered.contains("motiveId放在args内"))
        assertTrue(rendered.contains("先检查已有日程"))
        assertTrue(rendered.contains("安排日程不代表挂心已解决"))
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity, "安排探索日程", perceiveNow = false)
        val selectedNextAction = JSONObject().put("tool", "plan_personal_activity")
            .put("args", JSONObject().put("title", "稍后继续研究文学表达")
                .put("intent", "想留出时间核对原来的材料")
                .put("dueAt", Instant.now().plusSeconds(3600).toString())
                .put("activityAction", "learn_topic")
                .put("activityArgs", JSONObject().put("op", "study").put("goalId", goal.getString("id"))))
        val authoredDecision = JSONObject().put("action", "message")
            .put("appraisal", JSONObject().put("pendingConcerns", JSONArray().put(JSONObject()
                .put("threadId", concernId).put("status", "revise").put("nextAction", selectedNextAction))))
            .put("steps", JSONArray().put(JSONObject().put("tool", "send_private_message")
                .put("args", JSONObject().put("text", "我晚点再接着看看。"))))
        val actions = CharacterThoughtActionHandoff.actions(authoredDecision)
        try {
            val result = OrderedCharacterActions.execute(context, role, actions, "schedule-research-$role")
            assertTrue(result.notes.toString(), result.anyAccepted)
            val savedPlans = RoleDayScheduleStore.plans(context, role)
            assertEquals(result.notes.joinToString("\n"), 1, savedPlans.size)
            val saved = savedPlans.single()
            assertEquals(goal.getString("id"), JSONObject(saved.activityArgs).getString("goalId"))
            assertEquals("planned", saved.status)
            assertFalse(RoleDayScheduleStore.canBegin(context, role, saved.id, "learn_topic",
                JSONObject(saved.activityArgs), now))
            OrderedCharacterActions.execute(context, role, actions, "schedule-research-$role")
            assertEquals(1, RoleDayScheduleStore.plans(context, role).size)
            val chat = MigratedDomainStores.chat.conversations.value.single { it.characterId == role }
            assertEquals(1, MigratedDomainStores.chat.messages(chat.id).value.count {
                it.sender == LuluChatMessage.Sender.Character && it.content == "我晚点再接着看看。" })
        } finally {
            RoleDayScheduleStore.clearCharacter(context, role)
        }
    }

    @Test fun replayRepairsADailySchedulesProjectionWithoutRepeatingThePostOrAdvancingTwice() = runBlocking {
        val instant = Instant.now()
        val plan = RoleDayScheduleStore.arrange(context, role, "分享阅读发现", "想发表自己对真实材料的看法",
            instant.minusSeconds(180), now = instant.minusSeconds(3600),
            activityAction = "publish_moment", repeat = "daily")
        val args = JSONObject().put("text", "这段真实阅读让我想再核对一次自己的看法。")
            .put("planId", plan.id)
        val request = "daily-receipt-recovery-$role"
        try {
            val first = JSONObject(ToolRouter.execute(context, role, "publish_moment", args, requestId = request))
            assertTrue(first.toString(), first.getBoolean("success"))
            val completed = RoleDayScheduleStore.plans(context, role).single()
            val postCount = MomentsStore.posts.value.count { it.authorCharacterId == role }
            // Simulate death after the real effect/receipt was saved but before plan projection.
            val prefs = context.getSharedPreferences("lulu_role_day_plans_v1", Context.MODE_PRIVATE)
            val plans = JSONArray(prefs.getString("plans", "[]"))
            for (i in 0 until plans.length()) if (plans.getJSONObject(i).optString("id") == plan.id)
                plans.getJSONObject(i).put("status", "due").put("dueAt", plan.dueAt.toString())
                    .put("resultEvidenceId", "").put("resultSummary", "")
            prefs.edit().putString("plans", plans.toString()).commit()
            repeat(2) { ToolRouter.execute(context, role, "publish_moment", args, requestId = request) }
            val repaired = RoleDayScheduleStore.plans(context, role).single()
            assertEquals(completed.dueAt, repaired.dueAt)
            assertEquals(completed.resultEvidenceId, repaired.resultEvidenceId)
            assertEquals("planned", repaired.status)
            assertEquals(postCount, MomentsStore.posts.value.count { it.authorCharacterId == role })
        } finally {
            RoleDayScheduleStore.clearCharacter(context, role)
        }
    }

    @Test fun aPendingReceiptDoesNotResolveTheExpectationAsACompletedExperience() = runBlocking {
        val request = "pending-expectation-$role"
        val receiptId = "tool-$role-$request"
        CharacterInnerLifeStore.beginActivityExpectation(role, receiptId, "read_book",
            JSONObject().put("wanted", "想知道故事的真实后续").put("why", "在意还未解开的疑问"))
        val result = JSONObject().put("success", true).put("status", "pending")
            .put("evidenceId", receiptId).put("summary", "请求已接收，尚未返回内容")
        val execution = JSONObject().put("characterId", role).put("requestId", request)
            .put("tool", "read_book").put("fingerprint", "read_book:{}")
            .put("status", "pending").put("result", result.toString())
            .put("finishedAt", Instant.now().toString())
        context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE).edit()
            .putString("$role:$request", execution.toString()).commit()
        val replay = JSONObject(ToolRouter.execute(context, role, "read_book", JSONObject(), requestId = request))
        assertEquals("pending", replay.getString("status"))
        val expectation = CharacterInnerLifeStore.snapshot(role).getJSONArray("activityExpectations")
            .getJSONObject(0)
        assertEquals("awaiting_result", expectation.getString("status"))
        assertFalse(expectation.has("evidenceId"))
    }

    private fun steps(postText: String) = JSONArray()
        .put(JSONObject().put("tool", "send_private_message").put("args", JSONObject().put("text", "嗯，我还在听。")))
        .put(JSONObject().put("tool", "publish_moment").put("args", JSONObject().put("text", postText))
            .put("motiveId", motiveId).put("concernId", concernId).put("experienceId", origin))

    @Test fun replyingAndPostingInOneDecisionUseSeparateReceiptsAndKeepTheirLinksOnReplay() = runBlocking {
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity, "真实多步执行", perceiveNow = false)
        val before = MomentsStore.posts.value.count { it.authorCharacterId == role }
        val action = steps("刚读到的这个转折，让我想了很久。")
        val result = OrderedCharacterActions.execute(context, role, action, "reply-and-post-$role")
        assertTrue(result.notes.toString(), result.anyAccepted)
        assertEquals(before + 1, MomentsStore.posts.value.count { it.authorCharacterId == role })
        val post = MomentsStore.posts.value.first { it.authorCharacterId == role }
        val postEvidence = "moment-${post.id}-$role"
        val motive = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0)
        assertEquals(1, motive.getJSONArray("outcomes").length())
        assertEquals(postEvidence, motive.getJSONArray("outcomes").getJSONObject(0).getString("id"))
        assertEquals("waiting_feedback", motive.getString("status"))
        val concern = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns").getJSONObject(0)
        assertEquals(postEvidence, concern.getJSONObject("lastOutcome").getString("id"))
        val share = CharacterLifeFollowThroughStore.auditSnapshot(role).single { it.getString("id") == origin }
        assertEquals("shared", share.getString("shareStatus"))
        assertEquals(postEvidence, share.getString("shareReceiptId"))
        CharacterInnerLifeStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CharacterInnerLifeStore, null)
        CharacterInnerLifeStore.initialize(context)
        OrderedCharacterActions.execute(context, role, action, "reply-and-post-$role")
        assertEquals(before + 1, MomentsStore.posts.value.count { it.authorCharacterId == role })
        assertEquals(1, CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
            .getJSONObject(0).getJSONArray("outcomes").length())
        val chat = MigratedDomainStores.chat.conversations.value.single { it.characterId == role }
        assertEquals(1, MigratedDomainStores.chat.messages(chat.id).value.count {
            it.sender == LuluChatMessage.Sender.Character && it.content.contains("我还在听") })
        CharacterInnerLifeStore.observe(role, origin, "本人明确只想完成一次公开表达",
            JSONObject().put("motives", JSONArray().put(JSONObject().put("op", "revise").put("id", motiveId)
                .put("reason", "完成标准是实际发布文字")
                .put("completionKind", "execution").put("successCondition", "这段文字已真实发布到我的朋友圈"))))
        CharacterInnerLifeStore.observe(role, origin, "这次公开表达已经有实际发布回执",
            JSONObject().put("motives", JSONArray().put(JSONObject().put("op", "achieve").put("id", motiveId)
                .put("reason", "已核对本人这条朋友圈的实际发布结果").put("outcomeEvidenceId", postEvidence))))
        assertEquals("achieved", CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
            .getJSONObject(0).getString("status"))
    }

    @Test fun failedSidePostCannotBeCreditedToTheSuccessfulChat() = runBlocking {
        CompanionOnlineStore.wakeCharacter(role, CompanionOnlineReason.NewActivity, "失败回执隔离", perceiveNow = false)
        val result = OrderedCharacterActions.execute(context, role, steps(""), "failed-post-$role")
        assertTrue(result.anyAccepted) // only the independently chosen chat succeeded
        assertFalse(MomentsStore.posts.value.any { it.authorCharacterId == role })
        val concern = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns").getJSONObject(0)
        assertFalse(concern.getJSONObject("lastOutcome").getBoolean("success"))
        val motive = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0)
        assertEquals("needs_review", motive.getString("lastAttemptOutcome"))
        assertEquals("held", CharacterLifeFollowThroughStore.auditSnapshot(role)
            .single { it.getString("id") == origin }.getString("shareStatus"))
    }

    @Test fun withdrawnToolResultDoesNotReachTheNextConcernDecision() {
        val peer = MigratedDomainStores.characters.create("线索发言人").characterId
        val chat = MigratedDomainStores.chat
        val group = chat.createGroupConversation("一起核对材料", listOf(role, peer))
        val message = chat.appendCharacterMessage(group.id, "候选材料的地址", peer)
        val sourceId = "${message.id}:group:$role"
        val receiptId = "concern-search-$role"
        val summary = "找到了候选材料的地址"
        try {
            val result = JSONObject().put("success", true).put("summary", summary)
                .put("evidenceId", sourceId)
            val payload = JSONObject().put("tool", "web_search").put("status", "observed")
                .put("result", result.toString())
            SharedExperienceTimeline.record(receiptId, role, "实际工具执行", "执行器",
                payload.toString(), now, triggerExtraction = false,
                source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
            CharacterInnerLifeStore.recordConcernOutcome(
                role, concernId, receiptId, "web_search", true, summary, now,
            )
            val concerns = CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns")
            fun candidate() = CharacterUnfinishedActionContext.candidates(context, role, now.plusSeconds(1))
                .single { it.kind == "挂心" && it.id == concernId }
            fun concernContext() = CharacterOpenConcernRuntime.contextForRole(
                role, concerns, now.plusSeconds(1), compact = false,
            )

            assertTrue(candidate().detail.contains(summary))
            assertTrue(concernContext().contains(summary))
            assertTrue(chat.retractCharacterMessage(message.id, "线索发言人"))

            val next = candidate()
            assertTrue(next.title.contains("阅读发现"))
            assertTrue(next.detail.contains("上次尝试的原回执不可用"))
            assertFalse(next.detail.contains(receiptId))
            assertFalse(next.detail.contains(summary))
            assertFalse(concernContext().contains(summary))
            assertTrue(concernContext().contains("上次尝试的原回执不可用"))
            assertEquals(setOf(sourceId, receiptId),
                SharedExperienceTimeline.eventsByIds(role, listOf(sourceId, receiptId)).map { it.id }.toSet())
            assertEquals(concerns.toString(),
                CharacterInnerLifeStore.snapshot(role).getJSONArray("openConcerns").toString())
        } finally {
            chat.deleteConversation(group.id)
            SharedExperienceTimeline.deleteEvent(receiptId)
        }
    }

    /** Returned recovery has provenance; the persisted result remains untouched. */
    private fun assertRecoveredResult(original: String, delivered: String, requestId: String) {
        val expected = JSONObject(original)
        val actual = JSONObject(delivered)
        assertEquals(expected.optBoolean("success"), actual.optBoolean("success"))
        assertEquals(expected.optString("status"), actual.optString("status"))
        assertEquals(expected.optString("summary"), actual.optString("summary"))
        assertTrue(actual.optBoolean("replayedHistoricalReceipt"))
        assertFalse(actual.optBoolean("executedThisInvocation", true))
        assertEquals(requestId, actual.optString("originalRequestId"))
    }

    @Test fun completedDeviceRequestRestoresOriginalReceiptAfterPermissionRevoked() = runBlocking {
        val request = "replay-revoked-device-$role"
        val result = JSONObject().put("success", true).put("status", "succeeded")
            .put("summary", "已完成的旧设备读取").toString()
        val execution = JSONObject().put("characterId", role).put("requestId", request)
            .put("tool", "get_battery").put("fingerprint", "get_battery:{}")
            .put("status", "succeeded").put("result", result)
            .put("causeEvidenceId", origin).put("causeEvidenceRevision", 1L)
        context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE).edit()
            .putString("$role:$request", execution.toString()).commit()
        // Simulate the role losing autonomous device access after the effect
        // was committed but before its ToolResult timeline row was restored.
        context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE).edit()
            .putBoolean("$role:device_read", false).commit()
        assertFalse(CapabilityRegistry.allows(context, role,
            requireNotNull(CapabilityRegistry.find("get_battery")), false))
        repeat(2) {
            assertRecoveredResult(result, ToolRouter.execute(context, role, "get_battery",
                JSONObject(), requestId = request, causeEvidenceId = origin), request)
        }
        val receiptId = "tool-$role-$request"
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role, listOf(receiptId)).size)
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-rejected-$role-$request")).isEmpty())
        assertEquals(1, SharedExperienceTimeline.all(role).count { it.id == receiptId })
        // Current permissions still prohibit a NEW request.
        val fresh = "new-denied-device-$role"
        val denied = JSONObject(ToolRouter.execute(context, role, "get_battery",
            JSONObject(), requestId = fresh))
        assertFalse(denied.optBoolean("success"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-rejected-$role-$fresh")).isNotEmpty())
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$fresh")).isEmpty())
    }

    @Test fun retiredToolPreservesHistoricalOutcomeButCannotBeRunAgain() = runBlocking {
        val request = "retired-history-$role"
        val result = JSONObject().put("success", true).put("status", "succeeded")
            .put("summary", "旧版本真实保存的日记回执").toString()
        val execution = JSONObject().put("characterId", role).put("requestId", request)
            .put("tool", "write_journal").put("fingerprint", "write_journal:{}")
            .put("status", "succeeded").put("result", result)
        context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE).edit()
            .putString("$role:$request", execution.toString()).commit()
        assertTrue(requireNotNull(CapabilityRegistry.find("write_journal")).retired)
        assertRecoveredResult(result, ToolRouter.execute(context, role, "write_journal",
            JSONObject(), requestId = request), request)
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isNotEmpty())
        val fresh = "retired-fresh-$role"
        val rejected = JSONObject(ToolRouter.execute(context, role, "write_journal",
            JSONObject(), requestId = fresh))
        assertFalse(rejected.optBoolean("success"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$fresh")).isEmpty())
    }

    @Test fun requestFingerprintAndUnfinishedRetryStillHonorCurrentPolicy() = runBlocking {
        val request = "running-revoked-$role"
        val execution = JSONObject().put("characterId", role).put("requestId", request)
            .put("tool", "get_battery").put("fingerprint", "get_battery:{}")
            .put("status", "running")
        context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE).edit()
            .putString("$role:$request", execution.toString()).commit()
        context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE).edit()
            .putBoolean("$role:device_read", false).commit()
        val denied = JSONObject(ToolRouter.execute(context, role, "get_battery",
            JSONObject(), requestId = request))
        assertFalse(denied.optBoolean("success"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isEmpty())
        // An old ID cannot bypass its immutable tool/args fingerprint.
        val mismatch = JSONObject(ToolRouter.execute(context, role, "get_battery",
            JSONObject().put("different", true), requestId = request, userRequested = true))
        assertFalse(mismatch.optBoolean("success"))
        assertTrue(mismatch.optString("error").contains("参数发生变化"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isEmpty())
    }

    @Test fun staleRequestIdRejectionLeavesIndependentDurableEvidence() = runBlocking {
        val request = "stale-request-id-$role"
        val cached = JSONObject().put("characterId", role).put("requestId", request)
            .put("tool", "get_battery").put("fingerprint", "get_battery:{}")
            .put("status", "succeeded")
            .put("result", JSONObject().put("success", true).put("status", "succeeded")
                .put("summary", "此前已读取过").toString())
        context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE).edit()
            .putString("$role:$request", cached.toString()).commit()
        val wrong = JSONObject(ToolRouter.execute(context, role, "get_battery",
            JSONObject().put("changed", true), requestId = request, userRequested = true,
            causeEvidenceId = origin))
        assertFalse(wrong.optBoolean("success"))
        assertEquals("waiting_user", wrong.optString("status"))
        val rejection = SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-rejected-$role-$request")).single()
        assertEquals(EventEvidenceKind.ToolResult, rejection.evidenceKind)
        assertTrue(rejection.content.contains("参数发生变化"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isEmpty())
        assertEquals(cached.toString(), context.getSharedPreferences(
            "lulu_tool_executions", Context.MODE_PRIVATE).getString("$role:$request", ""))
        assertTrue(SharedExperienceTimeline.eventsByIds("another-role",
            listOf("tool-rejected-$role-$request")).isEmpty())
    }

    @Test fun completedToolRequestCannotBeReattributedToAnotherInputOnReplay() = runBlocking {
        val request = "source-bound-replay-$role"
        val otherSource = "other-source-$role"
        SharedExperienceTimeline.record(otherSource, role, "私聊", "主人",
            "这是一条不同的真实输入", now, triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val result = JSONObject().put("success", true).put("status", "succeeded")
            .put("summary", "已经发生过的一次读取").toString()
        val execution = JSONObject().put("characterId", role).put("requestId", request)
            .put("tool", "get_battery").put("fingerprint", "get_battery:{}")
            .put("status", "succeeded").put("result", result)
            .put("causeEvidenceId", origin).put("causeEvidenceRevision", 1L)
        context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE).edit()
            .putString("$role:$request", execution.toString()).commit()
        val wrong = JSONObject(ToolRouter.execute(context, role, "get_battery",
            JSONObject(), requestId = request, causeEvidenceId = otherSource))
        assertFalse(wrong.optBoolean("success"))
        assertEquals("waiting_user", wrong.optString("status"))
        assertTrue(wrong.optString("error").contains("原始依据"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isEmpty())
        // A missing source is not permission to attach this old result to a
        // fresh turn, even when its tool and JSON parameters are identical.
        val missing = JSONObject(ToolRouter.execute(context, role, "get_battery",
            JSONObject(), requestId = request))
        assertFalse(missing.optBoolean("success"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isEmpty())
        assertRecoveredResult(result, ToolRouter.execute(context, role, "get_battery",
            JSONObject(), requestId = request, causeEvidenceId = origin), request)
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).size)
    }

    @Test fun aRealPublishedMomentIsNeverReplayedForAnotherTurnWithTheSameRequestId() = runBlocking {
        val otherSource = "different-chat-$role"
        SharedExperienceTimeline.record(otherSource, role, "私聊", "主人",
            "后来的另一轮话", now, triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val request = "published-once-$role"
        val args = JSONObject().put("text", "今天我确实想分享这段自己读过的材料。")
        val before = MomentsStore.posts.value.count { it.authorCharacterId == role }
        val first = JSONObject(ToolRouter.execute(context, role, "publish_moment",
            args, requestId = request, causeEvidenceId = origin))
        assertTrue(first.toString(), first.optBoolean("success"))
        assertEquals(before + 1, MomentsStore.posts.value.count { it.authorCharacterId == role })
        val second = JSONObject(ToolRouter.execute(context, role, "publish_moment",
            args, requestId = request, causeEvidenceId = otherSource))
        assertFalse(second.optBoolean("success"))
        assertEquals("waiting_user", second.optString("status"))
        assertEquals(before + 1, MomentsStore.posts.value.count { it.authorCharacterId == role })
        assertRecoveredResult(first.toString(), ToolRouter.execute(context, role, "publish_moment",
            args, requestId = request, causeEvidenceId = origin), request)
        assertEquals(before + 1, MomentsStore.posts.value.count { it.authorCharacterId == role })
        val receipt = SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).single()
        assertEquals(origin, JSONObject(receipt.content).optString("causeEvidenceId"))
    }

    @Test fun editedOrWithdrawnSourceCannotResumeUnfinishedRetrySafeRequest() = runBlocking {
        val request = "edited-running-$role"
        val execution = JSONObject().put("characterId", role).put("requestId", request)
            .put("tool", "get_battery").put("fingerprint", "get_battery:{}")
            .put("status", "running")
            .put("causeEvidenceId", origin).put("causeEvidenceRevision", 1L)
        context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE).edit()
            .putString("$role:$request", execution.toString()).commit()
        val original = SharedExperienceTimeline.eventsByIds(role, listOf(origin)).single()
        SharedExperienceTimeline.record(origin, role, original.channel, original.speaker,
            "原来的材料已被更正，不能再照旧执行", original.occurredAt,
            triggerExtraction = false, source = original.source,
            evidenceKind = original.evidenceKind)
        assertEquals(2L, SharedExperienceTimeline.eventsByIds(role, listOf(origin)).single().revision)
        val stale = JSONObject(ToolRouter.execute(context, role, "get_battery",
            JSONObject(), requestId = request, causeEvidenceId = origin))
        assertFalse(stale.optBoolean("success"))
        assertEquals("waiting_user", stale.optString("status"))
        assertTrue(stale.optString("error").contains("已编辑或撤回"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isEmpty())
        SharedExperienceTimeline.deleteEvent(origin)
        val withdrawn = JSONObject(ToolRouter.execute(context, role, "get_battery",
            JSONObject(), requestId = request, causeEvidenceId = origin))
        assertFalse(withdrawn.optBoolean("success"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isEmpty())
    }

    @Test fun dueSlotVersionCannotBorrowAnotherSlotsHistoricalToolOutcome() = runBlocking {
        val request = "due-slot-bound-$role"
        val originalDue = now.minusSeconds(120)
        val nextDue = now.plusSeconds(3600)
        val result = JSONObject().put("success", true).put("status", "succeeded")
            .put("summary", "旧时刻已确认的结果").toString()
        val execution = JSONObject().put("characterId", role).put("requestId", request)
            .put("tool", "write_journal").put("fingerprint", "write_journal:{}")
            .put("status", "succeeded").put("result", result)
            .put("causeEvidenceId", origin).put("causeEvidenceRevision", 1L)
            .put("expectedPlanDueAt", originalDue.toString())
        context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE).edit()
            .putString("$role:$request", execution.toString()).commit()
        val stale = JSONObject(ToolRouter.execute(context, role, "write_journal",
            JSONObject(), requestId = request, causeEvidenceId = origin,
            expectedPlanDueAt = nextDue))
        assertFalse(stale.optBoolean("success"))
        assertTrue(stale.optString("error").contains("日程时间版本"))
        assertTrue(SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).isEmpty())
        // Retirement of the tool does not erase the correctly scoped past.
        assertRecoveredResult(result, ToolRouter.execute(context, role, "write_journal",
            JSONObject(), requestId = request, causeEvidenceId = origin,
            expectedPlanDueAt = originalDue), request)
        assertEquals(1, SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$request")).size)
    }
}
