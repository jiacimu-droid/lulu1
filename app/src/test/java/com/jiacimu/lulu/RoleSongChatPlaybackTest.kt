package com.jiacimu.lulu

import android.content.Context
import android.media.MediaPlayer
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34])
class RoleSongChatPlaybackTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val chat get() = MigratedDomainStores.chat
    private val role = "song-fixture-role-A"
    private val other = "song-fixture-role-B"
    private val fileName = "c721dd95-4913-4aad-a15c-85b90777db29_role_123456abcdef.wav"
    private val card = RoleSongChatCard.encode(fileName)
    private lateinit var room: String

    @Before fun setup() {
        ElevenLabsMusic.stop()
        app.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("tts_enabled", false).putBoolean("tts_auto_speak", false).commit()
        chat.initialize(app)
        room = chat.ensureConversation(role, "合成角色").id
    }

    @After fun stop() = ElevenLabsMusic.stop()

    @Test fun availabilityDoesNotPlayAndBothExplicitEntrancesUseOnlyTheOriginal() = runBlocking {
        val file = writeAudio(role)
        writeAudio(role, "f721dd95-4913-4aad-a15c-85b90777db29_role_123456abcdef.wav")
        val message = chat.appendCharacterMessage(room, card, role)
        val target = checkNotNull(RoleSongChatPlayback.target(message, role))
        assertEquals(fileName, target.fileName)
        assertTrue(RoleSongChatPlayback.available(app, target))
        assertNull("A visible card must not start playback", player())
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(file.absolutePath), ShadowMediaPlayer.MediaInfo(100, 0))
        // Both UI gestures explicitly invoke this entry. Neither consults TTS or a music API.
        repeat(2) {
            assertTrue(RoleSongChatPlayback.play(app, target))
            assertEquals(ShadowMediaPlayer.State.STARTED, shadowOf(checkNotNull(player())).state)
            ElevenLabsMusic.stop()
        }
        assertTrue(file.delete())
        assertFalse(RoleSongChatPlayback.available(app, target))
        assertFalse(RoleSongChatPlayback.play(app, target))
        assertNull(player())
    }

    @Test fun noRoleFallbackUnsentProxyOrOtherConversation() = runBlocking {
        writeAudio(other)
        val message = chat.appendCharacterMessage(room, card, role)
        val target = checkNotNull(RoleSongChatPlayback.target(message, role))
        assertFalse(RoleSongChatPlayback.available(app, target))
        assertFalse(RoleSongChatPlayback.play(app, target))
        assertNull(RoleSongChatPlayback.target(message, other))
        assertNull(RoleSongChatPlayback.target(message, null))
        assertNull(RoleSongChatPlayback.target(message.copy(onBehalfByOwner = true), role))
        assertNull(RoleSongChatPlayback.target(message.copy(status = LuluChatMessage.Status.Failed), role))
        assertFalse(RoleSongChatPlayback.play(app, target.copy(role = other)))
        assertNull(player())
    }

    @Test fun disappearedMessageIsNotReplayedEvenIfTheSeparateSongStillExists() = runBlocking {
        val file = writeAudio(role)
        val message = chat.appendCharacterMessage(room, card, role)
        val target = checkNotNull(RoleSongChatPlayback.target(message, role))
        assertTrue(RoleSongChatPlayback.available(app, target))
        assertTrue(chat.deleteMessage(message.id))
        assertTrue(file.isFile)
        assertFalse(RoleSongChatPlayback.play(app, target))
        assertNull(player())
    }

    @Test fun onlyCanonicalSongMetadataIsExcludedFromSpeech() {
        assertNull(ChatAutoVoicePlayback.automaticSpeechText(card))
        assertEquals("晚安。", ChatAutoVoicePlayback.automaticSpeechText("晚安。"))
        assertEquals("我刚看到这个符号：$card", ChatAutoVoicePlayback.automaticSpeechText("我刚看到这个符号：$card"))
        assertEquals("[原创歌曲:未保存]", ChatAutoVoicePlayback.automaticSpeechText("[原创歌曲:未保存]"))
    }

    private fun player(): MediaPlayer? = ElevenLabsMusic::class.java.getDeclaredField("currentPlayer")
        .apply { isAccessible = true }.get(null) as? MediaPlayer

    private fun writeAudio(owner: String, name: String = fileName): File {
        val folderName = MessageDigest.getInstance("SHA-256").digest(owner.toByteArray(Charsets.UTF_8))
            .take(10).joinToString("") { "%02x".format(it) }
        val folder = File(app.filesDir, "eleven_music/$folderName").apply { mkdirs() }
        return File(folder, name).apply {
            val pcmLength = 3200
            writeBytes(ByteBuffer.allocate(44 + pcmLength).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + pcmLength).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(pcmLength).put(ByteArray(pcmLength)).array())
        }
    }
}
