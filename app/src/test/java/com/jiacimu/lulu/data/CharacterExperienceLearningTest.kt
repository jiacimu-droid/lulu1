package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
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
class CharacterExperienceLearningTest {
    private lateinit var context: Context
    private lateinit var role: String
    private val now = Instant.parse("2026-10-10T10:00:00Z")

    @Before fun start() {
        MemoryTestEnvironment.release()
        context = RuntimeEnvironment.getApplication()
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        MigratedDomainStores.initialize(context)
        CharacterIdentityStore.initialize(context)
        DigitalLifeProfileStore.initialize(context)
        role = MigratedDomainStores.characters.create("日常经验测试").characterId
        CharacterLearningLedger.initialize(context)
        user("wake", "午睡刚醒，还是有些困，放首歌吧", 0)
    }

    @After fun finish() { MemoryTestEnvironment.release() }

    private fun user(id: String, text: String, seconds: Long, owner: String = role) {
        SharedExperienceTimeline.record(id, owner, "私聊", "用户", text, now.plusSeconds(seconds),
            triggerExtraction = false, source = "message", evidenceKind = EventEvidenceKind.UserStatement)
    }

    private fun tool(id: String, status: String = "succeeded", success: Boolean = true,
        seconds: Long = 10, cause: String = "wake", tool: String = "control_music",
        application: JSONObject? = null): SharedTimelineEvent {
        val body = JSONObject().put("tool", tool).put("status", status).put("causeEvidenceId", cause)
            .put("reason", "尝试帮助她醒后清醒一点").put("learningApplication", application)
            .put("result", JSONObject().put("success", success)
                .put("summary", if (success) "播放器实际开始播放" else "没有确认播放变化").toString())
        SharedExperienceTimeline.record(id, role, "实际工具执行", "执行器", body.toString(),
            now.plusSeconds(seconds), triggerExtraction = false, source = "tool-router",
            evidenceKind = EventEvidenceKind.ToolResult)
        return CharacterActionEvidence.resolve(role, id)!!
    }

    private fun experience(action: String = "music") = JSONObject()
        .put("topic", "醒后音乐").put("situationEvidenceId", "wake").put("actionEvidenceId", action)
        .put("understanding", "午睡醒来仍困时，可以考虑用她愿意听的音乐帮助过渡")
        .put("applicableWhen", "午睡醒来仍困，需要清醒时")
        .put("avoidWhen", "仍想睡、正在安静学习或明确不想听歌时不使用")
        .put("uncertainty", "一次请求不代表每次都需要，也还不知道清醒效果")

    private fun apply(from: String) = JSONObject().put("sourceEvidenceId", from)
        .put("howApplied", "结合这次实际情境尝试复用醒后音乐经验")

    private fun method(id: String) = JSONObject().put("actionEvidenceId", id)
        .put("topic", "动手体验").put("methodImpression", "这种方法让我自己能决定接下来做什么")
        .put("applicableWhen", "有新的线索想自己跟进时")
        .put("avoidWhen", "当次条件和上次不一样时先核实")

    private fun nav(id: String, seconds: Long, verified: Boolean = true,
        allStepsChanged: Boolean = true) {
        val labels = JSONArray(listOf("发现", "朋友圈"))
        val args = JSONObject().put("action", "launch").put("packageName", "com.tencent.mm")
            .put("navigationLabels", labels)
        val steps = JSONArray(listOf("发现", "朋友圈").map {
            JSONObject().put("label", it).put("accepted", true).put("uiChanged", allStepsChanged)
        })
        val result = JSONObject().put("success", verified).put("status", if (verified) "observed" else "unverified")
            .put("mode", "independent_virtual_display").put("packageName", "com.tencent.mm")
            .put("targetWindowVerified", true).put("navigationCompleted", verified).put("navigationSteps", steps)
        val body = JSONObject().put("tool", "background_phone").put("fingerprint", "background_phone:$args")
            .put("status", result.getString("status")).put("result", result.toString())
        SharedExperienceTimeline.record(id, role, "实际工具执行", "执行器", body.toString(),
            now.plusSeconds(seconds), triggerExtraction = false, source = "tool-router",
            evidenceKind = EventEvidenceKind.ToolResult)
    }

    @Test fun interactionReflectionWithoutToolReceiptIsVisibleAndRevocable() {
        user("correction", "你午睡监督不到位，只是口头提醒", 15)
        val proposal = JSONObject().put("experienceType", "interaction")
            .put("feedbackEvidenceId", "correction").put("feedbackQuote", "只是口头提醒")
            .put("topic", "午睡监督").put("understanding", "应确认目标进度而不是只发提醒")
            .put("applicableWhen", "午睡监督").put("avoidWhen", "用户停止监督时")
        CharacterLearningLedger.observeInteraction(role, proposal, null, null, listOf("wake"))
        assertFalse(CharacterLearningLedger.listInsights(role).any { it.sourceEvidenceId == "correction" })
        assertFalse(CharacterLearningLedger.recordExperience(role, JSONObject(proposal.toString()).put("feedbackQuote", "不存在")))
        assertFalse(CharacterLearningLedger.recordExperience("another-role", proposal))
        CharacterLearningLedger.observeInteraction(role, proposal, null, null, listOf("correction"))
        val row = CharacterLearningLedger.listInsights(role).single { it.sourceEvidenceId == "correction" }
        assertTrue(row.interactionReflection)
        assertEquals("只是口头提醒", row.sourceExcerpt)
        assertTrue(CharacterLearningLedger.context(role, "午睡监督").contains("应确认目标进度"))
        assertTrue(CharacterLearningLedger.decisionInteractionCues(role, "午睡监督").contains("应确认目标进度"))
        assertFalse(CharacterLearningLedger.recordExperience(role, proposal))
        SharedExperienceTimeline.deleteEvent("correction")
        assertFalse(CharacterLearningLedger.listInsights(role).any { it.sourceEvidenceId == "correction" })
        assertFalse(CharacterLearningLedger.decisionInteractionCues(role, "午睡监督").contains("应确认目标进度"))
    }

    @Test fun privateMethodProjectionFiltersAndDoesNotConsumeHiddenReceipts() {
        val oldMusic = tool("old-music", seconds = 10)
        val newMusic = tool("new-music", seconds = 11)
        val game = tool("game", seconds = 12, tool = "play_solo_game")
        val song = tool("song", seconds = 13, tool = "sing_song")
        val all = listOf(oldMusic, newMusic, game, song)
        val visible = CharacterExperienceLearning.selectPrivateMethodReviews(
            all + newMusic, setOf("control_music", "play_solo_game"))
        assertEquals(listOf("game", "new-music"), visible.map { it.id })
        val view = CharacterExperienceLearning.reviewContext(visible)
        assertTrue(view.contains("actionEvidenceId=game"))
        assertTrue(view.contains("actionEvidenceId=new-music"))
        assertFalse(view.contains("actionEvidenceId=old-music"))
        assertFalse(view.contains("actionEvidenceId=song"))
        assertTrue(CharacterExperienceLearning.selectPrivateMethodReviews(all, emptySet()).isEmpty())
        CharacterExperienceLearning.reviewMethods(context, role, null, visible)
        val pending = CharacterExperienceLearning.pendingMethods(context, role, now.plusSeconds(60))
        assertEquals(setOf("old-music", "song"), pending.map { it.id }.toSet())
    }

