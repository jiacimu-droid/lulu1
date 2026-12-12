package com.jiacimu.lulu

import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.jiacimu.lulu.data.MigratedDomainStores

/** In-process handoff only; exported Activity intent extras cannot manufacture a voice invocation. */
internal object VoiceWakeHandoff {
    private data class Request(val conversationId: String, val text: String, val at: Long,
        val capture: VoiceWakePolicy.Window)
    private fun available(capture: VoiceWakePolicy.Window) =
        VoiceWakePolicy.canListen(LuluVoiceCallSession.state.value.phase, capture)
    private var pending: Request? = null
    private val handler = Handler(Looper.getMainLooper())
    var activityVisible = false
    var onCleared: (() -> Unit)? = null

    fun offer(context: Context, conversationId: String, text: String, capture: VoiceWakePolicy.Window) {
        if (!available(capture)) return
        pending = Request(conversationId, text.take(500), SystemClock.elapsedRealtime(), capture)
        val request = pending
        handler.postDelayed({ if (pending === request) clear(context) }, 60_000L)
        consumeIfVisible(context)
    }

    fun hasPending(): Boolean = pending?.let { available(it.capture) } == true

    fun clear(context: Context) {
        pending = null
        context.getSystemService(NotificationManager::class.java)?.cancel(VoiceWakeService.WAKE_NOTIFICATION)
        onCleared?.invoke()
    }

    fun consumeIfVisible(context: Context) {
        val request = pending ?: return
        if (!available(request.capture)) { clear(context); return }
        if (!activityVisible) return
        clear(context)
        if (!VoiceWakePolicy.validAge(request.at, SystemClock.elapsedRealtime())) return
        val conversation = MigratedDomainStores.chat.conversations.value.firstOrNull {
            it.id == request.conversationId && it.groupChat == null && it.characterId.isNotBlank()
        } ?: return
        if (!MigratedDomainStores.characters.settings.value.containsKey(conversation.characterId) ||
            !VoiceWakeConfig.allowed(context, conversation.characterId) || !VoiceWakeService.running.value) return
        if (!available(request.capture)) return
        val role = MigratedDomainStores.characters.get(conversation.characterId)
        LuluVoiceCallSession.prepare(context, conversation.id, role.characterId, role.displayName,
            voiceWakeText = request.text)
        // Reuse the existing real role overlay and its voice, not a second persona.
        LuluCallWindowController.start(video = false)
        LuluVoiceCallSession.dial()
    }
}
