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
class RuntimeInitiativeRegressionTest {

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
            assertTrue(rendered, rendered.contains("没有明确真实阻碍，就直接顺势执行"))
            assertTrue(rendered, rendered.contains("怕扫兴/怕打扰/破坏气氛"))
            assertEquals(1, rendered.split("【拖延记录】").size - 1)
        } finally {
            if (previous == null) prefs.edit().remove("plans").commit()
            else prefs.edit().putString("plans", previous).commit()
        }
    }

    @Test fun detoxedRuntimePrinciplesStayCompactAndEncourageLivingInitiative() {
        val policy = CharacterDecisionProtocol.runtimePrinciples
        // One regression guard for the shared description. This never truncates model input.
        assertTrue("Shared decision contract grew to ${policy.length} characters", policy.length <= 3_500)
        assertTrue(policy.contains("想关心、吐槽、分享、哄人、催睡或做自己的事就直接行动"))
        assertTrue(policy.contains("对方明确拒绝或权限不足时才收住"))
        assertFalse(CharacterExpressionGuide.isExpressionOnly("纯人话独立表达"))
    }
}
