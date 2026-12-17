package com.jiacimu.lulu.data

import com.jiacimu.lulu.core.LexiconEntry
import com.jiacimu.lulu.qqChatImageContextText
import com.jiacimu.lulu.core.LexiconSection

internal object MemoryWorkingSet {
    /** Recall into a real voice group is not a new grant. Keep the source event
     * and any private image untouched; only the in-flight projection is bounded. */
    fun groupScreenView(memory: UnifiedMemoryContext, role: String, request: String): UnifiedMemoryContext {
        val suffix = ":group:$role"
        fun candidate(event: SharedTimelineEvent): Boolean =
            event.characterId == role && event.source == "tool-router" &&
                event.evidenceKind == EventEvidenceKind.ToolResult &&
                event.taskId.startsWith("reply-") && event.taskId.endsWith(suffix) &&
                event.id == "tool-$role-${event.taskId}"
        if (memory.sourceEvents.none(::candidate) && memory.recentEvents.none(::candidate) &&
            memory.recentTurns.none { it.events.any(::candidate) }) return memory
        fun view(event: SharedTimelineEvent): SharedTimelineEvent {
            if (!candidate(event)) return event
            val row = runCatching { org.json.JSONObject(event.content) }.getOrNull() ?: return event
            if (row.optString("characterId") != role || row.optString("requestId") != event.taskId) return event
            if (event.taskId != request) {
                // A different sentence or another call: require the router's original,
                // versioned group cause. Text similarity, room labels and timing are not proof.
                val cause = row.optString("causeEvidenceId")
                if (cause.length <= suffix.length || !cause.endsWith(suffix) ||
                    row.optLong("causeEvidenceRevision") <= 0L || event.taskId != "reply-$cause") return event
            }
            val tool = row.optString("tool")
            if (tool !in setOf("capture_screen", "read_screen", "phone_ui")) return event
            val fingerprint = row.optString("fingerprint")
            if (!fingerprint.startsWith("$tool:")) return event
            val args = runCatching { org.json.JSONObject(fingerprint.substringAfter(':')) }.getOrNull() ?: return event
            if (!args.optBoolean("_handoffToRole") || args.optBoolean("saveToAlbum") ||
                (tool == "phone_ui" && args.optString("action") != "inspect")) return event
            val result = runCatching { org.json.JSONObject(row.optString("result")) }.getOrNull() ?: return event
            val sent = result.optBoolean("sentToChat")
            if (!result.optBoolean("success") || result.optString("status") != "observed" ||
                result.optString("mode") == "independent_virtual_display" ||
                (tool == "phone_ui" && result.optString("mode") != "foreground_accessibility") ||
                (!sent && !result.optBoolean("framePendingModel"))) return event
            val delivered = sent && result.optString("conversationId").isNotBlank() &&
                result.optString("evidenceId").isNotBlank()
            val facts = org.json.JSONObject().put("tool", tool).put("status", "observed")
                .put("summary", if (delivered) "历史主屏截图已发到主人私聊；这不是在群内分享画面"
                    else "历史主屏取帧已执行；仅凭回执不能证明已看到画面")
            for (key in listOf("capturedAt", "screenRecordSaved", "screenRecordId")) {
                if (result.has(key)) facts.put(key, result.get(key))
            }
            if (delivered) for (key in listOf("sentToChat", "conversationId", "evidenceId", "deliveredMessageIds")) {
                if (result.has(key)) facts.put(key, result.get(key))
            }
            return event.copy(content = "【历史主屏回执摘要】$facts")
        }
        return memory.copy(sourceEvents = memory.sourceEvents.map(::view),
            recentEvents = memory.recentEvents.map(::view),
            recentTurns = memory.recentTurns.map { it.copy(events = it.events.map(::view)) })
    }

