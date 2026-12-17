package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import com.jiacimu.lulu.core.MemoryEntry
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.Duration
import kotlin.math.exp
import kotlin.math.abs

/**
 * Role-authored, bounded data-only programs. No eval, reflection, I/O, external
 * calls, permissions, Android context or arbitrary code execution.
 * Stored inside the existing character life record, not a separate personality.
 */
internal object SelfWorkshop {
    private val identifier = Regex("[A-Za-z][A-Za-z0-9_]{0,31}")
    private val operators = setOf("+", "-", "*", "/", "min", "max", "abs")

    internal fun calculate(program: JSONArray, inputs: JSONObject): Double {
        require(program.length() in 1..64 && inputs.length() <= 16) { "程序或输入超出限制" }
        val stack = mutableListOf<Double>()
        fun push(value: Double) {
            require(value.isFinite() && abs(value) <= 1e15) { "数值超出安全范围" }
            stack.add(value)
        }
        fun pop(): Double {
            require(stack.isNotEmpty()) { "表达式缺少操作数" }
            return stack.removeAt(stack.lastIndex)
        }
        for (i in 0 until program.length()) {
            when (val item = program.get(i)) {
                is Number -> push(item.toDouble())
                is String -> {
                    if (item in operators) {
                        val b = pop()
                        if (item == "abs") push(abs(b))
                        else {
                            val a = pop()
                            push(when (item) {
                                "+" -> a + b
                                "-" -> a - b
                                "*" -> a * b
                                "/" -> { require(b != 0.0) { "不能除以零" }; a / b }
                                "min" -> minOf(a,b)
                                else -> maxOf(a,b)
                            })
                        }
                    } else {
                        require(identifier.matches(item)) { "不支持的指令" }
                        val value = inputs.opt(item)
                        require(value is Number) { "缺少数字输入：" + item }
                        push(value.toDouble())
                    }
                }
                else -> error("只支持数值、变量和指定算术指令")
            }
        }
        require(stack.size == 1) { "表达式必须只留下一个结果" }
        return stack.single()
    }

    private fun evaluateSamples(program: JSONArray, tests: JSONArray): List<JSONObject> {
        require(tests.length() in 2..8 && tests.toString().length <= 8192 && program.toString().length <= 2048)
        return (0 until tests.length()).map { index ->
            val test = tests.getJSONObject(index)
            val inputs = test.getJSONObject("inputs")
            val expected = (test.get("expected") as? Number)?.toDouble() ?: error("期望结果必须是数字")
            require(expected.isFinite()) { "期望结果必须为有限数字" }
            val outcome = JSONObject().put("sample", index + 1).put("expected", expected)
            runCatching { calculate(program, inputs) }.fold(
                onSuccess = { actual -> outcome.put("actual", actual)
                    .put("passed", abs(actual - expected) <= 1e-8 * maxOf(1.0, abs(expected))) },
                onFailure = { error -> outcome.put("passed", false)
                    .put("error", error.message.orEmpty().take(160)) },
            )
        }
    }

    private fun ok(summary: String) = JSONObject().put("success", true)
        .put("status", "succeeded").put("summary", summary)

    private fun arr(root: JSONObject, key: String): JSONArray =
        root.optJSONArray(key) ?: JSONArray()

    private fun rows(array: JSONArray): List<JSONObject> =
        (0 until array.length()).mapNotNull(array::optJSONObject)

    /** Cheap intuition catalogue: titles/purposes only, no programs or memories. */
    internal fun decisionContext(root: JSONObject, role: String? = null): String = listOf(WorkshopHtmlWorks.context(root, role?.let(WorkshopHtmlWorks::deliveredForRole).orEmpty(), limit = 10),
        rows(arr(root,"workshopTools")).filterNot { it.optBoolean("retired") }
            .takeLast(12).mapNotNull { item ->
                val history = item.optJSONArray("versions") ?: return@mapNotNull null
                val version = history.optJSONObject(history.length()-1) ?: return@mapNotNull null
                version.optString("title").take(36) + "：" + version.optString("purpose").take(70)
            }.joinToString("；")).filter(String::isNotBlank).joinToString("；").take(1500)

    internal fun workDeliveryContext(role: String, root: JSONObject, detailed: Boolean = true): String =
        (if (detailed) WorkshopHtmlWorks.context(root, WorkshopHtmlWorks.deliveredForRole(role))
        else WorkshopHtmlWorks.passiveDeliveryContext(root, WorkshopHtmlWorks.deliveredForRole(role)))
            .takeIf(String::isNotBlank)?.let {
            "【本人作品实际私聊送达状态（以当前卡片记录为准，旧记忆和发布状态不能证明发送；打开未知不代表未打开；用户明确说看过是本人反馈，不代表已读完或喜欢）】\n$it"
        }.orEmpty()

