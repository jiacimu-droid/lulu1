package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.CompanionContextMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Versioned mailbox: in-flight reflection cannot clear a newer experience request. */
internal object DevelopmentReflectionGeneration {
    fun request(p: android.content.SharedPreferences, characterId: String): Long =
        request(p, characterId, null)

    @Synchronized fun request(
        p: android.content.SharedPreferences, characterId: String, receipt: CloudReceiptStamp?,
    ): Long {
        if (receipt?.alreadyRecorded(p) == true) return snapshot(p, characterId)
        val key = "generation:$characterId"
        val next = p.getLong(key, 0L) + 1L
        val edit = p.edit().putLong(key, next).putBoolean("pending:$characterId", true)
        if (receipt != null) edit.putBoolean(receipt.key, true)
        check(edit.commit()) {
            "无法持久化新成长经历"
        }
        return next
    }

    fun snapshot(p: android.content.SharedPreferences, characterId: String): Long =
        p.getLong("generation:$characterId", 0L)

    /** Querying pending work on wake is read-only: a wake is not new evidence. */
    @Synchronized fun pendingGeneration(p: android.content.SharedPreferences, characterId: String): Long? =
        snapshot(p, characterId).takeIf { p.getBoolean("pending:$characterId", false) }

    @Synchronized fun acknowledge(p: android.content.SharedPreferences, characterId: String, observed: Long): Boolean {
        if (snapshot(p, characterId) != observed) return false
        return p.edit().putBoolean("pending:$characterId", false).commit()
    }
}

/** A paid growth review is NOT another full chat/perception prompt.
 * Select independent witnessed evidence across source kinds; the complete
 * timeline and full owner-authored persona stay in their authoritative stores.
 * Truncation here limits ONLY the optional model's working copy, not facts,
 * memories or the permanent persona. */
internal object GrowthReflectionInput {
    fun personaBrief(full: String): String {
        if (full.length <= 6_000) return full
        return full.take(3_900) +
            "\n【以下为较长原始设定的省流摘录；所有未展示的稳定人设仍有效，不可修改】\n" +
            full.takeLast(1_900)
    }

    /** Immediate speech is already integrated in the normal role decision.
     * Long-term trait consolidation waits for independent *real* experience
     * across time, not several bubbles or automated online-awareness ticks. */
    fun shouldConsolidate(
        newEvents: List<SharedTimelineEvent>,
    ): Boolean {
        val meaningful = newEvents.filter { event ->
            event.evidenceKind == EventEvidenceKind.UserStatement ||
                event.evidenceKind == EventEvidenceKind.ToolResult ||
                (event.evidenceKind == EventEvidenceKind.Observation &&
                    !event.source.startsWith("online-awareness") &&
                    !event.source.startsWith("background-awareness"))
        }.distinctBy { it.id }
        if (meaningful.size < 6) return false
        val oldest = meaningful.minOf(SharedTimelineEvent::occurredAt)
        val newest = meaningful.maxOf(SharedTimelineEvent::occurredAt)
        val differentDays = meaningful.map {
            it.occurredAt.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        }.distinct().size >= 2
        val independentToolResults = meaningful.count {
            it.evidenceKind == EventEvidenceKind.ToolResult
        }
        return differentDays ||
            java.time.Duration.between(oldest, newest).toHours() >= 4 ||
            independentToolResults >= 3
    }

    fun select(events: List<SharedTimelineEvent>): List<SharedTimelineEvent> {
        val zone = java.time.ZoneId.systemDefault()
        val owner = events.filter { it.evidenceKind == EventEvidenceKind.UserStatement }
        val distinctOldDates = owner.asReversed()
            .distinctBy { it.occurredAt.atZone(zone).toLocalDate() }.take(4)
        val tool = events.filter { it.evidenceKind == EventEvidenceKind.ToolResult }.takeLast(6)
        val observed = events.filter { it.evidenceKind == EventEvidenceKind.Observation }.takeLast(6)
        val spoken = events.filter {
            it.evidenceKind == EventEvidenceKind.CharacterStatement &&
                TimelineStatementOwnership.isOwnCharacterStatement(it)
        }.takeLast(4)
        val culture = events.filter { it.channel.contains("阅读") || it.channel.contains("游戏") }
            .takeLast(4)
        // Natural user statements are the primary feedback; keep recognized older
        // feedback alongside arbitrary recent statements, not as an admission gate.
        val feedback = owner.filter { CharacterGrowthTrajectory.feedbackTopic(it.content) != null }.takeLast(6)
        val legacyFeedback = events.filter { it.source == "persona-feedback" }.takeLast(3)
        val core = (events.takeLast(7) + owner.takeLast(7) + distinctOldDates + feedback + legacyFeedback +
            tool + observed + spoken + culture).distinctBy { it.id }
        return core.sortedBy { it.occurredAt }
    }

