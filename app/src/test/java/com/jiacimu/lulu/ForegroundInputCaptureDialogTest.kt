@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.jiacimu.lulu

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.AndroidComposeView
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.jiacimu.lulu.ai.LuluForegroundInputCapture
import com.jiacimu.lulu.ai.OneShotPromptCapture
import com.jiacimu.lulu.ai.PromptWireTextProjection
import com.jiacimu.lulu.data.CharacterSettings
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.OnlineChatBatchStore
import com.jiacimu.lulu.data.UserInteractionPresenceStore
import com.jiacimu.lulu.data.initializeBackgroundRuntime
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
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [29],
    qualifiers = "w430dp-h1200dp")
class ForegroundInputCaptureDialogTest {
    @Test fun securePreviewRequiresOwnerTapAndCancelClearsWithoutSaving() {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        initializeBackgroundRuntime(app)
        val original = System.getProperty("lulu.capture.original") == "true"
        val hostSecure = System.getProperty("lulu.capture.host-secure") == "true"
        val role = "dialog-fixture-role"
        MigratedDomainStores.characters.update(CharacterSettings(role, "合成角色"))
        val room = MigratedDomainStores.chat.ensureConversation(role, "合成私聊")
        UserInteractionPresenceStore.setAppVisible(false)
        UserInteractionPresenceStore.setConversation("stale-unrelated-room")
        val target = OneShotPromptCapture.Target(role, room.id)
        val capture = LuluForegroundInputCapture.capture
        assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
        val ctl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = ctl.get()
        if (hostSecure) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val binding = if (original) null else LuluForegroundInputCapture.bindPrivateScreen(target, activity.lifecycle)
        val view = ComposeView(activity)
        var closeCount = 0
        view.setContent { MaterialTheme { ForegroundInputCaptureDialog(target, onDismiss = { closeCount++ }) } }
        fun frame() { repeat(5) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS) } }
        fun composeChild(view: View): View? = when (view) {
            is AndroidComposeView -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeChild(view.getChildAt(it)) }
            else -> null
        }
        fun root(): SemanticsNode {
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            val frame = checkNotNull(dialog.window).decorView
            val owner = composeChild(frame) as AndroidComposeView
            return owner.semanticsOwner.unmergedRootSemanticsNode
        }
        fun matches(node: SemanticsNode, label: String): Boolean = texts(node).any { it == label }
        fun clickable(node: SemanticsNode, label: String): SemanticsNode? =
            node.children.firstNotNullOfOrNull { child -> clickable(child, label) }
                ?: node.takeIf { it.config.getOrNull(SemanticsActions.OnClick)?.action != null && matches(it, label) }
        fun click(label: String) {
            val node = checkNotNull(clickable(root(), label)) { "missing control: $label, " + texts(root()) }
            assertTrue(node.config.getOrNull(SemanticsActions.OnClick)!!.action!!.invoke())
            frame()
        }

        try {
            activity.setContentView(view)
            frame()
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            assertEquals(original || hostSecure,
                checkNotNull(dialog.window).attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertEquals(false, UserInteractionPresenceStore.state.value.appVisible)
            assertEquals("stale-unrelated-room", UserInteractionPresenceStore.state.value.conversationId)
            assertNull(capture.localSnapshot(target))
            click("开启一次")
            if (original) {
                assertEquals(0, closeCount)
                assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
                assertTrue(texts(root()).any { it.contains("无法确认这是当前前台私聊") })
                return
            }
            assertEquals(1, closeCount)
            assertEquals(false, UserInteractionPresenceStore.state.value.appVisible)
            assertEquals("stale-unrelated-room", UserInteractionPresenceStore.state.value.conversationId)
            assertEquals(OneShotPromptCapture.Status.Armed, capture.status.value)
            val origin = checkNotNull(capture.composerOrigin(target))
            capture.recordComposerOwnerMessage(origin, "synthetic-fresh")
            val ticket = checkNotNull(capture.ticket(target,
                OnlineChatBatchStore.userBubbleVersion(role) + 1, "synthetic-fresh", initialOwnerChat = true))
            capture.onFlushed(ticket) {
                PromptWireTextProjection.project(JSONObject().put("messages", JSONArray().put(
                    JSONObject().put("role", "system").put("content", "未经点开不能显示的合成原文"),
                )), PromptWireTextProjection.Protocol.OPENAI_MESSAGES,
                    PromptWireTextProjection.Attempt.FIRST_MAIN_UPLOAD)
            }
            frame()
            assertFalse(matches(root(), "未经点开不能显示的合成原文"))
            assertNull(clickable(root(), "保存到本机"))
            click("预览原文")
            assertTrue(matches(root(), "未经点开不能显示的合成原文"))
            assertEquals(hostSecure, checkNotNull(ShadowDialog.getLatestDialog()?.window)
                .attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            click("保存到本机")
            assertNotNull(clickable(root(), "确认只存本机"))
            click("取消")
            // The confirmed confirmation dialog was cancelled, not sent to any destination.
            // Revoking the visible chat still drops the in-memory scratch document.
            binding?.close()
            assertNull(capture.localSnapshot(target))
            assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
        } finally { binding?.close(); capture.clear(); ctl.pause().stop().destroy() }
    }

    private fun texts(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
}
