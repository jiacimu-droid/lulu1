package com.jiacimu.lulu

import android.content.Context
import android.widget.VideoView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class WatchRoomOwnershipTest {
    private class TestVideo(context: Context) : VideoView(context) {
        var pos = 0
        var pauses = 0
        var stops = 0
        var target = -1
        var started = false
        var released = false
        override fun getCurrentPosition(): Int { check(!released); return pos }
        override fun pause() { check(!released); pauses++ }
        override fun stopPlayback() { check(!released); pos = 0; stops++ }
        override fun seekTo(ms: Int) { target = ms }
        override fun isPlaying() = started
    }

    private val key = "chat:synthetic:"
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("watch-ownership-test", Context.MODE_PRIVATE)
    private fun open() = WatchRoomSession.open(prefs, key)

    @Before fun fresh() {
        prefs.edit().clear().putString(key + "room", "A").putString(key + "video", "synthetic:one")
            .putString(key + "subtitle", "synthetic:old-cues").putLong(key + "position", 13_000L).apply()
    }

    @Test fun replacePersistsOldSourceAndDelayedDisposeCannotPoisonTheNewOne() {
        for (uri in listOf("synthetic:one", "synthetic:two")) {
            fresh()
            val a = open()
            val view = TestVideo(context).apply { pos = 82_000 }
            val old = a.bind(view)!!
            assertTrue(a.prepared(old, Any()))
            a.evidence.begin(0L)
            for (s in 1..82) a.evidence.advance(s * 1_000L, true)
            val ticket = a.react(old, 82_000L, true)!!
            val b = a.replace(uri)!!
            assertFalse(ticket.allowed())
            assertFalse(a.finish(ticket))
            assertNotEquals("A", b.roomId)
            assertEquals(0L, b.position)
            assertEquals("", prefs.getString(key + "subtitle", null))
            val newer = b.bind(view)!!
            assertTrue(b.prepared(newer, Any()))
            view.pos = 1_000
            a.close()
            a.save(old)
            assertEquals(1, view.stops)
            assertEquals(1, view.pauses)
            assertFalse(a.owns(old))
            assertTrue(b.owns(newer))
            assertEquals("0,82000", prefs.getString(key + "A:watched", null))
            assertEquals(82_000L, prefs.getLong(key + "A:position", -1L))
            val cold = open()
            assertEquals(b.roomId, cold.roomId)
            assertEquals("", cold.evidence.encode())
            assertTrue(cold.evidence.frameTimes(90_000L).isEmpty())
            assertEquals("", watchedSubtitles(listOf(WatchSubtitleCue(51_000L, 53_000L, "hidden")),
                cold.evidence, 90_000L))
            b.close()
            assertEquals(1_000L, open().position)
        }
    }

    @Test fun noViewAndLegacyProgressNeverOverwriteAnotherSource() {
        prefs.edit().putString(key + "A:watched", "0,13000").apply()
        val a = open()
        assertEquals(13_000L, a.position)
        val b = a.replace("synthetic:second")!!
        assertNull(a.replace("synthetic:stale"))
        assertNull(a.bind(TestVideo(context)))
        assertEquals("0,13000", prefs.getString(key + "A:watched", null))
        assertEquals("", b.evidence.encode())
        assertEquals(0L, b.position)
        assertEquals(13_000L, prefs.getLong(key + "position", -1L))
    }

    @Test fun onlyCurrentPlayerAndDecoderCanCompleteAndSave() {
        val a = open()
        val decoder = Any()
        val old = a.bind(TestVideo(context).apply { pos = 8_000 })!!
        assertTrue(a.prepared(old, decoder))
        val ticket = a.react(old, 8_000L, false)!!
        val view = TestVideo(context)
        val new = a.bind(view)!!
        assertFalse(ticket.allowed())
        assertFalse(a.prepared(old, decoder))
        assertFalse(a.complete(old, decoder, 99_000L, true))
        a.release(old)
        assertEquals(8_000L, open().position)
        val actual = Any()
        assertTrue(a.prepared(new, actual))
        assertFalse(a.complete(new, decoder, 99_000L, true))
        assertTrue(a.complete(new, actual, 20_000L, true))
        assertFalse(a.complete(new, actual, 20_000L, true))
        a.close()
        a.close()
        assertEquals(1, view.stops)
        assertEquals(20_000L, open().position)
        assertFalse(a.complete(new, actual, 99_000L, true))
    }

    @Test fun staleSnapshotCannotSendOrFinishAnotherRequest() {
        val a = open()
        val v = TestVideo(context)
        val x = a.bind(v)!!
        assertNull(a.react(x, 0, false))
        assertTrue(a.prepared(x, Any()))
        a.evidence.begin(0)
        a.evidence.advance(1_000, true)
        val first = a.react(x, 1_000, true)!!
        val queuedGatewayAdmission = first::allowed
        a.evidence.advance(2_000, true)
        assertEquals("0,1000", first.snapshot.encode())
        assertTrue(queuedGatewayAdmission())
        assertNull(a.react(x, 2_000, true))
        a.seek(x, 4_000L)
        assertFalse(queuedGatewayAdmission())
        val second = a.react(x, 4_000, false)!!
        assertFalse(a.finish(first))
        assertFalse(a.invalidate(automaticOnly = true))
        assertTrue(second.allowed())
        assertTrue(a.finish(second))
        assertFalse(second.allowed())
        val third = a.react(x, 4_000, true)!!
        assertTrue(a.invalidate(automaticOnly = true))
        assertFalse(third.allowed())
        val fourth = a.react(x, 4_000, true)!!
        assertTrue(a.prepared(x, Any()))
        assertFalse(fourth.allowed())
        val last = a.react(x, 4_000, false)!!
        a.close()
        assertFalse(last.allowed())
    }

    @Test fun seekDoesNotSaveTheOldHeadOrInventAJumpToAnUnseenKeyFrame() {
        val a = open()
        val v = TestVideo(context).apply { pos = 1_000 }
        val x = a.bind(v)!!
        val decoder = Any()
        a.prepared(x, decoder)
        a.evidence.begin(0)
        a.evidence.advance(1_000, true)
        a.seek(x, 1_100L)
        assertEquals(1_100, v.target)
        a.save(x)
        assertEquals(1_100L, open().position)
        a.seekComplete(x, Any(), true)
        assertTrue(x.seeking)
        v.pos = 1_500
        a.seekComplete(x, decoder, true)
        v.pos = 2_000
        a.evidence.advance(a.sample(x)!!, true)
        assertEquals("0,1000;1500,2000", a.evidence.encode())
        a.seek(x, 0L)
        a.close()
        assertEquals(0L, open().position)
        assertEquals("0,1000;1500,2000", open().evidence.encode())
    }

    @Test fun duplicatePrepareAndLateErrorCannotRevokeTheNewerPlayer() {
        val a = open()
        val x = a.bind(TestVideo(context))!!
        val first = Any()
        val second = Any()
        a.prepared(x, first)
        a.prepared(x, second)
        val ticket = a.react(x, 0L, false)!!
        assertFalse(a.prepared(x, second))
        assertFalse(a.failed(x, first))
        assertTrue(ticket.allowed())
        assertTrue(a.failed(x, second))
        assertFalse(ticket.allowed())
        assertFalse(a.complete(x, second, 180_000L, true))
        assertNull(a.react(x, 0L, false))
        assertTrue(a.prepared(x, Any()))
        assertNotNull(a.react(x, 0L, false))
    }

    @Test fun destroyedSurfacePreservesLastHeadAndInvalidatesItsTicket() {
        val a = open()
        val v = TestVideo(context).apply { pos = 32_123 }
        val x = a.bind(v)!!
        a.prepared(x, Any())
        assertEquals(32_123L, a.sample(x))
        val ticket = a.react(x, 32_123L, true)!!
        v.released = true
        a.close()
        assertFalse(ticket.allowed())
        assertEquals(32_123L, open().position)
    }

    @Test fun rapidConsecutiveSeeksWithoutAnIdNeverInterpolateTheSkippedSecond() {
        val a = open()
        val v = TestVideo(context).apply { pos = 1_000 }
        val x = a.bind(v)!!
        val decoder = Any()
        a.prepared(x, decoder)
        a.evidence.begin(0L)
        a.evidence.advance(1_000L, true)
        a.seek(x, 1_500L)
        a.seek(x, 2_500L)
        v.pos = 1_500
        a.seekComplete(x, decoder, true)
        v.pos = 2_500
        a.seekComplete(x, decoder, true)
        a.evidence.advance(a.sample(x)!!, true)
        v.pos = 3_500
        a.evidence.advance(a.sample(x)!!, true)
        assertEquals("0,1000;2500,3500", a.evidence.encode())
    }

    @Test fun missingSeekCallbackCanRecoverWithoutCountingTheGap() {
        val a = open()
        val v = TestVideo(context).apply { pos = 1_000; started = true }
        val x = a.bind(v)!!
        a.prepared(x, Any())
        a.evidence.begin(0)
        a.evidence.advance(1_000, true)
        a.seek(x, 2_000L)
        v.pos = 2_000
        assertNull(a.sample(x))
        assertNull(a.sample(x))
        v.pos = 3_000
        a.evidence.advance(a.sample(x)!!, true)
        v.pos = 4_000
        a.evidence.advance(a.sample(x)!!, true)
        assertEquals("0,1000;3000,4000", a.evidence.encode())
    }
}
