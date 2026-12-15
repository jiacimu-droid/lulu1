package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/** Conservative cross-store deduplication; similar topics are not automatically the same goal. */
internal fun sameCharacterMotive(first: String, second: String): Boolean {
    val a = first.lowercase().filter(Char::isLetterOrDigit)
    val b = second.lowercase().filter(Char::isLetterOrDigit)
    return a.isNotBlank() && b.isNotBlank() &&
        (a == b || (a.length >= 8 && b.length >= 8 &&
            kotlin.math.abs(a.length - b.length) <= 12 && (a.contains(b) || b.contains(a))))
}

/** Sending the complete legacy outcome JSONArray on every decision caused unbounded
 * prompt growth. Keep the last actual outcome and its status; earlier receipts
 * remain intact in the original durable JSON and can be recalled from history. */
internal fun legacyIntentionLastOutcome(outcomes: JSONArray?): String {
    val last = outcomes?.optJSONObject((outcomes.length() - 1).coerceAtLeast(0))
        ?: return "尚无历史动作回执。"
    return "最近一次历史动作（不证明愿望已完成）：动作=${last.optString("action").take(160)}；" +
        "成功=${last.optBoolean("success")}；结果=${last.optString("summary").take(300)}"
}

/** Subjective motives are never evidence of an action or a fulfilled promise. */
object CharacterLifeStore {
    @Volatile private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null
    private val mutable = MutableStateFlow<Map<String, String>>(emptyMap())
    val states = mutable.asStateFlow()
    private val giftSubscribers = mutableMapOf<String, Int>()
    private val mutableGiftViews = MutableStateFlow<Map<String, WorkshopHtmlWorks.GiftViewSnapshot>>(emptyMap())
    internal val giftViews = mutableGiftViews.asStateFlow()

    @Synchronized internal fun subscribeGiftView(role: String) {
        val count = giftSubscribers[role] ?: 0
        giftSubscribers[role] = count + 1
        if (count == 0) {
            val raw = mutable.value[role] ?: "{}"
            mutableGiftViews.value = mutableGiftViews.value + (role to WorkshopHtmlWorks.giftViewSnapshot(raw, state(role)))
        }
    }

    @Synchronized internal fun unsubscribeGiftView(role: String) {
        val count = giftSubscribers[role] ?: return
        if (count > 1) giftSubscribers[role] = count - 1
        else {
            giftSubscribers.remove(role)
            mutableGiftViews.value = mutableGiftViews.value - role
        }
    }

    @Synchronized fun initialize(context: Context) {
        val application = context.applicationContext
        val currentPreferences = application.getSharedPreferences("lulu_character_life", Context.MODE_PRIVATE)
        // Initialization is repeatable. In particular, Robolectric creates new
        // Application contexts across tests while Kotlin object singletons may
        // survive; retaining the prior context's preferences makes state()
        // diverge from what the current app actually persisted.
        // Rebind and reload only when the preference source changes.
        if (prefs !== currentPreferences) {
            prefs = currentPreferences
            mutable.value = currentPreferences.all.mapNotNull { (key, value) ->
                (value as? String)?.let { key to it }
            }.toMap()
            // No role is parsed on cold start without a registered GiftCard.
            mutableGiftViews.value = giftSubscribers.keys.associateWith { role ->
                WorkshopHtmlWorks.giftViewSnapshot(mutable.value[role] ?: "{}", state(role))
            }
        }
        appContext = application
        // Profile and relationships are owned by each local install.
        // Never import or rewrite the developer's historical personal contacts.

    }

    // Existing profiles are read directly from local durable storage.
    // This app no longer ships personal characters, rewrites identities, or applies presets.

    fun state(characterId: String): JSONObject = runCatching {
        JSONObject(mutable.value[characterId] ?: "{}")
    }.getOrDefault(JSONObject()).also { root ->
        root.optJSONObject("intention")?.let { goal ->
            if (goal.optString("stage").isBlank()) goal.put("stage", "considering")
        }
    }

    /** Digital body is one optional section of the EXISTING role life record. */
    fun bodyStorageReady(): Boolean = prefs != null

    fun bodyState(characterId: String): JSONObject? = state(characterId).optJSONObject("embodiedBody")
    fun lastBodyChange(characterId: String): JSONObject? = state(characterId).optJSONObject("embodiedBodyChange")

    @Synchronized fun saveBodyState(
        characterId: String, value: JSONObject, cause: String = "时间自然推移",
    ) {
        if (prefs == null || characterId.isBlank()) return
        val root = state(characterId)
        val previous = root.optJSONObject("embodiedBody")
        if (previous != null && listOf("comfort", "boredom")
                .any { kotlin.math.abs(previous.optDouble(it) - value.optDouble(it)) >= 0.5 }) {
            root.put("embodiedBodyChange", JSONObject()
                .put("before", JSONObject(previous.toString()).apply { remove("energy"); remove("sleepPressure") })
                .put("after", JSONObject(value.toString()))
                .put("cause", cause)
                .put("at", value.optString("lastAt")))
        }
        root.put("embodiedBody", value)
        save(characterId, root)
    }

    @Synchronized fun clearBodyState(characterId: String) {
        if (prefs == null || characterId.isBlank()) return
        val root = state(characterId)
        if (!root.has("embodiedBody")) return
        root.remove("embodiedBody")
        root.remove("embodiedBodyChange")
        save(characterId, root)
    }

