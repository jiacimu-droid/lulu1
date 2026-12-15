package com.jiacimu.lulu.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

data class CharacterDefinitionSnapshot(
    val displayName: String,
    val identity: String,
    val persona: String,
    val configurationKey: List<String>,
    /** Object-specific agreements are not the person's stable temperament. */
    val relationships: String = "",
) {
    fun hasSameConfiguration(other: CharacterDefinitionSnapshot): Boolean = configurationKey == other.configurationKey

    fun personaPromptSection(): String = persona.takeIf(String::isNotBlank)?.let {
        "人物核心简介与分层稳定人格（行为先验层）：\n$it"
    }.orEmpty()

    fun relationshipPromptSection(): String = relationships.takeIf(String::isNotBlank)?.let {
        "【当前人物关系｜只适用于相应对象与原世界，不是对所有人的共同性格】\n$it"
    }.orEmpty()

    /** Dynamic system capability, deliberately separate from editable identity and interests. */
    fun gameCapabilityPromptSection(): String =
        "【当前真实游戏邀约能力｜系统事实，不是人设兴趣或已玩经历】" +
            "目前可实际向用户发出游戏馆邀约的项目：" +
            com.jiacimu.lulu.games.GameInvitationCatalog.titles.values.joinToString("、") + "。" +
            "角色可以喜欢、畅想或讨论尚未推出的玩法，亦可明确说想以后一起玩；" +
            "但人物兴趣、故事设定、口头猜谜不证明游戏馆存在对应入口，" +
            "不能把尚未接入的项目描述为现在可开局、可组队或已有真实战绩。" +
            "当用户说明某玩法目前不能玩时，承接这条新事实，不要继续声称可以在游戏馆玩。" +
            "是否改提其他真实玩法由本人决定，不必朗读能力清单。"

    fun promptSection(includeRelationships: Boolean = true): String = listOf(
        "【当前角色设定｜以本次读取的用户设定为准，旧台词、记忆摘要与成长记录不得覆盖或补回旧设定】",
        "角色名称：$displayName",
        identity.takeIf(String::isNotBlank)?.let { "身份与背景事实：\n$it" }.orEmpty(),
        personaPromptSection(),
        relationshipPromptSection().takeIf { includeRelationships }.orEmpty(),
        gameCapabilityPromptSection(),
    ).filter(String::isNotBlank).joinToString("\n\n")
}

/** Every Full-context gateway call uses this same assembly, including voice and meetings. */
object CharacterRuntime {
    /** Read live stores at prompt assembly; never use a conversation's cached role definition. */
    fun definition(characterId: String, includeOriginalWorld: Boolean = true,
        unavailableEventIds: Set<String> = emptySet(),
    ): CharacterDefinitionSnapshot {
        val character = MigratedDomainStores.characters.get(characterId)
        val lifeState = CharacterLifeStore.state(characterId)
        // One live relationship projection for the user and every other known
        // person. No Jiang-Du-specific relationship prompt branch here.
        val persona = listOf(
            character.persona,
            CharacterLifeStore.profileContext(characterId, unavailableEventIds, lifeState),
        ).filter(String::isNotBlank).joinToString("\n\n")
        if (!includeOriginalWorld) {
            return CharacterDefinitionSnapshot(
                character.displayName, "", persona, listOf(character.displayName, persona),
            )
        }
        val relationships = CharacterSocialRelationship.promptSection(characterId)
        val life = DigitalLifeProfileStore.get(characterId)
        return CharacterDefinitionSnapshot(character.displayName, CharacterIdentityStore.get(characterId), persona,
            listOf(character.displayName, CharacterIdentityStore.identities.value[characterId].orEmpty(), persona,
                life.lifeForm.name, life.bornAt?.toString().orEmpty(),
                lifeState.optJSONObject("expressionPreferences")?.toString().orEmpty(),
                // Approved dialogue samples are expression exemplars, not
                // biographical facts; nevertheless updating them invalidates
                // the same role's live configuration snapshot.
                lifeState.optJSONObject("profile")
                    ?.optString("dialogueExamples").orEmpty(), relationships), relationships)
    }

