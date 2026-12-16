package com.jiacimu.lulu.ai

import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.jiacimu.lulu.data.CompanionOnlineStore
import com.jiacimu.lulu.data.InMemoryLuluChatStore
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.LuluChatStore
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.OnlineChatBatchStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A local, explicitly armed diagnosis of the normal foreground owner's next private reply. */
internal object LuluForegroundInputCapture {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class PrivateScreen(val target: OneShotPromptCapture.Target, resumed: Boolean) {
        @Volatile var resumed = resumed
    }

    @Volatile private var privateScreen: PrivateScreen? = null
    val capture = OneShotPromptCapture(scope, ::actuallyVisible, SystemClock::elapsedRealtime)

    init {
        scope.launch { MigratedDomainStores.chat.conversations.collect { capture.onVisibilityChanged() } }
        scope.launch { MigratedDomainStores.characters.settings.collect { capture.onVisibilityChanged() } }
    }

    /** The exact private chat composable owns this registration; lifecycle transitions
     * invalidate the ticket synchronously, even if a quick pause/resume would be conflated. */
    fun bindPrivateScreen(target: OneShotPromptCapture.Target, lifecycle: Lifecycle): AutoCloseable {
        val screen = PrivateScreen(target, lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val previous = privateScreen
        privateScreen = screen
        previous?.let { capture.clearFor(it.target) }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> screen.resumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    screen.resumed = false
                    if (privateScreen === screen) capture.clearFor(target)
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        return AutoCloseable {
            lifecycle.removeObserver(observer)
            if (privateScreen === screen) {
                privateScreen = null
                capture.clearFor(target)
            }
        }
    }

    private fun samePrivateConversation(target: OneShotPromptCapture.Target): Boolean =
        !MigratedDomainStores.characters.isDeleted(target.roleId) &&
            MigratedDomainStores.chat.conversations.value.any {
                it.id == target.sessionId && it.characterId == target.roleId && it.groupChat == null
            }

    private fun actuallyVisible(target: OneShotPromptCapture.Target): Boolean =
        privateScreen?.let { it.target == target && it.resumed } == true && samePrivateConversation(target)

    fun arm(target: OneShotPromptCapture.Target): Boolean {
        // The explicit menu tap is the authorization. Do not use stale/global
        // visibility hints to deny arming; the exact screen is checked at capture.
        if (!samePrivateConversation(target)) return false
        // Exclude all already-pending events plus the latest persisted owner lines.
        // The per-role in-process bubble version also must advance after arming.
        val seen = CompanionOnlineStore.unreadChatSnapshot(target.roleId).messageIds +
            MigratedDomainStores.chat.messages(target.sessionId).value.takeLast(128)
                .asSequence().filter { it.sender == LuluChatMessage.Sender.User }.map { it.id }.toSet()
        return capture.arm(target, OnlineChatBatchStore.userBubbleVersion(target.roleId), seen)
    }

    /** Wrap only the explicit composer send, not every insertion into this room.
     * The origin is frozen before its queued write, so arming later cannot match it. */
    fun ownerComposer(target: OneShotPromptCapture.Target?, store: LuluChatStore): LuluChatStore {
        val origin = target?.let(capture::composerOrigin) ?: return store
        val native = store as? InMemoryLuluChatStore ?: return store
        fun record(row: LuluChatMessage) {
            if (row.conversationId == origin.target.sessionId && row.sender == LuluChatMessage.Sender.User &&
                row.status == LuluChatMessage.Status.Sent && !row.onBehalfByOwner) {
                capture.recordComposerOwnerMessage(origin, row.id)
            }
        }
        return object : LuluChatStore by store {
            override fun sendUserMessage(conversationId: String, content: String, replyToMessageId: String?) =
                native.sendOwnerMessageObserved(conversationId, content, replyToMessageId, ::record)

            override fun sendUserVoiceNote(conversationId: String, transcript: String, pcm: ByteArray,
                                           replyToMessageId: String?) =
                native.sendOwnerVoiceNoteObserved(conversationId, transcript, pcm, replyToMessageId, ::record)
        }
    }

    suspend fun <T> onInitialOwnerReply(
        roleId: String,
        conversationId: String,
        ownerBubbleVersion: Long,
        actualOwnerMessageIds: Set<String>,
        initialOwnerChat: Boolean,
        mixedScopedOwnerIds: Set<String>,
        generate: suspend () -> T,
    ): T {
        // Only the real online worker puts a ticket into the coroutine; the native
        // Decision request and background/second expressions are outside this scope.
        val target = OneShotPromptCapture.Target(roleId, conversationId)
        if (mixedScopedOwnerIds.isNotEmpty())
            capture.noteMixedBatch(target, ownerBubbleVersion, mixedScopedOwnerIds)
        val ticket = capture.ticket(target,
            ownerBubbleVersion, actualOwnerMessageIds, initialOwnerChat) ?: return generate()
        return withContext(OneShotPromptCapture.RouteLease(ticket)) { generate() }
    }

    /** Only invoked at the selected Gateway POST (never a global networking hook). */
    suspend fun <T> observeGatewayPost(
        body: JSONObject,
        protocol: PromptWireTextProjection.Protocol,
        attempt: PromptWireTextProjection.Attempt,
        submit: suspend () -> T,
    ): T {
        val ticket = currentCoroutineContext()[OneShotPromptCapture.RouteLease]?.ticket
            ?: return submit()
        if (!capture.isEligible(ticket)) return submit()
        capture.notePreparingWrite(ticket)
        return try {
            ModelPostTransport.withBodyFlushedObserver(observed = {
                capture.onFlushed(ticket) { PromptWireTextProjection.project(body, protocol, attempt) }
            }) { submit() }
        } finally {
            capture.noteNotWritten(ticket)
        }
    }
}
