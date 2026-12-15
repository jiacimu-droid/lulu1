package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Keep friendly autonomous action names and registered app-tool names on the
 * SAME receipt path. A 'send_private_message' must still count as a MESSAGE,
 * so unread cursors, notifications, delivery links and growth all recognize
 * real execution rather than recording it as an opaque generic tool.
 */
internal object AutonomousActionWireProtocol {
    private val privateReplyActions = setOf(
        "message", "reply", "chat", "private_message", "send_private_message", "消息", "回复",
    )

    fun normalizePrivateStickerReply(decision: JSONObject, hasSpeech: Boolean): JSONObject {
        if (decision.optString("action").trim().lowercase() !in privateReplyActions ||
            decision.optString("stickerId").isBlank()) return decision
        if (hasSpeech && !decision.optBoolean("stickerOnly") &&
            decision.optJSONObject("args")?.optBoolean("stickerOnly") != true) return decision
        return JSONObject(decision.toString()).apply {
            put("action", "sticker")
            put("tool", "send_private_sticker")
            remove("text")
            remove("bubbles")
            optJSONObject("args")?.apply {
                remove("text")
                remove("bubbles")
            }
        }
    }

    /** Keep the authored step order and deliver an explicit attachment through its own receipt. */
    fun appendPrivateStickerAttachment(decision: JSONObject, steps: JSONArray?): JSONArray? {
        if (decision.optString("action").trim().lowercase() !in privateReplyActions) return steps
        val id = decision.optString("stickerId").trim()
        if (id.isBlank()) return steps
        val alreadyChosen = (0 until (steps?.length() ?: 0)).any { index ->
            val step = steps?.optJSONObject(index)
            step?.optString("tool") == "send_private_sticker" &&
                step.optJSONObject("args")?.optString("stickerId")?.trim() == id
        }
        if (alreadyChosen) return steps
        return (steps ?: JSONArray()).put(JSONObject()
            .put("tool", "send_private_sticker")
            .put("args", JSONObject().put("stickerId", id)))
    }

    private val friendlyActionForTool = mapOf(
        "send_private_message" to "message",
        "send_group_message" to "group_message",
        "send_private_sticker" to "sticker",
        "send_group_sticker" to "group_sticker",
        "send_game_invite" to "game_invite",
        "play_solo_game" to "solo_game",
        "send_world_invite" to "world_invite",
        "publish_moment" to "moment",
        "start_call" to "call",
        "write_journal" to "journal",
        "read_book" to "reading",
        "digital_world_action" to "digital_world",
        "set_user_remark" to "user_remark",
        "set_self_nickname" to "self_nickname",
    )
    /**
     * A direct registered tool remains the SAME primary effect when the
     * outward wire action is translated to its friendly delivery kind.
     * Example: action=tool + tool=publish_moment -> action=moment.
     * Its owner links and duplicate-suppression must survive that mapping.
     * A stale/unrelated tool field on an ordinary reply is not an action.
     */
    internal fun isPrimaryToolChoice(decision: JSONObject): Boolean {
        val action = decision.optString("action").trim().lowercase()
        val tool = decision.optString("tool").trim().lowercase()
        return (action == "tool" && tool.isNotBlank()) ||
            (tool.isNotBlank() && friendlyActionForTool[tool] == action)
    }

    private val argumentKeys = setOf(
        "text", "bubbles", "groupId", "stickerId", "gameId", "location", "locationCode",
        "readingBookId", "worldAction", "itemId", "activityId",
        "incidentId", "approach", "targetCharacterId",
        "title", "content", "nickname", "messageId", "reason", "name", "appearance",
        "position", "itemType", "journalTitle", "journalContent",
        "planId", "dueAt", "intent", "activityAction", "activityArgs",
        "commitmentTaskId", "repeat",
        // Existing social tools accept these as authored executor arguments.
        // Missing keys previously vanished when the model used the allowed
        // flat step form, turning an explicit accept/decline into empty args.
        "postId", "requestId", "challengeId", "decision", "greeting",
        "replyToCommentId", "groupName", "memberIds",
    )