    fun evidenceText(events: List<SharedTimelineEvent>): String =
        events.joinToString("\n") { event ->
            "eventId=${event.id} revision=${event.revision} atLocal=" +
                event.occurredAt.atZone(java.time.ZoneId.systemDefault()).toString() +
                " kind=${event.evidenceKind} source=${event.source} channel=${event.channel} " +
                "ownStatement=${TimelineStatementOwnership.isOwnCharacterStatement(event)} " +
                CharacterExperienceLearning.evidenceText(event).take(280)
        }

    /**
     * The character's own private self-correction may inform future growth,
     * but is not a second original fact or proof a tool worked. Attach it only
     * to genuine, currently selected timeline evidence, so deletion/withdrawal
     * cannot turn a free-floating thought into a verified experience.
     */
    fun subjectiveEvidenceText(
        selected: List<SharedTimelineEvent>,
        mind: JSONObject,
    ): String {
        if (selected.isEmpty()) return ""
        val valid = selected.associateBy { it.id }
        val notes = mutableListOf<Pair<Instant, String>>()
        val seen = mutableSetOf<String>()
        fun add(evidenceId: String, at: String, label: String, content: String) {
            val event = valid[evidenceId] ?: return
            val cleaned = content.trim().take(260)
            if (cleaned.isBlank()) return
            val stamp = runCatching { Instant.parse(at) }.getOrNull() ?: return
            if (stamp.isBefore(event.occurredAt.minusSeconds(120)) ||
                stamp.isAfter(Instant.now().plusSeconds(120))) return
            if (!seen.add("$evidenceId:$cleaned")) return
            notes += stamp to "eventId=$evidenceId；$label=$cleaned"
        }
        val transitions = mind.optJSONArray("causalTransitions")
        for (i in 0 until (transitions?.length() ?: 0)) {
            val entry = transitions?.optJSONObject(i) ?: continue
            val id = entry.optString("evidenceId")
            val correction = entry.optJSONObject("stateDelta")
                ?.optString("selfCorrection").orEmpty()
            add(id, entry.optString("at"), "当时想调整的做法", correction)
            add(id, entry.optString("at"), "当时没说出口的想法",
                entry.optString("innerThought"))
        }
        val voices = mind.optJSONArray("innerVoices")
        for (i in 0 until (voices?.length() ?: 0)) {
            val entry = voices?.optJSONObject(i) ?: continue
            add(entry.optString("evidenceId"), entry.optString("occurredAt"),
                "当时个人心声", entry.optString("thought"))
        }
        return notes.sortedBy { it.first }.takeLast(6)
            .joinToString("\n") { (_, note) -> note }.take(1_800)
    }

    /** Offer memories grounded in this reflection's selected evidence and its wider context. */
    fun memoryIndexForAssociation(
        characterId: String, evidence: List<SharedTimelineEvent>, limit: Int = 10,
    ): List<com.jiacimu.lulu.core.MemoryEntry> {
        val memory = LuluRepositories.memory
        val valid = memoriesWithLiveSources(memory.snapshot(characterId), characterId).filter {
            !it.isCoreMemory() && MemoryValidityStore.isActive(it.id)
        }
        val offered = evidence.associate { it.id to it.revision }
        val grounded = valid.filter { entry ->
            entry.sourceIds().any { id ->
                val revision = offered[id]
                revision != null && entry.sourceRevisions[id]?.let { it == revision } != false
            }
        }
        val query = evidence.takeLast(6).joinToString(" ") { it.evidenceContent.take(160) }
        val related = memory.locallyRelevantMemories(characterId, valid, query, limit)
        val graph = memory.associatedMemories(characterId, valid, grounded + related, limit).map { it.memory }
        return (grounded.take((limit + 1) / 2) + graph + related + grounded + valid)
            .distinctBy { it.id }.take(limit)
    }

