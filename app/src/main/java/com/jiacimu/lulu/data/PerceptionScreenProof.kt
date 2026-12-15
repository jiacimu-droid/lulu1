package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.system.LuluScreenFrameHandoff
import com.jiacimu.lulu.system.PendingScreenResult
import org.json.JSONObject

/** A one-shot continuation of an existing physical observation, never an
 * authorization to capture. Nothing here creates or completes a duty. */
internal class PerceptionScreenProof(
    private val context: Context, private val role: String, private val requestId: String,
    tool: String, fingerprint: String, requested: Boolean, private val demand: ScreenDemand?,
    private val cause: SharedTimelineEvent?, private val planId: String,
) {
    private val direct = demand?.privateOrigin()
    private val pending = PendingScreenResult.observation(context, role, requestId, tool, fingerprint,
        requested, if (demand != null) direct else cause)
    private val evidenceId = "tool-$role-$requestId"
    private val plan = loadPlan()
    private val task = plan?.commitmentTaskId?.takeIf(String::isNotBlank)?.let(::loadTask)

    private fun loadPlan() = if (planId.isBlank()) null else
        RoleDayScheduleStore.storedPlans(context, role).singleOrNull { it.id == planId && it.characterId == role }

    private fun loadTask(id: String) = CommitmentTaskStore.tasks.value.singleOrNull {
        it.id == id && it.characterId == role
    }

    private fun sameScope(): Boolean {
        if (demand != null && (direct == null || !demand.privateOwnerCurrent())) return false
        if (cause != null && direct != null && cause != direct &&
            cause != CharacterActionEvidence.resolve(role, cause.id)) return false
        if (planId.isBlank()) return true
        val before = plan ?: return false
        val live = loadPlan() ?: return false
        // The real tool receipt may itself have advanced a daily slot. A
        // cancellation, reassignment or different occurrence is not that fact.
        if (live.createdAt != before.createdAt || live.originEvidenceId != before.originEvidenceId ||
            live.originEvidenceRevision != before.originEvidenceRevision ||
            live.commitmentTaskId != before.commitmentTaskId || live.activityAction != before.activityAction ||
            live.lastMutationRequestId != before.lastMutationRequestId || live.rescheduleCount != before.rescheduleCount ||
            live.targetCharacterId != before.targetCharacterId || live.targetResidentId != before.targetResidentId ||
            live.status !in setOf("planned", "due", "completed") ||
            ((live.dueAt != before.dueAt || live.status == "completed") && live.resultEvidenceId != evidenceId))
            return false
        if (before.commitmentTaskId.isBlank()) return true
        val oldTask = task ?: return false
        val current = loadTask(before.commitmentTaskId) ?: return false
        return current.createdAt == oldTask.createdAt && current.sourceTurnId == oldTask.sourceTurnId &&
            current.revision == oldTask.revision && current.sourceEventIds == oldTask.sourceEventIds &&
            current.deliveryAction == oldTask.deliveryAction && current.dueAt == oldTask.dueAt &&
            current.goal == oldTask.goal && current.completionCondition == oldTask.completionCondition &&
            current.status != CommitmentTaskStatus.Cancelled
    }

    fun seal(execution: JSONObject, result: JSONObject) {
        if (!result.optBoolean("framePendingModel")) return
        val event = SharedExperienceTimeline.eventsByIds(role, listOf(evidenceId)).singleOrNull() ?: return
        if (event.content != execution.toString()) return
        val gate = pending.bind(execution.getString("result"), ::sameScope)
        LuluScreenFrameHandoff.seal(role, requestId, result.optString("capturedAt"), event, gate)
    }
}
