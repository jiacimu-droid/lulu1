package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.data.OnlineChatBatchStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The truth is never passed to the companion's guessing request. */
internal data class SoupCase(
    val id: String,
    val title: String,
    val category: String,
    val difficulty: String,
    val surface: String,
    val truth: String,
    val hints: List<String>,
    val boundaries: String = "",
    /** Explicit milestones for fair final-answer grading; never sent to guessers. */
    val milestones: List<String> = emptyList(),
)

internal object SoupLibrary {
    // Original cases with a fixed, testable explanation. No scraped copyrighted puzzle texts.
    val cases = listOf(
        SoupCase(
            "upward_rain", "向上落的雨", "清汤 · 本格 · 现实悬疑", "中等",
            "深夜，孩子指着门口的监控说：‘雨在往天上落。’父亲看了一眼，立刻带着孩子从后门离开。",
            "那不是实时监控，而是有人把先前录下的雨夜视频倒放后送入了监控画面。雨滴向上移动暴露了视频正在倒放；父亲意识到门口的实时画面被人为替换，无法确定门外是否有人，便选择从后门撤离并报警。这里不能凭汤面确定入侵者身份。",
            listOf("雨不是超自然现象。", "孩子看到的是屏幕，不是天空。", "关键不是谁站在门口，而是画面是不是实时的。"),
            "画面被倒放；门外是否有凶手未知。",
        ),
        SoupCase(
            "flower_receipt", "第七束花", "清汤 · 本格 · 证据反转", "中等",
            "花店连续七天收到‘已送达’的照片。第七天，店主盯着花瓣看了很久，突然报警。明明照片里的花一朵都没少。",
            "店主每天都委托配送员送一束不同的新鲜花，每天也应收到当日签收照片。第七天发来的却是第一天的旧照片：每朵花的折痕、包装皱褶甚至花瓣上的水滴都完全相同。店主识别出有人重复使用签收证明，担心收件人出了事而报警；不代表收件人必然遇害。",
            listOf("照片的真假比花的数量重要。", "每天应该拍新的照片。", "一滴水的位置完全一样。"),
        ),
        SoupCase(
            "mute_key", "安静的钢琴", "清汤 · 本格 · 比赛规则", "简单",
            "钢琴比赛结束，评委一致说她没有弹错任何一个音。她却因为最后一个‘没听见的音’，失去了冠军。",
            "这是一场特殊的无声演奏比赛：选手使用连接 MIDI 的电子琴，评委核对按键与力度数据，而不听真实声音。她的所有可见指法都正确，但最后一下琴键没有触发 MIDI 信号，因此数据里少了一个音符。评委口中的‘没有弹错’不等于‘没有漏弹’；比赛冠军按完整数据评分。主持人不应把这题说成普通钢琴赛。",
            listOf("评委并不是凭耳朵判断。", "‘没弹错’和‘没有漏掉’不是同一回事。", "琴键动作有记录。"),
            "设定为虚构的 MIDI 技术赛，不是常规钢琴比赛。",
        ),
        SoupCase(
            "closed_shop", "永远打烊的店", "清汤 · 本格 · 温情反转", "简单",
            "一家小店的门上连续挂了三个月‘今日打烊’。老板每天仍准时开灯，门外的人反而越来越多，还会低声说‘谢谢’。",
            "老板关闭了原本营业的修表店，改成免费给附近老人修理旧钟表的预约窗口。门上的‘今日打烊’是指不再进行商业营业；每天开灯表示仍有人在做免费修理。门外等待的都是来取修好的旧物或表达感谢的人。",
            listOf("打烊不等于里面没人工作。", "门口的人不是来购物的。", "修好的是有纪念意义的旧物。"),
        ),
        SoupCase(
            "last_message", "没发出去的晚安", "红汤 · 本格 · 亲情悲剧", "中等",
            "女孩看见父亲手机里一条‘晚安’，显示发送失败。她没有重发，却确信父亲那晚按时回到了家。",
            "父亲早已在家。女孩查看的是家里一台只连接局域网的旧手机，父亲每晚睡前用它向已经停用的号码发送‘晚安’，借此纪念去世的家人。发送失败本就是每天的结果；关键是旧手机只有在家里充电才能正常使用。她还通过家中监控的独立时间戳确认父亲那晚确实在家，不能只凭‘发送失败’直接推断。",
            listOf("发送对象不一定还在使用那个号码。", "那台手机不是父亲随身携带的。", "确认回家还需要另一项证据。"),
            "父亲在家的事实必须依赖独立的家中监控时间戳。",
        ),
        SoupCase(
            "wrong_count", "多出来的脚步", "清汤 · 本格 · 危险预警", "中等",
            "独居女生每晚听见走廊传来四次脚步声，随后门锁响一下。某晚只听见三次脚步声，她立刻躲到卫生间报警。",
            "她住在公寓尽头。平时保安巡逻会经过门前，再走到尽头防火门，一共能听到四组脚步；最后门锁的一响是保安按流程检查防火门。那晚脚步少了一组，但防火门锁照样响，表明巡逻者在不该停的地方停下过，或者有人假扮巡逻。她此前收到过楼管的提醒：保安本周巡逻取消，而当晚却仍有脚步与开锁声，因此警觉。这里无法确定门外的人是谁。",
            listOf("脚步和门锁声来自公共走廊。", "她知道正常巡逻的路径。", "那晚本不该有人巡逻。"),
            "少一组脚步本身不是充分证据，还要结合巡逻取消通知。",
        ),
        SoupCase(
            "silent_subtitle", "错误的字幕", "清汤 · 本格 · 科技惊悚", "简单",
            "她独自戴耳机看熟悉的电影。某天，画面里的演员明明没开口，字幕却写着：‘别回头。’她立刻摘下耳机，关掉了电视。",
            "她用的并不是影片自带字幕，而是电视的实时语音转文字功能。屏幕里的人正在沉默，‘别回头’来自电视麦克风捕获的房间内另一个人的低语；她意识到自己可能并非独处。因为电视机也可能误识别，题目不保证有超自然事物或必有入侵者。",
            listOf("字幕不是电影制作方写的。", "电视能听见房间里的声音。", "画面中的演员没有说话。"),
            "实时语音识别会误识别，不能以字幕为无误证据。",
        ),
        SoupCase(
            "borrowed_clock", "不存在的第十三下", "清汤 · 本格 · 规则悬疑", "中等",
            "午夜，钟敲了十三下。所有住客都觉得正常，只有新来的修钟师把旅馆的灯全部打开，要求大家先别睡。",
            "旅馆有两座钟：大厅整点敲十二下，厨房值夜钟在整点后另敲一下提醒值班人员巡查。老住客习惯在午夜听到总共十三下。修钟师当天已经亲手拆下厨房的钟，知道它不可能敲响；所谓第十三下来自别处，他怀疑有人在模仿值夜信号，于是亮灯确认安全。这不是超自然的第十三次钟响。",
            listOf("十三下不一定来自同一座钟。", "新来的人知道一件住客不知道的事。", "有一座钟已经被拆下。"),
        ),
        SoupCase(
            "edited_sixth", "缺席的第六个人", "清汤 · 本格 · 视觉误导", "简单",
            "六个人拍完合照，摄影师却坚持说照片里有六个人。大家数了三遍，屏幕上始终只有五个人。",
            "摄影师按下快门时，取景器里确实有六个人。相机开启了自动移除路人功能，把靠边移动的第六个人当作背景干扰，修图时将其擦掉。大家数的是修图后的预览而不是原始图像。摄影师后来打开原片找到了第六个人。题目中的摄影师没有超自然视力。",
            listOf("取景器和显示出来的照片未必是同一版本。", "第六个人不需要从现场消失。", "自动修图有时会误删真实人物。"),
            "没有证据表明此人失踪或遇险；原始照片里能找到六个人。",
        ),
        SoupCase(
            "caption_sos", "最后一行字幕", "清汤 · 本格 · 直播疑案", "中等",
            "直播快结束时，女主播微笑着说了声‘明天见’。粉丝却因为屏幕上的最后一行字幕报了警。直播没有被黑客入侵。",
            "这场所谓的直播实际播的是预录视频。女主播录制时受胁迫，不敢直接用声音求救，但设法把一行求救文字交给了制作字幕的工作人员。剪辑师保留了那一行后来被放到画面里的硬字幕：‘如果看到我说完明天见，请报警，我被困在这里。’粉丝看到与笑容形成反差的字幕报了警。字幕不是音频自动识别结果。",
            listOf("最后一行字幕不一定是语音识别结果。", "所谓直播不一定是实时拍摄。", "真正的求救信息来自字幕制作流程。"),
            "题目并不保证主播后来是否获救，不要凭空补造结局。",
        ),
        SoupCase(
            "backward_test", "向前走的钟", "清汤 · 本格 · 警报机关", "中等",
            "每晚十二点，旧旅馆前台的钟都会倒着走一分钟。老板从不在意。某晚它终于正常向前走，老板却立刻锁了门。",
            "这只钟被改装为地下金库供电与门禁巡检的展示器。正常夜间自检会把指针短暂倒拨一分钟，说明监控线路完好。那天自检没有发生，表面上钟恢复正常，其实意味着有人断开了金库的线路。老板知道报警逻辑，因此立即锁住出口并寻求协助。倒走是特定的人工设置，不是所有旅馆的通用规则。",
            listOf("倒走是设计好的功能，不是故障。", "时钟和另一套设备共用线路。", "没有倒走意味着安全检查没有完成。"),
            "单凭钟正常走不能证明一定有贼；老板是根据监控线路异常采取防范。",
        ),
        SoupCase(
            "blank_menu", "菜单上的海龟汤", "清汤 · 本格 · 文字机关", "简单",
            "客人点了一碗海龟汤。服务员只递给他一张空白菜单，他却立刻知道自己该离开这家店。",
            "这不是餐厅用来吃的汤，而是一家以海龟汤推理为主题的沉浸式体验店。空白菜单本来应当用遇水显影的墨水显示当场的谜题汤面；当天店里停水，连展示题面的喷雾都无法使用。客人是推理游戏爱好者，知道看不到公平的谜题就没法玩，主动离开了游戏场。主人公没有受到威胁。",
            listOf("海龟汤不一定是菜。", "这张纸本来应该显示文字。", "离开不是为了逃命，只是游戏无法正常开始。"),
        ),
    ) + SoupExpansionCases.cases + SoupCuratedCases.cases + SoupStoryCases.cases
    /**
     * Keep older puzzles addressable for saved rooms, replays and manual selection.
     * The random dealing pool excludes the most literal/expository starter puzzles:
     * a mystery must offer more than a simple prop explanation or instant word trick.
     * This is an editorial shortlist, not an automatic measure of story quality.
     */
    private val retiredFromRandom = setOf(
        "caption_sos", "luminous_departure", "borrowed_moonlight",
        "last_crossing_champion", "silent_high_bid", "red_snow",
        "fourth_cup", "no_rain_footsteps", "train_with_no_wheels",
        "thirteenth_floor", "festival_no_ticket", "the_blue_ticket",
        "blank_menu", "winter_window", "funeral_of_a_bridge",
        "never_opened_package", "quiet_crowd", "mute_key",
        "no_echo", "seventh_voice", "repeated_final_line",
    )
    val randomCases: List<SoupCase> get() = cases.filter { it.id !in retiredFromRandom && (it.id in setOf("empty_bed_register", "unclaimed_raincoat", "last_message", "closed_shop") || it in SoupStoryCases.cases) }
    val beginnerCase: SoupCase get() = requireNotNull(find("closed_shop"))

