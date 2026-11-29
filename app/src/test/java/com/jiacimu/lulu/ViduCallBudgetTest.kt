package com.jiacimu.lulu

import org.junit.Assert.assertEquals
import org.junit.Test

class ViduCallBudgetTest {
    @Test fun conservativeDeadlineNeverRenews() {
        val budget = ViduCallBudget()
        assertEquals(60, budget.remainingSeconds(0))
        budget.start(1000)
        assertEquals(61000L, budget.deadline)
        budget.start(20000)
        assertEquals(61000L, budget.deadline)
        assertEquals(41, budget.remainingSeconds(20000))
        assertEquals(1, budget.remainingSeconds(60999))
        assertEquals(0, budget.remainingSeconds(61000))
        assertEquals(0, budget.remainingSeconds(90000))
    }
}
