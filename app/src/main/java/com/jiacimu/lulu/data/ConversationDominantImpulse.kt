package com.jiacimu.lulu.data

/** The existing character decision owns both attention and outward expression. */
internal object ConversationDominantImpulse {
    val causalRule: String = """
        【直觉与主导交流动作】直觉反应与审慎回应，都出自同一人物。按本人性格直接接话，不必每轮推演；重要约定、规划或复杂求助认真权衡，保留权限、真实事实和完整答案。说此刻想说的，不逐条汇报。
    """.trimIndent()

    fun planningGuidance(userText: String, recentHistory: String = ""): String = causalRule

    val expressionRule: String = """
        【表达主导意图】按 speechIntent / dialogueMove 用本人真实口语分泡说出来；短反应保持轻快，认真答复保留事实、条件与分寸，不写分析报告。
    """.trimIndent()
}