    fun find(id: String): SoupCase? = cases.firstOrNull { it.id == id }
}

internal const val CUSTOM_CASE_ID = "owner_custom"
internal enum class SoupHost { AI, CHARACTER, USER }
internal enum class SoupKind { QUESTION, ANSWER, DISCUSSION, SOLUTION, SOLUTION_RESULT }

internal data class SoupLine(
    val speaker: String,
    val kind: SoupKind,
    val text: String,
    /** Index into lines, for the host's answer to an exact question. */
    val questionIndex: Int = -1,
    /** Number of independent questions covered by this ANSWER; legacy defaults to one. */
    val subquestionCount: Int = 1,
)

internal data class SoupRoom(
    val id: String = UUID.randomUUID().toString(),
    val caseId: String = SoupLibrary.beginnerCase.id,
    val customTitle: String = "",
    val customSurface: String = "",
    val customTruth: String = "",
    val customCategory: String = "原创自定义",
    val customDifficulty: String = "自定义",
    val customHints: List<String> = emptyList(),
    val customBoundaries: String = "",
    val customMilestones: List<String> = emptyList(),
    val host: SoupHost = SoupHost.AI,
    val companions: List<String> = emptyList(),
    val lines: List<SoupLine> = emptyList(),
    val started: Boolean = false,
    /** Zero means traditional unlimited questions; 12 is an opt-in challenge. */
    val questionBudget: Int = 0,
    val revealed: Boolean = false,
    val solved: Boolean = false,
    /** Room-line indexes of utterances awaiting a destination and a teammate's response. */
    val pendingSpeech: List<Int> = emptyList(),
    /** A sealed local archive of the actual answer; never shared with the guessing agent. */
    val lockedTruth: String = "",
) {
    val puzzle: SoupCase get() = if (caseId == CUSTOM_CASE_ID) {
        require(customSurface.isNotBlank() && customTruth.isNotBlank())
        SoupCase(CUSTOM_CASE_ID, customTitle.ifBlank { "我的原创汤" },
            customCategory, customDifficulty, customSurface, customTruth,
            customHints, customBoundaries, customMilestones)
    } else requireNotNull(SoupLibrary.find(caseId)).let { source ->
        if (lockedTruth.isBlank()) source else source.copy(truth = lockedTruth)
    }
    val hostId: String? get() = if (host == SoupHost.CHARACTER) companions.firstOrNull() else null
    val guessers: List<String> get() = if (host == SoupHost.CHARACTER) companions.drop(1) else companions
    val pendingQuestion: Int get() = lines.indices.firstOrNull {
        lines[it].kind == SoupKind.QUESTION &&
            lines.indices.none { j -> lines[j].kind == SoupKind.ANSWER && lines[j].questionIndex == it }
    } ?: -1
    val questionCount: Int get() = lines.count { it.kind == SoupKind.QUESTION } +
        lines.filter { it.kind == SoupKind.ANSWER }.sumOf { (it.subquestionCount - 1).coerceAtLeast(0) }
    /** Pending question already counts as one; extra questions must fit the 12-question limit. */
    fun canAcceptRuling(ruling: SoupHostRuling): Boolean = pendingQuestion >= 0 &&
        (questionBudget == 0 || questionCount + ruling.answers.size - 1 <= questionBudget)
    val canAsk: Boolean get() = questionBudget == 0 || questionCount < questionBudget
    /** Derived from the immutable transcript rather than a second source of game truth. */
    val evidence: List<SoupEvidence> get() = lines.mapIndexedNotNull { index, line ->
        if (line.kind != SoupKind.ANSWER || line.questionIndex < 0) return@mapIndexedNotNull null
        val question = lines.getOrNull(line.questionIndex)
        if (question?.kind != SoupKind.QUESTION) return@mapIndexedNotNull null
        SoupEvidence(line.questionIndex, question.speaker, question.text, line.text)
    }
    val solutionAttempts: Int get() = lines.count { it.kind == SoupKind.SOLUTION }
    /** Unjudged solutions survive failed network calls and app restarts. */
    val pendingSolution: Int get() = lines.indices.firstOrNull { i ->
        lines[i].kind == SoupKind.SOLUTION &&
            lines.indices.none { j -> lines[j].kind == SoupKind.SOLUTION_RESULT && lines[j].questionIndex == i }
    } ?: -1

    fun receiveSpeech(text: String): SoupRoom = copy(
        lines = lines + SoupLine("你", SoupKind.DISCUSSION, text),
        pendingSpeech = pendingSpeech + lines.size,
    )

    fun resolveSpeech(index: Int, destination: SoupSpeechDestination): SoupRoom {
        require(index == pendingSpeech.firstOrNull() && pendingQuestion < 0 && pendingSolution < 0)
        val kind = when (destination) {
            SoupSpeechDestination.TEAM -> SoupKind.DISCUSSION
            SoupSpeechDestination.HOST -> if (host != SoupHost.USER && canAsk) SoupKind.QUESTION else SoupKind.DISCUSSION
            SoupSpeechDestination.SOLUTION -> if (host != SoupHost.USER) SoupKind.SOLUTION else SoupKind.DISCUSSION
        }
        return copy(
            lines = lines.toMutableList().apply { this[index] = this[index].copy(kind = kind) },
            pendingSpeech = pendingSpeech.drop(1),
        )
    }

    /** Every event, including early discussions and negative evidence, remains in this authoritative log. */
    fun publicContext(speechIndex: Int? = null): String = buildString {
        append("题面：").append(puzzle.surface).append('\n')
        append("类型：").append(puzzle.category).append('\n')
        append("主持规则：一条发言可包含多项独立案情问题，主持必须逐项按顺序回答是、否、部分是或无关；不得虚构已确认事实。\n")
        if (questionBudget > 0) append("限问挑战：总共").append(questionBudget).append("问；已提").append(questionCount)
            .append("问；").append(if (canAsk) "仍可提问。" else "问数用尽，只能讨论或还原真相。").append('\n')
        lines.forEachIndexed { index, line ->
            if (index in pendingSpeech && index != speechIndex) return@forEachIndexed
            append('#').append(index + 1).append(' ')
            append(line.speaker).append(' ')
            append(when (line.kind) {
                SoupKind.QUESTION -> "问"
                SoupKind.ANSWER -> "答"
                SoupKind.DISCUSSION -> "讨论"
                SoupKind.SOLUTION -> "还原真相"
                SoupKind.SOLUTION_RESULT -> "还原判定"
            })
            if (line.questionIndex >= 0) append("(回应#").append(line.questionIndex + 1).append(')')
            append('：').append(line.text).append('\n')
        }
    }

    fun toJson(): String = JSONObject()
        .put("version", 1)
        .put("id", id)
        .put("case_id", caseId)
        .put("custom_title", customTitle)
        .put("custom_surface", customSurface)
        .put("custom_truth", customTruth)
        // Real local room archives retain the exact answer even if the library
        // is revised. Generic game-memory receipts must NOT serialize this field.
        .put("locked_truth", puzzle.truth)
        .put("custom_category", customCategory)
        .put("custom_difficulty", customDifficulty)
        .put("custom_hints", JSONArray(customHints))
        .put("custom_boundaries", customBoundaries)
        .put("custom_milestones", JSONArray(customMilestones))
        .put("host", host.name)
        .put("companions", JSONArray(companions))
        .put("started", started)
        .put("question_budget", questionBudget)
        .put("revealed", revealed)
        .put("solved", solved)
        .put("pending_speech", JSONArray(pendingSpeech))
        .put("lines", JSONArray().apply {
            lines.forEach { line ->
                put(JSONObject().put("speaker", line.speaker)
                    .put("kind", line.kind.name)
                    .put("text", line.text)
                    .put("question_index", line.questionIndex)
                    .put("subquestion_count", if (line.kind == SoupKind.ANSWER) line.subquestionCount else 1))
            }
        }).toString()

    companion object {
        fun fromJson(value: String?): SoupRoom? = runCatching {
            val raw = JSONObject(value ?: return null)
            val caseId = raw.getString("case_id")
            require(SoupLibrary.find(caseId) != null || (
                caseId == CUSTOM_CASE_ID && raw.optString("custom_surface").isNotBlank() &&
                    raw.optString("custom_truth").isNotBlank()
            ))
            val roster = raw.optJSONArray("companions") ?: JSONArray()
            val entries = raw.optJSONArray("lines") ?: JSONArray()
            val pending = raw.optJSONArray("pending_speech") ?: JSONArray()
            SoupRoom(
                id = raw.getString("id"),
                caseId = caseId,
                customTitle = raw.optString("custom_title"),
                customSurface = raw.optString("custom_surface"),
                customTruth = raw.optString("custom_truth"),
                lockedTruth = raw.optString("locked_truth"),
                customCategory = raw.optString("custom_category", "原创自定义"),
                customDifficulty = raw.optString("custom_difficulty", "自定义"),
                customHints = raw.optJSONArray("custom_hints")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                } ?: emptyList(),
                customBoundaries = raw.optString("custom_boundaries"),
                customMilestones = raw.optJSONArray("custom_milestones")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                } ?: emptyList(),
                host = SoupHost.valueOf(raw.getString("host")),
                companions = (0 until roster.length()).map { roster.getString(it) }.distinct(),
                revealed = raw.optBoolean("revealed"),
                solved = raw.optBoolean("solved"),
                started = raw.optBoolean("started", entries.length() > 0),
                pendingSpeech = (0 until pending.length()).map { pending.optInt(it, -1) }
                    .filter { index ->
                        index in 0 until entries.length() && entries.getJSONObject(index).let {
                            it.optString("speaker") == "你" && it.optString("kind") == SoupKind.DISCUSSION.name
                        }
                    }.distinct().sorted(),
                questionBudget = raw.optInt("question_budget", 0).takeIf { it == 12 } ?: 0,
                lines = (0 until entries.length()).map { index ->
                    val line = entries.getJSONObject(index)
                    SoupLine(line.getString("speaker"),
                        SoupKind.valueOf(line.getString("kind")),
                        line.getString("text"), line.optInt("question_index", -1),
                        line.optInt("subquestion_count", 1).coerceAtLeast(1))
                },
            )
        }.getOrNull()
    }
}

