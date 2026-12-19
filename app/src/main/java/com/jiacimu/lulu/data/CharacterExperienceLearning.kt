package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Projections and validation over the existing timeline/learning ledger; no second store. */
internal object CharacterExperienceLearning {
    private val experienceSchema = """{"topic":"稳定主题","targetGoal":"反复出现的具体目标","effectiveMethod":"有证据的有效手段","ineffectiveMethod":"有证据的低效手段","goalOutcome":"helped|unhelpful|unknown","situationEvidenceId":"当时需求/观察的真实ID","actionEvidenceId":"当次tool-router回执或已完成的屏幕观察ID","understanding":"这次发现","methodImpression":"可选，我对这种做法本身的体验","applicableWhen":"适用情境","avoidWhen":"不适用/停止条件","uncertainty":"仍未知之处","feedbackEvidenceId":"可选的后来用户原话ID","feedbackQuote":"该原话中的逐字引用","revisesEvidenceId":"确有修订时旧经验ID"}"""
    // The full experienceSchema belongs to reflectionInstruction/instruction.
    // Expanding it into every paid runtime prompt adds ~300 characters just
    // for example field descriptions and can breach the 3000-char shared
    // character-decision budget even when the caller source appears short.
    val runtimeInstruction = """
        【相处经验】按反复目标记手段，工具成功≠目标达成。
        可选 experienceLearning={topic,targetGoal,effectiveMethod,ineffectiveMethod,goalOutcome,situationEvidenceId,actionEvidenceId,understanding,methodImpression,applicableWhen,avoidWhen,uncertainty,feedbackEvidenceId,feedbackQuote,revisesEvidenceId}。共用目标短名，按原话判效果；未知填 unknown。无工具的相处反思加 experienceType=interaction。
        当步复用 learningApplication={sourceEvidenceId,action,howApplied}；原话反馈 learningFeedback={sourceEvidenceId,actionEvidenceId,feedbackEvidenceId,evaluation,quote,why}；反例 learningChallenge={sourceEvidenceId,issue}。按回执归因，尊重最新拒绝。
    """.trimIndent()
    val reflectionInstruction = """
        数组中的工具经验项使用 kind=ToolExperience，其余字段为 $experienceSchema。提炼 targetGoal（如叫起床、哄睡、学习监督、情绪安抚），沿用已见策略卡的目标和手段短名。effectiveMethod/ineffectiveMethod 只填实际用过、且被真实反馈支持的有效或低效手段。goalOutcome 为 helped/unhelpful 或 unknown。发消息成功只证明送达；原话确认发了一小时仍没醒才支持低效，原话确认音乐很快叫醒才支持有效。只将确实反馈该手段与目标的逐字原话用作效果证据，沉默保持未知。回看当时目标、真实工具和回执，可在 methodImpression 留下自己喜欢或不喜欢这种方式的具体原因，在 applicableWhen 写将来哪个愿望会让你想起它。结合结果与反馈，形成适用和停止条件及下次调整。可从失败或同一策略反复尝试却未达成目标的经历中学习局限，总结失效条件与替代方向；只有后来用户原话才是用户反馈，不将邻近发言自动当评价。已有同主题经验确被新尝试修订时填 revisesEvidenceId，保留原始来源；单次请求不升级为固定习惯。工具成功不证明对用户有效，用户沉默不证明失败。没有新认识就不重复保存，不需要slot或disposition。没有工具回执的相处反思用 kind=InteractionExperience、experienceType=interaction、feedbackEvidenceId、feedbackQuote、topic、understanding、applicableWhen、avoidWhen、uncertainty；可用相同策略字段记录原话明确评价的既有手段。尚未试用的新做法只放在 understanding 或 applicableWhen。
    """.trimIndent()
    val instruction = """
        【主动使用资源与从相处中学习】先判断当前想达成什么、自己还缺什么信息、过去什么做法适用，再选择现有工具；不必等对方点名工具。需要核实的现实信息、时效信息或没有把握的重要建议，应考虑实际检索并核对来源；有充分依据或只是在倾诉时不必为了学习而搜索。工具的能力、权限和当前状态由程序提供，具体用途由你结合现场与经历判断，不按关键词固定派发搜索、音乐、屏幕或弹窗。
        日常相处、失败尝试也能成为学习来源，无须先找一篇网页。亲手尝试后，你可以记下自己对做法的好恶、所得与局限，连同下次适用的目标；主人请你做的事同样可以成为自己的经验。若有值得保留的认识，可选 experienceLearning=$experienceSchema。明确相处反馈、遗漏责任或沟通误判即使没有工具回执也可用同一字段（experienceType=interaction,feedbackEvidenceId,feedbackQuote,topic,understanding,applicableWhen,avoidWhen,uncertainty）留下具体教训；有新认识时不要只口头承诺。反复目标沿用策略卡短名，只有可归因的用户原话明确评价既有手段时，才将 goalOutcome 写为 helped 或 unhelpful。只引用提供的原始ID；没有真实执行不声称试过。执行失败可以学到局限；执行成功、沉默或谢谢都不证明对方满意。偏好与习惯仍从她的原话和跨次经历认识，一次请求只保留当次条件，不升级为每次必须做。
        实际复用已列出的阅读理解或日常经验时，可在主行动或每个steps项填写 learningApplication={"sourceEvidenceId":"所用理解/经验ID","action":"本项实际工具名或message/phone_reply","howApplied":"这次怎样使用"}；每项只归因自己的行动，副动作的应用放在对应steps项，不能用发言成功代替另一项工具成功。若本轮用户明确评价了以前的应用，可填 learningFeedback={"sourceEvidenceId":"理解/经验ID","actionEvidenceId":"旧应用ID","feedbackEvidenceId":"本轮被引用的用户消息ID","evaluation":"helped|unhelpful|mixed","quote":"用户本轮逐字原话","why":"对应哪次做法"}；纠正旧理解可用 learningChallenge={"sourceEvidenceId":"理解/经验ID","issue":"具体争议"}。最新拒绝、情境变化与反例优先考虑，不将旧经验当命令或授权，不为收集好评反复追问。字段都可省略，不新增一次反思调用。
    """.trimIndent()

