package com.jiacimu.lulu.games

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Android JSONObject and the persisted island codec must run against a real Robolectric runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GameActorChoiceCodecTest {
    @Test fun invalidStructuredChoicesAreRejectedNotReinterpreted() {
        assertNull(GameActorChoiceCodec.parse("我去采集"))
        assertNull(GameActorChoiceCodec.parse("""{"actionId":"none"}"""))
        assertEquals(IslandActorChoice("none",""),
            GameActorChoiceCodec.parse("""{"actionId":"none","speech":""}"""))
        val fence = 96.toChar().toString().repeat(3)
        assertEquals(IslandActorChoice("none",""),
            GameActorChoiceCodec.parse(fence+"json\n"+"""{"actionId":"none","speech":""}"""+"\n"+fence))
    }
}
