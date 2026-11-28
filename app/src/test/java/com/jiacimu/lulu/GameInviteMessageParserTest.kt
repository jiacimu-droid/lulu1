package com.jiacimu.lulu

import com.jiacimu.lulu.games.GameInvitationCatalog
import com.jiacimu.lulu.data.gameInvitationOutgoingContents
import com.jiacimu.lulu.data.gameInviteReplyDelivery
import com.jiacimu.lulu.data.LuluChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GameInviteMessageParserTest {
    @Test fun everyCurrentGameHallInviteUsesCanonicalTitleAndSafeRoute() {
        GameInvitationCatalog.titles.forEach { (id, title) ->
            val parsed = parseGameInvite("[游戏邀约|$id|旧标题或伪造名称] 走，来玩这一局")
            assertEquals(id, parsed?.gameId)
            assertEquals(title, parsed?.title)
            assertEquals("走，来玩这一局", parsed?.message)
        }
    }

    @Test fun optionalInviteWordsAreSeparatePersistedMessagesBeforeTheCleanCard() {
        val text = "要不要先来一局？" + SemanticBubbleSeparator + "我当出题者也可以。"
        val messages = gameInvitationOutgoingContents("turtle_soup", "海龟汤", text)
        assertEquals(
            listOf("要不要先来一局？", "我当出题者也可以。", "[游戏邀约|turtle_soup|海龟汤]"),
            messages,
        )
        assertEquals("", parseGameInvite(messages.last())?.message)
        assertNull(parseGameInvite(messages.first()))
    }

    @Test fun inviteWithoutWordsDoesNotGenerateCannedSpeech() {
        val messages = gameInvitationOutgoingContents("memory_match", "记忆配对", "  ")
        assertEquals(listOf("[游戏邀约|memory_match|记忆配对]"), messages)
        assertEquals("", parseGameInvite(messages.single())?.message)
    }

    private fun user(id: String) = LuluChatMessage(id = id, conversationId = "chat",
        sender = LuluChatMessage.Sender.User, content = "想一起玩")
    private fun role(id: String, text: String, actor: String = "role",
                     status: LuluChatMessage.Status = LuluChatMessage.Status.Sent,
                     onBehalf: Boolean = false) = LuluChatMessage(id = id, conversationId = "chat",
        sender = LuluChatMessage.Sender.Character, content = text, status = status,
        authorCharacterId = actor, onBehalfByOwner = onBehalf)

    @Test fun sameSourceDeliveredReplyOwnsWordsAndDuplicateCardIsReused() {
        val delivered = listOf(user("u1"),
            role("r1", "我陪你玩，进来挑一碗"),
            role("r2", "先说好，吓到了可别赖账"))
        val reply = gameInviteReplyDelivery(delivered, setOf("u1"), "role", "turtle_soup")
        assertEquals(true, reply.hasSpeech)
        assertNull(reply.existingCardId)
        assertEquals(listOf("[游戏邀约|turtle_soup|海龟汤]"),
            gameInvitationOutgoingContents("turtle_soup", "海龟汤",
                if (reply.hasSpeech) "" else "汤端上桌了，挑一碗我陪你盘"))
        val withCard = delivered + role("card", "[游戏邀约|turtle_soup|海龟汤]")
        assertEquals("card", gameInviteReplyDelivery(withCard, setOf("u1"),
            "role", "turtle_soup").existingCardId)
        assertNull(gameInviteReplyDelivery(withCard, setOf("u1"),
            "role", "memory_match").existingCardId)
    }

    @Test fun independentOrNewTurnDoesNotInheritEarlierInvitationOrSpeech() {
        val messages = listOf(user("u1"), role("r1", "一起玩"),
            role("card", "[游戏邀约|turtle_soup|海龟汤]"), user("u2"))
        for (source in listOf(emptySet(), setOf("u1"), setOf("u2"))) {
            val reply = gameInviteReplyDelivery(messages, source, "role", "turtle_soup")
            assertEquals(false, reply.hasSpeech)
            assertNull(reply.existingCardId)
        }
    }

    @Test fun cardsOtherRolesFailedOrOwnerAuthoredMessagesAreNotDeliveredSpeech() {
        val messages = listOf(user("u1"),
            role("other", "另一个人说话", actor = "other"),
            role("failed", "未成功发送", status = LuluChatMessage.Status.Failed),
            role("owner", "主人代发", onBehalf = true),
            role("card", "[游戏邀约|turtle_soup|海龟汤]"))
        val reply = gameInviteReplyDelivery(messages, setOf("u1"), "role", "turtle_soup")
        assertEquals(false, reply.hasSpeech)
        assertEquals("card", reply.existingCardId)
    }

    @Test fun existingInlineInviteTextRemainsReadableOutsideTheCard() {
        val legacy = parseGameInvite("[游戏邀约|turtle_soup|海龟汤] " +
            "这段原本在卡片里的长邀请语，现在应该完整保留在普通聊天气泡，而不是四行省略号。")
        assertEquals("这段原本在卡片里的长邀请语，现在应该完整保留在普通聊天气泡，而不是四行省略号。", legacy?.message)
    }

    @Test fun unknownOrMalformedInvitationsCannotBecomeActionableCards() {
        assertNull(parseGameInvite("[游戏邀约|not_a_game|假游戏] 点击开始"))
        assertNull(parseGameInvite("[游戏邀约|deep_sea_journey|深海回声] 旧消息"))
        assertNull(parseGameInvite("[游戏邀约|relic_escape|迷雾摸金"))
        assertNull(parseGameInvite("咱们去玩迷雾摸金吧"))
    }
}
