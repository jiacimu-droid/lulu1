package com.jiacimu.lulu.data

import android.content.Context
import android.net.Uri
import com.jiacimu.lulu.decodeQqChatImage
import com.jiacimu.lulu.encodeQqChatImage
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/** Only a committed owner row can publish a new picker file. Legacy names are never inferred to be drafts. */
internal object QqPhotoPublication {
    const val DRAFTS = "qq-photo-drafts"
    private const val MEDIA = "qq-user-photos"
    private const val PENDING = ".owner-pending-v1"
    private val name = Regex("""chat-owner-v1-[0-9a-f-]{36}\.(jpg|webp|png)""")

    // Only new names published after each ZIP's SQLite snapshot. No chat lock across the file walk.
    private val backups = java.util.concurrent.CopyOnWriteArraySet<Backup>()

    class Backup : java.io.Closeable {
        private val later = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        init { backups.add(this) }
        fun databaseCopied() = later.clear()
        fun published(leaf: String) { later.add(leaf) }

        // Check the ticket first: publication registers the name before unlinking the ticket.
        fun excluded(file: File): Boolean = file.name == PENDING || (name.matches(file.name) &&
            (File(file.parentFile, "$PENDING/${file.name}").exists() || file.name in later))

        override fun close() { backups.remove(this) }
    }

    private fun receipt(chat: String, body: String) =
        MessageDigest.getInstance("SHA-256").digest("$chat\u0000$body".toByteArray())

    fun isCandidate(row: LuluChatMessage) =
        row.sender == LuluChatMessage.Sender.User && row.status == LuluChatMessage.Status.Sent &&
            !row.onBehalfByOwner && row.content.startsWith("⟪CHAT_IMAGE:")

    /** Run inside the row storage gate, strictly after commit or after a successful cold read.
     * Never convert cleanup failure into "message not saved"; a later cold read can retry. */
    fun confirm(files: File, row: LuluChatMessage, justCommitted: Boolean) {
        runCatching {
            val uri = decodeQqChatImage(row.content)?.imageUri ?: return
            val leaf = Uri.parse(uri).lastPathSegment ?: return
            if (!name.matches(leaf)) return
            val target = File(files, "$MEDIA/$leaf")
            val ticket = File(files, "$MEDIA/$PENDING/$leaf")
            if (uri == Uri.fromFile(target).toString() && target.isFile && ticket.length() == 32L &&
                ticket.readBytes().contentEquals(receipt(row.conversationId, row.content))) {
                if (justCommitted) backups.forEach { it.published(leaf) }
                ticket.delete()
            }
        }
    }

    fun needsRecovery(files: File): Boolean =
        runCatching { !File(files, "$MEDIA/$PENDING").list().isNullOrEmpty() }.getOrDefault(false)

    /** Returns true if the row is durable but a later notification failed. No retry in that case. */
    fun append(app: Context, draft: File, chat: LuluChatStore, id: String, caption: String,
               description: String, quoteId: String?): Boolean {
        require(draft.parentFile == File(app.cacheDir, DRAFTS) && draft.isFile && draft.length() > 0)
        val target = File(app.filesDir, "$MEDIA/chat-owner-v1-${UUID.randomUUID()}.${draft.extension}")
        require(name.matches(target.name))
        val body = encodeQqChatImage(Uri.fromFile(target).toString(), caption, description)
        val ticket = File(target.parentFile, "$PENDING/${target.name}")
        ticket.parentFile!!.mkdirs()
        check(ticket.createNewFile())
        try {
            ticket.writeBytes(receipt(id, body))
            // No second copy, overwriting an existing destination is forbidden.
            Files.move(draft.toPath(), target.toPath())
        } catch (error: Exception) {
            if (!target.exists()) ticket.delete()
            throw error
        }
        try {
            chat.sendUserMessage(id, body, quoteId)
            return false
        } catch (error: Exception) {
            // The DB may already have accepted the row even though a downstream callback threw.
            if (!ticket.exists() || chat.messages(id).value.any {
                    isCandidate(it) && it.conversationId == id && it.content == body
                }) return true
            // Leave the guard in place until the file is actually out of the backup tree.
            Files.move(target.toPath(), draft.toPath())
            ticket.delete()
            throw error
        }
    }
}
