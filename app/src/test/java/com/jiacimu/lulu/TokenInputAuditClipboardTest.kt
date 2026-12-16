@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.jiacimu.lulu

import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.AndroidComposeView
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [28], qualifiers = "w430dp-h1200dp")
class TokenInputAuditClipboardTest {
    @Test fun actualConsoleExpandsStoredOldRowThenCopiesOneRedactedReport() {
        val app = RuntimeEnvironment.getApplication()
        val item = JSONObject()
            .put("id", "FAKE_ID")
            .put("source", "CHAT")
            .put("title", "预置旧记录")
            .put("model", "FAKE_MODEL")
            .put("providerHost", "https://FAKE_HOST/?key=FAKE_KEY")
            .put("turnTraceId", "FAKE_TRACE")
            .put("requestSource", "聊天工具规划")
            .put("reportedInputTokens", 99844)
            .put("reportedOutputTokens", 947)
            .put("reportedReasoningTokens", 418)
            .put("effectiveInputTokens", 99844)
            .put("effectiveOutputTokens", 947)
            .put("breakdown", JSONArray().put(JSONObject()
                .put("label", "本轮任务指令 / 【FAKE_PROMPT_TITLE】")
                .put("chars", 900).put("estimatedTokens", 500)))
        val other = JSONObject()
            .put("id", "FAKE_OTHER_ID").put("source", "CHAT")
            .put("title", "另一条记录").put("model", "FAKE_OTHER_MODEL")
            .put("reportedInputTokens", 77766).put("effectiveInputTokens", 77766)
        val prefs = app.getSharedPreferences("lulu_performance_monitor", Context.MODE_PRIVATE)
        val stored = JSONObject().put("consoleRecords", JSONArray().put(item).put(other)).toString()
        assertTrue(prefs.edit().putString("state_v1", stored).commit())
        LuluRepositories.initialize(app)
        assertEquals(2, runBlocking { LuluRepositories.performance.consoleRecords.first().size })

        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = ctl.get()
        val view = ComposeView(activity).apply {
            setContent { MaterialTheme { FastConsoleTab(onClear = {}) } }
        }
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        fun frame() {
            repeat(4) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
                view.measure(View.MeasureSpec.makeMeasureSpec(430, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1170, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 430, 1170)
            }
        }
        fun clickable(node: SemanticsNode, label: String): SemanticsNode? =
            node.children.firstNotNullOfOrNull { child -> clickable(child, label) }
                ?: node.takeIf { n -> n.config.getOrNull(SemanticsActions.OnClick)?.action != null &&
                    descendants(n).any { it.contains(label) } }
        fun click(label: String) {
            val owner = view.getChildAt(0) as AndroidComposeView
            val node = clickable(owner.semanticsOwner.unmergedRootSemanticsNode, label)
            assertNotNull("control not found: $label in " + descendants(owner.semanticsOwner.unmergedRootSemanticsNode), node)
            assertTrue(checkNotNull(node).config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke())
            frame()
        }
        try {
            activity.setContentView(view)
            frame()
            assertNull(clipboard.primaryClip)
            click("预置旧记录")
            assertNull("opening console and expanding must not read/copy a report", clipboard.primaryClip)
            click("复制脱敏输入审计")
            val clip = checkNotNull(clipboard.primaryClip)
            assertEquals(1, clip.itemCount)
            assertTrue(clip.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
            val report = clip.getItemAt(0).text.toString()
            assertTrue(report.contains("输入 99844 tok；输出 947 tok"))
            assertTrue(report.contains("推理 418 tok"))
            assertTrue(report.contains("本轮任务指令：1 项，900 字符，UTF-8 字节未知"))
            assertTrue(report.contains("逐字重复：本笔未采集"))
            for (forbidden in listOf("FAKE", "77766", "另一条记录", "预置旧记录", "https")) {
                assertFalse("unexpected $forbidden in single-row report", report.contains(forbidden))
            }
            assertEquals(stored, prefs.getString("state_v1", null))
        } finally { ctl.pause().stop().destroy() }
    }

    private fun descendants(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            node.children.flatMap(::descendants)
}
