package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

/** Durable chat turns wait for the last user bubble; an unsent older reply must yield to newer input. */
internal object OnlineChatBatchStore {
    // One quiet window per text bubble. Eight seconds gives slower typing time
    // to finish a follow-up bubble; calls use a separate speech turn path.
    // Never grow the wait with message count or trigger the paid API mid-burst.
    // After a sent bubble, preserve the full quiet window for a new draft.
    // A genuinely focused, nonempty next draft takes priority over the clock.
    const val QUIET_MILLIS = 8_000L // process-death / no composer-state fallback
    const val POST_SEND_OBSERVE_MILLIS = QUIET_MILLIS
    const val DRAFT_IDLE_FALLBACK_MILLIS = 60_000L
    data class Batch(val revision: Long, val dueAtMillis: Long)
    data class PendingChat(val characterId: String, val revision: Long, val manual: Boolean)

    private val userBubbleVersions = MutableStateFlow<Map<String, Long>>(emptyMap())

    fun userBubbleVersion(characterId: String): Long = userBubbleVersions.value[characterId] ?: 0L

    /** Manual wake/stop invalidates unexecuted choices without inventing a user message. */
    @Synchronized fun interruptOwnerTurn(characterId: String) {
        userBubbleVersions.value = userBubbleVersions.value +
            (characterId to userBubbleVersion(characterId) + 1L)
    }

    /**
     * Explicit owner wake, unlike a normal life pulse, bypasses the typing
     * window and supersedes an old decision. Repeated taps before dispatch
     * coalesce; no unread cursor or real chat bubble is changed.
     */
    @Synchronized fun manualWake(
        context: Context, characterId: String, now: Long = System.currentTimeMillis(),
    ): Batch {
        val p = prefs(context)
        val old = p.getLong("revision:$characterId", 0L)
        if (p.contains("due:$characterId") &&
            p.getLong("manualRevision:$characterId", -1L) == old &&
            (characterId to old) !in reading) {
            return Batch(old, p.getLong("due:$characterId", now))
        }
        val revision = old + 1L
        composingUntil.remove(characterId)
        check(p.edit().putLong("revision:$characterId", revision)
            .putLong("due:$characterId", now)
            .putLong("manualRevision:$characterId", revision)
            .putBoolean("messageWindow:$characterId", false).commit()) {
            "手动感知批次保存失败"
        }
        interruptOwnerTurn(characterId)
        return Batch(revision, now)
    }

    /** Only the still-unexecuted model request is interruptible here. */
    suspend fun <T> untilNextUserBubble(
        characterId: String, version: Long, request: suspend () -> T,
    ): T? = coroutineScope {
        if (userBubbleVersion(characterId) != version) return@coroutineScope null
        val newerBubble = async {
            userBubbleVersions.first { (it[characterId] ?: 0L) != version }
        }
        val generation = async { request() }
        try {
            select<T?> {
                newerBubble.onAwait { null }
                generation.onAwait { it }
            }
        } finally {
            newerBubble.cancel()
            generation.cancel()
        }
    }

    private val reading = mutableSetOf<Pair<String, Long>>()
    // Pure foreground signal, never durable content. A draft with no sent
    // bubble still shields its character from unrelated passive inferences.
    private val composingUntil = mutableMapOf<String, Long>()
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("lulu_online_chat_batches", Context.MODE_PRIVATE)

    @Synchronized fun next(context: Context, characterId: String, collectMessages: Boolean, now: Long = System.currentTimeMillis()): Batch {
        val p = prefs(context)
        // The last user bubble determines when a queued turn can start.
        // Waking or autonomous ticks must NOT shorten/reset a user's deadline.
        // A message during a claimed batch belongs to a NEW reply revision.
        val pendingRevision = p.getLong("revision:$characterId", 0)
        if (p.contains("due:$characterId") && (characterId to pendingRevision) in reading) {
            // An unrelated online-life/manual wake must NEVER supersede an
            // already-paid message generation. Only an actual new user bubble
            // may open the next revision (onUserBubble owns that transition).
            return Batch(pendingRevision, p.getLong("due:$characterId", now))
        }
        if (p.contains("due:$characterId") && (characterId to pendingRevision) !in reading) {
            val hasUserBubbles = p.getBoolean("messageWindow:$characterId", false)
            if (collectMessages && !hasUserBubbles) {
                // An autonomous background tick may have left an immediate
                // non-message batch pending. The FIRST chat bubble MUST turn
                // that into a real quiet waiting window; never reuse the 0ms due.
                val due = now + QUIET_MILLIS
                check(p.edit().putLong("due:$characterId", due)
                    .putBoolean("messageWindow:$characterId", true).commit()) { "在线首条消息等待期保存失败" }
                return Batch(pendingRevision, due)
            }
            return Batch(pendingRevision, p.getLong("due:$characterId", now))
        }
        val revision = pendingRevision + 1
        val due = if (collectMessages) now + QUIET_MILLIS else now
        check(p.edit().putLong("revision:$characterId", revision).putLong("due:$characterId", due)
            .putBoolean("messageWindow:$characterId", collectMessages).commit()) { "在线消息批次保存失败" }
        return Batch(revision, due)
    }