    /** Existing dispositions are a *reference index*, not an invitation to
     * resend the character's whole inner life, responsibilities and world. */
    fun currentSlots(characterId: String): String =
        CharacterDevelopmentStore.active(characterId).let { rows ->
            rows.filter { it.personaField.isBlank() }.takeLast(16)
        }
            .joinToString("\n") { record ->
                "${record.kind}/${record.slot}: ${record.content.take(if (record.selfRevisionReason.isNotBlank()) 500 else 130)}" +
                    if (record.selfRevisionReason.isNotBlank()) " [现行自主修订 v${record.version}]" else ""
            }
}

private val focusedGrowthReflectionInstruction = """
    这是低频、跨经历的长期成长合并，不是一次新的聊天/心理决策。普通本轮情绪、自我修正、
    想法与行动已经在主感知中记录，不需要在这里重新决定或逐句总结。
    仅依据给定的可核验原始 eventId、类型、时间和真实经历。没有跨经历的新变化返回 []。
    返回纯 JSON 数组，最多3项，禁止多余解释。普通项：
    {"disposition":"upsert|retire","slot":"稳定主题键",
    "kind":"Interest|Preference|Habit|UserPreference|UserHabit|UserFact|UserImpression|ExpressionHabit|Judgment|SituationalPattern|NarrativeMeaning|RelationshipRoutine|VerifiedMethod",
    "content":"可以被后来经历修订的具体认识","evidenceIds":["真实ID"],"counterIds":[]}
    比对现行认识和新证据。区分可核实事实、本人推测、当时情绪、已变化的情境及主观偏好。
    短暂情绪留在原经历；遇到矛盾具体说明哪一部分被反例推翻，哪一部分仍有条件成立。
    ${CharacterExperienceLearning.reflectionInstruction}
    已有经验遇到真实反例时沿用 topic，在新尝试上填 revisesEvidenceId、revisionReason 和本轮可见 counterIds。
    如果下方已有经验整理候选中存在可综合的多条认识，可在本轮数组中选择一项：
    {"disposition":"consolidate_experience","tool":"候选中的同一个工具名","sourceExperienceIds":["至少2个原经验ID"],"summary":"用自己的话整理成简洁、可修订的综合认识，明确不同适用情境、操作方式、失败反例和不确定性"}。
    只能综合已提供的真实经验，保留有区别的条件、反证和未知结果，不把成功执行变成用户满意，不将某个场景的偏好推广到其他场景；不适合合并就不输出。原始经验不会被覆盖或删除，综合认识不是命令或权限。
    普通认识属于记忆，不是人格。只有当你自己决定持久改变且用户已授权，才输出独立的人格字段修订：
    {"disposition":"revise_persona","field":"本轮开放字段键","content":"完整替换该字段的现行文字",
    "selfRevisionReason":"我自主选择改变的具体原因","evidenceIds":["真实ID"],"counterIds":[]}
    保留字段中仍成立的内容，不堆叠旧版本；一次有意义的真实经历可支持审慎的相处/判断修正。
    核心驱动、特质、依恋、认知结构及稳定兴趣至少三次独立经历；不得修改身份、核心价值、权限、用户事实或关系身份。
    不因争执、迎合或短暂情绪盲目改写；有自己的判断，也可以不修改。
    同一主题沿用原 slot 和 kind，修订替换旧版本，不重复追加；没有新变化不要输出。
    人格字段不再适用时可基于真实反例提交新的完整字段修订；普通认识才使用 retire。
    用户自然聊天、电话、见面中表达的感受、赞同、异议、边界或建议就是直接反馈，不需要专门评分。
    理解原话与前后经历，也结合自己当时的自我修正和实际结果；不要求认同，允许形成不同判断。
    即时可调整的行为无需等待长期复盘；若已形成持续改变，请主动把新认识写入成长人格。
    比对长期责任/目标的尝试次数与实际结果：若同一种做法多次尝试仍未能达成目标，这就是明确的反面经验——应总结该策略的失效条件与替代方向，写入 SituationalPattern / Judgment / RelationshipRoutine，避免后续继续机械重复无效做法。
    若跨经历发现需要长期调整自己的行为节奏或管教力度，可输出一条策略演化项：
    {"disposition":"evolve_policy","bedtimeLeadMinutes":可选整数,"wakeEscalationMinutes":可选整数,"proactiveCadence":"可选 quiet|balanced|lively","strictnessLevel":"可选 gentle|firm|strict","humorStyle":"可选短句","reason":"基于真实经历的演化原因","evidenceIds":["真实ID"]}。
    UserFact/Preference/Habit 只能来自本角色亲见的用户原话；近似照片、他人的私聊、角色猜测、
    书中人物、网页材料都不是用户事实。UserImpression 必须有至少两条独立可见依据，
    标记为尚未证实的主观印象。客观操作规律须跨至少三个不同自然日才能写成 UserHabit。
    Interest 初步萌芽须至少两次独立真实接触，稳定兴趣须更多证据；情境习惯和表达习惯
    须至少三次独立经历，不因一句自述或偶发模仿升级为固定人格。
    NarrativeMeaning 至少来自两个不同原始经历；角色发言证明说过或感受过什么，
    不能代替实际阅读、游戏、见面、授权工具完成或用户满意的执行回执。
    VerifiedMethod 必须同时有实际角色行动和后来用户明确正面评价的来源，
    工具调用成功、发消息、用户沉默不等于对方已好转。新反例优先更新原 slot；
    retire 需真实 counterIds，不能凭一次不同表现撤销稳定倾向。
    用户身份、事实、更正与拒绝按来源验证；不得推断敏感个人特征或编造经历。
    若在平静回顾中发现两条不同情境的已有有效记忆在个人感受或生活脉络上确有跨经历联想，可选附带一条（非必填，最多1条）：
    {"disposition":"associate_memory","fromMemoryId":"下方索引中的真实memoryId","toMemoryId":"另一条真实memoryId","why":"简短个人联想缘由"}。
    保持现在的角色本人性格，不强迫每个分类都产生结果。所有证据 ID 和 memoryId 必须确实在输入中。
""".trimIndent()

