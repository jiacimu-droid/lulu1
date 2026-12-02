package com.jiacimu.lulu.data
import org.junit.Assert.*
import org.junit.Test
import com.jiacimu.lulu.data.HomeLocationAwareness.Home
import com.jiacimu.lulu.data.HomeLocationAwareness.Fix
import com.jiacimu.lulu.data.HomeLocationAwareness.State
import com.jiacimu.lulu.data.HomeLocationAwareness.Zone
import com.jiacimu.lulu.data.HomeLocationAwareness.evaluate

class HomeLocationAwarenessTest {
    private val home = Home(30.0, 104.0, 15.0)
    private fun fix(at: Long, meters: Double, error: Double = 20.0) =
        Fix(at, 30.0 + meters / 111_195.0, 104.0, error)
    @Test fun automaticSamplingUsesSharedMonotonicBudgetAndFasterConfirmation() {
        val normal = HomeLocationAwareness.sampleInterval(false)
        val confirmation = HomeLocationAwareness.sampleInterval(true)
        assertEquals(300_000L, normal)
        assertEquals(120_000L, confirmation)
        val provider = com.jiacimu.lulu.system.LuluLocationProvider
        assertTrue(provider.automaticDue(null, 0L, normal))
        assertFalse(provider.automaticDue(0L, 299_999L, normal))
        assertTrue(provider.automaticDue(0L, 300_000L, normal))
        assertFalse(provider.automaticDue(20L, 120_019L, confirmation))
        assertTrue(provider.automaticDue(20L, 120_020L, confirmation))
        assertTrue(provider.automaticDue(300_000L, 0L, normal))
    }
    @Test fun baselineAndDepartureRequireTwoIndependentFixes() {
        var state = evaluate(home, State(), fix(100_000, 0.0), 100_000).state
        val baseline = evaluate(home, state, fix(220_000, 0.0), 220_000)
        assertEquals(Zone.Inside, baseline.state.stable)
        assertNull(baseline.transition)
        state = evaluate(home, baseline.state, fix(340_000, 700.0), 340_000).state
        assertEquals(Zone.Inside, state.stable)
        assertNull(evaluate(home, state, fix(340_000, 700.0), 460_000).transition)
        val departed = evaluate(home, state, fix(460_000, 700.0), 460_000)
        assertEquals(Zone.Outside, departed.transition)
        assertNull(evaluate(home, departed.state, fix(580_000, 800.0), 580_000).transition)
    }
    @Test fun boundaryNoiseAndBadAccuracyDoNotConfirmDeparture() {
        val state = State(stable = Zone.Inside)
        assertEquals(Zone.Unknown, evaluate(home, state, fix(100_000, 510.0), 100_000).state.candidate)
        assertEquals(state, evaluate(home, state, fix(100_000, 900.0, 200.0), 100_000).state)
        assertEquals(state, evaluate(home, state, fix(100_000, 900.0), 400_000).state)
    }
    @Test fun boundaryObservationIsNotReportedAsCurrentStableZone() {
        val state = State(stable = Zone.Inside, observed = Zone.Inside)
        val result = evaluate(home, state, fix(100_000, 505.0), 100_000)
        assertEquals(Zone.Inside, result.state.stable)
        assertEquals(Zone.Unknown, result.state.observed)
        assertNull(result.transition)
    }
    @Test fun indoor68MeterReferenceCanEstablishBaselineWithoutWeakeningBoundary() {
        val reference = Home(30.0, 104.0, 68.0)
        val first = evaluate(reference, State(), fix(100_000, 0.0, 68.0), 100_000).state
        val baseline = evaluate(reference, first, fix(220_000, 0.0, 68.0), 220_000)
        assertEquals(Zone.Inside, baseline.state.stable)
        assertEquals(Zone.Unknown, evaluate(reference, baseline.state, fix(340_000, 550.0, 68.0), 340_000).state.observed)
    }
    @Test fun longGapRestartsConfirmation() {
        val state = State(stable = Zone.Outside)
        val first = evaluate(home, state, fix(100_000, 0.0), 100_000).state
        val late = evaluate(home, first, fix(800_000, 0.0), 800_000)
        assertNull(late.transition)
        assertEquals(Zone.Inside, evaluate(home, late.state, fix(920_000, 0.0), 920_000).transition)
    }
}
