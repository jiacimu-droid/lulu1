package com.jiacimu.lulu.data

import kotlin.math.roundToLong

/** Presentation-only categories: preserve the complete individual source audit. */
internal data class TokenSourceGroup(
    val title: String,
    val items: List<TokenBreakdownItem>,
) {
    val chars: Long get() = items.sumOf { it.chars.toLong() }
    val estimatedTokens: Long get() = items.sumOf { it.estimatedTokens.toLong() }
}

internal data class TokenCalibratedEstimate(
    val tokens: Long,
    val sampleCount: Int,
    val sameSource: Boolean,
)

/** Explicit grouping, never modifies persisted/token-accounted components. */
internal object TokenConsolePresentation {
    private val order = listOf(
        "身份、人设与表达", "行动与工具协议", "自主心理与生活规则",
        "世界书与世界状态", "核心记忆（常驻）", "核心记忆与长期目标", "历史记忆与知识召回",
        "候选工具背景", "Decision 输入",
        "近期证据与回忆",
        "真实聊天与历史", "现实设备与感知", "本轮新消息与回执",
        "其他背景材料", "旧版未拆分材料",
    )

    private fun starts(label: String, vararg choices: String) =
        choices.any(label::startsWith)

    private fun has(label: String, vararg choices: String) =
        choices.any(label::contains)

