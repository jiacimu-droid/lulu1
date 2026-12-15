package com.jiacimu.lulu.system

import android.app.KeyguardManager
import android.content.Context
import com.jiacimu.lulu.CallPhase
import com.jiacimu.lulu.LuluVoiceCallSession
import com.jiacimu.lulu.ai.ModelPostTransport
import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.MigratedDomainStores
import com.jiacimu.lulu.data.ScreenDemand
import com.jiacimu.lulu.data.SharedExperienceTimeline
import com.jiacimu.lulu.data.SharedTimelineEvent
import com.jiacimu.lulu.data.ToolRouter
import com.jiacimu.lulu.recalledMessageIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** A stopped delivery is not a model answer, a failure to capture, or a
 * character decision. Exposes no pixels, package, source text, or identifier. */
internal class ScreenDeliveryStopped(
    val chatAlreadySent: Boolean,
    val previousWriteStarted: Boolean,
) : Exception(when {
    previousWriteStarted -> "画面已开始传送，后续发送已停止"
    chatAlreadySent -> "截图已发到聊天，本次未传给模型"
    else -> "已取得画面，本次未传给模型"
})

/** Only the pending post-tool request. Never authorizes capture, edits an owner
 * setting, undoes an earlier send, or changes a stored execution receipt. */
internal class PendingScreenResult private constructor(
    private val context: Context,
    private val role: String,
    private val requestId: String,
    private val tool: String,
    private val fingerprint: String,
    private val requested: Boolean,
    private val source: SharedTimelineEvent?,
    private val callId: String = "",
) {
    private val continuous = ScreenDisclosureHistory.observe(context, role, requested, tool == "phone_ui")
    private val receipt = "tool-$role-$requestId"

    private fun allowed(pkg: String): Boolean {
        if (LuluScreenAwareness.authorizationBlockReason(context, role, requested) != null ||
            LuluScreenAwareness.captureWindowReason(context, pkg) != null ||
            context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) return false
        val characters = MigratedDomainStores.characters
        if (role !in characters.settings.value || characters.isDeleted(role)) return false
        if (callId.isNotBlank()) {
            val call = LuluVoiceCallSession.state.value
            if (call.characterId != role || call.callExperienceId != callId || call.phase != CallPhase.Connected ||
                (source != null && call.conversationId != source.sessionId)) return false
        }
        return true
    }

    /** A replay proves execution, not that the original model body was delivered.
     * The same group speaker can be nominated again with the same request ID.
     * Project only durable facts; a reopened grant must not expose old screen
     * content. The router's original result and any real chat send stay intact. */
    fun replayFacts(result: JSONObject?): JSONObject? {
        if (result?.optBoolean("replayedHistoricalReceipt") != true || !result.optBoolean("success") ||
            result.optString("status") != "observed" || result.optString("mode") == "independent_virtual_display")
            return null
        val facts = JSONObject()
        for (key in listOf("success", "status", "replayedHistoricalReceipt", "executedThisInvocation",
                "originalRequestId", "originalFinishedAt", "capturedAt", "frameUserRequested",
                "screenRecordSaved", "screenRecordId", "sentToChat", "conversationId", "evidenceId",
                "deliveredMessageIds")) {
            if (result.has(key)) facts.put(key, result.get(key))
        }
        return facts.put("summary", if (result.optBoolean("sentToChat"))
            "历史主屏截图已实际发到私聊；本次未重新取帧或发送图片"
        else "历史主屏取帧已执行；本次未重新取帧，回执本身不证明已看到画面")
    }

    /** Validate the exact durable result, not the last tool event. A later
     * unrelated utterance is not a withdrawal of this source. */
    fun bind(result: String): Gate = bind(result, null)

    fun bind(result: String, currentMember: (() -> Boolean)?): Gate {
        val ids = listOfNotNull(receipt, source?.id)
        val snapshot = SharedExperienceTimeline.eventsByIds(role, listOf(receipt)).singleOrNull()
        val pkg = runCatching {
            require(snapshot != null && snapshot.source == "tool-router" && snapshot.taskId == requestId &&
                snapshot.evidenceKind == EventEvidenceKind.ToolResult)
            val record = JSONObject(snapshot.content)
            require(record.optString("characterId") == role && record.optString("requestId") == requestId &&
                record.optString("tool") == tool && record.optString("fingerprint") == fingerprint &&
                record.optString("result") == result)
            val body = JSONObject(result)
            require(body.optBoolean("success") && body.optString("status") == "observed" &&
                (body.optBoolean("sentToChat") || (body.optBoolean("framePendingModel") &&
                    body.getBoolean("frameUserRequested") == requested)))
            require(tool != "phone_ui" || body.optString("mode") == "foreground_accessibility")
            require(!requested || source != null)
            body.getString("packageName")
        }.getOrNull()
        return Gate(runCatching { JSONObject(result).optBoolean("sentToChat") }.getOrDefault(false)) {
            runCatching {
                pkg != null && allowed(pkg) && currentMember?.invoke() != false &&
                    SharedExperienceTimeline.eventsByIds(role, ids).let { live ->
                        live.any { it == snapshot } && (source == null || source in live &&
                            source.id !in recalledMessageIds(MigratedDomainStores.chat.messages(source.sessionId).value))
                    } && continuous()
            }.getOrDefault(false)
        }
    }

    class Gate(private val sent: Boolean, private val valid: () -> Boolean) : () -> Boolean {
        private val stopped = java.util.concurrent.atomic.AtomicBoolean()
        private val attempted = java.util.concurrent.atomic.AtomicBoolean()

        override fun invoke(): Boolean {
            if (!valid()) stopped.set(true)
            return !stopped.get()
        }

        fun beforeWrite(): Boolean = invoke().also { if (it) attempted.set(true) }

        fun terminal(): ScreenDeliveryStopped {
            check(stopped.get())
            return ScreenDeliveryStopped(sent, attempted.get())
        }

        suspend fun <T> send(block: suspend () -> Result<T>): Result<T> {
            return try {
                ModelPostTransport.withBodyCheck(::beforeWrite, block)
            } catch (error: CancellationException) {
                currentCoroutineContext().ensureActive()
                // Never reinterpret unrelated cancellation by checking a setting later.
                if (!stopped.get()) throw error
                Result.failure(terminal())
            }
        }
    }

    companion object {
        /** Ordinary owner display only. No call, virtual screen, permanent
         * permission or model-generated evidence is constructed here. */
        fun observation(context: Context, role: String, requestId: String, tool: String,
            fingerprint: String, requested: Boolean, source: SharedTimelineEvent?): PendingScreenResult {
            require(tool == "capture_screen" || tool == "read_screen")
            return PendingScreenResult(context.applicationContext, role, requestId, tool, fingerprint,
                requested, source)
        }

        fun begin(context: Context, role: String, requestId: String, tool: String, args: JSONObject,
            demand: ScreenDemand?, source: SharedTimelineEvent?, callId: String): PendingScreenResult? {
            if (!args.optBoolean("_handoffToRole") || args.optBoolean("saveToAlbum") ||
                !(tool == "capture_screen" || tool == "read_screen" ||
                    (tool == "phone_ui" && args.optString("action") == "inspect"))) return null
            return PendingScreenResult(context, role, requestId, tool, ToolRouter.requestFingerprint(tool, args),
                demand?.matches(role, tool, args) == true, source, callId)
        }

        suspend fun <T> submit(allowed: Gate?, send: suspend () -> Result<T>): Result<T> =
            if (allowed == null) send() else allowed.send(send)
    }
}
