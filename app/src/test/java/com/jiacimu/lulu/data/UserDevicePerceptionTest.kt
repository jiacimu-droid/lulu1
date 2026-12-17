package com.jiacimu.lulu.data

import android.view.Display
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

/** A phone signal may support curiosity, never turn into an invented user sleep fact. */
class UserDevicePerceptionTest {
    @Test fun passiveNotificationsGroupExactTextButPreserveOtherSourcesAndChangedContent() {
        val now = Instant.parse("2026-12-17T02:00:00Z")
        fun sample(pkg: String, text: String, minutes: Long) =
            com.jiacimu.lulu.system.LuluNotificationSnapshot(pkg, "状态", text, now.minusSeconds(minutes * 60))
        val repeated = (1L..7L).map { sample("test.vpn", "0B/s", it) }
        val text = UserDevicePerception.notificationProjection(repeated + listOf(
            sample("test.vpn", "连接失败", 8), sample("test.chat", "0B/s", 9),
            sample("test.old", "历史通知", 200)), now)
        assertTrue(text.contains("相同文字共7次"))
        assertTrue(text.contains("最早约7、最新约1分钟前"))
        assertTrue(text.contains("连接失败"))
        assertTrue(text.contains("test.chat"))
        assertFalse(text.contains("test.old"))
        assertEquals(2, Regex("0B/s").findAll(text).count())
        assertTrue(text.contains("不代表同一次事件或当前"))
    }

    @Test fun realRecentInteractionIsTimestampedButNeverCalledSleepOrContinuousAttention() {
        val now = 10_000_000L
        val cue = UserDevicePerception.activityEvidenceCue(
            now, now - 90_000L, now - 4 * 60_000L, true)
        assertTrue(cue.contains("约1 分钟前有应用交互事件"))
        assertTrue(cue.contains("约4 分钟前发生应用前台切换"))
        assertTrue(cue.contains("不等于持续使用"))
        assertTrue(cue.contains("没有事件不代表主人睡了"))
        assertFalse(cue.contains("主人已经睡着"))
    }

    @Test fun missingAndStaleAndroidEventsNeverClaimUserIsSleepingOrIdle() {
        val now = 10_000_000L
        for (cue in listOf(
            UserDevicePerception.activityEvidenceCue(now, 0L, 0L, false),
            UserDevicePerception.activityEvidenceCue(
                now, now - 3 * 60 * 60_000L, now - 3 * 60 * 60_000L, true),
        )) {
            assertTrue(cue.contains("没有可用的应用交互/切换事件记录"))
            assertTrue(cue.contains("没有事件不代表主人睡了"))
            assertFalse(cue.contains("主人正在休息"))
        }
    }

    @Test fun scheduledOutcomeReviewPrioritizesRealPhoneEvidenceWithoutFabricatingSleep() {
        val interaction = UserDevicePerception.activityEvidenceCue(
            10_000_000L, 10_000_000L - 40_000L, 10_000_000L - 2 * 60_000L, true)
        assertTrue(interaction.contains("确有应用交互活动"))
        assertFalse(interaction.contains("主人已经入睡"))
        val report = UserDevicePerception.commitmentReviewEvidenceCue(
            "2026-11-04T01:30:00+08:00", UserDevicePerception.ScreenReading(Display.STATE_ON, true, false), interaction,
            "正在显示露露机（近期真实应用来源）",
            "露露机确有触摸事件；距今1分钟",
            "未连接健康 App", "手机姿态=近竖直，手机纵向",
        )
        assertTrue(report.contains("主屏=亮屏；设备交互=可交互；系统锁屏=未锁屏"))
        assertTrue(report.contains("先区分【客观设备实测】与【角色自身行为】"))
        assertTrue(report.contains("亮屏指手机此刻自己亮着，不是角色发消息或锁机造成的"))
        assertTrue(report.contains("主屏亮屏且未锁屏或近期确有交互时，与“已经睡着/放下手机”相矛盾"))
        assertTrue(report.contains("应用交互="))
        assertTrue(report.contains("约0 分钟前有应用交互事件"))
        assertTrue(report.contains("露露机确有触摸事件；距今1分钟"))
        assertTrue(report.contains("手机姿态=近竖直，手机纵向"))
        assertTrue(report.contains("最近前台应用="))
        assertTrue(report.contains("健康/穿戴来源="))
        assertTrue(report.contains("正向线索"))
        assertTrue(report.contains("已睡") || report.contains("入睡"))
        assertFalse(report.contains("主人已经睡着"))
        assertTrue("Review should not discard prioritized usage events behind a long preamble",
            report.indexOf("应用交互=") < report.indexOf("健康/穿戴来源="))
        assertTrue("Review callback must be able to forward the whole bounded evidence",
            report.length < 2_500)
        val screenOff = UserDevicePerception.commitmentReviewEvidenceCue(
            "2026-11-04T01:30:00+08:00", UserDevicePerception.ScreenReading(Display.STATE_OFF, false, true),
            "近30分钟没有可用的应用交互/切换事件记录",
            "未授权", "无可核实的露露机触摸", "未连接健康 App", "手机传感器＝本轮没有可用样本")
        assertTrue(screenOff.contains("主屏=熄屏；设备交互=不可交互；系统锁屏=锁屏中"))
        assertTrue(screenOff.contains("把应用拦回桌面或调低复查频率，只反映限制和复查状态"))
        assertTrue(screenOff.contains("用户是否睡着留作未知"))
        assertFalse(screenOff.contains("用户已入睡"))
    }

