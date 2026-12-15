package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.CharacterVoicePreferenceStore
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.MeetingSegmentType
import com.jiacimu.lulu.data.UserMessageFavorites
import com.jiacimu.lulu.data.UserMessageFavorite
import com.jiacimu.lulu.data.WorkshopHtmlWorks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.resume

/**
 * App-scope voice queue for generated chat replies.
 *
 * Auto-played character bubbles are synthesized once into a persistent local cache keyed by the
 * chat message id. Manual "朗读" first reuses that exact cache; if no cache exists yet, it generates
 * one with the speaking character's MiniMax Voice ID, saves it, and plays the new file.
 */
object ChatAutoVoicePlayback {
    private data class Request(
        val characterId: String,
        val messageId: String,
        val conversationId: String,
        val text: String,
        val voiceId: String?,
        val requireAutoPlay: Boolean,
        val prepareOnly: Boolean = false,
    ) {
        val ticket = ChatVoiceTicket(messageId)
        @Volatile var playWhenReady = false
        @Volatile var preparation: kotlinx.coroutines.Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // The channel retains only opaque tickets, never withdrawn text awaiting a slow provider.
    private val queue = Channel<ChatVoiceTicket>(Channel.UNLIMITED)
    // Two rapid "朗读" taps or duplicate UI callbacks must not each
    // purchase a fresh synthesis for the same uncached message.
    private val ticketLock = Any()
    private val requests = mutableMapOf<String, Request>()
    @Volatile private var playingTicket: ChatVoiceTicket? = null
    private var currentReplay: ChatVoiceTicket? = null

    private fun sendOnce(
        request: Request, original: String, performance: String = "", tap: Boolean = false,
    ): Boolean {
        val id = request.messageId
        val owner = MigratedDomainStores.chat.attachVoiceTicket(request.conversationId, id) { role, live ->
            if (role != request.characterId || live.sender != LuluChatMessage.Sender.Character ||
                live.content != original || live.voiceNote != request.prepareOnly ||
                (request.prepareOnly && live.voiceSpeechText != performance) || id.startsWith("voice-")
            ) return@attachVoiceTicket null
            synchronized(ticketLock) {
                requests.getOrPut(id) { request }.also { if (tap && it.prepareOnly) it.playWhenReady = true }
            }
        } ?: return false
        if (owner !== request) return true
        if (queue.trySend(request.ticket).isSuccess) return true
        finishRequest(request)
        return false
    }

    private fun finishRequest(request: Request) = synchronized(ticketLock) {
        // An edited message can already have a new ticket under the same id.
        if (requests[request.messageId] === request) requests.remove(request.messageId)
    }

    /** Called only after the chat write succeeds. Mark the entire batch first. stop() can
     * synchronously resume the worker; never call it from a store or registry critical section. */
    internal fun withdraw(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val stop = synchronized(ticketLock) {
            val affected = mutableListOf<Request>()
            for (id in ids) requests.remove(id)?.let { request ->
                request.ticket.withdraw()
                if (request === activeRequest) affected.add(request)
            }
            val replay = currentReplay?.takeIf { !it.archive && it.messageId in ids }
            replay?.withdraw()
            if (affected.isEmpty() && replay == null) return
            affected to replay
        }
        scope.launch(Dispatchers.Main) {
            stop.first.forEach { it.preparation?.cancel() }
            val owner = playingTicket ?: return@launch
            if (owner === stop.second || stop.first.any { it.ticket === owner }) engine?.stop()
        }
    }

    private suspend fun prepareNote(request: Request, base: File): Boolean = supervisorScope {
        val job = async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            !request.ticket.withdrawn && engine?.synthesizeVoiceNoteToCache(
                request.text.trim(), base, request.voiceId, request.ticket,
            ) == true
        }
        request.preparation = job
        try {
            if (request.ticket.withdrawn) job.cancel()
            job.await()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            coroutineContext.ensureActive()
            false // Only this attachment was revoked. Never cancel the queue or unrelated playback.
        } finally {
            request.preparation = null
        }
    }

