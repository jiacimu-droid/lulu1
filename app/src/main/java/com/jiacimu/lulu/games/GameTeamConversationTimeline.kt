package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.UserProfileContext
import java.time.Instant
import java.util.UUID

/**
 * Original-world game conversation adapter. Only witnessed player messages and
 * accepted role speech become facts; no parallel chat store or additional AI call.
 */
internal object GameTeamConversationTimeline {
    private val titles = mapOf(
        "block_island" to "方块小岛",
        "relic_escape" to "迷雾摸金",
        "star_bridge" to "星桥旅伴",
        "turtle_soup" to "海龟汤",
        "yacht_dice" to "快艇骰子",
        "memory_match" to "记忆配对",
        "gomoku" to "五子棋",
        "skyfall" to "极限跳伞",
    )
    private fun room(game: String, run: String) = "game-session-" + game + "-" + run
    private fun eventId(game: String, run: String, utterance: String, recipient: String) =
        "game-conversation-" + game + "-" + run + "-" + utterance + "-" + recipient

    fun recordOwner(
        context: Context, game: String, run: String, participants: Collection<String>,
        text: String, fromSpeech: Boolean,
        utteranceId: String = UUID.randomUUID().toString(),
        at: Instant = Instant.now(),
    ): Boolean = record(context, game, run, participants, text, null, utteranceId, at,
        if (fromSpeech) "game-team-owner-stt" else "game-team-owner-text")

    fun recordCompanion(
        context: Context, game: String, run: String, participants: Collection<String>,
        authorId: String, text: String,
        utteranceId: String = UUID.randomUUID().toString(),
        at: Instant = Instant.now(),
    ): Boolean = record(context, game, run, participants, text, authorId, utteranceId, at,
        "game-team-companion")

    private fun record(
        context: Context, game: String, run: String, participants: Collection<String>,
        text: String, authorId: String?, utteranceId: String, at: Instant, source: String,
    ): Boolean {
        val title = titles[game] ?: return false
        val recipients = participants.filter { it.isNotBlank() }.distinct()
        val clean = text.trim()
        if (recipients.isEmpty() || run.isBlank() || utteranceId.isBlank() || clean.isEmpty() ||
            (authorId != null && authorId !in recipients)) return false
        SharedExperienceTimeline.initialize(context.applicationContext)
        val speaker = if (authorId == null) UserProfileContext.displayLabel()
            else MigratedDomainStores.characters.get(authorId).displayName
        val kind = if (authorId == null) EventEvidenceKind.UserStatement
            else EventEvidenceKind.CharacterStatement
        recipients.forEach { recipient ->
            val id = eventId(game, run, utteranceId, recipient)
            // Replayed callbacks cannot rewrite the original heard utterance.
            if (SharedExperienceTimeline.eventsByIds(recipient, listOf(id)).isEmpty()) {
                SharedExperienceTimeline.record(
                    eventId = id, characterId = recipient,
                    channel = "共同游戏《" + title + "》·队伍交流",
                    speaker = speaker, content = clean, occurredAt = at,
                    sessionId = room(game, run), source = source, evidenceKind = kind,
                )
            }
        }
        return recipients.all { recipient ->
            SharedExperienceTimeline.eventsByIds(recipient,
                listOf(eventId(game, run, utteranceId, recipient))).isNotEmpty()
        }
    }

