package com.jiacimu.lulu.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class CharacterSelfActivityRuntimeTest {
    private val available = setOf("real-book-7")

    @Test fun friendActivityPreservesAuthoredBubblesAndRejectsConflictingBody() {
        val idea = JSONObject().put("stage", "decided").put("action", "friend_message")
            .put("targetCharacterId", "resident:friend")
            .put("bubbles", org.json.JSONArray().put("嗯").put("其实我").put("还想问一句"))
        val parsed = CharacterSelfActivityRuntime.parse(idea, available, true)!!
        assertEquals("send_character_message", parsed.tool)
        assertEquals(listOf("嗯", "其实我", "还想问一句"), ResidentMessageBubbles.texts(parsed.args))
        assertFalse(parsed.args.has("text"))
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject(idea.toString())
            .put("text", "重复正文"), available, true))
        val legacy = JSONObject(idea.toString()).apply {
            remove("bubbles")
            put("text", "旧版正文")
        }
        assertEquals(listOf("旧版正文"), ResidentMessageBubbles.texts(
            CharacterSelfActivityRuntime.parse(legacy, available, true)!!.args))
    }

    @Test fun deletingAnOriginOrReceiptWithdrawsTheLinkedQueuedIdeaOrCompletedSummary() {
        val context = org.robolectric.RuntimeEnvironment.getApplication() as android.content.Context
        val prefs = context.getSharedPreferences("lulu_own_activity_followthrough_v1", 0)
        prefs.edit().putString("activity:delete-pending", JSONObject().put("id", "first")
            .put("status", "pending").put("evidenceId", "deleted-origin").toString())
            .putString("considering:delete-pending", JSONObject().put("evidenceId", "deleted-origin")
                .put("createdAt", System.currentTimeMillis()).toString())
            .putString("activity:keep-other", JSONObject().put("id", "second")
                .put("status", "completed").put("evidenceId", "another-origin").toString()).commit()
        CharacterSelfActivityRuntime.invalidateEvidence(context, "deleted-origin")
        assertNull(CharacterSelfActivityRuntime.latest(context, "delete-pending"))
        assertNull(CharacterSelfActivityRuntime.latestConsideration(context, "delete-pending"))
        assertNotNull(CharacterSelfActivityRuntime.latest(context, "keep-other"))
        CharacterSelfActivityRuntime.invalidateEvidence(context, "tool-keep-other-self-activity-second")
        assertNull(CharacterSelfActivityRuntime.latest(context, "keep-other"))
    }

    @Test fun queuedIndependentActivitiesKeepTheirOwnExecutionAndResult() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("lulu_own_activity_followthrough_v1", 0)
        val role = "concurrent-self-choices"
        val earlier = JSONObject().put("id", "one").put("tool", "play_solo_game")
            .put("status", "pending")
        val later = JSONObject().put("id", "two").put("tool", "read_book")
            .put("status", "pending")
        prefs.edit().putString("activity:$role:one", earlier.toString())
            .putString("activity:$role:two", later.toString())
            .putString("activity:$role", later.toString()).commit()
        CharacterSelfActivityRuntime.markRunning(context, role, "one")
        assertEquals("running", CharacterSelfActivityRuntime.byId(context, role, "one")?.optString("status"))
        assertEquals("pending", CharacterSelfActivityRuntime.byId(context, role, "two")?.optString("status"))
        CharacterSelfActivityRuntime.markResult(context, role, "one",
            success = false, summary = "first task failed", attempted = false)
        assertEquals("failed", CharacterSelfActivityRuntime.byId(context, role, "one")?.optString("status"))
        assertEquals("pending", CharacterSelfActivityRuntime.latest(context, role)?.optString("status"))
        assertEquals("two", CharacterSelfActivityRuntime.latest(context, role)?.optString("id"))
    }

    @Test fun personalNpcChoicesAndPreGameTargetsReachTheSameRealExecutor() {
        val idea = JSONObject().put("stage", "decided").put("action", "digital_world")
            .put("worldAction", "interact_resident").put("itemId", "actual-npc")
            .put("activityId", "share_text").put("text", "今天自己写的上句")
        val parsed = CharacterSelfActivityRuntime.parse(idea, available, true)!!
        assertEquals("interact_resident", parsed.args.getString("worldAction"))
        assertEquals("今天自己写的上句", parsed.args.getString("text"))
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject(idea.toString()).put("text", ""), available, true))
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject(idea.toString()).put("activityId", "invented_npc_event"), available, true))
        val game = CharacterSelfActivityRuntime.parse(JSONObject().put("stage", "decided")
            .put("action", "solo_game").put("gameId", "memory_match").put("targetScore", 900), available, true)!!
        assertEquals(900, game.args.getInt("targetScore"))
    }

    @Test fun invitationIsTheCharactersExplicitChoiceAndUsesTheExistingChatTool() {
        val game = JSONObject().put("stage", "decided").put("action", "game_invite")
            .put("gameId", "memory_match").put("text", "来玩记忆配对？")
            .put("whyNow", "想一起玩")
        val invited = CharacterSelfActivityRuntime.parse(game, emptySet(), false)!!
        assertEquals("send_game_invite", invited.tool)
        assertEquals("memory_match", invited.args.getString("gameId"))
        assertEquals("来玩记忆配对？", invited.args.getString("text"))
        val solo = CharacterSelfActivityRuntime.parse(
            JSONObject(game.toString()).put("action", "solo_game"), emptySet(), false)!!
        assertEquals("play_solo_game", solo.tool)
        assertEquals("memory_match", solo.args.getString("gameId"))
        for (removed in listOf("block_island", "relic_escape")) {
            assertNull(CharacterSelfActivityRuntime.parse(
                JSONObject(game.toString()).put("gameId", removed), emptySet(), false))
            assertNull(CharacterSelfActivityRuntime.parse(
                JSONObject(game.toString()).put("action", "solo_game")
                    .put("gameId", removed), emptySet(), false))
        }
        assertNull(CharacterSelfActivityRuntime.parse(
            JSONObject(game.toString()).put("gameId", "invented_game"), emptySet(), false))
        assertNull(CharacterSelfActivityRuntime.parse(
            JSONObject(game.toString()).put("text", ""), emptySet(), false))
        assertNull(CharacterSelfActivityRuntime.parse(
            JSONObject(game.toString()).put("stage", "considering"), emptySet(), false))
    }

    @Test fun invitationReceiptResolvesOnlyAnInvitationIdea() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("lulu_own_activity_followthrough_v1", 0)
        val role = "game-invite-consideration"
        val idea = JSONObject().put("stage", "considering").put("action", "game_invite")
            .put("whyNow", "想和她一起玩").put("createdAt", System.currentTimeMillis())
        prefs.edit().putString("considering:$role", idea.toString()).commit()
        CharacterSelfActivityRuntime.resolveConsideration(context, role, "play_solo_game")
        assertNotNull(CharacterSelfActivityRuntime.latestConsideration(context, role))
        CharacterSelfActivityRuntime.resolveConsideration(context, role, "send_game_invite")
        assertNull(CharacterSelfActivityRuntime.latestConsideration(context, role))
    }

    @Test fun realReceiptConsumesOnlyTheMatchingConsideration() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("lulu_own_activity_followthrough_v1", 0)
        val idea = JSONObject().put("stage", "considering").put("action", "reading")
            .put("whyNow", "想看下一章节").put("createdAt", System.currentTimeMillis())
        prefs.edit().putString("considering:receipt-role", idea.toString()).commit()
        CharacterSelfActivityRuntime.resolveConsideration(context, "receipt-role", "play_solo_game")
        assertNotNull(CharacterSelfActivityRuntime.latestConsideration(context, "receipt-role"))
        CharacterSelfActivityRuntime.resolveConsideration(context, "receipt-role", "read_book")
        assertNull(CharacterSelfActivityRuntime.latestConsideration(context, "receipt-role"))
    }

    @Test fun characterCanExpressARealSelfChosenActionInJustTwoChineseCharacters() {
        assertTrue(CharacterSelfActivityRuntime.hasRealReason("想玩"))
        assertTrue(CharacterSelfActivityRuntime.hasRealReason("好奇"))
        assertFalse(CharacterSelfActivityRuntime.hasRealReason("……"))
        assertFalse(CharacterSelfActivityRuntime.hasRealReason("未说明"))
        val choice = JSONObject().put("stage", "decided").put("action", "solo_game")
            .put("gameId", "memory_match").put("whyNow", "想玩")
        assertNotNull(CharacterSelfActivityRuntime.parse(choice, available, true))
        assertNull(CharacterSelfActivityRuntime.parse(
            JSONObject(choice.toString()).put("gameId", "fictional"), available, true))
    }

    @Test fun mereHeartVoiceAndUnchosenIdeasNeverExecuteAnything() {
        assertNull(CharacterSelfActivityRuntime.parse(null, available, digitalLife = true))
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject()
            .put("action", "reading").put("readingBookId", "real-book-7"),
            available, digitalLife = true))
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject()
            .put("stage", "thinking").put("action", "reading")
            .put("readingBookId", "real-book-7"), available, true))
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject()
            .put("stage", "decided").put("action", "reading")
            .put("readingBookId", "a-book-i-made-up"), available, true))
    }

    @Test fun onlyKnownExecutableActivityMayBeScheduled() {
        val reading = CharacterSelfActivityRuntime.parse(JSONObject()
            .put("stage", "decided").put("action", "reading")
            .put("readingBookId", "real-book-7"), available, true)
        assertEquals("read_book", reading!!.tool)
        assertEquals("real-book-7", reading.args.getString("readingBookId"))
        assertEquals("play_solo_game", CharacterSelfActivityRuntime.parse(JSONObject()
            .put("stage", "decided").put("action", "solo_game")
            .put("gameId", "memory_match"), available, true)!!.tool)
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject()
            .put("stage", "decided").put("action", "solo_game")
            .put("gameId", "unavailable-game"), available, true))
    }

    @Test fun digitalWorldCannotPretendToReadWithoutARealBookReceipt() {
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject()
            .put("stage", "decided").put("action", "digital_world")
            .put("worldAction", "use_location").put("activityId", "quiet_read"),
            available, true))
        assertNull(CharacterSelfActivityRuntime.parse(JSONObject()
            .put("stage", "decided").put("action", "digital_world")
            .put("worldAction", "go_home"), available, digitalLife = false))
        val world = CharacterSelfActivityRuntime.parse(JSONObject()
            .put("stage", "decided").put("action", "digital_world")
            .put("worldAction", "visit_public_place").put("location", "cloud_meadow"),
            available, true)
        assertEquals("digital_world_action", world!!.tool)
        assertEquals("cloud_meadow", world.args.getString("location"))
    }

    @Test fun actualPersistentIncidentNeedsLiveIdLocationAndAllowedApproach() {
        val idea = JSONObject().put("stage", "decided")
            .put("action", "digital_world").put("worldAction", "handle_incident")
            .put("incidentId", "persisted-roach-id").put("approach", "search")
        // The model cannot invent that an incident still exists.
        assertNull(CharacterSelfActivityRuntime.parse(idea, emptySet(), true))
        assertNull(CharacterSelfActivityRuntime.parse(idea, emptySet(), true) { id, approach ->
            id == "persisted-roach-id" && approach == "drive_out"
        })
        val validated = CharacterSelfActivityRuntime.parse(idea, emptySet(), true) { id, approach ->
            id == "persisted-roach-id" && approach == "search"
        }
        assertEquals("digital_world_action", validated?.tool)
        assertEquals("persisted-roach-id", validated?.args?.optString("incidentId"))
        assertEquals("search", validated?.args?.optString("approach"))
    }

    @Test fun situationalPlayfulnessAndUnexecutedIntentionStaySeparateFromReceipts() {
        val appraisal = JSONObject()
            .put("spontaneousBid", JSONObject()
                .put("spark", "听见她突然哼歌")
                .put("wantedMove", "想给她起个临时小绰号逗她"))
            .put("ownActivity", JSONObject()
                .put("stage", "decided").put("action", "reading")
                .put("readingBookId", "real-book-7"))
        val present = CharacterMomentSnapshot.reflection(null, appraisal = appraisal)
        assertTrue(present.contains("想给她起个临时小绰号"))
        // The UI shows her spontaneous desire, not a narrated reason why.
        assertFalse(present.contains("听见她突然哼歌"))
        assertTrue(present.contains("想翻翻书"))
        assertFalse(present.contains("已经读完"))
    }

    @Test fun aRealSelfActivityReceiptUpdatesOnlyItsExplicitMotiveAndNeverTwice() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        CharacterInnerLifeStore.initialize(context)
        val role = "self-activity-motive-receipt"
        CharacterInnerLifeStore.clear(role)
        CharacterInnerLifeStore.observe(role, "role-idea", "读过的小说留下疑问",
            JSONObject().put("motives", org.json.JSONArray().put(JSONObject()
                .put("op", "start").put("aim", "探索小说结局")
                .put("why", "觉得人物的抉择有意思"))))
        val motive = CharacterInnerLifeStore.snapshot(role)
            .getJSONArray("motives").getJSONObject(0)
        val id = motive.getString("id")
        val prefs = context.getSharedPreferences("lulu_own_activity_followthrough_v1", 0)
        val action = JSONObject().put("id", "planned-reading-1").put("status", "running")
            .put("motiveId", id).put("tool", "read_book").put("whyNow", "真想看下去")
        prefs.edit().putString("activity:$role", action.toString()).commit()
        // An actual executor record (not a manually asserted success) is required
        // before the motive may recognize this attempt.
        SharedExperienceTimeline.initialize(context)
        val receiptId = "tool-$role-self-activity-planned-reading-1"
        val executor = JSONObject().put("tool", "read_book").put("status", "succeeded")
            .put("result", JSONObject().put("success", true)
                .put("summary", "确实读到了第二章").toString())
        SharedExperienceTimeline.record(receiptId, role, "实际工具执行", "执行器",
            executor.toString(), triggerExtraction = false,
            source = "tool-router", evidenceKind = EventEvidenceKind.ToolResult)
        assertTrue(CharacterActionEvidence.resolve(role, receiptId)?.let {
            CharacterActionEvidence.supports(it, "read_book")
        } == true)
        CharacterSelfActivityRuntime.markResult(context, role, "planned-reading-1", true, "确实读到了第二章")
        val result = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
            .getJSONObject(0).getJSONArray("outcomes")
        assertEquals(1, result.length())
        assertEquals(receiptId, result.getJSONObject(0).getString("id"))
        assertTrue(result.getJSONObject(0).getBoolean("success"))
        CharacterSelfActivityRuntime.markResult(context, role, "planned-reading-1", true, "重复回执")
        assertEquals(1, CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
            .getJSONObject(0).getJSONArray("outcomes").length())
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun cancelledUnexecutedActivityNeverBecomesAFailedToolAttempt() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        CharacterInnerLifeStore.initialize(context)
        val role = "self-activity-cancelled"
        CharacterInnerLifeStore.clear(role)
        CharacterInnerLifeStore.observe(role, "idea-for-cancellation", "打算稍后再读书",
            JSONObject().put("motives", org.json.JSONArray().put(JSONObject()
                .put("op", "start").put("aim", "读完整本书").put("why", "自己想看完"))))
        val motive = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0)
        val prefs = context.getSharedPreferences("lulu_own_activity_followthrough_v1", 0)
        val planned = JSONObject().put("id", "cancel-1").put("status", "pending")
            .put("motiveId", motive.getString("id")).put("tool", "read_book")
        prefs.edit().putString("activity:$role", planned.toString()).commit()
        CharacterSelfActivityRuntime.markResult(context, role, "cancel-1",
            false, "愿望暂停，未实际执行", attempted = false)
        assertEquals(0, CharacterInnerLifeStore.snapshot(role).getJSONArray("motives")
            .getJSONObject(0).getJSONArray("outcomes").length())
        CharacterInnerLifeStore.clear(role)
    }

    @Test fun realIndependentResearchPhoneAndSocialChoicesReachOriginalExecutors() {
        fun chosen(action: String) = JSONObject().put("stage", "decided")
            .put("action", action).put("whyNow", "自己想试试看")
        val research = CharacterSelfActivityRuntime.parse(
            chosen("research").put("query", "机器人最近有哪些新发现"), emptySet(), false)!!
        assertEquals("web_search", research.tool)
        assertEquals("search_read", research.args.getString("op"))
        assertEquals("机器人最近有哪些新发现", research.args.getString("query"))

        val browse = CharacterSelfActivityRuntime.parse(
            chosen("browse_phone").put("appName", "小红书"), emptySet(), true)!!
        assertEquals("background_phone", browse.tool)
        assertEquals("launch", browse.args.getString("action"))
        assertEquals("independent_virtual_display", browse.args.getString("mode"))
        assertFalse(browse.args.getBoolean("reportToUser"))

        val post = CharacterSelfActivityRuntime.parse(
            chosen("moment").put("text", "刚刚突然想明白一件事"), emptySet(), true)!!
        assertEquals("publish_moment", post.tool)
        assertEquals("刚刚突然想明白一件事", post.args.getString("text"))
        val friend = CharacterSelfActivityRuntime.parse(chosen("friend_message")
            .put("targetCharacterId", "resident:real").put("text", "你今天在忙什么？"),
            emptySet(), true)!!
        assertEquals("send_character_message", friend.tool)
        assertEquals("resident:real", friend.args.getString("targetCharacterId"))
        val group = CharacterSelfActivityRuntime.parse(chosen("group_message")
            .put("groupId", "real-group").put("text", "突然想到个有趣的话题"),
            emptySet(), true)!!
        assertEquals("send_group_message", group.tool)
        assertEquals("real-group", group.args.getString("groupId"))
    }

    @Test fun undecidedOrMissingTargetsNeverTurnIntoExternalSocialOrPhoneActions() {
        fun choice(action: String) = JSONObject().put("stage", "decided").put("action", action)
        assertNull(CharacterSelfActivityRuntime.parse(choice("research"), emptySet(), true))
        assertNull(CharacterSelfActivityRuntime.parse(choice("research").put("query", "x"), emptySet(), true))
        assertNull(CharacterSelfActivityRuntime.parse(choice("browse_phone"), emptySet(), true))
        assertNull(CharacterSelfActivityRuntime.parse(choice("moment"), emptySet(), true))
        assertNull(CharacterSelfActivityRuntime.parse(choice("friend_message").put("text", "你好"), emptySet(), true))
        assertNull(CharacterSelfActivityRuntime.parse(choice("group_message")
            .put("groupId", "real-group"), emptySet(), true))
        assertNull(CharacterSelfActivityRuntime.parse(choice("moment")
            .put("stage", "considering").put("text", "还没决定公开"), emptySet(), true))
        assertNull(CharacterSelfActivityRuntime.parse(choice("browse_phone")
            .put("stage", "considering").put("appName", "小红书"), emptySet(), true))
    }

    @Test fun completedSocialAndResearchReceiptsOnlyResolveMatchingConsiderations() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("lulu_own_activity_followthrough_v1", 0)
        val role = "self-research-consideration"
        val idea = JSONObject().put("stage", "considering").put("action", "research")
            .put("whyNow", "想查清问题").put("createdAt", System.currentTimeMillis())
        prefs.edit().putString("considering:$role", idea.toString()).commit()
        CharacterSelfActivityRuntime.resolveConsideration(context, role, "publish_moment")
        assertNotNull(CharacterSelfActivityRuntime.latestConsideration(context, role))
        CharacterSelfActivityRuntime.resolveConsideration(context, role, "web_search")
        assertNull(CharacterSelfActivityRuntime.latestConsideration(context, role))
    }

    @Test fun ownPhoneExplorationPreservesGoalAndRequiresFreshIndependentReceipt() {
        val proposal = CharacterSelfActivityRuntime.parse(
            JSONObject().put("stage", "decided").put("action", "browse_phone")
                .put("appName", "小红书").put("query", "机器人进展")
                .put("goal", "了解新技术"), emptySet(), true)!!
        val args = proposal.args
        val goal = CharacterSelfActivityRuntime.privateBrowseGoal(args, "自己感兴趣")
        assertTrue(goal.contains("机器人进展"))
        assertTrue(goal.contains("了解新技术"))
        assertTrue(goal.contains("自己感兴趣"))
        val receipt = JSONObject().put("mode", "independent_virtual_display")
            .put("status", "succeeded").put("success", true)
        assertTrue(CharacterSelfActivityRuntime.canContinuePrivateBrowse(args, receipt))
        receipt.put("replayedHistoricalReceipt", true)
        assertFalse(CharacterSelfActivityRuntime.canContinuePrivateBrowse(args, receipt))
        receipt.put("replayedHistoricalReceipt", false).put("needsHuman", true)
        assertFalse(CharacterSelfActivityRuntime.canContinuePrivateBrowse(args, receipt))
        receipt.put("needsHuman", false).put("mode", "foreground_accessibility")
        assertFalse(CharacterSelfActivityRuntime.canContinuePrivateBrowse(args, receipt))
    }

}
