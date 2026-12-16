package com.jiacimu.lulu.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

data class UserInteractionPresence(
    val appVisible: Boolean? = null,
    val visibilityAt: Instant? = null,
    val conversationId: String? = null,
    val lastTouchAt: Instant? = null,
)

/** Only actual lifecycle/touch signals: an open page cannot prove attention or message reading. */
object UserInteractionPresenceStore {
    // A fast pause and return can be conflated by a StateFlow collector. Keep
    // an in-process epoch for state that must never survive that round trip.
    @Volatile private var routeEpoch = 0L
    internal fun currentRouteEpoch(): Long = routeEpoch

    private var prefs: android.content.SharedPreferences? = null
    private val mutableState = MutableStateFlow(UserInteractionPresence())
    val state = mutableState.asStateFlow()

    @Synchronized fun initialize(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences("lulu_user_interaction_presence_v1", Context.MODE_PRIVATE)
        val touchedAt = prefs?.getLong("lastTouchAt", 0L)?.takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        // A previous process's visible page is not evidence about the current foreground app.
        mutableState.value = UserInteractionPresence(lastTouchAt = touchedAt)
    }

    @Synchronized fun setAppVisible(visible: Boolean, now: Instant = Instant.now()) {
        if (mutableState.value.appVisible != visible) routeEpoch++
        mutableState.value = mutableState.value.copy(appVisible = visible, visibilityAt = now)
    }

    @Synchronized fun setConversation(conversationId: String?) {
        if (mutableState.value.conversationId != conversationId) routeEpoch++
        mutableState.value = mutableState.value.copy(conversationId = conversationId)
    }

    @Synchronized fun touch(now: Instant = Instant.now()) {
        mutableState.value = mutableState.value.copy(lastTouchAt = now)
        prefs?.edit()?.putLong("lastTouchAt", now.toEpochMilli())?.apply()
    }

    fun context(characterId: String, now: Instant = Instant.now()): String {
        val conversations = MigratedDomainStores.chat.conversations.value.filter {
            it.characterId == characterId || it.groupChat?.members?.any { member -> member.characterId == characterId } == true
        }
        val messages = conversations.flatMap { conversation ->
            MigratedDomainStores.chat.messages(conversation.id).value.filter { message ->
                message.sender != LuluChatMessage.Sender.Character ||
                    message.authorCharacterId == characterId ||
                    (message.authorCharacterId == null && conversation.groupChat == null)
            }
        }
            .filter { it.status == LuluChatMessage.Status.Sent && it.createdAt <= now }
        val lastUser = messages.filter { it.sender == LuluChatMessage.Sender.User }.maxByOrNull { it.createdAt }
        val lastRole = messages.filter { it.sender == LuluChatMessage.Sender.Character &&
            (it.authorCharacterId == characterId || it.authorCharacterId == null) }.maxByOrNull { it.createdAt }
        // The open conversation ID remains useful to notification delivery,
        // but page selection is NOT relationship or emotion evidence.
        return describe(state.value, null, lastUser?.createdAt, lastRole?.createdAt, now)
    }

    /**
     * Read-only, per-turn attention evidence. It is not a bedtime alarm, a
     * character emotion, a newly inferred user fact or a persistent goal.
     * The same cue can reach private chat, calls and autonomous perception
     * through UserDevicePerception without a second model request.
     */
    internal fun salientTimeCue(
        presence: UserInteractionPresence,
        relevantPage: Boolean?,
        lastUserAt: Instant?,
        now: Instant,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val recentSpeechMinutes = lastUserAt?.takeUnless { it.isAfter(now) }
            ?.let { Duration.between(it, now).toMinutes() }
            ?.takeIf { it in 0L..90L }
        // Touch and tab selection are not a request for concern and should
        // not become a new psychological cue just because it is late at night.
        val hour = now.atZone(zone).hour
        if (hour !in 0..5 || recentSpeechMinutes == null) return ""
        val observations = "约 $recentSpeechMinutes 分钟前确实收到用户发言"
        return """
            【可自主留意的时间线索｜客观证据，并非行动指令】
            用户设备本地时间处于凌晨；$observations。
            这些事实可以与本人的人格、亲疏关系、过去的真实交流及仍在意的事情相关，也可能并不需要特别处理。
            目前尚不确定用户有没有睡过、是否疲惫、是否愿意谈作息；屏幕和触摸也不能证明一直清醒。
            普通凌晨聊天不是必须劝睡，也不需要反复催促；但若你已经接受了有时间目标的提醒、照护或监督责任，这种一般社交克制不能替代原承诺的履行判断。你要结合真实手机交互、获授权的观察、实际完成证据与剩余时间，自己决定现在行动、求证或有理由地等待；不能凭空认定她正在入睡就推迟目标。
            真正在意时仍由你的性格、关系和现场感受决定怎么表达。已表达的关心和用户回应，以及实际行动回执都应作为下一轮真实历史承接。
        """.trimIndent()
    }

    internal fun describe(
        presence: UserInteractionPresence, relevantPage: Boolean?,
        lastUserAt: Instant?, lastRoleAt: Instant?, now: Instant,
    ): String = buildString {
        salientTimeCue(presence, relevantPage, lastUserAt, now)
            .takeIf(String::isNotBlank)?.let { appendLine(it) }
        appendLine("【用户回应与沉默｜实际观察，不等同于已读或真实情绪】")
        appendLine(when (presence.appVisible) {
            true -> "露露机当前处于前台可交互状态；没有提供用户正在浏览哪个列表或聊天页面"
            false -> "露露机当前未处于前台可交互状态；可能切换应用、锁屏或被其他窗口遮挡，具体去向未知"
            null -> "露露机是否在前台未知"
        })
        presence.visibilityAt?.let { appendLine("上述前台状态实际观测于：$it") }
        lastUserAt?.let { appendLine("最近用户真实发言：$it；距今约 ${Duration.between(it, now).seconds} 秒") }
        if (lastRoleAt != null && (lastUserAt == null || lastRoleAt > lastUserAt)) {
            appendLine("你最近发言后尚未收到新的用户回应；已等待约 ${Duration.between(lastRoleAt, now).seconds} 秒")
        }
        appendLine("结合之前的真实对话、关系、已有情绪和获准读取的学习/设备状态，理解这段安静。没有回复的具体原因未知；界面导航、触摸、前台与等待时长都不能证明已读、生气、离开或同意，也不能证明用户正在忙、学习、休息或不想被关心。")
        appendLine("切换到别的应用只证明应用使用线索，不等于正在忙；以前曾说过忙也不是今天此刻仍忙的证据。应区分上次用户亲口说了什么、此刻实际观察到什么、自己尚未核实的猜测；推测保持为推测。")
        appendLine("如果自己真想确认或帮助，可在现有权限内结合设备/学习信息，可按已有自主授权直接调用 capture_screen 获取一张当前主屏截图，等待真实回执再理解；想持续学习监督时可另选 start_study_watch 申请该时段；想联系、分享或继续自己的生活，由本人选择。获取设备信息须有授权和真实回执，明确的相处边界按原话理解。")
    }.trim()
}
