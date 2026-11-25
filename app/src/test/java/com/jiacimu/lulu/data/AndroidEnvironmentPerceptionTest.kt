package com.jiacimu.lulu.data

import android.provider.CalendarContract
import org.junit.Assert.*
import org.junit.Test

class AndroidEnvironmentPerceptionTest {
    @Test fun deviceOrientationDoesNotInventUserPosture() {
        assertEquals("近水平，屏幕朝上", AndroidEnvironmentPerception.orientation(floatArrayOf(0f, 0f, 9.8f)))
        assertEquals("近水平，屏幕朝下", AndroidEnvironmentPerception.orientation(floatArrayOf(0f, 0f, -9.8f)))
        assertEquals("近竖直，手机纵向", AndroidEnvironmentPerception.orientation(floatArrayOf(0f, 9.8f, 0f)))
        assertEquals("近竖直，手机横向", AndroidEnvironmentPerception.orientation(floatArrayOf(-9.8f, 0f, 0f)))
        assertTrue(AndroidEnvironmentPerception.orientation(floatArrayOf(0f, 0f, 0f)).contains("未知"))
    }

    @Test fun missingMeasurementsDoNotBecomeZeroOrNoMotion() {
        assertEquals("未知", AndroidEnvironmentPerception.motionLabel(emptyList(), "rad/s"))
        assertEquals("未知", AndroidEnvironmentPerception.proximityLabel(null, 5f))
        assertTrue(AndroidEnvironmentPerception.proximityLabel(0f, 5f).contains("近物"))
        assertTrue(AndroidEnvironmentPerception.proximityLabel(5f, 5f).contains("未检测到近物"))
    }

    @Test fun calendarOnlyShowsExplicitlyPublicTitles() {
        assertFalse(AndroidEnvironmentPerception.calendarTitle("private title", CalendarContract.Events.ACCESS_PRIVATE).contains("private title"))
        assertFalse(AndroidEnvironmentPerception.calendarTitle("default title", CalendarContract.Events.ACCESS_DEFAULT).contains("default title"))
        assertEquals("公开安排", AndroidEnvironmentPerception.calendarTitle("公开安排", CalendarContract.Events.ACCESS_PUBLIC))
    }
}