    /** Extend a waiting turn from each genuine incoming bubble, without starting another model. */
    @Synchronized fun onUserBubble(
        context: Context, characterId: String, atMillis: Long = System.currentTimeMillis(),
    ): Batch {
        val batch = extendForUserBubble(context, characterId, atMillis)
        interruptOwnerTurn(characterId)
        return batch
    }

    private fun extendForUserBubble(context: Context, characterId: String, atMillis: Long): Batch {
        val p = prefs(context)
        val revision = p.getLong("revision:$characterId", 0L)
        if (p.contains("due:$characterId") && (characterId to revision) !in reading) {
            // Another bubble means the user may still be typing. The quiet
            // period restarts from this latest persisted bubble, always 8s.
            val due = maxOf(p.getLong("due:$characterId", atMillis), atMillis + QUIET_MILLIS)
            check(p.edit().putLong("due:$characterId", due)
                .putBoolean("messageWindow:$characterId", true).commit()) {
                "延长本轮消息静默等待失败"
            }
            return Batch(revision, due)
        }
        // If a model was already reading, newer user input supersedes its
        // unsent decision. Every new bubble gets the same fixed quiet time.
        if (p.contains("due:$characterId") && (characterId to revision) in reading) {
            val nextRevision = revision + 1
            val due = atMillis + QUIET_MILLIS
            check(p.edit().putLong("revision:$characterId", nextRevision)
                .putLong("due:$characterId", due)
                .putBoolean("messageWindow:$characterId", true).commit()) {
                "生成中的连续消息保存失败"
            }
            return Batch(nextRevision, due)
        }
        return next(context, characterId, collectMessages = true, now = atMillis)
    }

    /**
     * ONLY a local, focused composer edit: never calls the model and never
     * changes a queued revision. A slow owner can compose for as long as they
     * keep actually editing, while 60 seconds of inactivity is an intentional
     * escape hatch for abandoned drafts (including after a process death).
     */
    @Synchronized fun onComposerEdit(
        context: Context, characterId: String, atMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        // The owner may be composing the FIRST message, before any chat
        // batch exists. This signal suppresses PASSIVE background perception,
        // and expires locally if the keyboard is abandoned.
        composingUntil[characterId] = atMillis + DRAFT_IDLE_FALLBACK_MILLIS
        val p = prefs(context)
        val revision = p.getLong("revision:$characterId", 0L)
        if (!p.getBoolean("messageWindow:$characterId", false) ||
            !p.contains("due:$characterId") || (characterId to revision) in reading)
            return false
        val existing = p.getLong("due:$characterId", 0L)
        // Refresh at most about every 30 seconds during uninterrupted typing;
        // checking keyboard state is free, writing SharedPreferences for every
        // keypress is unnecessary and would worsen the old keyboard lag.
        if (existing - atMillis > 30_000L) return false
        val next = maxOf(existing, atMillis + DRAFT_IDLE_FALLBACK_MILLIS)
        if (next <= existing) return false
        p.edit().putLong("due:$characterId", next).apply()
        return true
    }

    /** The composer is empty, unfocused or no longer being edited.
     * Release the extended draft hold without cutting the normal eight-second
     * observation window short when the composer becomes empty.
     * Does NOT cancel or start any paid model request. */
    @Synchronized fun onComposerIdle(
        context: Context, characterId: String, atMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        composingUntil.remove(characterId)
        val p = prefs(context)
        val revision = p.getLong("revision:$characterId", 0L)
        if (!p.getBoolean("messageWindow:$characterId", false) ||
            !p.contains("due:$characterId") || (characterId to revision) in reading)
            return false
        val old = p.getLong("due:$characterId", 0L)
        val shortened = minOf(old, atMillis + POST_SEND_OBSERVE_MILLIS)
        if (shortened >= old) return false
        p.edit().putLong("due:$characterId", shortened).apply()
        return true
    }

    /** A passive wake is already represented by the pending user-message
     * observation. Do not buy a second perception before that chat is read.
     * Expired, abandoned windows stop blocking after a bounded recovery span. */
    @Synchronized fun shouldDeferBackgroundWake(
        context: Context, characterId: String, nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        composingUntil[characterId]?.let { until ->
            if (nowMillis <= until) return true
            composingUntil.remove(characterId)
        }
        val p = prefs(context)
        if (!p.getBoolean("messageWindow:$characterId", false)) return false
        val due = p.getLong("due:$characterId", 0L)
        if (due <= 0L) return false
        val revision = p.getLong("revision:$characterId", 0L)
        if ((characterId to revision) in reading) return true
        return nowMillis <= due + 90_000L
    }

