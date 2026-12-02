package com.jiacimu.lulu.data

import org.json.JSONObject
import org.json.JSONArray
import java.time.Instant

/** A model can author digital-world social events, never external tool receipts.
 * Public acts and role-owned subjective states have separate destinations. */
internal object WorldLifeStoryCommit {
    data class Role(val id: String, val thought: String, val innerLife: JSONObject)
    data class PublicRelationship(val first: String, val second: String, val status: String, val basis: String)
    data class Plot(val publicText: String, val roles: Map<String, Role>,
        val relationships: List<PublicRelationship> = emptyList())
    const val source = "world-story"
    const val relationshipSource = "world-story-relationship"
    const val channel = "数字世界·连续剧情"
    // Serialize only literary state transitions, never the live chat or tool pipeline.
    val writer = KeyedWorkMutex()

    val protocol = """
        输出完整 JSON，其中 plot 是与正文完全一致、即将正式发生的数字世界剧情，不是事后猜测。
        plot={"events":[{"actorId":"在场角色ID","dialogue":"新增实际对白，可空","action":"新增可见微动作，可空"}],"outcome":"公开可见的事件结果、明确说出口的共同约定；不含私心","roles":[{"characterId":"在场角色ID","innerThought":"本人实际内心和变化，可空","emotion":{"feeling":"当前感受","cause":"具体原因","strength":2},"relationships":[{"targetId":"另一在场角色ID","interpretation":"本次之后对其真实新印象","reason":"本场具体依据","dimensions":{"trust":"up","warmth":"same"}}]}],"publicRelationships":[{"firstId":"角色A","secondId":"角色B","status":"双方在本场明确形成的新关系或约定","basis":"双方公开言行依据"}]}。
        events 按发生顺序，只列新增剧情，不重写已执行的原始对白。每位在场角色恰有一个 roles 项；没有新感受时 emotion={}，没有关系变化时 relationships=[]。分别保存每个角色的内心、情绪、单向关系变化；互相同意的关系发展/约定写入公开结果。双方公开形成新的朋友、竞争、合作、疏远、恋爱等关系或约定时，另写 publicRelationships，每对最多一项；只有单方面想法时绝不能写成双方确认。关系未变则 []。变化可以正面、负面、复杂或没有，不强行亲近。dimensions 可省略，已有维度 trust/warmth/ease/friction/boundarySafety 只用 up/down/same，不使用分数。
        创作与提交只覆盖本场数字世界角色间的言语、微动作、体验、心理及社交关系；不能代替主人发言、凭空创建角色、改变地图位置或库存、完成消费转账、真实手机操作、QQ好友申请或其他需要执行器确认的事项。人物可以表达意愿而不声称工具已成功。
    """.trimIndent()

    private fun string(obj: JSONObject, key: String): String? =
        (obj.opt(key) as? String)?.trim()