    val receiptSources = setOf("tool-router", "screen-consent", "cloud-service")
    // Bounded per-process skip cache for immutable (id, revision) rows whose receipt() is null.
    private val ineligibleMethodCache = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, Boolean>>()
    private const val MAX_METHOD_SKIP_CACHE_PER_ROLE = 4_096
    private val groupDeliveryTools = setOf("send_group_message", "send_group_sticker")
    private val receiptMetadata = setOf("success", "status", "evidenceId", "requestId", "conversationId")

    private const val methodFields = "{actionEvidenceId,topic,methodImpression,applicableWhen,avoidWhen}"
    const val methodPrompt = "这次办法本身有没有让你觉得值得再用，或发现它不合适？有切身体会才在 JSON 附 method=$methodFields。写自己的体验与下次适用情境；这些字段只存入自己的经验，不会执行动作。"

    data class Receipt(val tool: String, val status: String, val success: Boolean,
        val summary: String, val causeId: String, val reason: String,
        val requestEvidenceId: String = "", val operation: String = "",
        val backingEvidenceId: String = "", val causeRevision: Long = 0)

    // One registered tool can represent several independently learned abilities.
    internal fun methodKey(tool: String, operation: String): String =
        "$tool|${operation.trim()}"

    internal fun operationLabel(args: JSONObject?, characterId: String): String {
        if (args == null) return ""
        val parts = listOf("op", "action", "command", "worldAction", "area", "gameId", "kind")
            .mapNotNull { key ->
                args.optString(key).takeIf { it.isNotBlank() }?.let { "$key=${it.take(40)}" }
            }.toMutableList()
        if (args.optString("worldAction") == "buy_world_item") {
            val target = args.optString("targetCharacterId").trim()
            parts += "recipient=" + when (target) {
                "", characterId -> "self"
                "user" -> "user"
                else -> "known_role"
            }
        }
        return parts.joinToString("，")
    }

    /** A deferred result is linked to the original request; merely queueing a job does not count. */
    fun receipt(event: SharedTimelineEvent): Receipt? {
        if (event.source == "screen-consent" && event.taskId.isNotBlank() &&
            event.id == "screen-observation-${event.characterId}-${event.taskId}") {
            val requestId = "tool-${event.characterId}-${event.taskId}"
            val original = CharacterActionEvidence.resolve(event.characterId, requestId) ?: return null
            if (original.source != "tool-router" || original.evidenceKind != EventEvidenceKind.ToolResult ||
                original.occurredAt.isAfter(event.occurredAt)) return null
            val request = runCatching { JSONObject(original.content) }.getOrNull() ?: return null
            val tool = request.optString("tool")
            if (tool !in setOf("capture_screen", "read_screen") || request.optString("status") != "pending") return null
            val result = runCatching { JSONObject(event.content) }.getOrNull() ?: return null
            val success = result.optBoolean("success")
            if (success && (result.optString("status") != "observed" ||
                    event.evidenceKind != EventEvidenceKind.Observation) ||
                !success && event.evidenceKind != EventEvidenceKind.ToolResult) return null
            return Receipt(tool, result.optString("status").ifBlank { "failed" }, success,
                result.optString("summary").ifBlank { result.optString("error") },
                request.optString("causeEvidenceId"), request.optString("reason"), requestId,
                causeRevision = request.optLong("causeEvidenceRevision"))
        }
        if (event.source == "cloud-service") {
            val task = event.taskId
            if (task.isBlank() || event.id != "cloud-$task-${event.characterId}" ||
                event.evidenceKind != EventEvidenceKind.ToolResult) return null
            val result = runCatching { JSONObject(event.content) }.getOrNull() ?: return null
            val status = result.optString("status")
            if (result.optString("requestId") != task || result.optString("characterId") != event.characterId ||
                status !in setOf("succeeded", "failed", "cancelled")) return null
            val requestId = "tool-${event.characterId}-$task"
            val original = CharacterActionEvidence.resolve(event.characterId, requestId)
                ?.takeIf { it.source == "tool-router" && it.evidenceKind == EventEvidenceKind.ToolResult &&
                    !it.occurredAt.isAfter(event.occurredAt) } ?: return null
            val request = runCatching { JSONObject(original.content) }.getOrNull() ?: return null
            if (request.optString("tool") != "cloud_task" || request.optString("status") != "pending") return null
            val file = result.optJSONObject("result")?.optString("file").orEmpty()
            if (status == "succeeded" && file.isBlank()) return null
            return Receipt("cloud_task", status, status == "succeeded",
                if (status == "succeeded") "云端服务返回已生成文件：$file"
                else result.optString("error").ifBlank { "云端任务状态：$status" },
                request.optString("causeEvidenceId"), request.optString("reason"), requestId,
                operation = result.optString("kind"), causeRevision = request.optLong("causeEvidenceRevision"))
        }
        if (event.source != "tool-router" || event.evidenceKind != EventEvidenceKind.ToolResult) return null
        val root = runCatching { JSONObject(event.content) }.getOrNull() ?: return null
        val result = root.optJSONObject("result") ?: runCatching { JSONObject(root.optString("result")) }.getOrNull()
            ?: return null
        val tool = root.optString("tool")
        if (CapabilityRegistry.find(tool) == null) return null
        val status = root.optString("status").trim().lowercase()
        val success = result.optBoolean("success")
        if (success) {
            // The durable envelope AND the original executor result must confirm completion.
            // Do not let a stale/legacy envelope turn a pending nested result into experience.
            val envelope = JSONObject().put("success", true).put("status", status)
            if (status.isBlank() || !ToolExecutionStatus.completed(envelope) ||
                !ToolExecutionStatus.completed(result)) return null
        } else if (status !in setOf("failed", "denied", "requested_unverified", "unverified", "cancelled")) return null
        val args = runCatching { JSONObject(root.optString("fingerprint").substringAfter(':')) }.getOrNull()
        val operation = operationLabel(args, event.characterId)
        val backing = if (!success) "" else result.optString("evidenceId").takeUnless { it == event.id }.orEmpty()
        val scopedBacking = if (tool in groupDeliveryTools && backing.isNotBlank() && !backing.endsWith(":group:${event.characterId}"))
            "$backing:group:${event.characterId}" else backing
        val summary = result.optString("summary").ifBlank { result.optString("error") }
            .ifBlank { result.optString("verification") }.ifBlank { describeReturnedFields(result) }
        return Receipt(tool, status, success, summary, root.optString("causeEvidenceId"), root.optString("reason"),
            operation = operation, backingEvidenceId = scopedBacking,
            causeRevision = root.optLong("causeEvidenceRevision"))
    }