    @Test fun privateExperienceBudgetIsGlobalAndLeavesOtherLearnedMethodsIntact() {
        val music = tool("music-private", seconds = 10)
        val game = tool("game-private", seconds = 11, tool = "play_solo_game")
        val song = tool("song-private", seconds = 12, tool = "sing_song")
        val duplicate = tool("newer-music-private", seconds = 13)
        val all = listOf(music, game, song, duplicate)
        CharacterExperienceLearning.reviewMethods(context, role,
            JSONArray(all.map { method(it.id) }), all)
        val selected = setOf("control_music", "play_solo_game", "sing_song")
        val limited = CharacterLearningLedger.selectedMethodContext(role, selected, maxEntries = 2)
        assertEquals(2, limited.lineSequence().count { it.startsWith("- ") })
        assertTrue(limited.contains("经验ID=newer-music-private"))
        assertFalse(limited.contains("经验ID=music-private"))
        val full = CharacterLearningLedger.selectedMethodContext(role, selected)
        assertEquals(3, full.lineSequence().count { it.startsWith("- ") })
        val onlyGame = CharacterLearningLedger.selectedMethodContext(role, setOf("play_solo_game"), maxEntries = 2)
        assertTrue(onlyGame.contains("经验ID=game-private"))
        assertFalse(onlyGame.contains("control_music"))
        assertFalse(onlyGame.contains("sing_song"))
    }

    @Test fun focusedToolsHaveIndependentExperienceBudgetAndKeepDistinctSituations() {
        val focused = (1..6).map { tool("focused-music-$it", seconds = 10L + it) }
        val others = listOf(
            tool("candidate-game", seconds = 30, tool = "play_solo_game"),
            tool("candidate-song", seconds = 31, tool = "sing_song"),
            tool("candidate-book", seconds = 32, tool = "read_book"),
        )
        val all = focused + others
        CharacterExperienceLearning.reviewMethods(context, role, JSONArray(all.mapIndexed { i, event ->
            method(event.id)
                .put("methodImpression", if (i < 4) "适用情境不同的音乐经验 ${i + 1}" else "重复认识")
                .put("applicableWhen", if (i < 4) "音乐情境 ${i + 1}" else "同一情境")
        }), all)
        val allowed = setOf("control_music", "play_solo_game", "sing_song", "read_book")
        val rendered = CharacterLearningLedger.selectedMethodContext(role, allowed,
            maxEntries = 2, focusedTools = setOf("control_music"))
        // Six source records form five distinct conclusions, not four raw rows.
        assertEquals(7, rendered.lineSequence().count { it.startsWith("- ") })
        assertEquals(5, rendered.lineSequence().count { it.startsWith("- control_music ") })
        assertTrue(rendered.contains("经验ID=focused-music-6"))
        assertTrue(rendered.contains("同类来源=2条"))
        assertTrue(rendered.contains("focused-music-5"))
        assertTrue(rendered.contains("经验ID=focused-music-1"))
        assertTrue(rendered.contains("经验ID=focused-music-4"))
        val filtered = CharacterLearningLedger.selectedMethodContext(role, allowed - "control_music",
            maxEntries = 2, focusedTools = setOf("control_music"))
        assertEquals(2, filtered.lineSequence().count { it.startsWith("- ") })
        assertFalse(filtered.contains("focused-music"))
        val excluded = CharacterLearningLedger.selectedMethodContext(role, allowed,
            excluded = setOf("focused-music-6"), maxEntries = 2, focusedTools = setOf("control_music"))
        assertFalse(excluded.contains("经验ID=focused-music-6"))
        assertTrue(excluded.contains("经验ID=focused-music-5"))
    }

    @Test fun consolidatedExperiencePreservesConditionsAndInvalidatesWhenSourceIsWithdrawn() {
        val first = tool("summary-music-1", seconds = 10)
        val second = tool("summary-music-2", status = "failed", success = false, seconds = 11)
        val all = listOf(first, second)
        CharacterExperienceLearning.reviewMethods(context, role, JSONArray(listOf(
            method(first.id).put("methodImpression", "午睡后可以试放音乐").put("applicableWhen", "已经醒来"),
            method(second.id).put("methodImpression", "播放器未能启动").put("avoidWhen", "播放器不可用")
        )), all)
        val offered = CharacterLearningLedger.methodConsolidationBatch(role)
        assertEquals(setOf(first.id, second.id), offered.map { it.id }.toSet())
        val proposal = JSONObject().put("tool", "control_music")
            .put("sourceExperienceIds", JSONArray(listOf(first.id, second.id)))
            .put("summary", "综合：午睡后可尝试音乐；若播放器不可用则不能认为已经播放。")
        assertFalse(CharacterLearningLedger.recordMethodConsolidation("other-role", proposal, offered))
        assertFalse(CharacterLearningLedger.recordMethodConsolidation(role, JSONObject(proposal.toString())
            .put("sourceExperienceIds", JSONArray(listOf(first.id, "invented"))), offered))
        assertTrue(CharacterLearningLedger.recordMethodConsolidation(role, proposal, offered))
        fun render(excluded: Set<String> = emptySet()) =
            CharacterLearningLedger.selectedMethodContext(role, setOf("control_music"),
                excluded = excluded, maxEntries = 2, focusedTools = setOf("control_music"))
        val summary = render()
        assertTrue(summary.contains("综合认识=综合："))
        assertTrue(summary.contains("已经醒来"))
        assertTrue(summary.contains("播放器不可用"))
        assertTrue(summary.contains("执行失败"))
        assertTrue(summary.contains(first.id))
        assertTrue(summary.contains(second.id))
        assertEquals(2, CharacterLearningLedger.listInsights(role).size)
        assertTrue(CharacterLearningLedger.methodConsolidationBatch(role).isEmpty())
        assertFalse(render(setOf(first.id)).contains("综合认识="))
        assertTrue(render(setOf(first.id)).contains(second.id))
        SharedExperienceTimeline.deleteEvent(second.id)
        assertFalse(render().contains("综合认识="))
        assertTrue(render().contains(first.id))
        assertFalse(render().contains(second.id))
        assertFalse(CharacterLearningLedger.recordMethodConsolidation(role, proposal, offered))
    }

