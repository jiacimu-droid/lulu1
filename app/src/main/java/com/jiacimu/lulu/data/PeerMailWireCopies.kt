package com.jiacimu.lulu.data

/** Same-viewer mailbox history and timeline row can describe one exact old letter.
 * Re-check the final serialized section on BOTH transport paths before referencing it. */
internal object PeerMailWireCopies {
    internal data class Copy(
        val sourceId: String,
        val sceneLine: String,
        val memoryEvidenceContent: String,
        val reference: String,
    )

    private const val threadHeading = "【当前数字人物私聊现场｜与主人私聊是不同的收件人，但本人身份、关系与记忆不变】"
    private const val threadEnd = "本轮新来信见本人的未读消息现场；此前已送达的消息不等于新的未读。"
    private val originalRow = Regex("""^- \[[^\]]+] \[数字人物私信] \[Observation] eventId=([^\s@]+)@1 """)

    fun verified(
        roleId: String,
        oldRows: List<Pair<String, String>>,
        context: UnifiedMemoryContext,
        unavailableEvidence: Set<String>,
    ): List<Copy> {
        if (oldRows.isEmpty() || roleId.isBlank() || context.effectiveOwner != roleId) return emptyList()
        val snapshotsById = (context.ownedSourceEvents + context.ownedRecentEvents +
            context.ownedRecentTurns.flatMap { it.events })
            .groupBy { it.id }.mapValues { (_, values) -> values.distinct().singleOrNull() }
        val uniqueOldRows = oldRows.groupBy { it.first }.values.mapNotNull { it.singleOrNull() }
        return uniqueOldRows.mapNotNull { (sourceId, line) ->
            if (sourceId in unavailableEvidence || sourceId.any { it.isWhitespace() || it == '@' } ||
                line.contains('\n') || line.contains('\r')) return@mapNotNull null
            val valid = snapshotsById[sourceId] ?: return@mapNotNull null
            val mail = ResidentSocialMailbox.witnessedMessage(valid) ?: return@mapNotNull null
            if (mail.author != "character" || mail.displayContent != mail.content ||
                mail.content.isBlank() || valid.occurredAt.toEpochMilli() != mail.createdAt.toEpochMilli() ||
                !valid.content.endsWith("发了私信：${mail.content}")) return@mapNotNull null
            val speaker = if (mail.fromId == roleId) "本人" else "联系人"
            val prefix = "[此前已送达 ${mail.createdAt}] $speaker："
            if (line != prefix + mail.content ||
                valid.evidenceContent.contains('\n') || valid.evidenceContent.contains('\r')) return@mapNotNull null
            val reference = "${prefix}原信见 eventId=$sourceId@1"
            if (reference.toByteArray().size >= line.toByteArray().size) return@mapNotNull null
            Copy(sourceId, line, valid.evidenceContent, reference)
        }
    }

    fun fold(sections: List<Pair<String, String>>, scene: String, copies: List<Copy>): String {
        if (copies.isEmpty()) return scene
        val sceneLines = scene.split('\n')
        val heading = sceneLines.indices.filter { sceneLines[it] == threadHeading }.singleOrNull() ?: return scene
        val end = sceneLines.indices.filter { sceneLines[it] == threadEnd }.singleOrNull()
            ?.takeIf { it > heading } ?: return scene
        val rowsById = sections.asSequence()
            .filter { it.first == MemoryWorkingSet.RECENT || it.first == MemoryWorkingSet.EVIDENCE }
            .flatMap { it.second.lineSequence() }
            .mapNotNull { row -> originalRow.find(row)?.groupValues?.get(1)?.let { it to row } }
            .groupBy({ it.first }, { it.second })
        val visibleByLine = sceneLines.indices.filter { it > heading && it < end }.groupBy { sceneLines[it] }
        val replacements = mutableMapOf<Int, String>()
        for (copy in copies) {
            val row = rowsById[copy.sourceId].orEmpty()
            // Require the complete original row in a section that survives this
            // transport. Another partial excerpt of the same event is not enough.
            if (row.none { it.endsWith("：${copy.memoryEvidenceContent}") }) continue
            val at = visibleByLine[copy.sceneLine]?.singleOrNull() ?: continue
            if (copies.count { it.sceneLine == copy.sceneLine } != 1) continue
            replacements[at] = copy.reference
        }
        return if (replacements.isEmpty()) scene else
            sceneLines.mapIndexed { i, line -> replacements[i] ?: line }.joinToString("\n")
    }
}
