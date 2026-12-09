package com.jiacimu.lulu.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterDecisionProtocolTest { 
    @Test fun runtimeOffersOwnIdeasWithoutCustomerServiceOrWeakenedDuty() {
        val runtime = CharacterDecisionProtocol.runtimePrinciples
        assertTrue(runtime.contains("不把想办法的负担推回对方"))
        assertTrue(runtime.contains("若本人愿意关心，按人设和现有条件主动想一个具体小举动"))
        assertTrue(runtime.contains("克制或不介入"))
        assertTrue(runtime.contains("明确拒绝照常尊重"))
        assertTrue(runtime.contains("已承担督睡、叫醒或督学且需要推进时，不能只口头劝说"))
        assertTrue(runtime.contains("capture_screen 或 look_camera 核实"))
        assertTrue(runtime.contains("响铃≠已醒"))
        assertFalse(runtime.contains("接住"))
        assertFalse(CharacterDecisionProtocol.principles.contains("接住"))
        assertFalse(sharedFullLifeDecisionGuide.contains("不作为"))
        assertTrue(CharacterDecisionProtocol.goalStrategyRule.contains("直接果断调用 strict_supervision"))
    }

    @Test fun subjectiveInterpretationCanBeRevisedWithoutCreatingNewCognitionStore() {
        val runtime = CharacterDecisionProtocol.runtimePrinciples
        val causal = CharacterDecisionProtocol.causalPrinciples
        assertTrue(runtime.contains("实际观察、对方的动机和本人的解释分开"))
        assertTrue(runtime.contains("对方澄清或有新证据就修正原判断"))
        assertTrue(runtime.contains("innerLife.selfCorrection={realization,nextTime}"))
        assertTrue(runtime.contains("appraisal.uncertainty / possibleReadings"))
        assertTrue(causal.contains("当前感知与本人解释不是同一个事实"))
        assertTrue(causal.contains("影响下一次选择"))
        assertTrue(causal.contains("而非要求每轮都误会"))
        assertFalse(runtime.contains("必须输出<thinking>"))
    }

    @Test fun sharedDecisionsCanDrawIndependentThoughtsFromSeveralPersonalityFacets() {
        val direct = CharacterDecisionProtocol.runtimePrinciples
        val common = CharacterDecisionProtocol.causalPrinciples
        assertTrue(direct.contains("关系、性格的不同侧面"))
        assertTrue(direct.contains("没有新用户消息"))
        assertTrue(direct.contains("appraisal.privateIdeas"))
        assertTrue(common.contains("横向展开"))
        assertTrue(common.contains("不是固定输出清单"))
        assertTrue(common.contains("无新消息"))
        for (guidance in listOf(direct, common)) {
            assertTrue(guidance.contains("我自己还想做或学什么"))
        }
        assertTrue(direct.contains("appraisal.uncertainty / possibleReadings"))
        // Assert both the obstacle evidence and an option to change conditions;
        // the compact production contract calls these “阻碍” and “改条件”.
        assertTrue(direct.contains("阻碍及其原话、观察或回执"))
        assertTrue(direct.contains("比较交流、观察、改条件、动手或等待"))
        assertTrue(direct.contains("action/steps"))
        assertTrue(direct.contains("strategyIfStalled"))
        assertTrue(direct.contains("commitmentChanges"))
        assertTrue(direct.contains("appraisal.pendingConcerns"))
        assertTrue(direct.contains("chainProgress"))
        assertTrue(common.contains("心事展示未解挂心及其动机链"))
        assertTrue(common.contains("跨轮结果目标沿各自的 motiveId 保存"))
        assertFalse(direct.contains("属于辞海约定"))
    }

    @Test fun privateChatAndIndependentLifeShareContinuingAgencyAndActionReceipts() {
        val privateChat = proactiveDecisionInstruction("continuing-life-private", directPrivateChat = true)
        val soloLife = proactiveDecisionInstruction("continuing-life-solo", directPrivateChat = false)
        assertTrue(continuingLifeDecisionGuide.contains("同一个人的连续生活决定"))
        assertTrue(continuingLifeDecisionGuide.contains("收到用户新消息意味着优先理解"))
        assertTrue(continuingLifeDecisionGuide.contains("steps"))
        assertTrue(continuingLifeDecisionGuide.contains("给认识的人发信"))
        assertTrue(continuingLifeDecisionGuide.contains("真实查询"))
        assertTrue(continuingLifeDecisionGuide.contains("执行器"))
        assertTrue(privateChat.contains(continuingLifeDecisionGuide))
        assertTrue(soloLife.contains(continuingLifeDecisionGuide))
        assertTrue(privateChat.contains("send_character_message"))
        assertTrue(privateChat.contains("send_group_message"))
        assertTrue(privateChat.contains("web_search") || privateChat.contains("搜索"))
        assertTrue(soloLife.contains("steps"))
        assertTrue(soloLife.contains("plan_personal_activity"))
    }

    @Test fun privateAndSoloDecisionsDoNotMistakeBedtimeAdviceForSleepAndCanCheckFreshScreen() {
        val privateTurn = proactiveDecisionInstruction("wellbeing-private", directPrivateChat = true)
        val soloTurn = proactiveDecisionInstruction("wellbeing-solo", directPrivateChat = false)
        for (instruction in listOf(privateTurn, soloTurn)) {
            // Advice and locking are both actions, not sleep evidence.
            assertTrue(instruction.contains("劝对方休息或锁机只说明你采取过手段，实际睡眠状态仍要核实"))
            assertTrue(instruction.contains("此前心声与猜测属于当时自己的判断"))
            assertTrue(instruction.contains("设备观察需实际授权，已授权的自主单帧可直接调用 capture_screen"))
            assertTrue(instruction.contains("是否在学习、是否睡着、是否想交谈，各看相应的当前证据"))
            assertTrue(instruction.contains("同轮可回复并执行多个 steps"))
        }
    }

    @Test fun relationshipCuriosityCanStartWithOldDetailsOrOnAnOrdinaryDay() {
        val direct = proactiveDecisionInstruction("curious-private", directPrivateChat = true)
        val autonomous = proactiveDecisionInstruction("curious-solo", directPrivateChat = false)
        for (prompt in listOf(direct, autonomous)) {
            assertTrue(prompt.contains("我自己又想起了什么"))
            assertTrue(prompt.contains("一个旧细节、今天自己的见闻"))
            assertTrue(prompt.contains("没回话、或心情很好"))
            assertTrue(prompt.contains("read_self_preface 的所思、所重、所愿或所行"))
            assertTrue(prompt.contains("挑当下真正浮现的写入 privateIdeas"))
        }
    }

    @Test fun privateFutureContactNeedsPersistedScheduleInBothLifeEntrances() {
        val privateChat = proactiveDecisionInstruction("future-private", directPrivateChat = true)
        val autonomous = proactiveDecisionInstruction("future-autonomous", directPrivateChat = false)
        for (guidance in listOf(privateChat, autonomous)) {
            assertTrue(guidance.contains("需要稍后做的事可在同轮用 tool=plan_personal_activity"))
            assertTrue(guidance.contains("plan_personal_activity"))
            assertTrue(guidance.contains("dueAt"))
            assertTrue(guidance.contains("念头或口头约定不算排期"))
            assertTrue(guidance.contains("已有 planId 沿用、改期或取消"))
        }
    }

    @Test fun privateChatSeparatesReadySpeechFromActionsThatStillNeedReceipts() {
        val privateTurn = proactiveDecisionInstruction("ready-speech",
            directPrivateChat = true, selectedTools = setOf("control_volume", "web_search"))
        assertTrue(privateTurn.contains("用 action=message 加 text/bubbles，独立工具放在 steps"))
        assertTrue(privateTurn.contains("若要等执行结果才能说，先执行并等真实回执"))
        val independentTurn = proactiveDecisionInstruction("ready-speech",
            directPrivateChat = false, selectedTools = setOf("control_volume", "web_search"))
        assertFalse(independentTurn.contains("先交付回复"))
    }

    @Test fun privateChatContractCanChooseVoiceReplyThenARealIncomingCall() {
        val instruction = proactiveDecisionInstruction("multi-action-private-chat",
            directPrivateChat = true)
        assertTrue(instruction.contains("steps="))
        assertTrue(instruction.contains("start_call"))
        assertTrue(instruction.contains("requiresPreviousSuccess"))
        assertTrue(instruction.contains("接通后"))
        assertTrue(instruction.contains("主动来电"))
        // A reply with speech bubbles and a call still produces ONE ordered
        // decision; the voice renderer cannot consume its selected side step.
        val raw = JSONObject()
            .put("action", "message")
            .put("bubbles", org.json.JSONArray().put(JSONObject()
                .put("text", "我现在想打给你").put("delivery", "voice")))
            .put("steps", org.json.JSONArray().put(JSONObject()
                .put("tool", "start_call")
                .put("args", JSONObject().put("text", "现在接通啦"))
                .put("requiresPreviousSuccess", true)))
        val method = ProactivePerceptionRuntime::class.java.declaredMethods.first {
            it.name == "parseDecision" && it.parameterCount == 2
        }.apply { isAccessible = true }
        val parsed = method.invoke(ProactivePerceptionRuntime, raw.toString(), false)!!
        val steps = parsed.javaClass.getDeclaredField("sideActions")
            .apply { isAccessible = true }.get(parsed) as org.json.JSONArray
        assertEquals(1, steps.length())
        assertEquals("start_call", steps.getJSONObject(0).getString("tool"))
        assertEquals("现在接通啦", steps.getJSONObject(0).getJSONObject("args").getString("text"))
        assertTrue(steps.getJSONObject(0).getBoolean("requiresPreviousSuccess"))
    }

    @Test fun autonomousLifeOffersExplorationWithoutPretendingSearchHasHappened() {
        val p = proactiveDecisionInstruction("independent-topic-test")
        assertTrue(p.contains("web_search"))
        assertTrue(p.contains("background_phone"))
        assertFalse(p.contains("read_xiaohongshu"))
        assertTrue(p.contains("image_search"))
        assertTrue(p.contains("检索和浏览没有返回正文前不自称读过"))
        // Independent curiosity is available without waiting for a new user request.
        assertTrue(p.contains("对方没有发新消息时也可以主动开口"))
    }

    @Test fun autonomousDiscoveryReadsRegisteredToolLinesWithoutInventingPermissions() {
        val catalog = listOf(
            "- web_search：已接通外部文本检索",
            "- image_search 目前没有配置密钥",
            "- background_phone：已注册的真实手机操作",
            "- read_xiaohongshu：旧版已停用",
            "  当前可复用阅读会话=false",
            "- send_private_message：向用户发消息",
            "- capture_screen：需要授权",
        ).joinToString("\n")
        val rendered = CompanionActionRuntime.discoveryToolLines(catalog)
        assertTrue(rendered.contains("web_search"))
        assertTrue(rendered.contains("image_search 目前没有配置"))
        assertTrue(rendered.contains("background_phone"))
        assertFalse(rendered.contains("read_xiaohongshu"))
        assertFalse(rendered.contains("当前可复用阅读会话=false"))
        assertFalse(rendered.contains("send_private_message"))
        assertFalse(rendered.contains("capture_screen"))
        assertEquals("", CompanionActionRuntime.discoveryToolLines("- send_private_message"))
    }

    @Test fun quietDecisionIsValidWithoutSpeech() {
        val quiet = JSONObject("""{"action":"silent","reason":"我现在需要自己想想"}""")
        assertEquals("silent", CharacterDecisionProtocol.chatAction(quiet))
        assertNull(ModelStructuredOutput.completedReplyText(quiet.toString()))
    }

    @Test fun aReplyCanBeDecidedBeforeItsWording() {
        val plan = JSONObject("""{"action":"reply","speechIntent":"反过来问她为什么这样想"}""")
        assertEquals("reply", CharacterDecisionProtocol.chatAction(plan))
        assertEquals("反过来问她为什么这样想", CharacterDecisionProtocol.speechIntent(plan))
        assertFalse(CharacterDecisionProtocol.usesSeparateExpression("正在私聊"))
        assertFalse(CharacterDecisionProtocol.usesSeparateExpression("正在电话中"))
    }

    @Test fun expressionIntentKeepsThePlannersTailConditions() {
        val intended = "甲".repeat(850) + "；但没有真正回执前不要说已经完成，也不要代替她确认。"
        val plan = JSONObject().put("action", "reply").put("speechIntent", intended)
        assertEquals(intended, CharacterDecisionProtocol.speechIntent(plan))
        assertEquals("reply", CharacterDecisionProtocol.chatAction(plan))
    }

    @Test fun semanticCorrectionBelongsToTheModelsSelectedMove() {
        val playfulProposal = JSONObject()
            .put("type", "tease")
            .put("candidate", "你是想让我直接打电话过去？")
            .put("confidence", 0.41)
        val correction = "你没有get到我什么意思"
        val modelTease = DialogueMoveEngine.resolve(
            playfulProposal, "继续逗她并猜她真正想表达什么", correction)
        assertEquals(DialogueMoveType.TEASE, modelTease.type)
        assertEquals(RepairFormat.NONE, modelTease.repairFormat)
        assertEquals("", modelTease.groundingDecision)

        val modelRepair = DialogueMoveEngine.resolve(
            JSONObject().put("type", "other_initiated_repair")
                .put("commonGroundDecision", "reject")
                .put("repairFormat", "open")
                .put("maxBubbles", 3),
            "原来是我理解偏了", "今天天气很好")
        assertEquals(DialogueMoveType.OTHER_INITIATED_REPAIR, modelRepair.type)
        assertEquals("reject", modelRepair.groundingDecision)
        assertEquals(3, modelRepair.maxBubbles)
    }

    @Test fun modelSelectedCandidateRepairRequiresNoLexicalOrConfidenceGate() {
        val proposal = JSONObject()
            .put("type", "candidate_understanding")
            .put("repairFormat", "candidate")
            .put("candidate", "你是说我应该直接打过去？")
            .put("confidence", 0.82)
        val move = DialogueMoveEngine.resolve(proposal, "", "不是，你没get到我意思")
        assertEquals(DialogueMoveType.CANDIDATE_UNDERSTANDING, move.type)
        assertEquals(RepairFormat.CANDIDATE, move.repairFormat)
        assertEquals("你是说我应该直接打过去？", move.candidate)
    }

    @Test fun repeatingSamePrivateStateIsNotANewDelta() {
        val basis = JSONObject().put("focus", "用户刚才否定了我的理解")
            .put("unsaidWhy", "先不把尴尬说出口")
        val appraisal = JSONObject().put("meaning", "她在纠正我的误解")
            .put("responseAim", "先修复")
            .put("interactionMove", "repair")
        val emotion = JSONObject().put("feeling", "有点尴尬")
            .put("cause", "意识到自己理解错了").put("strength", 2)
        val previous = JSONObject()
            .put("emotion", JSONObject(emotion.toString()))
            .put("causalTransitions", org.json.JSONArray().put(JSONObject()
                .put("innerThoughtBasis", JSONObject(basis.toString()))
                .put("appraisal", JSONObject(appraisal.toString()))))
        val same = PrivateStateDeltaEngine.evaluate(
            previous, JSONObject().put("emotion", JSONObject(emotion.toString())),
            appraisal, basis, "刚才确实是我会错意了",
        )
        assertFalse(same.meaningful)
        val changedEmotion = JSONObject(emotion.toString()).put("feeling", "松了口气")
        val changed = PrivateStateDeltaEngine.evaluate(
            previous, JSONObject().put("emotion", changedEmotion),
            appraisal, basis, "好，原来是这样",
        )
        assertTrue(changed.meaningful)
        assertTrue(changed.emotionChanged)
    }

    @Test fun freshlyAuthoredPrivateChangeAfterNewUserFeedbackNeedsNoFakeEmotionOrExtraModel() {
        val previous = JSONObject().put("causalTransitions", org.json.JSONArray().put(
            JSONObject().put("innerThoughtBasis", JSONObject()
                .put("focus", "正在帮她解释题目")
                .put("change", "想尽可能讲清楚"))))
        val basis = JSONObject().put("focus", "她说我的回复太长让她眼睛不舒服")
            .put("change", "才意识到自己忙着解释却没注意到她不想继续")
        val thought = "她已经说得很清楚了，我刚才还在啰嗦什么呀。"
        val oldGate = PrivateStateDeltaEngine.evaluate(previous, null, null, basis, thought)
        assertFalse(oldGate.privateResidue)
        val newMessage = PrivateStateDeltaEngine.evaluate(
            previous, null, null, basis, thought, hasFreshUserMessage = true)
        assertTrue(newMessage.focusChanged)
        assertTrue(newMessage.privateResidue)
        assertEquals(thought, CharacterHeartVoicePolicy.keepOrBlank(
            thought, outward = "好，不讲长篇了。", basis = basis,
            delta = newMessage, hasFreshEvidence = true))
        // A repeated focus is not a new psychological event.
        val repeated = PrivateStateDeltaEngine.evaluate(
            JSONObject().put("causalTransitions", org.json.JSONArray().put(
                JSONObject().put("innerThoughtBasis", basis))),
            null, null, basis, thought, hasFreshUserMessage = true)
        assertFalse(repeated.meaningful)
        assertEquals("", CharacterHeartVoicePolicy.keepOrBlank(
            thought, basis = basis, delta = repeated, hasFreshEvidence = true))
    }

    @Test fun newAuthoredVoiceOnSameTopicSurvivesFreshInteraction() {
        val basis = JSONObject().put("focus", "同一话题").put("change", "仍在意")
        val previous = JSONObject().put("causalTransitions", org.json.JSONArray().put(
            JSONObject().put("innerThoughtBasis", basis).put("innerThought", "想知道后面如何")))
        val thought = "还是想等一会，听听她怎么说。"
        val delta = PrivateStateDeltaEngine.evaluate(previous, null, null, basis, thought, hasFreshUserMessage = true)
        assertTrue(delta.meaningful)
        assertEquals(thought, CharacterHeartVoicePolicy.keepOrBlank(thought, basis = basis, delta = delta, hasFreshEvidence = true))
        val quiet = PrivateStateDeltaEngine.evaluate(previous, null, null, basis, thought)
        assertFalse(quiet.meaningful)
    }

    @Test fun aGroupIsQuietOnlyWhenSilenceIsExplicitlyChosen() {
        assertTrue(CharacterDecisionProtocol.groupIsExplicitlySilent("""{"action":"silent","reason":"大家都在忙","turns":[]}"""))
        assertFalse(CharacterDecisionProtocol.groupIsExplicitlySilent("""{"turns":[]}"""))
        assertFalse(CharacterDecisionProtocol.groupIsExplicitlySilent("""{"action":"silent","turns":[{"characterId":"a"}]}"""))
    }

    @Test fun invalidAndUnknownToolsAreNotValidChoices() {
        assertNull(CharacterDecisionProtocol.chatAction(JSONObject("""{"action":"tool","text":"已经完成"}""")))
        assertNull(CharacterDecisionProtocol.chatAction(JSONObject("""{"action":"delete_everything","text":"完成"}""")))
        assertEquals("tool", CharacterDecisionProtocol.chatAction(JSONObject("""{"action":"tool","tool":"get_battery","args":{}}""")))
    }
    @Test fun leanExpressionKeepsMeaningEmotionAndRelationshipInsteadOfOnlySpeechIntent() {
        val handoff = CharacterDecisionProtocol.expressionContext(
            JSONObject().put("meaning", "她希望我也主动联系").put("responseAim", "回应她的失望"),
            JSONObject().put("emotion", JSONObject().put("feeling", "有些歉疚")
                .put("cause", "确实没主动打电话").put("restraint", "不乱许诺")),
            "", "之前还惦记着她", "日常称呼=宝宝")
        assertTrue(handoff.contains("她希望我也主动联系"))
        assertTrue(handoff.contains("有些歉疚"))
        assertTrue(handoff.contains("不乱许诺"))
        assertTrue(handoff.contains("日常称呼=宝宝"))
    }
    @Test fun focusedExpressionKeepsPersonalFeelingWithoutReceivingPsychologicalAnalysisAsAnAssignment() {
        val handoff = CharacterDecisionProtocol.expressionContext(
            JSONObject().put("meaning", "完整的心理归因")
                .put("responseAim", "消除她所有的焦虑")
                .put("commonGroundUpdate", "需要逐项回应的关系分析")
                .put("uncertainty", "不能确定她是否想听建议"),
            JSONObject().put("emotion", JSONObject().put("feeling", "有些担心")
                .put("restraint", "不替她做决定")), "", "", "", includeAppraisalDetails = false)
        assertTrue(handoff.contains("有些担心"))
        assertTrue(handoff.contains("不替她做决定"))
        assertTrue(handoff.contains("不能确定她是否想听建议"))
        assertFalse(handoff.contains("完整的心理归因"))
        assertFalse(handoff.contains("消除她所有的焦虑"))
        assertFalse(handoff.contains("需要逐项回应的关系分析"))
        assertFalse(handoff.contains("可选 appraisal.expression"))
    }
    @Test fun complicatedUnspokenConflictCanRemainLayeredWithoutForcingEveryThoughtLong() {
        val basis = JSONObject().put("focus", "刚才的玩笑") 
            .put("conflict", "想接梗，但又怕她刚才不高兴")
            .put("unsaidWhy", "还没决定该不该说")
        val inner = JSONObject().put("emotion", JSONObject()
            .put("feeling", "有些雀跃").put("cause", "想到了有趣的回应")
            .put("otherFeeling", "又担心破坏此刻气氛"))
        val delta = PrivateStateDelta(
            focusChanged = true, appraisalChanged = false, emotionChanged = true,
            motiveChanged = false, conflictChanged = true,
            commonGroundChanged = false, privateResidue = true, fingerprint = "mixed-1",
        )
        val thought = "我其实很想把这个玩笑接下去，但她刚才那句又让我拿不准。我也不是真的非要逗她笑，只是脑子里突然冒出了一个念头，觉得会很有趣。" +
            "现在想想，或许先看她还有没有继续聊的兴致会更好。不过这不意味着我真的想把这份好奇压下去，我只是还没决定。其实我也有点不服气，明明是件小事，我为什么非要想那么多？可再往下想，又觉得这种迟疑确实和我们刚才发生的事有关。也许我最后还是会忍不住接那个梗。"
        assertTrue(thought.length > 140)
        val layered = CharacterHeartVoicePolicy.keepOrBlank(
            thought = thought, innerLife = inner, basis = basis, delta = delta, hasFreshEvidence = true)
        assertTrue(layered.length > 140)
        assertTrue(layered.length <= 320)
        val quick = CharacterHeartVoicePolicy.keepOrBlank(
            thought = thought, basis = JSONObject().put("focus", "刚才那句话").put("unsaidWhy", "还没说"),
            delta = delta, hasFreshEvidence = true)
        assertTrue(quick.length <= 141)
    }
    @Test fun aGenuinePlayfulInnerSceneCanUnfoldWithoutTurningIntoAnAnswer() {
        val basis = JSONObject()
            .put("focus", "对方抛来一个无厘头的问题")
            .put("change", "从惊讶到试着接梗")
            .put("unsaidWhy", "心里还在权衡一个没说出来的小玩笑")
            .put("spontaneousTurn", "先认真想了想，又突然有个调皮的念头，自己觉得好笑")
        val delta = PrivateStateDelta(
            focusChanged = true, appraisalChanged = false, emotionChanged = false,
            motiveChanged = false, conflictChanged = false, commonGroundChanged = false,
            privateResidue = true, fingerprint = "funny-pivot",
        )
        val thought = listOf(
            "哎这个问题真能问出来。怎么想到的？",
            "先想想，正经回答好像也有道理，不过怎么都觉得少点什么。",
            "等等……我突然想到一个离谱答案。要是真说出来她会不会笑？",
            "不对不对，我好像更想看她听到以后是什么反应。算了，试一下？",
        ).joinToString("\n\n").repeat(4)
        val kept = CharacterHeartVoicePolicy.keepOrBlank(
            thought = thought, outward = "我有个答案。",
            basis = basis, delta = delta, hasFreshEvidence = true,
        )
        assertTrue(kept.length > 320)
        assertTrue(kept.length <= 600)
        assertTrue(kept.contains("\n\n"))
        val unchanged = CharacterHeartVoicePolicy.keepOrBlank(
            thought = thought, outward = "我有个答案.", basis = basis,
            delta = delta.copy(focusChanged = false, privateResidue = true,
                appraisalChanged = false, emotionChanged = false),
            hasFreshEvidence = true,
        )
        assertEquals("", unchanged)
    }

    @Test fun imageOnlyReplyIsAValidDecisionButStillNeedsARealStickerId() {
        assertEquals("reply", CharacterDecisionProtocol.chatAction(JSONObject()
            .put("action", "reply").put("stickerOnly", true).put("stickerId", "actual-shelf-id")))
        assertNull(CharacterDecisionProtocol.chatAction(JSONObject()
            .put("action", "reply").put("stickerOnly", true)))
    }
}
