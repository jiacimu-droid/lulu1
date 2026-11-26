package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** Live, witnessed scene information. Heartbeats expire; persisted goals cannot attach to a new visit. */
internal object DigitalWorldLiveScene {
    internal data class Scene(val token: String, val location: String, val label: String,
        val x: Float, val y: Float, val witnesses: Set<String>, val detail: String, val at: Long,
        val spots: Map<String, String> = emptyMap(), val following: Set<String> = emptySet())
    internal data class Goal(val id: String, val session: String, val action: String, val at: Long, val targetId: String = "")
    internal data class Offer(val id: String, val session: String, val characterId: String,
        val action: String, val createdAt: Long)
    private val initiatedOffers = setOf("offer_hand", "offer_hug", "offer_follow")
    @Volatile private var scene: Scene? = null
    private var prefs: android.content.SharedPreferences? = null
    @Synchronized fun begin(context: Context, location: String, label: String): String {
        prefs = context.applicationContext.getSharedPreferences("lulu_world_movement_v1", Context.MODE_PRIVATE)
        val token = UUID.randomUUID().toString()
        scene = Scene(token, location, label, 800f, 820f, emptySet(), "", System.currentTimeMillis())
        return token
    }
    @Synchronized fun update(token: String, x: Float, y: Float, witnesses: Set<String>, detail: String,
        spots: Map<String, String> = emptyMap(), following: Set<String> = emptySet()) {
        val old = scene?.takeIf { it.token == token } ?: return
        scene = old.copy(x = x, y = y, witnesses = witnesses, detail = detail, at = System.currentTimeMillis(),
            spots = spots.toMap(), following = following.toSet())
    }
    @Synchronized fun end(token: String) {
        if (scene?.token == token) {
            scene = null
            prefs?.all?.keys?.toList()?.filterNot { it.startsWith("offer:") }
                ?.forEach { cancel(it, "用户结束了本次现场探索，移动目标停止") }
            prefs?.all?.keys?.filter { it.startsWith("offer:") }?.let { stale ->
                prefs?.edit()?.apply { stale.forEach(::remove) }?.commit()
            }
        }
    }
    fun witnessed(characterId: String, now: Long = System.currentTimeMillis()): Scene? =
        scene?.takeIf { fresh(it.at, now) && characterId in it.witnesses &&
            DigitalWorldStore.locationOf(characterId) == it.location }

    internal fun fresh(at: Long, now: Long): Boolean = now >= at && now - at <= 5_000L

    fun context(characterId: String): String = witnessed(characterId)?.let {
        "【当前实际同场】用户现在在${it.label}；${it.detail}。能看到行为，不能知道她的动机。" +
            "可选择 action=digital_world；worldAction=approach_user（实际走近用户）或 wait_at_entrance（去入口等候），也可 offer_hand/offer_hug/offer_follow（主动走近并发出牵手、拥抱或同行邀请）。" +
            "对方同意后才算真实接触；抵达后会出现现场可接受或拒绝的邀请，不把角色单方面想法当作用户同意。" +
            "同场不等于行动结束；根据自己的兴趣和关系决定接下来想去哪里、想做什么、是否邀请同行或停留，不要把同场默认理解为等待主人发指令。" +
            (if (it.spots.isNotEmpty() && characterId !in it.following) "\n可实际步行到这些现场位置（worldAction=walk_to_spot，itemId=准确ID，只移动自己）：${it.spots.entries.joinToString("、") { entry -> "${entry.value}(${entry.key})" }}。" else "") +
            (goal(characterId)?.let { current -> "\n当前身体目标仍在执行：${current.action} ${it.spots[current.targetId].orEmpty()}，不要把请求当成抵达。" } ?: "") +
            (offer(characterId)?.let { pending -> "\n你刚提出${offerLabel(pending.action)}邀请，仍在等待用户答复，不要重复发出。" } ?: "")
    }.orEmpty()