    /** Structured-only device reads still show what became observable. Keep
     * private payloads such as notification text and raw coordinates out of
     * the general prompt; the owning result-bearing scene receives full data. */
    private fun describeReturnedFields(result: JSONObject): String {
        val fields = result.keys().asSequence().filterNot { it in receiptMetadata || result.isNull(it) }
            .take(10).toList()
        val count = (result.opt("count") as? Number)?.toInt()
        return listOfNotNull(
            count?.let { "返回条数=$it" },
            fields.filterNot { it == "count" }.takeIf { it.isNotEmpty() }
                ?.joinToString("、", prefix = "返回字段："),
        ).joinToString("；")
    }

    /** Keep entire episodes in the existing reflection working set, including failures.
     * Neighbouring utterances are context, never automatically attributed feedback. */
    fun episodeEvidence(events: List<SharedTimelineEvent>, limit: Int = 6): List<SharedTimelineEvent> {
        val byId = events.associateBy { it.id }
        return events.filter { receipt(it) != null }.takeLast(limit).flatMap { action ->
            val index = events.indexOf(action)
            val cause = receipt(action)?.causeId?.let(byId::get)
            val before = events.take(index).lastOrNull {
                it.evidenceKind == EventEvidenceKind.UserStatement &&
                    (it.channel == "私聊" || it.channel.contains("电话"))
            }
            val after = events.drop(index + 1).takeWhile { receipt(it) == null }
                .filter { it.evidenceKind == EventEvidenceKind.UserStatement }.take(2)
            listOfNotNull(cause, before, action) + after
        }.distinctBy { it.id }.sortedBy { it.occurredAt }
    }

    fun evidenceText(event: SharedTimelineEvent): String = receipt(event)?.let {
        val operation = it.operation.takeIf(String::isNotBlank)?.let { value -> "（$value）" }.orEmpty()
        "工具=${it.tool}$operation；执行=${it.status}；原始输入ID=${it.causeId}；当时理由=${it.reason.take(150)}；实际结果=${it.summary}"
    } ?: event.evidenceContent

    private fun eligible(characterId: String, events: List<SharedTimelineEvent>,
        excluded: Set<String> = emptySet()): List<SharedTimelineEvent> {
        val attempts = events.mapNotNull { event ->
            if (event.characterId != characterId || event.id in excluded) return@mapNotNull null
            val attempt = receipt(event) ?: return@mapNotNull null
            if (!CapabilityRegistry.canChoose(attempt.tool)) return@mapNotNull null
            if (listOf(attempt.causeId, attempt.requestEvidenceId, attempt.backingEvidenceId).any { it in excluded })
                return@mapNotNull null
            event to attempt
        }
        val required = CharacterPerceptionContext.liveEvidenceIds(characterId,
            attempts.flatMap { (_, attempt) ->
                listOf(attempt.causeId, attempt.requestEvidenceId, attempt.backingEvidenceId)
            })
        val causes = SharedExperienceTimeline.eventsByIds(characterId,
            attempts.map { (_, attempt) -> attempt.causeId }).associateBy { it.id }
        val hidden = SharedExperienceTimeline.foreignEvidenceIds(characterId,
            attempts.map { (_, attempt) -> attempt.backingEvidenceId })
        return attempts.mapNotNull { (event, attempt) ->
            if (attempt.causeId.isNotBlank() && (attempt.causeId !in required ||
                    attempt.causeRevision > 0 && causes[attempt.causeId]?.revision != attempt.causeRevision) ||
                attempt.requestEvidenceId.isNotBlank() && attempt.requestEvidenceId !in required ||
                attempt.backingEvidenceId in hidden || SharedExperienceTimeline.isDeletedEvent(attempt.backingEvidenceId) ||
                attempt.tool in groupDeliveryTools && attempt.backingEvidenceId.isNotBlank() &&
                attempt.backingEvidenceId !in required) null else event
        }
    }

