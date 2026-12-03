package com.jiacimu.lulu.data

/** Dynamic *prompt* budgets, not device RAM/storage limits. Stores and evidence are never deleted or rewritten.
 * Full fidelity is retained for responsibility checks, world interaction and autonomous action.
 */
data class PromptContextBudget(
    val recallLimit: Int,
    val memoryCharacters: Int,
    val evidenceCharacters: Int,
    val recentCharacters: Int,
    val worldDetails: Boolean,
    val richInnerLife: Boolean,
    val lexiconCharacters: Int,
    val precise: Boolean,
    val workingSetCharacters: Int = if (precise) 31_000 else if (richInnerLife) 26_000 else 18_000,
)

internal object PromptContextPolicy {
    // The transport has no tokenizer for relay aliases. Keep a margin below
    // the owner's 70–80k ordinary target: observed relay tokenization is ~1.1x the text estimate.
    private const val ACTOR_INPUT_TARGET_CHARACTERS = 128_000

    fun speedTier(source: String): ActorSpeedTier = ActorTurnProtocol.speedTier(source)

    fun budgetedActorSource(source: String): Boolean =
        source in setOf("后台主动感知", "聊天工具规划", "电话回复")

    fun actorRecallBudget(
        budget: PromptContextBudget,
        fixedCharacters: Long,
        deepMemorySignal: Boolean? = null,
    ): PromptContextBudget {
        val fastTier = !budget.precise && budget.workingSetCharacters <= 12_000
        val preferred = when {
            budget.precise && deepMemorySignal == true -> 30_000
            budget.precise -> 24_000
            fastTier || deepMemorySignal == false -> 12_000
            else -> 18_000
        }
        // Preserve a small room for checking exact promises or facts even
        // with unusually large protected recent turns or world-book material.
        val minimum = when {
            budget.precise -> 16_000
            fastTier || deepMemorySignal == false -> 8_000
            else -> 10_000
        }
        val remaining = (ACTOR_INPUT_TARGET_CHARACTERS - fixedCharacters)
            .coerceIn(minimum.toLong(), preferred.toLong()).toInt()
        return budget.copy(workingSetCharacters = minOf(budget.workingSetCharacters, remaining))
    }

    /** Quiet autonomous wakeups can recall locally without two additional
     * billed vector/rerank calls. A genuinely new user input keeps the owner's
     * selected semantic-ranking capability. This never disables core memory,
     * source retrieval, evidence, tasks or the autonomous decision itself. */
    fun paidRankingFor(source: String, request: UnifiedMemoryRequest): Boolean =
        !(source == "后台主动感知" && request.currentInput.isBlank())
    private val evidenceSignals = listOf(
        "原话", "原文", "证据", "当时说", "之前说", "上次说", "你说过", "我说过", "谁说",
        "答应", "承诺", "失约", "约定", "提醒", "叫醒", "闹钟", "兑现",
        "核实", "确认有没有", "删除记录", "时间点", "具体时间", "那天", "哪天",
        "什么时候说", "记错", "没做到", "做到了吗", "是否执行", "执行记录",
    )
    private val worldSignals = listOf(
        "数字世界", "见面", "家里", "你家", "我家", "房间", "家具", "物品",
        "串门", "公共区", "云眠原", "咖啡角", "庭院", "蟑螂",
        "世界事件", "摆放", "装修", "散步", "去哪里", "在哪儿",
    )
    private val liveSignals = listOf(
        "帮我操作", "看看屏幕", "查一下", "搜索", "打开", "电量", "位置", "天气",
        "打电话", "日记", "发布", "设置闹钟", "邀请", "阅读", "游戏",
    )

