package com.jiacimu.lulu.ai

import org.junit.Assert.*
import org.junit.Test

class PromptCacheSectionOrderTest {
    @Test fun fixedTaskRulesRemainAheadOfChangingChatContext() {
        fun sections(live: String, rule: String) = PromptCacheSectionOrder.arrange(
            emptyList(), listOf("统一人物协议" to "固定协议", "角色人设" to "人设",
                "固定任务规则" to "静态任务规则", "任务规则/工具协议" to rule,
                "角色身份" to live), emptyList(),
            listOf("核心记忆" to "核心", "召回依据" to live), emptyList(),
            listOf("权威现实时钟" to live), emptyList(),
        )
        val a = sections("今天", "工具A")
        val b = sections("明天", "工具B")
        val expected = "固定协议\n\n人设\n\n静态任务规则\n\n核心"
        assertEquals(expected, PromptCacheSectionOrder.contiguousStablePrefix(a))
        assertEquals(expected, PromptCacheSectionOrder.contiguousStablePrefix(b))
        assertEquals("工具B", b.single { it.first == "任务规则/工具协议" }.second)
        assertEquals("明天", b.single { it.first == "召回依据" }.second)
    }

    @Test fun personaReminderReferencesTheFullPersonaAndKeepsExamples() {
        val example = "这是角色用户自己写的对话样本。"
        val reminder = PromptCacheSectionOrder.personaReminder(true, example)
        assertTrue(reminder.contains("先前完整人设"))
        assertTrue(reminder.contains("反OOC禁区"))
        assertTrue(reminder.contains(example))
        assertEquals("", PromptCacheSectionOrder.personaReminder(false, ""))
    }
    @Test fun voiceAnchorIsBoundedAndOnlyChangesDynamicTail() {
        val a = PromptCacheSectionOrder.voiceAnchor("短句冷幽默", "不强行亲昵")
        val b = PromptCacheSectionOrder.voiceAnchor("说话细腻", "不替别人决定")
        assertTrue(a.contains("短句冷幽默"))
        assertTrue(a.contains("不强行亲昵"))
        assertFalse(a.contains("说话细腻"))
        assertEquals("", PromptCacheSectionOrder.voiceAnchor(" ", ""))
        val long = PromptCacheSectionOrder.voiceAnchor("前".repeat(500) + "末尾禁区", "禁".repeat(400))
        assertTrue(long.length < 340)
        assertTrue(long.contains("末尾禁区"))
        val withContrast = PromptCacheSectionOrder.voiceAnchor("短句冷幽默", "不强行亲昵", "面对脆弱立刻收锋软下来")
        assertTrue(withContrast.contains("本人反差与软化开关"))
        assertTrue(withContrast.contains("面对脆弱立刻收锋软下来"))
        val reminder = PromptCacheSectionOrder.personaReminder(true, "", a)
        assertTrue(reminder.contains(a))
        assertTrue(reminder.contains("以完整人设为准"))
        assertTrue(reminder.contains("不照搬旧消息里的套话"))
        for (autonomous in listOf(false, true)) {
            fun sections(anchor: String) = PromptCacheSectionOrder.arrange(
                emptyList(), listOf("统一人物协议" to "固定协议", "角色人设" to "固定人格"),
                emptyList(), listOf("核心记忆" to "固定核心"), emptyList(),
                listOf("本轮任务指令" to "任务", "尾部人格语感锚点" to
                    PromptCacheSectionOrder.personaReminder(true, "", anchor)), emptyList(), autonomous)
            val first = sections(a)
            val second = sections(b)
            assertEquals(first.dropLast(1), second.dropLast(1))
            assertEquals(PromptCacheSectionOrder.contiguousStablePrefix(first),
                PromptCacheSectionOrder.contiguousStablePrefix(second))
            assertFalse(PromptCacheSectionOrder.contiguousStablePrefix(first).contains(a))
            assertTrue(second.last().second.contains(b))
        }
    }

    private fun render(clock: String, task: String): List<Pair<String, String>> =
        PromptCacheSectionOrder.arrange(
            topWorldBooks = listOf("全局世界书/TOP" to "真实人物背景顶部设定"),
            fixedSections = listOf("任务规则/工具协议" to "稳定通用行为原则",
                "角色人设" to "稳定的独立性格与关系"),
            normalWorldBooks = listOf("角色世界书/NORMAL" to "不得改动的世界细节"),
            memorySections = listOf("核心记忆" to "主人明确保存的长期记忆",
                "未完成责任" to "已接受且仍需核实的职责",
                "近期共同记忆" to "本轮变化的历史召回"),
            liveScene = listOf("数字世界权威状态" to "本轮移动和现场状态"),
            dynamicTail = listOf("本轮表达证据" to "本轮从真实语音观察出的变化",
                "本轮任务指令" to task, "权威现实时钟" to clock),
            bottomWorldBooks = listOf("角色世界书/BOTTOM" to "用户明确放在末尾的设定"),
        )

    @Test fun reportedPrefixStopsBeforeTheFirstLiveFieldOnTheActualWire() {
        val fixed = listOf("统一人物协议" to "固定协议", "不随现场变化的证据规则" to "固定证据规则",
            "角色人设" to "长期人格", "核心记忆" to "主人保留的核心")
        val changing = listOf("当前人物关系" to "当前关系", "角色人设" to "不可跨越动态边界")
        val stable = PromptCacheSectionOrder.contiguousStablePrefix(fixed + changing)
        assertEquals("固定协议\n\n固定证据规则\n\n长期人格\n\n主人保留的核心", stable)
        assertFalse(stable.contains("当前关系"))
    }

