package com.jiacimu.lulu.games
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GomokuLiveDecisionTest {
    @Test fun onlyTheRolesLegalChoiceIsAccepted() {
        val board = List(225) { if (it == 112) 1 else 0 }
        assertEquals(GomokuRoleChoice(0, "我走这里"),
            parseGomokuRoleChoice("""{"action":"place","row":1,"col":1,"say":"我走这里"}""", board))
        assertNull(parseGomokuRoleChoice("""{"action":"place","row":8,"col":8}""", board))
        assertNull(parseGomokuRoleChoice("""{"action":"place","row":16,"col":1}""", board))
        assertNull(parseGomokuRoleChoice("""{"action":"skip","row":1,"col":1}""", board))
        assertEquals("", parseGomokuRoleChoice("""{"action":"place","row":15,"col":15}""", board)?.speech)
    }
}
