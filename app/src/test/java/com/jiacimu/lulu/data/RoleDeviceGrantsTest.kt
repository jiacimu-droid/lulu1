package com.jiacimu.lulu.data
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.jiacimu.lulu.system.LuluScreenAwareness
import com.jiacimu.lulu.system.LuluStrictMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class RoleDeviceGrantsTest {
    @Test fun globalSwitchNeverGrantsAnUnselectedRole() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("lulu_usage_lock_v1", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("lulu_home_location_awareness_v1", Context.MODE_PRIVATE).edit().clear().commit()
        LuluScreenAwareness.preferences(context).edit().clear()
            .putBoolean(LuluScreenAwareness.CONSENT, true).putBoolean(LuluStrictMode.GRANT, true).commit()
        assertFalse(LuluStrictMode.roleGranted(context, "a"))
        assertTrue(RoleDeviceGrants.set(context, "a", RoleDeviceGrants.STRICT, true))
        assertTrue(LuluStrictMode.roleGranted(context, "a"))
        assertFalse(LuluStrictMode.roleGranted(context, "b"))
        LuluScreenAwareness.preferences(context).edit().putBoolean(LuluStrictMode.GRANT, false).commit()
        assertFalse(LuluStrictMode.roleGranted(context, "a"))
        assertTrue(RoleDeviceGrants.allowed(context, "a", RoleDeviceGrants.STRICT))
    }
}
