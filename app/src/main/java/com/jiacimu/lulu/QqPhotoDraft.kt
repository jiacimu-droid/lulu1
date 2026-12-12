package com.jiacimu.lulu

import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import com.jiacimu.lulu.data.LuluChatStore
import com.jiacimu.lulu.data.QqPhotoPublication
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

/** Only an opaque page key is saveable. A picker grant, cache path and bytes never enter chat state. */
@Composable
internal fun rememberQqPhotoDraft(conversation: String): QqPhotoDraft {
    val activity = LocalActivity.current
    val app = LocalContext.current.applicationContext
    val page = rememberSaveable(conversation) { UUID.randomUUID().toString() }
    val sessions = remember(activity) {
        (activity as? ViewModelStoreOwner)?.let { ViewModelProvider(it)[QqPhotoSessions::class.java] }
            ?: QqPhotoSessions()
    }
    val draft = remember(sessions, conversation, page) { sessions.open(app, conversation, page) }
    DisposableEffect(activity, draft) {
        onDispose { sessions.detach(conversation, page, activity is ViewModelStoreOwner && activity.isChangingConfigurations) }
    }
    return draft
}

internal class QqPhotoSessions(private val io: CoroutineDispatcher = Dispatchers.IO) : ViewModel() {
    private val drafts = mutableMapOf<Pair<String, String>, QqPhotoDraft>()
    fun open(app: Context, conversation: String, page: String) =
        drafts.getOrPut(conversation to page) { QqPhotoDraft(app.applicationContext, conversation, viewModelScope, io) }

    fun detach(conversation: String, page: String, rotating: Boolean) {
        if (!rotating) drafts.remove(conversation to page)?.close()
    }

    override fun onCleared() {
        drafts.values.forEach { it.close() }
        drafts.clear()
    }
}

/** Main-thread slot; a send takes exclusive ownership before the first suspension. */
internal class QqPhotoDraft(
    private val app: Context, private val conversation: String, private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
) {
    private var generation = 0L
    private var open = true
    private var loading: Job? = null
    private var selected by mutableStateOf<File?>(null)
    val imageUri get() = selected?.let { Uri.fromFile(it).toString() }
    var importing by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set

    fun pick(uri: Uri) {
        if (!open) return
        val token = ++generation
        loading?.cancel()
        importing = true
        error = ""
        loading = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var disposable: File? = null
            try {
                // Assign inside IO: cancellation while dispatching back must not lose the only cleanup handle.
                withContext(io) { disposable = QqChatPhotoAttachmentStore.stage(app, uri) }
                if (token == generation) {
                    val previous = selected
                    selected = disposable
                    disposable = previous
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (token == generation) error = "图片未能保存，请选择可读取且不超过 24MB 的图片"
            } finally {
                if (token == generation) importing = false
                disposable?.let { withContext(NonCancellable + io) { it.delete() } }
            }
        }
    }

    fun discard() {
        generation++
        loading?.cancel()
        loading = null
        importing = false
        error = ""
        val old = selected ?: return
        selected = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + io) { old.delete() }
        }
    }

    fun close() { open = false; discard() }

    fun claim(conversationId: String, uri: String): Send? {
        if (!open || importing || conversationId != conversation || uri != imageUri) return null
        val file = selected ?: return null
        selected = null
        return Send(file, ++generation)
    }

    inner class Send(private val file: File, private val token: Long) {
        val isCurrent get() = open && token == generation
        private val used = AtomicBoolean()
        /** Runs in the existing serialized, navigation-safe local write queue. */
        suspend fun deliver(chat: LuluChatStore, text: String, description: String, quoteId: String?): Boolean {
            check(used.compareAndSet(false, true))
            try {
                return QqPhotoPublication.append(app, file, chat, conversation, text, description, quoteId)
            } catch (failure: Exception) {
                val available = file.isFile
                val returned = withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (!open || token != generation) false else {
                        if (available) selected = file else error = "图片不可用，请重新选择"
                        true
                    }
                }
                if (!returned && available) file.delete()
                throw failure
            }
        }
    }
}
