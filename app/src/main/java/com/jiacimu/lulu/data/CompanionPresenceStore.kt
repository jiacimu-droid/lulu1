package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/**
 * Presentation-only overlap detection. It never infers what the role wanted,
 * alters world evidence, or erases persisted history. Exact word sequences
 * are often reordered in a model description of the SAME confirmed motion.
 */
internal object PresenceFieldBoundary {
    private fun normalize(text: String): String =
        text.replace(Regex("[\\s，。！？!?、；;：:·‘’“”]+"), "")

    private fun grams(text: String, size: Int): Set<String> =
        if (text.length < size) emptySet() else
            text.windowed(size, 1).toSet()

    private fun overlap(first: String, second: String, size: Int): Double {
        val a = grams(first, size)
        val b = grams(second, size)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return a.intersect(b).size.toDouble() / minOf(a.size, b.size)
    }

    fun repeatsConfirmedAction(status: String, action: String): Boolean {
        val a = normalize(status)
        val b = normalize(action)
        if (a.isBlank() || b.isBlank()) return false
        if (a == b || b.contains(a)) return true
        // If the status contains the whole action PLUS additional content,
        // its additional intention/condition may be unique and must survive.
        if (a.contains(b) || a.length > b.length) return false
        // Only suppress very strong overlap between a shorter status and
        // longer confirmed action, never guess that added facts are equivalent.
        return a.length >= 12 &&
            overlap(a, b, 3) >= 0.55 && overlap(a, b, 2) >= 0.64
    }
}

data class CompanionPresenceState(
    val characterId: String,
    val statusText: String = "",
    val gesture: String = "",
    val innerThought: String = "",
    val mood: String = "",
    val updatedAt: Instant = Instant.EPOCH,
    val source: String = "",
    val lastPerceptionAt: Instant? = null,
    val lastPerceptionNote: String = "",
    val provenanceId: String = "",
    val showInHistory: Boolean = true,
    /** Causal identity of the surfaced heart-voice event; prose may change while cause stays same. */
    val innerThoughtFingerprint: String = "",
    /** Private appraisal details produced only for this very moment, never inherited. */
    val momentReflection: String = "",
    /** True only when gesture comes from an actually completed executor action. */
    val gestureVerified: Boolean = false,
    val historyTurnId: String = "",
    /** A fresh self-report verified for this exact delivered decision, not an inherited mood. */
    val messageMoodVerified: Boolean = false,
)

data class CompanionPresenceMessageAnchor(
    val characterId: String,
    val messageAt: Instant,
    val state: CompanionPresenceState?,
)

/** Current private/visible role presence shared by chat and background perception. */
object CompanionPresenceStore {
    private const val PREFS_NAME = "lulu_companion_presence"
    private const val KEY_STATES = "states_v1"
    private const val KEY_HISTORY = "history_v1"
    // Older visible moments were separately recorded in SharedExperienceTimeline.
    // Reduce repeated UI-snapshot serialization; exact message anchors are separate.
    private const val RECENT_HISTORY_COUNT = 50
    private const val KEY_MESSAGE_MOMENTS = "message_moments_v1"
    // A message can arrive while its parent phone/tool action is still running.
    // Capture that decision's own private words at delivery, not a later tool result.
    internal const val DELIVERY_MOMENT_SOURCE = "本轮消息发送时"
    private val decisionDeliveryMoment = ThreadLocal<CompanionPresenceState?>()
    // Separate diagnostic metadata, NOT an alternate source of character memory.
    // A recovery "started" note must never overwrite evidence of what last failed.
    private const val KEY_LAST_PERCEPTION_FAILURE = "last_perception_failure_v1"
    private val mutableStates = MutableStateFlow<Map<String, CompanionPresenceState>>(emptyMap())
    val states: StateFlow<Map<String, CompanionPresenceState>> = mutableStates.asStateFlow()
    private val mutableHistories = MutableStateFlow<Map<String, List<CompanionPresenceState>>>(emptyMap())
    val histories: StateFlow<Map<String, List<CompanionPresenceState>>> = mutableHistories.asStateFlow()
    private var prefs: android.content.SharedPreferences? = null
    private val messageMoments = linkedMapOf<String, CompanionPresenceState>()

    private val activeCalls = mutableSetOf<String>()

