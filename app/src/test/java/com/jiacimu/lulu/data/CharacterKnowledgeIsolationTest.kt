package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelConnection
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterKnowledgeIsolationTest {
    @Before fun before() { MemoryTestEnvironment.release() }
    @After fun after() { MemoryTestEnvironment.release() }

    @Test fun oneFriendsLearnedPreferenceAndThreeDayRoutineNeverBecomeAnothersKnowledge() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        val first = MigratedDomainStores.characters.create("朋友甲", "喜欢听她说自己的事")
        val second = MigratedDomainStores.characters.create("朋友乙", "有自己的生活")
        val firstId = first.characterId
        val secondId = second.characterId
        val evidence = "only-first-" + UUID.randomUUID()
        val privatePreference = "我喜欢只跟你聊天时讨论玻璃花房里的燕麦饼"
        val recent = Instant.now().minusSeconds(50)
        SharedExperienceTimeline.record(evidence, firstId, "私聊", "用户",
            privatePreference, recent, triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        assertTrue(CharacterDevelopmentStore.applyProposal(
            firstId, "user:unique-preference", DevelopmentKind.UserPreference,
            "只有我知道她喜欢在这里聊玻璃花房里的燕麦饼",
            listOf(evidence), emptyList(), CharacterRuntime.personaConstraintSnapshot(firstId)))
        assertEquals(1, CharacterDevelopmentStore.active(firstId)
            .count { it.kind == DevelopmentKind.UserPreference })
        assertTrue(CharacterDevelopmentStore.active(secondId).isEmpty())
        assertTrue(SharedExperienceTimeline.eventsByIds(secondId, listOf(evidence)).isEmpty())
        assertTrue(CharacterRuntime.personalityRuntimeContext(firstId)
            .contains("玻璃花房里的燕麦饼"))
        assertFalse(CharacterRuntime.personalityRuntimeContext(secondId)
            .contains("玻璃花房里的燕麦饼"))

        repeat(3) { day ->
            SharedExperienceTimeline.record(
                "user-activity-$firstId-$day", firstId, "电话互动", "实际操作",
                "本次电话实际开启睡前语音模式",
                recent.minusSeconds((day + 1L) * 86_400L),
                triggerExtraction = false,
                sessionId = "first-only-call-$day",
                source = "user-activity:sleep-guidance:start",
                evidenceKind = EventEvidenceKind.Observation,
            )
        }
        assertTrue(UserRoutinePatterns.recent(firstId).any {
            it.activity == "sleep-guidance" && it.days == 3
        })
        assertTrue(UserRoutinePatterns.recent(secondId).isEmpty())
        assertFalse(CharacterDevelopmentStore.applyProposal(
            secondId, "user:stolen-habit", DevelopmentKind.UserHabit,
            "错把别人的电话活动当成了我的观察",
            (0..2).map { "user-activity-$firstId-$it" },
            emptyList(), CharacterRuntime.personaConstraintSnapshot(secondId)))

        SharedExperienceTimeline.deleteEvent(evidence)
        assertFalse(CharacterDevelopmentStore.active(firstId)
            .any { it.slot == "user:unique-preference" })
        assertFalse(CharacterRuntime.personalityRuntimeContext(firstId)
            .contains("玻璃花房里的燕麦饼"))
    }

    @Test fun leanPrivateRendererReceivesOnlyTheCharactersLearnedReaderPreference() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        val close = MigratedDomainStores.characters.create("分泡相处甲", "自己决定怎样组织语言")
        val stranger = MigratedDomainStores.characters.create("分泡相处乙", "有自己的表达节奏")
        val event = "reader-preference-" + UUID.randomUUID()
        val statement = "我更喜欢聊天时短气泡看着舒服，一句自然说话可以分几条"
        SharedExperienceTimeline.record(event, close.characterId, "私聊", "用户",
            statement, Instant.now().minusSeconds(30), triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        assertTrue(CharacterDevelopmentStore.applyProposal(
            close.characterId, "user:chat-reading-habit", DevelopmentKind.UserPreference,
            "她更喜欢手机私聊短气泡，停顿处可以接着发，不是要求每句必须另起一个意思",
            listOf(event), emptyList(),
            CharacterRuntime.personaConstraintSnapshot(close.characterId)))
        val remembered = CharacterRuntime.leanExpressionContext(
            close.characterId, "聊天的气泡与自然停顿")
        assertTrue(remembered.contains("她更喜欢手机私聊短气泡"))
        assertFalse(CharacterRuntime.leanExpressionContext(
            stranger.characterId, "聊天的气泡与自然停顿").contains("她更喜欢手机私聊短气泡"))
        assertTrue("This is experience, not a global forced template",
            remembered.contains("供本人自主斟酌"))
        assertFalse(CharacterExpressionGuide.forGeneration("聊天表达渲染")
            .contains("四点了"))
        assertTrue(CharacterExpressionGuide.forGeneration("聊天表达渲染")
            .contains("一个短回应、半句话或顺势补一句各是一个 bubbles 元素"))
        assertTrue(CharacterExpressionGuide.forGeneration("聊天表达渲染")
            .contains("不是逢逗号就拆、固定三条或按字数截断"))
    }

    @Test fun multiRoleSceneUsesIsolatedModelContextNotAnchorPersonalKnowledge() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterLifeStore.initialize(context)
        LuluAiServices.initialize(context)
        val anchorRole = MigratedDomainStores.characters.create(
            "场景参与甲", "私人设定仅属于这个角色-不应传给多人场景")
        val token = "角色独占的心事-" + UUID.randomUUID()
        CharacterLifeStore.setProfile(anchorRole.characterId, "speechHabits", token)
        SharedExperienceTimeline.record("private-${UUID.randomUUID()}",
            anchorRole.characterId, "私聊", "用户", "这事只有甲知道-$token",
            Instant.now().minusSeconds(20), false, source = "message",
            evidenceKind = EventEvidenceKind.UserStatement)
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type","application/json")
            .setBody("""{"choices":[{"message":{"content":"{\"turns\":[],\"summary\":\"\"}"},"finish_reason":"stop"}]}"""))
        server.start()
        try {
            LuluAiServices.gateway.generate(anchorRole.characterId,
                "共同现场：只有三名参与者在庭院，谁都没有说过私人往事",
                "仅根据本次公开现场做场景叙事",
                "角色自主相遇", "test",
                connectionOverride = ModelConnection(server.url("/").toString(),
                    "isolated-test", "test-model"),
                contextMode = CompanionContextMode.Isolated,
            ).getOrThrow()
            val wire = server.takeRequest(10, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue(wire.contains("共同现场"))
            assertFalse(wire.contains(token))
            assertFalse(wire.contains("私人设定仅属于这个角色"))
            assertFalse(wire.contains("这事只有甲知道"))
            assertFalse(wire.contains("用户的偏好与习惯"))
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun fullChatGatewayDoesNotBroadcastAccountProfileOrAnotherRolesPreference() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        LuluAiServices.initialize(context)
        UserProfileContext.initialize(context)
        val owner = context.getSharedPreferences("lulu_user_profile", Context.MODE_PRIVATE)
        val priorAlias = owner.getString("preferred_name", null)
        val priorBio = owner.getString("bio", null)
        val a = MigratedDomainStores.characters.create("独立甲", "留意共同经历")
        val b = MigratedDomainStores.characters.create("独立乙", "只相信自己亲历")
        val marker = UUID.randomUUID().toString().replace("-", "")
        val privateBio = "profile-bio-only-$marker"
        val globalAddress = "account-alias-only-$marker"
        val preference = "only-character-A-knows-$marker"
        val eventId = "only-a-$marker"
        val server = MockWebServer()
        repeat(3) {
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"content":"嗯。"},"finish_reason":"stop"}]}"""))
        }
        server.start()
        try {
            owner.edit().putString("preferred_name", globalAddress)
                .putString("bio", privateBio).commit()
            // Account profile metadata must not become EVERY role's personal
            // memory merely because the UI stores it once.
            assertFalse(UserProfileContext.promptSection().contains(globalAddress))
            assertFalse(UserProfileContext.promptSection().contains(privateBio))
            SharedExperienceTimeline.record(eventId, a.characterId, "私聊",
                "用户", "我喜欢 $preference", Instant.now().minusSeconds(30),
                triggerExtraction = false, source = "message",
                evidenceKind = EventEvidenceKind.UserStatement)
            assertTrue(CharacterDevelopmentStore.applyProposal(a.characterId,
                "user:account-isolation", DevelopmentKind.UserPreference,
                "她告诉我偏好 $preference", listOf(eventId), emptyList(),
                CharacterRuntime.personaConstraintSnapshot(a.characterId)))
            val connection = ModelConnection(server.url("/").toString(),
                "test-only", "test-model")
            val requests = listOf(
                a.characterId to "聊天工具规划",
                b.characterId to "聊天工具规划",
                b.characterId to "聊天表达渲染",
            )
            requests.forEach { (role, source) ->
                LuluAiServices.gateway.generate(
                    role, "你最近在想什么", "用本人的知识和关系作答",
                    source, "test", connectionOverride = connection,
                    contextMode = if (source == "聊天表达渲染")
                        CompanionContextMode.CharacterAndScenario
                    else CompanionContextMode.Full,
                    memoryRequest = UnifiedMemoryRequest(
                        currentInput = "今天聊点什么", sceneContext = "私聊"),
                ).getOrThrow()
                val wire = server.takeRequest(10, TimeUnit.SECONDS)!!
                    .body.readUtf8()
                assertTrue(wire.contains("其他角色私聊里知道的事不自动等于你知道"))
                assertFalse(wire.contains(privateBio))
                assertFalse(wire.contains(globalAddress))
                if (role == a.characterId) {
                    assertTrue(wire.contains(preference))
                } else {
                    assertFalse(wire.contains(preference))
                    assertFalse(wire.contains(eventId))
                }
            }
            assertEquals(3, server.requestCount)
        } finally {
            val restore = owner.edit()
            if (priorAlias == null) restore.remove("preferred_name")
            else restore.putString("preferred_name", priorAlias)
            if (priorBio == null) restore.remove("bio")
            else restore.putString("bio", priorBio)
            restore.commit()
            server.shutdown()
        }
    }
    @Test fun ownerPhysicalFactIsPersonalVersionedAndWithdrawnWithItsSource() {
        val context = RuntimeEnvironment.getApplication() as Context
        LuluRepositories.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterDevelopmentStore.initialize(context)
        val knowing = MigratedDomainStores.characters.create("主人档案测试甲", "只相信自己听见的事实")
        val unaware = MigratedDomainStores.characters.create("主人档案测试乙", "不知道别人的私聊")
        val role = knowing.characterId
        val other = unaware.characterId
        val eventId = "user-hand-" + UUID.randomUUID()
        val persona = CharacterRuntime.personaConstraintSnapshot(role)
        SharedExperienceTimeline.record(eventId, role, "私聊", "用户", "我的手肉嘟嘟的",
            Instant.now().minusSeconds(60), triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        val fresh = SharedExperienceTimeline.eventsByIds(role, listOf(eventId))
            .associate { it.id to it.revision }
        assertTrue(CharacterDevelopmentStore.applyProposal(role, "user:appearance:hands",
            DevelopmentKind.UserFact, "主人告诉我她的手肉嘟嘟的",
            listOf(eventId), emptyList(), persona, fresh))
        assertTrue(CharacterDevelopmentStore.active(other).isEmpty())
        assertTrue(CharacterRuntime.personalityRuntimeContext(role).contains("手肉嘟嘟"))
        assertFalse(CharacterRuntime.personalityRuntimeContext(other).contains("手肉嘟嘟"))
        assertFalse(CharacterDevelopmentStore.applyProposal(other, "user:appearance:hands",
            DevelopmentKind.UserFact, "错拿别人的私聊当事实",
            listOf(eventId), emptyList(), CharacterRuntime.personaConstraintSnapshot(other)))
        assertFalse(CharacterDevelopmentStore.applyProposal(role, "user:impression:hand",
            DevelopmentKind.UserImpression, "似乎手很小",
            listOf(eventId), emptyList(), persona))
        SharedExperienceTimeline.record(eventId, role, "私聊", "用户", "我刚才是在开玩笑",
            Instant.now(), triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        assertFalse(CharacterDevelopmentStore.active(role).any { it.kind == DevelopmentKind.UserFact })
        assertFalse(CharacterDevelopmentStore.applyProposal(role, "user:appearance:hands",
            DevelopmentKind.UserFact, "主人告诉我她的手肉嘟嘟的",
            listOf(eventId), emptyList(), persona, fresh))
        SharedExperienceTimeline.deleteEvent(eventId)
        assertFalse(CharacterRuntime.personalityRuntimeContext(role).contains("手肉嘟嘟"))
    }

}
