package com.jiacimu.lulu

import android.content.Context
import android.os.Looper
import android.speech.tts.TextToSpeech
import com.jiacimu.lulu.data.InMemoryLuluChatStore
import com.jiacimu.lulu.data.MemoryTestEnvironment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ChatVoiceSourceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @After fun clean() { MemoryTestEnvironment.release() }

    @Test fun deletionAndRecallDoNotAuthorizeTheOldSource() {
        val chat = InMemoryLuluChatStore()
        val room = chat.ensureConversation("role", "A").id
        val first = chat.appendCharacterMessage(room, "first")
        val second = chat.appendCharacterMessage(room, "second")
        assertEquals("role", chat.attachVoiceTicket(room, first.id) { role, _ -> role })
        assertNull(chat.attachVoiceTicket("other", first.id) { _, item -> item.id })
        assertTrue(chat.retractCharacterMessage(first.id, "A"))
        assertNotNull(chat.recordedMessage(room, first.id))
        assertNull(chat.attachVoiceTicket(room, first.id) { _, item -> item.id })
        assertEquals(second, chat.attachVoiceTicket(null, second.id) { _, item -> item })
        assertTrue(chat.deleteMessage(second.id))
        assertNull(chat.attachVoiceTicket(null, second.id) { _, item -> item })
    }

    @Test fun attachmentsPublishOnceAndOldTicketCannotOverwriteANewerRevision() {
        val target = File(context.filesDir, "voice.wav")
        val old = ChatVoiceTicket("x")
        val fresh = ChatVoiceTicket("x")
        val a = old.stage(context.cacheDir).apply { writeText("A") }
        val b = fresh.stage(context.cacheDir).apply { writeText("B") }
        assertNotEquals(a, b)
        old.withdraw()
        assertTrue(fresh.publish(b, target))
        assertFalse(old.publish(a, target))
        assertEquals("B", target.readText())
        assertFalse(fresh.publish(b, target))
    }

    @Test fun systemDoneAfterWithdrawalCannotPublishOrStart() = lateCallback(failure = false)

    @Test fun systemErrorAfterWithdrawalCannotSpeakFallback() = lateCallback(failure = true)

    @Test fun delayedOldSystemSpeechErrorCannotResumeAfterAReplacement() {
        context.getSharedPreferences("lulu_advanced_settings", 0).edit()
            .putString("tts_provider", "system").putBoolean("tts_enabled", true).commit()
        val engine = LuluSpeechEngine(context)
        val shadow = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
        val base = File(context.filesDir, "speech-old")
        val before = ChatVoiceTicket("same")
        val after = ChatVoiceTicket("same")
        var oldDone = 0
        var newDone = 0
        fun pendingId(): String {
            val pending = engine.javaClass.getDeclaredField("pendingSynthesis")
                .apply { isAccessible = true }.get(engine)!!
            return pending.javaClass.getDeclaredField("utteranceId")
                .apply { isAccessible = true }.get(pending) as String
        }
        try {
            engine.speakAndCache("obsolete", base, CoroutineScope(Dispatchers.Main), null,
                { oldDone++ }, { !before.withdrawn }, "chat_manual", null, before)
            val stale = pendingId()
            before.withdraw()
            engine.stop()
            engine.speakAndCache("valid", base, CoroutineScope(Dispatchers.Main), null,
                { newDone++ }, { !after.withdrawn }, "chat_manual", null, after)
            val fresh = pendingId()
            assertNotEquals(stale, fresh)
            shadow.utteranceProgressListener.onError(stale, TextToSpeech.ERROR)
            shadow.utteranceProgressListener.onDone(stale)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(fresh, pendingId())
            assertEquals(1, oldDone)
            assertEquals(0, newDone)
            assertNull(shadow.lastSpokenText)
            shadow.utteranceProgressListener.onError(fresh, TextToSpeech.ERROR)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("valid", shadow.lastSpokenText)
        } finally { engine.shutdown() }
    }

    private fun lateCallback(failure: Boolean) {
        context.getSharedPreferences("lulu_advanced_settings", 0).edit()
            .putString("tts_provider", "system").putBoolean("tts_enabled", true).commit()
        val engine = LuluSpeechEngine(context)
        val voice: TextToSpeech = ShadowTextToSpeech.getLastTextToSpeechInstance()
        val shadow = shadowOf(voice)
        val ticket = ChatVoiceTicket("a")
        val base = File(context.filesDir, "pending-a")
        var ended = 0
        var started = 0
        try {
            engine.onPlaybackState = { if (it) started++ }
            engine.speakAndCache("private", base, CoroutineScope(Dispatchers.Main), null,
                { ended++ }, { !ticket.withdrawn }, "chat_manual", null, ticket)
            val pending = engine.javaClass.getDeclaredField("pendingSynthesis")
                .apply { isAccessible = true }.get(engine)!!
            val id = pending.javaClass.getDeclaredField("utteranceId")
                .apply { isAccessible = true }.get(pending) as String
            val staged = pending.javaClass.getDeclaredField("file")
                .apply { isAccessible = true }.get(pending) as File
            assertNotEquals(File(base.path + ".wav"), staged)
            assertEquals(context.cacheDir, staged.parentFile)
            staged.writeText("synthetic")
            ticket.withdraw()
            if (failure) shadow.utteranceProgressListener.onError(id, TextToSpeech.ERROR)
            else shadow.utteranceProgressListener.onDone(id)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadow.lastSpokenText)
            assertEquals(0, started)
            assertEquals(1, ended)
            assertFalse(staged.exists())
            assertNull(engine.cachedAudioFile(base))
        } finally {
            engine.shutdown()
        }
    }
}
