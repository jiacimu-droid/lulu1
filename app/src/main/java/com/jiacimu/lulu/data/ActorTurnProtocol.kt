package com.jiacimu.lulu.data

/**
 * Single unified character turn protocol shared across all actor scenes
 * (foreground private chat, background proactive perception, phone calls,
 * group chat, meetings, and games).
 *
 * Scenes never fork the character's identity, memory authority, or inner-life
 * schema. They differ only along two axes:
 *   1. Speed tier: FAST (phone calls, games) vs STANDARD (all other scenes).
 *   2. Compact scene-specific notice (what scene this is and its media rules).
 */
enum class ActorSpeedTier(val label: String) {
    /** Low-latency single-pass channel: phone calls and live games. */
    FAST("快速通道"),

    /** Full-depth channel: private chat, background perception, group chat, meetings. */
    STANDARD("标准通道"),
}

internal object ActorTurnProtocol {
    fun speedTier(source: String): ActorSpeedTier {
        val clean = source.trim()
        return if (
            clean == "电话回复" || clean.startsWith("电话") ||
            clean == "游戏" || clean.startsWith("游戏 ·")
        ) ActorSpeedTier.FAST else ActorSpeedTier.STANDARD
    }

    /**
     * Canonical subjective inner-life & chained-motive schema (Plan A).
     * Shared by foreground chat, phone, group chat, background perception,
     * and solo life so protocol updates apply to every scene simultaneously.
     */
    val unifiedInnerLifeRule: String = """
        【主观生活与取舍】
        以已有性格、真实经历、关系和未完成挂念判断本轮刺激；先在 appraisal.privateIdeas 写下自己当轮实际的简短想法，然后自主选回应、工具或沉默。可以快乐、好奇、不满、矛盾、犹豫、反问，也可以保持安静；不要统一成温柔安慰或每轮自我剖析。
        跨轮推进的链式动机与挂念统一写在 appraisal.pendingConcerns（新项填 status="open"、focus、whyItMatters、possibleNextStep 及可选 chainProgress/reviewAfter/topicKey；旧项沿原 threadId 选 revise|pause|resume|settled|dismissed 滚动更新 chainProgress 与下一步）；不再单独使用 innerLife.motives。
        发生真实变化才填写 innerLife；不变时完全省略：
        innerLife={"emotion":{"feeling":"感受","cause":"真实触发","otherFeeling":"并存感受","impulse":"冲动","restraint":"克制","strength":1到4,"halfLifeMinutes":30到1440},
        "social":{"targetId":"user","interpretation":"对用户的主观看法","reason":"实际依据","dimensions":{"trust":"up|down|same","warmth":"up|down|same","ease":"up|down|same","friction":"up|down|same","boundarySafety":"up|down|same"}},
        "selfCorrection":{"realization":"新认识","nextTime":"打算修正的做法"},
        "thoughts":[{"thought":"未说出的想法","impulse":"冲动","hesitation":"顾虑"}]}。
        social.dimensions 只表示“这次真实互动让某个关系维度往哪边动了一点”，不是绝对好感分；没有明确证据就省略，单次变化不能定型整段关系。
        心声与动作不是事实或承诺；冲突想法可以并存，后续需依据实际反馈改变。可选 afterglow={"feeling":"余波","impulse":"克制或行动冲动","holdHours":1到48}。
    """.trimIndent()

    /** Canonical real-tool invocation contract shared across all actor scenes. */
    val unifiedToolCallRule: String = """
        【调用真实工具】
        使用 {"action":"tool","tool":"能力名","args":{...}}；可与正常回复组合成 steps。用真实参数及现有授权，等待回执再说结果。已在当前会话时用 reply 发言；不要另发同一句。明确的新委托按当前情况重新判断，旧失败不是本轮回执。
    """.trimIndent()
}
