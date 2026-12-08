package com.jiacimu.lulu

import com.jiacimu.lulu.data.CompanionPresenceState
import com.jiacimu.lulu.data.PerceptionWakePlan
import com.jiacimu.lulu.data.ProactivePerceptionPolicy
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The time of a saved thought and the time of a perception attempt are different facts. */
internal object PerceptionStatusPresentation {
    /**
     * Only the currently selected role's last real failed/blocked operation
     * should produce an inline error in "此刻". Normal self-chosen silence
     * and unchanged thoughts must never be reported as crashes.
     */
    fun errorFor(state: CompanionPresenceState?): String? {
        val note = state?.lastPerceptionNote?.trim().orEmpty()
        if (note.isBlank()) return null
        return when {
            note.startsWith("感知失败") -> note
            note.startsWith("模型请求失败") -> note
            note.startsWith("通话结束后的感知尚未完成") -> note
            note.startsWith("动作失败") -> note
            note.startsWith("动作未完成") -> note
            note.startsWith("模型回复格式不完整") -> note
            note.startsWith("回复处理失败") -> note
            note.contains("排程失败") -> note
            note.startsWith("感知暂停") -> note
            note == "模型返回了空状态" -> "感知未完成 · 模型返回了空状态"
            else -> null
        }
    }

    /**
     * An attempt to recover an older failure is a running task, not a new failure.
     * Only explicit stage errors are called failures; never grep for "失败" in
     * an arbitrary human-readable trigger.
     */
    fun status(note: String, lastAtKnown: Boolean, priorFailure: Boolean = false): String = when {
        !lastAtKnown -> "暂无记录"
        errorNote(note) -> "异常"
        note.startsWith("感知启动") -> "进行中"
        note.startsWith("感知成功") -> "已完成"
        note.startsWith("旧消息已由其他回复处理") -> "已跳过重复"
        priorFailure -> "待确认"
        else -> "已更新"
    }

    fun errorNote(note: String): Boolean =
        note.startsWith("感知失败") || note.startsWith("模型请求失败") ||
            note.startsWith("模型回复格式不完整") || note.startsWith("动作失败") ||
            note.startsWith("动作未完成") || note.startsWith("回复处理失败") ||
            note.startsWith("新消息重试排程失败") ||
            note.startsWith("感知暂停") || note.startsWith("通话结束后的感知尚未完成") ||
            note == "模型返回了空状态"

    fun lines(state: CompanionPresenceState?, policy: ProactivePerceptionPolicy,
        plan: PerceptionWakePlan?, online: Boolean, inCall: Boolean,
        now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<String> = buildList {
        fun time(at: Instant) = at.atZone(zone).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        state?.lastPerceptionAt?.let {
            val note = state.lastPerceptionNote
            val outcome = when {
                errorNote(note) -> note.take(110)
                note.startsWith("感知启动") -> "进行中 · 尚无完成记录"
                note.startsWith("感知成功") && note.contains("silent", ignoreCase = true) -> "已感知 · 选择安静"
                note.startsWith("感知成功") -> "已完成"
                else -> "已更新"
            }
            add("最近感知 · ${time(it)} · $outcome")
        } ?: add("尚无感知记录")
        when {
            inCall -> add("通话中 · 持续在线陪伴")
            online -> {
                add("在线中 · 新消息和真正的场景事件可触发即时感知")
                add("不进行固定2分半轮询；本次5分钟窗口到期时由角色决定继续或休眠")
            }
            !policy.enabled -> add("自动唤醒已关闭")
            plan == null -> add("下次唤醒尚未排定")
            else -> {
                if (plan.policySignature.contains(":self-directed=") &&
                    !plan.policySignature.contains(":self-directed=none:")) {
                    add("下次本人活动 · ${time(plan.dueAt)}" + if (plan.dueAt <= now) " · 等待系统执行" else "")
                    add("由角色自己的日程唤醒 · 不额外安排固定间隔的感知")
                } else if (plan.policySignature.contains(":study=") &&
                    !plan.policySignature.contains(":study=none:")) {
                    add("本人安排的学习回看 · ${time(plan.dueAt)}" + if (plan.dueAt <= now) " · 等待系统执行" else "")
                } else if (plan.policySignature.contains(":authored=") &&
                    !plan.policySignature.contains(":authored=none:")) {
                    add("本人选定醒来 · ${time(plan.dueAt)}" + if (plan.dueAt <= now) " · 等待系统执行" else "")
                    add("日常作息仅供参考 · 真实日程或互动可以提前唤醒")
                } else {
                    add("下次重新感知 · ${time(plan.dueAt)}" + if (plan.dueAt <= now) " · 已到时间，等待执行" else "")
                    add("本人尚未安排时间 · 5 分钟后重新决定")
                }
            }
        }
    }
}