    /** Labels are fixed, privacy-safe source titles, never user-authored content. */
    private fun category(label: String): String = when {
        starts(label, "历史对话 #", "真实聊天/", "近期聊天") -> "真实聊天与历史"
        starts(label, "本轮完整输入", "本次感知/聊天素材",
            "本轮完整用户输入", "段落分隔") -> "本轮新消息与回执"
        starts(label, "本轮任务指令", "任务规则/工具协议") -> when {
            has(label, "【真实数字世界】") -> "世界书与世界状态"
            has(label, "【生活事件不是工作报告】", "【统一持续意愿】",
                "【意愿不等于行动】", "【好奇心不是随机行动】",
                "【可选心理与持续性】", "【行动出自本人选择】",
                "【旧机制各留其长】", "【本轮自主决策】",
                "【像普通人一样表达】", "【观察如何成为你自己的生活】",
                "【亲身参与的互动", "【已沟通完成的事",
                "【主动行动承接过去", "【成长是本人想改变",
                "【不是等待指令", "【真实生活产生的双重动力】") ->
                "自主心理与生活规则"
            else -> "行动与工具协议"
        }
        starts(label, "统一人物协议", "基础身份与通用规则", "角色身份", "角色人设",
            "当前人物关系", "用户资料", "角色视频能力和通话实况", "系统段落间隔") ->
            "身份、人设与表达"
        starts(label, "全局世界书", "角色世界书", "数字世界权威状态",
            "本人可见的社交与数字世界现场", "当前数字人物与QQ好友权威登记", "当前真实游戏能力") ->
            "世界书与世界状态"
        starts(label, "Decision 现场", "Decision 工具") -> "Decision 输入"
        starts(label, "核心记忆") -> "核心记忆（常驻）"
        starts(label, "未完成责任", "当前状态",
            "成长与持续动机", "跨场景连续性锚点") -> "核心记忆与长期目标"
        starts(label, "已读材料与可修订的理解", "生活记录", "辞海",
            "往事与当前理解", "关于主人的记忆认识", "历史心理取舍", "由往事形成的个人理解", "近期生活经历", "近期工具尝试", "近期自身行动连续性", "回忆与当前对话") -> "历史记忆与知识召回"
        starts(label, "候选工具已有经验") -> "候选工具背景"
        starts(label, "近期原始时间线", "近期时间线",
            "召回的原始依据", "召回原始证据", "召回记忆摘要") ->
            "近期证据与回忆"
        starts(label, "本轮背景依据") -> when {
            has(label, "【候选工具背景：", "【亲手试过的办法】",
                "【其他本轮仍获准考虑的能力", "【本人其他已知能力") -> "候选工具背景"
            has(label, "【本人可选择的能力目录", "【何时想做即可选择的真实工具",
                "【选择与行动】", "【现实接单能力】", "【候选工具调用参数】",
                "【调用真实工具】", "【此刻外部探索真实工具与配置】",
                "【责任证据索引") -> "行动与工具协议"
            has(label, "【已承担责任持续记挂】", "【这次结束前仍在挂心的事情",
                "【目标复盘】") -> "核心记忆与长期目标"
            has(label, "【在线状态】") -> "现实设备与感知"
            // Source headings are allowlisted by PromptInputAudit. Do not inspect or
            // classify arbitrary prose/user-authored headings by semantics.
            has(label, "【紧接上一轮的双方实际言语", "【最近聊天与生活事件】",
                "【本轮仍未回应的真实新消息】",
                "【本次上线尚未处理的新动态", "【用户跨场景最新动态",
                "【自己已经加入的聊天群") -> "真实聊天与历史"
            has(label, "【本轮数字世界程序事件", "【当前实际同场】",
                "【自己手机的聊天软件", "【聊天软件 · 好友申请】",
                "【自己的数字世界来往", "【真实认识但还不是QQ好友的人",
                "【最近确认的好友关系", "【本人手机里确实可以联系的对象",
                "【本人已实际送达的数字人物私信", "【本人最近真实发出的朋友圈",
                "【本人此刻与稍后的生活选择", "【兴趣自己向外延伸") ->
                "世界书与世界状态"
            has(label, "【用户现实设备", "【你自己的数字手机",
                "【此刻的真实状态】", "【手机音乐自主能力】",
                "【时间已推进】", "【设备观察边界】",
                "【约定结果复查", "【自序·所行】",
                "【露露机当前视频能力") -> "现实设备与感知"
            has(label, "【当前已承担的目标", "【本人的未来日程",
                "【自己先前真正安排", "【近期已到时刻的约定",
                "【休眠前尚无后续安排的本人责任", "【已经真正安排的本人日程",
                "【自己的生活计划", "【仍未安排下一步的主人责任",
                "【本人已有的未竟事", "【本轮可独立回看的旧主题",
                "【人物连续性锚点", "【联系节律与久别感知】",
                "【心事索引", "【仍在持续关注的心事",
                "【暂停关注的旧心路", "【已走过的心路转折",
                CharacterLifeSelfReview.HEADING, "【今天自己的心事整理", "【自己从经历中学到的倾向") ->
                "核心记忆与长期目标"
            has(label, "【本轮真实互动", "【角色最近自己的生活记录",
                "【上次自己决定做的生活小事",
                "【本人刚刚真实执行的联网工具结果") ->
                "本轮新消息与回执"
            has(label, "【真实感知到的互动与世界事件",
                "【自己的近期行动过程", "【自己真实经历过、还未分享的生活",
                "【相关经历的检索线索", "【自主联想素材") ->
                "近期证据与回忆"
            has(label, "【自主行动机会", "【本人可以自主改变的社交细节",
                "【社交是自己的真实行动选项", "【可选多方向参考工具",
                "【本轮新消息的回应和工具动作",
                "【按各自任务证据模式核对") -> "行动与工具协议"
            has(label, "【自然社交的表达手段", "【情绪要进到表达里",
                "【最近确实发送过的表达", "【这个角色自己的表达倾向",
                "【只属于本人的假设对话示范",
                "【角色本人已写定的不同侧面",
                "【本轮可发送表情包候选", "【本轮社交语境检索的真实可发送表情包候选") -> "身份、人设与表达"
            has(label, "【真实经历留下的分享欲与好奇心",
                "【本人尚未结束的兴趣线索", "【持续好奇心",
                "【想法和执行如何真正联动",
                "【本轮没有新感知素材时的自我整理",
                "【在线窗口到期",
                "【本轮可考虑的心理方向", "【直觉思维延展线索】") -> "自主心理与生活规则"
            else -> "其他背景材料"
        }
        starts(label, "本轮自主决策程序触发", "权威现实时钟") -> "现实设备与感知"
        starts(label, "本轮表达证据", "本轮头像观察说明", "本轮本人头像观察说明") -> "身份、人设与表达"
        starts(label, "Relay精简后系统上下文") -> "旧版未拆分材料"
        else -> "其他背景材料"
    }