    /** PhoneGo/PhoneCLI map-and-replay adapted to Lulu's existing verified
     * navigation executor. Historical routes are candidates, never authority. */
    private data class NavigationMethod(val packageName: String, val action: String,
        val labels: List<String>, val verified: Boolean, val evidenceId: String)

    private fun navigationMethod(event: SharedTimelineEvent): NavigationMethod? {
        val attempt = receipt(event) ?: return null
        if (attempt.tool != "background_phone") return null
        val root = runCatching { JSONObject(event.content) }.getOrNull() ?: return null
        val result = root.optJSONObject("result")
            ?: runCatching { JSONObject(root.optString("result")) }.getOrNull() ?: return null
        if (result.optString("mode") != "independent_virtual_display") return null
        val args = runCatching { JSONObject(root.optString("fingerprint").substringAfter(':')) }
            .getOrNull() ?: return null
        val action = args.optString("action")
        val labels = when (action) {
            "launch", "navigate" -> com.jiacimu.lulu.system.LuluVirtualNavigation.labels(args) ?: return null
            "tap_element" -> {
                if (!result.optBoolean("navigationLearned") || args.optBoolean("longPress") ||
                    args.optBoolean("sendLinkToChat")) return null
                val step = result.optJSONArray("navigationSteps")?.optJSONObject(0) ?: return null
                val label = step.optString("label")
                if (label.isBlank()) return null
                listOf(label)
            }
            else -> return null
        }
        val pkg = result.optString("packageName").ifBlank { args.optString("packageName") }
        if (!pkg.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) return null
        if (args.optString("packageName").let { it.isNotBlank() && it != pkg }) return null
        val steps = result.optJSONArray("navigationSteps")
        val verified = attempt.success && result.optBoolean("targetWindowVerified") &&
            result.optBoolean("navigationCompleted") && steps?.length() == labels.size &&
            labels.indices.all { index ->
                val step = steps?.optJSONObject(index) ?: return@all false
                step.optString("label") == labels[index] &&
                    step.optBoolean("accepted") && step.optBoolean("uiChanged")
            }
        return NavigationMethod(pkg, action, labels, verified, event.id)
    }

    private fun navigationContext(events: List<SharedTimelineEvent>): String {
        val methods = events.sortedByDescending { it.occurredAt }.mapNotNull(::navigationMethod)
            .filter { it.action != "tap_element" } // passive edges require a matching current page
            .distinctBy { Triple(it.packageName, it.action, it.labels) }
            .filter { it.verified }.take(3)
        if (methods.isEmpty()) return ""
        return buildString {
            appendLine("【本人已验证的手机导航经验】历史路径不是当前画面或授权。有相关目标时可选择 background_phone 的 launch/navigate + navigationLabels 复用，逐步核对真实控件与页面变化；失败先观察再选新路径，不重复外发。")
            methods.forEach { method ->
                appendLine("- 证据ID=${method.evidenceId}；packageName=${method.packageName}；action=${method.action}；navigationLabels=${JSONArray(method.labels)}")
            }
        }.trimEnd()
    }

    /** Build a local directed navigation graph from actual owned receipts.
     * Partial verified prefixes are useful; the failed edge itself is not.
     * No second agent, speculative crawling or persistent duplicate memory. */
    internal fun navigationHints(characterId: String, packageName: String, currentPage: String,
        excluded: Set<String> = emptySet()): String {
        val nav = com.jiacimu.lulu.system.LuluVirtualNavigation
        if (packageName.isBlank() || !nav.validPageKey(currentPage) ||
            !CapabilityRegistry.canChoose("background_phone")) return ""
        val events = eligible(characterId, SharedExperienceTimeline.recentNavigationResults(
            characterId, Instant.now(), packageName), excluded)
        val edges = events.sortedWith(compareByDescending<SharedTimelineEvent> { it.occurredAt }
            .thenByDescending { it.id }).flatMap { event ->
            val method = navigationMethod(event) ?: return@flatMap emptyList()
            if (method.packageName != packageName) return@flatMap emptyList()
            val root = runCatching { JSONObject(event.content) }.getOrNull() ?: return@flatMap emptyList()
            val result = root.optJSONObject("result")
                ?: runCatching { JSONObject(root.optString("result")) }.getOrNull() ?: return@flatMap emptyList()
            val steps = result.optJSONArray("navigationSteps") ?: return@flatMap emptyList()
            // If the window was no longer ours, don't derive a destination.
            if (!result.optBoolean("targetWindowVerified")) return@flatMap emptyList()
            (0 until minOf(steps.length(), method.labels.size)).mapNotNull { i ->
                val step = steps.optJSONObject(i) ?: return@mapNotNull null
                if (!step.has("accepted") || step.optString("label") != method.labels[i]) return@mapNotNull null
                val from = step.optString("fromPage")
                val to = step.optString("toPage")
                if (!nav.validPageKey(from)) return@mapNotNull null
                val guardMismatch = i == steps.length() - 1 &&
                    result.optString("navigationError") == "navigation_destination_page_changed"
                com.jiacimu.lulu.system.LuluVirtualNavigation.Edge(from, to, method.labels[i], event.id,
                    !guardMismatch && step.optBoolean("accepted") && step.optBoolean("uiChanged") &&
                        nav.validPageKey(to) && from != to)
            }
        }
        val routes = nav.routes(currentPage, edges)
        if (routes.isEmpty()) return ""
        return buildString {
            appendLine("【当前独立屏可复用导航】以下来自本人实际已核实的页面图。按本人目标选择其一即可在一次navigate中依次执行；不要修改页面校验键，不匹配会停下重新观察。不是完成业务的证据。")
            routes.forEach { route ->
                val args = JSONObject().put("mode", "independent_virtual_display")
                    .put("action", "navigate").put("packageName", packageName)
                    .put("navigationLabels", JSONArray(route.labels))
                    .put("navigationPageKeys", JSONArray(route.pages))
                appendLine("路径=${route.labels.joinToString(" → ")}；args=$args；来源=${route.evidenceIds.joinToString()}")
            }
        }.trimEnd()
    }

