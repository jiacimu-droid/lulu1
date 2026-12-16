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
        val role = "dialog-fixture-role"
        MigratedDomainStores.characters.update(CharacterSettings(role, "合成角色"))
        val room = MigratedDomainStores.chat.ensureConversation(role, "合成私聊")
        UserInteractionPresenceStore.setAppVisible(true)
        UserInteractionPresenceStore.setConversation(room.id)
        val target = OneShotPromptCapture.Target(role, room.id)
        val capture = LuluForegroundInputCapture.capture
        assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
        val ctl = Robolectric.buildActivity(PresenceFixtureActivity::class.java).setup()
        val activity = ctl.get()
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
            assertNotEquals(0, checkNotNull(dialog.window).attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertTrue(UserInteractionPresenceStore.state.value.appVisible == true)
            assertEquals(room.id, UserInteractionPresenceStore.state.value.conversationId)
            assertNull(capture.localSnapshot(target))
            click("开启一次")
            assertEquals(1, closeCount)
            assertTrue(UserInteractionPresenceStore.state.value.appVisible == true)
            assertEquals(OneShotPromptCapture.Status.Armed, capture.status.value)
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
            click("保存到本机")
            assertNotNull(clickable(root(), "确认只存本机"))
            click("取消")
            // The confirmed confirmation dialog was cancelled, not sent to any destination.
            // Revoking the visible chat still drops the in-memory scratch document.
            UserInteractionPresenceStore.setConversation(null)
            capture.onVisibilityChanged()
            assertNull(capture.localSnapshot(target))
            assertEquals(OneShotPromptCapture.Status.Off, capture.status.value)
        } finally { capture.clear(); ctl.pause().stop().destroy() }
    }

    /** Same Android onResume/onPause edges as MigrationActivity, without boot side effects. */
    class PresenceFixtureActivity : ComponentActivity() {
        override fun onResume() {
            super.onResume()
            UserInteractionPresenceStore.setAppVisible(true)
        }
        override fun onPause() {
            UserInteractionPresenceStore.setAppVisible(false)
            super.onPause()
        }
    }

    private fun texts(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
}