    // Only these explicitly authored economy fields may be copied to world actions.
    internal val worldEconomyArgumentKeys = setOf("amount", "note", "transactionId", "sku", "count",
        "mode", "finish", "receiptId", "styleId", "hairStyle", "hairColor", "skinTone", "faceStyle", "targetCharacterId")

    // These are existing digital-world executor verbs, not independent ToolRouter
    // tools. A model may use the public direct-action spelling in a nested step.
    private val worldVerbs = setOf(
        "approach_user", "wait_at_entrance", "walk_to_spot", "offer_hand", "offer_hug",
        "offer_follow", "go_home", "visit_cloud_meadow", "visit_public_place",
        "build_home_item", "move_home_item", "remove_home_item",
        "use_home_item", "use_location", "handle_incident", "observe_scene",
        "visit_character_home", "visit_resident_home",
        "leave_resident_episode", "interact_resident",
        "transfer_world_coins", "buy_world_item", "gift_home_furniture", "wear_world_item",
        "consume_world_item", "place_world_item", "store_world_item", "store_world_inventory",
        "retrieve_world_inventory", "customize_world_body",
    )

    /**
     * One boundary for explicit secondary decisions from steps, sideActions and
     * nextAction. Their friendly action names use the SAME vocabulary as the
     * primary decision, but OrderedCharacterActions requires registered tools.
     * Never generate an action from prose or a private thought.
     */
    fun normalizeStep(original: JSONObject): JSONObject {
        val step = JSONObject(original.toString())
        val namedTool = step.optString("tool").trim().lowercase()
        val action = step.optString("action").trim().lowercase()
        val args = step.optJSONObject("args")?.let { JSONObject(it.toString()) } ?: JSONObject()
        val nestedTool = if (action == "tool" && namedTool.isBlank())
            args.optString("tool").ifBlank { args.optString("name") }.trim().lowercase()
        else ""
        val worldVerb = when {
            namedTool in worldVerbs -> namedTool
            namedTool.isBlank() && action in worldVerbs -> action
            namedTool.isBlank() && action.isBlank() &&
                step.optString("worldAction").trim().lowercase() in worldVerbs ->
                step.optString("worldAction").trim().lowercase()
            else -> ""
        }
        val candidate = when {
            worldVerb.isNotBlank() -> "digital_world_action"
            namedTool.isNotBlank() -> CapabilityRegistry.scheduledActionName(namedTool)
            nestedTool.isNotBlank() -> CapabilityRegistry.scheduledActionName(nestedTool)
            action in setOf("message", "reply", "private_message") -> "send_private_message"
            action == "journal" -> "write_journal"
            action == "sticker" -> "send_private_sticker"
            action == "group_sticker" -> "send_group_sticker"
            action in setOf("kaomoji", "private_kaomoji") -> "send_private_message"
            action == "group_kaomoji" -> "send_group_message"
            action.isNotBlank() && action != "tool" -> CapabilityRegistry.scheduledActionName(action)
            else -> ""
        }
        // Unknown explicit tool names must stay unknown for the error receipt;
        // there is no fallback to some arbitrary executable capability.
        if (candidate.isNotBlank()) step.put("tool", candidate)
        if (CapabilityRegistry.find(candidate) != null) {
            argumentKeys.forEach { key ->
                // Journal's legacy title aliases are presentation fields, not
                // second arguments. Normalize both primary and nested tools to
                // canonical title/content, or the duplicate-suppression receipt
                // check will wrongly execute the same journal twice.
                if (candidate == "write_journal" &&
                    key in setOf("journalTitle", "journalContent")) return@forEach
                if (!args.has(key) && step.has(key)) args.put(key, step.opt(key))
            }
            if (candidate == "send_private_message") copyPrivateDeliverySelectors(step, args)
            if (candidate == "digital_world_action") {
                worldEconomyArgumentKeys.forEach { key ->
                    if (!args.has(key) && step.has(key)) args.put(key, step.opt(key))
                }
            }
            if (candidate == "strict_supervision") {
                // Preserve explicitly authored flat scope and timing, including nested steps.
                supervisionKeys.forEach { key ->
                    if (!args.has(key) && step.has(key)) args.put(key, step.opt(key))
                }
                if (!args.has("action")) {
                    val explicit = step.optString("supervisionAction").ifBlank { step.optString("operation") }
                        .ifBlank { action.takeIf { it in setOf("start", "adjust", "stop", "status") }.orEmpty() }
                    if (explicit.isNotBlank()) args.put("action", explicit)
                }
            }
            if (candidate == "background_phone") {
                // A secondary step may explicitly say:
                // {tool:background_phone,action:launch,appName:微信}.
                // Generic argumentKeys deliberately excludes the *outer* action
                // (normally "tool"), but phone verbs are executor arguments.
                // Carry only the verb the model actually chose; never infer
                // "launch" merely from an appName and never replace nested args.
                // Phone verbs are required executor arguments, not the outer
                // wire action="tool". Preserve an explicitly chosen nested
                // verb first, then accept the model's explicit phoneAction /
                // operation aliases from flat or nested JSON. Never guess
                // "launch" solely because an appName is present.
                if (args.optString("action").isBlank()) {
                    val explicit = listOf(
                        args.optString("phoneAction"), args.optString("operation"),
                        step.optString("phoneAction"), step.optString("operation"),
                    ).firstOrNull { it.isNotBlank() }?.trim()?.lowercase()
                    when {
                        explicit != null -> args.put("action", explicit)
                        action !in setOf("", "tool", "background_phone") ->
                            args.put("action", action)
                    }
                }
                setOf("packageName", "appName", "screenSnapshotId", "elementRef",
                    "x", "y", "startX", "startY", "endX", "endY", "durationMs",
                    "expectedText", "sendToChat", "sendLinkToChat", "sendProductLinkToChat",
                    "caption", "recipient", "mode", "reportToUser", "navigationLabels", "navigationPageKeys",
                    "scrollElementRef", "editorRef", "inputX", "inputY").forEach { key ->
                    if (!args.has(key) && step.has(key)) args.put(key, step.opt(key))
                }
            }
            if (worldVerb.isNotBlank() && args.optString("worldAction").isBlank())
                args.put("worldAction", worldVerb)
            if (candidate == "digital_world_action" &&
                args.optString("location").isBlank() && args.optString("locationCode").isNotBlank())
                args.put("location", args.optString("locationCode"))
            if (candidate == "write_journal") {
                if (args.optString("title").isBlank() && step.optString("journalTitle").isNotBlank())
                    args.put("title", step.optString("journalTitle"))
                if (args.optString("content").isBlank() && step.optString("journalContent").isNotBlank())
                    args.put("content", step.optString("journalContent"))
            }
            step.put("args", args)
        }
        return step
    }

