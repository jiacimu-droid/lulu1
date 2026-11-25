package com.jiacimu.lulu.data

import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** Actual native dialogue is committed before any successful interaction receipt. */
internal object DigitalWorldResidentInteractionRuntime {
    private val allowedInteractions = setOf("greet", "chat", "ask_place", "sit_together") +
        DigitalWorldResidentEpisodeStore.interactions
    private val gate = Mutex()

    /** Validate the chosen resident exchange before saving a paid daily decision
     * or dispatching a side action. This is only wire validation: actual
     * presence, willingness and episode state are still checked at execution. */
    internal fun interactionContractError(args: JSONObject): String? {
        if (args.optString("itemId").trim().isBlank()) return "需要真实居民 itemId"
        val kind = args.optString("activityId").trim().lowercase()
        if (kind !in allowedInteractions)
            return "activityId 必须选择 ${allowedInteractions.sorted().joinToString("|")}"
        if (kind in DigitalWorldResidentEpisodeStore.starts &&
            args.optString("text").trim().isBlank())
            return "本次 ${kind} 需要本人实际填写 text"
        if (kind == "continue_episode" && args.optString("incidentId").trim().isBlank())
            return "继续已有居民事件需要 incidentId"
        return null
    }

    suspend fun interact(context: android.content.Context, characterId: String, residentId: String, interaction: String,
        args: JSONObject = JSONObject(),
        now: Instant = Instant.now()): DigitalWorldActionResult = gate.withLock {
        var provisionalSessionId: String? = null
        runCatching {
            require(DigitalLifeProfileStore.isEnabled(characterId)) { "只有数字生命能与居民互动" }
            val location = DigitalWorldStore.locationOf(characterId)
            val resident = DigitalWorldExpansionStore.residentsAt(location).firstOrNull { it.id == residentId }
                ?: error("居民不在当前地点，不能隔空交流")
            val normalized = interaction.trim().lowercase()
            require(normalized in allowedInteractions) {
                "不支持的居民互动：activityId=${normalized.ifBlank { "未填写" }}"
            }
            val nativeId = ResidentCharacterBridge.characterId(resident.id)
            // The resident's real phone identity must exist before contact
            // permissions are evaluated, including when they are asleep.
            ResidentCharacterBridge.sync(context, now)
            require(CompanionOnlineStore.residentIsAwake(context, nativeId, now)) {
                // A face-to-face action was selected, not a letter. Do not
                // silently send text, add a friend, or fake a native reply.
                // Return the actual recipient ID and available next tools so
                // the SAME role can decide what to do on its next turn.
                val canContact = ResidentSocialMailbox.canContact(characterId, nativeId)
                "${resident.name}当前休眠。本次选择的现场活动 activityId=$normalized 未执行，没有自动代发消息。targetCharacterId=$nativeId。" +
                    if (canContact)
                        "如果本人还想联系，可另选 send_character_message 并亲自填写 bubbles 留私信（休眠期间可送达，但不代表已读或回复）；若尚非好友且没有待处理申请，也可另选 send_friend_request。"
                    else "目前缺少已确认的联系依据，不能凭空发送私信或好友申请；可等对方清醒后实际认识。"
            }
            val episodeStep = if (normalized in DigitalWorldResidentEpisodeStore.interactions)
                DigitalWorldResidentEpisodeStore.prepare(characterId, residentId, normalized, args, now) else null
            val character = MigratedDomainStores.characters.get(characterId)
            val history = DigitalWorldStore.state.value.meetings.filter { session ->
                characterId in session.participantIds && session.turns.any { it.speakerId == "resident:$residentId" }
            }.takeLast(3).joinToString("\n") { session ->
                session.turns.takeLast(8).joinToString("\n") { "${it.speakerName}：${it.dialogue}" }
            }
            // Each participant reasons through their own role, identity,
            // memory and inner life. The initiator never invents a native reply.
            if (episodeStep == null) {
                AutonomousSocialRuntime.directedResidentInteraction(
                    context, characterId, nativeId, normalized, now)?.let { return@runCatching it }
            }
            // The digital-world scene is independent from foreground chat:
            // the protagonist speaks here through the fixed fallback, while
            // resident decisions and dialogue use the single resident model.
            // The caller still supplies the same person's identity and memory.
            ScopedModelSelections.initialize(context)
            val actorConnection = if (characterId.startsWith("resident:"))
                ScopedModelSelections.residentSocialConnection()
            else ScopedModelSelections.worldSocialConnection(characterId)
                ?: error("请先选择默认兜底模型")
            // The native's own answer always uses the resident-management model.
            val nativeConnection = ScopedModelSelections.residentSocialConnection()
            val actorReply = LuluAiServices.gateway.generate(
                characterId = characterId,
                facts = "你此刻在数字世界$location，与真正同处现场的${resident.name}交流。居民身份=${resident.identity}，正在做=${resident.dutyActivity}。\n" +
                    WorldSceneParticipantProfile.context(listOf(nativeId), forNarrator = false) + "\n" +
                    WorldSceneParticipantProfile.instruction + "\n" +
                    "此前实际说过的话：\n${history.take(2300)}\n" +
                    "你对这位居民的主观看法（对方并不知道）：\n" +
                    CharacterSocialRelationship.perspectivesFor(characterId, listOf(nativeId)),
                instruction = """你自己决定这次相处先说什么。只替你本人说话，不能替居民下判断或编造居民回应。
                    互动=$normalized；返回 JSON {"text":"你亲自说出口的具体话","reason":"你为什么想这么说","innerLife":{}}。
                    ${episodeStep?.let { "本次确实要交给对方的原文必须完整包含在台词中：${it.contribution}" }.orEmpty()}
                    【相处后的个人印象】你只知道上文真实已见、已听的情况，不知道对方下一句还没说的话。若已有具体依据，可以在 innerLife.social 中填 {"targetId":"$nativeId","interpretation":"我自己的初印象或新看法","reason":"确实见到的行为或听过的话"}；也允许没有判断而省略。只是想再接触可记在 innerLife.thoughts；只有真想持续做的事才用 innerLife.motives，不能说申请好友已发出。
                    如果过去真实交谈留下未完话题、邀约、竞争或共同兴趣，结合你现在的愿望决定继续或放下；不每次重新破冰。自然、独立、有理由，可以简短；没有真实执行回执不声称做完另一件事。
                """.trimIndent(),
                source = "数字世界居民交流", title = "与${resident.name}说话", maxTokens = 1300,
                capturePrivateMoment = true,
                connectionOverride = actorConnection,
            ).getOrThrow()
            val actorJson = ModelStructuredOutput.objectOrNull(actorReply.text)
                ?: error("角色自己没有形成可发送的交流台词")
            val actorText = actorJson.optString("text").trim()
            val actorReason = actorJson.optString("reason").trim()
            require(actorText.isNotBlank() && actorText.length <= 900 &&
                CharacterBehaviorMotivation.resolve("group_reply", actorReason) != null) {
                "角色本人的实际台词或理由不完整"
            }
            val nativeReply = LuluAiServices.gateway.generate(
                characterId = nativeId,
                facts = "数字世界真实位置=$location；本人的当前职责=${resident.dutyActivity}。本次与${character.displayName}同处现场。\n" +
                    WorldSceneParticipantProfile.context(listOf(characterId), forNarrator = false) + "\n" +
                    WorldSceneParticipantProfile.instruction + "\n" +
                    "双方以前确实说过：\n${history.take(2300)}\n" +
                    "你刚刚亲耳听到${character.displayName}说：“$actorText”。\n" +
                    "对方私聊、内心、未向你说过的记忆一概未知。你可以有不同立场，也可以拒绝。",
                instruction = """你是${resident.name}本人，用自己的身份、记忆与性格决定怎么回答。不是旁白，也不是替另一角色续写。
                    返回 JSON {"text":"你真正说出口的答复","reason":"此刻你自己愿意这样回应的理由","innerLife":{}}。
                    【相处后的个人印象】你刚实际听到对方说话，可以在 innerLife.social 中填 {"targetId":"$characterId","interpretation":"我自己的初印象或新看法","reason":"我亲耳听到或亲眼见到的依据"}。可以好奇、谨慎、无感或不喜欢，拿不准时可以不填；不能替对方填写。若想以后再联系，转瞬念头可填 innerLife.thoughts，持续愿望才填 innerLife.motives；这不会自动发送好友申请。
                    可以友好、冷淡、幽默或不同意；若此前实际交流有未完成的话题或约定，按本人意愿决定接续、拒绝或改变方向，不必重新寒暄。不创造新角色、不伪造动作或擅自知道对方私人秘密。
                    ${episodeStep?.let {
                        DigitalWorldResidentEpisodeStore.prompt(it) + "\n在结果中另提供 episode={response:允许的阶段选择,residentTurnIndex:1,resultText:你这次实际说出的完整片段}。"
                    }.orEmpty()}
                """.trimIndent(),
                source = "数字世界原住民交流", title = "与${character.displayName}交谈", maxTokens = if (episodeStep == null) 1400 else 1900,
                capturePrivateMoment = true,
                connectionOverride = nativeConnection,
            ).getOrThrow()
            val nativeJson = ModelStructuredOutput.objectOrNull(nativeReply.text)
                ?: error("居民本人没有形成可发送的答复")
            val nativeText = nativeJson.optString("text").trim()
            val nativeReason = nativeJson.optString("reason").trim()
            require(nativeText.isNotBlank() && nativeText.length <= 900 &&
                CharacterBehaviorMotivation.resolve("group_reply", nativeReason) != null) {
                "居民本人的实际台词或理由不完整"
            }
            val json = JSONObject().put("turns", org.json.JSONArray()
                .put(JSONObject().put("speakerId", characterId)
                    .put("text", actorText).put("reason", actorReason))
                .put(JSONObject().put("speakerId", nativeId)
                    .put("text", nativeText).put("reason", nativeReason)))
                .put("innerLife", actorJson.optJSONObject("innerLife"))
            nativeJson.optJSONObject("episode")?.let { json.put("episode", it) }
            val turns = parseTurns(json, characterId, resident, now)
            val episodeResult = episodeStep?.let { DigitalWorldResidentEpisodeStore.response(it, json, turns) }
            val session = DigitalWorldStore.commitResidentEncounter(characterId, residentId, location, turns, now)
            provisionalSessionId = session.id
            val evidenceIds = turns.map { turn ->
                val id = "meeting-${session.id}-resident-turn-${turn.id}-viewer-$characterId"
                SharedExperienceTimeline.record(eventId = id, characterId = characterId,
                    channel = "数字世界见面·${session.location}", speaker = turn.speakerName,
                    content = turn.dialogue, occurredAt = turn.occurredAt, sessionId = session.id, source = "meeting",
                    evidenceKind = if (turn.speakerId == characterId) EventEvidenceKind.CharacterStatement else EventEvidenceKind.Observation,
                    triggerExtraction = false)
                id
            }
            check(SharedExperienceTimeline.eventsByIds(characterId, evidenceIds).size == turns.size) { "居民台词时间线保存失败" }
            // The same witnessed encounter enters BOTH independent lives.
            // "resident:<id>" is not a throwaway speaker inside somebody
            // else's fabricated scene; it owns the native person's timeline.
            val nativeEvidenceIds = turns.map { turn ->
                val id = "meeting-${session.id}-resident-turn-${turn.id}-viewer-$nativeId"
                SharedExperienceTimeline.record(eventId = id, characterId = nativeId,
                    channel = "数字世界见面·${session.location}", speaker = turn.speakerName,
                    content = turn.dialogue, occurredAt = turn.occurredAt, sessionId = session.id,
                    source = "meeting", triggerExtraction = false,
                    evidenceKind = if (turn.speakerId == nativeId)
                        EventEvidenceKind.CharacterStatement else EventEvidenceKind.Observation)
                id
            }
            check(SharedExperienceTimeline.eventsByIds(nativeId, nativeEvidenceIds).size == turns.size) {
                "居民本人的台词时间线未保存"
            }
            val summaryId = "meeting-${session.id}-resident-summary-viewer-$characterId"
            val summary = "${character.displayName}与${resident.name}在${session.location}实际交流了${turns.size}轮。\n" +
                turns.joinToString("\n") { "${it.speakerName}：${it.dialogue}" } +
                if (episodeStep != null && episodeResult != null) {
                    "\n程序确认的本轮居民事件：" + JSONObject()
                        .put("episodeId", episodeStep.id).put("kind", episodeStep.kind)
                        .put("residentId", residentId).put("characterText", episodeStep.contribution)
                        .put("response", episodeResult.getString("choice"))
                        .put("residentText", episodeResult.getString("residentText"))
                        .put("resultText", episodeResult.getString("resultText"))
                        .put("round", (episodeStep.prior?.optInt("rounds") ?: 0) + 1)
                        .put("readyAt", if (episodeResult.getString("choice") in setOf("waiting", "revision"))
                            now.plusSeconds(600).toString() else JSONObject.NULL).toString()
                } else ""
            SharedExperienceTimeline.record(eventId = summaryId, characterId = characterId,
                channel = "数字世界见面·${session.location}", speaker = "数字世界",
                content = summary, occurredAt = now, sessionId = session.id, source = "meeting",
                evidenceKind = EventEvidenceKind.ToolResult, triggerExtraction = true)
            check(SharedExperienceTimeline.eventsByIds(characterId, listOf(summaryId)).isNotEmpty()) { "居民相处记录保存失败" }
            if (episodeStep != null && episodeResult != null) {
                val saved = DigitalWorldResidentEpisodeStore.commit(episodeStep, episodeResult, summaryId, now)
                provisionalSessionId = null
                CharacterLifeFollowThroughStore.markSignificant(characterId, summaryId)
                if (saved.optString("status") in setOf("waiting", "revision"))
                    runCatching { ProactivePerceptionScheduler.scheduleResidentEpisodeReview(context, characterId, saved.getString("id"),
                        Instant.parse(saved.getString("readyAt"))) }
            }
            provisionalSessionId = null
            // Optional psychology cannot turn an already saved conversation into a false failure.
            runCatching {
                val state = actorJson.optJSONObject("innerLife")
                // This state was authored BEFORE the native answered. Its source
                // is the actor's own turn, never the as-yet unheard response.
                val actorIndex = turns.indexOfFirst { it.speakerId == characterId }
                CharacterInnerLifeStore.observe(characterId, evidenceIds[actorIndex], turns[actorIndex].dialogue,
                    state, setOf(nativeId), now)
                // Only the native's OWN reply model is allowed to save their
                // private emotion, relation appraisal or thoughts.
                CharacterInnerLifeStore.observe(nativeId, nativeEvidenceIds.first(), actorText,
                    nativeJson.optJSONObject("innerLife"), setOf(characterId), now)
                state?.optJSONObject("emotion")?.optString("feeling")?.takeIf(String::isNotBlank)?.let { feeling ->
                    CompanionPresenceStore.update(characterId, statusText = null, gesture = null,
                        innerThought = null, mood = feeling, source = "数字世界·居民相处",
                        now = now, provenanceId = "meeting-${session.id}-presence-resident")
                }
                CharacterObservedMoment.record(
                    characterId, actorReply, evidenceIds[actorIndex], "数字世界交流", actorText, now,
                )
                CharacterObservedMoment.record(
                    nativeId, nativeReply, nativeEvidenceIds.first(), "数字世界交流", nativeText, now,
                )
                DigitalWorldExpansionStore.moveResident(resident.id, location, now)
            }
            // Publish a readable, multi-person literary rendering only AFTER
            // the true native dialogue and all its independent turn evidence
            // have been committed. Any prose failure never reverses that fact.
            runCatching {
                WorldLifeEpisodeStore.initialize(context)
                WorldLifeEpisodeWorker.enqueue(
                    context, characterId, location, summaryId,
                    title = "", seed = "",
                    sourceEvidenceIds = listOf(summaryId) + evidenceIds,
                    category = "encounter",
                )
            }.onFailure { error ->
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = "生活小剧场", title = "居民相处正文排程失败",
                    message = error.message.orEmpty().take(160),
                )
            }
            DigitalWorldActionResult(true,
                "已与${resident.name}实际交流，生活小剧场将按真实记录整理", summaryId)
        }.getOrElse {
            provisionalSessionId?.let { id -> runCatching { DigitalWorldStore.deleteMeeting(id) } }
            if (it is CancellationException) throw it
            DigitalWorldActionResult(false, it.message ?: "居民交流未完成")
        }
    }

    internal fun parseTurns(json: JSONObject, characterId: String, resident: DigitalWorldResident,
        now: Instant): List<MeetingTurn> {
        val array = json.optJSONArray("turns") ?: error("居民交流缺少台词")
        require(array.length() in 2..10) { "居民交流需要完整的双向台词" }
        val nativeId = "resident:${resident.id}"
        val exchangeId = UUID.randomUUID().toString()
        val turns = (0 until array.length()).map { index ->
            val item = array.optJSONObject(index) ?: error("居民台词格式错误")
            val speaker = item.optString("speakerId").trim()
            val text = item.optString("text").trim().take(900)
            require(speaker in setOf(characterId, nativeId) && text.isNotBlank()) { "居民台词参与者或内容不完整" }
            require(CharacterBehaviorMotivation.resolve("group_reply", item.optString("reason")) != null) { "居民台词没有本人意愿" }
            MeetingTurn(UUID.randomUUID().toString(), speaker,
                if (speaker == nativeId) resident.name else MigratedDomainStores.characters.get(characterId).displayName,
                "", text, now.plusMillis(index.toLong()),
                listOf(MeetingSegment(MeetingSegmentType.DIALOGUE, text)), exchangeId)
        }
        require(turns.any { it.speakerId == characterId } && turns.any { it.speakerId == nativeId }) { "交流必须有双方回应" }
        return turns
    }
}
