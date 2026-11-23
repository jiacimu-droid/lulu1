package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.time.Instant
import java.util.UUID

/** Local, role-owned opportunity log. No customer contact, contract, payment or LLM call. */
internal object GigWorkLedger {
    private const val STORE = "lulu_gig_work_v1"
    private const val MAX_CENTS = 100_000_000L
    private val writable = setOf("researching", "drafting", "ready_for_review", "paused", "closed")

    private fun key(id: String) = "projects:" + id
    private fun prefs(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
    private fun load(context: Context, id: String): JSONArray =
        runCatching { JSONArray(prefs(context).getString(key(id), "[]")) }.getOrElse { JSONArray() }
    private fun save(context: Context, id: String, rows: JSONArray) {
        check(prefs(context).edit().putString(key(id), rows.toString()).commit()) { "接单记录保存失败" }
    }
    private fun error(message: String, status: String = "failed") = JSONObject()
        .put("success", false).put("status", status).put("summary", message)
    private fun project(rows: JSONArray, id: String): JSONObject? =
        (0 until rows.length()).mapNotNull(rows::optJSONObject).firstOrNull {
            it.optString("id") == id
        }
    private fun validUrl(url: String) = runCatching {
        val uri = URI(url)
        uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
            uri.host!!.contains(".") && uri.userInfo == null
    }.getOrDefault(false)

    /** Pure calculation. Prices are owner's estimates, NOT measured provider billing. */
    internal fun estimate(args: JSONObject): JSONObject {
        val offered = args.optLong("offeredCents", -1)
        val other = args.optLong("otherCostCents", 0)
        val budget = args.optLong("modelBudgetCents", 0)
        if (offered !in 0..MAX_CENTS || other !in 0..MAX_CENTS || budget !in 0..MAX_CENTS)
            return error("请输入合理的人民币分数报价、其他费用和模型预算")
        val calls = listOf("hydrogenCalls", "neonCalls", "carbonCalls").map { args.optInt(it, 0) }
        if (calls.any { it !in 0..10000 }) return error("模型调用次数超出估算范围")
        val model = calls[0] * 4L + calls[1] * 10L + calls[2] * 20L
        return JSONObject().put("success", true)
            .put("offeredCents", offered).put("estimatedModelCents", model)
            .put("otherCostCents", other).put("estimatedBalanceCents", offered - other - model)
            .put("modelBudgetCents", budget).put("overModelBudget", budget > 0 && model > budget)
            .put("assumptions", "Hydrogen 4分、Neon 10分、Carbon 20分/次，仅估算；" +
                "不含未填写的平台费用、税费、人工、返工、退款；不是实际模型账单")
    }

    fun execute(context: Context, characterId: String, args: JSONObject): JSONObject {
        val rows = load(context, characterId)
        return when (args.optString("op", "list").lowercase()) {
            "list" -> JSONObject().put("success", true).put("status", "succeeded")
                .put("projects", JSONArray().apply {
                    for (i in 0 until minOf(rows.length(), 12))
                        rows.optJSONObject(i)?.let(::put)
                }).put("summary", "只是本地接单记录，候选不等于成交，成本估算不等于实付")
            "evaluate" -> {
                val title = args.optString("title").trim().take(120)
                val url = args.optString("sourceUrl").trim().take(900)
                if (title.isBlank() || !validUrl(url)) return error("需要任务标题和真实 HTTPS 来源链接")
                val estimate = estimate(args)
                if (!estimate.optBoolean("success")) return estimate
                val existing = (0 until rows.length()).mapNotNull(rows::optJSONObject)
                    .firstOrNull { it.optString("sourceUrl") == url }
                if (existing != null) return JSONObject().put("success", true)
                    .put("status", "succeeded").put("alreadyRecorded", true)
                    .put("project", existing).put("summary", "来源已记录，没有重复新建")
                val evidenceId = args.optString("sourceEvidenceId").trim().take(160)
                val evidence = evidenceId.takeIf(String::isNotBlank)
                    ?.let { SharedExperienceTimeline.eventsByIds(characterId, listOf(it)).firstOrNull() }
                    ?.takeIf { event ->
                        event.evidenceKind == EventEvidenceKind.ToolResult &&
                            !event.occurredAt.isAfter(Instant.now().plusSeconds(120)) &&
                            !event.occurredAt.isBefore(Instant.now().minusSeconds(7 * 86400L))
                    }
                if (evidenceId.isNotBlank() && evidence == null)
                    return error("来源证据ID不是本角色近期真实工具回执，拒绝伪造出处")
                val now = Instant.now().toString()
                val entry = JSONObject()
                    .put("id", UUID.randomUUID().toString()).put("title", title)
                    .put("sourceUrl", url)
                    .put("sourceEvidenceId", evidence?.id.orEmpty())
                    .put("sourceEvidenceLinked", evidence != null)
                    .put("requirements", args.optString("requirements").trim().take(800))
                    .put("state", "candidate").put("ownerApproved", false)
                    .put("paymentConfirmedByOwner", false)
                    .put("createdAt", now).put("updatedAt", now)
                    .put("costEstimate", estimate)
                val next = JSONArray().put(entry)
                for (i in 0 until minOf(rows.length(), 59)) rows.optJSONObject(i)?.let(next::put)
                save(context, characterId, next)
                JSONObject().put("success", true).put("status", "succeeded")
                    .put("project", entry)
                    .put("summary", "已保存待主人审核的机会与费用估算；来源证据" +
                        (if (evidence == null) "未关联，尚需核对" else "已关联本人真实观察回执") +
                        "；未联系客户、未签约、未收款")
            }
            "progress" -> {
                val state = args.optString("state").trim().lowercase()
                if (state !in writable) return error("模型只能记研究、草稿、待审核、暂停或关闭，不能自报成交/到账")
                val target = project(rows, args.optString("projectId"))
                    ?: return error("找不到这条属于本角色的机会")
                if (target.optBoolean("paymentConfirmedByOwner"))
                    return error("已确认到账的记录不可由角色改写")
                if (state in setOf("drafting", "ready_for_review") && !target.optBoolean("ownerApproved"))
                    return error("主人尚未批准投入本单，不能声称开工/完成", "waiting_user")
                target.put("state", state).put("updatedAt", Instant.now().toString())
                    .put("progressNote", args.optString("note").trim().take(700))
                save(context, characterId, rows)
                JSONObject().put("success", true).put("status", "succeeded")
                    .put("project", target)
                    .put("summary", "仅保存本地进度，没有替客户验收或外部交付")
            }
            else -> error("支持 op=list|evaluate|progress；不支持自动投标、签约、收款")
        }
    }

    fun listProjects(context: Context, characterId: String, limit: Int = 6): List<JSONObject> {
        val rows = load(context, characterId)
        return (0 until minOf(rows.length(), limit)).mapNotNull(rows::optJSONObject)
    }

    /** Only the human-facing settings UI calls these, not the model's tool. */
    fun ownerDecision(context: Context, characterId: String, id: String, approve: Boolean): Boolean {
        val rows = load(context, characterId)
        val target = project(rows, id) ?: return false
        if (target.optBoolean("paymentConfirmedByOwner")) return false
        target.put("ownerApproved", approve)
            .put("state", if (approve) "approved_for_work" else "paused")
            .put("updatedAt", Instant.now().toString())
        save(context, characterId, rows)
        return true
    }

    fun ownerConfirmReceipt(context: Context, characterId: String,
        id: String, cents: Long): Boolean {
        if (cents !in 1..MAX_CENTS) return false
        val rows = load(context, characterId)
        val target = project(rows, id) ?: return false
        if (!target.optBoolean("ownerApproved") || target.optBoolean("paymentConfirmedByOwner"))
            return false
        target.put("paymentConfirmedByOwner", true)
            .put("receivedCents", cents).put("state", "owner_confirmed_received")
            .put("ownerConfirmedAt", Instant.now().toString())
            .put("updatedAt", Instant.now().toString())
        save(context, characterId, rows)
        return true
    }

    fun modelContext(context: Context, characterId: String): String {
        val recent = listProjects(context, characterId, 5)
        if (recent.isEmpty()) return "【接单记录】暂无已保存机会/真实收入，须先查真实来源。"
        return buildString {
            appendLine("【本人本地接单项目簿｜候选不等于成交】")
            recent.forEach {
                val estimate = it.optJSONObject("costEstimate") ?: JSONObject()
                appendLine("项目ID=" + it.optString("id") + "；" + it.optString("title").take(40) +
                    "；状态=" + it.optString("state") +
                    "；有本人来源回执=" + it.optBoolean("sourceEvidenceLinked") +
                    "；主人批准=" + it.optBoolean("ownerApproved") +
                    "；主人确认到账=" + it.optBoolean("paymentConfirmedByOwner") +
                    "；预计模型费用=" + estimate.optLong("estimatedModelCents") + "分" +
                    "；链接=" + it.optString("sourceUrl").take(100))
            }
            appendLine("只有主人亲自确认到账才可说赚到了钱；草稿和报价不等于真实交付。")
        }.trim()
    }
}
