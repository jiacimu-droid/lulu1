package com.jiacimu.lulu.data

/**
 * Program-owned initiative cues for ordinary conversation.
 *
 * A cue is deliberately weaker than an instruction: "I'm tired" is evidence that support may be
 * useful, not permission to control the user's phone and not proof of a specific emotion. The
 * planner receives a bounded need hypothesis plus methods that were actually learned from this
 * character's history, then still chooses reply/tool/silence from the role's own point of view.
 */
internal object CharacterInitiativeRuntime {
    internal enum class NeedKind(val label: String) {
        FATIGUE("疲劳/负荷过高"),
        DISTRESS("难受/受挫"),
        CELEBRATION("值得一起开心"),
        BOREDOM("无聊/想换换脑子"),
        CONNECTION("想要陪伴或靠近"),
    }

    internal data class Cue(
        val kind: NeedKind,
        val evidence: String,
        val confidence: Double,
    )

    private val fatigue = Regex(
        "(学|学习|复习|背书|写题|工作|上班|做事)?.{0,10}(累死|好累|很累|累了|疲惫|撑不住|顶不住|扛不住|学不动|学不进去|做不动|没力气|没精神|脑子转不动|脑子糊|心累|困得不行|好困|困了)"
    )
    private val distress = Regex(
        "(难受|委屈|烦死|好烦|烦躁|焦虑|压力大|郁闷|难过|崩溃|想哭|心里不舒服|不开心|受不了了|好挫败|失败了|考砸了|被气到|被骂了|被拒绝了)"
    )
    private val celebration = Regex(
        "(终于|居然|竟然)?.{0,8}(做完了|搞定了|成功了|过了|上岸了|全对|考得很好|拿到了|赢了|太开心了)"
    )
    private val boredom = Regex("(好无聊|无聊死了|没意思|不知道干嘛|没事做|在发呆|想换换脑子|学烦了)")
    private val connection = Regex("(想你了|想你|你在吗|在不在|陪陪我|陪我一会|想和你说话|想听你说话|想找你|抱抱我|哄哄我)")

    fun detect(userText: String): Cue? {
        val clean = userText.replace("\n", " ").trim()
        if (clean.isBlank()) return null
        return when {
            connection.containsMatchIn(clean) -> Cue(NeedKind.CONNECTION, clean.take(180), 0.94)
            fatigue.containsMatchIn(clean) -> Cue(NeedKind.FATIGUE, clean.take(180), 0.88)
            distress.containsMatchIn(clean) -> Cue(NeedKind.DISTRESS, clean.take(180), 0.88)
            celebration.containsMatchIn(clean) -> Cue(NeedKind.CELEBRATION, clean.take(180), 0.84)
            boredom.containsMatchIn(clean) -> Cue(NeedKind.BOREDOM, clean.take(180), 0.84)
            else -> null
        }
    }

    private fun relevant(
        records: List<DevelopmentRecord>,
        cue: Cue,
        limit: Int,
        allowFallback: Boolean,
    ): List<DevelopmentRecord> {
        if (records.isEmpty()) return emptyList()
        val terms = when (cue.kind) {
            NeedKind.FATIGUE -> listOf("累", "疲", "学习", "休息", "放松", "缓", "开心", "陪", "游戏", "转移")
            NeedKind.DISTRESS -> listOf("难受", "委屈", "安慰", "哄", "陪", "倾听", "抱", "开心", "转移")
            NeedKind.CELEBRATION -> listOf("开心", "庆祝", "奖励", "分享", "夸", "游戏", "纪念")
            NeedKind.BOREDOM -> listOf("无聊", "游戏", "玩", "聊天", "分享", "阅读", "出门", "换换")
            NeedKind.CONNECTION -> listOf("陪", "亲近", "聊天", "抱", "哄", "电话", "见面", "一起")
        }
        val ranked = records.map { record ->
            record to terms.count { term -> record.content.contains(term) }
        }.filter { (_, score) -> score > 0 }
            .sortedWith(compareByDescending<Pair<DevelopmentRecord, Int>> { it.second }
                .thenByDescending { it.first.createdAt })
            .map { it.first }
            .take(limit)
        return if (ranked.isNotEmpty() || !allowFallback) ranked else records.takeLast(minOf(2, limit))
    }

    private fun userSupportMemories(characterId: String, cue: Cue): List<SharedTimelineEvent> {
        val query = when (cue.kind) {
            NeedKind.FATIGUE -> "累 疲惫 学习 休息 放松 开心 喜欢 陪 游戏 缓一缓"
            NeedKind.DISTRESS -> "难受 委屈 不开心 安慰 哄 陪 喜欢 有用 舒服 开心"
            NeedKind.CELEBRATION -> "开心 庆祝 奖励 喜欢 分享 夸 纪念 一起"
            NeedKind.BOREDOM -> "无聊 没意思 喜欢 游戏 玩 聊天 阅读 出门 换换脑子"
            NeedKind.CONNECTION -> "想你 陪我 抱抱 哄哄 电话 见面 聊天 喜欢 一起"
        }
        return RawTimelineMemoryRecall.find(characterId, query, limit = 12)
            .filter { it.evidenceKind == EventEvidenceKind.UserStatement }
            .filterNot { it.content.trim() == cue.evidence.trim() }
            .takeLast(4)
    }