    /** Display preferences for the person's existing social account, not a new identity store.
     * The action executor supplies a verified preset or a real visible image reference.
     */
    @Synchronized fun setPhoneMomentsCover(
        characterId: String, preset: String, postId: String = "",
    ): Boolean {
        if (prefs == null || characterId.isBlank() || preset !in setOf(
                "night", "sky", "forest", "rose", "ocean", "sunset", "photo",
            )) return false
        if (preset == "photo" && postId.isBlank()) return false
        val root = state(characterId)
        val old = root.optJSONObject("phoneAppearance")
        if (old?.optString("momentsCover") == preset &&
            old?.optString("momentsPhotoPostId") == postId) return false
        root.put("phoneAppearance", JSONObject()
            .put("momentsCover", preset)
            .put("momentsPhotoPostId", if (preset == "photo") postId else "")
            .put("updatedAt", Instant.now().toString()))
        save(characterId, root)
        return true
    }

    /** The character's own memo pad is a section of the existing durable life record.
     * These notes are neither executed tasks nor proof of real-world events.
     * The caller decides what to write; no automatic note generation. */
    fun phoneMemos(characterId: String): List<JSONObject> {
        val notes = state(characterId).optJSONArray("phoneMemos")
        return (0 until (notes?.length() ?: 0))
            .mapNotNull { index -> notes?.optJSONObject(index) }
    }

    fun recentPhoneMemos(characterId: String): List<JSONObject> =
        phoneMemos(characterId).sortedByDescending { it.optString("updatedAt") }

    @Synchronized internal fun recordReportedMemoryUse(characterId: String, raw: String,
        injected: Collection<String>, presented: List<com.jiacimu.lulu.core.MemoryEntry>,
        now: Instant = Instant.now()) {
        if (prefs == null || characterId.isBlank() || characterId.startsWith("resident:")) return
        val root = state(characterId)
        if (PersonalMemoryRecall.observeReportedUse(characterId,root,raw,injected,presented,now)) save(characterId,root)
    }

    @Synchronized internal fun recordConsolidatedMemoryLink(
        characterId: String,
        fromMemoryId: String,
        toMemoryId: String,
        why: String,
        now: Instant = Instant.now(),
        expected: Map<String, com.jiacimu.lulu.core.MemoryEntry>? = null,
    ): Boolean {
        if (prefs == null || characterId.isBlank()) return false
        val root = state(characterId)
        val changed = PersonalMemoryRecall.linkConsolidatedAssociation(
            characterId, root, fromMemoryId, toMemoryId, why, now, expected = expected)
        if (changed) save(characterId, root)
        return changed
    }

    /** Own tools and associations share the existing per-role durable life record. */
    @Synchronized internal fun executeWorkshop(characterId: String, args: JSONObject): JSONObject =
        applyWorkshop(characterId) { args }

    @Synchronized internal fun confirmWorkshopRemoval(
        characterId: String, target: WorkshopHtmlWorks.Removal,
    ): JSONObject = applyWorkshop(characterId) { root -> target.checkedArgs(characterId, root) }

    // Both callers own this same monitor through validation, mutation and save.
    private fun applyWorkshop(characterId: String, args: (JSONObject) -> JSONObject): JSONObject {
        require(prefs != null && characterId.isNotBlank()) { "角色工坊尚未初始化" }
        val root = state(characterId)
        val (result, changed) = SelfWorkshop.execute(characterId, root, args(root))
        if (changed) {
            save(characterId, root)
            if (characterId in giftSubscribers) {
                val raw = mutable.value.getValue(characterId)
                val old = mutableGiftViews.value
                mutableGiftViews.value = old + (characterId to
                    WorkshopHtmlWorks.giftViewSnapshot(raw, root, old[characterId]))
            }
        }
        return result
    }

    /** First-class active recall over the role's own memories, raw timeline and graph links. */
    @Synchronized internal fun executeRecallMemory(characterId: String, args: JSONObject): JSONObject {
        require(prefs != null && characterId.isNotBlank()) { "角色记忆尚未初始化" }
        val root = state(characterId)
        val (result, changed) = PersonalMemoryRecall.recallActive(characterId, root, args)
        if (changed) save(characterId, root)
        return result
    }

    /** Same store and role ownership for create, read and in-place partial edits. */
    @Synchronized fun executePhoneMemo(characterId: String, args: JSONObject): JSONObject {
        require(prefs != null && characterId.isNotBlank()) { "角色备忘录尚未初始化" }
        val id = args.optString("memoId").trim()
        val op = args.optString("op").ifBlank { if (id.isBlank()) "create" else "update" }
        val result = JSONObject().put("success", true).put("status", "succeeded")
        if (op == "list") {
            val query = args.optString("query").trim()
            val matches = recentPhoneMemos(characterId).filter {
                query.isBlank() || it.optString("title").contains(query, ignoreCase = true) ||
                    it.optString("content").contains(query, ignoreCase = true)
            }
            val offset = args.optInt("offset", 0).coerceIn(0, matches.size)
            val page = matches.drop(offset).take(12)
            val notes = JSONArray()
            page.forEach { note ->
                notes.put(JSONObject().put("memoId", note.optString("id"))
                    .put("title", note.optString("title")).put("kind", note.optString("kind"))
                    .put("updatedAt", note.optString("updatedAt"))
                    .put("preview", note.optString("content").take(240)))
            }
            return result.put("memos", notes).put("total", matches.size)
                .put("nextOffset", if (offset + page.size < matches.size) offset + page.size else JSONObject.NULL)
                .put("summary", "已查询本人备忘录")
        }
        require(op in setOf("create", "read", "update")) { "未知备忘录操作" }
        val previous = if (op == "create") {
            require(id.isBlank()) { "新增不应指定旧备忘录ID；修改请用 update" }
            null
        } else {
            require(id.isNotBlank()) { "请先查询并指定真实 memoId，不会自动新建" }
            phoneMemos(characterId).firstOrNull { it.optString("id") == id }
                ?: error("无法读取或修改不属于本角色的备忘录")
        }
        if (op == "read") return result.put("memoId", id).put("memo", previous)
            .put("summary", "已读取本人备忘录原文")
        if (op == "update") require(listOf("title", "content", "kind").any { args.has(it) && !args.isNull(it) }) {
            "请提供需要修改的字段"
        }
        fun field(key: String, default: String = ""): String =
            if (args.has(key) && !args.isNull(key)) args.getString(key)
            else previous?.optString(key, default) ?: default
        val note = writePhoneMemo(characterId, field("title"), field("content"),
            field("kind", "memo").ifBlank { "memo" }, id)
        return result.put("memoId", note.getString("id")).put("memo", note)
            .put("summary", (if (op == "update") "已修改原备忘录：" else "已保存到自己的备忘录：") + note.getString("title"))
    }

