package com.jiacimu.lulu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoleSongChatCardTest {
    @Test fun retainsExactTrackAndVoiceVersion() {
        val id = "c721dd95-4913-4aad-a15c-85b90777db29"
        listOf(id + ".mp3", id + "_role_123456abcdef.wav", id + "_role_123456abcdef_expressive.wav",
            id + "_role_123456abcdef_seedvc_v1.wav").forEach { file ->
            assertEquals(file, RoleSongChatCard.fileName(RoleSongChatCard.encode(file)))
        }
    }

    @Test fun rejectsExternalAndUnboundReferences() {
        listOf("[原创歌曲:../song.mp3]", "[原创歌曲:latest]", "[原创歌曲:https://example.org/a.mp3]",
            "[原创歌曲:c721dd95-4913-4aad-a15c-85b90777db29.mp3] 不要自动播", "原来的晚安曲").forEach {
            assertNull(RoleSongChatCard.fileName(it))
        }
    }
}
