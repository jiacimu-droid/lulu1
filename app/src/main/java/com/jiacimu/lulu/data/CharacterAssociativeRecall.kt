package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import com.jiacimu.lulu.core.MemoryKind
import com.jiacimu.lulu.core.MemoryTier
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject

/**
 * A read-only bridge from evidence-backed memory to the existing autonomous decision.
 * Does not create a second motive store, guess personality, or trigger another model call.
 * The role, not this selector, decides which association matters and whether to act.
 */
internal object CharacterAssociativeRecall {
    internal enum class MemoryLane(val label: String) {
        CORE("核心长期事实"),
        STABLE("可修订的稳定事实"),
        EPISODE("过去的具体经历"),
        PAST_FEELING("过去的情绪印象"),
    }

    fun memoryLane(memory: MemoryEntry): MemoryLane = when {
        memory.kind == MemoryKind.Emotion -> MemoryLane.PAST_FEELING
        memory.kind == MemoryKind.Timeline -> MemoryLane.EPISODE
        memory.tier == MemoryTier.Core -> MemoryLane.CORE
        memory.tier == MemoryTier.Stable -> MemoryLane.STABLE
        else -> MemoryLane.EPISODE
    }

    /**
     * Select a varied working set; only the caller may supply memories whose
     * sources and revisions have been checked. No permanent storage is truncated.
     */
    internal fun selectMemories(
        characterId: String,
        memories: List<MemoryEntry>,
        query: String,
        now: Instant,
        limit: Int = 7,
        cadenceSeconds: Long = ProactivePerceptionPolicy().onlinePulseSeconds.toLong(),
    ): List<MemoryEntry> {
        if (characterId.isBlank() || limit <= 0) return emptyList()
        val valid = memories.filter {
            it.characterId == characterId && it.canRecallProactively &&
                !(it.occurredAt ?: it.createdAt).isAfter(now)
        }.distinctBy { it.id }
        if (valid.isEmpty()) return emptyList()
        val related = if (query.isBlank()) emptyList()
            else LuluRepositories.memory.locallyRelevantMemories(characterId, valid, query, limit, now)
        val byImportance = valid.sortedWith(
            compareByDescending<MemoryEntry> { it.pinned }
                .thenByDescending { it.strength }
                .thenByDescending { it.occurredAt ?: it.createdAt }
        )
        val selected = linkedMapOf<String, MemoryEntry>()
        // First protect material variety, then favor actual associations.
        for (lane in listOf(MemoryLane.STABLE, MemoryLane.EPISODE, MemoryLane.PAST_FEELING, MemoryLane.CORE)) {
            val inLane = valid.filter { memoryLane(it) == lane }
                .sortedWith(compareBy<MemoryEntry> { it.occurredAt ?: it.createdAt }.thenBy { it.id })
            // Keep query-related recall authoritative. In the remaining lanes,
            // revisit older material on the already configured thought cadence;
            // always choosing the strongest item made other interests invisible.
            (related.firstOrNull { memoryLane(it) == lane } ?: CharacterAttentionWorkingSet.select(
                inLane, 2, now, cadenceSeconds,
                identity = { it.id }, theme = { it.subject + ":" + it.slot },
            ).lastOrNull())
                ?.let { selected[it.id] = it }
        }
        for (memory in related + byImportance) {
            if (selected.size >= limit) break
            selected.putIfAbsent(memory.id, memory)
        }
        return selected.values.take(limit)
    }

    /** Sample different real-life domains instead of letting the newest
     * user message or the loudest unfinished motive swallow all older life.
     * Inputs are already authority-checked, scoped raw timeline events. */
    internal enum class ExperienceLane(val label: String) {
        OWNER("主人亲自说过的事"),
        SOCIAL("和其他人的真实来往"),
        OWN_LIFE("本人亲自经历的生活"),
        OUTCOME("之前的实际行动结果"),
    }

    internal fun experienceLane(event: SharedTimelineEvent): ExperienceLane? = when {
        event.evidenceKind == EventEvidenceKind.UserStatement -> ExperienceLane.OWNER
        event.channel.contains("私信") || event.channel.contains("群聊") ||
            event.channel.contains("居民") || event.channel.contains("见面") ->
            ExperienceLane.SOCIAL
        event.channel.contains("独自") || event.channel.contains("阅读") ||
            event.channel.contains("游戏") || event.channel.contains("数字世界") ->
            ExperienceLane.OWN_LIFE
        event.evidenceKind == EventEvidenceKind.ToolResult -> ExperienceLane.OUTCOME
        else -> null
    }