    /** Small shared projection; full notes are fetched only when needed. */
    fun phoneMemoContext(characterId: String): String {
        val notes = recentPhoneMemos(characterId).take(4)
        if (notes.isEmpty()) return ""
        return buildString {
            appendLine("【本人最近修改的手机备忘录｜更正旧事项应修改原条目，不重复新建】")
            notes.forEach { note ->
                appendLine("memoId=${note.optString("id")}；标题=${note.optString("title")}；类别=${note.optString("kind")}；摘要=${note.optString("content").take(240)}")
            }
        }.trim()
    }

    @Synchronized fun writePhoneMemo(
        characterId: String, title: String, content: String,
        kind: String = "memo", memoId: String = "",
    ): JSONObject {
        require(prefs != null && characterId.isNotBlank()) { "角色备忘录尚未初始化" }
        val heading = title.trim()
        val body = content.trim()
        require(heading.isNotBlank() && heading.length <= 90) { "备忘录标题须为1至90字" }
        require(body.isNotBlank() && body.length <= 5_000) { "备忘录正文须为1至5000字" }
        require(kind in setOf("memo", "life", "responsibility")) { "备忘录类型无效" }
        val root = state(characterId)
        val notes = root.optJSONArray("phoneMemos") ?: JSONArray()
        val index = (0 until notes.length()).firstOrNull { i ->
            notes.optJSONObject(i)?.optString("id") == memoId && memoId.isNotBlank()
        }
        require(memoId.isBlank() || index != null) { "无法修改不属于本角色的备忘录" }
        val previous = index?.let(notes::optJSONObject)
        val timestamp = Instant.now().toString()
        val note = JSONObject()
            .put("id", previous?.optString("id") ?: java.util.UUID.randomUUID().toString())
            .put("title", heading).put("content", body).put("kind", kind)
            .put("createdAt", previous?.optString("createdAt")?.ifBlank { timestamp } ?: timestamp)
            .put("updatedAt", timestamp)
            .put("author", "character")
        if (index != null) notes.put(index, note) else notes.put(note)
        root.put("phoneMemos", notes)
        save(characterId, root)
        return JSONObject(note.toString())
    }

    /** User-authored per-person relationship baseline. It is separate from the
     * evidence-backed, changeable subjective bonds in CharacterInnerLifeStore.
     * An empty saved entry is intentional and must not be reseeded on launch.
     */
    @Synchronized fun setRelationshipAgreement(
        characterId: String, targetId: String, title: String, details: String,
    ): Boolean {
        if (prefs == null) return false
        val target = targetId.trim()
        if (target.isBlank() || target == characterId || target.length > 120) return false
        val root = state(characterId)
        val all = root.optJSONObject("relationshipAgreements") ?: JSONObject()
        val entry = JSONObject()
            // These are authored relationship boundaries, not a display preview.
            // Preserve the final conditions and negations in the single durable source.
            .put("title", title.trim())
            .put("details", details.trim())
            .put("updatedAt", Instant.now().toString())
        all.put(target, entry)
        root.put("relationshipAgreements", all)
        save(characterId, root)
        return true
    }

    /**
     * Keep the old source until the real character atomically owns the text
     * and its receipt. Do not hold the life monitor while acquiring settings.
     */
    fun mergeLegacyProfileIntoPersona(characterId: String): Boolean {
        if (characterId.isBlank()) return false
        val (storage, app, fields) = synchronized(this) {
            val source = prefs ?: return false
            val root = migrationRoot(source, characterId) ?: return false
            Triple(source, appContext ?: return false, LegacyPersonaFields.read(characterId, root) ?: return false)
        }
        val people = MigratedDomainStores.characters
        val accepted = people.acceptLegacyProfile(app, fields) {
            // Lock-free source qualification only. Re-read under our lock for cleanup below.
            val root = migrationRoot(storage, characterId)
            root != null && LegacyPersonaFields.read(characterId, root)?.values == fields.values
        } ?: return false

        synchronized(this) {
            if (people.isDeleted(characterId) || characterId !in people.settings.value) return false
            val root = migrationRoot(storage, characterId) ?: return false
            val latest = LegacyPersonaFields.read(characterId, root) ?: return false
            val remove = accepted.filter { key -> latest.values[key] == fields.values[key] }
            if (remove.isEmpty() && latest.values.isNotEmpty()) return false
            remove.forEach { root.getJSONObject("profile").remove(it) }
            // New or changed values stay visible at source, never retired under an old receipt.
            if (remove.size == latest.values.size) root.put(LegacyPersonaFields.DONE, true)

            val before = mutable.value[characterId] ?: return false
            val next = root.toString()
            val ok = runCatching { storage.edit().putString(characterId, next).commit() }.getOrDefault(false)
            // A failed SharedPreferences commit can still mutate its process cache.
            val echoed = runCatching { storage.getString(characterId, null) == next }.getOrDefault(false)
            if (!ok) {
                if (echoed && mutable.value[characterId] == before)
                    runCatching { storage.edit().putString(characterId, before).commit() }
                return false
            }
            if (prefs !== storage || !echoed || mutable.value[characterId] != before) return false
            mutable.value = mutable.value + (characterId to next)
            return remove.isNotEmpty()
        }
    }

