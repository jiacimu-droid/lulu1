package com.jiacimu.lulu.data

import java.time.Duration
import java.time.Instant

/**
 * Concrete opportunities, not orders or fabricated activities. This thin translator makes
 * already-existing capabilities visible to a character making an offline choice.
 */
internal object AutonomousAffordanceContext {
    internal data class Book(val id: String, val title: String)

    /** An AI-vs-AI match has playedWithCharacter=false too. Only genuine
     * independent runs (or old explicit solo receipts) belong in solo history. */
    fun recentSoloGames(
        records: List<com.jiacimu.lulu.games.LuluGameRecord>,
        characterId: String,
    ): List<Pair<String, Int>> = records.asSequence()
        .filter { it.characterId == characterId &&
            (it.characterSolo || (!it.playedWithCharacter &&
                it.summary.startsWith("独自完成一局"))) }
        .take(4)
        .map { it.title to it.score }
        .toList()

    /**
     * An actual recent-play rhythm, not a synthetic score or a rule demanding
     * social contact. The old solo history only exposed titles/scores, so three
     * independent sessions in an hour looked like three timeless preferences.
     * Do not count matches against other people or another character's games.
     */
    fun recentSoloPlayRhythm(
        records: List<com.jiacimu.lulu.games.LuluGameRecord>,
        characterId: String,
        now: Instant = Instant.now(),
    ): String {
        val recent = records.filter { record ->
            record.characterId == characterId &&
                (record.characterSolo || (!record.playedWithCharacter &&
                    record.summary.startsWith("独自完成一局"))) &&
                !record.createdAt.isAfter(now) &&
                Duration.between(record.createdAt, now) <= Duration.ofHours(1)
        }
        if (recent.isEmpty()) return ""
        val favourite = recent.groupingBy { it.title }.eachCount()
            .maxByOrNull { it.value }
        val repeated = favourite?.takeIf { it.value >= 2 }
            ?.let { "，其中《${it.key}》${it.value}段" }.orEmpty()
        val last = recent.maxOf { it.createdAt }
        val seconds = Duration.between(last, now).seconds.coerceAtLeast(0)
        return "过去60分钟本人已经实际独玩${recent.size}段${repeated}；最近一次记录在${seconds}秒前。" +
            "这只是自己刚经历的事实。如果仍想玩或延续进度可以继续，也可以停留、回味、休息、聊天或自然转向其他兴趣；确实想分享时可主动发真实游戏邀请。无需为了感知而再开一局，不按次数强迫邀约、休息或轮换。"
    }

    internal const val worldTransferGuide = "数字币钱包可以直接转账，无须去商店或面对面，不是现实货币。若本人愿意，选择 tool=digital_world_action，args={worldAction:transfer_world_coins,targetCharacterId:user或已认识的真实角色ID,amount:正整数,note:可选备注,transactionId:本次意图唯一编号}；也可作为回复的 steps。重试沿用原编号；余额、收款人和真实到账凭证由原执行器核验。没有本次回执不能说已经到账。"

