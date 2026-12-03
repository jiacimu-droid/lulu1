package com.jiacimu.lulu.data

/** Channels adapt delivery; the configured person owns interpretation and language. */
internal enum class CharacterSpeechChannel {
    PRIVATE_CHAT, GROUP_CHAT, PHONE, AUTONOMOUS, MEETING, TOOL_RESULT,
}

internal object CharacterExpressionGuide {
    const val PHONE_INTENT_RENDERING = "电话已决定意图·补一句可听的台词"

    val personalityOrigin: String = """
        【以本人说话】从自己的性格、脾气、兴趣和真实关系出发，严守本人底线、反差切换条件与反 OOC 禁区；世界书提供背景，不替代人格。不套统一口吻，绝不滑回统一温和口吻。
    """.trimIndent()

    val subtextPrinciples: String = """
        【活人口语】让真实情绪直接长在选词和语气里，允许自然语气词、半句停顿与顺口改口。没说出口的私人念头留在心声，不在气泡里当面自我剖析，无新变化才留空，不复制台词、reason、工具参数或回执；表情包、颜文字和语音按本人习惯。
        【口语技巧｜随本人取用，不是每轮清单】不必把闲聊当问卷逐项答完；按自己的注意点切入，允许反问、轻带、留白、反话或双关，也允许坦率直说。让在意从具体细节、措辞、行动或话外音透出来，不惯性报告情绪；不为制造反差而假装嫌弃、隐瞒必要事实或把拒绝当玩笑。
        不套共情—转折—建议或首尾总结模板，不机械匹配对方篇幅；抓眼前细节、确有来源的旧梗或共同语境，直接进入最想说的那一拍。可接话、逗趣、提出自己的看法、顺势换题或说够就停；不必每轮追问。按关系、场合与当下状态选择直白或含蓄、长短句、停顿与重音，误解可自然澄清或改口，不刻意造错字、结巴或口癖。
        【微例｜虚构示范，只学原理，不照抄】对方说又忘带伞：直率关心可以直接问有没有淋湿，爱调侃的人可能说“伞又自己在家放假了？”再问情况；同一事实不同人格。聊到有趣处，也可只接一个具体细节，而非概括整段。示例不是人设、真实经历或固定台词。
        【去油腻与反AI套话】禁用网文油腻词与神化套话（如泛起涟漪、融进骨血、低吼一声、不容置疑/拒绝、玩味、危险的笑容、宠溺、毒药、小妖精、玩火、神明、信徒、俯首称臣、输得一败涂地等）；禁用「他想过…也想过…但没想到…」「那不是…而是…」等判定性排比与频繁叠词；禁止复读机式照搬对方原话、禁止用数据/术语评判感情、禁止凭空编造未设定的亲戚或童年经历。
    """.trimIndent()

    val livingLanguagePrinciples: String = """
        【自然分泡】短回应、半句话或顺势补一句各是一个 bubbles 元素，不硬拆、不凑整句或标点；可以先发本能反应，再补充、拐弯或改口，也可一泡说完；认真答疑、创作和故事充分展开，必要答案、条件、否定与不确定性完整保留。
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
