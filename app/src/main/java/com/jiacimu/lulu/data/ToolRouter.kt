package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.system.LuluDeviceToolBridge
import com.jiacimu.lulu.system.LuluScreenAwareness
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** Shared dependency gate for an actual tool outcome, not an accepted request.
 * All scenes must use this before allowing requiresPreviousSuccess steps.
 */
internal object ToolExecutionStatus {
    private val completedStates = setOf(
        "succeeded", "observed", "notification_posted", "popup_requested",
        "verified", "already_at_target", "unchanged", "capped", "at_safe_limit", "active", "stopped",
    )

    fun completed(result: JSONObject): Boolean {
        if (!result.optBoolean("success")) return false
        val status = result.optString("status").trim().lowercase()
        // Most local action executors return only success=true, and ToolRouter
        // durably normalizes that to succeeded. Any *explicit* unknown state
        // is not completion evidence.
        return status.isBlank() || status in completedStates
    }

    /** Expected authorization/review outcomes stay in the durable tool receipt,
     * but are not transport, parser or executor failures for the performance log.
     * Explicit failures and unknown statuses remain operational diagnostics. */
    private val expectedIncompleteStates = setOf(
        "unverified", "waiting_user", "waiting_permission",
        "requested", "requested_unverified", "pending", "denied",
    )

    fun shouldReportPerformanceError(result: JSONObject): Boolean =
        !result.optBoolean("success") &&
            result.optString("status").trim().lowercase() !in expectedIncompleteStates

    /** A missing primary tool is not a failed predecessor. Ordered steps can
     * follow the character's chosen speech/silence without a phantom failure;
     * when a primary tool DID run, only its verified result unlocks dependent steps.
     */
    fun primaryAllowsDependentSteps(primaryTool: String, primaryResult: JSONObject): Boolean =
        primaryTool.isBlank() || completed(primaryResult)

    /** A durable terminal ToolRouter refusal cannot become success when
     * the same immutable request ID is replayed. Unrecorded and pending work
     * still needs recovery and must never be called settled. */
    fun terminalRejection(result: JSONObject, hasDurableReceipt: Boolean): Boolean =
        hasDurableReceipt && !result.optBoolean("success") &&
            result.optString("status").trim().lowercase() in setOf("", "failed", "denied")

    /** Mark an idempotency recovery on the RETURNED value only. Never rewrite
     * the persisted receipt or make a historical effect look newly executed.
     * Its success remains historical truth for same-request crash recovery. */
    fun recoveredReceipt(saved: String, finishedAt: String, requestId: String): String {
        val original = runCatching { JSONObject(saved) }.getOrNull() ?: return saved
        return JSONObject(original.toString())
            .put("replayedHistoricalReceipt", true)
            .put("executedThisInvocation", false)
            .put("originalFinishedAt", finishedAt)
            .put("originalRequestId", requestId)
            .toString()
    }
}

/** The same persisted routing and evidence path is used by foreground, voice and background. */
object ToolRouter {
    private val mutex = KeyedWorkMutex()
    private val requests = KeyedWorkMutex()