/**
 * Share chat pacing with the game's companion turn. Draft activity is local and
 * never creates another model call on its own.
 */
internal object SoupTurnPacing {
    const val POST_MESSAGE_QUIET_MS = OnlineChatBatchStore.QUIET_MILLIS
    const val DRAFT_IDLE_FALLBACK_MS = OnlineChatBatchStore.DRAFT_IDLE_FALLBACK_MILLIS

    fun canSendText(room: SoupRoom, kind: SoupKind, input: String): Boolean =
        room.started && !room.revealed && input.isNotBlank() &&
            (kind != SoupKind.QUESTION || room.canAsk)

    fun hasActiveDraft(input: String, focused: Boolean, sinceEditMillis: Long): Boolean =
        focused && input.isNotBlank() && sinceEditMillis.coerceAtLeast(0L) < DRAFT_IDLE_FALLBACK_MS
}

internal data class SoupEvidence(val questionIndex: Int, val speaker: String, val question: String, val verdict: String)

internal class TurtleSoupRoomArchive(context: Context) {
    private val prefs = context.getSharedPreferences("lulu_turtle_soup_room_v1", Context.MODE_PRIVATE)
    fun read(): SoupRoom? = SoupRoom.fromJson(prefs.getString("active_room", null))
    /** Commit before updating the composable state; never claim an unpersisted message was sent. */
    fun save(room: SoupRoom) {
        check(prefs.edit().putString("active_room", room.toJson()).commit()) {
            "海龟汤对局保存失败，请重试"
        }
    }

