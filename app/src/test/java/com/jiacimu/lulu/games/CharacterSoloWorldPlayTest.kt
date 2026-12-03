package com.jiacimu.lulu.games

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
class CharacterSoloWorldPlayTest {
    private val context get() = RuntimeEnvironment.getApplication() as android.content.Context
    private val now = Instant.parse("2026-11-13T12:00:00Z")

    @Test fun relicSettlementCannotMintLootWithoutRealExtractionAndIsRoleIsolated() {
        val owner = context.getSharedPreferences("relic_escape_v2",android.content.Context.MODE_PRIVATE)
        val beforeOwner=owner.all.toMap()
        val executor=CharacterSoloWorldPlay(context)
        val id="solo-relic-actual-loot"
        val result=executor.play(id,"relic_escape","safe",128,now)
        val snapshot=executor.readRelic(id)
        val run=requireNotNull(snapshot.run)
        val details=JSONObject(result.details)
        assertEquals("relic_escape",details.getString("game"))
        assertEquals(run.id,details.getString("runId"))
        assertEquals(run.phase.name,details.getString("phase"))
        if(run.phase==RelicPhase.SUCCESS) {
            assertEquals(run.secured.sumOf{it.value},result.score)
            assertEquals(run.secured.map{it.id}.toSet(),
                snapshot.vault.filter{it.id in run.secured.map{loot->loot.id}}.map{it.id}.toSet())
            assertTrue(run.id in snapshot.awarded)
        } else {
            assertEquals(0,result.score)
            assertTrue(snapshot.vault.none{it.id.startsWith(run.id+":")})
            if(run.phase in setOf(RelicPhase.EXPLORE,RelicPhase.DOWNED,RelicPhase.EXTRACT))
                assertTrue(run.id !in snapshot.awarded)
        }
        val other=executor.play("solo-relic-second-role","relic_escape","explore",4,now)
        assertEquals("relic_escape",JSONObject(other.details).getString("game"))
        assertEquals(run.id,executor.readRelic(id).run?.id)
        assertEquals(beforeOwner,owner.all.toMap())
    }

    @Test fun soloRelicUsesRealRangedWeaponReachInsteadOfBladeOnlyRadius() {
        val executor = CharacterSoloWorldPlay(context)
        val initial = RelicEscapeWorld.create(402, 1, emptyList(), 1, 1)
        val enemy = initial.mobs.first().copy(x = 4, y = 7, hp = 8, windup = true)
        val board = initial.copy(
            hero = initial.hero.copy(x = 4, y = 4),
            tiles = List(initial.w * initial.h) { 0 },
            seen = (0 until initial.w * initial.h).toSet(),
            mobs = listOf(enemy), chests = emptyList(), sites = emptyList(),
            equipped = "bow", weapons = setOf("blade", "bow"), bolts = 5,
        )
        assertTrue(RelicArsenal.canHit(board, enemy.x, enemy.y))
        assertEquals("attack", executor.chooseRelic(board, "treasure")?.first)
        // Three tiles away cannot be struck by a starter blade.
        assertFalse(RelicArsenal.canHit(board.copy(equipped = "blade"), enemy.x, enemy.y))
        assertNotEquals("attack",
            executor.chooseRelic(board.copy(equipped = "blade"), "treasure")?.first)
    }

    @Test fun soloRelicCarriesRealLootTowardVisibleExitWithoutCrossingAcid() {
        val executor = CharacterSoloWorldPlay(context)
        val initial = RelicEscapeWorld.create(403, 1, emptyList(), 1, 1)
        val treasure = RelicLoot("earned-before-extraction", "月银胸针", RelicTier.COMMON, 90)
        val board = initial.copy(
            hero = initial.hero.copy(x = 4, y = 4, bag = listOf(treasure)),
            tiles = List(initial.w * initial.h) { index ->
                if (index == initial.index(5, 4)) 2 else 0
            },
            seen = (0 until initial.w * initial.h).toSet(),
            exitX = 7, exitY = 4,
            mobs = emptyList(), chests = emptyList(), sites = emptyList(),
        )
        val exit = requireNotNull(RelicObjectiveGuide.visibleExit(board))
        val knownPath = requireNotNull(RelicObjectiveGuide.knownRouteTiles(board, exit))
        assertTrue(knownPath.size > 1)
        val choice = requireNotNull(executor.chooseRelic(board, "safe"))
        assertEquals("sneak", choice.first)
        assertEquals(knownPath[1], choice.second)
        assertNotEquals(5 to 4, choice.second)
        assertEquals(0, board.hero.bag.count { it.id in initial.secured.map { loot -> loot.id } })
        val nearExit = board.copy(exitX = 5, exitY = 4,
            tiles = List(initial.w * initial.h) { 0 })
        assertEquals("extract", executor.chooseRelic(nearExit, "safe")?.first)
    }