    fun groups(breakdown: List<TokenBreakdownItem>): List<TokenSourceGroup> {
        val buckets = breakdown.groupBy { category(it.label) }
        return order.mapNotNull { title ->
            buckets[title]?.takeIf { it.isNotEmpty() }
                ?.let { TokenSourceGroup(title, it.sortedByDescending { part -> part.estimatedTokens }) }
        }
    }

    // Attribute only known audit sources. A layer describes what a section
    // carries, not a cache hit or its position in the provider's prefix.
    private enum class InputLayer(val title: String) {
        Resident("常驻层"), Continuity("连续层"), Scene("场景层"), Retrieval("检索层"),
        Other("未归类与分隔符"),
    }

    private fun layer(label: String): InputLayer {
        val source = label.substringBefore(" / ")
        return when (source) {
            "统一人物协议", "基础身份与通用规则", "不随现场变化的证据规则", "固定任务规则",
            "角色身份", "角色人设", "当前人物关系", "用户资料", "核心记忆", "尾部人格语感锚点" -> InputLayer.Resident
            "近期原始时间线", "近期时间线", "近期时间线/未完成责任", "未完成责任",
            "主人今日计划与时间约束", "近期自身行动连续性", "历史对话" -> InputLayer.Continuity
            "召回的原始依据", "召回原始证据", "召回记忆摘要", "候选工具已有经验" -> InputLayer.Retrieval
            "系统段落间隔", "段落分隔" -> InputLayer.Other
            else -> when (category(label)) {
                "真实聊天与历史", "本轮新消息与回执", "核心记忆与长期目标" -> InputLayer.Continuity
                "历史记忆与知识召回" -> InputLayer.Retrieval
                "近期证据与回忆" -> if (has(label, "【相关经历的检索线索", "【自主联想素材"))
                    InputLayer.Retrieval else InputLayer.Continuity
                "候选工具背景" -> if (has(label, "【亲手试过的办法】"))
                    InputLayer.Retrieval else InputLayer.Scene
                "行动与工具协议", "自主心理与生活规则", "现实设备与感知",
                "世界书与世界状态", "Decision 输入" -> InputLayer.Scene
                else -> if (starts(source, "本轮背景依据", "角色视频能力和通话实况",
                        "本轮表达证据", "本轮头像观察说明", "本轮本人头像观察说明"))
                    InputLayer.Scene else InputLayer.Other
            }
        }
    }

    /** Partition instead of matching each layer separately. Keep repeated
     * events and unknown legacy sources, with their original byte counters. */
    fun inputLayers(breakdown: List<TokenBreakdownItem>): List<TokenSourceGroup> {
        val buckets = breakdown.groupBy { layer(it.label) }
        return InputLayer.entries.mapNotNull { layer ->
            buckets[layer]?.let { TokenSourceGroup(layer.title, it) }
        }
    }

    /** Stable subgroups for the existing memory bucket; every original item is counted once. */
    fun memorySubgroups(group: TokenSourceGroup): List<TokenSourceGroup> {
        if (group.title != "近期证据与回忆") return emptyList()
        val buckets = group.items.groupBy { part ->
            val label = part.label
            when {
                starts(label, "近期原始时间线") && label.endsWith(" / 近期完整交流") -> "近期完整交流"
                starts(label, "近期原始时间线") && label.endsWith(" / 近期完整经历与执行记录") -> "近期完整经历与执行记录"
                starts(label, "近期原始时间线") && label.endsWith(" / 近期独立原始事实") -> "近期独立原始事实"
                starts(label, "近期原始时间线") && label.endsWith(" / 已随对话发送的原文索引") -> "已发送原话的索引"
                starts(label, "近期原始时间线") && label.endsWith(" / 时间线说明") -> "时间线说明"
                starts(label, "近期原始时间线", "近期时间线") -> "近期原始时间线（旧版合计／未细分）"
                starts(label, "召回的原始依据", "召回原始证据") -> "历史原始证据与片段"
                starts(label, "召回记忆摘要") -> "召回记忆摘要"
                has(label, "【真实感知到的互动与世界事件") -> "近期互动与世界事件"
                has(label, "【自己的近期行动过程") -> "近期行动与真实执行回执"
                has(label, "【自己真实经历过、还未分享的生活") -> "未分享的生活经历"
                has(label, "【相关经历的检索线索") -> "相关经历检索线索"
                has(label, "【自主联想素材") -> "自主联想素材"
                else -> "其他／旧版未细分证据"
            }
        }
        return buckets.map { (title, items) -> TokenSourceGroup(title, items) }
            .sortedByDescending { it.estimatedTokens }
    }

