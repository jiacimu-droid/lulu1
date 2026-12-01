package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelConversationMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Optional Route B ("Broca Voice Pass") + live A/B verification ledger.
 *
 * Architectural contract:
 * - Zero shadow character state, memory, or persona store.
 * - Toggleable by the user at runtime (Route A single-pass vs Route A+B separated voice pass).
 * - When enabled on spoken private chat, passes ONLY character identity/persona/dialogue
 *   plus the prefrontal turn's raw emotion/thought/draft to a zero-bureaucracy expression call.
 * - Preserves all facts/numbers/URLs/negations via ConversationNaturalnessGate.preservesSurfaceIntent;
 *   any failure or guard rejection transparently falls back to the prefrontal draft.
 * - Records a bounded local diagnostic trace so the user can inspect and A/B-verify real output.
 */
object PureExpressionChannel {
    private const val PREFS = "lulu_pure_expression_v1"
    private const val KEY_ENABLED = "pure_expression_enabled"
    private const val KEY_TRACES = "recent_ab_traces"
    private const val MAX_TRACES = 12
    const val SOURCE_PURE_VOICE = "纯人话独立表达"

    data class TurnTrace(
        val at: String,
        val characterName: String,
        val mode: String, // "A" or "A+B"
        val appliedBroca: Boolean,
        val note: String,
        val elapsedMillis: Long,
        val userExcerpt: String,
        val draftBubbles: List<String>,
        val finalBubbles: List<String>,
        val activeSignals: List<String>,
        val naturalnessBefore: Int,
        val naturalnessAfter: Int,
        val naturalnessReasonsBefore: List<String>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("at", at)
            .put("characterName", characterName)
            .put("mode", mode)
            .put("appliedBroca", appliedBroca)
            .put("note", note)
            .put("elapsedMillis", elapsedMillis)
            .put("userExcerpt", userExcerpt)
            .put("draftBubbles", JSONArray(draftBubbles))
            .put("finalBubbles", JSONArray(finalBubbles))
            .put("activeSignals", JSONArray(activeSignals))
            .put("naturalnessBefore", naturalnessBefore)
            .put("naturalnessAfter", naturalnessAfter)
            .put("naturalnessReasonsBefore", JSONArray(naturalnessReasonsBefore))

        companion object {
            fun fromJson(o: JSONObject): TurnTrace {
                fun list(key: String): List<String> {
                    val arr = o.optJSONArray(key) ?: return emptyList()
                    return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                }
                return TurnTrace(
                    at = o.optString("at"),
                    characterName = o.optString("characterName"),
                    mode = o.optString("mode", "A"),
                    appliedBroca = o.optBoolean("appliedBroca", false),
                    note = o.optString("note"),
                    elapsedMillis = o.optLong("elapsedMillis", 0L),
                    userExcerpt = o.optString("userExcerpt"),
                    draftBubbles = list("draftBubbles"),
                    finalBubbles = list("finalBubbles"),
                    activeSignals = list("activeSignals"),
                    naturalnessBefore = o.optInt("naturalnessBefore", 0),
                    naturalnessAfter = o.optInt("naturalnessAfter", 0),
                    naturalnessReasonsBefore = list("naturalnessReasonsBefore"),
                )
            }
        }
    }

    data class RenderOutcome(
        val bubbles: List<String>,
        val appliedBroca: Boolean,
        val elapsedMillis: Long,
        val note: String,
    )

    private val enabledFlow = MutableStateFlow(false)
    private val tracesFlow = MutableStateFlow<List<TurnTrace>>(emptyList())
    @Volatile private var loaded = false

    val enabledState: StateFlow<Boolean> = enabledFlow.asStateFlow()
    val recentTraces: StateFlow<List<TurnTrace>> = tracesFlow.asStateFlow()

    @Synchronized private fun ensureLoaded(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabledFlow.value = prefs.getBoolean(KEY_ENABLED, false)
        tracesFlow.value = parseTraces(prefs.getString(KEY_TRACES, "[]").orEmpty())
        loaded = true
    }

    fun isEnabled(context: Context): Boolean {
        ensureLoaded(context)
        return enabledFlow.value
    }

    @Synchronized fun setEnabled(context: Context, enabled: Boolean) {
        ensureLoaded(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_ENABLED, enabled).commit()
        enabledFlow.value = enabled
    }

    fun traces(context: Context): List<TurnTrace> {
        ensureLoaded(context)
        return tracesFlow.value
    }

    @Synchronized fun clearTraces(context: Context) {
        ensureLoaded(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_TRACES).commit()
        tracesFlow.value = emptyList()
    }