    private fun migrationRoot(storage: android.content.SharedPreferences, id: String): JSONObject? {
        if (prefs !== storage) return null
        val raw = mutable.value[id] ?: return null
        // state() is deliberately lenient for UI; it must not normalize this write.
        return runCatching { if (storage.getString(id, null) == raw) JSONObject(raw) else null }.getOrNull()
    }

    fun setProfile(characterId: String, key: String, value: String) {
        require(key in CharacterProfileSchema.allKnownKeys)
        synchronized(this) {
            val root = state(characterId)
            val profile = root.optJSONObject("profile") ?: JSONObject()
            profile.put(key, value)
            root.put("profile", profile)
            save(characterId, root)
        }
        // Do not hold the life-store monitor while acquiring the growth ledger.
        // All owner writes (including import/autofill) supersede just this field.
        CharacterDevelopmentStore.retireFieldForOwnerEdit(characterId, key)
    }

    @Synchronized fun setExpressionPreference(characterId: String, key: String, value: String) {
        require(key in setOf("kaomoji", "stickers"))
        require(CharacterExpressionPreferences.choices.any { it.first == value })
        val root = state(characterId)
        val preferences = root.optJSONObject("expressionPreferences") ?: JSONObject()
        preferences.put(key, value)
        root.put("expressionPreferences", preferences)
        save(characterId, root)
    }

    /**
     * Role-owned social names: a private remark for the user and a changeable screen nickname.
     * Neither alters the user's profile or the character's canonical identity.
     * Returning false means there was no effective change.
     */
    @Synchronized fun setSocialName(characterId: String, key: String, value: String): Boolean {
        require(key == "userRemark" || key == "selfNickname" || key == "preferredAddress")
        val name = value.trim().replace(Regex("[\\r\\n\\t]+"), " ").take(24)
        val root = state(characterId)
        val names = root.optJSONObject("socialNames") ?: JSONObject()
        if (names.optString(key) == name && (key != "preferredAddress" ||
            names.optBoolean("preferredAddressManual", false))) return false
        if (name.isBlank()) names.remove(key) else names.put(key, name)
        if (key == "preferredAddress") {
            names.put("preferredAddressManual", true)
            names.remove("preferredAddressSourceId")
        }
        root.put("socialNames", names)
        save(characterId, root)
        return true
    }

    /** User's explicitly stated preferred spoken address, sourced to their original message. */
    @Synchronized fun observePreferredAddress(characterId: String, name: String, eventId: String) {
        if (name.isBlank() || eventId.isBlank() || characterId.isBlank()) return
        val root = state(characterId)
        val names = root.optJSONObject("socialNames") ?: JSONObject()
        if (names.optBoolean("preferredAddressManual", false)) return
        if (names.optString("preferredAddress") == name &&
            names.optString("preferredAddressSourceId") == eventId) return
        names.put("preferredAddress", name.take(24))
            .put("preferredAddressSourceId", eventId)
        root.put("socialNames", names)
        save(characterId, root)
    }

    @Synchronized fun clearObservedPreferredAddress(characterId: String) {
        val root = state(characterId)
        val names = root.optJSONObject("socialNames") ?: return
        if (names.optBoolean("preferredAddressManual", false) ||
            !names.has("preferredAddressSourceId")) return
        names.remove("preferredAddress")
        names.remove("preferredAddressSourceId")
        root.put("socialNames", names)
        save(characterId, root)
    }

    @Synchronized fun followObservedPreferredAddress(characterId: String) {
        val root = state(characterId)
        val names = root.optJSONObject("socialNames") ?: JSONObject()
        names.remove("preferredAddressManual")
        names.remove("preferredAddress")
        names.remove("preferredAddressSourceId")
        root.put("socialNames", names)
        save(characterId, root)
    }

    /**
     * Keeps one short-lived, character-owned emotional afterglow tied to an actual observed input.
     * The model supplies only a subjective reaction; the caller supplies the real trigger.
     * This state is not a world event, a promise, or a completed action.
     */
    @Synchronized fun recordAfterglow(
        characterId: String,
        evidenceAnchor: String,
        proposal: JSONObject?,
        now: Instant = Instant.now(),
        evidenceId: String = "",
    ) {
        if (proposal == null) return
        val anchor = evidenceAnchor.trim().replace(Regex("\\s+"), " ").take(180)
        val feeling = proposal.optString("feeling").trim().take(220)
        if (characterId.isBlank() || anchor.isBlank() || feeling.isBlank()) return
        val impulse = proposal.optString("impulse").trim().take(180)
        val holdHours = proposal.optInt("holdHours", 4).coerceIn(1, 48)
        val root = state(characterId)
        val old = root.optJSONObject("afterglow")
        if (evidenceId.isNotBlank() && old?.optString("evidenceId") == evidenceId) return
        if (old?.optString("anchor") == anchor && old?.optString("feeling") == feeling) return
        root.put("afterglow", JSONObject()
            .put("anchor", anchor).put("evidenceId", evidenceId).put("feeling", feeling).put("impulse", impulse)
            .put("startedAt", now.toString())
            .put("expiresAt", now.plusSeconds(holdHours.toLong() * 3_600).toString()))
        save(characterId, root)
    }

