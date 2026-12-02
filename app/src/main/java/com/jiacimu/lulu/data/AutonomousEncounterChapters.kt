package com.jiacimu.lulu.data

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * One grounded literary request for the entire witnessed encounter (N roles,
 * N readable viewpoints). Public scene facts are shared, but NO role's
 * private chats, diaries or unrelated memories cross this call. Exact role-owned
 * thoughts/choices linked to this encounter may be supplied to the narrator,
 * partitioned by owner; never make them another role's knowledge or scene facts.
 *
 * Literary text is a non-authoritative artifact, never an event or receipt.
 */
internal object AutonomousEncounterChapters {
    /** Exactly ONE queued literary job for a completed shared meeting, not
     * one work item per witness. World/social execution never waits for prose. */
    fun enqueue(
        context: Context,
        meeting: MeetingSession,
        locationCode: String,
        worldTick: DigitalWorldLifeTick?,
    ) {
        val input = Data.Builder()
            .putString("meetingId", meeting.id)
            .putString("locationCode", locationCode)
        worldTick?.let { tick ->
            input.putString("tickId", tick.incidentId)
                .putString("tickLocation", tick.locationCode)
                .putString("tickName", tick.locationName)
                .putString("tickKind", tick.kind)
                .putString("tickItemId", tick.anchorItemId)
                .putString("tickItemName", tick.anchorItemName)
                .putString("tickStatus", tick.status)
                .putInt("tickStage", tick.stage)
                .putString("tickSummary", tick.summary.take(700))
                .putLong("tickOccurredAt", tick.occurredAt.toEpochMilli())
        }
        val request = OneTimeWorkRequestBuilder<AutonomousEncounterChaptersWorker>()
            .setConstraints(Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(input.build())
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "lulu-world-one-chapter-request-${meeting.id}",
            ExistingWorkPolicy.KEEP, request)
    }

    /**
     * A model may exhaust its output budget after finishing some chapters but
     * before closing the containing JSON array/object. Preserve only complete,
     * individually valid chapter objects; never invent unfinished prose.
     */
    private fun completedChaptersFromPartialEnvelope(raw: String): JSONArray? {
        val marker = Regex(""""chapters"\s*:\s*\[""").find(raw) ?: return null
        val arrayStart = raw.indexOf('[', marker.range.first)
        val completed = JSONArray()
        var objectStart = -1
        var depth = 0
        var quoted = false
        var escaped = false
        for (index in arrayStart + 1 until raw.length) {
            val char = raw[index]
            if (quoted) {
                if (escaped) escaped = false
                else when (char) {
                    '\\' -> escaped = true
                    '"' -> quoted = false
                }
                continue
            }
            when (char) {
                '"' -> quoted = true
                '{' -> { if (depth == 0) objectStart = index; depth++ }
                '}' -> if (depth > 0) {
                    depth--
                    if (depth == 0 && objectStart >= 0) {
                        runCatching { JSONObject(raw.substring(objectStart, index + 1)) }
                            .getOrNull()?.let(completed::put)
                        objectStart = -1
                    }
                }
                ']' -> if (depth == 0) break
            }
        }
        return completed.takeIf { it.length() > 0 }
    }

    fun parseChapters(raw: String, participantIds: List<String>): Map<String, WorldLifeSceneDraft> {
        val entries = ModelStructuredOutput.objectOrNull(raw)?.optJSONArray("chapters")
            ?: completedChaptersFromPartialEnvelope(raw) ?: return emptyMap()
        val allowed = participantIds.toSet()
        val result = linkedMapOf<String, WorldLifeSceneDraft>()
        for (index in 0 until minOf(entries.length(), allowed.size * 3)) {
            val entry = entries.optJSONObject(index) ?: continue
            val id = entry.optString("characterId")
            if (id !in allowed || id in result) continue
            val title = entry.optString("title").trim().take(48)
            val scene = entry.optString("scene").trim()
            // A literary draft may describe ONLY confirmed public actions.
            val parsed = WorldLifeEpisodeComposer.parseModelScene(
                JSONObject().put("title", title).put("scene", scene).toString(), title)
                ?: continue
            result[id] = parsed
        }
        return result
    }


