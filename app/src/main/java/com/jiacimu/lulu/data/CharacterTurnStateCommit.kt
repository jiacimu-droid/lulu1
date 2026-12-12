package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Shared post-decision causal commit for live private replies, calls, group turns,
 * and autonomous perception. The scene adapters still own their IO and model
 * choices; this owns the order of the durable subjective trace, optional inner
 * voice, and finally the acknowledgement of already-witnessed stimuli.
 *
 * No new storage or model call. An interruption before acknowledgement leaves
 * the same real evidence available to the existing recovery path. The existing
 * stores remain the sole authorities for identity, psychology, and receipts.
 */
internal object CharacterTurnStateCommit {
    /** Meeting and other scene adapters use the same durable causal ordering
     * without pretending that a model turn has acknowledged unrelated stimuli.
     * The caller must pass an already-recorded, role-owned source evidence ID. */
    fun recordDurableDecision(
        characterId: String,
        evidenceId: String,
        appraisal: JSONObject?,
        innerLife: JSONObject?,
        innerThoughtBasis: JSONObject?,
        selectedAction: String,
        innerThought: String,
        reason: String,
        now: Instant,
        alternatives: JSONArray? = null,
        recordInnerVoice: Boolean = true,
        voiceFingerprint: String = "",
        observationId: String = "",
        dueMotiveReviews: List<CharacterMotiveReview> = emptyList(),
        historyTurnId: String = "",
        afterCausalRecord: () -> Unit = {},
    ) {
        // The album may have been withdrawn while a turn was in flight.
        if (SharedGameOutcome.blocked(characterId, evidenceId)) return
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = characterId,
            evidenceId = evidenceId,
            appraisal = appraisal,
            innerLife = innerLife,
            innerThoughtBasis = innerThoughtBasis,
            selectedAction = selectedAction,
            innerThought = innerThought,
            reason = reason,
            now = now,
            alternatives = alternatives,
            observationId = observationId,
            historyTurnId = historyTurnId,
        )
        // Settle any earlier pending social expectation if this turn responded to a real user statement,
        // and optionally record a newly authored pre-response socialExpectation for outbound bids.
        val socialAction = selectedAction in setOf("message", "reply", "game_invite", "world_invite", "moment", "call")
        CharacterInnerLifeStore.updateTurnSocialExpectations(
            characterId, evidenceId, observationId.ifBlank { evidenceId }, selectedAction,
            appraisal?.optJSONObject("socialExpectation").takeIf { socialAction }, now)
        if (socialAction) {
            innerLife?.optJSONObject("emotion")?.let { emo ->
                val strength = emo.optInt("strength", 0)
                if (strength >= 2) {
                    val valence = emo.optDouble("valence", 0.0).takeIf(Double::isFinite) ?: 0.0
                    val arousal = emo.optDouble("arousal", 0.0).takeIf(Double::isFinite) ?: 0.0
                    val intensity = ((strength / 4.0) * 0.7 + kotlin.math.abs(arousal) * 0.3).coerceIn(0.2, 1.0)
                    EmbodiedBodyRuntime.onMeaningfulInteraction(characterId, now, intensity, valence)
                }
            }
        }
        // Each adapter can persist its previously existing ancillary state
        // before an event is consumed. Failure must not claim that event.
        afterCausalRecord()
        CharacterInnerLifeStore.finishPrivateTurn(
            characterId, evidenceId, innerThought, recordInnerVoice, voiceFingerprint, now, dueMotiveReviews,
        )
        if (CharacterOpenConcernRuntime.hasProposals(appraisal)) {
            CompanionOnlineStore.schedulePersistedConcernReview(characterId, now)
        }
    }

    fun commit(
        context: Context,
        characterId: String,
        perception: CharacterPerceptionInput,
        direct: List<PerceptionStimulus>,
        claimDirect: Boolean,
        evidenceId: String,
        appraisal: JSONObject?,
        innerLife: JSONObject?,
        innerThoughtBasis: JSONObject?,
        selectedAction: String,
        innerThought: String,
        reason: String,
        now: Instant,
        alternatives: JSONArray? = null,
        recordInnerVoice: Boolean = true,
        voiceFingerprint: String = "",
        observationId: String = "",
        historyTurnId: String = "",
        afterCausalRecord: () -> Unit = {},
    ) {
        recordDurableDecision(
            characterId, evidenceId, appraisal, innerLife, innerThoughtBasis,
            selectedAction, innerThought, reason, now, alternatives, recordInnerVoice,
            voiceFingerprint, observationId, dueMotiveReviews = perception.dueMotiveReviews,
            historyTurnId = historyTurnId,
            afterCausalRecord = afterCausalRecord,
        )
        if (SharedGameOutcome.blocked(characterId, evidenceId)) return
        // Exact plan versions and inner voice were committed together above.
        if (CharacterOpenConcernRuntime.proposals(appraisal).any { it.opt("reviewSoon") == true }) {
            runCatching {
                RoleDayScheduleStore.arrangeQuickConcernCheck(
                    context, characterId, appraisal, observationId.ifBlank { evidenceId }, now,
                )
            }.onFailure {
                CompanionPresenceStore.recordPerceptionAttempt(
                    characterId, "挂心的短时回看未保存：${it.message.orEmpty().take(120)}")
            }
        }
        CharacterPerceptionContext.acknowledge(
            context, characterId, perception, direct = direct,
            claimDirect = claimDirect,
        )
    }
}