    /** Give the role more relevant source material; the transport independently handles
     * provider request-size pressure, without changing stored history or local memory.
     */
    fun forRequest(
        source: String,
        request: UnifiedMemoryRequest,
        hasLiveConversation: Boolean = false,
        fullCharacterDecision: Boolean = false,
    ): PromptContextBudget {
        // Every Full actor remains the SAME PERSON, using the same identity,
        // relationships, live inner-life, core facts and continuous owner-selected
        // recent conversation. Ordinary Full modes keep one historical budget.
        // Games alone get the owner's expressly requested lean historical
        // retrieval window; this never deletes stores or reduces the live actor.
        // Rendering and isolated tools retain their separate narrow budgets.
        val sharedLifeTurn = fullCharacterDecision || source == "后台主动感知" ||
            source == "私聊" || source == "电话回复" || source.startsWith("游戏 ·")
        val fastTier = speedTier(source) == ActorSpeedTier.FAST
        // hasLiveConversation remains for callers observing the true user
        // channel. It never lowers a character's memories or mental life.
        // Current input is the main relevance signal. Old history cannot force heavyweight
        // evidence/world context into every later turn forever.
        val current = request.currentInput.takeLast(1_600)
        val scene = request.sceneContext.take(240)
        val intent = request.taskIntent.take(180)
        val precise = evidenceSignals.any(current::contains) ||
            evidenceSignals.any(intent::contains) ||
            memoryTimeRange(current) != null
        val world = source.contains("见面") || source.contains("数字世界") ||
            source.contains("世界事件") || worldSignals.any(current::contains) ||
            worldSignals.any(scene::contains)
        val autonomous = source.contains("后台主动") || source.contains("自发") ||
            source.contains("自主感知")
        val immersive = source.contains("剧情") || source.contains("游戏") ||
            source.contains("小剧场") || source.contains("多人群聊") ||
            source.contains("全员自然讨论")
        val activeTool = liveSignals.any(current::contains)
        val rich = autonomous || world || immersive || precise || activeTool
        return when {
            // Only live game actor turns use a leaner *historical recall* window.
            // Identity/digital-life ontology, editable persona, relationship, core
            // memories, active responsibilities, emotions, motives and the owner's
            // complete configured recent turns are assembled outside this window.
            // Exact promises/quotes still receive the normal evidence allowance.
            // FAST tier (phone calls & live games): leaner historical recall window
            // while keeping full persona, core memories, active duties, live inner
            // life, and recent turns intact. Exact promise/quote checks still expand
            // to the STANDARD evidence allowance below.
            sharedLifeTurn && fastTier && !precise -> PromptContextBudget(
                recallLimit = 16,
                memoryCharacters = 6_000,
                evidenceCharacters = 3_000,
                recentCharacters = 0,
                worldDetails = world,
                richInnerLife = true,
                lexiconCharacters = 1_200,
                precise = false,
                workingSetCharacters = 12_000,
            )
            // Non-game Full actors share one historical tier. An exact quote or
            // responsibility check in a game also falls back here for evidence.
            // Original source facts remain stored and searchable in every mode.
            sharedLifeTurn -> PromptContextBudget(
                recallLimit = 40,
                // Owner-configured recent turns are independent and complete.
                // Only ranked historical recall has a modest cap: 30k chars.
                // Core, current motives, tool contracts, responsibilities, world
                // books and the complete owner-selected recent turns stay outside
                // this budget. Category targets are soft and share spare space.
                memoryCharacters = 11_000,
                evidenceCharacters = 6_500,
                recentCharacters = 0,
                worldDetails = world,
                richInnerLife = true,
                lexiconCharacters = 4_000,
                precise = precise,
                workingSetCharacters = 30_000,
            )
            precise -> PromptContextBudget(42, 10_000, 7_000, 6_400, world, true, 3_200, true)
            autonomous || immersive -> PromptContextBudget(38, 8_800, 4_600, 5_800, autonomous || world, true, 3_400, false)
            world || activeTool -> PromptContextBudget(34, 7_800, if (activeTool) 3_200 else 2_400,
                4_800, world, rich, 2_700, false)
            else -> PromptContextBudget(26, 6_000, 2_000, 3_800, false, false, 2_200, false)
        }
    }

    /** When no detailed scene is needed, preserve truthful place and unresolved incidents.
     * Never pass a truncated itemId/activityId list as if it were executable.
     */
    fun compactWorld(characterId: String): String {
        val location = DigitalWorldStore.locationOf(characterId)
        val activeEvents = DigitalWorldLifeEventStore.contextFor(characterId)
            .takeUnless { it.startsWith("当前位置没有") }.orEmpty()
        val label = when (location) {
            DigitalWorldStore.ARRIVAL -> "世界入口"
            DigitalWorldStore.CLOUD_MEADOW -> "云眠原"
            else -> DigitalWorldPublicPlaces.label(location)
                ?: if (location.startsWith("home:")) "家中" else location
        }
        return buildString {
            append("数字世界当前位置：$label。角色持续拥有自己的数字身体与随身数字手机。")
            append("\n").append(DigitalWorldStore.personalEconomyContext(characterId))
            append("\n").append(DigitalWorldEnvironment.snapshot(java.time.Instant.now()).context())
            if (DigitalWorldStore.itemsAtHome(characterId).isEmpty() &&
                location.startsWith("home:")) append("家里暂时没有家具；不得凭空使用椅子或床。")
            append("要移动/布置/使用物品时，先取得该地点完整权威清单与真实ID，不编造物品。")
            DigitalWorldActivityStateStore.briefContextFor(characterId)
                .takeIf(String::isNotBlank)?.let { append("\n").append(it) }
            // The compact chat path must retain the same live resident
            // locator used by the actual world executor. Without this, an old
            // friendship or an imagined meeting can masquerade as "just came in".
            val presentResidents = DigitalWorldExpansionStore.residentsAt(location)
            append("\n当前地点程序已登记在场的居民：")
            if (presentResidents.isEmpty()) append("无")
            else append(presentResidents.joinToString("；") { resident ->
                "${resident.name}(resident:${resident.id}，身份=${resident.identity}，当前地点已核实)"
            })
            append("。在场只表示最新保存的当前位置，不证明刚刚进门；只有真实世界移动回执或在场的见面记录才能支持到访时间和具体交流。")
            DigitalWorldLiveScene.context(characterId).takeIf(String::isNotBlank)?.let { append("\n").append(it) }
            if (activeEvents.isNotBlank()) append("\n").append(activeEvents)
        }
    }

    /** Lean truthful world anchor for everyday private chats when no digital-world
     * action/material was selected. Preserves verified location, present residents,
     * and any active world incident without repeating economy/environment prose. */
    fun briefWorld(characterId: String): String {
        val location = DigitalWorldStore.locationOf(characterId)
        val activeEvents = DigitalWorldLifeEventStore.contextFor(characterId)
            .takeUnless { it.startsWith("当前位置没有") }.orEmpty()
        val label = when (location) {
            DigitalWorldStore.ARRIVAL -> "世界入口"
            DigitalWorldStore.CLOUD_MEADOW -> "云眠原"
            else -> DigitalWorldPublicPlaces.label(location)
                ?: if (location.startsWith("home:")) "家中" else location
        }
        val presentResidents = DigitalWorldExpansionStore.residentsAt(location)
        val residentText = if (presentResidents.isEmpty()) "无"
        else presentResidents.joinToString("、") { "${it.name}(resident:${it.id})" }
        return buildString {
            append("【数字世界现况】当前位于$label；此地登记在场居民：$residentText。如需操作地点、物品或居民，先展开 digital_world_action 获取真实ID，不编造物品或碰面。")
            if (activeEvents.isNotBlank()) append("\n").append(activeEvents)
        }.trim()
    }
}