    /** Source-matched personal thought/decision excerpts for ONE person's literary POV.
     * Never treat these as visible actions or facts known to other participants. */
    internal fun roleEvidence(
        mind: JSONObject,
        ownedEvidenceIds: Set<String>,
        startedAt: Instant,
        endedAt: Instant,
    ): String {
        val thoughts = mind.optJSONArray("innerVoices")
        val voices = (0 until (thoughts?.length() ?: 0))
            .mapNotNull { thoughts?.optJSONObject(it) }
            .filter { entry ->
                entry.optString("evidenceId") in ownedEvidenceIds &&
                    runCatching { Instant.parse(entry.optString("occurredAt")) }
                        .getOrNull()?.let { !it.isAfter(endedAt) } == true
            }.takeLast(4)
        val decisions = mind.optJSONArray("decisions")
        val choices = (0 until (decisions?.length() ?: 0))
            .mapNotNull { decisions?.optJSONObject(it) }
            .filter { entry ->
                val time = runCatching { Instant.parse(entry.optString("at")) }.getOrNull()
                    ?: return@filter false
                if (time.isAfter(endedAt)) return@filter false
                val linked = entry.optString("causalEvidenceId") in ownedEvidenceIds
                val preceding = time.isBefore(startedAt) &&
                    !time.isBefore(startedAt.minusSeconds(900)) &&
                    entry.optString("selected") != "silent"
                linked || preceding
            }.takeLast(4)
        return buildString {
            if (voices.isEmpty() && choices.isEmpty()) {
                append("没有与本场证据相关的旧私人心理；根据当前人物状态创作新增心理，不能冒充既有心声。")
                return@buildString
            }
            voices.forEach { entry ->
                appendLine("本人当时真正记录的心声：${entry.optString("thought").take(240)}")
            }
            choices.forEach { entry ->
                appendLine("本人做过的选择（不等于执行成功）：${entry.optString("selected")}；原因=${entry.optString("reason").take(220)}；回执=${entry.optString("outcome").take(180)}；成功=${entry.optBoolean("succeeded")}")
            }
        }.trim()
    }

