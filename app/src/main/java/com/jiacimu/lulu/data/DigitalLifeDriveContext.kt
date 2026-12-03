package com.jiacimu.lulu.data

import java.time.Duration
import java.time.Instant

/**
 * Soft, evidence-based life rhythm for autonomous characters.
 *
 * This deliberately does not assign quotas or random actions. It only exposes which parts of a
 * character's real life have recently happened (or not happened) so personality, relationships and
 * current desire can turn long gaps into curiosity, boredom, expression or social impulses when
 * that actually fits the character.
 */
internal object DigitalLifeDriveContext {
    private const val LOOKBACK_HOURS = 96L
    private fun recentDriveEvents(role: String, now: Instant): List<SharedTimelineEvent> =
        SharedExperienceTimeline.withoutRecalledGroupSpeech(
            SharedExperienceTimeline.eventsInRange(role, now.minus(Duration.ofHours(LOOKBACK_HOURS)), now.plusMillis(1)))
            .filter { !it.occurredAt.isAfter(now) }
            .sortedBy { it.occurredAt }

    fun promptSection(
        characterId: String,
        displayName: String,
        now: Instant = Instant.now(),
    ): String {
        if (!DigitalLifeProfileStore.isEnabled(characterId)) return ""
        val birth = DigitalLifeProfileStore.birthAt(characterId) ?: now
        val events = recentDriveEvents(characterId, now)

        fun lastOwn(predicate: (SharedTimelineEvent) -> Boolean): Instant? = events.asReversed()
            .firstOrNull { event -> event.speaker == displayName && predicate(event) }
            ?.occurredAt

        val lastMoment = lastOwn { it.channel.contains("朋友圈") }
        val lastMemo = CharacterLifeStore.recentPhoneMemos(characterId).firstOrNull()?.optString("updatedAt")
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }?.takeUnless { it.isAfter(now) }
        val lastGroup = events.lastOrNull { it.channel.startsWith("群聊") && TimelineStatementOwnership.isOwnCharacterStatement(it) }?.occurredAt
        val lastPrivate = events.lastOrNull { it.channel == "私聊" && TimelineStatementOwnership.isOwnDialogueStatement(it) }?.occurredAt
        val lastCall = events.lastOrNull { it.channel.contains("电话") && TimelineStatementOwnership.isOwnDialogueStatement(it) }?.occurredAt
        val lastReading = events.lastOrNull { it.source.startsWith("reading:") && it.evidenceKind == EventEvidenceKind.Observation }?.occurredAt
        val lastGame = events.lastOrNull(::isSoloGameReceipt)?.occurredAt
        val lastRealityWindow = lastOwn { it.channel.startsWith("现实世界窗口") }
        val lastWorldAction = events.lastOrNull { it.id.startsWith("world-fact-") &&
            it.channel == "数字世界" && it.source in setOf("digital-world","legacy") }?.occurredAt
        val lastCharacterMeeting = events.asReversed().firstOrNull { event ->
            event.occurredAt <= now &&
                (event.channel.contains("角色自主") || event.channel.contains("数字世界见面") || event.channel.contains("共同经历"))
        }?.occurredAt
        // Phase 2: the same drive inputs are shared with the decision log
        // via readings() below, so the log and the prompt cannot drift apart.
        val driveInput = driveInput(characterId, displayName, now, events, birth)

        fun gapHours(last: Instant?): Long = gapHours(last, birth, now)
        fun ageLabel(last: Instant?): String {
            if (last == null) return "未见有效记录"
            val minutes = Duration.between(last, now).toMinutes().coerceAtLeast(0)
            return when {
                minutes < 10 -> "刚刚"
                minutes < 60 -> "约${minutes}分钟前"
                minutes < 24 * 60 -> "约${minutes / 60}小时前"
                else -> "约${minutes / (24 * 60)}天前"
            }
        }

        val socialNames = CharacterLifeStore.state(characterId).optJSONObject("socialNames")
        val softSignals = buildList {
            val lifeHours = Duration.between(birth, now).toHours().coerceAtLeast(0)
            fun addIfOld(last: Instant?, thresholdHours: Long, text: String) {
                if (lifeHours >= thresholdHours && gapHours(last) >= thresholdHours) add(text)
            }
            addIfOld(lastWorldAction, 18, "探索/换环境已经有一阵没发生；如果这个角色会无聊、好奇或坐不住，可以认真考虑出门、逛公共地点、串门或使用新的真实设施。")
            if (socialNames?.optString("userRemark").isNullOrBlank())
                add("还没给用户留过私人联系人备注；如果某次相处让你真正想留个称呼，可以自主设置，不必为了填资料强行命名。")
            if (socialNames?.optString("selfNickname").isNullOrBlank())
                add("自己一直沿用初始网名；如果某次经历激发了新的自我表达，也可以自然想换个网名，否则继续沿用就好。")
            addIfOld(lastGroup, 24, "和伙伴主动群聊已经有一阵没发生；如果她本来就会分享、吐槽、接话或想找同伴，可以主动开口，不必等用户先说。")
            addIfOld(lastMoment, 30, "朋友圈已经有一阵没出现；若她有公开分享习惯，小事、读后感、游戏结果、环境瞬间、吐槽或得意都可以成为真实分享，不需要等“大事件”。")
            addIfOld(lastReading, 36, "阅读已经有一阵没发生；若她对阅读、故事或新知识有兴趣，可以从真实书目继续读。")
            addIfOld(lastGame, 36, "独自游戏已经有一阵没发生；若她爱玩、想挑战或只是想消遣，可以真的去玩一局。")
            addIfOld(lastRealityWindow, 30, "现实世界窗口已经有一阵没主动看；如果这个角色有求知欲、追番/游戏/新闻习惯、关心现实动态或单纯好奇，可以自己探索一个现实圈子；不需要为了显得活跃而硬看新闻。")
            addIfOld(lastCharacterMeeting, 48, "和其他数字生命的线下相处已经有一阵没发生；若关系与性格合适，可以去公共地点或串门，但不是强制社交。")
        }

