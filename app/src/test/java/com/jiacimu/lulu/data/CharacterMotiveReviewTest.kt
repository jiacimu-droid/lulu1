package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterMotiveReviewTest {
    private fun motive() = JSONObject("""{"id":"g","status":"active","aim":"接着读这本书",
        "nextStep":"看下一章","reviewAfter":"2026-10-18T15:30:00Z","planEvidenceId":"real-source"}""")

    @Test fun sleepHandoffRecoversOneUnresolvedActionableGoalWithoutInventingCompletion() {
        val now = Instant.parse("2026-10-18T15:00:00Z")
        val m = motive().apply {
            remove("reviewAfter")
            put("createdAt", now.minusSeconds(60).toString())
            put("status", "waiting_feedback")
        }
        assertTrue(CharacterMotiveProgress.ensureSleepHandoff(m, now))
        val recovery = CharacterMotiveReview.from(m)!!
        assertTrue(recovery.sleepRecovery)
        assertEquals(now.plusSeconds(150), recovery.dueAt)
        assertFalse(CharacterMotiveProgress.ensureSleepHandoff(m, now.plusSeconds(10)))
        CharacterMotiveProgress.consumeAttentionDue(m, recovery.dueAt)
        assertFalse(CharacterMotiveProgress.ensureSleepHandoff(m, recovery.dueAt))
        assertEquals("waiting_feedback", m.optString("status"))
        m.put("outcomes", JSONArray().put(JSONObject().put("id", "new-real-attempt")
            .put("at", recovery.dueAt.toString())))
        assertTrue(CharacterMotiveProgress.ensureSleepHandoff(m, recovery.dueAt))
        CharacterMotiveProgress.applyPlan(m, JSONObject().put("reviewEverySeconds", 0),
            "role-chose-normal", recovery.dueAt)
        assertFalse(m.has("sleepReviewAt"))
        assertFalse(CharacterMotiveProgress.ensureSleepHandoff(m, recovery.dueAt))
        m.put("status", "paused")
        assertNull(CharacterMotiveReview.from(m))
    }

    @Test fun revisionPauseAndClaimInvalidateOnlyTheMatchingPlan() {
        val m = motive()
        val original = CharacterMotiveReview.from(m)!!
        m.put("status", "paused")
        assertNull(CharacterMotiveReview.from(m))
        m.put("status", "active").put("reviewedPlan", original.token)
        assertNull(CharacterMotiveReview.from(m))
        m.put("reviewAfter", "2026-10-18T16:30:00Z")
        assertNotEquals(original.token, CharacterMotiveReview.from(m)!!.token)
        m.remove("reviewAfter")
        assertNull(CharacterMotiveReview.from(m))
    }

    @Test fun nativeWakeUsesEarliestAuthoredReviewAndTracksRevisionWithoutFallbackAlarms() {
        val now = Instant.parse("2026-10-18T15:00:00Z")
        val goal = motive().apply { remove("reviewAfter"); put("targetAt", now.plusSeconds(900).toString()) }
        val fallback = motive().apply {
            put("id", "fallback"); remove("reviewAfter"); put("fallbackReviewAt", now.plusSeconds(30).toString())
        }
        val state = JSONObject().put("motives", JSONArray().put(fallback).put(goal))
        val deadline = CharacterMotiveReview.nativeCandidate(state, now)!!
        assertEquals(now.plusSeconds(900), deadline.dueAt)
        CharacterMotiveProgress.applyPlan(goal, JSONObject().put("reviewAfter", now.plusSeconds(120).toString()),
            "new-plan", now)
        val revised = CharacterMotiveReview.nativeCandidate(state, now)!!
        assertEquals(now.plusSeconds(120), revised.dueAt)
        assertNotEquals(deadline.token, revised.token)
        goal.put("status", "paused")
        assertNull(CharacterMotiveReview.nativeCandidate(state, now))
    }

    @Test fun currentNewMotivesHaveAStableOrderedSchedulingProjection() {
        val first = motive()
        val second = motive().put("id", "later").put("reviewAfter", "2026-10-18T17:00:00Z")
        val state = JSONObject().put("motives", JSONArray().put(second).put(first))
        assertEquals(listOf("g", "later"), CharacterMotiveReview.pending(state).map { it.id })
        assertEquals(CharacterMotiveReview.from(first), CharacterMotiveReview.from(JSONObject(first.toString())))
    }

    @Test fun changedWaitingConditionDoesNotReplayAnAlreadyReviewedPastAppointment() {
        val m = motive()
        val plan = CharacterMotiveReview.from(m)!!
        val now = plan.dueAt.plusSeconds(1)
        m.put("reviewedPlan", plan.token).put("reviewedAt", now.toString())
            .put("waitingFor", "等真实效果，而不是再执行旧动作")
        CharacterMotiveProgress.ensureFollowUp(m, now.plusSeconds(7200), now)
        assertTrue(CharacterMotiveReview.from(m)!!.fallback)
        assertTrue(CharacterMotiveReview.from(m)!!.dueAt.isAfter(now))
        CharacterMotiveProgress.applyPlan(m, JSONObject().put("nextStep", "改用另一种办法"), "revision", now)
        assertFalse(m.has("reviewAfter"))
    }

    @Test fun overnightQuietHoursMoveTheOpportunityToLocalMorning() {
        val due = Instant.parse("2026-10-18T15:30:00Z") // 23:30 in Shanghai
        // Quiet hours are now opt-in per person: an explicitly enabled policy
        // still defers a 23:30 local review, while the default does not.
        assertEquals(Instant.parse("2026-10-18T23:00:00Z"), CharacterMotiveReview.eligibleAt(
            due, ProactivePerceptionPolicy(quietHoursEnabled = true),
            ZoneId.of("Asia/Shanghai")))
        assertEquals(due, CharacterMotiveReview.eligibleAt(due,
            ProactivePerceptionPolicy(), ZoneId.of("Asia/Shanghai")))
    }

    @Test fun oneClaimPersistsAndCoalescesDueGoalsWithoutConsumingFuturePlans() {
        val context = org.robolectric.RuntimeEnvironment.getApplication() as android.content.Context
        // This test seeds the authoritative JSON exactly as process restoration reads it.
        CharacterInnerLifeStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CharacterInnerLifeStore, null)
        CharacterInnerLifeStore.initialize(context)
        val first = motive()
        val second = motive().put("id", "also-due")
        val future = motive().put("id", "future").put("reviewAfter", "2026-10-19T15:30:00Z")
        val state = JSONObject().put("motives", JSONArray().put(first).put(second).put(future))
        context.getSharedPreferences("lulu_inner_life_v1", 0).edit()
            .putString("review-owner", state.toString()).commit()
        val plan = CharacterMotiveReview.from(first)!!
        val now = Instant.parse("2026-10-18T15:30:01Z")
        assertTrue(CharacterInnerLifeStore.claimMotiveReview("review-owner", plan.id, plan.token, now))
        assertFalse(CharacterInnerLifeStore.claimMotiveReview("review-owner", plan.id, plan.token, now))
        val next = CharacterMotiveReview.pending(CharacterInnerLifeStore.snapshot("review-owner"))
        assertEquals(setOf("g", "also-due", "future"), next.map { it.id }.toSet())
        assertTrue(next.filter { it.id != "future" }.all { it.fallback && it.dueAt.isAfter(now) })
        assertFalse(next.single { it.id == "future" }.fallback)
    }

    @Test fun finalVoiceAndExactReviewVersionsPersistTogetherWithoutConsumingRevisedPlan() {
        val context = org.robolectric.RuntimeEnvironment.getApplication() as android.content.Context
        CharacterInnerLifeStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CharacterInnerLifeStore, null)
        CharacterInnerLifeStore.initialize(context)
        val role = "private-turn-batch-test"
        val now = Instant.now()
        CharacterInnerLifeStore.clear(role)
        val first = motive().put("reviewAfter", now.minusSeconds(60).toString())
        val second = motive().put("id", "second").put("reviewAfter", now.minusSeconds(30).toString())
        val changed = motive().put("id", "changed").put("reviewAfter", now.minusSeconds(90).toString())
        val oldPlans = listOf(first, second, changed).map { CharacterMotiveReview.from(it)!! }
        changed.put("reviewAfter", now.plusSeconds(600).toString())
        val revisedPlan = CharacterMotiveReview.from(changed)!!
        val state = JSONObject().put("motives", JSONArray().put(first).put(second).put(changed))
        context.getSharedPreferences("lulu_inner_life_v1", 0).edit()
            .putString(role, state.toString()).commit()
        try {
            val revisionBefore = CharacterInnerLifeStore.revisions.value
            CharacterInnerLifeStore.finishPrivateTurn(role, "voice-source", "这件事需要记住",
                true, "cause", now, oldPlans)
            assertEquals(revisionBefore + 1, CharacterInnerLifeStore.revisions.value)
            val saved = CharacterInnerLifeStore.snapshot(role)
            assertEquals("voice-source", saved.getJSONArray("innerVoices").getJSONObject(0).getString("evidenceId"))
            val pending = CharacterMotiveReview.pending(saved)
            assertEquals(2, pending.count { it.id != "changed" && it.fallback })
            assertEquals(revisedPlan, pending.single { it.id == "changed" })
            val after = CharacterInnerLifeStore.revisions.value
            CharacterInnerLifeStore.finishPrivateTurn(role, "voice-source", "这件事需要记住",
                true, "cause", now, oldPlans)
            assertEquals(after, CharacterInnerLifeStore.revisions.value)
        } finally {
            CharacterInnerLifeStore.clear(role)
        }
    }

    @Test fun reviewTokenRemainsCompatibleWithExistingPersistedSha256() {
        val m = motive()
        val material = listOf("g", "2026-10-18T15:30:00Z", "real-source", "看下一章", "").joinToString("\u0000")
        val original = java.security.MessageDigest.getInstance("SHA-256").digest(material.toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(original, CharacterMotiveReview.from(m)!!.token)
    }

    @Test fun authoredAttentionAndDeadlineUseTheSameGoalReviewProjection() {
        val now = Instant.parse("2026-10-18T15:00:00Z")
        val m = motive().apply { remove("reviewAfter") }
        CharacterMotiveProgress.applyPlan(m, JSONObject().put("reviewEverySeconds", 60)
            .put("targetAt", now.plusSeconds(900).toString()), "attention", now)
        val first = CharacterMotiveReview.from(m)!!
        assertTrue(first.attention)
        assertFalse(first.fallback)
        assertEquals(now.plusSeconds(60), first.dueAt)
        // A duplicate choice cannot postpone the already pending review.
        CharacterMotiveProgress.applyPlan(m, JSONObject().put("reviewEverySeconds", 60),
            "renewed", now.plusSeconds(15))
        assertEquals(first.dueAt, CharacterMotiveReview.from(m)!!.dueAt)
        m.put("reviewedAt", first.dueAt.toString())
        CharacterMotiveProgress.consumeAttentionDue(m, first.dueAt)
        CharacterMotiveProgress.ensureFollowUp(m, now.plusSeconds(7200), first.dueAt)
        assertEquals(now.plusSeconds(120), CharacterMotiveReview.from(m)!!.dueAt)
        CharacterMotiveProgress.applyPlan(m, JSONObject().put("reviewEverySeconds", 0),
            "normal", first.dueAt)
        assertFalse(CharacterMotiveReview.from(m)!!.attention)
        assertEquals(now.plusSeconds(900), CharacterMotiveReview.from(m)!!.dueAt)
        assertEquals("active", m.optString("status"))
        m.put("status", "paused")
        assertNull(CharacterMotiveReview.from(m))
    }

    @Test fun attentionLeaseIsBoundedAndNeverTreatsTimeOrReceiptAsGoalCompletion() {
        val now = Instant.parse("2026-10-18T15:00:00Z")
        val m = motive().apply { remove("reviewAfter") }
        CharacterMotiveProgress.applyPlan(m, JSONObject().put("reviewEverySeconds", 60)
            .put("reviewUntil", now.plusSeconds(86_400).toString()), "chosen", now)
        assertEquals(now.plusSeconds(1800), CharacterMotiveProgress.attentionUntil(m))
        CharacterMotiveProgress.applyPlan(m, JSONObject().put("reviewEverySeconds", 1), "invalid", now)
        assertEquals(60L, CharacterMotiveProgress.attentionInterval(m))
        CharacterMotiveProgress.ensureFollowUp(m, now.plusSeconds(7200), now.plusSeconds(1801))
        assertTrue(CharacterMotiveReview.from(m)!!.fallback)
        assertEquals("active", m.optString("status"))
        assertFalse(m.has("reviewEverySeconds"))
    }

    @Test fun lateByHalfAnHourStillGetsARealCharacterReviewInsteadOfVanishing() {
        val due = Instant.parse("2026-11-17T15:54:00Z")
        assertFalse(CharacterMotiveReview.tooLateForDedicatedReview(
            due, due.plusSeconds(35 * 60)))
        assertFalse(CharacterMotiveReview.tooLateForDedicatedReview(
            due, due.plusSeconds(3 * 3600)))
        assertTrue(CharacterMotiveReview.tooLateForDedicatedReview(
            due, due.plusSeconds(3 * 3600 + 1)))
    }

    @Test fun lateAlarmDefersWithoutFalselyRecordingAnActualReview() {
        val context = org.robolectric.RuntimeEnvironment.getApplication() as android.content.Context
        CharacterInnerLifeStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
            .set(CharacterInnerLifeStore, null)
        CharacterInnerLifeStore.initialize(context)
        val role = "review-stale-owner"
        val first = motive()
        context.getSharedPreferences("lulu_inner_life_v1", 0).edit()
            .putString(role, JSONObject().put("motives", JSONArray().put(first)).toString()).commit()
        val old = CharacterMotiveReview.from(first)!!
        val now = old.dueAt.plusSeconds(31 * 60)
        assertTrue(CharacterInnerLifeStore.deferStaleMotiveReview(role, old.id, old.token, now))
        val saved = CharacterInnerLifeStore.snapshot(role).getJSONArray("motives").getJSONObject(0)
        assertEquals(old.token, saved.getString("skippedReviewPlan"))
        assertFalse(saved.has("reviewedPlan"))
        assertFalse(saved.has("reviewedAt"))
        assertEquals("active", saved.getString("status"))
        assertEquals("接着读这本书", saved.getString("aim"))
        val next = CharacterMotiveReview.from(saved)!!
        assertTrue(next.fallback)
        assertTrue(next.dueAt.isAfter(now))
        assertFalse(CharacterInnerLifeStore.deferStaleMotiveReview(role, old.id, old.token, now))
        val revised = JSONObject(saved.toString())
            .put("nextStep", "选择新的章节")
            .put("reviewAfter", now.plusSeconds(1800).toString())
        assertFalse(CharacterMotiveReview.from(revised)!!.fallback)
    }
}
