package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.time.Instant

/**
 * A real two-stage bridge for salient interaction events.
 *
 * Stage one interprets witnessed evidence and COMMITS the resulting subjective
 * state before any subsequent autonomous action planner is invoked. Stage two
 * uses that durable state; it cannot retroactively invent the state that
 * supposedly caused its action. Ordinary phone/chat replies are not slowed
 * down by an extra model call.
 */
internal object CharacterCausalAppraisalStage {
    private const val MAX_MODEL_ATTEMPTS_PER_EVENT = 2
    private const val MIN_INTERVAL_BETWEEN_BACKGROUND_APPRAISALS_MS = 5 * 60_000L

    /**
     * A failing legacy event must never charge the user every time the app
     * wakes, or block current chat. At most an initial attempt and one retry.
     * A corrected event revision receives a distinct budget; old receipts
     * cannot be inflated by re-opening the chat.
     */
    @Synchronized
    fun hasExhaustedAttempts(context: Context, characterId: String, evidenceId: String): Boolean {
        val event = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
            .firstOrNull() ?: return true
        val store = context.applicationContext.getSharedPreferences("lulu_causal_reflection_budget_v1", Context.MODE_PRIVATE)
        return store.getInt("$characterId:$evidenceId:${event.revision}", 0) >= MAX_MODEL_ATTEMPTS_PER_EVENT
    }

    @Synchronized
    fun claimModelAttempt(context: Context, characterId: String, evidenceId: String): Boolean {
        val event = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
            .firstOrNull() ?: return false
        val store = context.applicationContext.getSharedPreferences("lulu_causal_reflection_budget_v1", Context.MODE_PRIVATE)
        val key = "$characterId:$evidenceId:${event.revision}"
        val count = store.getInt(key, 0)
        if (count >= MAX_MODEL_ATTEMPTS_PER_EVENT) return false
        // Separate NEW events must not launch several expensive reflection
        // models back-to-back while the companion is actively chatting.
        val now = System.currentTimeMillis()
        val recent = store.getLong("latest_model_attempt:$characterId", 0L)
        if (recent > 0L && now >= recent &&
            now - recent < MIN_INTERVAL_BETWEEN_BACKGROUND_APPRAISALS_MS) return false
        return store.edit().putInt(key, count + 1)
            .putLong("latest_model_attempt:$characterId", now).commit()
    }

    /** No extra psychological model call may pre-empt actual unanswered chat. */
    fun canAppraiseBeforeAction(unreadText: String, awaitingReplyContext: String): Boolean =
        unreadText.isBlank() && awaitingReplyContext.isBlank()

    internal data class Outcome(
        val evidenceId: String,
        val evidenceDescription: String,
        val mood: String,
        val innerThought: String,
    )

    /** Only consequential witnessed interactions merit a separate pre-action
     * appraisal. Ambient world ticks and ordinary voice/chat replies stay fast.
     */
    fun eligible(event: SharedTimelineEvent): Boolean =
        event.evidenceKind == EventEvidenceKind.Observation && when {
            event.source == InteractionSignalBridge.SOURCE ->
                event.id.startsWith("interaction-call-end-") &&
                    !InteractionSignalBridge.isRoleInitiatedCallEnd(event)
            // Genuine touch and visits also change social context without a new text bubble.
            event.id.startsWith("world-touch-") || event.id.startsWith("world-visit-") ||
                event.id.startsWith("world-behavior-") ->
                event.source == "meeting" || event.source == "digital-world"
            else -> false
        }

    fun latestPending(events: List<SharedTimelineEvent>): SharedTimelineEvent? =
        events.filter(::eligible).maxByOrNull { it.occurredAt }

    /** A stage-one receipt does not mean a real action decision has completed. */
    fun hasCompletedDecision(characterId: String, evidenceId: String): Boolean =
        hasDecisionReceipt(CharacterInnerLifeStore.snapshot(characterId).optJSONArray("decisions"), evidenceId)

    fun hasDecisionReceipt(decisions: JSONArray?, evidenceId: String): Boolean =
        evidenceId.isNotBlank() && decisions != null && (0 until decisions.length()).any { index ->
            decisions.optJSONObject(index)?.optString("causalEvidenceId") == evidenceId
        }

