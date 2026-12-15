package com.jiacimu.lulu.data

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.OpenableColumns
import com.jiacimu.lulu.ai.LuluMusicSensoryRuntime
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28, 34], application = Application::class)
class MusicReshareTest {
    class Clips : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "audio/wav"
        override fun query(uri: Uri, columns: Array<out String>?, selection: String?,
            args: Array<out String>?, order: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(uri.lastPathSegment)) }
        override fun insert(uri: Uri, values: ContentValues?) = error("read only")
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = error("read only")
        override fun delete(uri: Uri, where: String?, args: Array<out String>?) = error("read only")
    }

    private val app: Context = RuntimeEnvironment.getApplication()
    private val prefs = app.getSharedPreferences("lulu_music_sensory_v1", 0)
    private val music = LuluMusicSensoryRuntime
    private val timeline = SharedExperienceTimeline
    private val x = Uri.parse("content://synthetic.clips/X.wav")
    private val y = Uri.parse("content://synthetic.clips/Y.wav")
    private val window = Duration.ofHours(48)

    private fun wav(amplitude: Int) = ByteBuffer.allocate(16044).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(16036).put("WAVEfmt ".toByteArray()).putInt(16)
        putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
        put("data".toByteArray()).putInt(16000)
        repeat(8000) { putShort((if (it % 2 == 0) amplitude else -amplitude).toShort()) }
    }.array()

    @Before fun before() {
        MemoryTestEnvironment.release()
        assertTrue(prefs.all.isEmpty()) // waveform only: no endpoint or API key
        Robolectric.setupContentProvider(Clips::class.java, "synthetic.clips")
        shadowOf(app.contentResolver).apply {
            registerInputStreamSupplier(x) { wav(24576).inputStream() }
            registerInputStreamSupplier(y) { wav(0).inputStream() }
        }
    }

    @After fun after() { MemoryTestEnvironment.release() }

    private fun last(role: String = "A") =
        timeline.eventsByIds(role, listOf(prefs.getString("last:$role", "")!!)).single()

    private suspend fun share(uri: Uri, role: String = "A") = music.senseSelected(app, role, uri).getOrThrow()

    @Test fun selectedAgainAfter49HoursProjectsXInsteadOfLosingBothClips() = runBlocking {
        share(x)
        val first = last()
        // Age just the genuine local observation, not the clock or the pointer.
        val helper = timeline.javaClass.getDeclaredField("helper").apply { isAccessible = true }
            .get(timeline) as SQLiteOpenHelper
        helper.writableDatabase.execSQL("UPDATE timeline_events SET occurred_at=? WHERE id=?",
            arrayOf(Instant.now().minus(Duration.ofHours(49)).toEpochMilli(), first.id))
        val old = last()
        assertEquals(first.copy(occurredAt = old.occurredAt), old)
        assertEquals("", music.roleContext(app, "A"))
        share(x, "B")
        val other = last("B")
        share(y)
        assertTrue(UserDevicePerception.context(app, "A").contains("Y.wav"))
        assertTrue(share(x).contains("复用"))
        val prompt = UserDevicePerception.context(app, "A")
        assertTrue(prompt.contains("X.wav"))
        assertFalse(prompt.contains("Y.wav"))
        val receipt = last()
        assertNotEquals(old.id, receipt.id)
        assertEquals("sensory-music-reshare", receipt.source)
        assertFalse(receipt.content.contains("X.wav") || receipt.content.contains("content://") ||
            receipt.content.contains(JSONObject(old.content).getString("observation")))
        assertTrue(prompt.contains(old.occurredAt.toString()) && prompt.contains(receipt.occurredAt.toString()))
        assertTrue(prompt.contains("复用") && prompt.contains("并不证明手机此刻正在播放"))
        assertEquals(old, timeline.eventsByIds("A", listOf(old.id)).single())
        assertEquals(2, timeline.all("A").count { it.source == "sensory-music" })
        assertEquals(other, last("B"))
        assertTrue(UserDevicePerception.context(app, "B").contains("X.wav"))
        assertFalse(UserDevicePerception.context(app, "B").contains(receipt.id))
        MemoryTestEnvironment.release()
        timeline.initialize(app)
        assertTrue(music.roleContext(app, "A").contains("X.wav"))
        val at = receipt.occurredAt
        assertTrue(music.roleContext(app, "A", at.plus(window)).contains("X.wav"))
        assertEquals("", music.roleContext(app, "A", at.plus(window).plusMillis(1)))
        assertEquals("", music.roleContext(app, "A", at.minusMillis(1)))
        timeline.deleteEvent(old.id)
        assertEquals("", music.roleContext(app, "A"))
        assertFalse(share(x).contains("复用"))
        assertNotEquals(old.id, last().id)
    }

    @Test fun repeatedSharesRequireBothLiveReceiptsAndNeverChainOrCrossRoles() = runBlocking {
        share(x)
        val first = last()
        assertTrue(share(x).contains("复用"))
        val prior = last()
        assertTrue(share(x).contains("复用"))
        val latest = last()
        assertNotEquals(prior.id, latest.id)
        assertEquals(1, timeline.all("A").count { it.source == "sensory-music" })
        assertTrue(prefs.edit().putString("last:B", latest.id).commit())
        assertEquals("", music.roleContext(app, "B"))
        timeline.deleteEvent(prior.id)
        assertTrue(music.roleContext(app, "A").contains("X.wav"))
        timeline.deleteEvent(latest.id)
        assertEquals("", music.roleContext(app, "A"))
        assertTrue(share(x).contains("复用"))
        assertEquals(first, timeline.eventsByIds("A", listOf(first.id)).single())
        timeline.record(first.id, "A", first.channel, first.speaker,
            JSONObject(first.content).put("observation", "edited").toString(),
            first.occurredAt, triggerExtraction = false)
        assertEquals("", music.roleContext(app, "A"))
    }

    @Test fun originalPointerKeepsItsOwnWindowAndFailedSelectionDoesNotRenewIt() = runBlocking {
        share(x)
        val first = last()
        val end = first.occurredAt.plus(window)
        assertTrue(music.roleContext(app, "A", end).contains("X.wav"))
        assertEquals("", music.roleContext(app, "A", end.plusMillis(1)))
        assertTrue(music.senseSelected(app, "A", Uri.parse("file:///not-selected.wav")).isFailure)
        assertEquals(first, last())
        assertEquals(1, timeline.all("A").size)
    }
}