    @Test fun newInsightCanExtendExistingSynthesisWithoutDroppingItsSources() {
        val first = tool("merge-a", seconds = 10)
        val second = tool("merge-b", seconds = 11)
        val all = listOf(first, second)
        CharacterExperienceLearning.reviewMethods(context, role,
            JSONArray(all.map { method(it.id) }), all)
        fun proposal(ids: List<String>) = JSONObject().put("tool", "control_music")
            .put("sourceExperienceIds", JSONArray(ids))
            .put("summary", "归纳已有音乐操作经验，效果仍应按当下的真实回执判断。")
        assertTrue(CharacterLearningLedger.recordMethodConsolidation(role,
            proposal(all.map { it.id }), CharacterLearningLedger.methodConsolidationBatch(role)))
        val newer = tool("merge-c", seconds = 12)
        CharacterExperienceLearning.reviewMethods(context, role,
            JSONArray(listOf(method(newer.id).put("applicableWhen", "醒后想继续听音乐"))), listOf(newer))
        val batch = CharacterLearningLedger.methodConsolidationBatch(role)
        assertEquals(setOf(first.id, second.id, newer.id), batch.map { it.id }.toSet())
        assertFalse(CharacterLearningLedger.recordMethodConsolidation(role,
            proposal(listOf(first.id, newer.id)), batch))
        assertTrue(CharacterLearningLedger.recordMethodConsolidation(role,
            proposal(listOf(first.id, second.id, newer.id)), batch))
        val rendered = CharacterLearningLedger.selectedMethodContext(role, setOf("control_music"),
            maxEntries = 2, focusedTools = setOf("control_music"))
        assertEquals(1, rendered.lineSequence().count { it.startsWith("- control_music ") })
        assertTrue(rendered.contains("醒后想继续听音乐"))
        assertTrue(listOf(first.id, second.id, newer.id).all(rendered::contains))
        assertTrue(CharacterLearningLedger.methodConsolidationBatch(role).isEmpty())
    }

    @Test fun olderVerifiedNavigationSurvivesUnrelatedToolTrafficButNotRetractionOrNewFailure() {
        nav("old-path", 10)
        repeat(70) { tool("unrelated-$it", seconds = 20L + it) }
        val recalled = CharacterExperienceLearning.recentContext(role)
        assertTrue(recalled.contains("证据ID=old-path"))
        assertTrue(recalled.contains("navigationLabels=[\"发现\",\"朋友圈\"]"))
        assertFalse(CharacterExperienceLearning.recentContext(role, setOf("old-path")).contains("证据ID=old-path"))
        assertFalse(CharacterExperienceLearning.recentContext("another-role").contains("证据ID=old-path"))
        nav("new-failure", 100, verified = false)
        assertFalse(CharacterExperienceLearning.recentContext(role).contains("证据ID=old-path"))
        nav("new-unverified-step", 101, allStepsChanged = false)
        assertFalse(CharacterExperienceLearning.recentContext(role).contains("证据ID=new-unverified-step"))
        nav("fresh-path", 102)
        assertTrue(CharacterExperienceLearning.recentContext(role).contains("证据ID=fresh-path"))
        SharedExperienceTimeline.deleteEvent("fresh-path")
        assertFalse(CharacterExperienceLearning.recentContext(role).contains("证据ID=fresh-path"))
    }

    @Test fun workshopExperienceFollowsCurrentReceiptAndCanBeRevised() {
        CharacterLifeStore.initialize(context)
        val created = Instant.now()
        fun failedMusic(id: String, action: String, seconds: Long, owner: String = role): SharedTimelineEvent {
            val args = JSONObject().put("action", action)
            val body = JSONObject().put("tool", "control_music").put("status", "failed")
                .put("fingerprint", "control_music:$args")
                .put("result", JSONObject().put("success", false).put("error", "播放器没有响应").toString())
            SharedExperienceTimeline.record(id, owner, "实际工具执行", "执行器", body.toString(),
                created.plusSeconds(seconds), triggerExtraction = false, source = "tool-router",
                evidenceKind = EventEvidenceKind.ToolResult)
            return CharacterActionEvidence.resolve(owner, id)!!
        }
        fun saveRule(source: SharedTimelineEvent, advice: String, revises: String = ""): JSONObject =
            CharacterLifeStore.executeWorkshop(role, JSONObject().put("op", "rule_create")
                .put("sourceEvidenceId", source.id).put("advice", advice).put("revisesRuleId", revises))
        fun render(vararg events: SharedTimelineEvent) = CharacterPerceptionContext.render(role, events.toList())

        val original = failedMusic("workshop-original", "play", -20)
        val newerSource = failedMusic("workshop-revised", "play", -10)
        val hint = "重试播放前先确认播放器"
        val createdRule = saveRule(original, hint)
        val rule = createdRule.getString("id")
        assertEquals(original.id,createdRule.getString("learningEvidenceId"))
        assertEquals(hint,CharacterLearningLedger.applicableExperienceInsight(role,original.id))
        val storedRules = CharacterLifeStore.state(role).getJSONArray("workshopRules")
        val storedRule = (0 until storedRules.length()).map { storedRules.getJSONObject(it) }
            .first { it.optString("id")==rule }
        assertFalse(storedRule.has("advice"))
        assertEquals(original.id,storedRule.getString("learningEvidenceId"))
        val otherRole = MigratedDomainStores.characters.create("另一个角色").characterId
        val same = failedMusic("workshop-same", "play", 300)
        val wrongOp = failedMusic("workshop-pause", "pause", 300)
        val foreign = failedMusic("workshop-foreign", "play", 300, otherRole)
        assertFalse(render(original, wrongOp, foreign).contains(hint))
        assertTrue(render(same).contains(hint))
        assertFalse(render(same.copy(revision = same.revision + 1)).contains(hint))

        val replacement = "确认播放器已切回可播放状态"
        saveRule(newerSource, replacement, rule)
        // The old circuit AND its underlying insight must be superseded;
        // otherwise ordinary recall/Decision still receive conflicting advice.
        assertNull(CharacterLearningLedger.applicableExperienceInsight(role,original.id))
        assertEquals(replacement,CharacterLearningLedger.applicableExperienceInsight(role,newerSource.id))
        assertFalse(CharacterLearningLedger.listInsights(role).any { it.sourceEvidenceId == original.id })
        assertFalse(CharacterLearningLedger.decisionMethodCues(role,setOf("control_music")).contains(hint))
        assertFalse(render(same).contains(hint))
        assertTrue(render(same).contains(replacement))
        SharedExperienceTimeline.deleteEvent(newerSource.id)
        assertFalse(render(same).contains(replacement))
    }

    @Test fun pageGraphCompilesSeparateVerifiedAttemptsForSameOwnerAndWithdrawsInvalidEdges() {
        val a = "a".repeat(24)
        val b = "b".repeat(24)
        val c = "c".repeat(24)
        val pkg = "com.tencent.mm"
        fun edge(id: String, seconds: Long, from: String, to: String, label: String,
            success: Boolean, passive: Boolean = false) {
            val args = JSONObject().put("action", if (passive) "tap_element" else "navigate")
                .put("packageName", pkg)
            if (!passive) args.put("navigationLabels", JSONArray(listOf(label)))
            val step = JSONObject().put("label", label).put("fromPage", from).put("toPage", to)
                .put("accepted", success).put("uiChanged", success)
            val result = JSONObject().put("success", success)
                .put("status", if (success) "observed" else "unverified")
                .put("mode", "independent_virtual_display").put("packageName", pkg)
                .put("targetWindowVerified", true).put("navigationLearned", passive)
                .put("navigationCompleted", success).put("navigationSteps", JSONArray(listOf(step)))
            val payload = JSONObject().put("tool", "background_phone").put("fingerprint", "background_phone:$args")
                .put("status", result.getString("status")).put("result", result.toString())
            SharedExperienceTimeline.record(id, role, "实际工具执行", "执行器", payload.toString(),
                now.plusSeconds(seconds), triggerExtraction = false, source = "tool-router",
                evidenceKind = EventEvidenceKind.ToolResult)
        }
        edge("graph-first", 10, a, b, "发现", true, passive = true)
        edge("graph-second", 20, b, c, "朋友圈", true)
        val hints = CharacterExperienceLearning.navigationHints(role, pkg, a)
        assertTrue(hints.contains("发现 → 朋友圈"))
        assertTrue(hints.contains("navigationPageKeys"))
        assertTrue(hints.contains("graph-first") && hints.contains("graph-second"))
        assertTrue(CharacterExperienceLearning.navigationHints("another-role", pkg, a).isEmpty())
        assertTrue(CharacterExperienceLearning.navigationHints(role, "com.other.app", a).isEmpty())
        assertFalse(CharacterExperienceLearning.navigationHints(role, pkg, a, setOf("graph-second"))
            .contains("朋友圈"))
        edge("graph-failure", 30, b, "", "朋友圈", false)
        assertFalse(CharacterExperienceLearning.navigationHints(role, pkg, a).contains("朋友圈"))
        SharedExperienceTimeline.deleteEvent("graph-first")
        assertTrue(CharacterExperienceLearning.navigationHints(role, pkg, a).isEmpty())
    }

