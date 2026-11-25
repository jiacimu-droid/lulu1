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
        afterCausalRecord: () -> Unit = {},
    ) {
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
        )
        // Each adapter can persist its previously existing ancillary state
        // before an event is consumed. Failure must not claim that event.
        afterCausalRecord()
        if (recordInnerVoice) {
            CharacterInnerLifeStore.recordInnerVoice(
                characterId, evidenceId, innerThought, now, voiceFingerprint,
            )
        }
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
        afterCausalRecord: () -> Unit = {},
    ) {
        recordDurableDecision(
            characterId, evidenceId, appraisal, innerLife, innerThoughtBasis,
            selectedAction, innerThought, reason, now, alternatives, recordInnerVoice,
            voiceFingerprint, observationId, afterCausalRecord,
        )
        // A real foreground/chat/call decision is also a perception
        // opportunity. Acknowledge only the plan versions captured in its
        // input, never a newer revision or a future goal appointment.
        perception.dueMotiveReviews.forEach { review ->
            CharacterInnerLifeStore.claimMotiveReview(
                characterId, review.id, review.token, Instant.now(), coalesceDue = false)
        }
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
