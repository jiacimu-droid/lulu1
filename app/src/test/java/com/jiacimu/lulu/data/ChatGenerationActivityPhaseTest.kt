package com.jiacimu.lulu.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGenerationActivityPhaseTest {
    @Test fun stallDetectionUsesCurrentPhaseAndDistinguishesNetworkHandoff() = runBlocking {
        ChatGenerationActivity.duringWithLease("stall-role", setOf("stall-chat")) { id ->
            ChatGenerationActivity.markCurrentPhase("记忆召回")
            val local = ChatGenerationActivity.activities.value.getValue(id)
            assertTrue(local.phaseLabel == "记忆召回")
            assertFalse(local.handedOff)
            assertFalse(ChatGenerationActivity.stalled(local, local.phaseStartedAt + 44_999L))
            assertTrue(ChatGenerationActivity.stalled(local, local.phaseStartedAt + 45_000L))
            ChatGenerationActivity.markCurrentPhase("主模型网络请求", handedOff = true)
            val network = ChatGenerationActivity.activities.value.getValue(id)
            assertTrue(network.handedOff)
            assertTrue(network.phaseRevision > local.phaseRevision)
            ChatGenerationActivity.markModelCompleted(id)
            assertFalse(ChatGenerationActivity.activities.value.getValue(id).awaitingModel)
        }
    }

    @Test fun completingModelPhaseStopsTypingWithoutDiscardingLiveToolLease() = runBlocking {
        val conversation = "lease-phase-test"
        ChatGenerationActivity.duringWithLease("lease-role", setOf(conversation)) { leaseId ->
            assertTrue(ChatGenerationActivity.activities.value.getValue(leaseId).awaitingModel)
            assertTrue(ChatGenerationActivity.isRunning(conversation))
            ChatGenerationActivity.markModelCompleted(leaseId)
            assertFalse(ChatGenerationActivity.activities.value.getValue(leaseId).awaitingModel)
            assertTrue(ChatGenerationActivity.isRunning(conversation))
        }
        assertFalse(ChatGenerationActivity.isRunning(conversation))
    }

    @Test fun exceptionReleasesBothTypingAndWorkOwnership() = runBlocking {
        val conversation = "lease-failure-test"
        runCatching {
            ChatGenerationActivity.duringWithLease("lease-role", setOf(conversation)) { _ ->
                throw IllegalStateException("request failed")
            }
        }
        assertFalse(ChatGenerationActivity.isRunning(conversation))
    }
}