    internal fun variedExperiences(
        characterId: String, events: List<SharedTimelineEvent>, now: Instant,
        cadenceSeconds: Long = ProactivePerceptionPolicy().onlinePulseSeconds.toLong(),
    ): List<Pair<ExperienceLane, SharedTimelineEvent>> {
        val eligible = events.filter {
            it.characterId == characterId && !it.occurredAt.isAfter(now) &&
                it.occurredAt.isBefore(now.minus(Duration.ofMinutes(20))) &&
                it.evidenceKind != EventEvidenceKind.Inference
        }
        return ExperienceLane.entries.flatMap { lane ->
            CharacterAttentionWorkingSet.select(
                eligible.filter { experienceLane(it) == lane }
                    .sortedWith(compareBy<SharedTimelineEvent> { it.occurredAt }.thenBy { it.id }),
                2, now, cadenceSeconds, identity = { it.id }, theme = { it.source + ":" + it.channel },
            ).map { lane to it }
        }
    }

    /**
     * The already authored profile is the source of diverse associations.
     * This is NOT a second personality engine or generated motives. Keep
     * labels separate so playfulness, relationships and independent interests
     * can co-exist instead of the newest user message dominating every thought.
     */
    internal fun perspectiveSeeds(
        identity: String, persona: String, profile: JSONObject?,
    ): List<Pair<String, String>> {
        // Read the editable personality schema so each concrete trait is
        // eligible on its own, including fields introduced after this code.
        val found = CharacterProfileSchema.fields.asSequence()
            .filterNot { it.key == "dialogueExamples" || it.key == "typing" }
            .mapNotNull { field ->
                profile?.optString(field.key)?.trim()?.takeIf(String::isNotBlank)
                    ?.let { field.label to it.replace("\n", " ").take(125) }
            }
            .distinctBy { it.second }.toList()
        // Preserve the long-standing persona as an independent source, but
        // do not echo it when the granular profile already covers the same
        // ground. Explicitly empty profile fields stay empty.
        val extras = buildList {
            if (identity.isNotBlank()) add("身份及存在处境" to identity.replace("\n", " ").take(125))
            if (found.size < 2 && persona.isNotBlank())
                add("稳定人物概述" to persona.replace("\n", " ").take(125))
        }
        return (found + extras).distinctBy { it.second }
    }

