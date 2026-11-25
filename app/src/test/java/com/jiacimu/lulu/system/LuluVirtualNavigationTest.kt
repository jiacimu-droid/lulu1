package com.jiacimu.lulu.system

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class LuluVirtualNavigationTest {
    private val a = "a".repeat(24)
    private val b = "b".repeat(24)
    private val c = "c".repeat(24)
    private val d = "d".repeat(24)

    private fun control(ref: String, name: String, selected: Boolean = false) =
        JSONObject().put("ref", ref).put("name", name).put("clickable", true)
            .put("selected", selected).put("y", 900).put("role", "TextView")

    @Test fun structuralPageKeyIncludesSelectedTabsButNotEphemeralRefsOrDrafts() {
        val first = JSONArray(listOf(control("e1", "发现", true), control("e2", "通讯录")))
        val same = JSONArray(listOf(control("e9", "通讯录"), control("e8", "发现", true),
            JSONObject().put("editable", true).put("name", "不应参与页面识别")))
        val second = JSONArray(listOf(control("e1", "发现"), control("e2", "通讯录", true)))
        val key = LuluVirtualNavigation.pageKey("com.tencent.mm", first)
        assertTrue(LuluVirtualNavigation.validPageKey(key))
        assertEquals(key, LuluVirtualNavigation.pageKey("com.tencent.mm", same))
        assertNotEquals(key, LuluVirtualNavigation.pageKey("com.tencent.mm", second))
        assertNotEquals(key, LuluVirtualNavigation.pageKey("com.other.app", first))
    }

    @Test fun learnedRoutesComposeVerifiedEdgesAndNewFailureShadowsOldEdge() {
        val e1 = LuluVirtualNavigation.Edge(a, b, "发现", "one", true)
        val e2 = LuluVirtualNavigation.Edge(b, c, "朋友圈", "two", true)
        val cycle = LuluVirtualNavigation.Edge(c, a, "返回", "three", true)
        val routes = LuluVirtualNavigation.routes(a, listOf(e2, e1, cycle))
        assertEquals(listOf("发现", "朋友圈"), routes.first().labels)
        assertEquals(listOf(a, b, c), routes.first().pages)
        assertEquals(listOf("one", "two"), routes.first().evidenceIds)
        assertTrue(LuluVirtualNavigation.routes(d, listOf(e1, e2)).isEmpty())
        val failed = LuluVirtualNavigation.Edge(a, "", "发现", "failure", false)
        assertTrue(LuluVirtualNavigation.routes(a, listOf(failed, e1, e2)).isEmpty())
    }

    @Test fun guardStopsBeforeWrongPageAndAfterUnexpectedDestination() = runBlocking {
        var clicks = 0
        var live = d
        suspend fun run() = LuluVirtualNavigation.run(
            listOf("发现", "朋友圈"), pauseReason = { null },
            click = { clicks++; live = d; JSONObject().put("accepted", true) },
            changed = { true }, pageKey = { live }, expectedPages = listOf(a, b, c))
        assertEquals("navigation_source_page_changed", run().optString("navigationError"))
        assertEquals(0, clicks)
        live = a
        assertEquals("navigation_destination_page_changed", run().optString("navigationError"))
        assertEquals(1, clicks)
    }

    @Test fun passiveDiscoveryRejectsDuplicateLabelsAndOutwardControls() {
        val safe = control("e1", "发现")
        assertEquals("发现", LuluVirtualNavigation.learnableLabel(JSONArray(listOf(safe)), "e1"))
        assertNull(LuluVirtualNavigation.learnableLabel(JSONArray(listOf(safe, control("e2", "发现"))), "e1"))
        assertNull(LuluVirtualNavigation.learnableLabel(JSONArray(listOf(control("e2", "发送"))), "e2"))
        assertNull(LuluVirtualNavigation.learnableLabel(JSONArray(listOf(control("e2", "开关").put("checkable", true))), "e2"))
    }

    @Test fun guardedAndSemanticCommandsRequireIndependentModeAndCurrentEvidence() {
        val route = JSONObject().put("navigationLabels", JSONArray(listOf("发现")))
            .put("navigationPageKeys", JSONArray(listOf(a, b)))
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("navigate", route))
        route.put("mode", "independent_virtual_display")
        assertNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("navigate", route))
        route.put("navigationPageKeys", JSONArray(listOf(a)))
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("navigate", route))
        val type = JSONObject().put("mode", "independent_virtual_display")
            .put("editorRef", "e2").put("text", "测试")
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("type", type))
        type.put("screenSnapshotId", "fresh")
        assertNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("type", type))
        val scroll = JSONObject().put("mode", "independent_virtual_display")
            .put("scrollElementRef", "e1").put("screenSnapshotId", "fresh")
            .put("startX", 500).put("startY", 800).put("endX", 500).put("endY", 200)
        assertNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("swipe", scroll))
        scroll.put("endX", 100).put("endY", 800)
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("swipe", scroll))
    }

    @Test fun labelsMustBeExactSingleLineStringsAndLaunchMaySupplyThem() {
        val args = JSONObject().put("appName", "微信")
            .put(LuluVirtualNavigation.LABELS, JSONArray(listOf(" 发现 ", "朋友圈")))
        assertEquals(listOf("发现", "朋友圈"), LuluVirtualNavigation.labels(args))
        assertNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("launch", args))
        assertNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("navigate", args))
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("navigate", JSONObject()))
        args.put(LuluVirtualNavigation.LABELS, JSONArray(listOf("发现", 1)))
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("launch", args))
        args.put(LuluVirtualNavigation.LABELS, JSONArray(listOf("发现\n朋友圈")))
        assertNotNull(LuluBackgroundPhoneArgumentPolicy.invalidReason("navigate", args))
    }

    @Test fun passesVerifiedLocalResultsBetweenEachChosenNavigationStep() = runBlocking {
        val visited = mutableListOf<String>()
        val result = LuluVirtualNavigation.run(
            listOf("发现", "朋友圈"),
            pauseReason = { null },
            click = { label ->
                visited += label
                JSONObject().put("accepted", true).put("actionMethod", "verified_click")
            },
            changed = { it.optBoolean("accepted") },
        )
        assertEquals(listOf("发现", "朋友圈"), visited)
        assertTrue(result.optBoolean("navigationCompleted"))
        assertTrue(result.getJSONArray("navigationSteps").getJSONObject(1).optBoolean("uiChanged"))
    }

    @Test fun anAcceptedButUnverifiedClickStopsBeforeTheNextScreen() = runBlocking {
        val visited = mutableListOf<String>()
        val result = LuluVirtualNavigation.run(
            listOf("发现", "朋友圈"),
            pauseReason = { null },
            click = { label ->
                visited += label
                JSONObject().put("accepted", true)
            },
            changed = { false },
        )
        assertEquals(listOf("发现"), visited)
        assertFalse(result.optBoolean("navigationCompleted"))
        assertEquals("navigation_change_unverified", result.optString("navigationError"))
    }

    @Test fun freshOwnerInputStopsBeforeTheNextTapAndAmbiguousTargetIsNotRetried() = runBlocking {
        val visited = mutableListOf<String>()
        val result = LuluVirtualNavigation.run(
            listOf("发现", "朋友圈"),
            pauseReason = { if (visited.isEmpty()) null else "new_user_input" },
            click = { label ->
                visited += label
                JSONObject().put("accepted", true)
            },
            changed = { true },
        )
        assertEquals(listOf("发现"), visited)
        assertEquals("new_user_input", result.optString("navigationError"))
        assertEquals(LuluVirtualNavigation.Resolution.AMBIGUOUS, LuluVirtualNavigation.resolution(2))
        assertFalse(LuluVirtualNavigation.allowsTouchFallback(false, true, true))
        assertFalse(LuluVirtualNavigation.allowsTouchFallback(true, false, true))
        assertFalse(LuluVirtualNavigation.allowsTouchFallback(true, true, false))
        assertTrue(LuluVirtualNavigation.allowsTouchFallback(true, true, true))
    }
}
