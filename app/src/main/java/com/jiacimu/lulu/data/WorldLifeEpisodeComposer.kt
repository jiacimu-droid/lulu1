package com.jiacimu.lulu.data

import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import kotlinx.coroutines.CancellationException

/**
 * An authored private scene, anchored in a real executed action.
 * "Unresolved" is the character's subjective tension, never an extra NPC/item/world event.
 */
internal data class WorldLifeSceneDraft(
    val title: String,
    val scene: String,
    val unresolvedThread: String = "",
)

internal data class WorldLifeComposeOutcome(
    val draft: WorldLifeSceneDraft? = null,
    val failureReason: String = "",
    val retryable: Boolean = true,
    val skippedReason: String = "",
    val plot: WorldLifeStoryCommit.Plot? = null,
    val canonicalRaw: String = "",
)

internal object WorldLifeEpisodeComposer {
    // Release builds obfuscate exception class names ("r", "a", etc.).
    // Prefer stable HTTP / transport reasons. Detailed provider responses are
    // already logged by the shared model gateway, not leaked into chat.
    internal fun failureSummary(error: Throwable): String {
        val description = error.message.orEmpty()
        val http = Regex("""(?<!\d)(400|401|403|404|408|413|429|500|502|503|504)(?!\d)""")
            .find(description)?.value
        return when (http) {
            "400", "413" -> "模型接口拒绝请求（HTTP $http）"
            "401", "403" -> "模型接口鉴权或权限失败（HTTP $http）"
            "404" -> "模型接口或模型名称不存在（HTTP 404）"
            "429" -> "模型接口限流（HTTP 429）"
            "408", "500", "502", "503", "504" -> "模型服务暂时不可用（HTTP $http）"
            else -> when {
                description.contains("timeout", true) || description.contains("超时") ->
                    "模型响应超时"
                description.contains("连接", true) || description.contains("connection", true) ->
                    "模型网络连接失败"
                description.contains("模型", true) && description.contains("配置") ->
                    "模型配置不可用"
                else -> "模型请求异常（请查看模型请求日志）"
            }
        }
    }

    internal fun permanentFailure(error: Throwable): Boolean =
        Regex("""(?<!\d)(400|401|403|404|413)(?!\d)""").containsMatchIn(error.message.orEmpty())

    /** An independent literary heading is a FIRST line, not a planner's task title.
     * Old records are never modified; this only affects newly generated works.
     * Ignore arbitrary JSON-like inner fragments and never treat a mid-story
     * quotation as an article heading. */
    internal fun literaryHeading(raw: String): Pair<String, String>? {
        val clean = raw.trim()
        val first = clean.lineSequence().firstOrNull()?.trim().orEmpty()
        val matched = Regex("""^(?:《([^《》\n]{2,20})》|标题[：:]\s*([^\n]{2,20}))$""")
            .matchEntire(first) ?: return null
        val title = (matched.groupValues[1].ifBlank { matched.groupValues[2] })
            .trim().trim('。', '！', '？', '.', '!', '?', ' ')
        if (title.length !in 2..20 || Regex("^(?:独处|一段独处|独处小剧场|一个人的片刻|生活片段|无题)$")
                .matches(title)) return null
        val remaining = clean.substringAfter('\n', "").trim()
        return if (readableScene(remaining)) title to remaining else null
    }

    /** Publication is not a writing contest. In particular, word count, number
     * of periods, tone and optional metadata must never discard real prose.
     * Only reject blank/error/obviously unfinished non-scenes.
     */
    internal fun readableScene(scene: String): Boolean {
        val text = scene.trim()
        if (text.length < 28) return false
        if (text.startsWith("{") || text.startsWith("[" + "\"" + "scene")) return false
        if (listOf("这里确实发生的，只有已经记录下来的活动",
                "至于心里究竟在想什么，没有人替他宣布答案",
                "为了证明生活还在继续",
                "等到下次真的遇见新东西").any(text::contains)) return false
        if (Regex("""^(?:error|http\\s*[45]\\d\\d|请求失败|生成失败|模型调用失败)""",
                RegexOption.IGNORE_CASE).containsMatchIn(text)) return false
        return true
    }

