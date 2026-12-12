package com.jiacimu.lulu

import com.jiacimu.lulu.data.ImageSearchProvider
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class RoleAlbumHeaderTest {
    @Test fun oneByteAndIntermittentZeroReadsRespectBoundAndKeepAllFourSignatures() {
        val cases = listOf(
            byteArrayOf(-1, -40, -1) to "image/jpeg",
            byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) to "image/png",
            "GIF89a".toByteArray() to "image/gif",
            "RIFF0000WEBP".toByteArray() to "image/webp",
        )
        for ((start, mime) in cases) {
            val bytes = start.copyOf(17).apply { this[16] = 49 }
            val stream = object : ByteArrayInputStream(bytes) {
                var calls = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    check(len > 0 && ++calls <= 16)
                    return if (calls % 2 == 1) 0 else super.read(b, off, 1)
                }
            }
            val header = RolePhotoAlbumStore.readHeader(stream)
            assertArrayEquals(bytes.copyOf(16), header)
            assertEquals(mime, ImageSearchProvider.sniff(header))
            assertEquals(49, stream.read())
        }
    }

    @Test fun shortEofIsNotPaddedIntoAValidSignature() {
        for (n in 0..15) {
            val raw = "GIF87a".toByteArray().copyOf(n)
            val stream = object : ByteArrayInputStream(raw) {
                override fun read(b: ByteArray, off: Int, len: Int) = 0
            }
            val header = RolePhotoAlbumStore.readHeader(stream)
            assertArrayEquals(raw, header)
            if (n < 12) assertNull(ImageSearchProvider.sniff(header))
        }
        assertNull(ImageSearchProvider.sniff(RolePhotoAlbumStore.readHeader(ByteArray(23).inputStream())))
    }

    @Test fun realReadFailureIsNotSilentlyTreatedAsEof() {
        val source = object : InputStream() {
            override fun read(): Int = throw IOException("offline fixture")
        }
        assertThrows(IOException::class.java) { RolePhotoAlbumStore.readHeader(source) }
    }
}
