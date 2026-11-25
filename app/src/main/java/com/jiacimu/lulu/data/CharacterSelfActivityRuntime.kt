package com.jiacimu.lulu.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jiacimu.lulu.study.ReadingBackgroundBridge
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import com.jiacimu.lulu.system.LuluBackgroundPhoneArgumentPolicy
import com.jiacimu.lulu.system.LuluBackgroundPhoneContinuation
import com.jiacimu.lulu.system.LuluBackgroundPhoneSession
import com.jiacimu.lulu.system.LuluRolePhoneAuthorization
import com.jiacimu.lulu.system.LuluScreenFrameHandoff
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Bridges one explicitly DECIDED private activity to the existing real executor.
 * Thinking "perhaps I could read" is NOT a decision, and no natural-language
 * keyword search is allowed to invent an action from the heart voice.
 *
 * A chat can be spoken before the role gets around to the activity. Only the
 * executor's outcome may transform that intention into lived experience.
 */
internal object CharacterSelfActivityRuntime {
    private const val PREFS = "lulu_own_activity_followthrough_v1"
    private const val REPEAT_WINDOW_MS = 10 * 60_000L

    /** A terse personal wish is valid when the model chose a real action and
     * supplied real IDs; never require an arbitrary character count. */
    internal fun hasRealReason(reason: String): Boolean {
        val clean = reason.trim()
        return clean.isNotEmpty() && clean.lowercase() !in
            setOf("无", "暂无", "没有", "null", "none", "n/a", "...", "……", "未说明")
    }

    internal data class Proposal(val tool: String, val args: JSONObject, val label: String) {
        val signature: String get() = "$tool:${args.toString()}"
    }