    suspend fun composeAndRecord(
        context: Context,
        meeting: MeetingSession,
        characters: Map<String, CharacterSettings>,
        locationCode: String,
        worldTick: DigitalWorldLifeTick?,
        at: Instant,
    ) {
        if (meeting.reality != MeetingReality.DIGITAL_WORLD || meeting.endedAt == null ||
            (meeting.turns.isEmpty() && worldTick == null) || "user" in meeting.participantIds) return
        val ids = meeting.participantIds.distinct()
        if (ids.isEmpty() || ids.size > AutonomousEncounterScript.MAX_PARTICIPANTS) return
        WorldLifeEpisodeStore.initialize(context)
        val sourceSnapshots = ids.associateWith { id ->
            val candidates = (SharedExperienceTimeline.sessionEvents(id, meeting.id, 160) +
                WorldVisitorSceneContext.eventsFor(id, locationCode, at)).distinctBy { it.id }
            val anchor = candidates.firstOrNull { it.id == "meeting-${meeting.id}-autonomous-summary-viewer-$id" }
                ?: candidates.firstOrNull { it.id == "meeting-${meeting.id}-resident-summary-viewer-$id" }
                ?: candidates.firstOrNull { it.id.startsWith("meeting-${meeting.id}-resident-turn-") }
            if (anchor == null) emptyList() else (listOf(anchor) + candidates.filter { it.source !in setOf(WorldLifeStoryCommit.source, WorldLifeStoryCommit.relationshipSource) }).distinctBy { it.id }
        }
        if (sourceSnapshots.any { (id, events) -> events.isEmpty() || !WorldLifeEpisodeStore.canPublishStory(id, events.first().id) }) return
        val journalKey = "meeting:${meeting.id}"
        val pending = WorldLifeEpisodeStore.pendingStory(journalKey, sourceSnapshots)
        val existing = sourceSnapshots.filter { (id, events) -> WorldLifeEpisodeStore.episodes(id).any { it.evidenceId == events.first().id } }
        if (existing.size == ids.size) { WorldLifeEpisodeStore.finishStory(journalKey); return }
        if (existing.isNotEmpty() && pending == null) return // never promote historical literary-only chapters
        val names = ids.associateWith { characters.getValue(it).displayName }
        // Public actions remain shared. Arrival notifications and source-linked
        // private thoughts are tagged by their actual owner for the matching POV
        // only; the literary writer does not update any character's knowledge.
        val publicFacts = buildString {
            appendLine("真实地点：${meeting.location}（$locationCode）；时间=$at")
            appendLine("共同在场：${ids.joinToString("；") { id ->
                "$id=${characters.getValue(id).displayName}"
            }}")
            worldTick?.let { appendLine("公开现场事件：${it.summary}；状态=${it.status}") }
            appendLine("【人物已设定的外在气质与说话风格，仅供文学表现，不是新事件或任何人讲过的话】")
            appendLine(WorldSceneParticipantProfile.context(ids, forNarrator = true))
            appendLine(WorldSceneParticipantProfile.instruction)
            val earlierMeetings = DigitalWorldStore.state.value.meetings.filter { past ->
                past.id != meeting.id && past.endedAt?.let { !it.isAfter(meeting.startedAt) } == true
            }
            val sharedPast = AutonomousSocialRuntime.witnessedSharedEncounterContext(ids, earlierMeetings)
            if (sharedPast.isNotBlank()) {
                appendLine("【此前共同亲历的真实会面｜只用于承接，不是本场新增事件】")
                appendLine(sharedPast)
            }
            appendLine("【当事人共同可见的现有关系事实】")
            appendLine(CharacterSocialRelationship.contextForGroup(ids).ifBlank { "尚无全部见证者共同确认的既往互动" })
            appendLine("【各人物当前真实状态与方向性关系，供创作连续性使用；他人不可读取私人内容】")
            ids.forEach { id ->
                appendLine("角色 $id：")
                val mind = CharacterInnerLifeStore.snapshot(id)
                val mood = mind.optJSONObject("emotion")
                CharacterInnerLifeStore.emotionInfluence(mood, Instant.now())?.let { influence ->
                    appendLine("当前情绪：${mood?.optString("feeling")}；原因=${mood?.optString("cause")}；当前影响=${influence.impact}")
                }
                val peers = ids.filterNot { it == id }
                peers.forEach { peer ->
                    val pairPast = AutonomousSocialRuntime.witnessedSharedEncounterContext(listOf(id, peer), earlierMeetings)
                    if (pairPast.isNotBlank()) appendLine("仅 $id 与 $peer 共同亲历的旧会面：$pairPast")
                }
                appendLine(CharacterSocialRelationship.perspectivesFor(id, ids.filterNot { it == id }))
            }
            appendLine("【本场主人到访与离场｜按各角色实际收到的原始通知隔离；不能从只有到访的通知推断主人仍在】")
            ids.forEach { id ->
                val received = WorldVisitorSceneContext.eventsFor(id, locationCode, at)
                appendLine("${characters.getValue(id).displayName}（$id）获知：")
                appendLine(WorldVisitorSceneContext.describe(received))
            }
            appendLine("【按角色隔离的、与本场及其前因相关的私人心声和已作选择】")
            ids.forEach { id ->
                val witnessed = AutonomousSocialRuntime.witnessedEpisodeSources(
                    meeting, id, worldTick, meeting.startedAt)
                val ownedSources = SharedExperienceTimeline.eventsByIds(id, witnessed)
                    .mapTo(hashSetOf()) { it.id }
                ownedSources += WorldVisitorSceneContext.eventsFor(id, locationCode, at)
                    .map(SharedTimelineEvent::id)
                appendLine("${characters.getValue(id).displayName}（$id）的私有心境，只准用于 $id 的章节：")
                appendLine(roleEvidence(
                    CharacterInnerLifeStore.historySnapshot(id, 160),
                    ownedSources, meeting.startedAt, at))
            }
            appendLine("以下为同一场会面已保存的原始时间线，供文学演绎参考：")
            meeting.turns.forEachIndexed { i, turn ->
                appendLine("${i + 1}. ${turn.speakerName}（${turn.speakerId}）")
                if (turn.sceneText.isNotBlank()) appendLine("  可见动作：${turn.sceneText}")
                if (turn.dialogue.isNotBlank()) appendLine("  确实说过：${turn.dialogue}")
            }
        }
        val raw = pending?.raw ?: run {
        ScopedModelSelections.initialize(context.applicationContext)
        val connection = runCatching {
            ScopedModelSelections.worldLifeConnection(ids.first())
        }.getOrNull()
        if (connection == null) {
            com.jiacimu.lulu.LuluRepositories.performance.recordError(
                source = "生活小剧场", title = "合场文学模型未配置",
                message = "请在 API 设置中选择生活小剧场文学正文模型")
            return
        }
        val result = try {
            LuluAiServices.gateway.generate(
                characterId = ids.first(),
                facts = publicFacts,
                instruction = """
                    以同一场真实会面为灵感，自由创作一组生活小说，从每位在场者的独特视角呈现同一事件。不同章节可以侧重不同趣味，不必复述相同对白。
                    输出 JSON：{"plot":{"events":[],"outcome":"","roles":[]},"chapters":[{"characterId":"真实参与者ID","title":"篇名","scene":"小说正文"}]}
                    ${WorldLifeStoryCommit.protocol}
                    选择成篇时名单里的每人各一篇，不重复 ID；如选择整场不写，按共享写作规则输出 publication=skip。
                    尊重角色的稳定人设与关系背景；主人是否真实到访由通知决定，不冒充真实记录。各人物私人资料只用于所属人物视角，不作为其他人的知识。新增情节与对白通过 plot 成为这场数字世界经历的一部分，不能重写原先记录。
                    ${WorldLifeNarrativeGuide.instruction}
                """.trimIndent(),
                source = "数字世界·合场文学",
                title = "共同经历的不同视角",
                maxTokens = 3_000 + ids.size * 2_700,
                contextMode = CompanionContextMode.Isolated,
                connectionOverride = connection,
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            com.jiacimu.lulu.LuluRepositories.performance.recordError(
                source = "生活小剧场", title = "合场文学生成异常",
                message = error.message.orEmpty().take(150))
            return
        }
        // A failed transport / HTTP request is NOT a malformed literary reply.
        // The shared gateway already records the detailed, private-safe transport
        // diagnostics; do not replace them with a misleading JSON error.
        val reply = result.getOrElse { error ->
            com.jiacimu.lulu.LuluRepositories.performance.recordError(
                source = "生活小剧场", title = "合场文学模型请求失败",
                message = WorldLifeEpisodeComposer.failureSummary(error) +
                    "；公共事实已保存，未自动重发付费请求")
            return
        }
        reply.text
        }
        if (WorldLifeNarrativeGuide.skipReason(raw) != null) return
        val chapters = parseChapters(raw, ids)
        val root = ModelStructuredOutput.objectOrNull(raw)
        val plot = root?.let { WorldLifeStoryCommit.parse(it, ids, names) }
        if (chapters.size != ids.size || plot == null) {
            com.jiacimu.lulu.LuluRepositories.performance.recordError(
                source = "生活小剧场", title = "合场文学格式不可用",
                message = "模型返回 " + raw.length + " 字；缺少完整剧情或全部角色章节；原始经历已保存")
            return
        }
        val prepared = WorldLifeEpisodeStore.prepareStory(journalKey, sourceSnapshots, raw, Instant.now()) ?: return
        val committed = WorldLifeStoryCommit.commit(plot, sourceSnapshots, meeting.id, prepared.at)
            ?: return
        ids.forEach { id ->
            if (id in existing) return@forEach
            val draft = chapters.getValue(id)
            val verified = sourceSnapshots.getValue(id)
            val source = verified.first()
            val sourceId = source.id
            val links = (listOf(sourceId, committed.getValue(id)) + verified.map { it.id }).distinct().take(32)
            val episode = WorldLifeEpisodeStore.record(
                characterId = id, location = locationCode,
                title = draft.title, prose = draft.scene,
                actualAction = plot.publicText, evidenceId = sourceId,
                now = source.occurredAt,
                expectedSource = source, sourceEvidenceIds = links,
                unresolvedThread = draft.unresolvedThread, category = "encounter",
            )
            if (episode != null) {
                MigratedDomainStores.chat.appendPrivateActivityNotice(
                    id, "[独处片段|${episode.id}] ${characters.getValue(id).displayName}的《${episode.title}》 · 查看生活小剧场")
            }
        }
        if (sourceSnapshots.all { (id, events) -> WorldLifeEpisodeStore.episodes(id).any { it.evidenceId == events.first().id } })
            WorldLifeEpisodeStore.finishStory(journalKey)
        else error("连续剧情的部分视角尚未保存；保留原提交凭证供恢复")
    }
}

