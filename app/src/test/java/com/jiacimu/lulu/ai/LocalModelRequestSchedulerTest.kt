package com.jiacimu.lulu.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalModelRequestSchedulerTest {
    @Test fun sameLocalPortIsSharedAcrossModelPathsAndHostAliases() {
        assertEquals(LocalModelRequestScheduler.laneKey("http://127.0.0.1:8765/v1"),
            LocalModelRequestScheduler.laneKey("http://localhost:8765/another"))
        assertNotEquals(LocalModelRequestScheduler.laneKey("http://127.0.0.1:8765/v1"),
            LocalModelRequestScheduler.laneKey("http://127.0.0.1:8766/v1"))
        assertNull(LocalModelRequestScheduler.laneKey("https://example.com/v1"))
        assertNull(LocalModelRequestScheduler.laneKey("https://localhost.example.com/v1"))
    }

    @Test fun foregroundAndDueTasksPassWaitingMaintenanceWithoutPreemptingActiveRequest() = runBlocking {
        val url = "http://127.0.0.1:18765/v1"
        val entered = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            LocalModelRequestScheduler.withPermit(url, "后台主动感知", "在线窗口到期") {
                entered += "active"
                release.await()
            }
        }
        fun enqueue(source: String, title: String, label: String) =
            launch(start = CoroutineStart.UNDISPATCHED) {
                LocalModelRequestScheduler.withPermit(url, source, title) { entered += label }
            }
        val memory = enqueue("记忆", "连续记忆提取", "memory")
        val background = enqueue("后台主动感知", "角色的主动感知 · 在线窗口到期", "background")
        val due = enqueue("后台主动感知", "角色的主动感知 · 计划到期复查", "due")
        val chat = enqueue("后台主动感知", "角色的主动感知 · 新消息", "chat")
        val secondChat = enqueue("聊天工具规划", "群聊回复", "secondChat")
        val phone = enqueue("电话回复", "通话", "phone")
        assertEquals(listOf("active"), entered)
        release.complete(Unit)
        listOf(first, memory, background, due, chat, secondChat, phone).forEach { it.join() }
        assertEquals(listOf("active", "phone", "chat", "secondChat", "due", "background", "memory"), entered)
    }

    @Test fun receiptContinuationAndScreenObservationBeatAmbientWorkAcrossScenes() {
        val ambient = LocalModelRequestScheduler.priority("后台主动感知", "角色的主动感知 · 其他独立触发")
        for ((source, title) in listOf(
            "后台主动感知" to "角色的主动感知 · 工具结果续感知",
            "屏幕视觉·单帧观察" to "屏幕单帧视觉理解",
            "学习监督·屏幕截图" to "屏幕单帧视觉理解",
            "主屏单帧观察回执" to "回应查看",
            "自序所行真实读取回执" to "回应清单",
            "真实联网工具结果回流" to "回应搜索")) {
            assertTrue("$source should precede ambient work",
                LocalModelRequestScheduler.priority(source, title) < ambient)
        }
        assertTrue(LocalModelRequestScheduler.priority("电话回复", "通话") <
            LocalModelRequestScheduler.priority("后台主动感知", "角色的主动感知 · 工具结果续感知"))
    }

    @Test fun cancelledWaiterDoesNotPostAndIndependentEndpointDoesNotWait() = runBlocking {
        val url = "http://127.0.0.1:18766/v1"
        val release = CompletableDeferred<Unit>()
        val busy = launch(start = CoroutineStart.UNDISPATCHED) {
            LocalModelRequestScheduler.withPermit(url, "记忆", "连续记忆提取") { release.await() }
        }
        var cancelledRan = false
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            LocalModelRequestScheduler.withPermit(url, "聊天工具规划", "聊天") { cancelledRan = true }
        }
        cancelled.cancelAndJoin()
        var independent = false
        LocalModelRequestScheduler.withPermit("http://localhost:18767/v1", "聊天工具规划", "聊天") {
            independent = true
        }
        assertTrue(independent)
        release.complete(Unit)
        busy.join()
        var nextRan = false
        LocalModelRequestScheduler.withPermit(url, "聊天工具规划", "聊天") { nextRan = true }
        assertFalse(cancelledRan)
        assertTrue(nextRan)
    }
}
