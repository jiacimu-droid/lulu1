package com.jiacimu.lulu.games

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SkyfallLedgerTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context

    @Test fun earlyExitCannotGuaranteeFreeCoinsAndDistributionIsConsistent() {
        assertEquals(100, SkyfallRules.distanceAt(1.0))
        assertTrue(SkyfallRules.distanceAt(2.0) in 330..332)
        assertTrue(SkyfallRules.distanceAt(10.0) in 866..868)
        assertTrue(SkyfallRules.distanceAt(1_000.0) > 2_400)
        assertTrue(SkyfallRules.payout(100L, 100.0, 200.0) > 5_000L)
        assertEquals(1.0, SkyfallRules.drawCrash(0.0), 0.000001)
        assertEquals(1.0, SkyfallRules.drawCrash(0.04), 0.000001)
        assertEquals(1.9, SkyfallRules.drawCrash(0.5), 0.000001)
        assertEquals(10.0, SkyfallRules.drawCrash(0.905), 0.000001)
        assertTrue(SkyfallRules.drawCrash(0.999) > 50.0)
        assertEquals(0L, SkyfallRules.payout(100L, 1.05, 1.0))
        assertEquals(0L, SkyfallRules.payout(100L, 2.0, 2.0))
        assertEquals(250L, SkyfallRules.payout(100L, 2.5, 4.0))
        assertEquals(5_000L, SkyfallRules.payout(100L, 50.0, 50.01))
    }

    @Test fun claimsOnlyApplyToCurrentHourNeverBackfillAndCannotDoubleCollect() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val ledger = SkyfallLedger(app)
        val now = Instant.parse("2026-11-22T01:05:00Z")
        assertTrue(ledger.claim("user", "你", daily = true, now))
        assertFalse(ledger.claim("user", "你", daily = true, now))
        assertTrue(ledger.claim("user", "你", daily = false, now))
        assertFalse(ledger.claim("user", "你", daily = false, now.plusSeconds(3_000)))
        assertTrue(ledger.claim("user", "你", daily = false, now.plusSeconds(7_200)))
        assertFalse(ledger.claim("user", "你", daily = false, now))
        assertEquals(14_000L, ledger.snapshot().wallets.first().coins)
    }

    @Test fun wagerAndDelayedPayoutSurviveProcessRelaunchWithoutDoubleSettlement() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val ledger = SkyfallLedger(app)
        val start = 1_800_000_000_000L
        ledger.claim("user", "你", daily = true, Instant.ofEpochMilli(start))
        val round = ledger.begin(listOf(SkyfallBet("user", "你", 1_000L)), now = start)
        assertEquals(9_000L, SkyfallLedger(app).snapshot().wallets.first().coins)
        ledger.requestEnd(round.id, userJump = 1.05, now = start + 800L)
        val reopened = SkyfallLedger(app)
        assertNotNull(reopened.snapshot().round)
        val outcome = reopened.settle(round.id, now = start + 2_400L)
        val outcomeAgain = reopened.settle(round.id, now = start + 3_500L)
        assertEquals(outcome, outcomeAgain)
        val coins = reopened.snapshot().wallets.first().coins
        assertEquals(9_000L + outcome.results.first().payout, coins)
        assertNull(reopened.snapshot().round)
        assertEquals(coins, SkyfallLedger(app).snapshot().wallets.first().coins)
    }


    @Test fun impactNeverInventsUserParachuteActionOrPayout() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val ledger = SkyfallLedger(app)
        val start = 1_800_010_000_000L
        ledger.claim("user", "你", daily = true, now = Instant.ofEpochMilli(start))
        val round = ledger.begin(listOf(SkyfallBet("user", "你", 500L)), now = start)
        // Advance past the hidden collision, without any user cash-out tap.
        val impactTime = start +
            (kotlin.math.ln(round.crash.coerceAtLeast(1.0)) / 0.12 * 1_000)
                .toLong() + 2_000L
        val ending = ledger.requestEnd(round.id, null, now = impactTime)
        assertNull("Crash must not auto-open the parachute", ending.userJump)
        assertTrue(ending.endingSince > 0L)
        // An attempted tap after the impact cannot turn the loss into a jump.
        val lateClick = ledger.requestEnd(round.id, 1.05, now = impactTime + 50L)
        assertNull(lateClick.userJump)
        val outcome = ledger.settle(round.id, now = impactTime + 2_000L)
        assertNull(outcome.results.first().jump)
        assertEquals(0L, outcome.results.first().payout)
        assertEquals(9_500L, ledger.snapshot().wallets.first { it.id == "user" }.coins)
    }

    @Test fun independentResidentsSettleAgainstOneCrashWithoutDoubleAward() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val at = Instant.parse("2026-11-22T06:00:00Z")
        val ledger = SkyfallLedger(app)
        ledger.claim("role:one", "甲", daily = true, now = at)
        ledger.claim("role:two", "乙", daily = true, now = at)
        val bets = listOf(
            SkyfallBet("role:one", "甲", 500L, 1.3),
            SkyfallBet("role:two", "乙", 750L, 7.5),
        )
        val first = ledger.settleRoleDuel("duel-unique-test", bets, at.toEpochMilli())
        val amounts = ledger.snapshot().wallets.associate { it.id to it.coins }
        assertEquals(10_000L - 500L + first.results[0].payout, amounts["role:one"])
        assertEquals(10_000L - 750L + first.results[1].payout, amounts["role:two"])
        assertEquals(first, SkyfallLedger(app).settleRoleDuel("duel-unique-test", bets))
        assertEquals(amounts, SkyfallLedger(app).snapshot().wallets.associate { it.id to it.coins })
        assertEquals(first.crash, ledger.snapshot().history.first().crash, 0.00001)
    }

    @Test fun yachtBestScoreStaysAfterLowerResultsAndUsesBothRoleIds() {
        app.getSharedPreferences("yacht_all_time_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val board = YachtHighScores(app)
        fun record(value: Int, id: String): LuluGameRecord =
            LuluGameRecord(
                id = id, type = LuluGameType.YachtDice, title = "快艇骰子",
                score = value, rewardCoins = 0, characterId = "river",
                playedWithCharacter = true, summary = "complete",
                detailsJson = JSONObject().put("game", "yacht_dice").put("completed", true)
                    .put("scoreSheets", JSONObject()
                        .put("user", JSONObject().put("name", "你").put("total", value))
                        .put("role:river", JSONObject().put("name", "小河").put("total", 245)))
                    .toString(),
            )
        board.ingest(record(230, "earlier"))
        board.ingest(record(180, "later"))
        assertEquals(245, board.ranking().first().score)
        assertEquals(230, board.ranking().first { it.id == "user" }.score)
        assertEquals("earlier", board.ranking().first { it.id == "user" }.recordId)
    }
}
