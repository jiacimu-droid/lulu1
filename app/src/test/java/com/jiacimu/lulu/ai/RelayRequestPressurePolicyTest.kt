package com.jiacimu.lulu.ai

import org.junit.Assert.*
import org.junit.Test
import com.jiacimu.lulu.data.CharacterLifeSelfReview
import com.jiacimu.lulu.data.MemoryWorkingSet
import com.jiacimu.lulu.data.UserDevicePerception

class RelayRequestPressurePolicyTest {
    @Test fun shortRequestRecoveryDoesNotDropTheOnlyFullPhoneTranscript() {
        val history = com.jiacimu.lulu.system.PhonePromptProjection.transcriptHeading +
            "\n用户 eventId=voice-unit-user-1：已经说过的完整话\n  【原话里引用的一行】\n" +
            "角色 eventId=voice-unit-agent-1：回应"
        val facts = "【其他背景】\n${"旧材料\n".repeat(9_000)}$history\n【其他资料】\n" +
            "更早的背景\n".repeat(2_000)
        val compact = RelayRequestPressurePolicy.compactActorSceneFacts(facts, "本轮原话")
        assertTrue(compact.contains(history))
        assertTrue(compact.contains("本轮原话"))
        assertTrue(compact.length < facts.length)
    }

    @Test fun bothSceneCompactorsKeepThisRoundsPhoneEvidence() {
        val device = "${UserDevicePerception.PHONE_EVIDENCE_HEADING}\n" +
            "主屏=亮屏；设备交互=可交互；系统锁屏=未锁屏\n" +
            "应用交互=刚刚有应用交互事件\n手机姿态=近竖直\n用户是否睡着留作未知"
        val facts = "【较早背景】\n${"旧记录\n".repeat(10_000)}$device\n" +
            "【其他计划】\n${"其他记录\n".repeat(10_000)}"
        assertTrue(RelayRequestPressurePolicy.compactActorSceneFacts(facts).contains(device))
        assertTrue(RelayRequestPressurePolicy.compactLiveSceneFacts(facts).contains(device))
    }

    @Test fun localAcpPromptLimitRecoveryAndLiveCompactionRespectBoundaries() {
        val target = RelayRequestPressurePolicy.LOCAL_ACP_LIVE_TEXT_TARGET_BYTES
        assertTrue(RelayRequestPressurePolicy.canRecoverLocalPromptLimit(true, "local_acp_prompt_too_large"))
        assertFalse(RelayRequestPressurePolicy.canRecoverLocalPromptLimit(false, "local_acp_prompt_too_large"))
        assertFalse(RelayRequestPressurePolicy.canRecoverLocalPromptLimit(true, "context_length_exceeded"))
        assertTrue(RelayRequestPressurePolicy.shouldCompactLocalAcpRequest("聊天回复", target + 1, localAcp = true, fullActor = true))
        assertFalse(RelayRequestPressurePolicy.shouldCompactLocalAcpRequest("电话回复", target + 1, localAcp = true, fullActor = true))
        assertFalse(RelayRequestPressurePolicy.shouldCompactLocalAcpRequest("聊天回复", target, localAcp = true, fullActor = true))
        assertFalse(RelayRequestPressurePolicy.shouldCompactLocalAcpRequest("聊天回复", target + 1, localAcp = false, fullActor = true))
    }
    @Test fun localAcpProtectionIsScopedToKnownLoopbackBridge() {
        assertTrue(RelayRequestPressurePolicy.isLocalAcp("http://127.0.0.1:8765/v1", "gemini-4-hydrogen"))
        assertTrue(RelayRequestPressurePolicy.isLocalAcp("http://localhost:8765/v1", "agy-default"))
        assertFalse(RelayRequestPressurePolicy.isLocalAcp("https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-hydrogen"))
        assertFalse(RelayRequestPressurePolicy.isLocalAcp("http://localhost:1234/v1", "gemini-4-hydrogen"))
        assertFalse(RelayRequestPressurePolicy.isLocalAcp("http://localhost:8765/v1", "other-model"))
        assertEquals(7, RelayRequestPressurePolicy.localAcpTextBytes("汉字", "a", emptyList()))
    }

