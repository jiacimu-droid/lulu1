package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/**
 * Language and sticker use are observable communication acts, not decorative
 * emotion fields. Models can invent a voice, but only actual delivered messages
 * are remembered as part of that voice's evolving habits.
 */
internal object CharacterExpressionContinuity {
    val kaomoji: List<Pair<String, String>> = listOf(
        "偷笑" to "(￣▽￣)", "得意" to "(｡•̀ᴗ-)✧", "开心" to "(๑˃̵ᴗ˂̵)و",
        "害羞" to "(⁄ ⁄•⁄ω⁄•⁄ ⁄)", "疑惑" to "(・・?)", "委屈" to "(｡•́︿•̀｡)",
        "生气" to "(╬ಠ益ಠ)", "喜欢" to "(♡˙︶˙♡)", "贴贴" to "(づ｡◕‿‿◕｡)づ",
        "惊讶" to "(⊙_⊙)", "加油" to "(ง •̀_•́)ง", "流泪" to "(╥﹏╥)",
        "坏笑" to "(￣▽￣)~*", "招手" to "(｡･ω･)ﾉﾞ", "困困" to "(－ω－) zzZ",
    )

    /** Cues are options, never keywords that automatically mandate a reaction. */
    fun guide(characterId: String? = null): String = buildString {
        appendLine("【自然社交的表达手段】")
        appendLine("可以独立选择：普通文字、短促语气词、停顿或标点、表情/emoji、颜文字、已入库的图片表情，或者这次什么都不发。")
        // A giant list of cute strings in every model turn is a powerful
        // few-shot style exemplar, even when marked optional. Follow this
        // character's persisted expression choice instead of turning every
        // friend into an anime mascot. No output is censored after generation.
        val expressive = characterId == null ||
            CharacterExpressionPreferences.selected(characterId, "kaomoji") == "expressive"
        if (expressive) {
            appendLine("颜文字示例（不是强制模板）：${kaomoji.joinToString("、") { "${it.first} ${it.second}" }}。")
        } else {
            appendLine("自然聊天不用把语气演成颜文字接龙；已有真实个人习惯或确实有笑点时，仍可自己选一枚贴切的表情。")
        }
        appendLine("有个人习惯才能稳定形成独特语气；接梗要和实际话题有关，可以自己先开玩笑，也可以不接。允许只发一句‘哈哈’或一个颜文字，不必解释为什么用了它。")
        appendLine("一张图片表情本身就是社交行为，不是一定要搭配解释或敬语；发送前看准确画面描述、自己的感觉、双方熟悉度和最近是否刚发过同一张。")
        appendLine("表情与口癖全凭当下心境自然带出，亲昵不等于讨好。平常闲聊说够就停，情绪真正上来时允许破格停顿或顺势多说几句。")
    }

    val playfulGuide: String = """
        【活人说话：情绪直接进台词，不端着】
        把你此刻真实的开心、感动、心疼、吐槽、委屈、嘴硬、偏心或催促直接融进说话方式里，不要只在 mood 里写心情、正文却端着一口礼貌咨询师/客服腔。
        当内心情绪较重（如被真心话砸中、又酸又热、心疼或极度在意）时，允许情绪直接打破平时的从容和工整句式——可以愣一下、话只说半截、承认自己没绷住或喉咙发紧，让温度通过语气、停顿、语音或小动作传出去，而非只在 innerThought 里滚烫、正文却回几条工整对称的安抚宣言。
        开心就顺嘴接梗或跑偏，吃醋或委屈就允许嘴硬、短促反问或突然变软，想提醒就痛快提。颜文字、emoji、图片表情、口头梗、拟声和标点随手用，甚至单发一个表达态度。
        保持这个角色自己鲜明的棱角与说话习惯，让真实心境直接决定语气。有明确表达倾向时可选 appraisal.expression={"stance":"此刻态度与情绪张力","device":"plain|kaomoji|emoji|sticker|meme|spoken","restraint":"仅在本人真的打算藏着不说时填写，勿习惯性制造克制"}；不需要就省略。
        电话与语音气泡的情绪用自然口语、语气词、停顿、笑声和声音标签表现。
    """.trimIndent()

    fun classifyDelivery(text: String): Pair<String, String>? {
        classifyText(text)?.let { return "颜文字" to it }
        val emojis = text.codePoints().toArray().filter { it in 0x1F300..0x1FAFF || it in 0x2600..0x27BF }
        return if (emojis.isEmpty()) null else "emoji" to emojis.take(4).joinToString("") { String(Character.toChars(it)) }
    }

    fun classifyText(text: String): String? = kaomoji.firstOrNull { (_, art) -> text.contains(art) }?.let { (mood, art) ->
        "颜文字:$mood:$art"
    }

    fun record(history: JSONArray?, id: String, kind: String, label: String,
               now: Instant = Instant.now()): JSONArray {
        val entries = recent(history, now).toMutableList()
        if (id.isBlank() || entries.any { it.optString("id") == id }) return JSONArray().apply {
            entries.forEach(::put)
        }
        entries += JSONObject().put("id", id.take(120)).put("kind", kind.take(30))
            .put("label", label.take(120)).put("at", now.toString())
        return JSONArray().apply { entries.takeLast(16).forEach(::put) }
    }

    fun recent(history: JSONArray?, now: Instant = Instant.now()): List<JSONObject> =
        if (history == null) emptyList() else (0 until history.length())
            .mapNotNull(history::optJSONObject).filter {
                val at = runCatching { Instant.parse(it.optString("at")) }.getOrNull()
                at != null && !at.isAfter(now) && Duration.between(at, now) <= Duration.ofDays(3)
            }.takeLast(16)

    fun context(history: JSONArray?, now: Instant = Instant.now()): String {
        val past = recent(history, now).takeLast(5)
        if (past.isEmpty()) return ""
        return buildString {
            appendLine("【最近确实发送过的表达｜本人社交习惯，不是硬性冷却规则】")
            past.forEach {
                appendLine("- ${it.optString("kind")}：${it.optString("label")}")
            }
            appendLine("如果没新的情绪或笑点，无需重复刚发过的同一图片/颜文字；若故意接龙或延续玩笑，重复也可以是有意义的。")
        }.trim()
    }
}