    /**
     * A fully closed scene field is usable even if the model ran out of tokens
     * while writing optional metadata. Never accept an unfinished scene.
     * Some providers return prose instead of the requested JSON envelope.
     */
    internal fun parseModelScene(raw: String, suppliedTitle: String): WorldLifeSceneDraft? {
        val structured = ModelStructuredOutput.objectOrNull(raw)
        val completeSceneField = Regex(""""scene"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            .find(raw)?.groupValues?.getOrNull(1)
        val recoveredScene = completeSceneField?.let { encoded ->
            runCatching { org.json.JSONObject("""{"scene":"${encoded}"}""").optString("scene") }
                .getOrNull()
        }.orEmpty()
        val plain = raw.trim().removePrefix("```text").removePrefix("```markdown")
            .removePrefix("```").removeSuffix("```").trim()
        val plainScene = if (plain.startsWith("{") || plain.contains("\"scene\"")) "" else plain
        val prose = structured?.optString("scene").orEmpty().ifBlank { recoveredScene }
            .ifBlank { structured?.optString("text").orEmpty() }.ifBlank { plainScene }.trim()
        val heading = literaryHeading(prose)
        val scene = heading?.second ?: prose
        if (!readableScene(scene)) return null
        return WorldLifeSceneDraft(
            title = heading?.first
                ?: structured?.optString("title").orEmpty().trim().take(24)
                    .takeUnless { genericHeading(it) }
                ?: deriveSceneTitle(scene),
            scene = scene,
            unresolvedThread = structured?.optString("unresolvedThread").orEmpty().trim().take(220),
        )
    }

    internal fun parseComposition(raw: String, suppliedTitle: String): WorldLifeComposeOutcome? {
        val json = ModelStructuredOutput.objectOrNull(raw)
        if (json?.optString("publication") == "skip") {
            val reason = WorldLifeNarrativeGuide.skipReason(raw) ?: return null
            return WorldLifeComposeOutcome(skippedReason = reason, retryable = false)
        }
        return parseModelScene(raw, suppliedTitle)?.let { WorldLifeComposeOutcome(draft = it) }
    }

    internal fun parseCanonicalComposition(raw: String, suppliedTitle: String, characterId: String, name: String): WorldLifeComposeOutcome? {
        val result = parseComposition(raw, suppliedTitle) ?: return null
        if (result.skippedReason.isNotBlank()) return result
        val root = ModelStructuredOutput.objectOrNull(raw) ?: return null
        val plot = WorldLifeStoryCommit.parse(root, listOf(characterId), mapOf(characterId to name)) ?: return null
        return result.copy(plot = plot, canonicalRaw = raw)
    }

    private fun genericHeading(title: String): Boolean =
        title.isBlank() || Regex("^(?:一段独处时光|一个人的片刻|独处小剧场|独处片段|生活片段|无题|独处故事|独处)$")
            .matches(title.trim()) || title.contains("独处小剧场")

    /** Gentle deterministic fallback when providers omit the requested title.
     * Never invent locations, other people or their reactions. */
    private fun deriveSceneTitle(scene: String): String {
        val opening = scene.trim().lineSequence().firstOrNull().orEmpty()
            .replace(Regex("^[\\s　“”]+"), "")
            .substringBefore('。').substringBefore('！').substringBefore('？')
            .trim('，', ',', ' ', '　', '“', '”')
        return if (opening.length in 3..15) opening else if (opening.length > 15)
            opening.take(11).trimEnd('，', '、', '与', '和', '的', '在')
        else "光落下的时候"
    }

    /**
     * The autonomous planner provides only a motive / plot seed.
     * A separate literary pass AFTER the executor's receipt owns prose.
     * On model failure do not invent a fake "life goes on" story as a receipt.
     */
    internal fun captureExperiencedContext(characterId: String): String = buildString {
        appendLine(CharacterInnerLifeStore.compactContext(characterId).take(1500))
        appendLine(CharacterLifeStore.compactContext(characterId).take(950))
    }

    suspend fun compose(
        characterId: String,
        location: String,
        confirmedAction: String,
        suppliedTitle: String,
        suppliedScene: String,
        witnessedItems: String? = null,
        verifiedEvents: List<SharedTimelineEvent> = emptyList(),
        category: String = "outing",
        experiencedContext: String = "",
    ): WorldLifeComposeOutcome {
        val character = MigratedDomainStores.characters.get(characterId)
        val locationName = when (location) {
            DigitalWorldStore.ARRIVAL -> "世界入口"
            DigitalWorldStore.CLOUD_MEADOW -> "云眠原"
            else -> DigitalWorldPublicPlaces.label(location)
                ?: if (location.startsWith("home:")) "角色家中" else "已登记的数字世界地点"
        }
        val items = witnessedItems ?: DigitalWorldStore.itemsAtLocation(characterId).take(9)
            .joinToString("；") { "${it.name}（${it.position.take(65)}）" }
        val prior = WorldLifeEpisodeStore.episodes(characterId).lastOrNull()
        // These are already selected, same-role proofs. Keep the actual reply
        // and resolution instead of chopping the end off a witnessed exchange.
        val sourceFacts = WorldLifeNarrativeGuide.sourceFacts(verifiedEvents)
        // Every actual meeting participant can have a separate subjective bond.
        // Do not treat only native residents as socially meaningful characters.
        val encounteredPeople = verifiedEvents.asSequence()
            .filter { it.sessionId.isNotBlank() }
            .mapNotNull { source ->
                DigitalWorldStore.state.value.meetings
                    .firstOrNull { it.id == source.sessionId }
                    ?.takeIf { characterId in it.participantIds }
            }
            .flatMap { it.participantIds.asSequence() }
            .filter { it != characterId }
            .distinct().toList()
        val participantProfiles = WorldSceneParticipantProfile.context(
            listOf(characterId) + encounteredPeople, forNarrator = true)
        val actualSocialContext = if (encounteredPeople.isEmpty()) "" else
            CharacterSocialRelationship.perspectivesFor(characterId, encounteredPeople)
        val sceneScope = if (category == "encounter")
            "以真实交往为灵感创作人物相处的小说，不要求逐句复现。"
        else if (category == "incident")
            "以实际处理的生活事件为灵感，创作有趣的个人生活小说。"
        else "以自主日常活动为灵感创作生活短篇。"
        var firstFailure = ""
        var firstPermanent = false
        val model = try {
            run {
                val response = LuluAiServices.gateway.generate(
                    characterId = characterId,
                    facts = buildString {
                        appendLine(participantProfiles)
                        appendLine(WorldSceneParticipantProfile.instruction)
                        appendLine("【当前本人状态，承接已发生剧情】" + CharacterInnerLifeStore.compactContext(characterId))
                        appendLine("【本篇已执行的世界行动与交往结果】$confirmedAction")
                        if (sourceFacts.isNotBlank()) appendLine("【已保存的原始事件与实际发言｜创作灵感，非必须逐句复述】\n$sourceFacts")
                        if (actualSocialContext.isNotBlank())
                            appendLine("【角色已知的实际关系印象（仅本人主观）】\n${actualSocialContext.take(1000)}")
                        appendLine("【当前真实地点】$locationName（$location）")
                        appendLine("【现场实际登记的物品】${items.ifBlank { "无可核实的已登记物品" }}")
                        appendLine("【主角】${character.displayName}；尊重此人已设定的性别、身份、个性、关系经历与语言习惯，不套用男性称谓。")
                        appendLine("【排程时保存的真实个人心境与意愿｜与文学想象区分】")
                        appendLine(experiencedContext.ifBlank { "旧任务未保存当时心理；小说可以想象，但不代表当时真实心理。" })
                        if (suppliedTitle.isNotBlank() || suppliedScene.isNotBlank()) {
                            appendLine("【角色决策阶段的私人创作线索，未经执行；不是新事实】")
                            appendLine("题材倾向：${suppliedTitle.take(70)}；戏剧种子：${suppliedScene.take(240)}")
                        }
                        prior?.let {
                            // Never recycle a novel's unverified character portrayal:
                            // it is creative prose, not reliable knowledge of the user.
                            appendLine("【上次真实独处行动（用于场景时间连续性）】${it.actualAction.take(180)}")
                        }
                    },
                    instruction = """
                        以这段真实经历为灵感，创作独立的第三人称生活小说。
                        $sceneScope
                        ${WorldLifeNarrativeGuide.instruction}
                        ${WorldLifeStoryCommit.protocol}
                        选择成篇时输出完整 JSON：{"title":"篇名","scene":"小说正文","plot":{"events":[],"outcome":"","roles":[]}}。本入口只允许主角本人新增言行和心理；多人会面由多人剧情入口负责。
                    """.trimIndent(),
                    source = "数字世界·生活小剧场",
                    title = "${character.displayName}的生活小剧场",
                    // The guide now allows a developed 700–1200-character scene;
                    // leave output room for dialogue and the ending in this one call.
                    maxTokens = 3_600,
                    contextMode = com.jiacimu.lulu.ai.CompanionContextMode.CharacterAndScenario,
                    connectionOverride = ScopedModelSelections.worldLifeConnection(characterId),
                )
                response.exceptionOrNull()?.let { error ->
                    firstFailure = failureSummary(error)
                    firstPermanent = permanentFailure(error)
                }
                response.getOrNull()?.text
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            firstFailure = failureSummary(error)
            firstPermanent = permanentFailure(error)
            null
        }
        parseCanonicalComposition(model.orEmpty(), suppliedTitle, characterId, character.displayName)?.let { return it }
        if (firstPermanent) return WorldLifeComposeOutcome(
            failureReason = firstFailure, retryable = false)

        // Retry ONLY a failed generation, never an already committed world action.
        // This writer already runs outside live perception. Keep the same story
        // contract and shared transport timeout instead of degrading to a shorter vignette.
        var retryFailure = ""
        var retryPermanent = false
        val retry = try {
            run {
                val response = LuluAiServices.gateway.generate(
                    characterId = characterId,
                    facts = buildString {
                        appendLine(participantProfiles)
                        appendLine(WorldSceneParticipantProfile.instruction)
                        appendLine("【当前本人状态，承接已发生剧情】" + CharacterInnerLifeStore.compactContext(characterId))
                        appendLine("已执行世界动作：$confirmedAction")
                        if (sourceFacts.isNotBlank()) appendLine("真实事件与双向台词：\n$sourceFacts")
                        if (actualSocialContext.isNotBlank()) appendLine("已知关系：${actualSocialContext.take(600)}")
                        appendLine("真实地点：$locationName（$location）")
                        appendLine("已登记现场物件：${items.ifBlank { "无" }}")
                        appendLine("角色：${character.displayName}")
                        appendLine("排程时的内在状态：${experiencedContext.ifBlank { "当时真实心理未知；小说想象不代表真实" }}")
                        appendLine("上次核实的行动：${prior?.actualAction?.take(140).orEmpty()}；不要复演")
                        appendLine("私人情节种子（不是事实）：${suppliedScene.take(160)}")
                    },
                    instruction = """
                        $sceneScope
                        ${WorldLifeNarrativeGuide.instruction}
                        ${WorldLifeStoryCommit.protocol}
                        选择成篇时输出完整 JSON：{"title":"篇名","scene":"小说正文","plot":{"events":[],"outcome":"","roles":[]}}。本入口只允许主角本人新增言行和心理。
                    """.trimIndent(),
                    source = "数字世界·生活小剧场补写",
                    title = "${character.displayName}的生活片段补写",
                    maxTokens = 3_600,
                    contextMode = com.jiacimu.lulu.ai.CompanionContextMode.CharacterAndScenario,
                    connectionOverride = ScopedModelSelections.worldLifeConnection(characterId),
                )
                response.exceptionOrNull()?.let { error ->
                    retryFailure = failureSummary(error)
                    retryPermanent = permanentFailure(error)
                }
                response.getOrNull()?.text
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            retryFailure = failureSummary(error)
            retryPermanent = permanentFailure(error)
            null
        }
        parseCanonicalComposition(retry.orEmpty(), suppliedTitle, characterId, character.displayName)?.let { return it }
        return WorldLifeComposeOutcome(retryable = !retryPermanent, failureReason = when {
            model.isNullOrBlank() && retry.isNullOrBlank() && firstFailure.isBlank() && retryFailure.isBlank() -> "两次请求超时或空响应"
            retryFailure.isNotBlank() -> "补写请求失败：$retryFailure"
            firstFailure.isNotBlank() && retry.isNullOrBlank() -> "模型请求失败：$firstFailure"
            else -> "模型正文不完整或格式不合格"
        })
    }
}
