package com.jiacimu.lulu.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

// Exercise Android’s real JSONObject implementation, not the JVM Android stub.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class DriveStateTest {
    private fun reading(input: DriveInput, kind: DriveKind) =
        DriveState.snapshot(input).first { it.kind == kind }

    @Test fun gapsAndCountsAreEvidenceNotPsychologicalScores() {
        for (gap in listOf(0L, 1L, 48L, 10000L)) {
            val input = DriveInput(socialGapHours = gap, peerSocialGapHours = gap,
                explorationGapHours = gap, gameGapHours = gap, openQuestions = 10,
                openItems = 20, sharingUrge = 100.0)
            for (kind in listOf(DriveKind.AFFILIATION, DriveKind.PEER_AFFILIATION,
                DriveKind.CURIOSITY, DriveKind.PLAY, DriveKind.CARE, DriveKind.EXPRESSION)) {
                assertFalse(reading(input, kind).evidenceKnown)
                assertEquals("未知", reading(input, kind).displayValue())
            }
        }
    }

    @Test fun sameContactCanProduceDifferentWishesAndZeroIsExplicit() {
        val facts = DriveInput(socialGapHours = 0, openItems = 6)
        for (value in listOf(0.0, 0.2, 0.95)) {
            val own = facts.copy(authoredDrives = listOf(DriveReading(DriveKind.AFFILIATION, value, "本人想法")))
            assertEquals(value, reading(own, DriveKind.AFFILIATION).value, 0.0001)
            assertTrue(reading(own, DriveKind.AFFILIATION).evidenceKnown)
            assertTrue(reading(own, DriveKind.AFFILIATION).basis.contains("0小时"))
        }
        val own = facts.copy(authoredDrives = listOf(DriveReading(DriveKind.CARE, 0.3, "本人判断")))
        assertEquals(0.3, reading(own, DriveKind.CARE).value, 0.0001)
    }

    @Test fun bodySimulationRemainsAuthoritativeAndIgnoresOldSelfScores() {
        val input = DriveInput(foodWant = 70.0, drinkWant = 120.0, sharingUrge = 35.0)
        assertEquals(0.7, reading(input, DriveKind.FOOD).value, 0.0001)
        assertEquals(1.0, reading(input, DriveKind.DRINK).value, 0.0001)
        assertFalse(reading(input, DriveKind.EXPRESSION).evidenceKnown)
        val own = input.copy(authoredDrives = listOf(DriveReading(DriveKind.FOOD, 0.2, "暂时不想吃")))
        assertEquals(0.7, reading(own, DriveKind.FOOD).value, 0.0001)
        assertFalse(CharacterMotiveDrive.normalizeMoment(JSONArray().put(JSONObject()
            .put("kind", "food").put("strength", 20).put("why", "嘴馋"))).length() > 0)
    }

    @Test fun missingEvidenceAndRetiredBodyMetricsStayUnknown() {
        val input = DriveInput(directContactKnown = false, explorationKnown = false,
            gameKnown = false, energy = 35.0, sleepPressure = 40.0,
            authoredDrives = listOf(DriveReading(DriveKind.CREATION, 0.8, "本人想画画")))
        val snapshot = DriveState.snapshot(input)
        assertTrue(reading(input, DriveKind.AFFILIATION).basis.contains("未见"))
        assertTrue(reading(input, DriveKind.PLAY).basis.contains("未见玩乐记录"))
        assertFalse(snapshot.any { it.kind == DriveKind.REST })
        assertEquals(DriveKind.CREATION, DriveState.strongest(snapshot)?.kind)
        assertTrue(DriveState.render(snapshot).contains("本人想画画"))
    }

    @Test fun momentaryDesireUsesLatestValidAssessmentWithoutGoal() {
        val now = Instant.parse("2026-12-04T15:00:00Z")
        fun entry(id: String, at: Instant, strength: Double) = JSONObject()
            .put("evidenceId", id).put("driveEvidenceRevision", 1).put("at", at.toString())
            .put("appraisal", JSONObject().put("drives", JSONArray().put(JSONObject()
                .put("kind", "affiliation").put("strength", strength).put("why", "本人缘由"))))
        val history = JSONArray().put(entry("old", now.minusSeconds(60), 30.0))
            .put(entry("new", now, 95.0)).put(entry("bad", now, 101.0))
        val first = CharacterMotiveDrive.projectMoment(history, now) { _, _ -> true }.single()
        assertEquals(0.95, first.value, 0.0001)
        val afterDeletion = CharacterMotiveDrive.projectMoment(history, now) { id, _ -> id == "old" }.single()
        assertEquals(0.3, afterDeletion.value, 0.0001)
        assertTrue(CharacterMotiveDrive.projectMoment(history, now) { _, _ -> false }.isEmpty())
    }
}
