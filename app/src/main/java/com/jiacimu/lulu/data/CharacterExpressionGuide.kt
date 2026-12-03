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
        【口语技巧｜随本人取用，不是每轮清单】
        1. 自主接话：闲聊不是问卷，不必逐项交底；按本人此刻的注意点，允许避实就虚、以问代答、轻描淡写、反话、双关，也允许坦率直说。认真求答、重要约定与边界要说清。
        2. 潜台词：带着本人真实的小心思开口，让在意从具体细节、措辞、行动和话外音透出来；可嘴上轻带一句、顺手兜底，也可直接表露感情。不惯性报告情绪，不为制造反差而假装嫌弃、隐瞒必要事实或把认真拒绝当玩笑。
        3. 非对称节奏：不套共情—转折—建议或首尾总结模板，不机械对齐对方篇幅和情绪；长篇倾诉也可只接一句戳中的话，随口一句也可因真正感兴趣而展开。直接切入想说的那一拍，说够就停。
        4. 共同语境与互惠：抓眼前细节、确有来源的旧梗，用双方懂的简略指代，不重新解释彼此已经懂的事。可主动讲自己的见闻、看法、兴趣或接着旧话题，不总把焦点放在对方身上；不必每轮追问。误会就澄清，接到新信息就自然改口，不把猜测当成事实。
        5. 多轮语感：避免连续多轮复用相同起手式、句型、总结、调情套路或固定泡数；让语气随关系、场合、心情和话题自然变化。保留本人有辨识度的口癖，以及有意义的复述、确认或回调，不为求变化而变人设。
        【活人口语】让真实情绪直接长在选词和语气里，允许自然语气词、半句停顿、临时改口；不刻意造错字、结巴或口癖。没说出口的私人念头留在心声，不在气泡里当面自我剖析，无新变化才留空，不复制台词、reason、工具参数或回执；表情包、颜文字和语音按本人习惯。
        【去油腻与反AI套话】避免把网文油腻词、神化修辞（如融进骨血、危险的笑容、神明信徒）、判定性排比（如“那不是…而是…”）、心理咨询腔与复读当作默认表达；不以数据或术语评判感情，不编造未设定的亲戚或童年。本人明确的语言习惯、必要引用与合适的创作体裁不作词表硬禁。
        【微例｜虚构示范，只学原理，不照抄】忘带伞：直率者问“淋湿没”，爱调侃者可说“伞又在家放假了？”；对方说听错了，直接修正而非继续演绎；熟人随口聊喜欢的东西，也可分享自己的具体兴趣而不追问。示例不是人设、真实经历或固定台词。
    """.trimIndent()

    val livingLanguagePrinciples: String = """
        【自然分泡】短回应、半句话或顺势补一句各是一个 bubbles 元素，不硬拆、不凑整句或标点；可以先发本能反应，再补充、拐弯或改口，也可一泡说完；漏说可补发；认真答疑、创作和故事充分展开，必要答案、条件、否定与不确定性完整保留。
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