    @Test fun distinctToolMethodsRemainAvailableAfterTheirRecentReceiptsAgeOut() {
        val music = tool("music-method", tool = "control_music")
        val game = tool("game-method", seconds = 11, tool = "play_solo_game")
        val song = tool("song-method", seconds = 12, tool = "sing_song")
        val offered = listOf(music, game, song)
        CharacterExperienceLearning.reviewMethods(context, role,
            JSONArray(offered.map { method(it.id) }), offered)
        val recalled = CharacterLearningLedger.context(role, "完全无关的话题")
        assertTrue(recalled.contains("music-method"))
        assertTrue(recalled.contains("game-method"))
        assertTrue(recalled.contains("song-method"))
    }

    @Test fun allActiveRegisteredToolsShareTheSameReviewPath() {
        val registry = CapabilityRegistry.device + CapabilityRegistry.application + CapabilityRegistry.external
        val tools = registry.filterNot { it.retired }
        val expected = tools.mapIndexed { index, capability ->
            tool("registered-$index", seconds = 10L + index, tool = capability.name).id
        }.toSet()
        tool("retired", tool = "write_journal")
        tool("unknown", tool = "invented_tool")
        tool("pending", status = "pending")
        val reviewed = mutableSetOf<String>()
        val then = now.plusSeconds(1000)
        repeat(tools.size / 6 + 2) {
            val offered = CharacterExperienceLearning.pendingMethods(context, role, then)
            if (offered.isNotEmpty()) {
                assertTrue(offered.all { reviewed.add(it.id) })
                val notes = JSONArray(offered.map { method(it.id) })
                CharacterExperienceLearning.reviewMethods(context, role, notes, offered)
            }
        }
        assertEquals(expected, reviewed)
        assertEquals(expected, CharacterLearningLedger.listInsights(role).map { it.sourceEvidenceId }.toSet())
    }

    @Test fun receiptKeysetSeeksForwardWithoutSkippingTiedTimestamps() {
        val first = tool("a", seconds = 10)
        val second = tool("b", seconds = 10)
        val third = tool("c", seconds = 11)
        val future = now.plusSeconds(60)
        val sources = CharacterExperienceLearning.receiptSources
        val page = SharedExperienceTimeline.perceptionKeyPage(role, future, limit = 1, sources = sources)
        assertEquals(listOf(first.id), page.map { it.id })
        val next = SharedExperienceTimeline.perceptionKeyPage(role, future, page.single(), limit = 2, sources = sources)
        assertEquals(listOf(second.id, third.id), next.map { it.id })
        assertTrue(SharedExperienceTimeline.perceptionKeyPage(role, future, next.last(), sources = sources).isEmpty())
    }

    @Test fun structuredOnlyResultsReachTheNextDecisionWithoutRepublishingPrivatePayloads() {
        val result = JSONObject().put("success", true).put("count", 1)
            .put("notifications", "这条具体通知不进入通用经验提示")
        val body = JSONObject().put("tool", "read_recent_notifications")
            .put("status", "succeeded").put("result", result)
        SharedExperienceTimeline.record("notice-tool", role, "实际工具执行", "执行器", body.toString(),
            now.plusSeconds(10), source = "tool-router", triggerExtraction = false,
            evidenceKind = EventEvidenceKind.ToolResult)
        val offered = CharacterExperienceLearning.pendingMethods(context, role, now.plusSeconds(60))
        val prompt = CharacterExperienceLearning.reviewContext(offered)
        assertTrue(prompt.contains("返回条数=1"))
        assertTrue(prompt.contains("返回字段：notifications"))
        assertFalse(prompt.contains("这条具体通知不进入通用经验提示"))
    }

    @Test fun rareOldAttemptIsOfferedAfterUnrelatedConversationAndReviewPreservesPriorLearning() {
        val singing = tool("song", tool = "sing_song")
        tool("a-game", seconds = 11, tool = "play_solo_game")
        repeat(100) { index -> user("later-$index", "后来聊起另一件事", 100L + index) }
        val future = now.plusSeconds(300)
        val offered = CharacterExperienceLearning.pendingMethods(context, role, future)
        assertEquals(listOf("song", "a-game"), offered.map { it.id })
        assertTrue(CharacterExperienceLearning.recentContext(role).contains("actionEvidenceId=song"))
        assertFalse(CharacterExperienceLearning.recentContext(role, setOf("wake")).contains("actionEvidenceId=song"))

        assertTrue(CharacterLearningLedger.recordExperience(role, experience("song")))
        CharacterExperienceLearning.reviewMethods(context, role, JSONArray(listOf(method("song"))), listOf(singing))
        assertEquals("午睡醒来仍困时，可以考虑用她愿意听的音乐帮助过渡",
            CharacterLearningLedger.listInsights(role).single().understanding)
        assertTrue(CharacterLearningLedger.context(role, "线索想自己跟进").contains("这种方法让我自己能决定"))
        assertEquals(listOf("a-game"),
            CharacterExperienceLearning.pendingMethods(context, role, future).map { it.id })
        assertFalse(PerceptionStimulusLedger.peekSeen(context, role, singing.id, singing.revision))
        CharacterExperienceLearning.reviewMethods(context, role, null, offered.takeLast(1))
        assertTrue(CharacterExperienceLearning.pendingMethods(context, role, future).isEmpty())
        assertFalse(CharacterLearningLedger.hasInsight(role, "a-game"))
    }

