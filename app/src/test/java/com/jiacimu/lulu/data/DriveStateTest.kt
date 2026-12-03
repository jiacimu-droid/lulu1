package com.jiacimu.lulu.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Motive upgrade, phase 1: DriveState is pure arithmetic over real gaps
 * and counts. No store, no model call, no Android dependency, so these
 * tests run as plain JUnit.
 */
class DriveStateTest {

    private fun reading(input: DriveInput, kind: DriveKind): DriveReading =
        DriveState.snapshot(input).first { it.kind == kind }

    @Test
    fun valuesAreClampedToZeroAndOne() {
        val fresh = reading(DriveInput(), DriveKind.AFFILIATION)
        assertEquals(0.0, fresh.value, 0.0001)
        val saturated = reading(DriveInput(socialGapHours = 10_000), DriveKind.AFFILIATION)
        assertEquals(1.0, saturated.value, 0.0001)
        val careFull = reading(DriveInput(openItems = 100), DriveKind.CARE)
        assertEquals(1.0, careFull.value, 0.0001)
    }

    @Test
    fun affiliationUsesMostRecentSocialContact() {
        // A private chat an hour ago satisfies affiliation even though the
        // last call was days ago.
        val value = reading(
            DriveInput(socialGapHours = 1),
            DriveKind.AFFILIATION,
        ).value
        assertTrue(value < 0.1)
    }

    @Test
    fun curiosityUsesRealExplorationAndOpenQuestions() {
        val recent = DriveInput(explorationGapHours = 2, explorationLabel = "用工具查/看")
        assertTrue(reading(recent, DriveKind.CURIOSITY).value < 0.1)
        assertTrue(reading(recent, DriveKind.CURIOSITY).basis.contains("用工具查/看"))
        assertEquals(0.5, reading(recent.copy(openQuestions = 2), DriveKind.CURIOSITY).value, 0.0001)
        assertEquals(1.0, reading(recent.copy(explorationGapHours = 100), DriveKind.CURIOSITY).value, 0.0001)
    }

    @Test
    fun directAndPeerContactHaveSeparateEvidence() {
        val input = DriveInput(socialGapHours = 72, peerSocialGapHours = 1)
        assertEquals(1.0, reading(input, DriveKind.AFFILIATION).value, 0.0001)
        assertTrue(reading(input, DriveKind.PEER_AFFILIATION).value < 0.1)
        val unknownPeer = reading(input.copy(peerSocialGapHours = null), DriveKind.PEER_AFFILIATION)
        assertTrue(unknownPeer.basis.contains("未见伙伴社交"))
        assertFalse(unknownPeer.basis.contains("距上次"))
    }

    @Test
    fun bodilyAndSharingReadingsRequireTheirOwnInputs() {
        val input = DriveInput(foodWant = 70.0, drinkWant = 120.0, sharingUrge = 35.0)
        assertEquals(0.7, reading(input, DriveKind.FOOD).value, 0.0001)
        assertEquals(1.0, reading(input, DriveKind.DRINK).value, 0.0001)
        assertEquals(0.35, reading(input, DriveKind.EXPRESSION).value, 0.0001)
        assertTrue(DriveState.snapshot(DriveInput()).none {
            it.kind in setOf(DriveKind.FOOD, DriveKind.DRINK, DriveKind.EXPRESSION)
        })
    }

    @Test
    fun careGrowsWithOpenItemsAndCaps() {
        assertEquals(0.0, reading(DriveInput(openItems = 0), DriveKind.CARE).value, 0.0001)
        assertEquals(0.6, reading(DriveInput(openItems = 3), DriveKind.CARE).value, 0.0001)
        assertEquals(1.0, reading(DriveInput(openItems = 5), DriveKind.CARE).value, 0.0001)
    }

    @Test
    fun sharedSnapshotContainsTheEightCurrentDriveDimensions() {
        val input = DriveInput(foodWant = 70.0, drinkWant = 80.0, sharingUrge = 35.0)
        assertEquals(listOf(DriveKind.AFFILIATION, DriveKind.PEER_AFFILIATION, DriveKind.FOOD,
            DriveKind.DRINK, DriveKind.CURIOSITY, DriveKind.PLAY, DriveKind.EXPRESSION, DriveKind.CARE),
            DriveState.snapshot(input).map { it.kind })
    }

    @Test
    fun missingRecentEvidenceDoesNotInventLastContactOrExploration() {
        val input = DriveInput(socialGapHours = 96, explorationGapHours = 96,
            gameGapHours = 96, directContactKnown = false, explorationKnown = false, gameKnown = false)
        assertTrue(reading(input, DriveKind.AFFILIATION).basis.contains("未见"))
        assertFalse(reading(input, DriveKind.CURIOSITY).basis.contains("距上次"))
        assertTrue(reading(input, DriveKind.PLAY).basis.contains("未见玩乐记录"))
    }

    @Test
    fun strongThresholdIsConservative() {
        assertEquals(0.75, DriveState.STRONG_THRESHOLD, 0.0001)
        val rendered = DriveState.render(
            DriveState.snapshot(DriveInput(socialGapHours = 72)),
        )
        assertTrue(rendered.contains("亲近（100/100）：距上次和主人直接交流约72小时"))
        assertTrue(rendered.contains("按人设与当下决定"))
    }

    @Test
    fun unknownEvidenceCannotBecomeAHighDriveOrSuppressAuthoredWishes() {
        val input = DriveInput(socialGapHours = 96, explorationGapHours = 96, gameGapHours = 96,
            directContactKnown = false, explorationKnown = false, gameKnown = false,
            authoredDrives = listOf(DriveReading(DriveKind.CREATION, 0.8, "本人想画画")),
            energy = 35.0, sleepPressure = 40.0)
        val snapshot = DriveState.snapshot(input)
        val missing = snapshot.first { it.kind == DriveKind.AFFILIATION }
        assertFalse(missing.evidenceKnown)
        assertEquals("未知", missing.displayValue())
        assertEquals(0.65, snapshot.first { it.kind == DriveKind.REST }.value, 0.0001)
        assertEquals(DriveKind.CREATION, DriveState.strongest(snapshot)?.kind)
        assertTrue(DriveState.render(snapshot).contains("本人想画画"))
        assertFalse(DriveState.render(snapshot).contains("亲近（100/100）"))
    }

}
