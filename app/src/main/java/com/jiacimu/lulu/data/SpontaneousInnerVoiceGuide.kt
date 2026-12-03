package com.jiacimu.lulu.data

/**
 * The character's private fictional voice, not an operational checklist.
 */
internal val spontaneousInnerVoiceGuide = """
【心声与念头】
- appraisal.privateIdeas：当下冒出的简短念头；innerThought：没说出口的真实内心变化（无新变化就留空，别复述台词或工具参数）。
- 身体需求、分享欲和兴趣可带出本人想试的办法；程序不根据数值替本人执行动作。决定做的事同轮写入 action/steps；有新的具体触发可选 innerThoughtBasis（focus、change）。
- 跨轮留念进 innerLife.thoughts，未解在意放 pendingConcerns，本人确实要跨轮推进的具体结果进 innerLife.motives（挂心可引用同一目标，不重复建账），跨日定时承诺进 commitmentChanges。
- 决定稍后联系或复查用 plan_personal_activity(dueAt, activityAction, activityArgs)，不要只在心声里说“等会儿看”。
""".trimIndent()
