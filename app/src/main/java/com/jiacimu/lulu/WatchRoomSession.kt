package com.jiacimu.lulu

import android.content.SharedPreferences
import android.widget.VideoView
import java.util.UUID

/**
 * A source owns one room on disk. A View attachment is a separate, shorter lease.
 * All mutations happen on the main thread. Off-main admission checks read only
 * the volatile flag on a reaction, never the player's state or Compose delegates.
 */
internal class WatchRoomSession private constructor(
    private val prefs: SharedPreferences,
    val key: String,
    val roomId: String,
    val videoUri: String,
) {
    private val prefix = key + roomId
    val evidence = WatchPlaybackEvidence.restore(prefs.getString("$prefix:watched", "").orEmpty())
    var position = prefs.getLong("$prefix:position", prefs.getLong(key + "position", 0L)).coerceAtLeast(0L)
        private set
    var open = true
        private set
    private var attached: Player? = null
    private var pending: Reaction? = null

    class Player(val view: VideoView) {
        var decoder: Any? = null
        var completed = false
        var seeking = false
        var pendingSample: Long? = null
        var coalesced = false

        // The surface may have gone away before Compose receives onDispose.
        fun readHead() = try { view.currentPosition.toLong() } catch (_: IllegalStateException) { -1L }
        fun running() = try { view.isPlaying } catch (_: IllegalStateException) { false }
    }

    class Reaction(val snapshot: WatchPlaybackEvidence, val at: Long, val automatic: Boolean) {
        @Volatile private var valid = true
        fun allowed() = valid
        fun revoke() { valid = false }
    }

    fun owns(player: Player): Boolean = open && attached === player

    fun bind(view: VideoView): Player? {
        if (!open) return null
        attached?.let(::release)
        return Player(view).also { attached = it }
    }

    fun prepared(player: Player, decoder: Any): Boolean {
        if (!owns(player)) return false
        if (player.decoder === decoder) return false
        invalidate()
        evidence.pause()
        player.decoder = decoder
        player.seeking = false
        player.pendingSample = null
        player.completed = false
        return true
    }

    fun failed(player: Player, decoder: Any?): Boolean {
        if (!owns(player) || (player.decoder != null && player.decoder !== decoder)) return false
        invalidate()
        evidence.pause()
        player.decoder = null
        player.seeking = false
        return true
    }

    fun react(player: Player, at: Long, automatic: Boolean): Reaction? {
        if (!owns(player) || player.decoder == null || pending != null) return null
        return Reaction(WatchPlaybackEvidence.restore(evidence.encode()), at, automatic).also { pending = it }
    }

    fun finish(reaction: Reaction): Boolean {
        if (pending !== reaction) return false
        invalidate()
        return true
    }

    fun invalidate(automaticOnly: Boolean = false): Boolean {
        val reaction = pending ?: return false
        if (automaticOnly && !reaction.automatic) return false
        reaction.revoke()
        pending = null
        return true
    }

    fun seek(player: Player, to: Long) {
        if (!owns(player) || player.decoder == null) return
        invalidate()
        evidence.pause()
        player.completed = false
        player.coalesced = player.seeking
        player.seeking = true
        player.pendingSample = null
        position = to.coerceIn(0L, Int.MAX_VALUE.toLong())
        player.view.seekTo(position.toInt())
        persist()
    }

    fun seekComplete(player: Player, decoder: Any, playing: Boolean) {
        if (!owns(player) || player.decoder !== decoder || !player.seeking) return
        player.seeking = false
        player.pendingSample = null
        // The decoder can land on a different key frame than the requested seek.
        // Use the delivered playhead, not the unobserved interval in between.
        // A drag may queue several seeks with no per-request callback ID.
        // For those, the next real playback sample sets a fresh anchor.
        if (playing && !player.coalesced) evidence.begin(head(player))
    }

    fun sample(player: Player): Long? {
        if (!owns(player) || player.decoder == null) return null
        if (!player.seeking) return head(player)
        // Some backends omit the callback on non-seekable streams. Do not
        // interpolate across a jump: re-anchor after real forward movement.
        val actual = player.readHead()
        val previous = player.pendingSample
        player.pendingSample = actual
        if (previous == null || previous < 0L || actual <= previous || !player.running()) return null
        player.seeking = false
        evidence.pause()
        position = actual
        return actual
    }

    fun head(player: Player): Long {
        if (!owns(player) || player.decoder == null || player.completed || player.seeking) return position
        // An unprepared, detached or completed decoder may report 0 or -1.
        // An explicit rewind to zero already set position to zero in seek().
        val actual = player.readHead()
        if (actual > 0L) position = actual
        return position
    }

    fun save(player: Player) {
        if (!owns(player)) return
        position = head(player)
        persist()
    }

    fun complete(player: Player, decoder: Any, duration: Long, playing: Boolean): Boolean {
        if (!owns(player) || player.decoder !== decoder || player.completed) return false
        if (playing && !player.seeking) evidence.advance(duration, true)
        evidence.pause()
        player.seeking = false
        player.completed = true
        position = duration.coerceAtLeast(0L)
        persist()
        return true
    }

    private fun persist() {
        prefs.edit().putLong("$prefix:position", position)
            .putString("$prefix:watched", evidence.encode()).apply()
    }

    fun release(player: Player) {
        if (!owns(player)) return
        invalidate()
        save(player)
        attached = null
        player.decoder = null
        evidence.pause()
        // Surface teardown may already have released the underlying decoder.
        try { player.view.pause() } catch (_: IllegalStateException) { }
        try { player.view.stopPlayback() } catch (_: IllegalStateException) { }
    }

    fun close() {
        if (!open) return
        attached?.let(::release)
        open = false
        invalidate()
        evidence.pause()
    }

    fun replace(uri: String): WatchRoomSession? {
        if (!open || uri.isBlank()) return null
        close()
        val next = UUID.randomUUID().toString()
        prefs.edit().putString(key + "video", uri).putString(key + "subtitle", "")
            .putString(key + "room", next).putLong(key + next + ":position", 0L).apply()
        return WatchRoomSession(prefs, key, next, uri)
    }

    companion object {
        fun open(prefs: SharedPreferences, key: String) = WatchRoomSession(
            prefs, key, prefs.getString(key + "room", "").orEmpty().ifBlank { UUID.randomUUID().toString() },
            prefs.getString(key + "video", "").orEmpty(),
        )
    }
}