    fun afterglowContext(characterId: String, now: Instant = Instant.now()): String {
        val afterglow = state(characterId).optJSONObject("afterglow") ?: return ""
        val started = runCatching { Instant.parse(afterglow.optString("startedAt")) }.getOrNull() ?: return ""
        val expires = runCatching { Instant.parse(afterglow.optString("expiresAt")) }.getOrNull() ?: return ""
        if (!now.isBefore(expires) || now.isBefore(started)) return ""
        val elapsed = Duration.between(started, now).toMinutes().coerceAtLeast(0)
        return buildString {
            appendLine("【尚有余波的主观感受｜已过约${elapsed}分钟，不是新事实或行动指令】")
            appendLine("真实触发片段：${afterglow.optString("anchor")}")
            appendLine("当时第一反应：${afterglow.optString("feeling")}")
            afterglow.optString("impulse").takeIf(String::isNotBlank)?.let {
                appendLine("当时想做又未必做的事：$it")
            }
            appendLine("结合后来真实反馈和经过的时间决定是否仍在意；不必复述心声、重复行动或延续原来的强度。")
        }.trim()
    }

    /** Apply this role\u0027s CURRENT chosen intention, without any bundled persona migrations. */
    @Synchronized fun consider(characterId: String, proposal: JSONObject?, now: Instant = Instant.now()) {
        if (proposal == null) return
        val root = state(characterId)
        val existing = root.optJSONObject("intention")
        if (existing != null) {
            if (proposal.optString("disposition") == "release" &&
                proposal.optString("id") == existing.optString("createdAt") && proposal.optString("reason").isNotBlank()) {
                existing.put("stage", "released").put("endedAt", now.toString())
                existing.put("releaseReason", proposal.optString("reason").take(300))
                root.put("previousIntention", existing)
                root.remove("intention")
                save(characterId, root)
                cancelGoalReview(characterId)
            }
            val transition = proposal.optString("disposition")
            if (transition in setOf("decide", "pause", "resume") &&
                proposal.optString("id") == existing.optString("createdAt") &&
                proposal.optString("reason").isNotBlank() &&
                !(existing.optString("stage") == "executing" && transition != "pause")) {
                existing.put("stage", when (transition) {
                    "decide" -> "decided"
                    "pause" -> "paused"
                    else -> "considering"
                }).put("stageReason", proposal.optString("reason").take(220))
                    .put("updatedAt", now.toString())
                if (proposal.has("nextStep")) existing.put("nextStep", proposal.optString("nextStep").trim().take(300))
                save(characterId, root)
                if (transition == "resume" && existing.optBoolean("userRequestedSpace")) {
                    // An explicit later conversation may repair the boundary,
                    // but a timer itself cannot silently overrule user space.
                    if (existing.optString("lastUserEvidenceId").isNotBlank())
                        existing.remove("userRequestedSpace")
                    save(characterId, root)
                }
                if (transition == "pause") cancelGoalReview(characterId)
                else scheduleGoalReview(characterId, existing)
            }
            if (proposal.optString("disposition") == "update" &&
                proposal.optString("id") == existing.optString("createdAt") && proposal.optString("reason").isNotBlank()) {
                val aim = proposal.optString("aim").trim().take(300)
                val motive = proposal.optString("motive").trim().take(300)
                if (aim.isNotBlank() && motive.isNotBlank()) {
                    existing.put("aim", aim).put("motive", motive)
                        .put("updatedAt", now.toString()).put("changeReason", proposal.optString("reason").take(300))
                    if (proposal.has("nextStep")) existing.put("nextStep", proposal.optString("nextStep").trim().take(300))
                    save(characterId, root)
                }
            }
            return
        }
        val aim = proposal.optString("aim").trim().take(300)
        val motive = proposal.optString("motive").trim().take(300)
        if (aim.isBlank() || motive.isBlank()) return
        val innerMotives = CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives")
        if ((0 until (innerMotives?.length() ?: 0)).any { index ->
                sameCharacterMotive(innerMotives?.optJSONObject(index)?.optString("aim").orEmpty(), aim)
            }) return
        if (root.optJSONObject("previousIntention")?.let { it.optString("aim") == aim && it.optString("releaseReason") == "用户结束这件事" } == true) return
        root.put("intention", JSONObject().put("aim", aim).put("motive", motive)
            .put("createdAt", now.toString()).put("stage", "considering").put("outcomes", JSONArray())
            .put("nextStep", proposal.optString("nextStep").trim().take(300)).apply {
                GoalFollowUpPolicy.initialReview(proposal, now)?.let {
                    put("nextReviewAt", it.toString())
                }
            })
        save(characterId, root)
        scheduleGoalReview(characterId, root.optJSONObject("intention"))
    }

