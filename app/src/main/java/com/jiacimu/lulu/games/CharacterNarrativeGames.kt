package com.jiacimu.lulu.games

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.data.CharacterObservedMoment
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

private data class RoleplayTurn(val action: String, val roll: Int, val result: String, val roleText: String)

@Composable
internal fun RoleplayAdventureScreen(store: LuluGameStore) {
    val state by store.state.collectAsState()
    val character = MigratedDomainStores.characters.get(state.selectedCharacterId)
    val scope = rememberCoroutineScope()
    var action by remember { mutableStateOf("") }
    var turns by remember { mutableStateOf(emptyList<RoleplayTurn>()) }
    var roleResponse by remember { mutableStateOf(GameRoleResponse()) }
    var busy by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }

    fun act() {
        val clean = action.trim()
        if (clean.isBlank() || busy || finished) return
        val roll = Random.nextInt(1, 21)
        val result = when {
            roll == 20 -> "大成功"
            roll >= 12 -> "成功"
            roll == 1 -> "大失败"
            else -> "失败并出现新麻烦"
        }
        val chapter = when (turns.size) {
            0 -> "倒走旅馆的前厅"
            1 -> "没有住客却亮着灯的307房"
            2 -> "地下钟室"
            else -> "倒走主钟之前"
        }
        val history = turns.takeLast(6).joinToString("\n") { "用户：${it.action}\nd20=${it.roll} ${it.result}\n角色：${it.roleText}" }
        busy = true
        roleResponse = GameRoleResponse(loading = true)
        scope.launch {
            LuluAiServices.gateway.generate(
                characterId = state.selectedCharacterId,
                facts = "轻量跑团《倒走的钟》。当前地点：$chapter。\n已有记录：\n$history\n用户本轮行动：$clean\n程序判定：d20=$roll，$result。",
                instruction = "你既是同伴也是剧情主持。必须接受程序的d20结果，不得改骰；根据结果推进场景并给用户新的可行动线索。保持角色人设，输出2-5句。",
                source = "游戏",
                title = "轻量跑团",
                maxTokens = 620,
                usage = ModelUsage.Game,
            ).onSuccess { reply ->
                // One action is an internal turn of the same adventure, not a game-history record.
                turns = turns + RoleplayTurn(clean, roll, result, reply.text)
                roleResponse = GameRoleResponse(text = reply.text)
                action = ""
            }.onFailure { error ->
                roleResponse = GameRoleResponse(error = error.message ?: "本轮角色回应生成失败；这一幕没有落盘，请重试。")
            }
            busy = false
        }
    }

    fun finishAdventure() {
        if (turns.isEmpty() || finished) return
        finished = true
        val successes = turns.count { it.roll >= 12 }
        val summary = "完成《倒走的钟》共${turns.size}幕，成功${successes}次，最后行动是${turns.last().action}。"
        val details = JSONObject()
            .put("scenario", "倒走的钟")
            .put("completed", true)
            .put("turns", JSONArray().apply {
                turns.forEachIndexed { index, turn ->
                    put(
                        JSONObject()
                            .put("index", index + 1)
                            .put("action", turn.action)
                            .put("roll", turn.roll)
                            .put("result", turn.result)
                            .put("role_text", turn.roleText),
                    )
                }
            })
            .toString()
        val recordId = store.recordExternalGame(
            LuluGameType.RoleplayAdventure,
            "轻量跑团 · 倒走的钟",
            (successes * 20 + turns.size * 5).coerceAtMost(100),
            18,
            summary,
            details,
        )
        saveGameAsSharedMemory(scope, store, recordId)
        requestGameRoleResponse(
            scope = scope,
            store = store,
            recordId = recordId,
            facts = summary,
            instruction = "以角色自己的立场为这次共同冒险收尾，1-4句；不得虚构没有发生的行动。",
            title = "轻量跑团完结",
            onState = { roleResponse = it },
            maxTokens = 460,
        )
    }

    GamePageList {
        item {
            GameCard {
                Text("倒走的钟", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("自由行动 · d20判定 · ${character.displayName}作为同伴和主持人参与", color = GameDesign.muted)
                if (turns.isEmpty()) Text("场景：你和角色刚进入所有钟表都在倒走的旅馆。", color = GameDesign.muted)
            }
        }
        item { GameRolePanel(character.displayName, roleResponse) }
        items(turns) { turn ->
            GameCard {
                Text("你：${turn.action}", fontWeight = FontWeight.SemiBold)
                Text("d20=${turn.roll} · ${turn.result}", color = GameDesign.muted)
                Text("${character.displayName}：${turn.roleText}")
            }
        }
        item {
            GameCard {
                OutlinedTextField(
                    value = action,
                    onValueChange = { action = it },
                    label = { Text("描述你的自由行动") },
                    minLines = 3,
                    enabled = !finished,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = ::act, enabled = action.isNotBlank() && !busy && !finished, modifier = Modifier.fillMaxWidth()) {
                    Text(if (busy) "正在判定并生成…" else "掷d20并行动")
                }
                OutlinedButton(onClick = ::finishAdventure, enabled = turns.isNotEmpty() && !finished, modifier = Modifier.fillMaxWidth()) { Text("结束并保存本次冒险") }
                Text("整次冒险只会在结束时生成一条游戏记录和一条原始时间线；中间每一幕只保留在本局过程里。", color = GameDesign.muted, fontSize = 12.sp)
                if (finished) {
                    Button(
                        onClick = {
                            turns = emptyList()
                            action = ""
                            finished = false
                            roleResponse = GameRoleResponse()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("重新开团") }
                }
            }
        }
    }
}

/** Kept as the game hall entry point; all room state belongs to TurtleSoupRoomScreen. */
@Composable
internal fun TurtleSoupScreen(store: LuluGameStore) {
    TurtleSoupRoomScreen(store)
}

@Composable
internal fun RockPaperScissorsScreen(store: LuluGameStore) {
    val state by store.state.collectAsState()
    val character = MigratedDomainStores.characters.get(state.selectedCharacterId)
    val scope = rememberCoroutineScope()
    val choices = listOf("石头", "剪刀", "布")
    var result by remember { mutableStateOf("") }
    var roleResponse by remember { mutableStateOf(GameRoleResponse()) }

    fun play(user: String) {
        val role = choices.random()
        val outcome = compareRps(user, role)
        result = "你出$user · ${character.displayName}出$role · $outcome"
        val recordId = store.recordExternalGame(
            LuluGameType.RockPaperScissors,
            "一起猜拳",
            when (outcome) { "用户胜" -> 100; "平局" -> 60; else -> 30 },
            if (outcome == "用户胜") 6 else 2,
            result,
            JSONObject().put("user_move", user).put("role_move", role).put("outcome", outcome).toString(),
        )
        saveGameAsSharedMemory(scope, store, recordId)
        requestGameRoleResponse(
            scope = scope,
            store = store,
            recordId = recordId,
            facts = result,
            instruction = "只根据真实猜拳结果，以角色自己的语气回应1-3句，不得修改出拳和胜负。",
            title = "一起猜拳",
            onState = { roleResponse = it },
            maxTokens = 220,
        )
    }

    GamePageList {
        item { GameCard { Text("一起猜拳", fontSize = 22.sp, fontWeight = FontWeight.Bold); Text("真实结果先由游戏引擎生成，再交给角色按人设回应。", color = GameDesign.muted) } }
        item { GameRolePanel(character.displayName, roleResponse) }
        item {
            GameCard {
                choices.forEach { choice -> Button(onClick = { play(choice) }, modifier = Modifier.fillMaxWidth()) { Text(choice) } }
                if (result.isNotBlank()) GameResultBanner(result, success = result.endsWith("用户胜") || result.endsWith("平局"))
            }
        }
    }
}

private fun compareRps(user: String, role: String): String = when {
    user == role -> "平局"
    (user == "石头" && role == "剪刀") ||
        (user == "剪刀" && role == "布") ||
        (user == "布" && role == "石头") -> "用户胜"
    else -> "角色胜"
}
