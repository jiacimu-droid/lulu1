package com.jiacimu.lulu

import java.io.File
import java.util.UUID

/**
 * One chat purchase or replay, not a permanent blacklist of message IDs.
 * Only the final app-private rename shares a monitor with withdrawal.
 * No provider, dispatcher, media callback or chat-store read is run under it.
 */
internal class ChatVoiceTicket(val messageId: String, val archive: Boolean = false) {
    @Volatile var withdrawn = false
        private set

    @Synchronized fun withdraw() { withdrawn = true }

    // Never include a pending synthesis in the app backup. cache/ and files/ share the app volume.
    fun stage(cacheDir: File) = File(cacheDir, "chat-speech-${UUID.randomUUID()}.partial")

    @Synchronized fun publish(staged: File, target: File): Boolean =
        !withdrawn && staged.length() > 0L && staged.renameTo(target)
}
