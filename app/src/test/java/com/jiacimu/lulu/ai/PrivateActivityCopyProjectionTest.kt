package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.LuluChatMessage
import org.junit.Assert.*
import org.junit.Test

class PrivateActivityCopyProjectionTest {
    private val p = "紫色纸鹤和窗边的松树".repeat(55)
    private val row = LuluChatMessage(id = "old-one", conversationId = "private-room",
        sender = LuluChatMessage.Sender.User, content = p)
    private val preview = "- 12月17日 22:00｜私聊｜用户真实消息ID=old-one｜已看见/已回应｜" + p.take(500)
    private val cross = "- 12月17日 21:59｜群聊《另一间》｜用户真实消息ID=old-two｜待回复｜" + p.take(500)
    private val heading = ActorSceneWirePolicy.USER_ACTIVITY_HEADING
    private val facts = listOf("【前一栏目】", "真实状态", heading, preview, cross, "【下一栏目】", preview).joinToString("\n")
    private val hit = ModelConversationMessage(ModelConversationMessage.Role.USER, p, setOf("old-one"))
    private val replacement = preview.dropLast(p.take(500).length) + "见本轮新消息前私聊历史倒数第1条用户原话"

    @Test fun preservesIdTimeReplyStatusAndOriginalCrossSceneContent() {
        val expected = listOf("【前一栏目】", "真实状态", heading, replacement, cross, "【下一栏目】", preview).joinToString("\n")
        assertEquals(expected, project())
    }

    @Test fun unrelatedMultilineSourcesRemainByteIdentical() {
        val prefix = "【引文原始断句】\r\n第一行\r\n"
        val suffix = "\n原件末行\r\n"
        assertEquals(prefix + project() + suffix, project(source = prefix + facts + suffix))
    }

    @Test fun refusesMissingChangedOrAmbiguousOriginalAndClippedPreview() {
        assertEquals(facts, project(prior = emptyList()))
        assertEquals(facts, project(prior = listOf(hit, hit)))
        assertEquals(facts, project(prior = listOf(hit.copy(content = p + "更正"))))
        assertEquals(facts, project(prior = listOf(hit.copy(role = ModelConversationMessage.Role.ASSISTANT))))
        assertEquals(facts, project(prior = listOf(hit.copy(sourceMessageIds = setOf(row.id, "other")))))
        assertEquals(facts, project(prior = listOf(hit.copy(sourceMessageIds = setOf("other")))))
        assertEquals(facts, project(copies = mapOf(row to preview.dropLast(17))))
        assertEquals(facts, project(copies = mapOf(row.copy(replyToMessageId = "old-quote") to preview)))
        assertEquals(facts, project(copies = mapOf(row.copy(conversationId = "other-private") to preview)))
        assertEquals(facts, project(copies = mapOf(row.copy(id = "old-two") to cross)))
        assertEquals(facts, project(copies = mapOf(row.copy(status = LuluChatMessage.Status.Sending) to preview)))
        assertEquals(facts, project(unavailable = setOf(row.id)))
        assertEquals(facts + "\n" + heading, project(source = facts + "\n" + heading))
    }

    private fun project(prior: List<ModelConversationMessage> = listOf(hit),
                        copies: Map<LuluChatMessage, String> = mapOf(row to preview),
                        unavailable: Set<String> = emptySet(), source: String = facts) =
        ActorSceneWirePolicy.sharePrivateActivityCopies(source, "private-room", prior, copies, unavailable)
}