    fun parse(root: JSONObject, participants: Collection<String>, names: Map<String, String>): Plot? {
        val ids = participants.toSet()
        if (ids.isEmpty() || ids.any { it.isBlank() || it == "user" || it == "system" }) return null
        val plot = root.optJSONObject("plot") ?: return null
        val events = plot.optJSONArray("events") ?: return null
        val states = plot.optJSONArray("roles") ?: return null
        val outcome = string(plot, "outcome") ?: return null
        if (events.length() > 30 || states.length() != ids.size) return null
        val lines = mutableListOf<String>()
        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i) ?: return null
            val actor = string(event, "actorId") ?: return null
            if (actor !in ids) return null
            val dialogue = string(event, "dialogue") ?: return null
            val action = string(event, "action") ?: return null
            if (dialogue.isBlank() && action.isBlank()) return null
            val label = names[actor] ?: actor
            lines += listOfNotNull(action.takeIf(String::isNotBlank)?.let { "$label（动作）：$it" },
                dialogue.takeIf(String::isNotBlank)?.let { "$label：$it" }).joinToString("\n")
        }
        if (outcome.isNotBlank()) lines += "公开结果：$outcome"
        val publicRelationships = mutableListOf<PublicRelationship>()
        val publicPairs = hashSetOf<Set<String>>()
        val publicArray = plot.optJSONArray("publicRelationships")
        if (plot.has("publicRelationships") && publicArray == null) return null
        for (i in 0 until (publicArray?.length() ?: 0)) {
            val relation = publicArray?.optJSONObject(i) ?: return null
            val first = string(relation, "firstId") ?: return null
            val second = string(relation, "secondId") ?: return null
            val status = string(relation, "status") ?: return null
            val basis = string(relation, "basis") ?: return null
            if (first !in ids || second !in ids || first == second || status.isBlank() || basis.isBlank() ||
                !publicPairs.add(setOf(first, second))) return null
            publicRelationships += PublicRelationship(first, second, status, basis)
            lines += "公开关系：${names[first] ?: first}与${names[second] ?: second}，$status；依据：$basis"
        }
        if (lines.isEmpty()) return null
        val roles = linkedMapOf<String, Role>()
        for (i in 0 until states.length()) {
            val state = states.optJSONObject(i) ?: return null
            val id = string(state, "characterId") ?: return null
            if (id !in ids || id in roles) return null
            val thought = string(state, "innerThought") ?: return null
            val emotion = state.optJSONObject("emotion") ?: return null
            val relationships = state.optJSONArray("relationships") ?: return null
            if (emotion.length() > 0 && (string(emotion, "feeling").isNullOrBlank() ||
                    string(emotion, "cause").isNullOrBlank())) return null
            val seen = hashSetOf<String>()
            val accepted = JSONArray()
            for (j in 0 until relationships.length()) {
                val bond = relationships.optJSONObject(j) ?: return null
                val target = string(bond, "targetId") ?: return null
                if (target !in ids || target == id || !seen.add(target) ||
                    string(bond, "interpretation").isNullOrBlank() || string(bond, "reason").isNullOrBlank()) return null
                accepted.put(bond)
            }
            val inner = JSONObject().put("socialUpdates", accepted)
            if (emotion.length() > 0) inner.put("emotion", emotion)
            roles[id] = Role(id, thought, inner)
        }
        if (roles.keys != ids) return null
        return Plot(lines.joinToString("\n"), roles, publicRelationships)
    }

    fun evidenceId(anchor: SharedTimelineEvent, sessionId: String): String =
        if (sessionId.isNotBlank()) "meeting-${sessionId}-story-viewer-${anchor.characterId}"
        else "world-story-${anchor.id}"

    /** The same public content is saved to each actual participant, not their private thoughts.
     * Only validated role IDs may update the original psychological/bond ledger. */
    fun commit(plot: Plot, sources: Map<String, List<SharedTimelineEvent>>,
        sessionId: String, at: Instant): Map<String, String>? = synchronized(SharedExperienceTimeline) {
        if (sources.keys != plot.roles.keys || sources.any { (id, events) ->
                events.isEmpty() || !WorldLifeEpisodeStore.canPublishStory(id, events.first().id) ||
                    events.any { it.characterId != id } ||
                    SharedExperienceTimeline.eventsByIds(id, events.map { it.id }).toSet() != events.toSet()
            }) return@synchronized null
        val links = sources.mapValues { (_, events) -> evidenceId(events.first(), sessionId) }
        // Reject conflicting replays or tombstones before touching any role.
        for ((id, eventId) in links) {
            val old = SharedExperienceTimeline.eventsByIds(id, listOf(eventId)).firstOrNull()
            if (old != null && (old.content != plot.publicText || old.source != source)) return@synchronized null
            if (SharedExperienceTimeline.isDeletedEvent(eventId)) return@synchronized null
        }
        for ((id, eventId) in links) {
            if (SharedExperienceTimeline.eventsByIds(id, listOf(eventId)).isEmpty()) {
                SharedExperienceTimeline.record(eventId, id, channel, "数字世界", plot.publicText,
                    at, triggerExtraction = true, sessionId = sessionId, source = source,
                    evidenceKind = EventEvidenceKind.Observation, taskId = sources.getValue(id).first().id)
            }
        }
        if (links.any { (id, eventId) ->
                SharedExperienceTimeline.eventsByIds(id, listOf(eventId)).firstOrNull()?.content != plot.publicText
            }) return@synchronized null
        for (relation in plot.relationships) {
            if (sessionId.isBlank()) return@synchronized null
            for ((owner, target) in listOf(relation.first to relation.second, relation.second to relation.first)) {
                val eventId = relationshipId(sessionId, owner, target)
                val content = JSONObject().put("status", relation.status).put("basis", relation.basis)
                    .put("targetId", target).toString()
                val old = SharedExperienceTimeline.eventsByIds(owner, listOf(eventId)).firstOrNull()
                if (SharedExperienceTimeline.isDeletedEvent(eventId) ||
                    (old != null && (old.content != content || old.source != relationshipSource))) return@synchronized null
                if (old == null) SharedExperienceTimeline.record(eventId, owner, channel, "数字世界", content,
                    at, triggerExtraction = false, sessionId = sessionId, source = relationshipSource,
                    evidenceKind = EventEvidenceKind.Observation, taskId = links.getValue(owner))
                if (SharedExperienceTimeline.eventsByIds(owner, listOf(eventId)).firstOrNull()?.content != content)
                    return@synchronized null
            }
        }
        for ((id, eventId) in links) {
            val role = plot.roles.getValue(id)
            val event = SharedExperienceTimeline.eventsByIds(id, listOf(eventId)).first()
            CharacterInnerLifeStore.observe(id, eventId, plot.publicText, role.innerLife,
                plot.roles.keys - id, event.occurredAt)
            CharacterInnerLifeStore.recordInnerVoice(id, eventId, role.thought, event.occurredAt)
        }
        links
    }

    private fun relationshipId(sessionId: String, owner: String, target: String): String =
        "meeting-$sessionId-story-relation-$target-viewer-$owner"

    /** Latest explicitly mutual relationship, not an inferred affection level or QQ contact. */
    fun currentRelationship(first: String, second: String, sessions: Collection<String>): String {
        if (first == second || sessions.isEmpty()) return ""
        val mine = SharedExperienceTimeline.eventsByIds(first, sessions.map { relationshipId(it, first, second) })
            .filter { it.source == relationshipSource }.sortedByDescending { it.occurredAt }
        val theirs = SharedExperienceTimeline.eventsByIds(second, sessions.map { relationshipId(it, second, first) })
            .filter { it.source == relationshipSource }.associateBy { it.sessionId }
        for (event in mine) {
            val peer = theirs[event.sessionId] ?: continue
            val a = runCatching { JSONObject(event.content) }.getOrNull() ?: continue
            val b = runCatching { JSONObject(peer.content) }.getOrNull() ?: continue
            val state = a.optString("status")
            if (state.isNotBlank() && a.optString("targetId") == second && b.optString("targetId") == first &&
                state == b.optString("status") && a.optString("basis") == b.optString("basis")) return state
        }
        return ""
    }

    /** Current world-story facts for a shared meeting must exist for all witnesses. */
    fun sharedContext(sessionId: String, participants: List<String>): String {
        val facts = participants.map { id ->
            SharedExperienceTimeline.eventsByIds(id, listOf("meeting-$sessionId-story-viewer-$id"))
                .firstOrNull()?.takeIf { it.source == source }?.content ?: return ""
        }
        return facts.firstOrNull()?.takeIf { value -> facts.all { it == value } }.orEmpty()
    }
}