    @Test fun localAcpLongTextIsMeasuredButNotPreemptivelyReduced() {
        val system = "汉".repeat(90_000)
        val current = "完整当前用户消息"
        val bytes = RelayRequestPressurePolicy.localAcpTextBytes(system, current, emptyList())
        assertTrue(bytes > 263 * 1024)
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend("后台主动感知", bytes))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend("聊天回复", bytes))
    }

    @Test fun compactPolicyIsLimitedToLiveLocalRepliesWithoutReceiptContinuation() {
        val url = "http://127.0.0.1:8765/v1"
        val model = "gemini-4-hydrogen"
        assertTrue(RelayRequestPressurePolicy.compactLiveReply(url, model, true, false))
        assertFalse(RelayRequestPressurePolicy.compactLiveReply(url, model, false, false))
        assertFalse(RelayRequestPressurePolicy.compactLiveReply(url, model, true, true))
        assertFalse(RelayRequestPressurePolicy.compactLiveReply(
            "https://generativelanguage.googleapis.com/v1beta/openai", model, true, false))
        val target = RelayRequestPressurePolicy.LOCAL_ACP_LIVE_TEXT_TARGET_BYTES
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend("后台主动感知", target, true))
        assertTrue(RelayRequestPressurePolicy.shouldCompactBeforeSend("后台主动感知", target + 1, true))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend("电话回复", target + 1, true))
    }

    @Test fun autonomousTurnPrecompactsOnKnownLocalBridgeWithoutPretendingThereWasChat() {
        val policy = RelayRequestPressurePolicy
        val autonomous = "后台主动感知"
        val local = policy.isLocalAcp("http://127.0.0.1:8765/v1", "gemini-4-hydrogen")
        val target = policy.LOCAL_ACP_LIVE_TEXT_TARGET_BYTES
        val eligible = policy.compactBackgroundBridge(autonomous, local, fullActor = true)
        assertTrue(eligible)
        assertFalse(policy.shouldCompactBeforeSend(autonomous, target, eligible))
        assertTrue(policy.shouldCompactBeforeSend(autonomous, target + 1, eligible))
        assertFalse(policy.compactBackgroundBridge(autonomous, localAcp = false, fullActor = true))
        assertFalse(policy.compactBackgroundBridge(autonomous, local, fullActor = false))
        assertFalse(policy.compactBackgroundBridge("电话回复", local, fullActor = true))
        assertTrue(policy.isLocalPromptLimit("local_acp_prompt_too_large"))
        assertFalse(policy.isLocalPromptLimit("context_length_exceeded"))
        assertFalse(policy.isLocalPromptLimit(""))
        val active = "保留本人此刻的挂心与目标\n".repeat(650)
        val sections = listOf("成长与持续动机" to active, MemoryWorkingSet.SUMMARY to "旧事\n".repeat(24_000))
        val result = policy.compactForLocalAcp(sections, 50_000, 100_000, preserveActiveLife = true).toMap()
        assertEquals(active, result["成长与持续动机"])
        assertTrue(result.getValue(MemoryWorkingSet.SUMMARY).length < sections.last().second.length)
    }

    @Test fun oversizedLiveContextCanFitWithoutChangingDialogueOrCurrentEvidence() {
        val policy = RelayRequestPressurePolicy
        val observed = "【真实感知到的互动与世界事件｜按先后一起理解，不只盯着聊天】\n" +
            "- evidenceId=valid-result；未确认完成，仍待核实。"
        val photo = "【本轮真实画面】最后附带的截图对应回执ID=active-frame；按原图理解。"
        val required = "【本轮仍未回应的真实新消息】\n请不要取消原来的约定。"
        val tool = "【候选工具调用参数】\n- read_book：使用真实 readingBookId。"
        val scene = listOf("【很早的可选事件】\n" + "旧资料。\n".repeat(12_000),
            observed, photo, required, tool).joinToString("\n")
        val history = listOf(ModelConversationMessage(ModelConversationMessage.Role.ASSISTANT, "我记得这件事。"))
        val user = "我刚才说的是暂停一次。"
        val sections = listOf(
            "角色人设" to "完整人物设置。".repeat(4_000),
            "核心记忆" to "完整核心记忆。".repeat(1_000),
            MemoryWorkingSet.EVIDENCE to "旧的无关回忆片段。\n".repeat(4_000),
        )
        fun render(input: List<Pair<String, String>>) = input.joinToString("\n\n") { it.second }
        val originalHistory = ActorSceneWirePolicy.history(emptyList(), scene, history)
        val compactScene = policy.compactLiveSceneFacts(scene)
        val wireHistory = ActorSceneWirePolicy.history(emptyList(), compactScene, history)
        val otherBytes = policy.localAcpTextBytes("", user, wireHistory)
        val compactSections = policy.compactForLocalAcp(sections, otherBytes, policy.LOCAL_ACP_LIVE_TEXT_TARGET_BYTES)

        assertTrue(policy.localAcpTextBytes(render(sections), user, originalHistory) > 330_000)
        assertTrue(policy.localAcpTextBytes(render(compactSections), user, wireHistory) <= policy.LOCAL_ACP_LIVE_TEXT_TARGET_BYTES)
        assertEquals(sections.take(2), compactSections.take(2))
        assertEquals(history, wireHistory.drop(1))
        listOf(observed, photo, required, tool).forEach { assertTrue(compactScene.contains(it)) }
    }

    @Test fun oversizedPhoneTaskFitsAfterReplacingOnlyItsVerboseToolInstructions() {
        val policy = RelayRequestPressurePolicy
        val locked = "人".repeat(43_000)
        val task = "指".repeat(37_141) // 111,423 UTF-8 bytes in the reported phone task
        val sections = listOf("角色人设" to locked, "本轮任务指令" to task)
        val otherBytes = 18_000
        val reduced = policy.compactPhoneForLocalAcp(sections, otherBytes) { "通话协议".repeat(500) }
        assertEquals(locked, reduced.first().second)
        val system = reduced.joinToString("\n\n") { it.second }
        assertTrue(system.toByteArray(Charsets.UTF_8).size + otherBytes <= policy.LOCAL_ACP_SAFE_TEXT_BYTES)
        val small = listOf("本轮任务指令" to "原电话协议")
        assertEquals(small, policy.compactPhoneForLocalAcp(small, otherBytes) { error("unexpected fallback") })
    }

    @Test fun compactPhoneSceneRetainsMultilineSpeechAndItsMetadata() {
        val turn = "【通话交互信息】\n用户说：先别挂断。\n我还没说完。"
        val facts = "【旧现场记录】\n" + "旧的观察\n".repeat(5000) + turn +
            "\n【稍早的背景材料】\n" + "背景\n".repeat(6000)
        val reduced = RelayRequestPressurePolicy.compactActorSceneFacts(facts, turn)
        assertTrue(reduced.contains(turn))
        assertTrue(reduced.length < facts.length)
        assertEquals(turn, RelayRequestPressurePolicy.compactActorSceneFacts(turn, turn))
    }

    @Test fun sharedToolTargetIdsAndActualPhoneWordsSurviveLocalSceneProjection() {
        val actual = "【本轮实际互动原话】\n不要替我取消这个约定。\n我还没说完。"
        val catalogue = "【候选工具调用参数】\n- read_book，args={readingBookId:真实ID}"
        val ids = "【本轮真实工具对象ID】\n- readingBookId=book-real"
        val facts = listOf(
            "【过去无关的资料】\n" + "旧资料。\n".repeat(10_000),
            catalogue, ids, actual, "【其他旧记录】\n" + "旧经历。\n".repeat(10_000),
        ).joinToString("\n")
        val reduced = RelayRequestPressurePolicy.compactActorSceneFacts(facts, actual)
        assertTrue(reduced.length < facts.length)
        assertTrue(reduced.contains(catalogue))
        assertTrue(reduced.contains(ids))
        assertTrue(reduced.contains(actual))
        assertEquals(1, reduced.split(actual).size - 1)
    }

    @Test fun localAcpDiagnosticCannotBecomeRoleSpeech() {
        try {
            RelayRequestPressurePolicy.rejectLocalAcpDiagnostic("无法完成该请求：输入内容被截断 <truncated 71567 bytes>")
            fail("truncation diagnostic accepted")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("输入被截断"))
        }
        RelayRequestPressurePolicy.rejectLocalAcpDiagnostic("日志里出现了 <truncated 123 bytes> 这个标记。")
    }

    @Test fun normalAndReducedScenesKeepTheRolesCurrentLifeReview() {
        val review = CharacterLifeSelfReview.HEADING +
            "\n本人自己的日程已复查，接下来想回看一段真实交流。"
        val facts = listOf(
            review,
            "【当前实际同场】\n" + "当前场景的实际观察。\n".repeat(650),
            "【本轮仍未回应的真实新消息】\n" + "当前真实输入证据。\n".repeat(650),
            "【本轮数字世界程序事件｜不可改写】\n" + "实际发生的事件。\n".repeat(650),
            "【当前已承担的目标与统一验收入口】\n" + "现有任务真实状态。\n".repeat(650),
            "【之前的生活记录】\n" + "旧材料。\n".repeat(650),
        ).joinToString("\n")
        val reduced = RelayRequestPressurePolicy.compactActorSceneFacts(facts)
        assertTrue(reduced.contains(review))
        assertTrue(reduced.contains("当前真实输入证据。"))
        assertTrue(reduced.length < facts.length)
    }

    @Test fun evenAnOversizedActorTurnIsNotPreemptivelyTrimmed() {
        // Bytes measure transport size, not tokens; a billed-per-request model
        // should see the full live scene unless the upstream actually refuses it.
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 1_000_000))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 500_000))
    }

    @Test fun exceptional503RecoveryKeepsEveryRegisteredToolAndItsArguments() {
        val catalogue = "【本人可选择的能力目录｜私聊、在线窗口和后台独自感知共用】\n" +
            "收藏与生活记录：read_self_preface、read_self_todo、write_phone_memo"
        val examples = "【何时想做即可选择的真实工具及参数线索｜需按现场ID和配置核实】\n" +
            "自主查看主人自序 read_self_preface(area=thoughts|values|wishes|todo；" +
            "用户正等本次结果时填reportToUser=true)"
        val action = "【选择与行动】一次决定可使用已注册能力及 steps。"
        val exploration = "【此刻外部探索真实工具与配置】\n" +
            "- web_search(op=search|read)；- background_phone(action=launch|observe)"
        val old = "【旧的生活回顾】\n" + "较早历史。\n".repeat(9_000)
        val facts = listOf(old, catalogue, examples, action, exploration,
            "【最近自己经历的生活】\n刚刚与主人谈到日记").joinToString("\n")
        val reduced = RelayRequestPressurePolicy.compactActorSceneFacts(facts)
        assertTrue(reduced.length < facts.length)
        for (essential in listOf(catalogue, examples, action, exploration)) {
            assertTrue("Missing protected live tool contract: $essential", reduced.contains(essential))
        }
        assertTrue(reduced.contains("刚刚与主人谈到日记"))
    }

    @Test fun fullRoleAuthoritySurvivesEvenWhenLargerThanFormerSceneCap() {
        val old = "【较早的零散阅读】\n" + "可替换的旧摘录。\n".repeat(6_000)
        val live = "【本轮仍未回应的真实新消息】\n" +
            "用户这次的完整原话不能被裁断。".repeat(800)
        val commitments = "【当前已承担的目标与统一验收入口】\n" +
            "taskId=real-unfinished-1；真正验收条件不能删去。".repeat(120)
        val tools = "【本人可选择的能力目录｜私聊、在线窗口和后台独自感知共用】\n" +
            "read_self_preface、read_self_todo、background_phone"
        val facts = listOf(old, live, commitments, tools).joinToString("\n")
        val result = RelayRequestPressurePolicy.compactActorSceneFacts(facts)
        assertTrue(result.length > 14_000) // No budget is allowed to cut live facts.
        assertTrue(result.contains(live))
        assertTrue(result.contains(commitments))
        assertTrue(result.contains(tools))
        assertFalse(result.contains("可替换的旧摘录。\n".repeat(1_000)))
    }

    @Test fun emergencyRelayFallbackNeverCutsAuthoritativeActorSections() {
        val labels = listOf("核心记忆", "未完成责任", "当前状态",
            "跨场景连续性锚点", "成长与持续动机",
            "本人可见的社交与数字世界现场", "当前真实游戏能力",
            "角色视频能力和通话实况", "当前数字人物与QQ好友权威登记",
            "任务规则/工具协议", "本轮任务指令", "权威现实时钟",
            "角色人设", "当前人物关系")
        val authoritative = labels.map { label ->
            label to "原始有效信息:$label；字段条件完整保留。".repeat(270)
        }
        val result = RelayRequestPressurePolicy.compactSectionPairs(
            authoritative + ("已读材料与可修订的理解" to "遥远的历史片段。".repeat(2_000))
        ).toMap()
        authoritative.forEach { (label, content) ->
            assertEquals("Authoritative section was clipped: $label", content, result[label])
        }
        assertTrue(result.getValue("已读材料与可修订的理解").length <
            "遥远的历史片段。".repeat(2_000).length)
    }

    @Test fun compactRelayKeepsLiveClockEvenWhenOldHistoryIsDropped() {
        val clock = CharacterClockAuthority.render(
            java.time.Instant.parse("2026-11-12T01:39:00Z"),
            java.time.ZoneId.of("Asia/Shanghai"))
        val reduced = RelayRequestPressurePolicy.compactSectionPairs(listOf(
            "权威现实时钟" to clock,
            "本轮背景依据" to "昨晚凌晨两点的旧聊天。\n".repeat(1_500),
        ))
        assertEquals(clock, reduced.single { it.first == "权威现实时钟" }.second)
        assertTrue(reduced.single { it.first == "权威现实时钟" }.second
            .contains("2026-11-12T09:39:00+08:00"))
    }

    @Test fun twentyTurnTranscriptSurvivesBackgroundRelayMemoryPressureUnabridged() {
        val complete = "【完整交流】\\n" + "原始人物对话与独立行动证据，不能缩写。\\n".repeat(5_000) +
            "最后一轮的纠正：已经明确拒绝，不允许当作同意"
        val compacted = RelayRequestPressurePolicy.compactSectionPairs(listOf(
            MemoryWorkingSet.RECENT to complete,
            "本轮背景依据" to ("较早现场资料\\n".repeat(8_000)),
            MemoryWorkingSet.SUMMARY to ("旧的回忆摘要\\n".repeat(2_000)),
        )).toMap()
        assertEquals(complete, compacted.getValue(MemoryWorkingSet.RECENT))
        assertTrue(compacted.getValue("本轮背景依据").length <
            "较早现场资料\\n".repeat(8_000).length)
        assertTrue(compacted.getValue(MemoryWorkingSet.SUMMARY).length <
            "旧的回忆摘要\\n".repeat(2_000).length)
    }

    @Test fun separatedNativeRelationshipsRemainWholeUnderRequestPressure() {
        val relationship = "只针对当前对象的关系约定与具体条件\n".repeat(500) +
            "最后的条件：明确拒绝本次以后再调整，不能推断全局拒绝主动关心"
        val sections = RelayRequestPressurePolicy.compactSectionPairs(listOf(
            "角色人设" to "独立稳定人格", "当前人物关系" to relationship))
        assertEquals(relationship, sections.single { it.first == "当前人物关系" }.second)
    }

    @Test fun cacheSuffixMigrationDoesNotTruncateLiveActionSchema() {
        val task = "【本轮完整的行动和授权协议】" + "真实有效的后续动作参数、证据与否定条件。".repeat(350)
        val speech = "说话习惯来自本人真实交往。".repeat(350)
        val reduced = RelayRequestPressurePolicy.compactSectionPairs(listOf(
            "角色人设" to "完整稳定设定",
            "本轮任务指令" to task,
            "本轮表达证据" to speech,
            "本轮头像观察说明" to "只描述这次真实图片",
            "本轮背景依据" to ("旧动态。\n".repeat(5_000)),
        ))
        assertEquals(task, reduced.single { it.first == "本轮任务指令" }.second)
        assertEquals(speech, reduced.single { it.first == "本轮表达证据" }.second)
        assertEquals("只描述这次真实图片",
            reduced.single { it.first == "本轮头像观察说明" }.second)
        assertTrue(reduced.single { it.first == "本轮背景依据" }.second.length <
            "旧动态。\n".repeat(5_000).length)
    }

    @Test fun onlyExplicitRelayMemory503MayUseOneSmallerBackgroundRequest() {
        assertTrue(RelayRequestPressurePolicy.isMemoryGuard(503,
            "模型请求失败（503）：Relay 请求体内存保护已触发"))
        assertTrue(RelayRequestPressurePolicy.isMemoryGuard(503,
            "Relay could not allocate memory for request body"))
        assertFalse(RelayRequestPressurePolicy.isMemoryGuard(503,
            "服务端临时过载，请稍后重试"))
        assertFalse(RelayRequestPressurePolicy.isMemoryGuard(429,
            "Relay 请求体内存保护已触发"))
        assertTrue(RelayRequestPressurePolicy.canRecover("后台主动感知"))
        assertFalse(RelayRequestPressurePolicy.canRecover("电话生成"))
    }

    @Test fun compactProjectionKeepsCurrentUserVerbatimAndHonorsActualConversationRoles() {
        val current = "我不是第一次认识你。我们之前约好周六见面，这条新消息千万不能删。"
        val old = (0 until 20).map {
            ModelConversationMessage(
                if (it % 2 == 0) ModelConversationMessage.Role.USER
                    else ModelConversationMessage.Role.ASSISTANT,
                "旧聊天回合$it：" + "老故事".repeat(180))
        }
        val selected = RelayRequestPressurePolicy.compactHistory(old, 1_800)
        assertTrue(selected.isNotEmpty())
        assertTrue(selected.size < old.size)
        assertEquals(old.last(), selected.last())
        assertEquals(old.takeLast(selected.size), selected)
        val compacted = RelayRequestPressurePolicy.compactSections(listOf(
            "任务规则/工具协议" to "真实执行与回执",
            "角色身份" to "江渡本人",
            "角色人设" to "尊重关系中的历史与自主表达",
            "核心记忆" to "周六的约定仍然有效",
            "本轮背景依据" to ("早期环境".repeat(5_000) + "\n本轮新事实：有实际相遇")
        ))
        assertTrue(compacted.contains("江渡本人"))
        assertTrue(compacted.contains("周六的约定仍然有效"))
        assertTrue(compacted.contains("本轮新事实：有实际相遇"))
        assertTrue(compacted.contains("其他较早材料暂未提供"))
        assertEquals(current.toByteArray(Charsets.UTF_8).size,
            RelayRequestPressurePolicy.payloadBytes("", current, emptyList(), emptyList()))
        // Compaction affects only the older projection. The current user
        // argument remains untouched in both the first and the second request.
        val original = RelayRequestPressurePolicy.payloadBytes(
            "之前全部上下文".repeat(9_000), current, old, emptyList())
        val compactBytes = RelayRequestPressurePolicy.payloadBytes(
            compacted, current, selected, emptyList())
        assertTrue(RelayRequestPressurePolicy.savesEnough(original, compactBytes))
    }

    @Test fun countingRequestBytesIncludesUtf8ChineseAndRealPhotoData() {
        val textOnly = RelayRequestPressurePolicy.payloadBytes(
            "江渡", "喂", emptyList(), emptyList())
        assertEquals("江渡喂".toByteArray(Charsets.UTF_8).size, textOnly)
        val withImage = RelayRequestPressurePolicy.payloadBytes(
            "江渡", "喂", emptyList(), listOf("data:image/jpeg;base64," + "A".repeat(128)))
        assertTrue(withImage > textOnly)
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 500_000))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 360_000))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 263_226))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 280_000))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 196_618))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 220_000))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 160_000))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 100_001))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 100_000))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "电话生成", 500_000))
        assertFalse(RelayRequestPressurePolicy.shouldCompactBeforeSend(
            "后台主动感知", 60_000))
    }

    @Test fun relayFallbackNeverSlicesPersonaCoreCommitmentsOrWorldIdentifiers() {
        val personalRule = "不允许把用户的否定回答反过来解释。".repeat(1_200)
        val core = "已确认的长期人物关系".repeat(750)
        val obligations = "已经约好的真实承诺".repeat(650)
        val facts = ("较早的观察记录\n".repeat(900)) +
            "现在已确认的原始事实：用户明确说不希望重新来过"
        val continuity = "跨场景本人仍坚持的决定与工具依据\n".repeat(1_500)
        val expendableOldNotes = "不影响当下选择的旧花絮\n".repeat(1_500)
        val compacted = RelayRequestPressurePolicy.compactSections(listOf(
            "角色人设" to personalRule,
            "核心记忆" to core,
            "未完成责任" to obligations,
            "本轮背景依据" to facts,
            "跨场景连续性锚点" to continuity,
            "可选的旧花絮" to expendableOldNotes,
        ))
        assertTrue(compacted.contains(personalRule))
        assertTrue(compacted.contains(core))
        assertTrue(compacted.contains(obligations))
        assertTrue(compacted.contains("用户明确说不希望重新来过"))
        // Continuity anchors are protected executable identity/context, not
        // disposable old observations. The relay fallback must keep them whole.
        assertTrue(compacted.contains(continuity))
        // Only genuinely optional historical notes may be abbreviated.
        assertTrue(compacted.contains("其他较早材料暂未提供"))
        assertFalse(compacted.contains(expendableOldNotes))
    }

    @Test fun fallbackNeverCutsAStatementInHalfOrStitchesSeparatedFacts() {
        val oldest = "先确认：没有同意新增任务"
        val newer = "用户说过一条非常长的单一事实" + "旧细节".repeat(10_000)
        val latest = "刚刚的新事件：已经明确拒绝了音乐"
        val selected = RelayRequestPressurePolicy.compactSections(listOf(
            "本轮背景依据" to listOf("真实感知背景", oldest, newer, latest)
                .joinToString("\n")))
        assertTrue(selected.contains(latest))
        assertFalse(selected.contains(oldest))
        assertFalse(selected.contains("旧细节".repeat(20)))
        assertTrue(selected.contains("真实感知背景"))
    }

    @Test fun compactHistoryDoesNotCutTurnsOrRewriteRecentSpeech() {
        val enormous = ModelConversationMessage(ModelConversationMessage.Role.USER,
            "过去消息".repeat(7_000))
        val final = ModelConversationMessage(ModelConversationMessage.Role.ASSISTANT,
            "旧回答")
        assertEquals(listOf(final), RelayRequestPressurePolicy.compactHistory(
            listOf(enormous, final), 900))
        // A giant old USER history item may be omitted; the actual newest
        // user message lives outside this list and is always preserved.
        // Do not let an old oversized item disable a smaller 503 fallback.
        assertTrue(RelayRequestPressurePolicy.compactHistory(
            listOf(enormous), 900).isEmpty())
    }

    @Test fun longLatestReplySurvivesACompactRelayRequestWithoutOldChat() {
        val old = ModelConversationMessage(ModelConversationMessage.Role.USER,
            "过时的两周前讨论：先不要修改此刻的设定。")
        val latest = ModelConversationMessage(ModelConversationMessage.Role.ASSISTANT,
            "刚刚明确答应主人，周日见面；如果情况有变，先说清楚再调整。".repeat(420))
        val reduced = RelayRequestPressurePolicy.compactHistory(listOf(old, latest), 1_000)
        assertEquals(listOf(latest), reduced)
        assertEquals(ModelConversationMessage.Role.ASSISTANT, reduced.single().role)
        assertEquals(latest.content, reduced.single().content)
        assertTrue(RelayRequestPressurePolicy.compactHistory(emptyList(), 1_000).isEmpty())
    }

    @Test fun pressureRecoveryRetainsBothPlacedWorldBookSectionsAndTheirOrder() {
        val top = "顶部" + "这是关键背景".repeat(1_000)
        val bottom = "底部" + "这是关键结尾".repeat(1_000)
        val selected = RelayRequestPressurePolicy.compactSections(listOf(
            "全局世界书/TOP" to top,
            "本轮背景依据" to "旧材料".repeat(20_000),
            "角色世界书/BOTTOM" to bottom,
        ))
        assertTrue(selected.startsWith(top))
        assertTrue(selected.endsWith(bottom))
        assertTrue(selected.contains("【本轮 Relay 请求压力保护"))
    }

    @Test fun sourceAwareCompactionKeepsUrgentResponsibilityAndNewestMessages() {
        val oldReading = "【旧的阅读碎片】\n" + "旧阅读小片段。\n".repeat(2_000)
        val liveCommitment = "【当前已承担的目标与统一验收入口】\n" +
            "taskId=due-234，仍需按最新结果核查真正完成，不能把已发送当作已履约。"
        val olderLife = "【旧的生活回顾】\n" + "旧的生活文字。\n".repeat(1_500)
        val unread = "【本轮仍未回应的真实新消息】\n" +
            "messageId=fresh-user-id; 用户刚刚明确说：不要擅自替我取消计划"
        val latest = "【最近自己经历的生活】\n" + "今天刚刚真实读到的最后一条记录。"
        val facts = listOf("现场来源：真实设备\n权限：只在获授权范围内操作",
            oldReading, liveCommitment, olderLife, unread, latest).joinToString("\n")
        val reduced = RelayRequestPressurePolicy.compactSectionPairs(
            listOf("本轮背景依据" to facts)).single().second
        assertTrue(reduced.length < facts.length)
        assertTrue(reduced.length <= 14_000)
        assertTrue(reduced.contains("taskId=due-234"))
        assertTrue(reduced.contains("messageId=fresh-user-id"))
        assertTrue(reduced.contains("不要擅自替我取消计划"))
        assertTrue(reduced.contains("今天刚刚真实读到的最后一条记录"))
        assertTrue(reduced.contains("其他较早材料暂未提供"))
        assertFalse(reduced.contains("旧阅读小片段。\n".repeat(1_000)))
        assertTrue(reduced.indexOf("taskId=due-234") < reduced.indexOf("messageId=fresh-user-id"))
    }

    @Test fun titleMentioningRawEvidenceDoesNotTurnMemorySummariesIntoNewestFirst() {
        val oldSummary = "- memoryId=oldest 之前的关键理解"
        val latestSummary = "- memoryId=latest 后来才形成的摘要"
        val summary = (listOf(oldSummary) +
            (1..220).map { "- 来自不同事件的完整摘要$it；时间与来源独立" } +
            listOf(latestSummary)).joinToString("\n")
        val olderEvidence = "- eventId=first 最早的原始证据"
        val newerEvidence = "- eventId=last 最近的原始证据"
        val evidence = (listOf(olderEvidence) +
            (1..220).map { "- 另一个原始证据$it；这里的事件与来源独立" } +
            listOf(newerEvidence)).joinToString("\n")
        val compacted = RelayRequestPressurePolicy.compactSectionPairs(listOf(
            MemoryWorkingSet.SUMMARY to summary,
            MemoryWorkingSet.EVIDENCE to evidence,
        )).toMap()
        val summaryWire = compacted.getValue(MemoryWorkingSet.SUMMARY)
        val evidenceWire = compacted.getValue(MemoryWorkingSet.EVIDENCE)
        assertTrue(summaryWire.contains(oldSummary))
        assertFalse(summaryWire.contains(latestSummary))
        assertTrue(evidenceWire.contains(newerEvidence))
        assertFalse(evidenceWire.contains(olderEvidence))
        // A genuine section heading is retained; the first evidence bullet is
        // not a heading and must not be pinned ahead of newer facts.
        val withHeading = RelayRequestPressurePolicy.compactSectionPairs(listOf(
            MemoryWorkingSet.EVIDENCE to ("【来源清单】\n" + evidence)
        )).toMap().getValue(MemoryWorkingSet.EVIDENCE)
        assertTrue(withHeading.startsWith("【来源清单】"))
        assertTrue(withHeading.contains(newerEvidence))
        assertFalse(withHeading.contains(olderEvidence))
    }

    @Test fun compactProjectionRetainsSourceLabelsAndExactWireBytes() {
        val original = listOf(
            "任务规则/工具协议" to "行动由本人决定，工具按真实回执结案",
            "角色人设" to "本人稳定人格",
            "本轮背景依据" to ("较早事件内容\n".repeat(4_000) +
                "本轮新的真实原话：不要再创建重复日程"),
        )
        val parts = RelayRequestPressurePolicy.compactSectionPairs(original)
        val wire = parts.joinToString("\n\n") { it.second }
        assertEquals(RelayRequestPressurePolicy.compactSections(original), wire)
        assertEquals(original.map { it.first }, parts.map { it.first })
        assertTrue(wire.contains("本人稳定人格"))
        assertTrue(wire.contains("不要再创建重复日程"))
        assertTrue(wire.length < original.sumOf { it.second.length })
    }

}
