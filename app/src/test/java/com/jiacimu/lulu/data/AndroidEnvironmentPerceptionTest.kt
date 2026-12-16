package com.jiacimu.lulu.data

import android.provider.CalendarContract
import org.junit.Assert.*
import org.junit.Test

class AndroidEnvironmentPerceptionTest {
    @Test fun inclinationUsesGravityAndRejectsUnreliableSamples() {
        assertEquals(0, AndroidEnvironmentPerception.screenInclination(floatArrayOf(0f, 0f, -9.8f)))
        assertEquals(45, AndroidEnvironmentPerception.screenInclination(floatArrayOf(0f, 6.93f, 6.93f)))
        assertEquals(90, AndroidEnvironmentPerception.screenInclination(floatArrayOf(0f, 9.8f, 0f)))
        assertNull(AndroidEnvironmentPerception.screenInclination(floatArrayOf(0f, 0f, 0f)))
        assertNull(AndroidEnvironmentPerception.screenInclination(floatArrayOf(Float.NaN, 0f, 9.8f)))
    }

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

    @Test fun appRegisteredAlarmIsNotUserIntentOrAnotherRolesSchedule() {
        val now = java.time.Instant.parse("2026-11-29T15:30:00Z")
        val next = now.plusSeconds(480).toEpochMilli()
        val app = "com.jiacimu.lulu"
        val own = AndroidEnvironmentPerception.nextAlarmDescription(next, app, app, now)
        assertTrue(own.contains("本应用注册"))
        assertTrue(own.contains("不是用户自行设置"))
        val external = AndroidEnvironmentPerception.nextAlarmDescription(next, "clock.app", app, now)
        assertTrue(external.contains("其他应用"))
        assertTrue(external.contains("不能确认是否由用户亲自设置"))
        assertTrue(AndroidEnvironmentPerception.nextAlarmDescription(next, null, app, now).contains("来源未知"))
        assertTrue(external.contains("启用状态未知"))
        assertFalse(external.contains(":"))
        assertFalse(external.contains("clock.app"))
        val preview = AndroidEnvironmentPerception.nextAlarmDescription(next, "clock.app", app, now, ownerPreview = true)
        assertTrue(preview.contains("公开登记时间="))
        assertTrue(preview.contains("显示入口包名=clock.app"))
        assertTrue(preview.contains("启用状态未知"))
        val ownPreview = AndroidEnvironmentPerception.nextAlarmDescription(next, app, app, now, ownerPreview = true)
        assertFalse(ownPreview.contains("公开登记时间="))
        assertFalse(ownPreview.contains(":"))
        val noFuture = "无未来公开登记；时钟App启用状态未知"
        assertEquals(noFuture, AndroidEnvironmentPerception.nextAlarmDescription(null, null, app, now))
        assertEquals(noFuture, AndroidEnvironmentPerception.nextAlarmDescription(now.minusSeconds(1).toEpochMilli(), app, app, now))
        assertEquals(noFuture, AndroidEnvironmentPerception.nextAlarmDescription(now.toEpochMilli(), app, app, now))
        // A fresh empty observation never reuses the preceding candidate time.
        assertFalse(AndroidEnvironmentPerception.nextAlarmDescription(null, "clock.app", app, now, ownerPreview = true).contains("公开登记时间="))
    }

    @Test fun calendarOnlyShowsExplicitlyPublicTitles() {
        assertFalse(AndroidEnvironmentPerception.calendarTitle("private title", CalendarContract.Events.ACCESS_PRIVATE).contains("private title"))
        assertFalse(AndroidEnvironmentPerception.calendarTitle("default title", CalendarContract.Events.ACCESS_DEFAULT).contains("default title"))
        assertEquals("公开安排", AndroidEnvironmentPerception.calendarTitle("公开安排", CalendarContract.Events.ACCESS_PUBLIC))
    }

    @Test fun sensorDeltaReportsObjectiveTransitionsAndIgnoresStaleOrInstantSamples() {
        val t0 = java.time.Instant.parse("2026-11-30T22:00:00Z")
        val prev = AndroidEnvironmentPerception.SensorObservation(t0, "近竖直，手机纵向", 220f, moving = true)
        val curr = AndroidEnvironmentPerception.SensorObservation(t0.plusSeconds(600), "近水平，屏幕朝上", 6f, moving = false)
        val delta = AndroidEnvironmentPerception.describeSensorDelta(prev, curr)
        assertTrue(delta.contains("明显转暗"))
        assertTrue(delta.contains("近竖直，手机纵向"))
        assertTrue(delta.contains("近水平，屏幕朝上"))
        assertTrue(delta.contains("转为相对静止"))
        assertEquals("", AndroidEnvironmentPerception.describeSensorDelta(prev, curr.copy(at = t0.plusSeconds(5))))
        assertEquals("", AndroidEnvironmentPerception.describeSensorDelta(prev, curr.copy(at = t0.plusSeconds(5 * 3600))))
    }
}