    /**
     * A soup reveal is an authoritative game result, not something the role
     * guessed during play. Keep the locked truth hidden until the actual room
     * has been settled, then give every seated participant the same outcome.
     * Switching puzzles is not a reveal and must never expose the old answer.
     */
    fun recordSoupConclusion(
        context: Context, settled: SoupRoom, skipped: Boolean,
        at: Instant = Instant.now(),
    ): Boolean {
        if (!settled.started || !settled.revealed) return false
        val recipients = settled.companions.filter(String::isNotBlank).distinct()
        if (recipients.isEmpty()) return false
        val result = buildString {
            append("共同海龟汤《").append(settled.puzzle.title).append("》已经结束；")
            append("本局提问").append(settled.questionCount).append("次。")
            when {
                skipped -> append("主人选择换题，没有揭晓汤底；参与者尚未知道本题真相。")
                settled.solved -> append("主持人确认已经成功还原真相。")
                else -> append("主人点击了「揭晓汤底」，现在全部在场玩家都能看到答案。")
            }
            if (!skipped) append("正式汤底：").append(settled.puzzle.truth)
        }
        SharedExperienceTimeline.initialize(context.applicationContext)
        recipients.forEach { recipient ->
            val id = "game-soup-conclusion-" + settled.id + "-" + recipient
            if (SharedExperienceTimeline.eventsByIds(recipient, listOf(id)).isEmpty()) {
                SharedExperienceTimeline.record(
                    eventId = id, characterId = recipient,
                    channel = "共同游戏《海龟汤》·结算",
                    speaker = "游戏真实揭晓",
                    content = result, occurredAt = at,
                    sessionId = room("turtle_soup", settled.id),
                    source = "game-soup-conclusion",
                    evidenceKind = EventEvidenceKind.ToolResult,
                    triggerExtraction = false,
                )
            }
            // Same source-backed memory retrieval as the rest of the character:
            // no new memory system, and deletion of this event invalidates it.
            if (SharedExperienceTimeline.eventsByIds(recipient, listOf(id)).isNotEmpty()) {
                SharedExperienceTimeline.remember(
                    memoryId = id, characterId = recipient,
                    label = "海龟汤真实结局", detail = result,
                    occurredAt = at, strength = 6,
                    sourceEventIds = listOf(id),
                )
            }
        }
        return recipients.all { recipient ->
            SharedExperienceTimeline.eventsByIds(
                recipient, listOf("game-soup-conclusion-" + settled.id + "-" + recipient),
            ).any { it.source == "game-soup-conclusion" &&
                it.evidenceKind == EventEvidenceKind.ToolResult }
        }
    }

    /**
     * The game engine has accepted and applied this role's concrete choice.
     * A model's wish alone is NOT a world event; callers only invoke this AFTER
     * the real game state save/acceptance path succeeds. A chosen multi-turn
     * plan is recorded as a plan, never as its future completion.
     *
     * One actor owns this raw receipt. Other participants learn about visible
     * game changes through their authoritative game state, not a copy of the
     * actor's private intentions. No second memory store or model call.
     */
    fun recordEngineAcceptedAction(
        context: Context, game: String, run: String, actorId: String,
        turn: Int, actionId: String, receipt: String, at: Instant = Instant.now(),
    ): Boolean {
        val title = titles[game] ?: return false
        val summary = receipt.trim()
        if (run.isBlank() || actorId.isBlank() || actionId.isBlank() ||
            turn < 0 || summary.isBlank()) return false
        SharedExperienceTimeline.initialize(context.applicationContext)
        val signature = (actionId + "\n" + summary).hashCode().toUInt().toString(16)
        val id = "game-accepted-$game-$run-$actorId-$turn-$signature"
        if (SharedExperienceTimeline.eventsByIds(actorId, listOf(id)).isEmpty()) {
            SharedExperienceTimeline.record(
                eventId = id, characterId = actorId,
                channel = "共同游戏《$title》·本人行动",
                speaker = "游戏规则实际执行回执",
                content = "本回合已接受本人选择的动作 $actionId；实际游戏状态：${summary.take(500)}。" +
                    "持续计划仅表示已排定，不等于沿途行动或目标完成。",
                occurredAt = at, sessionId = room(game, run),
                source = "game-team-action", evidenceKind = EventEvidenceKind.ToolResult,
                triggerExtraction = false,
            )
        }
        return SharedExperienceTimeline.eventsByIds(actorId, listOf(id))
            .any { it.source == "game-team-action" && it.evidenceKind == EventEvidenceKind.ToolResult }
    }

    /** Bounded first-hand session conversation for this role's existing game-model call. */
    fun recentLines(characterId: String, game: String, run: String): List<String> {
        if (characterId.isBlank() || game !in titles || run.isBlank()) return emptyList()
        return SharedExperienceTimeline.sessionStatementEvents(characterId, room(game, run), 12)
            .filter { it.source == "game-team-companion" ||
                it.source.startsWith("game-team-owner-") }
            .takeLast(8)
            .map { it.speaker + "：" + it.content.take(240) }
    }
}
