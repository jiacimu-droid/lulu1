package com.jiacimu.lulu.games

import org.json.JSONObject

/**
 * Fresh original cases are created only on an explicit player request.
 * Creation runs as an isolated game task: the player's companions never receive the
 * answer until the room has been revealed or one of them is explicitly the host.
 * Online puzzles are used for genre research, never copied into the generated output.
 */
internal data class SoupGenerationSpec(
    val tone: String = "随机",
    val logic: String = "随机",
    val difficulty: String = "随机",
) {
    init {
        require(tone in SoupGeneration.tones)
        require(logic in SoupGeneration.logics)
        require(difficulty in SoupGeneration.difficulties)
    }
}

internal object SoupGeneration {
    val tones = listOf("随机", "清汤", "红汤", "黑汤")
    val logics = listOf("随机", "本格", "变格")
    val difficulties = listOf("随机", "中等", "较难", "进阶")

    fun instruction(): String = """
        你是善于设计优秀海龟汤的原创推理故事作者，而不是聊天助手或猜题玩家。
        本次只负责创作一碗完整的新汤，不主持游戏、不提前泄漏汤底。
        【目标】让玩家先惊讶、再产生多个有价值的假设，最后从自己问出的线索中推导出
        令人兴奋、难过或细思极恐的真相；追求有余味的故事，不是简单脑筋急转弯。
        【创作流程：先做可玩的谜，再写故事】
        第一遍先写一条有因果、有心理冲击的完整真相，并明确它为什么值得玩家猜；
        第二遍从真相倒推汤面：选一处可见的主矛盾，再埋一至两处小得不显眼、揭晓后
        却会彻底改变含义的细节（时间、动词、称呼、位置、顺序、数量、反常反应等）。
        这些细节必须是具体且可追问的事实，不是作者随意规定的秘密暗号；
        第三遍模拟两个方向不同的玩家推理路线，分别从人物动机/关系、
        现场时间/物证/措辞等切入，至少经过三个因果节点才能抵达核心真相；
        第四遍反向审稿：逐一回答“这个细节为什么出现在汤面”“是否有唯一且
        足够自然的解释”“揭晓后回看它，会不会有原来如此的震动”。
        不要输出创作过程和自评，只输出最终JSON。
        【汤的两条独立分类轴】
        清汤：无需死亡也能有强反转、黑色幽默、感动或惊险；红汤：死亡、悲剧或命案
        是核心因果；黑汤：人性阴暗、控制、背叛、禁忌或心理惊悚，令人细思极恐，
        不以堆砌血腥词语冒充恐怖。本格：规则与物理在现实可成立、证据公平；
        变格：允许超自然、时间异常和规则怪谈，但超现实规则必须有限、明确、
        前后一致，玩家有机会问出来。伪灵异的投影/录音/机关仍是本格，不算变格。
        【严格质量标准】
        1. 汤面55～160字：用具象画面、人物行为、看似不可能的结果引出至少两个
           值得追查的矛盾，并埋下至少一个低调的可追查小细节（不是无意义形容词）。
           小细节不能直接泄底，但必须在汤底被明确解释；不替玩家提示解法。
           题面应避免“有人报警了/有人哭了/忽然停电”这类可随意替换的空钩子，
           除非导致该反应的具体异常已写在题面里。
        2. 汤底180～600字：完整故事，有人物动机、时间/身份/场景因果、关键误导、
           至少一次重要认知翻转和让人回想汤面时才感到寒意或恍然大悟的落点。
           可以有多层反转，但不能为了惊吓凭空增设一个与谜面无关的凶手或鬼。
        3. 至少三条可由玩家提问发现的不同事实节点，人物行为与结果之间有严密因果。
           本格不借助违背常识的技术或巧合；变格先锁规则，再从规则推出结局。
        4. 设计四级渐进提示：第一条只点调查方向，第二条指出应比较什么，
           第三条提示关键关系，第四条才接近决定性机制；均不得直接公开全汤底。
        5. 重心是真相与人心，不是解释一件电器或说明一项赛事规则。
           禁止廉价收尾：'只是投影/荧光字/展馆布景/虚拟屏/字幕识别失误/系统定时'
           '原来只是一场表演/梦/误会'，以及无根据的'可能有坏人'、全靠谐音、
           一句话就猜完的文字游戏、假死亡骗标题、老套的海龟汤经典改名。
           更不能“某人受胁迫→暗藏直白求救文字→旁人看见报警”就作为全部反转，
           或临时添加一个毫无线索的新人物/设定来解释所有异常。故事本身必须有
           决定性的身份、动机、因果或处境再解释，玩家猜到某件事是骗局时，
           仍应有值得追问的第二层真相。
           不要复制、改写网络上已有的汤面/汤底或熟知的经典题。
        6. 跨题材轮换人物关系、时空环境与谜题机制：悬疑刑侦、家庭禁忌、
           社交心理、民俗规则、密闭空间、失踪、共同秘密、黑色幽默等，
           不要总是智能设备/监控/显示器、比赛计分、技术故障。
        7. 出题者不能事后改真相：题面、汤底、裁定边界、关键点和提示必须相互一致。
        【输出】严格输出一个JSON对象，不要Markdown或解释：
        {"title":"4-20字有张力的原创题名","tone":"清汤|红汤|黑汤",
         "logic":"本格|变格","flavor":"2-8字风格，如心理惊悚/人性反转/规则怪谈",
         "difficulty":"中等|较难|进阶","surface":"汤面",
         "truth":"完整汤底","hints":["提示1","提示2","提示3","提示4"],
         "boundaries":"至少20字的本局事实边界，说明哪些看似合理的外推不能确定",
         "milestones":["主持最终还原必须覆盖的关键事实1","关键事实2","关键因果3"]}
    """.trimIndent()

