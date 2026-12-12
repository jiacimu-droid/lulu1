package com.jiacimu.lulu.data

import android.content.Context
import android.media.session.PlaybackState
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/** No microphone, controller, WorkManager, network, user data or actual calls.
 * Exercise refusal BEFORE device contact and the dispatch guard itself. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class DeferredPhoneMediaGrantTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val role = "media-" + UUID.randomUUID()
    private val id = "$role:synthetic-call:synthetic-turn"
    private val policy get() = app.getSharedPreferences("lulu_execution_policy", 0)
    private val plans get() = app.getSharedPreferences("lulu_deferred_call_media_v1", 0)
    private val action = DeferredCallMediaAction

    private fun grant() = checkNotNull(PhoneMediaGrant.current(app, role))
    private fun change(allow: Boolean) = assertTrue(PhoneMediaGrant.set(app, role, allow))
    private fun plan(epoch: String?, status: String = "queued", trigger: String = "call_end") {
        val json = JSONObject().put("id", id).put("characterId", role)
            .put("callId", "synthetic-call").put("turnId", "synthetic-turn")
            .put("delaySeconds", 60).put("trigger", trigger).put("status", status)
            .put("createdAt", "2026-10-11T02:03:04Z").put("mediaEpoch", epoch)
        assertTrue(plans.edit().putString(id, json.toString()).commit())
    }

    private fun assertRetired() {
        assertFalse(action.execute(app, id))
        val raw = checkNotNull(plans.getString(id, null))
        val row = JSONObject(raw)
        assertEquals("cancelled", row.getString("status"))
        assertEquals("2026-10-11T02:03:04Z", row.getString("createdAt"))
        assertEquals(60, row.getInt("delaySeconds"))
        assertTrue(row.getString("result").contains("未"))
        assertFalse(action.execute(app, id))
        assertEquals(raw, plans.getString(id, null))
    }

    @Test fun oldSwitchMayAuthorizeFreshWorkButCannotLaunderAnOldRow() {
        assertTrue(policy.edit().putBoolean("$role:media", true).commit())
        plan(null)
        assertRetired()
        assertFalse(policy.contains("$role:media_epoch_v1"))
        val first = grant()
        assertEquals(first, grant())
        assertTrue(first.valid(app))
    }

    @Test fun preHangupRevocationRetiresOnlyTheMatchingWaitingCall() {
        change(true)
        plan(grant().epoch, "waiting")
        change(false)
        action.onCallEnded(app, role, "other-call")
        assertEquals("waiting", JSONObject(plans.getString(id, null)!!).getString("status"))
        action.onCallEnded(app, role, "synthetic-call")
        assertEquals("cancelled", JSONObject(plans.getString(id, null)!!).getString("status"))
        assertRetired()
    }

    @Test fun revokeAndRegrantRejectsQueuedAndNowWorkWithoutCallingAnExternalPlayer() {
        for (trigger in listOf("call_end", "in_call", "now")) {
            change(true)
            val old = grant()
            plan(old.epoch, trigger = trigger)
            change(false)
            assertNull(PhoneMediaGrant.current(app, role))
            change(true)
            assertFalse(old.valid(app))
            assertNotEquals(old.epoch, grant().epoch)
            assertRetired()
            val fresh = PhoneMediaDispatch(grant())
            assertTrue(fresh.approve(app, Any(), PlaybackState.STATE_PAUSED, false))
        }
    }

    @Test fun savedResultAndUnrelatedRoleGrantRemainUntouched() {
        change(true)
        val first = grant()
        val other = role + "-2"
        assertTrue(PhoneMediaGrant.set(app, other, true))
        val retained = checkNotNull(PhoneMediaGrant.current(app, other))
        change(true)
        assertEquals(first, grant())
        plan(first.epoch, status = "verified")
        val before = plans.getString(id, null)
        change(false)
        assertFalse(action.execute(app, id))
        assertEquals(before, plans.getString(id, null))
        assertTrue(retained.valid(app))
    }

    @Test fun retiredRoleFailsEvenOnColdWorkerBeforeAnyChatIsOpened() {
        change(true)
        val issued = grant()
        plan(issued.epoch)
        val characters = MigratedDomainStores.characters
        val slot = characters.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
        val retired = characters.javaClass.getDeclaredField("deletedIds").apply { isAccessible = true }
        val original = slot.get(characters)
        val oldIds = retired.get(characters)
        val oldState = characters.settings.value
        try {
            slot.set(characters, null)
            characters.initialize(app)
            characters.update(CharacterSettings(role, "合成角色"))
            assertTrue(characters.deleteUserCharacter(role))
            assertTrue(characters.isDeleted(role))
            // Simulate cold entry: no warm singleton tombstone; policy still true.
            slot.set(characters, null)
            retired.set(characters, emptySet<String>())
            assertTrue(policy.getBoolean("$role:media", false))
            assertRetired()
            assertFalse(issued.valid(app))
            assertFalse(PhoneMediaGrant.set(app, role, true))
            assertTrue(characters.isDeleted(role))
        } finally {
            slot.set(characters, original)
            retired.set(characters, oldIds)
            @Suppress("UNCHECKED_CAST")
            val state = characters.javaClass.getDeclaredField("state").apply { isAccessible = true }
                .get(characters) as kotlinx.coroutines.flow.MutableStateFlow<Map<String, CharacterSettings>>
            state.value = oldState
        }
    }

    @Test fun mediaGuardChecksAgainAfterDiscoveryAndConsumesOnlyOneDispatch() {
        change(true)
        val late = PhoneMediaDispatch(grant())
        val token = Any()
        assertTrue(late.current(app))
        change(false)
        change(true)
        assertFalse(late.approve(app, token, PlaybackState.STATE_PAUSED, false))
        assertNull(late.dispatchedSession)
        val new = PhoneMediaDispatch(grant())
        assertTrue(new.approve(app, token, PlaybackState.STATE_PAUSED, false))
        assertSame(token, new.dispatchedSession)
        assertFalse(new.approve(app, token, PlaybackState.STATE_PAUSED, false))
    }

    @Test fun aPausedPackageIsNotProofOfSamePlaybackAndManualStopIsNotResume() {
        change(true)
        val original = Any()
        val owner = grant()
        fun resume() = PhoneMediaDispatch(owner, expectedSession = original, resume = true)
        assertFalse(resume().approve(app, Any(), PlaybackState.STATE_PAUSED, false))
        assertFalse(resume().approve(app, original, PlaybackState.STATE_STOPPED, false))
        assertFalse(resume().approve(app, original, PlaybackState.STATE_PAUSED, true))
        assertFalse(resume().approve(app, original, PlaybackState.STATE_NONE, false))
        assertTrue(resume().approve(app, original, PlaybackState.STATE_PAUSED, false))
        val pause = PhoneMediaDispatch(owner, expectedSession = original)
        assertFalse(pause.approve(app, original, PlaybackState.STATE_PAUSED, false))
        assertTrue(pause.approve(app, original, PlaybackState.STATE_PLAYING, false))
        change(false)
        change(true)
        assertFalse(resume().approve(app, original, PlaybackState.STATE_PAUSED, false))
    }
}