    /**
     * Explicit abandonment preserves the unrevealed transcript as historical
     * evidence without leaking the hidden truth or marking the room solved.
     */
    @Synchronized
    fun interrupt(): SoupRoom? {
        val active = read() ?: return null
        val archived = runCatching {
            JSONArray(prefs.getString("interrupted_rooms", "[]") ?: "[]")
        }.getOrElse { error("旧海龟汤中断存档损坏；不允许覆盖") }
        archived.put(JSONObject(active.toJson()))
        check(prefs.edit()
            .putString("interrupted_rooms", archived.toString())
            .remove("active_room")
            .commit()) { "无法保存海龟汤中断记录，原对局仍可继续" }
        return active
    }
}

internal fun normalizeSoupVerdict(raw: String): String? {
    val leading = raw.trim().removeSurrounding("\u0060").trim().trimStart('：', ':', '“', '"')
    return when {
        leading.startsWith("是也不是") || leading.startsWith("部分是") -> "部分是"
        leading.startsWith("与此无关") || leading.startsWith("无关") -> "无关"
        leading.startsWith("不是") || leading.startsWith("否") -> "否"
        leading.startsWith("是") -> "是"
        else -> null
    }
}

/** One spoken or written message can contain multiple independently judged questions. */
internal data class SoupHostAnswer(val question: String, val verdict: String)
internal data class SoupHostRuling(val answers: List<SoupHostAnswer>) {
    fun displayText(): String = if (answers.size == 1) answers.single().verdict else
        answers.mapIndexed { index, answer ->
            "第" + (index + 1) + "题：" + answer.verdict
        }.joinToString("\n")
}

