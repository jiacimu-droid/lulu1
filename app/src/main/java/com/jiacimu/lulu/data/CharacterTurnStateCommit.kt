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
        // Settle any earlier pending social expectation if this turn responded to a real user statement,
        // and optionally record a newly authored pre-response socialExpectation for outbound bids.
        SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId))
            .firstOrNull { it.evidenceKind == EventEvidenceKind.UserStatement }
            ?.let { userEvent ->
                CharacterInnerLifeStore.resolveSocialExpectation(
                    characterId, userEvent.id, userEvent.content.take(300), now,
                )
            }
        if (selectedAction in setOf("message", "reply", "game_invite", "world_invite", "moment", "call")) {
            appraisal?.optJSONObject("socialExpectation")?.let { proposal ->
                CharacterInnerLifeStore.beginSocialExpectation(
                    characterId, observationId.ifBlank { evidenceId }, selectedAction, proposal, now,
                )
            }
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