    /**
     * Phone executor verbs live inside args.action, not in a step's outer
     * action="tool". Missing/unknown verbs need the SAME character's explicit
     * correction; appName or prose is not permission to guess "launch".
     */
    internal fun invalidBackgroundPhoneStepActions(steps: org.json.JSONArray?): List<String> = buildList {
        for (index in 0 until (steps?.length() ?: 0)) {
            val step = steps?.optJSONObject(index)?.let(::normalizeStep) ?: continue
            if (step.optString("tool") != "background_phone") continue
            val args = step.optJSONObject("args") ?: JSONObject()
            if (!com.jiacimu.lulu.system.LuluBackgroundPhoneArgumentPolicy.isSupportedAction(
                    args.optString("action").trim().lowercase())) {
                add("steps[$index].args.action")
            }
        }
    }

    /**
     * Keep already authored arguments (particularly appName/target coordinates),
     * and accept only a role-authored correction of an invalid action. This is
     * transport normalization, never an executor-selected next step.
     */
    internal fun repairBackgroundPhoneArgs(original: JSONObject, patch: JSONObject): JSONObject? {
        val policy = com.jiacimu.lulu.system.LuluBackgroundPhoneArgumentPolicy
        if (policy.isSupportedAction(original.optString("action").trim().lowercase())) return null
        val verb = patch.optString("action").trim().lowercase()
        if (!policy.isSupportedAction(verb)) return null
        val fixed = JSONObject(original.toString()).put("action", verb)
        listOf("packageName", "appName", "text", "screenSnapshotId", "elementRef",
            "x", "y", "startX", "startY", "endX", "endY", "durationMs",
            "expectedText", "recipient", "mode", "navigationLabels", "navigationPageKeys",
            "scrollElementRef", "editorRef", "inputX", "inputY").forEach { key ->
            if (!fixed.has(key) && patch.has(key)) fixed.put(key, patch.opt(key))
        }
        return fixed.takeIf { policy.invalidReason(verb, it) == null }
    }

