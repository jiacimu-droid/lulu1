package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject

internal fun encodeCommitmentTasks(values: List<CommitmentTask>): String = JSONArray().apply {
    values.forEach { task ->
        put(JSONObject().apply {
            put("id", task.id)
            put("characterId", task.characterId)
            put("lexiconEntryId", task.lexiconEntryId ?: JSONObject.NULL)
            put("sourceEventIds", JSONArray(task.sourceEventIds))
            put("sourceTurnId", task.sourceTurnId ?: JSONObject.NULL)
            put("goal", task.goal)
            put("status", task.status.name)
            put("dueAt", task.dueAt?.toString() ?: JSONObject.NULL)
            put("timezone", task.timezone ?: JSONObject.NULL)
            put("nextCheckAt", task.nextCheckAt?.toString() ?: JSONObject.NULL)
            put("completionCondition", task.completionCondition)
            put("verificationMode", task.verificationMode)
            task.cancellation?.let { put("cancellation", it.json()) }
            task.workshopTarget?.let { put("workshopTarget", it.json()) }
            put("completionEvidenceIds", JSONArray(task.completionEvidenceIds))
            put("lastVerificationReason", task.lastVerificationReason)
            put("steps", JSONArray(task.steps))
            put("deliveryAction", task.deliveryAction)
            put("repeat", task.repeat)
            put("promiseKind", task.promiseKind)
            put("dailyBaseDueAt", task.dailyBaseDueAt?.toString() ?: JSONObject.NULL)
            put("dailyNextDueAt", task.dailyNextDueAt?.toString() ?: JSONObject.NULL)
            put("dailyNextAlarmId", task.dailyNextAlarmId ?: JSONObject.NULL)
            put("dailyAttempts", JSONArray().apply {
                task.dailyAttempts.forEach { old -> put(JSONObject()
                    .put("dueAt", old.dueAt.toString())
                    .put("status", old.status).put("result", old.result)
                    .put("attemptCount", old.attemptCount)
                    .put("reviewAlarmId", old.reviewAlarmId ?: JSONObject.NULL)
                    .put("reviewAt", old.reviewAt?.toString() ?: JSONObject.NULL)
                    .put("reviewReceivedAt", old.reviewReceivedAt?.toString() ?: JSONObject.NULL)
                    .apply {
                        old.cancellation?.let { put("cancellation", it.json()) }
                        if (old.completionEvidenceIds.isNotEmpty()) {
                            put("completionEvidenceIds", JSONArray(old.completionEvidenceIds))
                            put("workshopRoom", old.workshopRoom)
                            put("workshopRole", old.workshopRole)
                        }
                    })
                }
            })
            put("currentStep", task.currentStep)
            put("attemptCount", task.attemptCount)
            put("lastActionResult", task.lastActionResult)
            put("wakeAttemptHistory", JSONArray(task.wakeAttemptHistory))
            put("startNow", task.startNow)
            put("immediateRetryAt", task.immediateRetryAt?.toString() ?: JSONObject.NULL)
            put("revision", task.revision)
            put("linkedAlarmId", task.linkedAlarmId ?: JSONObject.NULL)
            put("executionToken", task.executionToken ?: JSONObject.NULL)
            put("lastAlarmScheduledAt", task.lastAlarmScheduledAt?.toString() ?: JSONObject.NULL)
            put("lastAlarmReceivedAt", task.lastAlarmReceivedAt?.toString() ?: JSONObject.NULL)
            put("lastAlarmDeliverySource", task.lastAlarmDeliverySource)
            put("followUpKind", task.followUpKind)
            put("createdAt", task.createdAt.toString())
            put("updatedAt", task.updatedAt.toString())
        })
    }
}.toString()

