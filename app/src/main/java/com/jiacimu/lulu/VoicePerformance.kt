package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.MeetingSegment
import com.jiacimu.lulu.data.MeetingSegmentType

/** Audio directions are a performance track, never dialogue or memory facts. */
internal object VoicePerformance {
    private val tags = Regex("\\[[A-Za-z][A-Za-z0-9 ,.'’:_/!()?+\\-]{0,119}\\]")
    private val unfinished = Regex("\\[[A-Za-z][^\\]\\r\\n]*$")

    fun plain(text: String): String = tags.replace(unfinished.replace(text, ""), "").trim()

    fun supportsTags(context: Context): Boolean {
        val prefs = context.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
        return prefs.getString("tts_provider", "system") == "elevenlabs" &&
            ElevenLabsModels.dialogue(prefs.getString("eleven_tts_model", ElevenLabsModels.DEFAULT).orEmpty())
    }

    /**
     * Emotionally expressive phone models need the full speaking turn as one input.
     * Cutting after each period hides the preceding cause of an emotion from TTS,
     * so [angry] on a later sentence may be heard as a new, unrelated outburst.
     * Legacy voices still use the low-latency incremental queue.
     */
    fun phoneNeedsWholeTurn(context: Context): Boolean = supportsTags(context)

    // Homophone only on the actual audio track: display/history retain the official place name.
    internal fun geographicalPronunciation(text: String): String =
        Regex("(?<![音娱快喜欢])乐清").replace(text, "月清")

    fun forPlayback(context: Context, text: String): String =
        geographicalPronunciation(if (supportsTags(context)) unfinished.replace(text, "").trim() else plain(text))

    val direction = """
        【先理解整段，再安排声音】先判断这一次完整发言的核心情绪、对象、原因，以及从开头到结尾真实发生了哪些情绪变化，再在实际转折处插入英文方括号音频标签。
        情感底色应连贯，但表演不只包括情绪切换：音量、气息、节奏、音质、停顿与自然反应也可以在同一情绪中变化。按实际发声位置自由加入、组合或重新提示标签；不设固定数量、频率或词表，不为凑标签而制造变化。
        尤其分清对象和语义：后悔、自责、羞愧、难过、想求原谅，不等于 [angry] 或 [shouting]。例如角色怪自己做错了事，多半可以轻声、迟疑、压抑地反省；只有确实愤怒、且情节支持情绪骤变，才允许突然提高音量。也不能把对自己的愧疚演成对对方发火。
        可以有层次：欲言又止、吸气、声音发紧、轻声认错、勉强平静；不要永远哭、永远低语或固定模板。留意上文角色的说话方式、关系状态和本轮真实心情，保持同一个人的声音。
        【开放式 Audio Tags】以下只是启发表演的例子，不是白名单；可以自行写出任意简短、清晰的英文方括号声音指令，也可以用逗号组合多种相容的特征，或在实际变化处另加标签。不要把自己局限在示例词里。
        情绪与态度：[deeply moved]、[warmly]、[heartfelt]、[voice catching]、[playful]、[proud]、[amazed]、[curious]、[thoughtful]、[peaceful]、[vulnerable]、[anxious]、[bitter]、[let down]、[tired]、[regretful]、[sarcastic]、[affectionate]、[flustered]、[jealous]、[angry]（仅真愤怒时）。
        声音与音量：[whispers]、[hushed]、[barely audible]、[breathy]、[trembling voice]、[softly]、[shouts]；节奏与韵律：[rushed]、[snappy]、[slowly]、[pause]、[long pause]、[drawn out]。
        自然发声：[giggles]、[chuckles]、[laughs]、[sighs]、[inhales]、[exhales]、[gasps]、[clears throat]、[yawns]、[crying]、[coughs]。人物音色、口音或模仿按本人真实意图与场景选择，不能无故换成另一个人。
        自由组合示例：[playful, whispering]、[voice trembling, trying to stay composed]、[sleepy, reluctant to say goodbye]、[trying not to laugh]。短自然语言标签（每个不超过120字符，英文半角方括号，不嵌套）可以描述复杂心理如何实际表现为声音，而非仅写心理名称。让标签紧贴对应发声位置，必要时在后续句中重申持续的表演；无需另起一次模型调用。
        标签只是表演指示，不是新增情节；不要用音效凭空新增打人、亲密接触或环境事件。声音方向只写在音频轨，正文不念标签和旁白。
    """.trimIndent()

