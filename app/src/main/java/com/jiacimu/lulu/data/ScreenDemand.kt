package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.CallPhase
import com.jiacimu.lulu.LuluVoiceCallSession
import com.jiacimu.lulu.ReplySourceWatermark
import com.jiacimu.lulu.captureReplySourceWatermark
import com.jiacimu.lulu.isReplySourceWatermarkCurrent
import com.jiacimu.lulu.recalledMessageIds
import com.jiacimu.lulu.system.LuluScreenAwareness
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/**
 * An ordinary role decision can attribute ONE screen read to the owner's fresh
 * utterance. It cannot supply the audience, version, authorization or lifetime.
 * No turn is reconstructed from a model argument, quote or tool receipt.
 */
class ScreenDemand private constructor(
    private val source: ReplySourceWatermark,
    private val callId: String,
) {
    private val ref = UUID.randomUUID().toString().take(8)
    // Use the existing protected tool-ID section on transport retries. The
    // closing title prevents adjacent, unrelated context from being pinned.
    internal val guide: String
        get() = "【本轮真实工具对象ID】主屏：仅判断本轮最后一条主人本人私聊/通话原话（代号 $ref）是否直接要求现在看主屏。" +
            "拒绝、已改口、引用、转述、无关或不明确都不算。只有明确要求时，在对应工具或步骤的 args 内加 " +
            "screenRequest={\"intent\":\"direct_now\",\"source\":\"$ref\",\"op\":\"capture_screen\"}，" +
            "op 按实际操作填 capture_screen（含旧别名 read_screen）或 phone_ui.inspect；明确要求另存/发送才依次加 +save/+send。仅本次有效，不能代替设备授权。\n【主屏代号结束】"

    internal fun matches(role: String, name: String, args: JSONObject): Boolean {
        if (role != source.characterId) return false
        val claim = args.optJSONObject("screenRequest") ?: return false
        val op = when (name) {
            "capture_screen", "read_screen" -> "capture_screen" +
                (if (args.optBoolean("saveToAlbum")) "+save" else "") +
                (if (args.optBoolean("sendToChat")) "+send" else "")
            "phone_ui" -> if (args.optString("action").trim().equals("inspect", true)) "phone_ui.inspect" else return false
            else -> return false
        }
        return claim.length() == 3 && claim.opt("intent") == "direct_now" &&
            claim.opt("source") == ref && claim.opt("op") == op
    }

    // The final Android queue check normally sees the same immutable lists and
    // timeline epoch. Do not query the whole history or use text equivalence.
    private class Checked(val epoch: Long, val rows: List<LuluChatMessage>, val rooms: List<LuluConversation>)
    @Volatile private var checked: Checked? = null

    internal fun current(): Boolean {
        if (callId.isNotBlank()) {
            val call = LuluVoiceCallSession.state.value
            if (call.phase != CallPhase.Connected || call.callExperienceId != callId ||
                call.characterId != source.characterId || call.conversationId != source.conversationId) return false
        }
        val chat = MigratedDomainStores.chat
        val epoch = SharedExperienceTimeline.revisions.value
        val rooms = chat.conversations.value
        val rows = chat.messages(source.conversationId).value
        checked?.let { if (it.epoch == epoch && it.rows === rows && it.rooms === rooms) return true }
        if (source.latestUserMessageId in recalledMessageIds(rows) || !isReplySourceWatermarkCurrent(source)) return false
        checked = Checked(epoch, rows, rooms)
        return true
    }

    /** Read the already-consumed private source, never a new "latest" bubble.
     * A later unrelated turn isn't a correction of this turn. No permission
     * can be obtained or spent here. */
    internal fun privateOrigin(): SharedTimelineEvent? {
        if (!privateOwnerCurrent()) return null
        val (id, revision) = source.sourceRevisions.entries.single()
        return SharedExperienceTimeline.eventsByIds(source.characterId, listOf(id)).singleOrNull()?.takeIf {
            it.revision == revision && it.sessionId == source.conversationId &&
                it.source == "message" && it.evidenceKind == EventEvidenceKind.UserStatement
        }
    }

    // The bound result already verifies the exact source revision together
    // with the receipt on every write. Check chat ownership without a second query.
    internal fun privateOwnerCurrent(): Boolean {
        if (callId.isNotBlank() || source.visibleGroupScene != null) return false
        val id = source.sourceRevisions.keys.singleOrNull() ?: return false
        val chat = MigratedDomainStores.chat
        if (chat.conversations.value.none { it.id == source.conversationId && it.groupChat == null &&
                it.characterId == source.characterId }) return false
        val rows = chat.messages(source.conversationId).value
        return rows.any { it.id == id && it.sender == LuluChatMessage.Sender.User &&
            it.status == LuluChatMessage.Status.Sent && !it.onBehalfByOwner && it.content == source.sourceContents[id] }
    }

    /** Before any controls or pixels. Tool retries, aliases and concurrent
     * primary/side plans share the same opaque, revision-scoped spent marker. */
    internal fun consume(context: Context): Boolean = synchronized(Companion) {
        if (!current() || !LuluScreenAwareness.onDemandAllowed(context, source.characterId)) return false
        val id = source.sourceRevisions.entries.single()
        val material = org.json.JSONArray().put(source.characterId).put(source.conversationId).put(id.key).put(id.value).toString()
        val key = "spent_screen_request:" + MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        val prefs = LuluScreenAwareness.preferences(context)
        !prefs.contains(key) && prefs.edit().putBoolean(key, true).commit()
    }

    companion object {
        /** Call before the existing model turn, only for actually displayed
         * owner input. A group witness, a forwarded line and a replay are not
         * a direct private request for the physical owner screen. */
        internal fun begin(
            context: Context, role: String, room: String, freshIds: Collection<String>, callId: String = "",
        ): ScreenDemand? {
            if (room.isBlank() || freshIds.isEmpty() || role.isBlank() || role.startsWith("resident:") ||
                !LuluScreenAwareness.onDemandAllowed(context, role)) return null
            val latest = MigratedDomainStores.chat.messages(room).value.lastOrNull {
                it.sender == LuluChatMessage.Sender.User && it.status == LuluChatMessage.Status.Sent
            } ?: return null
            if (latest.id !in freshIds || latest.onBehalfByOwner || latest.content.isBlank() ||
                com.jiacimu.lulu.decodeQqForwardedChat(latest.content) != null ||
                (latest.id.startsWith("voice-") && (callId.isBlank() || !latest.id.startsWith("voice-$callId-user-")))) return null
            val mark = captureReplySourceWatermark(room, role, setOf(latest.id)) ?: return null
            if (mark.visibleGroupScene != null) return null
            return ScreenDemand(mark, callId).takeIf { it.current() }
        }
    }
}
