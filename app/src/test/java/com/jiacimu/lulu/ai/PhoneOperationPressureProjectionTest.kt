package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.CapabilityRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [29])
class PhoneOperationPressureProjectionTest {
    @Test fun scenePressureKeepsUnpairedModeAndActualDeliveryBoundariesAsOneUnit() {
        val role = "phone-pressure-isolated-role"
        val context = RuntimeEnvironment.getApplication()
        val phoneFacts = CapabilityRegistry.phoneOperationContext(context, role)
        val catalog = "【本人可选择的能力目录｜私聊、在线窗口和后台独自感知共用】\n" +
            "synthetic-authorized-tool-schema ".repeat(1800)
        val optional = "【较早可选摘要】\n" + "optional-historical-line\n".repeat(100)
        val large = "$catalog\n$phoneFacts\n$optional"
        val sections = listOf("本轮背景依据" to large)
        val results = listOf(
            RelayRequestPressurePolicy.compactActorSceneFacts(large),
            RelayRequestPressurePolicy.compactLiveSceneFacts(large),
            RelayRequestPressurePolicy.compactForLocalAcp(sections, 182_000).single().second,
        )
        for (text in results) {
            assertTrue("Actual phone guidance must remain intact", phoneFacts in text)
            assertTrue("Main screen cannot claim unsupported composite delivery",
                "sendLinkToChat自动转卡片尚不支持验证" in text)
            assertTrue("Explicit independent screen cannot silently fall back",
                "明确请求独立屏不回退" in text)
            assertTrue("Order and payment ban retained", "禁止提交/确认订单" in text)
            assertFalse("Optional history still gets projected", optional.trimEnd() in text)
            assertTrue("Authorized tool catalogue retained", catalog.trimEnd() in text)
        }
    }
}