    fun definitionChanges(characterId: String): Flow<CharacterDefinitionSnapshot> = combine(
        MigratedDomainStores.characters.settings, CharacterIdentityStore.identities, CharacterLifeStore.states,
        DigitalLifeProfileStore.profiles,
    ) { _, _, _, _ -> Unit }.let { settingsChanges ->
        combine(settingsChanges, CharacterDevelopmentStore.revisions, SharedExperienceTimeline.revisions) { _, _, _ ->
            definition(characterId)
        }
    }.distinctUntilChanged { old, new -> old.hasSameConfiguration(new) }

    suspend fun memory(
        characterId: String,
        request: UnifiedMemoryRequest,
        budget: PromptContextBudget? = null,
        paidRanking: Boolean = true,
        recallSession: ActorRecallSession? = null,
    ): UnifiedMemoryContext = if (budget == null) {
        UnifiedMemoryOrchestrator.assemble(characterId, request, paidRanking = paidRanking, recallSession = recallSession)
    } else {
        UnifiedMemoryOrchestrator.assemble(
            characterId, request,
            recallLimit = budget.recallLimit,
            evidenceLimit = if (budget.evidenceCharacters > 0) 22 else 8,
            evidenceCharacterBudget = budget.evidenceCharacters,
            recentCharacterBudget = budget.recentCharacters,
            // Recall a larger source-candidate pool first. The working set
            // applies each category's initial target and then can borrow free
            // space; pre-cutting the candidate pool to 12k would defeat that.
            memoryCharacterBudget = budget.workingSetCharacters,
            paidRanking = paidRanking,
            recallSession = recallSession,
        ).let { recalled ->
            // Project only after recall: never rewrite the shared ranking, persisted receipt or chat.
            kotlinx.coroutines.currentCoroutineContext()[com.jiacimu.lulu.GroupScreenMember]
                ?.workingHistory(characterId, recalled) ?: recalled
        }
    }

    /** Action-specific handoff uses local evidence only; no second embedding/rerank/model request. */
    suspend fun actionMemory(characterId: String, request: UnifiedMemoryRequest): UnifiedMemoryContext =
        UnifiedMemoryOrchestrator.assemble(characterId, request, recallLimit = 8, evidenceLimit = 8,
            evidenceCharacterBudget = 1_400, recentCharacterBudget = 0,
            memoryCharacterBudget = 1_600, localOnly = true)

    fun personaConstraintSnapshot(characterId: String): String {
        val persona = MigratedDomainStores.characters.get(characterId).persona
        val profile = CharacterLifeStore.state(characterId).optJSONObject("profile") ?: return persona
        val constraints = CharacterProfileSchema.fields.filterNot { it.key == "typing" || it.key == "dialogueExamples" }.mapNotNull { field ->
            profile.optString(field.key).trim().takeIf(String::isNotBlank)
                ?.let { "${field.group}/${field.label}=$it" }
        }.joinToString("\n")
        return if (constraints.isBlank()) persona else "$persona\n稳定人格设定：\n$constraints"
    }