    @Synchronized fun recordTrace(context: Context, trace: TurnTrace) {
        ensureLoaded(context)
        val next = (tracesFlow.value + trace).takeLast(MAX_TRACES)
        val arr = JSONArray().apply { next.forEach { put(it.toJson()) } }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_TRACES, arr.toString()).commit()
        tracesFlow.value = next
    }

    internal fun shouldRunBroca(
        enabled: Boolean,
        draftBubbles: List<String>,
        hasVoice: Boolean,
    ): Pair<Boolean, String> {
        if (!enabled) return false to "仅路线A（未开启独立表达）"
        if (draftBubbles.isEmpty()) return false to "无文本气泡"
        if (hasVoice) return false to "保留原语音表演轨"
        if (draftBubbles.any { "⟪" in it }) return false to "保留引用/收藏控制符"
        val totalChars = draftBubbles.sumOf { it.trim().length }
        if (totalChars <= 8) return false to "极短自然反应直出"
        return true to "执行纯人话通道"
    }

    internal fun parseBubbles(raw: String): List<String>? {
        val structured = ModelStructuredOutput.completedReplyBubbles(raw)
        if (!structured.isNullOrEmpty()) return structured
        val obj = ModelStructuredOutput.objectOrNull(raw) ?: return null
        val arr = obj.optJSONArray("bubbles") ?: return null
        val parsed = (0 until arr.length()).mapNotNull { index ->
            when (val item = arr.opt(index)) {
                is String -> item.trim().takeIf(String::isNotBlank)
                is JSONObject -> item.optString("text").trim().takeIf(String::isNotBlank)
                else -> null
            }
        }
        return parsed.takeIf { it.isNotEmpty() }
    }

    internal fun buildVoiceFacts(
        draftBubbles: List<String>,
        innerThought: String,
        mood: String,
        innerLife: JSONObject?,
        appraisal: JSONObject?,
    ): String = buildString {
        appendLine("【此刻大脑刚决定的内在状态与草稿｜只供转化成你平时发微信的活人语气，不要复述标签】")
        val emotion = innerLife?.optJSONObject("emotion")
        val feeling = emotion?.optString("feeling")?.trim().orEmpty().ifBlank { mood.trim() }
        if (feeling.isNotBlank()) appendLine("此刻真实感受：$feeling")
        emotion?.optString("otherFeeling")?.trim()?.takeIf(String::isNotBlank)?.let {
            appendLine("并存感受：$it")
        }
        appraisal?.optJSONObject("expression")?.let { expr ->
            val parts = listOfNotNull(
                expr.optString("stance").trim().takeIf(String::isNotBlank)?.let { "态度=$it" },
                expr.optString("subtext").trim().takeIf(String::isNotBlank)?.let { "话外余味=$it" },
                expr.optString("restraint").trim().takeIf(String::isNotBlank)?.let { "没说透的=$it" },
            )
            if (parts.isNotEmpty()) appendLine("表达情绪方向：${parts.joinToString("；")}")
        }
        innerThought.trim().take(240).takeIf(String::isNotBlank)?.let {
            appendLine("刚才心里闪过的念头：$it")
        }
        appendLine("刚才脑子里打好的台词草稿（每行一泡）：")
        draftBubbles.forEachIndexed { idx, bubble ->
            appendLine("${idx + 1}. $bubble")
        }
    }.trim()

    internal val voiceInstruction: String = """
        你已经想好要跟对方说什么了。现在请把上面的「台词草稿」彻底改写成你本人此刻握着手机发微信的纯活人口语：
        1. 彻底去掉端着的感觉、播音/心理咨询师腔、客服式客套、对称排比、多余的自我解释，以及“不是想扫兴/怕打扰你”之类的免责铺垫；保留你这个人原本的性格棱角、偏心、吐槽、嘴硬、轻快或直率。
        2. 必须完整保留草稿里的真实事实、数字、时间、链接、否定结论和已经做出的明确回答/承诺；绝不编造没做过的动作、不新增承诺、不凭空多抛一串追问。
        3. 按你真实的打字节奏自然分泡（1 条或多条均可，短反应或半句可独立成泡）。
        只输出一个标准 JSON 对象：{"bubbles":["第一条气泡","第二条气泡"]}
    """.trimIndent()

    suspend fun refineOnlinePrivateBubbles(
        context: Context,
        characterId: String,
        characterName: String,
        userText: String,
        draftBubbles: List<String>,
        hasVoice: Boolean,
        innerThought: String,
        mood: String,
        innerLife: JSONObject?,
        appraisal: JSONObject?,
        privateDialogue: List<ModelConversationMessage>,
        activeSignals: List<String> = emptyList(),
        now: Instant = Instant.now(),
    ): RenderOutcome {
        val enabled = isEnabled(context)
        val beforeAssess = ConversationNaturalnessGate.assess(userText, draftBubbles)
        val (shouldRun, reason) = shouldRunBroca(enabled, draftBubbles, hasVoice)
        val timeText = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
            .format(now.atZone(ZoneId.systemDefault()))
        if (!shouldRun) {
            recordTrace(context, TurnTrace(
                at = timeText,
                characterName = characterName,
                mode = if (enabled) "A+B" else "A",
                appliedBroca = false,
                note = reason,
                elapsedMillis = 0L,
                userExcerpt = userText.replace('\n', ' ').trim().take(60),
                draftBubbles = draftBubbles,
                finalBubbles = draftBubbles,
                activeSignals = activeSignals,
                naturalnessBefore = beforeAssess.score,
                naturalnessAfter = beforeAssess.score,
                naturalnessReasonsBefore = beforeAssess.reasons,
            ))
            return RenderOutcome(draftBubbles, false, 0L, reason)
        }
        val started = System.nanoTime()
        val result = LuluAiServices.gateway.generate(
            characterId = characterId,
            facts = buildVoiceFacts(draftBubbles, innerThought, mood, innerLife, appraisal),
            instruction = voiceInstruction,
            source = SOURCE_PURE_VOICE,
            title = "$characterName · 纯人话表达",
            contextMode = CompanionContextMode.CharacterAndScenario,
            maxTokens = 700,
            conversation = privateDialogue.takeLast(14),
            memoryRequest = UnifiedMemoryRequest(
                currentInput = userText,
                sceneContext = "私聊 · 纯人话独立表达",
                taskIntent = "按已定草稿与本人性格自然说出口，不重新决策或调用工具",
            ),
        )
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
        val raw = result.getOrNull()?.text.orEmpty()
        val candidate = parseBubbles(raw)
        val outcome = when {
            result.isFailure -> RenderOutcome(
                draftBubbles, false, elapsedMs,
                "通道回退（请求异常：${result.exceptionOrNull()?.message?.take(48).orEmpty()}）",
            )
            candidate.isNullOrEmpty() -> RenderOutcome(
                draftBubbles, false, elapsedMs, "通道回退（未解析出有效气泡）",
            )
            !ConversationNaturalnessGate.preservesSurfaceIntent(draftBubbles, candidate) -> RenderOutcome(
                draftBubbles, false, elapsedMs, "通道回退（事实/数字/承诺守卫拦截）",
            )
            else -> RenderOutcome(candidate, true, elapsedMs, "纯人话通道生效（${elapsedMs}ms）")
        }
        val afterAssess = ConversationNaturalnessGate.assess(userText, outcome.bubbles)
        recordTrace(context, TurnTrace(
            at = timeText,
            characterName = characterName,
            mode = "A+B",
            appliedBroca = outcome.appliedBroca,
            note = outcome.note,
            elapsedMillis = elapsedMs,
            userExcerpt = userText.replace('\n', ' ').trim().take(60),
            draftBubbles = draftBubbles,
            finalBubbles = outcome.bubbles,
            activeSignals = activeSignals,
            naturalnessBefore = beforeAssess.score,
            naturalnessAfter = afterAssess.score,
            naturalnessReasonsBefore = beforeAssess.reasons,
        ))
        return outcome
    }

    /** Export a crisp plain-text A/B report the user can copy with one tap. */
    fun exportReport(traces: List<TurnTrace>): String {
        if (traces.isEmpty()) return "暂无表达验收记录；开启或关闭「纯人话独立表达通道」后聊几句，这里会记录真实初稿与最终发出对照。"
        return buildString {
            appendLine("=== Lulu 认知与表达 A/B 验收记录（最新 ${traces.size} 条）===")
            traces.asReversed().forEach { t ->
                appendLine("[${t.at}] ${t.characterName} | 模式=${t.mode} | ${t.note}")
                if (t.userExcerpt.isNotBlank()) appendLine("  用户：${t.userExcerpt}")
                if (t.activeSignals.isNotEmpty()) appendLine("  命中架构信号：${t.activeSignals.joinToString(" / ")}")
                appendLine("  自然度人机分：${t.naturalnessBefore} -> ${t.naturalnessAfter}" +
                    if (t.naturalnessReasonsBefore.isNotEmpty()) "（初稿提示：${t.naturalnessReasonsBefore.joinToString("；")}）" else "")
                appendLine("  前额叶初稿：${t.draftBubbles.joinToString(" | ")}")
                if (t.appliedBroca) {
                    appendLine("  纯人话发出：${t.finalBubbles.joinToString(" | ")}")
                }
            }
        }.trim()
    }

    private fun parseTraces(raw: String): List<TurnTrace> = runCatching {
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(TurnTrace::fromJson) }
            .takeLast(MAX_TRACES)
    }.getOrDefault(emptyList())
}
