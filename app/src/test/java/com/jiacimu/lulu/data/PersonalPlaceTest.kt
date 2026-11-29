package com.jiacimu.lulu.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalPlaceTest {
    private val now = 1_000_000L
    private val home = PersonalPlace("home", "家", 30.0, 104.0, 15.0)
    private val dorm = PersonalPlace("dorm", "寝室", 30.005, 104.0, 18.0)
    private val places = listOf(home, dorm)

    private fun fix(latitude: Double = home.latitude, accuracy: Double = 20.0, at: Long = now) =
        DevicePositionObservation(at, latitude, home.longitude, accuracy)

    @Test fun identifiesHomeAndDormFromCoordinatesWithoutAnAddress() {
        val homeObservation = PersonalPlace.identify(places, fix(), now)
        val dormObservation = PersonalPlace.identify(places, fix(dorm.latitude), now)
        assertEquals(PersonalPlace.Status.Matched, homeObservation.status)
        assertEquals("家", homeObservation.name)
        assertEquals("寝室", dormObservation.name)

        val prompt = homeObservation.render(places)
        assertTrue(prompt.contains("设备位于「家」范围内"))
        assertTrue(prompt.contains("定位采样时间="))
        assertTrue(prompt.contains("104.000000,30.000000"))
    }

    @Test fun distinguishesBeingAwayFromHavingNoCurrentEvidence() {
        assertEquals(PersonalPlace.Status.Outside, PersonalPlace.identify(places, fix(30.02), now).status)
        for (fix in listOf(null, fix(at = now - 120_001L), fix(at = now + 1L))) {
            val observation = PersonalPlace.identify(places, fix, now)
            assertEquals(PersonalPlace.Status.NoFix, observation.status)
            assertNull(observation.name)
        }
    }

    @Test fun withholdsANameWhenAccuracyOrOverlappingRangesMakeItUncertain() {
        val nearBoundary = fix(latitude = 30.0013)
        val farButImprecise = fix(latitude = 30.03, accuracy = 200.0)
        for (fix in listOf(nearBoundary, farButImprecise)) {
            assertEquals(PersonalPlace.Status.Uncertain, PersonalPlace.identify(places, fix, now).status)
        }
        val nearbyDorm = dorm.copy(latitude = 30.0014)
        val observation = PersonalPlace.identify(listOf(home, nearbyDorm), fix(), now)
        assertEquals(PersonalPlace.Status.Uncertain, observation.status)
        assertNull(observation.name)
    }

    @Test fun retainsAUniqueLikelyPlaceWithoutClaimingConfirmation() {
        val observation = PersonalPlace.identify(places, fix(latitude = 30.001, accuracy = 65.0), now)
        assertEquals(PersonalPlace.Status.Uncertain, observation.status)
        assertNull(observation.name)
        assertEquals("家", observation.candidateName)
        assertTrue(observation.render(places).contains("设备可能位于「家」附近"))
        assertTrue(observation.render(places).contains("尚未确认"))
        val overlap = PersonalPlace.identify(listOf(home, dorm.copy(latitude = 30.0014)), fix(), now)
        assertNull(overlap.candidateName)
        assertNull(PersonalPlace.identify(places, fix(accuracy = 200.0), now).candidateName)
        val expired = PersonalPlace.identify(places, fix(at = now - 120_001L), now)
        assertNull(expired.candidateName)
        assertTrue(expired.render(places).contains("「家」、「寝室」"))
    }

    @Test fun savedAddressesStayAvailableEvenWhenCurrentLocationIsUnknown() {
        val homeWithAddress = home.copy(address = "示例省示例市示例街道", addressSource = "user")
        val dormWithAddress = dorm.copy(address = "示例市示例大学", addressSource = "map")
        val saved = listOf(homeWithAddress, dormWithAddress)
        val prompt = PersonalPlace.identify(saved, null, now).render(saved)
        assertTrue(prompt.contains("示例省示例市示例街道"))
        assertTrue(prompt.contains("示例市示例大学"))
        assertTrue(prompt.contains("104.000000,30.005000"))
        assertTrue(prompt.contains("用户填写"))
        assertTrue(prompt.contains("当前位置未知"))
        assertTrue(prompt.contains("静态参照"))
    }

    @Test fun editingPlaceNamesCannotAddNewLinesToPerception() {
        assertTrue(PersonalPlace.validName("家"))
        assertFalse(PersonalPlace.validName("家\n新行"))
        assertFalse(PersonalPlace.validName("家\u2028新行"))
    }
}
