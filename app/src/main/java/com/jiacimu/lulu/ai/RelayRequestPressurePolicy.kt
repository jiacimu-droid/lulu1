package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.CharacterLifeSelfReview
import com.jiacimu.lulu.data.CompanionActionRuntime
import com.jiacimu.lulu.data.MemoryWorkingSet
import com.jiacimu.lulu.data.UserDevicePerception

/** Projects optional context for measured local ACP limits or confirmed relay
 * request pressure. The actor and persisted records retain their authority. */
internal object RelayRequestPressurePolicy {
    private const val BACKGROUND = "后台主动感知"

    fun isMemoryGuard(status: Int, message: String): Boolean =
        status == 503 && (
            message.contains("请求体内存保护") ||
            (message.contains("Relay", ignoreCase = true) &&
                (message.contains("memory", ignoreCase = true) ||
                    message.contains("request body", ignoreCase = true))) ||
            (message.contains("request body", ignoreCase = true) &&
                message.contains("memory", ignoreCase = true))
        )

    fun canRecover(source: String): Boolean = source == BACKGROUND

    fun isLocalAcp(baseUrl: String, model: String): Boolean =
        LocalModelRequestScheduler.laneKey(baseUrl) == "loopback:8765" &&
            (model == "agy-default" || model.startsWith("gemini-", ignoreCase = true))

    fun compactBackgroundBridge(source: String, localAcp: Boolean, fullActor: Boolean): Boolean =
        source == BACKGROUND && localAcp && fullActor

    fun spentLocalAcpPreparationReceipt(localAcp: Boolean, status: Int, providerCode: String): String? =
        if (localAcp && status == 502 && providerCode == "local_acp_preparation_unacknowledged")
            "反重力预加载已结束，但没有确认首段上下文；未发正式回复，也没有自动重发。原始消息和记忆未删除。"
        else null

    fun isLocalPromptLimit(providerCode: String): Boolean = providerCode == "local_acp_prompt_too_large"

    fun canRecoverLocalPromptLimit(localAcp: Boolean, providerCode: String): Boolean =
        localAcp && isLocalPromptLimit(providerCode)

    /** Covers live local ACP chat turns as well as background perception so single-turn
     * replies stay fast and avoid 413 rejections without touching persona, core memories,
     * responsibilities, tools, or current user input. */
    fun shouldCompactLocalAcpRequest(source: String, payloadBytes: Int, localAcp: Boolean,
                                     fullActor: Boolean): Boolean =
        localAcp && fullActor && source != "电话回复" && payloadBytes > LOCAL_ACP_LIVE_TEXT_TARGET_BYTES

    fun compactLiveReply(baseUrl: String, model: String, hasActualPrivateTurn: Boolean,
                         receiptContinuation: Boolean): Boolean =
        hasActualPrivateTurn && !receiptContinuation && isLocalAcp(baseUrl, model)

    fun localAcpTextBytes(system: String, user: String, history: List<ModelConversationMessage>): Int =
        payloadBytes(system, user, history, emptyList())

    fun rejectLocalAcpDiagnostic(text: String) {
        val marker = Regex("""(?i)<truncated\s+\d+\s+bytes>""")
        val diagnostic = Regex("""(?i)无法完成(?:该请求|回答)|无法(?:回答|处理)|输入(?:内容|文本)?[^\n]{0,35}(?:截断|缺失)|系统消息[^\n]{0,35}截断|(?:input|prompt|context|user request)[^\n]{0,60}truncat|provide[^\n]{0,50}(?:complete|untruncated)""")
        check(!marker.containsMatchIn(text) || !diagnostic.containsMatchIn(text)) {
            "本地 CLI 输入被截断；本次角色回复未采用，原始消息仍保留"
        }
    }