    /** Only the executor supplies outcomes. Silence and affectionate wording are not progress. */
    @Synchronized fun recordOutcome(characterId: String, receiptId: String, action: String,
        success: Boolean, summary: String, now: Instant = Instant.now()) {
        val root = state(characterId)
        val intention = root.optJSONObject("intention") ?: return
        if (action == "silent") return
        val outcomes = intention.optJSONArray("outcomes") ?: JSONArray()
        if ((0 until outcomes.length()).any { outcomes.getJSONObject(it).optString("id") == receiptId }) return
        val next = JSONArray()
        for (i in maxOf(0, outcomes.length() - 11) until outcomes.length()) next.put(outcomes.getJSONObject(i))
        next.put(JSONObject().put("id", receiptId).put("action", action).put("success", success)
            .put("summary", summary.take(800)).put("at", now.toString()))
        intention.put("outcomes", next)
        save(characterId, root)
    }

    /** Only this desired action's actual executor receipt can advance this same active wish. */
    @Synchronized fun markExecuting(characterId: String, intentionId: String,
        receiptId: String, action: String, now: Instant = Instant.now()): Boolean {
        if (intentionId.isBlank() || receiptId.isBlank() || action.isBlank()) return false
        val root = state(characterId)
        val goal = root.optJSONObject("intention") ?: return false
        if (goal.optString("createdAt") != intentionId || goal.optString("stage") == "paused") return false
        if (goal.optString("stage") == "executing" &&
            goal.optString("actionAttemptId") != receiptId) return false
        goal.put("stage", "executing").put("actionAttemptId", receiptId)
            .put("lastSelectedAction", action.take(80)).put("updatedAt", now.toString())
        save(characterId, root)
        return true
    }

    /** A real action can succeed without completing the longer-term goal. */
    @Synchronized fun recordLinkedOutcome(characterId: String, intentionId: String,
        receiptId: String, action: String, success: Boolean, summary: String,
        now: Instant = Instant.now()): Boolean {
        if (intentionId.isBlank() || receiptId.isBlank()) return false
        val goal = state(characterId).optJSONObject("intention") ?: return false
        if (goal.optString("createdAt") != intentionId ||
            goal.optString("actionAttemptId") != receiptId ||
            goal.optString("stage") !in setOf("executing", "paused")) return false
        val paused = goal.optString("stage") == "paused"
        recordOutcome(characterId, receiptId, action, success, summary, now)
        val root = state(characterId)
        val updated = root.optJSONObject("intention") ?: return false
        updated.put("stage", if (paused) "paused" else if (success) "following_up" else "blocked")
            .put("lastActionSuccess", success).put("updatedAt", now.toString())
        if (success && GoalFollowUpPolicy.outwardAction(action)) {
            val unanswered = updated.optInt("unansweredContactAttempts", 0) + 1
            updated.put("unansweredContactAttempts", unanswered)
                .put("lastContactAt", now.toString())
                .remove("lastUserEvidenceId")
            val next = if (paused) null
                else GoalFollowUpPolicy.afterReceipt(action, success, unanswered, now)
            if (next != null) updated.put("nextReviewAt", next.toString())
            else updated.remove("nextReviewAt")
        }
        save(characterId, root)
        scheduleGoalReview(characterId, updated)
        return true
    }

    /** One durable goal check belongs to the current intention, not a second personality store. */
    private fun scheduleGoalReview(characterId: String, goal: JSONObject?) {
        val at = goal?.optString("nextReviewAt")?.takeIf(String::isNotBlank)
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val id = goal?.optString("createdAt").orEmpty()
        val context = appContext ?: return
        if (at == null || id.isBlank() ||
            goal?.optString("stage") in setOf("paused", "released", "completed")) {
            runCatching { ProactivePerceptionScheduler.cancelGoalReview(context, characterId) }
            return
        }
        runCatching { ProactivePerceptionScheduler.scheduleGoalReview(context, characterId, id, at) }
    }

    private fun cancelGoalReview(characterId: String) {
        appContext?.let { runCatching { ProactivePerceptionScheduler.cancelGoalReview(it, characterId) } }
    }

    /** A real user message takes priority over a stale timed check; never infer forgiveness. */
    @Synchronized fun observeUserGoalEvidence(characterId: String, evidenceId: String,
        text: String, now: Instant = Instant.now()) {
        if (evidenceId.isBlank()) return
        // A user-confirmed ending is a later fact. Apply it to the SAME inner-life
        // stores before evaluating any legacy goal, even when no legacy goal exists.
        val explicitlySettled = RelationshipRepairContinuity.userExplicitlySettled(text)
        if (explicitlySettled) {
            CharacterInnerLifeStore.observeExplicitRepairSettlement(
                characterId, evidenceId, text, now)
        }
        val root = state(characterId)
        val goal = root.optJSONObject("intention") ?: return
        if (goal.optString("lastUserEvidenceId") == evidenceId) return
        val startedAt = runCatching { Instant.parse(goal.optString("createdAt")) }.getOrNull()
        val latestFeedbackAt = runCatching {
            Instant.parse(goal.optString("lastUserEvidenceAt"))
        }.getOrNull()
        // Backfilled older replies cannot cancel a current goal review.
        if ((startedAt != null && now.isBefore(startedAt)) ||
            (latestFeedbackAt != null && now.isBefore(latestFeedbackAt))) return
        if (explicitlySettled &&
            RelationshipRepairContinuity.isRepairGoal(goal.optString("aim")) &&
            RelationshipRepairContinuity.eligiblePriorState(
                goal.optString("createdAt"), goal.optString("updatedAt"), now)) {
            root.put("previousIntention", JSONObject(goal.toString())
                .put("stage", "completed")
                .put("endedAt", now.toString())
                .put("completionEvidenceId", evidenceId)
                .put("releaseReason", "用户明确表示本次关系矛盾已说开"))
            root.remove("intention")
            save(characterId, root)
            cancelGoalReview(characterId)
            return
        }
        goal.put("lastUserEvidenceId", evidenceId)
            .put("lastUserEvidenceAt", now.toString())
            .put("unansweredContactAttempts", 0)
        goal.remove("nextReviewAt")
        if (GoalFollowUpPolicy.hasRequestedSpace(text)) {
            goal.put("stage", "paused")
                .put("userRequestedSpace", true)
                .put("stageReason", "用户明确要求暂时不要联系，等待其主动恢复")
        }
        save(characterId, root)
        cancelGoalReview(characterId)
    }

