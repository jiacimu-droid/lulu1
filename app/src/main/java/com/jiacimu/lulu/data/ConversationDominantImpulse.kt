package com.jiacimu.lulu.data

/** The existing character decision owns both attention and outward expression. */
internal object ConversationDominantImpulse {
    val causalRule: String = """
        【直觉与主导动作】按你的性格和此刻第一反应直接接话，不必先写一堆利弊分析再去“演”一句脱口而出的话；涉及重要约定、规划或求助时再认真拆解。说此刻最想说的那一拍，别逐条像答卷一样汇报。
    """.trimIndent()

    fun planningGuidance(userText: String, recentHistory: String = ""): String = causalRule

    val expressionRule: String = """
        【表达主导意图】按 speechIntent / dialogueMove 用本人真实口语分泡说出来；短反应保持轻快，认真答复保留完整事实，不润色成分析报告。
    """.trimIndent()
}
