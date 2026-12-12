package com.jiacimu.lulu

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 33])
class RoleAlbumTransferTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun register(input: InputStream): String {
        val uri = Uri.parse("content://album-fixture/" + UUID.randomUUID())
        shadowOf(context.contentResolver).registerInputStream(uri, input)
        return uri.toString()
    }

    @Test fun zeroThenPartialReadCopiesExactIndependentImageClosesInputAndPreservesRole() {
        val pixels = Bitmap.createBitmap(8, 10, Bitmap.Config.ARGB_8888)
        val bytes = try {
            ByteArrayOutputStream().also { assertTrue(pixels.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                .toByteArray()
        } finally { pixels.recycle() }
        val source = object : ByteArrayInputStream(bytes) {
            var closed = false
            var stalled = false
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!stalled) { stalled = true; return 0 }
                return super.read(b, off, minOf(5, len))
            }
            override fun close() { closed = true; super.close() }
        }
        val role = "photo-" + UUID.randomUUID()
        val result = RolePhotoAlbumStore.saveUri(context, role, register(source), "合成测试", "caption")
        try {
            assertTrue(source.closed && source.stalled)
            assertArrayEquals(bytes, File(Uri.parse(result.uri).path!!).readBytes())
            assertEquals(result, RolePhotoAlbumStore.list(context, role).single())
            assertTrue(RolePhotoAlbumStore.list(context, role + "-other").isEmpty())
        } finally { RolePhotoAlbumStore.delete(context, role, result.id) }
    }

    @Test fun invalidFilesAndOversizeAreRejectedWithoutIndexOrPartialFiles() {
        val role = "photo-" + UUID.randomUUID()
        val folder = File(context.filesDir, "role-photo-albums")
        val before = folder.list().orEmpty().toSet()
        val rev = RolePhotoAlbumStore.revisions.value
        assertThrows(IllegalArgumentException::class.java) {
            RolePhotoAlbumStore.saveUri(context, role, "file:///not-an-app-file", "fixture")
        }
        assertThrows(IllegalStateException::class.java) {
            RolePhotoAlbumStore.saveUri(context, role, register(ByteArray(4).inputStream()), "fixture")
        }
        val huge = object : InputStream() {
            var left = 12 * 1024 * 1024 + 1
            var closed = false
            override fun read(): Int = if (left-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val count = minOf(left, len)
                b.fill(0, off, off + count)
                left -= count
                return count
            }
            override fun close() { closed = true }
        }
        val rejected = assertThrows(IllegalStateException::class.java) {
            RolePhotoAlbumStore.saveUri(context, role, register(huge), "fixture")
        }
        assertTrue(huge.closed)
        assertTrue(rejected.message.orEmpty().contains("12MB"))
        assertEquals(rev, RolePhotoAlbumStore.revisions.value)
        assertTrue(RolePhotoAlbumStore.list(context, role).isEmpty())
        assertEquals(before, folder.list().orEmpty().toSet())
    }
}
