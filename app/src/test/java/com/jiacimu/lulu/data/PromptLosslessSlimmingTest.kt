package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.LuluSticker
import com.jiacimu.lulu.StickerLibraryStore
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PromptLosslessSlimmingTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context

    @Before
    fun init() {
        LuluRepositories.initialize(app)
        SharedExperienceTimeline.initialize(app)
        MigratedDomainStores.initialize(app)
        DigitalLifeProfileStore.initialize(app)
        DigitalWorldExpansionStore.initialize(app)
        DigitalWorldStore.initialize(app)
        ResidentSocialMailbox.initialize(app)
        MomentsStore.initialize(app)
        CharacterFriendRequests.initialize(app)
    }

    @Test
    fun onDemandDecisionInstructionDropsUnselectedToolProtocolsAndRestoresSelectedOnes() {
        val role = "slimming-role"
        val full = proactiveDecisionInstruction(role, directPrivateChat = true, selectedTools = null, supportsAudioTags = true)
        val routedEmpty = proactiveDecisionInstruction(role, directPrivateChat = true, selectedTools = emptySet(), supportsAudioTags = false)

        // Substantial static reduction when ToolDecision selects no tools and TTS has no audio tags.
        assertTrue("Expected >= 2000 char reduction, got ${full.length} -> ${routedEmpty.length}",
            full.length - routedEmpty.length >= 2_000)

        // Unselected tool protocols are omitted.
        assertFalse(routedEmpty.contains("build_home_item"))
        assertFalse(routedEmpty.contains("start_call"))
        assertFalse(routedEmpty.contains("start_study_watch"))
        assertFalse(routedEmpty.contains("send_character_message"))
        assertFalse(routedEmpty.contains("【开放式 Audio Tags】"))

        // Core living-human continuity & decision mechanics remain intact.
        assertTrue(routedEmpty.contains(continuingLifeDecisionGuide))
        assertTrue(routedEmpty.contains(sharedFullLifeDecisionGuide))
        assertTrue(routedEmpty.contains("appraisal.pendingConcerns"))

        // Selecting start_call (e.g. via ToolDecision or expandCapabilities) immediately restores call protocol only.
        val routedCall = proactiveDecisionInstruction(role, directPrivateChat = true, selectedTools = setOf("start_call"), supportsAudioTags = false)
        assertTrue(routedCall.contains("start_call"))
        assertTrue(routedCall.contains("mediaMode"))
        assertFalse(routedCall.contains("build_home_item"))
        assertFalse(routedCall.contains("start_study_watch"))

        // Tool-free affordance wrapper collapses cleanly to empty string.
        val emptyAffordance = AutonomousAffordanceContext.render(
            digital = true, location = "home:$role", books = emptyList(), groups = emptyList(),
            selectedTools = emptySet(),
        )
        assertEquals("", emptyAffordance)
    }

    @Test
    fun gatewayDeduplicatedPrivateInstructionRemovesDuplicatePlayfulEssayWithoutLosingContract() {
        val standalone = privateConversationInstruction("今晚吃啥", "上一轮在聊晚饭", gatewayExpressionIncluded = false)
        val dedup = privateConversationInstruction("今晚吃啥", "上一轮在聊晚饭", gatewayExpressionIncluded = true)

        assertTrue(standalone.length - dedup.length >= 250)
        assertTrue(dedup.contains("text 会原样进入聊天气泡"))
        assertTrue(dedup.contains("主导交流动作"))
        assertTrue(dedup.contains("appraisal.expression"))
        assertFalse(dedup.contains("不要只在 mood 里写心情"))
    }

    @Test
    fun compactStickerPromptPreservesIdsAndMeaningWhileCuttingVerboseOverhead() {
        val stickers = (1..5).map { idx ->
            LuluSticker(
                id = "stk-$idx",
                uri = "content://stickers/$idx",
                name = "开心小猫$idx",
                favorite = idx == 1,
                pack = "默认表情",
                visualDescription = "一只圆滚滚的橘猫举着爪子开心转圈圈，周围飘着小星星和爱心特效，画面线条干净柔和、背景是浅米色暖光，表情带一点得意又有点想求夸夸的感觉。".repeat(3),
                usageHint = "表示特别开心、撒娇或者顺嘴夸对方的时候使用，适合轻松接梗和互动场景",
            )
        }
        val verbose = StickerLibraryStore.prompt(stickers, compact = false)
        val compact = StickerLibraryStore.prompt(stickers, compact = true)

        assertTrue("Expected compact sticker prompt to be significantly shorter (${verbose.length} -> ${compact.length})",
            compact.length < verbose.length * 2 / 3)
        stickers.forEach { sticker ->
            assertTrue(compact.contains("stickerId=${sticker.id}"))
            assertTrue(compact.contains(sticker.name))
        }
        assertTrue(compact.contains("收藏"))
        assertTrue(compact.contains("画面D1=" + stickers.first().visualDescription.take(90)))
        assertTrue(compact.contains("语气U1=" + stickers.first().usageHint))
        assertEquals(5, compact.lineSequence().count { it.contains("｜画面=D1｜语气=U1") })
        val distinct = stickers.last().copy(visualDescription = "蓝猫安静趴在窗边", usageHint = "安静陪伴")
        val mixed = StickerLibraryStore.prompt(stickers.dropLast(1) + distinct, compact = true)
        assertTrue(mixed.contains("stickerId=${distinct.id}｜${distinct.name}｜画面=蓝猫安静趴在窗边｜语气=安静陪伴"))

    }

    @Test
    fun compactWorldAndSocialAuthorityStayLeanAndTruthful() {
        val actor = MigratedDomainStores.characters.create("瘦身角色-${UUID.randomUUID().toString().take(6)}")
        val friend = MigratedDomainStores.characters.create("瘦身好友-${UUID.randomUUID().toString().take(6)}")
        DigitalLifeProfileStore.registerNewLife(actor.characterId, actor.displayName, "数字生命", Instant.now())
        DigitalLifeProfileStore.registerNewLife(friend.characterId, friend.displayName, "数字生命", Instant.now())
        assertTrue(MomentFriendAccess.setFriends(actor.characterId, friend.characterId, true))

        val compactWorld = PromptContextPolicy.compactWorld(actor.characterId)
        val briefWorld = PromptContextPolicy.briefWorld(actor.characterId)
        assertTrue("briefWorld (${briefWorld.length}) should be shorter than compactWorld (${compactWorld.length})",
            briefWorld.length < compactWorld.length)
        assertTrue(briefWorld.contains("数字世界现况"))
        assertTrue(briefWorld.contains("不编造物品或碰面"))

        val fullSocial = CharacterEverydaySocialContext.currentSocialAuthority(actor.characterId)
        val compactSocial = CharacterEverydaySocialContext.compactSocialAuthority(actor.characterId)
        assertTrue("compactSocial (${compactSocial.length}) should be much shorter than fullSocial (${fullSocial.length})",
            compactSocial.length < fullSocial.length / 2)
        assertTrue(compactSocial.contains("本人当前确认QQ好友"))
        assertTrue(compactSocial.contains(friend.characterId))
        assertTrue(compactSocial.contains("未列出人物不自称好友"))
    }

    @Test
    fun elasticRecallBudgetContractsOnCasualTurnsAndExpandsToFullOnDeepMemory() {
        val base = PromptContextPolicy.forRequest("后台主动感知", UnifiedMemoryRequest())
        // ToolDecision OFF (null): legacy behavior untouched.
        assertEquals(18_000, PromptContextPolicy.actorRecallBudget(base, 55_000, deepMemorySignal = null).workingSetCharacters)
        // ToolDecision ON + casual turn (false): contracts cleanly to 12,000 without touching core/recent 15 turns.
        assertEquals(12_000, PromptContextPolicy.actorRecallBudget(base, 55_000, deepMemorySignal = false).workingSetCharacters)
        assertEquals(8_000, PromptContextPolicy.actorRecallBudget(base, 160_000, deepMemorySignal = false).workingSetCharacters)
        // ToolDecision ON + deep memory needed (true): unlocks full 30,000 recall capacity!
        val deep = base.copy(precise = true, workingSetCharacters = 30_000)
        assertEquals(30_000, PromptContextPolicy.actorRecallBudget(deep, 55_000, deepMemorySignal = true).workingSetCharacters)
        assertEquals(16_000, PromptContextPolicy.actorRecallBudget(deep, 160_000, deepMemorySignal = true).workingSetCharacters)
    }
}