    fun parse(
        proposal: JSONObject?, realBookIds: Set<String>, digitalLife: Boolean,
        validIncident: (String, String) -> Boolean = { _, _ -> false },
    ): Proposal? {
        val input = proposal ?: return null
        if (input.optString("stage").lowercase() != "decided") return null
        return when (input.optString("action").lowercase()) {
            // A genuine self-chosen idea may arise while chatting, not only
            // inside a scheduled solo-life wake. These use the SAME ToolRouter
            // as explicit steps, with model-authored recipients/words/targets.
            "browse_phone" -> {
                val appName = input.optString("appName").trim()
                val packageName = input.optString("packageName").trim()
                if (appName.isBlank() && packageName.isBlank()) return null
                val args = JSONObject().put("action", "launch")
                    .put("mode", "independent_virtual_display")
                    .put("reportToUser", false)
                if (packageName.isNotBlank()) args.put("packageName", packageName.take(160))
                else args.put("appName", appName.take(100))
                // Preserve the role's own subject, if any. A desire to browse
                // casually is equally valid; no invented search terms.
                input.optString("query").trim().takeIf(String::isNotBlank)
                    ?.let { args.put("query", it.take(300)) }
                input.optString("goal").trim().takeIf(String::isNotBlank)
                    ?.let { args.put("goal", it.take(500)) }
                Proposal("background_phone", args, "打开已授权的独立手机屏探索")
            }
            "research" -> {
                val query = input.optString("query").trim()
                if (query.length !in 2..128) return null
                Proposal("web_search", JSONObject().put("op", "search_read").put("query", query),
                    "为自己的疑问读取真实外部资料")
            }
            "moment" -> {
                val text = input.optString("text").trim()
                if (text.isBlank()) return null
                Proposal("publish_moment", JSONObject().put("text", text.take(2_000)),
                    "发表一条自己真正想说的朋友圈")
            }
            "friend_message" -> {
                val target = input.optString("targetCharacterId").trim()
                if (target.isBlank()) return null
                val args = JSONObject().put("targetCharacterId", target)
                if (input.has("bubbles")) args.put("bubbles", input.opt("bubbles"))
                if (input.has("text")) args.put("text", input.opt("text"))
                if (ResidentMessageBubbles.contractError(args) != null) return null
                Proposal("send_character_message", args, "给实际认识的人发送自己选定的消息")
            }
            "group_message" -> {
                val groupId = input.optString("groupId").trim()
                val text = input.optString("text").trim()
                if (groupId.isBlank() || text.isBlank()) return null
                Proposal("send_group_message", JSONObject()
                    .put("groupId", groupId).put("text", text.take(2_000)),
                    "在自己已经加入的群里说话")
            }
            "reading" -> {
                val id = input.optString("readingBookId").trim()
                if (id.isBlank() || id !in realBookIds) null
                else Proposal("read_book", JSONObject().put("readingBookId", id), "读一本真正可读的书")
            }
            "game_invite" -> {
                val gameId = input.optString("gameId").trim().lowercase()
                val title = com.jiacimu.lulu.games.GameInvitationCatalog.title(gameId) ?: return null
                // Unlike a solo game, an invitation reaches another person.
                // Require the role's actual words rather than generating a template.
                val text = input.optString("text").trim()
                if (text.isBlank()) null
                else Proposal("send_game_invite", JSONObject().put("gameId", gameId)
                    .put("text", text.take(240)), "邀请主人一起玩$title")
            }
            "solo_game" -> {
                val gameId = input.optString("gameId").trim().lowercase()
                val gameTitle = com.jiacimu.lulu.games.AutonomousGameCatalog.title(gameId)
                    ?: return null
                val worldGame = gameId in setOf("relic_escape", "block_island")
                if (!worldGame && (input.has("focus") || input.has("turns"))) return null
                if (gameId != "memory_match" && input.has("targetScore")) return null
                if (gameId == "memory_match" && input.has("targetScore") &&
                    input.optInt("targetScore", -1) !in 120..1200) return null
                val focus = input.optString("focus", "explore")
                if (worldGame) {
                    val allowed = if (gameId == "block_island")
                        setOf("explore", "gather", "build", "survive", "wildlife")
                    else setOf("explore", "treasure", "rare", "safe", "extract")
                    if (focus !in allowed) return null
                    if (input.has("turns") &&
                        (input.opt("turns") !is Number ||
                            input.optInt("turns", -1) !in 4..128)) return null
                }
                val args = JSONObject().put("gameId", gameId)
                if (gameId == "memory_match" && input.has("targetScore"))
                    args.put("targetScore", input.getInt("targetScore"))
                if (worldGame) {
                    if (input.has("focus")) args.put("focus", focus)
                    if (input.has("turns")) args.put("turns", input.getInt("turns"))
                }
                Proposal("play_solo_game", args,
                    if (gameId == "block_island") "独自到方块小岛玩一阵"
                    else if (gameId == "relic_escape") "独自在遗迹摸金"
                    else "独自玩一局$gameTitle")
            }
            "digital_world" -> {
                if (!digitalLife) return null
                val action = input.optString("worldAction").trim()
                if (action !in setOf("go_home", "visit_cloud_meadow", "visit_public_place",
                    "use_home_item", "use_location", "handle_incident", "observe_scene", "interact_resident", "visit_resident_home", "leave_resident_episode")) return null
                val args = JSONObject().put("worldAction", action)
                if (action == "leave_resident_episode") {
                    val id = input.optString("incidentId").trim()
                    if (id.isBlank()) return null
                    args.put("incidentId", id)
                }
                if (action in setOf("interact_resident", "visit_resident_home")) {
                    val residentId = input.optString("itemId").trim()
                    if (residentId.isBlank()) return null
                    args.put("itemId", residentId)
                    if (action == "interact_resident") {
                        val interaction = input.optString("activityId").trim()
                        if (interaction !in setOf("greet", "chat", "ask_place", "sit_together") +
                            DigitalWorldResidentEpisodeStore.interactions) return null
                        if (interaction == "continue_episode" && input.optString("incidentId").isBlank()) return null
                        if (interaction in DigitalWorldResidentEpisodeStore.starts && input.optString("text").isBlank()) return null
                        args.put("activityId", interaction).put("text", input.optString("text"))
                            .put("incidentId", input.optString("incidentId"))
                    }
                }
                if (action == "observe_scene") {
                    val incidentId = input.optString("incidentId").trim()
                    if (incidentId.isBlank()) return null
                    // Parsing does not know the role ID or the eventual action
                    // time. The real world executor checks scene, owner, place
                    // and expiry before recording one firsthand observation.
                    args.put("incidentId", incidentId)
                }
                if (action == "handle_incident") {
                    val incidentId = input.optString("incidentId").trim()
                    val approach = input.optString("approach").trim().lowercase()
                    if (incidentId.isBlank() || !validIncident(incidentId, approach)) return null
                    args.put("incidentId", incidentId).put("approach", approach)
                }
                if (action == "visit_public_place") {
                    val location = input.optString("location").trim()
                    if (location.isBlank()) return null
                    args.put("location", location)
                }
                if (action == "use_home_item" || action == "use_location") {
                    val activityId = input.optString("activityId").trim()
                    if (activityId.isBlank()) return null
                    args.put("activityId", activityId)
                    if (action == "use_home_item") {
                        val itemId = input.optString("itemId").trim()
                        if (itemId.isBlank()) return null
                        args.put("itemId", itemId)
                    }
                    // A reading activity must choose a real book through read_book,
                    // otherwise "sat down to read" could fake having read content.
                    if (activityId in setOf("read_at_desk", "quiet_read", "window_read"))
                        return null
                }
                // Optional personal theme remains the character's own
                // subjective choice, not a device executor assigning a plot.
                input.optString("lifeSceneTitle").takeIf(String::isNotBlank)
                    ?.let { args.put("lifeSceneTitle", it.take(70)) }
                input.optString("lifeScene").takeIf(String::isNotBlank)
                    ?.let { args.put("lifeScene", it.take(500)) }
                Proposal("digital_world_action", args, "在数字世界做一件真实的小事")
            }
            else -> null
        }
    }