    /** Count UTF-8 bytes rather than characters; Chinese and base64 are not interchangeable. */
    fun payloadBytes(system: String, currentUser: String,
                     history: List<ModelConversationMessage>,
                     imageDataUrls: List<String>): Int {
        val parts = sequenceOf(system, currentUser) +
            history.asSequence().map { it.content } + imageDataUrls.asSequence()
        return parts.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** An ordinary relay needs an explicit 503 before a compact retry.
     * The known local ACP path can budget optional background before sending. */
    fun shouldCompactBeforeSend(source: String, payloadBytes: Int, compactBackgroundBridge: Boolean = false): Boolean =
        compactBackgroundBridge && source == BACKGROUND && payloadBytes > LOCAL_ACP_LIVE_TEXT_TARGET_BYTES

    /**
     * These aren't local-memory quotas. A relay failure may justify omitting
     * older secondary context from ONE outgoing request, but not corrupting
     * role identity, established relationships, commitments, or the tool rules.
     */
    private val protected = setOf(
        "统一人物协议", "不随现场变化的证据规则", "权威现实时钟", "固定任务规则", "任务规则/工具协议", "本轮任务指令", "本轮头像观察说明",
        "本轮表达证据", "尾部人格语感锚点", "角色身份", "角色人设", "当前人物关系",
        "用户资料",
        "核心记忆", "未完成责任", MemoryWorkingSet.RECENT, "全局世界书",
        "当前状态", "跨场景连续性锚点", "成长与持续动机",
        "本人可见的社交与数字世界现场",
        "当前真实游戏能力", "角色视频能力和通话实况",
        "当前数字人物与QQ好友权威登记",
        "角色世界书/设计书", "数字世界权威状态",
        "全局世界书/TOP", "角色世界书/TOP",
        "全局世界书/NORMAL", "角色世界书/NORMAL",
        "全局世界书/BOTTOM", "角色世界书/BOTTOM",
    )

    private fun limit(label: String): Int = when (label) {
        "本轮背景依据" -> 14_000
        "跨场景连续性锚点", "成长与持续动机", "当前状态" -> 4_000
        "近期原始时间线（新原话优先；旧理解不得覆盖本轮纠正）：" -> 6_000
        else -> 3_000
    }

    private const val OMITTED =
        "【本轮 Relay 请求压力保护：其他较早材料暂未提供，原始记录仍在手机】"

    /** Working-set evidence arrives in rank order, not in timeline order. Use
     * only exact whole records already in this request, including on a second
     * ACP reduction. Legacy unranked timelines keep their newest-first suffix. */
    private fun excerptEvidence(text: String, allowed: Int, ranked: List<String>): String {
        if (text.length <= allowed) return text
        val header = MemoryWorkingSet.EVIDENCE
        if (ranked.isEmpty() || !text.startsWith("$header\n"))
            return excerptWholeLines(text, allowed, mostRecentFirst = true)
        val omitted = "\n【本轮 Relay 请求压力保护：其余证据暂未提供，原始记录仍在手机】"
        val limit = minOf(allowed - omitted.length, text.length - omitted.toByteArray().size)
        var cursor = header.length
        var keep = cursor
        var index = 0
        while (cursor < text.length) {
            if (text.length - cursor == omitted.length && text.endsWith(omitted)) break
            // Even a matching first line may now have an appended correction.
            // Validate the complete framing, never re-inject a stale fragment.
            val record = ranked.getOrNull(index++)
            if (record == null || text[cursor] != '\n' || !text.startsWith(record, cursor + 1))
                return header + omitted
            cursor += 1 + record.length
            if (cursor <= limit) keep = cursor
        }
        return text.substring(0, keep) + omitted
    }

    /** Select complete source lines, never cut an utterance or a negation mid-line. */
    private fun excerptWholeLines(text: String, allowed: Int, mostRecentFirst: Boolean): String {
        if (text.length <= allowed) return text
        val lines = text.lines()
        // The first line often carries the authority/source label. Retain it
        // when selecting from the tail, but leave the original line intact.
        // A short first line is not necessarily a section heading: evidence
        // projections often start immediately with "- eventId=..." records.
        // Pinning that oldest record while keeping a newest-first suffix
        // silently changes the evidence window and breaks its chronology.
        val header = lines.firstOrNull().orEmpty()
            .takeIf { mostRecentFirst && it.length <= 160 &&
                !it.trimStart().startsWith("- ") }.orEmpty()
        var remaining = (allowed - OMITTED.length - 2 -
            if (header.isNotEmpty()) header.length + 1 else 0).coerceAtLeast(0)
        val selected = mutableListOf<String>()
        val candidates = if (mostRecentFirst)
            (if (header.isNotEmpty()) lines.drop(1) else lines).asReversed() else lines
        // Keep a *contiguous* prefix or suffix; don't splice unrelated lines
        // across an omitted condition into an apparently continuous fact.
        for (line in candidates) {
            val cost = line.length + 1
            if (cost > remaining) break
            selected += line
            remaining -= cost
        }
        val kept = if (mostRecentFirst) selected.asReversed() else selected
        return if (mostRecentFirst)
            listOf(header, OMITTED).filter(String::isNotBlank).plus(kept).joinToString("\n")
        else kept.plus(OMITTED).joinToString("\n")
    }

    /**
     * The proactive facts blob contains many explicitly titled independent
     * sources. Taking only the last N lines drops live device and unfinished
     * responsibilities before it reaches the recent context. Instead reserve
     * space for known authoritative sources, then use the remaining budget
     * for the latest independent sections. This is a transport projection:
     * the original records are never altered.
     */
    private val priorityBackgroundTitles = setOf(
        CharacterLifeSelfReview.HEADING,
        "【用户现实设备与用户状态感知层】",
        UserDevicePerception.PHONE_EVIDENCE_HEADING,
        "【你自己的数字手机 · 不是用户的Android设备】",
        "【在线窗口到期｜现场状态】",
        "【休眠前尚无后续安排的本人责任｜权威任务ID】",
        "【当前已承担的目标与统一验收入口】",
        "【责任证据索引｜仅候选，完整条件见未完成责任】",
        "【按各自任务证据模式核对，不能见到一个事件ID就假定能结案】",
        "【本轮真实互动的同次理解与抉择】",
        "【自己先前真正安排、现在待处理的日程】",
        "【本轮数字世界程序事件｜不可改写】",
        "【本次上线尚未处理的新动态｜旧→新】",
        "【本轮仍未回应的真实新消息】",
        "【本轮实际互动原话】",
        com.jiacimu.lulu.system.PhonePromptProjection.transcriptHeading,
        "【紧接上一轮的双方实际言语｜旧→新，已发出就是已发出】",
        "【当前实际同场】",
    )

    /**
     * These blocks describe actual executor capabilities, not disposable
     * historical observations. Preserve the COMPLETE generated catalogue and
     * invocation guidance on the exceptional 503 recovery path, too.
     * Source/owner checks still run in CapabilityRegistry and ToolRouter.
     */
    private val protectedCapabilityTitles = setOf(
        "【本人可选择的能力目录｜私聊、在线窗口和后台独自感知共用】",
        "【何时想做即可选择的真实工具及参数线索｜需按现场ID和配置核实】",
        "【选择与行动】",
        "【此刻外部探索真实工具与配置】",
        "【候选工具调用参数】",
        "【本轮真实工具对象ID】",
        CompanionActionRuntime.GROUPED_RESIDENT_CONTACT_HEADING,
        "【主屏感知｜以下是权限和设备状态，不是实际查看回执】",
        "【本机手机操作的当前事实（比你以前的回答和旧记忆更新）】",
    )

    private fun excerptBackgroundBySource(text: String, allowed: Int,
                                          retainCurrentEvidence: Boolean = false): String {
        if (text.length <= allowed) return text
        // Only the application's titled sections form boundaries. A plain
        // user utterance is never split at a keyword or summarized by regex.
        val starts = Regex("(?m)(?=^【[^\\n】]{2,120}】)")
            .findAll(text).map { it.range.first }.filter { it > 0 }.toList()
        if (starts.isEmpty()) return excerptWholeLines(text, allowed, mostRecentFirst = true)
        val boundaries = (listOf(0) + starts + listOf(text.length)).distinct()
        val blocks = boundaries.zipWithNext().map { (a, b) -> text.substring(a, b).trimEnd() }
        val selected = mutableMapOf<Int, String>()
        var remaining = (allowed - OMITTED.length * 2 - 6).coerceAtLeast(0)
        // Preserve the opening scope, provenance and any brief non-titled
        // device summary. Current user text has its own intact wire message.
        if (blocks.firstOrNull()?.startsWith("【") == false && remaining > 300) {
            val first = excerptWholeLines(blocks.first(), minOf(1_000, remaining), false)
            selected[0] = first
            remaining -= first.length + 1
        }
        val requiredTitles = protectedCapabilityTitles + priorityBackgroundTitles +
            if (retainCurrentEvidence) setOf(
                "【本轮真实画面】", "【本次真实设备/世界交互回执】",
                "【真实感知到的互动与世界事件｜按先后一起理解，不只盯着聊天】",
                "【亲手试过的办法】",
            ) else emptySet()
        val mandatory = blocks.indices.filter { index ->
            // Current, authoritative observations, pending messages, due
            // responsibilities, tool catalogues and real action parameters
            // may NEVER be traded against older history on a 503 fallback.
            requiredTitles.any { title -> blocks[index].startsWith(title) }
        }
        // Pin whole application-authored capability sections before sharing
        // remaining recovery space with optional scene/history observations.
        // If tools alone exceed the soft 14k scene budget, preserve tools.
        mandatory.forEach { index ->
            selected[index] = blocks[index]
            remaining = (remaining - blocks[index].length - 1).coerceAtLeast(0)
        }
        val priorities = blocks.indices.filter { index ->
            index !in mandatory &&
                priorityBackgroundTitles.any { title -> blocks[index].startsWith(title) }
        }
        val other = blocks.indices.filterNot { it in priorities || it in selected }
        // Do not silently lose upcoming responsibilities merely because later
        // social/history sections are numerous. Keep order in the final wire.
        val review = priorities.firstOrNull { blocks[it].startsWith(CharacterLifeSelfReview.HEADING) }
        val orderedPriorities = listOfNotNull(review) + priorities.asReversed().filterNot { it == review }
        for (index in orderedPriorities + other.asReversed()) {
            if (remaining < 240) break
            val maxForBlock = minOf(remaining, when (index) {
                review -> 1_800
                in priorities -> 3_500
                else -> 2_000
            })
            val candidate = excerptWholeLines(blocks[index], maxForBlock, mostRecentFirst = index != review)
            if (candidate.isNotBlank()) {
                selected[index] = candidate
                remaining -= candidate.length + 1
            }
        }
        if (selected.isEmpty()) return excerptWholeLines(text, allowed, true)
        return buildString {
            var previous = -1
            selected.keys.sorted().forEach { index ->
                if (index > previous + 1) appendLine(OMITTED)
                append(selected.getValue(index).trimEnd())
                append('\n')
                previous = index
            }
            if (previous < blocks.lastIndex) appendLine(OMITTED)
        }.trimEnd()
    }

    /**
     * Transport-only fallback, shared by private and independent decisions.
     * This is never the person's normal context budget and does not trim
     * records in storage or the latest genuine user utterance. Unlike the
     * earlier background-only system-section projection, the observed scene
     * now has the same named user-role slot in both kinds of actor turns.
     */
    fun compactActorSceneFacts(facts: String, phoneTurnFacts: String = ""): String {
        val reduced = excerptBackgroundBySource(facts, limit("本轮背景依据"))
        // A call carries its actual utterance in the scene, while chat has a
        // separate final user message. Restore the complete call turn if omitted.
        return if (phoneTurnFacts.isNotEmpty() && phoneTurnFacts !in reduced)
            "$reduced\n$phoneTurnFacts" else reduced
    }

    fun compactLiveSceneFacts(facts: String): String =
        excerptBackgroundBySource(facts, limit("本轮背景依据"), retainCurrentEvidence = true)
    /**
     * Full, latest user input is NEVER shortened. Old dialogue keeps complete
     * turns and original roles, newest first; old turns alone are expendable.
     */
    fun compactHistory(history: List<ModelConversationMessage>,
                       maxCharacters: Int = 8_000): List<ModelConversationMessage> {
        var used = 0
        val retained = mutableListOf<ModelConversationMessage>()
        for (turn in history.asReversed()) {
            // The newest user input is already preserved verbatim in a
            // separate wire message. Keep the last ASSISTANT reply intact,
            // even if it exceeds this soft historic-window budget: losing
            // what the character just said breaks immediate continuity.
            // An older oversized USER history turn cannot block pressure
            // recovery when the actual current user message is still present.
            if (used + turn.content.length > maxCharacters &&
                (retained.isNotEmpty() ||
                    turn.role != ModelConversationMessage.Role.ASSISTANT)) break
            retained += turn
            used += turn.content.length
        }
        return retained.asReversed()
    }

    /** Keep section provenance alongside the exact reduced text. Diagnostics
     * must never collapse a trimmed request into an anonymous system blob.
     * Static contracts, core memories and ongoing responsibilities stay intact.
     */
    fun compactSectionPairs(
        sections: List<Pair<String, String>>,
        rankedEvidence: List<String> = emptyList(),
    ): List<Pair<String, String>> =
        sections.mapNotNull { (label, content) ->
            if (content.isBlank()) return@mapNotNull null
            val selected = if (label in protected) content
                else if (label == "本轮背景依据")
                    excerptBackgroundBySource(content, limit(label))
                else if (label == MemoryWorkingSet.EVIDENCE)
                    excerptEvidence(content, limit(label), rankedEvidence)
                else excerptWholeLines(content, limit(label),
                    // Direction follows the *actual* section identity. The
                    // summary title says "以原始依据为准" as a caution, but is not
                    // raw evidence; substring matching silently evicted its
                    // highest-priority entries from the final relay request.
                    mostRecentFirst = label == MemoryWorkingSet.RECENT)
            selected.takeIf(String::isNotBlank)?.let { label to it }
        }

    fun compactSections(sections: List<Pair<String, String>>): String =
        compactSectionPairs(sections).joinToString("\n\n") { it.second }

    fun savesEnough(originalBytes: Int, compactBytes: Int): Boolean =
        compactBytes < originalBytes - 4_096

    /**
     * Best-effort projection target used ONLY after an explicit relay memory
     * rejection. This is not an admission ceiling or a model token budget.
     * An original or reduced request may exceed this size and still be sent.
     */
    const val LOCAL_ACP_SAFE_TEXT_BYTES = 190_000
    // The bridge adds UTF-8 role markers and its own preface to the measured messages.
    const val LOCAL_ACP_LIVE_TEXT_TARGET_BYTES = 185_000

    /**
     * Strictly locked sections that define the character's identity, persona,
     * relationships, core memories, active responsibilities, worldbooks, and
     * real tool/action capabilities. These are preserved during local ACP recovery.
     */
    private val localAcpLocked = setOf(
        "统一人物协议", "不随现场变化的证据规则", "权威现实时钟", "任务规则/工具协议", "本轮任务指令",
        "本轮头像观察说明", "本轮本人头像观察说明", "本轮表达证据", "尾部人格语感锚点",
        "角色身份", "角色人设", "当前人物关系", "用户资料",
        "核心记忆", "未完成责任", "全局世界书", "角色世界书/设计书",
        "当前真实游戏能力", "角色视频能力和通话实况",
        "当前数字人物与QQ好友权威登记", "数字世界权威状态",
        "本人可见的社交与数字世界现场",
        "全局世界书/TOP", "角色世界书/TOP",
        "全局世界书/NORMAL", "角色世界书/NORMAL",
        "全局世界书/BOTTOM", "角色世界书/BOTTOM",
    )

    /** Try the ordinary projection first. Only a phone turn which still overflows
     * substitutes its channel-specific instruction and measured tool directory. */
    fun compactPhoneForLocalAcp(
        sections: List<Pair<String, String>>,
        otherTextBytes: Int,
        phoneInstruction: () -> String,
    ): List<Pair<String, String>> =
        compactPhoneForLocalAcp(sections, otherTextBytes, emptyList(), phoneInstruction)

    fun compactPhoneForLocalAcp(
        sections: List<Pair<String, String>>,
        otherTextBytes: Int,
        rankedEvidence: List<String>,
        phoneInstruction: () -> String,
    ): List<Pair<String, String>> {
        val first = compactForLocalAcp(sections, otherTextBytes, rankedEvidence = rankedEvidence)
        if (utf8BytesOf(first) + otherTextBytes <= LOCAL_ACP_SAFE_TEXT_BYTES) return first
        val phoneSections = sections.map { section ->
            if (section.first == "本轮任务指令") section.first to phoneInstruction() else section
        }
        // Start from the original sections: the smaller task may free room for memories.
        return compactForLocalAcp(phoneSections, otherTextBytes, rankedEvidence = rankedEvidence)
    }

    private fun utf8BytesOf(sections: List<Pair<String, String>>): Int =
        sections.sumOf { (_, content) -> content.toByteArray(Charsets.UTF_8).size + 2 }

    /**
     * Progressively trims only non-locked overflow sections (secondary historical
     * recall first, then oversized timeline/inner-life sections keeping newest
     * whole lines) toward the recovery target where possible. Persona, tools, core memories, responsibilities and current user
     * input are never touched.
     */
    fun compactForLocalAcp(
        sections: List<Pair<String, String>>,
        otherTextBytes: Int,
        targetTextBytes: Int = LOCAL_ACP_SAFE_TEXT_BYTES,
        preserveActiveLife: Boolean = false,
        rankedEvidence: List<String> = emptyList(),
    ): List<Pair<String, String>> {
        val liveProtected = if (preserveActiveLife)
            setOf("主人今日计划与时间约束", "成长与持续动机", "当前状态", "跨场景连续性锚点")
        else emptySet()
        val current = sections.filter { it.second.isNotBlank() }.toMutableList()
        var projectedBytes = utf8BytesOf(current).toLong() + otherTextBytes
        if (projectedBytes <= targetTextBytes) return current

        fun applyLimits(limits: Map<String, Int>, defaultLimit: Int? = null) {
            for (i in current.indices) {
                if (projectedBytes <= targetTextBytes) break
                val (label, content) = current[i]
                if (label in localAcpLocked || label in liveProtected) continue
                val cap = limits[label] ?: defaultLimit ?: continue
                if (content.length <= cap) continue
                val trimmed = if (label == "本轮背景依据") {
                    excerptBackgroundBySource(content, cap)
                } else if (label == MemoryWorkingSet.EVIDENCE) {
                    excerptEvidence(content, cap, rankedEvidence)
                } else {
                    excerptWholeLines(
                        content,
                        cap,
                        mostRecentFirst = label == MemoryWorkingSet.RECENT ||
                            label == "近期自身行动连续性",
                    )
                }
                projectedBytes += trimmed.toByteArray(Charsets.UTF_8).size.toLong() -
                    content.toByteArray(Charsets.UTF_8).size
                current[i] = label to trimmed
            }
        }

        // Stage 1: Gently cap secondary historical recall and auxiliary logs first.
        applyLimits(
            mapOf(
                "本轮背景依据" to 16_000,
                MemoryWorkingSet.EVIDENCE to 4_500,
                MemoryWorkingSet.SUMMARY to 6_500,
                MemoryWorkingSet.LEXICON to 2_500,
                "已读材料与可修订的理解" to 2_500,
                "近期生活经历" to 2_000,
                "近期工具尝试" to 1_800,
                "历史心理取舍" to 1_500,
            ),
        )
        if (projectedBytes <= targetTextBytes) return current

        // Stage 2: Cap oversized timeline & inner-life sections while keeping newest lines intact.
        applyLimits(
            mapOf(
                MemoryWorkingSet.RECENT to 16_000,
                "成长与持续动机" to 10_000,
                "跨场景连续性锚点" to 4_000,
                "当前状态" to 3_500,
                "近期自身行动连续性" to 2_500,
            ),
            defaultLimit = 3_000,
        )
        if (projectedBytes <= targetTextBytes) return current

        // Stage 3: Final recovery projection on non-locked sections if still above target.
        applyLimits(
            mapOf(
                MemoryWorkingSet.RECENT to 10_000,
                "成长与持续动机" to 6_500,
                "本轮背景依据" to 12_000,
                MemoryWorkingSet.SUMMARY to 4_000,
                MemoryWorkingSet.EVIDENCE to 3_000,
            ),
            defaultLimit = 2_000,
        )
        return current
    }
}
