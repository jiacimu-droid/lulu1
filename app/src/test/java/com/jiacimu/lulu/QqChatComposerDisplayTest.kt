package com.jiacimu.lulu

import com.jiacimu.lulu.data.LuluChatMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A compact composer must not hide a sendable photo or show a phantom send. */
class QqChatComposerDisplayTest {
    @Test fun emptyDraftKeepsPlusVisible() {
        assertFalse(qqComposerHasDraft("", null))
        assertFalse(qqComposerHasDraft(" \n\t ", null))
    }

    @Test fun typedTextUsesSendButton() {
        assertTrue(qqComposerHasDraft("你好", null))
    }

    @Test fun photoAloneUsesSendButton() {
        assertTrue(qqComposerHasDraft("", "content://photo/123"))
    }

    @Test fun noPhantomSendForEmptyPhoto() {
        assertFalse(qqComposerHasDraft("", ""))
    }

    @Test fun ordinaryOwnerTextCanBeEditedButOriginalAudioAndReceiptsCannot() {
        val message = LuluChatMessage(conversationId = "chat", sender = LuluChatMessage.Sender.User, content = "你好")
        assertTrue(qqCanEditOwnerMessage(message))
        assertFalse(qqCanEditOwnerMessage(message.copy(sender = LuluChatMessage.Sender.Character)))
        assertFalse(qqCanEditOwnerMessage(message.copy(sender = LuluChatMessage.Sender.System)))
        assertFalse(qqCanEditOwnerMessage(message.copy(voiceNote = true)))
        assertFalse(qqCanEditOwnerMessage(message.copy(id = "voice-example")))
        assertFalse(qqCanEditOwnerMessage(message.copy(status = LuluChatMessage.Status.Sending)))
        assertFalse(qqCanEditOwnerMessage(message.copy(content = "已转账 [数字币凭证|test]")))
    }

}
