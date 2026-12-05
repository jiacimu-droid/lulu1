package com.jiacimu.lulu.data

import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Actual request/delivery leases shared by manual replies, online workers and social tools. */
object ChatGenerationActivity {
    data class Activity(
        val characterId: String,
        val conversationIds: Set<String>,
        // The lease also covers executing the decision's tools. That is NOT
        // evidence the character is still generating text for the chat header.
        val awaitingModel: Boolean = true,
        // UI-only age of this real request/decision lease; not a response deadline.
        val startedAtMillis: Long = System.currentTimeMillis(),
        val phaseLabel: String = "本地资料准备",
        val phaseStartedAt: Long = System.nanoTime() / 1_000_000L,
        val handedOff: Boolean = false,
        val phaseRevision: Long = 0L,
    )
    private val mutable = MutableStateFlow<Map<String, Activity>>(emptyMap())
    val activities = mutable.asStateFlow()
    private val diagnostics = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class LeaseContext(val id: String) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<LeaseContext>
    }
    internal const val STALL_NOTICE_MILLIS = 45_000L
    internal fun stalled(a: Activity, now: Long): Boolean =
        now - a.phaseStartedAt >= STALL_NOTICE_MILLIS

    internal suspend fun markCurrentPhase(label: String, handedOff: Boolean = false) {
        currentCoroutineContext()[LeaseContext]?.id?.let { markPhase(it, label, handedOff) }
    }
    fun markPhase(id: String, label: String, handedOff: Boolean = false) {
        mutable.update { current ->
            val old = current[id] ?: return@update current
            current + (id to old.copy(awaitingModel = true, phaseLabel = label,
                phaseStartedAt = System.nanoTime() / 1_000_000L,
                handedOff = handedOff, phaseRevision = old.phaseRevision + 1))
        }
    }
    private fun monitor(id: String) {
        diagnostics.launch {
            var reportedRevision = -1L
            while (true) {
                delay(5_000L)
                val a = mutable.value[id] ?: break
                val now = System.nanoTime() / 1_000_000L
                if (!stalled(a, now) || a.phaseRevision == reportedRevision) continue
                reportedRevision = a.phaseRevision
                val stage = a.phaseLabel
                val status = when {
                    !a.awaitingModel -> "模型已返回；正在处理动作或保存结果"
                    a.handedOff -> "已交给网络层；尚未完成，不代表服务商已收到或扣费"
                    else -> "尚未进入主模型网络交接；检查本地准备、Decision 或排队"
                }
                runCatching {
                    LuluRepositories.performance.recordError(
                        source = "感知与回复", title = "任务长时间未完成 · $stage",
                        message = "角色ID=${a.characterId}；阶段=$stage；$status；任务=$id。仅报告实际等待，未自动重发。",
                        durationMillis = now - a.phaseStartedAt)
                }.onFailure { android.util.Log.e("ChatGenerationActivity", "Failed to persist stall report", it) }
            }
        }
    }

    fun begin(
        characterId: String, conversationIds: Set<String>,
        awaitingModel: Boolean = true,
    ): String {
        val id = UUID.randomUUID().toString()
        mutable.update {
            it + (id to Activity(characterId, conversationIds,
                awaitingModel = awaitingModel))
        }
        monitor(id)
        return id
    }
    fun isRunning(conversationId: String) = mutable.value.values.any { conversationId in it.conversationIds }

    /** A real request/tool lease: while it exists, the character is awake.
     * Unlike a pending plan, this is actual ongoing work with a finally block.
     */
    fun isWorking(characterId: String): Boolean = characterId.isNotBlank() &&
        mutable.value.values.any { it.characterId == characterId }
    fun markModelCompleted(id: String) {
        mutable.update { current ->
            current[id]?.let { current + (id to it.copy(awaitingModel = false, phaseLabel = "处理动作与保存结果",
                phaseStartedAt = System.nanoTime() / 1_000_000L, phaseRevision = it.phaseRevision + 1)) } ?: current
        }
    }
    fun end(id: String) {
        val owner = mutable.value[id]?.characterId
        mutable.update { it - id }
        // The expiry may have arrived while this character was still working.
        // Trigger the original expiry appraisal AFTER the last real work ends,
        // not while the role is halfway through a user-requested task.
        if (owner != null && !isWorking(owner))
            CompanionOnlineStore.onRoleWorkFinished(owner)
    }
    fun clearConversation(conversationId: String) {
        mutable.update { all -> all.mapValues { (_, a) -> a.copy(conversationIds = a.conversationIds - conversationId) } }
    }
    fun clearCharacter(characterId: String) { mutable.update { all -> all.filterValues { it.characterId != characterId } } }
    suspend fun <T> duringWithLease(
        characterId: String, conversationIds: Set<String>,
        awaitingModel: Boolean = true,
        block: suspend (String) -> T,
    ): T {
        val id = begin(characterId, conversationIds, awaitingModel)
        return try { withContext(LeaseContext(id)) { block(id) } } finally { end(id) }
    }

    suspend fun <T> during(characterId: String, conversationIds: Set<String>, block: suspend () -> T): T {
        val id = begin(characterId, conversationIds)
        return try { withContext(LeaseContext(id)) { block() } } finally { end(id) }
    }
}