/** Strictly reject malformed arrays instead of silently taking only the first answer. */
internal fun parseSoupHostRuling(raw: String): SoupHostRuling? = runCatching {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    require(start >= 0 && end > start)
    val data = JSONObject(raw.substring(start, end + 1))
    val entries = data.getJSONArray("answers")
    require(entries.length() in 1..32)
    val answers = (0 until entries.length()).map { index ->
        val item = entries.getJSONObject(index)
        val question = item.getString("question").trim()
        val verdict = item.getString("verdict").trim()
        require(question.isNotEmpty() && verdict in setOf("是", "否", "部分是", "无关"))
        SoupHostAnswer(question, verdict)
    }
    SoupHostRuling(answers)
}.getOrNull()

/**
 * Scene-specific participation policy, not another persona. Each guesser
 * independently chooses whether to ask the host, discuss, solve or remain silent.
 */
internal object SoupGuesserGuide {
    fun independentTurn(): String = buildString {
        append("你是参与海龟汤的猜题者本人，不是主持人；使用你自己的完整人设、关系和已有经历，但本局只能根据公开汤面、公开问答和公开讨论推理，绝不能偷看或编造汤底。")
        append("你和其他猜题者各自独立探索同一个谜题。别人向主持人提问、主持人回答，只是共享了新线索，不等于那人在问你意见；不要每逢别人问完就点评、附和、复述答案、安慰或拉着人讨论。")
        append("根据你目前真正想弄明白的疑点自主决定下一步：有新的、能推进推理且未被问过的假设时，可以直接向主持人提一个可判是/否的问题(question)，无需先征求同桌意见。")
        append("真的遇到思路瓶颈、线索明显矛盾、需要核对不同推断，或者其他玩家明确找你商量时，才考虑主动与同桌讨论(discussion)；讨论要有自己实际的观点，不是礼貌性接话。")
        append("有足够证据能解释核心因果时可以提交完整还原(solve)；暂时没有有价值的新疑点或想法，就安静观察(wait)，不为了轮到你、凑热闹或回应别人每一问而强行说话。")
        append("不要机械地每轮都提问，也不必每轮都讨论；问什么、是否说话由你自己的当下判断和人设决定。不得重复已否定或已提出的疑点，不得冒充主持人裁定。")
        append("每次发言要形成一个完整想法：想向主持人提问就用清晰完整的问句结束，不要列一大堆猜测后停在半句话；不必为了凑长度而说话。")
        append("仅输出JSON对象：{\"type\":\"question|discussion|solve|wait\",\"text\":\"你自己的自然口语内容\"}。wait的text可为空；不能替其他玩家发言。")
    }

