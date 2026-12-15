package com.jiacimu.lulu.system

import com.jiacimu.lulu.data.SharedTimelineEvent

/**
 * One-shot, role-scoped in-memory frame delivery. Pixel bytes never enter
 * ToolRouter's durable receipts, personality, or shared history.
 *
 * The former 90s TTL was checked only on the NEXT put(): abandoned frames
 * could occupy heap indefinitely when no further phone action followed.
 * Keep an explicit total bound and release immediately under memory pressure.
 */
internal object LuluScreenFrameHandoff {
    private data class Frame(val imageDataUrl: String, val createdAt: Long, val order: Long,
        val observationAt: String? = null, val receipt: SharedTimelineEvent? = null,
        val gate: PendingScreenResult.Gate? = null)

    class Delivery(val dataUrl: String, val gate: PendingScreenResult.Gate? = null,
        val original: SharedTimelineEvent? = null) {
        companion object {
            fun gateFor(frames: List<Pair<String, Delivery>>): PendingScreenResult.Gate? {
                val gates = frames.mapNotNull { it.second.gate }
                return when (gates.size) {
                    0 -> null
                    1 -> gates.single()
                    else -> PendingScreenResult.Gate(false) { gates.all { it() } }
                }
            }
        }
    }
    private const val TTL_MS = 90_000L
    private const val MAX_PENDING = 3
    private const val MAX_FRAME_CHARS = 1_400_000
    private val pending = LinkedHashMap<String, Frame>()
    private val guard = Any()
    private var sequence = 0L

    private fun key(characterId: String, requestId: String) =
        characterId + ":" + requestId

    private fun prune(now: Long) {
        pending.entries.removeIf { now - it.value.createdAt !in 0..TTL_MS }
        while (pending.size > MAX_PENDING) {
            val oldest = pending.minByOrNull { it.value.order }?.key ?: break
            pending.remove(oldest)
        }
    }

    fun put(characterId: String, requestId: String, imageDataUrl: String) =
        store(characterId, requestId, imageDataUrl, null)

    fun putObservation(characterId: String, requestId: String, imageDataUrl: String, capturedAt: String) =
        store(characterId, requestId, imageDataUrl, capturedAt)

    /** Only a physical capture for this route can be sealed, never a raw
     * photo, call, study frame, or another display sharing the same key. */
    fun seal(characterId: String, requestId: String, capturedAt: String, receipt: SharedTimelineEvent,
        gate: PendingScreenResult.Gate) {
        synchronized(guard) {
            val id = key(characterId, requestId)
            val frame = pending[id] ?: return
            if (frame.observationAt == capturedAt && frame.gate == null)
                pending[id] = frame.copy(receipt = receipt, gate = gate)
        }
    }

    private fun store(characterId: String, requestId: String, imageDataUrl: String, capturedAt: String?) {
        require(characterId.isNotBlank() && requestId.isNotBlank())
        require(imageDataUrl.startsWith("data:image/jpeg;base64,"))
        require(imageDataUrl.length <= MAX_FRAME_CHARS) {
            "Virtual screen frame exceeds the in-memory handoff budget"
        }
        synchronized(guard) {
            val now = System.currentTimeMillis()
            prune(now)
            // The same role cannot carry images from earlier undelivered turns.
            pending.keys.removeIf { it.startsWith(characterId + ":") }
            pending[key(characterId, requestId)] = Frame(imageDataUrl, now, ++sequence, capturedAt)
            prune(now)
        }
    }

    fun take(characterId: String, requestId: String): String? =
        synchronized(guard) {
            val now = System.currentTimeMillis()
            prune(now)
            val id = key(characterId, requestId)
            if (pending[id]?.observationAt == null) pending.remove(id)?.imageDataUrl else null
        }

    /** Only the original persisted, same-role capture receipt can supply its transient pixels.
     * A missing/expired/evicted frame is not visual knowledge and is never re-captured here. */
    fun takeForReceipt(context: android.content.Context, characterId: String,
        event: SharedTimelineEvent): Delivery? {
        if (event.characterId != characterId) return null
        if (event.source == com.jiacimu.lulu.LuluCameraLook.SOURCE) {
            val image = take(characterId, event.id) ?: return null
            return Delivery(image).takeIf {
                com.jiacimu.lulu.LuluCameraLook.granted(context, characterId) &&
                    com.jiacimu.lulu.LuluCameraLook.systemGranted(context) &&
                    context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked != true
            }
        }
        if (event.source == "study-watch") {
            return take(characterId, event.id)?.takeIf { studyFrameAllowed(context, characterId, event) }
                ?.let { Delivery(it) }
        }
        if (event.source != "tool-router") return null
        val prefix = "tool-$characterId-"
        if (!event.id.startsWith(prefix)) return null
        val requestId = event.id.removePrefix(prefix)
        val execution = runCatching { org.json.JSONObject(event.content) }.getOrNull() ?: return null
        if (execution.optString("tool") !in setOf("capture_screen", "read_screen")) return null
        val result = runCatching { org.json.JSONObject(execution.optString("result")) }.getOrNull() ?: return null
        if (!result.optBoolean("success") || !result.optBoolean("framePendingModel")) return null
        return synchronized(guard) {
            prune(System.currentTimeMillis())
            val id = key(characterId, requestId)
            val frame = pending[id] ?: return null
            if (frame.observationAt == null) return null
            pending.remove(id)
            // Fail closed even in the short interval between persistence and
            // sealing. Never downgrade this into an unguarded text request.
            val valid = frame.gate?.takeIf { frame.receipt == event &&
                frame.observationAt == result.optString("capturedAt") }
            Delivery(frame.imageDataUrl, valid ?: PendingScreenResult.Gate(false) { false }, frame.receipt)
        }
    }

    fun studyFrameAllowed(context: android.content.Context, characterId: String,
        event: com.jiacimu.lulu.data.SharedTimelineEvent): Boolean {
        if (event.characterId != characterId || event.source != "study-watch") return false
        val result = runCatching { org.json.JSONObject(event.content) }.getOrNull() ?: return false
        val packageName = result.optString("packageName")
        return result.optBoolean("framePendingModel") && packageName.isNotBlank() &&
            LuluStudyWatch.canObserve(context, characterId, event.sessionId) &&
            !LuluScreenAwareness.isCaptureExcluded(context, packageName) &&
            context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked != true
    }

    fun discard(characterId: String, requestId: String) {
        synchronized(guard) { pending.remove(key(characterId, requestId)) }
    }

    /** Memory-pressure eviction intentionally loses an optional frame; the
     * caller must request a new verified image, NEVER reuse an old one. */
    fun clear() {
        synchronized(guard) { pending.clear() }
    }
}
