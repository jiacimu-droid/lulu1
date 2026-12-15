package com.jiacimu.lulu.data

import com.jiacimu.lulu.PresencePresentation
import java.time.Instant
import java.util.UUID
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34])
class PhoneDeliveredPresenceMoodTest {
    private val chat get() = MigratedDomainStores.chat
    private val store get() = CompanionPresenceStore
    private lateinit var role: String
    private lateinit var room: String

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        store.initialize(app)
        role = MigratedDomainStores.characters.create("合成角色", "只测电话显示").characterId
        room = chat.ensureConversation(role, "合成电话").id
        store.update(role, null, null, "", "平静", "后台主动感知", Instant.now().minusSeconds(10))
    }

    private fun capture(authored: String, source: String): CompanionPresenceState =
        checkNotNull(store.capturePhoneReplyMood(role, authored) {
            store.update(role, "正在通话", "", "", authored, source)
            store.current(role)
        })

    private fun deliver(snapshot: CompanionPresenceState): LuluChatMessage {
        val id = "voice-synthetic-call-agent-" + UUID.randomUUID()
        val message = chat.appendVoiceMessage(room, id, "试读的合成原话。", true)
        store.bindVerifiedDeliveredMessageMoment(role, id, snapshot)
        return message
    }

    private fun anchor(message: LuluChatMessage, owner: String = role): CompanionPresenceState? =
        store.messageAnchorFor(owner, message.createdAt, message.id).state

    private fun mood(snapshot: CompanionPresenceState?): String =
        snapshot?.let { PresencePresentation.stateFields(it).toMap()["心情"] }.orEmpty()

    @Test fun ordinaryAndToolRepliesKeepTheirOwnAcceptedMoodWithoutMarkingTheTop() {
        val first = capture("终于放松了", "电话感知")
        assertTrue(first.messageMoodVerified)
        assertEquals("终于放松了", mood(store.current(role)))
        assertFalse(store.current(role)!!.messageMoodVerified)
        assertNull(store.messageAnchorFor(role, first.updatedAt, "not-delivered").state)
        val old = deliver(first)
        val second = capture("这下踏实了", "通话工具感知")
        assertTrue(second.messageMoodVerified)
        val latest = deliver(second)
        assertEquals("终于放松了", mood(anchor(old)))
        assertEquals("这下踏实了", mood(anchor(latest)))
        assertEquals("这下踏实了", mood(store.current(role)))
        assertNull(anchor(latest, "independent-role"))
        assertTrue(chat.deleteMessage(latest.id))
        assertNull(anchor(latest))
        assertEquals("终于放松了", mood(anchor(old)))
    }

    @Test fun priorAcceptedReportAtToolExitAndOmittedLabelAreNotNewChanges() {
        val first = deliver(capture("放松了", "电话感知"))
        // A real intervening report becomes the reference for the later tool result.
        store.update(role, null, null, "", "平静", "后台主动感知")
        val repeated = capture("平静。", "通话工具感知")
        assertFalse(repeated.messageMoodVerified)
        assertEquals("", mood(anchor(deliver(repeated))))
        val omitted = capture("", "电话感知")
        assertFalse(omitted.messageMoodVerified)
        assertEquals("", mood(anchor(deliver(omitted))))
        assertEquals("平静。", store.latestReportedMood(role)?.mood)
        assertEquals("放松了", mood(anchor(first)))
    }

    @Test fun neitherUncommittedProposalNorCrossRoleSnapshotCanVerifyThisReply() {
        val previous = checkNotNull(store.current(role))
        val proposal = checkNotNull(store.capturePhoneReplyMood(role, "未提交的感受") {
            previous.copy(mood = "未提交的感受", messageMoodVerified = true)
        })
        assertFalse(proposal.messageMoodVerified)
        assertEquals(previous, store.current(role))
        assertEquals("", mood(anchor(deliver(proposal))))
        assertNull(store.capturePhoneReplyMood(role, "没有保存") { null })
        val other = role + "-other"
        val foreign = checkNotNull(store.capturePhoneReplyMood(role, "别的人的心情") {
            store.update(other, null, null, "", "别的人的心情", "电话感知")
            store.current(other)
        })
        assertFalse(foreign.messageMoodVerified)
        assertNull(anchor(deliver(foreign)))
    }
}
