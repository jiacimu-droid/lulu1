package com.jiacimu.lulu.data

import android.Manifest
import android.content.Context
import android.location.LocationManager
import com.jiacimu.lulu.system.LuluAmapLocation
import com.jiacimu.lulu.system.LuluDeviceToolBridge
import com.jiacimu.lulu.system.LuluLocationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

/** Only in-memory permissions and synthetic receipt fields. Never invoke an enabled location service. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = android.app.Application::class)
class LocationReadPermitTest {
    private val app = RuntimeEnvironment.getApplication()
    private val owner = UUID.randomUUID().toString()
    private val fixes get() = app.getSharedPreferences("lulu_tool_executions", Context.MODE_PRIVATE)
    private val manager get() = checkNotNull(app.getSystemService(LocationManager::class.java))
    private val sample get() = JSONObject().put("success", true).put("latitude", 0.0).put("longitude", 0.0)
        .put("readableAddress", "SYNTHETIC").put("personalPlaceName", "TEST_LABEL")
    private fun grant(allow: Boolean) =
        assertTrue(RoleDeviceGrants.set(app, owner, RoleDeviceGrants.LOCATION, allow))
    private fun capture(tool: String = "get_location") =
        checkNotNull(LocationReadPermit.capture(app, owner, tool))

    @Before fun setUp() {
        MigratedDomainStores.characters.initialize(app)
        MigratedDomainStores.characters.update(CharacterSettings(owner, "Synthetic"))
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(manager).setLocationEnabled(true)
        RoleDeviceGrants.setLocationGlobal(app, true)
        grant(true)
        assertTrue(capture().current())
    }

    private fun assertWithheld(result: JSONObject) {
        assertFalse(result.optBoolean("success"))
        assertEquals("denied", result.getString("status"))
        assertEquals("location_grant_changed", result.getString("errorCode"))
        for (field in listOf("latitude", "longitude", "readableAddress", "personalPlaceName"))
            assertFalse(result.has(field))
        assertFalse(result.toString().contains("SYNTHETIC"))
    }

    @Test fun sameRoleOrGlobalRegrantNeverResurrectsAnOlderRead() {
        val old = capture()
        grant(false)
        assertFalse(old.current())
        grant(true)
        assertFalse(old.current())
        val next = capture()
        assertTrue(next.current())
        RoleDeviceGrants.setLocationGlobal(app, false)
        RoleDeviceGrants.setLocationGlobal(app, true)
        assertFalse(next.current())
        assertTrue(capture().current())
        assertWithheld(JSONObject(next.deliver(sample.toString())))
    }

    @Test fun otherRoleAndNoOpChangesDontDisturbAnAuthorizedRead() {
        val old = capture()
        grant(true)
        RoleDeviceGrants.setLocationGlobal(app, true)
        for (allow in listOf(true, false)) assertTrue(RoleDeviceGrants.set(app, "another", "location", allow))
        assertTrue(old.current())
        assertFalse(old.current("another", "get_location"))
        assertFalse(old.current(owner, "walking_route"))
        assertNull(LocationReadPermit.capture(app, owner, "get_battery"))
        assertTrue(JSONObject(old.deliver(sample.toString())).getBoolean("success"))
    }

    @Test fun providerReconfigurationAndMapNavigationShareTheOriginalLease() {
        val system = capture()
        LuluAmapLocation.configure(app, "SYNTHETIC0000000000000", web = true)
        assertFalse(system.current())
        LuluAmapLocation.setNavigationEnabled(app, true)
        val route = capture("walking_route")
        val nearby = capture("search_nearby")
        assertTrue(route.current())
        assertTrue(nearby.current())
        LuluAmapLocation.setNavigationEnabled(app, false)
        LuluAmapLocation.setNavigationEnabled(app, true)
        assertFalse(route.current())
        assertFalse(nearby.current())
        assertTrue(capture("walking_route").current())
        val fresh = capture()
        LuluAmapLocation.disable(app)
        assertFalse(fresh.current())
        assertTrue(capture().current())
    }

    @Test fun closedAtFinalCheckWritesOnlyASafeDenialAndNeverMutatesOldHistory() {
        val permit = capture()
        var durable = ""
        grant(false)
        val accepted = permit.publish(sample, "test-id") { durable = it.toString() }
        assertWithheld(accepted)
        assertWithheld(JSONObject(durable))
        assertEquals("test-id", accepted.getString("evidenceId"))
        grant(true)
        val new = capture()
        val original = new.publish(sample, "new") { durable = it.toString() }
        grant(false)
        assertWithheld(JSONObject(new.deliver(original.toString())))
        assertTrue(JSONObject(durable).getBoolean("success"))
        assertEquals("SYNTHETIC", JSONObject(durable).getString("readableAddress"))
    }

    @Test fun revokedDevicePermissionOrRetiredRoleSuppressesTheResult() {
        val permit = capture()
        shadowOf(manager).setLocationEnabled(false)
        assertWithheld(JSONObject(permit.deliver(sample.toString())))
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertWithheld(JSONObject(permit.deliver(sample.toString())))
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(MigratedDomainStores.characters.deleteUserCharacter(owner))
        assertWithheld(JSONObject(permit.deliver(sample.toString())))
        assertFalse(capture().current())
    }

    @Test fun deniedDirectEntryAndCancelledQueuedAcquisitionHaveNoAccess() = runBlocking {
        grant(false)
        val result = LuluDeviceToolBridge.executeRegistered(app, owner, "get_location", JSONObject(), "deny")
        assertWithheld(JSONObject(result))
        assertNull(LuluLocationProvider.freshLocation(app) { false })
        assertNull(LuluLocationProvider.freshDeviceFix(app, allowed = { false }))
        assertNull(LuluAmapLocation.fresh(app, roleAllowed = { false }))
    }

    private fun oldRecord(token: LocationReadPermit, id: String) = JSONObject()
        .put("characterId", owner).put("tool", "get_location").put("requestId", id)
        .put("fingerprint", ToolRouter.requestFingerprint("get_location", JSONObject()))
        .put(LocationReadPermit.VERSION, token.version).put("status", "succeeded")
        .put("finishedAt", "2025-01-01T00:00:00Z").put("result", sample.toString())

    @Test fun recoveryBindsRoleToolExecutionAndKnownGrantGeneration() {
        val token = capture()
        val old = oldRecord(token, "a")
        assertTrue(token.accepts(old, "a"))
        assertFalse(token.accepts(old, "b"))
        assertFalse(token.accepts(old.put("characterId", "other"), "a"))
        assertFalse(token.accepts(old.put("characterId", owner).put("tool", "search_nearby"), "a"))
        val unstamped = oldRecord(token, "c").apply { remove(LocationReadPermit.VERSION) }
        assertFalse(token.accepts(unstamped, "c"))
    }

    @Test fun staleExecutionIdCannotReturnCoordinatesWhenAGlobalGrantHasBeenReopened() = runBlocking {
        val request = "synthetic-prior"
        val raw = oldRecord(capture(), request).toString()
        assertTrue(fixes.edit().putString("$owner:$request", raw).commit())
        RoleDeviceGrants.setLocationGlobal(app, false)
        RoleDeviceGrants.setLocationGlobal(app, true)
        val result = JSONObject(ToolRouter.execute(app, owner, "get_location", JSONObject(), request))
        assertWithheld(result)
        assertTrue(result.getBoolean("replayedHistoricalReceipt"))
        assertFalse(result.getBoolean("executedThisInvocation"))
        assertEquals(raw, fixes.getString("$owner:$request", null))
    }
}
