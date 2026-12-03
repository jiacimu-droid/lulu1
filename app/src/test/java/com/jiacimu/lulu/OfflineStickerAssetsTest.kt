package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class OfflineStickerAssetsTest {
    @Test fun missingStickerFilesCannotBeReportedAsActuallySent() {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        val file = java.io.File(context.cacheDir, "lulu-sticker-readability-test.png")
        file.writeBytes(byteArrayOf(137.toByte(), 80, 78, 71))
        val sticker = LuluSticker("readability-test",
            android.net.Uri.fromFile(file).toString(), "测试表情")
        try {
            assertTrue(StickerLibraryStore.canActuallySend(context, sticker))
        } finally {
            file.delete()
        }
        assertFalse(StickerLibraryStore.canActuallySend(context, sticker))
        assertFalse(StickerLibraryStore.canActuallySend(context,
            sticker.copy(uri = "file:///nonexistent/sticker.png")))
    }

    @Test fun retiredArtworkIsNotBundledInTheApk() {
        val assets = RuntimeEnvironment.getApplication().assets
        val filenames = assets.list("stickers").orEmpty()
        assertFalse("Old cat artwork is still bundled", "cats.json" in filenames)
        assertFalse("Old mood artwork is still bundled", "moods.json" in filenames)
    }
}
