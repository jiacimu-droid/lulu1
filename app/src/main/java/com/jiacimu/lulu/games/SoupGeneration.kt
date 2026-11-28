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
    val difficulties = listOf("随机", "简单", "中等", "较难", "进阶")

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
        【因果审稿：优先于猎奇、惊吓和反转数量】
        每个关键行为都要交代：人物的动机是什么、当时知道什么、从哪里知道、
        在场景限制下能不能做到、为什么选择这个行动、行动为何导致这个结果。
        尤其审查角色是否被监视、禁锢或失去自由：不能一边声称他无法求救，
        一边凭空允许他把求救信息传到未交代的第三人手里。
        如果有人明知危险却没有采取最直接的合理行动，必须给出具体可信的阻碍；
        如果威胁者掌握发布/现场控制权，也要解释为什么关键证据没被拦下。
        不许靠“工作人员刚好配合”“恰好没被发现”“碰巧有某特殊功能”补洞。
        排除任何一个幕后新增条件，如果汤底就完全解释不了汤面，检查该条件
        是否有对应可追查的伏笔；没有就重写，不要用附加设定救场。
        反事实检查：删去原因，结果是否仍会发生？人物换成普通理性人，
        是否会做同样选择？玩家问对关键因果是否能得到明确的“是/否”？
        如果因果经不起追问，不要产出这碗汤；逻辑成立比戏剧效果更优先。
        不要输出创作过程和自评，只输出最终JSON。
        【汤的两条独立分类轴】
        清汤：没有真实人物死亡，可以有强反转、幽默、感动或惊险；红汤：必须有真实人物死亡，
        且死亡是核心因果；黑汤：同样必须有真实人物死亡，死亡是核心因果，并且真相本身包含
        人性阴暗、控制、背叛、禁忌或心理惊悚，令人细思极恐。假死、失踪、生死未明、影视角色死亡、
        单纯展馆机关或诡异气氛都不能算黑汤或红汤。不得临时添加与核心谜题无关的死亡。审稿时
        对固定汤底的真实死亡提问必须能明确回答“是”，并摘录原文证据。清汤不得虚报死亡。
        本格：规则与物理在现实可成立、证据公平；
        变格：允许超自然、时间异常和规则怪谈，但超现实规则必须有限、明确、
        前后一致，玩家有机会问出来。伪灵异的投影/录音/机关仍是本格，不算变格。
        【独立难度审稿】
        简单：一个关键误解即可解开；中等：两个至三个相互依赖的关键事实；较难：至少三条关键因果且存在可证伪的竞争假设；
        进阶：至少四条必要因果节点、三处独立可追问的汤面证据，第二层身份、动机或时间反转必须改变第一层解释。
        禁止把单一设备、投影、特殊规则、身份替换或单个冷知识标为进阶。难度由推理结构而不是篇幅或恐怖程度决定。
        选黑汤时应有真实恐怖、恶意、背叛或沉重伦理冲突，不要把故事稀释为无害恶作剧、误会或设备演示；清汤提供另一种选择。
        【严格质量标准】
        1. 汤面55～160字：用具象画面、人物行为、看似不可能的结果引出至少两个
           值得追查的矛盾，并埋下至少一个低调的可追查小细节（不是无意义形容词）。
           小细节不能直接泄底，但必须在汤底被明确解释；不替玩家提示解法。
           题面应避免“有人报警了/有人哭了/忽然停电”这类可随意替换的空钩子，
           除非导致该反应的具体异常已写在题面里。
        2. 汤底180～600字：完整故事，有人物动机、时间/身份/场景因果、关键误导、
           至少一次重要认知翻转和让人回想汤面时才感到寒意或恍然大悟的落点。
           可以有多层反转，但不能为了惊吓凭空增设一个与谜面无关的凶手或鬼。
        3. 至少三条可由玩家提问发现的不同事实节点（简单题可为两条），人物行为与结果之间有严密因果。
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
        8. 输出一份只用于内部验收的因果审稿：人物动机、行动可行性、信息传播路径、
           事件结果，每项都引用或总结汤底已明确写出的事实，不允许在审稿里偷偷
           补出新设定。再摘录两组“汤面原文片段→汤底原文片段→具体因果解释”：
           片段必须逐字出现在相应正文里，揭示前后含义转变，不可空泛复述结局。进阶必须提供至少三组独立线索证据。
           审稿信息不会展示给玩家，也不应成为猜题者可见上下文。
        【输出】严格输出一个JSON对象，不要Markdown或解释：
        {"title":"4-20字有张力的原创题名","tone":"清汤|红汤|黑汤",
         "logic":"本格|变格","flavor":"2-8字风格，如心理惊悚/人性反转/规则怪谈",
         "difficulty":"简单|中等|较难|进阶","surface":"汤面",
         "truth":"完整汤底","hints":["提示1","提示2","提示3","提示4"],
         "boundaries":"至少20字的本局事实边界，说明哪些看似合理的外推不能确定",
         "milestones":["主持最终还原必须覆盖的关键事实1","关键事实2","关键因果3"],
         "tone_audit":{"actual_death":true或false,"death_is_core":true或false,
          "death_fragment":"真实人物死亡的汤底逐字原文，无死亡则空字符串",
          "dark_truth":true或false,"dark_fragment":"黑暗真相的汤底逐字原文，无则空字符串"},
         "causal_audit":{"motivation":"人物为何这样做，汤底已有依据",
          "feasibility":"行动如何在现有限制下做到，汤底已有依据",
          "information_path":"每个关键人物怎样得知需要的信息，汤底已有依据",
          "outcome":"为何这个行动造成汤面结果，汤底已有依据"},
         "clue_proofs":[{"surface_fragment":"汤面逐字原文线索",
          "truth_fragment":"汤底逐字原文解释","link":"两者之间具体因果解释"},
          {"surface_fragment":"汤面另一处原文线索",
          "truth_fragment":"汤底另一处原文解释","link":"两者之间具体因果解释"}]}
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
        append("简单题可只需一个核心反转；中等以上至少两条不同的问答路径、三个有因果的线索节点、情感或心理余味；")
        append("逐人物确认动机、信息来源、行动机会和后果，不用未铺垫的巧合补洞；")
        append("严格提供causal_audit与两组可逐字定位的clue_proofs；")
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
            val toneAudit = json.getJSONObject("tone_audit")
            val actualDeath = toneAudit.get("actual_death") as Boolean
            val deathIsCore = toneAudit.get("death_is_core") as Boolean
            val darkTruth = toneAudit.get("dark_truth") as Boolean
            val deathFragment = toneAudit.getString("death_fragment").trim()
            val darkFragment = toneAudit.getString("dark_fragment").trim()
            require(if (actualDeath) deathFragment.length >= 6 && truth.contains(deathFragment)
                else deathFragment.isEmpty() && !deathIsCore)
            require(if (darkTruth) darkFragment.length >= 6 && truth.contains(darkFragment)
                else darkFragment.isEmpty())
            when (tone) {
                "清汤" -> require(!actualDeath)
                "红汤" -> require(actualDeath && deathIsCore)
                "黑汤" -> require(actualDeath && deathIsCore && darkTruth)
            }
            val causalAudit = json.getJSONObject("causal_audit")
            val auditFacts = listOf("motivation", "feasibility", "information_path", "outcome")
                .map { causalAudit.getString(it).trim() }
            val proofs = json.getJSONArray("clue_proofs")
            require(auditFacts.all { it.length in 16..400 })
            require(proofs.length() in 2..4)
            val cluePairs = (0 until proofs.length()).map { i ->
                val proof = proofs.getJSONObject(i)
                val surfaceFragment = proof.getString("surface_fragment").trim()
                val truthFragment = proof.getString("truth_fragment").trim()
                val link = proof.getString("link").trim()
                require(surfaceFragment.length in 6..100 && surface.contains(surfaceFragment))
                require(truthFragment.length in 6..140 && truth.contains(truthFragment))
                require(link.length in 12..240)
                surfaceFragment to truthFragment
            }
            require(cluePairs.distinct().size == cluePairs.size)
            require(tone in tones.drop(1) && logic in logics.drop(1))
            require(difficulty in difficulties.drop(1))
            require(spec.tone == "随机" || tone == spec.tone)
            require(spec.logic == "随机" || logic == spec.logic)
            require(spec.difficulty == "随机" || difficulty == spec.difficulty)
            require(title.length in 4..24 && flavor.length in 2..12)
            require(title !in previouslyPlayed && title !in SoupLibrary.archiveCases.map { it.title })
            require(surface.length in 55..220 && truth.length in 180..1000)
            require(hints.size == 4 && hints.all { it.length in 8..110 } && hints.distinct().size == 4)
            require(boundaries.length in 20..450)
            require(milestones.size in (if (difficulty == "进阶") 4 else if (difficulty == "简单") 2 else 3)..5 && milestones.all { it.length in 8..140 } && milestones.distinct().size == milestones.size)
            if (difficulty == "进阶") require(cluePairs.size >= 3 && cluePairs.map { it.first }.distinct().size >= 3 && cluePairs.map { it.second }.distinct().size >= 3)
            require(surface != truth && !surface.contains(truth.take(35)))
            SoupCase(
                id = CUSTOM_CASE_ID, title = title,
                category = listOf(tone, logic, flavor).joinToString(" · "),
                difficulty = difficulty, surface = surface, truth = truth,
                hints = hints, boundaries = boundaries, milestones = milestones,
            )
        }.getOrNull()
}
