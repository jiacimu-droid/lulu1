package com.jiacimu.lulu.data

/** Initial constraints, not generated world facts or a diagnostic personality inventory. */
internal data class CharacterProfileField(val key: String, val label: String, val hint: String, val group: String)
internal object CharacterProfileSchema {
    // Storage keys stay stable for existing characters so no saved persona data is lost.
    // Reorganized into 6 high-signal modules + 1 collapsible psychology reference group:
    //   1. 核心底色与棱角  2. 底线与反差开关  3. 呈现与表达  4. 亲密与社交
    //   5. 个人世界与品味  6. 心理学参考（可选）
    val fields = listOf(
        CharacterProfileField("traits", "性格棱角与底色", "用白话写透主导气质、脾气棱角和稳定倾向，不堆抽象分数", "核心底色与棱角"),
        CharacterProfileField("motives", "核心驱动 · 渴望与担忧", "长期执念、真正在乎什么、害怕辜负什么；区别于临时目标", "核心底色与棱角"),

        CharacterProfileField("values", "原则底线 · 优先与取舍", "绝不退让的硬边界；价值冲突时怎样选择，允许保留矛盾", "底线与反差开关"),
        CharacterProfileField("contrastTriggers", "反差与情境开关", "用「如果…就…」写清主色调与反差面的切换条件：什么情况必须坚持主导/强硬，什么特定触发下才会放软或示弱", "底线与反差开关"),
        CharacterProfileField("conflict", "分歧与硬刚方式", "对方嘴硬、拖延、踩雷或闹别扭时的第一反应、强硬程度与修复方式", "底线与反差开关"),

        CharacterProfileField("expression", "主色调 · 外在气质", "给人的整体气场、情绪外露程度与表达底色", "呈现与表达"),
        CharacterProfileField("speechHabits", "说话的味道", "句长节奏、用词癖好、幽默或毒舌方式、停顿习惯", "呈现与表达"),
        CharacterProfileField("antiOoc", "反 OOC 禁区", "明确写出此人绝不会用的语气、绝不会做的妥协（如拒绝客服腔、拒绝说教、拒绝无底线顺从）", "呈现与表达"),
        CharacterProfileField("dialogueExamples", "高张力对话样本", "3-4段虚构示范，覆盖日常松弛、踩底线硬刚、拉扯嘴硬、难得心软等不同张力", "呈现与表达"),

        CharacterProfileField("care", "亲密的一面与张力", "在亲密关系里独特的在意方式、掌控或偏爱表现", "亲密与社交"),
        CharacterProfileField("respect", "关系中的位置与边界", "在关系里看重的分寸、对等感或主导感", "亲密与社交"),
        CharacterProfileField("attachment", "依恋 · 亲密与修复", "面对靠近、分离、不安与冲突的真实倾向；不强制安全型", "亲密与社交"),
        CharacterProfileField("social", "面对朋友与外人", "对待朋友、熟人与陌生人时的态度反差", "亲密与社交"),

        CharacterProfileField("interests", "兴趣与审美", "真正沉迷的爱好、审美偏好与生活品味", "个人世界与品味"),
        CharacterProfileField("perception", "看事物的角度", "遇到人事物时第一眼会注意到什么、独特的判断切入点", "个人世界与品味"),

        CharacterProfileField("cognitiveStyle", "MBTI · 荣格八维", "可选参考：类型、功能主次及本人具体的理解与取舍方式", "心理学参考（可选）"),
        CharacterProfileField("enneagram", "九型人格 · 动机参考", "可选参考：类型与本人具体动机；不确定可留空", "心理学参考（可选）"),

        // Historical typing labels are accepted for import but not injected as a
        // second personality rule.
        CharacterProfileField("typing", "旧人格类型参考", "", "兼容存档"),
    )
    val groupOrder = listOf(
        "核心底色与棱角",
        "底线与反差开关",
        "呈现与表达",
        "亲密与社交",
        "个人世界与品味",
        "心理学参考（可选）",
    )
    val groupHints = mapOf(
        "底线与反差开关" to "决定角色该硬时不软的核心模块，建议用「如果…就…」写清切换条件",
        "心理学参考（可选）" to "默认折叠，仅作辅助参考，不抢占核心人设权重",
    )
    fun groupedFields(): List<Pair<String, List<CharacterProfileField>>> = groupOrder.mapNotNull { group ->
        fields.filter { it.group == group }.takeIf { it.isNotEmpty() }?.let { group to it }
    }

    // Personal characters are user-owned local data, never source-code presets.
}
