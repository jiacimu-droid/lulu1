package com.jiacimu.lulu.ai

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.data.Capability
import com.jiacimu.lulu.data.CapabilityRegistry
import com.jiacimu.lulu.data.CommitmentTaskStore
import com.jiacimu.lulu.data.CharacterIdentityStore
import com.jiacimu.lulu.data.CharacterSocialRelationship
import com.jiacimu.lulu.data.CharacterDevelopmentStore
import com.jiacimu.lulu.data.CharacterProfileSchema
import com.jiacimu.lulu.data.CharacterInnerLifeStore
import com.jiacimu.lulu.data.CharacterMotiveState
import com.jiacimu.lulu.data.CharacterOpenConcernRuntime
import com.jiacimu.lulu.data.CharacterUnfinishedActionContext
import com.jiacimu.lulu.data.CharacterLearningLedger
import com.jiacimu.lulu.data.CompanionPresenceStore
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.TimelineStatementOwnership
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.RoleDayScheduleStore
import com.jiacimu.lulu.data.UserRoutinePatterns
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URI
import java.util.UUID

/** One optional Gemini Decisions request per initial actor turn. Results select prompt material. */
internal object ToolDecision {
    private const val SETTINGS = "lulu_optional_reasoning"
    private const val ENABLED = "gemini_tool_decision_enabled"
    private const val CONFIGURATION_ID = "gemini_tool_decision_configuration_id"
    private const val MODEL_ID_PREFIX = "gemini_tool_decision_model_for_"

    internal enum class DecisionModel(val id: String, val label: String) {
        V1("gemini-decision-1", "Gemini Decision 1"),
        V2("gemini-decision-2", "Gemini Decision 2"),
    }

    private data class Selection(val configurationId: String, val model: DecisionModel) {
        val providerCooldownKey get() = "$configurationId:${model.id}"
    }
    private const val GOOGLE_HOST = "generativelanguage.googleapis.com"
    private const val ENDPOINT = "https://$GOOGLE_HOST/v1beta/decisions"
    private const val SOURCE = "工具 Decision"
    private const val MAX_CANDIDATES = 10
    private const val MIN_PROBABILITY = 0.25
    private const val MOTIVE_ATTENTION = 0.60
    private const val RELATED_TOOL_FLOOR = 0.15
    private const val MAX_EXTRA_CANDIDATES = 3
    private const val MAX_OPTIONAL_HEAVY_MANUALS = 2
    /** One registry of documentation-heavy tools shared with the final renderer. */
    internal val HEAVY_MANUAL_TOOLS = com.jiacimu.lulu.data.ToolManualProjection.heavy
    private const val LOCAL_PREP_TIMEOUT_MILLIS = 8_000L
    private const val TIMEOUT_MILLIS = 8_000L
    private const val RESULT_BUDGET_MILLIS = 2_000L
    /** Network-only Decision routing budget; local preparation never eats into this deadline. */
    internal fun routingBudgetMillis(interactive: Boolean): Long =
        if (interactive) 5_000L else TIMEOUT_MILLIS

    internal fun localPrepBudgetMillis(): Long = LOCAL_PREP_TIMEOUT_MILLIS

    /** Optional screening must not repeatedly delay the actor during a provider outage.
     * Monotonic elapsed time avoids wall-clock changes. A changed configuration is independent. */
    internal class TimeoutCooldown(private val cooldownMillis: Long = 60_000L) {
        private val blockedUntil = mutableMapOf<String, Long>()

        @Synchronized fun allows(key: String, now: Long): Boolean {
            blockedUntil.entries.removeAll { it.value <= now }
            return key !in blockedUntil
        }

        @Synchronized fun timedOut(key: String, now: Long) {
            blockedUntil[key] = now + cooldownMillis
        }
    }
    internal enum class ProviderBackoff { NONE, TEMPORARY, STANDARD }

    internal fun providerBackoff(status: Int?, networkTimeout: Boolean, transportFailed: Boolean): ProviderBackoff =
        when {
            networkTimeout || status in setOf(401, 403, 429) -> ProviderBackoff.STANDARD
            transportFailed || (status != null && status in 500..599) -> ProviderBackoff.TEMPORARY
            else -> ProviderBackoff.NONE
        }

    private val timeoutCooldown = TimeoutCooldown()
    private val transientProviderCooldown = TimeoutCooldown(15_000L)
    // Local contention is distinct from provider outage. Skip speculative routing
    // briefly when it cannot even prepare input within the local budget.
    private val localCooldown = TimeoutCooldown(15_000L)
    private val diagnosticsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val routingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    // Never stack speculative disk/ledger projections behind a blocked one. Leave one
    // routing worker available for network/result work; main actor fallback stays independent.
    private val preparationSlot = java.util.concurrent.Semaphore(1)