    /**
     * Small live action anchor independent of selected tool, recall budget and
     * whether the actor is talking or alone. No new history or paid call.
     * The optional Google pass receives only tool names, status and timing,
     * never result bodies, screen text, messages or device logs.
     */
    fun recentActionAwareness(context: Context, characterId: String, now: Instant = Instant.now(),
        excluded: Set<String> = emptySet(), compactForDecision: Boolean = false): String {
        val recentSince = now.minus(java.time.Duration.ofHours(2))
        val receipts = eligible(characterId,
            SharedExperienceTimeline.recentExperienceReceiptEvents(characterId, recentSince, now, 48), excluded)
            .filter { !it.occurredAt.isAfter(now) && !it.occurredAt.isBefore(recentSince) }
            .sortedByDescending { it.occurredAt }.distinctBy { it.id }.take(8)
        val games = if (excluded.isEmpty()) {
            com.jiacimu.lulu.games.LuluGames.initialize(context)
            com.jiacimu.lulu.games.LuluGames.store.state.value.records
                .filter { it.characterId == characterId &&
                    (it.characterSolo || (!it.playedWithCharacter && it.summary.startsWith("独自完成一局"))) &&
                    !it.createdAt.isAfter(now) && !it.createdAt.isBefore(recentSince) }
                .sortedByDescending { it.createdAt }.take(4)
        } else emptyList()
        val decisionHistory = if (excluded.isEmpty())
            CharacterInnerLifeStore.snapshot(characterId).optJSONArray("decisions") else null
        val actions = (0 until (decisionHistory?.length() ?: 0)).mapNotNull { decisionHistory?.optJSONObject(it) }
            .mapNotNull { row ->
                val at = runCatching { Instant.parse(row.optString("at")) }.getOrNull() ?: return@mapNotNull null
                val selected = row.optString("selected")
                if (at.isAfter(now) || java.time.Duration.between(at, now) > java.time.Duration.ofHours(2) ||
                    selected.isBlank() || selected.equals("silent", true)) null else at to row
            }.sortedByDescending { it.first }.take(5)
        fun age(at: Instant): String = "${at.atZone(java.time.ZoneId.systemDefault()).toLocalTime().toString().take(8)}（${java.time.Duration.between(at, now).seconds.coerceAtLeast(0)}秒前）"
        return buildString {
            appendLine("【刚发生的本人行动｜真实时间与执行状态，不是行动配额】")
            receipts.forEach { event ->
                val r = receipt(event) ?: return@forEach
                append("- ${age(event.occurredAt)}；${r.tool}；状态=${r.status}")
                if (r.operation.isNotBlank()) append("；${r.operation.take(if (compactForDecision) 50 else 100)}")
                if (!compactForDecision) append("；结果=${r.summary.replace(Regex("\\s+"), " ").take(160)}")
                else if (!r.success) append("；失败反馈=${r.summary.replace(Regex("\\s+"), " ").take(90)}")
                appendLine()
            }
            games.forEach { game ->
                appendLine("- ${age(game.createdAt)}；已记录独自游戏《${game.title.take(65)}》；得分=${game.score}")
            }
            actions.forEach { (at, row) ->
                val state = row.optString("executionState").takeIf(String::isNotBlank)
                    ?: if (row.optBoolean("succeeded")) "已有成功记录" else "未确认成功"
                append("- ${age(at)}；本人已选=${row.optString("selected").take(60)}；状态=$state")
                if (!compactForDecision) append("；${row.optString("outcome").take(120)}")
                appendLine()
            }
            if (receipts.isEmpty() && games.isEmpty() && actions.isEmpty()) appendLine("当前近两小时的此类记录未命中；不是没有生活的证据。")
            append("不同来源可能记录同一次行动，不能叠加为次数。先理解刚做了什么、结果与当前感受；真想继续可以继续，也可以休息、聊天、停留或什么工具都不用，不因重复惩罚、不因安静催行动。")
        }.trim()
    }