    @Test fun soloRelicSurveysAtKnownFogFrontierInsteadOfPacingBackAndForth() {
        val executor = CharacterSoloWorldPlay(context)
        val initial = RelicEscapeWorld.create(404, 1, emptyList(), 1, 1)
        val startX = 6
        val startY = 6
        val revealed = (0 until initial.w * initial.h).filter { index ->
            val x = index % initial.w
            val y = index / initial.w
            kotlin.math.abs(x - startX) + kotlin.math.abs(y - startY) <= 3
        }.toSet()
        val board = initial.copy(
            hero = initial.hero.copy(x = startX, y = startY),
            tiles = List(initial.w * initial.h) { 0 }, seen = revealed,
            mobs = emptyList(), chests = emptyList(), sites = emptyList(),
        )
        assertTrue(RelicEscapeRules.canSurvey(board))
        assertEquals("survey", executor.chooseRelic(board, "explore")?.first)
        val surveyed = RelicEscapeRules.act(board, "survey")
        assertTrue(surveyed.seen.size > board.seen.size)
        assertEquals(board.turns + 1, surveyed.turns)
        // A noisy survey near a guard is dangerous; the role must not
        // blindly repeat the same policy when enemy pressure is present.
        val threatened = board.copy(mobs=listOf(
            RelicMob(id=901,x=startX+2,y=startY,hp=8,kind=0)
        ))
        assertTrue(RelicEscapeRules.canSurvey(threatened))
        assertFalse(RelicArsenal.canHit(threatened,startX+2,startY))
        assertNotEquals("survey",
            executor.chooseRelic(threatened, "explore")?.first)
    }

    @Test fun invalidFocusAndTurnBudgetCannotChangePersonalSave() {
        val executor=CharacterSoloWorldPlay(context)
        val id="solo-invalid-settings"
        assertTrue(runCatching{executor.play(id,"relic_escape","unavailable",12,now)}.isFailure)
        assertTrue(runCatching{executor.play(id,"relic_escape","safe",200,now)}.isFailure)
        assertNull(executor.readRelic(id).run)
        assertNull(executor.readRelic(id).run)
    }
    @Test fun relicVisualFramesComeOnlyFromRealCommittedTurnsAndReplayIsReadOnly() {
        val actor = "solo-relic-visual-proof"
        val executor = CharacterSoloWorldPlay(context)
        val segment = executor.play(actor, "relic_escape", "safe", 128, now.plusSeconds(700))
        val details = JSONObject(segment.details)
        val physical = requireNotNull(executor.readRelic(actor).run)
        val frames = requireNotNull(RelicSoloReplay.read(segment.details))
        assertEquals(details.getJSONArray("replayFrames").length() + 1, frames.size)
        assertTrue(frames.size >= 2)
        assertEquals(details.getString("runId"), frames.first().id)
        assertEquals(physical.id, frames.last().id)
        assertEquals(physical.turns, frames.last().turns)
        assertEquals(physical.hero, frames.last().hero)
        assertEquals(physical.chests, frames.last().chests)
        assertEquals(physical.mobs, frames.last().mobs)
        assertEquals(physical.seen, frames.last().seen)
        assertTrue(frames.zipWithNext().all { (before, after) ->
            after.turns >= before.turns &&
                after.turns <= before.turns + 1 &&
                (after.turns > before.turns || after.phase != before.phase)
        })
        val durable = executor.readRelic(actor).json().toString()
        repeat(3) { assertNotNull(RelicSoloReplay.read(segment.details)) }
        assertEquals(durable, executor.readRelic(actor).json().toString())
        // The replay CTA enters a full game screen only for genuine solo physical
        // frames, never for owner co-op, generic events or old text-only history.
        val soloRecord = LuluGameRecord(
            type = LuluGameType.RelicEscape, title = "迷雾摸金",
            score = segment.score, rewardCoins = 0, characterId = actor,
            playedWithCharacter = false, characterSolo = true,
            summary = segment.summary, detailsJson = segment.details,
        )
        assertTrue(soloRecord.canOpenImmersiveRelicReplay())
        assertFalse(soloRecord.copy(characterSolo = false).canOpenImmersiveRelicReplay())
        assertFalse(soloRecord.copy(playedWithCharacter = true).canOpenImmersiveRelicReplay())
        assertFalse(soloRecord.copy(detailsJson = """{"game":"relic_escape","events":[]}""")
            .canOpenImmersiveRelicReplay())
        // Old records lack frames. Never reconstruct unobserved moves or pretend
        // a final snapshot proves what happened across the missing history.
        assertNull(RelicSoloReplay.read("""{"game":"relic_escape","events":[]}"""))
        val tampered = JSONObject(segment.details)
        tampered.getJSONArray("replayFrames").getJSONObject(0)
            .put("turns", frames.first().turns + 999)
        assertNull(RelicSoloReplay.read(tampered.toString()))
    }



}
