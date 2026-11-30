package com.jiacimu.lulu

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class Live2DConversationPerformanceTest {
    private fun plan(feeling: String = "", movement: String = "", strength: Double = .5, side: String = "right") =
        JSONObject().put("performance", JSONObject().put("feeling", feeling)
            .put("movement", movement).put("intensity", strength).put("side", side))

    private fun peak(request: JSONObject) = Live2DConversationPerformance.expand(request)
        .getJSONArray("beats").getJSONObject(1)

    @Test fun feelingAndMovementAreIndependentChoicesWithoutInventingExpressionFiles() {
        val thinking = peak(plan("thinking", "glance"))
        val smile = peak(plan("smile", "tilt"))
        val serious = peak(plan("serious"))
        assertTrue(thinking.getJSONObject("face").getDouble("gazeX") > 0)
        assertTrue(smile.getJSONObject("face").getDouble("smile") > .2)
        assertTrue(smile.getJSONObject("head").getDouble("roll") > 4)
        assertTrue(serious.getJSONObject("face").getDouble("smile") < 0)
        assertFalse(serious.has("head"))
        assertFalse(serious.has("expression"))
        val shy = Live2DConversationPerformance.expand(plan("shy", "turn"))
        assertTrue(shy.getJSONArray("beats").getJSONObject(1).has("body"))
        assertFalse(shy.has("expression")) // No automatic blush/heart/star or accessory switch.
        assertFalse(peak(plan(movement = "nod")).has("face"))
    }

    @Test fun intensityDirectionAndFiniteReleasePreserveAChoiceRatherThanRandomizingIt() {
        val soft = peak(plan("smile", "tilt", .25))
        val strong = peak(plan("smile", "tilt", .75))
        assertEquals(3.0, strong.getJSONObject("head").getDouble("roll") /
            soft.getJSONObject("head").getDouble("roll"), .0001)
        assertTrue(peak(plan("thinking", "glance", side = "left"))
            .getJSONObject("face").getDouble("gazeX") < 0)
        val beats = Live2DConversationPerformance.expand(plan(movement = "nod")).getJSONArray("beats")
        assertTrue(beats.getJSONObject(0).getJSONObject("head").getDouble("pitch") < 0)
        assertTrue(beats.getJSONObject(1).getJSONObject("head").getDouble("pitch") < 0)
        assertTrue(beats.getJSONObject(2).getJSONObject("head").getDouble("pitch") > 0)
        assertEquals(0.0, beats.getJSONObject(beats.length() - 1).getJSONObject("head").getDouble("pitch"), .0001)
        assertTrue(beats.getJSONObject(beats.length() - 1).getInt("durationMs") > 0)
        assertEquals(Live2DConversationPerformance.expand(plan("shy", "turn")).toString(),
            Live2DConversationPerformance.expand(plan("shy", "turn")).toString())
    }

    @Test fun expressiveFaceAndBodyStayTogetherThroughOrdinarySpeech() {
        for (emotion in listOf("happy", "playful", "affectionate", "aggrieved",
                "tearful", "worried", "relieved")) {
            val score = Live2DConversationPerformance.expand(plan(emotion))
                .getJSONArray("beats")
            assertEquals(6, score.length())
            assertTrue("$emotion should have a coordinated face",
                score.getJSONObject(1).has("face"))
            assertTrue("$emotion should have posture",
                score.getJSONObject(1).has("head") || score.getJSONObject(1).has("body"))
            assertTrue("$emotion should still be facially expressive after 4.5 seconds",
                score.getJSONObject(4).getJSONObject("face").length() > 0)
        }
        val smile = peak(plan("happy"))
        assertTrue(smile.getJSONObject("face").getDouble("smile") > .3)
        assertTrue(smile.getJSONObject("face").getDouble("eyeSmile") > 0)
        assertTrue(peak(plan("aggrieved")).getJSONObject("face").getDouble("pout") > .15)
        assertTrue(peak(plan("tearful")).getJSONObject("face").getDouble("browY") > .2)
        assertTrue(peak(plan("serious")).getJSONObject("face").getDouble("smile") < 0)
    }

    @Test fun explicitRigControlsAndLegacyBeatsKeepTheirMeaning() {
        val chosen = plan("amused", "tilt").put("expression", "my-authored-face")
            .put("face", JSONObject().put("smile", -.2))
            .put("head", JSONObject().put("roll", -8))
        val expanded = Live2DConversationPerformance.expand(chosen)
        assertEquals("my-authored-face", expanded.getString("expression"))
        for (i in 0 until expanded.getJSONArray("beats").length()) {
            val beat = expanded.getJSONArray("beats").getJSONObject(i)
            assertEquals(-.2, beat.getJSONObject("face").getDouble("smile"), .0001)
            assertEquals(-8.0, beat.getJSONObject("head").getDouble("roll"), .0001)
        }
        assertFalse(chosen.has("beats")) // Do not mutate the model's original decision evidence.
        val authored = plan("shy").put("beats", org.json.JSONArray()
            .put(JSONObject().put("atMs", 300).put("face", JSONObject().put("smile", .1))))
        assertSame(authored, Live2DConversationPerformance.expand(authored))
    }

    @Test fun modelChoosesDifferentVisibleMovementsAtDifferentSpokenPhrases() {
        val choice = JSONObject().put("beats", org.json.JSONArray()
            .put(JSONObject().put("anchor", "你回来啦")
                .put("performance", JSONObject().put("feeling", "happy")
                    .put("movement", "lean").put("intensity", .4)))
            .put(JSONObject().put("anchor", "不过我没有")
                .put("performance", JSONObject().put("feeling", "playful")
                    .put("movement", "glance").put("intensity", .3))))
        val expanded = Live2DConversationPerformance.expand(choice)
        assertFalse("the source decision must not be rewritten",
            choice.getJSONArray("beats").getJSONObject(0).has("head"))
        val beats = expanded.getJSONArray("beats")
        assertEquals(6, beats.length())
        assertEquals("你回来啦", beats.getJSONObject(0).getString("anchor"))
        assertEquals("不过我没有", beats.getJSONObject(3).getString("anchor"))
        assertTrue(beats.getJSONObject(1).getJSONObject("face").getDouble("smile") > 0)
        assertTrue(beats.getJSONObject(4).getJSONObject("face").getDouble("gazeX") > 0)
    }

    @Test fun omittedInvalidOrZeroIntentionDoesNotManufactureAHappyFace() {
        for (request in listOf(JSONObject(), plan("unknown", "dance"), plan("amused", "tilt", 0.0),
            plan("smile", strength = -1.0))) {
            assertSame(request, Live2DConversationPerformance.expand(request))
            assertFalse(request.has("beats"))
        }
        val note = Live2DConversationPerformance.capabilityNote(setOf("ParamBodyAngleX"))
        assertTrue(note.contains("turn("))
        assertFalse(note.contains("nod("))
        assertFalse(note.contains("tilt("))
        assertTrue(Live2DConversationPerformance.capabilityNote(emptySet()).contains("movement：无"))
    }

    @Test fun modelChosenClipIsNotReplacedByParametricLegacyPerformance() {
        val authored = JSONObject().put("beats",org.json.JSONArray()
            .put(JSONObject().put("anchor","你回来啦")
                .put("motion",JSONObject().put("group","LuluWolf").put("index",19))
                .put("performance",JSONObject().put("feeling","happy").put("intensity",.5))))
        val expanded=Live2DConversationPerformance.expand(authored)
        val beats=expanded.getJSONArray("beats")
        assertEquals(1,beats.length())
        assertEquals(19,beats.getJSONObject(0).getJSONObject("motion").getInt("index"))
        assertFalse(beats.getJSONObject(0).has("head"))
        assertFalse(beats.getJSONObject(0).has("body"))
        assertEquals(19,authored.getJSONArray("beats").getJSONObject(0)
            .getJSONObject("motion").getInt("index"))
    }

    @Test fun ambientMoodPoseRemainsSubtleBoundedAndNeutralNearZero() {
        assertNull(Live2DConversationPerformance.ambientMoodPose(null, null))
        assertNull(Live2DConversationPerformance.ambientMoodPose(0.12, 0.0))

        val warm = requireNotNull(Live2DConversationPerformance.ambientMoodPose(0.85, 0.2)).getJSONObject("face")
        assertTrue(warm.getDouble("smile") in 0.14..0.31)
        assertTrue(warm.getDouble("eyeSmile") in 0.08..0.23)

        val low = requireNotNull(Live2DConversationPerformance.ambientMoodPose(-0.85, -0.5)).getJSONObject("face")
        assertTrue(low.getDouble("smile") < 0.0)
        assertTrue(low.getDouble("gazeY") < 0.0)
        assertEquals(0.84, low.getDouble("eyeOpen"), 0.001)
    }
}