    /** Common accepted-decision dispatcher: private chat, group chat, phone and
     * autonomous loops all enter from CharacterInnerLifeStore, not UI screens.
     * This registers a choice; execution happens ONLY through ToolRouter.
     */
    fun offer(context: Context, characterId: String, appraisal: JSONObject?, evidenceId: String = ""): Boolean {
        if (characterId.isBlank()) return false
        val intended = appraisal?.optJSONObject("ownActivity") ?: return false
        // A role-authored reference is accepted only if it resolves to this
        // character's active motive; never infer ownership by similar prose.
        val linkedMotiveId = CharacterMotiveProgress.resolveMotiveId(
            CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives"),
            intended.optString("motiveId").ifBlank { appraisal.optString("motiveId") },
            intended.optString("motiveRef"), evidenceId,
        )
        if (intended.optString("stage").equals("considering", ignoreCase = true)) {
            return consider(context, characterId, intended, evidenceId, linkedMotiveId)
        }
        val available = if (intended.optString("action") == "reading")
            ReadingBackgroundBridge.theaterBooks(context, characterId) else emptyList()
        val books = available.mapTo(hashSetOf()) { it.id }
        val candidate = parse(
            intended, books, DigitalLifeProfileStore.isEnabled(characterId),
        ) { incidentId, approach ->
            DigitalWorldLifeEventStore.canHandle(characterId, incidentId, approach)
        } ?: return false
        // Independent display cannot be silently downgraded to the owner's
        // foreground screen. An absent authorization/pairing leaves the idea
        // unexecuted rather than switching contexts behind the owner's back.
        if (candidate.tool == "background_phone" &&
            CapabilityRegistry.independentBrowseExamples(context, characterId) == null) return false
        intended.optJSONObject("expectation")?.let { candidate.args.put("expectation", it) }
        // Keep an explicit scheduled-plan link even when this activity is executed
        // later via the shared private-life worker rather than a direct tool call.
        intended.optString("planId").takeIf(String::isNotBlank)?.let {
            candidate.args.put("planId", it)
        }
        val selected = if (candidate.tool == "read_book") {
            val title = available.firstOrNull { it.id == intended.optString("readingBookId") }?.title
                ?: return false
            candidate.copy(label = "翻开《${title.take(90)}》")
        } else if (candidate.args.optString("worldAction") == "handle_incident") {
            candidate.copy(label = "尝试处理数字世界里尚未解决的生活事件")
        } else candidate
        val whyNow = intended.optString("whyNow").trim().take(200)
        // A validated, explicitly chosen action must not disappear because the model
        // omitted an optional private explanation. Keep the actual reason if present.
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = prefs.getString("activity:$characterId", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        val now = System.currentTimeMillis()
        // Independent choices can coexist; each has a durable ID and worker below.
        if (previous?.optString("signature") == selected.signature &&
            now - (previous?.optLong("createdAt") ?: 0L) in 0L..REPEAT_WINDOW_MS) return false
        if (evidenceId.isNotBlank() && previous?.optString("evidenceId") == evidenceId) return false

        val id = UUID.randomUUID().toString()
        val record = JSONObject()
            .put("id", id).put("characterId", characterId)
            .put("signature", selected.signature).put("createdAt", now)
            .put("whyNow", whyNow).put("evidenceId", evidenceId.take(180))
            .put("motiveId", linkedMotiveId)
            .put("label", selected.label).put("tool", selected.tool)
            .put("args", selected.args).put("status", "pending")
        val previousId = previous?.optString("id").orEmpty()
        val editor = prefs.edit()
        // Migrate an already queued legacy record before replacing its 'latest' UI slot.
        if (previousId.isNotBlank() &&
            !prefs.contains("activity:$characterId:$previousId"))
            editor.putString("activity:$characterId:$previousId", previous.toString())
        if (!editor.putString("activity:$characterId:$id", record.toString())
                .putString("activity:$characterId", record.toString()).commit()) return false
        val work = OneTimeWorkRequestBuilder<CharacterSelfActivityWorker>()
            .setInitialDelay(8_000L, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putString("characterId", characterId)
                .putString("activityId", id).build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-self-activity-$characterId-$id", ExistingWorkPolicy.KEEP, work)
        return true
    }

    /**
     * An unfinished idea is a subjective, revocable option. It may trigger one
     * future autonomous deliberation, but never executes a tool on its own.
     */
    private fun consider(context: Context, characterId: String,
                         intent: JSONObject, evidenceId: String, motiveId: String): Boolean {
        val action = intent.optString("action").trim().lowercase()
        val reason = intent.optString("whyNow").trim().take(180)
        if (action !in setOf("reading", "solo_game", "game_invite", "digital_world",
                "browse_phone", "research", "moment", "friend_message", "group_message") ||
            !hasRealReason(reason)) return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = prefs.getString("considering:$characterId", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (old?.optString("evidenceId") == evidenceId && evidenceId.isNotBlank()) return false
        val now = System.currentTimeMillis()
        val record = JSONObject()
            .put("stage", "considering").put("action", action)
            .put("whyNow", reason).put("createdAt", now)
            .put("evidenceId", evidenceId.take(180)).put("motiveId", motiveId)
        // Keep a possible target/question for the next appraisal. This is
        // still only a private idea: neither a draft post nor a tool receipt.
        listOf("appName", "packageName", "query", "targetCharacterId", "groupId").forEach { key ->
            intent.optString(key).takeIf(String::isNotBlank)?.let {
                record.put(key, it.take(160))
            }
        }
        // Preserve an explicitly imagined game without choosing one for the role.
        if (action == "game_invite") {
            val gameId = intent.optString("gameId").trim().lowercase()
            if (gameId.isNotBlank()) {
                if (com.jiacimu.lulu.games.GameInvitationCatalog.title(gameId) == null) return false
                record.put("gameId", gameId)
            }
        }
        if (!prefs.edit().putString("considering:$characterId", record.toString()).commit()) return false
        ProactivePerceptionScheduler.scheduleOwnIdeaFollowThrough(context, characterId)
        return true
    }

    fun latestConsideration(context: Context, characterId: String): JSONObject? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("considering:$characterId", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.takeIf { System.currentTimeMillis() - it.optLong("createdAt") in 0L..(4 * 60 * 60_000L) }

    /** Only this fresh private-screen receipt can enter the continuous loop. */
    internal fun canContinuePrivateBrowse(args: JSONObject, receipt: JSONObject): Boolean =
        LuluBackgroundPhoneArgumentPolicy.privateBrowse(args) &&
            LuluBackgroundPhoneContinuation.hasFreshExecutionReceipt(receipt) &&
            receipt.optString("mode") == LuluBackgroundPhoneArgumentPolicy.INDEPENDENT_MODE &&
            receipt.optString("status") !in setOf("denied", "waiting_user") &&
            !receipt.optBoolean("needsHuman") &&
            receipt.optString("errorCode") != "new_user_input" &&
            args.optString("action") != "stop"

    internal fun privateBrowseGoal(args: JSONObject, reason: String): String = buildString {
        val app = args.optString("appName").ifBlank { args.optString("packageName") }
        appendLine("本人选择在独立后台屏探索：" + app)
        if (reason.isNotBlank()) appendLine("本人原来的理由：" + reason)
        args.optString("goal").takeIf(String::isNotBlank)?.let { appendLine("本人明确目标：" + it) }
        args.optString("query").takeIf(String::isNotBlank)?.let { appendLine("本人想了解的问题：" + it) }
        append("没有主人下达的任务也可以自主探索。打开应用只是准备；看真实内容、决定是否搜索、阅读或继续浏览，按本人实际兴趣决定结束。")
    }

    /** A successful physical receipt consumes its old consideration. */
    internal fun resolveConsideration(context: Context, characterId: String, action: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "considering:$characterId"
        val idea = prefs.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        val actual = when (action) {
            "read_book" -> "reading"
            "play_solo_game" -> "solo_game"
            "send_game_invite" -> "game_invite"
            "digital_world_action" -> "digital_world"
            "background_phone" -> "browse_phone"
            "web_search" -> "research"
            "publish_moment" -> "moment"
            "send_character_message" -> "friend_message"
            "send_group_message" -> "group_message"
            else -> action
        }
        if (actual == idea.optString("action")) prefs.edit().remove(key).commit()
    }

    fun latest(context: Context, characterId: String): JSONObject? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("activity:$characterId", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** WorkManager must read its OWN accepted intention, not the latest UI card. */
    internal fun byId(context: Context, characterId: String, id: String): JSONObject? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString("activity:$characterId:$id", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: latest(context, characterId)?.takeIf { it.optString("id") == id }
    }

    /** Removing an origin revokes queued intent; removing its tool receipt
     * also removes the cached completed summary from future model context. */
    internal fun invalidateEvidence(context: Context, evidenceId: String) {
        if (evidenceId.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("activity:") || it.startsWith("considering:") }.forEach { key ->
            val entry = prefs.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return@forEach
            val origin = entry.optString("evidenceId")
            val role = key.substringAfter(':').substringBefore(':')
            if (origin == evidenceId || origin.contains(":$evidenceId:") ||
                key.startsWith("activity:") && "tool-$role-self-activity-${entry.optString("id")}" == evidenceId)
                editor.remove(key)
        }
        editor.commit()
    }

    internal fun markRunning(context: Context, characterId: String, id: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "activity:$characterId:$id"
        val entry = byId(context, characterId, id) ?: return
        if (entry.optString("status") == "pending") {
            entry.put("status", "running")
            val editor = prefs.edit().putString(key, entry.toString())
            if (latest(context, characterId)?.optString("id") == id)
                editor.putString("activity:$characterId", entry.toString())
            editor.commit()
        }
    }

    internal fun markResult(context: Context, characterId: String, id: String,
                            success: Boolean, summary: String, attempted: Boolean = true) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "activity:$characterId:$id"
        val prior = byId(context, characterId, id) ?: return
        if (prior.optString("status") in setOf("completed", "failed")) return
        val finishedAt = Instant.now()
        prior.put("status", if (success) "completed" else "failed")
            .put("result", summary.take(240)).put("finishedAt", finishedAt.toString())
        val editor = prefs.edit().putString(key, prior.toString())
        if (latest(context, characterId)?.optString("id") == id)
            editor.putString("activity:$characterId", prior.toString())
        if (!editor.commit()) return
        if (attempted) CharacterInnerLifeStore.recordActionResult(
            characterId, prior.optString("motiveId"),
            "tool-$characterId-self-activity-$id",
            prior.optString("tool"), success, summary, finishedAt,
        )
        if (success) resolveConsideration(context, characterId, prior.optString("tool"))
    }
}

class CharacterSelfActivityWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("activityId").orEmpty()
        val characterId = inputData.getString("characterId").orEmpty()
        if (id.isBlank() || characterId.isBlank()) return Result.success()
        return try {
            initializeBackgroundRuntime(applicationContext)
            val entry = CharacterSelfActivityRuntime.byId(applicationContext, characterId, id)
                ?: return Result.success()
            if (entry.optString("status") !in setOf("pending", "running"))
                return Result.success()
            val elapsed = System.currentTimeMillis() - entry.optLong("createdAt")
            if (elapsed !in 0L..(60 * 60_000L)) {
                CharacterSelfActivityRuntime.markResult(applicationContext, characterId, id,
                    false, "行动意向已过时，没有假装执行", attempted = false)
                return Result.success()
            }
            // A paused/deleted motive revokes a still-pending linked action.
            // Unlinked activities retain their original behavior.
            val motiveId = entry.optString("motiveId")
            if (motiveId.isNotBlank() &&
                CharacterMotiveProgress.resolveMotiveId(
                    CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives"),
                    motiveId, "", "") != motiveId) {
                CharacterSelfActivityRuntime.markResult(applicationContext, characterId, id,
                    false, "原来的私人愿望已经暂停或不存在，没有执行", attempted = false)
                return Result.success()
            }
            // A character may decide to read while still talking on the phone.
            // Delay the physical action until the call releases ownership;
            // do not impersonate simultaneous unrelated activities.
            if (CompanionPresenceStore.isInCall(characterId)) return Result.retry()
            val tool = entry.optString("tool")
            val args = entry.optJSONObject("args") ?: JSONObject()
            val phone = tool == "background_phone"
            val requestId = "self-activity-$id"
            val connection = if (phone) {
                // Use the same role-specific chat model as the autonomous wake.
                if (LuluBackgroundPhoneSession.ownerHasPaused(applicationContext) ||
                    !LuluRolePhoneAuthorization.isGranted(applicationContext, characterId)) {
                    CharacterSelfActivityRuntime.markResult(applicationContext, characterId, id,
                        false, "主人停止或未授权独立手机探索", attempted = false)
                    return Result.success()
                }
                if (LuluBackgroundPhoneSession.runningWork.value.isNotEmpty()) return Result.retry()
                val archive = ScopedModelSelections.selectedCharacterChatArchiveId(
                    characterId, LuluAiServices.connectionStore.library.value)
                if (archive == null) {
                    CharacterSelfActivityRuntime.markResult(applicationContext, characterId, id,
                        false, "没有可用的角色聊天模型，未打开应用", attempted = false)
                    return Result.success()
                }
                LuluAiServices.connectionStore.resolveConnection(archive)
            } else null
            CharacterSelfActivityRuntime.markRunning(applicationContext, characterId, id)
            suspend fun executeActivity(): Pair<Boolean, String> {
                val raw = ToolRouter.execute(applicationContext, characterId, tool, args,
                    requestId = requestId, autonomousLifeTurn = true,
                    reason = entry.optString("whyNow"), motiveId = motiveId,
                    causeEvidenceId = entry.optString("evidenceId"))
                val outcome = JSONObject(raw)
                val firstSummary = outcome.optString("summary").ifBlank {
                    outcome.optString("error").ifBlank { "执行器没有确认结果" }
                }
                if (!phone) return outcome.optBoolean("success") to firstSummary
                val frame = LuluScreenFrameHandoff.take(characterId, requestId)
                if (connection == null ||
                    !CharacterSelfActivityRuntime.canContinuePrivateBrowse(args, outcome)) {
                    return false to ("自主探索没有进入连续操作；第一步真实回执：" + firstSummary)
                }
                // The same worker now follows every actual frame, without waiting
                // for the next five-minute perception or re-launching the app.
                val continuation = LuluBackgroundPhoneContinuation.continueFrom(
                    context = applicationContext, characterId = characterId,
                    connection = connection, title = "本人手机探索",
                    requestId = requestId, userText = "",
                    roleReason = CharacterSelfActivityRuntime.privateBrowseGoal(args, entry.optString("whyNow")),
                    initialArgs = args, initialReceipt = raw, initialImage = frame,
                    userRequested = false,
                    shouldYield = {
                        CompanionPresenceStore.isInCall(characterId) ||
                            CharacterSelfActivityRuntime.byId(applicationContext, characterId, id) == null
                    },
                )
                val done = continuation.finishedByRole &&
                    (outcome.optBoolean("targetWindowVerified") || continuation.actions > 0)
                return done to ("自主探索额外实际执行" + continuation.actions + "步；" +
                    if (done) "本人决定结束；" + continuation.notes.takeLast(180)
                    else "未完成或已暂缓；" + continuation.notes.takeLast(180))
            }
            val (success, summary) = if (phone)
                LuluBackgroundPhoneSession.duringWork(applicationContext, characterId) { executeActivity() }
            else executeActivity()
            CharacterSelfActivityRuntime.markResult(applicationContext, characterId, id, success, summary)
            // The factual tool receipt precedes any psychological conclusion.
            // Decisions remain private, revisable records; only executor proof can
            // say an action actually took place.
            CharacterInnerLifeStore.recordDecision(
                characterId = characterId, decisionId = "self-activity-$id",
                selectedAction = entry.optString("tool"),
                reason = entry.optString("whyNow"),
                chosenMotiveId = entry.optString("motiveId"),
                alternatives = null, outcome = summary, succeeded = success,
                actionSignature = entry.optString("signature"),
                causalEvidenceId = entry.optString("evidenceId"),
            )
            // Phone continuation already performed its own immediate same-role
            // perception/learning; avoid a duplicate wake just for opening an app.
            if (success && !phone) ProactivePerceptionScheduler.scheduleActionFollowThrough(
                applicationContext, characterId, id,
            )
            Result.success()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            // ToolRouter deduplicates using the stable requestId, even if WorkManager retries.
            if (runAttemptCount < 1) Result.retry() else {
                CharacterSelfActivityRuntime.markResult(applicationContext, characterId, id,
                    false, "本次活动执行中断：${error.message.orEmpty().take(100)}")
                Result.failure()
            }
        }
    }
}
