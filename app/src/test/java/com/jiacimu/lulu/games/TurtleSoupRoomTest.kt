package com.jiacimu.lulu.games

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class TurtleSoupRoomTest {
    /** Serialization seals the exact answer into the archive, even for a new in-memory room. */
    private fun assertRoomArchiveEquals(expected: SoupRoom, actual: SoupRoom?) {
        assertNotNull(actual)
        assertEquals(expected.puzzle.truth, actual!!.lockedTruth)
        assertEquals(expected.copy(lockedTruth = expected.puzzle.truth), actual)
    }

    @Test fun weakLegacyCaseIsRecoverableButNotInRandomDealingPool() {
        assertNotNull(SoupLibrary.find("caption_sos"))
        assertFalse(SoupLibrary.randomCases.any { it.id == "caption_sos" })
        assertFalse(SoupLibrary.randomCases.any { it.id == "luminous_departure" })
        assertEquals(SoupLibrary.cases, SoupLibrary.randomCases)
        val retired = SoupLibrary.archiveCases.filterNot { it in SoupLibrary.cases }
        assertEquals(33, retired.size)
        assertTrue(retired.any { it.id == "unseen_pursuer" })
        assertTrue(retired.any { it.id == "closed_shop" })
        assertTrue(SoupLibrary.cases.none { it.difficulty == "简单" && it !in SoupStoryCases.cases })
        retired.forEach { puzzle ->
            assertFalse(puzzle.id, SoupLibrary.cases.any { it.id == puzzle.id })
            assertEquals(puzzle, SoupLibrary.find(puzzle.id))
            assertEquals(puzzle.truth, SoupRoom.fromJson(SoupRoom(caseId = puzzle.id).toJson())!!.puzzle.truth)
        }
        assertTrue(SoupLibrary.randomCases.size >= 10)
        assertTrue(SoupLibrary.randomCases.all { it in SoupLibrary.cases })
        assertNotNull(SoupRoom(caseId = "caption_sos").puzzle)
    }

    @Test fun originalCaseInstructionsDemandVisibleCluesAndMultiStepReversal() {
        val guide = SoupGeneration.instruction()
        assertTrue(guide.contains("小细节"))
        assertTrue(guide.contains("彻底改变含义"))
        assertTrue(SoupGeneration.facts(SoupGenerationSpec(), emptyList())
            .contains("重新理解汤面"))
        assertTrue(guide.contains("至少经过三个因果节点"))
        assertTrue(guide.contains("不是作者随意规定的秘密暗号"))
        assertTrue(SoupGeneration.facts(SoupGenerationSpec(), emptyList())
            .contains("至少两条不同的问答路径"))
    }

    @Test fun speechSurvivesAnInFlightRulingAndRoutesInOrderAfterReload() {
        val initial = SoupRoom(started = true, companions = listOf("river"),
            lines = listOf(SoupLine("江渡", SoupKind.QUESTION, "有人回来了吗？")))
        val queued = initial.receiveSpeech("喂宝宝").receiveSpeech("主持人，门开了吗？")
        val reopened = requireNotNull(SoupRoom.fromJson(queued.toJson()))
        assertEquals(listOf(1, 2), reopened.pendingSpeech)
        assertEquals(0, reopened.pendingQuestion)
        assertFalse(reopened.publicContext().contains("喂宝宝"))
        val answered = reopened.copy(lines = reopened.lines + SoupLine("主持", SoupKind.ANSWER, "是", 0))

        val chat = answered.resolveSpeech(1, SoupSpeechDestination.TEAM)
        assertEquals(SoupLine("你", SoupKind.DISCUSSION, "喂宝宝"), chat.lines[1])
        assertEquals(1, chat.questionCount)
        assertTrue(chat.publicContext(2).contains("主持人，门开了吗？"))
        assertFalse(chat.publicContext(2).contains(chat.puzzle.truth))
        val question = chat.resolveSpeech(2, SoupSpeechDestination.HOST)
        assertEquals(SoupLine("你", SoupKind.QUESTION, "主持人，门开了吗？"), question.lines[2])
        assertEquals(2, question.pendingQuestion)
        assertEquals(2, question.questionCount)
        assertTrue(question.pendingSpeech.isEmpty())
    }

    @Test fun draftDefersCompanionAndWritingContinuesWhileHostIsBusy() {
        val room = SoupRoom(started = true, questionBudget = 12, lines = listOf(
            SoupLine("你", SoupKind.DISCUSSION, "我有个想法"),
            SoupLine("同伴", SoupKind.QUESTION, "这是录播吗？"),
        ))
        assertEquals(com.jiacimu.lulu.data.OnlineChatBatchStore.QUIET_MILLIS,
            SoupTurnPacing.POST_MESSAGE_QUIET_MS)
        assertTrue(SoupTurnPacing.hasActiveDraft("一般来说的话，", true, 1_000L))
        assertTrue(SoupTurnPacing.hasActiveDraft("还在打字", true, 59_999L))
        assertFalse(SoupTurnPacing.hasActiveDraft("草稿暂时搁置", true, 60_000L))
        assertFalse(SoupTurnPacing.hasActiveDraft("键盘关闭", false, 1_000L))
        assertFalse(SoupTurnPacing.hasActiveDraft("", true, 1_000L))
        assertEquals(1, room.pendingQuestion)
        assertTrue(SoupTurnPacing.canSendText(room, SoupKind.DISCUSSION, "我还没说完"))
        assertTrue(SoupTurnPacing.canSendText(room, SoupKind.QUESTION, "再问一个？"))
        assertTrue(SoupTurnPacing.canSendText(room, SoupKind.SOLUTION, "我想提交还原"))
        assertFalse(SoupTurnPacing.canSendText(room, SoupKind.DISCUSSION, " "))
        assertFalse(SoupTurnPacing.canSendText(room.copy(revealed = true), SoupKind.DISCUSSION, "结束"))
    }

    @Test fun queuedHostQuestionsResolveOldestFirstAcrossReload() {
        val pending = SoupRoom(started = true, lines = listOf(
            SoupLine("你", SoupKind.QUESTION, "第一个问题？"),
            SoupLine("你", SoupKind.DISCUSSION, "我还想补充"),
            SoupLine("你", SoupKind.QUESTION, "第二个问题？"),
            SoupLine("你", SoupKind.SOLUTION, "试着还原"),
        ))
        assertEquals(0, pending.pendingQuestion)
        assertEquals(3, pending.pendingSolution)
        val afterFirst = pending.copy(lines = pending.lines +
            SoupLine("主持", SoupKind.ANSWER, "是", 0))
        assertEquals(2, afterFirst.pendingQuestion)
        val afterSecond = afterFirst.copy(lines = afterFirst.lines +
            SoupLine("主持", SoupKind.ANSWER, "否", 2))
        assertEquals(-1, afterSecond.pendingQuestion)
        assertEquals(3, afterSecond.pendingSolution)
        assertRoomArchiveEquals(afterSecond, SoupRoom.fromJson(afterSecond.toJson()))
    }

    @Test fun companionParticipatesIndependentlyInsteadOfReplyingAfterEveryHostQuestion() {
        val instruction = SoupGuesserGuide.independentTurn()
        assertTrue(instruction.contains("各自独立探索"))
        assertTrue(instruction.contains("直接向主持人"))
        assertTrue(instruction.contains("不等于那人在问你意见"))
        assertTrue(instruction.contains("安静观察(wait)"))
        assertTrue(instruction.contains("线索明显矛盾"))
        assertFalse(instruction.contains("如果玩家刚刚向你说话，请先自然地回应"))
        val room = SoupRoom(started = true, lines = listOf(
            SoupLine("你", SoupKind.QUESTION, "他是被害的吗？"),
            SoupLine("固定主持人", SoupKind.ANSWER, "否", 0),
        ))
        val context = SoupGuesserGuide.newEvidenceContext(room, "江渡")
        assertTrue(context.contains("共享线索"))
        assertTrue(context.contains("不是对你发起讨论邀请"))
        assertTrue(context.contains("你可另提自己的新问题"))
        val selfQuestion = room.copy(lines = listOf(
            SoupLine("江渡", SoupKind.QUESTION, "他是自愿的吗？"),
            SoupLine("固定主持人", SoupKind.ANSWER, "是", 0),
        ))
        assertTrue(SoupGuesserGuide.newEvidenceContext(selfQuestion, "江渡").contains("你自己提出的问题"))
        assertFalse(SoupGuesserGuide.newEvidenceContext(selfQuestion, "江渡").contains("讨论邀请"))
    }

    @Test fun spokenStandaloneGuessMayStaySilentButDirectTeamAddressCanReply() {
        val routing = SoupGuesserGuide.speechRouting()
        assertTrue(routing.contains("个人推理陈述不自动等于要求队友回应"))
        assertTrue(routing.contains("包括一句里多个问题"))
        assertTrue(routing.contains("reply留空且action为none"))
        val thought = requireNotNull(parseSoupSpeechTurn(
            """{"to":"team","reply":"","action":"none","move":""}""", "江渡"))
        assertEquals(SoupSpeechDestination.TEAM, thought.destination)
        assertEquals("", thought.reply)
        assertNull(thought.move)
        val direct = requireNotNull(parseSoupSpeechTurn(
            """{"to":"team","reply":"我怀疑那是录播。","action":"question","move":"视频是预先录制的吗？"}""", "江渡"))
        assertEquals("我怀疑那是录播。", direct.reply)
        assertEquals(SoupKind.QUESTION, direct.move?.kind)
        val host = requireNotNull(parseSoupSpeechTurn(
            """{"to":"host","reply":"我觉得不是","action":"question","move":"门开了吗？"}""", "江渡"))
        assertTrue(host.reply.isEmpty())
        assertNull(host.move)
    }

    @Test fun voiceReplyAndTeammateQuestionAreSeparateActions() {
        val turn = requireNotNull(parseSoupSpeechTurn(
            """{"to":"team","reply":"我在。这个细节值得问。","action":"question","move":"门开着吗？"}""",
            teammate = "江渡",
        ))
        assertEquals(SoupSpeechDestination.TEAM, turn.destination)
        assertEquals("我在。这个细节值得问。", turn.reply)
        assertEquals(SoupLine("江渡", SoupKind.QUESTION, "门开着吗？"), turn.move)
        val silent = requireNotNull(parseSoupSpeechTurn(
            """{"to":"team","reply":"","action":"none"}""", teammate = "江渡"))
        assertEquals(SoupSpeechDestination.TEAM, silent.destination)
        assertEquals("", silent.reply)
        assertNull(silent.move)
        val routed = requireNotNull(parseSoupSpeechTurn("""{"to":"host","action":"question","move":"额外问题"}""", "江渡"))
        assertNull(routed.move)
        assertEquals("", routed.reply)
    }

    @Test fun drainedQuestionBudgetStillKeepsSpokenSubtitle() {
        val lines = buildList {
            repeat(12) { index ->
                add(SoupLine("你", SoupKind.QUESTION, "问题" + index))
                add(SoupLine("主持", SoupKind.ANSWER, "否", size - 1))
            }
        }
        val room = SoupRoom(started = true, questionBudget = 12, lines = lines).receiveSpeech("主持人，是这里吗？")
        val resolved = room.resolveSpeech(24, SoupSpeechDestination.HOST)
        assertEquals("主持人，是这里吗？", resolved.lines[24].text)
        assertEquals(SoupKind.DISCUSSION, resolved.lines[24].kind)
        assertEquals(12, resolved.questionCount)
        assertEquals(-1, resolved.pendingQuestion)
    }

    @Test fun longRoomKeepsAllQuestionsNegativeEvidenceAndDiscussionsAcrossReload() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        context.getSharedPreferences("lulu_turtle_soup_room_v1", 0).edit().clear().commit()
        val archive = TurtleSoupRoomArchive(context)
        val lines = buildList {
            repeat(55) { index ->
                add(SoupLine(if (index % 2 == 0) "你" else "江渡", SoupKind.QUESTION,
                    "第" + index + "个假设：这与时间有关吗？"))
                add(SoupLine("固定主持人", SoupKind.ANSWER,
                    if (index % 2 == 0) "否" else "部分是", size - 1))
                add(SoupLine("你", SoupKind.DISCUSSION, "第" + index + "次讨论，保留早期推断"))
            }
        }
        val original = SoupRoom(caseId = "upward_rain", host = SoupHost.AI,
            companions = listOf("jiangdu"), lines = lines)
        archive.save(original)
        val reopened = TurtleSoupRoomArchive(context).read()!!
        assertRoomArchiveEquals(original, reopened)
        assertEquals(55, reopened.questionCount)
        assertEquals(-1, reopened.pendingQuestion)
        val modelContext = reopened.publicContext()
        assertTrue(modelContext.contains("第0次讨论"))
        assertTrue(modelContext.contains("第54次讨论"))
        assertTrue(modelContext.contains("第0个假设"))
        assertTrue(modelContext.contains("第54个假设"))
        assertTrue(modelContext.contains("部分是"))
        assertTrue(modelContext.contains(reopened.puzzle.surface))
        assertFalse(modelContext.contains(reopened.puzzle.truth))
    }

    @Test fun userHostCanAnswerExactPendingQuestionWithoutLeakingTruthToCompanions() {
        val room = SoupRoom(caseId = "silent_subtitle", host = SoupHost.USER,
            companions = listOf("river", "cloud"),
            lines = listOf(
                SoupLine("river", SoupKind.QUESTION, "这是真实字幕吗？"),
                SoupLine("cloud", SoupKind.DISCUSSION, "先核对字幕的来源"),
                SoupLine("你 · 主持", SoupKind.ANSWER, "否", 0),
                SoupLine("cloud", SoupKind.QUESTION, "房间里还有其他声音吗？"),
            ))
        assertEquals(3, room.pendingQuestion)
        assertEquals(listOf("river", "cloud"), room.guessers)
        assertTrue(room.publicContext().contains("先核对字幕的来源"))
        assertFalse(room.publicContext().contains(room.puzzle.truth))
        val answered = room.copy(lines = room.lines + SoupLine("你 · 主持", SoupKind.ANSWER, "是", 3))
        assertEquals(-1, answered.pendingQuestion)
        assertRoomArchiveEquals(answered, SoupRoom.fromJson(answered.toJson()))
    }

    @Test fun roleAssignmentKeepsDesignatedHostOutOfGuesserRoster() {
        val companions = listOf("alpha", "beta", "gamma")
        val ai = SoupRoom(companions = companions, host = SoupHost.AI)
        val character = ai.copy(host = SoupHost.CHARACTER)
        val user = ai.copy(host = SoupHost.USER)
        assertNull(ai.hostId)
        assertEquals(companions, ai.guessers)
        assertEquals("alpha", character.hostId)
        assertEquals(listOf("beta", "gamma"), character.guessers)
        assertEquals(companions, user.guessers)
    }

    @Test fun hostJudgesEveryIndependentQuestionAndPersistsAnswers() {
        val ruling = requireNotNull(parseSoupHostRuling(
            """{"answers":[{"question":"她还活着吗？","verdict":"是"},{"question":"凶手是男人吗？","verdict":"否"}]}"""
        ))
        assertEquals(2, ruling.answers.size)
        assertEquals("第1题：是\n第2题：否", ruling.displayText())
        assertEquals("是", SoupHostRuling(ruling.answers.take(1)).displayText())
        val room = SoupRoom(started = true, questionBudget = 12,
            lines = listOf(SoupLine("你", SoupKind.QUESTION, "她还活着吗？凶手是男人吗？")))
        assertTrue(room.canAcceptRuling(ruling))
        val judged = room.copy(lines = room.lines + SoupLine(
            "固定主持人", SoupKind.ANSWER, ruling.displayText(), 0, ruling.answers.size))
        assertEquals(2, judged.questionCount)
        assertEquals(-1, judged.pendingQuestion)
        assertEquals(1, judged.evidence.size)
        assertEquals("第1题：是\n第2题：否", judged.evidence.single().verdict)
        assertFalse(judged.evidence.single().verdict.contains("凶手"))
        assertRoomArchiveEquals(judged, SoupRoom.fromJson(judged.toJson()))
        assertFalse(judged.publicContext().contains(judged.puzzle.truth))
        assertNull(parseSoupHostRuling("""{"answers":[{"question":"她还活着吗？","verdict":"可能"}]}"""))
        assertNull(parseSoupHostRuling("""{"answers":[]}"""))
        val single = requireNotNull(parseSoupHostRuling(
            """{"answers":[{"question":"这是自杀吗？","verdict":"无关"}]}"""))
        assertEquals("无关", single.displayText())
    }

    @Test fun multiQuestionRulingCannotExceedChallengeBudget() {
        val lines = buildList {
            repeat(11) { index ->
                add(SoupLine("你", SoupKind.QUESTION, "问题$index"))
                add(SoupLine("主持", SoupKind.ANSWER, "否", size - 1))
            }
            add(SoupLine("你", SoupKind.QUESTION, "A是真的吗？B是真的吗？"))
        }
        val room = SoupRoom(started = true, questionBudget = 12, lines = lines)
        assertEquals(12, room.questionCount)
        assertFalse(room.canAcceptRuling(SoupHostRuling(listOf(
            SoupHostAnswer("A是真的吗？", "是"), SoupHostAnswer("B是真的吗？", "否"),
        ))))
        assertTrue(room.canAcceptRuling(SoupHostRuling(listOf(SoupHostAnswer("A是真的吗？", "是")))))
    }

    @Test fun verdictAndCompanionDecisionsHaveClosedOutputContracts() {
        assertEquals("是", normalizeSoupVerdict("是。再想想。"))
        assertEquals("否", normalizeSoupVerdict("不是"))
        assertEquals("部分是", normalizeSoupVerdict("是也不是"))
        assertEquals("无关", normalizeSoupVerdict("与此无关"))
        assertNull(normalizeSoupVerdict("我觉得也许有可能"))
        assertEquals(SoupCompanionDecision("question", "与时间有关吗？"),
            parseSoupCompanionDecision("""{"type":"question","text":"与时间有关吗？"}"""))
        assertEquals(SoupCompanionDecision("wait", ""),
            parseSoupCompanionDecision("""{"type":"wait","text":""}"""))
        assertNull(parseSoupCompanionDecision("""{"type":"reveal","text":"泄底"}"""))
    }

    @Test fun companionLongSpeechIsPreservedAndIncompleteRepliesAreNotSaved() {
        val longSpeech = "我还有个疑点，".repeat(55) + "最后一行字幕是播放器停止时出现的吗？"
        assertTrue(longSpeech.length > 400)
        assertEquals(SoupCompanionDecision("question", longSpeech),
            parseSoupCompanionDecision(org.json.JSONObject()
                .put("type", "question").put("text", longSpeech).toString()))
        assertNull(parseSoupCompanionDecision(
            """{"type":"question","text":"是不是因为录播结束时，"}"""))
        assertNull(parseSoupSpeechTurn(
            """{"to":"team","reply":"我想到了一个可能，","action":"none","move":""}""", "队友"))
        assertNull(parseSoupSpeechTurn(
            """{"to":"team","reply":"","action":"question","move":"是不是因为直播结束后，"}""", "队友"))
        assertTrue(soupReplyStoppedForLength("length"))
        assertTrue(soupReplyStoppedForLength("MAX_TOKENS"))
        assertFalse(soupReplyStoppedForLength("stop"))
        assertFalse(soupReplyStoppedForLength(null))
    }

    @Test fun originalCasesHaveLockedDistinctExplanationsAndHints() {
        assertTrue(SoupLibrary.cases.size >= 8)
        assertEquals(SoupLibrary.cases.size, SoupLibrary.cases.map { it.id }.distinct().size)
        SoupLibrary.archiveCases.forEach { puzzle ->
            assertTrue(puzzle.surface.length >= 25)
            assertTrue(puzzle.truth.length >= 50)
            assertTrue(puzzle.hints.size >= 3)
            assertFalse(puzzle.surface == puzzle.truth)
        }
    }
    @Test fun caseSelectionAndExplicitStartSurviveReloadWithoutLosingLegacyPlay() {
        val lobby = SoupRoom(caseId = "caption_sos", host = SoupHost.AI,
            companions = listOf("jiangdu"))
        assertFalse(lobby.started)
        val reopenedLobby = SoupRoom.fromJson(lobby.toJson())!!
        assertRoomArchiveEquals(lobby, reopenedLobby)
        assertEquals("caption_sos", reopenedLobby.caseId)
        assertFalse(reopenedLobby.started)
        assertTrue(SoupRoom.fromJson(lobby.copy(started = true).toJson())!!.started)

        // Old rooms created before the lobby upgrade had no started flag.
        // Their public turns mean they must resume as active instead of locking players out.
        val old = org.json.JSONObject(lobby.copy(
            lines = listOf(SoupLine("你", SoupKind.QUESTION, "有其他人在场吗？"))
        ).toJson())
        old.remove("started")
        val restored = SoupRoom.fromJson(old.toString())!!
        assertTrue(restored.started)
        assertEquals(1, restored.questionCount)
        assertEquals(0, restored.pendingQuestion)
        assertFalse(restored.publicContext().contains(restored.puzzle.truth))
    }

    @Test fun fullSolutionMayFailWithoutSpoilingTruthAndThenSucceedAfterReopen() {
        val initial = SoupRoom(caseId = "caption_sos", started = true,
            companions = listOf("jiangdu"), host = SoupHost.AI)
        val submitted = initial.copy(lines = listOf(
            SoupLine("你", SoupKind.QUESTION, "画面是在实时拍摄吗？"),
            SoupLine("固定主持人", SoupKind.ANSWER, "否", 0),
            SoupLine("江渡", SoupKind.DISCUSSION, "也许是一段录制"),
            SoupLine("你", SoupKind.SOLUTION, "这段直播可能是录好的"),
        ))
        assertEquals(3, submitted.pendingSolution)
        assertEquals(-1, submitted.pendingQuestion)
        assertEquals(1, submitted.solutionAttempts)
        assertFalse(submitted.publicContext().contains(submitted.puzzle.truth))

        val failed = submitted.copy(lines = submitted.lines +
            SoupLine("固定主持人", SoupKind.SOLUTION_RESULT, "还差一点 · 核心因果没解释完整", 3))
        assertEquals(-1, failed.pendingSolution)
        assertFalse(failed.revealed)
        assertFalse(failed.solved)

        val retry = failed.copy(lines = failed.lines + SoupLine("你", SoupKind.SOLUTION,
            "这其实是预录的画面，主播通过录制时留下的硬字幕求救"))
        assertEquals(5, retry.pendingSolution)
        val victory = retry.copy(lines = retry.lines + SoupLine(
            "固定主持人", SoupKind.SOLUTION_RESULT, "还原成功", 5
        ), revealed = true, solved = true)
        val restored = SoupRoom.fromJson(victory.toJson())!!
        assertRoomArchiveEquals(victory, restored)
        assertTrue(restored.solved)
        assertEquals(2, restored.solutionAttempts)
        assertEquals(-1, restored.pendingSolution)
        assertTrue(restored.publicContext().contains("核心因果没解释完整"))
    }

    @Test fun strictFinalJudgeJsonRejectsAmbiguousOrNonBooleanDecisions() {
        assertEquals(SoupSolutionJudgment(true, "你说清楚了字幕求救与预录直播"),
            parseSoupSolutionJudgment("""{"correct":true,"feedback":"你说清楚了字幕求救与预录直播"}"""))
        assertEquals(SoupSolutionJudgment(false, "你还缺少核心原因"),
            parseSoupSolutionJudgment("""{"correct":false,"feedback":"你还缺少核心原因"}"""))
        assertNull(parseSoupSolutionJudgment("可能猜对了"))
        assertNull(parseSoupSolutionJudgment("""{"correct":"true","feedback":"猜对"}"""))
        assertNull(parseSoupSolutionJudgment("""{"correct":true}"""))
        assertEquals(SoupCompanionDecision("solve", "这不是实时画面"),
            parseSoupCompanionDecision("""{"type":"solve","text":"这不是实时画面"}"""))
    }

    @Test fun expandedOriginalCasesAreStableUniqueAndWellFormed() {
        assertEquals(40 + SoupStoryCases.cases.size, SoupLibrary.archiveCases.size)
        assertEquals(7 + SoupStoryCases.cases.size, SoupLibrary.cases.size)
        val ids = SoupLibrary.archiveCases.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        assertTrue(SoupLibrary.cases.count { it.category.contains("惊悚") || it.category.contains("恐怖") } >= 3)
        assertTrue(SoupLibrary.cases.all { it.category.substringBefore(" · ") in SoupGeneration.tones.drop(1) && it.category.split(" · ").getOrNull(1) in SoupGeneration.logics.drop(1) && it.difficulty in SoupGeneration.difficulties.drop(1) })
        assertEquals("简单", requireNotNull(SoupLibrary.find("unseen_pursuer")).difficulty)
        assertTrue(SoupStoryCases.cases.size >= 18)
        SoupGeneration.tones.drop(1).forEach { tone ->
            assertTrue(SoupStoryCases.cases.count { it.category.startsWith(tone + " · ") } >= 6)
        }
        SoupStoryCases.cases.forEach { puzzle ->
            assertEquals(4, puzzle.hints.size)
            assertTrue(puzzle.milestones.size >= if (puzzle.difficulty == "进阶") 4 else 3)
            assertTrue(puzzle.boundaries.isNotBlank())
            assertTrue(puzzle in SoupLibrary.randomCases)
        }
        SoupLibrary.archiveCases.forEach { puzzle ->
            assertTrue("短汤面: " + puzzle.id, puzzle.surface.length >= 25)
            assertTrue("解释过短: " + puzzle.id, puzzle.truth.length >= 50)
            assertTrue("缺渐进提示: " + puzzle.id, puzzle.hints.size >= 3)
            assertTrue("有空提示: " + puzzle.id, puzzle.hints.none { it.isBlank() })
            assertEquals(puzzle, SoupLibrary.find(puzzle.id))
        }
    }

    @Test fun customMysterySecretsPersistButNeverReachGuesserContext() {
        val custom = SoupRoom(
            caseId = CUSTOM_CASE_ID,
            customTitle = "深夜的电台",
            customSurface = "他关掉收音机后，房间里还是有人一字不差地复述刚才的天气预报。",
            customTruth = "邻居的蓝牙音箱误连到了他家的接收器。关掉的只是收音机电源，另一台音箱还在播同一段预录新闻；并没有藏在屋里的陌生人。",
            host = SoupHost.USER, companions = listOf("jiangdu"), started = true,
        )
        val encoded = custom.toJson()
        val restored = SoupRoom.fromJson(encoded)!!
        assertRoomArchiveEquals(custom, restored)
        assertEquals("深夜的电台", restored.puzzle.title)
        assertTrue(restored.puzzle.truth.contains("蓝牙音箱"))
        assertFalse(restored.publicContext().contains("蓝牙音箱"))
        assertTrue(restored.publicContext().contains("复述"))
        val invalid = org.json.JSONObject(encoded).put("custom_truth", "").toString()
        assertNull(SoupRoom.fromJson(invalid))
        assertEquals(SoupLibrary.beginnerCase.id, SoupRoom().caseId)
        assertEquals("简单", SoupRoom().puzzle.difficulty)
    }

    @Test fun newCuratedCasesHaveProgressiveHintsAndExplicitFairSolutionMilestones() {
        assertEquals(12, SoupCuratedCases.cases.size)
        assertEquals(12, SoupCuratedCases.cases.map { it.id }.distinct().size)
        assertTrue(requireNotNull(SoupLibrary.find("unseen_pursuer")).category.startsWith("清汤"))
        assertTrue(SoupCuratedCases.cases.any { it.category.contains("黑汤") })
        assertTrue(SoupCuratedCases.cases.any { it.category.contains("温情") })
        assertTrue(SoupCuratedCases.cases.any { it.category.contains("规则") })
        SoupCuratedCases.cases.forEach { puzzle ->
            assertTrue("汤面太短: " + puzzle.id, puzzle.surface.length >= 30)
            assertTrue("汤底太短: " + puzzle.id, puzzle.truth.length >= 100)
            assertEquals("必须四级渐进提示: " + puzzle.id, 4, puzzle.hints.size)
            assertTrue("主持核验缺关键因果: " + puzzle.id, puzzle.milestones.size >= 3)
            assertTrue(puzzle.milestones.all { it.isNotBlank() })
            assertEquals(puzzle, SoupLibrary.find(puzzle.id))
        }
    }

    @Test fun challengeUsesOneSharedBudgetWithoutClippingHistoricalEvidence() {
        val lines = buildList {
            repeat(12) { i ->
                add(SoupLine(if (i % 2 == 0) "你" else "江渡",
                    SoupKind.QUESTION, "第" + i + "问：这与时间有关吗？"))
                add(SoupLine("固定主持人", SoupKind.ANSWER,
                    if (i % 2 == 0) "否" else "部分是", size - 1))
            }
            add(SoupLine("你", SoupKind.DISCUSSION, "我认为顺序是关键"))
            add(SoupLine("你", SoupKind.SOLUTION, "我尝试还原真相"))
        }
        val challenge = SoupRoom(caseId = "silent_high_bid", questionBudget = 12,
            started = true, companions = listOf("jiangdu"), lines = lines)
        assertEquals(12, challenge.questionCount)
        assertFalse(challenge.canAsk)
        assertEquals(12, challenge.evidence.size)
        assertEquals(6, challenge.evidence.count { it.verdict == "否" })
        assertEquals(6, challenge.evidence.count { it.verdict == "部分是" })
        assertTrue(challenge.publicContext().contains("问数用尽"))
        val restored = SoupRoom.fromJson(challenge.toJson())!!
        assertRoomArchiveEquals(challenge, restored)
        assertFalse(restored.canAsk)
        assertEquals(challenge.evidence, restored.evidence)
        assertFalse(restored.publicContext().contains(restored.puzzle.truth))
        assertFalse(restored.publicContext().contains("提前书面委托竞价"))
        assertTrue(restored.publicContext().contains("我尝试还原真相"))
    }

    @Test fun unlimitedModeAndLegacyWithoutQuestionBudgetStayUnlimited() {
        val room = SoupRoom(questionBudget = 0, started = true,
            lines = List(14) { SoupLine("你", SoupKind.QUESTION, "问题" + it) })
        assertTrue(room.canAsk)
        assertTrue(SoupRoom.fromJson(room.toJson())!!.canAsk)
        val legacy = org.json.JSONObject(room.toJson()).apply { remove("question_budget") }.toString()
        assertEquals(0, SoupRoom.fromJson(legacy)!!.questionBudget)
        assertTrue(SoupRoom.fromJson(legacy)!!.canAsk)
        val invalid = org.json.JSONObject(room.toJson()).put("question_budget", -10).toString()
        assertEquals(0, SoupRoom.fromJson(invalid)!!.questionBudget)
    }

    @Test fun evidenceBoardUsesAnsweredQuestionIndicesNotAdjacentDiscussion() {
        val room = SoupRoom(lines = listOf(
            SoupLine("江渡", SoupKind.QUESTION, "有人离开了吗？"),
            SoupLine("你", SoupKind.DISCUSSION, "还不能确定"),
            SoupLine("主持", SoupKind.ANSWER, "部分是", questionIndex = 0),
            SoupLine("你", SoupKind.QUESTION, "是真正的月亮吗？"),
            SoupLine("主持", SoupKind.ANSWER, "否", questionIndex = 3),
        ))
        assertEquals(listOf(
            SoupEvidence(0, "江渡", "有人离开了吗？", "部分是"),
            SoupEvidence(3, "你", "是真正的月亮吗？", "否"),
        ), room.evidence)
        assertEquals(room.evidence, SoupRoom.fromJson(room.toJson())!!.evidence)
    }

    @Test fun everyOriginalPuzzleKeepsSealedTruthOutOfGuesserContext() {
        SoupLibrary.archiveCases.forEach { puzzle ->
            val room = SoupRoom(caseId = puzzle.id, host = SoupHost.AI,
                companions = listOf("guesser"),
                lines = listOf(
                    SoupLine("你", SoupKind.QUESTION, "这和时间有关吗？"),
                    SoupLine("固定主持人", SoupKind.ANSWER, "否", questionIndex = 0),
                ))
            val visible = room.publicContext()
            assertTrue(puzzle.id, visible.contains(puzzle.surface))
            assertTrue(puzzle.id, visible.contains("这和时间有关吗？"))
            assertFalse(puzzle.id, visible.contains(puzzle.truth))
            assertFalse(puzzle.id, visible.contains("锁定汤底："))
            assertFalse(puzzle.id, visible.contains("核心里程碑："))
        }
        val original = SoupRoom(caseId = CUSTOM_CASE_ID, host = SoupHost.AI,
            customTitle = "自创的故事",
            customSurface = "这个故事的汤面是一个全新的谜题，猜题者只应看到这里的文字。",
            customTruth = "这是只有主持人才能看到的自创真相，不能由公共上下文泄露。")
        assertFalse(original.publicContext().contains(original.puzzle.truth))
    }

    @Test fun hostInstructionsGroundJudgmentsAndKeepRolesSeparate() {
        val judge = SoupHostGuide.question(SoupHost.AI)
        assertTrue(judge.contains("固定汤底"))
        assertTrue(judge.contains("部分是"))
        assertTrue(judge.contains("先前公开裁定"))
        assertTrue(judge.contains("没有依据时不得编造"))
        assertTrue(judge.contains("所有独立、可裁定的案情问题"))
        assertTrue(judge.contains("answers数量必须"))
        assertTrue(judge.contains("固定主持人"))
        val characterJudge = SoupHostGuide.question(SoupHost.CHARACTER)
        assertTrue(characterJudge.contains("指定角色主持人"))
        assertTrue(characterJudge.contains("只在裁定环节担任主持"))
        val finalJudge = SoupHostGuide.solution(SoupHost.AI)
        assertTrue(finalJudge.contains("关键因果点"))
        assertTrue(finalJudge.contains("禁止补充新的隐藏事实"))
        assertTrue(finalJudge.contains("允许同义词"))
    }


    @Test fun generatedCasesAreCheckedPersistedAndNotLeakedToGuesser() {
        val spec = SoupGenerationSpec("黑汤", "变格", "较难")
        val surface = "深夜的旧公寓只住着四个人。每晚十一点，管理员都要确认第五只鞋仍在门外。" +
            "有一天，鞋忽然被人穿走了，管理员没有寻找失物，反而把整栋楼的出口封了起来。"
        val truth = (
            "公寓与现实之间有一道约定好的隔门，四位居民原本是巡夜人，负责在午夜之前阻止隔门的另一侧夺走一个人的身份。" +
            "门外第五只鞋属于第一位消失的巡夜人。那位巡夜人被另一侧夺走身份后确实死亡，其他人此前为了保护自己而隐瞒了他的死讯。根据他们亲自验证过的规则，鞋不属于任何活着的住户，却会在被另一侧的人认领时从门口消失。" +
            "管理员一直把鞋留在公众视野中，用来确认门仍隔绝了两个世界。某晚，鞋在无人经过的情况下不见了，意味着隔门规则遭到突破。" +
            "他封住出口，不是因为有人偷鞋，而是出口正好是另一侧用来交换身份的门。四人必须先确认彼此的记忆和姓名，才能决定谁仍然属于这栋楼。"
        )
        val json = org.json.JSONObject()
            .put("title", "第五双鞋的主人")
            .put("tone", "黑汤").put("logic", "变格")
            .put("flavor", "规则怪谈").put("difficulty", "较难")
            .put("surface", surface).put("truth", truth)
            .put("hints", org.json.JSONArray(listOf(
                "关注鞋与在场人数的关系，不要先认定是失窃。",
                "确认鞋的归属，以及它原本该在什么位置。",
                "这栋楼的出入口有只对这里有效的特殊约定。",
                "鞋的消失代表某个隔离规则已经失效。",
            )))
            .put("boundaries", "这里的异世界规则仅限这栋虚构公寓，第一位巡夜人已死亡，不可推断其他人已经死亡。")
            .put("milestones", org.json.JSONArray(listOf(
                "门外第五双鞋不属于四位常住居民",
                "鞋的存在是异世界隔门是否安全的判据",
                "鞋失踪意味着隔离被突破，封闭出口是为阻止身份交换",
            )))
            .put("tone_audit", org.json.JSONObject()
                .put("actual_death", true).put("death_is_core", true)
                .put("death_fragment", "那位巡夜人被另一侧夺走身份后确实死亡")
                .put("dark_truth", true).put("dark_fragment", "其他人此前为了保护自己而隐瞒了他的死讯"))
            .put("causal_audit", org.json.JSONObject()
                .put("motivation", "管理员需要用鞋确认隔门安全，以保护楼内四名居民。")
                .put("feasibility", "管理员有封闭出入口的权限，并且已知出入口与隔门重合。")
                .put("information_path", "居民根据先前验证的规则知道第五只鞋代表隔门的状态。")
                .put("outcome", "鞋子消失说明隔离失效，封闭出口能阻止身份被另一侧夺取。"))
            .put("clue_proofs", org.json.JSONArray().apply {
                put(org.json.JSONObject()
                    .put("surface_fragment", "管理员都要确认第五只鞋仍在门外")
                    .put("truth_fragment", "门外第五只鞋属于第一位消失的巡夜人")
                    .put("link", "确认鞋子不只是保管失物，而是在检查隔门的安全状态。"))
                put(org.json.JSONObject()
                    .put("surface_fragment", "反而把整栋楼的出口封了起来")
                    .put("truth_fragment", "出口正好是另一侧用来交换身份的门")
                    .put("link", "关闭出入口是防止身份交换发生的具体行动，不是单纯防盗。"))
            }).toString()
        val case = requireNotNull(SoupGeneration.parse(json, spec, emptyList()))
        assertTrue(case.category.contains("黑汤 · 变格"))
        assertEquals(4, case.hints.size)
        assertEquals(3, case.milestones.size)
        assertNull(SoupGeneration.parse(json, SoupGenerationSpec("清汤", "变格", "较难"), emptyList()))
        assertNull(SoupGeneration.parse(json, spec, listOf("第五双鞋的主人")))
        assertNull(SoupGeneration.parse(json.replace("鞋的消失代表", " "), spec,
            listOf("第五双鞋的主人")))
        val falseAdvanced = org.json.JSONObject(json).put("difficulty", "进阶").toString()
        assertNull("单层或证据不足的故事不能冒充进阶", SoupGeneration.parse(falseAdvanced, SoupGenerationSpec("黑汤", "变格", "进阶"), emptyList()))
        val noToneAudit = org.json.JSONObject(json).apply { remove("tone_audit") }.toString()
        assertNull(SoupGeneration.parse(noToneAudit, spec, emptyList()))
        val noDeath = org.json.JSONObject(json).apply {
            getJSONObject("tone_audit").put("actual_death", false)
                .put("death_is_core", false).put("death_fragment", "")
        }.toString()
        assertNull(SoupGeneration.parse(noDeath, spec, emptyList()))
        val fakeProof = org.json.JSONObject(json).apply {
            getJSONObject("tone_audit").put("death_fragment", "正文里根本不存在的死者")
        }.toString()
        assertNull(SoupGeneration.parse(fakeProof, spec, emptyList()))
        val noAudit = org.json.JSONObject(json).apply { remove("causal_audit") }.toString()
        assertNull("缺少因果审稿不能通过完整性检查", SoupGeneration.parse(noAudit, spec, emptyList()))
        val noClues = org.json.JSONObject(json).apply { remove("clue_proofs") }.toString()
        assertNull("没有线索兑现证据不能接受", SoupGeneration.parse(noClues, spec, emptyList()))
        val unrelatedProof = org.json.JSONObject(json).apply {
            getJSONArray("clue_proofs").getJSONObject(0)
                .put("surface_fragment", "汤面没有出现的无关线索")
        }.toString()
        assertNull("无法对应汤面的随意解释必须拒绝", SoupGeneration.parse(unrelatedProof, spec, emptyList()))

        val room = SoupRoom(caseId = CUSTOM_CASE_ID, customTitle = case.title,
            customSurface = case.surface, customTruth = case.truth,
            customCategory = case.category, customDifficulty = case.difficulty,
            customHints = case.hints, customBoundaries = case.boundaries,
            customMilestones = case.milestones, started = true,
            companions = listOf("jiangdu"))
        val restored = requireNotNull(SoupRoom.fromJson(room.toJson()))
        assertRoomArchiveEquals(room, restored)
        assertEquals(case, restored.puzzle)
        assertTrue(restored.publicContext().contains(case.surface))
        assertTrue(restored.publicContext().contains(case.category))
        assertFalse(restored.publicContext().contains(case.truth))
        assertFalse(restored.publicContext().contains(case.milestones[0]))
    }

    @Test fun generatedCasePromptCallsForCoherentOriginalSuspenseRatherThanSimpleTricks() {
        val instruction = SoupGeneration.instruction()
        assertTrue(instruction.contains("心理惊悚"))
        assertTrue(instruction.contains("先做可玩的谜，再写故事"))
        assertTrue(instruction.contains("从真相倒推汤面"))
        assertTrue(instruction.contains("每个关键行为都要交代"))
        assertTrue(instruction.contains("人物的动机"))
        assertTrue(instruction.contains("信息传播路径"))
        assertTrue(instruction.contains("是否有对应可追查的伏笔"))
        assertTrue(instruction.contains("causal_audit"))
        assertTrue(instruction.contains("clue_proofs"))
        assertTrue(instruction.contains("四级渐进提示"))
        assertTrue(instruction.contains("不要复制、改写网络上已有的汤面/汤底"))
        assertTrue(SoupGeneration.facts(SoupGenerationSpec(), listOf("旧题名")).contains("旧题名"))
    }

}