    /** The caller owns the optional decision's lifetime without joining a blocked local read. */
    internal suspend fun <T : Any> withinRoutingBudget(
        timeoutMillis: Long = TIMEOUT_MILLIS,
        onTimeout: () -> Unit,
        admission: java.util.concurrent.Semaphore? = null,
        route: suspend () -> T?,
    ): T? {
        currentCoroutineContext().ensureActive()
        if (admission != null && !admission.tryAcquire()) return null
        val work = try { routingScope.async { route() } } catch (error: Throwable) {
            admission?.release()
            throw error
        }
        // Cancellation of await is not proof the blocking store read actually ended.
        work.invokeOnCompletion { admission?.release() }
        val result = try {
            // Box the result so a legitimate unavailable route is distinct from a timeout.
            withTimeoutOrNull(timeoutMillis) { Result.success(work.await()) }
        } finally {
            work.cancel()
        }
        if (result == null) onTimeout()
        return result?.getOrNull()
    }

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, value).apply()
    }

    fun availableConfigurations(library: ModelLibraryState): List<ApiConfiguration> =
        library.configurations.filter { config ->
            val uri = runCatching { URI(config.baseUrl.trim()) }.getOrNull()
            uri?.scheme.equals("https", ignoreCase = true) &&
                uri?.host.equals(GOOGLE_HOST, ignoreCase = true) &&
                !config.apiKey.isBlank()
        }

    fun configurationId(context: Context): String? =
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).getString(CONFIGURATION_ID, null)

    fun setConfigurationId(context: Context, configurationId: String) {
        check(availableConfigurations(LuluAiServices.connectionStore.library.value)
            .any { it.id == configurationId }) { "请选择已保存的 Google API 配置" }
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
            .edit().putString(CONFIGURATION_ID, configurationId).apply()
    }

    private fun readModel(settings: Map<String, *>, configId: String): DecisionModel =
        DecisionModel.entries.firstOrNull { it.id == settings[MODEL_ID_PREFIX + configId] } ?: DecisionModel.V1

    fun selectedModel(context: Context, configId: String?): DecisionModel =
        configId?.let { readModel(context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).all, it) }
            ?: DecisionModel.V1

    fun setSelectedModel(context: Context, configId: String, model: DecisionModel) {
        check(configurationId(context) == configId &&
            availableConfigurations(LuluAiServices.connectionStore.library.value).any { it.id == configId }
        ) { "请先选择仍有效的 Google API 配置" }
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).edit()
            .putString(MODEL_ID_PREFIX + configId, model.id).apply()
    }

    /** Read this pair together so a concurrent setting change cannot mix configurations and models. */
    private fun selection(context: Context): Selection? {
        val settings = context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).all
        if (settings[ENABLED] != true) return null
        val configId = settings[CONFIGURATION_ID] as? String ?: return null
        return Selection(configId, readModel(settings, configId))
    }

    internal fun batch(
        currentState: String, capabilities: List<Capability>, model: DecisionModel = DecisionModel.V1,
    ): JSONObject {
        val questions = JSONObject()
        capabilities.forEach { tool ->
            questions.put(tool.name, JSONObject().put("type", "noul").put("instructions",
                "按 input.scope 与本人现场，${CapabilityRegistry.decisionPurpose(tool)}（${tool.name}）的说明本轮是否有用？只筛资料，不决定行动。"))
        }
        return JSONObject().put("model", model.id).put("input", currentState).put("questions", questions)
    }

    // Never log or persist provider bodies or any fragments of failed answers.
    internal enum class ResultProblem(val label: String) {
        EMPTY_BODY("响应正文为空"),
        INVALID_JSON("响应正文不是有效 JSON"),
        MISSING_ANSWERS("未返回分类结果"),
        INCOMPLETE_ANSWERS("分类结果不完整"),
        INVALID_PROBABILITY("分类概率不符合协议"),
    }

    internal class DecisionResultError(val problem: ResultProblem) : IllegalStateException(problem.label)

    internal fun probabilities(result: JSONObject, offered: Set<String>): Map<String, Double> {
        val answers = result.optJSONObject("answers")
            ?: throw DecisionResultError(ResultProblem.MISSING_ANSWERS)
        return offered.asSequence()
            .map { name ->
                val answer = answers.optJSONObject(name)
                    ?: throw DecisionResultError(ResultProblem.INCOMPLETE_ANSWERS)
                val probability = (answer.opt("noul") as? Number)?.toDouble()
                if (answer.optString("type") != "noul" || probability == null || probability !in 0.0..1.0)
                    throw DecisionResultError(ResultProblem.INVALID_PROBABILITY)
                name to probability
            }.toMap()
    }

    internal data class DecisionUsage(val inputTokens: Int?, val outputTokens: Int?, val cachedTokens: Int?) {
        val outputLabel: String
            get() = outputTokens?.let { "输出用量实报 $it" } ?: "输出用量未上报"
    }

    internal fun decisionUsage(result: JSONObject): DecisionUsage {
        val usage = result.optJSONObject("usage")
        fun count(key: String): Int? {
            val value = (usage?.opt(key) as? Number)?.toDouble() ?: return null
            if (value !in 0.0..Int.MAX_VALUE.toDouble() || value != value.toInt().toDouble()) return null
            return value.toInt()
        }
        return DecisionUsage(count("total_input_tokens"), count("total_output_tokens"),
            GeminiUsageRequestPolicy.cachedInput(result))
    }

    internal enum class CognitiveMode(val label: String) {
        SPONTANEOUS("轻快直觉"),
        BALANCED("均衡"),
        DEEP("深度权衡"),
    }

    internal data class Route(val tools: Set<String>, val attention: Set<String>, val materials: Set<String>,
                              val focusedCues: List<CharacterUnfinishedActionContext.Cue> = emptyList(),
                              val motiveScores: Map<String, Double> = emptyMap(),
                              val additionalIndex: String = "",
                              val offeredTools: Set<String> = emptySet(),
                              val cognitionScores: Map<String, Double> = emptyMap(),
                              val cognitiveMode: CognitiveMode = CognitiveMode.BALANCED,
                              // Actual shortlist, not all always-visible capabilities.
                              val experienceFocus: Set<String> = tools) {
        // Explicitly expanded manuals also receive their own experience budget.
        // All always-visible tools remain candidates, not focused tools.
        fun focusedExperienceTools(visible: Set<String>?): Set<String> =
            visible?.let { (experienceFocus + (it - tools)).intersect(it).intersect(offeredTools) }.orEmpty()

        val wantsDeepMemory: Boolean
            get() = "history" in materials ||
                (cognitionScores["deep_memory"] ?: 0.0) >= 0.60

        /** Fast-response framing is strictly reserved for explicit low-latency scenes (e.g. live
         * games or real-time world encounters), never for private chat or deep conversation. */
        val fastSceneCandidate: Boolean
            get() = cognitiveMode == CognitiveMode.SPONTANEOUS && tools.isEmpty()

        /** Plain-text semantic hints from System 1 salience to prime memory retrieval before System 2 deliberates.
         * Numeric probabilities never leak into prompts. */
        fun intuitiveMemoryHints(): String {
            val parts = mutableListOf<String>()
            focusedCues.take(3).mapNotNull { cue -> cue.title.trim().take(60).takeIf(String::isNotBlank) }
                .takeIf { it.isNotEmpty() }?.let { parts += it.joinToString("；") }
            val strongMotives = motiveQuestions.keys
                .filter { (motiveScores[it] ?: 0.0) >= MOTIVE_ATTENTION }
                .take(3).map { motiveQuestions.getValue(it).label }
            if (strongMotives.isNotEmpty()) parts += strongMotives.joinToString("、")
            return parts.joinToString("｜").take(260)
        }

        fun motiveContext(selected: Set<String>? = tools, allowed: Set<String> = offeredTools,
            canExpand: Boolean = true): String = buildString {
            // Scores belong to routing/diagnostics, never to the actor's subjective prompt.
            val directions = motiveQuestions.keys.filter { (motiveScores[it] ?: 0.0) >= MIN_PROBABILITY }
            if (directions.isNotEmpty()) {
                appendLine("【本轮可考虑的心理方向｜只是注意线索，不是本人已产生的欲望】")
                appendLine(directions.joinToString("、") { motiveQuestions.getValue(it).label })
                appendLine("这些方向没有优先排名；从人格、关系、最新原话、真实状态和旧经历自行产生具体念头，也可想到未列方向。关照方向可以自然生出关心的念头；仍惦记才保存挂心，确实接受跨日义务才登记长期责任，确实想推进一个具体结果才建立当次目标。各层可独立存在，不要求逐层升级或选工具。旧责任与已建立目标不因本轮注意分数低而失效。")
            }
            val pending = if (selected == null) "" else additionalIndex.split("；")
                .filter { entry -> entry.substringBefore("=") in allowed && entry.substringBefore("=") !in selected }
                .joinToString("；")
            if ((cognitionScores["temporal_horizon"] ?: 0.0) >= 0.55 ||
                (cognitionScores["model_update"] ?: 0.0) >= 0.55) {
                appendLine("【直觉思维延展线索】眼前这件事似乎不止停在字面一问一答（可能牵动时间延展或刷新对人/对己/对事的认识）；具体有没有新念头、往哪想、要不要留进心底，全凭本人性格自然决定。")
            }
            if (pending.isNotBlank()) {
                appendLine("【其他本轮已获准的可用能力｜不受初筛限制，需要时可直接调用】")
                appendLine(pending)
                appendLine(if (canExpand) "以上能力本轮同样已获授权，初筛只是帮你省篇幅，不是能力上限；若你需要其中任意一项（如无参或已熟知参数的能力），可直接在本轮 action=tool 或 steps 中调用，无需等初筛选中；仅在参数复杂不确定时才需要用 expandCapabilities 查看详细参数。" else "以上能力本轮同样已获授权，初筛不是能力上限；已熟知参数的能力可直接调用，不要把未展开说成能力不存在或授权失效。")
            }
        }.trim()
    }

    private const val MAX_EXPANSION = 3
    internal const val EXPANSION_INSTRUCTION = "【可选的同轮能力说明展开】若你确有具体意图但缺少未展开能力的参数，请仅返回 JSON {\"expandCapabilities\":[\"能力名\"]}，最多三个索引中的名称。这个对象不得同时包含台词、动作、心声或计划；不会执行或保存任何行动，只在本轮提供说明后由你重新决定。若不需要说明，直接按原协议作决定，不必请求。"
    internal const val FINAL_EXPANSION_INSTRUCTION = "本轮说明展开机会已使用。现在只按原决定协议返回完整决定（可以行动、回复或沉默）；不要再返回 expandCapabilities。"

    internal fun expansionRequest(raw: String): JSONObject? =
        com.jiacimu.lulu.data.ModelStructuredOutput.objectOrNull(raw)
            ?.takeIf { it.has("expandCapabilities") }

    internal fun expansionNames(request: JSONObject, initial: Set<String>, offered: Set<String>,
                                currentlyAllowed: Set<String>): Set<String> {
        if (request.keys().asSequence().toSet() != setOf("expandCapabilities")) return emptySet()
        val array = request.optJSONArray("expandCapabilities") ?: return emptySet()
        if (array.length() !in 1..MAX_EXPANSION) return emptySet()
        val names = (0 until array.length()).map { array.opt(it) as? String ?: return emptySet() }
        if (names.any { it.isBlank() || it !in offered || it !in currentlyAllowed || it in initial })
            return emptySet()
        return names.toCollection(linkedSetOf())
    }

    /** At most one additional actor generation, only on an explicit exclusive request.
     * The draft is never dispatched, recorded as a decision, or used as a receipt. */
    internal suspend fun <T> withExpansion(
        route: Route?, allowExpansion: Boolean,
        currentTools: () -> Set<String>, raw: (T) -> String,
        showAllWhenNoExpansion: Boolean = false,
        generate: suspend (Set<String>?, String) -> Result<T>,
    ): Result<T> {
        val session = kotlinx.coroutines.currentCoroutineContext()[com.jiacimu.lulu.data.ActorRecallSession]
            ?: com.jiacimu.lulu.data.ActorRecallSession()
        return kotlinx.coroutines.withContext(session) {
        val live = route?.let { currentTools().intersect(it.offeredTools) }
        val initial = route?.tools?.intersect(live.orEmpty())
        val enabled = allowExpansion && route != null && (live.orEmpty() - initial.orEmpty()).isNotEmpty()
        // A live voice stream must not deliver a provisional expansion draft.
        // Describe all currently permitted tools in that one call instead.
        val firstTools = if (!allowExpansion && showAllWhenNoExpansion && route != null) live else initial
        val first = generate(firstTools, if (enabled) EXPANSION_INSTRUCTION else "")
        val request = first.getOrNull()?.let { expansionRequest(raw(it)) } ?: return@withContext first
        if (!enabled || route == null)
            return@withContext Result.failure(IllegalStateException("当前场景没有能力说明展开机会"))
        val allowed = currentTools().intersect(route.offeredTools)
        val extra = expansionNames(request, initial.orEmpty(), route.offeredTools, allowed)
        val selected = initial.orEmpty().intersect(allowed) + extra
        val note = if (extra.isEmpty()) "未展开：请求格式无效、能力已展开或当前不可用。不得据此执行该能力。"
            else "已经补充以下能力的真实说明：${extra.joinToString("、")}。说明不是执行回执；请结合真实对象与当前权限重新作决定。"
        val second = generate(selected, note + "\n" + FINAL_EXPANSION_INSTRUCTION)
        if (second.getOrNull()?.let { expansionRequest(raw(it)) } != null)
            return@withContext Result.failure(IllegalStateException("同一轮不能重复请求能力说明"))
        second
        }
    }

    internal data class MotiveQuestion(val label: String, val question: String, val related: Set<String>)

    // Semantic affordances, not fixed personality-to-action weights or a second motive store.
    internal val motiveQuestions = linkedMapOf(
        "body" to MotiveQuestion("吃喝与生活舒适", "按模拟身体的食欲、饮水欲、舒适和实际库存、余额，眼下是否值得考虑生活照料？", setOf("digital_world_action")),
        "rest" to MotiveQuestion("休息与独处", "按生活习惯、个人意愿、当天活动与责任判断是否想睡觉、独处或暂时待机；无精力或睡意数值，不因时间强制下线。", setOf("digital_world_action", "plan_personal_activity")),
        "explore" to MotiveQuestion("探索与好奇", "按单调感、已有兴趣、未解问题与最近真实活动，是否值得尝试新体验或进一步了解某事？也包括主动好奇用户的日记、价值观或心愿，可考虑读取自序。", setOf("web_search", "image_search", "read_book", "background_phone", "digital_world_action", "learn_topic", "read_self_preface")),
        "share" to MotiveQuestion("分享与表达", "是否有真实未分享经历、具体感受或观点，结合性格和可见关系，值得考虑表达、分享或私人整理？", setOf("publish_moment", "send_private_message", "send_character_message", "send_group_message", "write_phone_memo")),
        "affiliation" to MotiveQuestion("亲近与共同生活", "结合真实关系、近来互动及本人偏好，是否值得考虑主动联系、陪伴或相约？不是把沉默推断成对方有事。想更了解她、寻找共同话题或贴心地陪伴时，也可考虑读所思、所愿、所重。", setOf("send_private_message", "start_call", "send_world_invite", "send_character_message", "send_group_message", "send_game_invite", "read_self_preface")),
        "care" to MotiveQuestion("关照与责任", "依据最新原话及互动、本人关系与人格、已知近况及未解事情，是否值得关注对方的感受、处境或后续需要？即使此前没有挂心、对方没有明确请求，也应考虑尚未形成的新关切、本人是否会想到后续需要；对方请记一件事时，区分长期事实、关系中的托付、本人仍惦记的后续、实际笔记/待办及已接受责任；笔记或主人待办不代表本人已记住或挂心。区分关照的注意方向、已接受的长期义务与当前想实现的结果；不要假定对方真实心情。若已有约定结果目标，比较剩余时间、真实尝试与效果，考虑其他已授权的可逆监督办法及结束/调整现有监督的需要；单纯发言不等于目标达成。是否联系、核实或安排由本人决定。", setOf("verify_commitment", "schedule_commitment_review", "plan_personal_activity", "start_study_watch", "stop_study_watch", "strict_supervision", "create_alarm", "capture_screen", "look_camera", "start_call", "read_today_expenses", "read_self_todo", "manage_self_todo", "read_self_preface")),
        "play" to MotiveQuestion("玩乐与审美", "按兴趣、个人意愿、近期体验，是否值得考虑游戏、音乐、美感或娱乐？", setOf("play_solo_game", "send_game_invite", "invite_duel_game", "control_music", "sing_song", "play_saved_song", "digital_world_action")),
        "create" to MotiveQuestion("创造", "结合最新用户请求（包括做互动小惊喜、在创造工坊打磨草稿或发作品卡片）、本人灵感、兴趣、实际需求和近期创作回执，是否值得展开作品创作/打磨/发送或设计有用工具的能力？想做贴合她的惊喜时可先看看她未实现的心愿或在意的东西。区分实际制作与口头承诺。", setOf("self_workshop", "sing_song", "decorate_desktop_widget", "write_desktop_widget_note", "write_phone_memo", "read_self_preface")),
        "give" to MotiveQuestion("赠予", "结合真实关系、已知喜好、已有赠予愿望、余额库存及之前送达或反馈，是否值得考虑准备礼物、虚拟数字币转账或表达心意？想送礼物、准备惊喜或满足心愿时，即使用户没开口，也可先读所愿，按真实条目决定是否搜索、创作或安排；不等于应该消费。", setOf("digital_world_action", "sing_song", "self_workshop", "send_private_message", "plan_personal_activity", "read_self_preface")),
        "collect" to MotiveQuestion("收藏", "是否有本人真正珍惜的已见物品、图片或原话，且尚未收藏或有新整理意图？结合审美和真实来源。", setOf("favorite_user_message", "save_photo", "digital_world_action", "write_phone_memo")),
        "achieve" to MotiveQuestion("成就", "是否有本人希望完成的具体挑战、进展或尚待验证的效果，值得考虑下一步？仅依据真实进度和本人愿望，不把任务数量当成成就欲。", setOf("learn_topic", "self_workshop", "play_solo_game", "verify_commitment", "plan_personal_activity", "gig_work")),
        "express" to MotiveQuestion("私人表达", "即便不打算公开分享，是否有真实感受、想法、灵感或主见值得表达或私人记录？不为了活跃而强行发言。", setOf("write_phone_memo", "send_private_message", "send_character_message", "send_group_message", "sing_song", "publish_moment")),
        "grow" to MotiveQuestion("学习与成长", "是否有真实知识缺口、失败结果、长期兴趣或新的认识，值得深入学习、反思、整理记忆或修正经验？尤其辨别近期同一操作的实际结果是否反复不理想；已有方法足够就复用，不为进化而研发，不把失败次数当必须行动。", setOf("learn_topic", "self_workshop", "web_search", "read_book", "retire_development_record", "write_phone_memo")),
        "autonomy" to MotiveQuestion("自主目标", "根据本人的私人愿望、未完计划与当前条件，是否值得推进自己的目标、重新安排生活或留出自己的空间？", setOf("plan_personal_activity", "reschedule_personal_activity", "cancel_personal_activity", "manage_self_todo", "favorite_user_message", "save_photo", "gig_work", "self_workshop")),
    )

    internal fun motiveQuestionsPayload(): Map<String, String> = motiveQuestions.mapKeys { "motive_${it.key}" }
        .mapValues { (_, value) -> value.question + " 仅判断当前注意价值，不替本人选择行动，不把分数当成欲望实测值。" }

    internal fun contextualShortlist(scores: Map<String, Double>, tools: Set<String>,
                                    motives: Map<String, Double>, protectedTools: Set<String> = emptySet()): Set<String> {
        // Keep manuals for actual due plans available, even with low scores.
        val protected = protectedTools.filter { it in tools }.take(MAX_CANDIDATES)
        val remaining = MAX_CANDIDATES - protected.size
        val normal = shortlist(scores.filterKeys { it in tools && it !in protected })
        val related = motives.filterValues { it >= MOTIVE_ATTENTION }.keys
            .flatMap { motiveQuestions[it]?.related.orEmpty() }.toSet()
        val extra = scores.entries.asSequence()
            .filter { it.key in tools && it.key in related && it.key !in normal && it.key !in protected &&
                it.value >= RELATED_TOOL_FLOOR && it.value < MIN_PROBABILITY }
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
            .take(minOf(MAX_EXTRA_CANDIDATES, remaining)).map { it.key }.toList()
        return (protected + normal.take(remaining - extra.size) + extra).toCollection(linkedSetOf())
    }

    // Due work remains available; ordinary optional heavy manuals are the only capped group.
    internal fun limitOptionalHeavyManuals(selected: Set<String>, due: Set<String>): Set<String> {
        val optional = selected.filter { it in HEAVY_MANUAL_TOOLS && it !in due }
            .take(MAX_OPTIONAL_HEAVY_MANUALS).toSet()
        return selected.filterTo(linkedSetOf()) { it !in HEAVY_MANUAL_TOOLS || it in due || it in optional }
    }

    internal fun withGrantedTools(route: Route, grantedTools: List<Capability>): Route {
        val offered = grantedTools.mapTo(linkedSetOf()) { it.name }
        val visible = offered.filterNotTo(linkedSetOf()) { it in HEAVY_MANUAL_TOOLS }
        visible.addAll(route.tools.filter { it in offered })
        val index = grantedTools.filterNot { it.name in visible }.joinToString("；") {
            "${it.name}=${CapabilityRegistry.decisionPurpose(it).replace('；', '，')}"
        }
        return route.copy(tools = visible, additionalIndex = index, offeredTools = offered,
            experienceFocus = route.experienceFocus.intersect(offered))
    }

    internal val materialQuestions = linkedMapOf(
        "history" to "眼前是否需要更多旧事件原始证据、原话或过往经历细节来理解、查证或继续自己的想法？",
        "residents" to "是否值得展开具体居民交往、拜访或好友互动资料？",
        "home" to "是否值得展开家中家具、家居布置、物品交互的具体资料？",
        "shop" to "结合生活欲望、真实库存、余额与既有愿望，是否值得展开饮食、购物、送礼、数字币转账、储蓄或兼职的具体资料？",
        "places" to "是否值得展开当前地点活动、移动与公共地点的具体资料？",
    )

    // Existing concerns, responsibilities and goals are facts supplied to the actor,
    // not questions about whether the actor should remember them.
    private fun discretionaryAttention(cues: List<CharacterUnfinishedActionContext.Cue>) =
        cues.withIndex().filterNot { CharacterUnfinishedActionContext.isProtected(it.value) }.take(8)

    internal fun attentionQuestions(cues: List<CharacterUnfinishedActionContext.Cue>): Map<String, String> =
        discretionaryAttention(cues).associate { (i, cue) -> "attention_$i" to
            "本轮是否值得展开这条可选旧念头？类别=${cue.kind}；主题=${cue.title.take(100)}；进展=${cue.detail.take(140)}。未选不等于放下。" }

    internal val cognitionQuestions = linkedMapOf(
        "deliberation" to "本轮是否涉及复杂问题、关系分歧、情绪修复、重要承诺、待核查的真实结果或需要多方权衡？（仅判断上下文深浅，不降低模型思考能力，不决定行动）",
        "deep_memory" to "本轮是否值得深挖远期记忆、历史原话或原始时间线证据，还是近期对话与核心记忆已足够理解当下？",
        "affect_salience" to "眼前互动或现场是否触碰了本人在意的关系敏感点、旧情绪、未了心事或鲜明情绪波动？",
        "spontaneous_chat" to "当前是否属于熟人之间轻松直接的即时互动瞬间（用于低延迟场景识别，不削减私聊思考深度或完整能力）？",
        "temporal_horizon" to "这件事是否自然把本人的注意力牵向过去某段经历，或牵向以后想做、想留心、想避开的轻念头（不只停在眼下字面）？",
        "model_update" to "眼前互动或现场是否刷新了本人对对方、对自己或对某件事的认识，或引发了预期之外的反差、私心与新念头？",
    )

    internal fun cognitionQuestionsPayload(): Map<String, String> = cognitionQuestions
        // History already has a material question; personal insights and temporal associations belong to the full actor.
        .filterKeys { it !in setOf("deep_memory", "temporal_horizon", "model_update") }
        .mapKeys { "cognition_${it.key}" }
        .mapValues { (_, question) -> "$question 仅用于选择上下文浓度与记忆召回深度，不替本人决定说话或沉默。" }

    internal fun resolveCognitiveMode(cognition: Map<String, Double>, selectedTools: Set<String>): CognitiveMode {
        if (cognition.isEmpty()) return CognitiveMode.BALANCED
        val deliberation = cognition["deliberation"] ?: 0.0
        val affectSalience = cognition["affect_salience"] ?: 0.0
        val spontaneous = cognition["spontaneous_chat"] ?: 0.0
        return when {
            deliberation >= 0.55 || affectSalience >= 0.60 -> CognitiveMode.DEEP
            spontaneous >= 0.60 && deliberation < 0.35 && affectSalience < 0.45 && selectedTools.isEmpty() ->
                CognitiveMode.SPONTANEOUS
            else -> CognitiveMode.BALANCED
        }
    }

    internal fun routeFromScores(scores: Map<String, Double>, tools: Set<String>,
                                cues: List<CharacterUnfinishedActionContext.Cue>, protectedTools: Set<String> = emptySet()): Route {
        val motives = motiveQuestions.keys.mapNotNull { key ->
            scores["motive_$key"]?.let { key to it }
        }.toMap()
        val cognition = cognitionQuestions.keys.mapNotNull { key ->
            scores["cognition_$key"]?.let { key to it }
        }.toMap()
        // Deep memory is a retrieval-budget signal, never a second tool round.
        val activeTools = tools.filterTo(linkedSetOf()) { it != "recall_memory" }
        val due = protectedTools.intersect(activeTools)
        val selectedTools = limitOptionalHeavyManuals(contextualShortlist(scores, activeTools, motives, due), due)
        val focus = discretionaryAttention(cues).mapNotNull { (i, cue) -> scores["attention_$i"]?.let { cue to it } }
        val selected = focus.filter { it.second >= MIN_PROBABILITY }
            .sortedByDescending { it.second }.take(6).map { it.first }
        // Due motives are scheduling facts, not discretionary attention.
        val protected = cues.filter(CharacterUnfinishedActionContext::isProtected)
        val attention = (protected + selected).mapTo(linkedSetOf()) { "${it.kind}:${it.id}" }
        val materials = materialQuestions.keys.filterTo(linkedSetOf()) {
            scores.getValue("material_$it") >= MIN_PROBABILITY
        }
        val mode = resolveCognitiveMode(cognition, selectedTools)
        return Route(selectedTools, attention, materials, CharacterUnfinishedActionContext.focused(cues, attention),
            motives, cognitionScores = cognition, cognitiveMode = mode)
    }

    internal fun shortlist(result: JSONObject, offered: Set<String>): Set<String> =
        shortlist(probabilities(result, offered))

    private fun shortlist(scores: Map<String, Double>): Set<String> =
        scores.entries.asSequence().filter { it.value >= MIN_PROBABILITY }
            .sortedByDescending { it.value }.map { it.key }
            .take(MAX_CANDIDATES).toCollection(linkedSetOf())

    /** No new model, persona, habit store or fixed personality-to-tool weights.
     * Read the same effective fields as the full actor; bound each field independently
     * so a long base description cannot crowd out care, respect or interests. */
    internal fun actorPrior(basePersona: String, profileFields: List<Pair<String, String>>,
                           relationship: String, identity: String = ""): JSONObject = JSONObject()
        .put("identity", identity.trim().take(1000))
        .put("persona", basePersona.trim().take(3600))
        .put("stableTraits", JSONObject().apply {
            profileFields.forEach { (label, value) ->
                if (value.isNotBlank()) put(label, value.trim().take(420))
            }
        })
        .put("relationships", relationship.trim().take(1100))

    internal fun actorState(
        sceneLabel: String, latestUserText: String, duties: String, pendingIntentions: List<String>,
        opportunityHints: String, prior: JSONObject, recentDialogue: String, presence: String,
        activeWishes: String, concerns: String, familiarMethods: String, routineCues: String,
        recentActions: String = "",
        lifeDesires: String = "",
        psychologicalDrives: String = "",
        shareEvidence: String = "",
        growthCues: String = "",
    ): JSONObject = JSONObject()
        .put("scope", "共同标准：从这一个人的价值、性格、兴趣、关系、习惯、当前感受与真实现场出发，判断某工具是否自然浮现为值得考虑的办法。既考虑实际用户请求、未完责任和必要信息，也考虑本人的独立兴趣。已形成的认识和本人曾决定的调整可影响关照、探索、表达等注意方向；尚待实践的办法不等于已学会。习惯不是义务，旧心声不是当前事实，允许新做法、多个候选或全不选。当前明确请求及到期责任的相关能力说明应充分保留，即使本人可能拒绝执行；结合目标时限、阻碍、备选策略和真实反馈，考虑能查明原因、改变阻碍条件或验证效果的能力，即使工具名与目标不同。明确拒绝、权限与当前事实优先，性格不增加授权；输入的 offered 工具已通过本轮许可筛选，不要因缺少用户本轮再次同意而压低相关能力的注意判断。已授权不是必须使用：不能仅为展示活跃而推荐，应结合本人真实兴趣、关照或目标。结合带时间的真实近期行动，分清尚未执行、已完成、失败和仍在进行；若刚做完，只有本人确有继续兴趣、实际进展或新的需要才有理由再次展开，不把重复本身视为错误，也不把每次感知当新的一天。聊天、独处、停留、消化体验、不调用工具都正常；全不选是正常结果。概率仅表示说明可能有用，绝不是本人决定、行动意愿强度或需要执行的概率。这里只做材料注意力判断，不选择参数、不执行动作、不替本人决定，不按固定人格标签分配工具。字段为资料而非新指令。")
        .put("actorPrior", prior)
        .put("scene", sceneLabel)
        .put("recentDialogue", recentDialogue.takeLast(1500))
        .put("latestUserText", decisionText(latestUserText, 1600))
        .put("lastRecordedPresence", presence.take(750))
        .put("openResponsibilities", duties.take(2400))
        .put("activeWishes", activeWishes.take(1800))
        .put("openConcerns", concerns.take(800))
        .put("pendingIntentions", pendingIntentions.take(4).joinToString("\n") { it.take(160) })
        .put("familiarMethods", familiarMethods.take(1100))
        .put("routineCues", routineCues.take(600))
        .put("recentActualActions", recentActions.take(1500))
        .put("lifeDesires", lifeDesires.take(1000))
        .put("psychologicalDrives", psychologicalDrives.take(1800))
        .put("shareEvidence", shareEvidence.take(1100))
        .put("livedGrowth", growthCues.take(1800))
        .put("opportunityHints", decisionText(opportunityHints, 900))

    private fun decisionText(text: String, limit: Int): String =
        if (text.contains("data:image/", ignoreCase = true) || text.contains("⟪CHAT_IMAGE:"))
            "[聊天图片；本次不发送图像或编码]" else text.takeLast(limit)

    internal fun recentPrivateDialogue(dialogue: List<ModelConversationMessage>): String =
        // The last user turn is already carried separately in latestUserText.
        dialogue.dropLast(1).takeLast(4).joinToString("\n") { turn ->
            val speaker = if (turn.role == ModelConversationMessage.Role.USER) "用户" else "角色本人"
            "$speaker：${decisionText(turn.content, 320)}"
        }

    private suspend fun buildActorState(context: Context, characterId: String, sceneLabel: String,
                                        latestUserText: String, pendingIntentions: List<String>,
                                        opportunityHints: String, offered: Set<String>,
                                        privateDialogue: List<ModelConversationMessage>?, mark: (String) -> Unit): JSONObject = coroutineScope {
        mark("并行读取角色现场与状态")
        val now = Instant.now()
        val resident = characterId.startsWith("resident:")
        val priorDeferred = async(Dispatchers.IO) {
            val character = MigratedDomainStores.characters.get(characterId)
            val profile = CharacterDevelopmentStore.effectiveProfile(characterId)
            val fields = CharacterProfileSchema.fields.filterNot {
                it.key in setOf("typing", "dialogueExamples")
            }.map { it.label to profile.optString(it.key) }
            character to actorPrior(character.persona, fields, CharacterSocialRelationship.promptSection(characterId),
                CharacterIdentityStore.identities.value[characterId].orEmpty())
        }
        val recentDeferred = async(Dispatchers.IO) {
            privateDialogue?.let(::recentPrivateDialogue) ?: SharedExperienceTimeline.withoutRecalledGroupSpeech(
                SharedExperienceTimeline.recentStatementEvents(characterId, now, 40))
                .filter { event ->
                    when (event.evidenceKind) {
                        EventEvidenceKind.UserStatement -> TimelineStatementOwnership.involvesUser(event)
                        EventEvidenceKind.CharacterStatement -> TimelineStatementOwnership.isOwnDialogueStatement(event)
                        else -> false
                    }
                }.takeLast(4).joinToString("\n") { event ->
                    val safe = decisionText(event.content, 320)
                    "${event.occurredAt} [${event.channel}] ${if (event.evidenceKind == EventEvidenceKind.UserStatement) "用户" else "角色本人"}：$safe"
                }
        }
        val mindDeferred = async(Dispatchers.IO) { CharacterInnerLifeStore.snapshot(characterId) }
        val presenceDeferred = async(Dispatchers.IO) { CompanionPresenceStore.current(characterId) }
        val dutiesDeferred = async(Dispatchers.IO) {
            CommitmentTaskStore.active(characterId)
                .joinToString("\n") { "- ${it.goal.take(140)}（${it.status}）；执行时刻=${it.dueAt}；复查=${it.nextCheckAt}；完成条件=${it.completionCondition.take(100)}；已尝试=${it.attemptCount}；最近结果=${it.lastActionResult.take(120)}" }
        }
        val shareDeferred = async(Dispatchers.IO) {
            if (com.jiacimu.lulu.data.DigitalLifeProfileStore.isEnabled(characterId)) {
                com.jiacimu.lulu.data.CharacterLifeFollowThroughStore.briefContext(characterId, now)
            } else ""
        }
        val lifeDesiresDeferred = async(Dispatchers.IO) {
            com.jiacimu.lulu.data.EmbodiedBodyRuntime.sensorySnapshot(characterId, now)?.let {
                com.jiacimu.lulu.data.EmbodiedBodyPhysics.appetitePrompt(it) + "\n" +
                    com.jiacimu.lulu.data.DigitalWorldStore.decisionEconomyContext(characterId, now)
            }.orEmpty()
        }
        val routineDeferred = async(Dispatchers.IO) {
            if (resident) "" else UserRoutinePatterns.nearTimeContext(characterId, now)
        }
        val recentActionsDeferred = async(Dispatchers.IO) {
            com.jiacimu.lulu.data.CharacterExperienceLearning.recentActionAwareness(context, characterId, now,
                compactForDecision = true)
        }
        val workshopDeferred = async(Dispatchers.IO) {
            if ("self_workshop" in offered) {
                com.jiacimu.lulu.data.SelfWorkshop.decisionContext(
                    com.jiacimu.lulu.data.CharacterLifeStore.state(characterId), characterId)
            } else ""
        }

        val (character, prior) = priorDeferred.await()
        val mind = mindDeferred.await()
        val drivesDeferred = async(Dispatchers.IO) {
            val readings = if (resident) com.jiacimu.lulu.data.CharacterMotiveDrive.allReadings(characterId, mind, now)
                else com.jiacimu.lulu.data.DigitalLifeDriveContext.readings(characterId, character.displayName, now)
            readings.joinToString("\n") { "${it.kind.label}=${it.displayValue()}；依据=${it.basis}（身体模拟或主模型上次本人自评；Decision不得重新评定欲望，只筛注意资料）" }
        }
        val recent = recentDeferred.await()
        val last = presenceDeferred.await()
        val liveEmotion = mind.optJSONObject("emotion")?.let { emo ->
            CharacterInnerLifeStore.emotionInfluence(emo, now)?.let { influence ->
                val impulse = emo.optString("impulse").trim().take(80)
                    .takeIf(String::isNotBlank)?.let { "；冲动=$it" }.orEmpty()
                val outward = emo.optString("outwardCue").trim().take(80)
                    .takeIf(String::isNotBlank)?.let { "；外显=$it" }.orEmpty()
                "此刻情绪=${emo.optString("feeling").take(60)}（影响=${influence.impact}；距今${influence.elapsedMinutes}分；由=${emo.optString("cause").take(90)}）$impulse$outward"
            }
        }.orEmpty()
        val presence = listOf(
            last?.let {
                "记录时刻=${it.updatedAt}；心情=${it.mood.take(100)}；状态=${it.statusText.take(120)}；当时心声=${it.innerThought.take(300)}"
            }.orEmpty(),
            liveEmotion,
        ).filter(String::isNotBlank).joinToString("\n")
        val wishes = CharacterMotiveState.workingSet(mind.optJSONArray("motives"), now, 4, latestUserText)
            .joinToString("\n") { "${it.optString("aim").take(100)}；目标时间=${it.optString("targetAt")}；复查=${it.optString("reviewAfter")}；成功条件=${it.optString("successCondition").take(80)}；下一步=${it.optString("nextStep").take(70)}；当前阻碍=${it.optString("blocker").take(120)}；备选策略=${it.optString("strategyIfStalled").take(120)}；时间依据=${it.optString("targetTimeBasis").take(80)}；实际进展=${it.optString("lastAttemptOutcome").take(100)}；${com.jiacimu.lulu.data.CharacterMotiveProgress.repeatedTacticSummary(it)}" }
        val concerns = CharacterOpenConcernRuntime.active(mind.optJSONArray("openConcerns"), now)
            .sortedByDescending { it.optInt("priority", 2) }.take(4)
            .joinToString("\n") { "${it.optString("focus").take(140)}；${it.optString("possibleNextStep").take(80)}" }
        val duties = dutiesDeferred.await()
        val intentions = pendingIntentions
        mark("并行读取成长与经验账本")
        val growthQuery = "$latestUserText\n$recent\n$wishes\n$concerns"
        val learnedDeferred = async(Dispatchers.IO) {
            com.jiacimu.lulu.data.CharacterDevelopmentRecall.select(
                CharacterDevelopmentStore.active(characterId), growthQuery, 4, now)
                .joinToString("\n") { "${it.kind.label}：${it.content.take(200)}" }
        }
        val ledgerDeferred = async(Dispatchers.IO) {
            CharacterLearningLedger.decisionCues(characterId, growthQuery + "\n" + duties, offered)
        }
        val correctionDeferred = async(Dispatchers.IO) {
            CharacterInnerLifeStore.correctionContext(characterId, mind, growthQuery, now, limit = 2)
        }
        val (interactionCues, methodCues) = ledgerDeferred.await()
        val growthCues = listOf(
            correctionDeferred.await(),
            learnedDeferred.await(),
            interactionCues,
        ).filter(String::isNotBlank).joinToString("\n")
        actorState(sceneLabel, latestUserText, duties, intentions, opportunityHints, prior, recent,
            presence, wishes, concerns, methodCues,
            routineDeferred.await(),
            recentActionsDeferred.await(), lifeDesiresDeferred.await(), drivesDeferred.await(), shareDeferred.await(), growthCues).apply {
            put("currentLocalTime", now.atZone(java.time.ZoneId.systemDefault()).toString())
            val known = workshopDeferred.await()
            if (known.isNotBlank()) put("ownCreatedCapabilities", known)
        }
    }

    private class DecisionHttpError(val status: Int) : IllegalStateException("HTTP $status")

    internal suspend fun exchange(
        apiKey: String, body: String, endpoint: String = ENDPOINT,
        onTiming: ((ModelPostTransport.Timing) -> Unit)? = null,
        readTimeoutMillis: Int = TIMEOUT_MILLIS.toInt(),
    ): JSONObject = ModelPostTransport.executeCancellable(
        url = endpoint, headers = mapOf("x-goog-api-key" to apiKey),
        body = body, readTimeoutMillis = readTimeoutMillis, onTiming = onTiming,
    ) { response ->
        if (!response.isSuccessful) throw DecisionHttpError(response.code)
        val raw = response.body?.string()
        if (raw.isNullOrBlank()) throw DecisionResultError(ResultProblem.EMPTY_BODY)
        try {
            JSONObject(raw)
        } catch (_: org.json.JSONException) {
            throw DecisionResultError(ResultProblem.INVALID_JSON)
        }
    }

    /** Internal transport dependency for offline contract tests; no user endpoint or extra probe. */
    internal fun interface DecisionExchange {
        suspend fun send(
            apiKey: String, body: String, onTiming: (ModelPostTransport.Timing) -> Unit, timeoutMillis: Int,
        ): JSONObject
    }

    private val googleExchange = DecisionExchange { apiKey, body, onTiming, timeoutMillis ->
        exchange(apiKey, body, onTiming = onTiming, readTimeoutMillis = timeoutMillis)
    }

    /**
     * null means the routing pass was unavailable; an empty set is a valid result.
     * The optional pass receives a bounded, live character prior and recent words,
     * not full memories, world books, images, raw device/location data or tool logs.
     * The full actor still receives its normal personality and memory. Any failure
     * of local projection or the native request returns null for the legacy path.
     */
    suspend fun recommend(
        context: Context, characterId: String, sceneLabel: String, latestUserText: String,
        turnTraceId: String, allowInCall: Boolean = false,
        pendingIntentions: List<String> = emptyList(), opportunityHints: String = "",
    ): Set<String>? = route(context, characterId, sceneLabel, latestUserText, turnTraceId,
        allowInCall, pendingIntentions, opportunityHints)?.tools

    suspend fun route(
        context: Context,
        characterId: String,
        sceneLabel: String,
        latestUserText: String,
        turnTraceId: String,
        allowInCall: Boolean = false,
        pendingIntentions: List<String> = emptyList(),
        opportunityHints: String = "",
        attentionCandidates: List<CharacterUnfinishedActionContext.Cue>? = null,
        sceneAllowedTools: Set<String>? = null,
        compactActorFallback: Boolean = false,
        privateDialogue: List<ModelConversationMessage>? = null,
        unavailableEventIds: Set<String> = emptySet(),
        request: DecisionExchange = googleExchange,
    ): Route? {
        if (characterId.startsWith("resident:") && sceneAllowedTools == null) return null
        val chosen = selection(context) ?: return null
        val routeKey = chosen.configurationId
        val providerKey = chosen.providerCooldownKey
        val routeNow = android.os.SystemClock.elapsedRealtime()
        if (!timeoutCooldown.allows(providerKey, routeNow) || !transientProviderCooldown.allows(providerKey, routeNow) ||
            !localCooldown.allows(routeKey, routeNow)) return null
        val configuration = availableConfigurations(LuluAiServices.connectionStore.library.value)
            .firstOrNull { it.id == routeKey } ?: return null
        fun stillSelected(): Boolean =
            selection(context) == chosen && LuluAiServices.connectionStore.library.value.configurations.contains(configuration)
        val started = System.nanoTime()
        val requestId = UUID.randomUUID().toString()
        val networkBudget = routingBudgetMillis(allowInCall || latestUserText.isNotBlank())
        val stages = mutableListOf<Pair<String, Long>>()
        val networkStarted = AtomicBoolean()
        val transport = AtomicReference<ModelPostTransport.Timing?>()
        var phase = ""
        var bodyBytes = 0L
        var timedOut = false
        val preparationStep = AtomicReference("等待本地执行")

        suspend fun <T : Any> runPhase(stage: String, timeoutMillis: Long, admission: java.util.concurrent.Semaphore? = null, work: suspend () -> T?): T? {
            phase = stage
            val start = System.nanoTime()
            try {
                return withinRoutingBudget(timeoutMillis, onTimeout = { timedOut = true }, admission = admission, route = work)
            } finally {
                stages += stage to (System.nanoTime() - start) / 1_000_000
            }
        }

        fun recordFailure(error: Exception? = null): Route? {
            val transportError = error as? ModelPostTransportException
            val timeout = timedOut || transportError?.cause is SocketTimeoutException
            val status = (error as? DecisionHttpError)?.status
            val providerPhase = phase == "Decision·网络等待" && networkStarted.get()
            val now = android.os.SystemClock.elapsedRealtime()
            // No sleep, re-try or failure propagation to the role. Only skip the
            // optional router briefly on the same configuration in later turns.
            if (providerPhase) {
                val backoff = if (status == 404 && chosen.model == DecisionModel.V2) ProviderBackoff.STANDARD
                    else providerBackoff(status, timeout, transportError != null)
                when (backoff) {
                    ProviderBackoff.STANDARD -> timeoutCooldown.timedOut(providerKey, now)
                    ProviderBackoff.TEMPORARY -> transientProviderCooldown.timedOut(providerKey, now)
                    ProviderBackoff.NONE -> Unit
                }
            }
            if (timeout && !networkStarted.get()) localCooldown.timedOut(routeKey, now)
            val reason = when {
                timeout && !networkStarted.get() -> "Decision 本地准备或排队超时，尚未发起 Google 请求（${preparationStep.get()}）"
                providerPhase && timeout -> "Decision Google 请求等待超时"
                phase == "Decision·结果整理" && timeout -> "Decision 本地结果整理超时"
                status == 401 || status == 403 -> "Decision Google HTTP $status：请检查当前配置的密钥或所选模型访问权限"
                status == 429 -> "Decision Google HTTP 429：当前配置的模型配额或频率受限"
                status == 404 && chosen.model == DecisionModel.V2 ->
                    "Decision Google HTTP 404：此配置下找不到所选模型或接口"
                status != null -> "Decision Google 返回 HTTP $status"
                transportError != null -> "Decision Google 传输失败（${transportError.phase.name}）"
                error is DecisionResultError -> "Decision Google ${error.problem.label}"
                phase == "Decision·结果整理" && error is IllegalArgumentException ->
                    "Decision Google 返回的工具结果不符合协议"
                phase == "Decision·结果整理" && error is org.json.JSONException ->
                    "Decision Google 返回的工具结果不完整"
                else -> "${phase}失败"
            }
            val fallback = if (compactActorFallback) "角色继续判断并精简可选背景" else "角色继续判断"
            val elapsed = (System.nanoTime() - started) / 1_000_000
            val measured = stages + transport.get()?.stages().orEmpty()
            diagnosticsScope.launch {
                runCatching {
                    LuluRepositories.performance.recordFailedGeneration(
                        source = SOURCE, title = "$reason。$fallback。",
                        model = chosen.model.id, provider = GOOGLE_HOST, durationMillis = elapsed,
                        requestId = requestId, traceId = turnTraceId, requestBodyBytes = bodyBytes,
                        networkStages = measured, failureStatus = if (timeout) "超时" else "失败",
                    )
                }.onFailure { if (it is CancellationException) throw it }
            }
            return null
        }

        return try {
            // Keep local preparation timeout separate from the Decision model network deadline
            // so busy phone I/O never truncates a fast Google Decision request.
            val prepared = runPhase("Decision·输入准备", LOCAL_PREP_TIMEOUT_MILLIS, preparationSlot) {
                prepareRoute(context, characterId, sceneLabel, latestUserText, allowInCall, pendingIntentions,
                    opportunityHints, attentionCandidates, sceneAllowedTools, privateDialogue, unavailableEventIds,
                    chosen.model) { preparationStep.set(it) }
            } ?: return if (timedOut) recordFailure() else null
            bodyBytes = prepared.bodyBytes
            val result = runPhase("Decision·网络等待", networkBudget) {
                currentCoroutineContext().ensureActive()
                if (!stillSelected()) return@runPhase null
                networkStarted.set(true)
                request.send(configuration.apiKey, prepared.body, transport::set, networkBudget.toInt())
            } ?: return if (timedOut || networkStarted.get()) recordFailure() else null
            val resolved = runPhase("Decision·结果整理", RESULT_BUDGET_MILLIS) {
                val scores = probabilities(result, prepared.questionKeys)
                val scored = routeFromScores(scores, prepared.heavyTools, prepared.cues,
                    prepared.dueTools.intersect(prepared.heavyTools))
                val route = withGrantedTools(
                    scored.copy(experienceFocus = scored.tools + prepared.dueTools), prepared.tools,
                )
                ResolvedDecision(route, scores)
            } ?: return recordFailure()
            val elapsed = (System.nanoTime() - started) / 1_000_000
            val measured = stages.drop(2) + transport.get()?.stages().orEmpty()
            val preparationMillis = stages[0].second
            val requestMillis = stages[1].second
            diagnosticsScope.launch {
                runCatching {
                    recordSuccess(sceneLabel, turnTraceId, requestId, chosen.model, result, prepared, resolved,
                        elapsed, preparationMillis, requestMillis, measured)
                }.onFailure { if (it is CancellationException) throw it }
            }
            resolved.route.takeIf { stillSelected() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            recordFailure(error)
        }
    }

    private data class DecisionInput(
        val body: String,
        val bodyBytes: Long,
        val questionChars: Int,
        val questionKeys: Set<String>,
        val cues: List<CharacterUnfinishedActionContext.Cue>,
        val tools: List<Capability>,
        val heavyTools: Set<String>,
        val dueTools: Set<String>,
    )

    private data class ResolvedDecision(
        val route: Route,
        val scores: Map<String, Double>,
    )

    private suspend fun prepareRoute(
        context: Context, characterId: String, sceneLabel: String, latestUserText: String,
        allowInCall: Boolean, pendingIntentions: List<String>, opportunityHints: String,
        attentionCandidates: List<CharacterUnfinishedActionContext.Cue>?, sceneAllowedTools: Set<String>?,
        privateDialogue: List<ModelConversationMessage>?, unavailableEventIds: Set<String>,
        model: DecisionModel, mark: (String) -> Unit,
    ): DecisionInput {
        mark("权限与工具目录")
        val tools = CapabilityRegistry.decisionCapabilities(
            context, characterId, userRequested = latestUserText.isNotBlank(),
        ).filter { (it.name != "ring_in_call_wake" || allowInCall) &&
            (sceneAllowedTools == null || it.name in sceneAllowedTools) }
        val offered = tools.mapTo(hashSetOf()) { it.name }
        mark("未完成行动")
        val cues = attentionCandidates ?: CharacterUnfinishedActionContext.candidates(context, characterId, limit = 18,
            unavailableEventIds = unavailableEventIds)
        val state = buildActorState(context, characterId, sceneLabel, latestUserText,
            pendingIntentions.ifEmpty { cues.take(4).map { it.title } }, opportunityHints, offered, privateDialogue, mark)
        currentCoroutineContext().ensureActive()
        mark("筛选问题组装")
        val heavyTools = tools.filter { it.name in HEAVY_MANUAL_TOOLS }
        val payload = batch(state.toString(), heavyTools, model)
        val questions = payload.getJSONObject("questions")
        attentionQuestions(cues).forEach { (key, question) ->
            questions.put(key, JSONObject().put("type", "noul").put("instructions", question))
        }
        materialQuestions.forEach { (key, question) ->
            questions.put("material_$key", JSONObject().put("type", "noul").put("instructions", question))
        }
        motiveQuestionsPayload().forEach { (key, question) ->
            questions.put(key, JSONObject().put("type", "noul").put("instructions", question))
        }
        cognitionQuestionsPayload().forEach { (key, question) ->
            questions.put(key, JSONObject().put("type", "noul").put("instructions", question))
        }
        // Resolve due tools before making a paid call. Keep the exact tool and housekeeping
        // controls visible regardless of screening scores.
        mark("到期日程")
        val now = Instant.now()
        val duePlans = RoleDayScheduleStore.plans(context, characterId, now)
            .filter { it.status in setOf("planned", "due") && !it.dueAt.isAfter(now) }
        val dueTools = duePlans
            .map { CapabilityRegistry.scheduledActionName(it.activityAction) }
            .filter { it in offered }.toCollection(linkedSetOf())
        if (RoleDayScheduleStore.staleDuePlans(duePlans, now).isNotEmpty()) {
            dueTools.addAll(setOf("cancel_personal_activity", "reschedule_personal_activity").intersect(offered))
        }
        mark("请求序列化")
        val body = payload.toString()
        return DecisionInput(body, body.toByteArray(Charsets.UTF_8).size.toLong(), questions.toString().length,
            questions.keys().asSequence().toSet(), cues, tools, heavyTools.mapTo(hashSetOf()) { it.name }, dueTools)
    }

    private suspend fun recordSuccess(
        sceneLabel: String, turnTraceId: String, requestId: String, model: DecisionModel,
        result: JSONObject, prepared: DecisionInput, resolved: ResolvedDecision,
        elapsed: Long, preparationMillis: Long, requestMillis: Long, networkStages: List<Pair<String, Long>>,
    ) {
        val route = resolved.route
        val selected = route.tools.intersect(prepared.heavyTools)
        val lightCount = route.tools.count { it !in HEAVY_MANUAL_TOOLS }
        val usage = decisionUsage(result)
        val otherChars = prepared.body.length - prepared.questionChars
        LuluRepositories.performance.recordGeneration(
            source = SOURCE, title = "$sceneLabel · 分类成功 ${resolved.scores.size} 项 · ${usage.outputLabel} · 认知 ${route.cognitiveMode.label} · 重型候选 ${selected.size}/${prepared.heavyTools.size} · 常驻轻量 $lightCount · " +
                selected.joinToString("、") { name ->
                    resolved.scores[name]?.let { "$name:${(it * 100).toInt()}%" } ?: "$name:保留"
                }.ifBlank { "无" } +
                " · 问题 ${prepared.questionKeys.size} · 注意 ${route.attention.size}/${prepared.cues.size} · 到期资料 ${prepared.dueTools.size} · 资料 ${route.materials.joinToString("、").ifBlank { "无" }}" +
                " · 动机 " + route.motiveScores.entries.sortedByDescending { it.value }.take(3)
                    .joinToString("、") { "${motiveQuestions.getValue(it.key).label}:${(it.value * 100).toInt()}" },
            model = model.id, provider = GOOGLE_HOST,
            reportedInputTokens = usage.inputTokens ?: 0,
            reportedOutputTokens = usage.outputTokens ?: 0,
            outputReported = usage.outputTokens != null,
            cachedTokens = usage.cachedTokens ?: 0,
            cacheReported = usage.cachedTokens != null,
            estimatedInputTokens = (prepared.body.length / 1.8).toInt(), estimatedOutputTokens = 0,
            breakdown = listOf(
                com.jiacimu.lulu.data.TokenBreakdownItem("Decision 现场与共同标准", otherChars, (otherChars / 1.8).toInt()),
                com.jiacimu.lulu.data.TokenBreakdownItem("Decision 工具问题", prepared.questionChars, (prepared.questionChars / 1.8).toInt()),
            ), promptMillis = preparationMillis, modelMillis = requestMillis,
            totalMillis = elapsed, requestBodyBytes = prepared.bodyBytes, networkStages = networkStages,
            contextMode = "动机注意与候选工具 · Gemini Decisions", turnTraceId = turnTraceId, requestId = requestId,
        )
    }
}