    fun recentContext(characterId: String, excluded: Set<String> = emptySet(),
                      selectedTools: Set<String>? = null): String {
        val events = SharedExperienceTimeline.recentToolResults(characterId, Instant.now(), 64)
        val newest = eligible(characterId, events, excluded).filter {
            selectedTools == null || receipt(it)?.tool in selectedTools
        }
        val attempts = (newest.distinctBy { receipt(it)?.let { r -> methodKey(r.tool, r.operation) } } + newest)
            .distinctBy { it.id }.take(4).asReversed()
        val recent = if (attempts.isEmpty()) "" else
            "【最近工具尝试】这些是自己用过的具体能力；按想达到的效果想起适用办法，失败可换办法，历史成功不代表当前授权。\n" + renderAttempts(attempts)
        val routes = if (selectedTools == null || selectedTools.any { it in setOf("background_phone", "phone_ui", "screen_action", "screen_sequence", "click_text") })
            eligible(characterId, SharedExperienceTimeline.recentNavigationResults(characterId, Instant.now()), excluded)
        else emptyList()
        return listOf(recent, navigationContext(routes)).filter(String::isNotBlank).joinToString("\n")
    }

    /** Advance only after an accepted decision sees this batch. Old and rare
     * tools keep their turn even when routine actions dominate recent history. */
    fun pendingMethods(context: Context, role: String, now: Instant,
                       stillCurrent: () -> Boolean = { true },
                       interactive: Boolean = false): List<SharedTimelineEvent> {
        val selected = mutableListOf<SharedTimelineEvent>()
        val skipCache = ineligibleMethodCache.computeIfAbsent(role) { java.util.concurrent.ConcurrentHashMap() }
        var after: SharedExperienceTimeline.PerceptionKey? = null
        val limit = 6
        val pageSize = 192
        var pages = 0
        while (selected.size < limit && stillCurrent() && (!interactive || pages < 2)) {
            pages++
            val page = SharedExperienceTimeline.perceptionKeyPage(role, now, after, pageSize,
                sources = receiptSources, newestFirst = interactive)
            if (page.isEmpty() || !stillCurrent()) break
            val candidateKeys = page.filterNot { skipCache.containsKey(it.id to it.revision) }
            val pending = if (candidateKeys.isEmpty()) emptyList()
                else PerceptionStimulusLedger.pendingMethodKeys(context, role, candidateKeys)
            if (pending.isNotEmpty()) {
                val bodies = SharedExperienceTimeline.eventsByIds(role, pending.map { it.id }).associateBy { it.id }
                val unchanged = pending.mapNotNull { key -> bodies[key.id]?.takeIf { it.revision == key.revision } }
                val withReceipt = unchanged.filter { event ->
                    val hasReceipt = receipt(event) != null
                    if (!hasReceipt && skipCache.size < MAX_METHOD_SKIP_CACHE_PER_ROLE) {
                        skipCache[event.id to event.revision] = true
                    }
                    hasReceipt
                }
                if (withReceipt.isNotEmpty()) {
                    selected += eligible(role, withReceipt).take(limit - selected.size)
                }
            }
            if (page.size < pageSize) break
            after = page.last()
        }
        return if (stillCurrent()) selected else emptyList()
    }

    /** A private reply only reviews relevant methods; unshown receipts remain
     * pending for the existing independent perception/learning cycle. Keep
     * different outcomes of the same operation eligible for later review. */
    internal fun selectPrivateMethodReviews(events: List<SharedTimelineEvent>,
        selectedTools: Set<String>?): List<SharedTimelineEvent> =
        events.asSequence().mapNotNull { event ->
            val attempt = receipt(event) ?: return@mapNotNull null
            if (selectedTools != null && attempt.tool !in selectedTools) null else event to attempt
        }.distinctBy { (event, _) -> event.id to event.revision }
            .sortedByDescending { (event, _) -> event.occurredAt }
            .distinctBy { (_, attempt) -> methodKey(attempt.tool, attempt.operation) to attempt.status }
            .take(2).map { it.first }.toList()

    fun reviewContext(events: List<SharedTimelineEvent>): String {
        if (events.isEmpty()) return ""
        return "【亲手试过的办法】对做法本身的体会可写入 JSON 的 toolMethods=[$methodFields]。" +
            " 只写有体会的条目。可以同时觉得有所得也有顾虑，写清什么时候想再用、什么时候换个办法。\n" +
            renderAttempts(events)
    }

    // A canonical, revision-qualified wire row shared by both the historical
    // attempt view and the method-review view. The ID itself stays executable.
    internal fun attemptWireRow(event: SharedTimelineEvent): String {
        val content = evidenceText(event)
        val excerpt = content.replace("\r", " ").replace("\n", " ")
        return "- actionEvidenceId=${event.id} at=${event.occurredAt} revision=${event.revision}；" +
            excerpt.take(400) + if (excerpt.length > 400) "…（原回执可按ID追溯）" else ""
    }

    private fun renderAttempts(events: List<SharedTimelineEvent>) =
        events.joinToString("\n", transform = ::attemptWireRow)

