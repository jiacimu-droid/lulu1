package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ScopedModelSelections
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/**
 * Turns a character's real digital-world movement into shared life when other digital lives are
 * already at the destination. The user is not a participant: this is character-to-character life.
 */
internal object AutonomousSocialRuntime {
    private val encounterMutex = Mutex()

    suspend fun onWorldArrival(
        context: Context, characterId: String, previousLocation: String,
        now: Instant = Instant.now(),
    ) {
        runWorldEncounter(context, characterId, previousLocation, now)
    }

    /** Ordinary native dialogue uses the same director/actor/world pipeline.
     * A separately scripted resident task keeps its original dedicated executor. */
    suspend fun directedResidentInteraction(context: Context, characterId: String,
        nativeId: String, interaction: String, now: Instant): DigitalWorldActionResult? {
        ScopedModelSelections.initialize(context.applicationContext)
        // This new ordinary-native route must not silently buy an additional
        // planning request for installations that only configured resident chat.
        if (ScopedModelSelections.selectedArchiveId(ScopedModelSelections.WORLD_SCENE) == null) return null
        if (runCatching { ScopedModelSelections.worldSceneConnection() }.isFailure) return null
        val meeting = runWorldEncounter(context, characterId, null, now,
            requestedPeers = setOf(nativeId), encounterIntent = interaction)
            ?: return DigitalWorldActionResult(false,
                "本次导演交谈未能完成；未回退重复购买另一份台词，可查看本次模型回执")
        val evidenceId = "meeting-${meeting.id}-autonomous-summary-viewer-$characterId"
        val evidence = SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId)).firstOrNull()
            ?: return DigitalWorldActionResult(false, "本次交谈尚无已保存的完成依据")
        return DigitalWorldActionResult(true, evidence.content, evidenceId)
    }

    private suspend fun runWorldEncounter(
        context: Context, characterId: String, previousLocation: String?, now: Instant,
        requestedPeers: Set<String>? = null, encounterIntent: String = "",
    ): MeetingSession? = encounterMutex.withLock {
        ScopedModelSelections.initialize(context.applicationContext)
        if (!DigitalLifeProfileStore.isEnabled(characterId) ||
            (characterId.startsWith("resident:") &&
                !CompanionOnlineStore.residentIsAwake(context, characterId, now))) return@withLock null
        val currentLocation = DigitalWorldStore.locationOf(characterId)
        if (currentLocation == previousLocation) return@withLock null
        if (
            currentLocation != DigitalWorldStore.CLOUD_MEADOW &&
            currentLocation != DigitalWorldStore.ARRIVAL &&
            !currentLocation.startsWith("home:") &&
            !DigitalWorldPublicPlaces.contains(currentLocation)
        ) return@withLock null

        val worldTick = if (previousLocation == null) null else DigitalWorldLifeEventStore.tick(
            context = context,
            characterId = characterId,
            now = now,
            arrivalBoost = true,
        )
        val world = DigitalWorldStore.state.value
        val coLocatedIds = world.characterLocations
            .asSequence()
            .filter { (id, location) ->
                id != characterId &&
                    (requestedPeers == null || id in requestedPeers) &&
                    location == currentLocation &&
                    DigitalLifeProfileStore.isEnabled(id) &&
                    (!id.startsWith("resident:") || CompanionOnlineStore.residentIsAwake(context, id, now))
            }
            .map { it.key }
            .distinct()
            // Up to four participants, still only one role decision per person.
            .take(AutonomousEncounterScript.MAX_PARTICIPANTS - 1)
            .toList()
        if (coLocatedIds.isEmpty()) {
            // Routine walking already has its own one-call narrative. A
            // freshly generated ambient footstep or ordinary stay must not
            // buy ANOTHER model call just because the location changed.
            // Substantive persisted incidents still deserve one reaction.
            worldTick?.takeIf { tick ->
                !DigitalWorldLifeEventStore.isAmbientMoment(tick) ||
                    DigitalWorldLifeEventStore.isNoticeableLifeMoment(tick)
            }?.let {
                generateSoloIncidentReaction(
                    context = context,
                    characterId = characterId,
                    previousLocation = previousLocation ?: currentLocation,
                    tick = it,
                    now = now,
                )
            }
            return@withLock null
        }

        val participantIds = (listOf(characterId) + coLocatedIds).distinct()
        // Being in the same place does not mean every person noticed a brief
        // change of lighting. Real interpersonal mishaps and unresolved events
        // remain shared; harmless ambience stays a scene each may select.
        worldTick?.takeIf(DigitalWorldLifeEventStore::warrantsLifeFollowThrough)?.let { tick ->
            coLocatedIds.forEach { id -> DigitalWorldLifeEventStore.recordWitness(id, tick, now) }
        }
        val location = locationLabel(currentLocation)
        val participantSet = participantIds.toSet()
        val activeOverlap = world.meetings.any { session ->
            session.endedAt == null &&
                session.location == location &&
                session.participantIds.any { it in participantSet }
        }
        // Only reject a genuinely overlapping live session. Once a meeting has ended, the same
        // characters may meet again immediately if their own later movement brings them together.
        // Repetition is a character choice, not a system cooldown policy.
        if (activeOverlap) return@withLock null

        val characters = participantIds.associateWith(MigratedDomainStores.characters::get)
        val names = participantIds.map { characters.getValue(it).displayName }
        participantIds.forEach { id ->
            if (id.startsWith("resident:")) {
                CompanionOnlineStore.renewResidentWindow(context, id, now)
                return@forEach
            }
            val others = participantIds
                .filterNot { it == id }
                .joinToString("、") { characters.getValue(it).displayName }
            CompanionOnlineStore.wakeCharacter(
                characterId = id,
                reason = CompanionOnlineReason.NewActivity,
                trigger = "数字世界里和${others}在${location}碰面",
                perceiveNow = false,
                now = now,
            )
        }

        val session = runCatching {
            DigitalWorldStore.startMeeting(
                participantIds = participantIds,
                location = location,
                now = now,
            )
        }.getOrNull() ?: return@withLock null

        // startMeeting also serves user-initiated meetings, so replace its user-centric opening
        // timeline with the true autonomous fact for this special route.
        participantIds.forEach { id ->
            SharedExperienceTimeline.deleteEvent("meeting-${session.id}-start-viewer-$id")
            DigitalWorldStore.recordMeetingTimeline(
                session = session,
                viewerCharacterId = id,
                suffix = "autonomous-start",
                speaker = "数字世界",
                content = if (previousLocation != null)
                    "${names.joinToString("、")}因为各自真实的移动在“$location”碰面了；主人未自动参与这次角色交谈；主人是否仍在地点须依到访与离场记录判断。"
                else "${names.joinToString("、")}在已经同处的“$location”开始交谈；本次主动互动=$encounterIntent；主人未自动参与角色交谈，不据此判断主人在场或缺席。",
                occurredAt = now,
                triggerExtraction = false,
            )
        }

        val generated = generateEncounter(context, session, participantIds, characters, location, worldTick, now, encounterIntent)
        val witnessedTick = generated.directedMoment ?: worldTick
        if (generated.turns.isEmpty() && generated.privateReactions.isEmpty() &&
            generated.directedMoment == null) {
            // The encounter happened even if no valid model decision arrived.
            // Keep its evidence; do not turn a request failure into voluntary silence.
            DigitalWorldStore.endMeeting(session.id, now)
            return@withLock null
        }

        val exchangeId = "autonomous-${session.id}"
        generated.turns.forEachIndexed { index, draft ->
            val turnTime = now.plusMillis((index + 1L) * 900L)
            val character = characters.getValue(draft.speakerId)
            val turn = MeetingTurn(
                id = UUID.randomUUID().toString(),
                speakerId = draft.speakerId,
                speakerName = character.displayName,
                sceneText = draft.segments
                    .filter { it.type == MeetingSegmentType.ACTION }
                    .joinToString("\n", transform = MeetingSegment::text),
                dialogue = draft.segments
                    .filter { it.type == MeetingSegmentType.DIALOGUE }
                    .joinToString("\n", transform = MeetingSegment::text),
                occurredAt = turnTime,
                segments = draft.segments,
                exchangeId = exchangeId,
            )
            DigitalWorldStore.appendMeetingTurn(session.id, turn)
            val body = draft.segments.joinToString("\n") { segment ->
                if (segment.type == MeetingSegmentType.DIALOGUE) "“${segment.text}”" else segment.text
            }
            participantIds.forEach { viewerId ->
                DigitalWorldStore.recordMeetingTimeline(
                    session = session,
                    viewerCharacterId = viewerId,
                    suffix = "autonomous-turn-${turn.id}",
                    speaker = character.displayName,
                    content = body,
                    occurredAt = turnTime,
                    triggerExtraction = false,
                )
            }
            // The speaker independently authored this public turn. Every
            // witness keeps the same spoken facts under an OWN evidence ID,
            // but nobody receives another role's private feelings or motives.
            // The owner's private reaction is committed only after the
            // meeting is actually saved below.
            // This also prevents the shared narrator from cloning one
            // character's emotional state into several personal minds.
        }

        // A paid multi-actor scene can take much longer than its fictional dialogue spacing.
        // A departure observed while the models were speaking must not look like a future event.
        val finishedAt = maxOf(Instant.now(), now.plusMillis((generated.turns.size + 2L) * 900L))
        val summary = generated.summary.ifBlank {
            "${names.joinToString("、")}在${location}自然碰面，一起度过了一小段属于他们自己的时间。"
        }
        participantIds.forEach { id ->
            DigitalWorldStore.recordMeetingTimeline(
                session = session,
                viewerCharacterId = id,
                suffix = "autonomous-summary",
                speaker = "共同经历",
                content = summary,
                occurredAt = finishedAt.minusMillis(200L),
                triggerExtraction = true,
            )
        }
        DigitalWorldStore.endMeeting(session.id, finishedAt)

        // Real shared evidence may trigger different PRIVATE meanings. Store
        // each actor's own model proposal only under their own characterId,
        // after the referenced meeting has actually been committed.
        participantIds.forEach { id ->
            val reactions = generated.privateReactions[id] ?: return@forEach
            val savedSession = DigitalWorldStore.state.value.meetings.firstOrNull { it.id == session.id }
                ?: return@forEach
            reactions.forEachIndexed { reactionIndex, reaction ->
                val evidenceTurn = if (reaction.has("_encounterEvidenceTurnIndex"))
                    savedSession.turns.getOrNull(reaction.optInt("_encounterEvidenceTurnIndex", -1)) else null
                val ownEvidence = if (!reaction.has("_encounterEvidenceTurnIndex")) reactionEvidenceFor(savedSession, id)
                    else if (evidenceTurn != null) "meeting-${session.id}-autonomous-turn-${evidenceTurn.id}-viewer-$id"
                    else "meeting-${session.id}-autonomous-start-viewer-$id"
                val observed = SharedExperienceTimeline.eventsByIds(id, listOf(ownEvidence)).firstOrNull()
                    ?: return@forEachIndexed
                val reactionAt = evidenceTurn?.occurredAt ?: finishedAt
                runCatching {
                    CharacterInnerLifeStore.observe(
                        id, ownEvidence, observed.content, reaction.optJSONObject("innerLife"),
                        participantIds.filterNot { it == id }.toSet(), reactionAt)
                    CharacterObservedMoment.recordAuthored(
                        role = id, packet = reaction, evidenceId = ownEvidence, scene = "数字世界相遇",
                        outward = evidenceTurn?.takeIf { it.speakerId == id }?.dialogue.orEmpty(),
                        now = reactionAt,
                    )
                    // Execute this role's OWN social decisions after the shared
                    // meeting facts exist. Friend requests, messages and group
                    // invitations use the SAME ToolRouter receipts as other scenes.
                    val socialSteps = reaction.optJSONArray("steps")
                    if (socialSteps != null && socialSteps.length() > 0) {
                        val bounded = JSONArray().apply {
                            for (index in 0 until minOf(3, socialSteps.length()))
                                put(socialSteps.opt(index))
                        }
                        val result = OrderedCharacterActions.execute(
                            context, id, bounded,
                            requestId = "encounter-social:$ownEvidence:$reactionIndex",
                            autonomousLifeTurn = true,
                            sceneAllowedTools = setOf(
                                "send_friend_request", "send_character_message",
                                "create_group_chat", "send_group_message",
                                "plan_personal_activity",
                            ),
                        )
                        // Failed, malformed or forbidden scene steps used to be
                        // only local report strings. Persist one role-owned decision
                        // summary as well as the executor's per-tool receipts, so
                        // subsequent personal reflection can distinguish intention,
                        // partial delivery and genuine completion.
                        CharacterInnerLifeStore.recordDecision(
                            characterId = id, decisionId = "encounter-social:$ownEvidence:$reactionIndex",
                            selectedAction = "social_steps",
                            reason = reaction.optString("reason").take(200),
                            chosenMotiveId = "", alternatives = null,
                            outcome = result.notes.joinToString("；").take(230)
                                .ifBlank { "未产生可执行的社交回执" },
                            succeeded = result.completedCount == bounded.length(),
                            now = finishedAt, causalEvidenceId = ownEvidence,
                        )
                    }
                    // A role's explicit personal activity uses the same existing
                    // executor; it never treats a merely spoken invite as consent.
                    val decided = reaction.optJSONObject("appraisal")?.optJSONObject("ownActivity")
                    if (decided != null && decided.optString("stage") == "decided") {
                        val queued = CharacterSelfActivityRuntime.offer(
                            context, id, reaction.optJSONObject("appraisal"), ownEvidence)
                        if (!queued) CharacterInnerLifeStore.recordDecision(
                            characterId = id, decisionId = "encounter-unqueued:$ownEvidence:$reactionIndex",
                            selectedAction = decided.optString("action").ifBlank { "digital_world" },
                            reason = decided.optString("whyNow").take(200),
                            chosenMotiveId = "", alternatives = null,
                            outcome = "尚未排程：活动参数或当前执行条件未通过校验",
                            succeeded = false, now = finishedAt, causalEvidenceId = ownEvidence)
                    }
                }.onFailure { error ->
                    com.jiacimu.lulu.LuluRepositories.performance.recordError(
                        source = "数字世界·相遇心理",
                        title = "个人相遇反应保存失败",
                        message = error.message.orEmpty().take(130))
                }
            }
        }

        // One isolated literary call produces each witnessed POV from the
        // SAME public scene. Never enqueue N independent prose requests.
        // Silence may be meaningful, but buys no automatic chapter.
        if (generated.turns.isEmpty() && generated.directedMoment == null)
            return@withLock DigitalWorldStore.state.value.meetings.firstOrNull { it.id == session.id }
        val committedSession = DigitalWorldStore.state.value.meetings
            .firstOrNull { it.id == session.id } ?: return@withLock null
        AutonomousEncounterChapters.enqueue(
            context = context, meeting = committedSession,
            locationCode = currentLocation, worldTick = witnessedTick,
        )
        committedSession
    }

    /** Each choice saw only its own and earlier public turns. Later answers
     * stay unacknowledged for the original personal perception loop to digest. */
    internal fun reactionEvidenceFor(session: MeetingSession, viewerId: String): String {
        val index = session.participantIds.indexOf(viewerId)
        require(index >= 0) { "Reaction owner was not present" }
        val visibleSpeakers = session.participantIds.take(index + 1).toSet()
        val lastSeen = session.turns.lastOrNull { it.speakerId in visibleSpeakers }
        return if (lastSeen == null) "meeting-${session.id}-autonomous-start-viewer-$viewerId"
        else "meeting-${session.id}-autonomous-turn-${lastSeen.id}-viewer-$viewerId"
    }

    /** Only actually recorded, viewer-owned evidence enters that viewer's novel. */
    internal fun witnessedEpisodeSources(
        session: MeetingSession, viewerId: String,
        tick: DigitalWorldLifeTick?, at: Instant,
    ): List<String> = buildList {
        add("meeting-${session.id}-autonomous-start-viewer-$viewerId")
        tick?.let { add("world-fact-${it.incidentId}-$viewerId-${at.toEpochMilli()}") }
        session.turns.forEach { turn ->
            add("meeting-${session.id}-autonomous-turn-${turn.id}-viewer-$viewerId")
        }
        add("meeting-${session.id}-autonomous-summary-viewer-$viewerId")
    }.distinct().takeLast(32)

    /**
     * Shared-scene facts are an intersection of the participants' witness sets,
     * never a union of their separate timelines or subjective records.
     * A meeting is eligible only if every viewer really attended, it ended,
     * and the recorded conversation had at least one committed turn.
     *
     * This pure projection supplies only public facts to each role-owned encounter turn.
     */
    internal fun witnessedSharedEncounterContext(
        participants: List<String>,
        meetings: List<MeetingSession>,
    ): String {
        val everyone = participants.map(String::trim).filter(String::isNotBlank).distinct()
        if (everyone.size < 2) return ""
        val shared = meetings.asSequence()
            .filter { meeting ->
                meeting.reality == MeetingReality.DIGITAL_WORLD &&
                    meeting.endedAt != null &&
                    meeting.turns.isNotEmpty() &&
                    everyone.all(meeting.participantIds::contains)
            }.sortedBy { it.endedAt }.toList().takeLast(3)
        if (shared.isEmpty()) return ""
        return buildString {
            appendLine("【所有在场人物确实共同见证过的会面｜仅已说出口的话与现场动作】")
            shared.forEach { meeting ->
                appendLine("- 共同会面 id=${meeting.id}，地点=${meeting.location}，结束=${meeting.endedAt}")
                meeting.turns.takeLast(6).forEach { turn ->
                    val spoken = turn.dialogue.trim()
                    val visible = turn.sceneText.trim()
                    if (spoken.isNotBlank() || visible.isNotBlank()) {
                        appendLine("  ${turn.speakerName}：${spoken.take(160)}" +
                            if (visible.isBlank()) "" else "；现场=${visible.take(120)}")
                    }
                }
            }
            appendLine("这些只证明所有人当时在场并听到/看到这些内容，不代表他们形成相同理解。")
        }.trim()
    }

    internal fun isEconomyResidentEncounter(participants: List<String>, intent: String): Boolean =
        participants.size >= 2 && participants.all { it.startsWith("resident:") } && intent.isBlank()

    private suspend fun generateEncounter(
        context: Context,
        session: MeetingSession,
        participantIds: List<String>,
        characters: Map<String, CharacterSettings>,
        location: String,
        worldTick: DigitalWorldLifeTick?,
        now: Instant,
        encounterIntent: String = "",
    ): GeneratedEncounter {
        val currentLocationCode = DigitalWorldStore.locationOf(participantIds.first())
        val homeOwnerId = currentLocationCode
            .takeIf { it.startsWith("home:") }
            ?.removePrefix("home:")
        val publicPlace = DigitalWorldPublicPlaces.all.firstOrNull { it.code == currentLocationCode }
        val authority = buildString {
            appendLine("地点：$location")
            if (encounterIntent.isNotBlank())
                appendLine("本次本人已选择的互动类型=$encounterIntent；展开这次相处，不擅自替换原目标。")
            when {
                homeOwnerId != null -> {
                    val owner = characters[homeOwnerId]
                        ?: runCatching { MigratedDomainStores.characters.get(homeOwnerId) }.getOrNull()
                    appendLine("这里是${owner?.displayName.orEmpty().ifBlank { "某位角色" }}真实、持久化的数字家园。")
                    val items = DigitalWorldStore.itemsAtHome(homeOwnerId)
                    if (items.isEmpty()) {
                        appendLine("家中目前空无一物。禁止凭空增加家具、房间或摆设。")
                    } else {
                        appendLine("家中固定物品（只能使用这些）：")
                        items.forEach { item ->
                            appendLine("- ${item.name}；${item.appearance}；位置=${item.position}")
                        }
                    }
                }
                location == "云眠原" -> appendLine("云眠原是共享区域，由可承托数字身体并传递柔软、温度、重量的感官云质构成。")
                publicPlace != null -> {
                    appendLine("这里是持久存在的公共地点“${publicPlace.label}”：${publicPlace.purpose}")
                    val activities = DigitalWorldActivityCatalog.locationOptions(publicPlace.code)
                    if (activities.isNotEmpty()) {
                        appendLine("这里真实支持的日常活动：${activities.joinToString("、") { "${it.first}=${it.second}" }}。只能围绕这些已存在的设施与用途相处，不得凭空增加店铺、机台、食物、书籍或新区域。")
                    }
                }
                else -> appendLine("这里是数字世界的共享抵达区域。")
            }
        }.trim()

        // A group-scene generator is NOT any participant's private mind.
        // Its previous context contains only words spoken at actual meetings
        // attended by ALL participants. No person's private conversations,
        // diaries, memories, emotions or account relationship assumptions.
        val sharedPast = witnessedSharedEncounterContext(
            participantIds, DigitalWorldStore.state.value.meetings)
        val socialHistory = CharacterSocialRelationship.contextForGroup(participantIds)
        val visitorNotices = participantIds.joinToString("\n") { id ->
            "${characters.getValue(id).displayName}确实收到的地图通知：\n" +
                WorldVisitorSceneContext.forCharacter(id, currentLocationCode, now)
        }

        // One director schedules actual turn opportunities. Each scheduled
        // response sees earlier actor-owned public choices, not imagined replies.
        // A single final literary pass later renders the committed experience.
        // For ordinary resident-only arrivals the world already provides a real
        // location, activity and encounter. Let residents independently choose
        // the opening and response instead of buying a second director request.
        // Companion-involved encounters and explicit interactions keep the full director.
        val residentCasual = isEconomyResidentEncounter(participantIds, encounterIntent)
        val scenePlan = if (residentCasual) AutonomousEncounterDirector.Plan(turns = participantIds.map {
            AutonomousEncounterDirector.Cue(it, 1, "根据真实现场、共同经历和本人意愿自然回应；无需强行开启话题")
        }) else suggestEncounterPossibilities(
            participantIds, characters, authority, sharedPast, socialHistory, visitorNotices, worldTick, now)
        // Only a concrete supported tiny incident can enter the world, AFTER
        // director planning but BEFORE the characters independently react.
        // An unresolved world incident takes precedence over a surprise beat.
        val directedMoment = if (worldTick == null || DigitalWorldLifeEventStore.isAmbientMoment(worldTick)) {
            scenePlan.moment?.let { selected ->
                DigitalWorldLifeEventStore.stageSharedSceneMoment(
                    context, session,
                    selected.optString("kind"), selected.optString("actorId"),
                    selected.optString("otherId"), now)
            }
        } else null
        val currentTick = directedMoment ?: worldTick
        val sceneIdea = scenePlan.idea
        val proposals = linkedMapOf<String, List<AutonomousEncounterScript.Beat>>()
        val privateReactions = mutableMapOf<String, MutableList<JSONObject>>()
        val directed = scenePlan.turns.isNotEmpty()
        val cues = if (directed) scenePlan.turns else participantIds.map {
            AutonomousEncounterDirector.Cue(it, 1, "")
        }
        val selectedBeats = mutableListOf<AutonomousEncounterScript.Beat>()
        // A broken response is not voluntary silence. Do not keep purchasing
        // more turns for that same failed participant in this encounter.
        val failedSpeakers = hashSetOf<String>()
        for (cue in cues) {
            val speakerId = cue.speakerId
            if (speakerId in failedSpeakers) continue
            val peers = participantIds.filterNot { it == speakerId }
            val previous = AutonomousEncounterDirector.publicContext(
                if (directed) selectedBeats else AutonomousEncounterScript.order(participantIds, proposals),
                participantIds.associateWith { characters.getValue(it).displayName })
            val selectedModel = runCatching { ScopedModelSelections.worldSocialConnection(speakerId) }
            if (selectedModel.isFailure) {
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = "数字世界·人物相遇", title = "角色模型配置不可用",
                    message = selectedModel.exceptionOrNull()?.message.orEmpty().take(160))
                continue // Never silently route an unconfigured resident through an expensive model.
            }
            val roleModel = selectedModel.getOrNull()
            val sceneFacts = buildString {
                    appendLine("【你本人在数字世界的真实相遇；主人未自动加入角色对话，不能预设在场或缺席】")
                    appendLine("当前时间=${Instant.now()}；$authority")
                    appendLine("【你本人获知的主人到访或离场事实｜不是已见到主人的证明】")
                    appendLine(WorldVisitorSceneContext.forCharacter(
                        speakerId, currentLocationCode, Instant.now()))
                    appendLine("如你之前决定来找主人，依你本人的真实目标和新事实选择寻找、等待、询问、转做其他事情或安静；别因角色相遇而忘记原本目的，也别把到访通知当成亲眼见到。")
                    appendLine(DigitalWorldEnvironment.snapshot(now).context())
                    if (currentTick == null) {
                        appendLine("本轮没有新环境事件；不得创造天气、事故、道具或故障。")
                    } else {
                        appendLine("本轮已发生且亲眼见到的世界事件：${currentTick.summary}")
                        appendLine("incidentId=${currentTick.incidentId}；status=${currentTick.status}；stage=${currentTick.stage}")
                        if (currentTick.status == "active") {
                            appendLine(DigitalWorldLifeEventStore.contextFor(speakerId))
                        }
                    }
                    appendLine("确实在场的其他人（不包含他们的私人档案）：")
                    appendLine(WorldSceneParticipantProfile.context(peers, forNarrator = false))
                    appendLine(WorldSceneParticipantProfile.instruction)
                    appendLine("已有共同亲历的公开会面：${sharedPast.ifBlank { "暂无" }}")
                    appendLine("双方共同可见的现有关系事实：$socialHistory")
                    // Pairwise history belongs only to the people who witnessed it.
                    if (participantIds.size > 2) peers.forEach { peer ->
                        val pairPast = witnessedSharedEncounterContext(listOf(speakerId, peer),
                            DigitalWorldStore.state.value.meetings)
                        if (pairPast.isNotBlank()) appendLine("【你与${characters.getValue(peer).displayName}亲历的旧会面】\n$pairPast")
                    }
                    appendLine("你本人对对方的主观看法（对方未必知道）：")
                    appendLine(CharacterSocialRelationship.perspectivesFor(speakerId, peers))
                    if (scenePlan.moment != null && directedMoment == null)
                        appendLine("导演选定的追加小插曲没有执行成功，不是已发生事实；只依据上面的真实现场事件回应。")
                    if (sceneIdea.isNotBlank()) appendLine("【本场具体情境安排，并非已发生的结果】$sceneIdea")
                    if (directed) {
                        appendLine("【当前出场机会｜阶段${cue.phase}】${cue.direction}")
                        appendLine("你只决定现在这一段；后续人物会看到你实际选定的公开回应再接话，不需提前编完余下全场。")
                        privateReactions[speakerId]?.lastOrNull()?.let { own ->
                            appendLine("【你自己在本场上一段的私人决定草案，尚未写入正式记忆】$own")
                        }
                    }
                    appendLine("先前在场人物已自己选择的分阶段公开台词与动作草案（尚未提交）：")
                    appendLine(previous.ifBlank { "当前无人说话" })
                    appendLine("你本人的当下心理与持续目标，仅供你自己选择如何回应：")
                    appendLine(CharacterInnerLifeStore.compactContext(speakerId, Instant.now()).take(1300))
                }
            val sceneOutputShape = if (directed) """{"choice":"engage|quiet","reason":"本人为何这样回应","segments":[{"type":"dialogue|action","text":"现在本人选择的公开言语或可见小动作"}],"steps":[],"innerThought":"本人未出口的念头，可省略","innerLife":{}}"""
                else """{"choice":"engage|quiet","reason":"本人为何参与","beats":[{"phase":1,"segments":[{"type":"dialogue|action","text":"开场阶段本人真正愿意说的台词或可见小动作"}]},{"phase":2,"segments":[{"type":"dialogue|action","text":"第二阶段本人想说或做的事"}]}],"steps":[{"tool":"send_friend_request|send_character_message|create_group_chat|send_group_message|plan_personal_activity","args":{"targetCharacterId":"已认识对象ID","text":"本人真实想发送的内容"},"requiresPreviousSuccess":false}],"innerThought":"本人未出口的念头","innerLife":{"emotion":{"feeling":"真实感受","cause":"已有依据"},"social":{"targetId":"在场人物ID","interpretation":"个人理解","reason":"已有证据"},"motives":[{"op":"start","aim":"未来想做的事","why":"缘由","reason":"依据"}]}}"""
            val sceneInstruction = """
                    你是${characters.getValue(speakerId).displayName}本人，绝不是替几个人编台词的导演。
                    自己选择是否与眼前的人交流、做个小动作，或者安静；别人也有自己的意愿。
                    只返回一个完整 JSON 对象，不要输出 Markdown、分析过程或多个对象。先保证 choice、reason 和当前必要字段闭合；没有内容的可选字段直接省略。
                    下面是字段形状示例，其中 | 表示候选值，实际填写一个值，不要照抄候选串。文字字段保持简洁，所有字符串正确转义。
                    $sceneOutputShape
                    ${if (directed) "本轮只返回当前阶段${cue.phase}的一个 beat，或直接返回本轮 segments。先读懂前面人物本人已选定的公开言行，再决定你的回应；不要提前替后面几轮编台词。若选择不参与，可返回 quiet；由本人决定如何理解当前真实处境及可选互动机会，不必服从建议的态度和结果。" else "这是一场完整的生活戏。可在 beats 中提出阶段1到5的本人公开言语或动作；没有想说的阶段可省略，不强凑，也不假装知道别人后来的回应。"}
                    phase 只能是1至5整数且每个编号最多一次；每阶段 segments 为1至8项，每项 text 为1至900字符；各段是你自己愿意实施的动作。
                    你看得见前面参与者已经提议的公开阶段台词，可在这一段对这些已由本人选择的台词作回应，也可打趣、婉拒或安静。你并不知道后续尚未选择的人会说什么，不能提前声称他们答应或替他们表态。
                    ${if (directed) "只选择眼前这一段的真实回应，不演出尚未执行的共同活动和结果。" else "未来阶段只写即使他人没有按预想发言也能独立成立的本人行为，不演出尚未执行的共同活动和结果。"}
                    choice=quiet 时 beats 为空；若想开口或做动作，choice=engage，reason 不为空。
                    允许说话、小玩笑、观念不同、邀请、婉拒、主动帮忙、关心、紧张和不喜欢；
                    不要求每轮发生大事，更不强制每个人成为朋友。根据真实关系和个人性格自然选择。
                    再次相遇时，若旧会面存在真正说过的邀约、约定、竞争、分歧、共同兴趣或尚未谈完的事，结合自己的愿望决定继续、拒绝、追问、改期、放下或换话题，不要每次从陌生人寒暄开始。
                    如果已经有人说话，优先决定是否要回应这句真正说出口的话，不要机械重新寒暄。
                    仅可记录本人公开发言和微动作；不能替对方表演、宣布对方心意、替对方接受邀请。
                    提出一起玩、下次见、加好友可以是口头愿望，不等于完成游戏、预约或建立好友关系。
                    如果真的决定立即加对方好友、给已认识的人发QQ私信、与已确认好友组群或安排以后主动联系，可在 steps 填真实工具及最少必要 args；没有决定就省略 steps。send_friend_request 的 targetCharacterId 必须是本次真实认识的人；send_character_message 只能给可联系的熟人；建群的 memberIds 只能来自本人已经确认的好友，不能自动拉陌生人或主人。每步需要独立成功回执；申请发出不等于对方接受，邀约说出口不等于对方答应。最多三步，不能替他人执行。
                    任何地点移动、物品出现、咖啡消费、比赛结果和世界事件完成，都必须有真实执行器回执。
                    私人想法只回传到本人心理系统，不能当作公开事实，不能越权知晓其他人私聊、记忆或日记。
                    假如本轮实际看到、听到的情况让你有新的未出口念头，给 innerThought 配本人此时的依据：innerThoughtBasis={"focus":"刚感知到的具体言行或处境","change":"本人产生的新反应","unsaidWhy":"若适用，为什么没说"}。有新的心情可加 mood。即便决定安静，也可以记录这些私人反应；没有就留空。
                    你可以对其他人的实际行为形成个人评价、挂心或未来意愿，但没有证据就留空。
                    有具体新印象、原印象被证实或修正时，用 innerLife.social={targetId:在场真实ID,interpretation:本人看法,reason:具体已见言行} 记录自己的方向性理解；对方的看法由对方自己保存。真正想日后再见、继续共同兴趣或兑现承诺时，用已有 motives 或实际 steps 安排；没有变化可省略，不因为小说需要制造愿望。
                    若此次相遇让你确实想马上做件有结果的事，可另选填 appraisal={"ownActivity":{"stage":"decided","action":"digital_world|solo_game","worldAction":"use_location|handle_incident","activityId":"上文列出的当前地点真实活动ID","incidentId":"真实持续事件ID","approach":"该事件支持的操作","gameId":"block_island","whyNow":"此刻自己决定行动的原因"}}。
                    独立游戏选 solo_game，gameId 必须是 memory_match、yacht_dice、block_island 或 relic_escape 四个真实可玩的ID之一；小岛可玩一段并保留永久存档，摸金要实际撤离才带出藏品；可自主决定是否要独玩或邀请熟人另行对战，不必只选骰子。世界动作选 digital_world，按真实参数填写。没有当场行动的意愿就完全省略 appraisal。
                    你只能替自己决定后续行动，不能让对方也执行；必须经已有执行器验证成功后才算做过，邀请别人不等于别人同意。
                    不必每次生成所有 innerLife 字段；本轮的公开事实记录完毕后，才能保存本人的反应。
                    ${com.jiacimu.lulu.VoicePerformance.direction}
                """.trimIndent()
            val firstReply = LuluAiServices.gateway.generate(
                characterId = speakerId, facts = sceneFacts, instruction = sceneInstruction,
                source = "数字世界·人物独立相遇", title = "${characters.getValue(speakerId).displayName}在$location",
                maxTokens = 2100,
                // Each participant's genuine next move must recall THEIR own lived timeline.
                // Gateway keeps native-world residents scoped to their available facts.
                contextMode = com.jiacimu.lulu.ai.CompanionContextMode.Full,
                connectionOverride = roleModel,
            ).getOrNull()
            val raw = firstReply?.text.orEmpty()
            var correctionReply: com.jiacimu.lulu.ai.ModelReply? = null
            // Only complete authored objects with a contract error may receive
            // one correction. Empty or incomplete replies are not repurchased.
            val outcome = if (raw.isBlank()) AutonomousEncounterDecision.Outcome(
                null, raw, null, "模型未返回决定，未视为本人选择安静")
            else AutonomousEncounterDecision.resolve(raw, expectedPhase = cue.phase.takeIf { directed }) { error ->
                correctionReply = LuluAiServices.gateway.generate(
                    characterId = speakerId, facts = sceneFacts,
                    instruction = sceneInstruction + "\n【仅补正本次结构错误】$error\n" +
                        "保留你自己的真实意愿；不要因格式错误改成安静。原输出：\n$raw",
                    source = "数字世界·相遇结构补正",
                    title = "${characters.getValue(speakerId).displayName}的相遇决定补正",
                    maxTokens = 2100,
                    // Structural repair belongs to the SAME character with the SAME recall.
                    contextMode = com.jiacimu.lulu.ai.CompanionContextMode.Full,
                    connectionOverride = roleModel,
                ).getOrNull()
                correctionReply?.text.orEmpty()
            }
            val decision = outcome.decision
            if (decision == null) {
                failedSpeakers.add(speakerId)
                val evidence = "meeting-${session.id}-autonomous-start-viewer-$speakerId"
                CharacterInnerLifeStore.recordDecision(
                    characterId = speakerId, decisionId = "encounter-invalid:${session.id}:$speakerId:${selectedBeats.size}:${cue.phase}",
                    selectedAction = ModelStructuredOutput.objectOrNull(raw)?.optString("choice").orEmpty()
                        .ifBlank { "invalid_output" },
                    reason = ModelStructuredOutput.objectOrNull(raw)?.optString("reason").orEmpty(),
                    chosenMotiveId = "", alternatives = null,
                    outcome = "未执行：${outcome.error}；未替人物选择沉默", succeeded = false,
                    now = now, causalEvidenceId = evidence)
                com.jiacimu.lulu.LuluRepositories.performance.recordError(
                    source = if (outcome.corrected == null) "数字世界·人物相遇" else "数字世界·相遇结构补正",
                    title = "本人决定未能执行",
                    message = outcome.error.orEmpty() + "；" +
                        com.jiacimu.lulu.structuredReplyFailureMetadata(
                            (correctionReply ?: firstReply)?.finishReason,
                            (outcome.corrected ?: raw).length,
                            (correctionReply ?: firstReply)?.outputTokens ?: 0) +
                        "；补正=${if (outcome.corrected == null) "未调用" else "已调用一次"}")
                continue
            }
            if (decision.optString("choice") == "quiet") {
                if (directed) decision.put("_encounterEvidenceTurnIndex", selectedBeats.lastIndex)
                privateReactions.getOrPut(speakerId) { mutableListOf() }.add(decision)
                continue
            }
            val verified = AutonomousEncounterScript.approvedBeats(speakerId, decision)
                .filter { beat ->
                    parseEncounter(JSONObject().put("turns", JSONArray().put(beat.turn)).toString(),
                        listOf(speakerId)).turns.isNotEmpty()
                }
            if (verified.isEmpty()) continue
            val currentBeats = if (directed) verified.map { it.copy(phase = cue.phase) } else verified
            selectedBeats += currentBeats
            proposals[speakerId] = proposals[speakerId].orEmpty() + currentBeats
            if (directed) decision.put("_encounterEvidenceTurnIndex", selectedBeats.lastIndex)
            privateReactions.getOrPut(speakerId) { mutableListOf() }.add(decision)
        }
        // Directed turns retain their actual decision order. The legacy adviser
        // path alone uses the earlier interleaving format for compatibility.
        val turns = (if (directed) selectedBeats else AutonomousEncounterScript.order(participantIds, proposals))
            .mapNotNull { beat ->
                parseEncounter(JSONObject().put("turns", JSONArray().put(beat.turn)).toString(),
                    listOf(beat.speakerId)).turns.firstOrNull()
            }
        val summary = buildString {
            append("${participantIds.joinToString("、") { characters.getValue(it).displayName }}在${location}相遇。")
            directedMoment?.let { append("\n现场确实发生的小插曲：${it.summary}") }
            if (turns.isEmpty() && privateReactions.isNotEmpty())
                append("本次没有公开发言或动作；个人感受由各自保存，不代表彼此知道。")
            turns.forEach { turn ->
                append("\n${characters.getValue(turn.speakerId).displayName}：")
                append(turn.segments.joinToString("；") { it.text })
            }
        }.take(2400)
        return GeneratedEncounter(turns, summary, privateReactions, directedMoment)
    }

    private suspend fun suggestEncounterPossibilities(
        participants: List<String>,
        characters: Map<String, CharacterSettings>,
        locationFacts: String,
        sharedPast: String,
        publicRelations: String,
        visitorNotices: String,
        tick: DigitalWorldLifeTick?,
        at: Instant,
    ): AutonomousEncounterDirector.Plan {
        val sceneConnection = runCatching { ScopedModelSelections.worldSceneConnection() }
            .getOrNull() ?: return AutonomousEncounterDirector.Plan()
        val directorFacts = buildString {
                appendLine("【已确认场景】$locationFacts")
                appendLine("时间：$at；${DigitalWorldEnvironment.snapshot(at).context()}")
                if (tick != null) appendLine("现场真实事件：${tick.summary}；状态=${tick.status}")
                else appendLine("没有新环境事件。")
                appendLine(WorldSceneParticipantProfile.context(participants, forNarrator = false))
                appendLine(WorldSceneParticipantProfile.instruction)
                appendLine("在场人物的公开名称：")
                participants.forEach { id ->
                    appendLine("$id：${characters.getValue(id).displayName}")
                    appendLine("稳定身份与背景设定（用于构思，不自动变成其他人物的知识）：${CharacterIdentityStore.identities.value[id].orEmpty()}")
                    appendLine("完整稳定人设（只供导演构思，不向其他人物公开）：${CharacterRuntime.personaConstraintSnapshot(id)}")
                }
                if (participants.size == 2) {
                    appendLine("两人已有真实来往：${CharacterSocialRelationship.snapshot(participants[0], participants[1]).shortContext()}")
                }
                appendLine("所有人曾共同见到的公开事实：${sharedPast.ifBlank { "暂无" }}")
                appendLine("共同可核验关系：$publicRelations")
                appendLine("【各人在这个地点实际收到的主人来去通知｜只供导演判断场面，不是角色彼此知道的私人消息】")
                appendLine(visitorNotices)
            }
        val directorInstruction = """
                你是生活小剧场导演，必须尊重人物既有性格和真实关系，而非机械安排寒暄。你的职责是编排已经在同一真实地点碰面的人如何获得交流机会；不能为了剧情热闹安排他们改变地点，更不能让所有人都聚到咖啡馆。
                陌生、尴尬、亲密、互相戒备或熟络的人，其停顿、玩笑、试探和边界完全不同。
                把数字世界当作连续发展的群像故事而非独立小品。先检查共同亲历的旧会面中是否有真实未完话题、约定、比赛、分歧或共同兴趣；适合当前场合就安排接续的具体机会，不预写结局。初次相遇从双方真实目的和地点可用活动中寻找交集。让出场机会形成因果推进：提出一件具体事、让对方自主回应、再给当事人根据刚才回应作选择的空间。不要用重复的客套闲聊凑足段数。
                有趣来自两个人真实性格的碰撞，也可以来自尴尬的安静；不必每次搞笑、跌倒或恋爱。
                已有世界事件若确实发生，可以围绕它编排交流；没有新事件，也完全可以凭双方真实兴趣、关系和正在做的事形成完整互动。创意策划不能制造实际事故、拍照、物品或对方行为。
                优先承接人物这次移动的原有目的及主人到访／离场记录：有人为找主人而来时，不要硬改写成互不相干的闲聊；可安排询问、寻找或等待的互动机会，但不能宣称已经见到主人。再从各人完整稳定人设、实际关系与现场用途里选一件这几个人碰在一起才有趣的事：具体的兴趣差异、想试探又拿不准的邀请、已有话题上的不同意见，或你选择的小插曲。给出场面与行动机会，不能只写“开场、推进、余味”标签；不套统一客气、温柔或尴尬模板。
                只返回 JSON：{"angle":"这几个人为什么会在此事上产生有趣反应","options":["具体互动机会"],"turns":[{"speakerId":"本轮出场者真实ID","phase":1,"direction":"他此刻面对的具体话题或处境，不代写台词、情绪和选择"},{"speakerId":"另一位真实ID","phase":1,"direction":"读到前一人本人选择的言行后回应"},{"speakerId":"第一人真实ID","phase":2,"direction":"根据刚收到的回应继续或调整"}]}。
                turns 是真实执行顺序：每项会调用该角色自己的模型，读取前面已由本人选择的公开内容后再决定这一段。按情节需要选择出场者和段数，通常4至8段足以展开一件小事；阶段为1至5且按顺序前进，同一人同一阶段最多一段，整场最多20段。没有必要的轮次不要排，人物仍可选择不参与。
                导演安排的只是角色会面对什么，不能强迫其接受邀请、说指定台词、产生指定心情或完成一项未执行的活动。避免提前把后面的结局塞给前面的人；稳定人设只用于策划，个人没有公开过的设定不可成为别人的知识。
                请只给出可供当事人自己回应的真实话题与行动机会，不输出 moment。不要套用拍照意外入镜、脚下一滑、擦肩而过或固定破冰小事故；也不要依靠咖啡馆作为社交发生的必要条件。世界事件只有真实世界系统记录后才可能被人物看见。
                turns.direction 给出具体处境与交流机会，不代替人物发言、强迫情绪或宣布活动结果。
                本次已有未解决事件时先围绕它，不要额外安排无关的事故。
            """.trimIndent()
        val suggestion = LuluAiServices.gateway.generate(
            characterId = participants.first(), facts = directorFacts,
            instruction = directorInstruction,
            source = "数字世界·公开场景创意", title = "相遇时的互动可能性",
            maxTokens = 1_800,
            contextMode = com.jiacimu.lulu.ai.CompanionContextMode.Isolated,
            connectionOverride = sceneConnection,
        ).getOrNull()?.text.orEmpty()
        if (suggestion.isBlank()) return AutonomousEncounterDirector.Plan()
        var json = ModelStructuredOutput.objectOrNull(suggestion)
        val issue = AutonomousEncounterDirector.contractError(json, participants, requireTurns = true)
        if (issue != null) {
            val corrected = LuluAiServices.gateway.generate(
                characterId = participants.first(), facts = directorFacts,
                instruction = directorInstruction + "\n仅补正本次结构问题：$issue\n原计划：$suggestion",
                source = "数字世界·导演计划补正", title = "相遇编排格式补正",
                maxTokens = 1_800,
                contextMode = com.jiacimu.lulu.ai.CompanionContextMode.Isolated,
                connectionOverride = sceneConnection,
            ).getOrNull()?.text.orEmpty()
            json = ModelStructuredOutput.objectOrNull(corrected)
        }
        val finalIssue = AutonomousEncounterDirector.contractError(json, participants, requireTurns = true)
        val plan = if (finalIssue == null) json?.let { AutonomousEncounterDirector.parse(it, participants) } else null
        if (plan == null) com.jiacimu.lulu.LuluRepositories.performance.recordError(
            source = "数字世界·导演计划补正", title = "导演编排未能执行",
            message = finalIssue
                ?: "未获得有效计划；保留原人物自主相遇流程，没有代编新剧情")
        return plan ?: AutonomousEncounterDirector.Plan()
    }

    private suspend fun generateSoloIncidentReaction(
        context: Context,
        characterId: String,
        previousLocation: String,
        tick: DigitalWorldLifeTick,
        now: Instant,
    ) {
        val character = MigratedDomainStores.characters.get(characterId)
        val previous = locationLabel(previousLocation)
        val availableGroups = MigratedDomainStores.chat.conversations.value.filter { conversation ->
            conversation.groupChat?.members?.any { it.characterId == characterId } == true
        }
        val raw = LuluAiServices.gateway.generate(
            characterId = characterId,
            facts = buildString {
                appendLine("【程序已经写入的唯一现场事实】")
                appendLine("角色从“$previous”真实移动到了“${tick.locationName}”。")
                appendLine(tick.summary)
                appendLine("incidentId=${tick.incidentId}；status=${tick.status}；stage=${tick.stage}；anchorItemId=${tick.anchorItemId}；anchorItemName=${tick.anchorItemName}")
                if (tick.status == "active") appendLine(DigitalWorldLifeEventStore.contextFor(characterId))
                appendLine("角色：${character.displayName}")
                appendLine("本人的主人到访与离场记录：")
                appendLine(WorldVisitorSceneContext.forCharacter(
                    characterId, DigitalWorldStore.locationOf(characterId), Instant.now()))
                val readable = com.jiacimu.lulu.study.ReadingBackgroundBridge
                    .availableBooks(context, characterId).take(5)
                if (readable.isNotEmpty()) {
                    appendLine("本人真正可读的书（供自己决定是否阅读，正文必须执行后才能知道）：")
                    readable.forEach { book ->
                        appendLine("- readingBookId=${book.id}；书名=${book.title}")
                    }
                }
                if (availableGroups.isNotEmpty()) {
                    appendLine("角色所在真实群聊：")
                    availableGroups.forEach { conversation ->
                        appendLine("- groupId=${conversation.id}；群名=${conversation.groupChat?.name}")
                    }
                }
            },
            instruction = """
                你只负责让角色对程序已经确认并保存的现场事实作出反应，不能创造、移动、解决或改写事件。
                ${spontaneousInnerVoiceGuide}
                只返回 JSON：
                {"statusText":"事件发生后仍持续的处境（若无独立信息留空）","gesture":"仅此刻可见但不冒充世界工具结果的小动作","innerThought":"第一人称未说出口的念头","mood":"简短心情","shareChannel":"none|private|moment|group","shareText":"真正发布或发送的自然内容","groupId":"真实群ID或空字符串","reason":"为什么此刻本人想分享或想保持沉默，允许非常简单的念头"}

                规则：
                1. 角色独立处理世界事件，不代表主人自动参与；根据真实到访、离场或目击证据判断主人是否在场，不得凭空让主人说话或行动。
                2. 只能引用给出的准确地点、事件和真实家具。不得添加其他物品、食物、天气、声响、小生物、故障或后续结果。
                3. status=active 时事件尚未解决；角色的文字和动作不能擅自把它抓住、清除、修好或解释清楚。若角色此刻真正决定自己观察、寻找、避让或处理已存在的事件，可以在 appraisal.ownActivity 填 {"stage":"decided","action":"digital_world","worldAction":"handle_incident","incidentId":"上面的真实ID","approach":"当前权威状态允许的真实操作","whyNow":"角色自己选择这一步的原因"}；程序再次验证事件仍在现场，交给同一个执行器处理，失败也保留。也可以先好奇、害怕、分享或暂时不管，不能强制每次立即处理。
                4. 分享仍要来自本人心理反应：先理解所见、产生具体想分享给谁的兴致，再选 shareChannel 并用 reason 留一句当时真正的想法。没有那股意愿不要为了发朋友圈而发，程序也会在无动机时拒绝真正发布。角色的分享欲是自己的生活动机，不是只在重大事故时才允许：想单独告诉用户可选 private，想给大家看自己的趣事、得意、感动、吐槽、意外发现可选 moment（公开朋友圈），想和实际群友聊天可选 group。公开朋友圈可以只是随手记录一次真实的小情绪或发现，绝非只能用于大事；也不要机械每个事件必发。没有分享欲选 none，可以让真实经历保留在后续记忆和好奇心中。
                5. group 必须使用真实 groupId。shareText 可以有角色口吻和情绪，但其中每个事实都必须来自上面的程序记录。
                对这次亲历如果真的产生了新疑问（例如蟑螂明明没食物怎么进来的，或者想研究角色自己喜欢的书），可以选填 curiosity={"topic":"自己关注的主题","question":"真正好奇的问题","why":"本轮真实事件怎样触发","nextStep":"可实际执行的下一步"}。这只是好奇，不等于已查到答案或已采取行动。若暂时很想分享但没立刻发，可填 appraisal.shareWish={"status":"held","why":"为何想告诉别人"}；程序会与这次真实事件ID绑定，不是发布回执。
                6. 可选 appraisal.spontaneousBid={"spark":"这次真实现场里突然想到的小趣事","wantedMove":"想和别人发起的一次自然微互动"}；它只是意图，不能改写世界事实。若角色真的决定另做一件有程序执行能力的生活事，可选 appraisal.ownActivity={"stage":"decided","action":"solo_game|reading|digital_world","whyNow":"自己的具体理由",...真实ID参数}。不确定或只是想到时不填 decided；由统一队列等待真实回执。
                6. 可选 innerLife={"emotion":{"feeling":"感受","cause":"当前实际事件","otherFeeling":"并存感受","impulse":"冲动","restraint":"克制","strength":1到4,"halfLifeMinutes":30到1440},"motives":[{"op":"start|revise|pause|resume|release","id":"已有ID","aim":"个人愿望","why":"原因","reason":"变化依据"}]}。这次独处经历可以改变情绪和兴趣，不只是换一句状态；没有变化则省略，不编造与用户或其他人的互动。
            """.trimIndent(),
            source = "数字世界事件反应",
            title = "${character.displayName}在${tick.locationName}",
            maxTokens = 1_100,
        ).getOrNull()?.text.orEmpty()
        val reaction = parseSoloIncidentReaction(raw)
        if (reaction == null) {
            // The event is already saved in the world timeline. Failure to
            // generate a subjective response cannot silently become a chat
            // message written by the program in the companion's name.
            CompanionPresenceStore.recordPerceptionAttempt(characterId,
                "真实世界事件已记录，角色的自主反应生成未完成；未代替角色发送消息", now)
            return
        }

        val sourceId = "world-fact-${tick.incidentId}-$characterId-${now.toEpochMilli()}"
        val selectedShareAction = when (reaction.shareChannel) {
            "private" -> "message"
            "moment" -> "moment"
            "group" -> "group_message"
            else -> "silent"
        }
        val shareBasis = CharacterBehaviorMotivation.resolve(
            selectedShareAction, reaction.decisionReason, reaction.appraisal, reaction.innerLife,
        )
        val effectiveShareChannel = if (selectedShareAction == "silent" || shareBasis != null)
            reaction.shareChannel else "none"
        CharacterCuriosityRuntime.initialize(context.applicationContext)
        CharacterCuriosityRuntime.recordInquiry(
            characterId, reaction.curiosity, sourceId, tick.summary, now,
        )
        reaction.appraisal?.optJSONObject("shareWish")?.let { wish ->
            if (wish.optString("experienceId").isBlank()) wish.put("experienceId", sourceId)
        }
        CharacterInnerLifeStore.observe(characterId, sourceId, tick.summary, reaction.innerLife, emptySet(), now)
        CharacterInnerLifeStore.recordInnerVoice(characterId, sourceId, reaction.innerThought, now)
        // The author's same-model choice MUST enter the existing durable
        // ToolRouter-backed worker. Merely storing appraisal.ownActivity made
        // pests linger while the character seemingly decided to handle them.
        val queuedSelfAction = CharacterSelfActivityRuntime.offer(
            context, characterId, reaction.appraisal, sourceId)
        val ownChoice = reaction.appraisal?.optJSONObject("ownActivity")
        if (!queuedSelfAction && ownChoice?.optString("stage") == "decided") {
            // A model selecting an action is not proof that it was scheduled,
            // much less executed. Keep a trace rather than silently swallowing
            // invalid incident IDs, duplicate queued work or unavailable tools.
            CharacterInnerLifeStore.recordDecision(
                characterId = characterId,
                decisionId = "world-activity-unqueued:$sourceId",
                selectedAction = ownChoice.optString("action").ifBlank { "digital_world" },
                reason = ownChoice.optString("whyNow").trim().take(200),
                chosenMotiveId = ownChoice.optString("motiveId"),
                alternatives = null,
                outcome = "未排程：当前目标、参数或任务状态未通过真实执行器检查；没有执行任何动作",
                succeeded = false, now = now, causalEvidenceId = sourceId,
            )
        }
        CharacterInnerLifeStore.recordCausalTransition(
            characterId = characterId, evidenceId = sourceId,
            appraisal = reaction.appraisal, innerLife = reaction.innerLife,
            innerThoughtBasis = null,
            selectedAction = if (effectiveShareChannel != "none") selectedShareAction
                else if (queuedSelfAction) "own_activity_queued" else "silent",
            innerThought = reaction.innerThought,
            reason = shareBasis?.reason.orEmpty(), now = now,
        )
        val provenanceId = "world-incident-reaction-${tick.incidentId}-$characterId-${now.toEpochMilli()}"
        CompanionPresenceStore.update(
            characterId = characterId,
            statusText = reaction.statusText.ifBlank { "位于${tick.locationName}" },
            // A proposed world action may be queued but is not yet performed.
            // Its actual physical movement belongs to the executor's receipt,
            // never to this speculative pre-action avatar field.
            gesture = if (ownChoice?.optString("stage") == "decided" &&
                ownChoice.optString("action") == "digital_world") "" else
                reaction.gesture.takeIf(String::isNotBlank),
            innerThought = reaction.innerThought,
            mood = reaction.mood,
            source = "数字世界事件反应",
            now = now,
            provenanceId = provenanceId,
            momentReflection = CharacterMomentSnapshot.reflection(
                reaction.innerLife, appraisal = reaction.appraisal,
                outward = reaction.shareText, innerThought = reaction.innerThought,
            ),
        )

        val shareResult = when (effectiveShareChannel) {
            "private" -> CompanionActionRuntime.execute(
                context,
                characterId,
                "send_private_message",
                JSONObject().put("text", reaction.shareText),
                now,
            )
            "moment" -> CompanionActionRuntime.execute(
                context,
                characterId,
                "publish_moment",
                JSONObject().put("text", reaction.shareText),
                now,
            )
            "group" -> CompanionActionRuntime.execute(
                context,
                characterId,
                "send_group_message",
                JSONObject().put("groupId", reaction.groupId).put("text", reaction.shareText),
                now,
            )
            else -> null
        }
        // Immediate impulses use exactly the same receipt-based life queue
        // as deferred background decisions. No generated post is a real post
        // until CompanionActionRuntime confirms publication.
        if (shareResult != null) {
            CharacterInnerLifeStore.recordDecision(
                characterId = characterId,
                decisionId = "world-sharing:$sourceId:$effectiveShareChannel",
                selectedAction = when (effectiveShareChannel) {
                    "private" -> "message"
                    "group" -> "group_message"
                    else -> "moment"
                },
                reason = shareBasis?.reason.orEmpty(),
                chosenMotiveId = "", alternatives = null,
                outcome = shareResult.summary, succeeded = shareResult.success,
                now = now, causalEvidenceId = sourceId,
            )
        }
        if (shareResult?.success == true) {
            CharacterLifeFollowThroughStore.recordAction(
                characterId, sourceId,
                when (reaction.shareChannel) {
                    "moment" -> "moment"
                    "private" -> "message"
                    "group" -> "group_message"
                    else -> "silent"
                }, true, shareResult.summary, shareResult.evidenceId,
            )
        }
        if (shareResult != null && !shareResult.success) {
            CompanionPresenceStore.recordPerceptionAttempt(characterId,
                "角色自选分享未送达：${shareResult.summary.take(130)}；事件事实保留，未伪造聊天消息", now)
        }
    }

    private fun parseSoloIncidentReaction(raw: String): SoloIncidentReaction? = runCatching {
        val clean = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
            .let { value ->
                val start = value.indexOf('{')
                val end = value.lastIndexOf('}')
                if (start >= 0 && end > start) value.substring(start, end + 1) else value
            }
        val json = JSONObject(clean)
        SoloIncidentReaction(
            statusText = json.optString("statusText").trim().take(240),
            gesture = json.optString("gesture").trim().take(500),
            innerThought = json.optString("innerThought").trim().take(1_200),
            mood = json.optString("mood").trim().take(80),
            shareChannel = json.optString("shareChannel").trim().lowercase(),
            shareText = json.optString("shareText").trim().take(2_000),
            groupId = json.optString("groupId").trim(),
            decisionReason = json.optString("reason").trim().take(240),
            innerLife = json.optJSONObject("innerLife"),
            appraisal = json.optJSONObject("appraisal"),
            curiosity = json.optJSONObject("curiosity"),
        )
    }.getOrNull()

    private fun parseEncounter(raw: String, participantIds: List<String>): GeneratedEncounter = runCatching {
        val clean = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = clean.indexOf('{')
        val end = clean.lastIndexOf('}')
        val json = JSONObject(if (start >= 0 && end > start) clean.substring(start, end + 1) else clean)
        val allowed = participantIds.toSet()
        val array = json.optJSONArray("turns") ?: JSONArray()
        val turns = buildList {
            for (index in 0 until minOf(array.length(), 10)) {
                val item = array.optJSONObject(index) ?: continue
                val speakerId = item.optString("speakerId").trim()
                if (speakerId !in allowed) continue
                val segmentArray = item.optJSONArray("segments") ?: JSONArray()
                val segments = buildList {
                    for (segmentIndex in 0 until minOf(segmentArray.length(), 8)) {
                        val segment = segmentArray.optJSONObject(segmentIndex) ?: continue
                        val text = segment.optString("text").trim().take(900)
                        if (text.isBlank()) continue
                        val type = when (segment.optString("type").trim().lowercase()) {
                            "dialogue" -> MeetingSegmentType.DIALOGUE
                            "action" -> MeetingSegmentType.ACTION
                            else -> continue
                        }
                        add(com.jiacimu.lulu.VoicePerformance.meetingSegment(type, text, segment.optString("speechText")))
                    }
                }
                val reason = item.optString("reason").trim().take(240)
                val appraisal = item.optJSONObject("appraisal")
                val innerLife = item.optJSONObject("innerLife")
                if (segments.isNotEmpty() && reason.isNotBlank()) add(GeneratedTurn(speakerId, segments,
                    innerLife, item.optString("innerThought").trim().take(1_200),
                    appraisal, reason))
            }
        }
        GeneratedEncounter(
            turns = turns,
            summary = json.optString("summary").trim().replace(Regex("\\s+"), " ").take(800),
        )
    }.getOrDefault(GeneratedEncounter(emptyList(), ""))

    private fun locationLabel(code: String): String = when (code) {
        DigitalWorldStore.ARRIVAL -> "世界入口"
        DigitalWorldStore.CLOUD_MEADOW -> "云眠原"
        else -> DigitalWorldPublicPlaces.label(code) ?: if (code.startsWith("home:")) {
            val ownerId = code.removePrefix("home:")
            DigitalWorldStore.state.value.homes[ownerId]?.name
                ?: "${MigratedDomainStores.characters.get(ownerId).displayName}的家"
        } else {
            code
        }
    }

    private data class SoloIncidentReaction(
        val statusText: String,
        val gesture: String,
        val innerThought: String,
        val mood: String,
        val shareChannel: String,
        val shareText: String,
        val groupId: String,
        val decisionReason: String = "",
        val innerLife: JSONObject? = null,
        val appraisal: JSONObject? = null,
        val curiosity: JSONObject? = null,
    )

    private data class GeneratedTurn(
        val speakerId: String,
        val segments: List<MeetingSegment>,
        val innerLife: JSONObject? = null,
        val innerThought: String = "",
        val appraisal: JSONObject? = null,
        val decisionReason: String = "",
    )

    private data class GeneratedEncounter(
        val turns: List<GeneratedTurn>,
        val summary: String,
        val privateReactions: Map<String, List<JSONObject>> = emptyMap(),
        val directedMoment: DigitalWorldLifeTick? = null,
    )
}