    /** Read-only prosody coherence hint bridging current live emotion & slow mood baseline into voice delivery.
     * Never fabricates emotions or prescribes fixed tags. */
    internal fun affectDeliveryHint(
        characterId: String,
        now: java.time.Instant = java.time.Instant.now(),
    ): String {
        if (characterId.isBlank()) return ""
        val mind = runCatching { com.jiacimu.lulu.data.CharacterInnerLifeStore.snapshot(characterId) }
            .getOrNull() ?: return ""
        val emo = mind.optJSONObject("emotion")
        val influence = com.jiacimu.lulu.data.CharacterInnerLifeStore.emotionInfluence(emo, now)
        val baseline = runCatching {
            com.jiacimu.lulu.data.CharacterInnerLifeStore.moodBaseline(characterId, mind, now)
        }.getOrNull()
        val parts = mutableListOf<String>()
        if (influence != null && emo != null) {
            val feeling = emo.optString("feeling").trim().take(40)
            val arousalHint = when {
                (influence.arousal ?: 0.0) >= 0.35 -> "语速与气息可自然偏轻快或有起伏"
                (influence.arousal ?: 0.0) <= -0.35 -> "语速与气息可自然偏缓偏轻"
                else -> ""
            }
            val impulse = emo.optString("impulse").trim().take(60)
            val outwardCue = emo.optString("outwardCue").trim().take(60)
            val restraint = emo.optString("restraint").trim().take(60)
            if (feeling.isNotBlank()) {
                parts += listOfNotNull(
                    "此刻感受=$feeling",
                    arousalHint.takeIf(String::isNotBlank),
                    impulse.takeIf(String::isNotBlank)?.let { "此刻冲动=$it" },
                    outwardCue.takeIf(String::isNotBlank)?.let { "声音流露=$it" },
                    restraint.takeIf(String::isNotBlank)?.let { "当时的一点收着（可随时放下）=$it" },
                ).joinToString("，")
            }
        }
        if (baseline != null) {
            parts += "近期底色=${baseline.summary}"
        }
        if (parts.isEmpty()) return ""
        return "【声音与当下心境一致】${parts.joinToString("；")}。仅让真实情绪自然落在气息、语速和停顿里，不朗读情绪名称，也允许随对方这一句立刻改变。"
    }

    fun phoneInstruction(context: Context, sleepMode: Boolean = false, characterId: String = ""): String {
        val facialExpression = """
            这是同一个角色的连续人格：电话、私聊、见面的关系称呼、稳定喜好、记忆、习惯和价值判断一致；电话只改变交流媒介（听觉、节奏、不能看见用户身体或当面接触），不重置性格。
            电话台词允许随心境自然带出颜文字（如 (´▽｀)），只作字幕可见表达，不口头念出符号名称。
            保持真正人类口语：随口接话、改口、停顿、开玩笑、直白流露心动或心疼，说人话、有呼吸感。
        """.trimIndent()
        val affectHint = if (sleepMode) "" else affectDeliveryHint(characterId)
        val regular = if (supportsTags(context)) """
            电话的 text 是这一整轮角色真实说出口的完整台词，随后会作为一段连贯文本送往语音服务；允许嵌入英文音频标签，这是 text 不放内部指令规则的唯一例外。
            请先确定这一轮完整发言的情绪弧线。保持完整情绪弧线；允许同一情绪中的细腻语气、音色、呼吸及节奏变化，也允许相容标签组合与适时重申；不要无缘无故让相邻语句的情绪冲突。
            $direction
            电话只能表现当前通话实际可听见的声音，不编造与用户同处一室或隔着电话触碰用户。
        """.trimIndent() else ""
        if (!sleepMode) return listOf(facialExpression, affectHint, regular).filter(String::isNotBlank).joinToString("\n")
        val whisper = if (supportsTags(context)) """
            当前是哄睡通话：保留角色本人的音色，用贴近、轻柔的气声耳语和特别缓慢、松弛的节奏陪伴，句尾自然延长，不突然兴奋或喊叫，不机械地一个字一个字拖长。音频播放层从开头使用 [slowly] [whispers]，并在基本每个完整句子的交界处重新提示 [whispers]，让整段保持密集而连贯的气声；少量使用 [pause]、[long pause]，偶尔用 [drawn out] 拉长柔和尾音。模型只写自然台词，标签交给播放层，不用语气词填满时间。
            内容仍要真实、有情感和个性，不是单调机械地朗读指令。可以慢一点，给听者留出自然停顿。
            语音播放层会去掉不适合哄睡的其他情绪标签，每句话都能衔接 [whispers] 气声，始终保留 [slowly] 的慢速表演；字幕和记忆不显示或朗读这些标签。
        """.trimIndent() else """
            当前是哄睡通话：用短而自然的口语、放缓叙述和温柔的停顿来营造贴近的轻声陪伴。
            此语音引擎不支持英文表演标签，不要把 [whispers] 之类标记写进真实台词，也不宣称设备音色已经切换成功。
        """.trimIndent()
        return listOf(facialExpression, regular, whisper).filter(String::isNotBlank).joinToString("\n")
    }