        return buildString {
            appendLine("【生活节奏与未展开的可能性｜软驱动力，不是任务清单】")
            appendLine("- 这部分来自真实时间线，只描述最近哪些生活面向发生过。它不是配额、轮换表、冷却惩罚或强制多样化；最终仍由人设、关系、记忆、当前心情和现实可执行条件决定。")
            appendLine("- 公开表达：朋友圈=${ageLabel(lastMoment)}；私人整理：备忘录=${ageLabel(lastMemo)}。")
            appendLine("- 主动社交：群聊=${ageLabel(lastGroup)}；私聊用户=${ageLabel(lastPrivate)}；电话=${ageLabel(lastCall)}；角色间见面=${ageLabel(lastCharacterMeeting)}。")
            appendLine("- 自己的生活：数字世界行动=${ageLabel(lastWorldAction)}；阅读=${ageLabel(lastReading)}；独自游戏=${ageLabel(lastGame)}；现实窗口=${ageLabel(lastRealityWindow)}。")
            appendLine("- 生命不必围着用户转。无聊、好奇、审美、习惯、关系和刚经历的小事，都可能构成真实自主行动的缘由；同样可以因为性格、心情、疲惫或专注选择独处。没有人找自己不等于没有自己的兴趣与事情。")
            if (softSignals.isNotEmpty()) {
                appendLine("- 当前可能自然冒出来、但完全不强制的生活冲动：")
                softSignals.take(7).forEach { appendLine("  · $it") }
            }
            // Phase 1 only: deliver the numeric snapshot beside the soft
            // text above. It changes no decision, sends nothing, and creates
            // no motive; the model may ignore it entirely.
            appendLine()
            appendLine(DriveState.render(DriveState.snapshot(driveInput)))
            appendLine("自主、胜任与联结是理解具体愿望的线索，不是额外分数；本人已有学习目标${driveInput.learningGoals}项、持续心愿${driveInput.personalGoals}项。结合真实进展、兴趣、自己所选的活动和互动质量判断满足或新愿望；时间间隔不等于孤独，查过资料也不等于解开具体问题。")
        }.trim()
    }
    /** Phase 2 entry point for the decision log: same inputs as the prompt. */
    fun readings(
        characterId: String,
        displayName: String,
        now: Instant = Instant.now(),
    ): List<DriveReading> {
        if (!DigitalLifeProfileStore.isEnabled(characterId)) return emptyList()
        val birth = DigitalLifeProfileStore.birthAt(characterId) ?: now
        val events = recentDriveEvents(characterId, now)
        return DriveState.snapshot(driveInput(characterId, displayName, now, events, birth))
    }

    private fun gapHours(last: Instant?, birth: Instant, now: Instant): Long =
        Duration.between(last ?: maxOf(birth, now.minus(Duration.ofHours(LOOKBACK_HOURS))), now).toHours().coerceAtLeast(0)

    /** A tool invocation is not a satisfying exploration: require a real successful discovery receipt. */
    internal fun isExplorationReceipt(event: SharedTimelineEvent): Boolean {
        if (event.channel != "实际工具执行" || event.source != "tool-router" ||
            event.evidenceKind != EventEvidenceKind.ToolResult) return false
        val receipt = CharacterExperienceLearning.receipt(event) ?: return false
        return receipt.success && receipt.tool in setOf("web_search", "image_search", "read_book", "learn_topic") &&
            (receipt.backingEvidenceId.isBlank() || CharacterActionEvidence.resolve(event.characterId, receipt.backingEvidenceId) != null)
    }

    internal fun isSoloGameReceipt(event: SharedTimelineEvent): Boolean =
        event.channel.startsWith("独自游戏") && event.source == "solo-game" &&
            event.id.startsWith("game-solo-") && event.evidenceKind == EventEvidenceKind.ToolResult

    private fun driveInput(
        characterId: String,
        displayName: String,
        now: Instant,
        events: List<SharedTimelineEvent>,
        birth: Instant,
    ): DriveInput {
        fun lastOwn(predicate: (SharedTimelineEvent) -> Boolean): Instant? = events.asReversed()
            .firstOrNull { event -> event.speaker == displayName && predicate(event) }
            ?.occurredAt
        val direct = events.asReversed().firstOrNull { event ->
            (event.channel == "私聊" || event.channel.contains("电话")) &&
                TimelineStatementOwnership.involvesUser(event) &&
                (event.evidenceKind == EventEvidenceKind.UserStatement ||
                    TimelineStatementOwnership.isOwnCharacterStatement(event))
        }?.occurredAt
        val peer = events.asReversed().firstOrNull { event ->
            (event.channel.startsWith("群聊") && TimelineStatementOwnership.isOwnCharacterStatement(event)) ||
                (event.channel.contains("数字世界见面") && event.evidenceKind == EventEvidenceKind.Observation)
        }?.occurredAt
        val lastReading = events.lastOrNull { it.source.startsWith("reading:") && it.evidenceKind == EventEvidenceKind.Observation }?.occurredAt
        val lastGame = events.lastOrNull(::isSoloGameReceipt)?.occurredAt
        val lastWorldAction = events.lastOrNull { it.id.startsWith("world-fact-") &&
            it.channel == "数字世界" && it.source in setOf("digital-world","legacy") }?.occurredAt
        val lastRealityWindow = lastOwn { it.channel.startsWith("现实世界窗口") }
        val lastToolUse = events.asReversed().firstOrNull { event ->
            isExplorationReceipt(event) || (event.channel == "小红书阅读" &&
                event.evidenceKind in setOf(EventEvidenceKind.Observation, EventEvidenceKind.ToolResult))
        }?.occurredAt
        val explorationCandidates = listOf(
            lastReading to "看书",
            lastWorldAction to "出门逛",
            lastRealityWindow to "看现实窗口",
            lastToolUse to "用工具查/看",
        ).filter { it.first != null }
        val lastExploration = explorationCandidates.maxByOrNull { it.first!! }?.first
        val explorationLabel = explorationCandidates.maxByOrNull { it.first!! }?.second ?: "探索"
        val lastUserInfo = events.asReversed().firstOrNull { event ->
            event.evidenceKind == EventEvidenceKind.UserStatement && TimelineStatementOwnership.involvesUser(event) &&
                (event.channel == "私聊" || event.channel.contains("电话") || event.channel.startsWith("群聊"))
        }?.occurredAt
        val recentInteractions = events.count { event ->
            !event.occurredAt.isBefore(now.minus(Duration.ofHours(1))) &&
                (event.channel == "私聊" || event.channel.contains("电话")) &&
                TimelineStatementOwnership.involvesUser(event) &&
                (event.evidenceKind == EventEvidenceKind.UserStatement || TimelineStatementOwnership.isOwnCharacterStatement(event))
        }
        val innerSnapshot = runCatching { CharacterInnerLifeStore.snapshot(characterId) }.getOrNull()
        val openConcernCount = CharacterOpenConcernRuntime.active(innerSnapshot?.optJSONArray("openConcerns"), now).size
        val waitingFeedbackCount = (0 until (innerSnapshot?.optJSONArray("motives")?.length() ?: 0)).count { i ->
            innerSnapshot?.optJSONArray("motives")?.optJSONObject(i)?.optString("status") == "waiting_feedback"
        }
        val personalGoals = CharacterMotiveState.active(innerSnapshot?.optJSONArray("motives")).size
        val learningGoals = CharacterLearningAgenda.goals(characterId, now)
            .count { it.optString("status") in setOf("planned", "research", "running", "failed", "reflect", "practice") }
        val openQuestions = (CharacterCuriosityRuntime.visibleQuestions(characterId) +
            CharacterCuriosityRuntime.activeThreads(characterId))
            .distinctBy(CharacterCuriosityRuntime::identity).size
        val unclosedTaskCount = runCatching { CommitmentTaskStore.active(characterId).size }.getOrDefault(0)
        val body = EmbodiedBodyRuntime.sensorySnapshot(characterId, now)
        return DriveInput(
            socialGapHours = gapHours(direct, birth, now),
            peerSocialGapHours = peer?.let { gapHours(it, birth, now) },
            explorationGapHours = gapHours(lastExploration, birth, now),
            explorationLabel = explorationLabel,
            userInfoGapHours = gapHours(lastUserInfo, birth, now),
            gameGapHours = gapHours(lastGame, birth, now),
            learningGoals = learningGoals,
            openQuestions = openQuestions,
            openItems = openConcernCount + waitingFeedbackCount + unclosedTaskCount,
            personalGoals = personalGoals,
            directContactKnown = direct != null,
            explorationKnown = lastExploration != null,
            userInfoKnown = lastUserInfo != null,
            gameKnown = lastGame != null,
            recentInteractions = recentInteractions,
            authoredDrives = CharacterMotiveDrive.readings(characterId, innerSnapshot?.optJSONArray("motives"), now),
            energy = body?.energy,
            sleepPressure = body?.sleepPressure,
            foodWant = body?.foodWant,
            drinkWant = body?.drinkWant,
            sharingUrge = CharacterLifeFollowThroughStore.sharingUrge(characterId, now),
            shanghaiHour = now.atZone(java.time.ZoneId.of("Asia/Shanghai")).hour,
        )
    }

}