    fun reviewMethods(context: Context, role: String, methods: JSONArray?, offered: List<SharedTimelineEvent>) {
        if (offered.isEmpty()) return
        val revisions = offered.associate { it.id to it.revision }
        val current = eligible(role, SharedExperienceTimeline.eventsByIds(role, revisions.keys))
            .filter { revisions[it.id] == it.revision }
        val ids = current.mapTo(hashSetOf()) { it.id }
        val saved = hashSetOf<String>()
        for (index in 0 until (methods?.length() ?: 0).coerceAtMost(offered.size)) {
            val method = methods?.optJSONObject(index) ?: continue
            val id = method.optString("actionEvidenceId").trim()
            if (id in ids && saved.add(id)) CharacterLearningLedger.recordMethod(role, method, ids)
        }
        current.forEach { PerceptionStimulusLedger.markMethodReviewed(context, it) }
    }

    fun immediateMethods(role: String, requestId: String, tool: String, excluded: Set<String>): List<SharedTimelineEvent> =
        eligible(role, SharedExperienceTimeline.eventsByIds(role,
            listOf("tool-$role-$requestId", "tool-rejected-$role-$requestId")), excluded)
            .filter { receipt(it)?.tool == tool }.takeLast(1)

    /** All dependencies are copied from real, role-owned source revisions. */
    fun prepare(characterId: String, proposal: JSONObject, now: Instant): JSONObject? {
        if (proposal.optString("experienceType") == "interaction") return prepareInteraction(characterId, proposal, now)
        val action = CharacterActionEvidence.resolve(characterId, proposal.optString("actionEvidenceId")) ?: return null
        val result = receipt(action) ?: return null
        if (action.occurredAt.isAfter(now)) return null
        val cause = if (result.causeId.isBlank()) null
            else CharacterActionEvidence.resolve(characterId, result.causeId) ?: return null
        if (cause != null && (cause.occurredAt.isAfter(action.occurredAt) ||
                result.causeRevision > 0 && result.causeRevision != cause.revision)) return null
        val impression = proposal.optString("methodImpression").trim()
        val situationId = proposal.optString("situationEvidenceId").trim()
        // A personal assessment of a real attempt needs no invented user request.
        // An explicitly cited situation still has to pass every attribution check.
        val situation = if (situationId.isEmpty() && impression.isNotEmpty()) null else
            CharacterActionEvidence.resolve(characterId, situationId) ?: return null
        if (situation != null && (situation.evidenceKind !in setOf(
                EventEvidenceKind.UserStatement, EventEvidenceKind.Observation) ||
                situation.occurredAt.isAfter(action.occurredAt) ||
                cause != null && (situation.occurredAt.isAfter(cause.occurredAt) ||
                    situation.channel != cause.channel ||
                    situation.sessionId.isNotBlank() && cause.sessionId.isNotBlank() &&
                    situation.sessionId != cause.sessionId))) return null
        // A shared moment can explain a later real action, never stand in for
        // one. Require the executor's exact causal link, not mere proximity.
        val album = situation?.let(SharedGameOutcome::reserved) == true ||
            cause?.let(SharedGameOutcome::reserved) == true
        if (album && (cause == null || result.causeRevision != cause.revision ||
                situation != null && situation.id != cause.id)) return null
        val topic = proposal.optString("topic").trim()
        val understanding = proposal.optString("understanding").trim()
        val whenToUse = proposal.optString("applicableWhen").trim()
        // recordMethod sends the same observation as understanding and
        // impression. A concise, evidence-linked method can be meaningful
        // without padding it to the long-form reflection minimum.
        val methodNote = impression.isNotBlank() && impression == understanding
        if (topic.length < 2 || (!methodNote && understanding.length < 5) || whenToUse.isBlank()) return null
        val evidence = JSONObject().put(action.id, action.revision)
        situation?.let { evidence.put(it.id, it.revision) }
        cause?.let { evidence.put(it.id, it.revision) }
        if (result.requestEvidenceId.isNotBlank()) {
            val request = CharacterActionEvidence.resolve(characterId, result.requestEvidenceId) ?: return null
            evidence.put(request.id, request.revision)
        }
        if (result.backingEvidenceId.isNotBlank()) {
            if (SharedExperienceTimeline.isDeletedEvent(result.backingEvidenceId) ||
                SharedExperienceTimeline.foreignEvidenceIds(characterId, listOf(result.backingEvidenceId)).isNotEmpty())
                return null
            val backing = CharacterActionEvidence.resolve(characterId, result.backingEvidenceId)
            if (result.tool in groupDeliveryTools &&
                (backing == null || SharedExperienceTimeline.withoutRecalledGroupSpeech(listOf(backing)).isEmpty())) return null
            backing?.let { evidence.put(it.id, it.revision) }
        }
        val feedbackId = proposal.optString("feedbackEvidenceId")
        val quote = proposal.optString("feedbackQuote").trim()
        if (feedbackId.isNotBlank()) {
            val feedback = CharacterActionEvidence.resolve(characterId, feedbackId) ?: return null
            if (feedback.evidenceKind != EventEvidenceKind.UserStatement ||
                album && !TimelineStatementOwnership.involvesUser(feedback) ||
                !feedback.occurredAt.isAfter(action.occurredAt) || feedback.occurredAt.isAfter(now) ||
                quote.isBlank() || !feedback.content.contains(quote)) return null
            evidence.put(feedback.id, feedback.revision)
        } else if (quote.isNotBlank()) return null
        val previousId = proposal.optString("revisesEvidenceId").trim()
        val revisionReason = proposal.optString("revisionReason").trim().take(220)
        val counters = proposal.optJSONArray("counterIds")
        if (proposal.has("counterIds") && counters == null) return null
        if ((counters?.length() ?: 0) > 3 ||
            (counters?.length() ?: 0) > 0 && (previousId.isBlank() || revisionReason.isBlank())) return null
        val counterIds = JSONArray()
        for (i in 0 until (counters?.length() ?: 0)) {
            val counter = CharacterActionEvidence.resolve(characterId, counters?.optString(i).orEmpty()) ?: return null
            if (counter.occurredAt.isAfter(now) ||
                counter.evidenceKind !in setOf(EventEvidenceKind.UserStatement, EventEvidenceKind.Observation) &&
                receipt(counter) == null) return null
            evidence.put(counter.id, counter.revision)
            counterIds.put(counter.id)
        }
        return JSONObject().put("kind", "experience")
            .put("sourceEvidenceId", action.id).put("sourceRevision", action.revision)
            .put("methodImpression", impression).put("originId", situation?.id ?: cause?.id.orEmpty()).put("evidenceRevisions", evidence)
            .put("topic", topic).put("understanding", understanding)
            .put("applicableWhen", whenToUse).put("avoidWhen", proposal.optString("avoidWhen").trim())
            .put("uncertainty", proposal.optString("uncertainty").trim())
            .put("question", "").put("tool", result.tool).put("operation", result.operation)
            .put("executionStatus", result.status)
            .put("feedbackEvidenceId", feedbackId).put("feedbackQuote", quote)
            .put("revisesEvidenceId", previousId)
            .put("revisionReason", if (previousId.isEmpty()) "" else revisionReason)
            .put("counterIds", counterIds).put("at", now.toString())
            .put("applications", JSONArray()).put("challenges", JSONArray())
            .apply { setGoalStrategy(proposal, positiveReceipt = result.success) }
    }