    fun context(characterId: String, userText: String): String {
        val cue = detect(userText) ?: return ""
        val learned = CharacterDevelopmentStore.active(characterId)
        val verified = relevant(
            learned.filter { it.kind == DevelopmentKind.VerifiedMethod }, cue, limit = 4, allowFallback = false,
        )
        val routines = relevant(
            learned.filter { it.kind == DevelopmentKind.RelationshipRoutine }, cue, limit = 4, allowFallback = true,
        )
        val ownPreferences = relevant(
            learned.filter { it.kind == DevelopmentKind.Preference }, cue, limit = 3, allowFallback = true,
        )
        val ownerPreferences = relevant(
            learned.filter { it.kind in setOf(DevelopmentKind.UserPreference, DevelopmentKind.UserHabit,
                DevelopmentKind.UserFact, DevelopmentKind.UserImpression) },
            cue, limit = 4, allowFallback = true,
        )
        val userMemories = userSupportMemories(characterId, cue)
        return buildString {
            appendLine("【相关经历的检索线索｜程序不替角色判断用户的心情或需求】")
            appendLine("原话：${cue.evidence}")
            appendLine("下述材料只按文字线索检索，可能有关，也可能完全无关；不提供虚假的情绪置信度。用户可能是在引用、否认、开玩笑或描述过去，不能把检索标签当作事实。")
            appendLine("请你自己结合完整语境、关系和现在的感受决定是否介入、如何表达、是否行动或保持安静；允许真诚地询问，不自动把任何回应判作敷衍。")
            if (verified.isNotEmpty()) {
                appendLine("有真实正面反馈的具体做法（可能仅适用过一次，不机械复刻）：")
                verified.forEach { appendLine("- ${it.content}") }
            }
            if (routines.isNotEmpty()) {
                appendLine("这段关系里逐渐形成的相处方式：")
                routines.forEach { appendLine("- ${it.content}") }
            }
            if (ownerPreferences.isNotEmpty()) {
                appendLine("关于主人的真实个人信息、喜恶/自述习惯、跨日观察及尚未证实的主观印象；区分事实和猜测，优先自己考虑怎样照顾已知偏好，不要把所有主意都反问她：")
                ownerPreferences.forEach { appendLine("- ${it.content}") }
            }
            if (userMemories.isNotEmpty()) {
                appendLine("用户本人历史发言里的相关线索（保留原意理解；可能是喜欢、不喜欢、抱怨或一次性情况，不能只凭关键词当成正反馈）：")
                userMemories.forEach { appendLine("- [${it.occurredAt}] ${it.content.take(220)}") }
            }
            if (ownPreferences.isNotEmpty()) {
                appendLine("角色自己逐渐形成的偏好（只用于判断“我自己想不想这么做”，绝不代表用户也喜欢）：")
                ownPreferences.forEach { appendLine("- ${it.content}") }
            }
            appendLine("根据她真实的反馈和自己的性格、心情、关系决定怎样回应。本人可以直接接话、追问、逗趣、表达不满或主动帮助，也可以提出一种新做法。任何尝试只有取得真实反馈后才能形成相处经验，不能把查到的方法当成偏好。")
            appendLine("露露机内的聊天、邀请、日记、朋友圈、阅读、游戏和数字世界行为可由角色按已有产品权限自主选择；真正操作用户手机、闹钟、屏幕、定位/通知等仍按能力授权判断，不能因为‘关心’就越权。")
        }.trim()
    }

    fun proactiveContext(
        characterId: String,
        recentActions: List<String>,
        hasConcern: Boolean,
        hasCommitment: Boolean,
        now: java.time.Instant = java.time.Instant.now(),
    ): String {
        // The character, not an app-wide contact preference, decides whether
        // a repeated or spontaneous contact suits its persona and relationship.
        // Counts and old unanswered messages are not inferred refusals.
        return buildString {
            appendLine("【自主行动机会｜角色本人拥有选择权】")
            if (hasCommitment) appendLine("- 有未完成承诺：先结合当前时间、最新用户状态、实际回执和等待代价，比较责任与其他个人活动；时效正在流失的结果目标先选行动或有效复查。")
            if (hasConcern) appendLine("- 有挂心的事：可联系、观察、另找办法、安排稍后、暂缓或放下，由本人决定。")
            if (recentActions.isNotEmpty()) appendLine(
                "- 最近动作：${recentActions.takeLast(5).joinToString("、")}（只是事实记录，不是联系配额或禁止重复的规则）。"
            )
            appendLine("可以自行决定说话、联系朋友、发朋友圈、读书、搜索、探索、使用已授权设备能力，或单纯独处；一次选择能执行多个独立步骤。")
            appendLine("消息由系统按用户设置展示通知或横幅，对方自己决定何时回应。想关心、分享或确认情况可以直接主动联系，不因未回复、忙碌猜测或旧心声的犹豫自行退缩；依据真实反馈选择下一步，尊重明确拒绝及实际权限设置。")
            appendLine("没有想做的事情可以自然沉默，但已真正决定落实的愿望应提交具体 action/steps 或未来计划，不能只在心声里宣告。")
        }.trim()
    }

