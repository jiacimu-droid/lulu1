package com.jiacimu.lulu

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.widget.TextView
import com.jiacimu.lulu.data.InMemoryLuluChatStore
import com.jiacimu.lulu.data.MomentFriendAccess
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** No phone, accounts, broadcasts or real launcher. Shadow host applies the actual RemoteViews. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class SystemWidgetHostVisibilityTest {
    private val app: Context = RuntimeEnvironment.getApplication()
    private val host = shadowOf(AppWidgetManager.getInstance(app))
    private val runtime = LuluSystemWidgetRuntime
    private val data = LauncherFixtures(app)
    private val roles get() = app.getSharedPreferences(SystemWidgetAudience.CHARACTERS, 0)
    private val worker by lazy {
        runtime.javaClass.getDeclaredField("worker").apply { isAccessible = true }.get(runtime) as ExecutorService
    }

    @After fun releaseHost() {
        settle()
        val provider = ComponentName(app, LuluSystemWidgetProvider::class.java)
        AppWidgetManager.getInstance(app).getAppWidgetIds(provider).forEach {
            host.bindAppWidgetId(it, ComponentName(app, Application::class.java))
        }
        runtime.uninstallIfUnused(app)
        settle()
    }

    private fun settle() {
        repeat(2) {
            shadowOf(Looper.getMainLooper()).idle()
            worker.submit {}.get(10, TimeUnit.SECONDS)
        }
    }

    private fun bind(id: Int, kind: SystemWidgetKind) {
        val roster = JSONArray(listOf("a", "b").map { JSONObject().put("characterId", it).put("displayName", "NAME-" + it) })
        assertTrue(roles.edit().putString("state_v1", roster.toString()).commit())
        host.addBoundWidget(id, AppWidgetProviderInfo().apply {
            provider = ComponentName(app, LuluSystemWidgetProvider::class.java)
            initialLayout = R.layout.lulu_system_widget
        })
        assertTrue(runtime.save(app, id, SystemWidgetConfig("a", kind, SystemWidgetSkin.LIGHT)))
        runtime.install(app)
        settle()
    }

    private fun body(id: Int, target: Int = R.id.system_widget_body): String =
        host.getViewFor(id).findViewById<TextView>(target).text.toString()

    @Test fun revokedFeedClearsAtRestAndNewPostsStayHiddenUntilGrant() {
        val id = 71
        val feed = app.getSharedPreferences("lulu_moments", 0)
        val links = app.getSharedPreferences(MomentFriendAccess.PREFS, 0)
        fun post(text: String) {
            val raw = JSONArray().put(data.post("a", text)).put(data.post("b", "OTHER")).toString()
            assertTrue(feed.edit().putString("posts_v1", raw).commit())
        }
        post("OLD")
        bind(id, SystemWidgetKind.MOMENT)
        assertEquals("OLD", body(id))
        assertTrue(links.edit().putStringSet(MomentFriendAccess.OWNER_REMOVED, setOf("a")).commit())
        settle()
        assertEquals("暂无可见动态", body(id))
        assertNotEquals("NAME-a", body(id, R.id.system_widget_name))
        post("AFTER_REMOVAL")
        settle()
        assertEquals("暂无可见动态", body(id))
        assertTrue(links.edit().remove(MomentFriendAccess.OWNER_REMOVED).commit())
        settle()
        assertEquals("AFTER_REMOVAL", body(id))
        assertTrue(roles.edit().putStringSet(SystemWidgetAudience.DELETED, setOf("a")).commit())
        settle()
        assertEquals("暂无可见动态", body(id))
        assertTrue(runtime.save(app, id, SystemWidgetConfig("b", SystemWidgetKind.MOMENT, SystemWidgetSkin.LIGHT)))
        runtime.updateAsync(app, intArrayOf(id))
        settle()
        assertEquals("OTHER", body(id))
        assertEquals("NAME-b", body(id, R.id.system_widget_name))
    }

    @Test fun liveRowWithdrawalRefreshesTheHostWithoutRebindingOrOpeningTheApp() = with(data) {
        val id = 72
        seed(row("first", "LEGAL"), row("last", "RETRACTED"))
        bind(id, SystemWidgetKind.MESSAGE)
        assertEquals("RETRACTED", body(id))
        val chat = InMemoryLuluChatStore(incrementalStorage = true).apply { initialize(app) }
        chat.appendSystemMessage("one", "[撤回|last] 已撤回")
        settle()
        assertEquals("LEGAL", body(id))
        chat.appendSystemMessage("one", "[撤回|first] 已撤回")
        settle()
        assertEquals("还没有相关记录", body(id))
        chat.appendCharacterMessage("one", "VALID_NEW")
        settle()
        assertEquals("VALID_NEW", body(id))
        assertTrue(roles.edit().putStringSet(SystemWidgetAudience.DELETED, setOf("a")).commit())
        settle()
        assertEquals("原角色已不存在，请重新绑定", body(id))
        assertNotEquals("NAME-a", body(id, R.id.system_widget_name))
    }

    @Test fun unreadablePermissionFileClearsHostAndCanRecover() {
        val id = 73
        val links = app.getSharedPreferences(MomentFriendAccess.PREFS, 0)
        val raw = JSONArray().put(data.post("a", "OLD")).toString()
        assertTrue(app.getSharedPreferences("lulu_moments", 0).edit().putString("posts_v1", raw).commit())
        bind(id, SystemWidgetKind.MOMENT)
        assertEquals("OLD", body(id))
        assertTrue(links.edit().putString(MomentFriendAccess.OWNER_REMOVED, "wrong_type").commit())
        settle()
        assertEquals("暂无可见记录", body(id))
        assertNotEquals("NAME-a", body(id, R.id.system_widget_name))
        assertTrue(links.edit().remove(MomentFriendAccess.OWNER_REMOVED).commit())
        settle()
        assertEquals("OLD", body(id))
    }
}
