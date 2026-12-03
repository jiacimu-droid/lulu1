package com.jiacimu.lulu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The invitation window and the real delivery path, without Android or a camera. */
class LuluCameraInvitePolicyTest {
    @Test fun invitationLivesOnlyInsideItsOwnBoundedWindow() {
        val requestedAt = 1_000_000L
        assertTrue(LuluCameraInvitePolicy.isWaiting(requestedAt, requestedAt))
        assertTrue(LuluCameraInvitePolicy.isWaiting(requestedAt, requestedAt + 119_000))
        assertTrue(LuluCameraInvitePolicy.isWaiting(requestedAt, requestedAt + 120_000))
        assertFalse(LuluCameraInvitePolicy.isWaiting(requestedAt, requestedAt + 120_001))
        assertTrue(LuluCameraInvitePolicy.isExpired(requestedAt, requestedAt + 120_001))
        // A clock that jumps backwards must not revive a finished invitation.
        assertFalse(LuluCameraInvitePolicy.isWaiting(requestedAt + 5_000, requestedAt))
    }

    @Test fun visibleOwnerOpensDirectlyAndBackgroundFallsBackToOwnerTap() {
        assertEquals(LuluCameraInvitePolicy.Delivery.DIRECT_OPEN,
            LuluCameraInvitePolicy.delivery(foreground = true, overlay = false, canNotify = false))
        assertEquals(LuluCameraInvitePolicy.Delivery.OWNER_INVITE,
            LuluCameraInvitePolicy.delivery(foreground = false, overlay = true, canNotify = false))
        assertEquals(LuluCameraInvitePolicy.Delivery.OWNER_INVITE,
            LuluCameraInvitePolicy.delivery(foreground = false, overlay = false, canNotify = true))
        assertEquals(LuluCameraInvitePolicy.Delivery.NONE,
            LuluCameraInvitePolicy.delivery(foreground = false, overlay = false, canNotify = false))
    }

    @Test fun expirySummaryNeverClaimsAPhoto() {
        val text = LuluCameraInvitePolicy.expiredSummary()
        assertTrue(text.contains("120"))
        assertTrue(text.contains("没有拍到照片"))
        assertFalse(text.contains("已发送"))
    }
}
