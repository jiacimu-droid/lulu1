package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.games.LuluGames
import com.jiacimu.lulu.games.LuluGameEdition
import com.jiacimu.lulu.games.LuluGameType
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SoloGameSystemNoticeTest {
    @Test fun autonomousGameSendsOneIndependentSystemReceiptFromSavedPhysicalRun() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        LuluRepositories.initialize(app)
        MigratedDomainStores.initialize(app)
        SharedExperienceTimeline.initialize(app)
        LuluGames.initialize(app)
        val actor = MigratedDomainStores.characters.create("独玩回执验收-${UUID.randomUUID().toString().take(8)}")
        val id = actor.characterId
        val gameId = if (LuluGameEdition.worldGamesEnabled) "relic_escape" else "memory_match"
        val arguments = JSONObject().put("gameId", gameId).apply {
            if (gameId == "relic_escape") {
                put("focus", "safe")
                put("turns", 128)
            }
        }
        val result = CompanionActionRuntime.execute(app, id, "play_solo_game",
            arguments, Instant.parse("2026-11-15T09:00:00Z"))
        assertTrue(result.summary, result.success)
        val record = LuluGames.store.state.value.records.first { it.id == result.evidenceId.removePrefix("game-solo-") }
        assertTrue(record.characterSolo)
        assertFalse(record.playedWithCharacter)
        assertEquals(
            if (LuluGameEdition.worldGamesEnabled) LuluGameType.RelicEscape else LuluGameType.MemoryMatch,
            record.type,
        )
        assertEquals(id, record.characterId)
        val conversation = MigratedDomainStores.chat.conversations.value.first {
            it.characterId == id && it.groupChat == null
        }
        val receiptId = "life-game:${record.id}"
        val receipt = MigratedDomainStores.chat.messages(conversation.id).value.single { it.id == receiptId }
        assertEquals(LuluChatMessage.Sender.System, receipt.sender)
        assertEquals("[共同活动] ${actor.displayName}独自玩了游戏", receipt.content)
        val evidence = SharedExperienceTimeline.eventsByIds(id, listOf(result.evidenceId)).single()
        assertEquals(EventEvidenceKind.ToolResult, evidence.evidenceKind)
        assertTrue(evidence.content.contains(record.summary))
        assertTrue(evidence.content.contains("得分：${record.score}"))
        PrivateLifeChatReceipt.soloGame(app, id, record.id)
        assertEquals(listOf(receipt), MigratedDomainStores.chat.messages(conversation.id).value
            .filter { it.id == receiptId })
        if (LuluGameEdition.worldGamesEnabled) {
            val phase = JSONObject(record.detailsJson).getString("phase")
            if (phase != "SUCCESS") assertEquals(0, record.score)
        } else {
            assertEquals("memory_match", JSONObject(record.detailsJson).getString("game"))
        }
    }
}
