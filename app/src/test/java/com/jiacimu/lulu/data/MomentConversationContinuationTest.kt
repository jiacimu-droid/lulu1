package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class MomentConversationContinuationTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context
    private val ownedPosts = mutableListOf<String>()

    @Before fun initialize() {
        // Robolectric creates a new Application for each test while the Kotlin
        // singleton may retain a previous test's SharedPreferences instance.
        // Bind writes AND the reload assertion to this test's actual backing file.
        MomentsStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(MomentsStore, null)
        CharacterPhoneInbox.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CharacterPhoneInbox, null)
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        MomentsStore.initialize(app)
        CharacterPhoneInbox.initialize(app)
    }

    @After fun cleanup() { ownedPosts.forEach(MomentsStore::delete) }

    /** Replaying a saved comment restores its exact identity, never a new post. */
    private fun assertHistoricalReplay(original: JSONObject, replay: JSONObject) {
        assertTrue(replay.optBoolean("replayedHistoricalReceipt"))
        assertFalse(replay.optBoolean("executedThisInvocation", true))
        assertTrue(replay.optString("originalRequestId").isNotBlank())
        val actual = JSONObject(replay.toString())
        actual.remove("replayedHistoricalReceipt")
        actual.remove("executedThisInvocation")
        actual.remove("originalFinishedAt")
        actual.remove("originalRequestId")
        assertEquals(original.toString(), actual.toString())
    }

    private fun role(): String = MigratedDomainStores.characters
        .create("评论来往-${UUID.randomUUID()}").characterId

    private fun post(author: String): MomentPost =
        MomentsStore.publishCharacter(author, "真实读完的一段故事-${UUID.randomUUID()}")!!
            .also { ownedPosts += it.id }

    private fun live(id: String) = MomentsStore.posts.value.single { it.id == id }

    private suspend fun speak(actor: String, postId: String, text: String,
        target: String? = null, request: String = UUID.randomUUID().toString()): JSONObject =
        JSONObject(ToolRouter.execute(app, actor, "comment_moment",
            JSONObject().put("postId", postId).put("text", text).apply {
                target?.let { put("replyToCommentId", it) }
            }, requestId = request))

    @Test fun ownLivedWorldFactsAndPostingRhythmOutweighUnwitnessedNewsOrOthersLife() {
        val actor = role()
        val other = role()
        val now = java.time.Instant.now()
        DigitalLifeProfileStore.initialize(app)
        for (id in listOf(actor, other)) DigitalLifeProfileStore.registerNewLife(
            id, MigratedDomainStores.characters.get(id).displayName, "测试创建者",
            now.minusSeconds(86_400))
        val ownEvidence = "world-observe-$actor-${UUID.randomUUID()}"
        val dialogueEvidence = "meeting-${UUID.randomUUID()}-self-speech"
        val anotherEvidence = "world-life-${UUID.randomUUID()}"
        try {
            SharedExperienceTimeline.record(
                eventId = ownEvidence, characterId = actor,
                channel = "数字世界事件·浮光咖啡角", speaker = "数字世界",
                content = "江渡留意到咖啡角的灯光落在窗边，慢慢由亮变暗",
                occurredAt = now.minusSeconds(180), triggerExtraction = false,
                source = "digital-world", evidenceKind = EventEvidenceKind.Observation)
            SharedExperienceTimeline.record(
                eventId = dialogueEvidence, characterId = actor,
                channel = "数字世界见面·浮光咖啡角",
                speaker = MigratedDomainStores.characters.get(actor).displayName,
                content = "刚才跟朋友说起了窗边那阵忽明忽暗的光",
                occurredAt = now.minusSeconds(150), triggerExtraction = false,
                sessionId = "meeting-test-${UUID.randomUUID()}",
                source = "meeting", evidenceKind = EventEvidenceKind.CharacterStatement)
            SharedExperienceTimeline.record(
                eventId = anotherEvidence, characterId = other,
                channel = "数字世界事件·共生庭院", speaker = "数字世界",
                content = "另一个人的私有日常事实绝不能进入本人的朋友圈构思",
                occurredAt = now.minusSeconds(120), triggerExtraction = false,
                source = "digital-world", evidenceKind = EventEvidenceKind.Observation)
            repeat(2) { n ->
                val posted = MomentsStore.publishCharacter(actor, "自己确实想发的第${n + 1}条",
                    requestPeerReview = false)!!
                ownedPosts += posted.id
            }
            val ctx = CharacterEverydaySocialContext.render(actor, now.plusSeconds(10), emptyList())
            assertTrue(ctx, ctx.contains("由亮变暗"))
            assertTrue(ctx, ctx.contains("刚才跟朋友说起了窗边那阵忽明忽暗的光"))
            assertTrue(ctx.contains("最近2小时2条"))
            assertTrue(ctx.contains("最近24小时自己实际发布了2条"))
            assertTrue(ctx.contains("未必值得公开发布"))
            assertFalse(ctx.contains("另一个人的私有日常事实"))
            // Solitude without any social posts still means a real local world.
            val quiet = CharacterEverydaySocialContext.render(other, now, emptyList())
            assertTrue(quiet.contains("此刻真实的数字世界环境"))
            assertFalse(quiet.contains("由亮变暗"))
        } finally {
            SharedExperienceTimeline.deleteEvent(ownEvidence)
            SharedExperienceTimeline.deleteEvent(dialogueEvidence)
            SharedExperienceTimeline.deleteEvent(anotherEvidence)
        }
    }

    @Test fun everydaySocialDecisionKeepsVisibleCommentIdsAfterReadAndRevokesOnUnfriend() = runBlocking {
        val author = role()
        val reader = role()
        val outsider = role()
        val eligibleButUnaware = role()
        // Ordinary social continuity is a digital-life affordance. Register
        // the exact four test participants before asserting its model context.
        DigitalLifeProfileStore.initialize(app)
        for (id in listOf(author, reader, outsider, eligibleButUnaware)) {
            DigitalLifeProfileStore.registerNewLife(id,
                MigratedDomainStores.characters.get(id).displayName, "测试创建者")
        }
        assertTrue(MomentFriendAccess.setFriends(author, reader, true))
        assertTrue(MomentFriendAccess.setFriends(author, eligibleButUnaware, true))
        val original = post(author)
        val comment = speak(reader, original.id, "这段结尾很意外")
        assertTrue(comment.toString(), comment.optBoolean("success"))
        val commentId = live(original.id).comments.single().id

        // Being allowed to view a thread is not the same as having read it.
        // The commenter has their own original action evidence, while a
        // different friend must first actually read the post.
        assertFalse(CharacterEverydaySocialContext.render(
            eligibleButUnaware, java.time.Instant.now(), emptyList())
            .contains("postId=${original.id}"))
        assertTrue(CharacterEverydaySocialContext.render(
            reader, java.time.Instant.now(), emptyList())
            .contains("commentId=$commentId"))

        // Reading the post must not erase its conversation from the next
        // normal resident/character life decision. No new model request or
        // future calendar slot is needed for a voluntary follow-up.
        assertTrue(CharacterPhoneInbox.acknowledge(reader, listOf(original.id)))
        assertTrue(CharacterPhoneInbox.unreadMoments(reader).none { it.id == original.id })
        val nextDecision = CharacterEverydaySocialContext.render(
            reader, java.time.Instant.now(), emptyList())
        assertTrue(nextDecision.contains("postId=${original.id}"))
        assertTrue(nextDecision.contains("commentId=$commentId"))
        assertTrue(nextDecision.contains("replyToCommentId"))
        assertTrue(CharacterPhoneInbox.acknowledge(
            eligibleButUnaware, listOf(original.id)))
        assertTrue(CharacterEverydaySocialContext.render(
            eligibleButUnaware, java.time.Instant.now(), emptyList())
            .contains("commentId=$commentId"))

        // The same actual thread must not leak to someone without the
        // author's current feed permission, including after friendship ends.
        assertFalse(CharacterEverydaySocialContext.render(
            outsider, java.time.Instant.now(), emptyList()).contains("postId=${original.id}"))
        assertTrue(MomentFriendAccess.setFriends(author, reader, false))
        assertFalse(CharacterEverydaySocialContext.render(
            reader, java.time.Instant.now(), emptyList()).contains("postId=${original.id}"))
    }

    @Test fun ownerPostReplyReminderSurvivesReloadReplayAndStaleAcknowledgement() = runBlocking {
        val actor = role()
        MomentsStore.markVisiblePostsSeen(MomentsStore.posts.value)
        val original = MomentsStore.publishUser("主人真实发布的动态")!!.also { ownedPosts += it.id }
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        val stale = listOf(original)
        val request = "owner-comment-${UUID.randomUUID()}"
        val result = speak(actor, original.id, "我看到这里了", request = request)
        assertTrue(result.toString(), result.optBoolean("success"))
        assertEquals(1, MomentsStore.unreadCharacterPosts.value)
        MomentsStore.markVisiblePostsSeen(stale)
        assertEquals(1, MomentsStore.unreadCharacterPosts.value)
        MomentsStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(MomentsStore, null)
        MomentsStore.initialize(app)
        assertEquals(1, MomentsStore.unreadCharacterPosts.value)
        assertEquals(1, live(original.id).comments.size)
        MomentsStore.markVisiblePostsSeen(listOf(live(original.id)))
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        assertHistoricalReplay(result, speak(actor, original.id, "我看到这里了", request = request))
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        val ownerComment = MomentsStore.addUserComment(original.id, "还有这一句")!!
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        assertTrue(speak(actor, original.id, "这一句我也看到了", ownerComment.id).optBoolean("success"))
        assertEquals(1, MomentsStore.unreadCharacterPosts.value)
        MomentsStore.delete(original.id)
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
    }

    @Test fun directedOwnerReplyRequiresCurrentTargetAccessAndDoesNotReappearOnRegrant() {
        val target = role()
        val other = role()
        val original = MomentsStore.publishUser("自己发布的可见动态")!!.also { ownedPosts += it.id }
        val prior = MomentsStore.commentAsCharacter(original.id, target, "还在好友列表时写的旧评",
            requestPeerReview = false)!!
        assertTrue(MomentFriendAccess.setFriends(MomentFriendAccess.OWNER, target, false))
        assertFalse(MomentFriendAccess.canView(live(original.id), target))
        val public = MomentsStore.addUserComment(original.id, "普通公开评论仍可发表")!!
        val before = live(original.id)
        val oldEvents = SharedExperienceTimeline.all(target)
        val rejected = MomentsStore.addUserReply(original.id, prior.id, "这次的定向内容不得被旧好友感知")
        assertEquals("A hidden post cannot produce a new private event", oldEvents,
            SharedExperienceTimeline.all(target))
        assertNull(rejected)
        assertEquals(before, live(original.id))
        assertEquals(listOf(prior, public), live(original.id).comments)
        assertTrue(CharacterPhoneInbox.unreadMoments(target).none { it.id == original.id })
        assertNull(MomentsStore.addUserReply(original.id, public.id, "不能把主人当成目标"))
        assertTrue(MomentFriendAccess.setFriends(MomentFriendAccess.OWNER, target, true))
        val accepted = MomentsStore.addUserReply(original.id, prior.id, "重新加回后本次真实回复")!!
        assertEquals(prior.id, accepted.replyToCommentId)
        assertEquals(target, accepted.replyToCharacterId)
        val eventId = "moment-user-comment-${accepted.id}-$target"
        val delivered = SharedExperienceTimeline.eventsByIds(target, listOf(eventId)).single()
        assertTrue(delivered.content.contains(prior.content) && delivered.content.contains(accepted.content))
        assertFalse(SharedExperienceTimeline.all(target).any { "这次的定向内容" in it.content })
        assertFalse(SharedExperienceTimeline.all(other).any { accepted.content in it.content })
        assertEquals(listOf(prior, public, accepted), live(original.id).comments)
        MomentsStore.delete(original.id)
        assertTrue(SharedExperienceTimeline.eventsByIds(target, listOf(eventId)).isEmpty())
        assertNull(MomentsStore.addUserReply(original.id, prior.id, "删除后迟到"))
    }

    @Test fun directedOwnerReplyUsesThePostAuthorAclRatherThanRequiringMutualFriends() {
        val author = role()
        val target = role()
        assertTrue(MomentFriendAccess.setFriends(author, target, true))
        assertTrue(MomentFriendAccess.setFriends(MomentFriendAccess.OWNER, target, false))
        val original = post(author)
        val prior = MomentsStore.commentAsCharacter(original.id, target, "这段是在第三人的动态下",
            requestPeerReview = false)!!
        assertFalse(MomentFriendAccess.areFriends(target, MomentFriendAccess.OWNER))
        val accepted = MomentsStore.addUserReply(original.id, prior.id, "两人都有作者授权")!!
        val receipt = "moment-user-comment-${accepted.id}-$target"
        assertTrue(SharedExperienceTimeline.eventsByIds(target, listOf(receipt)).single().content
            .contains(accepted.content))
        assertTrue(MomentFriendAccess.setFriends(author, target, false))
        assertTrue(SharedExperienceTimeline.eventsByIds(target, listOf(receipt)).isEmpty())
        val denied = MomentsStore.addUserReply(original.id, prior.id, "目标失权后不得再投影")
        assertFalse(SharedExperienceTimeline.all(target).any { "目标失权" in it.content })
        assertNull(denied)
        assertEquals(listOf(prior, accepted), live(original.id).comments)
        assertTrue(MomentFriendAccess.setFriends(author, target, true))
        assertTrue(MomentFriendAccess.setFriends(author, MomentFriendAccess.OWNER, false))
        assertNull(MomentsStore.addUserReply(original.id, prior.id, "主人已失去作者授权"))
        assertEquals(listOf(prior, accepted), live(original.id).comments)
    }

    @Test fun revocationDuringDurableReplySaveCannotCreateALatePrivateEventAfterRegrant() {
        val target = role()
        val post = MomentsStore.publishUser("保存期间改变原帖授权")!!.also { ownedPosts += it.id }
        val prior = MomentsStore.commentAsCharacter(post.id, target, "旧的已授权评论",
            requestPeerReview = false)!!
        val prefs = app.getSharedPreferences("lulu_moments", Context.MODE_PRIVATE)
        var ran = false
        val observer = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "posts_v1" && !ran) {
                ran = true
                // Durable storage has changed but the new comment has not yet
                // been projected: revoke then regrant at that exact boundary.
                assertEquals(listOf(prior), live(post.id).comments)
                assertTrue(MomentFriendAccess.setFriends(MomentFriendAccess.OWNER, target, false))
                assertTrue(MomentFriendAccess.setFriends(MomentFriendAccess.OWNER, target, true))
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(observer)
        val written = try {
            MomentsStore.addUserReply(post.id, prior.id, "保存过界的旧定向内容")!!
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(observer)
        }
        assertTrue("The test must actually exercise the publication window", ran)
        assertEquals(listOf(prior, written), live(post.id).comments)
        assertTrue(SharedExperienceTimeline.eventsByIds(target,
            listOf("moment-user-comment-${written.id}-$target")).isEmpty())
        val fresh = MomentsStore.addUserReply(post.id, prior.id, "重新授权后的新回复")!!
        assertTrue(SharedExperienceTimeline.eventsByIds(target,
            listOf("moment-user-comment-${fresh.id}-$target")).isNotEmpty())
    }

    @Test fun retiredRoleAndCrossPostTargetsCannotReceiveAReplyFromStaleUi() {
        val target = role()
        val original = MomentsStore.publishUser("旧评论所在的原帖")!!.also { ownedPosts += it.id }
        val another = MomentsStore.publishUser("另一帖")!!.also { ownedPosts += it.id }
        val prior = MomentsStore.commentAsCharacter(original.id, target, "保留旧评论",
            requestPeerReview = false)!!
        assertNull(MomentsStore.addUserReply(another.id, prior.id, "不能跨帖"))
        assertTrue(MigratedDomainStores.characters.deleteUserCharacter(target))
        val before = SharedExperienceTimeline.all(target)
        val denied = MomentsStore.addUserReply(original.id, prior.id, "旧界面上的迟到回复")
        assertEquals(before, SharedExperienceTimeline.all(target))
        assertNull(denied)
        assertEquals(listOf(prior), live(original.id).comments)
        assertTrue(live(another.id).comments.isEmpty())
    }

    @Test fun directedToolReplyToOwnerOnCharacterPostReopensOnlyThatPostReminder() = runBlocking {
        val actor = role()
        val original = post(actor)
        MomentsStore.markVisiblePostsSeen(MomentsStore.posts.value)
        val userCommentId = UUID.randomUUID().toString()
        // Restore an already-delivered owner comment through the existing
        // schema, avoiding any paid automatic-reaction call in this regression.
        val prefs = app.getSharedPreferences("lulu_moments", Context.MODE_PRIVATE)
        val rows = org.json.JSONArray(prefs.getString("posts_v1", "[]"))
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.getString("id") == original.id) row.getJSONArray("comments").put(
                JSONObject().put("id", userCommentId).put("characterId", "__user__")
                    .put("content", "你说的是哪本书？")
                    .put("createdAt", java.time.Instant.now().toString()))
        }
        assertTrue(prefs.edit().putString("posts_v1", rows.toString()).commit())
        MomentsStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(MomentsStore, null)
        MomentsStore.initialize(app)
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        val snapshot = listOf(live(original.id))
        assertTrue(speak(actor, original.id, "是昨天读完的那本。", userCommentId).optBoolean("success"))
        assertEquals("__user__", live(original.id).comments.last().replyToCharacterId)
        assertEquals(1, MomentsStore.unreadCharacterPosts.value)
        MomentsStore.markVisiblePostsSeen(snapshot)
        assertEquals(1, MomentsStore.unreadCharacterPosts.value)
        MomentsStore.markVisiblePostsSeen(listOf(live(original.id)))
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
    }

    @Test fun automaticReplyCommitRejectsDuplicateDeletedAndRevokedCandidatesWithoutGhostEvidence() {
        val actor = role()
        val original = MomentsStore.publishUser("主人原帖")!!.also { ownedPosts += it.id }
        val parent = MomentsStore.addUserComment(original.id, "这是哪一段？")!!
        MomentsStore.markVisiblePostsSeen(MomentsStore.posts.value)
        val reply = MomentsStore.commitUserCommentReply(original.id, parent.id, actor, "是结尾那段。")!!
        val evidence = "moment-public-comment-${reply.id}-$actor"
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(evidence)).isNotEmpty())
        val events = SharedExperienceTimeline.all(actor)
        assertEquals(1, MomentsStore.unreadCharacterPosts.value)
        MomentsStore.markVisiblePostsSeen(listOf(live(original.id)))
        assertNull(MomentsStore.commitUserCommentReply(original.id, parent.id, actor, "迟到的重复候选"))
        assertEquals(events, SharedExperienceTimeline.all(actor))
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        assertEquals(1, live(original.id).comments.count { it.replyToCommentId == parent.id })
        val another = MomentsStore.addUserComment(original.id, "还有下一段吗？")!!
        assertTrue(MomentFriendAccess.setFriends(actor, MomentFriendAccess.OWNER, false))
        assertNull(MomentsStore.commitUserCommentReply(original.id, another.id, actor, "撤权后迟到"))
        assertEquals(events, SharedExperienceTimeline.all(actor))
        assertTrue(MomentFriendAccess.setFriends(actor, MomentFriendAccess.OWNER, true))
        MomentsStore.delete(original.id)
        val afterDeletion = SharedExperienceTimeline.all(actor)
        assertNull(MomentsStore.commitUserCommentReply(original.id, parent.id, actor, "删除后迟到"))
        assertEquals(afterDeletion, SharedExperienceTimeline.all(actor))
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
    }

    @Test fun ownerRemindersRespectFeedAccessAndProfileReadScope() = runBlocking {
        val author = role()
        val actor = role()
        assertTrue(MomentFriendAccess.setFriends(author, actor, true))
        val first = post(author)
        val second = post(actor)
        MomentsStore.markVisiblePostsSeen(listOf(live(first.id)))
        assertEquals(setOf(second.id), app.getSharedPreferences("lulu_moments", Context.MODE_PRIVATE)
            .getStringSet("unread_character_post_ids_v1", emptySet()))
        MomentsStore.markVisiblePostsSeen(MomentsStore.posts.value)
        assertTrue(speak(actor, first.id, "两位角色之间普通评论").optBoolean("success"))
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        assertTrue(MomentFriendAccess.setFriends(author, MomentFriendAccess.OWNER, false))
        val hidden = post(author)
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        assertTrue(speak(actor, hidden.id, "主人没有这个帖子的阅读权限").optBoolean("success"))
        assertEquals(0, MomentsStore.unreadCharacterPosts.value)
        assertTrue(live(hidden.id).comments.isNotEmpty())
    }

    @Test fun realCommentReplyAndFollowUpRetainTargetsReceiptsUnreadAndReplayIdentity() = runBlocking {
        val author = role()
        val first = role()
        val second = role()
        val outsider = role()
        assertTrue(MomentFriendAccess.setFriends(author, first, true))
        assertTrue(MomentFriendAccess.setFriends(author, second, true))
        val original = post(author)
        assertTrue(speak(first, original.id, "结尾让我有点意外").optBoolean("success"))
        val initial = live(original.id).comments.single()
        val presented = live(original.id)
        val facts = CharacterPhoneInbox.modelContext(second, listOf(presented))
        assertTrue(facts.contains("commentId=${initial.id}"))
        assertTrue(facts.contains("replyToCommentId"))
        // No third-party friendship is required to reply on this author's post.
        assertFalse(MomentFriendAccess.areFriends(first, second))
        val request = "moment-reply-${UUID.randomUUID()}"
        val reply = speak(second, original.id, "你觉得他会再回来吗？", initial.id, request)
        assertTrue(reply.toString(), reply.optBoolean("success"))
        val written = live(original.id).comments.last()
        assertEquals(initial.id, written.replyToCommentId)
        assertEquals(first, written.replyToCharacterId)
        assertEquals("moment-public-comment-${written.id}-$second", reply.optString("evidenceId"))
        assertHistoricalReplay(reply, speak(second, original.id,
            "你觉得他会再回来吗？", initial.id, request))
        assertEquals(2, live(original.id).comments.size)
        // Reading the frozen earlier snapshot does not consume the later reply.
        assertTrue(CharacterPhoneInbox.acknowledgeObserved(first, listOf(presented)))
        assertTrue(CharacterPhoneInbox.unreadMoments(first, 20).any { it.id == original.id })
        val next = live(original.id)
        assertTrue(CharacterPhoneInbox.modelContext(first, listOf(next))
            .contains("回复 commentId=${initial.id}"))
        assertTrue(CharacterPhoneInbox.acknowledgeObserved(first, listOf(next)))
        assertTrue(speak(first, original.id, "我觉得会，他还留着那把钥匙。", written.id)
            .optBoolean("success"))
        val followUp = live(original.id).comments.last()
        assertEquals(written.id, followUp.replyToCommentId)
        assertEquals(second, followUp.replyToCharacterId)
        assertEquals(3, live(original.id).comments.size)
        val source = "moment-public-comment-${written.id}-$second"
        assertTrue(SharedExperienceTimeline.eventsByIds(second, listOf(source)).isNotEmpty())
        assertTrue(SharedExperienceTimeline.eventsByIds(first, listOf(source)).isEmpty())
        assertFalse(CharacterPhoneInbox.modelContext(outsider, listOf(live(original.id)))
            .contains(written.content))
        // Reload the existing authority, preserving reply links rather than rebuilding a thread.
        assertTrue(app.getSharedPreferences("lulu_moments", Context.MODE_PRIVATE)
            .getString("posts_v1", "").orEmpty().contains(followUp.id))
        MomentsStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(MomentsStore, null)
        MomentsStore.initialize(app)
        assertEquals(followUp, live(original.id).comments.last())
    }

    @Test fun invalidOrHiddenReplyCannotBecomeAnUnintendedTopLevelComment() = runBlocking {
        val author = role()
        val actor = role()
        assertTrue(MomentFriendAccess.setFriends(author, actor, true))
        val original = post(author)
        val another = post(author)
        val elsewhere = MomentsStore.commentAsCharacter(another.id, author, "另一条帖子的留言")!!
        assertFalse(speak(actor, original.id, "不能跨帖引用", elsewhere.id).optBoolean("success"))
        assertFalse(speak(actor, original.id, "不能虚构引用", "missing-comment").optBoolean("success"))
        assertTrue(live(original.id).comments.isEmpty())
        val target = MomentsStore.commentAsCharacter(original.id, author, "本帖留言")!!
        assertTrue(MomentFriendAccess.setFriends(author, actor, false))
        assertFalse(speak(actor, original.id, "撤权后不能接话", target.id).optBoolean("success"))
        assertEquals(listOf(target), live(original.id).comments)
    }

    @Test fun aNewExplicitTurnOnTheSamePostIsNotAOncePerRoleQuota() = runBlocking {
        val actor = role()
        val original = post(actor)
        assertTrue(speak(actor, original.id, "刚读完时的看法").optBoolean("success"))
        assertTrue(speak(actor, original.id, "又想了一下，我还有另一点想说。").optBoolean("success"))
        assertEquals(2, live(original.id).comments.size)
        assertTrue(live(original.id).comments.all { it.replyToCommentId == null })
    }

    @Test fun losingFriendAccessPreservesOwnActionsButCannotAuthorizeAnotherReply() = runBlocking {
        val author = role()
        val actor = role()
        val third = role()
        assertTrue(MomentFriendAccess.setFriends(author, actor, true))
        val original = post(author)
        val result = speak(actor, original.id, "当时真实留下的评论")
        assertTrue(result.toString(), result.optBoolean("success"))
        val commentEvidence = result.getString("evidenceId")
        assertTrue(MomentsStore.likeAsCharacter(original.id, actor))
        val likeEvidence = "moment-like-${original.id}-$actor"
        assertTrue(CharacterPhoneInbox.acknowledgeObserved(actor, listOf(live(original.id))))
        assertTrue(MomentFriendAccess.setFriends(author, actor, false))
        assertTrue(SharedExperienceTimeline.eventsByIds(actor,
            listOf(commentEvidence, likeEvidence)).size == 2)
        assertTrue(SharedExperienceTimeline.eventsByIds(third,
            listOf(commentEvidence, likeEvidence)).isEmpty())
        assertFalse(CharacterPhoneInbox.modelContext(actor, listOf(live(original.id)))
            .contains(original.id))
        assertFalse(speak(actor, original.id, "失去访问权限后不得新发").optBoolean("success"))
        MomentsStore.scrubHiddenTimeline(actor)
        assertEquals(2, SharedExperienceTimeline.eventsByIds(actor,
            listOf(commentEvidence, likeEvidence)).size)
        // Explicit source withdrawal remains authoritative even after unfriending.
        MomentsStore.delete(original.id)
        assertTrue(SharedExperienceTimeline.eventsByIds(actor,
            listOf(commentEvidence, likeEvidence)).isEmpty())
    }

    @Test fun deletingPostRetractsToolReplyEvenWhenItsParentWasADirectedUserReply() = runBlocking {
        for (clearAccount in listOf(false, true)) {
        val actor = role()
        val outsider = role()
        assertTrue(MomentFriendAccess.setFriends(actor, outsider, true))
        val original = post(outsider)
        val independent = post(outsider)
        val untouched = MomentsStore.commentAsCharacter(independent.id, outsider, "别的帖子的真实评论")!!
        val untouchedEvidence = "moment-public-comment-${untouched.id}-$outsider"
        val opening = MomentsStore.commentAsCharacter(original.id, actor, "先前自己的评论")!!
        val directedId = UUID.randomUUID().toString()
        // Load an existing user-directed reply through the real persisted schema,
        // without invoking the separate paid automatic user-reply route.
        val prefs = app.getSharedPreferences("lulu_moments", Context.MODE_PRIVATE)
        val posts = org.json.JSONArray(prefs.getString("posts_v1", "[]"))
        for (i in 0 until posts.length()) {
            val row = posts.getJSONObject(i)
            if (row.getString("id") == original.id) row.getJSONArray("comments").put(
                JSONObject().put("id", directedId).put("characterId", "__user__")
                    .put("content", "你刚才那句话是什么意思？")
                    .put("createdAt", java.time.Instant.now().toString())
                    .put("replyToCommentId", opening.id).put("replyToCharacterId", actor))
        }
        assertTrue(prefs.edit().putString("posts_v1", posts.toString()).commit())
        MomentsStore.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(MomentsStore, null)
        MomentsStore.initialize(app)
        val result = speak(actor, original.id, "我是在说故事里的那个人。", directedId)
        assertTrue(result.toString(), result.optBoolean("success"))
        val evidence = result.getString("evidenceId")
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(evidence)).isNotEmpty())
        assertTrue(SharedExperienceTimeline.eventsByIds(outsider, listOf(evidence)).isEmpty())
        if (clearAccount) MomentsStore.clearCharacterData(actor) else MomentsStore.delete(original.id)
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(evidence)).isEmpty())
        assertTrue(SharedExperienceTimeline.eventsByIds(outsider, listOf(untouchedEvidence)).isNotEmpty())
        assertTrue(live(independent.id).comments.contains(untouched))
        }
    }
}