    @Test fun reviewingChecksOwnerAndRevisionAndDoesNotTurnDeferredWorkIntoSuccess() {
        val refused = tool("denied", "denied", false, tool = "send_character_message")
        tool("tool-$role-job", "pending", tool = "cloud_task")
        val completion = "cloud-job-$role"
        val cloudResult = JSONObject().put("characterId", role).put("requestId", "job")
            .put("status", "succeeded").put("result", JSONObject().put("file", "report.docx"))
        SharedExperienceTimeline.record(completion, role, "云端任务", "任务服务", cloudResult.toString(),
            now.plusSeconds(20), taskId = "job", triggerExtraction = false,
            source = "cloud-service", evidenceKind = EventEvidenceKind.ToolResult)
        val offered = CharacterExperienceLearning.pendingMethods(context, role, now.plusSeconds(100))
        assertEquals(listOf("denied", completion), offered.map { it.id })
        assertFalse(CharacterExperienceLearning.receipt(refused)!!.success)
        assertTrue(CharacterExperienceLearning.receipt(offered.last())!!.success)
        CharacterExperienceLearning.reviewMethods(context, "other", JSONArray(listOf(method(completion))), offered)
        assertFalse(CharacterLearningLedger.hasInsight("other", completion))
        SharedExperienceTimeline.deleteEvent("denied")
        CharacterExperienceLearning.reviewMethods(context, role,
            JSONArray(listOf(method("denied"), method(completion))), offered)
        assertFalse(CharacterLearningLedger.hasInsight(role, "denied"))
        assertTrue(CharacterLearningLedger.hasInsight(role, completion))
        SharedExperienceTimeline.deleteEvent("tool-$role-job")
        assertFalse(CharacterLearningLedger.hasInsight(role, completion))
    }

    @Test fun aStopConditionAtTheEndCanRecallAnOlderFailedAttemptWithoutCallingItSuccess() {
        tool("older-failed", "failed", false)
        tool("newer-unrelated", seconds = 20)
        val longCondition = (0 until 140).joinToString("") { (0x5400 + it).toChar().toString() }
        assertTrue(CharacterLearningLedger.recordExperience(role, experience("older-failed")
            .put("applicableWhen", longCondition).put("avoidWhen", "耳机断开时应重新确认播放条件")))
        assertTrue(CharacterLearningLedger.recordExperience(role, experience("newer-unrelated")))
        for (compact in listOf(true, false)) {
            val recalled = CharacterLearningLedger.context(role, "耳机断开", compact)
            assertTrue(recalled.contains("[older-failed]"))
            assertTrue(recalled.lineSequence().any { it.contains("做法=") && it.contains("（failed）") })
            assertTrue(recalled.contains("不适用/停止条件：耳机断开"))
            assertFalse(recalled.contains("[newer-unrelated]"))
            assertFalse(recalled.contains("多个独立行动获正面反馈"))
        }
        SharedExperienceTimeline.deleteEvent("older-failed")
        assertFalse(CharacterLearningLedger.context(role, "耳机断开").contains("[older-failed]"))
    }

    @Test fun aPersonallyValuedMethodCanReturnAfterTheOriginalTopicHasPassed() {
        tool("diary", tool = "read_self_preface", cause = "")
        val note = experience("diary").apply {
            remove("situationEvidenceId")
            put("topic", "理解她")
            put("understanding", "她在文字里描述了当时的感受")
            put("methodImpression", "读她自己写的段落让我留意到谈话时忽略的细节")
            put("applicableWhen", "想了解她看重什么时")
            put("avoidWhen", "她要求这次先别读时")
        }
        CharacterLearningLedger.recordMethod(role, note, listOf("unrelated-receipt"))
        assertFalse(CharacterLearningLedger.hasInsight(role, "diary"))
        CharacterLearningLedger.recordMethod(role, note, listOf("diary"))
        assertTrue(CharacterLearningLedger.hasInsight(role, "diary"))
        tool("later", seconds = 20)
        assertTrue(CharacterLearningLedger.recordExperience(role, experience("later")))
        assertTrue(CharacterLearningLedger.context(role, "醒后音乐").contains(note.getString("methodImpression")))
        assertFalse(CharacterLearningLedger.context(role, "醒后音乐", excludedEvidence = setOf("diary"))
            .contains(note.getString("methodImpression")))
        SharedExperienceTimeline.deleteEvent("diary")
        assertFalse(CharacterLearningLedger.context(role, "醒后音乐").contains(note.getString("methodImpression")))
    }

    @Test fun sameWorldToolHasDistinctLearnableOperationsAndGiftRecipients() {
        fun args(action: String, target: String = "") = JSONObject()
            .put("worldAction", action).put("targetCharacterId", target)
        val visit = CharacterExperienceLearning.operationLabel(args("visit_public_place"), role)
        val self = CharacterExperienceLearning.operationLabel(args("buy_world_item", role), role)
        val gift = CharacterExperienceLearning.operationLabel(args("buy_world_item", "user"), role)
        val friend = CharacterExperienceLearning.operationLabel(args("buy_world_item", "private-friend-id"), role)
        assertEquals(4, listOf(visit, self, gift, friend).map {
            CharacterExperienceLearning.methodKey("digital_world_action", it)
        }.distinct().size)
        assertTrue(gift.contains("recipient=user"))
        assertFalse(friend.contains("private-friend-id"))
        assertEquals(self, CharacterExperienceLearning.operationLabel(args("buy_world_item"), role))
    }

    @Test fun strategyCardsRankVerifiedMethodsAndCountIndependentLowEffectFeedback() {
        fun strategy(action: String, feedback: String, outcome: String, method: String, quote: String) =
            experience(action).put("targetGoal", if (action == "second") "叫起床。" else "叫起床")
                .put("goalOutcome", outcome).put("feedbackEvidenceId", feedback).put("feedbackQuote", quote)
                .put(if (outcome == "helped") "effectiveMethod" else "ineffectiveMethod", method)

        tool("unknown", seconds = 10)
        assertTrue(CharacterLearningLedger.recordExperience(role,
            experience("unknown").put("targetGoal", "叫起床").put("goalOutcome", "helped")
                .put("effectiveMethod", "未知效果的铃声")))
        assertFalse(CharacterLearningLedger.context(role, "叫起床").contains("已验证的目标策略经验"))

        tool("first", seconds = 11)
        tool("second", seconds = 21)
        tool("quick", seconds = 31)
        val ineffective = "光发消息叫了这么久，我还是没醒"
        val effective = "这次放歌我很快就清醒了"
        user("feedback-first", ineffective, 14)
        user("feedback-second", ineffective, 24)
        user("feedback-quick", effective, 34)
        assertTrue(CharacterLearningLedger.recordExperience(role,
            strategy("first", "feedback-first", "unhelpful", "只发消息", ineffective)))
        assertFalse(CharacterLearningLedger.context(role, "叫起床").contains("避坑 只发消息"))
        val first = CharacterLearningLedger.context(role, "叫起床")
        assertTrue(first.contains("本次低效 只发消息"))
        assertTrue(first.contains(ineffective))
        assertTrue(CharacterLearningLedger.decisionCues(role, "叫起床", emptySet()).first.contains(ineffective))
        assertFalse(CharacterLearningLedger.context(role, "观测行星").contains("已验证的目标策略经验"))
        assertTrue(CharacterLearningLedger.recordExperience(role,
            strategy("second", "feedback-second", "unhelpful", "只发消息", ineffective)))
        assertTrue(CharacterLearningLedger.recordExperience(role,
            strategy("quick", "feedback-quick", "helped", "放音乐", effective)))
        val cards = CharacterLearningLedger.context(role, "叫起床")
        assertTrue(cards.contains("已验证的目标策略经验"))
        assertTrue(cards.contains("有效 放音乐"))
        assertTrue(cards.contains("避坑 只发消息（2 次独立反馈"))
        assertTrue(cards.indexOf("有效 放音乐") < cards.indexOf("避坑 只发消息"))
        assertFalse(cards.contains("未知效果的铃声"))
        assertFalse(CharacterLearningLedger.context(role, "叫起床", excludedEvidence = setOf("feedback-quick"))
            .contains("有效 放音乐"))
        SharedExperienceTimeline.deleteEvent("feedback-second")
        assertFalse(CharacterLearningLedger.context(role, "叫起床").contains("避坑 只发消息"))
        assertTrue(CharacterLearningLedger.context(role, "叫起床").contains("本次低效 只发消息"))
        SharedExperienceTimeline.deleteEvent("feedback-first")
        assertFalse(CharacterLearningLedger.context(role, "叫起床").contains("本次低效 只发消息"))
    }

