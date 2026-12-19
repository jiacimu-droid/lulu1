package com.jiacimu.lulu.data

/** Space out independent decisions; an unfinished wake goal has no attempt-count limit. */
internal object CommitmentCallRetryPolicy {

    /** First round honors the already promised channel. Later contact is
     * exclusively the role's choice, checked against actual call permissions.
     * Empty means no outbound contact, not an invitation to auto-redial. */
    // @LOCKED-LOGIC [L-03] 首次真实履约，后续联系由角色选择并遵守实际授权。
    fun wakeContactAction(
        attempt: Int, originalDeliveryAction: String,
        contact: WakeActionPlanner.Contact?, callsEnabled: Boolean,
        cue: WakeActionPlanner.Cue? = null,
    ): String = when {
        // A role-selected pause cannot become a call just because contact had
        // a stale/conflicting channel value.
        cue == WakeActionPlanner.Cue.WAIT -> ""
        attempt == 1 -> if (callsEnabled) "start_call" else ""
        contact == WakeActionPlanner.Contact.CALL && callsEnabled -> "start_call"
        contact == WakeActionPlanner.Contact.MESSAGE -> "send_private_message"
        else -> ""
    }

    /** Fallback review interval only if the role did not select one. */
    // @LOCKED-LOGIC [L-02] 五分钟仅是未提供复查时机的默认值，不是强制周期。
    fun nextInCallWakeReviewSeconds(attempt: Int): Long? =
        if (attempt > 0) 5L * 60L else null

    /** Defer a scheduled retry while the previous spoken round is unfinished. */
    fun shouldDeferInCallWakeDecision(
        followUpKind: String, inCall: Boolean, thinking: Boolean,
        speaking: Boolean, opening: Boolean,
    ): Boolean = followUpKind == "retry" && inCall &&
        (thinking || speaking || opening)

    /** Each scheduled wake follow-up is a new role decision. */
    fun followUpKindForWakeRound(attempt: Int, alarmCreated: Boolean): String =
        if (alarmCreated && attempt > 0) "retry" else ""


    // @LOCKED-LOGIC [L-01] 叫醒没有最大尝试次数或最终自动检查轮次。
    fun isFinalCheck(task: CommitmentTask, attempt: Int, callsEnabled: Boolean): Boolean =
        when {
            task.isWakeResponsibility() -> false
            task.deliveryAction == "start_call" -> attempt > 1
            else -> false
        }

    /** Missing role timing gets a review, not an automatic replay of the old action. */
    fun nextDelaySeconds(task: CommitmentTask, attempt: Int, callsEnabled: Boolean): Long? = when {
        task.isWakeResponsibility() -> nextInCallWakeReviewSeconds(attempt)
        task.deliveryAction == "start_call" && attempt == 1 -> task.defaultResultReviewSeconds()
        else -> null
    }
}

/** Used only when no time was selected. A technical alarm has no outcome to review. */
internal fun CommitmentTask.defaultResultReviewSeconds(): Long? =
    if (retainsUnverifiedResponsibility()) CharacterSceneCadence.PRIVATE_ONLINE_PULSE_SECONDS.toLong() else null

internal fun CommitmentTask.isWakeResponsibility(): Boolean {
    // A user-supplied create_alarm label is not a promise to call, even if
    // it mentions waking up. The local alarm still rings through alarm_only.
    if (isStandaloneDeviceAlarm()) return false
    val text = "$goal $completionCondition".lowercase()
    // Asking someone to GO to sleep is not a request to WAKE them up.
    // Misclassifying "每天叫我睡觉" caused bedtime calls to retry as wake alarms.
    val explicitlyWake = listOf("叫醒", "喊醒", "起床", "醒来", "wake", "睡醒").any(text::contains)
    // "叫我学习 / 喊我回来 / 叫我睡觉" are ordinary reminders,
    // not evidence that the owner is asleep. Never add wake-up retries.
    return explicitlyWake
}
