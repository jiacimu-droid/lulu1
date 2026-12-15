package com.jiacimu.lulu.data

import com.jiacimu.lulu.captureReplySourceWatermark
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** An explicit native delivery, not another publication or a command to replay model output. */
internal object WorkshopResend {
    private const val OP = "work_resend"
    // The common action wire copies the author's optional top-level reason
    // into args. Accept it as description only; it never grants or routes a send.
    private val fields = setOf("op", "id", "expectedVersion", "commitmentTaskId",
        "workshopRevision", "reportToUser", "reason")

    fun matches(tool: String, args: JSONObject?): Boolean =
        tool == "self_workshop" && args?.optString("op") == OP

    suspend fun deliver(
        role: String, args: JSONObject, cause: SharedTimelineEvent?,
        autonomousLifeTurn: Boolean, canSend: () -> Boolean,
    ): JSONObject {
        val version = (args.opt("expectedVersion") as? Number)?.toDouble()
        require(version != null && version in 1.0..999_999_999.0 && version == version.toInt().toDouble()) {
            "请使用原作品当前已发布的版本号 expectedVersion，而不是草稿版本"
        }
        require(args.keys().asSequence().all { it in fields } && (args.isNull("reason") || args.opt("reason") is String)) {
            "重发只选择作品与已发布版本；不能指定别的收件人、改稿或发布"
        }
        val ref = WorkshopHtmlWorks.giftRef("[作品|${args.optString("id")}|${version.toInt()}]")
            ?: error("未找到本角色有效的作品编号")
        val lease = currentCoroutineContext()[PrivateTurnSources]
        require(!autonomousLifeTurn && role.isNotBlank() && !role.startsWith("resident:") &&
            lease != null && cause != null && cause.source == "message" &&
            cause.evidenceKind == EventEvidenceKind.UserStatement && lease.ownsOwnerEvidence(cause)) {
            "只能根据当前同角色真实私聊，在这条私聊里重发"
        }
        check(canSend()) { "本角色暂不能向此私聊发送" }
        val source = captureReplySourceWatermark(cause.sessionId, role, setOf(cause.id))
        require(source != null && source.visibleGroupScene == null && source.sourceRevisions[cause.id] == cause.revision) {
            "原私聊消息已发生变化，未发送卡片"
        }

        // Two routes may allocate different tool request IDs for the same
        // authored turn. Neither the title nor the work forever owns the send.
        val messageId = "work-resend-" + UUID.nameUUIDFromBytes(
            listOf(role, cause.sessionId, cause.id, ref.id, ref.version.toString())
                .joinToString("\u0000").toByteArray(Charsets.UTF_8),
        )
        val (message, fresh) = MigratedDomainStores.chat.appendPublishedWorkshopResend(
            source, ref, messageId,
        ) { lease.isCurrent() && canSend() }
        return JSONObject().put("success", true).put("status", "succeeded")
            .put("id", ref.id).put("version", ref.version).put("publishedVersion", ref.version)
            .put("chatCard", message.content).put("conversationId", message.conversationId)
            .put("deliveryStatus", "delivered").put("openedStatus", "unknown")
            .put("executedThisInvocation", fresh)
            .apply {
                if (fresh) put("deliveredMessageIds", JSONArray(listOf(message.id)))
                    .put("summary", "已将原作品的同一已发布版本作为新卡片送达当前私聊；是否打开未知")
                else put("replayedHistoricalReceipt", true).put("existingMessageId", message.id)
                    .put("summary", "同一用户轮次的重发卡此前已真实送达，本次未新增消息")
            }
    }
}
