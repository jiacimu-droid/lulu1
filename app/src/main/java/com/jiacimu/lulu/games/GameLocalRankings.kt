package com.jiacimu.lulu.games

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A leaderboard belongs to the individual game, not to the arcade hall.
 * Old records remain readable even if a game has been retired.
 */
internal object GameLocalRankings {
    val supportedIds = setOf(
        "skyfall", "yacht_dice", "memory_match", "turtle_soup",
        "gomoku", "roleplay", "block_island", "relic_escape",
    )

    fun typeFor(gameId: String): LuluGameType? = when (gameId) {
        "yacht_dice" -> LuluGameType.YachtDice
        "memory_match" -> LuluGameType.MemoryMatch
        "turtle_soup" -> LuluGameType.TurtleSoup
        "gomoku" -> LuluGameType.Gomoku
        "roleplay" -> LuluGameType.RoleplayAdventure
        "block_island" -> LuluGameType.BlockIsland
        "relic_escape" -> LuluGameType.RelicEscape
        else -> null
    }

    internal data class Entry(val id: String, val label: String, val value: Long)

    /**
     * For games without a dedicated wallet/scorebook only actual committed
     * positive scores can enter the high-score table. Never invent role scores
     * from a cooperative owner's record or treat an invitation as a match.
     */
    fun scoredHistory(gameId: String, records: List<LuluGameRecord>): List<Entry> {
        val type = typeFor(gameId) ?: return emptyList()
        return records.asSequence()
            .filter { it.type == type && it.score > 0 }
            .map { record ->
                val id = if (record.characterSolo && record.characterId.isNotBlank())
                    "role:" + record.characterId else "user"
                Entry(id, if (id == "user") "你" else record.characterId, record.score.toLong())
            }
            .groupBy { it.id }
            .mapNotNull { (_, rows) -> rows.maxByOrNull(Entry::value) }
            .sortedByDescending(Entry::value)
    }
}

@Composable
internal fun GameLocalRankingsDialog(
    gameId: String,
    gameTitle: String,
    records: List<LuluGameRecord>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val result = remember(gameId, records) {
        when (gameId) {
            "skyfall" -> SkyfallLedger(context).snapshot().wallets.map {
                GameLocalRankings.Entry(it.id, it.name, it.coins)
            }
            "yacht_dice" -> YachtHighScores(context).also { board ->
                records.filter { it.type == LuluGameType.YachtDice }.forEach(board::ingest)
            }.ranking().map { GameLocalRankings.Entry(it.id, it.name, it.score.toLong()) }
            else -> GameLocalRankings.scoredHistory(gameId, records)
        }
    }
    val unit = if (gameId == "skyfall") "游戏币" else "分"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(gameTitle + " · 排行榜", fontSize = 20.sp,
                    fontWeight = FontWeight.Bold)
                Text(
                    when (gameId) {
                        "skyfall" -> "本机当前游戏币资产"
                        "yacht_dice" -> "本机历史最高分 · 按参与者"
                        else -> "本机历史最高分 · 仅计已保存的真实成绩"
                    },
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            if (result.isEmpty()) {
                Text("暂无可排行的已结算成绩。完成一局后会自动记录。",
                    fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 390.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(result, key = { _, item -> item.id }) { index, item ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text((index + 1).toString().padStart(2, '0'),
                                modifier = Modifier.width(29.dp),
                                fontWeight = FontWeight.Black,
                                color = MaterialTheme.colorScheme.primary)
                            Text(item.label, modifier = Modifier.weight(1f),
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface)
                            Text(String.format(java.util.Locale.US, "%,d", item.value) + " " + unit,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface)
                        }
                        if (index < result.lastIndex) HorizontalDivider(
                            thickness = .5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("返回游戏") }
        },
    )
}
