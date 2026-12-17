package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.system.LuluBackgroundPhoneSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Regression: a registered phone tool is not "missing" just because its
 * permissions/ADB transport are incomplete. In-chat models must see both
 * the real tool name and the separately verified authorization stages.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class BackgroundPhoneCapabilityContextTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val characterId = "background-phone-context-test"

    @Test fun compactBackgroundSchemaRetainsOperationsAndDistinctInputModes() {
        val schema = CapabilityRegistry.context(context, characterId, setOf("background_phone"))
        val tokens = listOf("start|launch|adopt_app|observe|tap|long_press|tap_element|navigate|swipe|back|focus_search|type|submit|search|send_chat_message|publish_comment|stop|open_wechat_moments_composer|publish_wechat_moment",
            "packageName", "appName", "navigationLabels", "screenSnapshotId", "elementRef", "editorRef",
            "contextText", "target", "longPress", "startX", "startY", "endX", "endY", "durationMs",
            "expectedText", "recipient", "composerX", "composerY", "sendToChat", "sendLinkToChat", "caption",
            "inputX/inputY", "独立屏mode", "三种定位互斥", "type只写草稿", "search核实唯一搜索框并提交",
            "linkSent=true", "capture_screen只看主屏", "accepted非任务完成", "发私信/朋友圈须统一手机授权")
        tokens.forEach { assertTrue("missing $it", schema.contains(it)) }
        assertTrue("截图必须保留私聊去向与独立的送达回执",
            schema.contains("sendToChat:可选true发真实后台截图到主人私聊(sentToChat=true才送达),") &&
                schema.contains("linkSent=true才送达"))
        assertTrue(schema.length < 1400)
    }

    @Test fun previouslyUnpairedAndNotAuthorizedStillShowsRegisteredTool() {
        val rolePrefs = context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
        val adbPrefs = context.getSharedPreferences("lulu_local_wireless_debug", Context.MODE_PRIVATE)
        val oldRole = rolePrefs.getBoolean("$characterId:screen", false)
        val hadRole = rolePrefs.contains("$characterId:screen")
        val oldPaired = adbPrefs.getBoolean("paired_by_owner", false)
        val hadPaired = adbPrefs.contains("paired_by_owner")
        try {
            rolePrefs.edit().putBoolean("$characterId:screen", false).commit()
            adbPrefs.edit().putBoolean("paired_by_owner", false).commit()
            val status = CapabilityRegistry.phoneOperationContext(context, characterId)
            assertTrue(status.contains("background_phone（独立后台虚拟屏）工具已注册=true"))
            assertTrue(status.contains("本角色自主操作屏幕授权=false"))
            assertTrue(status.contains("本机无线调试已保存配对密钥=false"))
            assertTrue(status.contains("工具已注册"))
            assertFalse(status.contains("background_phone工具不存在"))
        } finally {
            val roleEdit = rolePrefs.edit()
            if (hadRole) roleEdit.putBoolean("$characterId:screen", oldRole)
            else roleEdit.remove("$characterId:screen")
            roleEdit.commit()
            val adbEdit = adbPrefs.edit()
            if (hadPaired) adbEdit.putBoolean("paired_by_owner", oldPaired)
            else adbEdit.remove("paired_by_owner")
            adbEdit.commit()
        }
    }

    @Test fun onlineScreenVisionMustNotDescribeMainScreenshotAsVirtualScreen() {
        val vision = CapabilityRegistry.screenVisionContext(context, characterId)
        assertTrue(vision.contains("capture_screen 只截主人当前可见的手机主屏"))
        assertTrue(vision.contains("必须用 background_phone"))
    }

    @Test fun pairingDoesNotPretendShellOrDisplayHasBeenVerified() {
        val rolePrefs = context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
        val adbPrefs = context.getSharedPreferences("lulu_local_wireless_debug", Context.MODE_PRIVATE)
        val oldRole = rolePrefs.getBoolean("$characterId:screen", false)
        val hadRole = rolePrefs.contains("$characterId:screen")
        val oldPaired = adbPrefs.getBoolean("paired_by_owner", false)
        val hadPaired = adbPrefs.contains("paired_by_owner")
        try {
            rolePrefs.edit().putBoolean("$characterId:screen", true).commit()
            adbPrefs.edit().putBoolean("paired_by_owner", true).commit()
            val status = CapabilityRegistry.phoneOperationContext(context, characterId)
            assertTrue(status.contains("本角色自主操作屏幕授权=true"))
            assertTrue(status.contains("本机无线调试已保存配对密钥=true"))
            assertTrue(status.contains("已保存配对密钥≠本次已连接shell"))
            assertTrue(status.contains("action=tool,tool=background_phone"))
            assertTrue(status.contains("launch会在必要时先建立独立屏"))
            assertTrue(status.contains("\"appName\":\"已安装App的准确显示名称\""))
            assertTrue(status.contains("也可传准确packageName"))
            assertTrue(status.contains("sendToChat"))
            assertTrue(status.contains("tap_element"))
            assertTrue(status.contains("screenSnapshotId"))
            assertTrue(status.contains("elementRef"))
            assertTrue(status.contains("普通浏览、输入和社交互动"))
            assertTrue(status.contains("long_press"))
            assertTrue(status.contains("不是使用这些App的必经路线"))
            assertFalse(status.contains("控件树缺失时可填草稿但不能盲点发表"))
            assertTrue(status.contains("任何已安装App"))
            assertTrue(status.contains("小红书、抖音、网易云音乐、购物App"))
            // A device affordance isn't a script: both role-owned wishes and
            // owner-helpful choices are options even without a fresh shopping request.
            assertTrue(status.contains("不必等主人先提出代购任务"))
            assertTrue(status.contains("因自己的真实兴趣想收藏或拥有"))
            assertTrue(status.contains("想让主人买给自己也可以直接说出愿望"))
            assertTrue(status.contains("闲鱼、淘宝闪购、拼多多"))
            assertTrue(status.contains("程序不替你规定购物频率"))
            // This is a negated claim, not an assertion that consent was granted.
            assertTrue(status.contains("愿望不等于实际购物、主人已同意或订单已支付"))
            assertTrue(status.contains("付款阶段主人亲自处理"))

            assertFalse(status.contains("read_xiaohongshu"))
            val capability = CapabilityRegistry.context(context, characterId)
            assertTrue("background search requires an explicit submit",
                capability.contains("type|submit|search|send_chat_message|publish_comment|stop"))
            // Type drafts do not submit. Search is a separately verified action,
            // and submit must not be mistaken for a chat-message send.
            // The short tool schema is in context(); detailed action semantics
            // belong to phoneOperationContext() rather than its token-bounded summary.
            assertTrue("typing never auto-submits",
                status.contains("type只输入草稿，绝不自动搜索/发送/发布"))
            assertTrue("search must explicitly verify and submit the search box",
                status.contains("search(text)，系统自动聚焦、读回并提交搜索"))
            assertTrue("submit cannot impersonate chat sending",
                status.contains("submit仍只针对可确认的搜索框，不能拿回车替代发送消息"))
            assertTrue(status.contains("绝不会把主屏截图当后台图"))
            assertTrue(status.contains("这不是capture_screen"))
            assertTrue(CapabilityRegistry.find("background_phone") != null)
        } finally {
            val roleEdit = rolePrefs.edit()
            if (hadRole) roleEdit.putBoolean("$characterId:screen", oldRole)
            else roleEdit.remove("$characterId:screen")
            roleEdit.commit()
            val adbEdit = adbPrefs.edit()
            if (hadPaired) adbEdit.putBoolean("paired_by_owner", oldPaired)
            else adbEdit.remove("paired_by_owner")
            adbEdit.commit()
        }
    }
}
