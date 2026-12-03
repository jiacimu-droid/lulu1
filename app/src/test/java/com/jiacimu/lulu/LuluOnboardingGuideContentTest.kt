package com.jiacimu.lulu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LuluOnboardingGuideContentTest {
    @Test fun everyStepHasAResourceIndependentIllustration() {
        // The previous guide bundled corrupted JPEGs and crashed when LazyColumn
        // composed the first screenshot. Illustrations now use Compose text only.
        assertEquals(luluGuideSteps.size, luluGuideSteps.map { it.screen }.distinct().size)
        luluGuideSteps.forEach { step ->
            val rows = guideScreenRows(step.screen)
            assertTrue("missing illustration for ${step.screen}", rows.size >= 3)
            assertTrue(rows.none { it.contains("sk-") || it.contains("https://api.") })
        }
        assertTrue(guideScreenRows("unknown").isEmpty())
    }

    @Test fun onboardingPreparesVoiceMemoryAndPermissionsBeforeChat() {
        assertEquals(listOf("api", "role", "model", "voice", "memory", "permissions", "chat"), luluGuideSteps.map { it.screen })
        assertEquals(
            listOf(MigrationRoute.Settings, MigrationRoute.CharacterCreate, MigrationRoute.Chat,
                MigrationRoute.Settings, MigrationRoute.Settings, MigrationRoute.Settings, MigrationRoute.Chat),
            luluGuideSteps.map { it.destination },
        )
        assertTrue(luluGuideSteps.all { it.tips.isNotEmpty() && it.location.isNotBlank() })
        assertTrue(luluGuideSteps[1].tips.any { it.contains("保存并创建角色") })
        assertTrue(guideScreenRows("role").any { it.contains("资料") && it.contains("人格") })
        assertTrue(luluGuideSteps[3].tips.any { it.contains("语音合成") && it.contains("语音识别") })
        assertTrue(luluGuideSteps[4].tips.any { it.contains("记忆抽取模型") })
        assertTrue(luluGuideSteps[5].tips.any { it.contains("虚拟屏幕授权") })
        assertTrue(luluGuideSteps.last().tips.any { it.contains("开始") || it.contains("第一条消息") })
        assertFalse(luluGuideSteps[0].tips.any { it.contains("使用第三方 API 可能收费") })
    }

    @Test fun heroFocusesOnFourDistinctStrengths() {
        assertEquals(4, luluGuideHeroHighlights.size)
        assertEquals(
            listOf("continuity", "phone", "memory", "world"),
            luluGuideHeroHighlights.map { it.featureKey },
        )
        assertTrue(luluGuideHeroHighlights.all { point ->
            point.title.isNotBlank() && point.subtitle.isNotBlank() &&
                luluGuideFeatures.any { it.key == point.featureKey }
        })
        assertTrue(luluGuideHeroHighlights.first().title.contains("跨应用"))
        assertTrue(luluGuideHeroHighlights.any { it.title.contains("后台虚拟屏") })
        assertTrue(luluGuideHeroHighlights.any { it.title.contains("自主生活") })
        assertFalse(luluGuideHeroHighlights.any { it.featureKey == "games" })
        assertEquals(luluGuideFeatures.size, luluGuideDirectoryFeatures.size)
        assertEquals(luluGuideDirectoryFeatures.size, luluGuideDirectoryFeatures.map { it.key }.distinct().size)
        assertTrue(luluGuideDirectoryFeatures.isNotEmpty()) // The last row supports a single tile.
        assertTrue(luluGuideDirectoryFeatures.map { it.key }.containsAll(luluGuideFeatures.map { it.key }))
    }

    @Test fun everyFeatureHasUsefulContentAndARealDestination() {
        assertEquals(luluGuideFeatures.size, luluGuideFeatures.map { it.key }.distinct().size)
        assertTrue(luluGuideFeatures.size >= 22)
        assertTrue(luluGuideFeatures.all { it.highlights.isNotEmpty() })
        val byKey = luluGuideFeatures.associateBy { it.key }
        assertTrue(listOf("location", "strict", "wake", "wallet").all(byKey::containsKey))
        assertTrue(byKey.getValue("location").instructions.any { it.contains("角色个人页") && it.contains("位置感知") })
        assertTrue(byKey.getValue("location").instructions.any {
            it.contains("get_location") && it.contains("普通感知和后台脉冲均不采集位置")
        })
        assertTrue(byKey.getValue("strict").instructions.any { it.contains("全局") && it.contains("角色个人页") })
        assertTrue(byKey.getValue("call").instructions.any { it.contains("30 分钟") })
        assertTrue(byKey.getValue("call").highlights.any { it.contains("铃声") })
        assertTrue(byKey.containsKey("live2d"))
        assertTrue(byKey.getValue("live2d").warning.contains("待完成"))
        assertTrue(luluGuideInProgress.contains("Live2D 视频"))
        assertTrue(luluGuideInProgress.contains("动作"))
        assertTrue(byKey.getValue("memory").instructions.any { it.contains("轮") && it.contains("15") })
        assertTrue(byKey.getValue("memory").instructions.any { it.contains("气泡") && it.contains("一轮") })
        assertTrue(byKey.getValue("phone").instructions.any { it.contains("小红书") && it.contains("微信") })
        assertTrue(byKey.getValue("phone").warning.contains("发送"))
        assertTrue(byKey.getValue("mind").instructions.any { it.contains("顶部") || it.contains("最上方") })
        assertTrue(byKey.getValue("mind").instructions.any { it.contains("左侧") && it.contains("头像") })
        // Shopping and the role-phone browser now have separate guide steps.
        // Both must still be documented; do not require them in one sentence.
        assertTrue(byKey.getValue("phone").instructions.any { it.contains("拼多多") })
        assertTrue(byKey.getValue("phone").instructions.any { it.contains("浏览器") })
        assertTrue(byKey.getValue("appearance").instructions.any { it.contains(".css") })
        assertTrue(byKey.getValue("widgets").instructions.any { it.contains("星座") })
        assertTrue(byKey.getValue("meet").warning.contains("大世界"))
        assertTrue(byKey.getValue("games").description.contains("连麦"))
        assertTrue(byKey.getValue("continuity").instructions.any { it.contains("私聊") && it.contains("电话") })
        assertTrue(byKey.getValue("groups").instructions.any { it.contains("独立调用") && it.contains("模型") })
        assertTrue(byKey.getValue("groups").warning.contains("费用"))
        assertTrue(byKey.getValue("supervision").description.contains("待办"))
        assertTrue(byKey.getValue("supervision").instructions.any { it.contains("自序") && it.contains("所行") })
        assertTrue(byKey.getValue("search").instructions.any { it.contains("搜索") && it.contains("角色") })
        assertTrue(byKey.getValue("perception").instructions.any { it.contains("前台") && it.contains("电量") })
        assertTrue(byKey.getValue("perception").warning.contains("没有回复"))
        assertTrue(byKey.getValue("memory").description.contains("自动"))
        assertTrue(luluGuideFeatures.none { it.warning.contains("内测提醒") })
        assertTrue(luluGuideFeatures.all {
            it.where.isNotBlank() && it.instructions.isNotEmpty() && it.warning.isNotBlank()
        })
    }

    @Test fun backgroundPhoneGuideShowsPairingAuthorizationTryAndEvidence() {
        val phone = luluGuideFeatures.first { it.key == "phone" }
        assertEquals(7, phone.instructions.size)
        assertTrue(phone.instructions[0].contains("无线调试"))
        assertTrue(phone.instructions[0].contains("开发者选项"))
        assertTrue(phone.instructions[1].contains("6 位配对码"))
        assertTrue(phone.instructions[1].contains("检查连接"))
        assertTrue(phone.instructions[2].contains("无障碍"))
        assertTrue(phone.instructions[2].contains("允许自主操作虚拟屏幕"))
        assertTrue(phone.instructions[3].contains("拼多多"))
        assertTrue(phone.instructions[4].contains("查手机"))
        assertTrue(phone.instructions[4].contains("行动记录"))
        assertTrue(phone.instructions[5].contains("重新观察"))
        assertTrue(phone.instructions[6].contains("旧版 MCP 路径已停用"))
        assertTrue(phone.instructions[6].contains("联网与扩展"))
        assertTrue(luluBackgroundPhoneTryPrompt.contains("打开拼多多"))
        assertTrue(luluBackgroundPhoneTryPrompt.contains("自己挑"))
        assertTrue(luluBackgroundPhoneTryPrompt.contains("链接发给我"))
        assertTrue(luluBackgroundPhoneTryPrompt.contains("不要下单或付款"))
        assertTrue(phone.warning.contains("待真机验证"))
    }

    @Test fun publicGuideDoesNotAdvertiseRestrictedGamesOrMisrepresentUnreadyVideo() {
        val directory = luluGuideFeatures.associateBy { it.key }
        val allText = buildString {
            luluGuideSteps.forEach { step ->
                appendLine(step.name)
                step.tips.forEach { appendLine(it) }
            }
            luluGuideFeatures.forEach { feature ->
                appendLine(feature.name)
                appendLine(feature.description)
                feature.instructions.forEach { appendLine(it) }
                feature.highlights.forEach { appendLine(it) }
                appendLine(feature.warning)
            }
            appendLine(luluGuideInProgress)
        }
        assertFalse(allText.contains("方块小岛"))
        assertFalse(allText.contains("迷雾摸金"))
        assertTrue(directory.containsKey("live2d"))
        assertTrue("live2d" in luluGuidePendingKeys)
        assertFalse(luluGuideHeroHighlights.any { it.featureKey == "live2d" })
        assertTrue(directory.getValue("games").instructions.any {
            it.contains("海龟汤") && it.contains("快艇骰子")
        })
        assertTrue(luluGuideInProgress.contains("Live2D"))
        assertEquals(luluGuideFeaturedKeys.size, luluGuideFeaturedKeys.distinct().size)
        assertTrue(luluGuideFeaturedKeys.all(directory::containsKey))
        assertTrue(luluGuideHeroHighlights.all { directory.containsKey(it.featureKey) })
    }

    @Test fun unfinishedFeaturesAreExplicitlyMarkedInTheDirectory() {
        assertEquals(setOf("wake", "live2d", "music", "watch", "meet", "phone"), luluGuidePendingKeys)
        val directory = luluGuideDirectoryFeatures.associateBy { it.key }
        assertTrue(luluGuidePendingKeys.all(directory::containsKey))
        assertTrue(luluGuideInProgress.contains("语音唤醒"))
        assertTrue(luluGuideInProgress.contains("微信发消息"))
        assertTrue(luluGuidePendingKeys.intersect(setOf("api", "voice", "worldbook", "performance")).isEmpty())
    }

    @Test fun allFeatureCardsExplainTheirOperatingMechanism() {
        assertEquals(luluGuideFeatures.map { it.key }.toSet(), luluGuideMechanisms.keys)
        assertTrue(luluGuideMechanisms.values.all { lines -> lines.isNotEmpty() && lines.all { it.isNotBlank() } })
        val call = luluGuideMechanisms.getValue("call").joinToString()
        assertTrue(call.contains("30 分钟") && call.contains("从开启时开始计算30分钟硬上限") && call.contains("新发言不会重新计时"))
        assertTrue(call.contains("到点自动挂断") && call.contains("主动关闭哄睡可取消该计时"))
        assertTrue(call.contains("普通电话") && call.contains("叫醒日程独立"))
        val perception = luluGuideMechanisms.getValue("perception").joinToString()
        assertTrue(perception.contains("5分钟清醒窗口") && perception.contains("自行决定") && perception.contains("休眠"))
        assertTrue(perception.contains("不是每5分钟必发消息") && perception.contains("默认2小时"))
        val memory = luluGuideMechanisms.getValue("memory").joinToString()
        assertTrue(memory.contains("15轮") && memory.contains("5轮"))
        val location = luluGuideFeatures.first { it.key == "location" }
        assertTrue(location.instructions.any { it.contains("创建应用") && it.contains("添加 Key") })
        assertTrue(location.instructions.any { it.contains("Web 服务") && it.contains("无需填写包名或 SHA-1") })
        assertTrue(location.instructions.any { it.contains("Android SDK") && it.contains("APK 签名 SHA-1") })
        assertEquals(3, luluGuideAmapLinks.size)
        assertTrue(luluGuideAmapLinks.all { it.second.startsWith("https://") })
    }

    @Test fun currentLocationAndNewFeaturesHavePublicTutorials() {
        val features = luluGuideFeatures.associateBy { it.key }
        assertTrue(listOf("api", "growth", "stickers", "home", "health", "performance").all(features::containsKey))
        assertEquals(features.keys, luluGuideUseCases.keys)
        assertTrue(luluGuideUseCases.values.all { it.first.isNotBlank() && it.second.isNotBlank() })
        val location = features.getValue("location")
        assertTrue(location.instructions.any { it.contains("Android SDK Key") && it.contains("SHA-1") })
        assertTrue(location.instructions.any { it.contains("不需要设置家或宿舍") })
        assertFalse(location.instructions.any { it.contains("500米") || it.contains("哨兵") })
        assertTrue(features.getValue("games").instructions.any { it.contains("五子棋") && it.contains("极限跳伞") })
    }

    @Test fun publicGuideDoesNotShipOwnersPrivateNamesOrKeys() {
        val publicWords = luluGuideSteps.flatMap { listOf(it.name, it.location) + it.tips } +
            luluGuideFeatures.flatMap { listOf(it.name, it.description, it.where, it.warning) + it.instructions + it.highlights }
        val text = publicWords.joinToString("\n")
        assertFalse(text.contains("江渡"))
        assertFalse(text.contains("星禾"))
        assertFalse(text.contains("https://api."))
        assertFalse(text.contains("sk-"))
    }
}