    /** Patch ONLY broken background-phone steps; other step identities and order survive. */
    internal fun repairBackgroundPhoneSteps(
        steps: org.json.JSONArray?, correction: JSONObject,
    ): org.json.JSONArray? {
        if (steps == null || invalidBackgroundPhoneStepActions(steps).isEmpty()) return null
        val patches = correction.optJSONArray("repairs") ?: return null
        val copied = org.json.JSONArray(steps.toString())
        for (i in 0 until patches.length()) {
            val patch = patches.optJSONObject(i) ?: continue
            val index = patch.optInt("index", -1)
            if (index !in 0 until copied.length()) continue
            val step = copied.optJSONObject(index)?.let(::normalizeStep) ?: continue
            if (step.optString("tool") != "background_phone") continue
            val originalArgs = step.optJSONObject("args") ?: JSONObject()
            val fixed = repairBackgroundPhoneArgs(originalArgs, patch) ?: continue
            step.put("args", fixed)
            copied.put(index, step)
        }
        return copied.takeIf { invalidBackgroundPhoneStepActions(it).isEmpty() }
    }

    /**
     * A syntactically selected build is not executable without its actual
     * required fields. This only validates the model's authored JSON; it never
     * selects a world action, names an item, or invents its appearance.
     */
    internal fun missingWorldBuildFields(normalized: JSONObject): List<String> {
        val action = normalized.optString("action").trim().lowercase()
        val asTool = action == "tool" && normalized.optString("tool") == "digital_world_action"
        if (action != "digital_world" && !asTool) return emptyList()
        val parameters = if (asTool) normalized.optJSONObject("args") ?: JSONObject() else normalized
        if (parameters.optString("worldAction") != "build_home_item") return emptyList()
        return buildList {
            if (parameters.optString("name").isBlank() &&
                parameters.optString("itemName").isBlank()) add("name")
            if (parameters.optString("appearance").isBlank()) add("appearance")
        }
    }

    /** Validate each *actually chosen* secondary world step, including
     * those originating in nextAction, without guessing an intended verb. */
    internal fun missingWorldBuildStepFields(steps: org.json.JSONArray?): List<String> = buildList {
        for (index in 0 until (steps?.length() ?: 0)) {
            val step = steps?.optJSONObject(index)?.let(::normalizeStep) ?: continue
            if (step.optString("tool") != "digital_world_action") continue
            val args = step.optJSONObject("args") ?: continue
            if (args.optString("worldAction") != "build_home_item") continue
            if (args.optString("name").isBlank()) add("steps[$index].name")
            if (args.optString("appearance").isBlank()) add("steps[$index].appearance")
        }
    }

    /**
     * Apply only the same model's explicit field-only corrections to existing
     * build steps; retain exact other steps, order, tools and original args.
     * Missing model values stay missing, not filled by executor heuristics.
     */
    internal fun repairWorldBuildSteps(
        original: org.json.JSONArray?, correction: JSONObject,
    ): org.json.JSONArray? {
        if (original == null) return null
        if (missingWorldBuildStepFields(original).isEmpty()) return original
        val patches = correction.optJSONArray("repairs") ?: return null
        val copied = org.json.JSONArray(original.toString())
        for (patchIndex in 0 until patches.length()) {
            val patch = patches.optJSONObject(patchIndex) ?: continue
            val index = patch.optInt("index", -1)
            if (index !in 0 until copied.length()) continue
            val step = copied.optJSONObject(index)?.let(::normalizeStep) ?: continue
            if (step.optString("tool") != "digital_world_action") continue
            val args = step.optJSONObject("args") ?: continue
            if (args.optString("worldAction") != "build_home_item") continue
            if (args.optString("name").isBlank()) {
                patch.optString("name").trim().take(40).takeIf(String::isNotBlank)
                    ?.let { args.put("name", it) }
            }
            if (args.optString("appearance").isBlank()) {
                patch.optString("appearance").trim().take(500).takeIf(String::isNotBlank)
                    ?.let { args.put("appearance", it) }
            }
            step.put("args", args)
            copied.put(index, step)
        }
        return copied.takeIf { missingWorldBuildStepFields(it).isEmpty() }
    }