    fun speechRouting(): String = buildString {
        append("你负责理解玩家本句连麦的接话对象，保留每个人独立问主持人的玩法，而不是强制陪聊。")
        append("玩家已经说完整的案情是/否提问归host（包括一句里多个问题，原样交给主持人逐项裁定）；玩家明确提交完整还原归solution。")
        append("只有向队友说话、征求队友看法、闲聊、没有说完的话或个人推理陈述，才归team；个人推理陈述不自动等于要求队友回应。")
        append("归host/solution时，你不能抢答、解释、点评或另插一问，reply留空且action为none，让主持独立处理。")
        append("归team时，如果玩家确实向你打招呼、请你帮忙或与你商量，就以你本人风格自然回应；如果只是自言自语、补充自己的推断或还没讲完，可以选择reply为空、action为none，继续听。")
        append("你作为独立猜题者，也可以在真正产生新疑点时决定自己另问主持一个问题(action=question)，但别因为用户刚问了什么就必须追问；只有新线索足以解释真相时才尝试solve。")
        append("无论如何只能依据公开线索，不知道汤底，不能冒充主持人或替玩家发言。")
        append("只输出JSON对象：{\"to\":\"team|host|solution\",\"reply\":\"队友确实要对玩家说的话，允许空字符串\",\"action\":\"none|question|solve\",\"move\":\"队友独立向主持提出的内容\"}。")
    }