    /** Atomically claim the exact persisted goal review, rejecting stale work items. */
    @Synchronized fun claimGoalReview(characterId: String, intentionId: String,
        dueMillis: Long, now: Instant = Instant.now()): Boolean {
        val root = state(characterId)
        val goal = root.optJSONObject("intention") ?: return false
        if (!GoalFollowUpPolicy.reviewMatches(goal, intentionId, dueMillis, now)) return false
        goal.remove("nextReviewAt")
        goal.put("lastGoalReviewAt", now.toString())
        save(characterId, root)
        return true
    }

    @Synchronized fun stopIntention(characterId: String) {
        cancelGoalReview(characterId)
        val root = state(characterId)
        root.optJSONObject("intention")?.let { root.put("previousIntention", it.put("stage", "released").put("releaseReason", "用户结束这件事")) }
        root.remove("intention")
        // Keep completed executor receipts in the raw timeline, not as fabricated life memories.
        save(characterId, root)
    }

    /** Forget a manually rejected private plan without erasing factual receipts. */
    @Synchronized fun deleteCurrentIntention(characterId: String): Boolean {
        val root = state(characterId)
        if (!root.has("intention")) return false
        root.remove("intention")
        cancelGoalReview(characterId)
        save(characterId, root)
        return true
    }

    @Synchronized fun clearHistory(characterId: String) {
        cancelGoalReview(characterId)
        val root = state(characterId)
        root.remove("intention")
        root.remove("previousIntention")
        root.remove("socialNames")
        root.remove("afterglow")
        root.remove("embodiedBody") // Full history/origin reset also resets simulated body.
        root.remove("embodiedBodyChange")
        listOf("workshopLinks","workshopLearnedLinks","workshopLastRead","workshopRejectedLinks","workshopRules","workshopTools","workshopMemoryCues").forEach(root::remove)
        save(characterId, root)
    }

    @Synchronized fun invalidateReceipt(eventId: String) {
        mutable.value.keys.toList().forEach { characterId ->
            val root = state(characterId)
            var changed = false
            val glowEvidence = root.optJSONObject("afterglow")?.optString("evidenceId").orEmpty()
            if (glowEvidence == eventId || glowEvidence.contains(":$eventId:")) {
                root.remove("afterglow")
                changed = true
            }
            listOf("intention", "previousIntention").forEach { key ->
                val intention = root.optJSONObject(key) ?: return@forEach
                val receipts = intention.optJSONArray("outcomes") ?: return@forEach
                val next = JSONArray()
                for (i in 0 until receipts.length()) {
                    val receipt = receipts.getJSONObject(i)
                    if (receipt.optString("id") == eventId) changed = true else next.put(receipt)
                }
                intention.put("outcomes", next)
                if (intention.optString("actionAttemptId") == eventId) {
                    intention.remove("actionAttemptId")
                    intention.remove("lastActionSuccess")
                    intention.put("stage", "considering")
                    changed = true
                }
            }
            if (changed) save(characterId, root)
        }
    }

    fun profileContext(characterId: String, unavailable: Set<String> = emptySet()): String =
        profileContext(characterId, unavailable, state(characterId))

    internal fun profileContext(characterId: String, unavailable: Set<String>, lifeState: JSONObject): String {
        val profile = CharacterDevelopmentStore.effectiveProfile(characterId, unavailable, lifeState.optJSONObject("profile"))
        // Jiang Du v16: stable motivations first, then judgments, relationships,
        // and optional interests/expression. Keep other roles' authored order intact.
        val orderedGroups = CharacterProfileSchema.groupedFields().let { groups ->
            if (lifeState.optInt("jiangDuPresetVersion") >= 16) {
                val order = listOf("人物内核", "认知结构", "行事方式", "亲密与社交", "呈现与表达")
                groups.sortedBy { (group, _) -> order.indexOf(group).takeIf { it >= 0 } ?: order.size }
            } else groups
        }
        val sections = orderedGroups.mapNotNull { (group, fields) ->
            val values = fields.filterNot { it.key == "dialogueExamples" }
                .mapNotNull { field ->
                    profile.optString(field.key).trim().takeIf(String::isNotBlank)
                        ?.let { "- ${field.label}：$it" }
                }
            values.takeIf(List<String>::isNotEmpty)?.let {
                "【$group】\n" + it.joinToString("\n")
            }
        }
        return if (sections.isEmpty()) "" else buildString {
            appendLine("【现行人格档案｜用户设定与授权修订的当前字段，不是逐轮台词】")
            append(sections.joinToString("\n"))
        }
    }