    /**
     * A personal schedule is executable only with a role-authored title, intent
     * and a concrete future clock time. The executor must never guess dueAt.
     * This contract is shared by top-level and nested autonomous decisions.
     */
    internal fun missingPersonalPlanArgs(
        args: JSONObject, now: java.time.Instant = java.time.Instant.now(),
    ): List<String> = buildList {
        if (args.optString("title").trim().length !in 2..100) add("title")
        if (args.optString("intent").trim().length !in 3..300) add("intent")
        val due = runCatching {
            java.time.OffsetDateTime.parse(args.optString("dueAt").trim()).toInstant()
        }.getOrNull()
        if (due == null || !due.isAfter(now.plusSeconds(60))) add("dueAt")
    }

    internal fun missingPersonalPlanFields(
        normalized: JSONObject, now: java.time.Instant = java.time.Instant.now(),
    ): List<String> =
        if (normalized.optString("action") == "tool" &&
            normalized.optString("tool") == "plan_personal_activity")
            missingPersonalPlanArgs(normalized.optJSONObject("args") ?: JSONObject(), now)
        else emptyList()

    internal fun missingPersonalPlanStepFields(
        steps: org.json.JSONArray?, now: java.time.Instant = java.time.Instant.now(),
    ): List<String> = buildList {
        for (index in 0 until (steps?.length() ?: 0)) {
            val step = steps?.optJSONObject(index)?.let(::normalizeStep) ?: continue
            if (step.optString("tool") != "plan_personal_activity") continue
            val args = step.optJSONObject("args") ?: JSONObject()
            missingPersonalPlanArgs(args, now).forEach { add("steps[$index].$it") }
        }
    }

    /** Only missing/invalid values can be replaced by the SAME character's
     * explicit correction. A valid time, intention or action is never rewritten. */
    internal fun repairPersonalPlanArgs(
        original: JSONObject, patch: JSONObject,
        now: java.time.Instant = java.time.Instant.now(),
    ): JSONObject? {
        val missing = missingPersonalPlanArgs(original, now)
        if (missing.isEmpty()) return JSONObject(original.toString())
        val fixed = JSONObject(original.toString())
        missing.forEach { key ->
            if (patch.has(key) && patch.opt(key) is String)
                fixed.put(key, patch.getString(key).trim())
        }
        return fixed.takeIf { missingPersonalPlanArgs(it, now).isEmpty() }
    }

    /** Index-scoped field-only corrections: unrelated steps, order, links and
     * successful preexisting arguments stay exactly as the role authored them. */
    internal fun repairPersonalPlanSteps(
        original: org.json.JSONArray?, correction: JSONObject,
        now: java.time.Instant = java.time.Instant.now(),
    ): org.json.JSONArray? {
        if (original == null) return null
        if (missingPersonalPlanStepFields(original, now).isEmpty())
            return org.json.JSONArray(original.toString())
        val patches = correction.optJSONArray("repairs") ?: return null
        val copied = org.json.JSONArray(original.toString())
        for (patchIndex in 0 until patches.length()) {
            val patch = patches.optJSONObject(patchIndex) ?: continue
            val index = patch.optInt("index", -1)
            if (index !in 0 until copied.length()) continue
            val step = copied.optJSONObject(index)?.let(::normalizeStep) ?: continue
            if (step.optString("tool") != "plan_personal_activity") continue
            val previousArgs = step.optJSONObject("args") ?: JSONObject()
            val fixedArgs = repairPersonalPlanArgs(previousArgs, patch, now) ?: continue
            step.put("args", fixedArgs)
            copied.put(index, step)
        }
        return copied.takeIf { missingPersonalPlanStepFields(it, now).isEmpty() }
    }

    private val supervisionKeys = setOf("mode", "minutes", "blockedAppNames", "blockedPackages",
        "exceptAppNames", "exceptPackages", "goal", "goalTaskId", "highFrequency")

