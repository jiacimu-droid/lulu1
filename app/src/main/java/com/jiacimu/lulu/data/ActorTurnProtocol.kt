package com.jiacimu.lulu.data

/**
 * Single unified character turn protocol shared across all actor scenes
 * (foreground private chat, background proactive perception, phone calls,
 * group chat, meetings, and games).
 *
 * Scenes never fork the character's identity, memory authority, or inner-life
 * schema. They differ only along two axes:
 *   1. Delivery speed tier: FAST (phone calls, games) vs STANDARD (all other scenes).
 *   2. Compact scene-specific notice (what scene this is and its media rules).
 */
enum class ActorSpeedTier(val label: String) {
    /** Low-latency single-pass channel: phone calls and live games. */
    FAST("快速通道"),

    /** Full-depth channel: private chat, background perception, group chat, meetings. */
    STANDARD("标准通道"),
}

internal object ActorTurnProtocol {
    /**
     * Temporarily unify all character scenes onto the standard foreground/background
     * private-chat architecture. Fast/slow scene splitting (e.g. phone/games) is
     * deferred until the single unified character architecture is fully stabilized.
     */
    fun speedTier(source: String): ActorSpeedTier = ActorSpeedTier.STANDARD

    /** null means full eligible registry; empty means a valid empty shortlist. */
    fun offeredCapabilities(eligible: Set<String>, selected: Set<String>?): Set<String> =
        selected?.intersect(eligible) ?: eligible

    /** Equal discretionary observation budget for routed interactive media. */
    fun sceneEvidenceCharacters(selected: Set<String>?, interactive: Boolean): Int =
        if (selected != null && interactive) 2_400 else Int.MAX_VALUE

    /**
     * Canonical subjective inner-life & chained-motive schema (Plan A).
     * Shared by foreground chat, phone, group chat, background perception,
     * and solo life so protocol updates apply to every scene simultaneously.
     */
    val unifiedInnerLifeRule: String = """
        【主观生活与取舍】
        以已有性格、真实经历、关系和未完成挂念判断本轮刺激；先在 appraisal.privateIdeas 写下自己当轮实际的简短想法，再自主选回应、工具或沉默。喜怒哀乐、感动、心疼、好奇、嘴硬、矛盾或安静都由真实心境驱动；当内心真正被触动（strength≥3）时，让这份情绪自然流进你的措辞、停顿、语气变化、语音气泡或实际小动作里，而非只关在 innerThought 中。
        未解挂心写在 appraisal.pendingConcerns（新项填 status="open"、focus、whyItMatters、possibleNextStep 及可选 chainProgress/reviewAfter/topicKey；旧项沿原 threadId 选 revise|pause|resume|settled|dismissed）。确实想跨轮达到具体结果的目标写在原 innerLife.motives（start/revise/pause/resume/release/achieve）；有必要才通过 motiveId/motiveRef 关联挂心，不重复建立目标。真正承担的责任走 commitmentChanges。
        当前情境自然延续之前的活动、关系与感受；发生真实变化才填写 innerLife，不变时省略：
        innerLife={"emotion":{"feeling":"感受","cause":"真实触发","otherFeeling":"可选并存感受","impulse":"此刻冲动","outwardCue":"情绪落在语气/停顿/动作上的外显表现","strength":1到4,"halfLifeMinutes":30到1440},
        "social":{"targetId":"user","interpretation":"对用户的主观看法","reason":"实际依据","dimensions":{"trust":"up|down|same","warmth":"up|down|same","ease":"up|down|same","friction":"up|down|same","boundarySafety":"up|down|same"}},
        "selfCorrection":{"realization":"新认识","nextTime":"打算修正的做法"},
        "thoughts":[{"thought":"未说出的想法","impulse":"冲动","hesitation":"顾虑"}]}。
        emotion 中仅在本人真的想藏着不说时才选填 restraint；若同一情境确有不同并存感受，可选填 coexisting=[{"feeling":"不同感受","cause":"实际缘由","strength":1到4,"halfLifeMinutes":30到1440,"impulse":"可选冲动"}]（至多2条）。
        social.dimensions 只表示“这次真实互动让某个关系维度往哪边动了一点”，无明确证据就省略。
        心声与动作不是事实或承诺；冲突想法可以并存，后续随实际反馈变化。可选 afterglow={"feeling":"余波","impulse":"行动或表达冲动","holdHours":1到48}。
    """.trimIndent()

    /**
     * The same cognitive schema is owned by the gateway, not the delivery adapter.
     * Every full character scene (private chat, background perception, phone,
     * group chat, games, meetings, moments, etc.) shares the exact same contract.
     */
    fun primaryActorContract(source: String): String =
        if (source.isNotBlank())
            listOf(unifiedInnerLifeRule, unifiedToolCallRule).joinToString("\n\n")
        else ""

    /** Canonical real-tool invocation contract shared across all actor scenes. */
    val unifiedToolCallRule: String = """
        【调用真实工具】
        使用 {"action":"tool","tool":"能力名","args":{...}}；可与正常回复组合成 steps。用真实参数及现有授权，等待回执再说结果。已在当前会话时用 reply 发言；不要另发同一句。明确的新委托按当前情况重新判断，旧失败不是本轮回执。
    """.trimIndent()
}