    /**
     * A single burst of bubbles has ONE queued network worker, not one worker
     * per new bubble. The due timestamp can still extend while it is waiting.
     * A new revision after an actual claim may enqueue its own work.
     */
    @Synchronized fun markEnqueued(context: Context, characterId: String, revision: Long): Boolean {
        val p = prefs(context)
        if (!isCurrent(context, characterId, revision)) return false
        if (!p.contains("due:$characterId")) return false
        if (p.getLong("enqueued:$characterId", -1L) == revision) return false
        return p.edit().putLong("enqueued:$characterId", revision).commit()
    }

    @Synchronized fun unmarkEnqueued(context: Context, characterId: String, revision: Long) {
        val p = prefs(context)
        if (p.getLong("enqueued:$characterId", -1L) == revision) {
            p.edit().remove("enqueued:$characterId").commit()
        }
    }

    /** Claim under the perception mutex; pending messages during this reply open the next window. */
    @Synchronized fun claim(
        context: Context,
        characterId: String,
        revision: Long,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val p = prefs(context)
        if (!isCurrent(context, characterId, revision) || !p.contains("due:$characterId")) return false
        // Closing the race between a sleeping worker and another incoming
        // bubble: even a worker with the correct revision cannot read early.
        if (now < p.getLong("due:$characterId", Long.MAX_VALUE)) return false
        return reading.add(characterId to revision)
    }

    /** Read-only local ownership of the paid primary chat turn. Ancillary
     * commitment/life scanners wait for THIS batch to finish persisting its
     * results; visible first bubbles do not mean the decision is finished.
     * This never starts any network or model request. */
    @Synchronized fun isReadingRole(characterId: String): Boolean =
        reading.any { (role, _) -> role == characterId }

    /** A cancelled worker retains its durable deadline so WorkManager can resume the unread batch. */
    @Synchronized fun finish(context: Context, characterId: String, revision: Long, completed: Boolean = true) {
        reading.remove(characterId to revision)
        if (completed && isCurrent(context, characterId, revision)) {
            check(prefs(context).edit().remove("due:$characterId")
                .remove("messageWindow:$characterId")
                .remove("enqueued:$characterId").commit()) { "在线消息读取状态保存失败" }
        }
    }

    /**
     * A provider-rejected or possibly billed request must NOT be replayed
     * automatically. Release only the queue ticket, never the actual unread
     * messages or their delivery cursors. The next *real* owner message (or
     * explicit manual reply) starts a new revision and can recover normally.
     */
    @Synchronized fun parkFailedBatch(
        context: Context, characterId: String, revision: Long,
    ): Boolean {
        if (!isCurrent(context, characterId, revision) ||
            (characterId to revision) in reading) return false
        val p = prefs(context)
        if (!p.contains("due:$characterId")) return false
        return p.edit().remove("due:$characterId")
            .remove("messageWindow:$characterId")
            .remove("enqueued:$characterId").commit()
    }

    fun isCurrent(context: Context, characterId: String, revision: Long) =
        prefs(context).getLong("revision:$characterId", 0) == revision

    /** Read existing tickets on foreground return without extending the composer deadline. */
    @Synchronized fun pendingChats(context: Context): List<PendingChat> {
        val stored = prefs(context).all
        return stored.mapNotNull { (key, value) ->
            if (!key.startsWith("due:") || value !is Long || value <= 0L) return@mapNotNull null
            val role = key.removePrefix("due:")
            val revision = stored["revision:$role"] as? Long ?: return@mapNotNull null
            val manual = stored["manualRevision:$role"] == revision &&
                stored["messageWindow:$role"] != true
            if (!manual && stored["messageWindow:$role"] != true) return@mapNotNull null
            PendingChat(role, revision, manual)
        }
    }

    /** Independent self-reflection waits for an unfinished user-message turn. */
    @Synchronized fun pendingDueAt(context: Context, characterId: String): Long? =
        prefs(context).getLong("due:$characterId", 0L).takeIf { it > 0L }

    fun dueAt(context: Context, characterId: String, revision: Long): Long? =
        if (isCurrent(context, characterId, revision)) prefs(context).getLong("due:$characterId", 0L).takeIf { it > 0L }
        else null

    @Synchronized fun cancel(context: Context, characterId: String) {
        composingUntil.remove(characterId)
        val p = prefs(context)
        reading.removeAll { it.first == characterId }
        check(p.edit().putLong("revision:$characterId", p.getLong("revision:$characterId", 0) + 1)
            .remove("due:$characterId").remove("messageWindow:$characterId")
            .remove("enqueued:$characterId").commit()) { "取消在线消息失败" }
    }
}