    fun hasAppraisalReceipt(transitions: JSONArray?, evidenceId: String): Boolean =
        evidenceId.isNotBlank() && transitions != null && (0 until transitions.length()).any { index ->
            val entry = transitions.optJSONObject(index)
            entry?.optString("evidenceId") == evidenceId &&
                entry.optString("selectedAction") == "appraise"
        }

    /** Resume the saved inner state if the process died between appraisal and action.
     * The event does not need to be reinterpreted or charged for a second time.
     */
    fun resumeCommitted(characterId: String, evidenceId: String): Outcome? {
        if (evidenceId.isBlank() || hasCompletedDecision(characterId, evidenceId)) return null
        val transitions = CharacterInnerLifeStore.snapshot(characterId)
            .optJSONArray("causalTransitions") ?: return null
        if (!hasAppraisalReceipt(transitions, evidenceId)) return null
        val event = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
            .firstOrNull() ?: return null
        val presence = CompanionPresenceStore.current(characterId)
        return Outcome(
            evidenceId = evidenceId,
            evidenceDescription = CharacterPerceptionContext.stimulus(event).description,
            mood = presence?.mood.orEmpty(),
            innerThought = presence?.innerThought.orEmpty(),
        )
    }

    /**
     * produce is the existing model gateway, injected so the stage is
     * testable without an Android or network dependency.
     *
     * A parse/network failure leaves evidence unclaimed, so later perception
     * can retry. A valid "nothing changed" appraisal is allowed and is claimed.
     */
    suspend fun reflect(
        context: Context,
        characterId: String,
        pending: List<SharedTimelineEvent>,
        now: Instant,
        produce: suspend (SharedTimelineEvent) -> String,
    ): Outcome? {
        val event = latestPending(pending) ?: return null
        if (PerceptionStimulusLedger.hasSeen(context, characterId, event.id, event.revision)) return null
        val parsed = ModelStructuredOutput.objectOrNull(produce(event)) ?: return null
        val appraisal = parsed.optJSONObject("appraisal")
        val innerLife = parsed.optJSONObject("innerLife")?.let { original ->
            JSONObject(original.toString()).apply {
                // If the model names a feeling but omits its cause, ground the
                // cause in the actual event, never in a guessed user motive.
                optJSONObject("emotion")?.let { emotion ->
                    if (emotion.optString("feeling").isNotBlank() &&
                        emotion.optString("cause").isBlank()) {
                        emotion.put("cause", "刚刚实际发生的互动：${event.content.take(150)}")
                    }
                }
            }
        }
        val mood = parsed.optString("mood").trim()
            .ifBlank { innerLife?.optJSONObject("emotion")?.optString("feeling").orEmpty() }
            .take(80)
        val rawThought = parsed.optString("innerThought").trim()
        val basis = parsed.optJSONObject("innerThoughtBasis")
        // Do not mark an invalid/empty provider response as a successful appraisal.
        if (appraisal == null && innerLife == null && mood.isBlank() && rawThought.isBlank()) return null
        // Do NOT claim the evidence before the private state is durably saved.
        // If persistence fails, the still-pending event must be recoverable.
        val verified = CharacterPerceptionContext.stimulus(event)
        val previous = CharacterInnerLifeStore.snapshot(characterId)
        val delta = PrivateStateDeltaEngine.evaluate(
            previous = previous, proposal = innerLife,
            appraisal = appraisal, basis = basis, thought = rawThought,
            hasFreshDirectObservation = true,
        )
        val grounded = CharacterHeartVoicePolicy.keepOrBlank(
            thought = rawThought, innerLife = innerLife, basis = basis,
            delta = delta, hasFreshEvidence = true,
        )
        // The emotion and any new motive are committed before the action model runs.
        if (innerLife != null) CharacterInnerLifeStore.observe(
            characterId, verified.evidenceId, verified.description, innerLife,
            verified.socialIds, now,
        )
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = characterId, evidenceId = verified.evidenceId,
            appraisal = appraisal, innerLife = innerLife,
            innerThoughtBasis = basis, selectedAction = "appraise",
            innerThought = grounded,
            reason = appraisal?.optString("meaning").orEmpty().ifBlank { "留意刚发生的互动" },
            now = now,
            alternatives = parsed.optJSONArray("alternatives"),
        )
        CharacterInnerLifeStore.recordInnerVoice(
            characterId, verified.evidenceId, grounded, now, delta.fingerprint,
        )
        if (mood.isNotBlank() || grounded.isNotBlank() ||
            (appraisal?.optJSONArray("privateIdeas")?.length() ?: 0) > 0) {
            CompanionPresenceStore.update(
                characterId = characterId, statusText = null, gesture = null,
                innerThought = grounded.takeIf(String::isNotBlank),
                mood = mood.takeIf(String::isNotBlank),
                source = "互动感知·私人反应", now = now,
                innerThoughtFingerprint = delta.fingerprint,
                momentReflection = if (delta.meaningful) CharacterMomentSnapshot.reflection(
                    innerLife, basis, appraisal, innerThought = grounded,
                ) else "",
            )
        }
        CompanionPresenceStore.recordPerceptionAttempt(characterId,
            "已理解互动事件并保存私人状态 · ${event.id.take(45)}", now)
        // Record that we handled this observation only after its resulting
        // appraisal and subjective continuity have been committed.
        if (!PerceptionStimulusLedger.claim(context, characterId, verified)) return null
        return Outcome(verified.evidenceId, verified.description, mood, grounded)
    }

    fun instruction(): String = """
        你在作出下一步外部行为决定之前，先独立理解一个确实发生的互动事件。
        这一阶段只负责你自己的感受、看法、矛盾和愿望变化，暂时不向用户说话，也不调用工具。
        只依据证据与既有关系、性格和持续状态，区分事实、猜测以及仍不了解的事。
        用户挂断或没有被成功转写的语音，不能断言用户生气、故意沉默或不在乎你。
        感受可以是疑惑、想念、坦然、委屈、关心，也可能没有新的感受；不要为了有反应而造感情。
        允许同时存在两三种尚未证实、甚至互相矛盾的可能理解；它们仅是你自己的猜测，不是对用户意图的结论。
        从这次经历里认出自己最在意什么。想靠近、想弄明白、想继续手里的事都可以；确实有两股愿望拉扯时才写 tension。后续行动沿这次选择继续。
        只返回 JSON：{"appraisal":{"meaning":"你如何看待事实","uncertainty":"不能确定什么","responseAim":"如想行动，你希望达到什么","possibleReadings":["可能的私人解释（最多三条，不是事实）"],"tension":"确实存在的两难与顾虑","pendingConcerns":[{"status":"open","focus":"如有实际持续挂念或愿望","whyItMatters":"现实依据","possibleNextStep":"下一步"}]},"innerLife":{"emotion":{"feeling":"确实产生的感受","cause":"真实缘由","otherFeeling":"并存感受","impulse":"想做但尚未执行什么","restraint":"可选，确实存在的顾虑","strength":1}},"innerThought":"确实还没有说出口的念头，可为空","innerThoughtBasis":{"focus":"触发点","change":"和上一刻的变化","unsaidWhy":"为何尚未说出口"},"mood":"可见于此刻的简短心情","alternatives":[{"idea":"想过的一种办法","whyNot":"暂时没选择的真实理由"}]}
        其中 emotion、motives、innerThought、innerThoughtBasis、mood 均可省略，不能为了填满字段制造变化。至少保留 appraisal.meaning 或 uncertainty。
        如果同一件真实经历确实留下数件相互独立的未了问题，可选 appraisal.pendingConcerns=[{\"status\":\"open\",\"topicKey\":\"stable_topic\",\"focus\":\"自己仍在意的一个具体问题\",\"whyItMatters\":\"与真实经历相关的私人原因\",\"hesitation\":\"顾虑\",\"possibleNextStep\":\"可能选择的下一步\",\"priority\":3}]；最多四个不同主题，单项旧格式 pendingConcern 兼容。继续旧心事时沿用已记录的 threadId 并用 status=revise；暂时不再关注用 pause，重新挂心用 resume；确实了结时 status=settled 或 dismissed，可附 resolution 描述自己怎样改变了看法。没有新变化不要重复 revise；只有明确暂停的旧心事才退出当前心事，不因时间流逝自动断定持续在意已结束。没有持续心事就省略，不要为了显得深情创造永久牵挂。
        行动必须等待本阶段真实保存完成，下一阶段将用你已经形成的私人状态作出选择。
    """.trimIndent()
}