    @Volatile
    private var selectedMessageAnchor: CompanionPresenceMessageAnchor? = null

    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        mutableStates.value = decode(prefs?.getString(KEY_STATES, null))
        mutableHistories.value = decodeHistory(prefs?.getString(KEY_HISTORY, null))
        messageMoments.clear()
        messageMoments.putAll(decodeMessageMoments(prefs?.getString(KEY_MESSAGE_MOMENTS, null)))
        // Android cannot keep a call alive across a process restart. Correct
        // abandoned call flags without inventing a new hangup at app launch time;
        // older message anchors and original history keep their real timestamps.
        val recovered = mutableStates.value.mapValues { (_, state) ->
            recoverAbandonedCallState(state)
        }
        if (recovered != mutableStates.value) {
            mutableStates.value = recovered
            persist()
        }
        // Old-APK repair must also withdraw archived psychology, not just UI cards.
        CharacterInnerLifeStore.initialize(context.applicationContext)
        reconcileTombstonedMoments()
    }

    /** Repair orphaned UI psychology left by previous APKs that withdrew only
     * the original timeline row. No text/time guesswork: require the exact
     * native presence event ID in the durable deleted-event ledger. */
    @Synchronized
    internal fun reconcileTombstonedMoments() {
        if (prefs == null || !SharedExperienceTimeline.isInitialized()) return
        val stale = (mutableHistories.value.values.flatten() +
            mutableStates.value.values).distinctBy { it.characterId to it.updatedAt }
            .filter { moment ->
                val nativeId = moment.provenanceId.takeIf(String::isNotBlank)
                    ?.let { "presence-$it-${moment.characterId}" }
                    ?: "presence-${moment.characterId}-${moment.updatedAt.toEpochMilli()}"
                SharedExperienceTimeline.isDeletedEvent(nativeId)
            }
        stale.forEach { moment ->
            deleteMoment(moment.characterId, moment.updatedAt, timelineAlreadyDeleted = true)
        }
    }

    /** A process restart is not a freshly observed call-ending event. */
    internal fun recoverAbandonedCallState(state: CompanionPresenceState): CompanionPresenceState {
        val callStatus = describesOngoingCall(state.statusText)
        val callGesture = describesOngoingCall(state.gesture)
        if (!callStatus && !callGesture) return state
        return state.copy(
            statusText = if (callStatus) "通话已结束" else state.statusText,
            gesture = if (callGesture) "" else state.gesture,
            gestureVerified = if (callGesture) false else state.gestureVerified,
            source = "通话恢复修正",
            // No new user/model perception occurred while the process was absent.
            updatedAt = state.updatedAt,
        )
    }

    fun current(characterId: String): CompanionPresenceState? = states.value[characterId]

    /** Coroutine-scoped: one executed decision owns its messages even through
     * suspension, nested tools, and another role's concurrent model turn.
     * Nothing is written until a message really reaches the chat store. */
    internal suspend fun <T> withDecisionDeliveryMoment(
        moment: CompanionPresenceState?, block: suspend () -> T,
    ): T = withContext(decisionDeliveryMoment.asContextElement(moment)) { block() }

    @Synchronized internal fun deliveryMomentFor(characterId: String): CompanionPresenceState? =
        decisionDeliveryMoment.get()?.takeIf {
            it.characterId == characterId && it.source == DELIVERY_MOMENT_SOURCE
        }

    @Synchronized internal fun isFrozenDecisionDelivery(characterId: String, messageId: String): Boolean =
        messageMoments[messageId]?.let {
            it.characterId == characterId && it.source == DELIVERY_MOMENT_SOURCE
        } == true

    @Synchronized
    fun isInCall(characterId: String): Boolean = characterId in activeCalls

    @Synchronized
    fun beginCall(characterId: String) {
        if (characterId.isBlank()) return
        activeCalls += characterId
        // A new call starts its own current moment; earlier thoughts stay in history.
        update(characterId, "通话中", "正在接听电话", "", null, source = "通话")
    }

    @Synchronized
    fun finishCall(characterId: String) {
        activeCalls -= characterId
        val previous = mutableStates.value[characterId] ?: return
        if (!describesOngoingCall(previous.statusText) && !describesOngoingCall(previous.gesture)) return
        update(characterId,
            if (describesOngoingCall(previous.statusText)) "通话已结束" else previous.statusText,
            if (describesOngoingCall(previous.gesture)) "刚放下电话" else previous.gesture,
            null, null, source = "通话结束")
    }

    internal fun describesOngoingCall(text: String): Boolean {
        if (Regex("已结束|挂断|挂了|放下|结束了|想.*电话|准备.*电话").containsMatchIn(text)) return false
        return Regex(
            "通话中|电话中|(?:电话|通话)接通中|(?:电话|通话)已接通|正在.*(?:通话|电话)|(?:通话|电话).*正在|接听(?:着)?电话|打着电话|还在.*(?:电话|通话)|" +
                "拿着.*(?:手机|电话).*(?:听|说)|" +
                "(?:拿|举|握|捧|贴|靠).*(?:手机|电话).*(?:耳边|耳侧|耳旁|耳朵)|" +
                "(?:手机|电话).*(?:贴|靠|举|拿).*(?:耳边|耳侧|耳旁|耳朵)"
        ).containsMatchIn(text)
    }

    /**
     * Gesture is a momentary visible action unless its wording clearly describes an activity/posture
     * that can still be true on the next observation. This prevents "摇头/失笑/抬眼" from becoming
     * a permanent pose merely because a later model turn omitted gesture.
     */
    internal fun isSustainedGesture(text: String): Boolean {
        val clean = text.trim()
        if (clean.isBlank()) return false
        if (describesOngoingCall(clean)) return true
        if (Regex("突然|忽然|刚刚|刚才|一下|一瞬|失笑|笑出|摇头|点头|眨眼|挑眉|叹气|抬眼|抬头|皱眉|耸肩|愣住|怔住|抿唇").containsMatchIn(clean)) {
            return false
        }
        return Regex("正在|继续|保持|坐着|躺着|站着|靠着|趴着|抱着|捧着|拿着|阅读|看书|学习|工作|做饭|吃着|喝着|散步|走着|跑着|睡(?:着|觉)?|休息|玩(?:着)?游戏|洗澡|收拾|整理|等着|等待").containsMatchIn(clean)
    }

    private fun inheritedGesture(previous: CompanionPresenceState?, now: Instant): String {
        val old = previous ?: return ""
        // An executed action is a completed receipt, not an ongoing pose.
        // Its evidence remains in history; later turns must not inherit it as a fresh action.
        if (old.gestureVerified) return ""
        val ageMinutes = runCatching { Duration.between(old.updatedAt, now).toMinutes() }.getOrDefault(Long.MAX_VALUE)
        return old.gesture.takeIf { ageMinutes in 0..(8 * 60) && isSustainedGesture(it) }.orEmpty()
    }

    // The model's causal appraisal decides whether a private thought is new.
    // This storage projection only suppresses identical authored text. Lexical
    // overlap/substrings cannot distinguish a negation or an added condition.
    private fun authoredThoughtIdentity(text: String): String = text.trim()

    private fun hasDifferentAuthoredThought(previous: String, next: String): Boolean {
        val right = authoredThoughtIdentity(next)
        return right.isNotBlank() && authoredThoughtIdentity(previous) != right
    }

    /** Only an exact message ID can show a message's private moment. The
     * no-ID compatibility path can recover old context, but never its mood. */
    fun selectMessageAnchor(characterId: String, messageAt: Instant, messageId: String? = null) {
        if (characterId.isNotBlank()) selectedMessageAnchor = messageAnchorFor(characterId, messageAt, messageId)
    }

    @Synchronized
    internal fun messageAnchorFor(characterId: String, messageAt: Instant, messageId: String?): CompanionPresenceMessageAnchor {
        val snapshot = if (messageId != null) {
            messageMoments[messageId]?.takeIf { it.characterId == characterId }
        } else {
            val candidates = mutableHistories.value[characterId].orEmpty() +
                listOfNotNull(mutableStates.value[characterId])
            candidates.distinctBy(CompanionPresenceState::updatedAt).mapNotNull { state ->
                val gapMs = runCatching { Duration.between(state.updatedAt, messageAt).toMillis() }
                    .getOrNull() ?: return@mapNotNull null
                if (gapMs !in -30_000L..120_000L) null else state to kotlin.math.abs(gapMs)
            }.minByOrNull { it.second }?.first
        }
        return CompanionPresenceMessageAnchor(
            characterId = characterId,
            messageAt = messageAt,
            state = snapshot?.let {
                if (messageId != null && it.messageMoodVerified) it else it.copy(mood = "")
            },
        )
    }

    /** General/top avatar can still display the last dated mood report. */
    internal fun latestReportedMood(characterId: String): CompanionPresenceState? =
        sequenceOf(current(characterId)).filterNotNull()
            .plus(mutableHistories.value[characterId].orEmpty().asSequence())
            .filter { it.mood.isNotBlank() }
            .maxByOrNull { it.updatedAt }

    /**
     * Freeze only a new, explicitly reported mood accepted by this phone reply write.
     * Keep the read/write on the presence lock, and never mark the general/current state.
     * The session will bind the returned copy only after this reply is actually delivered.
     */
    @Synchronized
    internal fun capturePhoneReplyMood(
        characterId: String,
        reportedMood: String,
        save: () -> CompanionPresenceState?,
    ): CompanionPresenceState? {
        val previous = current(characterId)
        val lastReported = latestReportedMood(characterId)?.mood.orEmpty()
        val snapshot = save() ?: return null
        val accepted = current(characterId)
        val freshMood = CompanionPresenceMood.forTurn(
            explicit = reportedMood,
            proposedFeeling = "",
            acceptedFeeling = "",
            previousFeeling = "",
            lastReported = lastReported,
        )
        val verified = freshMood.isNotBlank() && accepted != null && accepted !== previous &&
            snapshot.characterId == characterId && accepted.updatedAt == snapshot.updatedAt &&
            freshMood == accepted.mood && freshMood == snapshot.mood
        return snapshot.copy(messageMoodVerified = verified)
    }

    /**
     * Associate an ACTUALLY delivered chat bubble with the already-persisted
     * psychological snapshot. A newly delivered bubble may have identical
     * timestamps to another, so approximate time lookup alone is insufficient.
     * Do not fabricate a thought if the role never produced a nearby snapshot.
     */
    @Synchronized fun bindDeliveredMessage(
        characterId: String, messageId: String, at: Instant, refreshAfterDelivery: Boolean = false,
    ) {
        if (characterId.isBlank() || messageId.isBlank() ||
            (!refreshAfterDelivery && messageId in messageMoments)) return
        val current = mutableStates.value[characterId] ?: return
        val elapsed = runCatching { Duration.between(current.updatedAt, at).toMillis() }.getOrNull()
            ?: return
        if (elapsed !in -30_000L..300_000L) return
        // A history entry is a DELTA and deliberately omits unchanged private
        // state. An avatar is a SNAPSHOT: it must capture what the role really
        // knew/felt at delivery, not the sparse delta (which can be blank).
        // Freeze a copy now so later independent inner-life changes cannot
        // rewrite this message's historical moment.
        messageMoments[messageId] = current.copy()
        while (messageMoments.size > 500) messageMoments.remove(messageMoments.keys.first())
        persist()
    }

    /**
     * Bind a frozen state from the SAME executed decision to an actually persisted
     * message ID. The caller has verified both delivery and author identity.
     * Do not enforce a wall-clock gap: a tool can take minutes to finish before
     * the post-action mind snapshot is saved. Never infer a different turn.
     */
    @Synchronized internal fun bindVerifiedDeliveredMessageMoment(
        characterId: String, messageId: String, moment: CompanionPresenceState,
    ) {
        if (characterId.isBlank() || messageId.isBlank() ||
            moment.characterId != characterId) return
        messageMoments[messageId] = moment.copy()
        while (messageMoments.size > 500) messageMoments.remove(messageMoments.keys.first())
        persist()
    }

    @Synchronized fun forgetDeliveredMessage(messageId: String) {
        val removed = messageMoments.remove(messageId) ?: return
        // Multiple semantic bubbles may belong to the same psychological turn.
        // Remove that turn's chat-only thought only after its LAST bubble is deleted.
        val stillDelivered = messageMoments.values.any {
            it.characterId == removed.characterId && it.updatedAt == removed.updatedAt &&
                it.provenanceId == removed.provenanceId
        }
        if (!stillDelivered && (removed.source.contains("聊天") || removed.source.contains("群聊"))) {
            if (!deleteMoment(removed.characterId, removed.updatedAt)) persist()
        } else persist()
    }

    fun selectedMessageAnchor(characterId: String): CompanionPresenceMessageAnchor? =
        selectedMessageAnchor?.takeIf { it.characterId == characterId }

    fun clearMessageAnchor() {
        selectedMessageAnchor = null
    }

    /** The last REAL failure survives retry startup; no raw model text or keys are kept. */
    @Synchronized
    fun lastPerceptionFailure(characterId: String): Pair<Instant, String>? {
        if (characterId.isBlank()) return null
        val data = prefs?.getString(KEY_LAST_PERCEPTION_FAILURE + "_" + characterId, null)
            ?: return null
        val time = data.substringBefore('|').toLongOrNull() ?: return null
        val message = data.substringAfter('|', "").trim().take(180)
        return if (message.isNotEmpty()) Instant.ofEpochMilli(time) to message else null
    }

    /** Clears old troubleshooting evidence only after a real completed perception. */
    @Synchronized
    fun clearPerceptionFailure(characterId: String) {
        if (characterId.isBlank()) return
        prefs?.edit()?.remove(KEY_LAST_PERCEPTION_FAILURE + "_" + characterId)?.apply()
    }

    /** Records that the perception pipeline actually ran, including skips and failures. */
    @Synchronized
    fun recordPerceptionAttempt(characterId: String, note: String, now: Instant = Instant.now()) {
        if (characterId.isBlank()) return
        val previous = mutableStates.value[characterId]
        val next = (previous ?: CompanionPresenceState(characterId = characterId)).copy(
            lastPerceptionAt = now,
            lastPerceptionNote = note.trim().take(180),
        )
        mutableStates.value = mutableStates.value + (characterId to next)
        if (note.startsWith("感知失败") || note.startsWith("模型请求失败") ||
            note.startsWith("模型回复格式不完整") || note.startsWith("动作失败") ||
            note.startsWith("动作未完成") || note.startsWith("新消息重试排程失败") ||
            note.startsWith("回复处理失败")) {
            prefs?.edit()?.putString(KEY_LAST_PERCEPTION_FAILURE + "_" + characterId,
                now.toEpochMilli().toString() + "|" + note.trim().take(180))?.apply()
        } else if (note.startsWith("感知成功") ||
            note.startsWith("旧消息已由其他回复处理")) {
            clearPerceptionFailure(characterId)
        }
        persist()
    }

    @Synchronized
    fun update(
        characterId: String,
        statusText: String?,
        gesture: String?,
        innerThought: String?,
        mood: String?,
        source: String,
        now: Instant = Instant.now(),
        provenanceId: String = "",
        innerThoughtFingerprint: String? = null,
        momentReflection: String? = null,
        gestureVerified: Boolean = false,
        historyTurnId: String = "",
    ) {
        if (characterId.isBlank()) return
        val previous = mutableStates.value[characterId]
        // A new delivered chat turn is a new moment. Absent fields must not
        // silently import a former activity or mood; phone state persists
        // only while the real call still owns this character.
        val freshChatMoment = (source.contains("聊天") || source.contains("群聊")) &&
            characterId !in activeCalls
        val next = CompanionPresenceState(
            characterId = characterId,
            statusText = (statusText?.trim()?.replace(Regex("\\s+"), " ")?.take(120)
                ?.takeUnless { it.isBlank() && characterId in activeCalls &&
                    describesOngoingCall(previous?.statusText.orEmpty()) }
                ?: previous?.statusText.orEmpty().takeUnless { freshChatMoment }.orEmpty()).let {
                if (characterId !in activeCalls && describesOngoingCall(it)) "通话已结束" else it
            },
            gesture = (if (gesture.isNullOrBlank() && characterId in activeCalls &&
                describesOngoingCall(previous?.gesture.orEmpty())) {
                previous?.gesture.orEmpty()
            } else if (gesture == null) {
                if (freshChatMoment) "" else inheritedGesture(previous, now)
            } else gesture.cleanPresence(500).orEmpty()).let {
                if (characterId !in activeCalls && describesOngoingCall(it)) "刚放下电话" else it
            },
            gestureVerified = if (gesture != null) gestureVerified
                else previous?.gestureVerified == true &&
                    inheritedGesture(previous, now) == previous.gesture,
            innerThought = if (innerThought == null) previous?.innerThought.orEmpty() else innerThought.cleanPresence(1_200).orEmpty(),
            mood = mood?.let(CompanionPresenceMood::text)
                ?: previous?.mood.orEmpty().takeUnless { freshChatMoment }.orEmpty(),
            updatedAt = now,
            source = source.take(40),
            lastPerceptionAt = if (source.contains("感知")) now else previous?.lastPerceptionAt,
            lastPerceptionNote = if (source.contains("感知")) "最近已更新" else previous?.lastPerceptionNote.orEmpty(),
            provenanceId = provenanceId,
            historyTurnId = historyTurnId,
            // It is never valid for yesterday's hesitation to become this turn's
            // private thought just because the newest model omitted the field.
            // Keep each authored idea intact. Truncating the joined projection
            // can cut a JSON field or a sentence in half and corrupt history.
            momentReflection = momentReflection?.trim().orEmpty(),
            innerThoughtFingerprint = when {
                innerThought == null -> previous?.innerThoughtFingerprint.orEmpty()
                innerThought.isBlank() -> ""
                !innerThoughtFingerprint.isNullOrBlank() -> innerThoughtFingerprint.trim().take(120)
                else -> ""
            },
        )
        if (next.statusText.isBlank() && next.gesture.isBlank() && next.innerThought.isBlank() &&
            next.mood.isBlank() && next.momentReflection.isBlank() &&
            // Clearing an ended call/old activity is a meaningful, factual
            // transition even if no new mood or private thought was authored.
            (previous == null || (previous.statusText.isBlank() && previous.gesture.isBlank() &&
                previous.innerThought.isBlank() && previous.mood.isBlank()))) {
            recordPerceptionAttempt(characterId, "模型返回了空状态", now)
            return
        }
        mutableStates.value = mutableStates.value + (characterId to next)
        val visibleChanged = previous == null ||
            previous.statusText != next.statusText ||
            previous.gesture != next.gesture ||
            previous.mood != next.mood
        val thoughtChanged = previous == null ||
            hasDifferentAuthoredThought(previous.innerThought, next.innerThought)
        // Causal validation happened before this projection. Its fingerprint
        // is provenance, not a semantic identity: one cause can leave several
        // distinct authored thoughts. Keep changed text even when the cause is
        // unchanged; the existing exact-repeat window below still coalesces
        // replays, including an identical sentence with a different cause.
        val newHeartVoice = when {
            innerThought == null || next.innerThought.isBlank() -> ""
            thoughtChanged -> next.innerThought
            else -> ""
        }
        // A quiet turn may clear the current innerThought while the original
        // voice remains in the historical log. Repeating that exact authored
        // sentence minutes later (e.g. after an independent world action) is
        // still a projection, not another psychological event. Reuse the
        // existing fifteen-minute history window; never delete the older log.
        val repeatedRecentVoice = newHeartVoice.isNotBlank() &&
            mutableHistories.value[characterId].orEmpty().any { saved ->
                saved.innerThought.isNotBlank() &&
                    runCatching {
                        Duration.between(saved.updatedAt, now).toMinutes() in 0L..15L
                    }.getOrDefault(false) &&
                    authoredThoughtIdentity(saved.innerThought) == authoredThoughtIdentity(newHeartVoice)
            }
        val uniqueHeartVoice = if (repeatedRecentVoice) "" else newHeartVoice
        val heartVoiceEventChanged = uniqueHeartVoice.isNotBlank()
        val earlierReflection = mutableHistories.value[characterId].orEmpty()
            .firstOrNull { it.momentReflection.isNotBlank() }?.momentReflection
            ?: previous?.momentReflection.orEmpty()
        val reflectionChanged = next.momentReflection.isNotBlank() &&
            (earlierReflection.isBlank() ||
                hasDifferentAuthoredThought(earlierReflection, next.momentReflection))
        val isChatTurn = source.contains("聊天") || source.contains("群聊")
        // A fresh, causally validated private thought is a real change even
        // during background perception. Suppressing it because another
        // perception ran within fifteen minutes made current state disagree
        // with both the visible history and the next-turn causal evidence.
        // Exact authored repeats are already filtered above; do not impose a
        // second time-only veto on distinct thoughts or add model calls.
        if (isChatTurn || visibleChanged || reflectionChanged ||
            heartVoiceEventChanged) {
            val historySnapshot = next.copy(
                innerThought = uniqueHeartVoice,
                momentReflection = if (reflectionChanged) next.momentReflection else "",
                showInHistory = visibleChanged || uniqueHeartVoice.isNotBlank() ||
                    reflectionChanged || !isChatTurn,
            )
            mutableHistories.value = mutableHistories.value +
                (characterId to (listOf(historySnapshot) + mutableHistories.value[characterId].orEmpty())
                    .distinctBy { it.updatedAt }
                    .take(RECENT_HISTORY_COUNT))
            if (historySnapshot.showInHistory) recordPresenceTimeline(historySnapshot)
        }
        persist()
    }

    @Synchronized
    fun rollbackMeetingProvenance(
        provenanceIds: Set<String>,
        snapshots: Map<String, CompanionPresenceState?>,
    ) {
        if (provenanceIds.isEmpty()) return
        val affectedCharacters = snapshots.keys + mutableStates.value.values
            .filter { it.provenanceId in provenanceIds }
            .map(CompanionPresenceState::characterId)
        val nextHistories = mutableHistories.value.toMutableMap()
        val nextStates = mutableStates.value.toMutableMap()
        affectedCharacters.distinct().forEach { characterId ->
            val remaining = nextHistories[characterId].orEmpty()
                .filterNot { it.provenanceId in provenanceIds }
            nextHistories[characterId] = remaining
            val current = nextStates[characterId]
            if (current?.provenanceId?.let { it in provenanceIds } == true) {
                val restored = snapshots[characterId] ?: remaining.maxByOrNull(CompanionPresenceState::updatedAt)
                if (restored == null) nextStates.remove(characterId) else nextStates[characterId] = restored
            }
            provenanceIds.forEach { provenanceId ->
                SharedExperienceTimeline.deleteEvent("presence-$provenanceId-$characterId")
            }
        }
        mutableHistories.value = nextHistories
        mutableStates.value = nextStates
        persist()
    }

    /** Withdraw only the presence moments explicitly based on a removed event.
     * Never infer group ownership from a title, a keyword or a nearby timestamp. */
    @Synchronized
    fun forgetEvidence(evidenceId: String) {
        if (evidenceId.isBlank()) return
        val affected = mutableHistories.value.values.flatten()
            .filter { it.provenanceId == evidenceId }
            .map { it.characterId to it.updatedAt }
            .toMutableSet()
        mutableStates.value.values.filter { it.provenanceId == evidenceId }
            .forEach { affected += it.characterId to it.updatedAt }
        affected.forEach { (characterId, at) -> deleteMoment(characterId, at) }
    }

    /** Reverse deletion: a user deleting the raw timeline's "此刻" event
     * must remove the matching UI snapshot and the same-turn mental history.
     * Match its exact native event ID; never guess by channel text or time alone. */
    @Synchronized
    fun forgetTimelineMoment(eventId: String, characterId: String) {
        if (eventId.isBlank() || characterId.isBlank()) return
        val moments = mutableHistories.value[characterId].orEmpty() +
            listOfNotNull(mutableStates.value[characterId])
        moments.distinctBy(CompanionPresenceState::updatedAt)
            .filter { moment ->
                val nativeId = moment.provenanceId.takeIf(String::isNotBlank)
                    ?.let { "presence-$it-$characterId" }
                    ?: "presence-$characterId-${moment.updatedAt.toEpochMilli()}"
                nativeId == eventId
            }.forEach { deleteMoment(characterId, it.updatedAt, timelineAlreadyDeleted = true) }
    }

    /** Delete one real presence record, its private snapshot and its derived
     * timeline entry; never remove the user's original chat message. */
    @Synchronized
    fun deleteMoment(characterId: String, at: Instant, timelineAlreadyDeleted: Boolean = false): Boolean {
        val history = mutableHistories.value[characterId].orEmpty()
        val moments = history.filter { it.updatedAt == at }
        val current = mutableStates.value[characterId]?.takeIf { it.updatedAt == at }
        if (moments.isEmpty() && current == null) return false
        mutableHistories.value = mutableHistories.value +
            (characterId to history.filterNot { it.updatedAt == at })
        if (current != null) mutableStates.value = mutableStates.value - characterId
        messageMoments.entries.removeAll { it.value.characterId == characterId && it.value.updatedAt == at }
        if (selectedMessageAnchor?.characterId == characterId &&
            selectedMessageAnchor?.state?.updatedAt == at) selectedMessageAnchor = null
        persist()
        (moments + listOfNotNull(current)).distinctBy { it.updatedAt }.forEach { moment ->
            val eventId = moment.provenanceId.takeIf(String::isNotBlank)
                ?.let { "presence-$it-$characterId" }
                ?: "presence-$characterId-${moment.updatedAt.toEpochMilli()}"
            if (!timelineAlreadyDeleted) SharedExperienceTimeline.deleteEvent(eventId)
            if (moment.provenanceId.isNotBlank()) {
                CharacterInnerLifeStore.forgetPresenceMomentProjections(
                    characterId, moment.provenanceId, moment.updatedAt)
            }
            CharacterInnerLifeStore.forgetExactThought(characterId, moment.innerThought)
        }
        return true
    }

    @Synchronized
    fun clearCharacter(characterId: String) {
        if (characterId.isBlank()) return
        mutableStates.value = mutableStates.value - characterId
        mutableHistories.value = mutableHistories.value - characterId
        messageMoments.entries.removeAll { it.value.characterId == characterId }
        if (selectedMessageAnchor?.characterId == characterId) selectedMessageAnchor = null
        persist()
    }

    private fun recordPresenceTimeline(state: CompanionPresenceState) {
        val characterName = runCatching { MigratedDomainStores.characters.get(state.characterId).displayName }
            .getOrDefault("角色")
        val detail = buildList {
            state.statusText.takeIf(String::isNotBlank)?.let { add("状态：$it") }
            state.gesture.takeIf(String::isNotBlank)?.let {
                add(if (state.gestureVerified) "已执行动作摘要：$it" else "动作描写（无执行回执）：$it")
            }
            state.mood.takeIf(String::isNotBlank)?.let { add("心情：$it") }
            state.innerThought.takeIf(String::isNotBlank)?.let { add("心声：$it") }
        }.joinToString("；")
        if (detail.isBlank()) return
        val sourceSessionId = state.provenanceId.takeIf(String::isNotBlank)
            ?.let { SharedExperienceTimeline.eventsByIds(state.characterId, listOf(it))
                .firstOrNull()?.sessionId }.orEmpty()
        SharedExperienceTimeline.record(
            eventId = state.provenanceId.takeIf(String::isNotBlank)
                ?.let { "presence-$it-${state.characterId}" }
                ?: "presence-${state.characterId}-${state.updatedAt.toEpochMilli()}",
            characterId = state.characterId,
            channel = "此刻",
            speaker = characterName,
            content = detail,
            occurredAt = state.updatedAt,
            source = "presence",
            sessionId = sourceSessionId,
            evidenceKind = EventEvidenceKind.Inference,
        )
    }

    private fun persist() {
        val array = JSONArray()
        mutableStates.value.values.forEach { array.put(it.toJson()) }
        prefs?.edit()?.putString(KEY_STATES, array.toString())?.apply()
        val historyRoot = JSONObject()
        mutableHistories.value.forEach { (characterId, history) ->
            historyRoot.put(characterId, JSONArray().apply { history.forEach { put(it.toJson()) } })
        }
        prefs?.edit()?.putString(KEY_HISTORY, historyRoot.toString())?.apply()
        val bindings = JSONArray()
        messageMoments.forEach { (messageId, moment) ->
            bindings.put(JSONObject().put("messageId", messageId).put("state", moment.toJson()))
        }
        prefs?.edit()?.putString(KEY_MESSAGE_MOMENTS, bindings.toString())?.apply()
    }

    private fun decode(raw: String?): Map<String, CompanionPresenceState> = runCatching {
        val array = JSONArray(raw ?: "[]")
        buildMap {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val characterId = item.optString("characterId").trim()
                if (characterId.isBlank()) continue
                item.toPresenceState(characterId)?.let { put(characterId, it) }
            }
        }
    }.getOrDefault(emptyMap())

    private fun decodeHistory(raw: String?): Map<String, List<CompanionPresenceState>> = runCatching {
        val root = JSONObject(raw ?: "{}")
        buildMap {
            root.keys().forEach { characterId ->
                val array = root.optJSONArray(characterId) ?: return@forEach
                put(characterId, buildList {
                    for (index in 0 until minOf(array.length(), RECENT_HISTORY_COUNT))
                        array.optJSONObject(index)?.toPresenceState(characterId)?.let(::add)
                })
            }
        }
    }.getOrDefault(emptyMap())
}

