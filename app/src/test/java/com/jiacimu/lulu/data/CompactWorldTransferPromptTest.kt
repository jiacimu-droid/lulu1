package com.jiacimu.lulu.data

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [29])
class CompactWorldTransferPromptTest {
    @Test fun aGrantedButUnexpandedWorldToolRetainsItsVirtualTransferParameters() {
        MemoryTestEnvironment.release()
        val app = RuntimeEnvironment.getApplication()
        try {
            initializeBackgroundRuntime(app)
            val world = "compact-transfer-actor"
            val other = "compact-transfer-non-digital"
            MigratedDomainStores.characters.update(CharacterSettings(world, "合成数字生命"))
            MigratedDomainStores.characters.update(CharacterSettings(other, "合成普通角色"))
            DigitalLifeProfileStore.registerNewLife(world, "合成数字生命", "使用者", Instant.now())
            val compact = CompanionActionRuntime.actorDecisionContext(app, world, emptySet(), true)
            val routed = CompanionActionRuntime.actorDecisionContext(app, world, setOf("digital_world_action"), true)
            val fallback = CompanionActionRuntime.actorDecisionContext(app, world, null, true)
            val guide = AutonomousAffordanceContext.worldTransferGuide
            for (prompt in listOf(compact, routed, fallback)) {
                assertEquals(1, prompt.lineSequence().count { it == guide })
                assertTrue(prompt.contains("worldAction:transfer_world_coins"))
                assertTrue(prompt.contains("amount:正整数"))
                assertTrue(prompt.contains("transactionId:本次意图唯一编号"))
                assertTrue(prompt.contains("没有本次回执不能说已经到账"))
            }
            assertFalse(compact.contains("【把心意变成真实礼物】"))
            assertFalse(CompanionActionRuntime.actorDecisionContext(app, other, emptySet(), true).contains(guide))
        } finally {
            MemoryTestEnvironment.release()
        }
    }
}
