package com.jiacimu.lulu

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Start after permission/capture: no microphone, STT, provider or actual send. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = android.app.Application::class)
class QqHoldVoiceInputTest {
    private val pointer = PointerId(12)
    private val queued = ArrayDeque<Runnable>()
    private val sink = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) { queued.addLast(block) }
    }
    private val recorder by lazy {
        QqHoldVoiceRecorder(RuntimeEnvironment.getApplication(), CoroutineScope(sink))
    }
    private val type = QqHoldVoiceRecorder::class.java

    private fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }

    // Never call begin(): substitute only an already-active, silent PCM buffer.
    private fun arm(epoch: Int = 1, bytes: Int = QqHoldVoiceRecorder.MIN_BYTES) {
        field("generation").setInt(recorder, epoch)
        field("accepting").setBoolean(recorder, true)
        field("full").setBoolean(recorder, false)
        field("raw").set(recorder, ByteArrayOutputStream().apply { write(ByteArray(bytes)) })
        type.getDeclaredMethod("setRecording", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(recorder, true)
    }

    private fun frame(epoch: Int = 1) {
        type.getDeclaredMethod("appendFrame", Int::class.javaPrimitiveType, ByteArray::class.java)
            .apply { isAccessible = true }.invoke(recorder, epoch, ByteArray(3200))
    }

    private fun event(pressed: Boolean = false, y: Float = 1f, consumed: Boolean = false,
                      wasDown: Boolean = true, id: PointerId = pointer): PointerEvent {
        val change = PointerInputChange(id, 101L, Offset(0f, y), pressed, 100L, Offset.Zero, wasDown, false)
        if (consumed) change.consume()
        return PointerEvent(listOf(change))
    }

    /** Run the actual restricted pointer coroutine with only its event source replaced. */
    private fun gesture(vararg events: PointerEvent, epoch: Int = 1, interrupted: Boolean = false) {
        var i = 0
        val await = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AwaitPointerEventScope::class.java)) { _, method, _ ->
            check(method.name == "awaitPointerEvent")
            if (i == events.size && interrupted) throw CancellationException("button detached")
            check(i < events.size) { "Press was not terminated" }
            events[i++]
        } as AwaitPointerEventScope
        var outcome: Result<Unit>? = null
        val run: suspend AwaitPointerEventScope.() -> Unit = {
            awaitVoiceRelease(recorder, epoch, pointer, 68f)
        }
        run.startCoroutine(await, object : Continuation<Unit> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) { outcome = result }
        })
        val completion = requireNotNull(outcome)
        if (interrupted) assertTrue(completion.exceptionOrNull() is CancellationException)
        else completion.getOrThrow()
    }

    private fun cancelled() {
        assertFalse(recorder.recording)
        assertFalse(recorder.processing)
        assertFalse(recorder.retryable)
        assertTrue(queued.isEmpty())
        assertEquals(0, (field("raw").get(recorder) as ByteArrayOutputStream).size())
    }

    @Test fun consumedSystemUpDoesNotStartTranscription() {
        arm()
        gesture(event(consumed = true))
        cancelled()
    }

    @Test fun slideIsFinalEvenIfTheFingerReturnsOrAnotherFrameArrives() {
        arm(bytes = QqHoldVoiceRecorder.MAX_BYTES)
        gesture(event(pressed = true, y = -69f), event())
        frame()
        cancelled()
    }

    @Test fun anUpFirstSeenAboveTheThresholdAlsoCancels() {
        arm()
        gesture(event(y = -69f))
        cancelled()
    }

    @Test fun aGestureClaimedByAnotherComponentCannotSendOnLaterUp() {
        arm()
        gesture(event(pressed = true, consumed = true), event())
        cancelled()
    }

    @Test fun alreadyQueuedLimitCannotWinAfterCancellation() {
        arm(bytes = QqHoldVoiceRecorder.MAX_BYTES)
        frame()
        assertEquals(1, queued.size)
        assertFalse(recorder.processing)
        gesture(event(pressed = true, y = -75f))
        queued.removeFirst().run() // Only the stale limit handler, never a transcription.
        cancelled()
    }

    @Test fun ordinaryUpQueuesOneTranscriptionEvenIfLimitWasAlreadyQueued() {
        arm(bytes = QqHoldVoiceRecorder.MAX_BYTES)
        frame()
        frame()
        assertEquals(1, queued.size)
        assertFalse(recorder.processing)
        val limit = queued.removeFirst()
        gesture(event(pressed = true, y = -68f), event())
        assertTrue(recorder.processing)
        limit.run()
        assertEquals(1, queued.size)
    }

    @Test fun uncancelledLimitStillAutoSendsOnce() {
        arm(bytes = QqHoldVoiceRecorder.MAX_BYTES)
        frame()
        assertFalse(recorder.processing)
        queued.removeFirst().run()
        gesture(event())
        assertTrue(recorder.processing)
        assertEquals(1, queued.size)
    }

    @Test fun staleFramesUpAndLimitCannotTouchNextPress() {
        arm(bytes = QqHoldVoiceRecorder.MAX_BYTES)
        frame()
        assertFalse(recorder.processing)
        val limit = queued.removeFirst()
        gesture(event(consumed = true))
        arm(epoch = 3, bytes = QqHoldVoiceRecorder.MIN_BYTES - 1)
        frame(epoch = 1)
        limit.run()
        gesture(event(), epoch = 1)
        assertTrue(recorder.recording)
        gesture(event(), epoch = 3)
        cancelled() // still too short; old frame never entered the new buffer
        assertTrue(recorder.notice.contains("太短"))
    }

    @Test fun unknownPointerAndNonTransitionCannotSend() {
        arm()
        gesture(event(id = PointerId(99)))
        cancelled()
        arm(epoch = 3)
        gesture(event(wasDown = false), epoch = 3)
        cancelled()
    }

    @Test fun disposeAndDetachedCoroutineAlwaysDiscard() {
        arm()
        gesture(event(pressed = true), interrupted = true)
        cancelled()
        arm(epoch = 3, bytes = QqHoldVoiceRecorder.MAX_BYTES)
        frame(epoch = 3)
        assertFalse(recorder.processing)
        recorder.dispose()
        queued.removeFirst().run()
        gesture(event(), epoch = 3)
        cancelled()
    }

    @Test fun ordinaryReleaseAtMinimumLengthSendsAndShortPressDoesNot() {
        arm(bytes = QqHoldVoiceRecorder.MIN_BYTES - 1)
        gesture(event())
        cancelled()
        arm(epoch = 3)
        gesture(event(), epoch = 3)
        assertTrue(recorder.processing)
        assertEquals(1, queued.size)
    }
}