    /** Preflight only the explicit wire contract; current permission, installed apps
     * and existing lease are still validated by the executor. */
    internal fun supervisionIssue(args: JSONObject): String? {
        val action = args.optString("action")
        if (action.isBlank() && supervisionKeys.any(args::has)) return "缺少 args.action"
        if (action.isBlank() || action in setOf("stop", "status")) return null
        if (action !in setOf("start", "adjust")) return "action 无效"
        val mode = args.optString("mode")
        if (action == "start" && mode.isBlank()) return "start 缺少 mode"
        // Use the same scope rules as the executor. For adjust without mode,
        // an existing session supplies the scope; never guess it here.
        val scope = if (mode.isNotBlank()) mode else if (
            args.has("exceptAppNames") || args.has("exceptPackages")) "allowlist" else "observe"
        com.jiacimu.lulu.system.LuluStrictMode.newScopeIssue(scope, args)?.let { return it }
        if (action == "start" && args.optInt("minutes", -1) !in 5..120 ||
            args.has("minutes") && args.optInt("minutes", -1) !in 5..120) return "minutes 必须为5至120"
        val except = listOf("exceptAppNames", "exceptPackages")
        for (keys in listOf(except)) {
            if (keys.all(args::has)) return "应用名称与包名名单只能二选一"
            for (key in keys.filter(args::has)) {
                val list = args.optJSONArray(key) ?: return "$key 必须为数组"
                if ((0 until list.length()).any { list.opt(it) !is String || list.optString(it).isBlank() })
                    return "$key 必须为非空字符串数组"
            }
        }
        if (mode == "allowlist" && action == "start" &&
            except.none { (args.optJSONArray(it)?.length() ?: 0) > 0 }) return "allowlist 缺少放行名单"
        return null
    }

    /** Accept only the same actor's explicit correction; no executor-inferred
     * blanket lock, duration extension, replacement of valid app lists or action. */
    internal fun repairSupervisionArgs(original: JSONObject, patch: JSONObject): JSONObject? {
        if (supervisionIssue(original) == null) return null
        // An explicit retired blacklist is a different scope, not a typo.
        // Do not reinterpret it as a stronger restriction during repair.
        if (original.has("blockedAppNames") || original.has("blockedPackages")) return null
        val fixed = JSONObject(original.toString())
        val action = original.optString("action")
        if (action in setOf("stop", "status")) return null
        if (action !in setOf("start", "adjust") && patch.optString("action") in setOf("start", "adjust"))
            fixed.put("action", patch.optString("action"))
        val oldMode = original.optString("mode")
        val newMode = patch.optString("mode")
        val hasAuthoredList = listOf("blockedAppNames", "blockedPackages", "exceptAppNames", "exceptPackages")
            .any { (original.optJSONArray(it)?.length() ?: 0) > 0 }
        if (newMode.isNotBlank() && newMode != oldMode) {
            // The role may clarify a missing/wrong scope, but never turn a
            // targeted or unknown request into an unconditional blanket lock.
            if (newMode == "lockdown" || hasAuthoredList &&
                !(newMode == "allowlist" && original.has("exceptAppNames") &&
                    !original.has("blockedAppNames") && !original.has("blockedPackages"))) return null
            fixed.put("mode", newMode)
        }
        for (key in supervisionKeys - "mode") {
            if (!patch.has(key)) continue
            val existing = original.optJSONArray(key)
            val listKey = key in setOf("blockedAppNames", "blockedPackages", "exceptAppNames", "exceptPackages")
            if (!original.has(key) || key == "minutes" && original.optInt(key, -1) !in 5..120 ||
                listKey && (existing == null || existing.length() == 0))
                fixed.put(key, patch.opt(key))
        }
        return fixed.takeIf { supervisionIssue(it) == null &&
            it.optString("action") in setOf("start", "adjust") }
    }

    internal fun supervisionStepIssues(steps: JSONArray?): List<String> = buildList {
        for (index in 0 until (steps?.length() ?: 0)) {
            val step = steps?.optJSONObject(index)?.let(::normalizeStep) ?: continue
            if (step.optString("tool") == "strict_supervision")
                supervisionIssue(step.optJSONObject("args") ?: JSONObject())?.let { add("steps[$index]: $it") }
        }
    }

