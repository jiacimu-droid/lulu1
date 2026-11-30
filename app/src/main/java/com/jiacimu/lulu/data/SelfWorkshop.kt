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

    private fun ok(summary: String) = JSONObject().put("success", true)
        .put("status", "succeeded").put("summary", summary)

    private fun arr(root: JSONObject, key: String): JSONArray =
        root.optJSONArray(key) ?: JSONArray()

    private fun rows(array: JSONArray): List<JSONObject> =
        (0 until array.length()).mapNotNull(array::optJSONObject)

    private fun fingerprint(memory: MemoryEntry): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest((memory.source + "\n" + memory.content).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun validMemories(role: String): List<MemoryEntry> {
        val all = LuluRepositories.memory.snapshot(role)
        val valid = liveMemoryIds(all, role)
        return all.filter { it.characterId == role && it.id in valid &&
            it.canRecallProactively && !it.isCoreMemory() && MemoryValidityStore.isActive(it.id) &&
            DigitalLifeProfileStore.allowsTimestamp(role, it.occurredAt ?: it.createdAt) }
    }

    // Only currently valid candidates can be reached. An authored association is
    // a recall suggestion, not proof of causation or an automatic action.
    fun associations(root: JSONObject, memories: List<MemoryEntry>, seeds: List<MemoryEntry>,
                     now: Instant): List<MemoryAssociationHit> {
        val byId = memories.associateBy { it.id }
        val seedIds = seeds.take(8).mapTo(hashSetOf()) { it.id }
        return rows(arr(root, "workshopLinks")).mapNotNull { link ->
            val from = byId[link.optString("from")] ?: return@mapNotNull null
            val to = byId[link.optString("to")] ?: return@mapNotNull null
            if (from.id !in seedIds || to.id in seedIds ||
                fingerprint(from) != link.optString("fromRevision") ||
                fingerprint(to) != link.optString("toRevision")) return@mapNotNull null
            val at = runCatching { Instant.parse(link.optString("updatedAt")) }.getOrNull()
                ?: return@mapNotNull null
            val age = Duration.between(at, now).toDays().coerceAtLeast(0)
            if (exp(-age / 45.0) < 0.2) return@mapNotNull null
            MemoryAssociationHit(to, from.id, "本人主动建立的联想（非事实因果）", 1)
        }.distinctBy { it.memory.id }.take(4)
    }

    internal fun execute(role: String, root: JSONObject, args: JSONObject): Pair<JSONObject, Boolean> {
        val op = args.getString("op")
        val tools = arr(root, "workshopTools")
        val links = arr(root, "workshopLinks")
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
                    .put("links", JSONArray(rows(links).map { JSONObject().put("from", it.optString("from")).put("to", it.optString("to")) })) to false
            }
            "memory_search" -> {
                val query = args.getString("query").trim()
                require(query.length in 1..160)
                val hits = MemoryAssociationPolicy.localRelevant(validMemories(role), query, 8)
                val result = JSONArray()
                hits.forEach { result.put(JSONObject().put("id",it.id).put("content",it.content.take(350))) }
                return ok("已本地检索有效记忆").put("memories",result) to false
            }
            "link", "unlink" -> {
                val from = args.getString("from")
                val to = args.getString("to")
                require(from != to && from.isNotBlank() && to.isNotBlank())
                val remaining = rows(links).filterNot { it.optString("from")==from && it.optString("to")==to }
                if (op == "unlink") {
                    root.put("workshopLinks", JSONArray(remaining))
                    return ok("已撤下本人联想").put("changed",remaining.size != links.length()) to (remaining.size != links.length())
                }
                val all = validMemories(role).associateBy { it.id }
                val a = all[from] ?: error("起点不是本角色有效记忆")
                val b = all[to] ?: error("终点不是本角色有效记忆")
                val why = args.getString("why").trim()
                require(why.length in 1..240 && remaining.size < 64)
                val next = JSONObject().put("from",from).put("to",to).put("why",why)
                    .put("fromRevision",fingerprint(a)).put("toRevision",fingerprint(b))
                    .put("updatedAt",Instant.now().toString())
                root.put("workshopLinks",JSONArray(remaining + next))
                return ok("已建立本人联想；相关起点被召回时可提供目标记忆，不会自动执行行动") to true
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
                    require(tests.length() in 2..8 && tests.toString().length <= 8192 && program.toString().length <= 2048)
                    for (i in 0 until tests.length()) {
                        val case = tests.getJSONObject(i)
                        val expected = case.get("expected") as? Number ?: error("期望结果必须是数字")
                        val actual = calculate(program, case.getJSONObject("inputs"))
                        require(expected.toDouble().isFinite() &&
                            abs(actual - expected.toDouble()) <= 1e-8 * maxOf(1.0, abs(expected.toDouble()))) {
                            "测试失败，未保存候选版本，实际结果：" + actual
                        }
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