    fun newEvidenceContext(room: SoupRoom, actorName: String): String {
        val latest = room.lines.lastOrNull() ?: return "当前只有公开汤面，可以自己从题面寻找疑点。"
        return when (latest.kind) {
            SoupKind.ANSWER -> {
                val asker = room.lines.getOrNull(latest.questionIndex)?.speaker
                if (asker == actorName) "主持人刚回答了你自己提出的问题；根据新证据独立判断下一步，不必向同桌复述刚才答案。"
                else "主持人刚回答了" + (asker ?: "另一位玩家") +
                    "的问题；这是共享线索，不是对你发起讨论邀请。你可另提自己的新问题，或安静思考。"
            }
            SoupKind.DISCUSSION -> if (latest.speaker == "你")
                "玩家刚表达了一个想法；判断他是否真的在找你商量，不是每句想法都需要插话。"
                else "同桌公开了一个想法；可以独立探索，不必逐句回应。"
            else -> "轮到你考虑自己的下一步：提新问题、真正需要时讨论、完整还原，或安静等待。"
        }
    }
}

/** Reject a response the provider explicitly stopped at its token ceiling. */
internal fun soupReplyStoppedForLength(finishReason: String?): Boolean =
    finishReason?.trim()?.lowercase() in setOf("length", "max_tokens", "max_output_tokens", "model_length")

