package com.jiacimu.lulu.data

import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ResidentDailyContinuityTest {

    @Test fun nativePrivateMessageBubblesComeFromTheModelNotACharacterCounter() {
        val args = JSONObject().put("targetCharacterId", "resident:actual-friend")
            .put("bubbles", JSONArray().put("嗯").put("有意思诶，我再想想").put("明天接着聊？"))
        assertEquals(listOf("嗯", "有意思诶，我再想想", "明天接着聊？"),
            ResidentMessageBubbles.texts(args))
        assertEquals(listOf("这一段不会被程序拆开；哪怕它写得很长。"),
            ResidentMessageBubbles.texts(JSONObject().put("text",
                "这一段不会被程序拆开；哪怕它写得很长。")))
        val step = JSONObject().put("tool", "send_character_message").put("args", args)
        val daily = JSONObject().put("lunch", "home").put("evening", "home")
            .put("steps", JSONArray().put(step))
        val due = JSONObject().put("choice", "execute").put("steps", JSONArray().put(step))
        assertNull(ResidentDailyDecision.dayContractError(daily))
        assertNull(ResidentDailyDecision.dueContractError(due, Instant.now()))
        daily.put("messageTo", "resident:actual-friend")
            .put("message", "嗯有意思诶，我再想想明天接着聊？")
        assertTrue(ResidentDailyDecision.dayContractError(daily).orEmpty()
            .contains("同一条私信"))
        daily.remove("messageTo")
        daily.remove("message")
        args.put("text", "另一份正文")
        assertTrue(ResidentDailyDecision.dayContractError(daily).orEmpty()
            .contains("不要用两份正文"))
        args.remove("text")
        args.put("bubbles", JSONArray().put("第一泡").put(42))
        assertTrue(ResidentDailyDecision.dayContractError(daily).orEmpty()
            .contains("stickerId"))
        args.put("bubbles", JSONArray().put("第一泡").put("第二泡"))
        assertNull(ResidentDailyDecision.dayContractError(daily))
        daily.put("steps", JSONArray().put(step).put(JSONObject(step.toString())))
        assertTrue(ResidentDailyDecision.dayContractError(daily).orEmpty()
            .contains("重复发送同一条私信"))
        daily.put("steps", JSONArray().put(step))
        assertNull(ResidentDailyDecision.dayContractError(daily))
    }

    @Test fun nativePrivateMailCanMixTextAndRealStickerWithoutForgedImageUri() {
        val args = JSONObject().put("targetCharacterId", "resident:actual-friend")
            .put("bubbles", JSONArray().put("第一泡")
                .put(JSONObject().put("stickerId", "real-sticker")).put("第二泡"))
        assertNull(ResidentMessageBubbles.contractError(args))
        val result = ResidentMessageBubbles.texts(args) { id ->
            assertEquals("real-sticker", id)
            com.jiacimu.lulu.encodeQqChatImage("file:///fixture.png",
                imageDescription = "笑脸", sticker = true)
        }
        assertEquals(3, result.size)
        assertEquals("第一泡", result.first())
        assertEquals("第二泡", result.last())
        assertTrue(com.jiacimu.lulu.decodeQqChatImage(result[1])!!.sticker)
        val letter = ResidentDirectMessage("id", "from", "to", result[1], Instant.now(), "character")
        assertTrue(letter.displayContent.contains("笑脸"))
        assertFalse(letter.displayContent.contains("file:///"))
        args.put("bubbles", JSONArray().put(JSONObject().put("stickerId", "real-sticker")
            .put("uri", "file:///forged")))
        assertNotNull(ResidentMessageBubbles.contractError(args))
        args.put("bubbles", JSONArray().put(result[1]))
        assertNotNull(ResidentMessageBubbles.contractError(args))
    }

    @Test fun nativePrivateMailAcceptsOnlyUnambiguousTypedBubbleAliases() {
        val args = JSONObject().put("bubbles", JSONArray()
            .put(JSONObject().put("type", "text").put("text", "第一泡"))
            .put(JSONObject().put("text", "第二泡"))
            .put(JSONObject().put("type", "sticker").put("stickerId", "real-sticker")))
        assertNull(ResidentMessageBubbles.contractError(args))
        assertEquals(listOf("第一泡", "第二泡", "[stickerId:real-sticker]"),
            ResidentMessageBubbles.texts(args))
        args.put("bubbles", JSONArray().put(JSONObject().put("type", "text")
            .put("text", "矛盾").put("stickerId", "real-sticker")))
        assertNotNull(ResidentMessageBubbles.contractError(args))
        args.put("bubbles", JSONArray().put(JSONObject().put("type", "sticker")
            .put("stickerId", "real-sticker").put("uri", "file:///forged")))
        assertNotNull(ResidentMessageBubbles.contractError(args))
    }

    @Test fun residentExchangeStepsRequireRealInteractionTypeBeforeDispatch() {
        val now = java.time.LocalDate.now().plusDays(1).atTime(8, 5)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val args = JSONObject().put("worldAction", "interact_resident")
            .put("itemId", "actual-resident-id")
        val step = JSONObject().put("tool", "digital_world_action").put("args", args)
        val day = JSONObject().put("lunch", "home").put("evening", "courtyard")
            .put("steps", JSONArray().put(step))
        val due = JSONObject().put("choice", "execute").put("steps", JSONArray().put(step))
        assertTrue(ResidentDailyDecision.dayContractError(day, now).orEmpty().contains("activityId"))
        assertTrue(ResidentDailyDecision.dueContractError(due, now).orEmpty().contains("activityId"))

        args.put("activityId", "invented_action")
        assertTrue(ResidentDailyDecision.dayContractError(day, now).orEmpty().contains("activityId"))
        args.put("activityId", "chat")
        assertNull(ResidentDailyDecision.dayContractError(day, now))
        assertNull(ResidentDailyDecision.dueContractError(due, now))

        args.put("activityId", "share_text")
        assertTrue(ResidentDailyDecision.dayContractError(day, now).orEmpty().contains("text"))
        args.put("text", "这是我自己写的文字")
        assertNull(ResidentDailyDecision.dayContractError(day, now))
        args.put("activityId", "continue_episode")
        assertTrue(ResidentDailyDecision.dayContractError(day, now).orEmpty().contains("incidentId"))
        args.put("incidentId", "real-episode-id")
        assertNull(ResidentDailyDecision.dayContractError(day, now))

        args.remove("itemId")
        assertTrue(ResidentDailyDecision.dayContractError(day, now).orEmpty().contains("itemId"))
    }

    @Test fun residentAgendaNeverSchedulesAnUnspecifiedExchangeType() {
        val now = java.time.LocalDate.now().plusDays(1).atTime(8, 5)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val args = JSONObject().put("worldAction", "interact_resident")
            .put("itemId", "actual-resident-id")
        val row = JSONObject().put("at", "14:00").put("title", "找居民聊天")
            .put("intent", "想跟对方聊聊今天的见闻")
            .put("activityAction", "digital_world_action").put("activityArgs", args)
        val decision = JSONObject().put("lunch", "home").put("evening", "courtyard")
            .put("agenda", JSONArray().put(row))
        assertTrue(ResidentDailyDecision.dayContractError(decision, now).orEmpty().contains("activityId"))
        args.put("activityId", "chat")
        assertNull(ResidentDailyDecision.dayContractError(decision, now))
    }

    // The production world has a deliberate twelve-resident limit. These
    // Robolectric cases must not consume one another's persistent residents:
    // isolate ONLY the test world's expansion fixture and restore it afterward.
    private var savedResidents: List<DigitalWorldResident> = emptyList()
    private var savedResidentJson: String? = null
    private lateinit var residentPrefs: android.content.SharedPreferences
    private lateinit var ownerPolicyPrefs: android.content.SharedPreferences
    private var originalAutoSpawn: Boolean? = null
    private var originalCap: Int? = null
    private var originalResidentActivity: Boolean? = null

    private fun residentField() = DigitalWorldExpansionStore::class.java
        .getDeclaredField("residents").apply { isAccessible = true }

    @Test fun cafeOrderNeedsAnAwakeBaristaOnSiteAndSelfServiceDoesNot() {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        val now = Instant.now()
        DigitalWorldStore.initialize(app)
        // Robolectric replaces the application but retains the world singleton across tests.
        DigitalWorldActivityStateStore.initialize(app)
        val barista = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "验收店员", identity = "店员", templateName = "岑灯",
            homeLocationCode = DigitalWorldPublicPlaces.COURTYARD))
        val customer = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "验收顾客", identity = "来访居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD))
        ResidentCharacterBridge.sync(app, now)
        val baristaRole = ResidentCharacterBridge.characterId(barista.id)
        val customerRole = ResidentCharacterBridge.characterId(customer.id)
        assertNotNull(DigitalWorldExpansionStore.moveResident(customer.id, DigitalWorldPublicPlaces.CAFE, now))
        val ledger = com.jiacimu.lulu.games.SkyfallLedger(app)
        val wallet = "role:$customerRole"
        val initialBalance = ledger.wallet(wallet, customer.name)
        val initialCoffee = ledger.inventoryCount(wallet, "热咖啡")
        fun order() = DigitalWorldActivityStateStore.apply(customerRole, null, "cafe_order_coffee", "点热咖啡", now, "cafe-regression-order")
        try {
            assertNotNull(DigitalWorldExpansionStore.moveResident(barista.id, DigitalWorldPublicPlaces.CAFE, now))
            assertTrue(runCatching { order() }.exceptionOrNull()?.message.orEmpty().contains("暂时无法接待"))
            assertNotNull(DigitalWorldExpansionStore.moveResident(barista.id, barista.homeLocationCode, now))
            CompanionOnlineStore.openResidentWindow(app, baristaRole, now)
            assertTrue(runCatching { order() }.exceptionOrNull()?.message.orEmpty().contains("暂时无法接待"))
            assertNotNull(DigitalWorldExpansionStore.moveResident(barista.id, DigitalWorldPublicPlaces.CAFE, now))
            assertEquals(initialBalance, ledger.wallet(wallet, customer.name))
            assertEquals(initialCoffee, ledger.inventoryCount(wallet, "热咖啡"))
            val receipt = order()
            assertTrue(receipt, receipt.contains("店员验收店员实际"))
            assertTrue(receipt.contains("尚未食用"))
            assertEquals(initialBalance - DigitalWorldEconomy.CAFE_PRICE, ledger.wallet(wallet, customer.name))
            assertEquals(initialCoffee + 1, ledger.inventoryCount(wallet, "热咖啡"))
            assertTrue(order().contains("店员验收店员实际"))
            val ownerBalance = ledger.wallet("user","你")
            val ownerCoffee = ledger.inventoryCount("user","热咖啡")
            fun ownerOrder() = DigitalWorldActivityStateStore.applyOwnerCafe(app,DigitalWorldPublicPlaces.CAFE,"cafe_order_coffee",now,"owner-cafe-test")
            assertTrue(ownerOrder().contains("实际准备"))
            assertTrue(ownerOrder().contains("实际准备"))
            assertEquals(ownerBalance-DigitalWorldEconomy.CAFE_PRICE,ledger.wallet("user","你"))
            assertEquals(ownerCoffee+1,ledger.inventoryCount("user","热咖啡"))
            assertEquals(3,ledger.useFood("user","热咖啡"))
            assertEquals(ownerCoffee+1,ledger.inventoryCount("user","热咖啡"))
            assertEquals(initialBalance - DigitalWorldEconomy.CAFE_PRICE, ledger.wallet(wallet, customer.name))
            assertEquals(initialCoffee + 1, ledger.inventoryCount(wallet, "热咖啡"))
            assertTrue(ResidentDailyPolicy.setActivityEnabled(app, false, baristaRole))
            assertTrue(CompanionOnlineStore.isOnline(baristaRole, now))
            assertFalse(CompanionOnlineStore.residentIsAwake(app, baristaRole, now))
            assertTrue(runCatching { order() }.exceptionOrNull()?.message.orEmpty().contains("暂时无法接待"))
            assertTrue(runCatching{DigitalWorldActivityStateStore.applyOwnerCafe(app,DigitalWorldPublicPlaces.CAFE,"cafe_order_coffee",now,"owner-closed")}.exceptionOrNull()?.message.orEmpty().contains("暂时无法接待"))
            val water = ledger.inventoryCount("user","温水")
            repeat(2){DigitalWorldActivityStateStore.applyOwnerCafe(app,DigitalWorldPublicPlaces.CAFE,"order_drink",now,"owner-water")}
            assertEquals(water+1,ledger.inventoryCount("user","温水"))
            assertEquals(ownerBalance-DigitalWorldEconomy.CAFE_PRICE,ledger.wallet("user","你"))
            assertTrue(DigitalWorldActivityStateStore.applyOwnerCafe(app,DigitalWorldPublicPlaces.CAFE,"slow_drink",now,"owner-drink").contains("实际享用"))
            assertEquals(water,ledger.inventoryCount("user","温水"))
            assertTrue(runCatching{DigitalWorldActivityStateStore.applyOwnerCafe(app,DigitalWorldPublicPlaces.COURTYARD,"order_drink",now,"wrong-place")}.isFailure)
            assertTrue(DigitalWorldActivityStateStore.apply(customerRole, null, "order_drink",
                "自助取水", now).contains("从自助供应台领取了"))
            assertEquals(initialBalance - DigitalWorldEconomy.CAFE_PRICE, ledger.wallet(wallet, customer.name))
            assertEquals(initialCoffee + 1, ledger.inventoryCount(wallet, "热咖啡"))
            assertTrue(DigitalWorldActivityStateStore.apply(customerRole, null, "cafe_consume_coffee", "喝热咖啡", now).contains("喝完"))
            assertEquals(initialCoffee, ledger.inventoryCount(wallet, "热咖啡"))
        } finally {
            ResidentDailyPolicy.setActivityEnabled(app, true, baristaRole)
        }
    }

    @org.junit.Before fun initializeWorkerHost() {
        // Robolectric swaps Application/SharedPreferences between cases but
        // keeps Kotlin singletons. Recreate the model gateway against THIS
        // case's app, so its budget claims and our owner settings use the
        // same preference authority (including manual recovery requests).
        MemoryTestEnvironment.release()
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        if (runCatching { androidx.work.WorkManager.getInstance(app) }.isFailure)
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        DigitalWorldExpansionStore.initialize(app)
        // Only this test fixture explicitly opts into new residents.
        ownerPolicyPrefs = app.getSharedPreferences("lulu_resident_activity_policy_v1",
            android.content.Context.MODE_PRIVATE)
        originalAutoSpawn = if (ownerPolicyPrefs.contains("resident_auto_generation"))
            ownerPolicyPrefs.getBoolean("resident_auto_generation", false) else null
        originalCap = if (ownerPolicyPrefs.contains("resident_population_cap"))
            ownerPolicyPrefs.getInt("resident_population_cap", 12) else null
        originalResidentActivity = if (ownerPolicyPrefs.contains("resident_activity_enabled"))
            ownerPolicyPrefs.getBoolean("resident_activity_enabled", true) else null
        check(ResidentDailyPolicy.setAutoGenerationEnabled(app, true))
        check(ResidentDailyPolicy.setMaxResidents(app, ResidentDailyPolicy.MAX_RESIDENTS))
        check(ResidentDailyPolicy.setActivityEnabled(app, true))
        val prefsField = DigitalWorldExpansionStore::class.java
            .getDeclaredField("prefs").apply { isAccessible = true }
        residentPrefs = prefsField.get(DigitalWorldExpansionStore) as android.content.SharedPreferences
        @Suppress("UNCHECKED_CAST")
        savedResidents = residentField().get(DigitalWorldExpansionStore) as List<DigitalWorldResident>
        savedResidentJson = residentPrefs.getString("residents", null)
        residentField().set(DigitalWorldExpansionStore, emptyList<DigitalWorldResident>())
        assertTrue(residentPrefs.edit().putString("residents", "[]").commit())
    }

    @org.junit.After fun restoreWorldFixture() {
        residentField().set(DigitalWorldExpansionStore, savedResidents)
        val edit = residentPrefs.edit()
        if (savedResidentJson == null) edit.remove("residents")
        else edit.putString("residents", savedResidentJson)
        assertTrue(edit.commit())
        val settings = ownerPolicyPrefs.edit()
        if (originalAutoSpawn == null) settings.remove("resident_auto_generation")
        else settings.putBoolean("resident_auto_generation", originalAutoSpawn!!)
        if (originalCap == null) settings.remove("resident_population_cap")
        else settings.putInt("resident_population_cap", originalCap!!)
        if (originalResidentActivity == null) settings.remove("resident_activity_enabled")
        else settings.putBoolean("resident_activity_enabled", originalResidentActivity!!)
        assertTrue(settings.commit())
        MemoryTestEnvironment.release()
    }


    @Test fun sleepingOnsiteResidentCannotChatButCanReceiveAnIndependentLetter() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        fun citizen(name: String) = DigitalWorldExpansionStore.registerResident(
            DigitalWorldResident(name = "$name-${UUID.randomUUID().toString().take(6)}",
                identity = "庭院访客", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
                createdAt = now.minusSeconds(120)))
        val sender = citizen("写信人")
        val receiver = citizen("休眠收件人")
        ResidentCharacterBridge.sync(app, now)
        for (id in listOf(sender.id, receiver.id)) {
            assertNotNull(DigitalWorldExpansionStore.moveResident(
                id, DigitalWorldPublicPlaces.COURTYARD, now))
        }
        val from = ResidentCharacterBridge.characterId(sender.id)
        val to = ResidentCharacterBridge.characterId(receiver.id)
        assertFalse(CompanionOnlineStore.residentIsAwake(app, to, now))
        assertTrue(ResidentSocialMailbox.canContact(from, to))

        // The model sees the actual native phone target and knows the scene
        // cannot support synchronous conversation with a sleeping person.
        val scene = CompanionActionRuntime.residentContactContext(app, from, now)
        assertTrue(scene.contains("itemId=${receiver.id}"))
        assertTrue(scene.contains("targetCharacterId=$to"))
        assertTrue(scene.contains("当前休眠，不可当面交谈"))
        assertTrue(scene.contains("send_character_message"))
        assertTrue(scene.contains("send_friend_request"))
        assertFalse(scene.contains("可选择当面互动"))
        val before = ResidentSocialMailbox.historyForInspection(to).size
        val blocked = DigitalWorldResidentInteractionRuntime.interact(
            app, from, receiver.id, "chat", now = now)
        assertFalse(blocked.success)
        assertTrue(blocked.summary.contains("targetCharacterId=$to"))
        assertTrue(blocked.summary.contains("activityId=chat"))
        assertTrue(blocked.summary.contains("没有自动代发消息"))
        assertEquals(before, ResidentSocialMailbox.historyForInspection(to).size)

        // Letter delivery is durable but never turns the physical meeting
        // into a fake dialogue, or wakes the sleeping resident by force.
        val delivered = ResidentSocialMailbox.send(from, to, "你醒来以后有空聊聊吗", at = now)
        assertTrue(ResidentSocialMailbox.historyForInspection(to).any { it.id == delivered.id })
        assertFalse(CompanionOnlineStore.residentIsAwake(app, to, now))
    }

    @Test fun everydaySocialPresenceExcludesObserverAndRemoteResidents() {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        fun citizen(label: String) = DigitalWorldExpansionStore.registerResident(
            DigitalWorldResident(name = "$label-${UUID.randomUUID()}",
                identity = "庭院访客", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
                createdAt = now.minusSeconds(60)))
        val self = citizen("观察者")
        val peer = citizen("同场的人")
        val remote = citizen("留在家的人")
        ResidentCharacterBridge.sync(app, now)
        assertNotNull(DigitalWorldExpansionStore.moveResident(
            self.id, DigitalWorldPublicPlaces.COURTYARD, now))
        assertNotNull(DigitalWorldExpansionStore.moveResident(
            peer.id, DigitalWorldPublicPlaces.COURTYARD, now))
        val role = ResidentCharacterBridge.characterId(self.id)
        val context = CharacterEverydaySocialContext.render(role, now, emptyList())
        assertTrue(context.contains("itemId=${peer.id}；"))
        assertFalse(context.contains("itemId=${self.id}；"))
        assertFalse(context.contains("itemId=${remote.id}；"))
        // The same world facts are projected from the other person's view.
        val reverse = CharacterEverydaySocialContext.render(
            ResidentCharacterBridge.characterId(peer.id), now, emptyList())
        assertTrue(reverse.contains("itemId=${self.id}；"))
        assertFalse(reverse.contains("itemId=${peer.id}；"))
        assertEquals(remote.homeLocationCode,
            DigitalWorldExpansionStore.residents().first { it.id == remote.id }.currentLocationCode)
    }

    @Test fun waitingReviewTimeUsesResidentsClockAndRejectsInvalidExplicitTimes() {
        val now = Instant.parse("2026-10-28T07:59:45Z")
        val zone = java.time.ZoneId.of("UTC")
        assertEquals(Instant.parse("2026-10-29T08:00:00Z"),
            ResidentDailyDecision.waitReviewAt(JSONObject().put("choice", "wait"), now, zone))
        assertEquals(Instant.parse("2026-10-28T09:00:00Z"),
            ResidentDailyDecision.waitReviewAt(JSONObject().put("reviewAt",
                "2026-10-28T17:00:00+08:00"), now, zone))
        assertNull(ResidentDailyDecision.waitReviewAt(JSONObject().put("reviewAt",
            "not-a-time"), now, zone))
        assertNull(ResidentDailyDecision.waitReviewAt(JSONObject().put("reviewAt",
            "2026-10-28T07:30:00Z"), now, zone))
    }


    @Test fun delayedResidentReviewCannotOverwriteNewerUserReschedule() {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val role = "resident:stale-review-${UUID.randomUUID()}"
        // This guard is the same persistence authority used by residents.
        val original = RoleDayScheduleStore.arrange(app, role, "整理庭院里的花草",
            "想记录今天的变化", now.plusSeconds(600), now,
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "花草记录"))
        val newer = RoleDayScheduleStore.reschedule(app, role, original.id,
            now.plusSeconds(900), "后来决定晚一点", now)
        try {
            runCatching {
                RoleDayScheduleStore.reschedule(app, role, original.id,
                    now.plusSeconds(1200), "迟到的旧等待决定", now,
                    expectedDueAt = original.dueAt)
            }.onSuccess { fail("旧等待结果不应覆盖新日程") }
            val stillNew = RoleDayScheduleStore.plans(app, role).single { it.id == original.id }
            assertEquals(newer.dueAt, stillNew.dueAt)
            assertEquals(newer.rescheduleCount, stillNew.rescheduleCount)
        } finally {
            RoleDayScheduleStore.remove(app, role, original.id)
        }
    }

    @Test(timeout = 60_000) fun waitReplansOneUnfinishedAppointmentAndNextTurnMakesNewDecision() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "等待复议居民${UUID.randomUUID().toString().take(6)}",
            identity = "庭院访客", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val text = "等待时自己想发的消息-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "等朋友到来后分享",
            "先看朋友是否有空", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "原计划不应自动发"))
        val review = now.plusSeconds(240)
        val first = JSONObject().put("choice", "wait")
            .put("reason", "想等朋友回复").put("waitCondition", "对方确认可见面")
            .put("reviewAt", review.toString()).put("steps", JSONArray()
                .put(JSONObject().put("tool", "publish_moment")
                    .put("args", JSONObject().put("text", text))))
        val second = JSONObject().put("choice", "cancel")
            .put("reason", "今天不打扰了").put("steps", JSONArray())
        fun modelAnswer(json: JSONObject) = MockResponse().setBody(
            JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
                JSONObject().put("content", json.toString())))).toString())
        val server = MockWebServer()
        server.enqueue(modelAnswer(first))
        server.enqueue(modelAnswer(second))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "wait-recheck-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runDuePlan(app, plan, now))
            val awaiting = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
            assertEquals("planned", awaiting.status)
            assertEquals(review, awaiting.dueAt)
            assertEquals(1, awaiting.rescheduleCount)
            assertTrue(awaiting.resultSummary.contains("对方确认可见面"))
            assertFalse(awaiting.status == "completed")
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == text })
            assertEquals(1, server.requestCount)
            // A new due-time version is a NEW model choice, not a replay of
            // the old 'wait' response or its already performed side action.
            assertTrue(ResidentDailyDecision.runDuePlan(app, awaiting, review.plusSeconds(1)))
            assertEquals("cancelled",
                RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }.status)
            assertEquals(2, server.requestCount)
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == text })
        } finally { server.shutdown() }
    }


    @Test(timeout = 60_000) fun nativeRescheduleKeepsItsIndependentStepsAndDoesNotRepeatModelCall() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "自主改期居民${UUID.randomUUID().toString().take(6)}",
            identity = "散步者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val originalText = "准备以后分享-${UUID.randomUUID()}"
        val independent = "改期时突然想分享-${UUID.randomUUID()}"
        val dependent = "必须依赖原活动完成-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享今天的见闻",
            "想把看到的事情记下来", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", originalText))
        val next = now.plusSeconds(600)
        val choice = JSONObject().put("choice", "reschedule")
            .put("dueAt", next.toString()).put("reason", "想晚一点再做")
            .put("steps", JSONArray()
                .put(JSONObject().put("tool", "publish_moment")
                    .put("requiresPreviousSuccess", true)
                    .put("args", JSONObject().put("text", dependent)))
                .put(JSONObject().put("tool", "publish_moment")
                    .put("requiresPreviousSuccess", false)
                    .put("args", JSONObject().put("text", independent))))
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message",
                JSONObject().put("content", choice.toString())))).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "resident-reschedule-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            // The primary reschedule succeeded, but its first dependent side
            // action was intentionally skipped. The overall multi-step turn is
            // partial even though the independent action still ran.
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            val changed = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
            assertEquals("planned", changed.status)
            assertEquals(next, changed.dueAt)
            assertEquals(1, changed.rescheduleCount)
            assertEquals(1, server.requestCount)
            val all = MomentsStore.posts.value.filter { it.authorCharacterId == actor }
                .map { it.content }
            assertTrue(all.contains(independent))
            assertFalse(all.contains(dependent))
            assertFalse(all.contains(originalText))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == independent
            })
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun nativeCancelKeepsIndependentReceiptWithoutCancellingDecision() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "自主撤销居民${UUID.randomUUID().toString().take(6)}",
            identity = "花店学徒", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val independent = "取消旧计划但顺手分享-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "原定整理花园",
            "今天想打理院子", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "不应自动执行的原计划"))
        val choice = JSONObject().put("choice", "cancel")
            .put("reason", "今天更想独处")
            .put("steps", JSONArray()
                .put(JSONObject().put("tool", "publish_moment")
                    .put("requiresPreviousSuccess", false)
                    .put("args", JSONObject().put("text", independent))))
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message",
                JSONObject().put("content", choice.toString())))).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "resident-cancel-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals("cancelled",
                RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }.status)
            assertEquals(1, server.requestCount)
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == independent
            })
            assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun cancelledDuringDecisionKeepsIndependentStepsAndRejectsDependentOnes() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "多步居民${UUID.randomUUID().toString().take(6)}", identity = "院子观察者",
            homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD, createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val plannedText = "旧日程草稿-${UUID.randomUUID()}"
        val independentText = "独立的新想法-${UUID.randomUUID()}"
        val dependentText = "依赖原计划成功，不应发布-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享刚才的所见", "自己想分享",
            now.minusSeconds(120), now.minusSeconds(600), activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", plannedText))
        val output = JSONObject().put("choice", "execute").put("reason", "原来想分享")
            .put("args", JSONObject().put("text", plannedText))
            .put("steps", JSONArray()
                .put(JSONObject().put("tool", "publish_moment").put("requiresPreviousSuccess", true)
                    .put("args", JSONObject().put("text", dependentText)))
                .put(JSONObject().put("tool", "publish_moment").put("requiresPreviousSuccess", false)
                    .put("args", JSONObject().put("text", independentText))))
        val server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                RoleDayScheduleStore.cancel(app, actor, plan.id, "思考期间撤销原计划")
                return MockResponse().setBody(JSONObject().put("choices", JSONArray().put(
                    JSONObject().put("message", JSONObject().put("content", output.toString())))).toString())
            }
        }
        server.start()
        try {
            MigratedDomainStores.characters.settings.value.keys.filterNot { it.startsWith("resident:") }
                .forEach { CompanionOnlineStore.resetCharacter(it) }
            val config = LuluAiServices.connectionStore.saveConfiguration(null, "wake-test",
                server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals("cancelled", RoleDayScheduleStore.plans(app, actor).first { it.id == plan.id }.status)
            val published = MomentsStore.posts.value.filter { it.authorCharacterId == actor }.map { it.content }
            assertTrue(published.contains(independentText))
            assertFalse(published.contains(plannedText))
            assertFalse(published.contains(dependentText))
            assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(
                "tool-rejected-$actor-resident-plan-${plan.id}-${plan.dueAt.epochSecond}")).isNotEmpty())
        } finally { server.shutdown() }
    }


    @Test fun oldResidentWakeVersionCannotCancelOrClaimNewAppointment() {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val role = "resident:version-${UUID.randomUUID()}"
        val old = RoleDayScheduleStore.arrange(app, role, "分享庭院观察",
            "自己想留下今天的见闻", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "原计划"))
        try {
            val args = JSONObject().put("planId", old.id).put("text", "原计划")
            assertTrue(RoleDayScheduleStore.canBegin(app, role, old.id,
                "publish_moment", args, now, expectedDueAt = old.dueAt))
            assertFalse(RoleDayScheduleStore.canBegin(app, role, old.id,
                "publish_moment", args, now, expectedDueAt = old.dueAt.plusSeconds(1)))
            val newer = RoleDayScheduleStore.reschedule(app, role, old.id,
                now.plusSeconds(900), "后来改期", now)
            assertFalse(RoleDayScheduleStore.cancel(app, role, old.id,
                "旧决定迟到", now, expectedDueAt = old.dueAt))
            assertNull(RoleDayScheduleStore.markDue(app, role, old.id,
                expectedDueAt = old.dueAt))
            val current = RoleDayScheduleStore.plans(app, role).single { it.id == old.id }
            assertEquals("planned", current.status)
            assertEquals(newer.dueAt, current.dueAt)
        } finally { RoleDayScheduleStore.remove(app, role, old.id) }
    }

    @Test(timeout = 60_000) fun lateResidentCancelAndExecuteCannotOverwriteRescheduledPlan() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        for (choice in listOf("cancel", "execute")) {
            val now = Instant.now()
            val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
                name = "迟到决策居民${UUID.randomUUID().toString().take(5)}",
                identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
                createdAt = now.minusSeconds(3600)))
            ResidentCharacterBridge.sync(app, now)
            val actor = ResidentCharacterBridge.characterId(native.id)
            val primary = "旧主动作禁止发布-${UUID.randomUUID()}"
            val independent = "独立分享仅一次-${UUID.randomUUID()}"
            val plan = RoleDayScheduleStore.arrange(app, actor, "分享庭院见闻",
                "自己想分享观察", now.minusSeconds(120), now.minusSeconds(600),
                activityAction = "publish_moment",
                activityArgs = JSONObject().put("text", primary))
            val next = now.plusSeconds(900)
            val decision = JSONObject().put("choice", choice).put("reason", "旧决定")
                .put("args", JSONObject().put("text", primary))
                .put("steps", JSONArray().put(JSONObject().put("tool", "publish_moment")
                    .put("requiresPreviousSuccess", false)
                    .put("args", JSONObject().put("text", independent))))
            val server = MockWebServer()
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    RoleDayScheduleStore.reschedule(app, actor, plan.id, next,
                        "模型思考期间主人已改期", now)
                    return answer(decision.toString())
                }
            }
            server.start()
            try {
                val config = LuluAiServices.connectionStore.saveConfiguration(null,
                    "late-${choice}-${UUID.randomUUID()}", server.url("/").toString(), "test")
                val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
                ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
                assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
                val current = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
                assertEquals("planned", current.status)
                assertEquals(next, current.dueAt)
                assertFalse(MomentsStore.posts.value.any {
                    it.authorCharacterId == actor && it.content == primary })
                assertEquals(1, MomentsStore.posts.value.count {
                    it.authorCharacterId == actor && it.content == independent })
                val key = "execute:${plan.id}:${plan.dueAt}"
                val prefs = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                    android.content.Context.MODE_PRIVATE)
                assertEquals("superseded", prefs.getString("due-phase:$key", ""))
                assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
                if (choice == "execute") assertTrue(
                    SharedExperienceTimeline.eventsByIds(actor, listOf(
                        "tool-rejected-$actor-resident-plan-${plan.id}-${plan.dueAt.epochSecond}"))
                        .isNotEmpty())
                assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
                assertEquals(1, server.requestCount)
                assertEquals(1, MomentsStore.posts.value.count {
                    it.authorCharacterId == actor && it.content == independent })
            } finally { server.shutdown() }
        }
    }

    @Test(timeout = 60_000) fun savedDueDecisionReplaysReceiptWithoutAnotherModelCall() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "续行居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val post = "中断后才发布的真实想法-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享庭院见闻", "我自己想分享",
            now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment", activityArgs = JSONObject().put("text", post))
        val key = "execute:${plan.id}:${plan.dueAt}"
        val decision = JSONObject().put("choice", "execute")
            .put("reason", "我想兑现原本的分享")
            .put("args", JSONObject().put("text", post))
            .put("steps", JSONArray())
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", android.content.Context.MODE_PRIVATE)
        p.edit().putBoolean(key, true).putString("due-decision:$key", decision.toString())
            .putString("due-phase:$key", "decided").commit()
        assertTrue(ResidentDailyDecision.hasSavedDueToResume(app, plan))
        val server = MockWebServer()
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "due-resume-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(0, server.requestCount)
            assertEquals("completed", RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }.status)
            assertEquals(1, MomentsStore.posts.value.count { it.authorCharacterId == actor && it.content == post })
            val decisionId = "native-wake-${plan.id}-${plan.dueAt.epochSecond}"
            val source = SharedExperienceTimeline.eventsByIds(actor, listOf(decisionId)).single()
            assertEquals("resident-due-decision", source.source)
            assertTrue(source.content.contains("不能证明活动或附加动作已经执行"))
            val actionId = "tool-$actor-resident-plan-${plan.id}-${plan.dueAt.epochSecond}"
            val action = SharedExperienceTimeline.eventsByIds(actor, listOf(actionId)).single()
            assertEquals(decisionId, JSONObject(action.content).optString("causeEvidenceId"))
            assertEquals(source.revision, JSONObject(action.content).optLong("causeEvidenceRevision"))
            val trace = CharacterCausalTrace.inspect(app, actor, source,
                SharedExperienceTimeline.all(actor), JSONObject())
            assertTrue(trace.any { it.evidenceId == actionId &&
                it.title.contains("执行器确认成功") })
            assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(1, MomentsStore.posts.value.count { it.authorCharacterId == actor && it.content == post })
            assertEquals(source.revision, SharedExperienceTimeline.eventsByIds(actor,
                listOf(decisionId)).single().revision)
        } finally {
            server.shutdown()
        }
    }

    @Test(timeout = 60_000) fun editedOldDecisionDoesNotFalselyExplainReplayedResidentAction() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "修订决定居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val post = "旧决定原本要发布的内容-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享庭院日记",
            "这是我之前的真实选择", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment", activityArgs = JSONObject().put("text", post))
        val key = "execute:${plan.id}:${plan.dueAt}"
        val choice = JSONObject().put("choice", "execute").put("reason", "想分享")
            .put("args", JSONObject().put("text", post)).put("steps", JSONArray())
        val prefs = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
            android.content.Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putBoolean(key, true)
            .putString("due-decision:$key", choice.toString())
            .putString("due-phase:$key", "decided").commit())
        val decisionId = "native-wake-${plan.id}-${plan.dueAt.epochSecond}"
        SharedExperienceTimeline.record(decisionId, actor, "原住民·到点自主决定",
            native.name, "原来真实保存的决定", now.minusSeconds(30),
            triggerExtraction = false, source = "resident-due-decision",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        SharedExperienceTimeline.record(decisionId, actor, "原住民·到点自主决定",
            native.name, "后来修改过的文字，不是当时模型所选", now.minusSeconds(20),
            triggerExtraction = false, source = "resident-due-decision",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        assertEquals(2L, SharedExperienceTimeline.eventsByIds(actor, listOf(decisionId))
            .single().revision)
        // Editing the paid decision revokes its unsent effects. A blank
        // causeEvidenceId cannot authorize replaying the obsolete choice.
        assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
        assertEquals("source_unavailable", prefs.getString("due-phase:$key", ""))
        val receiptId = "tool-$actor-resident-plan-${plan.id}-${plan.dueAt.epochSecond}"
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(receiptId)).isEmpty())
        assertFalse(MomentsStore.posts.value.any {
            it.authorCharacterId == actor && it.content == post
        })
        assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
        assertTrue(RoleDayScheduleStore.plans(app, actor).any {
            it.id == plan.id && it.status != "completed"
        })
        assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
        assertFalse(MomentsStore.posts.value.any {
            it.authorCharacterId == actor && it.content == post
        })
    }

    @Test(timeout = 60_000) fun completedResidentPrimaryResumesDependentSideStepWithoutReposting() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "已执行续接居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val primary = "已经发布的主活动-${UUID.randomUUID()}"
        val dependent = "主活动成功后的独立分享-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享庭院见闻", "我想分享这件事",
            now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment", activityArgs = JSONObject().put("text", primary))
        val key = "execute:${plan.id}:${plan.dueAt}"
        val choice = JSONObject().put("choice", "execute")
            .put("reason", "先分享见闻，再告诉朋友后续")
            .put("args", JSONObject().put("text", primary))
            .put("steps", JSONArray().put(JSONObject().put("tool", "publish_moment")
                .put("requiresPreviousSuccess", true)
                .put("args", JSONObject().put("text", dependent))))
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
            android.content.Context.MODE_PRIVATE)
        assertTrue(p.edit().putBoolean(key, true)
            .putString("due-decision:$key", choice.toString())
            .putString("due-phase:$key", "decided").commit())
        // Simulate process death after the primary ToolRouter receipt has
        // settled the calendar, but before OrderedCharacterActions runs.
        val primaryReceipt = JSONObject(ToolRouter.execute(app, actor, "publish_moment",
            JSONObject().put("text", primary).put("planId", plan.id),
            requestId = "resident-plan-${plan.id}-${plan.dueAt.epochSecond}",
            autonomousLifeTurn = true))
        assertTrue(primaryReceipt.toString(), primaryReceipt.optBoolean("success"))
        val completed = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
        assertEquals("completed", completed.status)
        assertTrue(completed.resultEvidenceId.isNotBlank())
        assertTrue(ResidentDailyDecision.hasSavedDueToResume(app, completed))
        // Restoration must see the finished primary as a pending continuation.
        RoleDayScheduleStore.restorePending(app, now)
        ScopedModelSelections.initialize(app)
        ScopedModelSelections.clear(ResidentDailyDecision.SCOPE)
        assertTrue(ResidentDailyDecision.runDuePlan(app, completed, now))
        assertEquals(1, MomentsStore.posts.value.count {
            it.authorCharacterId == actor && it.content == primary
        })
        assertEquals(1, MomentsStore.posts.value.count {
            it.authorCharacterId == actor && it.content == dependent
        })
        val decisionId = "native-wake-${plan.id}-${plan.dueAt.epochSecond}"
        val dependentReceiptId = "tool-$actor-${decisionId}-extra-0"
        val dependentReceipt = SharedExperienceTimeline.eventsByIds(actor,
            listOf(dependentReceiptId)).single()
        assertEquals(decisionId, JSONObject(dependentReceipt.content).optString("causeEvidenceId"))
        assertEquals(1L, JSONObject(dependentReceipt.content).optLong("causeEvidenceRevision"))
        assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, completed))
        assertFalse(ResidentDailyDecision.runDuePlan(app, completed, now))
        assertEquals(1, MomentsStore.posts.value.count {
            it.authorCharacterId == actor && it.content == dependent
        })
    }

    @Test(timeout = 60_000) fun invalidRescheduleStillRunsIndependentStepsAndReplaysIdempotently() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "改期恢复居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val original = "原定分享-${UUID.randomUUID()}"
        val independent = "不依赖改期的分享-${UUID.randomUUID()}"
        val dependent = "依赖改期成功的分享-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享今天的观察",
            "自己想分享", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment", activityArgs = JSONObject().put("text", original))
        val decision = JSONObject().put("choice", "reschedule")
            .put("dueAt", "invalid-date").put("reason", "想改天再发")
            .put("steps", JSONArray()
                .put(JSONObject().put("tool", "publish_moment")
                    .put("requiresPreviousSuccess", true)
                    .put("args", JSONObject().put("text", dependent)))
                .put(JSONObject().put("tool", "publish_moment")
                    .put("requiresPreviousSuccess", false)
                    .put("args", JSONObject().put("text", independent))))
        val key = "execute:${plan.id}:${plan.dueAt}"
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
            android.content.Context.MODE_PRIVATE)
        assertTrue(p.edit().putBoolean(key, true)
            .putString("due-decision:$key", decision.toString())
            .putString("due-phase:$key", "decided").commit())
        val server = MockWebServer()
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "invalid-reschedule-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            val posts = MomentsStore.posts.value.filter { it.authorCharacterId == actor }
                .map { it.content }
            assertTrue(posts.contains(independent))
            assertFalse(posts.contains(dependent))
            assertFalse(posts.contains(original))
            assertEquals("needs_recovery", p.getString("due-phase:$key", ""))
            assertTrue(ResidentDailyDecision.hasSavedDueToResume(app, plan))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == independent
            })
            assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun savedDecisionRecoveryIsLimitedAndNeverReissuesAnUncertainModelRequest() {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        val nativeId = "resume-budget-" + UUID.randomUUID()
        val now = Instant.now()
        val day = ResidentDailyDecision.date(now)
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", android.content.Context.MODE_PRIVATE)
        assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, nativeId, now))
        p.edit().putString("attempt:$nativeId", day)
            .putString("phase:$nativeId:$day", "uncertain").commit()
        assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, nativeId, now))
        p.edit().putString("decision:$nativeId:$day", JSONObject().put("agenda", JSONArray()).toString())
            .putString("phase:$nativeId:$day", "decided").commit()
        assertTrue(ResidentDailyDecision.hasSavedDayToResume(app, nativeId, now))
        p.edit().putInt("recoveries:$nativeId:$day", 2).commit()
        assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, nativeId, now))
        p.edit().putInt("recoveries:$nativeId:$day", 0)
            .putString("phase:$nativeId:$day", "finished").commit()
        assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, nativeId, now))
    }

    @Test(timeout = 60_000) fun cachedDailyDecisionResumesWithoutAnotherModelRequest() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "恢复日程居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val day = ResidentDailyDecision.date(now)
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", android.content.Context.MODE_PRIVATE)
        val decision = JSONObject().put("agenda", JSONArray()).put("lunch", "home")
            .put("evening", "courtyard").put("thought", "想在庭院看看天空")
        p.edit().putString("attempt:${native.id}", day)
            .putString("decision:${native.id}:$day", decision.toString())
            .putString("phase:${native.id}:$day", "decided").commit()
        // Simulate a crash after the model choice was recorded but before
        // all of its effects were committed. Recovery must not rewrite the
        // source event with a newer timestamp and invalidate old receipts.
        val actor = ResidentCharacterBridge.characterId(native.id)
        val sourceId = "native-daily-${native.id}-$day"
        SharedExperienceTimeline.record(sourceId, actor, "原住民·每日自我安排",
            native.name, "本人原先已保存的选择；尚未执行", now.minusSeconds(100),
            triggerExtraction = false, source = "resident-daily",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        val originalSource = SharedExperienceTimeline.eventsByIds(actor, listOf(sourceId)).single()
        val server = MockWebServer()
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "resume-only-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            // A persisted decision must not depend on the original archive
            // still being selected after an app restart or settings change.
            ScopedModelSelections.clear(ResidentDailyDecision.SCOPE)
            assertTrue(ResidentDailyDecision.hasSavedDayToResume(app, native.id, now))
            assertTrue(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(0, server.requestCount)
            assertEquals("home", ResidentDailyDecision.planFor(app, native.id, now)?.optString("lunch"))
            val after = SharedExperienceTimeline.eventsByIds(actor, listOf(sourceId)).single()
            assertEquals(originalSource.revision, after.revision)
            assertEquals(originalSource.occurredAt, after.occurredAt)
            assertEquals(originalSource.content, after.content)
            assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, native.id, now))
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
        } finally {
            server.shutdown()
        }
    }

    @Test(timeout = 60_000) fun dailyPlanPreservesChosenFriendshipAndFurnitureWithoutExecutingThem() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDate.now(zone).atTime(8, 0).atZone(zone).toInstant()
        val a = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "布置家园居民${UUID.randomUUID().toString().take(5)}",
            identity = "花艺爱好者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        val b = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "庭院熟人${UUID.randomUUID().toString().take(5)}",
            identity = "庭院访客", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        CharacterFriendRequests.initialize(app)
        val role = ResidentCharacterBridge.characterId(a.id)
        val peer = ResidentCharacterBridge.characterId(b.id)
        // Newly registered citizens start in their own homes even if the
        // caller describes a courtyard as their intended neighborhood.
        // Persist an actual trip for each before asserting acquaintance.
        assertNotNull(DigitalWorldExpansionStore.moveResident(
            a.id, DigitalWorldPublicPlaces.COURTYARD, now))
        assertNotNull(DigitalWorldExpansionStore.moveResident(
            b.id, DigitalWorldPublicPlaces.COURTYARD, now))
        assertTrue(ResidentSocialMailbox.canContact(role, peer))
        val agenda = JSONArray().put(JSONObject().put("at", "11:00")
            .put("title", "申请和新认识的人做好友").put("intent", "想慢慢继续交流")
            .put("activityAction", "send_friend_request")
            .put("targetCharacterId", peer)
            .put("activityArgs", JSONObject().put("greeting", "很高兴在庭院认识你")))
            .put(JSONObject().put("at", "12:00")
                .put("title", "回家布置一盏灯").put("intent", "想让房间温馨一点")
                .put("activityAction", "digital_world_action")
                .put("activityArgs", JSONObject().put("worldAction", "build_home_item")
                    .put("name", "窗边小灯").put("itemType", "lamp")
                    .put("appearance", "蓝灰色小台灯").put("position", "窗边桌上")))
        val saved = ResidentDailyDecision.saveAgenda(app, a, JSONObject().put("agenda", agenda), now)
        assertEquals(2, saved.size)
        assertEquals("send_friend_request", saved[0].activityAction)
        assertEquals(peer, JSONObject(saved[0].activityArgs).optString("targetCharacterId"))
        assertEquals("build_home_item", JSONObject(saved[1].activityArgs).optString("worldAction"))
        assertTrue(CharacterFriendRequests.historyFor(role).isEmpty())
        assertFalse(DigitalWorldStore.itemsAtHome(role).any { it.name == "窗边小灯" })
        assertTrue(RoleDayScheduleStore.plans(app, role).any { it.id == saved[1].id })
        // A request already waiting for an independent response cannot be
        // silently queued a second time in tomorrow's plan.
        CharacterFriendRequests.send(role, peer, "希望以后聊聊", now)
        val repeated = ResidentDailyDecision.saveAgenda(app, a,
            JSONObject().put("agenda", JSONArray().put(agenda.getJSONObject(0))), now)
        assertTrue(repeated.isEmpty())
        // The already scheduled request cannot remain an active future action
        // after the real application was sent. Preserve its history and ID.
        val originalRequestPlan = RoleDayScheduleStore.plans(app, role)
            .single { it.id == saved[0].id }
        assertEquals("cancelled", originalRequestPlan.status)
        assertEquals("planned", RoleDayScheduleStore.plans(app, role)
            .single { it.id == saved[1].id }.status)
        assertEquals(2, RoleDayScheduleStore.plans(app, role)
            .count { it.id in saved.map(RoleDayPlan::id) })
    }

    @Test(timeout = 60_000) fun invalidFurnitureProposalNeverBecomesAnExecutableAppointment() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDate.now(zone).atTime(8, 0).atZone(zone).toInstant()
        val person = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "谨慎布置居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val bad = JSONArray().put(JSONObject().put("at", "13:30")
            .put("title", "买没有看到的家具").put("intent", "想换换心情")
            .put("activityAction", "digital_world_action")
            .put("activityArgs", JSONObject().put("worldAction", "build_home_item")
                .put("name", "没有外观的家具")))
            .put(JSONObject().put("at", "15:00")
                .put("title", "挪动不存在的家具").put("intent", "觉得它太占地方")
                .put("activityAction", "digital_world_action")
                .put("activityArgs", JSONObject().put("worldAction", "move_home_item")
                    .put("itemId", "not-owned").put("position", "靠墙")))
        assertTrue(ResidentDailyDecision.saveAgenda(app, person,
            JSONObject().put("agenda", bad), now).isEmpty())
    }

    @Test fun fixedMorningSlotAndAgendaTimesAreCalendarBased() {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val day = java.time.LocalDate.of(2026, 10, 24)
        val seven = day.atTime(7, 30).atZone(zone).toInstant()
        val eight = day.atTime(8, 0).atZone(zone).toInstant()
        assertEquals(eight, ResidentDailyDecision.nextPlanningTime(seven, zone))
        assertEquals(day.plusDays(1).atTime(8, 0).atZone(zone).toInstant(),
            ResidentDailyDecision.nextPlanningTime(eight, zone))
        assertEquals(day.atTime(18, 20).atZone(zone).toInstant(),
            ResidentDailyDecision.agendaTime(seven, "18:20", zone))
        assertNull(ResidentDailyDecision.agendaTime(seven, "07:25", zone))
        assertNull(ResidentDailyDecision.agendaTime(seven, "36:91", zone))
    }

    @Test fun residentsShareTheRealCalendarAndCannotPlanMessagesToInventedFriends() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        DigitalWorldExpansionStore.initialize(app)
        ResidentSocialMailbox.initialize(app)
        val localDay = java.time.LocalDate.now().plusDays(1)
        val today = localDay.atTime(8, 5).atZone(java.time.ZoneId.systemDefault()).toInstant()
        val person = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "排程居民${UUID.randomUUID().toString().take(5)}",
            identity = "世界书籍整理员", homeLocationCode = DigitalWorldPublicPlaces.CAFE,
            currentLocationCode = DigitalWorldPublicPlaces.CAFE, createdAt = today))
        val peer = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "同场朋友${UUID.randomUUID().toString().take(5)}",
            identity = "手工艺工作者", homeLocationCode = DigitalWorldPublicPlaces.CAFE,
            currentLocationCode = DigitalWorldPublicPlaces.CAFE, createdAt = today))
        ResidentCharacterBridge.sync(app, today)
        val actor = ResidentCharacterBridge.characterId(person.id)
        val friend = ResidentCharacterBridge.characterId(peer.id)
        // Registration creates separate private homes, even if the input
        // proposed a public currentLocationCode. Only confirmed world movement
        // can establish co-presence and permission to initiate a message.
        assertFalse(ResidentSocialMailbox.canContact(actor, friend))
        assertNotNull(DigitalWorldExpansionStore.moveResident(person.id,
            DigitalWorldPublicPlaces.CAFE, today))
        assertNotNull(DigitalWorldExpansionStore.moveResident(peer.id,
            DigitalWorldPublicPlaces.CAFE, today))
        assertEquals(DigitalWorldPublicPlaces.CAFE, DigitalWorldStore.locationOf(actor))
        assertEquals(DigitalWorldPublicPlaces.CAFE, DigitalWorldStore.locationOf(friend))
        assertTrue(ResidentSocialMailbox.visibleContacts(actor).contains(friend))
        fun item(clock: String, title: String, action: String, args: JSONObject,
                 recipient: String = "", place: String = "") = JSONObject()
            .put("at", clock).put("title", title).put("intent", "我自己想认真做这件事")
            .put("activityAction", action).put("activityArgs", args)
            .put("targetCharacterId", recipient).put("locationCode", place)
        val agenda = JSONArray()
            .put(item("12:15", "给朋友写信", "send_character_message",
                JSONObject().put("targetCharacterId", friend).put("text", "晚些来聊一聊？"), friend))
            .put(item("15:10", "去庭院转转", "digital_world_action",
                JSONObject().put("worldAction", "visit_public_place")
                    .put("locationCode", DigitalWorldPublicPlaces.COURTYARD),
                place = DigitalWorldPublicPlaces.COURTYARD))
            .put(item("18:30", "分享自己的新发现", "publish_moment",
                JSONObject().put("text", "今天整理了有趣的地图。")))
            .put(item("19:30", "联系没有见过的人", "send_character_message",
                JSONObject().put("targetCharacterId", "resident:not-real")
                    .put("text", "你好"), "resident:not-real"))
        val scheduled = ResidentDailyDecision.saveAgenda(app, person,
            JSONObject().put("agenda", agenda), today)
        assertEquals(3, scheduled.size)
        assertTrue(scheduled.all { it.selfInitiated && it.status == "planned" })
        assertEquals(listOf("send_character_message", "digital_world_action", "publish_moment"),
            scheduled.map { it.activityAction })
        assertEquals(friend, scheduled[0].targetCharacterId)
        assertEquals(DigitalWorldPublicPlaces.COURTYARD, scheduled[1].locationCode)
        assertTrue(RoleDayScheduleStore.plans(app, actor).map { it.id }
            .containsAll(scheduled.map { it.id }))
    }

    @Test(timeout = 60_000) fun dailyWorkerRestoresModelRuntimeWithoutAnActivityOrSilentChatBilling() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        app.getSharedPreferences("lulu_scoped_model_selections_v1", android.content.Context.MODE_PRIVATE)
            .edit().remove("archive_resident_daily").commit()
        ScopedModelSelections.javaClass.getDeclaredField("prefs").apply { isAccessible = true }
            .set(ScopedModelSelections, null)
        listOf("connectionStoreInternal", "gatewayInternal").forEach { field ->
            LuluAiServices.javaClass.getDeclaredField(field).apply { isAccessible = true }
                .set(LuluAiServices, null)
        }
        assertTrue(runCatching { LuluAiServices.gateway }.isFailure)
        assertEquals(0, ResidentDailyDecision.tick(app))
        assertNotNull(LuluAiServices.gateway)
        // An absent dedicated selection must still not fall back to Chat.
        assertNull(ScopedModelSelections.selectedArchiveId(ResidentDailyDecision.SCOPE))
    }

    @Test fun futureEveningDutyRecordsIntentWithoutPretendingItWasPerformed() {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        // A future slot is still untouched by all wall-clock context readers.
        // The persisted plan exists BEFORE the deterministic world transition.
        val evening = java.time.LocalDate.now().plusDays(1)
            .atTime(18, 30).atZone(java.time.ZoneId.systemDefault()).toInstant()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "晚间排程验收${UUID.randomUUID().toString().take(5)}",
            identity = "书籍修补员",
            homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = evening.minusSeconds(3 * 86_400),
        ))
        ResidentCharacterBridge.sync(app, evening.minusSeconds(600))
        val id = ResidentCharacterBridge.characterId(native.id)
        val intention = "在庭院整理旧地图并邀请朋友讨论"
        val daily = JSONObject().put("date", ResidentDailyDecision.date(evening))
            .put("evening", "courtyard").put("eveningActivity", intention)
        assertTrue(app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            .edit().putString("plan:${native.id}", daily.toString()).commit())
        val plan = ResidentDailyRoutine.plan(native, evening, context = app)
        assertEquals("evening", plan.slot)
        assertEquals(intention, plan.intendedActivity)
        assertFalse(plan.activity.contains(intention))
        val dutyEventId =
            "native-routine-${native.id}-${ResidentDailyDecision.date(evening)}:evening"
        assertTrue(SharedExperienceTimeline.eventsByIds(id, listOf(dutyEventId)).isEmpty())
        assertEquals(1, ResidentDailyRoutine.refresh(app, evening))
        val first = SharedExperienceTimeline.eventsByIds(id, listOf(dutyEventId)).single()
        assertEquals("resident-duty", first.source)
        assertTrue(first.content.contains("接下来想做：$intention"))
        assertTrue(first.content.contains("具体活动尚待实际执行"))
        assertEquals(0, ResidentDailyRoutine.refresh(app, evening))
        val repeated = SharedExperienceTimeline.eventsByIds(id, listOf(dutyEventId)).single()
        assertEquals(first.revision, repeated.revision)
        assertEquals(first.content, repeated.content)
    }

    @Test(timeout = 60_000) fun dailyDecisionKeepsIdentityMotivesAndMailAndSavesIndependentReceipts() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        DigitalWorldExpansionStore.initialize(app)
        ResidentSocialMailbox.initialize(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "澄${UUID.randomUUID().toString().take(6)}", identity = "旧地图修复师",
            homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            temperament = "喜欢安静和认真谈论旧地图", createdAt = now.minusSeconds(7 * 86_400)))
        DigitalWorldExpansionStore.commitResidentDuty(native.id, DigitalWorldPublicPlaces.COURTYARD,
            "test-duty", "整理旧地图", now)
        ResidentCharacterBridge.sync(app, now)
        val id = ResidentCharacterBridge.characterId(native.id)
        val peer = MigratedDomainStores.characters.create("朋友${UUID.randomUUID().toString().take(6)}")
        DigitalLifeProfileStore.registerNewLife(peer.characterId, peer.displayName, "数字生命", now.minusSeconds(1))
        assertTrue(DigitalWorldStore.performAction(peer.characterId, "visit_public_place",
            JSONObject().put("locationCode", DigitalWorldPublicPlaces.COURTYARD)).success)
        val letter = ResidentSocialMailbox.send(peer.characterId, id, "下次继续聊旧地图上的河流。", at = now)
        SharedExperienceTimeline.record("own-map-$id", id, "数字世界·工作", native.name,
            "我在整理旧地图，还有一处河流没有核对完。", now, triggerExtraction = false,
            source = "resident-duty", evidenceKind = EventEvidenceKind.Observation)
        CharacterInnerLifeStore.observe(id, "own-map-$id", "尚未核对完旧地图",
            JSONObject().put("motives", JSONArray().put(JSONObject().put("op", "start")
                .put("aim", "想核对旧地图的河流").put("why", "自己还没弄清楚"))), now = now)
        // An unrelated person's private state is not part of this citizen's day.
        val unrelated = MigratedDomainStores.characters.create("旁人${UUID.randomUUID().toString().take(6)}")
        CharacterInnerLifeStore.observe(unrelated.characterId, "private-other", "旁人的私事",
            JSONObject().put("emotion", JSONObject().put("feeling", "OTHER_PRIVATE_SENTINEL")
                .put("cause", "自己的私人经历")), now = now)
        val chosenMessage = "关于旧地图河流。".repeat(80) + "但今天别过去，等我确认后再约。"
        val chosenPost = "今天看到旧地图的一条河。".repeat(180) + "这只是猜测，尚未核对。"
        val output = JSONObject().put("lunch", "cafe").put("evening", "courtyard")
            .put("eveningActivity", "读完整本河流图册并与朋友聊一晚")
            .put("thought", "还想接着聊河流的事")
            .put("messageTo", peer.characterId).put("message", chosenMessage)
            .put("post", chosenPost)
            .put("innerLife", JSONObject().put("social", JSONObject()
                .put("targetId", peer.characterId).put("interpretation", "他也对旧地图有兴趣")
                .put("reason", "收到他关于河流的来信")))
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(
            JSONObject().put("message", JSONObject().put("content", output.toString())))).toString()))
        server.start()
        try {
            // Test this citizen's one decision. Other online characters may
            // legitimately choose their own paid reaction to a public post.
            MigratedDomainStores.characters.settings.value.keys
                .filterNot { it.startsWith("resident:") }
                .forEach { CompanionOnlineStore.resetCharacter(it) }
            val config = LuluAiServices.connectionStore.saveConfiguration(null, "native-test",
                server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runOnce(app, native, now))
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(1, server.requestCount)
            val request = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).toString()
            assertTrue(request.contains("旧地图修复师"))
            assertTrue(request.contains("想核对旧地图的河流"))
            assertTrue(request.contains("下次继续聊旧地图上的河流"))
            assertFalse(request.contains("这是独立跨世界场景"))
            assertFalse(request.contains("OTHER_PRIVATE_SENTINEL"))
            assertTrue(ResidentSocialMailbox.pendingIncoming(id).isEmpty())
            val incomingId = ResidentSocialMailbox.evidenceId(letter, id)
            assertEquals(incomingId, CharacterSocialRelationship.perspective(id, peer.characterId)?.evidenceId)
            assertTrue(CharacterInnerLifeStore.snapshot(id).toString().contains("还想接着聊河流的事"))
            val receipts = SharedExperienceTimeline.all(id).filter { it.source == "tool-router" }
            assertTrue(receipts.any { JSONObject(it.content).optString("tool") == "publish_moment" })
            assertTrue(receipts.any { JSONObject(it.content).optString("tool") == "send_character_message" })
            val decisionId = "native-daily-${native.id}-${ResidentDailyDecision.date(now)}"
            val decisionSource = SharedExperienceTimeline.eventsByIds(id, listOf(decisionId)).single()
            assertEquals("resident-daily", decisionSource.source)
            assertTrue(receipts.filter { JSONObject(it.content).optString("tool") in
                setOf("publish_moment", "send_character_message") }.all {
                val body = JSONObject(it.content)
                body.optString("causeEvidenceId") == decisionId &&
                    body.optLong("causeEvidenceRevision") == decisionSource.revision
            })
            val trace = CharacterCausalTrace.inspect(app, id, decisionSource,
                SharedExperienceTimeline.all(id), JSONObject())
            assertTrue(trace.any { it.title.contains("publish_moment") })
            assertTrue(trace.any { it.title.contains("send_character_message") })
            assertTrue(ResidentSocialMailbox.inbox(peer.characterId).any {
                it.fromId == id && it.content == chosenMessage })
            assertTrue(MomentsStore.posts.value.any {
                it.authorCharacterId == id && it.content == chosenPost })
            // Today's choice is an INTENTION, not a retrospective duty receipt.
            // The shared Full context may call DigitalWorldActivityStateStore.contextFor,
            // which legitimately advances the real world clock before the paid
            // daily decision is saved. If that evening slot already occurred,
            // never rewrite its observed evidence to claim the later plan was
            // present or carried out at the earlier transition.
            val evening = now.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                .atTime(18, 30).atZone(java.time.ZoneId.systemDefault()).toInstant()
            val slot = ResidentDailyRoutine.plan(native, evening)
            assertEquals("读完整本河流图册并与朋友聊一晚", slot.intendedActivity)
            assertFalse(slot.activity.contains("读完整本"))
            val dutyKey = "${ResidentDailyDecision.date(evening)}:evening"
            val dutyEventId = "native-routine-${native.id}-${dutyKey}"
            val before = SharedExperienceTimeline.eventsByIds(id, listOf(dutyEventId)).singleOrNull()
            val transitions = ResidentDailyRoutine.refresh(app, evening)
            val dutyReceipt = SharedExperienceTimeline.eventsByIds(id, listOf(dutyEventId)).single()
            assertEquals("resident-duty", dutyReceipt.source)
            assertTrue(dutyReceipt.content.contains("原住民本人已完成这一日程切换"))
            if (before == null) {
                assertTrue("an unobserved slot must commit its real duty transition",
                    transitions > 0)
                assertTrue(dutyReceipt.content.contains("接下来想做：读完整本河流图册并与朋友聊一晚"))
                assertTrue(dutyReceipt.content.contains("具体活动尚待实际执行"))
            } else {
                assertEquals("a later plan must not rewrite prior duty evidence",
                    before.content, dutyReceipt.content)
                assertEquals(before.revision, dutyReceipt.revision)
            }
            // Idempotent replay does not fabricate a second physical outing.
            ResidentDailyRoutine.refresh(app, evening)
            assertEquals(dutyReceipt.revision,
                SharedExperienceTimeline.eventsByIds(id, listOf(dutyEventId)).single().revision)
            SharedExperienceTimeline.deleteEvent(incomingId)
            assertNull(CharacterSocialRelationship.perspective(id, peer.characterId))
            assertFalse(CharacterInnerLifeStore.snapshot(id).toString().contains("还想接着聊河流的事"))
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun awakeResidentsCanReadAndReplyAfterZeroAgendaSlots() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        fun resident(label: String) = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "$label-${UUID.randomUUID()}", identity = "庭院居民",
            homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD, createdAt = now.minusSeconds(3600)))
        val first = resident("阿枝")
        val second = resident("小禾")
        ResidentCharacterBridge.sync(app, now)
        val a = ResidentCharacterBridge.characterId(first.id)
        val b = ResidentCharacterBridge.characterId(second.id)
        val companion = MigratedDomainStores.characters.create("认识居民的同伴")
        DigitalLifeProfileStore.registerNewLife(companion.characterId, companion.displayName,
            "数字生命", now.minusSeconds(3600))
        assertTrue(MomentFriendAccess.setFriends(companion.characterId, a, true))
        assertTrue(MomentFriendAccess.setFriends(a, b, true))
        val previousLimit = ResidentDailyPolicy.maxAgendaItems(app)
        assertTrue(ResidentDailyPolicy.setMaxAgendaItems(app, 0))
        val server = MockWebServer()
        server.start()
        val selectionPrefs = app.getSharedPreferences("lulu_scoped_model_selections_v1", 0)
        val selectedKeys = listOf("archive_${ResidentDailyDecision.SCOPE}",
            "archive_${ScopedModelSelections.RESIDENT_SOCIAL}")
        val previousSelections = selectedKeys.associateWith { selectionPrefs.getString(it, null) }
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "resident-window-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            ScopedModelSelections.select(ScopedModelSelections.RESIDENT_SOCIAL, archive.id)
            val sleepingMail = ResidentSocialMailbox.send(companion.characterId, a, "今天想去看花吗？")
            val originalSource = ResidentSocialMailbox.evidenceId(sleepingMail, a)
            val question = "庭院新开的花是什么颜色？"
            val ownPost = "今天想看看庭院的新花"
            server.enqueue(answer(JSONObject().put("agenda", JSONArray())
                .put("lunch", "home").put("evening", "home").put("thought", "想看看庭院的花")
                .put("curiosity", JSONObject().put("topic", "庭院的花")
                    .put("question", question).put("why", "朋友提起了庭院的花")
                    .put("nextStep", "去庭院观察").put("sourceEvidenceId", originalSource)).toString()))
            server.enqueue(answer(JSONObject().put("steps", JSONArray()
                .put(JSONObject().put("tool", "send_character_message").put("args", JSONObject()
                    .put("targetCharacterId", b).put("text", "我晚点去庭院找你")))
                .put(JSONObject().put("tool", "publish_moment").put("args", JSONObject()
                    .put("text", ownPost)))).toString()))
            assertFalse(ResidentDailyDecision.runSocialWake(app, a, ResidentSocialMailbox.evidenceId(sleepingMail, a)))
            assertEquals(0, server.requestCount)
            assertTrue(ResidentDailyDecision.runOnce(app, first))
            assertTrue(CompanionOnlineStore.residentIsAwake(app, a))
            assertEquals(0, ResidentDailyPolicy.remainingAgendaSlots(app, a))
            assertFalse(ResidentDailyDecision.runSocialWake(app, a, ResidentSocialMailbox.evidenceId(sleepingMail, a)))
            CompanionOnlineStore.openResidentWindow(app, b, Instant.now())
            val mail = ResidentSocialMailbox.send(b, a, "庭院有朵新开的花，要来看看吗？")
            val cue = ResidentSocialMailbox.evidenceId(mail, a)
            assertTrue(ResidentDailyDecision.runSocialWake(app, a, cue))
            assertFalse(ResidentDailyDecision.runSocialWake(app, a, cue))
            assertEquals(2, server.requestCount)
            assertEquals(0, ResidentDailyPolicy.remainingAgendaSlots(app, a))
            assertTrue(ResidentSocialMailbox.pendingIncoming(b).any {
                it.fromId == a && it.content == "我晚点去庭院找你"
            })
            assertTrue(CharacterEverydaySocialContext.render(a).contains("是否已读与对方近况未知"))
            val requests = (1..2).map { server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8() }
            assertTrue(requests[0].contains(originalSource))
            assertTrue(requests[1].contains(question))
            assertTrue(CharacterCuriosityRuntime.briefContext(a).contains(question))
            val post = MomentsStore.posts.value.single { it.authorCharacterId == a && it.content == ownPost }
            assertTrue(CharacterPhoneInbox.unreadMoments(b).any { it.id == post.id })
            assertTrue(SharedExperienceTimeline.eventsByIds(b, listOf("moment-${post.id}-$b")).isEmpty())
            SharedExperienceTimeline.deleteEvent(originalSource)
            assertFalse(CharacterCuriosityRuntime.briefContext(a).contains(question))
        } finally {
            ResidentDailyPolicy.setMaxAgendaItems(app, previousLimit)
            val restore = selectionPrefs.edit()
            previousSelections.forEach { (key, value) ->
                if (value == null) restore.remove(key) else restore.putString(key, value)
            }
            restore.commit()
            server.shutdown()
        }
    }

    private fun answer(json: String): MockResponse = MockResponse().setBody(
        JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
            JSONObject().put("content", json)))).toString())

    @Test(timeout = 60_000) fun savedAgendaReplayUsesOriginalSlotAndNeverResurrectsCancelledPlan() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val chosenAt = java.time.LocalDate.now().plusDays(1).atTime(8, 5)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val replayAt = chosenAt.plusSeconds(2 * 3600L)
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "原时刻恢复居民${UUID.randomUUID().toString().take(5)}",
            identity = "喜欢记录花草", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = chosenAt.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, chosenAt)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val post = "原时刻的日程${UUID.randomUUID()}"
        val agenda = JSONArray().put(JSONObject().put("at", "09:00")
            .put("title", "记录庭院晨光").put("intent", "想保留今天晨光的颜色")
            .put("activityAction", "publish_moment")
            .put("activityArgs", JSONObject().put("text", post)))
        val proposal = JSONObject().put("agenda", agenda)
        val first = ResidentDailyDecision.saveAgenda(app, native, proposal, chosenAt)
        assertEquals(1, first.size)
        val original = first.single()
        assertEquals("planned", original.status)

        // Process restarts after 09:00: reuse the exact original row, rather
        // than treating the original HH:mm as a new request or a rejection.
        val replay = ResidentDailyDecision.saveAgenda(app, native, proposal,
            replayAt, decisionAt = chosenAt)
        assertEquals(original.id, replay.single().id)
        assertEquals(1, RoleDayScheduleStore.plans(app, actor).count {
            it.originEvidenceId == original.originEvidenceId &&
                it.activityAction == "publish_moment" &&
                JSONObject(it.activityArgs).optString("text") == post
        })
        val rejectedId = "native-daily-${native.id}-${ResidentDailyDecision.date(chosenAt)}-agenda-rejected-0"
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(rejectedId)).isEmpty())

        // A later owner cancellation is authoritative. Replaying the old
        // model answer must not schedule the cancelled action again.
        assertTrue(RoleDayScheduleStore.cancel(app, actor, original.id,
            "本人取消了旧计划", replayAt))
        val afterCancel = ResidentDailyDecision.saveAgenda(app, native, proposal,
            replayAt, decisionAt = chosenAt)
        assertEquals(original.id, afterCancel.single().id)
        assertEquals("cancelled", afterCancel.single().status)
        assertEquals(1, RoleDayScheduleStore.plans(app, actor).count { it.id == original.id })
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(rejectedId)).isEmpty())

        // A different resident whose same valid 09:00 choice was never saved
        // before the crash must NOT receive a late 10:05 post/alarm.
        val interrupted = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "未落库的旧日程${UUID.randomUUID().toString().take(5)}",
            identity = "喜欢清晨散步", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = chosenAt.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, chosenAt)
        val interruptedActor = ResidentCharacterBridge.characterId(interrupted.id)
        assertTrue(ResidentDailyDecision.saveAgenda(app, interrupted, proposal,
            replayAt, decisionAt = chosenAt).isEmpty())
        assertTrue(RoleDayScheduleStore.plans(app, interruptedActor).none {
            it.originEvidenceId == "native-daily-${interrupted.id}-${ResidentDailyDecision.date(chosenAt)}"
        })
        val interruptedRejected = "native-daily-${interrupted.id}-${ResidentDailyDecision.date(chosenAt)}-agenda-rejected-0"
        assertTrue(SharedExperienceTimeline.eventsByIds(interruptedActor,
            listOf(interruptedRejected)).any { it.content.contains("已过去") })
    }

    @Test(timeout = 60_000) fun rejectedLiveAgendaIsNotReportedAsFinishedOrRetriedForMoney() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = java.time.LocalDate.now().plusDays(1).atTime(8, 5)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "排程拒绝居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        val agenda = JSONArray().put(JSONObject().put("at", "14:00")
            .put("title", "联系未认识的人").put("intent", "想主动认识新朋友")
            .put("activityAction", "send_character_message")
            .put("activityArgs", JSONObject().put("targetCharacterId", "resident:unknown")
                .put("text", "你好，我想聊聊")))
        val decision = JSONObject().put("lunch", "home")
            .put("evening", "courtyard").put("agenda", agenda)
        assertNull(ResidentDailyDecision.dayContractError(decision, now))
        val server = MockWebServer()
        server.enqueue(answer(decision.toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "agenda-rejection-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            val day = ResidentDailyDecision.date(now)
            val prefs = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            assertEquals("finished_with_agenda_rejections",
                prefs.getString("phase:${native.id}:$day", ""))
            assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, native.id, now))
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(1, server.requestCount)
            val actor = ResidentCharacterBridge.characterId(native.id)
            val rejectedId = "native-daily-${native.id}-$day-agenda-rejected-0"
            assertEquals(1, SharedExperienceTimeline.eventsByIds(actor,
                listOf(rejectedId)).count { it.source == "resident-agenda-rejected" })
            assertTrue(RoleDayScheduleStore.plans(app, actor).none {
                it.originEvidenceId == "native-daily-${native.id}-$day"
            })
            assertTrue(ResidentDailyDecision.historicalAttempts(app, native.id,
                now.plusSeconds(86_400)).any {
                it.phase == "finished_with_agenda_rejections" &&
                    it.error.contains("未排入")
            })
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun rejectedLiveAgendaItemsKeepSeparateRoleOwnedReceiptsAcrossReplayAndWithdrawal() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        ResidentSocialMailbox.initialize(app)
        val at = java.time.LocalDate.now().plusDays(1).atTime(8, 5)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "权限变化居民${UUID.randomUUID().toString().take(6)}",
            identity = "园艺爱好者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = at.minusSeconds(3600)))
        val other = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "旁观居民${UUID.randomUUID().toString().take(6)}",
            identity = "图书管理员", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = at.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, at)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val bystander = ResidentCharacterBridge.characterId(other.id)
        fun row(title: String, tool: String, args: JSONObject) = JSONObject()
            .put("at", "14:00").put("title", title)
            .put("intent", "我自己决定要做这件事")
            .put("activityAction", tool).put("activityArgs", args)
        // Structurally valid choices, but the live authority now rejects
        // a stranger and a group this resident never joined. The third
        // independent agenda item must still be saved.
        val proposal = JSONObject().put("lunch", "home").put("evening", "courtyard")
            .put("agenda", JSONArray()
                .put(row("联系陌生角色", "send_character_message",
                    JSONObject().put("targetCharacterId", "resident:unknown")
                        .put("text", "想见面聊聊")))
                .put(row("在未加入的群里发言", "send_group_message",
                    JSONObject().put("groupId", "group:unknown")
                        .put("text", "今天我来啦")))
                .put(row("记录自己的庭院", "publish_moment",
                    JSONObject().put("text", "今天庭院里开花了"))))
        assertNull(ResidentDailyDecision.dayContractError(proposal, at))
        val saved = ResidentDailyDecision.saveAgenda(app, native, proposal, at)
        assertEquals(1, saved.size)
        assertEquals("publish_moment", saved.single().activityAction)
        val prefix = "native-daily-${native.id}-${ResidentDailyDecision.date(at)}"
        val ids = listOf("$prefix-agenda-rejected-0", "$prefix-agenda-rejected-1")
        val rejected = SharedExperienceTimeline.eventsByIds(actor, ids)
        assertEquals(2, rejected.size)
        assertTrue(rejected.any { it.content.contains("联系权限") })
        assertTrue(rejected.any { it.content.contains("群成员") })
        assertTrue(rejected.all { it.source == "resident-agenda-rejected" &&
            it.evidenceKind == EventEvidenceKind.Observation &&
            it.taskId == prefix })
        assertTrue(SharedExperienceTimeline.eventsByIds(bystander, ids).isEmpty())
        // The already existing daily decision card must explain which
        // planned items were rejected without inventing an executed action.
        SharedExperienceTimeline.record(prefix, actor, "原住民·每日自我安排",
            native.name, "本人已经选择今天的安排，计划不等于执行", at,
            triggerExtraction = false, source = "resident-daily",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        val anchor = SharedExperienceTimeline.eventsByIds(actor, listOf(prefix)).single()
        val trace = CharacterCausalTrace.inspect(app, actor, anchor,
            SharedExperienceTimeline.all(actor), JSONObject())
        assertEquals(ids.toSet(), trace.filter { it.title.contains("日程未排入") }
            .map { it.evidenceId }.toSet())
        assertFalse(trace.any { it.title.contains("执行器确认成功") })
        assertTrue(CharacterCausalTrace.inspect(app, bystander, anchor,
            SharedExperienceTimeline.all(actor) + SharedExperienceTimeline.all(bystander),
            JSONObject()).isEmpty())
        val revisions = rejected.associate { it.id to it.revision }
        // Re-enter after process interruption: same item IDs and no
        // rewritten failure history, even if the same decision is replayed.
        ResidentDailyDecision.saveAgenda(app, native, proposal, at)
        assertEquals(revisions, SharedExperienceTimeline.eventsByIds(actor, ids)
            .associate { it.id to it.revision })
        assertEquals(1, RoleDayScheduleStore.plans(app, actor).count {
            it.activityAction == "publish_moment" &&
                JSONObject(it.activityArgs).optString("text") == "今天庭院里开花了"
        })
        SharedExperienceTimeline.deleteEvent(ids[0])
        ResidentDailyDecision.saveAgenda(app, native, proposal, at)
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(ids[0])).isEmpty())
        assertEquals(1, SharedExperienceTimeline.eventsByIds(actor, listOf(ids[1])).size)
        val afterWithdrawal = CharacterCausalTrace.inspect(app, actor, anchor,
            SharedExperienceTimeline.all(actor), JSONObject())
        assertFalse(afterWithdrawal.any { it.evidenceId == ids[0] })
        assertTrue(afterWithdrawal.any { it.evidenceId == ids[1] })
    }

    @Test(timeout = 60_000)
    fun rejectedAgendaNeverBecomesExecutableAfterContactRestoredOrReceiptWithdrawn() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        ResidentSocialMailbox.initialize(app)
        val at = java.time.LocalDate.now().plusDays(1).atTime(8, 5)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        fun resident(label: String) = DigitalWorldExpansionStore.registerResident(
            DigitalWorldResident(name = "$label-${UUID.randomUUID()}",
                identity = "庭院居民",
                homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
                createdAt = at.minusSeconds(3600)))
        val actorNative = resident("旧决定")
        val peerNative = resident("后来到场")
        ResidentCharacterBridge.sync(app, at)
        val actor = ResidentCharacterBridge.characterId(actorNative.id)
        val peer = ResidentCharacterBridge.characterId(peerNative.id)
        assertNotNull(DigitalWorldExpansionStore.moveResident(
            actorNative.id, DigitalWorldPublicPlaces.COURTYARD, at))
        assertFalse(ResidentSocialMailbox.canContact(actor, peer))

        fun row(action: String, title: String, args: JSONObject) = JSONObject()
            .put("at", "14:00").put("title", title)
            .put("intent", "这是本人真正想安排的活动")
            .put("activityAction", action).put("activityArgs", args)
        val original = JSONObject().put("agenda", JSONArray()
            .put(row("send_character_message", "下午给新认识的人写信",
                JSONObject().put("targetCharacterId", peer)
                    .put("text", "你好，想一起聊聊吗")))
            .put(row("publish_moment", "下午记录庭院变化",
                JSONObject().put("text", "庭院里的新发现"))))
        val prefix = "native-daily-${actorNative.id}-${ResidentDailyDecision.date(at)}"
        val rejectionId = "$prefix-agenda-rejected-0"
        val initial = ResidentDailyDecision.saveAgenda(app, actorNative, original, at)
        assertEquals(1, initial.size)
        val rejection = SharedExperienceTimeline.eventsByIds(actor, listOf(rejectionId)).single()
        assertEquals(1L, rejection.revision)
        assertTrue(rejection.content.contains("联系权限"))

        // The first answer has already settled this row as rejected. A later
        // real encounter cannot silently reinterpret that old paid decision.
        assertNotNull(DigitalWorldExpansionStore.moveResident(
            peerNative.id, DigitalWorldPublicPlaces.COURTYARD, at.plusSeconds(30)))
        assertTrue(ResidentSocialMailbox.canContact(actor, peer))
        val replay = ResidentDailyDecision.saveAgenda(
            app, actorNative, original, at.plusSeconds(60), at)
        assertEquals(listOf(initial.single().id), replay.map { it.id })
        assertEquals(1L, SharedExperienceTimeline.eventsByIds(actor,
            listOf(rejectionId)).single().revision)
        assertFalse(RoleDayScheduleStore.plans(app, actor).any {
            it.originEvidenceId == prefix && it.activityAction == "send_character_message"
        })

        // Withdrawal hides the visible receipt; its canonical tombstone still
        // prevents a later replay from making the rejected action real.
        SharedExperienceTimeline.deleteEvent(rejectionId)
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(rejectionId)).isEmpty())
        assertTrue(SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(rejectionId))
        ResidentDailyDecision.saveAgenda(app, actorNative, original, at.plusSeconds(120), at)
        assertFalse(RoleDayScheduleStore.plans(app, actor).any {
            it.originEvidenceId == prefix && it.activityAction == "send_character_message"
        })

        // A NEW decision with its own date/source may independently choose
        // the same action, now that the people actually can contact each other.
        val tomorrow = at.plusSeconds(86_400)
        val fresh = ResidentDailyDecision.saveAgenda(app, actorNative,
            JSONObject().put("agenda", JSONArray().put(
                row("send_character_message", "新一天主动联系朋友",
                    JSONObject().put("targetCharacterId", peer)
                        .put("text", "今天有空一起聊聊吗")))), tomorrow)
        assertEquals(1, fresh.size)
        assertEquals("send_character_message", fresh.single().activityAction)
    }

    @Test fun nestedResidentChoicesMustBeStructurallyValidBeforeAnySideEffect() {
        val at = java.time.LocalDate.now().atTime(8, 0)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val valid = JSONObject().put("lunch", "home").put("evening", "courtyard")
        assertTrue(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("message", "我想约你聊聊"), at)
            .orEmpty().contains("messageTo"))
        assertTrue(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("messageTo", "resident:friend"), at)
            .orEmpty().contains("message"))
        assertTrue(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("post", JSONArray()), at)
            .orEmpty().contains("post"))
        assertTrue(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("message", JSONObject.NULL), at)
            .orEmpty().contains("message"))
        assertNull(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("messageTo", "resident:friend")
                .put("message", "有空聊聊吗"), at))
        val brokenAgenda = JSONObject().put("at", "11:00")
            .put("title", "记下今天的花").put("intent", "想记录生活")
            .put("activityAction", "publish_moment")
            .put("activityArgs", "not-an-object")
        assertTrue(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("agenda", JSONArray().put(brokenAgenda)), at)
            .orEmpty().contains("activityArgs"))
        val overLimit = JSONArray()
        repeat(9) { index ->
            overLimit.put(JSONObject().put("at", "12:00")
                .put("title", "活动${index}").put("intent", "今天自己想做")
                .put("activityAction", "publish_moment")
                .put("activityArgs", JSONObject().put("text", "第${index}条")))
        }
        assertTrue(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("agenda", overLimit), at)
            .orEmpty().contains("最多"))
        val malformedStep = JSONArray().put(JSONObject().put("tool", "publish_moment")
            .put("args", "not-an-object"))
        assertTrue(ResidentDailyDecision.dueContractError(
            JSONObject().put("choice", "cancel").put("steps", malformedStep), at)
            .orEmpty().contains("args"))
        val wrongDependency = JSONArray().put(JSONObject().put("tool", "publish_moment")
            .put("args", JSONObject().put("text", "只做结构验证"))
            .put("requiresPreviousSuccess", "false"))
        assertTrue(ResidentDailyDecision.dueContractError(
            JSONObject().put("choice", "cancel").put("steps", wrongDependency), at)
            .orEmpty().contains("布尔"))
        val missingPostText = JSONArray().put(JSONObject().put("tool", "publish_moment")
            .put("args", JSONObject()))
        assertTrue(ResidentDailyDecision.dueContractError(
            JSONObject().put("choice", "cancel").put("steps", missingPostText), at)
            .orEmpty().contains("text"))
        val missingRecipient = JSONArray().put(JSONObject().put("tool", "send_character_message")
            .put("args", JSONObject().put("text", "想聊聊天")))
        assertTrue(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("steps", missingRecipient), at)
            .orEmpty().contains("targetCharacterId"))
        assertNull(ResidentDailyDecision.dayContractError(
            JSONObject(valid.toString()).put("agenda", JSONArray()
                .put(JSONObject().put("at", "11:00")
                    .put("title", "记下今天的花").put("intent", "想记录生活")
                    .put("activityAction", "publish_moment")
                    .put("activityArgs", JSONObject().put("text", "今天的花")))), at))
    }

    @Test(timeout = 60_000) fun incompleteDirectMessageIsRepairedBySameResidentBeforeAnySend() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        ResidentSocialMailbox.initialize(app)
        // The actual mailbox executor timestamps delivery with Instant.now().
        // A synthetic future 08:00 birth on UTC CI would make the real letter
        // predate both participants, so its timeline receipt was correctly absent.
        val now = java.time.Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "私信补正居民${UUID.randomUUID().toString().take(6)}",
            identity = "喜欢与熟人通信", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val friend = MigratedDomainStores.characters.create(
            "私信对象${UUID.randomUUID().toString().take(6)}")
        DigitalLifeProfileStore.registerNewLife(friend.characterId, friend.displayName,
            "数字生命", now.minusSeconds(3600))
        // Both actually meet in the courtyard before either may send a DM.
        assertNotNull(DigitalWorldExpansionStore.moveResident(native.id,
            DigitalWorldPublicPlaces.COURTYARD, now))
        assertTrue(DigitalWorldStore.performAction(friend.characterId, "visit_public_place",
            JSONObject().put("locationCode", DigitalWorldPublicPlaces.COURTYARD)).success)
        assertTrue(ResidentSocialMailbox.canContact(friend.characterId, actor))
        assertNotNull(ResidentSocialMailbox.send(friend.characterId, actor, "你今天想聊什么？", at = now))
        assertTrue(ResidentSocialMailbox.canContact(actor, friend.characterId))
        val greeting = "我想跟你聊聊今天的花${UUID.randomUUID()}"
        fun choice(to: String?) = JSONObject().put("lunch", "home")
            .put("evening", "courtyard").put("message", greeting).apply {
                if (to != null) put("messageTo", to)
            }
        val server = MockWebServer()
        server.enqueue(answer(choice(null).toString()))
        server.enqueue(answer(choice(friend.characterId).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "direct-repair-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
            assertEquals(1, ResidentSocialMailbox.historyForInspection(friend.characterId)
                .count { it.fromId == actor && it.content == greeting })
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
            assertEquals(1, ResidentSocialMailbox.historyForInspection(friend.characterId)
                .count { it.fromId == actor && it.content == greeting })
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            assertTrue(p.getString("invalid-reason:${native.id}:${ResidentDailyDecision.date(now)}", "")
                .orEmpty().contains("messageTo"))
            assertEquals("finished", p.getString(
                "phase:${native.id}:${ResidentDailyDecision.date(now)}", ""))
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun malformedNestedDailyAgendaIsRepairedInsteadOfSilentlyDropped() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = java.time.LocalDate.now().atTime(8, 0)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "日程字段补正居民${UUID.randomUUID().toString().take(5)}",
            identity = "喜欢记录花草", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        val content = "日程补正后计划分享${UUID.randomUUID()}"
        fun decision(args: Any) = JSONObject().put("lunch", "home")
            .put("evening", "courtyard").put("agenda", JSONArray().put(
                JSONObject().put("at", "11:00")
                    .put("title", "分享花草观察").put("intent", "想记住今天的花")
                    .put("activityAction", "publish_moment")
                    .put("activityArgs", args)))
        val server = MockWebServer()
        server.enqueue(answer(decision("wrong-type").toString()))
        server.enqueue(answer(decision(JSONObject().put("text", content)).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "nested-agenda-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
            val actor = ResidentCharacterBridge.characterId(native.id)
            val saved = RoleDayScheduleStore.plans(app, actor)
                .filter { it.activityAction == "publish_moment" &&
                    JSONObject(it.activityArgs).optString("text") == content }
            assertEquals(1, saved.size)
            assertEquals("planned", saved.single().status)
            val decisionId = "native-daily-${native.id}-${ResidentDailyDecision.date(now)}"
            assertEquals(decisionId, saved.single().originEvidenceId)
            assertEquals(1L, saved.single().originEvidenceRevision)
            val decisionEvent = SharedExperienceTimeline.eventsByIds(actor, listOf(decisionId)).single()
            val scheduleTrace = CharacterCausalTrace.inspect(app, actor, decisionEvent,
                SharedExperienceTimeline.all(actor), JSONObject())
            assertTrue(scheduleTrace.any { it.title.contains("已排入日程") &&
                it.detail.contains("分享花草观察") })
            assertFalse(scheduleTrace.any { it.title.contains("日程执行有回执") })
            assertEquals(0, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == content })
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            val day = ResidentDailyDecision.date(now)
            assertTrue(p.getString("invalid:${native.id}:$day", "")
                .orEmpty().contains("wrong-type"))
            assertEquals("finished", p.getString("phase:${native.id}:$day", ""))
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun twiceMalformedNestedDailyAgendaNeverSchedulesOrBuysThirdReply() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = java.time.LocalDate.now().atTime(8, 0)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "无效日程保护居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院访客", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        fun invalid(value: String) = JSONObject().put("lunch", "home")
            .put("evening", "courtyard").put("agenda", JSONArray().put(
                JSONObject().put("at", "11:00").put("title", "想发一条动态")
                    .put("intent", "记录今日见闻").put("activityAction", "publish_moment")
                    .put("activityArgs", value)))
        val server = MockWebServer()
        server.enqueue(answer(invalid("broken-first").toString()))
        server.enqueue(answer(invalid("broken-again").toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "nested-twice-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
            val actor = ResidentCharacterBridge.characterId(native.id)
            assertTrue(RoleDayScheduleStore.plans(app, actor).none {
                it.title == "想发一条动态" })
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            val day = ResidentDailyDecision.date(now)
            assertEquals("invalid_output", p.getString("phase:${native.id}:$day", ""))
            assertFalse(p.contains("decision:${native.id}:$day"))
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun malformedNestedDueStepGetsBoundedRepairAndOneReceipt() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "到点字段补正居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院观察者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享庭院的花",
            "想记录真实见闻", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "原计划不应被执行"))
        val content = "修正后的独立动态${UUID.randomUUID()}"
        val first = JSONObject().put("choice", "cancel")
            .put("reason", "今天不执行原计划")
            .put("steps", JSONArray().put(JSONObject()
                .put("tool", "publish_moment").put("args", "broken-args")))
        val corrected = JSONObject().put("choice", "cancel")
            .put("reason", "今天不执行原计划")
            .put("steps", JSONArray().put(JSONObject()
                .put("tool", "publish_moment")
                .put("args", JSONObject().put("text", content))))
        val server = MockWebServer()
        server.enqueue(answer(first.toString()))
        server.enqueue(answer(corrected.toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "nested-due-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
            assertEquals("cancelled",
                RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }.status)
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == content })
            assertFalse(MomentsStore.posts.value.any {
                it.authorCharacterId == actor && it.content == "原计划不应被执行" })
            val key = "execute:${plan.id}:${plan.dueAt}"
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            assertTrue(p.getString("due-invalid:$key", "")
                .orEmpty().contains("broken-args"))
            assertEquals("finished", p.getString("due-phase:$key", ""))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun malformedDueDecisionIsCorrectedBySameResidentBeforeAnyEffect() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "补正到点居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院观察者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val text = "补正后本人选择分享-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "整理庭院笔记", "自己想记录",
            now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "旧活动未被执行"))
        val repaired = JSONObject().put("choice", "cancel").put("reason", "今天先不整理")
            .put("steps", JSONArray().put(JSONObject().put("tool", "publish_moment")
                .put("args", JSONObject().put("text", text))))
        val server = MockWebServer()
        server.enqueue(answer(JSONObject().put("choice", "reschedule")
            .put("dueAt", "not-an-ISO-time").put("reason", "我想改期").toString()))
        server.enqueue(answer(repaired.toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "repair-due-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
            assertEquals("cancelled",
                RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }.status)
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == text
            })
            val key = "execute:${plan.id}:${plan.dueAt}"
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            assertTrue(p.getString("due-invalid:$key", "").orEmpty().contains("not-an-ISO-time"))
            assertEquals("finished", p.getString("due-phase:$key", ""))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun secondMalformedDueResponseStopsWithoutChargingAgainOrExecuting() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "无效结构居民${UUID.randomUUID().toString().take(5)}",
            identity = "园艺爱好者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val plan = RoleDayScheduleStore.arrange(app, actor, "观察花草", "自己想看看",
            now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "绝不能自动发送"))
        val server = MockWebServer()
        server.enqueue(answer("not-json"))
        server.enqueue(answer(JSONObject().put("choice", "reschedule")
            .put("dueAt", "still-invalid").toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "repair-fail-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
            val key = "execute:${plan.id}:${plan.dueAt}"
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            assertEquals("invalid_output", p.getString("due-phase:$key", ""))
            assertFalse(p.contains("due-decision:$key"))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
            assertEquals("planned",
                RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }.status)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun dailyMalformedOutputGetsOneBoundedRepairAndPersistsOriginal() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "补正日程居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        val server = MockWebServer()
        server.enqueue(answer(JSONObject().put("lunch", "unknown-place")
            .put("evening", "home").put("agenda", JSONArray()).toString()))
        server.enqueue(answer(JSONObject().put("lunch", "cafe")
            .put("evening", "home").put("agenda", JSONArray())
            .put("thought", "我今天想去咖啡馆坐坐").toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "repair-day-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
            assertEquals("cafe", ResidentDailyDecision.planFor(app, native.id, now)?.optString("lunch"))
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            assertTrue(p.getString("invalid:${native.id}:${ResidentDailyDecision.date(now)}", "")
                .orEmpty().contains("unknown-place"))
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun explicitDueHttpRejectionRetriesOnlyAfterConnectionChanges() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "拒绝请求居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val originalText = "不得擅自发布-${UUID.randomUUID()}"
        val sideText = "修复连接后独立分享-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "整理花草", "今天想记笔记",
            now.minusSeconds(120), now.minusSeconds(600), activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", originalText))
        val rejectedServer = MockWebServer()
        rejectedServer.enqueue(MockResponse().setResponseCode(401)
            .setBody("""{"error":{"message":"unauthorized"}}"""))
        rejectedServer.start()
        val repairedServer = MockWebServer()
        repairedServer.enqueue(answer(JSONObject().put("choice", "cancel")
            .put("reason", "暂时不整理").put("steps", JSONArray()
                .put(JSONObject().put("tool", "publish_moment")
                    .put("args", JSONObject().put("text", sideText)))).toString()))
        repairedServer.start()
        try {
            fun select(server: MockWebServer): String {
                val config = LuluAiServices.connectionStore.saveConfiguration(null,
                    "rejected-due-${UUID.randomUUID()}", server.url("/").toString(), "test")
                val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
                ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
                return archive.id
            }
            select(rejectedServer)
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            val key = "execute:${plan.id}:${plan.dueAt}"
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            assertEquals("definite_rejected", p.getString("due-phase:$key", ""))
            assertFalse(ResidentDailyDecision.hasSafeDueRequestToRetry(app, plan))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(1, rejectedServer.requestCount)
            assertFalse(MomentsStore.posts.value.any {
                it.authorCharacterId == actor && it.content == originalText })
            select(repairedServer)
            assertTrue(ResidentDailyDecision.hasSafeDueRequestToRetry(app, plan))
            assertTrue(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals("cancelled",
                RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }.status)
            assertEquals(1, repairedServer.requestCount)
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == sideText })
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(1, repairedServer.requestCount)
        } finally {
            rejectedServer.shutdown()
            repairedServer.shutdown()
        }
    }

    @Test(timeout = 60_000) fun dailyHttpRejectionRecoversOnceWithoutRebuyingOldRequest() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "每日请求居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        val oldServer = MockWebServer()
        oldServer.enqueue(MockResponse().setResponseCode(413)
            .setBody("request too large"))
        oldServer.start()
        val newServer = MockWebServer()
        newServer.enqueue(answer(JSONObject().put("lunch", "home")
            .put("evening", "cafe").put("agenda", JSONArray()).put("steps", JSONArray())
            .put("post", "修复配置后的日记-${UUID.randomUUID()}").toString()))
        newServer.start()
        try {
            fun select(server: MockWebServer) {
                val config = LuluAiServices.connectionStore.saveConfiguration(null,
                    "rejected-day-${UUID.randomUUID()}", server.url("/").toString(), "test")
                val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
                ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            }
            select(oldServer)
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            val phase = "phase:${native.id}:${ResidentDailyDecision.date(now)}"
            assertEquals("definite_rejected", p.getString(phase, ""))
            assertFalse(ResidentDailyDecision.hasSafeDayRequestToRetry(app, native.id, now))
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(1, oldServer.requestCount)
            select(newServer)
            assertTrue(ResidentDailyDecision.hasSafeDayRequestToRetry(app, native.id, now))
            assertTrue(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals("finished", p.getString(phase, ""))
            assertEquals(1, newServer.requestCount)
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(1, newServer.requestCount)
        } finally {
            oldServer.shutdown()
            newServer.shutdown()
        }
    }

    @Test(timeout = 60_000) fun unknownChargeHttpFailureNeverRetriesAfterConnectionChange() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "未知结果居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val plan = RoleDayScheduleStore.arrange(app, actor, "去庭院散步", "想看看花",
            now.minusSeconds(120), now.minusSeconds(600), activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "绝不能盲目发布"))
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(502).setBody("gateway failure"))
        server.start()
        val alternate = MockWebServer()
        alternate.start()
        try {
            fun select(target: MockWebServer) {
                val config = LuluAiServices.connectionStore.saveConfiguration(null,
                    "uncertain-due-${UUID.randomUUID()}", target.url("/").toString(), "test")
                val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
                ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            }
            select(server)
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            val key = "execute:${plan.id}:${plan.dueAt}"
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
                android.content.Context.MODE_PRIVATE)
            assertEquals("uncertain", p.getString("due-phase:$key", ""))
            select(alternate)
            assertFalse(ResidentDailyDecision.hasSafeDueRequestToRetry(app, plan))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(0, alternate.requestCount)
            assertFalse(MomentsStore.posts.value.any {
                it.authorCharacterId == actor && it.content == "绝不能盲目发布" })
        } finally {
            server.shutdown()
            alternate.shutdown()
        }
    }

    @Test(timeout = 60_000) fun explicitUnknownDailyRetryBuysOneNewDecisionAndPreservesOldFailure() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "恢复规划${UUID.randomUUID()}", identity = "庭院访客",
            homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD, createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        val day = ResidentDailyDecision.date(now)
        p.edit().putString("attempt:${native.id}", day)
            .putString("phase:${native.id}:$day", "uncertain")
            .putString("last-error:${native.id}:$day", "旧请求超时，收费未知").commit()
        val expected = ResidentDailyDecision.dayRecovery(app, native.id, now)!!
        val answer = JSONObject().put("lunch", "home").put("evening", "home")
            .put("agenda", JSONArray()).put("steps", JSONArray())
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(
            JSONObject().put("message", JSONObject().put("content", answer.toString())))).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "manual-daily-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.retryDayDecision(app, native.id, expected) { now })
            assertEquals(1, server.requestCount)
            assertFalse(ResidentDailyDecision.retryDayDecision(app, native.id, expected) { now })
            assertEquals(1, server.requestCount)
            assertNull(ResidentDailyDecision.dayRecovery(app, native.id, now))
            assertTrue(p.getString("manual-retry-history:${native.id}:$day:0", "")!!.contains("旧请求超时"))
        } finally { server.shutdown() }
    }


    @Test(timeout = 60_000) fun explicitOverdueRetryReconsidersNowAndRejectsOldConfirmation() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "恢复活动${UUID.randomUUID()}", identity = "庭院访客",
            homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD, createdAt = now.minusSeconds(172800)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val plan = RoleDayScheduleStore.arrange(app, actor, "昨天想做的活动", "自己的打算",
            now.minusSeconds(86400), now.minusSeconds(172800), activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "旧动态不能自动补发"))
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        val key = "execute:${plan.id}:${plan.dueAt}"
        p.edit().putBoolean(key, true).putString("due-phase:$key", "uncertain")
            .putString("due-last-error:$key", "昨天的请求结果未知").commit()
        val expected = ResidentDailyDecision.dueRecovery(app, plan)!!
        val answer = JSONObject().put("choice", "cancel").put("reason", "现在已经不想做")
            .put("steps", JSONArray())
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(
            JSONObject().put("message", JSONObject().put("content", answer.toString())))).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "manual-due-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertTrue(ResidentDailyDecision.retryDueDecision(app, expected) { now })
            assertEquals(1, server.requestCount)
            assertEquals("cancelled", RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }.status)
            assertFalse(ResidentDailyDecision.retryDueDecision(app, expected) { now })
            assertEquals(1, server.requestCount)
            assertFalse(MomentsStore.posts.value.any { it.authorCharacterId == actor && it.content == "旧动态不能自动补发" })
            assertTrue(p.getString("due-manual-history:$key:0", "")!!.contains("昨天的请求结果未知"))
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun completedPrimaryCannotHideFailedSideStepOrReplayItForever() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "副步失败居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val primary = "主动态只发一次-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享庭院观察",
            "我想分享真实见闻", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", primary))
        val key = "execute:${plan.id}:${plan.dueAt}"
        // A legacy saved choice can contain a step rejected by the live
        // executor. Primary success must not falsely finish that choice.
        val choice = JSONObject().put("choice", "execute").put("reason", "想分享")
            .put("args", JSONObject().put("text", primary))
            .put("steps", JSONArray().put(JSONObject().put("tool", "publish_moment")
                .put("args", JSONObject().put("text", ""))))
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        assertTrue(p.edit().putBoolean(key, true)
            .putString("due-decision:$key", choice.toString())
            .putString("due-phase:$key", "decided").commit())
        assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
        assertEquals("completed", RoleDayScheduleStore.plans(app, actor)
            .single { it.id == plan.id }.status)
        assertEquals("partial_side_steps", p.getString("due-phase:$key", ""))
        assertTrue(ResidentDailyDecision.hasSavedDueToResume(app, plan))
        assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
        assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
        val snapshot = ResidentDailyDecision.savedDueRecovery(app, plan)
        assertNotNull(snapshot)
        assertFalse(ResidentDailyDecision.resumeSavedDueDecision(app, snapshot!!) { now })
        assertNull(ResidentDailyDecision.savedDueRecovery(app, plan))
        assertFalse(ResidentDailyDecision.resumeSavedDueDecision(app, snapshot) { now })
        assertEquals(1, MomentsStore.posts.value.count {
            it.authorCharacterId == actor && it.content == primary
        })
    }

    @Test(timeout = 60_000) fun savedDueManualReplayOnlyRunsMissingSideActionAndRejectsStaleVersion() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "续接居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val primary = "已完成的主动态-${UUID.randomUUID()}"
        val extra = "待续接的副动态-${UUID.randomUUID()}"
        // The original appointment was two days ago. Recovery must still be
        // visible and safe instead of disappearing from today's UI.
        val plan = RoleDayScheduleStore.arrange(app, actor, "记录生活",
            "记录真实见闻", now.minusSeconds(172800), now.minusSeconds(259200),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", primary))
        val receipt = JSONObject(ToolRouter.execute(app, actor, "publish_moment",
            JSONObject().put("text", primary).put("planId", plan.id),
            requestId = "resident-plan-${plan.id}-${plan.dueAt.epochSecond}",
            autonomousLifeTurn = true, expectedPlanDueAt = plan.dueAt))
        assertTrue(receipt.optBoolean("success"))
        val key = "execute:${plan.id}:${plan.dueAt}"
        val choice = JSONObject().put("choice", "execute").put("reason", "继续")
            .put("steps", JSONArray().put(JSONObject().put("tool", "publish_moment")
                .put("args", JSONObject().put("text", extra))))
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        assertTrue(p.edit().putBoolean(key, true)
            .putString("due-decision:$key", choice.toString())
            .putString("due-phase:$key", "needs_recovery")
            .putInt("due-recoveries:$key", 2).commit())
        val snapshot = ResidentDailyDecision.savedDueRecovery(app, plan)
        assertNotNull(snapshot)
        assertTrue(ResidentDailyDecision.resumeSavedDueDecision(app, snapshot!!) { now })
        assertEquals("finished", p.getString("due-phase:$key", ""))
        assertNull(ResidentDailyDecision.savedDueRecovery(app, plan))
        assertFalse(ResidentDailyDecision.resumeSavedDueDecision(app, snapshot) { now })
        assertEquals(1, MomentsStore.posts.value.count {
            it.authorCharacterId == actor && it.content == primary
        })
        assertEquals(1, MomentsStore.posts.value.count {
            it.authorCharacterId == actor && it.content == extra
        })
        val old = RoleDayScheduleStore.arrange(app, actor, "另一个行程",
            "晚点分享其他内容", now.minusSeconds(90), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "不该发"))
        val oldKey = "execute:${old.id}:${old.dueAt}"
        assertTrue(p.edit().putBoolean(oldKey, true)
            .putString("due-decision:$oldKey", JSONObject()
                .put("choice", "cancel").put("reason", "放下").toString())
            .putString("due-phase:$oldKey", "needs_recovery")
            .putInt("due-recoveries:$oldKey", 2).commit())
        val stale = ResidentDailyDecision.savedDueRecovery(app, old)
        assertNotNull(stale)
        RoleDayScheduleStore.reschedule(app, actor, old.id, now.plusSeconds(900),
            "主人改期", now)
        assertFalse(ResidentDailyDecision.resumeSavedDueDecision(app, stale!!) { now })
        assertEquals("planned", RoleDayScheduleStore.plans(app, actor)
            .single { it.id == old.id }.status)
    }


    @Test(timeout = 60_000) fun legacySavedWaitAfterMissedReviewRechecksSoonWithoutBuyingAgain() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "断电后复议居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(300_000)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val plan = RoleDayScheduleStore.arrange(app, actor, "等回复后重新考虑",
            "朋友可能会改变安排", now.minusSeconds(172_800), now.minusSeconds(260_000),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "不能自动执行的原计划"))
        val key = "execute:${plan.id}:${plan.dueAt}"
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        val choice = JSONObject().put("choice", "wait").put("reason", "想再等等")
            .put("steps", JSONArray())
        assertTrue(p.edit().putBoolean(key, true)
            .putString("due-decision:$key", choice.toString())
            .putString("due-phase:$key", "decided").commit())
        val before = Instant.now()
        assertTrue(ResidentDailyDecision.runDuePlan(app, plan, before))
        val after = Instant.now()
        val changed = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
        val originalReview = ResidentDailyDecision.waitReviewAt(choice, plan.dueAt)
        assertEquals(originalReview.toString(), p.getString("due-wait-review-at:$key", ""))
        assertTrue(changed.dueAt.isAfter(before.plusSeconds(60)))
        assertTrue(changed.dueAt.isBefore(after.plusSeconds(120)))
        assertEquals("waiting", p.getString("due-phase:$key", ""))
        assertFalse(changed.status == "completed")
        assertFalse(ResidentDailyDecision.runDuePlan(app, plan, after))
    }

    @Test(timeout = 60_000) fun expiredExplicitWaitClockIsRecoveredNotTreatedAsInvalidNewDecision() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "过期时刻复议居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(30_000)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val plan = RoleDayScheduleStore.arrange(app, actor, "稍后确认",
            "等候消息", now.minusSeconds(7_200), now.minusSeconds(20_000),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "原计划不能执行"))
        val review = now.minusSeconds(3_600)
        val key = "execute:${plan.id}:${plan.dueAt}"
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        val choice = JSONObject().put("choice", "wait")
            .put("reviewAt", review.toString()).put("reason", "稍后再想")
            .put("waitCondition", "等朋友回复")
        assertTrue(p.edit().putBoolean(key, true)
            .putString("due-decision:$key", choice.toString())
            .putString("due-phase:$key", "decided").commit())
        assertTrue(ResidentDailyDecision.runDuePlan(app, plan, now))
        val changed = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
        assertTrue(changed.dueAt.isAfter(now.plusSeconds(60)))
        assertTrue(changed.dueAt.isBefore(Instant.now().plusSeconds(120)))
        assertEquals(review.toString(), p.getString("due-wait-review-at:$key", ""))
        assertEquals("waiting", p.getString("due-phase:$key", ""))
        assertTrue(changed.resultSummary.contains("等朋友回复"))
        assertTrue(changed.resultSummary.contains("中断后尽快复议"))
    }

    @Test(timeout = 60_000) fun cancelledOrWaitingPrimaryCannotHideFailedIndependentStep() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "独立步骤失败居民${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        for (kind in listOf("cancel", "wait")) {
            val plan = RoleDayScheduleStore.arrange(app, actor, "本轮需要复议$kind",
                "自己选择稍后处理$kind", now.minusSeconds(120), now.minusSeconds(600),
                activityAction = "publish_moment",
                activityArgs = JSONObject().put("text", "原计划不应执行$kind"))
            val key = "execute:${plan.id}:${plan.dueAt}"
            val choice = JSONObject().put("choice", kind).put("reason", "自己决定")
                .put("steps", JSONArray().put(JSONObject().put("tool", "publish_moment")
                    .put("args", JSONObject().put("text", ""))))
            if (kind == "wait") choice.put("reviewAt", now.plusSeconds(900).toString())
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            assertTrue(p.edit().putBoolean(key, true)
                .putString("due-decision:$key", choice.toString())
                .putString("due-phase:$key", "decided").commit())
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            val changed = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
            assertEquals(if (kind == "cancel") "cancelled" else "planned", changed.status)
            assertEquals(if (kind == "cancel") "partial_side_steps" else "waiting_partial",
                p.getString("due-phase:$key", ""))
            assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
        }
    }


    @Test(timeout = 60_000) fun manualDueRecoveryCorrectsSavedMalformedAnswerWithoutNewInitialDecision() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "断点补正居民${UUID.randomUUID().toString().take(5)}",
            identity = "园艺爱好者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val original = "原活动不得代发-${UUID.randomUUID()}"
        val post = "补正后本人独立分享-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "观察花草", "自己的计划",
            now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment", activityArgs = JSONObject().put("text", original))
        val server = MockWebServer()
        server.enqueue(answer(JSONObject().put("choice", "reschedule")
            .put("dueAt", "first-invalid-date").toString()))
        server.enqueue(answer("not-json"))
        server.enqueue(answer(JSONObject().put("choice", "cancel").put("reason", "现在决定休息")
            .put("steps", JSONArray().put(JSONObject().put("tool", "publish_moment")
                .put("args", JSONObject().put("text", post)))).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "saved-due-repair-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
            val prefs = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            val key = "execute:${plan.id}:${plan.dueAt}"
            assertEquals("invalid_output", prefs.getString("due-phase:$key", ""))
            assertFalse(prefs.contains("due-decision:$key"))
            assertFalse(MomentsStore.posts.value.any { it.authorCharacterId == actor &&
                (it.content == original || it.content == post) })
            val expected = ResidentDailyDecision.dueRecovery(app, plan)!!
            assertEquals("initial response plus one correction charged separately", 2,
                ResidentDailyPolicy.modelDecisionsUsed(app, actor, now))
            assertTrue(ResidentDailyDecision.retryDueDecision(app, expected) { now })
            assertEquals(3, server.requestCount)
            val requests = (1..3).map { server.takeRequest(2, TimeUnit.SECONDS)!! }
            assertTrue(requests[2].body.readUtf8().contains("first-invalid-date"))
            assertEquals("finished", prefs.getString("due-phase:$key", ""))
            assertEquals("cancelled", RoleDayScheduleStore.plans(app, actor).single {
                it.id == plan.id }.status)
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == post })
            assertFalse(MomentsStore.posts.value.any {
                it.authorCharacterId == actor && it.content == original })
            assertFalse(ResidentDailyDecision.retryDueDecision(app, expected) { now })
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun interruptedDailyRepairUsesSavedOriginalWithoutRebuyOrPrematurePost() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "每日补正恢复${UUID.randomUUID().toString().take(5)}",
            identity = "庭院访客", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val post = "恢复后才发表-${UUID.randomUUID()}"
        val server = MockWebServer()
        server.enqueue(answer(JSONObject().put("lunch", "not-a-location")
            .put("evening", "home").toString()))
        server.enqueue(answer("still-not-json"))
        server.enqueue(answer(JSONObject().put("lunch", "home").put("evening", "home")
            .put("agenda", JSONArray()).put("steps", JSONArray()).put("post", post).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "saved-daily-repair-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
            val day = ResidentDailyDecision.date(now)
            val prefs = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            val phaseKey = "phase:${native.id}:$day"
            assertEquals("invalid_output", prefs.getString(phaseKey, ""))
            assertFalse(prefs.contains("decision:${native.id}:$day"))
            assertFalse(MomentsStore.posts.value.any { it.content == post })
            // Simulate an app killed while the bounded correction was in
            // flight. The durable original response remains the authority.
            assertTrue(prefs.edit().putString(phaseKey, "repair_requesting").commit())
            val expected = ResidentDailyDecision.dayRecovery(app, native.id, now)!!
            assertEquals("initial response plus one correction charged separately", 2,
                ResidentDailyPolicy.modelDecisionsUsed(app, ResidentCharacterBridge.characterId(native.id), now))
            assertTrue(ResidentDailyDecision.retryDayDecision(app, native.id, expected) { now })
            assertEquals(3, server.requestCount)
            val requests = (1..3).map { server.takeRequest(2, TimeUnit.SECONDS)!! }
            assertTrue(requests[2].body.readUtf8().contains("not-a-location"))
            assertEquals("finished", prefs.getString(phaseKey, ""))
            val actor = ResidentCharacterBridge.characterId(native.id)
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == post })
            assertFalse(ResidentDailyDecision.retryDayDecision(app, native.id, expected) { now })
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun residentDailyCatchupUsesDistinctBoundedWorkerNamesForSavedReplays() {
        val now = Instant.parse("2026-10-28T10:00:00Z")
        val initial = ResidentDailyDecision.catchupWorkName(now, null)
        val first = ResidentDailyDecision.catchupWorkName(now, 0)
        val second = ResidentDailyDecision.catchupWorkName(now, 1)
        assertNotEquals(initial, first)
        assertNotEquals(first, second)
        assertEquals(first, ResidentDailyDecision.catchupWorkName(now, 0))
    }

    @Test(timeout = 60_000) fun dailyImmediateActionFailureKeepsSavedChoiceAndNeverRepeatsSuccessfulPosts() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "每日副动作恢复${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val firstPost = "已成功的直接动态-${UUID.randomUUID()}"
        val sidePost = "已成功的独立动态-${UUID.randomUUID()}"
        val day = ResidentDailyDecision.date(now)
        val eventId = "native-daily-${native.id}-$day"
        // The model's JSON is structurally valid, but the actual recipient is
        // not an authorized contact. The executor must reject the direct
        // message without erasing the two independently completed posts.
        val decision = JSONObject().put("lunch", "home").put("evening", "home")
            .put("agenda", JSONArray()).put("post", firstPost)
            .put("messageTo", "resident:unknown-${UUID.randomUUID()}")
            .put("message", "想认识你").put("steps", JSONArray().put(
                JSONObject().put("tool", "publish_moment")
                    .put("args", JSONObject().put("text", sidePost))))
        assertNull(ResidentDailyDecision.dayContractError(decision, now))
        val server = MockWebServer()
        server.enqueue(answer(decision.toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "daily-partial-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            val prefs = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            val phaseKey = "phase:${native.id}:$day"
            fun posts(text: String) = MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == text
            }
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals("partial_side_steps", prefs.getString(phaseKey, ""))
            assertTrue(ResidentDailyDecision.hasPartialDayActions(app, native.id, now))
            assertTrue(ResidentDailyDecision.hasSavedDayToResume(app, native.id, now))
            assertEquals(1, server.requestCount)
            assertEquals(1, posts(firstPost))
            assertEquals(1, posts(sidePost))
            assertTrue(SharedExperienceTimeline.eventsByIds(actor,
                listOf("tool-$actor-$eventId-message",
                    "tool-rejected-$actor-$eventId-message")).isNotEmpty())

            // Both bounded automatic recoveries reuse the same decision and
            // original tool IDs; neither purchases a second model reply.
            repeat(2) {
                assertFalse(ResidentDailyDecision.runOnce(app, native, now))
                assertEquals(1, server.requestCount)
                assertEquals(1, posts(firstPost))
                assertEquals(1, posts(sidePost))
            }
            assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, native.id, now))
            val snapshot = ResidentDailyDecision.savedDayRecovery(app, native.id, now)
            assertNotNull(snapshot)
            assertNull(ResidentDailyDecision.savedDayRecovery(
                app, native.id, now.plusSeconds(172_800)))
            assertFalse(ResidentDailyDecision.resumeSavedDayDecision(app, snapshot!!) {
                now.plusSeconds(172_800)
            })
            assertFalse(ResidentDailyDecision.resumeSavedDayDecision(app, snapshot) { now })
            assertEquals("partial_side_steps", prefs.getString(phaseKey, ""))
            assertNull(ResidentDailyDecision.savedDayRecovery(app, native.id, now))
            assertFalse(ResidentDailyDecision.resumeSavedDayDecision(app, snapshot) { now })
            assertEquals(1, server.requestCount)
            assertEquals(1, posts(firstPost))
            assertEquals(1, posts(sidePost))
        } finally { server.shutdown() }
    }


    @Test(timeout = 60_000)
    fun changedResidentPlanCanResumeOnlyIndependentStepsOnce() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "旧日程续接${UUID.randomUUID().toString().take(6)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val kinds = listOf("cancel", "reschedule", "wait")
        val server = MockWebServer()
        val posts = kinds.associateWith { "仅独立发布$it-${UUID.randomUUID()}" }
        for (kind in kinds) {
            val choice = JSONObject().put("choice", kind).put("reason", "本人重新考虑")
                .put("steps", JSONArray()
                    .put(JSONObject().put("tool", "publish_moment")
                        .put("args", JSONObject().put("text", posts.getValue(kind))))
                    .put(JSONObject().put("tool", "send_character_message")
                        .put("args", JSONObject().put("targetCharacterId",
                            "resident:unmet-${UUID.randomUUID()}").put("text", "你好"))))
            if (kind == "reschedule") choice.put("dueAt", now.plusSeconds(1200).toString())
            if (kind == "wait") choice.put("reviewAt", now.plusSeconds(1500).toString())
            server.enqueue(answer(choice.toString()))
        }
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "side-recovery-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            for ((index, kind) in kinds.withIndex()) {
                val plan = RoleDayScheduleStore.arrange(app, actor, "旧计划$kind",
                    "重新考虑$kind", now.minusSeconds(120L + index),
                    now.minusSeconds(600), activityAction = "publish_moment",
                    activityArgs = JSONObject().put("text", "主活动不能重放$kind"))
                assertEquals("no other role may consume this resident's quota", index,
                    ResidentDailyPolicy.modelDecisionsUsed(app, actor, now))
                assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
                assertEquals(index + 1, server.requestCount)
                val live = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
                assertEquals(if (kind == "cancel") "cancelled" else "planned", live.status)
                val snapshot = ResidentDailyDecision.savedIndependentSideRecoveries(app, live).single()
                assertEquals(plan.dueAt, snapshot.originalDueAt)
                assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
                assertEquals(1, MomentsStore.posts.value.count {
                    it.authorCharacterId == actor && it.content == posts.getValue(kind) })
                assertFalse(ResidentDailyDecision.resumeSavedIndependentSideSteps(app, snapshot))
                assertFalse(ResidentDailyDecision.resumeSavedIndependentSideSteps(app, snapshot))
                assertTrue(ResidentDailyDecision.savedIndependentSideRecoveries(app, live).isEmpty())
                assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
                assertEquals(index + 1, server.requestCount)
                assertEquals(1, MomentsStore.posts.value.count {
                    it.authorCharacterId == actor && it.content == posts.getValue(kind) })
                assertFalse(MomentsStore.posts.value.any {
                    it.authorCharacterId == actor && it.content == "主活动不能重放$kind" })
            }
        } finally { server.shutdown() }
    }


    @Test(timeout = 60_000)
    fun interruptedCalendarMutationRestoresOnlySideReceiptsFromAtomicProvenance() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "中断日程居民${UUID.randomUUID().toString().take(6)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val kinds = listOf("cancel", "reschedule", "wait")
        val posts = kinds.associateWith { "中断前已发送-$it-${UUID.randomUUID()}" }
        val server = MockWebServer()
        for (kind in kinds) {
            val choice = JSONObject().put("choice", kind).put("reason", "本人选择")
                .put("steps", JSONArray()
                    .put(JSONObject().put("tool", "publish_moment")
                        .put("args", JSONObject().put("text", posts.getValue(kind))))
                    .put(JSONObject().put("tool", "send_character_message")
                        .put("args", JSONObject().put("targetCharacterId",
                            "resident:unknown-${UUID.randomUUID()}").put("text", "你好"))))
            if (kind == "reschedule") choice.put("dueAt", now.plusSeconds(1200).toString())
            if (kind == "wait") choice.put("reviewAt", now.plusSeconds(1500).toString())
            server.enqueue(answer(choice.toString()))
        }
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "calendar-crash-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            val prefs = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            for ((index, kind) in kinds.withIndex()) {
                val plan = RoleDayScheduleStore.arrange(app, actor, "中断旧计划$kind",
                    "本人复议", now.minusSeconds(120L + index), now.minusSeconds(600),
                    activityAction = "publish_moment",
                    activityArgs = JSONObject().put("text", "原主动作绝不能发送$kind"))
                assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
                val key = "execute:${plan.id}:${plan.dueAt}"
                val live = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
                assertEquals(key, live.lastMutationRequestId)
                // Simulate death between the calendar mutation and the
                // separate decision phase/side-receipt commit.
                assertTrue(prefs.edit().remove("due-primary-applied:$key")
                    .putString("due-phase:$key", "decided").commit())
                val recovered = ResidentDailyDecision.savedIndependentSideRecoveries(app, live).single()
                assertEquals("decided", recovered.phase)
                assertFalse(ResidentDailyDecision.resumeSavedIndependentSideSteps(app, recovered))
                assertEquals(if (kind == "wait") "waiting_partial" else "partial_side_steps",
                    prefs.getString("due-phase:$key", ""))
                assertTrue(ResidentDailyDecision.savedIndependentSideRecoveries(app, live).isEmpty())
                assertFalse(ResidentDailyDecision.resumeSavedIndependentSideSteps(app, recovered))
                assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
                assertEquals(index + 1, server.requestCount)
                assertEquals(1, MomentsStore.posts.value.count {
                    it.authorCharacterId == actor && it.content == posts.getValue(kind)
                })
                assertFalse(MomentsStore.posts.value.any {
                    it.authorCharacterId == actor && it.content == "原主动作绝不能发送$kind"
                })
            }
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000)
    fun changedCalendarOrWithdrawnDecisionRevokesOldIndependentGrant() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "撤回旧决定${UUID.randomUUID().toString().take(6)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val prefs = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        for (withdraw in listOf(false, true)) {
            val plan = RoleDayScheduleStore.arrange(app, actor, "旧决定恢复",
                "我决定稍后再做", now.minusSeconds(120), now.minusSeconds(600),
                activityAction = "publish_moment",
                activityArgs = JSONObject().put("text", "不得执行"))
            val choice = JSONObject().put("choice", "reschedule")
                .put("dueAt", now.plusSeconds(900).toString()).put("reason", "改期")
                .put("steps", JSONArray().put(JSONObject().put("tool", "send_character_message")
                    .put("args", JSONObject().put("targetCharacterId",
                        "resident:unknown-${UUID.randomUUID()}").put("text", "你好"))))
            val key = "execute:${plan.id}:${plan.dueAt}"
            assertTrue(prefs.edit().putBoolean(key, true)
                .putString("due-decision:$key", choice.toString())
                .putString("due-phase:$key", "decided").commit())
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            val live = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
            // Simulate the phase/marker commit being interrupted.
            assertTrue(prefs.edit().remove("due-primary-applied:$key")
                .putString("due-phase:$key", "decided").commit())
            val snapshot = ResidentDailyDecision.savedIndependentSideRecoveries(app, live).single()
            if (withdraw) SharedExperienceTimeline.deleteEvent(
                "native-wake-${plan.id}-${plan.dueAt.epochSecond}")
            else RoleDayScheduleStore.reschedule(app, actor, plan.id,
                now.plusSeconds(1500), "用户再次改期", now)
            val changed = RoleDayScheduleStore.plans(app, actor).single { it.id == plan.id }
            assertTrue(ResidentDailyDecision.savedIndependentSideRecoveries(app, changed).isEmpty())
            assertFalse(ResidentDailyDecision.resumeSavedIndependentSideSteps(app, snapshot))
            assertEquals(0, prefs.getInt("due-side-manual-resume:$key", 0))
        }
    }


    @Test(timeout = 60_000) fun definiteDailyRepairRejectionCannotRebuyFirstAnswerAfterModelChange() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "日计划补正拒绝${UUID.randomUUID().toString().take(5)}",
            identity = "庭院居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        val post = "补正授权后才发送-${UUID.randomUUID()}"
        val server = MockWebServer()
        server.enqueue(answer(JSONObject().put("lunch", "bad-first-location")
            .put("evening", "home").toString()))
        server.enqueue(MockResponse().setResponseCode(401)
            .setBody("""{"error":{"message":"repair-auth-denied"}}"""))
        server.enqueue(answer(JSONObject().put("lunch", "home")
            .put("evening", "home").put("post", post).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "repair-day-401-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            val day = ResidentDailyDecision.date(now)
            assertEquals("definite_rejected", p.getString("phase:${native.id}:$day", ""))
            assertTrue("persisted daily provider failure: " +
                p.getString("last-error:${native.id}:$day", ""),
                p.getString("last-error:${native.id}:$day", "").orEmpty()
                    .contains("repair-auth-denied"))
            assertTrue(p.getString("invalid:${native.id}:$day", "").orEmpty()
                .contains("bad-first-location"))
            assertFalse(p.contains("decision:${native.id}:$day"))
            val changed = LuluAiServices.connectionStore.saveConfiguration(null,
                "repair-day-new-model-${UUID.randomUUID()}", server.url("/").toString(), "test2")
            val changedArchive = LuluAiServices.connectionStore.addArchive(changed.id, "test2")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, changedArchive.id)
            assertFalse(ResidentDailyDecision.hasSafeDayRequestToRetry(app, native.id, now))
            assertFalse(ResidentDailyDecision.runOnce(app, native, now))
            assertEquals(2, server.requestCount)
            val expected = ResidentDailyDecision.dayRecovery(app, native.id, now)!!
            assertEquals("initial response plus one correction charged separately", 2,
                ResidentDailyPolicy.modelDecisionsUsed(app, ResidentCharacterBridge.characterId(native.id), now))
            assertTrue(ResidentDailyDecision.retryDayDecision(app, native.id, expected) { now })
            assertEquals(3, server.requestCount)
            val requests = (1..3).map { server.takeRequest(2, TimeUnit.SECONDS)!! }
            assertTrue(requests[2].body.readUtf8().contains("bad-first-location"))
            val actor = ResidentCharacterBridge.characterId(native.id)
            assertEquals(1, MomentsStore.posts.value.count {
                it.authorCharacterId == actor && it.content == post })
            assertFalse(ResidentDailyDecision.retryDayDecision(app, native.id, expected) { now })
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun definiteDueRepairRejectionCannotRebuyFirstAnswerAfterModelChange() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "到点补正拒绝${UUID.randomUUID().toString().take(5)}",
            identity = "庭院观察者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val originalPost = "绝不能自动发送-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "观察庭院",
            "想记录今天的景色", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", originalPost))
        val server = MockWebServer()
        server.enqueue(answer(JSONObject().put("choice", "reschedule")
            .put("dueAt", "bad-first-due-at").put("reason", "想改时间").toString()))
        server.enqueue(MockResponse().setResponseCode(401)
            .setBody("""{"error":{"message":"due-repair-auth-denied"}}"""))
        server.enqueue(answer(JSONObject().put("choice", "cancel")
            .put("reason", "现在想休息").put("steps", JSONArray()).toString()))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "repair-due-401-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
            val key = "execute:${plan.id}:${plan.dueAt}"
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            assertEquals("definite_rejected", p.getString("due-phase:$key", ""))
            assertTrue("persisted due provider failure: " +
                p.getString("due-last-error:$key", ""),
                p.getString("due-last-error:$key", "").orEmpty()
                    .contains("due-repair-auth-denied"))
            assertTrue(p.getString("due-invalid:$key", "").orEmpty()
                .contains("bad-first-due-at"))
            assertFalse(p.contains("due-decision:$key"))
            val changed = LuluAiServices.connectionStore.saveConfiguration(null,
                "repair-due-new-model-${UUID.randomUUID()}", server.url("/").toString(), "test2")
            val changedArchive = LuluAiServices.connectionStore.addArchive(changed.id, "test2")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, changedArchive.id)
            assertFalse(ResidentDailyDecision.hasSafeDueRequestToRetry(app, plan))
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(2, server.requestCount)
            val expected = ResidentDailyDecision.dueRecovery(app, plan)!!
            assertEquals("initial response plus one correction charged separately", 2,
                ResidentDailyPolicy.modelDecisionsUsed(app, actor, now))
            assertTrue(ResidentDailyDecision.retryDueDecision(app, expected) { now })
            assertEquals(3, server.requestCount)
            val requests = (1..3).map { server.takeRequest(2, TimeUnit.SECONDS)!! }
            assertTrue(requests[2].body.readUtf8().contains("bad-first-due-at"))
            assertEquals("cancelled", RoleDayScheduleStore.plans(app, actor)
                .single { it.id == plan.id }.status)
            assertFalse(MomentsStore.posts.value.any {
                it.authorCharacterId == actor && it.content == originalPost })
            assertFalse(ResidentDailyDecision.retryDueDecision(app, expected) { now })
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }
    @Test(timeout = 60_000)
    fun removedResidentPlanRetainsItsOwnUnknownChargeHistoryWithoutReplay(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "删除日程后追溯居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(4 * 86_400L)))
        val other = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "不能继承旧请求的居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(4 * 86_400L)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val dueAt = now.minusSeconds(2 * 86_400L)
        val plan = RoleDayScheduleStore.arrange(app, actor, "旧日未完成活动",
            "本人曾想分享", dueAt, dueAt.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "未知结果不能重发"))
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(502).setBody("upstream unknown"))
        server.start()
        try {
            val config = LuluAiServices.connectionStore.saveConfiguration(null,
                "historical-due-${UUID.randomUUID()}", server.url("/").toString(), "test")
            val archive = LuluAiServices.connectionStore.addArchive(config.id, "test")
            ScopedModelSelections.select(ResidentDailyDecision.SCOPE, archive.id)
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            val key = "execute:${plan.id}:${plan.dueAt}"
            val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
            assertEquals("uncertain", p.getString("due-phase:$key", ""))
            val origin = JSONObject(p.getString("due-origin:$key", null)!!)
            assertEquals(actor, origin.getString("characterId"))
            assertEquals(plan.id, origin.getString("planId"))
            assertEquals(plan.dueAt.toString(), origin.getString("dueAt"))
            assertEquals(1, ResidentDailyDecision.historicalAttempts(app, native.id, now)
                .count { it.scope == "到点复议" && it.phase == "uncertain" })
            assertTrue(RoleDayScheduleStore.remove(app, actor, plan.id))
            assertTrue(RoleDayScheduleStore.plans(app, actor).none { it.id == plan.id })
            val snapshot = p.all.toMap()
            val history = ResidentDailyDecision.historicalAttempts(app, native.id, now)
            assertEquals(1, history.count { it.scope == "到点复议" &&
                it.phase == "uncertain" && !it.savedDecision &&
                it.error.contains("upstream unknown") })
            assertEquals(snapshot, p.all.toMap()) // read-only inspection
            assertTrue(ResidentDailyDecision.historicalAttempts(app, other.id, now)
                .none { it.scope == "到点复议" })
            assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
            assertEquals(1, server.requestCount) // no second paid call or post
            assertFalse(MomentsStore.posts.value.any {
                it.authorCharacterId == actor && it.content == "未知结果不能重发"
            })
        } finally { server.shutdown() }
    }

    @Test fun sameDaySettledResidentFailuresAreVisibleWithoutRetryOrCrossRoleLeak() {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.LocalDate.of(2026, 10, 30)
        val now = today.atTime(16, 0).atZone(zone).toInstant()
        fun citizen(label: String) = DigitalWorldExpansionStore.registerResident(
            DigitalWorldResident(name = "$label-${UUID.randomUUID()}",
                identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
                createdAt = now.minusSeconds(86_400)))
        val revoked = citizen("今日来源撤回")
        val rejected = citizen("今日日程拒绝")
        val uncertain = citizen("今日请求未知")
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(revoked.id)
        val dueAt = now.minusSeconds(3_600)
        val planId = "removed-today-${UUID.randomUUID()}"
        val key = "execute:$planId:$dueAt"
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        assertTrue(p.edit()
            .putString("phase:${revoked.id}:$today", "source_unavailable")
            .putString("decision:${revoked.id}:$today", JSONObject().put("post", "未执行").toString())
            .putString("last-error:${revoked.id}:$today", "原来源今天已撤回")
            .putString("phase:${rejected.id}:$today", "finished_with_agenda_rejections")
            .putString("decision:${rejected.id}:$today", JSONObject().put("agenda", JSONArray()).toString())
            .putString("last-error:${rejected.id}:$today", "第2项因权限未排入")
            .putString("attempt:${uncertain.id}", today.toString())
            .putString("phase:${uncertain.id}:$today", "uncertain")
            .putString("due-phase:$key", "source_unavailable")
            .putString("due-last-error:$key", "到点决定已撤回")
            .putString("due-origin:$key", JSONObject()
                .put("characterId", actor).put("planId", planId)
                .put("dueAt", dueAt.toString()).toString())
            .putString("phase:${revoked.id}:${today.plusDays(1)}", "uncertain")
            .commit())
        val before = p.all.toMap()
        val revokedHistory = ResidentDailyDecision.historicalAttempts(app, revoked.id, now)
        assertEquals(2, revokedHistory.size)
        assertTrue(revokedHistory.any { it.scope == "每日规划" &&
            it.phase == "source_unavailable" && it.savedDecision &&
            it.error.contains("已撤回") })
        assertTrue(revokedHistory.any { it.scope == "到点复议" &&
            it.phase == "source_unavailable" && !it.savedDecision &&
            it.error.contains("到点决定") })
        val rejectedHistory = ResidentDailyDecision.historicalAttempts(app, rejected.id, now)
        assertEquals(1, rejectedHistory.size)
        assertEquals("finished_with_agenda_rejections", rejectedHistory.single().phase)
        assertTrue(rejectedHistory.single().savedDecision)
        assertTrue(ResidentDailyDecision.historicalAttempts(app, rejected.id,
            now.minusSeconds(86_400)).isEmpty())
        // A same-day unknown charge stays with the existing recovery control,
        // and a future key must never be projected into today's history.
        assertTrue(ResidentDailyDecision.historicalAttempts(app, uncertain.id, now).isEmpty())
        assertEquals("uncertain", ResidentDailyDecision.dayRecovery(
            app, uncertain.id, now)?.phase)
        assertFalse(revokedHistory.any { it.phase == "uncertain" })
        assertNull(ResidentDailyDecision.dayRecovery(app, revoked.id, now))
        assertEquals(2, ResidentDailyDecision.historicalAttempts(
            app, revoked.id, now.plusSeconds(86_400)).size)
        assertEquals(before, p.all.toMap())
    }

    @Test fun pastResidentRequestsRemainReadOnlyAfterMidnightAndAcrossPlanChanges() {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val zone = java.time.ZoneId.systemDefault()
        val day = java.time.LocalDate.now(zone).minusDays(1)
        val past = day.atTime(12, 0).atZone(zone).toInstant()
        val now = day.plusDays(1).atTime(12, 0).atZone(zone).toInstant()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "跨日追溯居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = past.minusSeconds(3600)))
        val other = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "另一位居民${UUID.randomUUID().toString().take(5)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = past.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val plan = RoleDayScheduleStore.arrange(app, actor, "昨天想分享的事情",
            "昨天的独立想法", past.minusSeconds(120), past.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", "绝不能跨日自动发布"))
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1", 0)
        val date = ResidentDailyDecision.date(past)
        val oldDueKey = "execute:${plan.id}:${plan.dueAt}"
        assertTrue(p.edit()
            .putString("attempt:${native.id}", date)
            .putString("phase:${native.id}:$date", "uncertain")
            .putString("last-error:${native.id}:$date", "网关 502，是否计费未知")
            .putString("phase:${other.id}:$date", "invalid_output")
            .putString("invalid:${other.id}:$date", "malformed")
            .putString("due-phase:$oldDueKey", "partial_side_steps")
            .putString("due-decision:$oldDueKey",
                JSONObject().put("choice", "execute").put("steps", JSONArray()).toString())
            .commit())
        val history = ResidentDailyDecision.historicalAttempts(app, native.id, now)
        assertEquals(2, history.size)
        assertTrue(history.any { it.scope == "每日规划" &&
            it.phase == "uncertain" && !it.savedDecision &&
            it.error.contains("502") })
        assertTrue(history.any { it.scope == "到点复议" &&
            it.phase == "partial_side_steps" && it.savedDecision })
        assertFalse(history.any { it.malformedAnswerSaved })
        assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, native.id, now))
        assertNull(ResidentDailyDecision.dayRecovery(app, native.id, now))
        // The existing due-plan worker may still resume a saved appointment;
        // the historical display itself grants no additional replay authority.
        assertTrue(ResidentDailyDecision.hasSavedDueToResume(app, plan))
        // Changing today's plan cannot turn yesterday's unknown model response
        // into a paid retry or resurrect the old appointment.
        RoleDayScheduleStore.reschedule(app, actor, plan.id,
            now.plusSeconds(3600), "用户已重新安排", now)
        val later = ResidentDailyDecision.historicalAttempts(app, native.id, now)
        assertEquals(2, later.size)
        assertEquals(0, p.getInt("due-manual-resume:$oldDueKey", 0))
        assertEquals(0, p.getInt("manual-retry:${native.id}:$date", 0))
        assertTrue(ResidentDailyDecision.historicalAttempts(app, other.id, now)
            .none { it.scope == "到点复议" })
        // Legacy rows never recorded an immutable owner. Once their plan is
        // removed, a request ID alone must not be guessed into someone's past.
        assertTrue(RoleDayScheduleStore.remove(app, actor, plan.id))
        assertEquals(1, ResidentDailyDecision.historicalAttempts(app, native.id, now).size)
    }


    @Test(timeout = 60_000)
    fun withdrawnOrEditedResidentDecisionCannotResumeUnsentEffects(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val now = Instant.now()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "来源撤回恢复居民${UUID.randomUUID().toString().take(6)}",
            identity = "居民", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            currentLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = now.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, now)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val p = app.getSharedPreferences("lulu_resident_daily_decisions_v1",
            android.content.Context.MODE_PRIVATE)

        // A saved daily choice can be recovered after process death, but its
        // original decision card was subsequently edited by the owner.
        val day = ResidentDailyDecision.date(now)
        val dailyId = "native-daily-${native.id}-$day"
        val post = "旧决定尚未发出的动态-${UUID.randomUUID()}"
        SharedExperienceTimeline.record(dailyId, actor, "原住民·每日自我安排",
            native.name, "最初的日决定", now, triggerExtraction = false,
            source = "resident-daily",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        SharedExperienceTimeline.record(dailyId, actor, "原住民·每日自我安排",
            native.name, "主人后来编辑的日决定", now, triggerExtraction = false,
            source = "resident-daily",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        assertEquals(2L, SharedExperienceTimeline.eventsByIds(actor, listOf(dailyId))
            .single().revision)
        val dailyChoice = JSONObject().put("lunch", "home").put("evening", "home")
            .put("post", post).put("agenda", JSONArray())
            .put("steps", JSONArray())
        assertTrue(p.edit().putString("attempt:${native.id}", day)
            .putString("decision:${native.id}:$day", dailyChoice.toString())
            .putString("phase:${native.id}:$day", "decided").commit())
        assertFalse(ResidentDailyDecision.runOnce(app, native, now))
        assertEquals("source_unavailable",
            p.getString("phase:${native.id}:$day", ""))
        assertTrue(ResidentDailyDecision.historicalAttempts(app, native.id,
            now.plusSeconds(86400)).any { it.phase == "source_unavailable" })
        assertFalse(MomentsStore.posts.value.any {
            it.authorCharacterId == actor && it.content == post })
        assertFalse(ResidentDailyDecision.hasSavedDayToResume(app, native.id, now))

        // A due decision's source was withdrawn after its paid JSON was saved.
        // Its primary and independent actions must not be sent with a blank
        // causal evidence ID, nor may the old calendar be marked complete.
        val primary = "撤回到点主动作-${UUID.randomUUID()}"
        val independent = "撤回到点独立动作-${UUID.randomUUID()}"
        val plan = RoleDayScheduleStore.arrange(app, actor, "分享院子见闻",
            "想和朋友分享", now.minusSeconds(120), now.minusSeconds(600),
            activityAction = "publish_moment",
            activityArgs = JSONObject().put("text", primary))
        val key = "execute:${plan.id}:${plan.dueAt}"
        val dueId = "native-wake-${plan.id}-${plan.dueAt.epochSecond}"
        SharedExperienceTimeline.record(dueId, actor, "原住民·到点自主决定",
            native.name, "原来决定分享", now, triggerExtraction = false,
            source = "resident-due-decision",
            evidenceKind = EventEvidenceKind.CharacterStatement, taskId = plan.id)
        SharedExperienceTimeline.deleteEvent(dueId)
        assertTrue(SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(dueId))
        val dueChoice = JSONObject().put("choice", "execute")
            .put("reason", "原来想分享").put("args", JSONObject().put("text", primary))
            .put("steps", JSONArray().put(JSONObject().put("tool", "publish_moment")
                .put("args", JSONObject().put("text", independent))))
        assertTrue(p.edit().putBoolean(key, true)
            .putString("due-decision:$key", dueChoice.toString())
            .putString("due-phase:$key", "decided").commit())
        assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
        assertEquals("source_unavailable", p.getString("due-phase:$key", ""))
        assertFalse(ResidentDailyDecision.hasSavedDueToResume(app, plan))
        assertFalse(MomentsStore.posts.value.any {
            it.authorCharacterId == actor &&
                it.content in setOf(primary, independent) })
        assertTrue(RoleDayScheduleStore.plans(app, actor).any {
            it.id == plan.id && it.status != "completed" })
        assertFalse(ResidentDailyDecision.runDuePlan(app, plan, now))
        assertTrue(SharedExperienceTimeline.eventsByIds(actor, listOf(dueId)).isEmpty())
        RoleDayScheduleStore.remove(app, actor, plan.id)
    }

    @Test(timeout = 60_000)
    fun residentAgendaCannotWriteUnderEditedWithdrawnOrForeignDecisionSource(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication() as android.content.Context
        initializeBackgroundRuntime(app)
        val chosenAt = java.time.LocalDate.now().plusDays(1).atTime(8, 5)
            .atZone(java.time.ZoneId.systemDefault()).toInstant()
        val native = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "日程来源原子校验${UUID.randomUUID().toString().take(6)}",
            identity = "庭院记录者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = chosenAt.minusSeconds(3600)))
        val other = DigitalWorldExpansionStore.registerResident(DigitalWorldResident(
            name = "另一个居民${UUID.randomUUID().toString().take(6)}",
            identity = "庭院记录者", homeLocationCode = DigitalWorldPublicPlaces.COURTYARD,
            createdAt = chosenAt.minusSeconds(3600)))
        ResidentCharacterBridge.sync(app, chosenAt)
        val actor = ResidentCharacterBridge.characterId(native.id)
        val foreign = ResidentCharacterBridge.characterId(other.id)
        val sourceId = "native-daily-${native.id}-${ResidentDailyDecision.date(chosenAt)}"
        SharedExperienceTimeline.record(sourceId, actor, "原住民·每日自我安排",
            native.name, "本人原始决定，尚未执行", chosenAt,
            triggerExtraction = false, source = "resident-daily",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        val original = SharedExperienceTimeline.eventsByIds(actor, listOf(sourceId)).single()
        assertEquals(1L, original.revision)

        fun proposal(slot: String, title: String): JSONObject =
            JSONObject().put("agenda", JSONArray().put(JSONObject()
                .put("at", slot).put("title", title)
                .put("intent", "想真实记录庭院的变化")
                .put("activityAction", "publish_moment")
                .put("activityArgs", JSONObject().put("text", title))))
        val accepted = ResidentDailyDecision.saveAgenda(app, native,
            proposal("09:00", "记录早晨的花"), chosenAt, sourceEvidence = original)
        assertEquals(1, accepted.size)
        assertEquals(sourceId, accepted.single().originEvidenceId)
        assertEquals(1L, accepted.single().originEvidenceRevision)

        // A later edit must stop a NEW calendar write from the old JSON,
        // while preserving the genuinely saved first plan.
        SharedExperienceTimeline.record(sourceId, actor, "原住民·每日自我安排",
            native.name, "主人编辑了原来的决定", chosenAt,
            triggerExtraction = false, source = "resident-daily",
            evidenceKind = EventEvidenceKind.CharacterStatement)
        assertEquals(2L, SharedExperienceTimeline.eventsByIds(actor,
            listOf(sourceId)).single().revision)
        assertTrue(ResidentDailyDecision.saveAgenda(app, native,
            proposal("10:00", "旧版本不得补排"), chosenAt,
            sourceEvidence = original).isEmpty())
        assertFalse(RoleDayScheduleStore.plans(app, actor).any {
            it.title == "旧版本不得补排"
        })

        // A tombstone also blocks the original saved decision from
        // scheduling any further activity; it never erases prior history.
        SharedExperienceTimeline.deleteEvent(sourceId)
        assertTrue(SharedExperienceTimeline.hasRecordedOrWithdrawnEvent(sourceId))
        assertTrue(ResidentDailyDecision.saveAgenda(app, native,
            proposal("11:00", "撤回后不得复活"), chosenAt,
            sourceEvidence = original).isEmpty())
        assertFalse(RoleDayScheduleStore.plans(app, actor).any {
            it.title == "撤回后不得复活"
        })
        assertEquals(1, RoleDayScheduleStore.plans(app, actor).count {
            it.id == accepted.single().id
        })

        // The same evidence object cannot authorize another person's agenda.
        assertTrue(ResidentDailyDecision.saveAgenda(app, other,
            proposal("12:00", "跨人物不能借来源"), chosenAt,
            sourceEvidence = original).isEmpty())
        assertFalse(RoleDayScheduleStore.plans(app, foreign).any {
            it.title == "跨人物不能借来源"
        })
        RoleDayScheduleStore.remove(app, actor, accepted.single().id)
    }
}
