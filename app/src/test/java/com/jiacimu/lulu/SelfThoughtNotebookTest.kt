package com.jiacimu.lulu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class SelfThoughtNotebookTest {
    private val oct18 = LocalDate.of(2026, 10, 18)
    private val oct19 = LocalDate.of(2026, 10, 19)
    private val oct20 = LocalDate.of(2026, 10, 20)

    private fun page(id: String, date: LocalDate, created: Long, updated: Long = created) =
        SelfThoughtPage(id, date, id, "内容", created, updated)

    @Test fun multiplePagesForOneDayKeepTheirOriginalOrderAfterEdit() {
        val pages = listOf(page("second", oct19, 20, 700), page("first", oct19, 10, 900),
            page("previousDay", oct18, 5))
        assertEquals(listOf("first", "second"), thoughtPagesOn(pages, oct19).map { it.id })
    }

    @Test fun pageNavigationSkipsUnwrittenDates() {
        val pages = listOf(page("18", oct18, 1), page("20", oct20, 2))
        assertEquals(oct20, nextThoughtDate(pages, oct18, true))
        assertEquals(oct18, nextThoughtDate(pages, oct20, false))
        assertNull(nextThoughtDate(pages, oct20, true))
    }

    @Test fun emptyDateHasNoInventedPages() {
        assertEquals(emptyList<SelfThoughtPage>(), thoughtPagesOn(listOf(page("old", oct18, 1)), oct19))
    }

    @Test fun untitledDiaryHasNoInventedHeadingAndKeepsItsBody() {
        val original = SelfThoughtPage("untitled", oct19, "", "正文从纸张顶部开始", 1, 2)
        assertNull(thoughtPageVisibleTitle(original))
        assertNull(thoughtPageVisibleTitle(original.copy(title = "   ")))
        assertEquals("正文从纸张顶部开始", original.body)
        assertEquals("我的标题", thoughtPageVisibleTitle(original.copy(title = "  我的标题  ")))
    }

    @Test fun searchMatchesAllDatesAndUntitledBodiesWithoutChangingPageOrder() {
        val pages = listOf(
            page("old", oct18, 1).copy(title = "法硕学习"),
            page("later", oct20, 8).copy(title = "", body = "今天复习法硕"),
            page("earlier", oct20, 2).copy(body = "法硕备考"),
            page("other", oct19, 4).copy(body = "散步"),
        )
        assertEquals(listOf("earlier", "later", "old"), searchThoughtPages(pages, " 法硕 ").map { it.id })
        assertEquals(listOf("earlier", "later"), thoughtPagesOn(pages, oct20).map { it.id })
        assertEquals(1, thoughtPagesOn(pages, oct20).indexOfFirst { it.id == "later" })
        assertEquals(listOf("other"), searchThoughtPages(pages, "2026.10.19").map { it.id })
        assertEquals(emptyList<SelfThoughtPage>(), searchThoughtPages(pages, "  "))
        assertEquals(emptyList<SelfThoughtPage>(), searchThoughtPages(pages, "不存在"))
    }

    @Test fun searchIsCaseInsensitiveAndPreviewIncludesDeepBodyMatch() {
        val entry = page("one", oct20, 1).copy(title = "", body = "前文".repeat(100) + "Kotlin" + "后文".repeat(100))
        assertEquals(listOf(entry), searchThoughtPages(listOf(entry), "kotlin"))
        val preview = thoughtSearchPreview(entry, "kotlin")
        org.junit.Assert.assertTrue(preview.contains("Kotlin"))
        org.junit.Assert.assertTrue(preview.startsWith("…"))
        org.junit.Assert.assertTrue(preview.endsWith("…"))
        assertEquals("短正文", thoughtSearchPreview(entry.copy(body = "短正文"), "标题"))
    }
}
