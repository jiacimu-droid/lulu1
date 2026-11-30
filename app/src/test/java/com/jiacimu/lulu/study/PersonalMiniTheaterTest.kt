package com.jiacimu.lulu.study

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.data.*
import com.jiacimu.lulu.core.WorldBookEntry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PersonalMiniTheaterTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context

    @Before fun setup() {
        LuluRepositories.initialize(context)
        MigratedDomainStores.initialize(context)
        CharacterIdentityStore.initialize(context)
        CharacterLifeStore.initialize(context)
        SharedExperienceTimeline.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        context.getSharedPreferences("lulu_mini_theaters_v1", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun finishedPersonalStoryCanBeContinuedRepeatedlyWithoutOverwritingPreviousPages() {
        val library = MiniTheaterLibrary(context, emptyList())
        val id = library.addPersonal(
            PersonalMiniTheater.Cast("continue-role", "江渡", "有主见又会照顾人"),
            PersonalMiniTheater.Idea("continue", "一个夜晚", "彼此在雨夜相遇。"))
        val opening = library.begin(id, "本篇最初的补充设定", rewrite = false)
        val original = "《一个夜晚》\n\n他撑开了伞。\n\n“和我走吧。”"
        assertTrue(library.finish(id, opening, "complete", text = original))
        assertTrue(runCatching { library.begin(id, "", rewrite = false) }.isFailure)

        val continuation = library.begin(id, "必须忽略的新背景", rewrite = false,
            modelArchiveId = "model-frozen", continueStory = true,
            continuationDirection = "第二天一起去看海")
        val queued = library.items.value.first { it.id == id }
        assertEquals(original, queued.text)
        assertEquals("本篇最初的补充设定", queued.sceneContext)
        assertEquals("第二天一起去看海", queued.continuationDirection)
        assertEquals("model-frozen", queued.generationArchiveId)
        assertTrue(queued.continuing)
        assertTrue(runCatching {
            library.begin(id, "", rewrite = false, continueStory = true)
        }.isFailure)

        val next = MiniTheaterContinuation.append(original,
            "《一个夜晚》\n\n第二天，他们在海边看到了日出。\n\n【小剧场已完】")
        assertEquals(1, next.split("《一个夜晚》").size - 1)
        assertTrue(library.finish(id, continuation, "complete", text = next))
        val after = library.items.value.first { it.id == id }
        assertFalse(after.continuing)
        assertEquals("complete", after.status)
        assertTrue(after.text.startsWith(original))
        assertTrue(after.text.contains("第二天，他们在海边看到了日出。"))
        val reopened = MiniTheaterLibrary(context, emptyList()).items.value.first { it.id == id }
        assertEquals(after.text, reopened.text)
        val nextToken = library.begin(id, "", rewrite = false, continueStory = true)
        val third = MiniTheaterContinuation.append(reopened.text,
            "这次他们踏上了去往山城的火车。\n\n【小剧场已完】")
        assertTrue(library.finish(id, nextToken, "complete", text = third))
        assertTrue(library.items.value.first { it.id == id }.text.startsWith(next))
    }

    @Test fun unfinishedContinuationOrLateResultCannotDamageAnExistingEdition() {
        val library = MiniTheaterLibrary(context, emptyList())
        val id = library.addPersonal(PersonalMiniTheater.Cast("safe", "江渡", "冷静"),
            PersonalMiniTheater.Idea("safe", "原稿", "一场夜谈"))
        val opening = library.begin(id, "", rewrite = false)
        assertTrue(library.finish(id, opening, "complete", text = "《原稿》\n\n最喜欢的原始版本"))
        val old = library.items.value.first { it.id == id }.text
        val first = library.begin(id, "", rewrite = false, continueStory = true)
        assertTrue(runCatching { MiniTheaterContinuation.append(old, "只有半截续写") }.isFailure)
        assertTrue(library.finish(id, first, "failed", error = "未完整生成"))
        assertEquals(old, library.items.value.first { it.id == id }.text)
        val second = library.begin(id, "", rewrite = false, continueStory = true)
        assertFalse(library.finish(id, first, "complete", text = "迟到的旧请求"))
        assertTrue(library.finish(id, second, "complete",
            text = MiniTheaterContinuation.append(old, "后续新剧情\n【小剧场已完】")))
        assertFalse(library.items.value.first { it.id == id }.text.contains("迟到的旧请求"))
    }

    @Test fun continuationPromptKeepsActualHistoryAndWorldRulesWithoutReplayingOriginalPlot() {
        val item = MiniTheaterItem("story", "新世界", "两人在魔法学院初见",
            characterId = "theater-role", characterName = "江渡",
            characterContext = "独立且主动",
            worldMode = "alternate",
            worldBookContext = "学院规则：魔法仅在午夜生效",
            text = "《新世界》\n\n两人已经毕业，他终于说出了自己的秘密。",
            continuing = true, continuationDirection = "想看毕业旅行")
        val request = PersonalMiniTheater.continuationRequest(item)
        assertTrue(request.facts.contains("两人已经毕业"))
        assertTrue(request.facts.contains("学院规则：魔法仅在午夜生效"))
        assertTrue(request.facts.contains("毕业旅行"))
        assertTrue(request.instructions.contains("不得抹去或重写").not() ||
            request.instructions.contains("已经发生"))
        assertTrue(request.instructions.contains("不要重复《篇名》"))
        assertFalse(request.instructions.contains("第一行写《篇名》"))
        assertFalse(request.facts.contains("世界书"))
        assertTrue(request.instructions.contains("续写"))
    }

    @Test fun bodyCharacterCountExcludesTitleMarkersPunctuationAndWhitespace() {
        val story = "《第一页》\n\n你来了，Hi 2026！\n\n“好呀。”\n\n【小剧场已完】"
        assertEquals(11, PersonalTheaterTypography.wordCount(story))
        assertEquals(6, PersonalTheaterTypography.wordCount("旧版番外正文"))
        assertEquals(0, PersonalTheaterTypography.wordCount("《封面》\n\n【小剧场已完】"))
        // Display-only counts cannot alter the original work on disk.
        assertEquals("《第一页》", PersonalTheaterTypography.sections(story).first().text)
    }

    @Test fun ideaProposalsRemainOpenEndedWhenTheWritingModelChanges() {
        val library = MiniTheaterLibrary(context, emptyList())
        val id = library.addPersonal(
            PersonalMiniTheater.Cast("open-plot", "角色", "有主见、独立"),
            PersonalMiniTheater.ideas.first())
        val request = PersonalMiniTheater.request(library.items.value.first { it.id == id })
        assertTrue(request.facts.contains("仅供开场与世界条件参考"))
        assertTrue(request.instructions.contains("不是预先排好的剧情大纲"))
        assertTrue(request.instructions.contains("不要机械照着灵感里的例子逐步演"))
        val ideasPrompt = PersonalMiniTheater.inspirationRequest(emptyList(), emptyList()).instructions
        assertTrue(ideasPrompt.contains("【提案不是剧本】"))
        assertTrue(ideasPrompt.contains("不替写作模型排好故事的步骤"))
    }

    @Test fun readerSeparatesQuotedSpeechFromNarrationWithoutChangingSavedStory() {
        val story = """
            《耳尖藏不住》
            
            空气里有微暖的光。

            “江渡？”你走近两步。

            少年微微一僵，帽子掉了下来。

            “你来了。”

            【小剧场已完】
        """.trimIndent()
        val parts = PersonalTheaterTypography.sections(story)
        assertEquals(listOf(
            PersonalTheaterTypography.Kind.Title,
            PersonalTheaterTypography.Kind.Narration,
            PersonalTheaterTypography.Kind.Dialogue,
            PersonalTheaterTypography.Kind.Narration,
            PersonalTheaterTypography.Kind.Narration,
            PersonalTheaterTypography.Kind.Dialogue,
            PersonalTheaterTypography.Kind.End,
        ), parts.map { it.kind })
        assertEquals("“江渡？”", parts[2].text)
        assertEquals("你走近两步。", parts[3].text)
        assertEquals("《耳尖藏不住》", parts[0].text)
        assertEquals("少年微微一僵，帽子掉了下来。", parts[4].text)
        assertEquals("“你来了。”", parts[5].text)
        assertEquals("【小剧场已完】", parts[6].text)

        val library = MiniTheaterLibrary(context, emptyList())
        val id = library.addPersonal(PersonalMiniTheater.Cast("reader-role", "角色", "独立人物"),
            PersonalMiniTheater.ideas.first())
        val token = library.begin(id, "", rewrite = false)
        assertTrue(library.finish(id, token, "complete", text = story))
        // Rendering a story never edits the canonical stored text or its evidence.
        PersonalTheaterTypography.sections(library.items.value.single().text)
        assertEquals(story, library.items.value.single().text)
    }

    @Test fun readerSupportsSingleLineQuotePlainParagraphsAndOldUnstructuredText() {
        val parts = PersonalTheaterTypography.sections(
            "“只说一句。”\n旁白没有空行。\n\n我没有加首行缩进。")
        assertEquals(listOf(
            PersonalTheaterTypography.Kind.Dialogue,
            PersonalTheaterTypography.Kind.Narration,
            PersonalTheaterTypography.Kind.Narration,
        ), parts.map { it.kind })
        assertEquals("只说一句。", parts.first().text.removeSurrounding("“", "”"))
        assertTrue(PersonalTheaterTypography.sections(" \n \n ").isEmpty())
        assertEquals(listOf(PersonalTheaterTypography.Kind.Narration),
            PersonalTheaterTypography.sections("旧版保存的普通正文").map { it.kind })
    }

    @Test fun longNarrationGetsReadableVisualBeatsWithoutChangingTheStoredFiction() {
        val paragraph = "雨停之后，江渡先推开了屋檐下的木门，确认街角没有人等着。" +
            "他发现门后留下了一盏没有熄灭的灯，灯罩上还沾着昨夜的水汽。" +
            "你刚要问他是不是看见了什么，他却抬手示意你先听一听走廊里的脚步声。" +
            "脚步声慢慢停住，原本紧张的空气忽然松了下来。"
        val story = "《雨后》\n\n" + paragraph + "\n\n“回来吧。”\n\n【小剧场已完】"
        val canonical = PersonalTheaterTypography.sections(story)
        assertEquals(1, canonical.count { it.kind == PersonalTheaterTypography.Kind.Narration })
        val reading = PersonalTheaterTypography.readingSections(story)
        val displayedNarration = reading.filter { it.kind == PersonalTheaterTypography.Kind.Narration }
        assertTrue(displayedNarration.size >= 2)
        assertEquals(paragraph, displayedNarration.joinToString("") { it.text })
        assertFalse(displayedNarration.first().softBreakBefore)
        assertTrue(displayedNarration.drop(1).all { it.softBreakBefore })
        assertEquals(listOf("“回来吧。”"),
            reading.filter { it.kind == PersonalTheaterTypography.Kind.Dialogue }.map { it.text })
        assertEquals(PersonalTheaterTypography.Kind.End, reading.last().kind)
        assertEquals(1, PersonalTheaterTypography.readingSections("没有标点的短正文").size)
        // A spoken quote isn't chopped mid-sentence just for being long.
        val oneQuote = "“" + "他想了想才回答，".repeat(17) + "好。”"
        assertEquals(1, PersonalTheaterTypography.readingSections(oneQuote).size)
        assertEquals(story, story.toString())
    }

    @Test fun newStoriesRequestNaturalMobileParagraphsAndIndependentDialogue() {
        val library = MiniTheaterLibrary(context, emptyList())
        val id = library.addPersonal(PersonalMiniTheater.Cast("prose-test", "江渡", "细心又狡黠"),
            PersonalMiniTheater.ideas.first())
        val instructions = PersonalMiniTheater.request(library.items.value.first { it.id == id }).instructions
        assertTrue(instructions.contains("手机阅读的叙事节奏"))
        assertTrue(instructions.contains("角色直接说出的对白通常独立成段"))
        assertTrue(instructions.contains("不是硬按字数"))
    }

    @Test fun roleSnapshotAndFictionStayOutsideRealMemoryAndOtherCharactersWorks() {
        val a = MigratedDomainStores.characters.create("江渡番外测试", "独立、有审美、主动可靠")
        val b = MigratedDomainStores.characters.create("女性角色测试", "女性，机灵，语言直接")
        CharacterIdentityStore.set(b.characterId, "一名成年女性店员，有自己的生活")
        SharedExperienceTimeline.record("fiction-private", a.characterId, "私聊", "用户",
            "不应交给番外作者的真实私聊秘密", Instant.now(), triggerExtraction = false,
            source = "message", evidenceKind = EventEvidenceKind.UserStatement)
        CharacterInnerLifeStore.recordInnerVoice(a.characterId, "fiction-private", "不应交给番外作者的实时心声")
        val beforeTimeline = SharedExperienceTimeline.all(a.characterId)
        val beforeMind = CharacterInnerLifeStore.snapshot(a.characterId).toString()
        val beforeLife = CharacterLifeStore.state(a.characterId).toString()
        val beforePersona = MigratedDomainStores.characters.get(a.characterId).persona
        val library = MiniTheaterLibrary(context, emptyList())
        val idA = library.addPersonal(PersonalMiniTheater.capture(a.characterId),
            PersonalMiniTheater.ideas.first { it.id == "swap" }, PersonalMiniTheater.variations.first { it.id == "tender" })
        val idB = library.addPersonal(PersonalMiniTheater.capture(b.characterId),
            PersonalMiniTheater.ideas.first { it.id == "thumb" }, PersonalMiniTheater.variations.first())
        val bound = library.items.value.first { it.id == idA }
        val request = PersonalMiniTheater.request(bound)
        assertTrue(request.facts.contains("独立、有审美"))
        assertTrue(request.facts.contains("交换了身体"))
        assertTrue(request.facts.contains("本篇暂时放大"))
        assertFalse(request.facts.contains("真实私聊秘密"))
        assertFalse(request.facts.contains("实时心声"))
        val femaleRequest = PersonalMiniTheater.request(library.items.value.first { it.id == idB })
        assertTrue(femaleRequest.facts.contains("成年女性店员"))
        assertFalse(femaleRequest.facts.contains("独立、有审美"))
        val token = library.begin(idA, "", false)
        assertTrue(library.finish(idA, token, "complete", text = "这是一篇明确的虚构身体互换作品。"))
        val reloaded = MiniTheaterLibrary(context, emptyList())
        assertEquals(a.characterId, reloaded.items.value.first { it.id == idA }.characterId)
        assertEquals(bound.characterContext, reloaded.items.value.first { it.id == idA }.characterContext)
        assertEquals(b.characterId, reloaded.items.value.first { it.id == idB }.characterId)
        assertEquals(beforeTimeline, SharedExperienceTimeline.all(a.characterId))
        assertEquals(beforeMind, CharacterInnerLifeStore.snapshot(a.characterId).toString())
        assertEquals(beforeLife, CharacterLifeStore.state(a.characterId).toString())
        assertEquals(beforePersona, MigratedDomainStores.characters.get(a.characterId).persona)
    }

    @Test fun failedRewriteRetainsEditionAndRejectsStaleTokenWithoutReusingDraft() {
        val library = MiniTheaterLibrary(context, emptyList())
        val cast = PersonalMiniTheater.Cast("test-role", "角色", "原本人格")
        val id = library.addPersonal(cast, PersonalMiniTheater.ideas.first(), PersonalMiniTheater.variations.first())
        val first = library.begin(id, "", false)
        library.finish(id, first, "complete", text = "已经完成的旧版番外")
        val rewrite = library.begin(id, "这次换一种发展", true)
        assertFalse(library.finish(id, first, "complete", text = "旧请求迟到"))
        val rewriting = library.items.value.first { it.id == id }
        assertFalse(PersonalMiniTheater.request(rewriting).facts.contains("已经完成的旧版番外"))
        assertTrue(library.finish(id, rewrite, "failed", error = "模型请求失败"))
        assertEquals("已经完成的旧版番外", library.items.value.first { it.id == id }.text)
        assertTrue(library.items.value.first { it.id == id }.rewriting)
        val retry = library.begin(id, "", false)
        library.finish(id, retry, "complete", text = "完整的新版本")
        assertEquals("完整的新版本", library.items.value.first { it.id == id }.text)
        assertFalse(library.items.value.first { it.id == id }.rewriting)
    }

    @Test fun legacyUnboundWorksRemainReadableAndNewTemplatesDoNotNeedAPlanner() {
        val raw = JSONArray().put(JSONObject().put("id", "old").put("title", "旧小剧场")
            .put("prompt", "原要求").put("text", "已保存的正文").put("status", "complete"))
        context.getSharedPreferences("lulu_mini_theaters_v1", Context.MODE_PRIVATE).edit()
            .putString("items", raw.toString()).commit()
        val library = MiniTheaterLibrary(context, emptyList())
        val old = library.items.value.single()
        assertEquals("", old.characterId)
        assertEquals("已保存的正文", old.text)
        val seen = (0..PersonalMiniTheater.ideas.size).flatMap {
            PersonalMiniTheater.suggestions(it).map { idea -> idea.id }
        }.toSet()
        assertEquals(PersonalMiniTheater.ideas.map { it.id }.toSet(), seen)
        assertEquals(3, PersonalMiniTheater.suggestions(-1).size)
        assertEquals("原要求", library.items.value.single().prompt)
    }
    @Test fun aSingleSystemOrCustomPremiseNeedsNoPersonalitySelection() {
        val library = MiniTheaterLibrary(context, emptyList())
        val cast = PersonalMiniTheater.Cast("single-premise-role", "角色", "保留本人的判断方式")
        val guidance = "身体互换之后，双方要一起完成一件事。\n结尾让角色坦白一个小小的心愿。"
        val custom = PersonalMiniTheater.customIdea(guidance)
        val customId = library.addPersonal(cast, custom)
        val work = library.items.value.first { it.id == customId }
        assertEquals(guidance, work.prompt)
        assertEquals("", work.variationContext)
        val request = PersonalMiniTheater.request(work)
        assertTrue(request.facts.contains(guidance))
        assertFalse(request.facts.contains("旧版作品保留的补充设定"))
        val systemId = library.addPersonal(cast,
            PersonalMiniTheater.ideas.first { it.id == "tender-spell" })
        val system = library.items.value.first { it.id == systemId }
        // Public presets describe a possible situation without assigning every role
        // the same personality or romantic identity.
        assertTrue(system.prompt.contains("原本已经具有的关怀或细腻一面"))
        assertTrue(system.prompt.contains("具体表现取决于角色本人"))
        assertTrue(system.prompt.contains("不是预设的恋爱身份"))
        assertEquals("", system.variationContext)
        assertThrows(IllegalArgumentException::class.java) { PersonalMiniTheater.customIdea("  ") }
    }


    @Test fun readerKeepsParagraphsAndSeparatesActualSpeechWithoutLosingFiction() {
        val original = """
            《偷偷冒出来的耳朵》

            你走过去。
            他把帽檐压低，耳朵却抖了抖。

            “江渡？”
            他耳尖一下竖起来。

            “你来啦。”他笑着偏过头。

            你说“别装”，他一下没绷住。

            【小剧场已完】
        """.trimIndent()
        val sections = PersonalTheaterTypography.sections(original)
        assertEquals(listOf(
            PersonalTheaterTypography.Kind.Title,
            PersonalTheaterTypography.Kind.Narration,
            PersonalTheaterTypography.Kind.Dialogue,
            PersonalTheaterTypography.Kind.Narration,
            PersonalTheaterTypography.Kind.Dialogue,
            PersonalTheaterTypography.Kind.Narration,
            PersonalTheaterTypography.Kind.Narration,
            PersonalTheaterTypography.Kind.End,
        ), sections.map { it.kind })
        assertEquals("你走过去。\n他把帽檐压低，耳朵却抖了抖。", sections[1].text)
        assertEquals("“江渡？”", sections[2].text)
        assertEquals("他耳尖一下竖起来。", sections[3].text)
        assertEquals("“你来啦。”", sections[4].text)
        assertEquals("他笑着偏过头。", sections[5].text)
        // The quoted line and its gesture belong to the same paragraph,
        // so the reader should use a small gap rather than full paragraph spacing.
        assertEquals(sections[2].paragraphIndex, sections[3].paragraphIndex)
        assertNotEquals(sections[3].paragraphIndex, sections[4].paragraphIndex)
        assertEquals(sections[4].paragraphIndex, sections[5].paragraphIndex)
        assertEquals("你说“别装”，他一下没绷住。", sections[6].text)
        assertEquals("偷偷冒出来的耳朵", PersonalTheaterTypography.leadingTitle(sections, "备用标题"))
        assertEquals("备用标题", PersonalTheaterTypography.leadingTitle(
            PersonalTheaterTypography.sections("先有旁白\n\n《中途的小标题》"),
            "备用标题"))
        // Reading is only a projection. This test never rewrites an original work.
        assertEquals(original, original.toString())
    }

    @Test fun readerSupportsLegacyUntitledAndEmptyWorks() {
        assertTrue(PersonalTheaterTypography.sections(" \n  ").isEmpty())
        val untitled = PersonalTheaterTypography.sections("天亮了。\r\n他转头望过来。")
        assertEquals(1, untitled.size)
        assertEquals(PersonalTheaterTypography.Kind.Narration, untitled.single().kind)
        assertEquals("天亮了。\n他转头望过来。", untitled.single().text)
        assertEquals("旧作品", PersonalTheaterTypography.leadingTitle(untitled, "旧作品"))
        val standalone = PersonalTheaterTypography.sections("「我没事。」")
        assertEquals(PersonalTheaterTypography.Kind.Dialogue, standalone.single().kind)
    }

    @Test fun originalWorldAndAlternateWorldUseDifferentIdentityBoundariesAndPersist() {
        val character = MigratedDomainStores.characters.create(
            "可穿越角色", "观察敏锐、嘴上冷静、行动有点冒险精神")
        CharacterIdentityStore.set(character.characterId, "住在露露机数字世界，职业是虚拟咖啡师")
        CharacterLifeStore.setProfile(character.characterId, "care",
            "亲密相处时可以自信地主导，也愿意把主导交给亲近的人；原世界称呼主人。")
        val original = PersonalMiniTheater.capture(character.characterId)
        val alternate = PersonalMiniTheater.capture(character.characterId, "alternate")
        assertTrue(original.material.contains("虚拟咖啡师"))
        assertTrue(alternate.material.contains("观察敏锐"))
        assertTrue(alternate.material.contains("自信地主导"))
        assertTrue(alternate.material.contains("身份、世界观或既定关系"))
        assertFalse(alternate.material.contains("虚拟咖啡师"))
        assertFalse(alternate.material.contains("原设身份与背景"))
        val library = MiniTheaterLibrary(context, emptyList())
        val originalId = library.addPersonal(original, PersonalMiniTheater.ideas.first())
        val alternateId = library.addPersonal(alternate, PersonalMiniTheater.customIdea(
            "这次双方在陌生城市第一次见面。"))
        val originalWork = library.items.value.first { it.id == originalId }
        val alternateWork = library.items.value.first { it.id == alternateId }
        assertEquals("original", originalWork.worldMode)
        assertEquals("alternate", alternateWork.worldMode)
        assertTrue(PersonalMiniTheater.request(originalWork).instructions.contains("原世界番外"))
        assertTrue(PersonalMiniTheater.request(alternateWork).instructions.contains("彻底架空"))
        assertFalse(PersonalMiniTheater.request(alternateWork).facts.contains("虚拟咖啡师"))
        val restored = MiniTheaterLibrary(context, emptyList())
        assertEquals("alternate", restored.items.value.first { it.id == alternateId }.worldMode)
        assertEquals("original", restored.items.value.first { it.id == originalId }.worldMode)
    }

    @Test fun animalTemperamentMetaphorsStayCharacterTraitsNotFixedStoryLabels() {
        val fictionalPersona = "有时像小狐狸般机灵地主动接近，也可以像小狗一样自愿柔软、信任别人。"
        val cast = PersonalMiniTheater.Cast("metaphor-role", "角色", fictionalPersona)
        val library = MiniTheaterLibrary(context, emptyList())
        val originalId = library.addPersonal(cast, PersonalMiniTheater.customIdea("两人一起处理一场误会。"))
        val original = PersonalMiniTheater.request(library.items.value.first { it.id == originalId })
        assertTrue(original.facts.contains(fictionalPersona))
        assertTrue(original.instructions.contains("行为侧面"))
        assertTrue(original.instructions.contains("不需要解释他此刻切换了哪一种人格"))
        assertTrue(original.instructions.contains("不要把人格比喻反复写成旁白的"))
        val alternateId = library.addPersonal(
            cast.copy(worldMode = "alternate"), PersonalMiniTheater.customIdea("陌生城市里第一次合作。"))
        val alternate = PersonalMiniTheater.request(library.items.value.first { it.id == alternateId })
        assertTrue(alternate.instructions.contains("彻底架空"))
        assertTrue(alternate.instructions.contains("这些是可能的行为侧面"))
        val earsId = library.addPersonal(cast, PersonalMiniTheater.ideas.first { it.id == "cat" })
        val ears = PersonalMiniTheater.request(library.items.value.first { it.id == earsId })
        assertTrue(ears.facts.contains("耳朵和尾巴"))
        assertTrue(ears.instructions.contains("如果本篇明确设有兽耳、尾巴"))
        assertFalse(ears.instructions.contains("所有动物元素都不许出现"))
    }

    @Test fun selectedWorldBookRulesAreIsolatedPersistedAndFrozenPerWork() {
        val library = MiniTheaterLibrary(context, emptyList())
        val cast = PersonalMiniTheater.Cast("story-role", "角色", "稳重但爱开玩笑")
        val books = listOf(
            WorldBookEntry("sea", "水下城市", "海底的所有灯塔每天只在黎明鸣响。", false, emptyMap()),
            WorldBookEntry("forest", "月亮森林", "这里的每棵树都能记录声音。", true, emptyMap()),
        )
        val id = library.addPersonal(cast, PersonalMiniTheater.ideas.first(),
            selectedWorldBookIds = setOf("sea"), availableWorldBooks = books)
        val noBookId = library.addPersonal(cast.copy(worldMode = "alternate"),
            PersonalMiniTheater.customIdea("平行世界里第一次相遇"))
        val work = library.items.value.first { it.id == id }
        assertEquals(listOf("sea"), work.worldBookIds)
        assertTrue(work.worldBookContext.contains("海底的所有灯塔"))
        assertFalse(work.worldBookContext.contains("每棵树"))
        val request = PersonalMiniTheater.request(work)
        assertTrue(request.facts.contains("水下城市"))
        assertFalse(request.facts.contains("月亮森林"))
        assertFalse(request.instructions.contains("世界书"))
        assertFalse(request.facts.contains("世界书"))
        assertTrue(request.facts.contains("水下城市：海底的所有灯塔每天只在黎明鸣响。"))
        assertFalse(PersonalMiniTheater.request(library.items.value.first { it.id == noBookId }).facts.contains("海底的所有灯塔"))
        assertEquals("", library.items.value.first { it.id == noBookId }.worldBookContext)
        val reopened = MiniTheaterLibrary(context, emptyList())
        val frozen = reopened.items.value.first { it.id == id }
        assertEquals(work.worldBookContext, frozen.worldBookContext)
        // Rewrites use the original selected snapshot even if the source entry changes.
        val token = reopened.begin(id, "", rewrite = false)
        assertTrue(reopened.finish(id, token, "draft", text = "已有开篇"))
        val rewrite = reopened.begin(id, "", rewrite = true)
        val duringRewrite = reopened.items.value.first { it.id == id }
        assertEquals(work.worldBookContext, duringRewrite.worldBookContext)
        assertTrue(PersonalMiniTheater.request(duringRewrite).facts.contains("海底的所有灯塔"))
        assertTrue(reopened.finish(id, rewrite, "complete", text = "新版完结"))
        assertThrows(IllegalArgumentException::class.java) {
            reopened.addPersonal(cast, PersonalMiniTheater.ideas.first(),
                selectedWorldBookIds = setOf("deleted"), availableWorldBooks = books)
        }
    }

    @Test fun legacyWorldBookSnapshotIsWrittenAsPlainStoryFacts() {
        val legacy = listOf(
            "【本篇明确选中的世界书｜仅本篇虚构设定】",
            "以下条目作为本篇的环境、社会与故事规律，不代表角色在原世界的真实经历。",
            "保留本篇选定的原世界或平行世界模式及角色的稳定人格；遇到冲突，依用户本篇明确要求来安排剧情，不要擅自把另一个世界的身份和关系搬来。",
            "- 水下城市：海底的灯塔在黎明鸣响。",
        ).joinToString("\n")
        val work = MiniTheaterItem(
            id = "old-story", title = "旧番外", prompt = "潮汐之夜",
            characterId = "story-role", characterName = "角色",
            characterContext = "机智而克制", worldBookContext = legacy,
        )
        val generated = PersonalMiniTheater.request(work)
        assertTrue(generated.facts.contains("水下城市：海底的灯塔在黎明鸣响。"))
        assertFalse(generated.facts.contains("世界书"))
        assertFalse(generated.instructions.contains("世界书"))
        assertEquals(legacy, work.worldBookContext) // Keep persisted snapshot intact.
    }

    @Test fun truncatedModelArrayKeepsFinishedIdeasAndNeverPersistsIncompleteTail() {
        // Real provider failure: opening {"ideas":[ is present but output budget ends
        // midway through a later JSON string; previously the entire paid batch was lost.
        val result = """{"ideas":[
            {"title":"三分钟重置回廊","premise":"两人误入古代遗迹，必须共同破解机关，在倒计时里带走不会重置的线索。"},
            {"title":"假死调查员","premise":"两名互不相识的调查者在同一夜进入荒废当铺，发现一份足以改变双方身份的旧证据。"},
            {"title":"半途截断","premise":"这是没有结尾的故事"""
        val rescued = PersonalMiniTheater.parseGeneratedIdeas(result)
        assertEquals(listOf("三分钟重置回廊", "假死调查员"), rescued.map { it.title })
        val library = MiniTheaterLibrary(context, emptyList())
        assertEquals(2, library.addCreativeIdeas(rescued))
        assertEquals(2, MiniTheaterLibrary(context, emptyList()).creativeIdeas.value.size)
        assertFalse(library.creativeIdeas.value.any { it.title == "半途截断" })
        assertEquals(0, library.addCreativeIdeas(rescued))
    }

    @Test fun ideaRecoveryRespectsJsonEscapesAndDoesNotInventAnUnfinishedFirstItem() {
        val complete = """{"ideas":[
            {"title":"书房的镜子","premise":"镜子上出现了\"请别回头\"几个字，两人必须互相协作，才能找到幕后留下的线索。"},
            {"title":"午夜的约定","premise":"城里的钟每响一次，就会换一个人保管钥匙，两人必须抢在天亮前追上它。"}
        ]}"""
        val parsed = PersonalMiniTheater.parseGeneratedIdeas(complete)
        assertEquals(2, parsed.size)
        assertTrue(parsed[0].premise.contains("请别回头"))
        assertThrows(IllegalArgumentException::class.java) {
            PersonalMiniTheater.parseGeneratedIdeas(
                """{"ideas":[{"title":"没写完","premise":"只留下"""
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PersonalMiniTheater.parseGeneratedIdeas("Unauthenticated provider error")
        }
        assertTrue(PersonalMiniTheater.inspirationRequest(emptyList(), emptyList())
            .instructions.contains("65—105个汉字"))
    }

    @Test fun imaginativeBatchExplainsReaderExperienceAndPersistsWorldRecommendation() {
        val instruction = PersonalMiniTheater.inspirationRequest(emptyList(), emptyList()).instructions
        assertTrue(instruction.contains("读者先于设定"))
        assertTrue(instruction.contains("具体互动"))
        assertTrue(instruction.contains("不设固定配额"))
        assertTrue(instruction.contains("女尊"))
        assertTrue(instruction.contains("读心术"))
        assertTrue(instruction.contains("worldMode"))

        val ideas = PersonalMiniTheater.parseGeneratedIdeas(
            """{"ideas":[
              {"title":"女侯的婚约","premise":"女尊王朝里你握着兵权，对方必须与尚不相识的你合作查案，却在宫宴上发现所有证人都指向你。","worldMode":"alternate"},
              {"title":"只能说出真心的雨夜","premise":"熟悉的城市里下起奇怪的雨，两人每说一句谎都会让路灯熄灭，必须想办法走过那条长街。","worldMode":"original"},
              {"title":"旧模型没有模式","premise":"一个不依赖世界模式元数据的旧作品提案也必须仍能保存，以免升级后丢失已生成内容。"}
            ]}""")
        assertEquals(listOf("alternate", "original", "original"),
            ideas.map { it.recommendedWorldMode })
        val library = MiniTheaterLibrary(context, emptyList())
        assertEquals(3, library.addCreativeIdeas(ideas))
        val restored = MiniTheaterLibrary(context, emptyList()).creativeIdeas.value
        assertEquals(listOf("alternate", "original", "original"),
            restored.map { it.recommendedWorldMode })
        assertEquals("alternate",
            PersonalMiniTheater.ideas.first { it.id == "reverse" }.recommendedWorldMode)
    }

    @Test fun rejectedDuplicatePremiseDoesNotConsumeAnOtherwiseNewTitle() {
        val library = MiniTheaterLibrary(context, emptyList())
        val title = "意外的双重借书证"
        val collision = PersonalMiniTheater.Idea("dup", title, PersonalMiniTheater.ideas.first().premise)
        val valid = PersonalMiniTheater.Idea("new", title,
            "两人在互不相识的两所学校收到同一张借书证，一次误会让他们不得不共同追查书的主人。")
        assertEquals(1, library.addCreativeIdeas(listOf(collision, valid)))
        assertEquals(listOf("new"), library.creativeIdeas.value.map { it.id })
    }

    @Test fun creativeIdeaBatchesAreSavedReusedAndFilteredAgainstExistingPremises() {
        val library = MiniTheaterLibrary(context, emptyList())
        val generated = PersonalMiniTheater.parseGeneratedIdeas(
            """{"ideas":[
                {"title":"海上收音机","premise":"两人在风暴夜被困不同船舱，只能通过短波广播协作解开谜题、求得救援。"},
                {"title":"反向直播","premise":"一场游戏直播中双方身份被全网误认，必须在不暴露真相的情况下共同完成公开挑战。"}
            ]}""")
        assertEquals(2, generated.size)
        assertEquals(2, library.addCreativeIdeas(generated))
        assertEquals(0, library.addCreativeIdeas(generated))
        val reopened = MiniTheaterLibrary(context, emptyList())
        assertEquals(2, reopened.creativeIdeas.value.size)
        val facts = PersonalMiniTheater.inspirationRequest(
            PersonalMiniTheater.ideas + reopened.creativeIdeas.value, reopened.items.value).facts
        assertTrue(facts.contains("反向直播"))
        assertTrue(facts.contains("醒来竟然交换了身体"))
        assertThrows(IllegalArgumentException::class.java) {
            PersonalMiniTheater.parseGeneratedIdeas("not a JSON result")
        }
    }


    @Test fun requestedLengthOverridesDefaultForCustomAndContinuation() {
        val idea = PersonalMiniTheater.customIdea("雨夜相遇，写五千字")
        val item = MiniTheaterItem("length", idea.title, idea.premise, characterId = "role")
        assertEquals(5000, PersonalMiniTheater.requestedLength(item))
        assertEquals(16500, PersonalMiniTheater.outputBudget(item))
        assertTrue(PersonalMiniTheater.request(item).instructions.contains("没有明确要求时才默认"))
        val continued = item.copy(text = "他撑开了伞。", continuing = true,
            continuationDirection = "这回写3000—4000字")
        assertEquals(4000, PersonalMiniTheater.requestedLength(continued))
        assertEquals(13500, PersonalMiniTheater.outputBudget(continued))
        assertTrue(PersonalMiniTheater.continuationRequest(continued).instructions.contains("只计本轮新增正文"))
        assertEquals(4500, PersonalMiniTheater.outputBudget(continued.copy(continuationDirection = "接着写")))
        assertEquals(2000, PersonalMiniTheater.requestedLength(item.copy(sceneContext = "改为两千字")))
    }

    @Test fun quickDeleteRejectsOtherRoleAndLateGenerationResult() {
        val library = MiniTheaterLibrary(context, emptyList())
        val id = library.addPersonal(PersonalMiniTheater.Cast("delete-role", "角色", "温和"),
            PersonalMiniTheater.ideas.first())
        val other = library.addPersonal(PersonalMiniTheater.Cast("other-role", "另一位", "温和"),
            PersonalMiniTheater.ideas.first())
        val token = library.begin(id, "", rewrite = false)
        assertFalse(library.deletePersonal(id, "other-role"))
        assertTrue(library.deletePersonal(id, "delete-role"))
        assertFalse(library.finish(id, token, "complete", text = "迟到的正文"))
        assertEquals(listOf(other), library.items.value.map { it.id })
        assertEquals(listOf(other), MiniTheaterLibrary(context, emptyList()).items.value.map { it.id })
    }
}
