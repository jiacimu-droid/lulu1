package com.jiacimu.lulu.health

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class GadgetbridgeSourceSwitchTest {
    private lateinit var app: Context
    private val a = Uri.parse("content://synthetic-health/a.db")
    private val b = Uri.parse("content://synthetic-health/b.db")
    private val store = GadgetbridgeHealthStore
    private val state get() = store.state.value
    private val saved get() = app.getSharedPreferences("lulu_gadgetbridge_health", Context.MODE_PRIVATE).all
    private val grants get() = app.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }

    private fun cold() {
        store.javaClass.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(store, false)
        store.initialize(app)
    }

    @Before fun before() {
        app = RuntimeEnvironment.getApplication()
        try {
            androidx.work.WorkManager.getInstance(app)
        } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        cold()
    }

    @After fun after() {
        assertFalse(app.cacheDir.listFiles().orEmpty().any { it.name.startsWith("gadgetbridge-health-") })
        store.javaClass.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(store, false)
    }

    private fun sqlite(steps: Int?): ByteArray {
        val file = File.createTempFile("synthetic-health-", ".db", app.cacheDir)
        try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE unrelated (id INTEGER)")
                if (steps != null) {
                    db.execSQL("CREATE TABLE HUAWEI_ACTIVITY_SAMPLE (TIMESTAMP INTEGER, STEPS INTEGER, HEART_RATE INTEGER)")
                    db.execSQL("INSERT INTO HUAWEI_ACTIVITY_SAMPLE VALUES (" + (Instant.now().epochSecond - 10) + ",$steps,72)")
                }
            }
            return file.readBytes()
        } finally { file.delete() }
    }

    private fun serve(uri: Uri, bytes: ByteArray) =
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }

    @Test fun firstMalformedOrWrongSchemaDoesNotConnectOrAcquirePersistentRead() = runBlocking {
        val original = saved
        for (bytes in listOf(ByteArray(200), sqlite(null))) {
            serve(a, bytes)
            assertTrue(store.connect(app, a).isFailure)
            assertFalse(state.connected)
            assertFalse(state.importing)
            assertTrue(state.error.isNotBlank())
            assertTrue(state.days.isEmpty())
            assertEquals(original, saved)
            assertTrue(grants.isEmpty())
            cold()
            assertFalse(state.connected)
        }
    }

    @Test fun rejectedReplacementLeavesTheOriginalSourceAndSamplesTogetherAfterRestart() = runBlocking {
        serve(a, sqlite(123))
        store.connect(app, a).getOrThrow()
        val original = state
        val disk = saved
        assertEquals(123, original.days.single().steps)
        assertEquals("a.db", original.sourceName)
        serve(b, sqlite(null))
        assertTrue(store.connect(app, b).isFailure)
        assertEquals(original, state.copy(error = ""))
        assertEquals(disk, saved)
        assertEquals(listOf(a), grants)
        cold()
        assertEquals(original, state)
        serve(a, sqlite(456))
        store.refresh(app).getOrThrow()
        assertEquals(456, state.days.single().steps)
    }

    @Test fun successfulSwitchRetiresOnlyOurOwnVerifiedReadLease() = runBlocking {
        serve(a, sqlite(123))
        serve(b, sqlite(456))
        store.connect(app, a).getOrThrow()
        cold()
        app.contentResolver.takePersistableUriPermission(b, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        store.connect(app, b).getOrThrow()
        assertEquals(listOf(b), grants)
        assertEquals(456, state.days.single().steps)
        assertEquals(b.toString(), state.sourceUri)
        assertEquals("b.db", state.sourceName)
        store.disconnect(app)
        assertFalse(state.connected)
        assertEquals(listOf(b), grants) // this lease predates our use
    }

    @Test fun revokedRefreshDoesNotReacquireTheGrantOrReadTheDocument() = runBlocking {
        serve(a, sqlite(123))
        store.connect(app, a).getOrThrow()
        val verified = state
        val disk = saved
        app.contentResolver.releasePersistableUriPermission(a, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        shadowOf(app.contentResolver).registerInputStreamSupplier(a) { error("unexpected provider read") }
        assertTrue(store.refresh(app).exceptionOrNull() is SecurityException)
        assertEquals(verified, state.copy(error = ""))
        assertEquals(disk, saved)
        assertTrue(grants.isEmpty())
    }

    @Test fun cancellationAndASharedGrantCannotDiscardTheVerifiedSource() = runBlocking {
        serve(a, sqlite(123))
        store.connect(app, a).getOrThrow()
        val verified = state
        val disk = saved
        shadowOf(app.contentResolver).registerInputStreamSupplier(b) { throw kotlinx.coroutines.CancellationException() }
        assertTrue(runCatching { store.connect(app, b) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(verified, state)
        assertEquals(disk, saved)
        app.contentResolver.takePersistableUriPermission(a,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        serve(b, sqlite(456))
        store.connect(app, b).getOrThrow()
        assertEquals(setOf(a, b), grants.toSet())
        store.disconnect(app)
        assertEquals(listOf(a), grants)
    }

    @Test fun aLateReadCannotOverwriteAnExplicitReplacementOrResurrectAfterDisconnect() = runBlocking {
        val bytes = sqlite(123)
        val updated = sqlite(456)
        serve(a, bytes)
        store.connect(app, a).getOrThrow()
        for (disconnect in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val current = if (disconnect) b else a
            shadowOf(app.contentResolver).registerInputStreamSupplier(current) {
                entered.countDown()
                check(proceed.await(20, TimeUnit.SECONDS))
                ByteArrayInputStream(bytes)
            }
            val stale = async(Dispatchers.IO) { store.refresh(app) }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                assertTrue(state.importing)
                assertEquals(current.toString(), state.sourceUri)
                if (disconnect) store.disconnect(app)
                else {
                    serve(b, updated)
                    store.connect(app, b).getOrThrow()
                }
            } finally { proceed.countDown() }
            assertTrue(stale.await().isFailure)
            assertFalse(state.importing)
            assertTrue(state.error.isBlank())
            if (disconnect) {
                assertFalse(state.connected)
                assertTrue(grants.isEmpty())
            } else {
                assertEquals(b.toString(), state.sourceUri)
                assertEquals(456, state.days.single().steps)
                assertEquals(listOf(b), grants)
            }
        }
    }
}
