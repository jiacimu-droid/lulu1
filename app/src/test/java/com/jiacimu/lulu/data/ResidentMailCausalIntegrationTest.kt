package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ResidentMailCausalIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication() as android.content.Context

    @org.junit.Before fun initializeWorkerHost() {
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
    }

    private fun pair(): Pair<String, String> {
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        MigratedDomainStores.initialize(app)
        DigitalLifeProfileStore.initialize(app)
        DigitalWorldStore.initialize(app)
        CharacterInnerLifeStore.initialize(app)
        ResidentSocialMailbox.initialize(app)
        val ids = (1..2).map { index ->
            val role = MigratedDomainStores.characters.create("通信$index-${UUID.randomUUID()}")
            DigitalLifeProfileStore.registerNewLife(role.characterId, role.displayName, "数字生命",
                Instant.now().minusSeconds(7 * 86_400))
            assertTrue(DigitalWorldStore.performAction(role.characterId, "visit_public_place",
                JSONObject().put("locationCode", DigitalWorldPublicPlaces.COURTYARD)).success)
            role.characterId
        }
        return ids[0] to ids[1]
    }

    @Test fun busyInboxDoesNotEraseAnOlderFriendsConversationAndWithdrawalStillApplies() {
        val (oldFriend, viewer) = pair()
        val (busyFriend, outsider) = pair()
        val old = ResidentSocialMailbox.send(oldFriend, viewer, "下次接着聊院子里的花",
            at = Instant.now().minusSeconds(90))
        repeat(10) { ResidentSocialMailbox.send(busyFriend, viewer, "另一段聊天-$it") }
        assertFalse(ResidentSocialMailbox.inbox(viewer, 8).any { it.id == old.id })
        assertEquals(old.id, ResidentSocialMailbox.latestByContact(viewer)[oldFriend]?.id)
        assertFalse(ResidentSocialMailbox.latestByContact(outsider).values.any { it.id == old.id })
        SharedExperienceTimeline.deleteEvent(ResidentSocialMailbox.evidenceId(old, viewer))
        assertFalse(ResidentSocialMailbox.latestByContact(viewer).values.any { it.id == old.id })
    }

    @Test(timeout = 60_000) fun failedChosenReplyKeepsIncomingLetterAndLaterLettersForNextDecision() = kotlinx.coroutines.runBlocking {
        val (sender, receiver) = pair()
        val (laterSender, _) = pair()
        val first = ResidentSocialMailbox.send(sender, receiver, "你答应的事后来怎么样了？")
        val later = ResidentSocialMailbox.send(laterSender, receiver, "另一件事，也想听听你的意见。")
        val frozen = ResidentSocialMailbox.pendingIncoming(receiver)
        val failed = OrderedCharacterActions.execute(app, receiver,
            org.json.JSONArray().put(JSONObject().put("tool", "send_character_message")
                .put("args", JSONObject().put("targetCharacterId", sender).put("text", ""))),
            requestId = "mail-failed-${UUID.randomUUID()}")
        assertEquals(setOf(sender), failed.attemptedMailTargets)
        assertTrue(failed.completedMailTargets.isEmpty())
        assertTrue(ResidentSocialMailbox.consideredPrefix(frozen,
            failed.attemptedMailTargets - failed.completedMailTargets).isEmpty())
        assertEquals(listOf(first.id, later.id), ResidentSocialMailbox.pendingIncoming(receiver).map { it.id })

        val delivered = OrderedCharacterActions.execute(app, receiver,
            org.json.JSONArray().put(JSONObject().put("tool", "send_character_message")
                .put("args", JSONObject().put("targetCharacterId", sender)
                    .put("text", "我还在核实，先告诉你目前的进展。"))),
            requestId = "mail-sent-${UUID.randomUUID()}")
        assertEquals(setOf(sender), delivered.completedMailTargets)
        assertEquals(frozen.map { it.id }, ResidentSocialMailbox.consideredPrefix(frozen,
            delivered.attemptedMailTargets - delivered.completedMailTargets).map { it.id })
        assertTrue(ResidentSocialMailbox.acknowledgeIncoming(receiver, frozen.last().id))
        assertTrue(ResidentSocialMailbox.pendingIncoming(receiver).isEmpty())
        assertTrue(ResidentSocialMailbox.inbox(sender).any {
            it.fromId == receiver && it.content == "我还在核实，先告诉你目前的进展。" })
    }

    @Test fun currentPeerInputAndHistoryStaySeparateFromOwnerAndUnrelatedLetters() {
        val (sender, receiver) = pair()
        val (other, outsider) = pair()
        val old = ResidentSocialMailbox.send(sender, receiver, "旧话题标记",
            at = Instant.now().minusSeconds(60))
        assertTrue(ResidentSocialMailbox.acknowledgeIncoming(receiver, old.id))
        ResidentSocialMailbox.send(other, outsider, "无关私信标记")
        val latest = ResidentSocialMailbox.send(sender, receiver, "新来信标记")
        val pending = ResidentSocialMailbox.pendingIncoming(receiver)
        assertTrue(pending.any { it.id == latest.id })
        val query = ResidentSocialMailbox.incomingRecallText(receiver, pending)
        assertTrue(query.contains("新来信标记"))
        assertTrue(query.contains(sender))
        assertFalse(query.contains("旧话题标记"))
        val scene = ResidentSocialMailbox.incomingThreadContext(receiver, pending)
        assertTrue(scene.contains("旧话题标记"))
        assertFalse(scene.contains("新来信标记"))
        assertFalse(scene.contains("无关私信标记"))
        SharedExperienceTimeline.deleteEvent(ResidentSocialMailbox.evidenceId(old, receiver))
        assertFalse(ResidentSocialMailbox.incomingThreadContext(receiver, pending).contains("旧话题标记"))
    }

    @Test fun mailCursorNeverCrossesAnEarlierFailedReplyEvenWhenLaterOneSucceeded() {
        val (sender, receiver) = pair()
        val (other, _) = pair()
        val first = ResidentSocialMailbox.send(sender, receiver, "第一封")
        val second = ResidentSocialMailbox.send(other, receiver, "第二封")
        assertEquals(emptyList<String>(), ResidentSocialMailbox.consideredPrefix(
            listOf(first, second), setOf(sender)).map { it.id })
        assertEquals(listOf(first.id), ResidentSocialMailbox.consideredPrefix(
            listOf(first, second), setOf(other)).map { it.id })
        assertEquals(listOf(first.id, second.id), ResidentSocialMailbox.consideredPrefix(
            listOf(first, second), emptySet()).map { it.id })
    }

    @Test fun realLetterEntersPerceptionAndOwnRelationshipWithoutCreatingAUserInteraction() {
        val (sender, receiver) = pair()
        val now = Instant.now()
        val sent = ResidentSocialMailbox.send(sender, receiver, "谢谢你记得上次的话题。", at = now)
        val event = SharedExperienceTimeline.eventsByIds(receiver,
            listOf(ResidentSocialMailbox.evidenceId(sent, receiver))).single()
        val pending = CharacterPerceptionContext.pending(app, receiver, now.plusSeconds(1))
        assertTrue(pending.any { it.id == event.id })
        val stimulus = CharacterPerceptionContext.stimulus(event)
        assertEquals(setOf(sender), stimulus.socialIds)
        CharacterInnerLifeStore.observe(receiver, event.id, stimulus.description,
            JSONObject().put("social", JSONObject().put("targetId", sender)
                .put("interpretation", "他还记得我们聊过的事")
                .put("reason", "实际收到来信")), stimulus.socialIds, now)
        assertNotNull(CharacterSocialRelationship.perspective(receiver, sender))
        assertNull(CharacterSocialRelationship.perspective(receiver, "user"))
        assertTrue(CharacterSocialRelationship.snapshot(receiver, sender).knowsEachOther)
        assertTrue(CharacterSocialRelationship.snapshot(receiver, sender).shortContext().contains("私信"))

        SharedExperienceTimeline.deleteEvent(event.id)
        assertNull(CharacterSocialRelationship.perspective(receiver, sender))
        assertTrue(ResidentSocialMailbox.pendingIncoming(receiver).isEmpty())
        assertFalse(ResidentSocialMailbox.inbox(receiver).any { it.id == sent.id })
        // The other participant's independently saved original is retained.
        assertTrue(ResidentSocialMailbox.inbox(sender).any { it.id == sent.id })
    }

    @Test fun offlineLetterSurvivesAmbientWindowAndOnlyAcknowledgesTheConsideredBatch() {
        val (sender, receiver) = pair()
        val now = Instant.now()
        val first = ResidentSocialMailbox.send(sender, receiver, "前天收到的信", at = now.minusSeconds(2 * 86_400))
        val frozen = ResidentSocialMailbox.pendingIncoming(receiver)
        val second = ResidentSocialMailbox.send(sender, receiver, "你思考期间才到的信", at = now)
        assertTrue(CharacterPerceptionContext.pending(app, receiver, now.plusSeconds(1))
            .any { it.id == ResidentSocialMailbox.evidenceId(first, receiver) })
        assertTrue(ResidentSocialMailbox.acknowledgeIncoming(receiver, frozen.last().id))
        assertEquals(listOf(second.id), ResidentSocialMailbox.pendingIncoming(receiver).map { it.id })
        assertTrue(ResidentSocialMailbox.pendingIncoming(sender).isEmpty())
        assertTrue(ResidentSocialMailbox.acknowledgeIncoming(receiver, second.id))
        assertTrue(ResidentSocialMailbox.acknowledgeIncoming(receiver, first.id))
        assertTrue(ResidentSocialMailbox.pendingIncoming(receiver).isEmpty())
    }

    @Test fun editedSourceAndUnrelatedCharacterCannotRecallTheOldLetter() {
        val (sender, receiver) = pair()
        val letter = ResidentSocialMailbox.send(sender, receiver, "随后撤回的旧信")
        val id = ResidentSocialMailbox.evidenceId(letter, receiver)
        val event = SharedExperienceTimeline.eventsByIds(receiver, listOf(id)).single()
        SharedExperienceTimeline.record(id, receiver, event.channel, event.speaker,
            "原始内容已经修正", event.occurredAt, triggerExtraction = false,
            source = event.source, evidenceKind = event.evidenceKind)
        assertFalse(ResidentSocialMailbox.inbox(receiver).any { it.id == letter.id })
        assertTrue(ResidentSocialMailbox.pendingIncoming(receiver).isEmpty())
        assertTrue(ResidentSocialMailbox.inbox("unrelated-${UUID.randomUUID()}").isEmpty())
    }

    @Test(timeout = 60_000) fun callTakingOverAnUnsentDecisionDoesNotConsumeIncomingMail() = kotlinx.coroutines.runBlocking {
        initializeBackgroundRuntime(app)
        val (sender, receiver) = pair()
        val chat = MigratedDomainStores.chat.ensureConversation(receiver, "来信处理测试")
        val letter = ResidentSocialMailbox.send(sender, receiver, "这条信仍然需要你亲自决定")
        val server = okhttp3.mockwebserver.MockWebServer()
        val completionRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val receiverName = MigratedDomainStores.characters.get(receiver).displayName
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                val isCompletion = request.path?.contains("/chat/completions") == true ||
                    request.path?.endsWith("/messages") == true
                // The test runner also permits unrelated resident background workers.
                // Their requests share this mock server but are NOT this receiver's decision.
                if (isCompletion && request.body.clone().readUtf8().contains(receiverName)) {
                    completionRequests.incrementAndGet()
                    CompanionPresenceStore.beginCall(receiver)
                }
                return okhttp3.mockwebserver.MockResponse().setBody(
                    """{"choices":[{"message":{"content":"{\"action\":\"silent\",\"reason\":\"暂时不回复\"}"}}]}""")
            }
        }
        server.start()
        try {
            val store = com.jiacimu.lulu.ai.LuluAiServices.connectionStore
            val config = store.saveConfiguration(null, "test", server.url("/").toString(), "test")
            store.addArchive(config.id, "test")
            ProactivePerceptionRuntime.runDueCycle(app, "用户手动唤醒·私信处理测试",
                receiver, force = true)
            // Transport discovery/health requests are not autonomous decisions.
            // Only model-completion requests can take ownership of this decision.
            // The mailbox contract does not promise a fixed number of HTTP requests:
            // model retries or parallel residents may legitimately share this mock host.
            assertTrue("The receiver must have reached the model before call takeover",
                completionRequests.get() >= 1)
            assertTrue(CompanionPresenceStore.isInCall(receiver))
            assertEquals(listOf(letter.id), ResidentSocialMailbox.pendingIncoming(receiver).map { it.id })
        } finally {
            CompanionPresenceStore.finishCall(receiver)
            OnlineChatBatchStore.cancel(app, receiver)
            com.jiacimu.lulu.ChatReplyTaskManager.stop(chat.id)
            server.shutdown()
        }
    }
}
