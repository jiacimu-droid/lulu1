package com.jiacimu.lulu

import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.ModelStructuredOutput

/**
 * Local scheduling of opportunities and legacy plan decoding. Every actor
 * retains their own model, identity, independent decision and right to silence.
 * No paid director request is part of this path.
 */
internal data class GroupChatSceneBeat(
    val speakerId: String,
    val targetId: String? = null,
)

internal data class GroupChatScenePlan(
    val beats: List<GroupChatSceneBeat>,
    /** Infrastructure failure is not a character's decision to stay silent. */
    val planningFailure: String? = null,
) {
    /** The same actor may be offered several turns with different live targets. */
    fun hintFor(beat: GroupChatSceneBeat, names: Map<String, String>): String =
        when (val target = beat.targetId) {
            null -> ""
            "user" -> "与用户互动"
            else -> "与" + (names[target] ?: "当前群友") + "互动"
        }

    fun hintFor(speakerId: String, names: Map<String, String>): String =
        beats.firstOrNull { it.speakerId == speakerId }?.let { hintFor(it, names) }.orEmpty()
}

internal object GroupChatTurnPlanner {

    /** Legacy speakerIds is supported; a real empty beats array means a pause. */
    fun decode(raw: String, allowedIds: List<String>, limit: Int): List<String>? =
        decodePlan(raw, allowedIds, limit)?.beats?.map { it.speakerId }

    fun decodePlan(
        raw: String, allowedIds: List<String>, limit: Int, allowUserTarget: Boolean = true,
    ): GroupChatScenePlan? {
        val obj = ModelStructuredOutput.objectOrNull(raw) ?: return null
        val directed = obj.optJSONArray("beats")
        val legacy = obj.optJSONArray("speakerIds")
        if (directed == null && legacy == null) return null
        val allowed = allowedIds.toSet()
        val beats = if (directed != null) (0 until directed.length()).mapNotNull { index ->
            val candidate = directed.optJSONObject(index) ?: return@mapNotNull null
            val id = candidate.optString("speakerId").trim()
            if (id !in allowed) return@mapNotNull null
            GroupChatSceneBeat(
                speakerId = id,
                targetId = candidate.optString("targetId").trim()
                    .takeIf { it in allowed || (allowUserTarget && it == "user") },
            )
        } else (0 until legacy!!.length()).mapNotNull { index ->
            legacy.optString(index).trim().takeIf { it in allowed }
                ?.let(::GroupChatSceneBeat)
        }
        // [] is a valid choice to pause. Invalid nonempty output is not.
        if (beats.isEmpty() && ((directed?.length() ?: legacy?.length() ?: 0) > 0))
            return null
        return GroupChatScenePlan(beats.take(limit.coerceAtLeast(1)))
    }

    /** No director decision means no fabricated scene. Explicitly mentioned
     * participants can still decide for themselves whether to reply. */
    internal fun fallbackForUnplannedTurn(
        mentionedIds: List<String>, allowedIds: List<String>, limit: Int,
    ): GroupChatScenePlan {
        val ids = mentionedIds.distinct().filter { it in allowedIds }
            .take(limit.coerceAtLeast(0))
        return GroupChatScenePlan(ids.map(::GroupChatSceneBeat))
    }

    /** Keep source IDs with the exact public text given to the director. */
    fun publicContext(messages: List<LuluChatMessage>, names: Map<String, String>): List<Pair<String, String>> {
        val recalled = recalledMessageIds(messages)
        return messages.asReversed().asSequence().filter { it.status == LuluChatMessage.Status.Sent &&
            it.sender != LuluChatMessage.Sender.System && it.id !in recalled }
            .take(14).toList().asReversed().map { message ->
                val speaker = if (message.sender == LuluChatMessage.Sender.User) "用户" else
                    (message.authorCharacterId?.let { names[it] } ?: "成员")
                message.id to "${speaker.take(28)}: ${qqForwardContextText(message.content).take(220)}"
            }
    }

    /** Local opportunity routing only: it never decides whether anyone speaks.
     * Explicit mentions get first access; a normal group message offers at most
     * two independent actors a turn, bounded by the existing room setting. */
    fun localOpportunities(
        addressedIds: List<String>, eligibleIds: List<String>, limit: Int,
    ): List<String> {
        val eligible = eligibleIds.distinct()
        val addressed = addressedIds.distinct().filter { it in eligible }
        val cap = limit.coerceIn(0, 8)
        return if (addressed.isNotEmpty()) addressed.take(cap)
        else eligible.take(minOf(2, cap))
    }

    /** Only a real, delivered address may extend the text-group round.
     * The addressed actor still decides whether to speak. */
    fun addressedContinuation(
        deliveredText: String, currentId: String, eligibleNames: Map<String, List<String>>,
    ): String? = eligibleNames.entries.firstOrNull { (id, names) ->
        id != currentId && names.any { name ->
            name.isNotBlank() && deliveredText.contains("@"+name, ignoreCase = true)
        }
    }?.key
}