    fun personalityRuntimeContext(
        characterId: String,
        compact: Boolean = false,
        interactionKey: String? = null,
        query: String = "",
        includeActiveCommitments: Boolean = true,
        freshAnswer: Boolean = false,
        includeOwnerKnowledge: Boolean = true,
        includeHistoricalGrowth: Boolean = true,
        attention: Set<String>? = null,
    ): String {
        val learned = if (includeHistoricalGrowth || includeOwnerKnowledge) CharacterDevelopmentStore.active(characterId) else emptyList()
        val narrative = if (includeHistoricalGrowth) CharacterDevelopmentRecall.select(
            learned.filter { it.kind == DevelopmentKind.NarrativeMeaning }, query, if (compact) 3 else 8) else emptyList()
        // Full actor calls route these records through the bounded memory working set.
        // Keep the legacy direct context available for narrow adapters that do not
        // assemble that working set; the original source-backed store is unchanged.
        val ownerKnowledge = if (includeOwnerKnowledge) CharacterDevelopmentRecall.select(
            learned.filter { it.kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit,
                DevelopmentKind.UserFact, DevelopmentKind.UserImpression) }, query, if (compact) 7 else 16)
            else emptyList()
        val adaptive = if (includeHistoricalGrowth) CharacterDevelopmentRecall.select(
            learned.filterNot {
                it.kind == DevelopmentKind.NarrativeMeaning ||
                    it.kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit,
                        DevelopmentKind.UserFact, DevelopmentKind.UserImpression)
            }, query, if (compact) 5 else 16) else emptyList()
        return buildString {
            // The stable principles are shared in CharacterDecisionProtocol;
            // one brief anatomy is enough even for a full context request.
            appendLine(CharacterPersonalityArchitecture.promptSection(compact = true))
            // The superseded speech has already affected some transient
            // states. A replacement FIRST answer must not see those effects.
            if (!freshAnswer) {
                if (includeHistoricalGrowth) CharacterExperienceLearning.recentContext(characterId)
                    .takeIf(String::isNotBlank)?.let(::appendLine)
                appendLine(CompanionContactClock.context(characterId))
            }
            EmbodiedBodyRuntime.context(characterId).takeIf(String::isNotBlank)?.let(::appendLine)
            if (!freshAnswer) {
                appendLine(if (compact) CharacterLifeStore.compactContext(characterId) else
                    CharacterLifeStore.context(characterId, includeProfile = false))
                // Compact actor turns read the SAME inner life through one versioned
                // projection: concurrent threads stated first (motive / real duty /
                // latest authored voice / still-unsaid thought), full detail kept
                // below, and any changed emotion, motive, concern or duty forces an
                // immediate recompute instead of serving older feelings.
                appendLine(if (compact) CharacterMindSnapshot.promptSection(
                    characterId, query = query, attention = attention,
                ) else
                    CharacterInnerLifeStore.context(characterId, query = query,
                        includeHistoricalDetail = includeHistoricalGrowth, attention = attention))
            }
            interactionKey?.takeIf(String::isNotBlank)?.takeUnless { freshAnswer }?.let { key ->
                CharacterInnerLifeStore.interactionContext(characterId, key)
                    .takeIf(String::isNotBlank)?.let(::appendLine)
            }
            // Verbatim relationship feedback is an immediate lived fact, not a
            // proposed stable personality mutation and not an assumed apology.
            if (!freshAnswer) CharacterGrowthTrajectory.context(characterId)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            if (!freshAnswer) CharacterDevelopmentStore.personaEvolutionContext(characterId)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            if (!freshAnswer) CharacterBehaviorPolicyStore.context(characterId)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            appendLine(CharacterAccountabilityContext.prompt(characterId, includeActiveDetails = includeActiveCommitments))
            // Responsibility is weighed by the same role model, using live persona,
            // original agreements and actual receipts; never a lexical speech veto.
            appendLine(CharacterAccountabilityContext.reflectionGuidance(characterId))
            CharacterCuriosityRuntime.briefContext(characterId)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            // Same recent personal scene is visible in chat, telephone and
            // autonomous thought. Its prose stays SUBJECTIVE and short;
            // only the verified world action is an objective timeline fact.
            if (includeHistoricalGrowth) WorldLifeEpisodeStore.recentContext(characterId)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            // One evidence-backed relational will follows the same identity and
            // private life across chat, phone and digital-world meetings.
            if (!freshAnswer) appendLine(CharacterRelationalInitiative.context(characterId))
            if (narrative.isNotEmpty()) {
                appendLine("【叙事身份｜多次真实经历形成的主观意义，不是新增事实】")
                narrative.forEach { record ->
                    val maturity = if (record.maturity == DevelopmentMaturity.Established) "较稳定" else "形成中"
                    if (compact) appendLine("- [$maturity] ${record.slot}：${record.content.take(260)}")
                    else appendLine("- [$maturity] ${record.slot} v${record.version}：${record.content}；真实来源${record.evidence.size}条（原始ID保存在成长记录中，可按需查验）")
                }
            }
            // At likely familiar times, make actual repeated activities available
            // to the same decision in chat, voice and passive perception.
            // This is a cue, not a schedule, command or another memory store.
            UserRoutinePatterns.nearTimeContext(characterId).takeIf(String::isNotBlank)?.let(::appendLine)
            if (ownerKnowledge.isNotEmpty()) {
                appendLine("【你逐渐形成的主人档案｜仅限自己真实知道的事情，不是你的人格】")
                appendLine("区分主人亲口说过的个人事实/偏好、她自述的习惯、跨日规律和你尚未证实的主观印象；旧话可能已变化，新明确纠正优先。")
                ownerKnowledge.forEach { record ->
                    val maturity = if (record.maturity == DevelopmentMaturity.Established)
                        "多次较稳定" else "暂时观察"
                    if (compact) appendLine("- [${record.kind.label}；$maturity] ${record.content.take(220)}")
                    else appendLine("- [${record.kind.label}；$maturity] ${record.slot}：${record.content}；依据=${record.evidence.keys.joinToString()}")
                }
                appendLine("自然地在合适话题联想，不要机械复述档案、追问凑全资料。尚不了解的事情可以好奇，但印象不是事实，不可假称看过主人的样貌。记住事实不等于擅自执行需要授权的操作。")
            }
            if (adaptive.isNotEmpty()) {
                appendLine("基于真实经历形成的可变适应（不覆盖稳定人设）：")
                adaptive.forEach { record ->
                    val maturity = if (record.maturity == DevelopmentMaturity.Established) "较稳定" else "形成中"
                    if (compact) appendLine("- [$maturity] ${record.kind}/${record.slot}：${record.content.take(230)}")
                    else appendLine("- [$maturity] ${record.kind} ${record.slot} v${record.version}：${record.content}；可信度=${record.confidence}；真实来源${record.evidence.size}条")
                }
            }
        }.trim()
    }

    /** Learning remains tied to reading sources and never overwrites persona. */
    fun learningContext(characterId: String, query: String, compact: Boolean = true): String =
        listOf(CharacterLearningLedger.context(characterId, query, compact),
            CharacterLearningAgenda.prompt(characterId, query = query)).filter(String::isNotBlank).joinToString("\n")

    /**
     * A lean text renderer must receive what THIS character has actually
     * learned about its listener. Otherwise the planner knows their
     * preferences but the model authoring the bubbles cannot use them.
     * Read only existing evidence-backed UserPreference/UserHabit records;
     * no presentation rules, bubble quotas, or new personality state.
     */
    fun leanExpressionContext(
        characterId: String, query: String = "", freshAnswer: Boolean = false,
    ): String = buildString {
        if (!freshAnswer) CharacterRelationalInitiative.expressionHandoff(characterId)
            .takeIf(String::isNotBlank)?.let(::appendLine)
        // This lightweight second pass still authors real words: carry the same
        // evidence-led self-review, not an ad-hoc list of forbidden phrases.
        appendLine(CharacterAccountabilityContext.reflectionGuidance(characterId))
        val known = CharacterDevelopmentRecall.select(
            CharacterDevelopmentStore.active(characterId).filter {
                it.kind == DevelopmentKind.UserPreference || it.kind == DevelopmentKind.UserHabit
            }, query, limit = 5,
        )
        if (known.isNotEmpty()) {
            appendLine("【这位角色从本人原话了解到的对方偏好与习惯｜供本人自主斟酌，并非系统分泡命令】")
            known.forEach { record ->
                // Selection limits the number of records; preserve each selected
                // preference whole so its final negation or condition is not lost.
                appendLine("- ${record.content}")
            }
        }
    }.trim()

    /** Backward-compatible entry for callers that do not have a live conversation key. */
    fun developmentContext(
        characterId: String, compact: Boolean = false, query: String = "",
        includeActiveCommitments: Boolean = true, freshAnswer: Boolean = false,
        includeOwnerKnowledge: Boolean = true,
        includeHistoricalGrowth: Boolean = true,
        attention: Set<String>? = null,
    ): String = personalityRuntimeContext(characterId, compact = compact, query = query,
        includeActiveCommitments = includeActiveCommitments, freshAnswer = freshAnswer,
        includeOwnerKnowledge = includeOwnerKnowledge, includeHistoricalGrowth = includeHistoricalGrowth, attention = attention)

}
