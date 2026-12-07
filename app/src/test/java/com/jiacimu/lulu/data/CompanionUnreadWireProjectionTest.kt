package com.jiacimu.lulu.data

import org.junit.Assert.assertEquals
import org.junit.Test

class CompanionUnreadWireProjectionTest {
    @Test fun rawOwnerTalkIsNotRepeatedBesideUnrelatedGroupMessages() {
        val owner = "- 私聊｜主人：记得拿伞"
        val group = "- 群聊｜同桌：记得拿伞"
        val other = "- 群聊｜另一位：我已经到校"
        val snapshot = CompanionUnreadSnapshot(listOf(owner, group, other).joinToString("\n"), null,
            renderedLines = listOf(CompanionUnreadLine("wire-owner", owner),
                CompanionUnreadLine("group-1", group), CompanionUnreadLine("group-2", other)))
        assertEquals("$group\n$other", snapshot.outsideWireText(setOf("wire-owner", "old-owner")))
        assertEquals(snapshot.text, snapshot.outsideWireText(emptySet()))
        assertEquals(snapshot.text, snapshot.copy(renderedLines = emptyList()).outsideWireText(setOf("wire-owner")))
    }
}
