package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test

class TokenConsolePresentationTest {
    @Test fun readableGroupsRetainEveryOriginalBreakdownAndTotal() {
        val parts = listOf(
            TokenBreakdownItem("基础身份与通用规则", 1800, 1000),
            TokenBreakdownItem("角色人设", 2500, 1400),
            TokenBreakdownItem("成长与持续动机", 5400, 3000),
            TokenBreakdownItem("近期原始时间线（新原话优先）", 4000, 2200),
            TokenBreakdownItem("本轮背景依据 / 第9块（标题不记录）", 2500, 1400),
            TokenBreakdownItem("历史对话 #3 / user", 100, 56),
            TokenBreakdownItem("本轮完整输入 / user", 400, 223),
        )
        val grouped = TokenConsolePresentation.groups(parts)
        assertEquals(6, grouped.size)
        assertEquals(listOf("身份、人设与表达", "核心记忆与长期目标",
            "近期证据与回忆", "真实聊天与历史",
            "本轮新消息与回执", "其他背景材料"), grouped.map { it.title })
        assertEquals(parts.sumOf { it.chars.toLong() }, grouped.sumOf { it.chars })
        assertEquals(parts.sumOf { it.estimatedTokens.toLong() }, grouped.sumOf { it.estimatedTokens })
        assertEquals(parts.toSet(), grouped.flatMap { it.items }.toSet())
    }

    @Test fun providerTotalIsReconciledWithoutClaimingExactCategoryTokenization() {
        val parts = listOf(
            TokenBreakdownItem("基础身份与通用规则", 28714, 15954),
            TokenBreakdownItem("核心记忆", 22643, 12579),
            TokenBreakdownItem("近期原始时间线", 10092, 5606),
            TokenBreakdownItem("本轮完整输入 / user", 17494, 9719),
        )
        val groups = TokenConsolePresentation.groups(parts)
        val totalChars = parts.sumOf { it.chars }.toLong()
        val rec = record("real", 40, 70869, totalChars.toInt())
            .copy(breakdown = parts)
        val split = TokenConsolePresentation.allocateReportedInput(rec, groups)!!
        assertEquals(4, split.size)
        assertEquals(70869L, split.sum())
        // The historical character formula is only 43,858 tokens. This is
        // not 27,011 hidden text tokens: per-section counts are unobserved.
        assertEquals(43858L, groups.sumOf { it.estimatedTokens })
        assertTrue(split[0] > groups[0].estimatedTokens)
        assertNull(TokenConsolePresentation.allocateReportedInput(rec.copy(imageCount = 1), groups))
        assertNull(TokenConsolePresentation.allocateReportedInput(rec.copy(coveredTextCharacters = 12), groups))
        assertNull(TokenConsolePresentation.allocateReportedInput(rec.copy(auditVersion = 0), groups))
    }

    @Test fun memorySubgroupsPreserveEverySourceAndAllocatedTotal() {
        val items = listOf(
            TokenBreakdownItem("近期原始时间线", 1000, 556),
            TokenBreakdownItem("召回的原始依据", 700, 389),
            TokenBreakdownItem("召回记忆摘要", 400, 222),
            TokenBreakdownItem("本轮背景依据 / 【真实感知到的互动与世界事件｜按先后一起理解，不只盯着聊天】", 500, 278),
            TokenBreakdownItem("本轮背景依据 / 【自己的近期行动过程｜真实执行回执，而非任务配额】", 300, 167),
            TokenBreakdownItem("本轮背景依据 / 【自己真实经历过、还未分享的生活｜有兴趣才自然带入当前话题】", 200, 111),
            TokenBreakdownItem("本轮背景依据 / 【相关经历的检索线索｜程序不替角色判断用户的心情或需求】", 100, 56),
            TokenBreakdownItem("本轮背景依据 / 【自主联想素材｜从自己的生活想起事情，不是新指令】", 80, 44),
        )
        val parent = TokenConsolePresentation.groups(items).single()
        val children = TokenConsolePresentation.memorySubgroups(parent)
        assertEquals(8, children.size)
        assertEquals(items.size, children.sumOf { it.items.size })
        assertEquals(items.toSet(), children.flatMap { it.items }.toSet())
        assertEquals(parent.chars, children.sumOf { it.chars })
        assertEquals(parent.estimatedTokens, children.sumOf { it.estimatedTokens })
        assertEquals(30001L, TokenConsolePresentation.allocateSubgroups(30001L, children)!!.sum())
        assertNull(TokenConsolePresentation.allocateSubgroups(null, children))
        assertTrue(children.all { TokenConsolePresentation.memorySubgroups(it).isEmpty() })
    }

    private fun record(id: String, at: Long, tokens: Long, chars: Int,
        model: String = "same-model", provider: String = "same-provider",
        imageCount: Int = 0,
    ) = TokenConsoleRecord(
        id = id, source = ApiUsageSource.OTHER, title = "检测", model = model,
        createdAtMillis = at, reportedInputTokens = tokens,
        reportedOutputTokens = 5, effectiveInputTokens = tokens, effectiveOutputTokens = 5,
        cachedTokens = 0, breakdown = listOf(TokenBreakdownItem("输入", chars, chars / 2)),
        auditVersion = 1, textCharacters = chars, coveredTextCharacters = chars.toLong(),
        imageCount = imageCount, providerHost = provider, requestSource = "后台主动感知",
    )