    @Test fun aMergedTurnDoesNotTurnAmbiguousDuplicateFeedbackIntoTwoGrowthVotes() {
        tool("music")
        assertTrue(CharacterLearningLedger.recordExperience(role, experience()))
        val applied = tool("try-music", seconds = 25)
        assertTrue(CharacterLearningLedger.recordApplication(role, apply("music"), applied.id,
            "control_music", true, "开始播放"))
        val quote = "写题时别放歌"
        user("feedback-a", quote, 35)
        user("feedback-b", quote, 36)
        val proposal = JSONObject().put("sourceEvidenceId", "music").put("actionEvidenceId", applied.id)
            .put("quote", quote).put("evaluation", "unhelpful")
        fun progress(excluded: Set<String> = emptySet()) =
            CharacterLearningLedger.applicationProgress(role, setOf("music"), excluded).getValue("music")
        val both = listOf("feedback-a", "feedback-b", "feedback-a")
        CharacterLearningLedger.observeInteraction(role, null, proposal, null, both)
        assertTrue(progress().contains("效果待对方反馈"))
        CharacterLearningLedger.observeInteraction(role, null, proposal.put("feedbackEvidenceId", "feedback-b"), null, both)
        assertTrue(progress().contains("应用证据=try-music"))
        assertTrue(progress().contains("本次不适用"))
        assertTrue(progress().contains("反馈ID=feedback-b；原话=$quote"))
        assertFalse(CharacterLearningLedger.growthTrace(role, sourceEvidenceId = "music").any { it.evidenceId == "feedback-a" })
        assertFalse(progress(setOf("feedback-b")).contains(quote))
        assertTrue(CharacterLearningLedger.applicationProgress(role, setOf("music"), setOf("try-music")).isEmpty())
        SharedExperienceTimeline.deleteEvent("feedback-b")
        assertTrue(progress().contains("效果待对方反馈"))
    }