/** A dangling clause separator is not a completed sentence, even in valid JSON. */
internal fun soupHasDanglingEnding(text: String): Boolean =
    text.trimEnd().lastOrNull() in setOf('，', ',', '、', '：', ':', '；', ';')

internal data class SoupCompanionDecision(val type: String, val text: String)
internal fun parseSoupCompanionDecision(raw: String): SoupCompanionDecision? = runCatching {
    val open = raw.indexOf('{')
    val close = raw.lastIndexOf('}')
    require(open >= 0 && close > open)
    val json = JSONObject(raw.substring(open, close + 1))
    val type = json.getString("type").lowercase()
    require(type in setOf("question", "discussion", "solve", "wait"))
    val message = json.optString("text").trim()
    require(type == "wait" || message.isNotBlank())
    require(type == "wait" || !soupHasDanglingEnding(message))
    SoupCompanionDecision(type, message)
}.getOrNull()

internal enum class SoupSpeechDestination { TEAM, HOST, SOLUTION }

internal data class SoupSpeechTurn(
    val destination: SoupSpeechDestination,
    val reply: String,
    val move: SoupLine?,
)

internal fun parseSoupSpeechTurn(raw: String, teammate: String?): SoupSpeechTurn? = runCatching {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    require(start >= 0 && end > start)
    val json = JSONObject(raw.substring(start, end + 1))
    val destination = when (json.getString("to")) {
        "team" -> SoupSpeechDestination.TEAM
        "host" -> SoupSpeechDestination.HOST
        "solution" -> SoupSpeechDestination.SOLUTION
        else -> error("Unknown destination")
    }
    if (destination != SoupSpeechDestination.TEAM || teammate == null) {
        return@runCatching SoupSpeechTurn(destination, "", null)
    }
    // A teammate can choose silence when a spoken guess is not addressed to them.
    val reply = json.optString("reply").trim()
    require(!soupHasDanglingEnding(reply))
    val kind = when (json.optString("action", "none")) {
        "none" -> null
        "question" -> SoupKind.QUESTION
        "solve" -> SoupKind.SOLUTION
        else -> error("Unknown move")
    }
    val move = kind?.let {
        val text = json.getString("move").trim()
        require(text.isNotEmpty() && !soupHasDanglingEnding(text))
        SoupLine(teammate, kind, text)
    }
    SoupSpeechTurn(destination, reply, move)
}.getOrNull()

/** The judge must return an explicit JSON boolean; never parse "looks correct" from prose. */
internal data class SoupSolutionJudgment(val correct: Boolean, val feedback: String)
internal fun parseSoupSolutionJudgment(raw: String): SoupSolutionJudgment? = runCatching {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    require(start >= 0 && end > start)
    val json = JSONObject(raw.substring(start, end + 1))
    val correct = json.get("correct")
    require(correct is Boolean)
    val feedback = json.optString("feedback").trim()
    require(feedback.isNotBlank())
    SoupSolutionJudgment(correct, feedback.take(180))
}.getOrNull()
