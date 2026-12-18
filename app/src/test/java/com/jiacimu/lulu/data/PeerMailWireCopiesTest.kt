package com.jiacimu.lulu.data

import org.junit.Assert.*
import org.junit.Test

class PeerMailWireCopiesTest {
    private val copy = PeerMailWireCopies.Copy("mail-fixture-viewer-a",
        "[此前已送达 2026-12-10T08:00:00Z] 联系人：源真实旧信",
        "[观察] 乙 向 甲 发了私信：源真实旧信",
        "[此前已送达 2026-12-10T08:00:00Z] 联系人：原信见 eventId=mail-fixture-viewer-a@1")
    private val row = "- [2026-12-10T08:00:00Z] [数字人物私信] [Observation] eventId=${copy.sourceId}@1 " +
        "乙：${copy.memoryEvidenceContent}"
    private val opening = "【当前数字人物私聊现场｜与主人私聊是不同的收件人，但本人身份、关系与记忆不变】"
    private val ending = "本轮新来信见本人的未读消息现场；此前已送达的消息不等于新的未读。"
    private val scene = listOf("首段\r", opening, "联系人：乙", copy.sceneLine, ending,
        "保留外部同样的记录：", copy.sceneLine, "尾段\r").joinToString("\n")

    private fun fold(rows: List<Pair<String, String>>, sceneText: String = scene, entries: List<PeerMailWireCopies.Copy> = listOf(copy)) =
        PeerMailWireCopies.fold(rows, sceneText, entries)

    @Test fun completeSurvivingOriginalOnlyReplacesTheOneOlderLine() {
        val result = fold(listOf(MemoryWorkingSet.RECENT to row, MemoryWorkingSet.EVIDENCE to row.take(95)))
        assertEquals(scene.replaceFirst(copy.sceneLine, copy.reference), result)
        assertTrue(result.endsWith("尾段\r"))
    }

    @Test fun missingTrimmedMismatchedOldRevisionOrForeignContextCannotBecomeAnIndex() {
        assertEquals(scene, fold(emptyList()))
        assertEquals(scene, fold(listOf(MemoryWorkingSet.EVIDENCE to row.dropLast(1))))
        assertEquals(scene, fold(listOf(MemoryWorkingSet.RECENT to row.replace("@1 ", "@2 "))))
        assertEquals(scene, fold(listOf(MemoryWorkingSet.EVIDENCE to row.replace(copy.sourceId, "mail-fixture-viewer-b"))))
        assertEquals(scene, fold(listOf(MemoryWorkingSet.EVIDENCE to row.replace("源真实旧信", "另一份正文"))))
        assertEquals(scene, fold(listOf("角色世界书" to row)))
        assertEquals(scene, fold(listOf(MemoryWorkingSet.EVIDENCE to row.replace("[数字人物私信]", "[群聊]"))))
    }

    @Test fun strippedOrAmbiguousSceneCannotReplaceContentInOtherSection() {
        val canonical = listOf(MemoryWorkingSet.RECENT to row)
        val cut = scene.replace(ending,"失去原分节边界")
        val repeated = scene.replace("联系人：乙", "联系人：乙\n${copy.sceneLine}")
        assertEquals(cut, fold(canonical, cut))
        assertEquals(repeated, fold(canonical, repeated))
        assertEquals(scene, fold(canonical, entries = listOf(copy, copy.copy(sourceId = "other"))))
    }
}