    @Test fun reviewEvidenceCapsLengthyHealthTextWithoutCuttingLatestAndroidEvents() {
        val report = UserDevicePerception.commitmentReviewEvidenceCue(
            "2026-11-04T01:30:00+08:00", UserDevicePerception.ScreenReading(Display.STATE_ON, true, false),
            "Android 记录刚刚有应用交互事件",
            "真实前台应用", "真实触摸", "健康说明".repeat(600), "")
        assertTrue(report.contains("Android 记录刚刚有应用交互事件"))
        assertTrue(report.contains("真实触摸"))
        assertTrue(report.contains("健康说明"))
        assertTrue(report.length < 2_500)
        val recent = "近期心率样本；" + "睡眠事实".repeat(150) + "近60分钟心率趋势"
        val trendReport = UserDevicePerception.commitmentReviewEvidenceCue(
            "2026-11-04T01:30:00+08:00", UserDevicePerception.ScreenReading(Display.STATE_ON, true, false),
            "有交互", "前台", "触摸", recent, "")
        assertTrue(trendReport.contains("近60分钟心率趋势"))
    }

    @Test fun ordinaryPerceptionRecordKeepsLockAndActivityIndependentOfSceneCount() {
        val screen = UserDevicePerception.ScreenReading(Display.STATE_ON, true, true)
        val phone = UserDevicePerception.phoneEvidence(screen, "无可用记录", "刚刚上报应用交互",
            "露露机确有触摸事件", "手机姿态=倾斜（屏幕平面与水平面约45°）")
        val reading = UserDevicePerception.Reading("本轮输入\n$phone", phone, Instant.EPOCH)
        val record = reading.timelineEvidence("在线感知", false, 0)
        assertTrue(reading.prompt.contains(phone))
        assertTrue(record.contains(phone))
        assertTrue(record.contains("主屏=亮屏；设备交互=可交互；系统锁屏=锁屏中"))
        assertTrue(record.contains("最近前台应用=无可用记录"))
        assertTrue(record.contains("应用交互=刚刚上报应用交互"))
        assertTrue(record.contains("手机姿态=倾斜"))
        assertTrue(record.contains("新增场景观察：0 条"))
        assertFalse(record.contains("本轮输入"))
    }

    @Test fun screenDozeAndUnavailableKeyguardDoNotBecomeLockClaims() {
        assertEquals("主屏=低功耗显示；设备交互=不可交互；系统锁屏=未知",
            UserDevicePerception.ScreenReading(Display.STATE_DOZE, false, null).render())
        assertEquals("主屏=未知；设备交互=未知；系统锁屏=未知",
            UserDevicePerception.ScreenReading(null, null, null).render())
    }

    @Test fun combinedEvidenceKeepsWindowCountsAndUncertainty() {
        val cue = UserDevicePerception.interactionWindowCue(3, 8)
        assertTrue(cue.contains("3次/8次"))
        assertTrue(cue.contains("不是使用分钟数"))
        assertTrue(UserDevicePerception.interactionWindowCue(0, 0).contains("不证明无活动"))
        val guidance = UserDevicePerception.fusionGuidance
        assertTrue(guidance.contains("上次回执"))
        assertTrue(guidance.contains("不必每轮行动"))
        assertTrue(guidance.contains("一次提醒或送达不是效果"))
    }

    @Test fun batteryDecreaseShowsOnlyChargeTrendNotAwakeOrAsleep() {
        val now = 10_000_000L
        val cue = UserDevicePerception.batteryDeltaCue(
            57, false, now, 62, false, now - 12 * 60_000L)
        assertTrue(cue.contains("12 分钟"))
        assertTrue(cue.contains("减少了5 个百分点"))
        assertTrue(cue.contains("不能推断主人是否睡着"))
        assertEquals("", UserDevicePerception.batteryDeltaCue(
            56, false, now, 57, false, 0L))
        assertEquals("", UserDevicePerception.batteryDeltaCue(
            56, false, now, 57, false, now + 10_000L))
    }
}
