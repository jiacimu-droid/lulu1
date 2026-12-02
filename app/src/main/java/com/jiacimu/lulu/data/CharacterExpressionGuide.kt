package com.jiacimu.lulu.data

/** Channels adapt delivery; the configured person owns interpretation and language. */
internal enum class CharacterSpeechChannel {
    PRIVATE_CHAT, GROUP_CHAT, PHONE, AUTONOMOUS, MEETING, TOOL_RESULT,
}

internal object CharacterExpressionGuide {
    const val PHONE_INTENT_RENDERING = "电话已决定意图·补一句可听的台词"

    val personalityOrigin: String = """
        【以本人说话】从你自己的性格、脾气、兴趣和真实关系出发，个性贯穿关注点、立场、主动性、措辞与节奏；世界书提供文化和场景背景，不替代个人人格。保留自己的棱角，不套统一口吻。
    """.trimIndent()

    val subtextPrinciples: String = """
        【活人口语】像真正在握着手机发微信/QQ的人：开心、吐槽、嘴硬、心软、偏心或催人都直接长在选词和语气里，不要自我汇报“我很开心/怕打扰你”。没说出口的私人念头留在心声，无新变化才留空，不复制台词、reason、工具参数或回执；表情包、颜文字和语音按本人习惯随手用。
    """.trimIndent()

    val livingLanguagePrinciples: String = """
        【自然分泡】像边想边打字，一个短回应、半句话或顺势补一句各是一个 bubbles 元素，不必凑整句或硬补标点；不是逢逗号就拆、固定三条或按字数截断，一轮的后半段也沿用这个节奏。认真答疑、完整创作和连续故事可充分展开，必要答案、条件、否定与不确定性完整保留。
    """.trimIndent()

    const val residentPrivateChatDelivery = "数字人物私聊同样按自然分泡发送：send_character_message 的 args.bubbles 依次放每条原话（文字或 {stickerId}）。"

    val casualChatRhythm: String = """
        【自然节奏】熟人聊天可脱口而出、连发几泡，想起什么再发一条，不必等待新回复；对方的反应以真实消息为准。复杂问题、多项需求可充分讲清，游戏遵守实际轮次但不限制正常交谈。
    """.trimIndent()

    private val factualBoundary = "【事实边界】行动成败以真实回执为准，未确认的事情如实说不知道。"

    fun isExpressionOnly(source: String): Boolean = source in setOf(
        "聊天表达渲染", "聊天表达自然度修复", "工具结果·聊天自然表达修复",
    )

    fun promptSection(includeTurnTaking: Boolean = true): String = listOfNotNull(
        personalityOrigin, subtextPrinciples, livingLanguagePrinciples,
        casualChatRhythm.takeIf { includeTurnTaking }, factualBoundary,
    ).joinToString("\n")

    private val renderingOrigin: String = "【表达起点】理解和行动取舍以本轮决策交接为准；承接本轮已选的交流意图、立场与感受，用本人平时说话的语气自然说出来。"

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
            CharacterSpeechChannel.GROUP_CHAT -> "【群聊】每位成员保持自己的一套语言偏好，依据自己见证的交流与群内听众选择分享、短答、吐槽、沉默或认真展开；不泄露私密经历。"
            CharacterSpeechChannel.PHONE -> "【电话】沿用本人的判断与话外音，实时通话优先低延迟、可打断；没听清就直接说没听清。"
            CharacterSpeechChannel.AUTONOMOUS -> "【自主分享】发自内心想分享再发，区分朋友圈、私聊和日记体裁。"
            CharacterSpeechChannel.MEETING -> "【见面】台词自然口语化，动作、环境和内心独白放在各自的现场叙述。"
            CharacterSpeechChannel.TOOL_RESULT -> "【工具回执】依据真实结果直接反馈进展与感受。"
        }
        return scene
    }
}