    fun facts(spec: SoupGenerationSpec, previouslyPlayed: Collection<String>): String = buildString {
        append("为 Lulu1 海龟汤创作一碗能真实游玩的原创谜题。\n")
        append("玩家选择汤型：").append(spec.tone).append("；世界规则：")
            .append(spec.logic).append("；难度：").append(spec.difficulty).append("。\n")
        append("若选随机，汤型从清/红/黑中选择，优先悬念强且故事有后劲的题材；")
        append("世界规则从本格/变格中选择，不能把伪灵异误标为变格。")
        append("随机难度也应主要为中等、较难或进阶，不要儿童脑筋急转弯。\n")
        append("下面是玩过或正在玩的题名，仅用于避重，不代表需要接续故事：")
        append(previouslyPlayed.toList().takeLast(35).joinToString("、").ifBlank { "暂无" })
        append("。不能换皮复用这些题的机制；不得沿用同类固定技术解法。\n")
        append("务必在输出前检查：汤面至少一处小细节在汤底成为关键证据；")
        append("读完汤底会重新理解汤面的一句话或一个动作；不靠平白新加的秘密；")
        append("至少两条不同的问答路径、三个有因果的线索节点、情感或心理余味；")
        append("并核查公平可推性、类型、难度及提示梯度。")
    }

    /** Returns null rather than accepting a half-written or unplayable mystery. */
    fun parse(raw: String, spec: SoupGenerationSpec, previouslyPlayed: Collection<String>): SoupCase? =
        runCatching {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            require(start >= 0 && end > start)
            val json = JSONObject(raw.substring(start, end + 1))
            fun field(key: String): String = json.getString(key).trim()
            fun items(key: String): List<String> {
                val array = json.getJSONArray(key)
                return (0 until array.length()).map { array.getString(it).trim() }
            }
            val tone = field("tone")
            val logic = field("logic")
            val difficulty = field("difficulty")
            val flavor = field("flavor")
            val title = field("title")
            val surface = field("surface")
            val truth = field("truth")
            val hints = items("hints")
            val boundaries = field("boundaries")
            val milestones = items("milestones")
            require(tone in tones.drop(1) && logic in logics.drop(1))
            require(difficulty in difficulties.drop(1))
            require(spec.tone == "随机" || tone == spec.tone)
            require(spec.logic == "随机" || logic == spec.logic)
            require(spec.difficulty == "随机" || difficulty == spec.difficulty)
            require(title.length in 4..24 && flavor.length in 2..12)
            require(title !in previouslyPlayed && title !in SoupLibrary.cases.map { it.title })
            require(surface.length in 55..220 && truth.length in 180..1000)
            require(hints.size == 4 && hints.all { it.length in 8..110 } && hints.distinct().size == 4)
            require(boundaries.length in 20..450)
            require(milestones.size in 3..5 && milestones.all { it.length in 8..140 })
            require(surface != truth && !surface.contains(truth.take(35)))
            SoupCase(
                id = CUSTOM_CASE_ID, title = title,
                category = listOf(tone, logic, flavor).joinToString(" · "),
                difficulty = difficulty, surface = surface, truth = truth,
                hints = hints, boundaries = boundaries, milestones = milestones,
            )
        }.getOrNull()
}