    private var appContext: Context? = null
    private var engine: LuluSpeechEngine? = null
    private var workerStarted = false
    @Volatile private var lastCachePruneMillis = 0L
    private var autoPlaySuppressionDepth = 0
    @Volatile private var activeRequest: Request? = null
    /** File-based playback is not part of the synthesis queue; guard it during eviction. */
    @Volatile private var activeReplayMessageId: String? = null
    @Volatile private var visibleConversationId: String? = null
    private var settingsListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun initialize(context: Context) {
        synchronized(this) {
            val applicationContext = context.applicationContext
            appContext = applicationContext
            AutomaticVoiceForeground.install(applicationContext)
            if (settingsListener == null) {
                AutomaticVoiceForeground.onBackground { cancelInFlight() }
                val preferences = applicationContext.getSharedPreferences("lulu_advanced_settings", Context.MODE_PRIVATE)
                settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key in setOf("tts_enabled", "tts_auto_speak") &&
                        !VoiceSynthesisPolicy.automaticAllowed(applicationContext)) cancelInFlight()
                }.also(preferences::registerOnSharedPreferenceChangeListener)
            }
            UserMessageFavorites.initialize(applicationContext)
            if (engine == null) {
                CharacterVoicePreferenceStore.initialize(applicationContext)
                engine = LuluSpeechEngine(applicationContext)
                // Directory scans and file copies are disk I/O, not chat UI work.
                lastCachePruneMillis = System.currentTimeMillis()
                scope.launch(Dispatchers.IO) { runCatching { pruneOldCache(applicationContext) } }
            }
            if (!workerStarted) {
                workerStarted = true
                // Do not let a synchronous engine.stop() callback recursively start another player.
                scope.launch(Dispatchers.Main) {
                    for (ticket in queue) {
                        val request = synchronized(ticketLock) {
                            requests[ticket.messageId]?.takeIf { it.ticket === ticket }
                        } ?: continue
                        try {
                        if (ticket.withdrawn) continue
                        if (!request.prepareOnly && !AutomaticVoiceForeground.visible()) continue
                        if (request.requireAutoPlay && visibleConversationId != request.conversationId) continue
                        if (request.requireAutoPlay && (autoPlaySuppressed() ||
                            !VoiceSynthesisPolicy.chatAutomaticAllowed(applicationContext, request.characterId))) continue
                        val speech = request.text.trim()
                        if (speech.isBlank()) continue
                        val base = (if (request.prepareOnly) voiceNoteBase(request.messageId)
                            else generatedBase(request.messageId)) ?: continue
                        activeRequest = request
                        try {
                            if (request.prepareOnly) {
                                val produced = prepareNote(request, base)
                                if (request.ticket.withdrawn) continue
                                val shouldPlay = request.playWhenReady
                                val audio = if (produced) cachedFile(request.messageId) else null
                                if (audio != null) {
                                    runCatching { UserMessageFavorites.retainAudio(request.messageId, audio) }
                                    if (shouldPlay && AutomaticVoiceForeground.visible() &&
                                        !playProtectedCached(request.messageId, audio, prepared = request.ticket) &&
                                        !request.ticket.withdrawn) {
                                        notifyVoiceFailure("语音无法播放，请重试")
                                    }
                                } else if (shouldPlay && AutomaticVoiceForeground.visible()) {
                                    notifyVoiceFailure("语音合成失败，请检查角色语音设置或网络后重试")
                                }
                                continue
                            }
                            if (request.ticket.withdrawn) continue
                            playingTicket = request.ticket
                            suspendCancellableCoroutine<Unit> { continuation ->
                                engine?.speakAndCache(
                                    ticket = request.ticket,
                                    onPcmLevel = null,
                                    text = speech,
                                    cacheBaseFile = base,
                                    scope = scope,
                                    onFinished = {
                                        if (playingTicket === request.ticket) playingTicket = null
                                        if (!request.ticket.withdrawn) cachedFile(request.messageId)?.let { audio ->
                                            runCatching { UserMessageFavorites.retainAudio(request.messageId, audio) }
                                        }
                                        if (continuation.isActive) continuation.resume(Unit)
                                    },
                                    voiceIdOverride = request.voiceId,
                                    source = if (request.requireAutoPlay) "chat_auto" else "chat_manual",
                                    allowGeneration = {
                                        !request.ticket.withdrawn && AutomaticVoiceForeground.visible() &&
                                            (!request.requireAutoPlay ||
                                                visibleConversationId == request.conversationId &&
                                                (!autoPlaySuppressed() &&
                                                    VoiceSynthesisPolicy.chatAutomaticAllowed(applicationContext, request.characterId)))
                                    },
                                ) ?: continuation.resume(Unit)
                                continuation.invokeOnCancellation {
                                    if (playingTicket === request.ticket) engine?.stop()
                                }
                            }
                        } finally {
                            if (activeRequest === request) activeRequest = null
                        }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            android.util.Log.w("ChatAutoVoicePlayback", "Voice request failed", error)
                            if (!request.ticket.withdrawn && !request.requireAutoPlay && AutomaticVoiceForeground.visible() &&
                                (!request.prepareOnly || request.playWhenReady)) notifyVoiceFailure("语音播放失败，请重试")
                            if (playingTicket === request.ticket) runCatching { engine?.stop() }
                        } finally {
                            finishRequest(request)
                            // Refresh this cache's lifecycle after actual generation, not only at launch.
                            val current = System.currentTimeMillis()
                            if (current - lastCachePruneMillis >= CACHE_PRUNE_INTERVAL_MILLIS) {
                                lastCachePruneMillis = current
                                scope.launch(Dispatchers.IO) {
                                    runCatching { pruneOldCache(applicationContext) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Live calls own their own ordered speech queue. Suppress ordinary chat auto-read while a call
     * is active so the same generated bubble cannot be spoken twice by two independent engines.
     */
    @Synchronized
    fun suppressAutoPlay() {
        autoPlaySuppressionDepth += 1
        if (activeRequest?.requireAutoPlay == true) engine?.stop()
    }

    @Synchronized
    fun resumeAutoPlay() {
        if (autoPlaySuppressionDepth > 0) autoPlaySuppressionDepth -= 1
    }

    @Synchronized
    private fun autoPlaySuppressed(): Boolean = autoPlaySuppressionDepth > 0

    /** A per-role toggle must cancel already-sent but not-yet-heard requests. */
    @Synchronized fun onCharacterAutoReadChanged(characterId: String, enabled: Boolean) {
        if (!enabled && activeRequest?.characterId == characterId &&
            activeRequest?.requireAutoPlay == true) engine?.stop()
    }

    @Synchronized private fun cancelInFlight() {
        if (activeRequest != null) engine?.stop()
    }

    /** Auto-read follows the actually visible chat, not any autonomous background reply. */
    @Synchronized fun setVisibleConversation(conversationId: String?) {
        visibleConversationId = conversationId?.takeIf(String::isNotBlank)
        val ongoing = activeRequest
        if (ongoing?.requireAutoPlay == true && ongoing.conversationId != visibleConversationId) engine?.stop()
    }

    @Synchronized fun clearVisibleConversation(conversationId: String) {
        if (visibleConversationId == conversationId) setVisibleConversation(null)
    }

    /** Structured cards identify saved media, not sentences to synthesize. */
    internal fun automaticSpeechText(text: String): String? {
        val clean = stripCharacterReplyDirective(text).trim()
        if (clean.isBlank() || (clean.startsWith('[') &&
            (WorkshopHtmlWorks.giftRef(clean) != null || RoleSongChatCard.fileName(clean) != null))) return null
        return clean
    }

    /** Called after a generated character bubble is persisted. */
    fun enqueue(characterId: String, messageId: String, text: String, conversationId: String) {
        if (conversationId.isBlank() || visibleConversationId != conversationId) return
        if (autoPlaySuppressed()) return
        if (!VoiceSynthesisPolicy.chatAutomaticAllowed(appContext ?: return, characterId)) return
        if (!AutomaticVoiceForeground.visible()) return
        if (messageId.isBlank()) return
        val clean = automaticSpeechText(text) ?: return
        sendOnce(
            Request(
                characterId = characterId,
                messageId = messageId,
                conversationId = conversationId,
                text = clean,
                voiceId = CharacterVoicePreferenceStore.playbackVoiceId(characterId),
                requireAutoPlay = true,
            ),
            original = text,
        )
    }

    /** Prepare character-chosen speech silently; never auto-play a sent voice note. */
    fun prepareVoiceNote(characterId: String, messageId: String, text: String, conversationId: String,
        speechText: String = ""): Boolean {
        val context = appContext ?: return false
        if (!VoiceSynthesisPolicy.enabled(context) || text.isBlank() || messageId.isBlank()) return false
        if (hasCached(messageId)) return MigratedDomainStores.chat.attachVoiceTicket(
            conversationId, messageId,
        ) { role, live ->
            role == characterId && live.sender == LuluChatMessage.Sender.Character &&
                live.voiceNote && live.content == text && live.voiceSpeechText == speechText
        } == true
        return sendOnce(Request(characterId, messageId, conversationId,
            voiceNoteAudioText(context, text, speechText),
            CharacterVoicePreferenceStore.playbackVoiceId(characterId),
            requireAutoPlay = false, prepareOnly = true), text, speechText)
    }

    /**
     * QQ-style "朗读": cached audio wins. If this message never generated voice before, synthesize it
     * now, persist the cache, then play it. Returns false only when the message cannot be resolved.
     */
    fun replayCached(messageId: String): Boolean {
        val audio = cachedFile(messageId)
        if (audio != null) return if (AutomaticVoiceForeground.visible()) {
            playProtectedCached(messageId, audio)
        } else false
        // An explicitly starred performance has its own immutable archive.
        // It should remain replayable even if the conversation cache is gone.
        val favorite = UserMessageFavorites.store.entries.value.firstOrNull { it.messageId == messageId }
        val starredAudio = favorite?.let { UserMessageFavorites.store.audioFile(it) }
        if (starredAudio != null) return playProtectedCached(messageId, starredAudio, archive = true)
        // An old phone transcript has no original performance to replay.
        // Never silently synthesize a different voice and pretend it was the call.
        if (messageId.startsWith("voice-")) return false
        if (!AutomaticVoiceForeground.visible()) return false
        if (!VoiceSynthesisPolicy.enabled(appContext ?: return false)) return false
        val target = resolveCharacterMessage(messageId) ?: return false
        val characterId = target.first
        val message = target.second
        val speech = stripCharacterReplyDirective(message.content).trim()
        // Song cards have an exact local-media action; never create speech from the opaque reference.
        if (speech.isBlank() || RoleSongChatCard.fileName(speech) != null) return false
        val audioText = if (message.voiceNote) voiceNoteAudioText(appContext ?: return false,
            speech, message.voiceSpeechText) else speech
        val request = Request(
            characterId = characterId,
            messageId = message.id,
            conversationId = message.conversationId,
            text = audioText,
            voiceId = CharacterVoicePreferenceStore.playbackVoiceId(characterId),
            requireAutoPlay = false,
            prepareOnly = message.voiceNote,
        )
        return sendOnce(request, message.content, message.voiceSpeechText, tap = true)
    }

    private fun notifyVoiceFailure(message: String) {
        val context = appContext ?: return
        scope.launch {
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** A replay is independent of the queued TTS worker, so pruning must own its lifetime. */
    private fun playProtectedCached(
        messageId: String, audio: File, archive: Boolean = false, prepared: ChatVoiceTicket? = null,
    ): Boolean {
        val ticket = ChatVoiceTicket(messageId, archive)
        fun register(): Boolean = synchronized(ticketLock) {
            if (prepared?.withdrawn == true) return@synchronized false
            currentReplay = ticket
            activeReplayMessageId = messageId
            true
        }
        // Favorites are independently archived. An ordinary cache hit is not proof
        // that a deleted/recalled chat bubble is still an authorized source.
        if (archive) register()
        else if (MigratedDomainStores.chat.attachVoiceTicket(null, messageId) { _, _ -> register() } != true) return false
        fun release() = synchronized(ticketLock) {
            if (currentReplay === ticket) {
                activeReplayMessageId = null
                currentReplay = null
            }
            if (playingTicket === ticket) playingTicket = null
        }
        if (ticket.withdrawn) { release(); return false }
        playingTicket = ticket
        val started = runCatching { engine?.playCached(audio, ticket, ::release) == true }.getOrElse {
            android.util.Log.w("ChatAutoVoicePlayback", "Cached voice playback failed", it)
            false
        }
        if (!started) release()
        return started
    }

    internal fun cachedFile(messageId: String): File? {
        val call = callRecordingBase(messageId)
        val chat = cacheBase(messageId)
        // Live phone WAV is never evicted by the normal chat TTS cache policy.
        return listOfNotNull(
            call?.let { File(it.parentFile, "${it.name}.wav") },
            chat?.let { File(it.parentFile, "${it.name}.mp3") },
            chat?.let { File(it.parentFile, "${it.name}.wav") },
        ).firstOrNull { it.isFile && it.length() > 0L }
    }

    /** Preserve the owner's ORIGINAL hold-to-talk audio under the message id.
     * It is never synthesized, and remains replayable after app restart. */
    internal fun saveOwnerVoiceNote(context: Context, messageId: String, pcm: ByteArray): File {
        require(pcm.size in 6_400..(60 * 32_000)) { "录音长度不符合要求" }
        val directory = File(context.filesDir, "call_voice_recordings").apply { mkdirs() }
        val target = File(directory, "${sha256(messageId)}.wav")
        val pending = File(directory, "${target.name}.partial")
        try {
            java.io.FileOutputStream(pending).use { output ->
                output.write(pcmWav(pcm))
                output.fd.sync()
            }
            check(pending.renameTo(target)) { "语音文件未能保存" }
            return target
        } catch (error: Exception) {
            pending.delete()
            throw error
        }
    }

    /** Call TTS writes the PCM actually heard, never another synthesis. */
    internal fun callRecordingTarget(messageId: String): File? {
        if (messageId.isBlank()) return null
        val base = callRecordingBase(messageId) ?: return null
        return File(base.parentFile, "${base.name}.wav")
    }

    private fun callRecordingBase(messageId: String): File? {
        val context = appContext ?: return null
        val directory = File(context.filesDir, "call_voice_recordings").apply { mkdirs() }
        return File(directory, sha256(messageId))
    }

    internal fun favoriteAudioBase(messageId: String): File? {
        val context = appContext ?: return null
        val directory = File(context.filesDir, "favorite_voice").apply { mkdirs() }
        return File(directory, sha256(messageId))
    }

    fun hasCached(messageId: String): Boolean = cachedFile(messageId) != null

    internal fun removeGenerated(messageId: String) {
        listOfNotNull(generatedBase(messageId), voiceNoteBase(messageId)).forEach { base ->
            File(base.parentFile, "${base.name}.mp3").delete()
            File(base.parentFile, "${base.name}.wav").delete()
        }
    }

    internal fun removeDeletedFiles(messageId: String) {
        removeGenerated(messageId)
        callRecordingTarget(messageId)?.let { file ->
            file.delete()
            File(file.parentFile, file.name + ".partial").delete()
        }
    }

    private fun resolveCharacterMessage(messageId: String): Pair<String, LuluChatMessage>? {
        MigratedDomainStores.chat.conversations.value.forEach { conversation ->
            val message = MigratedDomainStores.chat.recordedMessages(conversation.id)
                .lastOrNull { it.id == messageId }
                ?.takeIf { it.sender == LuluChatMessage.Sender.Character }
                ?: return@forEach
            val characterId = message.authorCharacterId
                ?.takeIf(String::isNotBlank)
                ?: conversation.characterId
            if (characterId.isNotBlank()) return characterId to message
        }
        return null
    }

    /** Speech directions remain strictly off the visible chat/memory track. */
    internal fun voiceNoteAudioText(context: Context, text: String, speechText: String): String {
        val clean = VoicePerformance.plain(stripCharacterReplyDirective(text)).trim()
        val aligned = VoicePerformance.meetingSegment(MeetingSegmentType.DIALOGUE,
            clean, speechText).speechText
        return VoicePerformance.forPlayback(context, aligned.ifBlank { clean })
    }

    private fun voiceNoteBase(messageId: String): File? {
        val context = appContext ?: return null
        return File(File(context.filesDir, "chat_voice_notes").apply { mkdirs() }, sha256(messageId))
    }

    private fun cacheBase(messageId: String): File? =
        if (resolveCharacterMessage(messageId)?.second?.voiceNote == true) voiceNoteBase(messageId)
        else generatedBase(messageId)

    private fun generatedBase(messageId: String): File? {
        val context = appContext ?: return null
        val directory = File(context.filesDir, "chat_voice_cache").apply { mkdirs() }
        return File(directory, sha256(messageId))
    }

    private fun pruneOldCache(context: Context) {
        pruneVoiceNotes(context)
        val directory = File(context.filesDir, "chat_voice_cache")
        if (!directory.exists()) return
        UserMessageFavorites.store.entries.value.forEach { entry ->
            cachedFile(entry.messageId)?.let { audio -> runCatching { UserMessageFavorites.retainAudio(entry.messageId, audio) } }
        }
        val protectedIds = UserMessageFavorites.store.entries.value.mapTo(hashSetOf()) { sha256(it.messageId) }
        val activeIds = synchronized(ticketLock) {
            (requests.keys.toSet() +
                listOfNotNull(activeRequest?.messageId, activeReplayMessageId))
                .mapTo(hashSetOf(), ::sha256)
        }
        val files = directory.listFiles()?.filter {
            it.isFile && it.extension in setOf("mp3", "wav")
        }.orEmpty()
        val removable = files.filter { it.nameWithoutExtension !in protectedIds &&
            it.nameWithoutExtension !in activeIds }
        removable.filter { System.currentTimeMillis() - it.lastModified() > VOICE_NOTE_RETENTION_MILLIS }
            .forEach(File::delete)
        val currentCount = directory.listFiles()?.count {
            it.isFile && it.extension in setOf("mp3", "wav")
        } ?: 0
        if (currentCount <= MAX_CACHE_FILES) return
        removable.filter(File::exists).sortedBy(File::lastModified)
            .take(currentCount - MAX_CACHE_FILES).forEach(File::delete)
    }

    /**
     * The small retained voice-note directory is a REBUILDABLE cache, not the archive.
     * Favorite originals live separately under favorite_voice and are never pruned.
     * File mtime tracks last successful replay; the cutoffs protect phone storage only.
     */
    internal fun pruneVoiceNotes(context: Context, nowMillis: Long = System.currentTimeMillis()) {
        val directory = File(context.filesDir, "chat_voice_notes")
        val recordings = directory.listFiles()?.filter {
            it.isFile && it.extension in setOf("mp3", "wav")
        }.orEmpty()
        if (recordings.isEmpty()) return
        val favoriteEntries = UserMessageFavorites.store.entries.value
        // A favorite whose independent copy is missing must not lose its last original.
        favoriteEntries.forEach { entry ->
            val original = cachedFile(entry.messageId)
            if (original != null && UserMessageFavorites.store.audioFile(entry) == null)
                runCatching { UserMessageFavorites.retainAudio(entry.messageId, original) }
        }
        val protected = synchronized(ticketLock) {
            requests.keys.toSet() +
                listOfNotNull(activeRequest?.messageId, activeReplayMessageId) +
                favoriteEntries.map(UserMessageFavorite::messageId)
        }.mapTo(hashSetOf(), ::sha256)
        val eligible = recordings.filter { file ->
            file.nameWithoutExtension !in protected && file.length() > 0L
        }
        // Preserve a month of typical replay use; older uncatalogued audio is expendable.
        eligible.filter { nowMillis - it.lastModified() > VOICE_NOTE_RETENTION_MILLIS &&
            it.lastModified() <= nowMillis }.forEach(File::delete)
        var total = directory.listFiles()?.asSequence()?.filter {
            it.isFile && it.extension in setOf("mp3", "wav")
        }?.sumOf(File::length) ?: 0L
        if (total <= VOICE_NOTE_CACHE_LIMIT_BYTES) return
        eligible.filter(File::exists).sortedBy(File::lastModified).forEach { file ->
            if (total > VOICE_NOTE_CACHE_LIMIT_BYTES) {
                val bytes = file.length()
                if (file.delete()) total -= bytes
            }
        }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { byte -> "%02x".format(byte) }

    private const val MAX_CACHE_FILES = 800
    private const val CACHE_PRUNE_INTERVAL_MILLIS = 24L * 60 * 60 * 1000
    private const val VOICE_NOTE_RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
    private const val VOICE_NOTE_CACHE_LIMIT_BYTES = 192L * 1024 * 1024
}