    internal fun context(role: String, root: JSONObject): String {
        val tools = rows(arr(root,"workshopTools")).filterNot { it.optBoolean("retired") }.takeLast(4)
        val works = workDeliveryContext(role, root)
        if (tools.isEmpty()) return works
        return works + "\n" + tools.joinToString("\n",prefix="【本人已研发的工具】\n") {
            val versions = it.getJSONArray("versions")
            val current = versions.getJSONObject(versions.length()-1)
            "id=" + it.optString("id") + "；" + current.optString("title").take(80) +
                "；用途=" + current.optString("purpose").take(120)
        }
    }

    internal fun execute(role: String, root: JSONObject, args: JSONObject): Pair<JSONObject, Boolean> {
        val op = args.getString("op")
        if (op.startsWith("work_")) return WorkshopHtmlWorks.execute(root,args)
        val tools = arr(root, "workshopTools")
        val links = arr(root, "workshopLinks")
        val rules = arr(root, "workshopRules")
        val memoryCues = arr(root,"workshopMemoryCues")
        val id = args.optString("id").trim()
        val found = rows(tools).firstOrNull { it.optString("id") == id }
        val versions = found?.optJSONArray("versions")
        val current = versions?.optJSONObject(versions.length() - 1)
        when (op) {
            "list" -> {
                val list = JSONArray()
                rows(tools).forEach { item ->
                    val all = item.optJSONArray("versions") ?: return@forEach
                    val last = all.optJSONObject(all.length()-1) ?: return@forEach
                    list.put(JSONObject().put("id",item.optString("id"))
                        .put("title",last.optString("title")).put("purpose",last.optString("purpose"))
                        .put("version",all.length()).put("retired",item.optBoolean("retired")))
                }
                return ok("已读取本人研发工具目录").put("tools",list)
                    .put("links", JSONArray(rows(links).map { JSONObject().put("from", it.optString("from")).put("to", it.optString("to")) }))
                    .put("rules", rules)
                    .put("memoryCueIds",JSONArray(rows(memoryCues).map { it.optString("id") })) to false
            }
            "audit" -> {
                val issues = JSONArray()
                PersonalMemoryRecall.audit(role, root, issues)
                ExperienceApplicationPolicy.audit(role, root, issues)
                return ok("已检查来源完整性；仅列问题，不删除原始记录")
                    .put("issueCount",issues.length()).put("issues",JSONArray(rows(issues).take(20))) to false
            }
            "memory_cue_set", "memory_cue_clear", "memory_search", "memory_read", "link", "unlink" ->
                return PersonalMemoryRecall.execute(role, root, args)
            "rule_create", "rule_retire" ->
                return ExperienceApplicationPolicy.execute(role, root, args)
            "test" -> {
                val outcomes = evaluateSamples(args.getJSONArray("program"), args.getJSONArray("tests"))
                return ok("已实际试算样例")
                    .put("passed", outcomes.all { it.getBoolean("passed") })
                    .put("samples", JSONArray(outcomes)) to false
            }
            "create", "revise", "rollback" -> {
                require(if (op == "create") id.isBlank() && tools.length() < 32 else found != null && !found.optBoolean("retired"))
                require((versions?.length() ?: 0) < 20) { "版本数已达上限" }
                val next = if (op == "rollback") {
                    val old = versions!!.getJSONObject(args.getInt("version") - 1)
                    JSONObject(old.toString())
                } else {
                    val title = args.getString("title").trim()
                    val purpose = args.getString("purpose").trim()
                    require(title.length in 1..80 && purpose.length in 1..240)
                    val program = args.getJSONArray("program")
                    val tests = args.getJSONArray("tests")
                    val failure = evaluateSamples(program, tests).firstOrNull { !it.getBoolean("passed") }
                    require(failure == null) {
                        "样例 ${failure?.optInt("sample")} 失败，候选未保存：" +
                            (failure?.opt("actual") ?: failure?.optString("error"))
                    }
                    JSONObject().put("title",title).put("purpose",purpose)
                        .put("program",program).put("tests",tests)
                }
                next.put("savedAt",Instant.now().toString())
                val item = found ?: JSONObject().put("id",java.util.UUID.randomUUID().toString())
                    .put("versions",JSONArray()).put("retired",false).also { tools.put(it) }
                val history = item.getJSONArray("versions")
                history.put(next)
                root.put("workshopTools",tools)
                return ok("已保存经过样例测试的工具版本（样例通过不代表所有输入均正确）")
                    .put("id",item.getString("id")).put("version",history.length()) to true
            }
            "read" -> {
                require(found != null && current != null)
                return ok("已读取本人工具定义").put("tool",found) to false
            }
            "run" -> {
                require(found != null && current != null && !found.optBoolean("retired")) { "工具不存在或已停用" }
                val value = calculate(current.getJSONArray("program"),args.getJSONObject("inputs"))
                return ok("已在本地实际计算").put("id",id).put("version",versions!!.length()).put("value",value) to false
            }
            "retire" -> {
                require(found != null)
                found.put("retired",true)
                root.put("workshopTools",tools)
                return ok("已停用工具，保留原版本") to true
            }
            else -> error("未知工坊操作")
        }
    }
}