    /** Lightweight living state for ordinary conversation; original history stays persisted. */
    fun compactContext(characterId: String): String {
        val root = state(characterId)
        val innerGoals = CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives")
        val innerAims = (0 until (innerGoals?.length() ?: 0))
            .mapNotNull { innerGoals?.optJSONObject(it)?.optString("aim")?.trim() }.toSet()
        return buildString {
            root.optJSONObject("socialNames")?.let { names ->
                names.optString("userRemark").takeIf(String::isNotBlank)?.let {
                    appendLine("给用户的私人备注：$it（不强制每句使用）")
                }
                names.optString("selfNickname").takeIf(String::isNotBlank)?.let {
                    appendLine("自己使用的网名：$it")
                }
                CharacterAddressPreference.currentAddress(characterId).takeIf(String::isNotBlank)?.let {
                    appendLine("用户明确喜欢的日常称呼：$it（自然使用，可偶尔变换）")
                }
            }
            afterglowContext(characterId).takeIf(String::isNotBlank)?.let(::appendLine)
            CharacterIntentionContinuation.cue(root.optJSONObject("intention")
                ?.takeUnless { goal -> innerAims.any { aim -> sameCharacterMotive(goal.optString("aim"), aim) } })
                ?.let(::appendLine)
            root.optJSONObject("previousIntention")?.let { prior ->
                if (prior.optString("releaseReason") == "用户结束这件事")
                    appendLine("用户已结束的愿望：${prior.optString("aim")}，不可擅自重启")
            }
            root.optJSONObject("intention")
                ?.takeUnless { goal -> innerAims.any { aim ->
                    sameCharacterMotive(goal.optString("aim"), aim)
                } }
                ?.let { goal ->
                    appendLine("历史兼容目标：${goal.optString("aim")}；原因：${goal.optString("motive")}；id=${goal.optString("createdAt")}；阶段=${goal.optString("stage", "considering")}")
                    val outcomes = goal.optJSONArray("outcomes")
                    if (outcomes != null && outcomes.length() > 0) {
                        val last = outcomes.optJSONObject(outcomes.length() - 1)
                        appendLine("上次真正行动：${last?.optString("action")}；成功=${last?.optBoolean("success")}；结果=${last?.optString("summary")?.take(180)}")
                    }
                }
            appendLine("愿望、主观猜测和心情不是已完成事实；只据实际结果延续或修正，不机械重复表达。")
        }.trim()
    }

    fun context(characterId: String, includeProfile: Boolean = true): String {
        val root = state(characterId)
        return buildString {
            if (includeProfile) profileContext(characterId, emptySet(), root)
                .takeIf(String::isNotBlank)?.let(::appendLine)
            root.optJSONObject("socialNames")?.let { names ->
                val remark = names.optString("userRemark")
                val nickname = names.optString("selfNickname")
                val address = CharacterAddressPreference.currentAddress(characterId)
                if (remark.isNotBlank() || nickname.isNotBlank() || address.isNotBlank()) {
                    appendLine("【角色亲自设置的社交称呼｜已存储的状态，不改变现实姓名与用户资料】")
                    if (remark.isNotBlank()) appendLine("角色给用户的私人备注：$remark（不强迫每句都这样称呼）")
                    if (nickname.isNotBlank()) appendLine("角色自己的聊天网名：$nickname（原角色身份仍不变）")
                    if (address.isNotBlank()) appendLine("用户喜爱的日常称呼：$address（并非每句都必须使用）")
                }
            }
            val innerGoals = CharacterInnerLifeStore.snapshot(characterId).optJSONArray("motives")
            val innerAims = (0 until (innerGoals?.length() ?: 0))
                .mapNotNull { innerGoals?.optJSONObject(it)?.optString("aim")?.trim() }
                .toSet()
            afterglowContext(characterId).takeIf(String::isNotBlank)?.let(::appendLine)
            CharacterIntentionContinuation.cue(root.optJSONObject("intention")
                ?.takeUnless { goal -> innerAims.any { aim -> sameCharacterMotive(goal.optString("aim"), aim) } })
                ?.let(::appendLine)
            root.optJSONObject("previousIntention")?.let { appendLine("上一件已放下的事（不代表完成）：${it.optString("aim")}；原因：${it.optString("releaseReason")}。用户结束的事不要擅自重新开启。") }
            root.optJSONObject("intention")
                ?.takeUnless { intention -> innerAims.any { aim -> sameCharacterMotive(intention.optString("aim"), aim) } }
                ?.let { intention ->
                appendLine("【持续动机｜角色主观愿望，不是已完成事实或用户承诺】")
                appendLine("从${intention.optString("createdAt")}开始在意：${intention.optString("aim")}；动机：${intention.optString("motive")}；阶段=${intention.optString("stage", "considering")}")
                appendLine("最近调整：${intention.optString("updatedAt", intention.optString("createdAt"))}；依据：${intention.optString("changeReason")}。")
                // Legacy intentions are retained in storage, but their lifetime
                // outcomes ledger must never be re-sent verbatim on every Full call.
                // The unified action timeline handles earlier evidence by recall.
                appendLine("动机ID=${intention.optString("createdAt")}。${legacyIntentionLastOutcome(intention.optJSONArray("outcomes"))}")
                appendLine("阶段：considering/decided/executing/blocked/following_up/paused；结果以真实回执为准。")
            }
            appendLine("愿望、情绪与主观判断按真实经历自然延续，不编造未发生事实，不必逐条向对方汇报内心状态。")
        }.trim()
    }

    private fun save(characterId: String, root: JSONObject) {
        val p = prefs ?: return
        val raw = root.toString()
        check(p.edit().putString(characterId, raw).commit()) { "角色生活状态保存失败" }
        mutable.value = mutable.value + (characterId to raw)
    }
}