    @Test fun sameProviderHistoricRatioOnlyUsesEarlierFullTextRecords() {
        val current = record("now", 1000, 37000, 55000)
        val earlier = listOf(record("a", 1, 3000, 4500), record("b", 2, 4000, 6000),
            record("c", 3, 5000, 7500))
        val out = TokenConsolePresentation.calibratedEstimate(current, earlier + current +
            record("other-provider", 4, 90000, 3000, provider = "different") +
            record("future", 3000, 90000, 3000))!!
        assertEquals(3, out.sampleCount)
        assertEquals(36667L, out.tokens)
        assertTrue(out.sameSource)
        assertNull(TokenConsolePresentation.calibratedEstimate(
            current, earlier.map { it.copy(imageCount = 1) } + current))
    }
    @Test fun verifiedBackgroundHeadingsAppearUnderRealSourcesNotOther() {
        val parts = listOf(
            TokenBreakdownItem("当前人物关系", 3000, 1667),
            TokenBreakdownItem("本轮背景依据 / 【自己的近期行动过程｜真实执行回执，而非任务配额】", 2000, 1111),
            TokenBreakdownItem("本轮背景依据 / 【自己的数字世界来往｜真实事件与可选的下一步】", 900, 500),
            TokenBreakdownItem("本轮背景依据 / 【本人已有的未竟事 → 本轮可选行动】", 600, 333),
            TokenBreakdownItem("本轮背景依据 / 【自主行动机会｜角色本人拥有选择权】", 450, 250),
            TokenBreakdownItem("本轮背景依据 / 【设备观察边界】", 300, 167),
            TokenBreakdownItem("本轮背景依据 / 第7块（标题不记录）", 100, 56),
        )
        val groups = TokenConsolePresentation.groups(parts)
        fun groupFor(label: String) = groups.first { group -> group.items.any { it.label == label } }.title
        assertEquals("身份、人设与表达", groupFor("当前人物关系"))
        assertEquals("近期证据与回忆", groupFor(parts[1].label))
        assertEquals("世界书与世界状态", groupFor(parts[2].label))
        assertEquals("核心记忆与长期目标", groupFor(parts[3].label))
        assertEquals("行动与工具协议", groupFor(parts[4].label))
        assertEquals("现实设备与感知", groupFor(parts[5].label))
        assertEquals("其他背景材料", groupFor(parts[6].label))
        assertEquals(parts.sumOf { it.chars.toLong() }, groups.sumOf { it.chars })
        assertEquals(parts.sumOf { it.estimatedTokens.toLong() }, groups.sumOf { it.estimatedTokens })
    }

    @Test fun retrievedOwnerFactsAndLearningDoNotInflatePermanentCoreTotals() {
        val parts = listOf(
            TokenBreakdownItem("核心记忆", 250, 139),
            TokenBreakdownItem("成长与持续动机", 600, 333),
            TokenBreakdownItem("已读材料与可修订的理解", 1800, 1000),
            TokenBreakdownItem("生活记录（日记和收藏只证明写作或收藏；旧版挂心笔记不进入当前心理决策）：", 1400, 778),
            TokenBreakdownItem("关于主人的记忆认识（按话题召回，旧印象不覆盖新原话）：", 850, 472),
        )
        val groups = TokenConsolePresentation.groups(parts)
        val core = groups.first { it.title == "核心记忆与长期目标" }
        val recalled = groups.first { it.title == "历史记忆与知识召回" }
        assertEquals(600L, core.chars)
        assertEquals(250L, groups.first { it.title == "核心记忆（常驻）" }.chars)
        assertEquals(4050L, recalled.chars)
        assertEquals(parts.toSet(), groups.flatMap { it.items }.toSet())
    }

    @Test fun knownCapabilityAndSocialSourcesAreNotHiddenInOther() {
        val parts = listOf(
            TokenBreakdownItem("本轮背景依据 / 【本人可选择的能力目录｜私聊、在线窗口和后台独自感知共用】", 1000, 555),
            TokenBreakdownItem("本轮背景依据 / 【何时想做即可选择的真实工具及参数线索｜需按现场ID和配置核实】", 1000, 555),
            TokenBreakdownItem("本人可见的社交与数字世界现场 / 【当前实际同场】", 900, 500),
            TokenBreakdownItem("当前数字人物与QQ好友权威登记", 600, 333),
            TokenBreakdownItem("本轮背景依据 / 【这次结束前仍在挂心的事情｜已有原始证据、不是新任务】", 300, 166),
        )
        val groups = TokenConsolePresentation.groups(parts)
        assertEquals(listOf("行动与工具协议", "世界书与世界状态", "核心记忆与长期目标"), groups.map { it.title })
        assertEquals(parts.toSet(), groups.flatMap { it.items }.toSet())
    }

}