    suspend fun execute(context: Context, characterId: String, name: String, args: JSONObject,
        requestId: String = UUID.randomUUID().toString(), userRequested: Boolean = false,
        intentionId: String = "", autonomousLifeTurn: Boolean = false,
        learningApplication: JSONObject? = null, causeEvidenceId: String = "",
        reason: String = "", curiosity: JSONObject? = null,
        motiveId: String = "", concernId: String = "", experienceId: String = "",
        goalReviewMode: Boolean = false,
        expectedPlanDueAt: Instant? = null,
        // A group-notice decision is a one-hop reply, not a fresh invitation
        // to recursively wake every group member again.
        groupNoticeFollowUp: Boolean = false,
        handoffScreenToPerception: Boolean = false,
        proofView: CommitmentProofView? = null,
        unavailableEventIds: Set<String> = emptySet(),
        screenDemand: ScreenDemand? = null): String = requests.withLock("$characterId:$requestId") {
        val locationPermit = LocationReadPermit.capture(context, characterId, name)
        CharacterCuriosityRuntime.initialize(context)
        CharacterInnerLifeStore.initialize(context)
        CharacterLifeFollowThroughStore.initialize(context)
        // A slow read-only website request must not hold up an in-call favorite
        // or another short action. Exact request ids still serialize across tools.
        mutex.withLock("$characterId:" + when (name) {
            "web_search" -> "web"
            "image_search" -> "images"
            "sing_song" -> "music-generation"
            "play_saved_song", "stop_song" -> "music-playback"
            com.jiacimu.lulu.ai.JevDirections.TOOL -> "thought-reference"
            else -> "actions"
        }) {
            fun rejected(message: String, status: String = "failed"): String {
                // Rejection is an executor fact, not a performed action. In the
                // old path it returned only a string: the character's next
                // perception had no durable evidence of denied permissions or
                // invalid tools, so it could repeat the same proposal forever.
                // Keep the original requestId for correlation, but a DISTINCT
                // timeline ID: later authorization must not overwrite this
                // rejection or turn it into an executed action.
                val result = failure(message, status)
                val cause = CharacterActionEvidence.resolve(characterId, causeEvidenceId)
                    ?.takeIf { it.evidenceKind in setOf(EventEvidenceKind.UserStatement,
                        EventEvidenceKind.Observation, EventEvidenceKind.CharacterStatement) ||
                        // A verified search result is a real, role-owned cause
                        // for its subsequent spoken feedback, not a model guess.
                        SearchReceiptFeedback.completedEvidence(it) }
                val evidenceId = "tool-rejected-$characterId-$requestId"
                if (SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId)).isEmpty()) {
                    val receipt = JSONObject().put("characterId", characterId)
                        .put("requestId", requestId).put("tool", name)
                        .put("status", status).put("stage", "rejected")
                        .put("result", result).put("reason", reason.take(220))
                        .put("causeEvidenceId", cause?.id.orEmpty())
                        .put("causeEvidenceRevision", cause?.revision ?: 0L)
                    SharedExperienceTimeline.record(evidenceId, characterId,
                        "工具请求未执行", "执行器", receipt.toString(),
                        source = "tool-router", taskId = requestId,
                        evidenceKind = EventEvidenceKind.ToolResult,
                        triggerExtraction = false)
                    // Reuse the SAME motive/concern/experience projection as
                    // successful ToolRouter receipts. This was a refused
                    // attempt, never a performed action or goal completion.
                    if (SharedExperienceTimeline.eventsByIds(characterId, listOf(evidenceId)).isNotEmpty())
                        projectCausalLinks(characterId, JSONObject()
                            .put("motiveId", motiveId).put("concernId", concernId)
                            .put("experienceId", experienceId),
                            evidenceId, name, false, message)
                }
                return result
            }
            // Reconcile a previously persisted request before applying CURRENT
            // permission/retirement policy. A completed effect is historical
            // fact, not a fresh tool invocation: revoking access must stop new
            // calls without hiding its old result or breaking receipt recovery.
            // An unfinished retry-safe request still needs today's permission.
            val prefs = context.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE)
            val key = "$characterId:$requestId"
            val fingerprint = requestFingerprint(name, args)
            val old = prefs.getString(key, null)?.let(::JSONObject)
            val cap = CapabilityRegistry.find(name)
            if (old != null) {
                // Rejected reuse is an observable fact too. Keep the original
                // completed receipt untouched; a separate rejection timeline
                // event explains why a stale request was not executed.
                // Diagnostic IDs change on retries and must not redefine a
                // previously chosen action. Old persisted fingerprints can
                // contain that field: normalize them without re-executing.
                if (normalizeStoredFingerprint(old.optString("fingerprint")) != fingerprint)
                    return@withLock rejected("同一执行ID的参数发生变化，请重新确认", "waiting_user")
                if (old.optString("motiveId") != motiveId || old.optString("concernId") != concernId ||
                    old.optString("experienceId") != experienceId)
                    return@withLock rejected("同一执行ID的关联事项发生变化，请使用新的行动ID", "waiting_user")
                // The request ID identifies ONE decision and its source, not merely
                // a tool with matching JSON args. A different chat turn or due
                // slot must never inherit a previous person's actual effect.
                // Legacy rows without these fields remain readable as history.
                if (old.has("causeEvidenceId") && old.optString("causeEvidenceId") != causeEvidenceId)
                    return@withLock rejected("同一执行ID的原始依据已变化，请使用新的行动ID", "waiting_user")
                if (old.has("expectedPlanDueAt") &&
                    old.optString("expectedPlanDueAt") != expectedPlanDueAt?.toString().orEmpty())
                    return@withLock rejected("同一执行ID的日程时间版本已变化，请使用新的行动ID", "waiting_user")
                // Keep the original receipt, but never turn a previous grant's data into a fresh read.
                if (locationPermit != null && !locationPermit.accepts(old, requestId)) {
                    if (old.optString("status") == "running")
                        return@withLock rejected(LocationReadPermit.REASON, "denied")
                    return@withLock ToolExecutionStatus.recoveredReceipt(locationPermit.revoked().toString(),
                        old.optString("finishedAt"), requestId)
                }
                // A retry-safe unfinished operation is NOT a completed historical
                // result. Its original evidence must still exist at the version
                // the model saw; otherwise a late retry acts on corrected text.
                if (old.optString("status") == "running" && cap?.retrySafe == true &&
                    old.optString("causeEvidenceId").isNotBlank()) {
                    val original = CharacterActionEvidence.resolve(characterId,
                        old.optString("causeEvidenceId"))
                    if (old.optLong("causeEvidenceRevision", 0L) <= 0L ||
                        original?.revision != old.optLong("causeEvidenceRevision")) {
                        return@withLock rejected("原始依据已编辑或撤回，未继续执行旧请求", "waiting_user")
                    }
                }
                if (old.optString("status") != "running" || cap?.retrySafe != true) {
                    val saved = old.optString("result")
                    val receiptId = "tool-$characterId-$requestId"
                    if (old.optString("status") != "running" && saved.isNotBlank()) {
                        // A crash after effect persistence must not erase the receipt
                        // or cause a repeated side-effect when this request is retried.
                        if (SharedExperienceTimeline.eventsByIds(characterId, listOf(receiptId)).isEmpty()) {
                            SharedExperienceTimeline.record(receiptId, characterId,
                                "实际工具执行", "执行器", old.toString(),
                                triggerExtraction = name !in setOf("self_workshop", "recall_memory"), source = "tool-router", taskId = requestId,
                                evidenceKind = EventEvidenceKind.ToolResult)
                        }
                        val restored = SharedExperienceTimeline.eventsByIds(characterId,
                            listOf(receiptId)).firstOrNull()
                        if (restored != null) {
                            projectReceipt(context, characterId, receiptId, old, intentionId)
                            // A crash can occur after the tool receipt was
                            // persisted but before its wake was queued. Replaying
                            // that SAME request restores only the missing wake;
                            // it never executes the external side effect twice.
                            if (SearchReceiptFeedback.completedEvidence(restored) &&
                                (name != "read_self_preface" || SearchReceiptFeedback.requestsPrivateReply(name, args))) {
                                runCatching {
                                    ProactivePerceptionScheduler.scheduleToolResultPerception(
                                        context, characterId, receiptId)
                                }.onFailure { android.util.Log.w("ToolRouter",
                                    "Restored receipt wake could not be scheduled", it) }
                            }
                        }
                    }
                    return@withLock if (saved.isNotBlank())
                        ToolExecutionStatus.recoveredReceipt(locationPermit?.deliver(saved, receiptId) ?: saved,
                            old.optString("finishedAt"), requestId)
                    else failure("上次执行中断，结果未知；为避免重复动作，需要核实", "waiting_user")
                }
            }
            // Only a genuinely new request (or a retry-safe unfinished one)
            // may reach the executor. Retired, unknown and newly revoked tools
            // never gain execution permission through an old request ID.
            val activeCap = cap ?: return@withLock rejected("未知能力：$name")
            if (activeCap.retired) return@withLock rejected("能力已停用：$name；历史记录保留，但不能再安排或执行")
            val claim = screenDemand?.takeIf { it.matches(characterId, name, args) }
            val requested = userRequested || claim != null
            // The exception is for a single picture, never a phone-control grant.
            val routeRequested = if (name == "phone_ui") userRequested else requested
            if (!CapabilityRegistry.allows(context, characterId, activeCap, routeRequested)) {
                // Do not collapse a durable role grant, a disabled autonomy switch,
                // and a single failed screenshot into an invented "expired permission".
                val reason = when (name) {
                    "capture_screen", "read_screen" ->
                        LuluScreenAwareness.authorizationBlockReason(context, characterId, requested)
                    "look_camera" -> com.jiacimu.lulu.LuluCameraLook.blockReason(context, characterId)
                    else -> null
                }
                return@withLock rejected(
                    reason ?: "此角色尚未获准主动使用 ${activeCap.permission}",
                    "waiting_user")
            }
            if (locationPermit != null && !locationPermit.current())
                return@withLock rejected(LocationReadPermit.REASON, "denied")
            // The same policy applies to primary and ordered side steps.
            GoalFollowUpPolicy.contactBlockReason(
                CharacterLifeStore.state(characterId).optJSONObject("intention"),
                name, autonomousLifeTurn, intentionId, goalReviewMode,
            )?.let { return@withLock rejected(it, "waiting_user") }
            // A future plan does not grant extra permissions; reject the wrong role, time
            // or tool before producing side effects, including Android phone tools.
            val requestedPlanId = args.optString("planId")
            val screenObservation = name == "capture_screen" || name == "read_screen"
            val scheduledPlanId = if (screenObservation && expectedPlanDueAt == null)
                RoleDayScheduleStore.screenObservationPlanId(context, characterId, requestedPlanId, args)
            else requestedPlanId
            val scheduledPlan = if (scheduledPlanId.isNotBlank() &&
                name !in setOf("reschedule_personal_activity", "cancel_personal_activity")) {
                RoleDayScheduleStore.planForExecution(context, characterId, scheduledPlanId, name, args,
                    expectedDueAt = expectedPlanDueAt, previousExecution = old)
                    ?: return@withLock rejected(if (screenObservation)
                        "本次看屏关联的日程不能执行，本次未截图。若只是想确认现在的情况，可在现有授权下单独看一帧（capture_screen，args={}）。" +
                            "若是履行旧约定，请先按原日程核对。"
                    else "这项日程已取消、未到期或所选工具与原计划不符")
            } else null
            if (name == "phone_ui" && args.optString("action").trim().equals("inspect", true)) {
                // Check before reading any controls, not just before the later pixel capture.
                LuluScreenAwareness.authorizationBlockReason(context, characterId, requested)?.let {
                    return@withLock rejected(it, "waiting_user")
                }
            }
            if (claim != null && !claim.consume(context))
                return@withLock rejected("本轮看屏请求已使用、已变更或授权失效，未重新查看", "waiting_user")
            // Only fresh effects may carry the exact grant captured before execution.
            // The same wire format as a rendered gift, including multi-bubble sends.
            val workshopResend = WorkshopResend.matches(name, args)
            val giftText = if (name == "send_private_message") args.optString("text") else ""
            val giftAttempt = giftText.contains("[作品|") && giftText.split(com.jiacimu.lulu.SemanticBubbleSeparator)
                .any { WorkshopHtmlWorks.giftRef(it) != null }
            var workshopDuty = if (giftAttempt || workshopResend || (name == "self_workshop" &&
                    args.optString("op") in setOf("work_create", "work_revise", "work_publish")))
                WorkshopDelivery.select(characterId, args, proofView) else null
            val goalReceiptId = "tool-$characterId-$requestId"
            CharacterLifeStore.markExecuting(characterId, intentionId, goalReceiptId, name)
            val verifiedCause = CharacterActionEvidence.resolve(characterId, causeEvidenceId)
                ?.takeIf { it.evidenceKind in setOf(EventEvidenceKind.UserStatement,
                        EventEvidenceKind.Observation, EventEvidenceKind.CharacterStatement) ||
                        // A verified search result is a real, role-owned cause
                        // for its subsequent spoken feedback, not a model guess.
                        SearchReceiptFeedback.completedEvidence(it) }
            val screenProof = if (handoffScreenToPerception && screenObservation &&
                    !args.optBoolean("sendToChat") && !args.optBoolean("saveToAlbum"))
                PerceptionScreenProof(context.applicationContext, characterId, requestId, name, fingerprint,
                    requested, claim, verifiedCause, scheduledPlanId) else null
            val execution = JSONObject().put("characterId", characterId).put("requestId", requestId)
                .put("tool", name).put("fingerprint", fingerprint).put("status", "running")
                .put("planId", scheduledPlanId).put("startedAt", Instant.now().toString())
                .put("intentionId", intentionId).put("learningApplication", learningApplication)
                .put("motiveId", motiveId).put("concernId", concernId).put("experienceId", experienceId)
                .put("causeEvidenceId", verifiedCause?.id.orEmpty())
                .put("causeEvidenceRevision", verifiedCause?.revision ?: 0L)
                .put("expectedPlanDueAt", expectedPlanDueAt?.toString().orEmpty())
                .put("reason", reason)
                .put("curiosity", curiosity?.let { JSONObject(it.toString()).apply {
                    if (optString("sourceEvidenceId").isBlank()) put("sourceEvidenceId", causeEvidenceId)
                } })
            if (scheduledPlan != null) RoleDayScheduleStore.stampOccurrence(execution, scheduledPlan)
            if (locationPermit != null) execution.put(LocationReadPermit.VERSION, locationPermit.version)
            CharacterInnerLifeStore.beginActivityExpectation(characterId, goalReceiptId, name,
                args.optJSONObject("expectation"))
            check(prefs.edit().putString(key, execution.toString()).commit())
            // A step's curiosity is chosen BEFORE execution. Its status cannot
            // be a post-result verdict: a model may include "satisfied" or
            // "dropped" in the proposed tool metadata, but neither implies
            // that the question was answered, shared, or abandoned. Preserve
            // the original authored metadata on the durable request; register
            // only an open inquiry until a later verified role decision.
            CharacterExplorationContinuity.remember(context, characterId,
                execution.optJSONObject("curiosity")?.let { pending ->
                    JSONObject(pending.toString()).put("status", "exploring")
                }, null,
                listOf(execution.optString("causeEvidenceId")).filter(String::isNotBlank))
            // Once accepted, complete and persist the actual effect even if speech is interrupted.
            withContext(NonCancellable) {
                val result = runCatching {
                    if (name == "cloud_task") {
                        val job = CloudTaskBridge.submit(characterId, args.getString("kind"),
                            JSONObject().put("request", args.optString("request")).put("sources", args.optJSONArray("sources") ?: org.json.JSONArray()).put("notes", args.optString("notes")), requestId)
                        JSONObject().put("success", true).put("status", "pending").put("requestId", job.getString("requestId"))
                            .put("summary", "已保存云端任务请求，尚未生成文件").toString()
                    } else if (name == "sing_song" || name == "play_saved_song") {
                        val sendCap = CapabilityRegistry.find("send_private_message")
                        val blocked = when {
                            sendCap == null || !CapabilityRegistry.allows(context, characterId, sendCap, userRequested) ->
                                "本角色暂不能发送私聊"
                            else -> GoalFollowUpPolicy.contactBlockReason(
                                CharacterLifeStore.state(characterId).optJSONObject("intention"),
                                "send_private_message", autonomousLifeTurn, intentionId, goalReviewMode)
                        }
                        check(blocked == null) { blocked.orEmpty() }
                        val song = if (name == "sing_song") {
                            // Persist the billed audio before attempting durable chat delivery.
                            com.jiacimu.lulu.ElevenLabsMusic.generate(context, characterId,
                                args.optString("prompt").trim(), args.optInt("durationSeconds", 30))
                        } else {
                            val saved = com.jiacimu.lulu.ElevenLabsMusic.latestSong(context, characterId)
                                ?: error("本角色没有已生成的歌曲；不会自动重新付费生成")
                            if (com.jiacimu.lulu.ElevenLabsRoleSongPipeline.enabled(context) && !saved.usedRoleVoice)
                                error("已保存的歌曲还不是角色原声；请到语音设置中只重试换声")
                            saved
                        }
                        val delivery = runCatching {
                            check(CapabilityRegistry.allows(context, characterId, requireNotNull(sendCap), userRequested))
                            val currentBlock = GoalFollowUpPolicy.contactBlockReason(
                                CharacterLifeStore.state(characterId).optJSONObject("intention"),
                                "send_private_message", autonomousLifeTurn, intentionId, goalReviewMode)
                            check(currentBlock == null) { currentBlock.orEmpty() }
                            CompanionActionRuntime.sendSavedSong(characterId, song.file.name)
                        }
                            .getOrNull()
                        val delivered = delivery?.success == true
                        JSONObject().put("success", delivered).put("status", if (delivered) "succeeded" else "failed")
                            .put("model", song.model).put("songId", song.songId).put("fileName", song.file.name)
                            .put("usedFinetune", song.usedFinetune).put("usedRoleVoice", song.usedRoleVoice)
                            .put("playbackStarted", false).put("sentToChat", delivered)
                            .put("conversationId", delivery?.conversationId.orEmpty())
                            .put("deliveredMessageIds", org.json.JSONArray(delivery?.deliveredMessageIds.orEmpty()))
                            .put("summary", if (delivered) {
                                if (song.usedRoleVoice) "原创歌曲已换成角色音色并作为点播卡片发到私聊，未播放，实际声音相似度需试听"
                                else "点播卡片已发到私聊，未播放；音频来自音乐生成模型"
                            } else "歌曲音频已保存，但卡片未送达；可发送已保存的歌曲，无需重新生成")
                            .toString()
                    } else if (name == "stop_song") {
                        com.jiacimu.lulu.ElevenLabsMusic.stop()
                        JSONObject().put("success", true).put("status", "succeeded")
                            .put("summary", "已向本机播放器发出停止歌曲指令").toString()
                    } else if (name == com.jiacimu.lulu.ai.JevDirections.TOOL) {
                        com.jiacimu.lulu.ai.JevDirections.evaluate(context, characterId, args)
                    } else if (name == "set_self_avatar") {
                        withContext(kotlinx.coroutines.Dispatchers.IO) {
                            RoleAvatarActions.change(context, characterId, args)
                        }.toString()
                    } else if (name == "inspect_profile_avatars") {
                        RoleAvatarActions.inspect(context, characterId, args).toString()
                    } else if (name == "save_photo") {
                        val saved = withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val messageId = args.optString("messageId").trim()
                            val searchId = args.optString("searchId").trim()
                            when {
                                messageId.isNotBlank() && searchId.isBlank() ->
                                    com.jiacimu.lulu.RolePhotoAlbumStore.saveChatMessage(context, characterId, messageId)
                                searchId.isNotBlank() && messageId.isBlank() ->
                                    com.jiacimu.lulu.RolePhotoAlbumStore.saveSearchResult(
                                        context, characterId, searchId, args.optInt("index", -1))
                                else -> error("请选择本角色实际收到的 messageId 或自己搜到的 searchId+index")
                            }
                        }
                        JSONObject().put("success", true).put("status", "succeeded")
                            .put("photoId", saved.id).put("summary",
                                "照片已真正保存到本角色手机相册（${saved.source}），可在查手机→相册查看")
                            .toString()
                    } else if (name == "gig_work") {
                        // Role-owned local opportunity log. Actual browsing, client contact,
                        // delivery and money movements never happen in this executor.
                        GigWorkLedger.execute(context, characterId, args).toString()
                    } else if (workshopResend) {
                        CharacterLifeStore.initialize(context)
                        WorkshopResend.deliver(characterId, args, verifiedCause, autonomousLifeTurn) {
                            CapabilityRegistry.find("send_private_message")?.let {
                                CapabilityRegistry.allows(context, characterId, it, userRequested)
                            } == true && GoalFollowUpPolicy.contactBlockReason(
                                CharacterLifeStore.state(characterId).optJSONObject("intention"),
                                "send_private_message", autonomousLifeTurn, intentionId, goalReviewMode,
                            ) == null
                        }.toString()
                    } else if (name == "self_workshop") {
                        CharacterLifeStore.initialize(context)
                        val work = CharacterLifeStore.executeWorkshop(characterId, args)
                        if (workshopDuty != null && args.opt("op") == "work_create") {
                            workshopDuty = runCatching { WorkshopDelivery.created(workshopDuty, work) }.getOrNull()
                        }
                        if (args.optString("op") in setOf("work_list", "work_read")) {
                            WorkshopHtmlWorks.addDeliveryFacts(work, WorkshopHtmlWorks.deliveredForRole(characterId))
                        }
                        val publishing = args.optString("op") == "work_publish" ||
                            (args.optString("op") in setOf("work_create", "work_revise") && args.opt("publish") == true)
                        if (publishing && work.optBoolean("success")) {
                            val card = work.optString("chatCard")
                            val ref = WorkshopHtmlWorks.giftRef(card)
                            val sendCap = CapabilityRegistry.find("send_private_message")
                            val blocked = when {
                                ref == null -> "缺少有效作品卡片"
                                sendCap == null || !CapabilityRegistry.allows(context, characterId, sendCap, userRequested) ->
                                    "本角色暂不能发送私聊"
                                else -> GoalFollowUpPolicy.contactBlockReason(
                                    CharacterLifeStore.state(characterId).optJSONObject("intention"),
                                    "send_private_message", autonomousLifeTurn, intentionId, goalReviewMode)
                            }
                            val previouslyDelivered = ref != null && MigratedDomainStores.chat.conversations.value
                                .filter { it.characterId == characterId && it.groupChat == null &&
                                    it.parentConversationId == null && !it.id.endsWith("-study-focus") }
                                .any { room -> ref in WorkshopHtmlWorks.deliveredCards(characterId,
                                    MigratedDomainStores.chat.messages(room.id).value) }
                            if (previouslyDelivered) {
                                work.put("deliveryStatus", "delivered").put("summary", "作品已发布；同版本卡片此前已真实送达，是否打开未知")
                            } else if (blocked != null) {
                                work.put("deliveryStatus", "not_delivered").put("deliveryReason", blocked)
                                    .put("summary", "作品已发布但卡片尚未送达：$blocked")
                            } else {
                                val delivery = CompanionActionRuntime.execute(context, characterId,
                                    "send_private_message", JSONObject().put("text", card),
                                    selfInitiatedLifeTurn = autonomousLifeTurn && !userRequested)
                                val actualCard = ref != null && !delivery.conversationId.isNullOrBlank() &&
                                    ref in WorkshopHtmlWorks.deliveredCards(characterId,
                                        MigratedDomainStores.chat.messages(delivery.conversationId).value)
                                work.put("deliveryStatus", if (actualCard) "delivered" else "not_delivered")
                                    .put("summary", if (actualCard) "作品已发布，卡片已真实送达私聊；用户是否打开未知"
                                        else "作品已发布但卡片尚未送达：${if (delivery.success) "没找到真实入库卡片" else delivery.summary}")
                                if (delivery.deliveredMessageIds.isNotEmpty()) {
                                    work.put("conversationId", delivery.conversationId.orEmpty())
                                        .put("deliveredMessageIds", org.json.JSONArray(delivery.deliveredMessageIds))
                                }
                            }
                        }
                        if (!publishing && args.optString("op") in setOf("work_create", "work_revise")) {
                            WorkshopHtmlWorks.addDeliveryFacts(work, WorkshopHtmlWorks.deliveredForRole(characterId))
                        }
                        work.toString()
                    } else if (name == "recall_memory") {
                        CharacterLifeStore.initialize(context)
                        CharacterLifeStore.executeRecallMemory(characterId, args).toString()
                    } else if (name == "write_phone_memo") {
                        CharacterLifeStore.executePhoneMemo(characterId, args).toString()
                    } else if (name == "capture_screen" || name == "read_screen") {
                        // One real-pixel screen observation for BOTH tool names:
                        // old read_screen requests must not return accessibility
                        // text alone or claim to have visually seen a page.
                        LuluScreenAwareness.capture(context, requested, characterId, requestId,
                            screenDemand = claim,
                            saveToAlbum = args.optBoolean("saveToAlbum", false),
                            handoffToRole = args.optBoolean("_handoffToRole", false),
                            sendToChat = args.optBoolean("sendToChat", false),
                            chatCaption = args.optString("caption"),
                             handoffToPerception = handoffScreenToPerception)
                    } else if (name == "phone_ui" &&
                        args.optString("action").trim().lowercase() == "inspect") {
                        // A role asked to INSPECT the real display: give it pixels,
                        // not only a successful accessibility-text/control dump.
                        // Preserve the current controls as optional action hints.
                        val ui = JSONObject(LuluDeviceToolBridge.executeRegistered(
                            context, characterId, name, args, requestId))
                        if (!ui.optBoolean("success")) ui.toString()
                        else {
                            val visual = JSONObject(LuluScreenAwareness.capture(
                                context, requested, characterId, requestId,
                                screenDemand = claim, handoffToRole = args.optBoolean("_handoffToRole", false)))
                            visual.put("mode", "foreground_accessibility")
                            if (visual.optBoolean("success"))
                                visual.put("controls", ui.optJSONArray("controls") ?: org.json.JSONArray())
                            visual.toString()
                        }
                    } else if (name == "read_today_expenses") {
                        val today = java.time.LocalDate.now()
                        val expenses = com.jiacimu.lulu.LedgerStore(context).load().entries.filter {
                            it.date == today && it.kind == com.jiacimu.lulu.LedgerKind.Expense
                        }
                        JSONObject().put("success", true).put("date", today.toString())
                            .put("expenseCents", expenses.sumOf { it.cents })
                            .put("expenseYuan", java.math.BigDecimal.valueOf(expenses.sumOf { it.cents }, 2).toPlainString())
                            .put("count", expenses.size).put("currency", "CNY")
                            .put("note", "仅小账本今日已记录支出，不代表全部真实消费；不含游戏币、转账和期初余额").toString()
                    } else if (name == "read_self_todo") {
                        com.jiacimu.lulu.SelfTodoRoleRead.execute(context, args).toString()
                    } else if (name == "manage_self_todo") {
                        com.jiacimu.lulu.SelfTodoRoleManage.execute(context, args).toString()
                    } else if (name == "mcp_tool") {
                        LuluExternalMcp.executeCustom(context, args, userRequested).toString()
                    } else if (name == "evolve_behavior_policy") {
                        CharacterBehaviorPolicyStore.evolve(context, characterId, args).toString()
                    } else if (name == "read_self_preface") {
                        com.jiacimu.lulu.SelfPrefaceRoleRead.execute(context, args).toString()
                    } else if (name == "write_desktop_widget_note" ||
                        name == "decorate_desktop_widget") {
                        com.jiacimu.lulu.LuluWidgetRoleActions.execute(
                            context, characterId, name, args).toString()
                    } else if (name == "strict_supervision") {
                        com.jiacimu.lulu.system.LuluStrictMode.command(context, characterId, args, reason)
                    } else if (name == "look_camera") {
                        com.jiacimu.lulu.LuluCameraLook.request(context, characterId, args.optString("lens", "front"),
                            args.optString("mode", "look"), args.optString("caption"))
                    } else if (name == "start_study_watch") {
                        com.jiacimu.lulu.system.LuluStudyWatch.request(
                            context, characterId, args.optInt("minutes", 0), args.optString("studyWatchNextAt"))
                    } else if (name == "stop_study_watch") {
                        val watch = com.jiacimu.lulu.system.LuluStudyWatch
                        val stopped = watch.active(context, characterId) != null &&
                            watch.stop(context, reason = "该角色结束了学习监督")
                        JSONObject().put("success", stopped)
                            .put("summary", if (stopped) "已停止这轮专注中的屏幕查看"
                                else "该角色没有正在进行的专注屏幕查看")
                            .toString()
                    } else if (name == "schedule_commitment_review") {
                        CommitmentTaskStore.initialize(context)
                        com.jiacimu.lulu.system.LuluAlarmSystem.initialize(context)
                        val at = runCatching { Instant.parse(args.optString("at")) }.getOrNull()
                        val outcome = scheduleCommitmentReview(characterId, CommitmentTaskDraft(
                            action = "review", goal = "", targetTaskId = args.optString("taskId"),
                            dueAt = at, verificationReason = args.optString("reason")), proofView = proofView)
                        JSONObject().put("success", outcome.appliedTaskId != null)
                            .put("status", if (outcome.appliedTaskId != null) "succeeded" else "failed")
                            .put("summary", outcome.note).toString()
                    } else if (name == "verify_commitment") {
                        CommitmentTaskStore.initialize(context)
                        val taskId = args.optString("taskId").trim()
                        val task = CommitmentTaskStore.active(characterId).firstOrNull { it.id == taskId }
                        if (task == null) {
                            failure("当前角色没有这条可结案的有效约定，未修改任何任务")
                        } else {
                            val ids = args.optJSONArray("completionEvidenceIds")?.let { array ->
                                (0 until array.length()).mapNotNull { i ->
                                    array.optString(i).trim().takeIf(String::isNotBlank)
                                }
                            }.orEmpty()
                            val why = args.optString("verificationReason")
                            val at = args.optString("dueAt").trim()
                            val due = at.takeIf { it.isNotEmpty() }?.let { runCatching { Instant.parse(it) }.getOrNull() }
                            val proof = if (at.isNotEmpty() && due == null)
                                CommitmentOutcomeVerification.Result(false, "无法核对原轮次的时间")
                            else CommitmentOutcomeVerification.settle(task, ids, why, proofView, due, unavailableEventIds)
                            if (!proof.accepted) {
                                JSONObject().put("success", false)
                                    .put("status", "unverified")
                                    .put("taskId", task.id)
                                    .put("summary", "尚未达到可核实的结案条件：${proof.reason}；任务保持未完成，可继续求证或复查")
                                    .toString()
                            } else {
                                if (task.repeat == "daily") {
                                    // Tonight's confirmed outcome should restore tomorrow's daily clock.
                                    CommitmentTaskStore.advanceDailyAfterAttempt(
                                        context, task.id, task.executionToken)
                                }
                                JSONObject().put("success", true)
                                    .put("taskId", task.id)
                                    .put("evidenceIds", org.json.JSONArray(proof.evidenceIds))
                                    .put("summary", "核验通过，目标已结案")
                                    .toString()
                            }
                        }
                    } else if (name == "retire_development_record") {
                        CharacterDevelopmentStore.initialize(context)
                        val id = args.optString("developmentId").trim()
                        val version = args.optInt("version", -1)
                        val explanation = args.optString("reason").trim()
                        if (id.isBlank() || version < 1 || explanation.isBlank()) {
                            failure("整理成长认识需要原记录ID、当前version和本人决定放下的理由")
                        } else {
                            val retired = CharacterDevelopmentStore.retireSelfAssessment(
                                characterId, id, version)
                            JSONObject().put("success", retired)
                                .put("status", if (retired) "succeeded" else "failed")
                                .put("developmentId", id)
                                .put("summary", if (retired)
                                    "这条个人成长认识已退出当前有效倾向，原记录和依据保留；理由：${explanation.take(200)}"
                                else "未找到本角色当前版本的可归档成长倾向；主人亲口事实或偏好不可通过此工具撤销")
                                .toString()
                        }
                    } else if (name == "summon_lulu") {
                        LuluScreenAwareness.summon(context, characterId)
                    } else if (activeCap.domain == "phone") {
                        LuluDeviceToolBridge.executeRegistered(context, characterId, name, args, requestId, locationPermit)
                    } else CompanionActionRuntime.executeBound(context, characterId, name, args,
                        planExecution = if (scheduledPlan != null) execution else null,
                        selfInitiatedLifeTurn = autonomousLifeTurn && !requested,
                        requestPeerReview = !groupNoticeFollowUp && verifiedCause?.source != "resident-social-decision",
                        unavailableEventIds = unavailableEventIds).asJson()
                }.getOrElse { failure(it.message.orEmpty()) }
                var parsed = runCatching { JSONObject(result) }.getOrElse {
                    JSONObject().put("success", false).put("error", result.take(400))
                }
                if (!parsed.optBoolean("success") &&
                    parsed.optString("error").isBlank() && parsed.optString("summary").isBlank()) {
                    parsed.put("error", failureDetail(name, parsed))
                }
                val receiptId = "tool-$characterId-$requestId"
                // Prefer the actual outbound message/post. All other operations use
                // the authoritative tool receipt rather than a model description.
                if (parsed.optString("evidenceId").isBlank()) parsed.put("evidenceId", receiptId)
                val privateBrowseObserved = name == "background_phone" && !userRequested &&
                    com.jiacimu.lulu.system.LuluBackgroundPhoneArgumentPolicy.verifiedPrivateBrowseLaunch(args, parsed)
                if (privateBrowseObserved) execution.put("privateBrowseObserved", true)
                // Attribution failure cannot undo a real card or turn it into a retry.
                if (giftAttempt) execution.put("workshopCardAttempt", true)
                if (workshopDuty != null) runCatching { WorkshopDelivery.stamp(workshopDuty, execution, parsed) }
                var confirmedResult = parsed.toString()
                val durableResult = if (name == "self_workshop" && args.optString("op") in setOf("memory_search","memory_read")) {
                    JSONObject(confirmedResult).apply {
                        if (parsed.optBoolean("success")) put("memoryRefs",
                            PersonalMemoryRecall.memoryReceiptRefs(characterId,parsed,args.optString("op")))
                        val page = parsed.optJSONObject("sourcePage")
                        if (page != null) put("sourceRef", JSONObject()
                            .put("eventId", page.getString("eventId"))
                            .put("revision", page.getLong("revision"))
                            .put("offset", page.getInt("offset")))
                        remove("content"); remove("memories"); remove("whenToRead"); remove("recallContext")
                        remove("rawSources"); remove("sourcePage"); remove("memoryRevision")
                        if (parsed.optBoolean("success")) put("summary","记忆查询已执行；正文按原来源版本在感知时重新核实")
                    }.toString()
                } else if (name == "recall_memory") {
                    JSONObject(confirmedResult).apply {
                        if (parsed.optBoolean("success")) {
                            val (memRefs, evRefs) = PersonalMemoryRecall.recallReceiptRefs(characterId, parsed)
                            put("memoryRefs", memRefs)
                            put("eventRefs", evRefs)
                        }
                        remove("content"); remove("memories"); remove("linkedMemories"); remove("rawEvents")
                        if (parsed.optBoolean("success")) put("summary",
                            parsed.optString("summary").ifBlank { "已主动翻看本人记忆；正文按原来源版本在感知时重新核实" })
                    }.toString()
                } else if (name == "self_workshop" && args.optString("op") == "work_read") {
                    JSONObject(confirmedResult).apply { remove("html") }.toString()
                } else confirmedResult
                fun persist(outcome: JSONObject, body: String) {
                    execution.put("status", outcome.optString("status").ifBlank { if (outcome.optBoolean("success")) "succeeded" else "failed" })
                        .put("result", body).put("finishedAt", Instant.now().toString())
                    check(prefs.edit().putString(key, execution.toString()).commit())
                }
                if (locationPermit == null) persist(parsed, durableResult) else {
                    parsed = locationPermit.publish(parsed, receiptId) { persist(it, it.toString()) }
                    confirmedResult = parsed.toString()
                }
                // An evidence gate saying "not yet proven" is an expected
                // domain outcome, not an API/parser/device failure. Still
                // persist its full receipt so the same role can reconsider.
                if (ToolExecutionStatus.shouldReportPerformanceError(parsed)) {
                    com.jiacimu.lulu.LuluRepositories.performance.recordError(
                        source = "角色行动",
                        title = "${MigratedDomainStores.characters.get(characterId).displayName} · $name",
                        message = "角色ID=$characterId；执行ID=$requestId\n" +
                            failureDetail(name, parsed) +
                            parsed.optString("errorCode").takeIf { it.isNotBlank() }?.let { "；代码=$it" }.orEmpty(),
                    )
                }
                // DigitalWorldStore already wrote the authoritative native
                // evidence before ToolRouter recorded this wrapper. Enrich only
                // its empty task association so both immutable witnesses
                // belong to ONE complete memory experience. Do not rewrite its
                // original words/time or create a second world fact.
                if (name == "digital_world_action" && parsed.optBoolean("success")) {
                    val nativeId = parsed.optString("evidenceId").takeIf { id ->
                        id.startsWith("world-fact-") || id.startsWith("world-observe-")
                    }
                    nativeId?.let { id ->
                        val native = SharedExperienceTimeline.eventsByIds(characterId, listOf(id))
                            .firstOrNull()?.takeIf { original ->
                                original.channel == "数字世界" &&
                                    original.source in setOf("legacy", "digital-world") &&
                                    original.taskId.isBlank()
                            }
                        if (native != null) {
                            SharedExperienceTimeline.record(
                                eventId = native.id,
                                characterId = characterId,
                                channel = native.channel,
                                speaker = native.speaker,
                                content = native.content,
                                occurredAt = native.occurredAt,
                                triggerExtraction = false,
                                sessionId = native.sessionId,
                                source = native.source,
                                evidenceKind = native.evidenceKind,
                                taskId = requestId,
                                expectedRevision = native.revision,
                            )
                        }
                    }
                }
                SharedExperienceTimeline.record("tool-$characterId-$requestId", characterId, "实际工具执行", "执行器",
                    execution.toString(), source = "tool-router", taskId = requestId,
                    sessionId = if (name == "send_group_message") parsed.optString("conversationId") else "",
                    evidenceKind = EventEvidenceKind.ToolResult,
                    // Failures must inform the next perception, not increase
                    // the gauge for pleasant/share-worthy lived experiences.
                    triggerExtraction = parsed.optBoolean("success") && name !in setOf("self_workshop", "recall_memory"))
                screenProof?.seal(execution, parsed)
                projectReceipt(context, characterId, receiptId, execution, intentionId)
                // Group delivery is an actual persisted event, not a character
                // saying it happened. Give peers a bounded independent choice
                // only from the initiating send, never from its own follow-up.
                // Foreground director-generated turns already own their room
                // round and must not start a second background response round.
                if (name == "send_group_message" &&
                    ToolExecutionStatus.completed(parsed) &&
                    !groupNoticeFollowUp && !requestId.startsWith("group-")) {
                    val deliveredIds = parsed.optJSONArray("deliveredMessageIds")
                    val lastMessageId = if (deliveredIds != null && deliveredIds.length() > 0)
                        deliveredIds.optString(deliveredIds.length() - 1) else
                        parsed.optString("evidenceId").takeUnless { it == receiptId }.orEmpty()
                    if (lastMessageId.isNotBlank()) runCatching {
                        ProactivePerceptionScheduler.scheduleGroupMessageReview(context,
                            characterId, parsed.optString("conversationId"), lastMessageId)
                    }.onFailure { android.util.Log.w("ToolRouter",
                        "Could not enqueue group peers; delivered message remains saved", it) }
                }
                // Central receipt-to-perception handoff. All scenes and all initiators use
                // this exact persisted tool event and the ordinary character decision loop.
                // Pending permissions are not returned knowledge; failures are still useful.
                // A routine checklist review already had the fresh snapshot
                // in its decision. Keep its actual read receipt without asking
                // the model a second time to report a private check.
                val quietTodoReview = name == "read_self_todo" && scheduledPlanId.isNotBlank() &&
                    !SearchReceiptFeedback.requestsPrivateReply(args)
                val privatePrefaceRead = name == "read_self_preface" &&
                    !SearchReceiptFeedback.requestsPrivateReply(name, args)
                val criticalActionFailed = !workshopResend && !parsed.optBoolean("success") &&
                    name in SearchReceiptFeedback.criticalActionFailureTools
                if ((!quietTodoReview && !privatePrefaceRead && name in SearchReceiptFeedback.resultTools &&
                    SharedExperienceTimeline.eventsByIds(characterId, listOf(receiptId))
                        .any(SearchReceiptFeedback::completedEvidence)) || criticalActionFailed) {
                    runCatching {
                        ProactivePerceptionScheduler.scheduleToolResultPerception(
                            context, characterId, receiptId)
                    }.onFailure { android.util.Log.w("ToolRouter",
                        "Could not enqueue result perception; receipt remains durable", it) }
                }
                // A verified completed experience (not a pending request or a
                // replayed request ID) can ease digital monotony once.
                if (parsed.optBoolean("success") &&
                    execution.optString("status") !in setOf("pending", "waiting_user", "requested", "running") &&
                    (privateBrowseObserved || name in setOf("web_search", "image_search",
                        "read_book", "play_solo_game"))) {
                    runCatching { EmbodiedBodyRuntime.onExplorationReceipt(characterId) }
                }
                val outcome = parsed
                // A delivered chat bubble does not automatically buy another five-minute
                // online lease. Only the character's next expiry decision can do that.
                val chatDelivery = workshopResend ||
                    (name in setOf("capture_screen", "read_screen", "sing_song", "play_saved_song") && outcome.optBoolean("sentToChat")) ||
                    name in setOf("send_private_message", "send_group_message",
                        "send_private_sticker", "send_group_sticker")
                // An autonomous tool that finished while the role explicitly
                // chose offline cannot implicitly wake it for another five minutes.
                // During a real online window, activities may still refresh it.
                if (outcome.optBoolean("success") && !chatDelivery) {
                    if (characterId.startsWith("resident:"))
                        CompanionOnlineStore.renewResidentWindow(context, characterId, Instant.now())
                    else if (CompanionOnlineStore.isOnline(characterId))
                        CompanionOnlineStore.recordActivity(characterId)
                }
                locationPermit?.deliver(confirmedResult, receiptId) ?: confirmedResult
            }
        }
    }

    /** Both first execution and crash recovery project the SAME frozen receipt.
     * Permissions pending are not outcomes. Recovery never repeats the real tool effect. */
    private fun projectReceipt(context: Context, characterId: String, receiptId: String,
        execution: JSONObject, legacyIntentionId: String) {
        val event = CharacterActionEvidence.resolve(characterId, receiptId) ?: return
        val receipt = CharacterExperienceLearning.receipt(event) ?: return
        val result = runCatching { JSONObject(execution.optString("result")) }.getOrNull() ?: return
        val finishedAt = runCatching { Instant.parse(execution.optString("finishedAt")) }
            .getOrDefault(event.occurredAt)
        fun project(label: String, block: () -> Unit) {
            runCatching(block).onFailure { android.util.Log.w("CharacterReceipt", "$label projection failed", it) }
        }
        project("Learning and causal links") { projectLearning(characterId, receiptId, execution) }
        project("Activity expectation") {
            CharacterInnerLifeStore.resolveActivityExpectation(characterId, receiptId,
                result.optString("evidenceId").ifBlank { receiptId }, receipt.success, receipt.summary)
        }
        project("Legacy goal") {
            CharacterLifeStore.recordLinkedOutcome(characterId,
                execution.optString("intentionId").ifBlank { legacyIntentionId }, receiptId,
                receipt.tool, receipt.success, receipt.summary)
        }
        val planId = execution.optString("planId")
        if (receipt.success && planId.isNotBlank()) project("Personal schedule") {
            val args = JSONObject(execution.optString("fingerprint").substringAfter(':'))
            RoleDayScheduleStore.completeFromReceipt(context, characterId, planId, receipt.tool,
                result.optString("evidenceId").ifBlank { receiptId }, receipt.summary, finishedAt, args, execution)
        }
        project("Development follow-through") { CharacterDevelopmentRuntime.request(characterId) }
    }

    private fun projectLearning(characterId: String, receiptId: String, execution: JSONObject) {
        val event = CharacterActionEvidence.resolve(characterId, receiptId) ?: return
        val receipt = CharacterExperienceLearning.receipt(event) ?: return
        val result = runCatching { JSONObject(execution.optString("result")) }.getOrNull() ?: return
        val outboundAction = when (receipt.tool) {
            "send_private_message", "send_group_message" -> "message"
            "publish_moment" -> "moment"
            "write_journal" -> "journal"
            else -> receipt.tool
        }
        val native = CharacterActionEvidence.resolve(characterId, result.optString("evidenceId"))
            ?.takeIf { CharacterActionEvidence.supports(it, outboundAction) }
        projectCausalLinks(characterId, execution, native?.id ?: receiptId,
            if (native != null) outboundAction else receipt.tool, receipt.success, receipt.summary)
        CharacterLearningLedger.recordApplication(characterId, execution.optJSONObject("learningApplication"),
            native?.id ?: receiptId, if (native != null) outboundAction else receipt.tool,
            receipt.success, receipt.summary)
        execution.optJSONObject("curiosity")?.let { inquiry ->
            // This metadata was authored BEFORE the result was available. It
            // cannot claim that the answer is already satisfactory afterwards.
            if (receipt.success) CharacterCuriosityRuntime.recordOutcome(characterId,
                JSONObject(inquiry.toString()).put("status", "exploring"), receipt.tool,
                true, receipt.summary, native?.id ?: receiptId)
            else CharacterCuriosityRuntime.recordFailure(characterId, inquiry, receipt.tool, receipt.summary)
        }
    }

    /** Permission acceptance is not the screenshot. Apply only the later real observation. */
    internal fun projectDeferredScreenLearning(characterId: String, requestId: String, observationId: String) {
        val original = CharacterActionEvidence.resolve(characterId, "tool-$characterId-$requestId") ?: return
        val execution = runCatching { JSONObject(original.content) }.getOrNull() ?: return
        val observed = CharacterActionEvidence.resolve(characterId, observationId) ?: return
        val receipt = CharacterExperienceLearning.receipt(observed) ?: return
        if (receipt.requestEvidenceId != original.id) return
        CharacterInnerLifeStore.resolveActivityExpectation(characterId, original.id, observed.id,
            receipt.success, receipt.summary)
        projectCausalLinks(characterId, execution, observed.id, "capture_screen", receipt.success, receipt.summary)
        CharacterLearningLedger.recordApplication(characterId, execution.optJSONObject("learningApplication"),
            observed.id, "capture_screen", receipt.success, receipt.summary)
        execution.optJSONObject("curiosity")?.let { inquiry ->
            if (receipt.success) CharacterCuriosityRuntime.recordOutcome(characterId,
                JSONObject(inquiry.toString()).put("status", "exploring"), "capture_screen",
                true, receipt.summary, observed.id)
            else CharacterCuriosityRuntime.recordFailure(characterId, inquiry, "capture_screen", receipt.summary)
        }
        CharacterDevelopmentRuntime.request(characterId)
    }

    /** Frozen per-step metadata follows only that step's real receipt, including replay recovery. */
    private fun projectCausalLinks(role: String, execution: JSONObject, receiptId: String,
                                  action: String, success: Boolean, summary: String) {
        CharacterInnerLifeStore.recordActionResult(role, execution.optString("motiveId"),
            receiptId, action, success, summary)
        CharacterInnerLifeStore.recordConcernOutcome(role, execution.optString("concernId"),
            receiptId, action, success, summary)
        CharacterLifeFollowThroughStore.recordAction(role, execution.optString("experienceId"),
            action, success, summary, receiptId)
    }

    /** Human-readable diagnostics even when native tools return status/verification only. */
    internal fun failureDetail(name: String, result: JSONObject): String {
        val available = listOf("error", "summary", "verification", "message",
            "detail", "reason", "errorCode", "windowDiagnostic").firstNotNullOfOrNull { key ->
            result.optString(key).takeIf { it.isNotBlank() }
        }
        // A bare status=failed is not a diagnosis. It used to be copied
        // verbatim into the performance error log, masking the Android/ADB
        // failure underneath consecutive background_phone attempts.
        val stage = result.optString("diagnosticStage").takeIf { it.isNotBlank() }
        val detail = available ?: "工具${name}执行未成功，执行器没有提供具体异常"
        return listOfNotNull(stage?.let { "阶段=$it" }, detail).joinToString("；").take(250)
    }

    private fun failure(message: String, status: String = "failed"): String = JSONObject().put("success", false).put("status", status).put("error", message).toString()

    /** Only business parameters identify an effect; _turnTraceId is local telemetry. */
    internal fun requestFingerprint(name: String, args: JSONObject): String =
        "$name:${canonical(JSONObject(args.toString()).apply {
            remove("_turnTraceId")
            // A transient semantic reference is not the effect. Keep receipt replay idempotent.
            if (name == "capture_screen" || name == "read_screen" || name == "phone_ui") remove("screenRequest")
            if (name == "self_workshop" && optString("op") in setOf("work_create","work_revise") && has("html")) {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(optString("html").toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                remove("html")
                put("workHtmlSha256",digest)
            }
            if (name == "self_workshop" && optString("op") in setOf("work_create","work_revise") && has("text")) {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(optString("text").toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                remove("text")
                put("workTextSha256",digest)
            }
        })}"

    /** Read old durable rows that included the pre-fix trace, without mutating history. */
    private fun normalizeStoredFingerprint(stored: String): String {
        val action = stored.substringBefore(':')
        if (action == stored) return stored
        val storedArgs = runCatching { JSONObject(stored.substringAfter(':')) }.getOrNull()
            ?: return stored
        return requestFingerprint(action, storedArgs)
    }

    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is org.json.JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> JSONObject.quote(value.toString())
    }
}
