package com.jiacimu.lulu.ai

import android.os.SystemClock
import com.jiacimu.lulu.data.CompanionOnlineStore
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.OnlineChatBatchStore
import com.jiacimu.lulu.data.UserInteractionPresenceStore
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
    val capture = OneShotPromptCapture(scope, ::actuallyVisible, SystemClock::elapsedRealtime,
        visibilityEpoch = UserInteractionPresenceStore::currentRouteEpoch)

    init {
        // No polling or model work. Leaving the app, chat or its owner clears the memory slot.
        scope.launch { UserInteractionPresenceStore.state.collect { capture.onVisibilityChanged() } }
        scope.launch { MigratedDomainStores.chat.conversations.collect { capture.onVisibilityChanged() } }
        scope.launch { MigratedDomainStores.characters.settings.collect { capture.onVisibilityChanged() } }
    }

    private fun actuallyVisible(target: OneShotPromptCapture.Target): Boolean {
        val presence = UserInteractionPresenceStore.state.value
        return presence.appVisible == true && presence.conversationId == target.sessionId &&
            target.roleId in MigratedDomainStores.characters.settings.value &&
            MigratedDomainStores.chat.conversations.value.any {
                it.id == target.sessionId && it.characterId == target.roleId && it.groupChat == null
            }
    }

    fun arm(target: OneShotPromptCapture.Target): Boolean {
        if (!actuallyVisible(target)) return false
        // Exclude all already-pending events plus the latest persisted owner lines.
        // The per-role in-process bubble version also must advance after arming.
        val seen = CompanionOnlineStore.unreadChatSnapshot(target.roleId).messageIds +
            MigratedDomainStores.chat.messages(target.sessionId).value.takeLast(128)
                .asSequence().filter { it.sender == LuluChatMessage.Sender.User }.map { it.id }.toSet()
        return capture.arm(target, OnlineChatBatchStore.userBubbleVersion(target.roleId), seen)
    }

    suspend fun <T> onInitialOwnerReply(
        roleId: String,
        conversationId: String,
        ownerBubbleVersion: Long,
        latestActualOwnerMessageId: String?,
        initialOwnerChat: Boolean,
        generate: suspend () -> T,
    ): T {
        // Only the real online worker puts a ticket into the coroutine; the native
        // Decision request and background/second expressions are outside this scope.
        val ticket = capture.ticket(OneShotPromptCapture.Target(roleId, conversationId),
            ownerBubbleVersion, latestActualOwnerMessageId, initialOwnerChat) ?: return generate()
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
        return ModelPostTransport.withBodyFlushedObserver(observed = {
            capture.onFlushed(ticket) { PromptWireTextProjection.project(body, protocol, attempt) }
        }) { submit() }
    }
}