    const val RECENT = "近期原始时间线（新原话优先；旧理解不得覆盖本轮纠正）："
    const val EVIDENCE = "召回的原始依据（按证据类型理解）："
    const val SUMMARY = "往事与当前理解（摘要仅供联想，以原始依据为准；历史主观/情绪指过去的个人表达，不代表此刻状态或已执行结果）：" 
    const val OWNER = "关于主人的记忆认识（按话题召回，旧印象不覆盖新原话）："
    const val LEXICON = "生活记录（日记和收藏只证明写作或收藏；旧版挂心笔记非当前挂心、用户现状或行动指令；生活近况不代表每日习惯，新旧事实与时间明确才比较，不臆测结果）："

    /** Boundaries come from actual selections, not newlines or marker-like text in a quote. */
    fun rankedEvidence(working: MemoryWorkingSelection?): List<String> =
        working?.selected?.mapNotNull { id ->
            working.selectedFragments[id]?.takeIf { it.first == EVIDENCE }?.second
        }.orEmpty()

    fun assemble(context: UnifiedMemoryContext, lexicon: List<LexiconEntry>,
                 auxiliary: List<Pair<String, String>>, budget: PromptContextBudget,
                 coreSection: String,
                 ownerKnowledge: List<DevelopmentRecord> = emptyList(),
                 growth: List<DevelopmentRecord> = emptyList(),
                 dialogueEvidenceIds: Set<String> = emptySet(),
                 chronologicalOutput: Boolean = false,
                 alreadyPresentedOriginalIds: Set<String> = emptySet()): MemoryWorkingSelection {
        // Old callers may supply only a single-role lexicon with an empty
        // UnifiedMemoryContext. Preserve that path, but never merge diary
        // entries from two characters when no owner was selected.
        val lexiconOwners = lexicon.map { it.characterId }.filter(String::isNotBlank).distinct()
        val owner = context.effectiveOwner.ifBlank {
            lexiconOwners.singleOrNull().orEmpty()
        }
        // The owner-selected recent N semantic turns are a complete transcript,
        // not ranked memory candidates. They must not compete with the 33k
        // recall/inner-state working set or inherit its per-section character cap.
        val deliveredEventIds = dialogueEvidenceIds.toMutableSet()
        val completeRecent = context.ownedRecentTurns.mapNotNull { original ->
            val remainingEvents = original.events.filterNot { event ->
                (event.id in alreadyPresentedOriginalIds && event.source == "message" &&
                    (event.channel == "私聊" || event.channel == "电话")) ||
                    (original.kind == RecentSemanticTimeline.Kind.SPEECH && event.source == "message" &&
                        event.channel == "私聊" && event.id in dialogueEvidenceIds)
            }
            if (remainingEvents.isEmpty()) return@mapNotNull null
            val turn = if (remainingEvents.size == original.events.size) original
                else original.copy(events = remainingEvents)
            val rendered = when {
                turn.kind == RecentSemanticTimeline.Kind.SPEECH ->
                    // Keep all real spoken dialogue 100% verbatim; only fold oversized
                    // attached non-message receipts/presence notes while retaining their outcome.
                    RecentSemanticTimeline.renderSpeechCompactReceipts(turn,
                        onComplete = { deliveredEventIds.add(it) },
                        compactToolReceipts = !budget.precise && !historicalMemoryQuery(context.retrievalFocus))
                budget.precise ->
                    // Retain opening + final verified outcome + focus-matched spans without
                    // dumping unbounded multi-KB raw tool/web receipts into every turn.
                    RecentSemanticTimeline.render(turn, budget = 1_100, focus = context.retrievalFocus,
                        onComplete = { deliveredEventIds.add(it) })
                else ->
                    // Keep non-speech tool/world/background experience logs compact with their
                    // verified final outcome intact so follow-up self-checks are rarely needed.
                    RecentSemanticTimeline.render(turn, budget = 480, focus = context.retrievalFocus,
                        onComplete = { deliveredEventIds.add(it) },
                        compactToolReceipts = !historicalMemoryQuery(context.retrievalFocus))
            }
            rendered.takeIf(String::isNotBlank)?.let {
                (if (turn.events.size == 1) "recent:${turn.events.single().id}"
                else "recent-turn:${turn.key}") to it
            }
        }
        val candidates = buildList<MemoryPromptCandidate> {
            // Full-mode gateways render this working set rather than the
            // standalone memorySection. Deliver the SAME recall guidance here,
            // within the existing budget and injection audit.
            context.recallUseGuidance.takeIf(String::isNotBlank)?.let { guidance ->
                add(MemoryPromptCandidate("recall-use-guidance", "回忆与当前对话：", guidance, 900))
            }
            val episodeHints = NarrativeEvidenceChain.annotations(
                context.ownedRecentEvents + context.ownedSourceEvents)
            // A short source is one intact span, not an unranked one. Compare only
            // its original words, never the generated speaker/provenance labels.
            val focusTerms by lazy(LazyThreadSafetyMode.NONE) {
                memorySearchTerms(context.retrievalFocus.take(2_000))
            }
            var strongestSource = -1
            fun evidence(event: SharedTimelineEvent, recent: Boolean) {
                val content = event.evidenceContent
                val section = if (recent) RECENT else EVIDENCE
                val basePriority = if (recent) 950 else 800
                val identity = (if (recent) "recent:" else "event:") + event.id
                val receiptProjection = if (!recent && !budget.precise &&
                    !historicalMemoryQuery(context.retrievalFocus))
                    MemoryEvidenceSelection.historicalReceiptProjection(event) else null
                if (receiptProjection != null) {
                    val words = MemorySearchTermCache.eventTerms(event)
                    val relevance = if (words.size < focusTerms.size) words.count(focusTerms::contains)
                        else focusTerms.count(words::contains)
                    add(MemoryPromptCandidate(
                        "$identity@${event.revision}:receipt-projection", section,
                        "- [" + memoryLocalTime(event.occurredAt) + "] [" + event.channel + "] [" +
                            event.evidenceKind + "] eventId=" + event.id + "@" + event.revision +
                            " " + event.speaker + episodeHints[event.id].orEmpty() + "：" + receiptProjection,
                        basePriority + relevance.coerceAtMost(12) * 8 + 4,
                        payload = receiptProjection, sources = setOf(event.id),
                        originalEvidence = false, occurredAt = event.occurredAt,
                    ))
                    if (relevance > 0 && (strongestSource < 0 || last().priority > get(strongestSource).priority))
                        strongestSource = lastIndex
                    return
                }
                OriginalEvidenceSpans.ranked(content, context.retrievalFocus).forEach { span ->
                    val complete = span.start == 0 && span.endExclusive == content.length
                    val relevance = if (complete && focusTerms.isNotEmpty()) {
                        val words = MemorySearchTermCache.eventTerms(event)
                        if (words.size < focusTerms.size) words.count(focusTerms::contains)
                        else focusTerms.count(words::contains)
                    } else span.relevance
                    val range = if (complete) "" else "【原文片段字符" +
                        (span.start + 1) + "-" + span.endExclusive + "/" + content.length +
                        "；其余未注入，不能把不同片段视为连续原话】"
                    add(MemoryPromptCandidate(
                        if (complete) identity else identity + "@" + event.revision +
                            ":" + span.start + "-" + span.endExclusive,
                        section,
                        "- [" + memoryLocalTime(event.occurredAt) + "] [" + event.channel + "] [" +
                            event.evidenceKind + "] eventId=" + event.id + "@" + event.revision +
                            " " + event.speaker + episodeHints[event.id].orEmpty() + "：" +
                            range + span.text,
                        basePriority + relevance.coerceAtMost(12) * 8 +
                            if (span.start == 0) 4 else 0,
                        payload = span.text, sources = setOf(event.id),
                        originalEvidence = complete, occurredAt = event.occurredAt,
                    ))
                    if (!recent && relevance > 0 &&
                        (strongestSource < 0 || last().priority > get(strongestSource).priority))
                        strongestSource = lastIndex
                }
            }
            // A recent activity preview may omit or truncate a recalled source.
            // Suppress recall only when the request already carries the full event.
            // Phone text repeats raw transcript events only. Do not treat that
            // as delivery of separate interpreted owner knowledge or summaries.
            val offeredEventIds = (deliveredEventIds + alreadyPresentedOriginalIds).toMutableSet()
            context.ownedSourceEvents.forEach { event ->
                if (offeredEventIds.add(event.id)) evidence(event, false)
            }
            // One best literal hit competes at the first auxiliary tier. Stable ties
            // keep guidance first, then the source, then optional interpretation.
            // All ordinary quotas (including a disabled evidence channel) still apply.
            if (strongestSource >= 0) {
                this[strongestSource] = get(strongestSource).copy(priority = 900)
            }
            addAll(MemoryWorkingSetPolicy.auxiliaryCandidates(auxiliary))
            context.ownedMemories.forEach { memory ->
                val excerpt = context.matchedExcerpts[memory.id] ?: memory.content
                add(MemoryPromptCandidate("memory:${memory.id}", SUMMARY,
                    "- [${memoryLocalTime(memory.occurredAt ?: memory.createdAt)}] [${memory.perspective.label}；${CharacterAssociativeRecall.memoryLane(memory).label}] memoryId=${memory.id} ${MemoryValidityStore.historicalLabel(memory.id)}$excerpt" +
                        if (memory.perspective == com.jiacimu.lulu.core.MemoryPerspective.Subjective || memory.kind == com.jiacimu.lulu.core.MemoryKind.Emotion) "（历史主观/情绪）" else "",
                    650, payload = excerpt, sources = memory.sourceIds().toSet(),
                    derivedSummary = memory.kind != com.jiacimu.lulu.core.MemoryKind.Emotion &&
                        !memory.slot.startsWith("周期归纳:"), occurredAt = memory.occurredAt ?: memory.createdAt))
            }
            // Owner facts, likes and habits are MEMORY recall, not the character\'s
            // self-development or an always-on personality appendix. The gateway
            // selects a small, evidence-checked, role-owned candidate set; only
            // entries fitting the SAME historical working-set budget are sent.
            ownerKnowledge.filter { record ->
                owner.isNotBlank() && record.characterId == owner &&
                    record.kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit,
                        DevelopmentKind.UserFact, DevelopmentKind.UserImpression) &&
                    !(record.evidence.isNotEmpty() && record.evidence.keys.all(deliveredEventIds::contains))
            }.forEach { record ->
                val scope = if (record.kind == DevelopmentKind.UserImpression)
                    "过去未证实的印象，不当成事实" else "有原话或可核验依据的过往认识"
                add(MemoryPromptCandidate("owner:${record.id}", OWNER,
                    "- [${record.kind.label}；$scope；${record.createdAt}] ${record.content}",
                    690, payload = record.content, sources = record.evidence.keys,
                    derivedSummary = true, occurredAt = record.createdAt))
            }
            growth.filter { owner.isNotBlank() && it.characterId == owner && !it.kind.isOwnerKnowledge && it.personaField.isBlank() }
                .forEachIndexed { index, record ->
                    add(MemoryPromptCandidate("growth:${record.id}", "由往事形成的个人理解",
                        "- [${record.createdAt}；${record.kind.label}；${record.maturity}] ${record.content}",
                        680 - index, payload = record.content, sources = record.evidence.keys, occurredAt = record.createdAt))
                }
            lexicon.filter { owner.isNotBlank() && it.characterId == owner }
                .forEachIndexed { index, entry ->
                if (entry.section == LexiconSection.Concern) {
                    add(MemoryPromptCandidate("lexicon:${entry.id}", LEXICON,
                        "- [旧版关心笔记/历史参考] ${entry.title}：${entry.content}",
                        360 - index.coerceAtMost(80), payload = entry.content,
                        sources = entry.sourceEventIds.toSet(), derivedSummary = true))
                    return@forEachIndexed
                }
                val subjective = entry.section in setOf(LexiconSection.Diary, LexiconSection.Favorite)
                // The lexicon retains the exact image attachment for visual playback,
                // while a character's model receives its meaning, not its base64 transport token.
                val readableContent = if (entry.section == LexiconSection.Favorite) {
                    val imageContext = qqChatImageContextText(entry.content)
                    if (imageContext != null) {
                        val reason = entry.content.substringAfter("\n\n收藏理由：", "").take(180)
                        imageContext + if (reason.isNotBlank()) "\n收藏理由：" + reason else ""
                    } else if (entry.content.contains("⟪CHAT_IMAGE:")) {
                        "[收藏的聊天图片，媒体信息不完整]"
                    } else entry.content
                } else entry.content
                add(MemoryPromptCandidate("lexicon:${entry.id}", LEXICON,
                    if (entry.section == LexiconSection.Life)
                        "- [真实生活近况/收录于${entry.updatedAt}] ${entry.title} [${entry.status}] entryId=${entry.id}：${entry.content}"
                    else "- ${entry.section}/${entry.title} [${entry.status}] entryId=${entry.id}：${readableContent}",
                    740 - index.coerceAtMost(80),
                    payload = readableContent, sources = entry.sourceEventIds.toSet(), derivedSummary = !subjective))
            }
        }
        // Core memories and live commitment facts have their own unbounded,
        // authoritative gateway sections. Their bytes must not consume or
        // eliminate this separately ranked bounded historical recall allowance.
        // coreSection remains a caller input for compatibility; do not duplicate
        // the same facts inside the candidates or count them a second time.
        val result = MemoryWorkingSetPolicy.select(candidates, budget.workingSetCharacters, 0,
            mapOf(EVIDENCE to (if (budget.precise) budget.evidenceCharacters else minOf(4_500, budget.evidenceCharacters)),
                SUMMARY to budget.memoryCharacters, LEXICON to budget.lexiconCharacters),
            // Targets reserve variety first; spare room then accommodates the
            // most relevant remaining original evidence or lived memories.
            borrowUnusedSectionBudget = true,
            nonBorrowableSections = emptySet(), chronologicalOutput = chronologicalOutput)
        // This separate protected transcript is on top of the bounded memory
        // family. Do not mark any excerpt as delivered unless the final HTTP
        // system sections actually contained the complete turn.
        val knownDialogue = context.ownedRecentTurns.asSequence()
            .filter { it.kind == RecentSemanticTimeline.Kind.SPEECH }
            .flatMap { it.events.asSequence() }
            .filter { it.source == "message" && it.channel == "私聊" &&
                it.evidenceKind == EventEvidenceKind.UserStatement && it.id in dialogueEvidenceIds }
            .distinctBy { it.id }.sortedByDescending { it.occurredAt }.take(5).toList().asReversed()
        if (completeRecent.isEmpty() && knownDialogue.isEmpty()) return result
        val recentSection = RECENT + "\n" +
            "【主人设置的最近语义轮次｜保留对话原话，活动回执可展示片段】\n" +
            completeRecent.joinToString("\n\n") { it.second } +
            if (knownDialogue.isEmpty()) "" else knownDialogue.joinToString(
                prefix = "\n\n【私聊原话已随对话发送；以下仅为原文索引】\n", separator = "\n",
            ) { "eventId=${it.id}@${it.revision}；${it.occurredAt}；${it.speaker}" }
        return result.copy(
            sections = linkedMapOf(RECENT to recentSection).apply { putAll(result.sections) },
            selected = completeRecent.map { it.first } + result.selected,
            selectedFragments = completeRecent.associate { (id, rendered) ->
                id to (RECENT to rendered)
            } + result.selectedFragments,
        )
    }
}
