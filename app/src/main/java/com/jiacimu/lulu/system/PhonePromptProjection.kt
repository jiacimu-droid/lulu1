package com.jiacimu.lulu.system

import com.jiacimu.lulu.data.EventEvidenceKind
import com.jiacimu.lulu.data.LuluChatMessage
import com.jiacimu.lulu.data.SharedTimelineEvent

/** Text-only projection for ordinary calls. The shared actor/commitment protocols,
 * runtime tool permissions, observations and memory selection are still authoritative. */
internal object PhonePromptProjection {
    fun useChannelInstruction(ordinaryPhone: Boolean, phoneScene: Boolean, rewriting: Boolean): Boolean =
        ordinaryPhone && phoneScene && !rewriting

    val replyAndDevice = """
        【电话回复与设备】reply 可附 steps，按选择顺序真正执行；想安静可用 silent 加 steps。依赖前一步真实成功时写 requiresPreviousSuccess=true，等待屏幕授权不等于看见画面。用已授权能力的真实参数，sideActions 不得绕过权限；动作和送达以各自回执为准。
        音量相对变化用 control_volume 的 adjust 和有符号 deltaPercent。要复查原责任可用 schedule_commitment_review(taskId, at=本人选择的未来ISO时刻, reason)，不重置叫醒次数、不重复来电。当前电话可用的 ring_in_call_wake 是1至15秒本机铃声，不生成新来电。
    """.trimIndent()

    fun media(verifiedState: String): String = """
        【当前电话音乐状态】$verifiedState
        仅有新的真实用户发言时，按本人对原话的理解选 mediaUnderstanding={"music":"unchanged|stop|play","wake":"unconfirmed|confirmed","reason":"本轮依据"}。stop 是现在要停或保持停止；play 必须是本轮新的播放意愿；无新要求用 unchanged。只有明确确认本轮已经醒来才用 confirmed；说话、翻身、未回复均不证明已醒。无新发言省略这两个理解字段，不重放旧要求。是否行动仍由本人决定并以授权执行回执为准。
        如答应稍后真播，在 reply 填 afterCallMedia={"trigger":"in_call","delaySeconds":180,"command":"play","volumePercent":35}；秒数、音量按现场，系统限幅。in_call 从决定起计时、挂断即取消；明确要求挂断后播用 call_end；不限定通话可用 now。播放器必须真实且已授权，不编造歌曲或假装已播。
        角色说话可暂时让播放器暂停；本轮可用 musicAfterSpeech="resume" 或 "stay_paused"，省略则保持暂停。用户自己暂停后不能根据旧安排或挂断自动重播。
    """.trimIndent()

    // Only these help examples have a separate, already-injected authoritative
    // parameter line. Keep all other examples, particularly workshop/app schema.
    val redundantToolExamples = setOf(
        "send_group_message", "create_group_chat", "send_friend_request", "respond_friend_request",
        "send_private_sticker", "send_group_sticker", "respond_duel_invite", "send_private_message",
        "start_call", "web_search", "image_search", "sing_song", "control_music", "control_volume",
        "save_photo", "set_self_avatar", "inspect_profile_avatars", "write_phone_memo",
        "reschedule_personal_activity", "cancel_personal_activity",
    )

    const val transcriptHeading = "【电话最近对话｜已发生的原话】"
    const val transcriptBoundary = "这些是双方曾实际说过的话，不证明其中提到的行动已完成。"

    fun transcriptChannel(message: LuluChatMessage): String =
        if (message.id.startsWith("voice-")) "电话" else "私聊"

    fun originalCopies(
        presented: List<LuluChatMessage>,
        events: List<SharedTimelineEvent>,
        unavailable: Set<String>,
    ): Set<String> {
        val byId = presented.associateBy { it.id }
        return events.asSequence().filter { it.id in byId && it.id !in unavailable }
            .groupBy { it.id }.entries.mapNotNull { (id, versions) ->
                val message = byId.getValue(id)
                val kind = when (message.sender) {
                    LuluChatMessage.Sender.User -> EventEvidenceKind.UserStatement
                    LuluChatMessage.Sender.Character -> EventEvidenceKind.CharacterStatement
                    LuluChatMessage.Sender.System -> return@mapNotNull null
                }
                if (message.status != LuluChatMessage.Status.Sent || message.onBehalfByOwner)
                    return@mapNotNull null
                id.takeIf {
                    versions.all { event ->
                        event.source == "message" && event.channel == transcriptChannel(message) &&
                            event.evidenceKind == kind && event.revision == 1L &&
                            event.sessionId == message.conversationId &&
                            event.occurredAt.toEpochMilli() == message.createdAt.toEpochMilli() &&
                            message.content.trim() == event.content && event.content.isNotBlank()
                    }
                }
            }.toSet()
    }

    val modalityBoundary = """
        按真实话语与本人性格决定说话、行动或沉默。用户最新纠正及核实的健康资料优先；过期则保留不确定性。未结束的真实责任、个人挂心与当前目标分别保留。
        真实动作须用对应工具并以回执为准；家具变更使用 digital_world_action，跨会话的真实消息只进入其目标会话，不把私聊透露到群聊。
        gesture（可见动作）、statusText（持续处境）、mood（感受）只写本轮真实变化，不照抄台词、心声或执行回执。
    """.trimIndent()
}
