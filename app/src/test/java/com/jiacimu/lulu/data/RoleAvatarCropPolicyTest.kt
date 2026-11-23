package com.jiacimu.lulu.data

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class RoleAvatarCropPolicyTest {
    @Test fun pairedSideBySide() {
        assertEquals(Rect(0, 0, 400, 400), RoleAvatarCropPolicy.region(800, 400, "left"))
        assertEquals(Rect(400, 0, 800, 400), RoleAvatarCropPolicy.region(800, 400, "right"))
    }
    @Test fun pairedTopBottom() {
        assertEquals(Rect(0, 0, 400, 400), RoleAvatarCropPolicy.region(400, 800, "top"))
        assertEquals(Rect(0, 400, 400, 800), RoleAvatarCropPolicy.region(400, 800, "bottom"))
    }
    @Test fun centeredFullImage() {
        assertEquals(Rect(200, 0, 600, 400), RoleAvatarCropPolicy.region(800, 400, "full"))
    }
    @Test fun invalidSelectionFails() {
        assertThrows(IllegalArgumentException::class.java) {
            RoleAvatarCropPolicy.region(800, 400, "unknown")
        }
    }
}
