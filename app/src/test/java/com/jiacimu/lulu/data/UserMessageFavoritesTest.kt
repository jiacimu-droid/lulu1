package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ChatAutoVoicePlayback
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class UserMessageFavoritesTest {
    @Test fun pruningOldVoiceNotesCannotDeleteFavoriteOriginalsOrNewAudio() {
        val context = RuntimeEnvironment.getApplication() as Context
        UserMessageFavorites.initialize(context)
        val directory = File(context.filesDir, "chat_voice_notes").apply { mkdirs() }
        val now = System.currentTimeMillis()
        fun cached(id: String): File {
            val key = java.security.MessageDigest.getInstance("SHA-256")
                .digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
            return File(directory, "$key.mp3").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                setLastModified(now - 40L * 24 * 60 * 60 * 1000)
            }
        }
        val old = cached("prune-old-unstarred")
        val protected = cached("prune-old-favorite")
        val favorite = LuluChatMessage(id = "prune-old-favorite", conversationId = "chat",
            sender = LuluChatMessage.Sender.Character, content = "把这段声音留下来。", voiceNote = true)
        assertTrue(UserMessageFavorites.store.save(favorite, "r", "朋友", null, "私聊", protected))
        val recent = cached("prune-recent").apply { setLastModified(now) }
        ChatAutoVoicePlayback.pruneVoiceNotes(context, now)
        assertFalse(old.exists())
        assertTrue(protected.exists())
        assertTrue(recent.exists())
        val entry = UserMessageFavorites.store.entries.value.first { it.messageId == favorite.id }
        assertArrayEquals(byteArrayOf(1, 2, 3), UserMessageFavorites.store.audioFile(entry)!!.readBytes())
        UserMessageFavorites.store.remove(favorite.id)
    }

    @Test fun originalAudioAndExactTextSurviveChatCacheDeletionAndRestart() {
        val context = RuntimeEnvironment.getApplication() as Context
        val original = File(context.cacheDir, "original.mp3").apply { writeBytes(byteArrayOf(1, 9, 3, 7)) }
        val message = LuluChatMessage(id = "favorite-voice", conversationId = "chat", sender = LuluChatMessage.Sender.Character,
            content = "这句话想留给你。", authorCharacterId = "role", createdAt = Instant.parse("2026-10-08T05:00:00Z"))
        val store = UserMessageFavoriteStore(context)
        assertTrue(store.save(message, "role", "江渡", null, "私聊", original))
        original.delete()
        val restored = UserMessageFavoriteStore(context)
        val entry = restored.entries.value.single()
        assertEquals(message.content, entry.content)
        assertEquals(message.createdAt, entry.messageAt)
        assertArrayEquals(byteArrayOf(1, 9, 3, 7), restored.audioFile(entry)!!.readBytes())
        assertEquals("role", entry.characterId)
    }

    @Test fun lateAudioIsSavedOnceAndChangingVoicesCannotReplaceTheFavoritePerformance() {
        val context = RuntimeEnvironment.getApplication() as Context
        val store = UserMessageFavoriteStore(context)
        val message = LuluChatMessage(id = "late-voice", conversationId = "group", sender = LuluChatMessage.Sender.Character,
            content = "嗯，我在。", authorCharacterId = "b")
        assertTrue(store.save(message, "b", "乙", null, "群聊"))
        val first = File(context.cacheDir, "first.wav").apply { writeBytes(byteArrayOf(7, 8)) }
        val changed = File(context.cacheDir, "changed.mp3").apply { writeBytes(byteArrayOf(2, 2, 2)) }
        assertTrue(store.retainAudio(message.id, first))
        assertTrue(store.retainAudio(message.id, changed))
        first.delete()
        assertArrayEquals(byteArrayOf(7, 8), store.audioFile(store.entries.value.single())!!.readBytes())
        assertTrue(store.remove(message.id))
        assertTrue(changed.exists())
        assertTrue(UserMessageFavoriteStore(context).entries.value.isEmpty())
    }

    @Test fun cancellingFromFavoritesClearsChatStarWithoutDeletingTheMessage() {
        val context = RuntimeEnvironment.getApplication() as Context
        MigratedDomainStores.initialize(context)
        val role = MigratedDomainStores.characters.create("收藏测试", "角色")
        val conversation = MigratedDomainStores.chat.ensureConversation(role.characterId, role.displayName)
        val message = MigratedDomainStores.chat.appendCharacterMessage(conversation.id, "好好睡。", role.characterId)
        assertTrue(MigratedDomainStores.chat.toggleFavorite(message.id))
        assertTrue(UserMessageFavorites.store.contains(message.id))
        assertTrue(MigratedDomainStores.chat.removeUserFavorite(message.id))
        assertFalse(UserMessageFavorites.store.contains(message.id))
        assertFalse(MigratedDomainStores.chat.messages(conversation.id).value.single().favorite)
        assertEquals("好好睡。", MigratedDomainStores.chat.messages(conversation.id).value.single().content)
    }

    @Test fun deletingChatBubblesWithdrawsTheirSharedHeartVoiceOnlyAfterTheLastBubble() {
        val context = RuntimeEnvironment.getApplication() as Context
        MigratedDomainStores.initialize(context)
        CompanionPresenceStore.initialize(context)
        val role = MigratedDomainStores.characters.create("心声级联删除测试", "角色")
        CompanionPresenceStore.clearCharacter(role.characterId)
        val conversation = MigratedDomainStores.chat.ensureConversation(role.characterId, role.displayName)
        val now = Instant.now()
        val thought = "这是同一轮回复时没有说出口的心声"
        CompanionPresenceStore.update(
            role.characterId, "正在聊天", null, thought, "开心", "聊天回复", now,
        )
        val first = MigratedDomainStores.chat.appendCharacterMessage(conversation.id, "第一句。", role.characterId)
        val second = MigratedDomainStores.chat.appendCharacterMessage(conversation.id, "第二句。", role.characterId)
        assertTrue(CompanionPresenceStore.histories.value[role.characterId].orEmpty().any { it.innerThought == thought })
        assertTrue(MigratedDomainStores.chat.deleteMessage(first.id))
        assertTrue(CompanionPresenceStore.histories.value[role.characterId].orEmpty().any { it.innerThought == thought })
        assertTrue(MigratedDomainStores.chat.deleteMessage(second.id))
        assertFalse(CompanionPresenceStore.histories.value[role.characterId].orEmpty().any { it.innerThought == thought })
        CompanionPresenceStore.clearCharacter(role.characterId)
    }

    @Test fun transientGestureEndsWhenLaterObservationOmitsItButSustainedActivityCanContinue() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "gesture-lifecycle-test"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-10T08:00:00Z")
        CompanionPresenceStore.update(
            role, "正在聊天", "手指轻敲桌面，失笑摇头", "先听她说完", "放松", "聊天", start,
        )
        CompanionPresenceStore.update(
            role, null, null, "", null, "在线持续感知", start.plusSeconds(60),
        )
        assertEquals("", CompanionPresenceStore.current(role)!!.gesture)
        assertEquals("", CompanionPresenceStore.current(role)!!.innerThought)

        CompanionPresenceStore.update(
            role, "正在阅读", "靠着沙发看书", "", "平静", "独自阅读", start.plusSeconds(120),
        )
        CompanionPresenceStore.update(
            role, null, null, "", null, "在线持续感知", start.plusSeconds(180),
        )
        assertEquals("靠着沙发看书", CompanionPresenceStore.current(role)!!.gesture)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun repeatedChatSnapshotDoesNotCreateASecondHeartVoiceEvent() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "presence-heart-event-test"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-10T10:39:00Z")
        val thought = "看到那句话心里一紧，刚才确实是我会错意了"
        CompanionPresenceStore.update(role, "正在聊天", "", thought, "自责", "聊天", start)
        CompanionPresenceStore.update(role, "正在聊天", null, thought, "自责", "聊天", start.plusSeconds(60))
        assertEquals(thought, CompanionPresenceStore.current(role)!!.innerThought)
        val history = CompanionPresenceStore.histories.value[role].orEmpty()
        assertEquals(2, history.size)
        assertEquals("", history.first().innerThought)
        assertFalse(history.first().showInHistory)
        assertEquals(thought, history.last().innerThought)
        assertTrue(history.last().showInHistory)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun distinctHeartVoiceFromNewChatFeedbackSurvivesAmbientFifteenMinuteWindow() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "new-feedback-heart-event"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-11-03T12:47:00Z")
        val prior = "这道知识产权题值得多讲几句，她可能想听细一点。"
        val changed = "她直接说我讲得太长，眼睛都不舒服了。我刚才完全没留意她的感受。"
        CompanionPresenceStore.update(
            role, "正在聊题", null, prior, "专注", "聊天回复·在线感知", start,
            innerThoughtFingerprint = "study-explanation",
        )
        // Real user feedback arrives four minutes later. The role independently
        // authors a different private interpretation; mood/status need not change.
        CompanionPresenceStore.update(
            role, null, null, changed, null, "聊天回复·在线感知",
            start.plusSeconds(4 * 60), innerThoughtFingerprint = "feedback-changed-focus",
        )
        val history = CompanionPresenceStore.histories.value[role].orEmpty()
        assertEquals(2, history.count { it.showInHistory })
        assertEquals(changed, history.first().innerThought)
        assertEquals(prior, history.last().innerThought)
        // A third nearly identical appraisal is not an extra inner monologue.
        CompanionPresenceStore.update(
            role, null, null, changed, null, "聊天回复·在线感知",
            start.plusSeconds(5 * 60), innerThoughtFingerprint = "feedback-changed-focus",
        )
        assertEquals(2, CompanionPresenceStore.histories.value[role].orEmpty().count { it.showInHistory })
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun backgroundPerceptionRetainsChangedThoughtButCoalescesExactReplays() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "ambient-thought-throttle"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-11-03T12:47:00Z")
        CompanionPresenceStore.update(
            role, "独自整理思路", null, "这本书里的问题还挺有趣的", "平静",
            "后台主动感知", start, innerThoughtFingerprint = "old-book-topic",
        )
        CompanionPresenceStore.update(
            role, null, null, "等会儿想换本小说读一读", null,
            "在线持续感知", start.plusSeconds(4 * 60),
            innerThoughtFingerprint = "new-ambient-topic",
        )
        // Even without a new user message, the model's different authored
        // thought is a real event. Only identical replays are coalesced.
        val history = CompanionPresenceStore.histories.value[role].orEmpty()
        assertEquals(2, history.size)
        assertEquals("等会儿想换本小说读一读", history.first().innerThought)
        assertEquals("这本书里的问题还挺有趣的", history.last().innerThought)
        CompanionPresenceStore.update(
            role, null, null, "等会儿想换本小说读一读", null,
            "在线持续感知", start.plusSeconds(5 * 60),
            innerThoughtFingerprint = "another-observation",
        )
        assertEquals(2, CompanionPresenceStore.histories.value[role].orEmpty().size)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun sameCauseDoesNotEraseASeparatelyAuthoredPrivateThought() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "presence-heart-fingerprint-test"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-10T11:00:00Z")
        CompanionPresenceStore.update(
            role, "正在聊天", "", "刚才是我理解偏了，心里有点发紧", "自责", "聊天", start,
            innerThoughtFingerprint = "repair-same-cause",
        )
        CompanionPresenceStore.update(
            role, "正在聊天", null, "还是怪我没领会她的意思", "自责", "聊天", start.plusSeconds(60),
            innerThoughtFingerprint = "repair-same-cause",
        )
        val history = CompanionPresenceStore.histories.value[role].orEmpty()
        assertEquals(2, history.size)
        assertEquals("还是怪我没领会她的意思", history.first().innerThought)
        assertTrue(history.first().showInHistory)
        assertEquals("刚才是我理解偏了，心里有点发紧", history.last().innerThought)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun newCausalFingerprintCannotRepublishSameHeartVoiceOnLaterWorldAction() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "presence-heart-action-duplicate"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-29T10:37:00Z")
        val voice = "好家伙，刚才把那个古堡摸金游戏理解错了，等她忙完再问问到底怎么玩吧。"
        CompanionPresenceStore.update(
            role, "在聊天", "", voice, "好奇", "后台主动感知", start,
            innerThoughtFingerprint = "thought-before-action",
        )
        CompanionPresenceStore.update(
            role, "在水边吹风", "已经走到水边", voice, "好奇", "在线持续感知",
            start.plusSeconds(8 * 60), innerThoughtFingerprint = "new-action-different-appraisal",
            gestureVerified = true,
        )
        val history = CompanionPresenceStore.histories.value[role].orEmpty()
        assertEquals(2, history.size)
        // Different external action is still recorded with its own accurate status.
        assertEquals("在水边吹风", history.first().statusText)
        assertEquals("已经走到水边", history.first().gesture)
        assertEquals("", history.first().innerThought)
        assertEquals(voice, history.last().innerThought)
        assertEquals(1, history.count { it.innerThought == voice })
        assertEquals(voice, CompanionPresenceStore.current(role)!!.innerThought)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun clearedCurrentVoiceCannotRecreateRecentHistoryAfterAnotherAction() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "presence-heart-returning-text"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-29T10:37:00Z")
        val voice = "好家伙，原来古堡摸金是这么玩的。我想再问问她下午是不是要一起去玩这款游戏。"
        CompanionPresenceStore.update(role, "发完消息", "", voice, "好奇",
            "聊天", start, innerThoughtFingerprint = "first-thought")
        // Some ordinary no-new-thought awareness ticks intentionally clear the
        // active heart voice. They must not erase the authored history.
        CompanionPresenceStore.update(role, "休息片刻", "", "", "平静",
            "在线持续感知", start.plusSeconds(120))
        CompanionPresenceStore.update(role, "走到水边", "在水边停下来", voice, "好奇",
            "在线持续感知", start.plusSeconds(8 * 60),
            innerThoughtFingerprint = "different-status-and-world-action")
        val history = CompanionPresenceStore.histories.value[role].orEmpty()
        assertEquals(3, history.size)
        assertEquals(1, history.count { it.innerThought == voice })
        assertEquals("", history.first().innerThought)
        assertEquals("走到水边", history.first().statusText)
        assertEquals("在水边停下来", history.first().gesture)
        assertEquals(voice, CompanionPresenceStore.current(role)!!.innerThought)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun changedFingerprintWithGenuinelyNewThoughtStillCreatesNewHeartVoice() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "presence-heart-new-authored"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-29T10:37:00Z")
        val first = "刚才听她说古堡游戏，我还想弄清这个玩法究竟是什么。"
        val second = "我走到了水边，突然想起上次读的小说还没看完，决定今晚继续读下去。"
        CompanionPresenceStore.update(role, "准备探索", "", first, "好奇",
            "后台主动感知", start, innerThoughtFingerprint = "prior-inquiry")
        CompanionPresenceStore.update(role, "到了水边", "", second, "专注",
            "在线持续感知", start.plusSeconds(8 * 60), innerThoughtFingerprint = "new-real-thought")
        val voices = CompanionPresenceStore.histories.value[role].orEmpty()
            .map { it.innerThought }.filter(String::isNotBlank)
        assertEquals(listOf(second, first), voices)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun endingCallRepairsOnlyCurrentPresenceAndRejectsLateOngoingCallState() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "call-state-test"
        CompanionPresenceStore.clearCharacter(role)
        CompanionPresenceStore.update(role, "准备看书", "靠着沙发", "这页还没看完", "开心", "聊天")
        CompanionPresenceStore.beginCall(role)
        assertEquals("通话中", CompanionPresenceStore.current(role)!!.statusText)
        assertEquals("", CompanionPresenceStore.current(role)!!.innerThought)
        assertTrue(CompanionPresenceStore.histories.value[role].orEmpty().any { it.innerThought == "这页还没看完" })
        CompanionPresenceStore.update(role, "通话中", "正在接听电话", "还想陪她聊会儿", "开心", "电话感知")
        CompanionPresenceStore.selectMessageAnchor(role, Instant.now())
        val old = CompanionPresenceStore.selectedMessageAnchor(role)!!.state
        CompanionPresenceStore.finishCall(role)
        assertEquals("通话已结束", CompanionPresenceStore.current(role)!!.statusText)
        assertEquals("开心", CompanionPresenceStore.current(role)!!.mood)
        assertEquals("还想陪她聊会儿", CompanionPresenceStore.current(role)!!.innerThought)
        assertEquals("通话中", old!!.statusText)
        CompanionPresenceStore.update(role, "正在通话", "一手拿着手机贴在耳边，神情温软而专注", null, null, "迟到的回复")
        assertEquals("通话已结束", CompanionPresenceStore.current(role)!!.statusText)
        assertEquals("刚放下电话", CompanionPresenceStore.current(role)!!.gesture)
        CompanionPresenceStore.update(role, "想给她打电话", "准备打电话", null, null, "感知")
        assertEquals("想给她打电话", CompanionPresenceStore.current(role)!!.statusText)
    }

    @Test fun currentQuietMomentKeepsEarlierHeartOnlyInHistoryAndDedupePosture() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "moment-time-scope-test"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-11T04:27:00Z")
        CompanionPresenceStore.update(
            role, "坐在藤编椅上", "正在椅子上休息",
            "她出去了，我也翻几页书", "平静", "聊天", start,
            momentReflection = "顾虑：还没想好要不要跟她分享",
        )
        CompanionPresenceStore.update(
            role, "坐在藤编椅上", "正在椅子上休息",
            "", "平静", "聊天", start.plusSeconds(60),
        )
        val history = CompanionPresenceStore.histories.value[role].orEmpty()
        assertEquals(2, history.size)
        val latest = PresenceHistoryPresentation.latestVoice(
            CompanionPresenceStore.current(role), history, messageAnchored = false,
        )
        assertNull(latest)
        assertEquals("她出去了，我也翻几页书", history.last().innerThought)
        assertEquals("顾虑：还没想好要不要跟她分享", history.last().momentReflection)
        val presented = PresenceHistoryPresentation.entries(history)
        assertEquals(1, presented.size)
        assertEquals(start, presented.first().state.updatedAt)
        assertEquals("正在椅子上休息", presented.first().gesture)
        val pinned = PresenceHistoryPresentation.latestVoice(
            history.first(), history, messageAnchored = true,
        )
        // No authored thought for the later message: the old words remain in
        // history, never passed off as this newer message's private voice.
        assertNull(pinned)
        val priorThought = PresenceHistoryPresentation.latestReflection(
            history.first(), history, messageAnchored = true,
        )
        assertNull(priorThought)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun staleMessageAvatarCannotInheritAnHoursOldPrivateThought() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "moment-anchor-freshness-test"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-11T04:27:00Z")
        CompanionPresenceStore.update(role, "在休息", "坐着", "刚才有些不自在",
            "平静", "聊天", start)
        CompanionPresenceStore.selectMessageAnchor(role, start.plusSeconds(5))
        assertEquals("刚才有些不自在",
            CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!.innerThought)
        CompanionPresenceStore.selectMessageAnchor(role, start.plusSeconds(7200))
        assertNull(CompanionPresenceStore.selectedMessageAnchor(role)!!.state)
        CompanionPresenceStore.clearMessageAnchor()
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun messageMoodNeverBorrowsOldOrNearbyReportsAndKeepsFreshVerifiedReport() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "message-mood-provenance-test"
        CompanionPresenceStore.clearCharacter(role)
        val t = Instant.parse("2026-12-08T15:00:00Z")
        try {
            CompanionPresenceStore.update(role, null, null, "先前有过一个念头", "旧心情", "聊天", t)
            CompanionPresenceStore.bindDeliveredMessage(role, "legacy-mood-bubble", t.plusSeconds(2))
            val legacy = CompanionPresenceStore.messageAnchorFor(role, t.plusSeconds(2), "legacy-mood-bubble")
            assertEquals("", legacy.state!!.mood)
            assertEquals("先前有过一个念头", legacy.state?.innerThought)
            assertNull(CompanionPresenceStore.messageAnchorFor(role, t.plusSeconds(3), "unknown-mood-bubble").state)

            val frozen = CompanionPresenceState(role, mood = "真的有点释然",
                updatedAt = t.plusSeconds(4), source = CompanionPresenceStore.DELIVERY_MOMENT_SOURCE,
                messageMoodVerified = true)
            CompanionPresenceStore.bindVerifiedDeliveredMessageMoment(role, "verified-mood-bubble", frozen)
            CompanionPresenceStore.bindVerifiedDeliveredMessageMoment(role, "quiet-mood-bubble",
                frozen.copy(mood = "", messageMoodVerified = false, updatedAt = t.plusSeconds(6)))
            CompanionPresenceStore.update(role, null, null, "", "", "聊天", t.plusSeconds(8))
            assertEquals("旧心情", CompanionPresenceStore.latestReportedMood(role)!!.mood)
            assertEquals("真的有点释然", CompanionPresenceStore.messageAnchorFor(role, t.plusSeconds(4),
                "verified-mood-bubble").state!!.mood)
            assertEquals("", CompanionPresenceStore.messageAnchorFor(role, t.plusSeconds(6),
                "quiet-mood-bubble").state!!.mood)
        } finally {
            CompanionPresenceStore.clearCharacter(role)
        }
    }

    @Test fun moodProjectionAcceptsOnlyNewExplicitOrAcceptedCausalEmotion() {
        fun project(explicit: String = "", proposed: String = "", accepted: String = "",
                    before: String = "心疼", latest: String = "心疼") =
            CompanionPresenceMood.forTurn(explicit, proposed, accepted, before, latest)

        assertEquals("", project())
        assertEquals("", project(explicit = "心疼。"))
        assertEquals("", project(proposed = "有些释然", accepted = "心疼"))
        assertEquals("", project(proposed = "心疼", accepted = "心疼"))
        assertEquals("有些释然", project(proposed = "有些释然", accepted = "有些释然"))
        assertEquals("有些释然", project(explicit = "有些释然"))
    }

    @Test fun perTurnReflectionsOnlyUseNewModelFieldsRatherThanArchivedThoughts() {
        val emotion = org.json.JSONObject().put("feeling", "既好笑又有点心虚")
            .put("cause", "刚刚接了个玩笑")
        val thoughts = org.json.JSONArray().put(org.json.JSONObject()
            .put("thought", "我可以把这个梗接下去")
            .put("hesitation", "但她好像不太想继续"))
        val fresh = CharacterMomentSnapshot.reflection(
            org.json.JSONObject().put("emotion", emotion).put("thoughts", thoughts),
            basis = org.json.JSONObject().put("conflict", "有点犹豫"),
            outward = "哈哈，你这句话笑到我了",
            innerThought = "其实想再逗她一下",
        )
        assertTrue(fresh.contains("我可以把这个梗接下去"))
        assertTrue(fresh.contains("她好像不太想继续"))
        assertFalse(fresh.contains("昨天"))
        assertEquals("", CharacterMomentSnapshot.reflection(null, null, null))
    }

    @Test fun deliveredBubbleIdWinsOverNearbyButDifferentPsychologicalState() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "exact-message-heart-test"
        CompanionPresenceStore.clearCharacter(role)
        val start = Instant.parse("2026-10-11T04:45:00Z")
        CompanionPresenceStore.update(role, "正在聊天", "笑了", "第一轮真想说的话",
            "好笑", "聊天", start, momentReflection = "顾虑：第一轮的小犹豫")
        CompanionPresenceStore.bindDeliveredMessage(role, "message-one", start.plusSeconds(8))
        CompanionPresenceStore.update(role, "正在聊天", "挑眉", "第二轮自己改变了想法",
            "疑惑", "聊天", start.plusSeconds(15), momentReflection = "顾虑：第二轮的新问题")
        CompanionPresenceStore.bindDeliveredMessage(role, "message-two", start.plusSeconds(22))
        // Both clicks could occur at the same approximate minute. IDs still
        // point to different frozen moments instead of whichever was newest.
        CompanionPresenceStore.selectMessageAnchor(role, start.plusSeconds(22), "message-one")
        val first = CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!
        assertEquals("第一轮真想说的话", first.innerThought)
        assertEquals("顾虑：第一轮的小犹豫", first.momentReflection)
        CompanionPresenceStore.selectMessageAnchor(role, start.plusSeconds(22), "message-two")
        val second = CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!
        assertEquals("第二轮自己改变了想法", second.innerThought)
        assertEquals("顾虑：第二轮的新问题", second.momentReflection)
        CompanionPresenceStore.forgetDeliveredMessage("message-one")
        CompanionPresenceStore.clearCharacter(role)
        CompanionPresenceStore.clearMessageAnchor()
    }

    @Test fun messageAvatarShowsFrozenHeartAndReflectionWhenPresenceWasSavedAfterBubble() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "message-late-presence-regression"
        CompanionPresenceStore.clearCharacter(role)
        val sentAt = Instant.parse("2026-11-16T10:12:00Z")
        CompanionPresenceStore.update(
            role, "正在聊天", "微笑", "这一条真实产生的心声", "开心",
            "聊天回复", sentAt.plusMillis(400), momentReflection = "想法：想继续跟她聊",
        )
        CompanionPresenceStore.bindDeliveredMessage(
            role, "late-heart-bubble", sentAt, refreshAfterDelivery = true,
        )
        CompanionPresenceStore.selectMessageAnchor(role, sentAt, "late-heart-bubble")
        val frozen = CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!
        val originalHistory = CompanionPresenceStore.histories.value[role].orEmpty()
        val beforeSend = originalHistory.filter { !it.updatedAt.isAfter(sentAt) }
        assertTrue(beforeSend.isEmpty())
        // Top avatar looks at the latest real event; a message avatar uses its
        // frozen exact delivery snapshot even when that event has a later clock.
        assertNull(PresenceHistoryPresentation.latestVoice(frozen, beforeSend, messageAnchored = false))
        assertEquals("这一条真实产生的心声",
            PresenceHistoryPresentation.latestVoice(frozen, beforeSend, messageAnchored = true)?.innerThought)
        assertEquals("想法：想继续跟她聊",
            PresenceHistoryPresentation.latestReflection(frozen, beforeSend, messageAnchored = true)?.momentReflection)

        // Later independent turns must never appear in this older message's tab.
        CompanionPresenceStore.update(role, "去看书", "坐下", "后来才想到的新事情", "平静",
            "聊天回复", sentAt.plusSeconds(45))
        val visible = PresenceHistoryPresentation.anchoredHistory(
            CompanionPresenceStore.histories.value[role].orEmpty(), sentAt, frozen,
        )
        assertEquals(1, visible.size)
        assertEquals("这一条真实产生的心声", visible.single().innerThought)
        CompanionPresenceStore.clearMessageAnchor()
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun acceptedQuietHeartVoiceReachesHistoryEvenWithoutAMessageOrANewMood() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "quiet-earned-heart-voice"
        CompanionPresenceStore.clearCharacter(role)
        val now = Instant.now()
        val thought = "我想把那首没听完的曲子听完再回去。"
        val basis = org.json.JSONObject().put("focus", "上次听到一半的曲子")
            .put("change", "想先听完再走").put("unsaidWhy", "只想自己听一会儿")
        val delta = PrivateStateDeltaEngine.evaluate(org.json.JSONObject(), null, null, basis, thought)
        val accepted = CharacterHeartVoicePolicy.keepOrBlank(
            thought = thought, basis = basis, delta = delta, hasFreshEvidence = false,
        )
        assertEquals(thought, accepted)
        assertFalse(shouldPersistProactivePresence(false, false, false, 0, acceptedInnerThought = "  "))
        assertTrue(shouldPersistProactivePresence(false, false, false, 0, acceptedInnerThought = accepted))
        CompanionPresenceStore.update(role, null, null, accepted, null,
            "后台主动感知", now, historyTurnId = "quiet-confirmed-turn")
        assertEquals(accepted, CompanionPresenceStore.current(role)?.innerThought)
        assertEquals(accepted, CompanionPresenceStore.histories.value[role]?.firstOrNull()?.innerThought)
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun failedPrimaryToolStillPersistsAndBindsRealSideMessageVoice() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "side-message-voice-while-phone-failed"
        CompanionPresenceStore.clearCharacter(role)
        val deliveredAt = Instant.parse("2026-11-17T05:59:00Z")
        // The independent phone action failed, but its side message really arrived.
        assertTrue(shouldPersistProactivePresence(
            readingUpdatedPresence = false, appearanceHasCause = false,
            novelPrivateIdeas = false, verifiedDeliveredMessageCount = 1,
        ))
        assertFalse(shouldPersistProactivePresence(
            readingUpdatedPresence = false, appearanceHasCause = false,
            novelPrivateIdeas = false, verifiedDeliveredMessageCount = 0,
        ))
        assertFalse(shouldPersistProactivePresence(
            readingUpdatedPresence = true, appearanceHasCause = false,
            novelPrivateIdeas = false, verifiedDeliveredMessageCount = 1,
        ))
        // A delayed tool may finish over 30 seconds after the actual bubble.
        CompanionPresenceStore.update(
            role, null, null, "微信连不上，我还是想先跟她说一声",
            "牵挂", "后台主动感知", deliveredAt.plusSeconds(93),
            momentReflection = "想法：先告诉她真实失败，再问要不要重试",
        )
        val committed = CompanionPresenceStore.current(role)!!
        CompanionPresenceStore.bindVerifiedDeliveredMessageMoment(role, "side-message-1", committed)
        CompanionPresenceStore.selectMessageAnchor(role, deliveredAt, "side-message-1")
        val anchored = CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!
        assertEquals("微信连不上，我还是想先跟她说一声", anchored.innerThought)
        assertEquals("想法：先告诉她真实失败，再问要不要重试",
            anchored.momentReflection)
        // An unrelated future turn must not rewrite the delivered message.
        CompanionPresenceStore.update(
            role, null, null, "后来又想到别的事", "平静", "后台主动感知",
            deliveredAt.plusSeconds(200),
        )
        CompanionPresenceStore.selectMessageAnchor(role, deliveredAt, "side-message-1")
        assertEquals(anchored.innerThought,
            CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!.innerThought)
        CompanionPresenceStore.clearMessageAnchor()
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun repeatedSameHeartVoiceRemainsVisibleOnItsOwnMessageSnapshot() {
        val context = RuntimeEnvironment.getApplication() as Context
        CompanionPresenceStore.initialize(context)
        val role = "message-repeat-heart-regression"
        CompanionPresenceStore.clearCharacter(role)
        val firstAt = Instant.parse("2026-11-16T11:00:00Z")
        CompanionPresenceStore.update(role, "正在聊天", "笑着", "还在想着这件事",
            "开心", "聊天回复", firstAt)
        CompanionPresenceStore.update(role, "正在聊天", "点头", "还在想着这件事",
            "开心", "聊天回复", firstAt.plusSeconds(10))
        CompanionPresenceStore.bindDeliveredMessage(role, "repeated-heart-bubble", firstAt.plusSeconds(11))
        CompanionPresenceStore.selectMessageAnchor(role, firstAt.plusSeconds(11), "repeated-heart-bubble")
        val frozen = CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!
        val history = CompanionPresenceStore.histories.value[role].orEmpty()
        assertEquals("", history.first().innerThought) // History stores only the new delta.
        assertEquals("还在想着这件事", frozen.innerThought)
        assertEquals("还在想着这件事",
            PresenceHistoryPresentation.latestVoice(frozen, history, messageAnchored = true)?.innerThought)
        CompanionPresenceStore.clearMessageAnchor()
        CompanionPresenceStore.clearCharacter(role)
    }

    @Test fun inFlightPhoneTaskBindsEachBubbleBeforeItsToolHasFinished() = kotlinx.coroutines.runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        MigratedDomainStores.initialize(context)
        CompanionPresenceStore.initialize(context)
        val role = MigratedDomainStores.characters.create("未结束任务的消息锚点测试").characterId
        val otherRole = MigratedDomainStores.characters.create("另一角色消息锚点隔离").characterId
        CompanionPresenceStore.clearCharacter(role)
        CompanionPresenceStore.clearCharacter(otherRole)
        val conversation = MigratedDomainStores.chat.ensureConversation(role, "发言测试")
        val otherConversation = MigratedDomainStores.chat.ensureConversation(otherRole, "隔离测试")
        val snapshot = CompanionPresenceState(
            characterId = role,
            innerThought = "想先告诉她实情，再继续操作手机",
            mood = "在意",
            updatedAt = Instant.now(),
            source = CompanionPresenceStore.DELIVERY_MOMENT_SOURCE,
            momentReflection = "想法：先送达这句话；工具完成再核对",
        )
        // The parent task is still alive; the actual message is sent from a
        // suspended, possibly different thread. No current presence was written.
        assertNull(CompanionPresenceStore.current(role))
        val sentId = CompanionPresenceStore.withDecisionDeliveryMoment(snapshot) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val sent = MigratedDomainStores.chat.appendCharacterMessage(
                    conversation.id, "我先跟你说一声，马上继续查看。", role,
                )
                assertTrue(CompanionPresenceStore.isFrozenDecisionDelivery(role, sent.id))
                CompanionPresenceStore.selectMessageAnchor(role, sent.createdAt, sent.id)
                val bound = CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!
                assertEquals(snapshot.innerThought, bound.innerThought)
                assertEquals(snapshot.momentReflection, bound.momentReflection)
                assertEquals(snapshot.updatedAt, bound.updatedAt)
                // A different role cannot borrow this coroutine's snapshot.
                val foreign = MigratedDomainStores.chat.appendCharacterMessage(
                    otherConversation.id, "另一人自己的回复", otherRole,
                )
                CompanionPresenceStore.selectMessageAnchor(otherRole, foreign.createdAt, foreign.id)
                assertNull(CompanionPresenceStore.selectedMessageAnchor(otherRole)!!.state)
                sent.id
            }
        }
        // Leaving the scope cannot leak a private state into later independent
        // sends, even when they share the same conversation.
        val later = MigratedDomainStores.chat.appendCharacterMessage(
            conversation.id, "另一次独立回复", role,
        )
        CompanionPresenceStore.selectMessageAnchor(role, later.createdAt, later.id)
        assertNull(CompanionPresenceStore.selectedMessageAnchor(role)!!.state)
        // Finishing the phone action later must not rewrite the first bubble.
        CompanionPresenceStore.update(role, "操作完成", null, "现在有新的想法",
            "放心", "后台主动感知", Instant.now().plusSeconds(10))
        assertTrue(CompanionPresenceStore.isFrozenDecisionDelivery(role, sentId))
        CompanionPresenceStore.selectMessageAnchor(role, Instant.now(), sentId)
        assertEquals(snapshot.innerThought,
            CompanionPresenceStore.selectedMessageAnchor(role)!!.state!!.innerThought)
        CompanionPresenceStore.clearMessageAnchor()
        CompanionPresenceStore.clearCharacter(role)
        CompanionPresenceStore.clearCharacter(otherRole)
    }
}
