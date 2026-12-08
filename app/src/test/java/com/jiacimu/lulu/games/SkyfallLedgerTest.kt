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

    @Test fun preparedRoundWaitsForPlayerAnd107MeterImpactHasARealOpeningWindow() {
        val prefs = app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val ledger = SkyfallLedger(app)
        val at = 1_800_000_000_000L
        ledger.wallet("user", "你")
        val round = ledger.begin(listOf(SkyfallBet("user", "你", 100L)), now = at, prepare = true)
        // Pin the hidden line in the persisted fixture; no randomness in this regression.
        val db = JSONObject(prefs.getString("ledger", "{}")!!)
        db.getJSONObject("round").put("crash", kotlin.math.exp(7.0 * .12 / 40.0))
        assertTrue(prefs.edit().putString("ledger", db.toString()).commit())
        assertEquals(0L, ledger.requestEnd(round.id, null, now = at + 90_000L).endingSince)
        assertEquals(0L, SkyfallLedger(app).snapshot().round!!.openedAt)
        val armed = ledger.launch(round.id, now = at + 90_000L)
        val start = armed.openedAt
        assertEquals(at + 90_000L + SkyfallRules.LAUNCH_COUNTDOWN_MS, start)
        assertNull(ledger.requestEnd(round.id, 1.01, now = start - 1L).userJump)
        assertEquals(start, ledger.launch(round.id, now = start + 1L).openedAt)
        val x = SkyfallRules.flightMultiplierAt(1.2, paced = true)
        assertTrue(x >= SkyfallRules.MIN_JUMP)
        assertTrue(SkyfallRules.distanceAt(x) in 103..105)
        assertTrue(x < armed.crash)
        val clicked = ledger.requestEnd(round.id, x, now = start + 1_200L)
        assertEquals(x, clicked.userJump!!, 1e-9)
        assertTrue(clicked.endingSince > 0L)
        val result = ledger.settle(round.id, now = SkyfallRevealClock.earliestResultAt(clicked))
        assertTrue(result.results.single().payout >= 100L)
    }

    @Test fun openingIsAllowedFrom100MetersAndOnlyTheHiddenDistanceDeterminesSafety() {
        val prefs = app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
        val at = 1_800_000_000_000L
        data class Case(val danger: Int, val pull: Int, val safe: Boolean)
        listOf(
            Case(95, 100, false),
            Case(100, 100, false),
            Case(105, 100, true),
            Case(105, 103, true),
            Case(105, 105, false),
            Case(105, 106, false),
            Case(120, 115, true),
            Case(120, 120, false),
        ).forEach { case ->
            prefs.edit().clear().commit()
            val ledger = SkyfallLedger(app)
            ledger.wallet("user", "你")
            val round = ledger.begin(listOf(SkyfallBet("user", "你", 100L)), now = at, prepare = true)
            val db = JSONObject(prefs.getString("ledger", "{}")!!)
            val dangerX = kotlin.math.exp((case.danger - 100.0) * .12 / 40.0)
            db.getJSONObject("round").put("crash", dangerX)
            assertTrue(prefs.edit().putString("ledger", db.toString()).commit())
            val start = ledger.launch(round.id, now = at).openedAt
            val elapsedMs = (case.pull - 100) * 250L
            val pullX = SkyfallRules.flightMultiplierAt(elapsedMs / 1000.0, true)
            assertEquals(case.pull, SkyfallRules.distanceAt(pullX))
            val ended = ledger.requestEnd(round.id, pullX, now = start + elapsedMs)
            assertEquals("danger=${case.danger}, pull=${case.pull}", case.safe, ended.userJump != null)
            assertTrue(ended.endingSince > 0L)
            val result = ledger.settle(round.id, now = SkyfallRevealClock.earliestResultAt(ended))
            assertEquals(case.safe, result.results.single().payout >= 100L)
        }
    }

    @Test fun earlyFlightPacingPreservesDistanceMappingAnd95MeterImpact() {
        assertEquals(100, SkyfallRules.distanceAt(SkyfallRules.flightMultiplierAt(0.0, true)))
        assertEquals(100L, SkyfallRules.payout(100L, 1.0, 1.02))
        assertEquals(0L, SkyfallRules.payout(100L, 1.0, SkyfallRules.drawCrash(0.0)))
        assertEquals(120, SkyfallRules.distanceAt(SkyfallRules.flightMultiplierAt(5.0, true)))
        assertEquals(160, SkyfallRules.distanceAt(SkyfallRules.flightMultiplierAt(6.0, true)))
        assertTrue(SkyfallRules.drawCrash(0.0) < SkyfallRules.flightMultiplierAt(0.0, true))
        assertEquals(1.2, SkyfallRules.flightSecondsAt(SkyfallRules.flightMultiplierAt(1.2, true), true), 1e-9)
    }

    @Test fun earlyExitCannotGuaranteeFreeCoinsAndDistributionIsConsistent() {
        assertEquals(100, SkyfallRules.distanceAt(1.0))
        assertTrue(SkyfallRules.distanceAt(2.0) in 330..332)
        assertTrue(SkyfallRules.distanceAt(10.0) in 866..868)
        assertTrue(SkyfallRules.distanceAt(1_000.0) > 2_400)
        assertTrue(SkyfallRules.payout(100L, 100.0, 200.0) > 5_000L)
        assertEquals(95, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.0)))
        assertEquals(95, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.049)))
        assertEquals(100, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.05)))
        assertEquals(150, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.29)))
        assertEquals(200, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.53)))
        assertEquals(300, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.76)))
        assertEquals(400, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.88)))
        assertEquals(500, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.94)))
        assertEquals(700, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.97)))
        assertEquals(1000, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.987)))
        assertEquals(1500, SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.997)))
        assertTrue(SkyfallRules.distanceAt(SkyfallRules.drawCrash(0.9999)) in 2000..2199)
        assertEquals(0L, SkyfallRules.payout(100L, 1.05, SkyfallRules.drawCrash(0.0)))
        assertEquals(0L, SkyfallRules.payout(100L, 1.05, 1.0))
        assertEquals(0L, SkyfallRules.payout(100L, 2.0, 2.0))
        assertEquals(250L, SkyfallRules.payout(100L, 2.5, 4.0))
        assertEquals(5_000L, SkyfallRules.payout(100L, 50.0, 50.01))
    }

    @Test fun distanceBandsHaveExactWeightsAndRareTwoKilometerTail() {
        val counts = IntArray(9)
        var twoKilometers = 0
        repeat(10_000) { i ->
            val distance = SkyfallRules.distanceAt(SkyfallRules.drawCrash((i + 0.5) / 10_000.0))
            val band = when (distance) {
                95 -> 0
                in 100..199 -> 1
                in 200..299 -> 2
                in 300..399 -> 3
                in 400..499 -> 4
                in 500..699 -> 5
                in 700..999 -> 6
                in 1000..1499 -> 7
                in 1500..2199 -> 8
                else -> error("Unexpected crash distance: $distance")
            }
            counts[band]++
            if (distance >= 2000) twoKilometers++
        }
        assertArrayEquals(intArrayOf(500, 4800, 2300, 1200, 600, 300, 170, 100, 30), counts)
        assertTrue(twoKilometers in 8..9)
    }

    @Test fun ownerGrantAndStarterCapitalArePersistentAndNeverResetBalances() {
        val prefs=app.getSharedPreferences("skyfall_wallets_v1",Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        var now=java.time.LocalDate.of(2026,11,23).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant()
        val ledger=SkyfallLedger(app){now}
        assertEquals(2000L,ledger.wallet("user","你"))
        assertEquals(400L,ledger.wallet("role:a","甲"))
        assertEquals(300L,ledger.wallet("role:resident:b","乙"))
        ledger.buy("user","你","user","果茶",20)
        now=now.plusSeconds(86400)
        assertEquals(2280L,ledger.wallet("user","你"))
        assertEquals(2280L,SkyfallLedger(app){now}.wallet("user","你"))
        now=now.plusSeconds(6*86400)
        assertEquals(4080L,ledger.wallet("user","你"))
        assertEquals(1,ledger.walletView("user","你").rows.count{it.label=="每周生活津贴"})
        prefs.edit().clear().putString("ledger",JSONObject().put("wallets",JSONObject().put("user",JSONObject().put("coins",321L))).toString()).commit()
        assertEquals(821L,ledger.wallet("user","你"))
        assertEquals(821L,ledger.wallet("user","你"))
    }
    @Test fun ownerQuickWorkPersistsAndPaysExactlyOnce() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        var now = Instant.parse("2026-11-26T12:00:00Z")
        val ledger = SkyfallLedger(app) { now }
        assertEquals(2000L, ledger.wallet("user", "你"))
        ledger.startOwnerQuickWork("shop_shift")
        assertThrows(IllegalArgumentException::class.java) { ledger.startOwnerQuickWork("community_work") }
        now = now.plusSeconds(14)
        assertEquals(2000L, SkyfallLedger(app) { now }.wallet("user", "你"))
        now = now.plusSeconds(1)
        val reopened = SkyfallLedger(app) { now }
        assertEquals(2150L, reopened.wallet("user", "你"))
        assertEquals(2150L, reopened.wallet("user", "你"))
        assertTrue(reopened.ownerQuickWork().paidToday)
        assertThrows(IllegalArgumentException::class.java) { reopened.startOwnerQuickWork("arcade_shift") }
    }

    @Test fun legacyBalanceGapIsVisibleButNeverMintedOrDatedAsIncome() {
        val prefs = app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
        val id = "role:legacy"
        val old = JSONObject().put("wallets", JSONObject().put(id,
            JSONObject().put("coins", 9137L).put("name", "甲")))
        assertTrue(prefs.edit().clear().putString("ledger", old.toString()).commit())
        val ledger = SkyfallLedger(app)
        val first = ledger.walletView(id, "甲")
        assertEquals(9137L, first.balance)
        val gap = first.rows.single()
        assertEquals("historical_balance", gap.kind)
        assertEquals(9137L, gap.delta)
        assertEquals(0L, gap.at)
        assertTrue(ledger.transactionSummary(id).first().contains("来源与日期未知"))
        assertFalse(ledger.hasReceipt(id, gap.id))
        assertTrue(ledger.credit(id, "甲", 120, "work-gap-test", "庭院工资"))
        val second = SkyfallLedger(app).walletView(id, "甲")
        assertEquals(9257L, second.balance)
        assertEquals(9137L, second.rows.single { it.kind == "historical_balance" }.delta)
        assertEquals(120L, second.rows.filter { it.at > 0L }.sumOf { it.delta })
        ledger.transfer(id, "甲", "role:recipient", "乙", 100, "", "gap-transfer")
        val third = ledger.walletView(id, "甲")
        assertEquals(9157L, third.balance)
        assertEquals(9137L, third.rows.single { it.kind == "historical_balance" }.delta)
        assertFalse(ledger.walletView("role:recipient", "乙").rows.any { it.kind == "historical_balance" })
        assertEquals(500L, ledger.wallet("role:recipient", "乙"))
    }

    @Test fun worldWalletHasOneStarterAndIdempotentIncomeAndPaidGifts() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val ledger = SkyfallLedger(app)
        assertEquals(2000L, ledger.wallet("user", "你"))
        assertFalse(ledger.claim("user", "你", daily = true))
        assertFalse(ledger.claim("user", "你", daily = false))
        assertTrue(ledger.credit("role:one", "甲", 180, "duty-one"))
        assertFalse(ledger.credit("role:one", "甲", 180, "duty-one"))
        ledger.buy("role:one", "甲", "user", "果茶", 20)
        assertEquals(560L, SkyfallLedger(app).wallet("role:one", "甲"))
        assertEquals(2000L, ledger.wallet("user", "你"))
        assertEquals(1, ledger.inventoryCount("user", "果茶"))
        assertThrows(IllegalArgumentException::class.java) {
            ledger.buy("role:one", "甲", "user", "帆布包", 3000)
        }
        assertEquals(0, ledger.inventoryCount("user", "帆布包"))
        ledger.consume("user", "果茶")
        assertEquals(0, ledger.inventoryCount("user", "果茶"))
    }

    @Test fun transferConservesMoneyAndRetriesDoNotChargeTwice() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val book = SkyfallLedger(app)
        book.wallet("user", "你"); book.wallet("role:a", "甲")
        val key = book.transfer("user", "你", "role:a", "甲", 200L, "生日", "one")
        assertEquals(key, book.transfer("user", "你", "role:a", "甲", 200L, "生日", "one"))
        assertEquals(1800L, book.wallet("user", "你"))
        assertEquals(600L, book.wallet("role:a", "甲"))
        assertEquals(-200L, book.walletView("user", "你").rows.first { it.id == key }.delta)
        assertEquals(200L, book.walletView("role:a", "甲").rows.first { it.id == key }.delta)
        assertNull(book.receiptCard(key, "role:a", "user"))
        assertNotNull(book.receiptCard(key, "user", "role:a"))
        assertThrows(IllegalArgumentException::class.java) {
            book.transfer("user", "你", "role:a", "甲", 1801L, "", "two")
        }
        assertThrows(IllegalArgumentException::class.java) {
            book.transfer("user", "你", "role:a", "甲", 1L, "", "one")
        }
        assertEquals(2400L, book.wallet("user", "你") + book.wallet("role:a", "甲"))
    }

    @Test fun giftIsNotCashIncomeAndOnlyTheRecipientReceivesTheItem() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val book = SkyfallLedger(app)
        val key = book.buy("role:a", "甲", "user", "果茶", 20)
        assertEquals(1, book.inventoryCount("user", "果茶"))
        assertEquals(0, book.inventoryCount("role:a", "果茶"))
        assertEquals(0L, book.walletView("user", "你").rows.first { it.id == key }.delta)
        assertEquals(-20L, book.walletView("role:a", "甲").rows.first { it.id == key }.delta)
        assertEquals("果茶", book.walletView("user", "你").rows.first { it.id == key }.itemSku)
        assertEquals("果茶", book.walletView("role:a", "甲").rows.first { it.id == key }.itemSku)
        assertEquals("果茶", book.receiptCard(key, "role:a", "user")?.itemSku)
    }

    @Test fun bodyCustomizationIsPersistentAndAccountSpecific() {
        val book=SkyfallLedger(app)
        book.customizeBody("user",3,2,1)
        val restored=SkyfallLedger(app).appearance("user")
        assertEquals(3,restored.hairStyle);assertEquals(2,restored.hairColor);assertEquals(1,restored.skinTone)
        assertEquals(-1,book.appearance("role:other").hairStyle)
        assertEquals(-1,restored.faceStyle)
        book.customizeBody("user",7,2,1,4)
        assertEquals(4,SkyfallLedger(app).appearance("user").faceStyle)
        assertEquals(7,SkyfallLedger(app).appearance("user").hairStyle)
        book.customizeBody("user",5,1,0)
        assertEquals(4,book.appearance("user").faceStyle)
        assertEquals(-1,book.appearance("role:other").faceStyle)
        assertThrows(IllegalArgumentException::class.java){book.customizeBody("user",0,0,0,5)}
        assertThrows(IllegalArgumentException::class.java){book.customizeBody("user",9,0,0)}
    }

    @Test fun selectedGiftOriginAndRepeatedPurchaseAreAccountSafe() {
        val ledger=SkyfallLedger(app)
        val a=ledger.buy("role:a","甲","user","毛绒玩偶",150,"gift-a")
        val b=ledger.buy("role:b","乙","user","毛绒玩偶",150,"gift-b")
        val balance=ledger.wallet("role:b","乙")
        assertEquals(b,ledger.buy("role:b","乙","user","毛绒玩偶",150,"gift-b"))
        assertEquals(balance,ledger.wallet("role:b","乙"))
        assertEquals(2,ledger.inventoryCount("user","毛绒玩偶"))
        val chosen=ledger.placeGift("user","毛绒玩偶",b)
        assertEquals("role:b",ledger.placedGifts("user").single().giver)
        assertThrows(IllegalArgumentException::class.java){ledger.placeGift("user","毛绒玩偶",b)}
        assertThrows(IllegalArgumentException::class.java){ledger.placeGift("role:a","毛绒玩偶",a)}
        ledger.storeGift("user",chosen)
        assertTrue(ledger.giftOrigins("user").any{it.receiptId==b && !it.placed})
        assertEquals(2,ledger.inventoryCount("user","毛绒玩偶"))
    }

    @Test fun changingOutfitsPreservesWalletOwnershipAndOtherAccessories() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val book=SkyfallLedger(app)
        book.buy("user","你","user","奶油衬衫",150,"shirt")
        book.buy("user","你","user","樱花百褶裙",210,"skirt")
        book.buy("user","你","user","奶油碎花连衣裙",340,"dress")
        book.buy("role:a","甲","user","杏色贝雷帽",145,"gift-hat")
        val balance=book.wallet("user","你")
        val owned=book.inventoryItems("user")
        book.wear("user","奶油衬衫",true)
        book.wear("user","樱花百褶裙",true)
        book.wear("user","杏色贝雷帽",true)
        book.wear("user","奶油碎花连衣裙",true)
        assertNull(book.appearance("user").clothes["top"])
        assertNull(book.appearance("user").clothes["bottom"])
        assertEquals("杏色贝雷帽",book.appearance("user").clothes["hat"])
        book.wear("user","奶油碎花连衣裙",false)
        book.wear("user","奶油衬衫",true)
        val reopened=SkyfallLedger(app)
        assertEquals("奶油衬衫",reopened.appearance("user").clothes["top"])
        assertEquals("杏色贝雷帽",reopened.appearance("user").clothes["hat"])
        assertEquals(owned,reopened.inventoryItems("user"))
        assertEquals(balance,reopened.wallet("user","你"))
    }

    @Test fun wardrobeAndFoodAreOwnedPersistentAndDoNotDuplicate() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val book=SkyfallLedger(app)
        assertThrows(IllegalArgumentException::class.java) { book.wear("user","奶油衬衫") }
        book.buy("user","你","user","奶油衬衫",150)
        book.buy("user","你","user","奶油碎花连衣裙",340)
        book.wear("user","奶油衬衫",true);book.wear("user","奶油衬衫",true)
        assertEquals("奶油衬衫",SkyfallLedger(app).appearance("user").clothes["top"])
        book.wear("user","奶油碎花连衣裙",true)
        assertNull(book.appearance("user").clothes["top"])
        assertEquals("奶油碎花连衣裙",book.appearance("user").clothes["dress"])
        book.buy("user","你","user","珍珠奶茶",25)
        assertEquals(4,book.useFood("user","珍珠奶茶"))
        assertEquals(1,book.inventoryCount("user","珍珠奶茶"))
        assertEquals(4,SkyfallLedger(app).remainingServings("user","珍珠奶茶"))
        repeat(4) { book.useFood("user","珍珠奶茶") }
        assertEquals(0,book.inventoryCount("user","珍珠奶茶"))
        assertThrows(IllegalArgumentException::class.java) { book.useFood("user","珍珠奶茶") }
    }
    @Test fun realHomeStoragePreservesOwnershipAndBlocksConsumptionUntilRetrieved() {
        app.getSharedPreferences("skyfall_wallets_v1",Context.MODE_PRIVATE).edit().clear().commit()
        val book=SkyfallLedger(app)
        book.buy("user","你","user","珍珠奶茶",25)
        book.moveInventory("user","珍珠奶茶",1,true,"put")
        book.moveInventory("user","珍珠奶茶",1,true,"put")
        assertEquals(1,book.inventoryCount("user","珍珠奶茶"))
        assertEquals(1,book.storedItems("user")["珍珠奶茶"])
        assertNull(book.bagItems("user")["珍珠奶茶"])
        assertThrows(IllegalArgumentException::class.java){book.useFood("user","珍珠奶茶")}
        book.moveInventory("user","珍珠奶茶",1,false,"take")
        assertEquals(1,SkyfallLedger(app).bagItems("user")["珍珠奶茶"])
        assertEquals(4,book.useFood("user","珍珠奶茶"))
        assertThrows(IllegalArgumentException::class.java){book.moveInventory("user","珍珠奶茶",1,true)}
        assertFalse(book.walletView("user","你").rows.any{it.kind=="storage"})
    }
    @Test fun placedGiftKeepsOriginAndCannotBeDuplicated() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val book=SkyfallLedger(app)
        book.buy("role:a","甲","user","毛绒玩偶",150)
        val id=book.placeGift("user","毛绒玩偶")
        book.moveGift("user",id,"xy:600,550")
        val gift=SkyfallLedger(app).placedGifts("user").single()
        assertEquals("role:a",gift.giver); assertEquals("xy:600,550",gift.position)
        assertThrows(IllegalArgumentException::class.java) { book.placeGift("user","毛绒玩偶") }
        book.storeGift("user",id);assertTrue(book.placedGifts("user").isEmpty())
        assertEquals(1,book.inventoryCount("user","毛绒玩偶"))
    }

    @Test fun oldWalletAndPendingFurnitureSurviveWithoutSecondCharge() {
        val prefs = app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
        val old = JSONObject().put("wallets", JSONObject().put("role:one", JSONObject().put("coins", 720L)))
        prefs.edit().clear().putString("ledger", old.toString()).commit()
        val ledger = SkyfallLedger(app)
        assertEquals(720L, ledger.wallet("role:one", "甲"))
        val item = JSONObject().put("id", "fixture-chair")
        ledger.reserveFurniture("role:one", "甲", 180, item)
        ledger.reserveFurniture("role:one", "甲", 180, item)
        assertEquals(540L, ledger.wallet("role:one", "甲"))
        assertEquals("fixture-chair", SkyfallLedger(app).pendingFurniture().single().getString("id"))
        ledger.acknowledgeFurniture("fixture-chair")
        assertTrue(ledger.pendingFurniture().isEmpty())
        assertEquals(540L, ledger.wallet("role:one", "甲"))
    }

    @Test fun wagerAndDelayedPayoutSurviveProcessRelaunchWithoutDoubleSettlement() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val ledger = SkyfallLedger(app)
        val start = 1_800_000_000_000L
        ledger.credit("user", "你", 8000L, "test-seed-" + "user")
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
        ledger.credit("user", "你", 8000L, "test-seed-" + "user")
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
        ledger.credit("role:one", "甲", 9600L, "test-seed-" + "role:one")
        ledger.credit("role:two", "乙", 9600L, "test-seed-" + "role:two")
        val bets = listOf(
            SkyfallBet("role:one", "甲", 500L, 1.3),
            SkyfallBet("role:two", "乙", 750L, 7.5),
        )
        val first = ledger.settleRoleDuel("duel-unique-test", bets, at.toEpochMilli())
        val amounts = ledger.snapshot().wallets.associate { it.id to it.coins }
        val comparison = (first.results[0].payout * 750L).compareTo(first.results[1].payout * 500L)
        assertEquals(10_000L - 500L + first.results[0].payout + if (comparison > 0) 150L else 0L, amounts["role:one"])
        assertEquals(10_000L - 750L + first.results[1].payout + if (comparison < 0) 150L else 0L, amounts["role:two"])
        assertEquals(first, SkyfallLedger(app).settleRoleDuel("duel-unique-test", bets))
        assertEquals(amounts, SkyfallLedger(app).snapshot().wallets.associate { it.id to it.coins })
        assertEquals(first.crash, ledger.snapshot().history.first().crash, 0.00001)
    }

    @Test fun tenRoundSeriesTracksOnlyRealWagersAndCompletesExactlyOnce() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val book = SkyfallLedger(app)
        val start = 1_900_000_000_000L
        book.credit("user", "你", 8000L, "test-seed-" + "user")
        book.credit("role:one", "小满", 9600L, "test-seed-" + "role:one")
        val created = book.beginSeries(listOf("user" to "你", "role:one" to "小满"), start)
        assertEquals(0, created.rounds)
        assertEquals(2, SkyfallLedger(app).snapshot().series?.seats?.size)
        val realNet = mutableMapOf("user" to 0L, "role:one" to 0L)
        repeat(SkyfallRules.SERIES_ROUNDS) { index ->
            val at = start + index * 100_000L
            val round = book.begin(listOf(
                SkyfallBet("user", "你", 100L),
                SkyfallBet("role:one", "小满", 100L, 1.08),
            ), now = at)
            val collision = at +
                (kotlin.math.ln(round.crash.coerceAtLeast(1.0)) / 0.12 * 1_000).toLong() +
                3_000L
            book.requestEnd(round.id, null, now = collision)
            val settled = book.settle(round.id, now = collision + 3_200L)
            settled.results.forEach { result ->
                realNet[result.id] = realNet.getValue(result.id) + result.payout - result.stake
            }
            assertEquals(index + 1, SkyfallLedger(app).snapshot().series?.rounds)
            assertEquals(settled, book.settle(round.id, now = collision + 4_000L))
        }
        val finished = SkyfallLedger(app).snapshot().series!!
        assertTrue(finished.complete)
        finished.seats.forEach { seat ->
            assertEquals(10_000L, seat.opening)
            assertEquals(realNet.getValue(seat.id), seat.net)
        }
        assertThrows(IllegalArgumentException::class.java) {
            book.begin(listOf(SkyfallBet("user", "你", 100L)))
        }
        val newSeries = book.beginSeries(listOf("user" to "你"), start + 2_000_000L)
        assertNotEquals(finished.id, newSeries.id)
        assertEquals(0, newSeries.rounds)
    }

    @Test fun externalGiftCannotBuyExtraTournamentRiskAndEmptyWalletCannotEnter() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val book = SkyfallLedger(app)
        val start = Instant.parse("2026-11-22T11:00:00Z")
        book.buy("user", "你", "user", "fixture", 2000L)
        assertThrows(IllegalArgumentException::class.java) {
            book.beginSeries(listOf("user" to "你"), start.toEpochMilli())
        }
        book.credit("user", "你", 10000L, "test-seed-user")
        book.beginSeries(listOf("user" to "你"), start.toEpochMilli())
        book.credit("user", "你", 2000L, "test-external-income")
        assertEquals(12_000L, book.snapshot().wallets.first().coins)
        assertThrows(IllegalArgumentException::class.java) {
            book.begin(listOf(SkyfallBet("user", "你", 11_000L)))
        }
        assertNotNull(book.begin(listOf(SkyfallBet("user", "你", 10_000L))))
    }

    @Test fun wealthDoesNotDetermineTenRoundWinnerAndOutsideGiftsDoNotCount() {
        val standings = SkyfallSeries("match", 0L, 10, listOf(
            SkyfallSeriesSeat("user", "小本金", 10_000L, net = 2_000L),
            SkyfallSeriesSeat("role:rich", "大本金", 100_000L, net = 10_000L),
            SkyfallSeriesSeat("role:risk", "全仓失误", 100_000L, net = -60_000L),
        ))
        assertEquals("user", standings.standings.first().id)
        assertEquals(20.0, standings.standings.first().returnPercent, 0.0001)
        assertEquals(10.0, standings.standings[1].returnPercent, 0.0001)
        assertEquals(-60.0, standings.standings[2].returnPercent, 0.0001)
        assertTrue(SkyfallRules.validStake(60_000L, 100_000L))
        assertFalse(SkyfallRules.validStake(101_000L, 100_000L))
    }

    @Test fun parachuteRevealWaitsForRealLandingBeforeAnyResultIsShown() {
        val at = 1_800_000_000_000L
        val waiting = SkyfallRound("safe", at, 8.0,
            listOf(SkyfallBet("user", "你", 500L)), userJump = 1.40,
            endingSince = at + 800L, userJumpAt = at + 800L)
        assertEquals(at + 800L, SkyfallRevealClock.startAt(waiting))
        assertEquals(0f, SkyfallRevealClock.progress(waiting, at + 799L), 0.001f)
        assertTrue(SkyfallRevealClock.progress(waiting, at + 2_900L) < 1f)
        assertEquals(at + 800L + SkyfallRevealClock.SAFE_LANDING_MS,
            SkyfallRevealClock.earliestResultAt(waiting))
        assertEquals(1f, SkyfallRevealClock.progress(waiting,
            SkyfallRevealClock.earliestResultAt(waiting)), 0.001f)

        val crash = SkyfallRound("crash", at, 1.0,
            listOf(SkyfallBet("user", "你", 500L)), endingSince = at + 400L)
        assertEquals(0f, SkyfallRevealClock.progress(crash, at + 350L), 0.001f)
        assertEquals(at + 400L + SkyfallRevealClock.FAILED_LANDING_MS,
            SkyfallRevealClock.earliestResultAt(crash))
        assertTrue(SkyfallRevealClock.progress(crash, at + 1_000L) < 1f)
        assertEquals(1f, SkyfallRevealClock.progress(crash,
            SkyfallRevealClock.earliestResultAt(crash)), 0.001f)
    }

    @Test fun actualPullInstantSurvivesRoundPersistence() {
        app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val book = SkyfallLedger(app)
        val at = 1_800_000_000_000L
        book.credit("user", "你", 8000L, "test-seed-" + "user")
        val round = book.begin(listOf(SkyfallBet("user", "你", 300L)), at)
        // Seed only this isolated fixture's hidden collision threshold, so the
        // persistence test cannot randomly fail before the user has time to pull.
        val prefs = app.getSharedPreferences("skyfall_wallets_v1", Context.MODE_PRIVATE)
        val fixture = JSONObject(prefs.getString("ledger", "{}")!!)
        fixture.getJSONObject("round").put("crash", 8.0)
        assertTrue(prefs.edit().putString("ledger", fixture.toString()).commit())
        val pullAt = at + 1_000L
        val clicked = book.requestEnd(round.id, userJump = 1.08, now = pullAt)
        assertEquals(pullAt, clicked.userJumpAt)
        val restored = SkyfallLedger(app).snapshot().round!!
        assertEquals(pullAt, restored.userJumpAt)
        assertEquals(clicked.userJump, restored.userJump)
        assertEquals(pullAt + SkyfallRevealClock.SAFE_LANDING_MS,
            SkyfallRevealClock.earliestResultAt(restored))
        assertFalse(SkyfallRules.validStake(0L, 20_000L))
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