    /**
     * Voice models may omit or lose a performance label between clauses.
     * During opt-in bedtime calls add consistent low-volume directions to the
     * AUDIO track only. Spoken characters and subtitles remain unchanged.
     */
    fun sleepAudio(context: Context, text: String, sleepMode: Boolean): String {
        if (!sleepMode) return text
        // Bedtime has its own performance track. Generated excitement, gasps,
        // laughs or shouting must not undo a continuous whisper instruction.
        // Keep only spoken words; subtitles and stored transcripts stay as-is.
        val words = plain(text)
        if (!supportsTags(context) || words.isBlank()) return words
        // Eleven v3/v4 expressive dialogue models take performance tags on
        // the AUDIO input, without polluting subtitles or saved transcripts.
        // Reassert the user's preferred intimate whisper at each full sentence
        // boundary (never each comma, word, or punctuation in a cluster).
        val result = StringBuilder("[slowly] [whispers] ")
        var sentences = 0
        var charactersSinceCue = 0
        words.forEachIndexed { index, character ->
            result.append(character)
            if (!character.isWhitespace()) {
                charactersSinceCue++
            }
            val sentenceEnd = character in "。！？!?；;"
            if (!sentenceEnd) return@forEachIndexed
            // A run of punctuation such as "？！" represents a single ending.
            // Don't place repeated tags between those marks or at the very end.
            val next = words.substring(index + 1).firstOrNull {
                !it.isWhitespace() && it !in "”’」』）)"
            }
            if (next == null || next in "。！？!?；;" ||
                !words.substring(index + 1).any { it.isLetterOrDigit() }) return@forEachIndexed
            sentences++
            // Punctuation supplies the frequent whisper boundaries; longer
            // rests remain occasional so the bedtime passage keeps flowing.
            val pause = when {
                sentences % 10 == 0 -> "[long pause]"
                sentences % 7 == 0 -> "[pause]"
                else -> ""
            }
            if (pause.isNotBlank()) result.append(" ").append(pause)
            if (sentences % 20 == 0) result.append(" [drawn out]")
            // Bedtime explicitly opts into dense whisper cues, including short
            // sentences; the TTS renderer is still free to shape the delivery.
            result.append(" [whispers]")
            // A slow cue spans several sentences; whisper is deliberately
            // much denser but never repeated inside each comma-separated phrase.
            if (charactersSinceCue >= 320) {
                result.append(" [slowly]")
                charactersSinceCue = 0
            }
            result.append(' ')
        }
        return result.toString().trim()
    }

    fun meetingSegment(type: MeetingSegmentType, text: String, speechText: String, user: Boolean = false): MeetingSegment {
        val clean = plain(text)
        if (user) return MeetingSegment(type, clean)
        val candidate = speechText.trim().ifBlank { if (type == MeetingSegmentType.DIALOGUE) text.trim() else "" }
        val audio = if (type == MeetingSegmentType.DIALOGUE) {
            if (plain(candidate).filterNot(Char::isWhitespace) != clean.filterNot(Char::isWhitespace)) clean
            else if (plain(candidate) == clean) candidate
            else alignToText(clean, candidate)
        } else {
            // An action page may sound its events, but must never narrate its prose aloud.
            candidate.takeIf { it.isNotBlank() && plain(it).isBlank() && tags.containsMatchIn(it) }.orEmpty()
        }
        return MeetingSegment(type, clean, audio)
    }

    private fun alignToText(text: String, performance: String): String {
        val directions = linkedMapOf<Int, MutableList<String>>()
        var spoken = 0
        var cursor = 0
        tags.findAll(performance).forEach { tag ->
            spoken += performance.substring(cursor, tag.range.first).count { !it.isWhitespace() }
            directions.getOrPut(spoken) { mutableListOf() }.add(tag.value)
            cursor = tag.range.last + 1
        }
        return buildString {
            var position = 0
            text.forEach { char ->
                if (!char.isWhitespace()) {
                    directions.remove(position)?.forEach { append(it) }
                    position++
                }
                append(char)
            }
            directions.values.flatten().forEach { append(it) }
        }
    }

    /** Map a displayed text range onto the audio track without repeating action sounds on every page. */
    fun slice(text: String, start: Int, end: Int): String {
        val untrimmed = tags.replace(text, "")
        val left = untrimmed.length - untrimmed.trimStart().length
        val from = start + left
        val through = end + left
        val lastPage = end == untrimmed.trim().length
        val out = StringBuilder()
        var index = 0
        var visible = 0
        while (index < text.length) {
            val tag = tags.find(text, index)?.takeIf { it.range.first == index }
            if (tag != null) {
                if ((visible >= from && visible < through) || (start == 0 && visible < from) ||
                    (lastPage && visible >= through)) out.append(tag.value)
                index = tag.range.last + 1
            } else {
                if (visible in from until through) out.append(text[index])
                visible++
                index++
            }
        }
        return out.toString().trim()
    }
}