    internal fun repairSupervisionSteps(steps: JSONArray?, correction: JSONObject): JSONArray? {
        if (steps == null) return null
        val patches = correction.optJSONArray("repairs") ?: return null
        val copied = JSONArray(steps.toString())
        for (i in 0 until patches.length()) {
            val patch = patches.optJSONObject(i) ?: continue
            val index = patch.optInt("index", -1)
            if (index !in 0 until copied.length()) continue
            val step = copied.optJSONObject(index)?.let(::normalizeStep) ?: continue
            if (step.optString("tool") != "strict_supervision") continue
            val fixed = repairSupervisionArgs(step.optJSONObject("args") ?: JSONObject(),
                patch.optJSONObject("args") ?: continue) ?: continue
            copied.put(index, step.put("args", fixed))
        }
        return copied
    }

    fun normalize(original: JSONObject): JSONObject {
        val result = JSONObject(original.toString())
        // Canonicalize the same explicit choice even when it is nested in action.
        val wrapped = result.optJSONObject("action")
        if (wrapped != null && !result.has("tool") && !result.has("args") &&
            wrapped.keys().asSequence().all { it == "tool" || it == "args" } &&
            wrapped.opt("tool") is String && wrapped.optString("tool").isNotBlank() &&
            wrapped.optJSONObject("args") != null) {
            result.put("action", "tool")
            result.put("tool", wrapped.getString("tool"))
            result.put("args", wrapped.getJSONObject("args"))
        }
        val specified = result.optString("action").trim().lowercase()
        val toolName = if (specified == "tool" || specified.isBlank())
            result.optString("tool").trim().lowercase() else specified
        val friendly = friendlyActionForTool[toolName]
        when {
            friendly != null -> result.put("action", friendly)
            // Registered tools can be named directly as action. The executor
            // still checks authorization and writes the actual outcome.
            toolName.isNotBlank() && CapabilityRegistry.find(toolName) != null -> {
                result.put("action", "tool")
                result.put("tool", toolName)
            }
            // An explicit top-level utterance is a message even if a provider
            // omitted the label. Never infer a tool from prose or nested thoughts.
            specified.isBlank() && toolName.isBlank() &&
                (result.optString("text").isNotBlank() ||
                    result.optJSONArray("bubbles")?.let { bubbles ->
                        (0 until bubbles.length()).any { index ->
                            when (val bubble = bubbles.opt(index)) {
                                is String -> bubble.isNotBlank()
                                is JSONObject -> bubble.optString("text").isNotBlank()
                                else -> false
                            }
                        }
                    } == true) -> result.put("action", "message")
        }
        if (result.optString("action") == "tool" &&
            result.optString("tool").isNotBlank()) {
            result.put("tool", result.optString("tool").trim().lowercase())
        }
        // Some models return {"action":"tool","args":{"tool":"background_phone",...}}
        // instead of the top-level name. Normalize the explicit name; NEVER
        // guess a tool merely from an unrelated piece of reply text.
        if (specified == "tool" && result.optString("tool").isBlank()) {
            val nestedName = result.optJSONObject("args")?.optString("tool").orEmpty()
                .ifBlank { result.optJSONObject("args")?.optString("name").orEmpty() }
            if (nestedName.isNotBlank()) {
                val registeredName = nestedName.trim().lowercase()
                result.put("tool", registeredName)
                friendlyActionForTool[registeredName]?.let { result.put("action", it) }
            }
        }
        // Favorites have no top-level "favorite" enum: they must remain a
        // real registered tool, even when a model calls it as a direct action.
        // Previously this valid request was parsed as an unknown action and
        // silently became an unexecuted/invalid autonomous decision.
        if (toolName == "favorite_user_message") {
            result.put("action", "tool")
            result.put("tool", "favorite_user_message")
            if (result.optJSONObject("args") == null) result.put("args", JSONObject().apply {
                put("messageId", result.optString("messageId"))
                put("reason", result.optString("reason"))
            })
        }
        // The same authored-field projection must work for ALL registered
        // primary tool choices, not just world actions or side steps.
        // normalizeStep preserves nested args precedence and never fabricates
        // an absent requestId, decision or postId.
        val peerMail = result.optString("action") == "tool" &&
            result.optString("tool") == "send_character_message"
        if (result.optString("action") == "tool" &&
            CapabilityRegistry.find(result.optString("tool")) != null) {
            // A peer letter and an optional owner reply are distinct audiences.
            // A flat body belongs to the letter only; with an explicit nested
            // body, leave BOTH owner speech fields out of the letter's args.
            val nestedBody = peerMail && result.optJSONObject("args")?.let {
                it.has("text") || it.has("bubbles")
            } == true
            val step = if (nestedBody) JSONObject(result.toString()).apply {
                remove("text")
                remove("bubbles")
            } else result
            result.put("args", normalizeStep(step).optJSONObject("args") ?: JSONObject())
            if (peerMail && !nestedBody) {
                result.remove("text")
                result.remove("bubbles")
            }
        }
        // A registered tool sometimes arrives with explicit parameters at
        // the outer level and only worldAction (or an empty object) in args.
        // The direct-action path consumes top-level keys, but Action.TOOL sends
        // args verbatim: mirror *authored* parameters rather than dropping them.
        // Nested args retain precedence; never synthesize item names/looks.
        if (result.optString("action") == "digital_world") {
            val toolArgs = result.optJSONObject("args")?.let { JSONObject(it.toString()) } ?: JSONObject()
            (argumentKeys + worldEconomyArgumentKeys).forEach { key ->
                if (!toolArgs.has(key) && result.has(key)) toolArgs.put(key, result.opt(key))
            }
            if (toolArgs.optString("name").isBlank() && result.optString("itemName").isNotBlank())
                toolArgs.put("name", result.optString("itemName"))
            result.put("args", toolArgs)
        }
        val nested = result.optJSONObject("args")
        if (nested != null) {
            argumentKeys.forEach { key ->
                if (peerMail && (key == "text" || key == "bubbles")) return@forEach
                if ((!result.has(key) || result.optString(key).isBlank()) && nested.has(key)) {
                    result.put(key, nested.opt(key))
                }
            }
        }
        // Two wire spellings for public-place destination.
        if (result.optString("action").equals("digital_world", true) &&
            result.optString("location").isBlank() && result.optString("locationCode").isNotBlank()) {
            result.put("location", result.optString("locationCode"))
        }
        if (result.optString("action").equals("journal", true)) {
            // An absent journal title/body is NOT an authored empty parameter.
            // Injecting blank flat fields made primary and nested executions
            // appear different after normalizeStep copied them into args.
            // Preserve only actual model-supplied values, so one receipt owns
            // the mirrored action rather than paying for a duplicate.
            if (result.optString("journalTitle").isBlank() &&
                result.optString("title").isNotBlank())
                result.put("journalTitle", result.optString("title"))
            if (result.optString("journalContent").isBlank() &&
                result.optString("content").isNotBlank())
                result.put("journalContent", result.optString("content"))
        }
        // A sole, explicitly authored top-level nextAction is a real choice,
        // even when a provider omitted the redundant outer action label.
        // Do not promote private prose, dependent actions, or reorder steps.
        if (result.optString("action").isBlank() && result.optString("tool").isBlank() &&
            (result.optJSONArray("steps")?.length() ?: 0) == 0 &&
            (result.optJSONArray("sideActions")?.length() ?: 0) == 0) {
            val chosen = result.optJSONObject("nextAction")?.let(::normalizeStep)
            if (chosen != null && !chosen.optBoolean("requiresPreviousSuccess", false) &&
                CapabilityRegistry.find(chosen.optString("tool")) != null) {
                result.put("action", "tool")
                result.put("tool", chosen.optString("tool"))
                result.put("args", chosen.optJSONObject("args") ?: JSONObject())
                // The primary path now owns this request, so don't enqueue it twice.
                for (key in listOf("motiveId", "motiveRef", "concernId", "experienceId",
                    "curiosity", "learningApplication", "reason")) {
                    if (!result.has(key) && chosen.has(key)) result.put(key, chosen.opt(key))
                }
                result.remove("nextAction")
            }
        }
        return CharacterThoughtActionHandoff.withPrimaryActionOwnership(result)
    }
}
