package com.jiacimu.lulu.ai

import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Local bridge accepts only one active generation. Keep waiting requests in
 * the app instead of racing the bridge's 45-second queue deadline.
 * Does not preempt or retry a request already submitted to the provider.
 */
internal object LocalModelRequestScheduler {
    private class Ticket(val priority: Int) {
        val ready = CompletableDeferred<Unit>()
    }

    private class Lane {
        var active: Ticket? = null
        val waiting = mutableListOf<Ticket>()

        fun dispatch() {
            if (active != null || waiting.isEmpty()) return
            // minByOrNull retains insertion order among equal priorities.
            val next = waiting.minByOrNull { it.priority } ?: return
            waiting.remove(next)
            active = next
            next.ready.complete(Unit)
        }
    }

    private val lanes = mutableMapOf<String, Lane>()
    private val monitor = Any()

    /** Model/archive/API key are not separate lanes if they share one listener. */
    internal fun laneKey(baseUrl: String): String? = runCatching {
        val uri = URI(baseUrl)
        val host = uri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]")
        if (host !in setOf("localhost", "127.0.0.1", "::1")) return@runCatching null
        val port = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
        "loopback:$port"
    }.getOrNull()

    internal fun priority(source: String, title: String): Int = when {
        source.startsWith("电话") || source.startsWith("视频") -> 0
        source.startsWith("聊天") || source.startsWith("群聊") ||
            (source == "后台主动感知" && title.endsWith(" · 新消息")) -> 1
        source == "后台主动感知" && (title.endsWith(" · 计划到期复查") || title.endsWith(" · 工具结果续感知")) -> 2
        source.startsWith("屏幕视觉") || source.startsWith("学习监督·屏幕") ||
            source == "主屏单帧观察回执" || source.contains("工具结果") || source.contains("真实读取回执") ||
            source == "当下承诺第一步补正" -> 2
        source.startsWith("记忆维护") || source.startsWith("增量成长反思") ||
            source.contains("复盘") -> 5
        source.startsWith("记忆") || source == "向量索引" ||
            source == "生活记录" -> 4
        else -> 3
    }

    suspend fun <T> withPermit(
        baseUrl: String, source: String, title: String,
        block: suspend (waitMillis: Long) -> T,
    ): T {
        val key = laneKey(baseUrl) ?: return block(0)
        val ticket = Ticket(priority(source, title))
        val started = System.nanoTime()
        val lane = synchronized(monitor) {
            lanes.getOrPut(key) { Lane() }.also {
                it.waiting.add(ticket)
                it.dispatch()
            }
        }
        try {
            ticket.ready.await()
            currentCoroutineContext().ensureActive()
            return block((System.nanoTime() - started) / 1_000_000L)
        } finally {
            // Also handles cancellation after the grant but before await resumes.
            synchronized(monitor) {
                lane.waiting.remove(ticket)
                if (lane.active === ticket) lane.active = null
                lane.dispatch()
                if (lane.active == null && lane.waiting.isEmpty() && lanes[key] === lane) {
                    lanes.remove(key)
                }
            }
        }
    }
}
