package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.SharedExperienceTimeline
import java.time.Instant

/** A voluntary interruption is neither a win, a loss, nor a completed match. */
internal data class GameInterruptionReceipt(
    val gameId: String,
    val runId: String,
    val participants: List<String>,
)

/** Game roster and lifecycle facts belong to the game engine, never to the global picker. */
internal object GameSessionExitPolicy {
    fun memoryInProgress(game: MemoryMatchState): Boolean =
        !game.finished && (game.moves > 0 || game.characterMoves > 0 ||
            game.opened.isNotEmpty() || game.characterOpened.isNotEmpty() ||
            game.matched.isNotEmpty() || game.characterMatched.isNotEmpty())
}

/**
 * Notify only real seated characters AFTER the authoritative active-room state
 * has been durably interrupted. The same run/recipient can be delivered only once.
 * No false scoreboard, fabricated winner, or AI call is created.
 */
internal object GameSessionInterruption {
    fun record(
        context: Context,
        receipt: GameInterruptionReceipt,
        at: Instant = Instant.now(),
    ): Boolean {
        val title = GameInvitationCatalog.title(receipt.gameId) ?: return false
        if (receipt.runId.isBlank()) return false
        val recipients = receipt.participants.map(String::trim)
            .filter(String::isNotBlank).distinct()
        if (recipients.isEmpty()) return true
        SharedExperienceTimeline.initialize(context.applicationContext)
        recipients.forEach { characterId ->
            val eventId = "game-interrupted-${receipt.gameId}-${receipt.runId}-$characterId"
            if (SharedExperienceTimeline.eventsByIds(characterId, listOf(eventId)).isEmpty()) {
                SharedExperienceTimeline.record(
                    eventId = eventId,
                    characterId = characterId,
                    channel = "共同游戏《$title》·中断通知",
                    speaker = "游戏规则实际执行回执",
                    content = "主人主动结束了《$title》本局游戏。该局已中断，原进度不能继续；" +
                        "这是主动离场，不代表通关、胜负或你的失误。下一局需要重新组队。",
                    occurredAt = at,
                    sessionId = "game-session-${receipt.gameId}-${receipt.runId}",
                    source = "game-session-interrupted",
                    evidenceKind = EventEvidenceKind.ToolResult,
                    triggerExtraction = false,
                )
            }
        }
        return recipients.all { recipient ->
            val eventId = "game-interrupted-${receipt.gameId}-${receipt.runId}-$recipient"
            SharedExperienceTimeline.eventsByIds(recipient, listOf(eventId)).any {
                it.source == "game-session-interrupted"
            }
        }
    }
}
