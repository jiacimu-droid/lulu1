package com.jiacimu.lulu.data

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GigWorkLedgerTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context

    private fun lead(url: String = "https://example.com/gigs/101") = JSONObject()
        .put("op", "evaluate")
        .put("title", "把一段 Python 工具修好")
        .put("sourceUrl", url)
        .put("offeredCents", 3000L)
        .put("hydrogenCalls", 20).put("neonCalls", 5).put("carbonCalls", 5)
        .put("otherCostCents", 30L).put("modelBudgetCents", 200L)

    @Test fun fixedAssumptionsAreDisplayedOnlyAsEstimates() {
        val e = GigWorkLedger.estimate(lead())
        assertTrue(e.optBoolean("success"))
        assertEquals(230L, e.optLong("estimatedModelCents"))
        assertEquals(2740L, e.optLong("estimatedBalanceCents"))
        assertTrue(e.optBoolean("overModelBudget"))
        assertTrue(e.optString("assumptions").contains("不是实际模型账单"))
        assertFalse(GigWorkLedger.estimate(lead().put("hydrogenCalls", -1)).optBoolean("success"))
        assertFalse(GigWorkLedger.estimate(lead().put("offeredCents", -1)).optBoolean("success"))
    }

    @Test fun gigAbilityRequiresSeparateOptInEvenWhenAppToolsExist() {
        val role = "gig-opt-in-test"
        val capability = requireNotNull(CapabilityRegistry.find("gig_work"))
        val prefs = context.getSharedPreferences("lulu_execution_policy", Context.MODE_PRIVATE)
        prefs.edit().remove(role + ":gig_work").commit()
        assertFalse(CapabilityRegistry.allows(context, role, capability, false))
        assertFalse(CapabilityRegistry.allows(context, role, capability, true))
        prefs.edit().putBoolean(role + ":gig_work", true).commit()
        assertTrue(CapabilityRegistry.allows(context, role, capability, false))
        prefs.edit().putBoolean(role + ":gig_work", false).commit()
        assertFalse(CapabilityRegistry.allows(context, role, capability, false))
        assertFalse(CapabilityRegistry.allows(context, "resident:sample", capability, false))
    }

    @Test fun opportunitiesAreRoleIsolatedIdempotentAndDoNotBecomePayments() {
        val a = "gig-ledger-a"
        val b = "gig-ledger-b"
        val result = GigWorkLedger.execute(context, a, lead())
        assertTrue(result.toString(), result.optBoolean("success"))
        val project = result.getJSONObject("project")
        val id = project.getString("id")
        assertEquals("candidate", project.getString("state"))
        assertFalse(project.optBoolean("paymentConfirmedByOwner"))
        assertEquals(1, GigWorkLedger.listProjects(context, a).size)
        assertEquals(0, GigWorkLedger.listProjects(context, b).size)
        assertTrue(GigWorkLedger.execute(context, a, lead()).optBoolean("alreadyRecorded"))
        assertEquals(1, GigWorkLedger.listProjects(context, a).size)
        val fakePaid = GigWorkLedger.execute(context, a,
            JSONObject().put("op", "progress").put("projectId", id).put("state", "paid"))
        assertFalse(fakePaid.optBoolean("success"))
        assertFalse(GigWorkLedger.ownerConfirmReceipt(context, a, id, 3000))
        assertFalse(GigWorkLedger.ownerDecision(context, b, id, true))
        assertTrue(GigWorkLedger.ownerDecision(context, a, id, true))
        assertTrue(GigWorkLedger.execute(context, a,
            JSONObject().put("op", "progress").put("projectId", id)
                .put("state", "ready_for_review")).optBoolean("success"))
        assertTrue(GigWorkLedger.ownerConfirmReceipt(context, a, id, 3000))
        val actual = GigWorkLedger.listProjects(context, a).first()
        assertEquals("owner_confirmed_received", actual.getString("state"))
        assertTrue(actual.optBoolean("paymentConfirmedByOwner"))
        assertEquals(3000L, actual.getLong("receivedCents"))
        assertFalse(GigWorkLedger.ownerConfirmReceipt(context, a, id, 3000))
        assertFalse(GigWorkLedger.execute(context, a,
            JSONObject().put("op", "progress").put("projectId", id)
                .put("state", "closed")).optBoolean("success"))
    }

    @Test fun aMissingPublicSourceCannotBePassedOffAsAnOrder() {
        val role = "gig-bad-link"
        for (url in listOf("", "http://example.com", "file:///etc/passwd", "https://localhost", "just-a-link")) {
            assertFalse(GigWorkLedger.execute(context, role, lead(url)).optBoolean("success"))
        }
        assertTrue(GigWorkLedger.listProjects(context, role).isEmpty())
    }

    @Test fun modelContextContainsOnlyOwnersConfirmedPaymentStatus() {
        val role = "gig-model-context"
        val id = GigWorkLedger.execute(context, role, lead("https://example.com/unique/7"))
            .getJSONObject("project").getString("id")
        assertTrue(GigWorkLedger.modelContext(context, role).contains("主人确认到账=false"))
        assertTrue(GigWorkLedger.ownerDecision(context, role, id, true))
        assertTrue(GigWorkLedger.ownerConfirmReceipt(context, role, id, 2800))
        assertTrue(GigWorkLedger.modelContext(context, role).contains("主人确认到账=true"))
    }
}