    @Test fun everydayToolExperienceNeedsNoArticleAndSurvivesRestart() {
        tool("music", status = "verified")
        assertTrue(CharacterLearningLedger.recordExperience(role, experience()))
        assertFalse(CharacterLearningLedger.recordExperience(role, experience()))
        assertEquals(1, CharacterLearningLedger.listInsights(role).size)
        val text = CharacterRuntime.learningContext(role, "午睡醒来仍困")
        assertTrue(text.contains("[music]"))
        assertTrue(text.contains("效果未知") || text.contains("是否有效未知"))
        assertTrue(text.contains("不适用/停止条件"))
        assertFalse(CharacterLearningLedger.isMaterialEvidence(role, "music"))
        CharacterLearningLedger.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CharacterLearningLedger, null)
        CharacterLearningLedger.initialize(context)
        assertTrue(CharacterLearningLedger.hasInsight(role, "music"))
        val row = CharacterRecordProjection.remembered(role, emptyList(),
            CharacterLearningLedger.listInsights(role), emptyList()).single()
        assertTrue(row.insight!!.fromExperience)
        assertEquals(setOf("wake", "music"), row.sourceIds.toSet())
    }

    @Test fun failedOrUnverifiedAttemptCanTeachLimitsWithoutBecomingSuccess() {
        tool("failed", "failed", false)
        assertTrue(CharacterLearningLedger.recordExperience(role, experience("failed")))
        assertFalse(CharacterActionEvidence.supports(CharacterActionEvidence.resolve(role, "failed")!!, "tool"))
        tool("not-yet-observed", "requested_unverified", false, seconds = 11)
        assertTrue(CharacterLearningLedger.recordExperience(role, experience("not-yet-observed")))
        assertTrue(CharacterLearningLedger.context(role, "醒后音乐").contains("requested_unverified"))
        assertFalse(CharacterLearningLedger.context(role, "醒后音乐").contains("多个独立行动获正面反馈"))
    }

    @Test fun pendingRequestsAndModelClaimsCannotBecomeExperienceOrApplication() {
        tool("music")
        assertTrue(CharacterLearningLedger.recordExperience(role, experience()))
        listOf("pending", "requested", "running", "waiting_permission", "waiting_user").forEach { state ->
            val e = tool("pending-$state", state)
            assertFalse(CharacterLearningLedger.recordExperience(role, experience(e.id)))
            assertFalse(CharacterLearningLedger.recordApplication(role, apply("music"), e.id,
                "capture_screen", true, "模型声称看过了"))
        }
        SharedExperienceTimeline.record("claim", role, "私聊", "角色", "音乐已经放了",
            now.plusSeconds(12), triggerExtraction = false, source = "message",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        assertFalse(CharacterLearningLedger.recordExperience(role, experience("claim")))
        assertFalse(CharacterLearningLedger.recordExperience("another-role", experience()))
    }

    @Test fun attributionRequiresTheRealInputAndVerbatimLaterUserFeedback() {
        tool("music")
        user("other-input", "查一下天气", 1)
        assertFalse(CharacterLearningLedger.recordExperience(role,
            experience().put("situationEvidenceId", "other-input")))
        user("helpful", "听了一会儿，现在清醒多啦", 20)
        val note = experience().put("feedbackEvidenceId", "helpful")
            .put("feedbackQuote", "现在清醒多啦")
        assertFalse(CharacterLearningLedger.recordExperience(role,
            JSONObject(note.toString()).put("feedbackQuote", "以后每天都给我放歌")))
        CharacterLearningLedger.observeInteraction(role, note, null, null, listOf("other-input"))
        assertFalse(CharacterLearningLedger.hasInsight(role, "music"))
        CharacterLearningLedger.observeInteraction(role, note, null, null, listOf("helpful"))
        assertTrue(CharacterLearningLedger.context(role, "午睡醒来").contains("现在清醒多啦"))
        SharedExperienceTimeline.deleteEvent("helpful")
        assertFalse(CharacterLearningLedger.hasInsight(role, "music"))
    }

    @Test fun originalNeedCanPrecedeTheLaterExplicitToolRequestInTheSameConversation() {
        user("please-search", "那你查一下嘛", 4)
        tool("searched", seconds = 10, cause = "please-search", tool = "web_search")
        assertTrue(CharacterLearningLedger.recordExperience(role,
            experience("searched").put("understanding", "原先需求需要资料核实，下次可以主动考虑查证")))
        assertTrue(CharacterLearningLedger.listInsights(role).single().sourceIds.contains("please-search"))
    }

    @Test fun editingSourcesWithdrawsExperienceAndNewCounterEvidenceCanReviseIt() {
        tool("music")
        assertTrue(CharacterLearningLedger.recordExperience(role, experience()))
        tool("music-later", seconds = 30)
        user("objection", "这次别放歌，会打断我学习", 40)
        val revised = experience("music-later").put("revisesEvidenceId", "music")
            .put("understanding", "醒后是否放歌要看是否已经开始学习，不能照搬上次")
            .put("feedbackEvidenceId", "objection").put("feedbackQuote", "会打断我学习")
        assertTrue(CharacterLearningLedger.recordExperience(role, revised))
        assertFalse(CharacterLearningLedger.context(role, "午睡醒来").contains("[music]"))
        assertTrue(CharacterLearningLedger.context(role, "午睡醒来").contains("不能照搬上次"))
        SharedExperienceTimeline.deleteEvent("music-later")
        assertTrue(CharacterLearningLedger.hasInsight(role, "music"))
        user("wake", "原始需求已改写", 0)
        assertFalse(CharacterLearningLedger.hasInsight(role, "music"))
    }

    @Test fun onlineFeedbackUsesTheSameLedgerAsPhoneAndCorrectsTheMethod() {
        tool("music")
        CharacterLearningLedger.recordExperience(role, experience())
        val applied = tool("again", seconds = 25)
        assertFalse(CharacterLearningLedger.recordApplication(role, apply("music").put("action", "capture_screen"),
            applied.id, "control_music", true, "不能把音乐成功归功于另一个动作"))
        assertTrue(CharacterLearningLedger.recordApplication(role, apply("music"), applied.id,
            "control_music", true, "真实播放"))
        user("feedback", "今天请让我安静写题", 35)
        val feedback = JSONObject().put("sourceEvidenceId", "music").put("actionEvidenceId", "again")
            .put("evaluation", "unhelpful").put("quote", "请让我安静写题")
        CharacterLearningLedger.observeInteraction(role, null, feedback, null, listOf("feedback"))
        assertTrue(CharacterLearningLedger.context(role, "午睡醒来").contains("下次需调整或放下"))
        SharedExperienceTimeline.deleteEvent("again")
        assertFalse(CharacterLearningLedger.context(role, "午睡醒来").contains("用户真实反馈ID="))
    }

    @Test fun adverseFeedbackChangesBothDecisionPromptsAndSuspendsWorkshopAdvice() {
        tool("music")
        val impression = "醒后可以顺着音乐慢慢清醒"
        assertTrue(CharacterLearningLedger.recordExperience(role, experience().put("methodImpression", impression)))
        val offered = setOf("control_music")
        fun candidates() = CharacterLearningLedger.decisionMethodCues(role, offered)
        assertTrue(candidates().contains(impression))
        assertTrue(candidates().contains("效果未知"))
        val applied = tool("applied-music", seconds = 25)
        assertTrue(CharacterLearningLedger.recordApplication(role, apply("music"), applied.id,
            "control_music", true, "开始播放"))
        user("praise", "这里放轻音乐确实有帮助", 30)
        user("objection", "但今天我在写题，放歌真的打扰我了", 35)
        val feedback = JSONObject().put("sourceEvidenceId", "music").put("actionEvidenceId", applied.id)
        assertTrue(CharacterLearningLedger.recordFeedback(role,
            feedback.put("quote", "确实有帮助").put("evaluation", "helped"), "praise"))
        assertTrue(candidates().contains("曾获明确认可"))
        assertTrue(CharacterLearningLedger.recordFeedback(role,
            feedback.put("quote", "真的打扰我了").put("evaluation", "unhelpful"), "objection"))
        assertTrue(candidates().contains("不适合"))
        assertFalse(candidates().contains(impression))
        assertTrue(CharacterLearningLedger.selectedMethodContext(role, offered).contains("不适合"))
        assertFalse(CharacterLearningLedger.selectedMethodContext(role, offered, setOf("objection")).contains("不适合"))
        assertNull(CharacterLearningLedger.applicableExperienceInsight(role, "music"))
        assertTrue(CharacterLearningLedger.growthTrace(role, sourceEvidenceId = "music").any {
            it.evidenceId == "objection" && it.detail.contains("角色理解为不适合")
        })
        user("objection", "这条反馈已改写", 35)
        assertTrue(candidates().contains("曾获明确认可"))
        assertEquals(impression, CharacterLearningLedger.applicableExperienceInsight(role, "music"))
    }

    @Test fun aFailedApplicationIsVisibleWithoutCountingAsSuccessfulPractice() {
        tool("music")
        assertTrue(CharacterLearningLedger.recordExperience(role,
            experience().put("methodImpression", "曾试着用音乐帮助醒来")))
        val failed = tool("failed-reuse", "failed", false, seconds = 25)
        assertFalse(CharacterLearningLedger.recordApplication(role, apply("music"),
            failed.id, "capture_screen", false, "失败"))
        assertTrue(CharacterLearningLedger.recordApplication(role, apply("music"),
            failed.id, "control_music", false, "播放器没有响应"))
        assertFalse(CharacterLearningLedger.recordApplication(role, apply("music"),
            failed.id, "control_music", false, "重复投影"))
        val recalled = CharacterLearningLedger.context(role, "醒后音乐")
        assertTrue(recalled.contains("执行失败，效果未知"))
        assertFalse(recalled.contains("已尝试实际应用，效果未知"))
        assertTrue(CharacterLearningLedger.growthTrace(role, sourceEvidenceId = "music").any {
            it.evidenceId == failed.id && it.label == "尝试运用时执行失败"
        })
    }

    @Test fun counterEvidenceSupportsRevisionAndKeepsItsReasonInTheExistingHistory() {
        tool("music")
        assertTrue(CharacterLearningLedger.recordExperience(role, experience()))
        tool("new-try", seconds = 30)
        user("counter", "上次是周末，工作日播放会打断我写题", 40)
        val revised = experience("new-try").put("revisesEvidenceId", "music")
            .put("understanding", "先确认是否已进入专注状态，再考虑音乐")
            .put("revisionReason", "旧认识把周末的需求推广到了工作日")
        assertFalse(CharacterLearningLedger.recordExperience(role,
            revised.put("counterIds", JSONArray(listOf("nonexistent")))))
        assertTrue(CharacterLearningLedger.recordExperience(role,
            revised.put("counterIds", JSONArray(listOf("counter")))))
        val history = CharacterLearningLedger.growthTrace(role, sourceEvidenceId = "new-try")
        assertTrue(history.any { it.evidenceId == "music" })
        assertTrue(history.any { it.label == "修订已有认识" && it.detail.contains("周末的需求") })
        assertTrue(CharacterLearningLedger.listInsights(role).single().sourceIds.contains("counter"))
        SharedExperienceTimeline.deleteEvent("counter")
        assertEquals(listOf("music"), CharacterLearningLedger.listInsights(role).map { it.sourceEvidenceId })
    }

    @Test fun eachOrderedToolKeepsItsOwnApplicationAndReplayDoesNotDoubleCount() = runBlocking {
        tool("music")
        CharacterLearningLedger.recordExperience(role, experience())
        context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE).edit()
            .putBoolean("$role:media", true).commit()
        val steps = JSONArray().put(JSONObject().put("tool", "control_volume")
            .put("args", JSONObject().put("action", "status"))
            .put("learningApplication", apply("music")))
        val result = OrderedCharacterActions.execute(context, role, steps, "apply-one",
            userEvidenceIds = setOf("wake"))
        assertTrue(result.notes.toString(), result.anyAccepted)
        OrderedCharacterActions.execute(context, role, steps, "apply-one", userEvidenceIds = setOf("wake"))
        val attempts = CharacterLearningLedger.growthTrace(role).filter { it.label == "实际尝试运用所学" }
        assertEquals(1, attempts.size)
        assertEquals("tool-$role-apply-one:step:0", attempts.single().evidenceId)
    }

    @Test fun approvedScreenUsesActualObservationRatherThanEarlierPermissionRequest() {
        tool("music")
        CharacterLearningLedger.recordExperience(role, experience())
        val requestId = "screen-test"
        val pendingId = "tool-$role-$requestId"
        tool(pendingId, "pending", true, 20, tool = "capture_screen", application = apply("music"))
        val observationId = "screen-observation-$role-$requestId"
        SharedExperienceTimeline.record(observationId, role, "屏幕观察", "手机",
            JSONObject().put("success", true).put("status", "observed")
                .put("summary", "真实识别到学习页面").toString(), now.plusSeconds(30),
            triggerExtraction = false, source = "screen-consent", taskId = requestId,
            evidenceKind = EventEvidenceKind.Observation)
        ToolRouter.projectDeferredScreenLearning(role, requestId, observationId)
        val attempts = CharacterLearningLedger.growthTrace(role).filter { it.label == "实际尝试运用所学" }
        assertEquals(listOf(observationId), attempts.map { it.evidenceId })
        assertTrue(CharacterLearningLedger.recordExperience(role, experience(observationId)))
        SharedExperienceTimeline.deleteEvent(pendingId)
        assertFalse(CharacterLearningLedger.hasInsight(role, observationId))
        assertFalse(CharacterLearningLedger.growthTrace(role).any { it.label == "实际尝试运用所学" })
    }

    @Test fun reflectionKeepsFailedToolWithItsOriginalSceneAndOnlineWireKeepsFeedback() {
        tool("failed", "failed", false)
        user("later", "那就先不放了", 25)
        val selected = CharacterExperienceLearning.episodeEvidence(SharedExperienceTimeline.all(role))
        assertTrue(selected.map { it.id }.containsAll(listOf("wake", "failed", "later")))
        val raw = JSONObject().put("action", "message").put("text", "好，今天先安静")
            .put("experienceLearning", experience("failed"))
            .put("learningFeedback", JSONObject().put("actionEvidenceId", "failed"))
            .put("learningChallenge", JSONObject().put("issue", "本次不适用"))
        val parse = ProactivePerceptionRuntime::class.java.declaredMethods.first {
            it.name == "parseDecision" && it.parameterCount == 2
        }.apply { isAccessible = true }
        val decision = parse.invoke(ProactivePerceptionRuntime, raw.toString(), false)!!
        listOf("experienceLearning", "learningFeedback", "learningChallenge").forEach { field ->
            assertNotNull(decision.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(decision))
        }
    }

    @Test fun unconfirmedReceiptsCannotAdvanceResearchOrBecomeCompletedApplications() {
        CharacterCuriosityRuntime.initialize(context)
        val inquiry = JSONObject().put("topic", "查证条件").put("question", "还需要哪些现实条件")
            .put("why", "希望依据真实材料判断").put("sourceEvidenceId", "wake")
        CharacterExplorationContinuity.remember(context, role, inquiry, null, listOf("wake"), now)
        tool("music")
        assertTrue(CharacterLearningLedger.recordExperience(role, experience()))
        for (state in listOf("pending", "running", "unverified", "queued", "future_vendor_state")) {
            val e = tool("unfinished-$state", state, tool = "web_search")
            assertNull(state, CharacterExperienceLearning.receipt(e))
            assertFalse(state, CharacterActionEvidence.supports(e, "tool"))
            assertFalse(state, SearchReceiptFeedback.completedEvidence(e))
            assertFalse(state, CharacterLearningLedger.recordApplication(role, apply("music"),
                e.id, "web_search", true, "不能仅凭success当成已完成"))
            CharacterCuriosityRuntime.recordOutcome(role, inquiry, "web_search", true,
                "请求已接受但资料尚未确认", e.id, now.plusSeconds(10))
        }
        CharacterCuriosityRuntime.initialize(context)
        assertEquals(1, CharacterCuriosityRuntime.visibleQuestions(role).size)
        assertTrue(CharacterCuriosityRuntime.activeThreads(role).isEmpty())

        val returned = tool("actually-returned", "verified", seconds = 20, tool = "web_search")
        assertTrue(SearchReceiptFeedback.completedEvidence(returned))
        CharacterCuriosityRuntime.recordOutcome(role, inquiry, "web_search", true,
            "真实返回的资料", returned.id, now.plusSeconds(20))
        CharacterCuriosityRuntime.initialize(context)
        assertTrue(CharacterCuriosityRuntime.visibleQuestions(role).isEmpty())
        assertEquals(returned.id, CharacterCuriosityRuntime.activeThreads(role).single()
            .getJSONArray("steps").getJSONObject(0).getString("evidenceId"))
        assertEquals(5, SharedExperienceTimeline.all(role).count { it.id.startsWith("unfinished-") })
    }

    @Test fun persistedEnvelopeCannotOverrideNestedStatusAndBothResultFormatsRemainReadable() {
        fun recorded(id: String, nestedStatus: String, objectResult: Boolean): SharedTimelineEvent {
            val result = JSONObject().put("success", true).put("summary", "执行器返回的原始状态")
            if (nestedStatus.isNotBlank()) result.put("status", nestedStatus)
            val body = JSONObject().put("tool", "web_search").put("status", "succeeded")
                .put("causeEvidenceId", "wake")
                .put("result", if (objectResult) result else result.toString())
            SharedExperienceTimeline.record(id, role, "实际工具执行", "执行器", body.toString(),
                now.plusSeconds(10), triggerExtraction = false, source = "tool-router",
                evidenceKind = EventEvidenceKind.ToolResult)
            return CharacterActionEvidence.resolve(role, id)!!
        }
        for (objectResult in listOf(false, true)) {
            for (state in listOf("pending", "unverified", "future_vendor_state")) {
                val e = recorded("nested-$objectResult-$state", state, objectResult)
                assertNull(CharacterExperienceLearning.receipt(e))
                assertFalse(CharacterActionEvidence.supports(e, "web_search"))
                assertFalse(SearchReceiptFeedback.completedEvidence(e))
                assertFalse(CharacterLearningLedger.recordExperience(role, experience(e.id)))
            }
            // Local executors may omit status. ToolRouter's explicit durable completion
            // remains compatible, as do completed payloads stored as JSON objects.
            for (state in listOf("", "verified")) {
                val e = recorded("complete-$objectResult-$state", state, objectResult)
                assertTrue(CharacterExperienceLearning.receipt(e)!!.success)
                assertTrue(CharacterActionEvidence.supports(e, "web_search"))
                assertTrue(SearchReceiptFeedback.completedEvidence(e))
                assertTrue(CharacterLearningLedger.recordExperience(role, experience(e.id)))
            }
        }
    }
}
