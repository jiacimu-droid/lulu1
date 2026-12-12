package com.jiacimu.lulu.data

/**
 * An opt-in, first-write-only joint album observation from the native game host.
 * The host owns role/session/token checks after arrival, settlement and the user's
 * explicit save. Never infer those events from dialogue, a model choice or a
 * generic "game" channel. These are historical observations, not tool receipts.
 */
internal object SharedGameOutcome {
    private val session = Regex("[0-9]{10,16}-[a-z0-9]{1,8}")
    // The two v1 host payloads are constants, not free-form model or web text.
    private val albums = mapOf(
        "wander-first-lantern" to "在《与你漫游》中，角色按自己选定的路线抵达鸟居人行道，与玩家一起把「第一盏为你留的灯」写进纪念册。",
        "wander-south-lights" to "在《与你漫游》的南街灯町，角色站在接线台，亲自和玩家一道接通三盏路灯。游戏纪念册已保存这段共同经历。",
    )
    val sources get() = albums.keys
    fun isAlbumId(id: String) = id.startsWith("wander-") && id.substringBefore(':') in sources
    fun reserved(row: SharedTimelineEvent) = row.source in sources || isAlbumId(row.id)
    fun valid(row: SharedTimelineEvent): Boolean =
        row.evidenceKind == EventEvidenceKind.Observation && row.revision == 1L &&
            row.characterId.isNotBlank() && row.id == "${row.source}:${row.characterId}" &&
            row.channel == "共同游戏《与你漫游》" && row.speaker == "游戏纪念册" &&
            row.taskId.isEmpty() && session.matches(row.sessionId) && albums[row.source] == row.content

    // A hidden or forgotten source stays in the audit archive. Do not
    // resurrect it via the perception queue, a sharing wish or an insight.
    fun available(row: SharedTimelineEvent): Boolean =
        valid(row) && com.jiacimu.lulu.LuluRepositories.memory.allowsRawRecall(row)

    fun blocked(role: String, id: String): Boolean =
        isAlbumId(id) && CharacterActionEvidence.resolve(role, id) == null

    /** Check only the rare reserved rows at final ingress; other scenes do no extra IO. */
    fun current(row: SharedTimelineEvent): Boolean = !reserved(row) || available(row) &&
        SharedExperienceTimeline.eventsByIds(row.characterId, listOf(row.id)).singleOrNull() == row
}