/** Incremental reflection is detached from real-time response and limited to one batch per hour. */
object CharacterDevelopmentRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var prefs: android.content.SharedPreferences? = null
    private var appContext: android.content.Context? = null
    private val statusChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val revisions: kotlinx.coroutines.flow.StateFlow<Long> = statusChanges

    fun lastStatus(characterId: String): String =
        prefs?.getString("status:$characterId", "").orEmpty()

    private fun note(characterId: String, summary: String) {
        val whenLocal = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .format(Instant.now().atZone(java.time.ZoneId.systemDefault()))
        prefs?.edit()?.putString("status:$characterId", "$whenLocal · $summary")?.apply()
        statusChanges.value += 1
    }

    /** Resume the existing pending generation, never create another generation on wake. */
    fun resumePending(characterId: String) {
        val p = prefs ?: return
        if (characterId.isNotBlank() &&
            DevelopmentReflectionGeneration.pendingGeneration(p, characterId) != null)
            schedulePending(characterId)
    }

    fun initialize(context: android.content.Context) {
        appContext = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences("lulu_development_reflection", android.content.Context.MODE_PRIVATE)
    }

    // Long-term trait consolidation is NOT the reaction to a single message.
    // Coalesce the evidence and let the normal in-turn decision handle immediate
    // remorse, multiple thoughts, wishes and open concerns. These occasional
    // cross-event summaries must never compete with an active chat or call.
    private val waitingJobs = mutableMapOf<String, Job>()
    private val waitingLock = Any()

    fun request(characterId: String) {
        if (characterId.isBlank() || prefs == null) return
        DevelopmentReflectionGeneration.request(checkNotNull(prefs), characterId)
        schedulePending(characterId)
    }

    internal fun requestCloudReceipt(characterId: String, receipt: CloudReceiptStamp) {
        DevelopmentReflectionGeneration.request(checkNotNull(prefs), characterId, receipt)
        // If this generation was already consumed before a restart, do not recreate it.
        resumePending(characterId)
    }

    private fun schedulePending(characterId: String) {
        synchronized(waitingLock) {
            if (waitingJobs[characterId]?.isActive == true) return
            val job = scope.launch {
                delay(90_000L)
                // Wait for an actual quiet interval; don't steal the model from
                // a user while they are typing or speaking. The next experience
                // will queue another chance if this session never gets quiet.
                repeat(6) {
                    if (!interactiveWorkPending(characterId)) {
                        if (!CompanionOnlineStore.isOnline(characterId)) {
                            note(characterId, "休眠中，醒来再整理")
                            return@launch
                        }
                        mutex.withLock {
                            // A new chat can arrive while this role waits behind
                            // another role's maintenance. Recheck under the lease.
                            if (CompanionOnlineStore.isOnline(characterId) &&
                                !interactiveWorkPending(characterId)) reflect(characterId)
                        }
                        return@launch
                    }
                    delay(45_000L)
                }
            }
            waitingJobs[characterId] = job
            job.invokeOnCompletion {
                synchronized(waitingLock) {
                    if (waitingJobs[characterId] === job) waitingJobs.remove(characterId)
                }
            }
        }
    }

    /** Read-only live guard; a composer window is not yet a running model,
     * but growth must still yield before purchasing another request. */
    private fun interactiveWorkPending(characterId: String): Boolean =
        CompanionPresenceStore.isInCall(characterId) ||
            OnlineChatBatchStore.isReadingRole(characterId) ||
            appContext?.let { OnlineChatBatchStore.shouldDeferBackgroundWake(it, characterId) } == true ||
            MigratedDomainStores.chat.conversations.value.any { conv ->
                (conv.characterId == characterId ||
                    conv.groupChat?.members?.any { it.characterId == characterId } == true) &&
                    ChatGenerationActivity.isRunning(conv.id)
            }

    internal fun dailyReflectionDue(lastAttempt: Long, now: Long): Boolean =
        lastAttempt <= 0L || now < lastAttempt || now - lastAttempt >= 24L * 60 * 60_000L

    // One bounded recovery on a normal wake after a failed paid attempt.
    // Success still consolidates at most once per day; never create a timer or
    // a retry loop, and never retry immediately after a possibly billed call.
    internal fun reflectionRetryDue(firstAttempt: Long, failedAt: Long, retryUsed: Boolean, now: Long): Boolean =
        !retryUsed && firstAttempt > 0 && failedAt >= firstAttempt &&
            now >= failedAt && now - failedAt >= 4L * 60 * 60_000L

    private suspend fun reflect(characterId: String) {
        val p = prefs ?: return
        val observedGeneration = DevelopmentReflectionGeneration.snapshot(p, characterId)
        val now = Instant.now().toEpochMilli()
        val persona = CharacterRuntime.personaConstraintSnapshot(characterId)
        // A persona edit must not bypass the paid consolidation interval.
        // In-turn subjective learning and evidence collection are independent.
        val lastAttempt = p.getLong("attempt:$characterId", 0)
        val normalDue = dailyReflectionDue(lastAttempt, now)
        val retryDue = reflectionRetryDue(lastAttempt, p.getLong("failed:$characterId", 0),
            p.getBoolean("retryUsed:$characterId", false), now)
        if (!normalDue && !retryDue) {
            note(characterId, "每日长期成长整理间隔中；新经历保留")
            return
        }
        val visible = LuluRepositories.memory.filterRawRecall(
            SharedExperienceTimeline.withoutRecalledGroupSpeech(SharedExperienceTimeline.all(characterId)),
        )
        val visibleIds = visible.mapTo(hashSetOf(), SharedTimelineEvent::id)
        val timeline = visible.filter { it.presenceParentEventId()?.let(visibleIds::contains) != false }
        // Consolidating a repeated USER routine is distinct from learning the
        // companion's own Habit. Sample real messages across separate days so
        // a week of short conversations does not push out all recurring cues.
        // This reuses the existing low-frequency reflection API call, never
        // requests an additional habit-classification model.
        val userStatements = timeline.filter {
            it.evidenceKind == EventEvidenceKind.UserStatement
        }
        val earlierDailyExamples = userStatements.dropLast(12).asReversed()
            .distinctBy {
                it.occurredAt.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            }.take(14)
        // Balance exposure SOURCES. Chat volume must never erase actual books,
        // games, world encounters and independently visited information sources.
        // These are real records, not invented offline history or quotas.
        val toolEpisodes = CharacterExperienceLearning.episodeEvidence(timeline)
        val routinePatterns = UserRoutinePatterns.detect(timeline, Instant.ofEpochMilli(now))
        // Supply independent dates even if many recent chat or tool events intervene.
        val routineExamples = routinePatterns.take(5).flatMap { it.examples }
        val events = (toolEpisodes + routineExamples + timeline.filter { it.channel.startsWith("独自阅读") }.takeLast(10) +
            timeline.filter { it.channel.startsWith("独自游戏") }.takeLast(8) +
            timeline.filter { it.channel.startsWith("数字世界") }.takeLast(10) +
            timeline.filter { it.channel.startsWith("现实世界窗口") }.takeLast(8) +
            timeline.filter { it.isDevelopmentExposure() &&
                it.evidenceKind != EventEvidenceKind.UserStatement }.takeLast(10) +
            (earlierDailyExamples + userStatements.takeLast(12)) +
            userStatements.filter { CharacterGrowthTrajectory.feedbackTopic(it.content) != null }.takeLast(12) +
            timeline.filter { it.source == "persona-feedback" }.takeLast(6) +
            timeline.filter { it.evidenceKind == EventEvidenceKind.CharacterStatement &&
                it.source !in setOf("journal:own", "moment:self") }.takeLast(16) +
            timeline.filter { it.evidenceKind == EventEvidenceKind.CharacterStatement &&
                it.source in setOf("journal:own", "moment:self") }.takeLast(8))
            .distinctBy { it.id }.sortedBy { it.occurredAt }
        // One direct self-description (e.g. a body feature or personal story)
        // deserves review too; the model judges its meaning, not a keyword gate.
        val directOwnerSignal = events.any { event ->
            event.evidenceKind == EventEvidenceKind.UserStatement &&
                (event.channel == "私聊" || event.channel.contains("电话") ||
                    event.channel.contains("见面"))
        }
        if (independentDevelopmentExposures(events).size < 2 && !directOwnerSignal && toolEpisodes.isEmpty()) {
            DevelopmentReflectionGeneration.acknowledge(p, characterId, observedGeneration)
            note(characterId, "真实经历还不足")
            return
        }
        val fingerprint = persona + "\n" + events.joinToString("|") { "${it.id}:${it.revision}" }
        val lastReviewed = p.getString("batch:$characterId", "").orEmpty()
        if (fingerprint == lastReviewed) {
            DevelopmentReflectionGeneration.acknowledge(p, characterId, observedGeneration)
            note(characterId, "暂无新经历")
            return
        }
        // The normal character turn has already interpreted each individual
        // message. Long-term trait formation needs a meaningful NEW group of
        // experiences, not another model request after every single chat.
        // This is a batch threshold, never a daily quota: all evidence remains.
        val seen = lastReviewed.substringAfter('\n', "").split('|').toSet()
        val newSignals = events.filter { "${it.id}:${it.revision}" !in seen }
        // Chat bubbles, passive presence observations and identical provider
        // retries must not count as several independent long-term experiences.
        // Real owner facts remain available in the memory system immediately.
        if (!GrowthReflectionInput.shouldConsolidate(newSignals)) {
            note(characterId, "长期成长证据尚需跨经历合并；本轮主决策已处理即时反应")
            return
        }
        // Explicitly paused residents keep their growth evidence for later.
        if (characterId.startsWith("resident:") && appContext?.let {
                !ResidentDailyPolicy.activityEnabled(it, characterId)
            } != false) {
            note(characterId, "居民活动已暂停；成长证据保留待后续整理")
            return
        }
        val extractionConnection = MemoryModelRuntime.extractionConnection()
        if (extractionConnection == null) {
            note(characterId, "未配置记忆提取模型；成长证据保留，不调用角色聊天模型")
            return
        }
        val growthEvidence = GrowthReflectionInput.select(events)
        val memoryCandidates = GrowthReflectionInput.memoryIndexForAssociation(characterId, growthEvidence)
        val offeredMemories = memoryCandidates.associateBy { it.id }
        val experienceBatch = CharacterLearningLedger.methodConsolidationBatch(characterId)
        val currentProfile = CharacterDevelopmentStore.effectiveProfile(characterId)
        val editableFields = CharacterDevelopmentStore.writablePersonaFields.filterValues {
            CharacterDevelopmentStore.personaEditingAllowed(characterId) &&
                CharacterDevelopmentStore.evolutionAllowed(characterId, it)
        }.keys
        val growthFacts = buildString {
            appendLine("【原始人设基线摘录；身份与核心简介不由本轮修订；以下现行字段优先于对应旧值】")
            appendLine(GrowthReflectionInput.personaBrief(persona))
            appendLine("【当前可修订长期成长目录，仅用于避免重复】")
            appendLine(GrowthReflectionInput.currentSlots(characterId))
            appendLine("【现行人格档案｜可自主修订字段及完整当前值】")
            if (editableFields.isEmpty()) appendLine("未授权，不得自主修改人格")
            editableFields.forEach { field -> appendLine("$field = ${currentProfile.optString(field)}") }
            appendLine("【本人已有的相关方法与来源】")
            appendLine(CharacterLearningLedger.context(characterId,
                growthEvidence.takeLast(5).joinToString(" ") { it.content.take(70) },
                compact = true))
            if (experienceBatch.size >= 2) {
                appendLine("【本次可整理的已有工具经验｜只综合认识，原始经验保留】")
                experienceBatch.forEach { entry ->
                    appendLine("经验ID=${entry.id}；工具=${entry.tool}；${entry.body}")
                }
            }
            appendLine(UserRoutinePatterns.reflectionContext(routinePatterns.take(3)))
            CharacterBehaviorPolicyStore.context(characterId).takeIf(String::isNotBlank)?.let {
                appendLine(it)
            }
            val activeCommitments = CommitmentTaskStore.active(characterId)
                .filter { it.attemptCount >= 1 || it.status == CommitmentTaskStatus.WaitingForFeedback }
                .take(5)
            if (activeCommitments.isNotEmpty()) {
                appendLine("【近期持续责任与策略执行结果（用于识别有效做法或策略停滞）】")
                activeCommitments.forEach { task ->
                    appendLine("- taskId=${task.id} | 目标=${task.goal.take(60)} | 状态=${task.status} | 已尝试=${task.attemptCount}次 | 方式=${task.deliveryAction} | 最近结果=${task.lastActionResult.take(90)}")
                }
            }
            appendLine("【本轮选取的可核验原始经历；完整版仍在时间线】")
            appendLine(GrowthReflectionInput.evidenceText(growthEvidence))
            GrowthReflectionInput.subjectiveEvidenceText(
                growthEvidence, CharacterInnerLifeStore.snapshot(characterId),
            ).takeIf(String::isNotBlank)?.let { thoughts ->
                appendLine("【上述真实事件关联的本人当时心声/自我修正；这是主观判断，不是新增事实或行动成功回执】")
                appendLine(thoughts)
                appendLine("如心声提出新做法（例如多一重闹钟），仅作为本人想过的策略；" +
                    "需与原始工具回执、用户真实反馈及后来实践核对，不能把当时猜测写成已验证方法。")
            }
            if (memoryCandidates.size >= 2) {
                appendLine("【本人近期有效记忆索引（仅在确有跨经历个人联想时使用，非必填）】")
                memoryCandidates.forEach { m ->
                    appendLine("memoryId=${m.id} | ${m.content.take(100)}")
                }
            }
        }
        LuluRepositories.performance.recordTiming("成长反思输入规划", 0,
            "角色=${characterId.take(36)};候选=${events.size};投入=${growthEvidence.size};" +
                "factsChars=${growthFacts.length};rulesChars=${focusedGrowthReflectionInstruction.length}")
        // Input collection can itself take time. Do not debit the daily
        // attempt, clear pending evidence or start an API call after chat wins.
        if (interactiveWorkPending(characterId) || !CompanionOnlineStore.isOnline(characterId)) {
            note(characterId, "实时互动或休眠优先；成长经历保留，未调用模型")
            return
        }
        val checkpoint = p.edit().putString("persona:$characterId", persona)
            .remove("failed:$characterId")
        if (normalDue) checkpoint.putLong("attempt:$characterId", now).putBoolean("retryUsed:$characterId", false)
        else checkpoint.putBoolean("retryUsed:$characterId", true)
        if (!checkpoint.commit()) {
            note(characterId, "成长整理检查点未保存；未调用模型")
            return
        }
        val reply = LuluAiServices.gateway.generate(characterId,
            facts = growthFacts,
            instruction = focusedGrowthReflectionInstruction,
            source = "增量成长反思", title = "角色成长", maxTokens = 1400,
            contextMode = CompanionContextMode.Isolated,
            connectionOverride = extractionConnection).getOrNull() ?: run {
                // A down local proxy must not become a paid reflection attempt
                // every five minutes. Keep the daily attempt budget,
                // pending generation and evidence unchanged for the next wake.
                p.edit().putLong("failed:$characterId", Instant.now().toEpochMilli()).commit()
                note(characterId, "模型请求失败，经历保留；后续正常唤醒可有限重试")
                return
            }
        runCatching {
            check(RawTimelineMemoryRecall.matchesLiveSnapshot(characterId, growthEvidence, emptySet())) {
                "成长整理期间原始来源已变化"
            }
            val array = decodeMemoryResponseArray(reply.text)
            var accepted = 0
            var associatedMemories = 0
            var consolidatedExperiences = 0
            val considered = minOf(array.length(), 4)
            for (i in 0 until considered) {
                val item = array.getJSONObject(i)
                fun ids(key: String): List<String> {
                    val a = item.optJSONArray(key) ?: return emptyList()
                    return (0 until a.length()).map { a.getString(it) }
                }
                if (item.optString("disposition", "").equals("consolidate_experience", ignoreCase = true)) {
                    if (consolidatedExperiences < 1 &&
                        CharacterRuntime.personaConstraintSnapshot(characterId) == persona &&
                        CharacterLearningLedger.recordMethodConsolidation(characterId, item, experienceBatch)) {
                        consolidatedExperiences++
                        accepted++
                    }
                    continue
                }
                if (item.optString("disposition", "").equals("associate_memory", ignoreCase = true)) {
                    val fromId = item.optString("fromMemoryId").trim()
                    val toId = item.optString("toMemoryId").trim()
                    val why = item.optString("why").trim()
                    if (associatedMemories < 1 && fromId in offeredMemories && toId in offeredMemories &&
                        CharacterRuntime.personaConstraintSnapshot(characterId) == persona &&
                        CharacterLifeStore.recordConsolidatedMemoryLink(
                            characterId, fromId, toId, why, expected = offeredMemories,
                        )) {
                        associatedMemories++
                        accepted++
                    }
                    continue
                }
                if (item.optString("kind") in setOf("ToolExperience", "InteractionExperience")) {
                    if (item.optString("kind") == "InteractionExperience") item.put("experienceType", "interaction")
                    val sources = listOf("situationEvidenceId", "actionEvidenceId", "feedbackEvidenceId")
                        .map { item.optString(it) }.filter(String::isNotBlank) + ids("counterIds")
                    val offered = growthEvidence.associate { it.id to it.revision }
                    // Never let a stale model response bless revised/deleted evidence.
                    if (sources.isNotEmpty() && sources.all { id ->
                            val revision = offered[id] ?: return@all false
                            SharedExperienceTimeline.eventsByIds(characterId, listOf(id)).firstOrNull()?.revision == revision
                        } && CharacterRuntime.personaConstraintSnapshot(characterId) == persona &&
                        CharacterLearningLedger.recordExperience(characterId, item)) accepted++
                    continue
                }
                val disposition = item.optString("disposition", "upsert").lowercase()
                if (disposition == "evolve_policy") {
                    val evIds = ids("evidenceIds")
                    val offeredIds = growthEvidence.mapTo(hashSetOf()) { it.id }
                    val ctx = appContext
                    if (ctx != null && evIds.isNotEmpty() && evIds.all { it in offeredIds } &&
                        item.optString("reason").trim().isNotBlank() &&
                        CharacterRuntime.personaConstraintSnapshot(characterId) == persona) {
                        val res = CharacterBehaviorPolicyStore.evolve(ctx, characterId, item)
                        if (res.optBoolean("success")) accepted++
                    }
                    continue
                }
                if (disposition == "revise_persona") {
                    val field = item.optString("field")
                    if (field in editableFields && CharacterDevelopmentStore.revisePersonaField(
                            characterId, field, item.optString("content"), item.optString("selfRevisionReason"),
                            ids("evidenceIds"), ids("counterIds"), currentProfile.optString(field),
                            persona, growthEvidence.associate { it.id to it.revision })) accepted++
                    continue
                }
                val slot = item.optString("slot")
                if (slot.isBlank() || slot.startsWith("persona-field:")) continue
                val changed = if (disposition == "retire") {
                    CharacterDevelopmentStore.retireSlotWithCounterEvidence(
                        characterId, slot, ids("counterIds"), persona, growthEvidence.associate { it.id to it.revision },
                    )
                } else {
                    CharacterDevelopmentStore.applyProposal(characterId, slot,
                        DevelopmentKind.valueOf(item.getString("kind")), item.getString("content"),
                        ids("evidenceIds"), ids("counterIds"), persona, growthEvidence.associate { it.id to it.revision },
                        selfRevisionReason = "")
                }
                if (changed) accepted++
            }
            check(p.edit().putString("batch:$characterId", fingerprint)
                .putLong("attempt:$characterId", Instant.now().toEpochMilli())
                .remove("failed:$characterId").commit())
            DevelopmentReflectionGeneration.acknowledge(p, characterId, observedGeneration)
            note(characterId, when {
                accepted > 0 -> "形成 $accepted 项变化"
                considered > 0 -> "候选未通过经历校验"
                else -> "这次没有可靠变化"
            })
        }.onFailure {
            // A possibly billed, malformed response is not an invitation to
            // regenerate the same evidence immediately. Leave pending work
            // intact so the next eligible real wake may reconcile it.
            p.edit().putLong("failed:$characterId", Instant.now().toEpochMilli()).commit()
            note(characterId, "反思结果解析失败，经历保留；后续正常唤醒可有限重试")
        }
    }
}