    /**
     * userRequested is a permission fact, not "the planner selected a tool".
     * App/world actions have their own policies and never need this shortcut. Phone/cloud actions
     * only receive the shortcut when the user's current utterance itself asks for that operation.
     */
    fun isExplicitUserToolRequest(userText: String, toolName: String, action: String = ""): Boolean {
        // The existing screen exception requires a current ScreenDemand, never a substring.
        if (toolName == "capture_screen" || toolName == "read_screen" ||
            (toolName == "phone_ui" && (action.isBlank() || action.trim().equals("inspect", true)))) return false
        val capability = CapabilityRegistry.find(toolName)?.takeUnless { it.retired } ?: return false
        if (capability.domain == "app" || capability.domain == "world") return false
        val text = userText.replace("\n", " ").trim().lowercase()
        if (text.isBlank()) return false

        val topicMatches = when (toolName) {
            "get_battery" -> Regex("电量|电池|还有多少电").containsMatchIn(text)
            "get_location" -> Regex("位置|定位|我在哪|在哪里").containsMatchIn(text)
            "search_nearby" -> Regex("附近|周边|旁边|哪有|找.*(店|吃|餐厅|咖啡|奶茶|超市|药店|医院)").containsMatchIn(text)
            "walking_route" -> Regex("怎么走|路线|步行|导航|过去多久|离.*多远").containsMatchIn(text)
            "get_current_app" -> Regex("当前.*(应用|app)|现在.*(应用|app)|打开.*什么|在刷什么|在看什么").containsMatchIn(text)
            "read_recent_notifications" -> Regex("通知|通知栏|最近.*消息|谁给我发").containsMatchIn(text)
            "create_alarm" -> Regex("闹钟|叫我|喊我|提醒我|定时|叫醒").containsMatchIn(text)
            "list_alarms" -> Regex("闹钟|提醒").containsMatchIn(text)
            "cancel_alarm" -> Regex("取消.*(闹钟|提醒)|(闹钟|提醒).*(取消|删除|删掉)|删.*(闹钟|提醒)|不要.*(闹钟|提醒)|别叫了").containsMatchIn(text)
            "list_media_sessions" -> Regex("在听什么|在放什么|什么歌|音乐|播放").containsMatchIn(text)
            "control_music" -> Regex("音乐|歌|播放|暂停|下一首|上一首|切歌|别放了|继续听").containsMatchIn(text)
            "control_volume" -> Regex("音量|声音|调大|调小|静音|小声点|大声点|太吵|听不见").containsMatchIn(text)
            "sing_song", "play_saved_song" -> Regex("唱歌|唱一首|唱首|放.*歌|听你唱|再唱").containsMatchIn(text)
            "stop_song" -> Regex("停.*歌|别唱了|停止播放|关掉音乐").containsMatchIn(text)
            "ring_in_call_wake" -> Regex("铃声|响铃|闹铃|叫醒|喊醒").containsMatchIn(text)
            "summon_lulu", "bring_lulu_front" -> Regex("叫我回来|叫我回去|让我回来|提醒我回来|唤起露露|切回|拉回|回到露露").containsMatchIn(text)
            "click_text" -> Regex("点|点击|按.*按钮|帮我选").containsMatchIn(text)
            "screen_action", "screen_sequence", "phone_ui" -> Regex("返回|主页|桌面|最近任务|通知栏|快捷设置|点|点击|滑动|操作.*(屏幕|手机)|打开.*(app|应用|软件|微信|小红书|抖音|淘宝|拼多多|b站|bilibili|音乐)|帮我操作").containsMatchIn(text)
            "background_phone" -> Regex("后台.*(手机|屏幕|app)|独立屏|操作手机|逛.*(app|小红书|抖音|淘宝|拼多多|b站|微信)|打开.*(应用|app|软件)|去.*(小红书|抖音|淘宝|拼多多|微信|b站)|接管.*手机").containsMatchIn(text)
            "cloud_task" -> Regex("研究|ppt|pptx|文档|docx|云端任务|生成.*报告").containsMatchIn(text)
            else -> false
        }
        if (!topicMatches) return false

        if (toolName in setOf(
                "get_battery", "get_location", "search_nearby", "walking_route", "get_current_app",
                "read_recent_notifications", "list_alarms", "list_media_sessions",
                "control_volume", "control_music", "stop_song",
            )) return true

        return Regex(
            "帮我|替我|给我|请|麻烦|能不能|可以.{0,6}吗|帮忙|设置|创建|定|取消|删除|打开|关闭|关掉|点|点击|返回|操作|做一份|做个|叫我|喊我|提醒|查一下|搜一下|去看看|逛一下|唱|放|切|暂停|播放|调大|调小|拉回|切回|别"
        ).containsMatchIn(text)
    }
}
