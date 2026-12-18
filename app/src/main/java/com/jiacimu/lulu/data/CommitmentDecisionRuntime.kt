package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.time.Instant

/** Applies an explicit model decision, never inferred from private thoughts or reply keywords. */
internal object CommitmentDecisionRuntime {
    private val mutex = Mutex()
    private const val PREFS = "lulu_semantic_commitment_turns"

    fun handled(context: Context, characterId: String, evidenceIds: List<String>): Boolean {
        if (evidenceIds.isEmpty()) return false
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet("handled", emptySet()).orEmpty()
        return evidenceIds.all { "$characterId:${it.substringBefore(":group:")}" in saved }
    }

    /**
     * The model has the sole authority to interpret the date, time and which
     * prior promise to amend. This recovery runs only when the normal role
     * decision already produced a reply but lost or contradicted its structured
     * scheduling action. No parser can manufacture or override a deadline.
     */
    suspend fun applyModelRecovery(
        context: Context,
        characterId: String,
        sourceTurnId: String,
        evidenceIds: List<String>,
        drafts: List<CommitmentTaskDraft>,
        cancellationView: CommitmentProofView? = null,
    ): List<CommitmentTask> = mutex.withLock {
        if (evidenceIds.isEmpty() || characterId.isBlank()) return@withLock emptyList()
        CommitmentTaskStore.initialize(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val recoveryKey = "$characterId:$sourceTurnId"
        if (recoveryKey in prefs.getStringSet("recovery_handled", emptySet()).orEmpty())
            return@withLock emptyList()

        val before = CommitmentTaskStore.snapshot(characterId)
        val active = before.filter { it.isCurrentResponsibility(Instant.now()) }
        val sourceIds = evidenceIds.map { it.substringBefore(":group:") }.toSet()
        val proposed = drafts.filter { draft ->
            // One user turn may contain SEVERAL independent accepted promises.
            // Earlier code suppressed every subsequent create as soon as any task
            // shared the source message, silently losing the other obligations.
            // Reconcile only an already-stored, identical goal from this source;
            // the typed applier still handles duplicate alarm/clock protection.
            draft.action != "create" || active.none { existing ->
                existing.sourceEventIds.any { it.substringBefore(":group:") in sourceIds } &&
                    existing.goal.trim().equals(draft.goal.trim(), ignoreCase = true) &&
                    existing.sameStandingScopeAs(draft)
            }
        }
        proposed.forEach { draft ->
            if (draft.action != "create") require(active.any { it.id == draft.targetTaskId }) {
                "恢复决策没有选中有效约定ID，未更改其他日程"
            }
        }
        val outcomes = applyCommitmentTaskDrafts(characterId, sourceTurnId, evidenceIds, proposed,
            cancellationView = cancellationView)
        val schedulingReceipts = outcomes.filter {
            it.action in setOf("skip_occurrence", "review") || (it.action == "cancel" && it.appliedTaskId == null)
        }.map { "id=${it.appliedTaskId ?: "未落成"}；${it.note}" }
        val changed = CommitmentTaskStore.snapshot(characterId).filter { after ->
            before.none { it.id == after.id && it.revision == after.revision }
        }
        val recovered = prefs.getStringSet("recovery_handled", emptySet())
            .orEmpty().toMutableList()
        recovered += recoveryKey
        check(prefs.edit().putStringSet("recovery_handled", recovered.takeLast(2000).toSet())
            .commit()) { "无法保存补救执行回执" }
        // The recovery path must trigger the same owner-selected follow-up as
        // the primary planner. Otherwise promises recovered after a delivered
        // bubble are saved but never re-enter the character's action loop.
        scheduleUndatedFollowThroughIfNeeded(context, characterId, changed)
        if (changed.isNotEmpty() || schedulingReceipts.isNotEmpty()) SharedExperienceTimeline.record(
            eventId = "commitment:model-recovery:$sourceTurnId",
            characterId = characterId, channel = "约定保存与执行回执",
            speaker = "执行器",
            content = (changed.map { task ->
                "model-selected id=${task.id}; promiseKind=${task.promiseKind.ifBlank { "unknown" }}; dueAt=${task.dueAt}; goal=${task.goal}; status=${task.status}; actual=${task.readableLastResult()}"
            } + schedulingReceipts).joinToString("\n"),
            source = "commitment-decision", evidenceKind = EventEvidenceKind.ToolResult,
            triggerExtraction = false,
        )
        changed
    }

    private fun scheduleUndatedFollowThroughIfNeeded(
        context: Context, characterId: String, changed: List<CommitmentTask>,
    ) {
        if (changed.any { !it.startNow && it.needsUndatedActionReview() &&
                !(it.promiseKind == "promise" && it.status == CommitmentTaskStatus.WaitingForFeedback) } &&
            RoleDayScheduleStore.undatedCommitmentsToPlan(context, characterId).isNotEmpty()) {
            // Save the accepted responsibility first; ask its owner to choose
            // an actual next action through the existing unified decision loop.
            // This never manufactures a clock time or promises an already-run tool.
            ProactivePerceptionScheduler.scheduleOwnIdeaFollowThrough(context, characterId)
        }
    }

    suspend fun applyDeliveredPrivatePromises(
        context: Context,
        characterId: String,
        delivery: List<DeliveredRoleMessageRef>,
        changes: JSONArray,
    ): String? {
        val conversationId = delivery.firstOrNull()?.conversationId ?: return null
        val conversation = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == conversationId && it.characterId == characterId && it.groupChat == null
        } ?: return null
        val candidateIds = delivery.filter { it.conversationId == conversationId }
            .mapTo(hashSetOf(), DeliveredRoleMessageRef::messageId)
        val evidenceIds = MigratedDomainStores.chat.messages(conversation.id).value.filter {
            it.id in candidateIds && it.sender == LuluChatMessage.Sender.Character &&
                it.status == LuluChatMessage.Status.Sent && it.authorCharacterId == characterId && !it.onBehalfByOwner
        }.map(LuluChatMessage::id)
        val authored = CommitmentDecisionProtocol.deliveredPrivatePromiseChanges(
            changes, hasDeliveredPrimaryMessage = evidenceIds.isNotEmpty())
        if (authored.length() == 0) return null
        return try {
            val turnId = "$conversationId:self-promise:${evidenceIds.last()}:$characterId"
            "同轮自主承诺：${apply(context, characterId, turnId, evidenceIds, authored)}"
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            "同轮自主承诺未保存：${failure.javaClass.simpleName}；真实发言仍保留。"
        }
    }

