package com.jiacimu.lulu.games

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelReply
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.data.CharacterObservedMoment
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Explicit speech is independent of the current turn; only current room members hear it. */
@Composable
internal fun GameLiveOwnerConversation(
    gameId: String, title: String, roomId: String, live: GameLiveSession,
    facts: () -> String,
) {
    val context = LocalContext.current.applicationContext
    val queue = remember(live) { Channel<Pair<String, String>>(Channel.UNLIMITED) }
    SideEffect {
        live.onOwnerMessage = { message, fromSpeech ->
            val members = live.participantIds
            if (members.isNotEmpty()) {
                GameTeamConversationTimeline.recordOwner(context, gameId, roomId, members, message, fromSpeech)
                // Same default as Yacht: address the named teammate if unambiguous,
                // otherwise use the first seated role instead of billing every role.
                val actor = members.firstOrNull { id ->
                    val name = MigratedDomainStores.characters.get(id).displayName
                    name.isNotBlank() && message.contains(name)
                } ?: members.first()
                val observation = facts() + "\n主人刚刚说：" + message
                queue.trySend(actor to observation)
                live.conversationStatus = "听到了，准备回应…"
            }
        }
    }
    DisposableEffect(live) {
        onDispose { queue.close(); live.onOwnerMessage = { _, _ -> } }
    }
    LaunchedEffect(live) {
        for ((actor, observation) in queue) {
            live.conversationStatus = "角色正在回应…"
            val answer = LuluAiServices.gateway.generate(
                characterId = actor, facts = observation,
                instruction = "你正在和主人实时连麦玩" + title +
                    "。结合真实现场自然回应，允许安静；不要替主人操作、不要预言未知结果。只返回JSON对象，text为真正想说的话，可为空；speechText保留同一原话并依开放式规则标注声音，不写入text。\n" + com.jiacimu.lulu.VoicePerformance.direction,
                source = "游戏·连麦", title = title + "·连麦回应",
                capturePrivateMoment = true, maxTokens = 6144,
                usage = ModelUsage.Game, contextMode = CompanionContextMode.Full,
            )
            currentCoroutineContext().ensureActive()
            answer.onSuccess { reply ->
                val structured = com.jiacimu.lulu.data.ModelStructuredOutput.objectOrNull(reply.text)
                val text = structured?.optString("text")?.trim()
                if (text == null) {
                    live.conversationStatus = "回应格式无效，可以再说一次"
                } else {
                    val event = java.util.UUID.randomUUID().toString()
                    CharacterObservedMoment.recordScene(actor, reply, title, roomId, event, observation, outward = text)
                    if (text.isNotBlank()) live.companionSaid(actor, text, event, structured?.optString("speechText").orEmpty())
                    live.conversationStatus = ""
                }
            }.onFailure { failure ->
                live.conversationStatus = "回应失败：" + (failure.message ?: "可以再说一次")
            }
        }
    }
}

internal data class GomokuRoleChoice(val index: Int, val speech: String, val reply: ModelReply? = null)

/** Board is public; the model picks an empty cell. No automatic opponent fallback. */
internal fun parseGomokuRoleChoice(raw: String, board: List<Int>): GomokuRoleChoice? = runCatching {
    val json = JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
    require(board.size == 225 && json.getString("action") == "place")
    val row = json.getInt("row")
    val col = json.getInt("col")
    require(row in 1..15 && col in 1..15)
    val index = (row - 1) * 15 + col - 1
    require(board[index] == 0)
    GomokuRoleChoice(index, json.optString("say").trim().take(180))
}.getOrNull()

internal fun gomokuPublicBoard(board: List<Int>): String =
    board.chunked(15).mapIndexed { row, cells ->
        (row + 1).toString() + " " + cells.joinToString(" ") {
            when (it) { 1 -> "黑"; 2 -> "白"; else -> "." }
        }
    }.joinToString("\n")

internal suspend fun requestGomokuRoleChoice(actor: String, board: List<Int>, ownerSpeech: String): Result<GomokuRoleChoice> {
    val facts = "五子棋真实棋盘，主人执黑，你执白。行列从1到15，点表示空位。当前轮到你。\n" +
        gomokuPublicBoard(board) + "\n主人最近说的话：" + ownerSpeech
    return LuluAiServices.gateway.generate(
        characterId = actor, facts = facts,
        instruction = "根据棋盘、你的个性和竞技意图自主选择一个空格；横竖斜连续五子获胜。可以根据现场自然说一句话或保持沉默。只返回JSON：{\"action\":\"place\",\"row\":8,\"col\":8,\"say\":\"\"}。数字仅是格式例子，必须按真实棋盘决定，不能填已占位置。",
        source = "游戏·五子棋本人决策", title = "五子棋·本人落子",
        capturePrivateMoment = true, maxTokens = 6144, usage = ModelUsage.Game,
        contextMode = CompanionContextMode.Full,
    ).mapCatching { reply ->
        val choice = parseGomokuRoleChoice(reply.text, board) ?: error("角色未选择合法空位，请重试")
        choice.copy(reply = reply)
    }
}
