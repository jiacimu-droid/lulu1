package com.jiacimu.lulu

import android.content.Context
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.MigratedDomainStores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Identifies one saved performance, not a path, URL or "latest". */
internal object RoleSongChatCard {
    private const val PREFIX = "[原创歌曲:"
    private const val ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val files = Regex("$ID(?:[.]mp3|_role_[0-9a-f]{12}(?:_expressive|_seedvc_v1)?[.]wav)")
    fun validFileName(fileName: String): Boolean = files.matches(fileName)
    fun encode(fileName: String): String {
        require(validFileName(fileName)) { "无效的已保存歌曲引用" }
        return "$PREFIX$fileName]"
    }
    fun messageFileName(message: LuluChatMessage): String? =
        if (message.sender == LuluChatMessage.Sender.Character && !message.onBehalfByOwner)
            fileName(message.content) else null

    fun fileName(content: String): String? =
        if (!content.startsWith(PREFIX) || !content.endsWith("]")) null
        else content.substring(PREFIX.length, content.length - 1).takeIf(::validFileName)
}

/** Explicit replay of an actual private song card; this never generates or synthesizes audio. */
internal object RoleSongChatPlayback {
    const val Unavailable = "本机音频不可用"

    data class Target(val conversationId: String, val messageId: String, val role: String, val fileName: String)

    fun target(message: LuluChatMessage, privatePeerId: String?): Target? {
        val role = privatePeerId?.takeIf { it == message.authorCharacterId } ?: return null
        if (message.status != LuluChatMessage.Status.Sent) return null
        return RoleSongChatCard.messageFileName(message)?.let {
            Target(message.conversationId, message.id, role, it)
        }
    }

    /** Probe just this file off the UI thread; no decoder, directory scan or provider request. */
    suspend fun available(context: Context, target: Target): Boolean =
        withContext(Dispatchers.IO) { runCatching { localSong(context, target) != null }.getOrDefault(false) }

    suspend fun play(context: Context, source: Target): Boolean = withContext(Dispatchers.IO) {
        val chat = MigratedDomainStores.chat
        val conversation = chat.conversations.value.firstOrNull { it.id == source.conversationId }
            ?: return@withContext false
        if (conversation.characterId != source.role || conversation.groupChat != null) return@withContext false
        runCatching {
            val song = localSong(context, source) ?: return@runCatching false
            val current = chat.recordedMessage(source.conversationId, source.messageId) ?: return@runCatching false
            if (target(current, conversation.characterId) != source) return@runCatching false
            ElevenLabsMusic.play(song)
        }.getOrDefault(false)
    }

    private fun localSong(context: Context, target: Target): ElevenLabsMusic.Song? =
        ElevenLabsMusic.savedSong(context, target.role, target.fileName)
}
