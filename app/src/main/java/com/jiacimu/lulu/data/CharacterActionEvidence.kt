package com.jiacimu.lulu.data

import org.json.JSONObject

/** A model-provided ID is not an action receipt. Resolve role ownership and executed origin. */
internal object CharacterActionEvidence {
    fun resolve(role: String, id: String): SharedTimelineEvent? =
        if (role.isBlank() || id.isBlank()) null
        else if (SharedGameOutcome.isAlbumId(id)) SharedExperienceTimeline.eventsByIds(role, listOf(id))
            .singleOrNull()?.takeIf(SharedGameOutcome::available)
        else SharedExperienceTimeline.eventsByIds(role, listOf(id, "$id:group:$role")).firstOrNull()
            ?.takeUnless(SharedGameOutcome::reserved)

    private fun successfulTool(e: SharedTimelineEvent): String? {
        if (e.source == "screen-consent") return CharacterExperienceLearning.receipt(e)
            ?.takeIf { it.success }?.tool
        // Use the same verified receipt as learning, causal projections and result feedback.
        // A success flag alone (or an unknown/pending state) is not an executed action.
        val receipt = CharacterExperienceLearning.receipt(e)?.takeIf { it.success } ?: return null
        val wrapper = runCatching { JSONObject(e.content) }.getOrNull() ?: return null
        if (wrapper.optString("tool") == "learn_topic") {
            val args = runCatching { JSONObject(wrapper.optString("fingerprint").substringAfter(':')) }.getOrNull()
            if (args?.optString("op").orEmpty().ifBlank { "study" } !in setOf("study", "practice", "review"))
                return null // Intention/pause/attach is not new exploration or learning.
        }
        return receipt.tool
    }

    /** Scheduling and editing metadata are real actions, but not researched material. */
    fun supportsExploration(e: SharedTimelineEvent, action: String): Boolean {
        if (!supports(e, action)) return false
        return successfulTool(e) !in setOf(
            "plan_personal_activity", "reschedule_personal_activity", "cancel_personal_activity",
            "schedule_commitment_review", "create_alarm", "cancel_alarm",
            "retire_development_record", "set_user_remark", "set_self_nickname", "self_workshop")
    }

    fun supports(e: SharedTimelineEvent, action: String): Boolean {
        val tool = successfulTool(e)
        return when (action.trim().lowercase()) {
            "message", "group_message", "phone_reply", "sticker", "group_sticker",
            "kaomoji", "group_kaomoji" ->
                TimelineStatementOwnership.isOwnCharacterStatement(e) &&
                    e.source == "message" && (e.channel.contains("聊") || e.channel.contains("电话"))
            "moment" -> e.evidenceKind == EventEvidenceKind.CharacterStatement && e.source == "moment:self"
            "journal", "write_journal" -> e.evidenceKind == EventEvidenceKind.CharacterStatement && e.source == "journal:own"
            "reading", "read_book" -> tool == "read_book" ||
                (e.source.startsWith("reading:") &&
                    e.evidenceKind in setOf(EventEvidenceKind.Observation, EventEvidenceKind.ToolResult,
                        EventEvidenceKind.Legacy))
            "solo_game", "play_solo_game" -> tool == "play_solo_game" ||
                (e.channel.startsWith("独自游戏") && e.evidenceKind == EventEvidenceKind.Observation)
            "digital_world", "digital_world_action" -> tool == "digital_world_action" ||
                (e.source == "digital-world" && e.evidenceKind == EventEvidenceKind.Observation)
            "read_xiaohongshu" -> tool == "read_xiaohongshu" ||
                (e.source in setOf("xiaohongshu-webview", "xiaohongshu-mcp") &&
                    e.evidenceKind == EventEvidenceKind.Observation)
            "learn_topic", "tool" -> (action == "tool" &&
                e.source in setOf("xiaohongshu-webview", "xiaohongshu-mcp") &&
                e.evidenceKind == EventEvidenceKind.Observation) || (tool != null && (action == "tool" || tool == "learn_topic")) ||
                (e.source.startsWith("learning-material:") && e.evidenceKind == EventEvidenceKind.Observation) ||
                ((e.source.startsWith("learning-practice:") || e.source.startsWith("learning-review:")) &&
                    e.evidenceKind == EventEvidenceKind.CharacterStatement)
            "silent", "" -> false
            else -> tool != null && (tool == action.trim().lowercase() || action == "tool")
        }
    }
}
