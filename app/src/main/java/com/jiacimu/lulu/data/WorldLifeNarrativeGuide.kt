package com.jiacimu.lulu.data

/** A shared writing contract, not a keyword-based judge of a character's life. */
internal object WorldLifeNarrativeGuide {
    /** Ordinary outings remain lived facts, not automatic episodes. */
    fun shouldQueuePersonalEpisode(worldAction: String, title: String, seed: String): Boolean =
        worldAction == "handle_incident" && (title.isNotBlank() || seed.isNotBlank())

    /** Old queued outings must not publish after upgrading. */
    fun acceptsQueuedEpisode(category: String, title: String, seed: String): Boolean =
        category == "encounter" || (category == "incident" &&
            shouldQueuePersonalEpisode("handle_incident", title, seed))

    val instruction = """
        【一篇值得读的小剧场】先依据真实素材选出这一次最值得展开的一件事：人物本来在意什么，实际发生了什么，他如何回应，以及这件事留下了什么结果或未解之处。围绕这一件事写完整，不把行动清单逐项扩写成流水账。
        读者应能从具体行为和已发生的交谈读出人物的个性与关系。关系生疏、熟悉、别扭或有分歧，依据原本关系和真实反应呈现，不统一写成客气点头、保持分寸、互不打扰。不能把人物的目的、回应和后果全压成一句概括，却花大段写点餐、摆手机、拉椅子、喝一口等过场。
        真实说过的一来一往应展开到读者能理解：前一句为什么引来后一句，动作或停顿怎样改变眼前的局面。生活小剧场是连续发展的社交故事，不是独处日志。各人的目的如何交汇，对方的哪句真话或行为让本人形成、修正或保持印象，是否出现默契、分歧、竞争、好奇或未完成的话题？若此前真实共同经历相关，承接它而不重演；结尾留下本次真实结果，已说出的约定或未解决之处可成为下一篇的自然线索，但不捏造续集。独自处理的特殊事件也要有具体进展或发现。无需强制冲突、亲近或关系变化。
        篇幅服从这一件事的完整展开，通常可写约700至1200汉字；短素材不必硬凑，复杂交往也不因一个固定字数提前收尾。场景、反应和收束写清后结束，不用泛泛的舒缓、分寸感或风景代替事件的结果，不在结尾向读者解释意义。
        排版时让真实对白单独成段，已有说话者及原话可写成「角色名：“原话”」或【对白】角色名：原话，方便阅读页区分人物与旁白；不要把旁白与多人发言挤成同一个文本块。只整理已经被证据证实的真实发言，不补造对话或让没开口的人突然说话。
        文学呈现不能制造世界事实：对话、对方动作、意外和关系进展只能取自已确认素材；未表达的他人心理不能被代写。缺少故事内容时，不得凭空编一次摔倒、来电、误会或邀约来满足写作要求。
        若素材只是重复寒暄、点餐、坐下或无进展的日常过场，没有新的具体互动、发现、印象或未完事项值得展现，你可以自主选择暂不成篇。此时只返回 {"publication":"skip","reason":"依据本次素材作出的具体判断"}，不附正文；真实经历仍保留，不会被删除或记成模型失败。没有字符数或词表替你作这个判断。选择成篇时，按当前入口的正文格式输出，不输出这份写作检查过程。
    """.trimIndent()

    /** Recognize only the model's explicit typed choice; prose length is not a verdict. */
    fun skipReason(raw: String): String? {
        val json = ModelStructuredOutput.objectOrNull(raw) ?: return null
        if (json.optString("publication") != "skip" ||
            json.optString("scene").isNotBlank() || json.optString("text").isNotBlank()) return null
        return json.optString("reason").trim().takeIf(String::isNotBlank)
    }

    fun sourceFacts(events: List<SharedTimelineEvent>): String =
        events.sortedBy { it.occurredAt }.joinToString("\n") { event ->
            "${event.occurredAt} · ${event.speaker}（${event.channel}，证据=${event.id}）：${event.content}"
        }
}
