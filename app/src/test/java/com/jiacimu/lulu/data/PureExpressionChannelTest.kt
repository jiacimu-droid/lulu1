package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PureExpressionChannelTest {

    @Test fun togglePersistsAndGatingRespectsVoiceTokensAndShortReactions() {
        val context = RuntimeEnvironment.getApplication() as Context
        PureExpressionChannel.setEnabled(context, false)
        assertFalse(PureExpressionChannel.isEnabled(context))
        assertFalse(PureExpressionChannel.shouldRunBroca(false, listOf("到点了顺嘴跟你说一声记得喝水"), false).first)

        PureExpressionChannel.setEnabled(context, true)
        assertTrue(PureExpressionChannel.isEnabled(context))
        assertTrue(PureExpressionChannel.shouldRunBroca(true, listOf("到点了顺嘴跟你说一声记得喝水"), false).first)
        assertFalse(PureExpressionChannel.shouldRunBroca(true, listOf("哈哈"), false).first)
        assertFalse(PureExpressionChannel.shouldRunBroca(true, listOf("到点了记得喝水"), hasVoice = true).first)
        assertFalse(PureExpressionChannel.shouldRunBroca(true, listOf("⟪QUOTE:m1⟫ 好的收到啦"), false).first)

        PureExpressionChannel.setEnabled(context, false)
    }

    @Test fun parsesStructuredAndStringBubblesAndExportsABReport() {
        val context = RuntimeEnvironment.getApplication() as Context
        PureExpressionChannel.clearTraces(context)
        assertEquals(
            listOf("到点了哈", "别又忘啦"),
            PureExpressionChannel.parseBubbles("""{"bubbles":["到点了哈","别又忘啦"]}"""),
        )
        assertEquals(
            listOf("快去睡", "真不准再刷了"),
            PureExpressionChannel.parseBubbles("""{"bubbles":[{"text":"快去睡"},{"text":"真不准再刷了"}]}"""),
        )
        assertNull(PureExpressionChannel.parseBubbles("not json at all"))

        PureExpressionChannel.recordTrace(
            context,
            PureExpressionChannel.TurnTrace(
                at = "12-01 11:00:00",
                characterName = "测试角色",
                mode = "A+B",
                appliedBroca = true,
                note = "纯人话通道生效（420ms）",
                elapsedMillis = 420L,
                userExcerpt = "今天好累",
                draftBubbles = listOf("我理解你今天辛苦了，建议你早点休息"),
                finalBubbles = listOf("累坏了吧", "赶紧躺下歇会儿"),
                activeSignals = listOf("72h慢心境底色", "情绪表达线索"),
                naturalnessBefore = 2,
                naturalnessAfter = 0,
                naturalnessReasonsBefore = listOf("连续使用服务式建议/许可措辞"),
            ),
        )
        val report = PureExpressionChannel.exportReport(PureExpressionChannel.traces(context))
        assertTrue(report.contains("模式=A+B"))
        assertTrue(report.contains("72h慢心境底色"))
        assertTrue(report.contains("前额叶初稿：我理解你今天辛苦了"))
        assertTrue(report.contains("纯人话发出：累坏了吧 | 赶紧躺下歇会儿"))
        PureExpressionChannel.clearTraces(context)
    }

    @Test fun duePlanContextSurfacesPriorDeferralsAndRejectsImaginedDisruptionExcuse() {
        val context = RuntimeEnvironment.getApplication() as Context
        val role = "deferral-closure-role"
        val now = Instant.parse("2026-12-01T02:45:00Z")
        val prefs = context.getSharedPreferences("lulu_role_day_plans_v1", Context.MODE_PRIVATE)
        val previous = prefs.getString("plans", null)
        try {
            val plans = JSONArray()
                .put(JSONObject()
                    .put("id", "plan-deferred-1")
                    .put("characterId", role)
                    .put("title", "10:45 提醒她看那件事")
                    .put("intent", "到点顺嘴提醒她")
                    .put("dueAt", now.minusSeconds(60).toString())
                    .put("createdAt", now.minusSeconds(3600).toString())
                    .put("status", "due")
                    .put("activityAction", "send_private_message")
                    .put("rescheduleCount", 2)
                    .put("resultSummary", "怕扫兴先等15分钟"))
                .put(JSONObject()
                    .put("id", "plan-fresh-1")
                    .put("characterId", role)
                    .put("title", "首次到点提醒")
                    .put("intent", "提醒她喝水")
                    .put("dueAt", now.minusSeconds(30).toString())
                    .put("createdAt", now.minusSeconds(1800).toString())
                    .put("status", "due")
                    .put("activityAction", "send_private_message")
                    .put("rescheduleCount", 0))
            prefs.edit().putString("plans", plans.toString()).commit()
            val rendered = RoleDayScheduleStore.dueContext(context, role, now)
            assertTrue(rendered, rendered.contains("【拖延记录】本项此前已被自己推迟2次（上次理由=怕扫兴先等15分钟）"))
            assertTrue(rendered, rendered.contains("没有明确真实阻碍就直接顺势执行"))
            assertTrue(rendered, rendered.contains("怕扫兴/怕打扰/破坏气氛"))
            assertEquals(1, rendered.split("【拖延记录】").size - 1)
        } finally {
            if (previous == null) prefs.edit().remove("plans").commit()
            else prefs.edit().putString("plans", previous).commit()
        }
    }

    @Test fun detoxedRuntimePrinciplesStayCompactAndEncourageLivingInitiative() {
        val policy = CharacterDecisionProtocol.runtimePrinciples
        assertTrue("Expected < 3000, was ${policy.length}", policy.length < 3000)
        assertTrue(policy.contains("活人主动性：想说就说，想做就做"))
        assertTrue(policy.contains("会扫兴/怕打扰/太黏人"))
        assertTrue(CharacterExpressionGuide.isExpressionOnly(PureExpressionChannel.SOURCE_PURE_VOICE))
    }
}