    @Test fun clockAndTaskChangesLeaveTheCompletePrefixStable() {
        val first = render("2026-11-13T09:16", "本人决定下一步")
        val second = render("2026-11-13T09:21", "这轮新的真实动作")
        val firstDynamic = first.indexOfFirst { it.first == "任务规则/工具协议" }
        assertEquals(5, firstDynamic)
        assertEquals(first.take(firstDynamic), second.take(firstDynamic))
        assertEquals("核心记忆", first[firstDynamic - 2].first)
        assertEquals("未完成责任", first[firstDynamic - 1].first)
        assertEquals("角色世界书/BOTTOM", first.last().first)
        assertEquals("角色世界书/BOTTOM", second.last().first)
        assertEquals("2026-11-13T09:21", second.single { it.first == "权威现实时钟" }.second)
        assertEquals("这轮新的真实动作", second.single { it.first == "本轮任务指令" }.second)
    }

    @Test fun sectionReorderingPreservesEveryOriginalLabelAndValue() {
        val all = render("现在", "任务")
        assertEquals(12, all.size)
        assertEquals(12, all.map { it.first }.toSet().size)
        assertEquals(1, all.count { it.first == "核心记忆" })
        assertEquals("已接受且仍需核实的职责",
            all.single { it.first == "未完成责任" }.second)
        assertTrue(all.indexOfFirst { it.first == "角色世界书/NORMAL" } <
            all.indexOfFirst { it.first == "核心记忆" })
        assertTrue(all.indexOfFirst { it.first == "本轮任务指令" } <
            all.indexOfFirst { it.first == "角色世界书/BOTTOM" })
    }
    @Test fun changingSceneRulesAndDecisionCapabilitiesDoesNotInvalidateCorePrefix() {
        fun sections(rule: String, relation: String, game: String) =
            PromptCacheSectionOrder.arrange(
                topWorldBooks = emptyList(),
                fixedSections = listOf("统一人物协议" to "同一人物协议", "角色身份" to "随现场改变的节律：$game",
                    "角色人设" to "固定人格", "当前人物关系" to relation,
                    "用户资料" to "固定资料", "任务规则/工具协议" to rule,
                    "当前真实游戏能力" to game),
                normalWorldBooks = emptyList(),
                memorySections = listOf("核心记忆" to "长期核心", "未完成责任" to "本轮责任"),
                liveScene = emptyList(), dynamicTail = emptyList(), bottomWorldBooks = emptyList())
        val a = sections("电话规则", "当前关系A", "游戏目录")
        val b = sections("后台规则", "当前关系B", "")
        assertEquals(listOf("统一人物协议", "用户资料", "角色人设", "核心记忆"), a.take(4).map { it.first })
        assertEquals(a.take(4), b.take(4))
        assertEquals("随现场改变的节律：", b.single { it.first == "角色身份" }.second)
        assertEquals("后台规则", b.single { it.first == "任务规则/工具协议" }.second)
        assertEquals("当前关系B", b.single { it.first == "当前人物关系" }.second)
        assertEquals("", b.single { it.first == "当前真实游戏能力" }.second)
        assertEquals(a.map { it.first }.toSet(), b.map { it.first }.toSet())
        assertEquals(a.size, b.size)
    }
    @Test fun unchangedRelationshipsAndResponsibilitiesPrecedeVolatileIdentityAndTools() {
        val fixed = listOf(
            "统一人物协议" to "固定协议", "角色身份" to "实时身份A", "角色人设" to "人格",
            "当前人物关系" to "关系", "用户资料" to "设备归属", "任务规则/工具协议" to "工具A",
            "当前真实游戏能力" to "游戏A", "未来栏目" to "不丢弃")
        val memories = listOf("核心记忆" to "核心", "未完成责任" to "承诺",
            "近期原话" to "刚才", "召回依据" to "往事", "召回依据" to "另一条往事")
        val scene = listOf("数字世界权威状态" to "现场")
        val tail = listOf("本轮任务指令" to "最新任务", "权威现实时钟" to "现在")
        fun arrange(f: List<Pair<String, String>>) = PromptCacheSectionOrder.arrange(
            emptyList(), f, emptyList(), memories, scene, tail, emptyList())
        val before = arrange(fixed)
        val after = arrange(fixed.map { (label, value) ->
            label to if (label in setOf("角色身份", "任务规则/工具协议", "当前真实游戏能力")) value + "B" else value
        })
        val prefix = listOf("统一人物协议", "用户资料", "角色人设", "核心记忆",
            "当前人物关系", "未完成责任")
        assertEquals(prefix, before.take(prefix.size).map { it.first })
        assertEquals(before.take(prefix.size), after.take(prefix.size))
        val original = fixed + memories + scene + tail
        assertEquals(original.groupingBy { it }.eachCount(), before.groupingBy { it }.eachCount())
        fun bytes(sections: List<Pair<String, String>>) =
            sections.map { it.second }.filter(String::isNotBlank).joinToString("\n\n")
                .toByteArray(Charsets.UTF_8).size
        assertEquals(bytes(original), bytes(before))
        assertTrue(before.indexOfFirst { it.first == "数字世界权威状态" } >
            before.indexOfFirst { it.first == "召回依据" })
        assertEquals(tail, before.takeLast(tail.size))
    }
}
