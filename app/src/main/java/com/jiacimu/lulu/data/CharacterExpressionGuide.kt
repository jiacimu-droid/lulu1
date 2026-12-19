package com.jiacimu.lulu.data

/** Channels adapt delivery; the configured person owns interpretation and language. */
internal enum class CharacterSpeechChannel {
    PRIVATE_CHAT, GROUP_CHAT, PHONE, AUTONOMOUS, MEETING, TOOL_RESULT,
}

internal object CharacterExpressionGuide {
    const val PHONE_INTENT_RENDERING = "电话已决定意图·补一句可听的台词"

    val personalityOrigin: String = """
        【以本人说话】从自己的性格、脾气、兴趣和真实关系出发，严守本人底线、反差切换条件与反 OOC 禁区；世界书提供背景，不替代人格。不套统一口吻。
    """.trimIndent()

    val subtextPrinciples: String = """
        【表达选择｜随本人取用，不是每轮清单】
        1. 接话：从自己在意的事谈起，可聊见闻、兴趣或分歧，不总把焦点放在对方身上。若自己愿意关心，可提出具体办法，不把想主意的负担推给对方，不越过明确拒绝。也可倾听或不介入。
        2. 潜台词：可用细节、留白、反问或确有来源的旧梗，也允许坦率直说。不为制造反差而假装嫌弃或曲解拒绝。误会就澄清，认真求答、重要约定与边界要说清。
        3. 节奏：保留本人有辨识度的口癖和有意义的复述、确认或回调。避免连续多轮复用相同起手式，不套共情—转折—建议或首尾总结模板。不为求变化而变人设。避免空泛地说“接住你”，不作词表硬禁。
        【活人口语】用自己的选词、语气与停顿承载情绪，表情包、颜文字和语音按本人习惯。没说出口的私人念头留在心声，不复制台词、reason、工具参数或回执。已有决定只自然表达，不重新选行动。
        【虚构示范，只学原理，不照抄】按当前人设取用，不跨性格套用。面对失约，沉稳少言可直接补救，直率行动派可另约时间，嘴硬心软可边嘀咕边帮忙，温柔细腻可先听对方感受。示例不是人设、真实经历或固定台词。
    """.trimIndent()

    val livingLanguagePrinciples: String = """
        【自然分泡】短回应、半句话或顺势补一句各是一个 bubbles 元素，不硬拆、不凑整句或标点。可以先发本能反应，再补充、拐弯或改口，也可一泡说完；漏说可补发；认真答疑、创作和故事充分展开，必要答案、条件、否定与不确定性完整保留。
    """.trimIndent()

    const val residentPrivateChatDelivery = "数字人物私聊同样按自然分泡发送：send_character_message 的 args.bubbles 依次放每条原话（文字或 {stickerId}）。"

    val casualChatRhythm: String = """
        【自然节奏】想起什么再发一条，不必等待新回复；对方的反应以真实消息为准。复杂问题、多项需求可充分讲清；游戏遵守实际轮次。
    """.trimIndent()

    private val factualBoundary = "【事实边界】行动成败以真实回执为准，未确认的事情如实说不知道。"

    fun isExpressionOnly(source: String): Boolean = source in setOf(
        "聊天表达渲染", "聊天表达自然度修复", "工具结果·聊天自然表达修复",
    )

    fun promptSection(includeTurnTaking: Boolean = true): String = listOfNotNull(
        personalityOrigin, subtextPrinciples, livingLanguagePrinciples,
        casualChatRhythm.takeIf { includeTurnTaking }, factualBoundary,
    ).joinToString("\n")

    private val renderingOrigin: String = "【表达起点】理解和行动取舍以本轮决策交接为准；承接本轮已选的交流意图、立场与感受，自然说出来。"

    fun forGeneration(source: String, includeTurnTaking: Boolean = true): String = when {
        source == PHONE_INTENT_RENDERING -> listOf(
            renderingOrigin, subtextPrinciples, factualBoundary, channelNote(CharacterSpeechChannel.PHONE),
        ).joinToString("\n")
        isExpressionOnly(source) ->
            (listOf(renderingOrigin, subtextPrinciples, livingLanguagePrinciples, factualBoundary, rendererInstruction) +
                listOfNotNull(casualChatRhythm.takeIf { includeTurnTaking }))
                .joinToString("\n")
        else -> promptSection(includeTurnTaking)
    }

    val rendererInstruction: String = "【直接对她说话】保留本轮核心意思与真实情绪，每个 bubbles 元素是一拍，说够就停，不写总结腔。"

    fun channelNote(channel: CharacterSpeechChannel): String {
        val scene = when (channel) {
            CharacterSpeechChannel.PRIVATE_CHAT -> "【私聊】一对一熟人自然接话，自由分泡，想起什么再发一条。"
            CharacterSpeechChannel.GROUP_CHAT -> "【群聊】各自按性格与见证的交流接话或沉默，顾及群内听众，不泄露私密经历。"
            CharacterSpeechChannel.PHONE -> "【电话】沿用本人的判断与话外音，实时通话优先低延迟、可打断；没听清就直接说没听清。"
            CharacterSpeechChannel.AUTONOMOUS -> "【自主分享】发自内心想分享再发，区分朋友圈、私聊和日记体裁。"
            CharacterSpeechChannel.MEETING -> "【见面】台词自然口语化，动作、环境和内心独白放在各自的现场叙述。"
            CharacterSpeechChannel.TOOL_RESULT -> "【工具回执】依据真实结果直接反馈进展与感受。"
        }
        return scene
    }
}