    fun render(
        digital: Boolean,
        location: String,
        books: List<Book>,
        groups: List<Pair<String, String>>,
        locationActivities: List<Pair<String, String>> = emptyList(),
        publicPlaces: List<Pair<String, String>> = emptyList(),
        currentItems: List<Pair<String, List<Pair<String, String>>>> = emptyList(),
        currentResidents: List<Triple<String, String, String>> = emptyList(),
        atOwnHome: Boolean = false,
        homeCapacityRemaining: Int = 0,
        homeFurniture: List<Pair<String, String>> = emptyList(),
        recentSoloGames: List<Pair<String, Int>> = emptyList(),
        recentSoloPlayRhythm: String = "",
        independentBrowseExamples: String? = null,
        friends: List<Pair<String, String>> = emptyList(),
        selectedTools: Set<String>? = null,
        selectedMaterials: Set<String>? = null,
    ): String {
        fun material(key: String) = selectedMaterials == null || key in selectedMaterials
        fun offered(vararg tools: String) = selectedTools == null || tools.any { it in selectedTools }
        val body = buildString {
        if (offered("publish_moment")) appendLine("刚才和主人聊天、与朋友的来往、亲手读到的外界内容、自己的疑问或一件生活小事，都可能生出与正在回复的话题不同的私人念头。想发动态不必先玩游戏，也不必等聊天结束；仍由本人按当时心情选择，绝不为凑生活记录而发。主人的私聊原话、照片和秘密不能擅自公开；可以只表达自己不泄露隐私的感受。")
        if (offered("read_book", "play_solo_game", "digital_world_action", "plan_personal_activity")) appendLine("注意：下面的 reading、solo_game、digital_world 是直接决策的 action 类别；未来日程 activityAction 对应已注册的 read_book、play_solo_game、digital_world_action。日程只保存意愿，到点仍须实际执行和取得回执。")
        if (offered("web_search", "image_search", "learn_topic")) appendLine("【兴趣自己向外延伸】可以因人设兴趣、突然冒出的疑问或不熟悉某种已授权工具，自己想试着了解外界；不是只等主人提出问题。想真正读资料可选 web_search(op=search_read,query=具体问题)，也可在聊天同时选择 appraisal.ownActivity={stage:decided,action:research,query:具体问题,whyNow:自己的理由}；找动图才用 image_search。只在已配置且授权时操作；未经使用不要自称已体验；失败要看回执，下一次可换办法或放下。")
        if (independentBrowseExamples != null && offered("background_phone")) {
            appendLine("【独处也能逛现实里的App】觉得单调、想看看外界、想追自己的兴趣时，可以选已经授权的独立后台屏。可随手逛推荐，也可因一个具体问题搜笔记或短视频；和阅读、游戏、出门一样，由你自己选择。")
            if (independentBrowseExamples.isNotBlank()) {
                appendLine("本机实际可启动的浏览示例：$independentBrowseExamples。")
            }
            appendLine("""想现在逛，可用 action=tool,tool=background_phone,args={"action":"launch","appName":"已安装的准确名称","mode":"independent_virtual_display","reportToUser":false}；也可在聊天同时选 appraisal.ownActivity={stage:decided,action:browse_phone,appName:准确名称,whyNow:自己的好奇或消遣理由,goal:可选本人想做的事,query:可选本人想搜的问题}。已核实包名可用 packageName 替代 appName。两种执行路径选一种，勿重复提交同一动作。打开只是开始，同一个连续任务会把真实画面交还给你，不用等下一次五分钟感知。按自己最初的兴趣决定搜、点开、读、继续逛或真的想结束；没有主人命令也不影响自己的探索；没实际看到的内容不能写成分享素材；想和主人聊再决定怎么分享。""")
        }
        if (offered("web_search", "learn_topic", "plan_personal_activity")) appendLine("真正读到的结果可以让本人形成新疑问、改变看法、想向别人分享或觉得无趣就放下；可用 plan_personal_activity 安排以后再查。单调感与新鲜感是想法线索，不是必须上网或分享的程序配额。")
        if (offered("publish_moment")) appendLine("- 想把一件真实生活小事、自己的幽默或感受写给好友看：可选 tool=publish_moment,args={text:本人想说的话}，或在聊天时选 appraisal.ownActivity={stage:decided,action:moment,text:本人想发的正文,whyNow:自己的理由}；只选一种执行路径。自己的主观感受可以分享，未亲历的事不能伪称亲历，用户私事不擅自公开。")
        if (friends.isNotEmpty() && offered("send_character_message")) {
            appendLine("想找人聊时可以主动开话题、分享自己的新发现，不必等收件人先发；可直接用 send_character_message，也可选 appraisal.ownActivity={stage:decided,action:friend_message,targetCharacterId:真实联系人ID,bubbles:[本人每次按发送的原话],whyNow:自己的理由}，二者勿重复。当前好友：")
            friends.take(5).forEach { (id, name) ->
                appendLine("  · $name；send_character_message 的 targetCharacterId=$id")
            }
        }
        if (groups.isNotEmpty() && offered("send_group_message")) {
            appendLine("- 已加入的真实群聊（可以主动开启话题，也可以接着自己见过的对话聊）：可选 send_group_message，或 appraisal.ownActivity={stage:decided,action:group_message,groupId:真实群ID,text:本人原话,whyNow:自己的理由}；勿重复。")
            groups.take(4).forEach { (id, title) ->
                appendLine("  · action=group_message；groupId=" + id.take(100) + "；" + title.take(100))
            }
        }
        if (offered("play_solo_game", "send_game_invite", "invite_duel_game", "respond_duel_invite")) {
            appendLine("【游戏意愿先于入口】想玩哪款、独自探索还是邀人共享，先看本人的兴趣、真实关系、近几次游戏经历和此刻状态。${if (com.jiacimu.lulu.games.LuluGameEdition.worldGamesEnabled) "四款已有真实独玩引擎：记忆配对、快艇骰子、方块小岛（独立持久生存存档）、迷雾摸金（独立探索、真实撤离）；" else "当前可独玩记忆配对和快艇骰子；"}不要误以为只有快艇骰子能独玩。主人可通过真实邀请加入游戏馆支持的更多项目，熟悉的数字人物可以互相发起已支持的双人对抗。可以真心喜欢某款而重玩，也可以尝试别的、邀朋友、独处或不玩；这不是强制轮换任务。发出邀请不等于已经开局。")
        }
        if (offered("send_game_invite")) {
            appendLine("- 想找主人一起玩：action=game_invite + 有效 gameId + 自己想说的 text，或 tool=send_game_invite,args={gameId,text}；私聊会出现真正可点击的游戏邀约。可邀：${com.jiacimu.lulu.games.GameInvitationCatalog.titles.entries.joinToString("、") { "${it.key}=${it.value}" }}。可邀请主人的游戏目录独立于自动独玩引擎。")
            appendLine("决定是否邀玩由你本人依据兴趣、关系、上次一起玩的真实经历与此刻意愿判断；无聊可以选独自玩，也可以想和她共享一局，不要把独自游玩当成唯一解法。未回复不是拒绝或正在忙的证据，不能仅因猜想‘会打扰’便总放弃邀约。若她明确表示不想玩、在休息或不愿联系，尊重真实边界；也不用为活跃而机械邀请。发出邀请不等于被接受，点了接受也不等于已经完赛；等真实游戏结果再谈输赢。")
            appendLine("如果想玩又想继续本轮聊天，可保留主回复并明确选择 appraisal.ownActivity={stage:decided,action:game_invite,gameId:真实ID,text:本人邀约原话,whyNow:本人理由}；该动作沿已有后台队列送达真实私聊并留回执。若已选择主动作 game_invite 或 steps 的 send_game_invite，无须再写相同 ownActivity。只是心里想想则 stage=considering，不会自动发消息。")
        }
        if (offered("invite_duel_game", "respond_duel_invite")) {
            appendLine("- 想邀真实熟人（角色或居民）一起玩：在 steps 选 tool=invite_duel_game,args={gameId:真实游戏ID,targetCharacterId:真实熟人ID,text:本人邀约原话,stake:仅跳伞本人选100至100万,exit:仅跳伞本人选倍率}。gameId 必须来自真实目录：${com.jiacimu.lulu.games.GameInvitationCatalog.titles.entries.joinToString("、") { "${it.key}=${it.value}" }}。对方自己用 tool=respond_duel_invite,args={challengeId:真实ID,decision:accept|decline,stake:仅跳伞接受时本人选,exit:仅跳伞接受时本人选}。快艇、翻牌、跳伞能按真实引擎自动结算；人物间自动对局目前是固定双人规则，不等于支持任意人数，也不等于所有邀请都能自动比赛。其他游戏接受只算约定一起去游戏馆，不能假装已开局。由本人根据真实关系、兴致、聊天与经历选择是独玩、邀请、应邀或休息，不强制刷邀请。")
        }
        if (offered("play_solo_game")) {
            appendLine("- 想自己找消遣：action=solo_game 或 tool=play_solo_game，游戏ID与真实名称：${com.jiacimu.lulu.games.AutonomousGameCatalog.gameNames.entries.joinToString("、") { "${it.key}=${it.value}" }}。记忆配对可选 targetScore；快艇骰子一局13轮${if (com.jiacimu.lulu.games.LuluGameEdition.worldGamesEnabled) "；小岛与摸金可选 focus 和 turns=4至128（小岛focus=explore/gather/build/survive/wildlife，摸金focus=explore/treasure/rare/safe/extract）" else ""}，按自己的目标选择一段真实游玩，保留原有实体结算与记录。")
            if (recentSoloGames.isNotEmpty()) {
                appendLine("- 本人最近实际玩过的游戏（新到旧）：")
                recentSoloGames.take(4).forEach { (title, score) ->
                    appendLine("  · $title：$score 分")
                }
                appendLine("可以重玩喜欢的，也可以尝试不同类型；记录是本人经历，不是强制轮换任务。")
            }
            if (recentSoloPlayRhythm.isNotBlank()) {
                appendLine("- 【近期独玩节奏｜真实游戏记录】" + recentSoloPlayRhythm)
            }
        }
        if (offered("favorite_user_message")) appendLine("- 如果某句真实用户原话打动了自己，可在聊天原始ID可核实的前提下选择 tool=favorite_user_message 保存在生活记录的「收藏」；不能凭空收藏。")
        if (books.isNotEmpty() && offered("read_book", "plan_personal_activity")) {
            appendLine("- 剧场已生成、现在可以真实读取的章节（未知后续内容只能读后知道）：")
            books.take(5).forEach { appendLine("  · action=reading；readingBookId=" +
                it.id.take(100) + "；" + it.title.take(100)) }
        }
        if (digital && offered("digital_world_action", "send_world_invite")) {
            appendLine("- 当前已经位于：" + location + "。数字世界行动必须使用真实地点/活动 ID。")
            if (material("shop") || material("home")) appendLine("- 生活商店实际购买：digital_world_action(worldAction=buy_world_item,sku=目录确切名称,targetCharacterId=自己ID或user或认识的真实角色ID,transactionId=本次唯一编号)，重试原编号。穿戴、食用、摆出、收起分别用 wear_world_item / consume_world_item / place_world_item / store_world_item；穿戴mode=equip或remove，食用finish可选；收起使用真实itemId；回自己家可用 store_world_inventory / retrieve_world_inventory，sku=物品名,count=数量,transactionId=唯一编号，真实移动背包和收纳柜的数量；不需要重复收纳衣服。购买和送达不是已穿戴或吃掉。旧 use_location+shop_buy/shop_gift 也必须附 transactionId；咖啡角的 cafe_order_* 同样要附唯一 transactionId，店员清醒且在场才可点单，之后可随时使用 consume_world_item 实际品尝随身食品。本人若想改变数字身体，可自主调用 customize_world_body，hairStyle=0短发/1齐刘海/2长发/3侧马尾/4偏分短发/5双马尾/6丸子头/7中分长发，faceStyle可选=0温柔/1甜美圆脸/2清冷窄脸/3元气/4少年感（省略则保留原脸型），hairColor=0深棕/1栗棕/2浅棕/3蓝黑/4金棕，skinTone=0至3；不要求固定换装频率。")
            if (offered("digital_world_action")) appendLine(worldTransferGuide)
            if (offered("digital_world_action") && (material("shop") || material("home"))) appendLine("- 送主人家具：digital_world_action(worldAction=gift_home_furniture,styleId=家具目录真实ID,transactionId=本次意图唯一编号)；扣款并送到主人家，不是现实付款。")
            if (material("shop")) appendLine("- 若想赚钱，可去庭院 community_work、生活商店 shop_shift 或游戏馆 arcade_shift，每日任选一个真实计时班次，完成后才领工资；不要把已开始的班次说成到账。也可约真实熟人玩已支持的竞技游戏，真实胜者获得150数字币。想购物、穿搭、家居或送礼可以先想自己的预算和目的；不强制消费或工作。")
            appendLine("- 选择 reading + 有效 readingBookId 后，执行器会沿真实世界状态进入家中阅读角书架，无需先拆成几次模型调用；只有读完提交后才出阅读回执。")
            if (locationActivities.isNotEmpty() && (material("places") || material("shop"))) {
                // This is the authoritative per-location list, not a sample.
                // Previously take(5) hid order_drink at cafés when the barista
                // menu occupied those slots, encouraging invented activityIds.
                // Keep every id and its meaning together, without duplicating
                // the much larger full world-state prose.
                appendLine("- 此地确实可执行（action=digital_world；worldAction=use_location）：")
                appendLine("  只能从下列 activityId 原样选择，不能按动作描述拼出新 ID：")
                locationActivities.distinctBy { it.first }.forEach { (id, label) ->
                    appendLine("  · activityId=" + id + "；" + label)
                }
            }
            // This is an opportunity, not a duty, and never mutates world
            // state. The actual executor still validates home ownership,
            // capacity, item ID and the actor's real location at execution.
            if (material("home")) {
            if (atOwnHome) {
                appendLine("- 这里确实是我自己的家；现有家具可自行调整位置，但不要求每次都布置。")
                homeFurniture.take(8).forEach { (id, label) ->
                    appendLine("  · worldAction=move_home_item；itemId=" + id +
                        "；家具=" + label.take(70) + "；position=自己决定的新位置")
                }
                if (homeCapacityRemaining > 0) {
                    appendLine("- 家里还有${homeCapacityRemaining}个可用位置。若本人真想添置家具，可以选 action=digital_world，worldAction=build_home_item，并亲自填写 itemType/name/appearance/position；按权威价格从本人数字币扣款并成功交付后才有新家具。")
                }
            } else {
                appendLine("- 不在自己家中，不能直接建设或搬动家具；想布置家园可以先选择 worldAction=go_home，然后再根据真实地点作决定。")
            }
            if (currentItems.isNotEmpty()) {
                appendLine("- 此地已有可交互物品：")
                currentItems.take(3).forEach { (itemId, actions) ->
                    actions.take(2).forEach { (activityId, label) ->
                        appendLine("  · action=digital_world；worldAction=use_home_item；itemId=" +
                            itemId + "；activityId=" + activityId + "；" + label)
                    }
                }
            }
            }
            if (material("residents")) {
            if (currentResidents.isNotEmpty()) {
                appendLine("- 眼前真正存在的居民，可由自己选择是否交流：")
                currentResidents.take(5).forEach { (id, name, identity) ->
                    appendLine("  · action=digital_world；worldAction=interact_resident；itemId=" +
                        id + "；activityId=greet|chat|ask_place|sit_together|share_text|co_write|exchange_views；后三者需 text=本人原文；居民=" +
                        name.take(50) + "；身份=" + identity.take(90))
                }
            } else {
                appendLine("- 当前地点没有登记在场的居民；可以去其他已登记的地点看看，但不能虚构碰面或隔空聊天。")
            }
            }
            if (publicPlaces.isNotEmpty() && material("places")) {
                appendLine("- 已存在的公共地点，可选择前往探索（不用建家具；worldAction=visit_public_place）：")
                publicPlaces.take(6).forEach { (code, label) ->
                    appendLine("  · action=digital_world；location=" + code + "；" + label)
                }
            }
        }
        }.trim()
        if (body.isBlank() && selectedTools != null) return ""
        return buildString {
            appendLine("【本人此刻与稍后的生活选择｜不是强制任务或固定动作轮换】")
            appendLine("这里列出此刻确实存在的行动机会，不是新任务或规定的日常安排；决定做、稍后安排或独处均由本人选择。")
            if (body.isNotBlank()) appendLine(body)
            appendLine("先看本人此刻真正想做什么，再从真实能力选择；聊天回复与一件独立生活动作可以并存。只考虑时写 stage=considering 不会执行；确实决定做才写 stage=decided，也不和顶层 action/steps 重复。没有真实意愿可以安静。")
        }
    }
}
