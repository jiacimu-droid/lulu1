package com.jiacimu.lulu

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LuluSystemWidgetProjectionTest {
    @Test fun countdownUsesLocalCalendarDays() {
        val today = java.time.LocalDate.of(2026, 11, 29)
        assertEquals(0L, SystemWidgetExtras.days("2026-11-29", today))
        assertEquals(22L, SystemWidgetExtras.days("2026-12-21", today))
        assertEquals(-1L, SystemWidgetExtras.days("2026-11-28", today))
        assertNull(SystemWidgetExtras.days("invalid", today))
    }
    @Test fun layoutAdaptsToActualLauncherDimensions() {
        assertEquals(SystemWidgetLayout.COMPACT, SystemWidgetLayout.forSize(140, 120))
        assertEquals(SystemWidgetLayout.WIDE, SystemWidgetLayout.forSize(195, 120))
        assertEquals(SystemWidgetLayout.WIDE, SystemWidgetLayout.forSize(250, 120))
        assertEquals(SystemWidgetLayout.TALL, SystemWidgetLayout.forSize(140, 250))
        assertEquals(SystemWidgetLayout.LARGE, SystemWidgetLayout.forSize(210, 210))
        assertEquals(SystemWidgetLayout.LARGE, SystemWidgetLayout.forSize(250, 250))
        assertEquals(250 to 120, SystemWidgetLayout.defaultSize("com.jiacimu.lulu.LuluSystemWidgetWideProvider"))
    }
    @Test fun roleBindingNeverFallsBackToAnotherRole() {
        val raw = """[{"characterId":"a","displayName":"甲"},{"characterId":"b","displayName":"乙"}]"""
        assertEquals(listOf("a", "b"), SystemWidgetProjection.roles(raw).map { it.id })
        assertNull(SystemWidgetProjection.presence("""[{"characterId":"a","innerThought":"私密","updatedAt":"2026-11-27T12:00:00Z"}]""", "b", SystemWidgetKind.THOUGHT))
        assertNull(SystemWidgetProjection.presence("""[{"characterId":"a","innerThought":"隐藏","showInHistory":false,"updatedAt":"2026-11-27T12:00:00Z"}]""", "a", SystemWidgetKind.THOUGHT))
        assertNull(SystemWidgetProjection.presence("""[{"characterId":"a","innerThought":"无时间"}]""", "a", SystemWidgetKind.THOUGHT))
    }
    @Test fun onlyActualSentRoleMessagesInPrivateConversationAppear() {
        val raw = """{"conversations":[{"id":"private","characterId":"a","groupChat":null,"updatedAt":"2026-11-27T12:00:00Z"},{"id":"group","characterId":"a","groupChat":{},"updatedAt":"2026-11-27T14:00:00Z"}],"messages":{"private":[{"conversationId":"private","sender":"Character","status":"Sent","content":"真实留言","createdAt":"2026-11-27T10:00:00Z"},{"conversationId":"private","sender":"User","status":"Sent","content":"主人私信","createdAt":"2026-11-27T11:00:00Z"},{"conversationId":"private","sender":"Character","status":"Failed","content":"失败","createdAt":"2026-11-27T12:00:00Z"},{"conversationId":"private","sender":"Character","status":"Sent","onBehalfByOwner":true,"content":"代发","createdAt":"2026-11-27T13:00:00Z"},{"conversationId":"private","sender":"Character","status":"Sent","authorCharacterId":"b","content":"别人","createdAt":"2026-11-27T14:00:00Z"}],"group":[{"conversationId":"group","sender":"Character","status":"Sent","content":"群聊","createdAt":"2026-11-27T14:00:00Z"}]}}"""
        val result = SystemWidgetProjection.chats(raw)
        assertEquals("private", result["a"]?.conversationId)
        assertEquals("真实留言", result["a"]?.latest?.text)
        assertNull(result["b"])
    }
    @Test fun noFabricatedMomentAndTimerClampsAtZero() {
        assertNull(SystemWidgetProjection.moment("""[{"authorType":"Character","authorCharacterId":"b","content":"别人的动态","createdAt":"2026-11-27T12:00:00Z"}]""", "a"))
        assertEquals(0L, SystemWidgetProjection.focusSeconds(true, false, 20, 1000L, 2000L))
        assertEquals(2L, SystemWidgetProjection.focusSeconds(true, false, 20, 2100L, 1000L))
        assertEquals(3L, SystemWidgetProjection.focusSeconds(true, true, 0, 1000L, 4500L))
        assertEquals(23L, SystemWidgetProjection.focusSeconds(true, true, 20, 1000L, 4500L))
        assertEquals(20L, SystemWidgetProjection.focusSeconds(false, false, 20, 1000L, 5000L))
    }
}