    /** Allocate only an already-labelled estimate, preserving its exact sum. */
    fun allocateSubgroups(total: Long?, groups: List<TokenSourceGroup>): List<Long>? {
        if (total == null || total < 0 || groups.isEmpty()) return null
        val chars = groups.sumOf { it.chars }
        if (chars <= 0) return null
        var assigned = 0L
        return groups.mapIndexed { index, group ->
            if (index == groups.lastIndex) total - assigned
            else (total.toDouble() * group.chars / chars).toLong()
                .coerceIn(0L, total - assigned).also { assigned += it }
        }
    }

    /**
     * Reconcile a provider's one real total with the CLIENT-SIDE text inventory.
     * This is an explicitly proportional ALLOCATION, not provider-reported
     * per-section tokens. We cannot recover true section counts from one total.
     * Return null whenever media, old records or incomplete coverage prevent
     * a defensible all-text distribution.
     */
    fun allocateReportedInput(record: TokenConsoleRecord, groups: List<TokenSourceGroup>):
        List<Long>? {
        if (record.auditVersion < 1 || record.reportedInputTokens <= 0L ||
            record.imageCount != 0 || record.textCharacters <= 0 ||
            record.coveredTextCharacters != record.textCharacters.toLong() ||
            groups.isEmpty() || groups.sumOf { it.chars } != record.coveredTextCharacters
        ) return null
        val total = record.reportedInputTokens
        var allotted = 0L
        return groups.mapIndexed { index, group ->
            if (index == groups.lastIndex) total - allotted
            else (total.toDouble() * group.chars / record.coveredTextCharacters)
                .toLong().coerceIn(0L, total - allotted).also { allotted += it }
        }
    }

    /** Learns a robust provider/model character-to-token ratio from prior complete
     * text-only requests. This is a non-billable estimate, not a tokenizer.
     * Cross-model or media-containing records must never contaminate training.
     */
    fun calibratedEstimate(target: TokenConsoleRecord, all: List<TokenConsoleRecord>): TokenCalibratedEstimate? {
        if (target.auditVersion < 1 || target.imageCount != 0 ||
            target.textCharacters <= 0 || target.coveredTextCharacters != target.textCharacters.toLong() ||
            target.model.isBlank() || target.providerHost.isBlank()) return null
        val eligible = all.asSequence().filter { it.id != target.id && it.createdAtMillis < target.createdAtMillis &&
            it.auditVersion > 0 && it.imageCount == 0 && it.reportedInputTokens > 0L &&
            it.textCharacters > 0 && it.coveredTextCharacters == it.textCharacters.toLong() &&
            it.model == target.model && it.providerHost == target.providerHost
        }.sortedByDescending { it.createdAtMillis }.take(16).toList()
        val sameSource = eligible.filter { it.requestSource == target.requestSource }
        val pool = (if (sameSource.size >= 3) sameSource else eligible).take(9)
        if (pool.size < 3) return null
        val rates = pool.map { it.reportedInputTokens.toDouble() / it.textCharacters }.sorted()
        val median = rates[rates.size / 2]
        return TokenCalibratedEstimate(
            tokens = (target.textCharacters * median).roundToLong(),
            sampleCount = pool.size, sameSource = sameSource.size >= 3,
        )
    }
}
