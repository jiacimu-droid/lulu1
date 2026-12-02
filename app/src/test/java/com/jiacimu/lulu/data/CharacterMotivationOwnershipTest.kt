package com.jiacimu.lulu.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class CharacterMotivationOwnershipTest {
    @Test fun newLegacyIntentionBecomesSingleCanonicalMotive() {
        val oldProposal = JSONObject().put("aim", "读完一本真正感兴趣的书")
            .put("motive", "想知道人物后来的选择")
            .put("nextStep", "阅读第二章")
        val result = CharacterMotivationOwnership.canonicalInnerLife(oldProposal, null)
        val motives = result!!.getJSONArray("motives")
        assertEquals(1, motives.length())
        assertEquals("start", motives.getJSONObject(0).getString("op"))
        assertEquals("读完一本真正感兴趣的书", motives.getJSONObject(0).getString("aim"))
        assertEquals("阅读第二章", motives.getJSONObject(0).getString("nextStep"))
        assertFalse(result.has("intention"))
    }

    @Test fun existingMotiveIsNotStartedTwice() {
        val oldProposal = JSONObject().put("aim", "继续阅读这本书")
            .put("motive", "很想知道结局")
        val innerLife = JSONObject().put("motives", JSONArray().put(
            JSONObject().put("op", "start").put("aim", "继续阅读这本书").put("why", "已有原因")))
        val result = CharacterMotivationOwnership.canonicalInnerLife(oldProposal, innerLife)
        assertEquals(1, result!!.getJSONArray("motives").length())
    }

    @Test fun legacyUpdatesDoNotCreateNewMotives() {
        val legacyUpdate = JSONObject().put("disposition", "pause").put("id", "legacy-id")
            .put("reason", "暂时不想继续")
        assertNull(CharacterMotivationOwnership.canonicalInnerLife(legacyUpdate, null))
    }

    @Test fun modelAuthoredRelationshipWishSurvivesLegacyImportRegardlessOfWording() {
        val legacySuggestion = JSONObject().put("aim", "了解她是什么样的人")
            .put("motive", "希望建立关系")
        val life = CharacterMotivationOwnership.canonicalInnerLife(legacySuggestion, null)
        // A life aspiration is a subjective model decision, not a program
        // keyword category or a mandatory scheduled tool action.
        assertEquals("了解她是什么样的人",
            life!!.getJSONArray("motives").getJSONObject(0).getString("aim"))
    }

    @Test fun runtimePrinciplesKeepActionEvidenceAndRelationshipSeparation() {
        val policy = CharacterDecisionProtocol.runtimePrinciples
        assertTrue(policy.contains("innerLife.motives"))
        assertTrue(policy.contains("pendingConcerns"))
        assertTrue(policy.contains("commitmentChanges"))
        assertTrue(policy.contains("以 commitmentTaskId 关联原责任"))
        assertTrue(policy.contains("回执"))
        assertTrue(policy.contains("successCondition"))
        assertTrue(policy.contains("outcomeEvidenceId"))
    }
}
