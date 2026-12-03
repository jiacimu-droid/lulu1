package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test

class BundledCuteStickerCatalogTest {
    @Test fun migrationRemovesOnlyHistoricalDefaultIds() {
        val retired = StickerLibraryStore.retiredDefaultStickerIds
        assertEquals(29, retired.size)
        val defaults = retired.map { LuluSticker(it, "file:///old/$it.png", "旧表情", favorite = true) }
        val personal = listOf(
            LuluSticker("import-abc", "file:///new.png", "团子", pack = "猫猫表情",
                visualDescription = "小团子抱着爱心", usageHint = "贴贴", favorite = true),
            LuluSticker("uuid-personal", "file:///personal.png", "自选表情", pack = "日常心情梗"),
        )
        assertEquals(personal, StickerLibraryStore.withoutRetiredDefaults(defaults + personal))
        assertEquals(personal, StickerLibraryStore.withoutRetiredDefaults(personal))
        assertTrue(StickerLibraryStore.withoutRetiredDefaults(emptyList()).isEmpty())
    }

    @Test fun anUnknownPersonalImageIsNotFalselyDescribed() {
        val text = StickerLibraryStore.imageDescription(
            LuluSticker("custom", "file:///unknown.png", "自选表情"))
        assertTrue(text.contains("画面尚无识图描述"))
    }

    @Test fun emptyShelfDoesNotPromiseAnIncomingDefaultPack() {
        val prompt = StickerLibraryStore.prompt(emptyList<LuluSticker>())
        assertFalse(prompt.contains("内置素材仍在加载"))
        assertTrue(prompt.contains("不要捏造 stickerId"))
    }
}