private fun decodeMessageMoments(raw: String?): Map<String, CompanionPresenceState> = runCatching {
    val array = JSONArray(raw ?: "[]")
    buildMap {
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            val id = entry.optString("messageId")
            val state = entry.optJSONObject("state")?.toPresenceState("")
            if (id.isNotBlank() && state != null) put(id, state)
        }
    }
}.getOrDefault(emptyMap())

private fun CompanionPresenceState.toJson(): JSONObject = JSONObject().apply {
    put("characterId", characterId)
    put("statusText", statusText)
    put("gesture", gesture)
    put("gestureVerified", gestureVerified)
    put("innerThought", innerThought)
    put("mood", mood)
    if (messageMoodVerified) put("messageMoodVerified", true)
    put("updatedAt", updatedAt.toString())
    put("source", source)
    put("lastPerceptionAt", lastPerceptionAt?.toString().orEmpty())
    put("lastPerceptionNote", lastPerceptionNote)
    put("provenanceId", provenanceId)
    put("historyTurnId", historyTurnId)
    put("showInHistory", showInHistory)
    put("innerThoughtFingerprint", innerThoughtFingerprint)
    put("momentReflection", momentReflection)
}

private fun JSONObject.toPresenceState(fallbackCharacterId: String): CompanionPresenceState? {
    val id = optString("characterId").ifBlank { fallbackCharacterId }
    if (id.isBlank()) return null
    return CompanionPresenceState(
        characterId = id,
        statusText = optString("statusText"),
        gesture = optString("gesture"),
        gestureVerified = optBoolean("gestureVerified", false),
        innerThought = optString("innerThought"),
        mood = CompanionPresenceMood.text(optString("mood")),
        messageMoodVerified = optBoolean("messageMoodVerified", false),
        updatedAt = runCatching { Instant.parse(optString("updatedAt")) }.getOrDefault(Instant.EPOCH),
        source = optString("source"),
        lastPerceptionAt = optString("lastPerceptionAt").takeIf(String::isNotBlank)?.let { runCatching { Instant.parse(it) }.getOrNull() },
        lastPerceptionNote = optString("lastPerceptionNote"),
        provenanceId = optString("provenanceId"),
        historyTurnId = optString("historyTurnId"),
        showInHistory = optBoolean("showInHistory", true),
        innerThoughtFingerprint = optString("innerThoughtFingerprint"),
        momentReflection = optString("momentReflection"),
    )
}

private fun String?.cleanPresence(limit: Int): String? = this
    ?.trim()
    ?.replace(Regex("\\s+"), " ")
    ?.take(limit)
    ?.takeIf(String::isNotBlank)