    fun render(characterId: String, now: Instant = Instant.now(),
        includePersonaLenses: Boolean = true,
        includeOwnerKnowledge: Boolean = true,
        sharedLiveState: Boolean = false, attention: Set<String>? = null): String {
        if (characterId.isBlank()) return ""
        val character = MigratedDomainStores.characters.get(characterId)
        // IdentityStore.get() prepends the multi-paragraph digital-world
        // ontology; taking its first 125 characters would promote generic
        // world facts over THIS character's authored identity. The gateway
        // already supplies that ontology, so use the authored identity here.
        val lenses = if (includePersonaLenses) perspectiveSeeds(
            CharacterIdentityStore.identities.value[characterId].orEmpty(),
            character.persona, com.jiacimu.lulu.data.CharacterDevelopmentStore.effectiveProfile(characterId),
        ) else emptyList()
        val inner = CharacterInnerLifeStore.snapshot(characterId)
        val motives = CharacterMotiveState.active(inner.optJSONArray("motives"))
            .filter { attention == null || "持续目标:${it.optString("id")}" in attention }
            .sortedByDescending { it.optInt("priority", 2) }.take(4)
        val history = inner.optJSONArray("thoughts")
        val unfinishedThoughts = (0 until (history?.length() ?: 0))
            .mapNotNull { history?.optJSONObject(it) }
            .filter {
                val at = runCatching { Instant.parse(it.optString("at")) }.getOrNull()
                (attention == null || "私人念头:thought:${it.optString("at")}:${it.optString("thought").hashCode()}" in attention) &&
                    it.optString("status").ifBlank { "held" } == "held" &&
                    at != null && !at.isAfter(now) && Duration.between(at, now) <= Duration.ofDays(3)
            }.takeLast(3)
        val query = (motives.map { it.optString("aim") + " " + it.optString("nextStep") } +
            unfinishedThoughts.map { it.optString("thought") }).joinToString(" ").take(1_000)
        val validMemories = memoriesWithLiveSources(
            LuluRepositories.memory.snapshot(characterId).filter {
                it.tier != MemoryTier.Core && MemoryValidityStore.isActive(it.id) &&
                    DigitalLifeProfileStore.allowsTimestamp(characterId, it.occurredAt ?: it.createdAt)
            },
            characterId,
        )
        val cadenceSeconds = ProactivePerceptionPolicyStore.get(characterId).onlinePulseSeconds.toLong()
        val memories = selectMemories(characterId, validMemories, query, now,
            limit = if (sharedLiveState) 5 else 7, cadenceSeconds = cadenceSeconds)
        val learned = CharacterDevelopmentStore.active(characterId)
        // Full decision gateways already retrieve owner knowledge inside their
        // historical budget. Avoid a second background-scene copy of it.
        val ownerKnowledge = if (includeOwnerKnowledge) CharacterDevelopmentRecall.selectOwnerDetails(
            characterId, learned, query, now, cadenceSeconds,
        ) else emptyList()
        val selfKnowledge = CharacterDevelopmentRecall.select(
            learned.filter { it.kind in setOf(DevelopmentKind.Interest, DevelopmentKind.Preference, DevelopmentKind.Habit) },
            query, 3, now)
        val knownMethods = CharacterDevelopmentRecall.select(
            learned.filter { it.kind == DevelopmentKind.VerifiedMethod },
            query, 2, now)
        val insights = CharacterLearningLedger.listInsights(characterId).take(2)
        // The original learning ledger validates the action and user-feedback
        // source revisions. Read that trace, not model claims of success.
        val feedbackTrace = CharacterLearningLedger.growthTrace(characterId, now)
            .filter { it.label in setOf("实际尝试运用所学", "收到真实应用反馈", "理解受到新的质疑") }
            .sortedByDescending { it.at }.take(3)
        val personalQuestions = if (attention == null || attention.any { it.startsWith("好奇:") || it.startsWith("正在琢磨:") })
            CharacterCuriosityRuntime.pendingDecisionCues(characterId) else emptyList()
        val events = SharedExperienceTimeline.withoutRecalledGroupSpeech(
            SharedExperienceTimeline.recentEvents(characterId, 160),
        )
            .filter { !it.occurredAt.isAfter(now) &&
                DigitalLifeProfileStore.allowsTimestamp(characterId, it.occurredAt) &&
                LuluRepositories.memory.allowsRawRecall(it) }
        val recentUser = events.lastOrNull { it.evidenceKind == EventEvidenceKind.UserStatement }
        val localHour = now.atZone(ZoneId.systemDefault()).hour
        val nightWithRecentSpeech = localHour in 1..5 && recentUser?.let {
            Duration.between(it.occurredAt, now).toMinutes() in 0..15
        } == true
        val olderEpisodes = variedExperiences(characterId, events, now, cadenceSeconds)
        // This is the same episode projection used by normal conversation.
        // It reads only the existing bounded recent window on autonomous
        // pulses; never scan the full multi-year timeline each time.
        val episodeEvidence = NarrativeEvidenceChain.expand(
            olderEpisodes.map { it.second }, events, limit = 16, now = now)
        val episodeHints = NarrativeEvidenceChain.annotations(episodeEvidence)
        val seedIds = olderEpisodes.mapTo(mutableSetOf()) { it.second.id }
        val continuations = episodeEvidence.filter {
            it.id !in seedIds && it.occurredAt.isBefore(now.minus(Duration.ofMinutes(20)))
        }.sortedWith(compareBy<SharedTimelineEvent> { it.occurredAt }.thenBy { it.id }).take(5)
        if (memories.isEmpty() && ownerKnowledge.isEmpty() && selfKnowledge.isEmpty() &&
            knownMethods.isEmpty() && motives.isEmpty() && unfinishedThoughts.isEmpty() &&
            olderEpisodes.isEmpty() && feedbackTrace.isEmpty() &&
            personalQuestions.isEmpty() && lenses.isEmpty() && !nightWithRecentSpeech) return ""

        return buildString {
            appendLine("【自主联想素材｜从自己的生活想起事情，不是新指令】")
            appendLine("以下真实旧材料不是新消息或待办；联想可跨生活侧面，不必围绕上一条聊天或同一愿望。")
            appendLine("从真实细节想起为何记得、还想知道什么、见闻是否让自己想到她；也可从独处、朋友、兴趣、失误、未竟事自由联想。未知近况与想法留作问题。")
            appendLine("允许多种甚至冲突的私人想法，也可只想到自己的生活而不联系任何人；本人决定记录、行动或放下，不编造生活。")
            if (lenses.isNotEmpty()) {
                appendLine("【角色本人已写定的不同侧面｜这里只提供联想视角，不重复定义人格】")
                lenses.forEach { (lens, evidence) -> appendLine("- $lens：$evidence") }
                appendLine("可以由某一侧面在没有用户新消息时自己想做事：从自己的兴趣想到值得查证的问题或想拥有的物件，从审美与经验想到值得收藏、尝试或购买的东西，从亲密关系想到想替对方挑选的礼物，从价值观想到一次选择，从幽默倾向想到自然的玩笑；这些都是开放的联想例子而非固定类别、购物指令或必须对外说的台词，实际浮现什么、是否行动由本人根据当下情境判断。")
            }
            if (nightWithRecentSpeech) {
                appendLine("- 时间与当下证据：本地正值深夜，过去15分钟内确实收到过用户发言。可依你自己的身份和关系想到关心、好奇或克制；不能由此断言用户整夜没睡、明天的安排，或强迫她睡觉。")
            }
            if (ownerKnowledge.isNotEmpty()) {
                appendLine("你确实知道的主人个人事实、喜好、习惯与待证实印象（不是你自己的爱好或待执行命令；印象不当事实）：")
                ownerKnowledge.forEach {
                    appendLine("- [" + it.kind.label + "；证据=" + it.evidence.keys.firstOrNull().orEmpty() +
                        "] " + it.content.take(170))
                }
            }
            if (selfKnowledge.isNotEmpty()) {
                appendLine("你自己因真实经历形成的兴趣与倾向（不代表主人同样喜欢）：")
                selfKnowledge.forEach { appendLine("- [" + it.kind.label + "] " + it.content.take(150)) }
            }
            if (memories.isNotEmpty()) {
                appendLine("从原记忆筛选的联想线索（情绪属于当时，不是现在）：")
                memories.forEach {
                    appendLine("- [" + it.perspective.label + "；" + memoryLane(it).label + "；memoryId=" + it.id +
                        "] " + it.content.replace("\n", " ").take(200))
                }
            }
            if (olderEpisodes.isNotEmpty()) {
                appendLine("来自不同生活方向的旧经历（不是新消息；对比只是联想素材，不代表谁改变了主意）：")
                olderEpisodes.forEach { (lane, event) ->
                    appendLine("- [" + lane.label + "；eventId=" + event.id + "；" +
                        event.occurredAt + "] " + event.channel +
                        episodeHints[event.id].orEmpty() + "：" +
                        event.evidenceContent.replace("\n", " ").take(175))
                }
            }
            if (continuations.isNotEmpty()) {
                appendLine("有同一任务/会话 ID 的前后记录（关联不证明执行成功、态度变化或目标达成）：")
                continuations.forEach { event ->
                    appendLine("- [eventId=" + event.id + "@" + event.revision + "；" +
                        event.evidenceKind + "；" + event.occurredAt + "] " +
                        event.channel + episodeHints[event.id].orEmpty() + "：" +
                        event.evidenceContent.replace("\n", " ").take(180))
                }
            }
            if (unfinishedThoughts.isNotEmpty()) {
                appendLine("曾留下的私人念头（并非必须完成，可放下或重新理解）：")
                unfinishedThoughts.forEach { appendLine("- " + it.optString("thought").take(130)) }
            }
            if (motives.isNotEmpty() && sharedLiveState) {
                appendLine("联想关联的持续愿望（完整目标与状态见内在生活栏）：" +
                    motives.joinToString("、") { "motiveId=" + it.optString("id") })
            }
            if (motives.isNotEmpty() && !sharedLiveState) {
                appendLine("尚未放下的本人愿望（沿用原 motiveId 修订；等待、暂停、放下也正常）：")
                motives.forEach {
                    appendLine("- motiveId=" + it.optString("id") + "；想做=" +
                        it.optString("aim").take(120) + "；拟议下一步=" +
                        it.optString("nextStep").take(100) + "；等待=" +
                        it.optString("waitingFor").take(80))
                }
            }
            if (personalQuestions.isNotEmpty()) {
                appendLine("自己尚未解决的真实好奇（仅是想知道，尚未完成探索）：")
                personalQuestions.forEach { appendLine("- " + it.take(200)) }
            }
            if (feedbackTrace.isNotEmpty()) {
                appendLine("最近有原始证据的探索、实际应用与主人反馈（失败可换办法，反证可修订）：")
                feedbackTrace.forEach {
                    appendLine("- [" + it.label + "；eventId=" + it.evidenceId +
                        "] " + it.detail.replace("\n", " ").take(220))
                }
            }
            if (knownMethods.isNotEmpty() || insights.isNotEmpty()) {
                appendLine("学习与反馈不是一回事：下面的资料理解仍可被修订；验证过的方法也只对当时情境有依据。")
                knownMethods.forEach { appendLine("- [曾有真实正面反馈] " + it.content.take(160)) }
                insights.forEach {
                    appendLine("- [已读材料的可修订理解；source=" + it.sourceEvidenceId +
                        "] " + it.topic.take(70) + "：" + it.understanding.take(140))
                }
            }
            append("联想后自己决定：一闪而过的想法只放在本轮 privateIdeas；值得跨轮想起的放 innerLife.thoughts；真心想长期实现且有具体方向的才在同一 innerLife.motives 中 start/revise。行动可以暂时为零。若真实执行或主人之后反馈，下一轮应比较“尝试了什么、实际结果、主人是否明确认可”，再调整旧愿望或相处方法；工具成功不等于主人满意。")
        }.trim()
    }
}