    @Synchronized fun request(characterId: String, action: String, now: Instant, targetId: String = ""): String {
        require(action in setOf("approach_user", "wait_at_entrance", "walk_to_spot") + initiatedOffers)
        val live = witnessed(characterId) ?: error("当前没有可核验的同场用户，不能执行旧到访的移动目标")
        if (action == "walk_to_spot") {
            require(targetId in live.spots) { "现场没有这个可走到的位置" }
            require(characterId !in live.following) { "正在同行，不能单方面拉走用户" }
        }
        if (action in initiatedOffers && offer(characterId) != null) return "已有现场邀请等待用户答复，尚未接触"
        val old = goal(characterId)
        if (old?.session == live.token && old.action == action && old.targetId == targetId) return "该移动目标仍在进行，尚未确认到达"
        if (old != null) cancel(characterId, "角色自主改变了移动目标，原目标未确认到达")
        val goal = JSONObject().put("id", "world-movement-${UUID.randomUUID()}")
            .put("session", live.token).put("action", action).put("at", now.toEpochMilli()).put("targetId", targetId)
        check(prefs?.edit()?.putString(characterId, goal.toString())?.commit() == true)
        DigitalWorldActivityStateStore.pauseActivity(characterId, "自主选择离开原活动，开始现场走动", now)
        return when (action) {
            "walk_to_spot" -> "已开始走向${live.spots[targetId]}；尚未实际到达。"
            "approach_user" -> "已开始走近同场用户；尚未实际到达。"
            "offer_hand" -> "正向同场用户走去，准备询问是否牵手；还没有接触或得到同意。"
            "offer_hug" -> "正向同场用户走去，准备提出一个拥抱；还没有拥抱或得到同意。"
            "offer_follow" -> "正向同场用户走去，想邀请一起探索；尚未得到答复。"
            else -> "已开始走向本地点入口等候；尚未到达。"
        }
    }
    @Synchronized fun goal(characterId: String): Goal? {
        val raw = prefs?.getString(characterId, null) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val goal = Goal(json.optString("id"), json.optString("session"), json.optString("action"), json.optLong("at"), json.optString("targetId"))
        val live = witnessed(characterId)
        val now = System.currentTimeMillis()
        if (live == null || live.token != goal.session || now < goal.at || now - goal.at > 90_000L ||
            (goal.action == "walk_to_spot" && (goal.targetId !in live.spots || characterId in live.following))) {
            cancel(characterId, "现场目标失效或移动超时，未确认到达；需要根据新现场重新决定")
            return null
        }
        return goal
    }
    @Synchronized fun arrived(characterId: String, goalId: String) {
        val goal = goal(characterId)?.takeIf { it.id == goalId } ?: return
        prefs?.edit()?.remove(characterId)?.commit()
        if (goal.action in initiatedOffers) {
            val pending = JSONObject().put("id", goal.id).put("session", goal.session)
                .put("characterId", characterId).put("action", goal.action)
                .put("createdAt", System.currentTimeMillis())
            check(prefs?.edit()?.putString("offer:$characterId", pending.toString())?.commit() == true)
            receipt(characterId, goal.id,
                "角色主动来到用户身边，向用户提出${offerLabel(goal.action)}邀请；用户尚未答复，未发生接触。")
        } else if (goal.action == "walk_to_spot") {
            receipt(characterId, goal.id, "角色实际沿路线走到了${witnessed(characterId)?.spots?.get(goal.targetId).orEmpty()}附近，未自动使用物品或移动用户。")
        } else receipt(characterId, goal.id, if (goal.action == "approach_user")
            "角色实际走到了用户身边；尚未发生对话或接触，用户的回应未知。" else
            "角色实际走到了本地点入口，正在那里等候；不能断言用户会来找自己。")
    }

    private fun offerLabel(action: String) = when (action) {
        "offer_hand" -> "牵手"
        "offer_hug" -> "拥抱"
        "offer_follow" -> "结伴探索"
        else -> "互动"
    }

    /** A map offer survives recomposition but expires on scene departure/timeout. */
    @Synchronized fun offer(characterId: String): Offer? {
        val json = runCatching { JSONObject(prefs?.getString("offer:$characterId", "{}")) }
            .getOrNull() ?: return null
        val offer = Offer(json.optString("id"), json.optString("session"),
            json.optString("characterId"), json.optString("action"),
            json.optLong("createdAt"))
        val live = witnessed(characterId)
        if (offer.id.isBlank() || offer.action !in initiatedOffers ||
            live == null || offer.session != live.token ||
            System.currentTimeMillis() - offer.createdAt !in 0L..120_000L) {
            prefs?.edit()?.remove("offer:$characterId")?.commit()
            return null
        }
        return offer
    }

    @Synchronized fun replyToOffer(characterId: String, offerId: String,
                                   accept: Boolean): String? {
        val pending = offer(characterId)?.takeIf { it.id == offerId } ?: return null
        check(prefs?.edit()?.remove("offer:$characterId")?.commit() == true)
        if (accept && pending.action == "offer_hug") {
            val accepted = JSONObject().put("characterId", characterId)
                .put("locationLabel", witnessed(characterId)?.label.orEmpty())
                .put("at", System.currentTimeMillis()).put("id", pending.id)
            check(prefs?.edit()?.putString("accepted-hug:$characterId",
                accepted.toString())?.commit() == true)
        }
        val response = if (accept) "用户明确接受了角色的${offerLabel(pending.action)}邀请。"
            else "用户拒绝或暂不接受角色的${offerLabel(pending.action)}邀请，没有接触。"
        receipt(characterId, "$offerId-response", response)
        return response
    }
    /** One-shot, consent-backed transition to autonomous meeting narration. */
    @Synchronized fun consumeAcceptedHug(characterId: String, locationLabel: String): Boolean {
        val key = "accepted-hug:$characterId"
        val saved = prefs?.getString(key, null) ?: return false
        prefs?.edit()?.remove(key)?.commit()
        val accepted = runCatching { JSONObject(saved) }.getOrNull() ?: return false
        return System.currentTimeMillis() - accepted.optLong("at") in 0L..30_000L &&
            accepted.optString("characterId") == characterId &&
            accepted.optString("locationLabel") == locationLabel
    }

    private fun cancel(characterId: String, reason: String) {
        val raw = prefs?.getString(characterId, null) ?: return
        val id = runCatching { JSONObject(raw).optString("id") }.getOrDefault("")
        prefs?.edit()?.remove(characterId)?.commit()
        if (id.isNotBlank()) receipt(characterId, "$id-cancel", reason)
    }
    private fun receipt(characterId: String, id: String, summary: String) {
        SharedExperienceTimeline.record(eventId = id, characterId = characterId,
            channel = "数字世界·现场行动结果", speaker = "场景事实", content = summary,
            source = "digital-world", evidenceKind = EventEvidenceKind.Observation, triggerExtraction = true)
    }
}
