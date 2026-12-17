package com.jiacimu.lulu.data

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
class ResidentMailPromptProjectionTest {
    @Test fun referencesCannotCrossViewerDirectionSnapshotOrDuplicates() {
        val at = Instant.EPOCH
        val mail = ResidentDirectMessage("mail-1", "peer", "me", "一封私人来信的合成外部正文".repeat(12),
            at, "character")
        val preview = mail.content.take(105)
        fun ref(msg: ResidentDirectMessage, pending: List<ResidentDirectMessage> = emptyList(),
            delivered: List<ResidentDirectMessage> = emptyList(), actor: String = "me") =
            CharacterEverydaySocialContext.sharedMailBodyReference(actor, msg, preview, pending, delivered)
        assertEquals("正文见待处理私信", ref(mail, pending = listOf(mail)))
        assertNull(ref(mail, pending = listOf(mail.copy(createdAt = at.plusSeconds(2)))))
        assertNull(ref(mail, pending = listOf(mail.copy(content = mail.content + "改"))))
        assertNull(ref(mail, pending = listOf(mail.copy(id = "same-text-another-id"))))
        assertNull(ref(mail, pending = listOf(mail, mail.copy(author = "owner-on-behalf"))))
        assertNull(ref(mail, pending = listOf(mail), delivered = listOf(mail)))
        assertNull(ref(mail, pending = listOf(mail), actor = "other-person"))
        assertNull(ref(mail, delivered = listOf(mail)))
        val outgoing = mail.copy(fromId = "me", toId = "peer")
        assertEquals("正文见已送达私信", ref(outgoing, delivered = listOf(outgoing)))
        val ownerAuthored = outgoing.copy(author = "owner-on-behalf")
        assertNull(ref(ownerAuthored, delivered = listOf(ownerAuthored)))
        val encodedImage = com.jiacimu.lulu.encodeQqChatImage("content://fixture/local-image",
            caption = "合成图", imageDescription = "画面里的合成物体")
        val imageMail = mail.copy(content = encodedImage)
        assertNotEquals(imageMail.content, imageMail.displayContent)
        assertNull(CharacterEverydaySocialContext.sharedMailBodyReference("me", imageMail,
            encodedImage.take(105), listOf(imageMail), emptyList()))
    }

    @Test fun actualMailboxKeepsOwnedOriginalsAndNoDanglingRefsWhenReceiptIsRemoved() {
        val app = RuntimeEnvironment.getApplication()
        MigratedDomainStores.initialize(app)
        DigitalLifeProfileStore.initialize(app)
        SharedExperienceTimeline.initialize(app)
        ResidentSocialMailbox.initialize(app)
        MomentFriendAccess.initialize(app)
        val role = MigratedDomainStores.characters.create("角色-" + UUID.randomUUID())
        val peerA = MigratedDomainStores.characters.create("好友甲-" + UUID.randomUUID())
        val peerB = MigratedDomainStores.characters.create("好友乙-" + UUID.randomUUID())
        listOf(role, peerA, peerB).forEach {
            DigitalLifeProfileStore.registerNewLife(it.characterId, it.displayName, "合成环境",
                Instant.now().minusSeconds(120))
        }
        val r = role.characterId
        val a = peerA.characterId
        val b = peerB.characterId
        assertTrue(MomentFriendAccess.setFriends(r, a, true))
        assertTrue(MomentFriendAccess.setFriends(r, b, true))
        val sentText = "我是来自甲的那次互动作证。".repeat(10)
        val receivedText = "我是乙自己给你写的真正来信。".repeat(10)
        val sent = ResidentSocialMailbox.send(r, a, sentText)
        val received = ResidentSocialMailbox.send(b, r, receivedText)
        val at = Instant.now()
        val legacy = CharacterEverydaySocialContext.render(r, at)
        val original = CharacterEverydaySocialContext.render(r, at, shareExactMailBodies = true)
        val head = original.substringBefore("【本人已实际送达的数字人物私信")
        val tail = original.substringAfter("本人真实通信的最近片段（旧消息不是新消息）：")
        assertTrue(head.contains("targetCharacterId=$a"))
        assertTrue(head.contains("targetCharacterId=$b"))
        assertTrue(head.contains("mailId=${sent.id}：正文见已送达私信"))
        assertTrue(head.contains("mailId=${received.id}：正文见待处理私信"))
        assertTrue(tail.contains("mailId=${sent.id}；正文见已送达私信"))
        assertTrue(tail.contains("mailId=${received.id}；正文见待处理私信"))
        assertTrue(original.contains("正文=${sentText.take(160)}"))
        assertTrue(head.contains(receivedText))
        val priorRendering = original.replace("mailId=${sent.id}：正文见已送达私信",
            "mailId=${sent.id}：${sentText.take(105)}")
            .replace("mailId=${received.id}：正文见待处理私信",
                "mailId=${received.id}：${receivedText.take(105)}")
            .replace("mailId=${sent.id}；正文见已送达私信", sentText.take(145))
            .replace("mailId=${received.id}；正文见待处理私信", receivedText.take(145))
        assertEquals(legacy, priorRendering)
        val saved = legacy.toByteArray().size - original.toByteArray().size
        println("MAIL_SNAPSHOT_RENDER saved_utf8_bytes=$saved")
        assertTrue(saved > 1_000)
        val labelled = listOf("本人可见的社交与数字世界现场" to original)
        assertEquals(labelled, com.jiacimu.lulu.ai.RelayRequestPressurePolicy.compactSectionPairs(labelled))
        assertEquals(labelled, com.jiacimu.lulu.ai.RelayRequestPressurePolicy.compactForLocalAcp(
            labelled, otherTextBytes = 200_000))
        SharedExperienceTimeline.deleteEvent(ResidentSocialMailbox.evidenceId(sent, r))
        val now = CharacterEverydaySocialContext.render(r, pending = emptyList(), shareExactMailBodies = true)
        assertFalse(now.contains("正文见已送达私信"))
        assertFalse(now.contains("正文见待处理私信"))
        assertTrue(now.contains("最近通信="))
        assertFalse(now.contains(sentText.take(145)))
        assertFalse(now.contains(sent.id))
        assertTrue(now.contains(receivedText.take(145)))
    }
}
