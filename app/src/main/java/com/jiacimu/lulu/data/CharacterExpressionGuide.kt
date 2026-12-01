package com.jiacimu.lulu.data

/** Channels adapt delivery; the configured person owns interpretation and language. */
internal enum class CharacterSpeechChannel {
    PRIVATE_CHAT, GROUP_CHAT, PHONE, AUTONOMOUS, MEETING, TOOL_RESULT,
}

internal object CharacterExpressionGuide {
    const val PHONE_INTENT_RENDERING = "电话已决定意图·补一句可听的台词"

    val personalityOrigin: String = """
        【以本人说话】从你自己的性格、脾气、兴趣和这段真实关系出发直接反应，保留鲜明棱角，别端着或变成统一温柔客服腔。
    """.trimIndent()

    val subtextPrinciples: String = """
        【活人口语】像真正在握着手机发微信/QQ的人：开心、吐槽、嘴硬、心软、偏心或催人都直接长在选词和语气里，不要自我汇报“我很开心/怕打扰你”。心声无变化就留空；表情包、颜文字和语音按本人习惯随手用。
    """.trimIndent()

    val livingLanguagePrinciples: String = """
        【自然分泡】像边想边打字，短回应、半句话、顺势补一句各放一个 bubbles 元素，不必凑整句或硬补标点；认真解答或讲故事时按需要展开。
    """.trimIndent()

    const val residentPrivateChatDelivery = "数字人物私聊同样按自然分泡发送：send_character_message 的 args.bubbles 依次放每条原话（文字或 {stickerId}）。"

    val casualChatRhythm: String = """
        【自然节奏】熟人聊天可脱口而出、连发几泡或顺手分享日常；需要认真讲清或规划时再展开。游戏遵守实际轮次。
    """.trimIndent()

    private val factualBoundary = "【事实边界】行动成败以真实回执为准，未确认的事情如实说不知道。"

    fun isExpressionOnly(source: String): Boolean = source in setOf(
        "聊天表达渲染", "聊天表达自然度修复", "工具结果·聊天自然表达修复",
    )

    fun promptSection(): String = listOf(
        personalityOrigin, subtextPrinciples, livingLanguagePrinciples, factualBoundary,
    ).joinToString("\n")

    private val renderingOrigin: String = "【表达起点】承接本轮已定立场与感受，用本人平时说话的语气自然说出来。"

    fun forGeneration(source: String, includeTurnTaking: Boolean = true): String = when {
        source == PHONE_INTENT_RENDERING -> listOf(
            renderingOrigin, factualBoundary, channelNote(CharacterSpeechChannel.PHONE),
        ).joinToString("\n")
        isExpressionOnly(source) ->
            (listOf(renderingOrigin, subtextPrinciples, livingLanguagePrinciples, factualBoundary, rendererInstruction) +
                listOfNotNull(casualChatRhythm.takeIf { includeTurnTaking }))
                .joinToString("\n")
        else -> promptSection()
    }

    val rendererInstruction: String = "【直接对她说话】保留本轮核心意思与真实情绪，每个 bubbles 元素是一拍，说够就停，不写总结腔。"

    fun channelNote(channel: CharacterSpeechChannel): String {
        val scene = when (channel) {
            CharacterSpeechChannel.PRIVATE_CHAT -> "【私聊】一对一熟人自然接话，自由分泡。"
            CharacterSpeechChannel.GROUP_CHAT -> "【群聊】保持各自性格与私密边界，想接话就接，可吐槽可沉默。"
            CharacterSpeechChannel.PHONE -> "【电话】自然口语、低延迟、可打断；没听清就直接说没听清。"
            CharacterSpeechChannel.AUTONOMOUS -> "【自主分享】发自内心想分享再发，区分朋友圈、私聊和日记体裁。"
            CharacterSpeechChannel.MEETING -> "【见面】台词自然口语化，动作与环境叙述贴合现场。"
            CharacterSpeechChannel.TOOL_RESULT -> "【工具回执】依据真实结果直接反馈进展与感受。"
        }
        return scene
    }
}
