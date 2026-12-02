package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [28])
class WorldLifeNarrativeGuideTest {
    @Test fun soloRoutineDoesNotBecomeAnEpisodeEvenWithLegacyStorySeed() {
        listOf("visit_public_place", "visit_cloud_meadow", "go_home", "use_location", "use_home_item").forEach { action ->
            assertFalse(WorldLifeNarrativeGuide.shouldQueuePersonalEpisode(action, "热咖啡", "想写一篇"))
        }
        assertFalse(WorldLifeNarrativeGuide.acceptsQueuedEpisode("outing", "旧标题", "旧种子"))
        assertFalse(WorldLifeNarrativeGuide.acceptsQueuedEpisode("incident", "", ""))
        assertFalse(WorldLifeNarrativeGuide.acceptsQueuedEpisode("unknown", "标题", "种子"))
    }

    @Test fun actualEncounterAndExplicitExceptionalIncidentRemainEligible() {
        assertTrue(WorldLifeNarrativeGuide.acceptsQueuedEpisode("encounter", "", ""))
        assertTrue(WorldLifeNarrativeGuide.shouldQueuePersonalEpisode("handle_incident", "", "本人想记录真实事件"))
        assertTrue(WorldLifeNarrativeGuide.acceptsQueuedEpisode("incident", "特别的经历", ""))
        assertFalse(WorldLifeNarrativeGuide.shouldQueuePersonalEpisode("handle_incident", " ", ""))
    }

    @Test fun readerLengthAndRoutineWordsNeverChooseSkipForTheModel() {
        assertNull(WorldLifeNarrativeGuide.skipReason("走进咖啡店，点了一杯咖啡，然后坐下。"))
        assertNull(WorldLifeNarrativeGuide.skipReason("""{"scene":"走进咖啡店，点了一杯咖啡，然后坐下。"}"""))
        assertEquals("缺少可展开内容", WorldLifeNarrativeGuide.skipReason(
            """```json
            {"publication":"skip","reason":"缺少可展开内容"}
            ```""".trimIndent()))
        assertNull(WorldLifeNarrativeGuide.skipReason("""{\"publication\":\"skip\"}"""))

    }

    @Test fun selectedExchangeKeepsTheLastReplyAndLongActionDetailInOrder() {
        val at = Instant.parse("2026-10-30T03:00:00Z")
        val opening = SharedTimelineEvent("first", "a", "数字世界", "a", "具体动作".repeat(300) + "开场问题", at)
        val answer = SharedTimelineEvent("last", "a", "数字世界", "b", "这才是对方真正的回答和这件事的结果", at.plusSeconds(20))
        val middle = (1..18).map { i -> SharedTimelineEvent("turn-$i", "a", "数字世界", "a", "中间的实际交流$i", at.plusSeconds(i.toLong())) }
        val facts = WorldLifeNarrativeGuide.sourceFacts(listOf(answer) + middle.reversed() + opening)
        assertTrue(facts.contains(opening.content))
        assertTrue(facts.endsWith(answer.content))
        assertTrue(facts.indexOf("证据=first") < facts.indexOf("证据=turn-1"))
        assertTrue(facts.indexOf("证据=turn-18") < facts.indexOf("证据=last"))
    }
    @Test fun sharedWritingContractAllowsCanonicalContinuationButNotUncommittedProse() {
        val prompt = WorldLifeNarrativeGuide.instruction
        assertTrue(prompt.contains("自由创作符合人设"))
        assertTrue(prompt.contains("不强制冲突、反转"))
        assertTrue(prompt.contains("结构化 plot 提交"))
        assertTrue(prompt.contains("私人心境只写入本人"))
        assertTrue(prompt.contains("未提交的正文不能单独成为事实"))
        assertTrue(prompt.contains("publication"))
    }

}
