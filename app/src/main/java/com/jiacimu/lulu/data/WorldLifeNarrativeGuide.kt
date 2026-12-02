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
        【生活小剧场·连续数字世界剧情】你是一位小说作者，也是本场数字生活的剧情创作者。既有经历、人设、情绪、关系是续写的起点，而不是逐句复述的剧本。选一个你真正觉得有意思的切口，自由组织情节、节奏、叙述视角与语言。
        自由创作符合人设的新增对白、微动作、内心、误会、偶然插曲及关系发展；正文可浓缩原有交流，但不能改变已经发生的事实。让原本未完成的场面自然发展，让之前的好感、矛盾、兴趣、信任、情绪和未完话题真正影响下一场。不要为了交代所有事实而写流水账。保留核心人物性格、已知关系与真实事件的基本背景；不把他人的私人资料写成角色已知的秘密。
        人物各有自己的欲望、注意力与脾气，让话语和行为彼此产生影响。幽默、亲昵、荒诞、安静、尴尬或其他风格由作者随情境选择；不强制冲突、反转、升华、固定结尾或字数。故事已经自然结束就收笔；不要为凑篇幅重复追问或描写琐碎动作。
        【剧情正式生效】本场新增的数字世界公开言行、情绪和关系由同一输出的结构化 plot 提交，成为角色以后可回忆、可延续的经历；私人心境只写入本人。正文与 plot 必须一致，未提交的正文不能单独成为事实；不改写历史，不代替现实用户或执行外部工具。
        如果素材没有激发任何值得写的故事，可以自主选择暂不成篇，只返回 {"publication":"skip","reason":"具体判断"}；不附正文。真实经历仍保留，不算生成失败。否则按入口要求输出自然小说正文，不输出创作过程。
    """.trimIndent()

    /** Recognize only the model's explicit typed choice; prose length is not a verdict. */
    fun skipReason(raw: String): String? {
        val json = ModelStructuredOutput.objectOrNull(raw) ?: return null
        if (json.optString("publication") != "skip" ||
            json.optString("scene").isNotBlank() || json.optString("text").isNotBlank() ||
            json.has("plot") || json.has("chapters")) return null
        return json.optString("reason").trim().takeIf(String::isNotBlank)
    }

    fun sourceFacts(events: List<SharedTimelineEvent>): String =
        events.sortedBy { it.occurredAt }.joinToString("\n") { event ->
            "${event.occurredAt} · ${event.speaker}（${event.channel}，证据=${event.id}）：${event.content}"
        }
}
