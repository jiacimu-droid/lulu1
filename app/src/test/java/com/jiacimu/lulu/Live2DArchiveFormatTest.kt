package com.jiacimu.lulu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Live2DArchiveFormatTest {
    @Test fun identifiesActualZipAndRarVersions() {
        assertEquals("ZIP", Live2DAssets.archiveKind(byteArrayOf(0x50, 0x4b, 3, 4)))
        assertEquals("ZIP", Live2DAssets.archiveKind(byteArrayOf(0x50, 0x4b, 5, 6)))
        assertEquals("RAR", Live2DAssets.archiveKind(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 7, 0)))
        assertEquals("RAR", Live2DAssets.archiveKind(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 7, 1, 0)))
        assertNull(Live2DAssets.archiveKind(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 7, 1)))
        assertNull(Live2DAssets.archiveKind("not an archive".toByteArray()))
    }
}
