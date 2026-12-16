package com.jiacimu.lulu

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Owns in-flight chat reply work outside any Compose screen lifecycle.
 *
 * Once a private/group reply has started, navigating away from the chat screen does not cancel the
 * request or its paced bubble delivery. Returning to the conversation simply observes the same
 * task state again. The task still belongs to the app process: an explicit Stop cancels it, and an
 * OS process kill naturally ends in-memory work.
 */
object ChatReplyTaskManager {
    class LocalAcpPreparationNotice internal constructor(
        val roleId: String, val bubbleVersion: Long,
        internal val watermark: ReplySourceWatermark, internal val attemptId: Long,
    )

    internal fun beginLocalAcpNoticeAttempt(watermark: ReplySourceWatermark, bubbleVersion: Long): LocalAcpPreparationNotice {
        val notice = LocalAcpPreparationNotice(watermark.characterId, bubbleVersion, watermark, errors.incrementAndGet())
        updateState(watermark.conversationId) { current ->
            if (current.localAcpNoticeAttempt >= notice.attemptId) current
            else {
                val shown = current.localAcpPreparationNotice
                val sameScope = shown != null && shown.watermark == watermark && shown.bubbleVersion == bubbleVersion &&
                    isReplySourceWatermarkCurrent(watermark)
                if (shown != null && !sameScope)
                    current.copy(lastError = null, localAcpPreparationNotice = null, localAcpNoticeAttempt = notice.attemptId)
                else current.copy(localAcpNoticeAttempt = notice.attemptId)
            }
        }
        return notice
    }

    internal fun noticeText(state: TaskState, roleId: String, bubbleVersion: Long, privateChat: Boolean): String? {
        val error = state.lastError ?: return null
        val scope = state.localAcpPreparationNotice ?: return chatErrorNotice(error)
        if (!privateChat || scope.roleId != roleId || scope.bubbleVersion != bubbleVersion ||
            !isReplySourceWatermarkCurrent(scope.watermark)) return null
        return "反重力没有确认首段上下文，未发正式回复，也没有自动重发。原始消息和记忆保留。"
    }

    data class TaskState(
        val running: Boolean = false,
        val typingCharacterId: String? = null,
        val lastError: String? = null,
        val errorId: Long = 0L,
        val startedAt: Instant? = null,
        val localAcpPreparationNotice: LocalAcpPreparationNotice? = null,
        val localAcpNoticeAttempt: Long = 0L,
    )

    class TaskContext internal constructor(
        private val conversationId: String,
        private val persistError: (String) -> Unit = { message ->
            LuluRepositories.performance.recordChatReplyError(message)
        },
    ) {
        fun setTypingCharacter(characterId: String?) {
            ChatReplyTaskManager.updateState(conversationId) { current ->
                current.copy(typingCharacterId = characterId)
            }
        }

        internal fun reportVerifiedLocalAcpPreparation(
            error: com.jiacimu.lulu.ai.ModelHttpException, notice: LocalAcpPreparationNotice,
        ) {
            if (!error.verifiedLocalAcpPreparationFailure || notice.watermark.conversationId != conversationId ||
                com.jiacimu.lulu.data.OnlineChatBatchStore.userBubbleVersion(notice.roleId) != notice.bubbleVersion ||
                !isReplySourceWatermarkCurrent(notice.watermark)) return
            storeError(error.message.orEmpty(), notice)
        }

        fun reportError(message: String) = storeError(message, null)

        private fun storeError(message: String, notice: LocalAcpPreparationNotice?) {
            val clean = sanitizeChatError(message.trim().ifBlank { "回复失败" })
            if (notice != null) {
                val seq = errors.incrementAndGet()
                mutableStates.update { all ->
                    val current = all[conversationId] ?: return@update all
                    if (current.localAcpNoticeAttempt != notice.attemptId || current.errorId > notice.attemptId)
                        all
                    else all + (conversationId to current.copy(lastError = clean, errorId = seq,
                        localAcpPreparationNotice = notice))
                }
                if (state(conversationId).errorId != seq) return
            }
            // The same report drives the red notice and the persistent error log,
            // even for parsing/delivery failures after a successful HTTP call.
            // A storage failure must not hide the original notice.
            runCatching { persistError(clean) }.onFailure {
                runCatching { android.util.Log.e("ChatReplyTaskManager", "Could not persist reply error", it) }
            }
            if (notice == null) ChatReplyTaskManager.updateState(conversationId) { current ->
                current.copy(lastError = clean, errorId = errors.incrementAndGet(), localAcpPreparationNotice = null)
            }
        }
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = mutableMapOf<String, Job>()
    private val errors = java.util.concurrent.atomic.AtomicLong()
    private val mutableStates = MutableStateFlow<Map<String, TaskState>>(emptyMap())

    val states: StateFlow<Map<String, TaskState>> = mutableStates.asStateFlow()

    fun state(conversationId: String): TaskState = mutableStates.value[conversationId] ?: TaskState()

    fun launch(
        conversationId: String,
        block: suspend TaskContext.() -> Unit,
    ): Boolean {
        val cleanId = conversationId.trim()
        if (cleanId.isBlank()) return false
        synchronized(lock) {
            if (jobs[cleanId]?.isActive == true) return false
            updateState(cleanId) {
                TaskState(
                    running = true,
                    typingCharacterId = null,
                    lastError = null,
                    startedAt = Instant.now(),
                )
            }
            val job = appScope.launch(start = CoroutineStart.LAZY) {
                try {
                    TaskContext(cleanId).block()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    TaskContext(cleanId).reportError(error.message ?: "回复失败")
                } finally {
                    val completedJob = currentCoroutineContext()[Job]
                    val stillCurrent = synchronized(lock) {
                        if (jobs[cleanId] === completedJob) {
                            jobs.remove(cleanId)
                            true
                        } else {
                            false
                        }
                    }
                    if (stillCurrent) {
                        updateState(cleanId) { current ->
                            current.copy(running = false, typingCharacterId = null)
                        }
                    }
                }
            }
            jobs[cleanId] = job
            job.start()
            return true
        }
    }

    fun stop(conversationId: String): Boolean {
        val job = synchronized(lock) { jobs.remove(conversationId) } ?: return false
        job.cancel()
        updateState(conversationId) { current ->
            current.copy(running = false, typingCharacterId = null)
        }
        return true
    }

    fun clearError(conversationId: String, expectedId: Long? = null) {
        updateState(conversationId) { current -> if (expectedId == null || current.errorId == expectedId) current.copy(lastError = null, localAcpPreparationNotice = null) else current }
    }

    private fun updateState(conversationId: String, transform: (TaskState) -> TaskState) {
        mutableStates.update { all ->
            all + (conversationId to transform(all[conversationId] ?: TaskState()))
        }
    }
}