/** WorkManager owns the single optional literary model request. On failure
 * leave the already verified public conversation untouched; no paid retry. */
class AutonomousEncounterChaptersWorker(
    context: Context, params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try {
            initializeBackgroundRuntime(applicationContext)
            val meetingId = inputData.getString("meetingId") ?: return Result.success()
            val location = inputData.getString("locationCode") ?: return Result.success()
            val meeting = DigitalWorldStore.state.value.meetings.firstOrNull {
                it.id == meetingId && it.endedAt != null
            } ?: return Result.success()
            // A verified incident with no dialogue can still be a meaningful quiet scene.
            val characters = meeting.participantIds.associateWith {
                MigratedDomainStores.characters.get(it)
            }
            val tick = inputData.getString("tickId")?.let { incidentId ->
                DigitalWorldLifeTick(
                    incidentId = incidentId,
                    locationCode = inputData.getString("tickLocation").orEmpty(),
                    locationName = inputData.getString("tickName").orEmpty(),
                    kind = inputData.getString("tickKind").orEmpty(),
                    anchorItemId = inputData.getString("tickItemId").orEmpty(),
                    anchorItemName = inputData.getString("tickItemName").orEmpty(),
                    status = inputData.getString("tickStatus").orEmpty(),
                    stage = inputData.getInt("tickStage", 0),
                    summary = inputData.getString("tickSummary").orEmpty(),
                    occurredAt = Instant.ofEpochMilli(
                        inputData.getLong("tickOccurredAt", meeting.startedAt.toEpochMilli())),
                )
            }
            WorldLifeStoryCommit.writer.withLock("canonical-world-story") {
                AutonomousEncounterChapters.composeAndRecord(
                    applicationContext, meeting, characters, location, tick,
                    meeting.endedAt ?: return@withLock)
            }
            return Result.success()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            com.jiacimu.lulu.LuluRepositories.performance.recordError(
                source = "生活小剧场", title = "合场文学任务失败",
                message = error.message.orEmpty().take(160))
            return if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }
}