    suspend fun apply(context: Context, characterId: String, sourceTurnId: String,
        evidenceIds: List<String>, changes: JSONArray,
        proofView: CommitmentProofView? = null,
        cancellationView: CommitmentProofView? = proofView,
    ): String = mutex.withLock {
        if (handled(context, characterId, evidenceIds)) return@withLock "本轮约定变更已有保存回执，未重复执行。"
        CommitmentTaskStore.initialize(context)
        val active = CommitmentTaskStore.active(characterId)
        val drafts = CommitmentDecisionProtocol.drafts(changes, active)
        val before = CommitmentTaskStore.snapshot(characterId).associateBy(CommitmentTask::id)
        val outcomes = applyCommitmentTaskDrafts(characterId, sourceTurnId, evidenceIds, drafts, proofView, cancellationView)
        val completed = outcomes.filter { it.action == "complete" }.mapNotNull { it.appliedTaskId }.toSet()
        // A rejected completion suggestion cannot change music/alarms.
        if (evidenceIds.isNotEmpty() && CommitmentTaskStore.snapshot(characterId).any {
                it.id in completed && it.status == CommitmentTaskStatus.Completed &&
                    before[it.id]?.status != CommitmentTaskStatus.Completed && it.isWakeResponsibility()
            }) WakeMusicCoordinator.onModelConfirmedWake(context, characterId)
        // Once the model verifies a nightly occurrence, keep the original
        // recurring promise alive without adding another independent task.
        CommitmentTaskStore.snapshot(characterId).filter { task ->
            task.id in completed && task.repeat == "daily" &&
                task.status == CommitmentTaskStatus.Completed
        }.forEach { task ->
            CommitmentTaskStore.advanceDailyAfterAttempt(context, task.id, task.executionToken)
        }
        val changed = CommitmentTaskStore.snapshot(characterId).filter { before[it.id]?.revision != it.revision }
        scheduleUndatedFollowThroughIfNeeded(context, characterId, changed)
        changed.filter { ImmediateCommitmentDecision.readyToReview(it, Instant.now()) }.forEach { task ->
            ProactivePerceptionScheduler.scheduleImmediateCommitmentReview(context, task)
        }
        if (evidenceIds.isNotEmpty()) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val saved = prefs.getStringSet("handled", emptySet()).orEmpty().toMutableList()
            saved += evidenceIds.map { "$characterId:${it.substringBefore(":group:")}" }
            check(prefs.edit().putStringSet("handled", saved.takeLast(2000).toSet()).commit())
        }
        // A failed draft used to collapse into the generic "nothing
        // changed" line, hiding which change failed and why. Name each
        // failure so the next turn can correct the claim instead of
        // repeating that the change was made.
        val failedLines = outcomes.filter { it.appliedTaskId == null }.map {
            "未落成：${it.action}「${it.goal}」——${it.note}"
        }
        val changedLines = changed.map {
            "id=${it.id}; 关联记录id=${it.lexiconEntryId}; goal=${it.goal}; promiseKind=${it.promiseKind.ifBlank { "unknown" }}; dueAt=${it.dueAt}; status=${it.status}; 实际结果=${it.readableLastResult()}"
        }
        val schedulingLines = outcomes.filter {
            it.action in setOf("skip_occurrence", "review") && it.appliedTaskId != null
        }.map {
            "id=${it.appliedTaskId}; ${it.note}"
        }
        val receipt = if (drafts.isEmpty()) "本轮模型判断没有约定变化。"
            else (changedLines + schedulingLines + failedLines).joinToString("\n")
                .ifBlank { "未新增或更改任务，已有记录保持原状。" }
        if (drafts.isNotEmpty()) SharedExperienceTimeline.record(
            eventId = "commitment:$sourceTurnId", characterId = characterId, channel = "约定保存与执行回执",
            speaker = "执行器", content = receipt, occurredAt = Instant.now(), source = "commitment-decision",
            evidenceKind = EventEvidenceKind.ToolResult, triggerExtraction = false,
        )
        receipt
    }
}