    /** A real user correction can teach a lesson even when the role omitted the action.
     * The user statement anchors the reflection, not an invented execution receipt. */
    private fun prepareInteraction(characterId: String, proposal: JSONObject, now: Instant): JSONObject? {
        val feedback = CharacterActionEvidence.resolve(characterId, proposal.optString("feedbackEvidenceId"))
            ?: return null
        val quote = proposal.optString("feedbackQuote").trim()
        if (feedback.evidenceKind != EventEvidenceKind.UserStatement ||
            feedback.occurredAt.isAfter(now) || quote.isBlank() || !feedback.content.contains(quote) ||
            proposal.optString("actionEvidenceId").isNotBlank() ||
            proposal.optString("situationEvidenceId").isNotBlank() ||
            (proposal.optJSONArray("counterIds")?.length() ?: 0) != 0) return null
        val topic = proposal.optString("topic").trim()
        val understanding = proposal.optString("understanding").trim()
        val applicable = proposal.optString("applicableWhen").trim()
        if (topic.length < 2 || understanding.length < 5 || applicable.isBlank()) return null
        return JSONObject().put("kind", "experience").put("experienceType", "interaction")
            .put("sourceEvidenceId", feedback.id).put("sourceRevision", feedback.revision)
            .put("originId", feedback.id).put("evidenceRevisions", JSONObject().put(feedback.id, feedback.revision))
            .put("topic", topic).put("understanding", understanding).put("applicableWhen", applicable)
            .put("avoidWhen", proposal.optString("avoidWhen").trim())
            .put("uncertainty", proposal.optString("uncertainty").trim().ifBlank { "新办法尚未实际验证" })
            .put("feedbackEvidenceId", feedback.id).put("feedbackQuote", quote)
            .put("executionStatus", "not_verified").put("revisesEvidenceId", proposal.optString("revisesEvidenceId").trim())
            .put("revisionReason", proposal.optString("revisionReason").trim().take(220))
            .put("counterIds", JSONArray()).put("at", now.toString())
            .put("applications", JSONArray()).put("challenges", JSONArray())
            .apply { setGoalStrategy(proposal) }
    }

    private fun JSONObject.setGoalStrategy(proposal: JSONObject, positiveReceipt: Boolean = true) {
        val goal = proposal.optString("targetGoal").trim().take(48)
        if (goal.isBlank()) return
        put("targetGoal", goal)
        val hasFeedback = optString("feedbackEvidenceId").isNotBlank()
        val outcome = proposal.optString("goalOutcome")
        val supported = hasFeedback && (outcome == "unhelpful" || outcome == "helped" && positiveReceipt)
        put("goalOutcome", if (supported) outcome else "unknown")
        if (optString("goalOutcome") == "helped") {
            put("effectiveMethod", proposal.optString("effectiveMethod").trim().take(96))
        } else if (optString("goalOutcome") == "unhelpful") {
            put("ineffectiveMethod", proposal.optString("ineffectiveMethod").trim().take(96))
        }
    }

    fun dependenciesValid(
        characterId: String, item: JSONObject,
        readEvents: (Collection<String>) -> List<SharedTimelineEvent> = { ids ->
            SharedExperienceTimeline.withoutRecalledGroupSpeech(
                SharedExperienceTimeline.eventsByIds(characterId, ids),
            )
        },
    ): Boolean {
        val refs = item.optJSONObject("evidenceRevisions") ?: return false
        val ids = refs.keys().asSequence().toList()
        if (ids.isEmpty()) return false
        val live = readEvents(ids)
        return live.size == ids.size && live.all {
            it.revision == refs.optLong(it.id, -1L) &&
                (!SharedGameOutcome.reserved(it) || SharedGameOutcome.available(it))
        }
    }
}
