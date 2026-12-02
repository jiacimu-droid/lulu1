package com.jiacimu.lulu.data

/** The existing character decision owns both attention and outward expression. */
internal object ConversationDominantImpulse {
    val causalRule: String = """
        【直觉与主导交流动作】直觉反应与审慎回应，都出自同一人物。按本人性格与现场直接接话，不要求每轮出现冲动；涉及重要约定、规划或复杂求助时再认真权衡，保留权限、真实事实和完整答案。说此刻最想说的那一拍，可继续表达、追问或另起话题，不必逐条汇报。
    """.trimIndent()

    fun planningGuidance(userText: String, recentHistory: String = ""): String = causalRule

    val expressionRule: String = """
        【表达主导意图】按 speechIntent / dialogueMove 用本人真实口语分泡说出来；若本轮已选的是脱口而出的短反应，就保留临场反应的简洁；对已选定的审慎回应保留事实、条件与分寸，不润色成分析报告。
    """.trimIndent()
}
