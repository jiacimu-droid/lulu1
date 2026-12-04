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
class CharacterThoughtActionHandoffTest {
    private fun action(tool: String = "web_search") = JSONObject().put("tool", tool)
        .put("args", JSONObject().put("query", "真实待核对的问题"))
    private fun concern(item: JSONObject) = JSONObject().put("action", "silent")
        .put("appraisal", JSONObject().put("pendingConcerns", JSONArray().put(item)))

    @Test fun explicitRootNextActionWithoutOuterLabelReachesThePrimaryExecutorOnce() {
        val args = JSONObject().put("action", "start").put("mode", "lockdown").put("minutes", 53)
        val chosen = JSONObject().put("tool", "strict_supervision").put("args", args)
        val original = JSONObject().put("innerThought", "现在锁到八点").put("nextAction", chosen)
        val normalized = AutonomousActionWireProtocol.normalize(original)
        assertEquals("tool", normalized.getString("action"))
        assertEquals("strict_supervision", normalized.getString("tool"))
        assertEquals(53, normalized.getJSONObject("args").getInt("minutes"))
        assertFalse(normalized.has("nextAction"))
        assertNull(CharacterThoughtActionHandoff.actions(normalized))
        assertTrue(original.has("nextAction"))
    }

    @Test fun unstructuredThoughtNeverBecomesALockCommand() {
        val original = JSONObject().put("innerThought", "现在锁到八点")
        val normalized = AutonomousActionWireProtocol.normalize(original)
        assertFalse(normalized.has("tool"))
        assertNull(CharacterThoughtActionHandoff.actions(normalized))
        val silent = AutonomousActionWireProtocol.normalize(original.put("action", "silent"))
        assertEquals("silent", silent.getString("action"))
        assertNull(CharacterThoughtActionHandoff.actions(silent))
    }

    @Test fun explicitPrivateIdeaMirrorCreditsPrimaryWithoutRepeatingIt() {
        val chosen = JSONObject().put("tool", "strict_supervision")
            .put("args", JSONObject().put("action", "start").put("mode", "lockdown").put("minutes", 53))
        val raw = JSONObject(chosen.toString()).put("action", "tool")
            .put("appraisal", JSONObject().put("privateIdeas", JSONArray().put(
                JSONObject().put("thought", "现在监督").put("nextAction",
                    JSONObject(chosen.toString()).put("motiveId", "study-goal")))))
        val normalized = AutonomousActionWireProtocol.normalize(raw)
        assertEquals("study-goal", normalized.getString("motiveId"))
        assertNull(CharacterThoughtActionHandoff.actions(normalized))
    }

    @Test fun topLevelToolFollowedByOtherEffectThenSameToolKeepsIndependentReceiptAndOwner() {
        val original = JSONObject().put("action", "tool").put("tool", "web_search")
            .put("args", JSONObject().put("query", "same"))
            .put("steps", JSONArray()
                .put(JSONObject().put("tool", "read_book")
                    .put("args", JSONObject().put("bookId", "b")))
                .put(JSONObject().put("tool", "web_search")
                    .put("args", JSONObject().put("query", "same"))
                    .put("motiveId", "second-attempt")))
        val before = original.toString()
        val normalized = AutonomousActionWireProtocol.normalize(original)
        assertFalse("Later attempt must not credit the primary receipt",
            normalized.has("motiveId"))
        val steps = CharacterThoughtActionHandoff.actions(normalized)!!
        assertEquals(2, steps.length())
        assertEquals("read_book", steps.getJSONObject(0).getString("tool"))
        assertEquals("web_search", steps.getJSONObject(1).getString("tool"))
        assertEquals("second-attempt", steps.getJSONObject(1).getString("motiveId"))
        assertEquals(before, original.toString())
    }

    @Test fun primaryMirrorThenInterveningEffectThenSameToolIsASecondAttempt() {
        val primary = JSONObject().put("action", "tool").put("tool", "web_search")
            .put("args", JSONObject().put("query", "同一问题"))
        val mirror = JSONObject().put("tool", "web_search")
            .put("args", JSONObject().put("query", "同一问题"))
        val intervening = JSONObject().put("tool", "read_book")
            .put("args", JSONObject().put("bookId", "source"))
        val raw = JSONObject(primary.toString()).put("steps",
            JSONArray().put(JSONObject(mirror.toString())).put(intervening)
                .put(JSONObject(mirror.toString()).put("requiresPreviousSuccess", false)))
        val before = raw.toString()
        val normalized = AutonomousActionWireProtocol.normalize(raw)
        val steps = CharacterThoughtActionHandoff.actions(normalized)!!
        assertEquals(2, steps.length())
        assertEquals("read_book", steps.getJSONObject(0).getString("tool"))
        assertEquals("web_search", steps.getJSONObject(1).getString("tool"))
        assertEquals(before, raw.toString())
    }

    @Test fun nonAdjacentSideActionIsNotCollapsedAcrossAnInterveningStep() {
        val first = action().put("reason", "第一次核对")
        val middle = JSONObject().put("tool", "read_book")
            .put("args", JSONObject().put("bookId", "book-1"))
        val again = action().put("reason", "阅读之后再次核对")
        val decision = JSONObject().put("action", "silent")
            .put("steps", JSONArray().put(first))
            .put("sideActions", JSONArray().put(middle).put(again))
        val original = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(3, steps.length())
        assertEquals("web_search", steps.getJSONObject(0).getString("tool"))
        assertEquals("read_book", steps.getJSONObject(1).getString("tool"))
        assertEquals("web_search", steps.getJSONObject(2).getString("tool"))
        assertEquals("第一次核对", steps.getJSONObject(0).getString("reason"))
        assertEquals("阅读之后再次核对", steps.getJSONObject(2).getString("reason"))
        assertEquals(original, decision.toString())

        val adjacent = JSONObject().put("steps", JSONArray().put(action()))
            .put("sideActions", JSONArray().put(action()))
        assertEquals(1, CharacterThoughtActionHandoff.actions(adjacent)!!.length())
    }

    @Test fun unknownPrimaryPreservesOnlyIndependentlyRegisteredSideSteps() {
        val chosen = JSONObject().put("action", "tool")
            .put("tool", "nonexistent_primary_tool")
            .put("steps", JSONArray()
                .put(JSONObject().put("tool", "publish_moment")
                    .put("requiresPreviousSuccess", false)
                    .put("args", JSONObject().put("text", "自己的真实生活")))
                .put(JSONObject().put("tool", "read_book")
                    .put("requiresPreviousSuccess", true)))
        val steps = CharacterThoughtActionHandoff.actions(chosen)
        assertTrue(CharacterThoughtActionHandoff.hasIndependentRegisteredStep(steps))
        assertEquals(2, steps!!.length())
        assertEquals("publish_moment", steps.getJSONObject(0).getString("tool"))
        assertEquals("nonexistent_primary_tool", chosen.getString("tool"))

        val onlyDependent = JSONArray().put(JSONObject()
            .put("tool", "publish_moment").put("requiresPreviousSuccess", true))
        assertFalse(CharacterThoughtActionHandoff.hasIndependentRegisteredStep(onlyDependent))
        assertFalse(CharacterThoughtActionHandoff.hasIndependentRegisteredStep(
            JSONArray().put(JSONObject().put("tool", "missing_side_tool")
                .put("requiresPreviousSuccess", false))))
        assertFalse(CharacterThoughtActionHandoff.hasIndependentRegisteredStep(
            JSONArray().put(JSONObject().put("description", "想发朋友圈"))))
        assertFalse(CharacterThoughtActionHandoff.hasIndependentRegisteredStep(null))
    }

    @Test fun chatVoiceBubblesAndIncomingCallStayTwoOrderedRealActions() {
        val decision = JSONObject()
            .put("action", "message")
            .put("bubbles", JSONArray()
                .put(JSONObject().put("text", "我想在电话里陪陪你").put("delivery", "voice"))
                .put(JSONObject().put("text", "接一下好不好").put("delivery", "voice")))
            .put("steps", JSONArray().put(JSONObject()
                .put("action", "call")
                .put("text", "喂，我在这里陪着你")
                .put("requiresPreviousSuccess", true)))
        val original = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(1, steps.length())
        val call = steps.getJSONObject(0)
        assertEquals("start_call", call.getString("tool"))
        assertEquals("喂，我在这里陪着你", call.getJSONObject("args").getString("text"))
        assertTrue(call.getBoolean("requiresPreviousSuccess"))
        assertNotEquals(original, steps.toString())
        assertEquals(original, decision.toString())
        // A voiced promise alone is not consent to fabricate a tool action.
        val speechOnly = JSONObject().put("action", "message")
            .put("text", "我现在去打电话")
        assertNull(CharacterThoughtActionHandoff.actions(speechOnly))
    }

    @Test fun explicitlyCommittedPrivateIdeasBecomeOrderedToolsButUncommittedIdeasRemainPrivate() {
        val research = JSONObject().put("thought", "想研究一点新人工智能知识")
            .put("nextAction", JSONObject().put("tool", "web_search")
                .put("args", JSONObject().put("query", "人工智能最新研究"))
                .put("requiresPreviousSuccess", false))
        val uncommitted = JSONObject().put("thought", "也想试试新的小游戏")
            .put("possibleNextStep", "有空时玩一局")
        val share = JSONObject().put("thought", "想把已亲历的事情写成一条动态")
            .put("nextAction", JSONObject().put("tool", "publish_moment")
                .put("args", JSONObject().put("text", "这段新体验挺有意思"))
                .put("requiresPreviousSuccess", true))
        val decision = JSONObject().put("action", "message").put("text", "我先跟你说一声")
            .put("appraisal", JSONObject().put("privateIdeas", JSONArray()
                .put(research).put(uncommitted).put(share)))
        val original = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(2, steps.length())
        assertEquals("web_search", steps.getJSONObject(0).getString("tool"))
        assertFalse(steps.getJSONObject(0).getBoolean("requiresPreviousSuccess"))
        assertEquals("publish_moment", steps.getJSONObject(1).getString("tool"))
        assertTrue(steps.getJSONObject(1).getBoolean("requiresPreviousSuccess"))
        assertEquals(original, decision.toString())
        val ideasOnly = JSONObject().put("action", "silent").put("appraisal",
            JSONObject().put("privateIdeas", JSONArray().put(uncommitted)))
        assertNull(CharacterThoughtActionHandoff.actions(ideasOnly))
    }

    @Test fun explicitlySelectedStickerAndRemarkShareRealToolPathWithoutTurningThoughtsIntoActions() {
        val decision = JSONObject().put("action", "message").put("text", "有个小惊喜")
            .put("steps", JSONArray().put(JSONObject()
                .put("action", "sticker").put("stickerId", "openmoji-1f63d")
                .put("requiresPreviousSuccess", true)))
            .put("innerLife", JSONObject().put("thoughts", JSONArray().put(JSONObject()
                .put("nextAction", JSONObject().put("tool", "set_user_remark")
                    .put("nickname", "佳辞")))))
        val original = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(2, steps.length())
        assertEquals("send_private_sticker", steps.getJSONObject(0).getString("tool"))
        assertEquals("openmoji-1f63d",
            steps.getJSONObject(0).getJSONObject("args").getString("stickerId"))
        assertTrue(steps.getJSONObject(0).getBoolean("requiresPreviousSuccess"))
        assertEquals("set_user_remark", steps.getJSONObject(1).getString("tool"))
        assertEquals("佳辞", steps.getJSONObject(1).getJSONObject("args").getString("nickname"))
        assertEquals(original, decision.toString())

        val thoughtOnly = JSONObject().put("action", "silent")
            .put("innerThought", "有点想发亲亲猫猫表情包，回头再说")
            .put("innerLife", JSONObject().put("thoughts", JSONArray().put(JSONObject()
                .put("possibleNextStep", "再给她改个备注吧"))))
        assertNull(CharacterThoughtActionHandoff.actions(thoughtOnly))
    }

    @Test fun thoughtActionPreservesItsExplicitDependencyWhenAnEqualToolAlreadyExists() {
        for (dependentFirst in listOf(false, true)) {
            val first = action().put("requiresPreviousSuccess", dependentFirst)
            val next = action().put("requiresPreviousSuccess", !dependentFirst)
            val decision = JSONObject().put("action", "silent")
                .put("steps", JSONArray().put(first))
                .put("innerLife", JSONObject().put("thoughts", JSONArray()
                    .put(JSONObject().put("nextAction", next))))
            val original = decision.toString()
            val steps = CharacterThoughtActionHandoff.actions(decision)!!
            assertEquals(2, steps.length())
            assertEquals(dependentFirst, steps.getJSONObject(0)
                .getBoolean("requiresPreviousSuccess"))
            assertEquals(!dependentFirst, steps.getJSONObject(1)
                .getBoolean("requiresPreviousSuccess"))
            assertEquals(original, decision.toString())
        }
        // Identical dependency declarations still refer to one chosen effect.
        val repeated = action().put("requiresPreviousSuccess", true)
        val same = JSONObject().put("steps", JSONArray().put(repeated))
            .put("nextAction", JSONObject(repeated.toString()))
        assertEquals(1, CharacterThoughtActionHandoff.actions(same)!!.length())
    }

    @Test fun mirroredPrimaryToolKeepsNestedMotiveAndConcernWithoutDuplicateEffect() {
        val tool = action("publish_moment")
        val decision = JSONObject().put("action", "tool")
            .put("tool", "publish_moment")
            .put("args", JSONObject(tool.getJSONObject("args").toString()))
            .put("innerLife", JSONObject().put("motives", JSONArray().put(
                JSONObject().put("op", "start").put("ref", "fresh-goal")
                    .put("nextAction", JSONObject(tool.toString())))))
        val before = decision.toString()
        val normalized = AutonomousActionWireProtocol.normalize(decision)
        assertEquals("fresh-goal", normalized.getString("motiveRef"))
        assertNull(CharacterThoughtActionHandoff.actions(normalized))
        assertEquals(before, decision.toString())

        val concernDecision = JSONObject(decision.toString()).apply {
            remove("innerLife")
            put("appraisal", JSONObject().put("pendingConcerns", JSONArray().put(
                JSONObject().put("threadId", "concern-7").put("status", "open")
                    .put("nextAction", JSONObject(tool.toString())))))
        }
        val concernNormalized = AutonomousActionWireProtocol.normalize(concernDecision)
        assertEquals("concern-7", concernNormalized.getString("concernId"))
        assertNull(CharacterThoughtActionHandoff.actions(concernNormalized))

        val conflicting = JSONObject(decision.toString()).put("motiveRef", "other-goal")
        val conflictingNormalized = AutonomousActionWireProtocol.normalize(conflicting)
        assertEquals("other-goal", conflictingNormalized.getString("motiveRef"))
        val independent = CharacterThoughtActionHandoff.actions(conflictingNormalized)!!
        assertEquals(1, independent.length())
        assertEquals("fresh-goal", independent.getJSONObject(0).getString("motiveRef"))
    }

    @Test fun journalPresentationAliasesDoNotMakeOneAuthoredActionExecuteTwice() {
        val journal = JSONObject().put("action", "tool")
            .put("tool", "write_journal")
            .put("args", JSONObject().put("title", "今天的感受")
                .put("content", "想把发生的事记下来"))
            .put("innerLife", JSONObject().put("motives", JSONArray().put(
                JSONObject().put("op", "start").put("ref", "one-journal")
                    .put("nextAction", JSONObject().put("action", "journal")
                        .put("journalTitle", "今天的感受")
                        .put("journalContent", "想把发生的事记下来")))))
        val before = journal.toString()
        val normalized = AutonomousActionWireProtocol.normalize(journal)
        assertEquals("journal", normalized.getString("action"))
        assertEquals("one-journal", normalized.getString("motiveRef"))
        assertNull(CharacterThoughtActionHandoff.actions(normalized))
        assertEquals(before, journal.toString())

        val nested = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "journal")
                .put("journalTitle", "今天的感受")
                .put("journalContent", "想把发生的事记下来"))
        assertEquals("今天的感受", nested.getJSONObject("args").getString("title"))
        assertEquals("想把发生的事记下来", nested.getJSONObject("args").getString("content"))
        assertFalse(nested.getJSONObject("args").has("journalTitle"))
        assertFalse(nested.getJSONObject("args").has("journalContent"))
    }

    @Test fun friendlyPrimaryToolAliasesKeepOwnershipAndCannotDoubleExecute() {
        val aliases = listOf(
            "publish_moment" to "moment",
            "send_private_message" to "message",
            "write_journal" to "journal",
            "start_call" to "call",
        )
        for ((tool, outwardAction) in aliases) {
            val effect = action(tool)
            val decision = JSONObject().put("action", "tool")
                .put("tool", tool)
                .put("args", JSONObject(effect.getJSONObject("args").toString()))
                .put("innerLife", JSONObject().put("motives", JSONArray().put(
                    JSONObject().put("op", "start").put("ref", "wish-$tool")
                        .put("nextAction", JSONObject(effect.toString())))))
                .put("appraisal", JSONObject().put("pendingConcerns", JSONArray().put(
                    JSONObject().put("threadId", "care-$tool")
                        .put("status", "open")
                        .put("nextAction", JSONObject(effect.toString())))))
            val before = decision.toString()
            val normalized = AutonomousActionWireProtocol.normalize(decision)
            assertEquals(tool, outwardAction, normalized.getString("action"))
            assertEquals("wish-$tool", normalized.getString("motiveRef"))
            assertEquals("care-$tool", normalized.getString("concernId"))
            assertNull("The same effect must not execute twice",
                CharacterThoughtActionHandoff.actions(normalized))
            assertEquals(before, decision.toString())
            // A genuinely different owner still produces an independent action.
            val conflicting = JSONObject(decision.toString()).put("motiveRef", "other-owner")
            val conflict = AutonomousActionWireProtocol.normalize(conflicting)
            assertEquals("other-owner", conflict.getString("motiveRef"))
            val side = CharacterThoughtActionHandoff.actions(conflict)!!
            assertEquals(1, side.length())
            assertEquals("wish-$tool", side.getJSONObject(0).getString("motiveRef"))
        }
    }

    @Test fun laterConflictingGoalCannotEraseEarlierCompatiblePrimaryConcern() {
        val effect = action("publish_moment")
        val decision = JSONObject().put("action", "tool")
            .put("tool", "publish_moment")
            .put("args", JSONObject(effect.getJSONObject("args").toString()))
            .put("motiveRef", "original-goal")
            .put("appraisal", JSONObject().put("pendingConcerns", JSONArray().put(
                JSONObject().put("threadId", "related-concern")
                    .put("status", "open")
                    .put("nextAction", JSONObject(effect.toString())))))
            .put("innerLife", JSONObject().put("motives", JSONArray().put(
                JSONObject().put("op", "start").put("ref", "different-goal")
                    .put("nextAction", JSONObject(effect.toString())))))
        val original = decision.toString()
        val normalized = AutonomousActionWireProtocol.normalize(decision)
        assertEquals("original-goal", normalized.getString("motiveRef"))
        assertEquals("related-concern", normalized.getString("concernId"))
        val separate = CharacterThoughtActionHandoff.actions(normalized)!!
        assertEquals(1, separate.length())
        assertEquals("different-goal", separate.getJSONObject(0).getString("motiveRef"))
        assertEquals("related-concern", normalized.getString("concernId"))
        assertEquals(original, decision.toString())
    }

    @Test fun rawPhoneAndForegroundToolPlansInheritExplicitCausalOwnerBeforeSideSteps() {
        val tool = action("publish_moment")
        val raw = JSONObject().put("action", "tool")
            .put("tool", "publish_moment")
            .put("args", JSONObject(tool.getJSONObject("args").toString()))
            .put("innerLife", JSONObject().put("motives", JSONArray().put(
                JSONObject().put("op", "start").put("ref", "phone-wish")
                    .put("nextAction", JSONObject(tool.toString())))))
            .put("appraisal", JSONObject().put("pendingConcerns", JSONArray().put(
                JSONObject().put("threadId", "phone-concern")
                    .put("status", "open")
                    .put("nextAction", JSONObject(tool.toString())))))
        val original = raw.toString()
        val bridged = CharacterThoughtActionHandoff.withPrimaryActionOwnership(raw)
        assertEquals("tool", bridged.getString("action"))
        assertEquals("publish_moment", bridged.getString("tool"))
        assertEquals("phone-wish", bridged.getString("motiveRef"))
        assertEquals("phone-concern", bridged.getString("concernId"))
        assertNull(CharacterThoughtActionHandoff.actions(bridged))
        assertEquals("Original caller JSON must remain unchanged", original, raw.toString())
        // A raw plan without ownership enrichment must not silently erase
        // a distinct author-chosen motive, even with identical tool/args.
        val rawSteps = CharacterThoughtActionHandoff.actions(raw)!!
        assertEquals(1, rawSteps.length())
        assertEquals("phone-wish", rawSteps.getJSONObject(0).getString("motiveRef"))
    }

    @Test fun unrelatedToolFieldOnOrdinarySpeechDoesNotStealTheSecondaryAction() {
        val decision = JSONObject()
            .put("action", "message")
            .put("tool", "publish_moment")
            .put("text", "只是聊天，没有选择朋友圈主动作")
            .put("args", JSONObject().put("query", "真实待核对的问题"))
            .put("innerLife", JSONObject().put("motives", JSONArray().put(
                JSONObject().put("op", "start").put("ref", "real-next-action")
                    .put("nextAction", action("publish_moment")))))
        val original = decision.toString()
        val normalized = AutonomousActionWireProtocol.normalize(decision)
        assertEquals("message", normalized.getString("action"))
        assertFalse(AutonomousActionWireProtocol.isPrimaryToolChoice(normalized))
        val secondary = CharacterThoughtActionHandoff.actions(normalized)!!
        assertEquals(1, secondary.length())
        assertEquals("real-next-action", secondary.getJSONObject(0).getString("motiveRef"))
        assertEquals(original, decision.toString())
    }

    @Test fun mirroredPrimaryToolRetainsExplicitQuestionAndNeverExecutesTwice() {
        val tool = action("web_search")
        val question = JSONObject().put("threadId", "question-1")
            .put("topic", "我想继续核对的问题")
            .put("sourceEvidenceId", "observed-1")
            .put("nextAction", JSONObject(tool.toString()))
        val decision = JSONObject().put("action", "tool")
            .put("tool", "web_search")
            .put("args", JSONObject(tool.getJSONObject("args").toString()))
            .put("curiosities", JSONArray().put(question))
        val original = decision.toString()
        val normalized = AutonomousActionWireProtocol.normalize(decision)
        val owner = normalized.getJSONObject("curiosity")
        assertEquals("question-1", owner.getString("threadId"))
        assertEquals("observed-1", owner.getString("sourceEvidenceId"))
        assertFalse(owner.has("nextAction"))
        assertNull(CharacterThoughtActionHandoff.actions(normalized))
        assertEquals(original, decision.toString())

        // A distinct question is not silently credited with the first one's
        // receipt; its separately chosen effect remains visible to the executor.
        val conflict = JSONObject(decision.toString())
            .put("curiosity", JSONObject().put("threadId", "other-question"))
        val conflictNormalized = AutonomousActionWireProtocol.normalize(conflict)
        assertEquals("other-question",
            conflictNormalized.getJSONObject("curiosity").getString("threadId"))
        val side = CharacterThoughtActionHandoff.actions(conflictNormalized)!!
        assertEquals(1, side.length())
        assertEquals("question-1",
            side.getJSONObject(0).getJSONObject("curiosity").getString("threadId"))

        // Multiple different nested question owners cannot be collapsed into
        // one primary result or guessed from ordering.
        val second = JSONObject(question.toString()).put("threadId", "question-2")
        val ambiguous = JSONObject(decision.toString())
            .put("curiosities", JSONArray().put(question).put(second))
        val ambiguousNormalized = AutonomousActionWireProtocol.normalize(ambiguous)
        assertFalse(ambiguousNormalized.has("curiosity"))
        val independent = CharacterThoughtActionHandoff.actions(ambiguousNormalized)!!
        assertEquals(2, independent.length())
        assertEquals("question-1",
            independent.getJSONObject(0).getJSONObject("curiosity").getString("threadId"))
        assertEquals("question-2",
            independent.getJSONObject(1).getJSONObject("curiosity").getString("threadId"))
    }

    @Test fun malformedSecondarySlotsSurviveBeforeDependentActions() {
        for (invalid in listOf<Any>("not an action", JSONObject.NULL, 7)) {
            val decision = JSONObject().put("steps", JSONArray().put(action()))
                .put("sideActions", JSONArray().put(invalid)
                    .put(action("go_offline").put("requiresPreviousSuccess", true)))
            val before = decision.toString()
            val steps = CharacterThoughtActionHandoff.actions(decision)!!
            assertEquals(3, steps.length())
            assertNull(steps.optJSONObject(1))
            assertEquals("go_offline", steps.getJSONObject(2).getString("tool"))
            assertEquals(before, decision.toString())
        }
    }

    @Test fun differentCausalOwnersAndLearningApplicationsAreNeverSilentlyCollapsed() {
        for (field in listOf("motiveId", "motiveRef", "concernId", "experienceId", "curiosity", "learningApplication")) {
            fun linked(value: String): JSONObject = action().put(field,
                if (field in listOf("curiosity", "learningApplication"))
                    JSONObject().put("id", value) else value)
            val decision = JSONObject().put("steps", JSONArray().put(linked("first")))
                .put("sideActions", JSONArray().put(linked("second")))
                .put("nextAction", linked("third"))
            val before = decision.toString()
            val steps = CharacterThoughtActionHandoff.actions(decision)!!
            assertEquals(field, 3, steps.length())
            for ((index, value) in listOf("first", "second", "third").withIndex()) {
                val actual = steps.getJSONObject(index).get(field)
                assertTrue(actual.toString().contains(value))
            }
            assertEquals(before, decision.toString())
        }
    }

    @Test fun repeatedAliasRetainsExplicitLearningAndQuestionMetadata() {
        val application = JSONObject().put("learningId", "actual-learning")
        val question = JSONObject().put("threadId", "actual-question")
        val declared = action().put("learningApplication", application).put("curiosity", question)
        val decision = JSONObject().put("steps", JSONArray().put(action()))
            .put("sideActions", JSONArray().put(declared))
            .put("nextAction", JSONObject(declared.toString()))
        val before = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(1, steps.length())
        assertEquals("actual-learning", steps.getJSONObject(0)
            .getJSONObject("learningApplication").getString("learningId"))
        assertEquals("actual-question", steps.getJSONObject(0)
            .getJSONObject("curiosity").getString("threadId"))
        assertEquals(before, decision.toString())
    }


    @Test fun nestedNewMotivesCarryDistinctCreationRefsWithoutChangingExplicitOwnership() {
        fun motive(ref: String) = JSONObject().put("op", "start").put("ref", ref)
            .put("aim", "独立问题").put("why", "本人想弄清").put("nextAction", action())
        val first = motive("first-wish")
        val second = motive("second-wish")
        val decision = JSONObject().put("innerLife", JSONObject()
            .put("motives", JSONArray().put(first).put(second)))
        val before = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(2, steps.length())
        assertEquals("first-wish", steps.getJSONObject(0).getString("motiveRef"))
        assertEquals("second-wish", steps.getJSONObject(1).getString("motiveRef"))
        assertFalse(steps.getJSONObject(0).has("motiveId"))
        assertEquals(before, decision.toString())
        first.getJSONObject("nextAction").put("motiveRef", "explicit-ref")
        assertEquals("explicit-ref", CharacterThoughtActionHandoff.actions(decision)!!
            .getJSONObject(0).getString("motiveRef"))
        first.getJSONObject("nextAction").put("motiveId", "explicit-id")
        assertEquals("explicit-id", CharacterThoughtActionHandoff.actions(decision)!!
            .getJSONObject(0).getString("motiveId"))
    }

    @Test fun nestedQuestionActionKeepsItsOwnerWithoutOverridingExplicitQuestion() {
        val question = JSONObject().put("topic", "本人想继续的问题")
            .put("threadId", "original-thread").put("sourceEvidenceId", "original-event")
            .put("nextAction", action())
        val decision = JSONObject().put("curiosities", JSONArray().put(question))
        val before = decision.toString()
        val step = CharacterThoughtActionHandoff.actions(decision)!!.getJSONObject(0)
        assertEquals("original-thread", step.getJSONObject("curiosity").getString("threadId"))
        assertFalse(step.getJSONObject("curiosity").has("nextAction"))
        assertEquals(before, decision.toString())
        val explicit = JSONObject().put("threadId", "explicitly-chosen-thread")
        question.getJSONObject("nextAction").put("curiosity", explicit)
        assertEquals("explicitly-chosen-thread", CharacterThoughtActionHandoff.actions(decision)!!
            .getJSONObject(0).getJSONObject("curiosity").getString("threadId"))
    }

    @Test fun aPossibleStepInProseNeverExecutesByItself() {
        assertNull(CharacterThoughtActionHandoff.actions(concern(JSONObject()
            .put("possibleNextStep", "明天下午三点搜搜资料"))))
    }

    @Test fun chosenConcernActionJoinsTheSameReplysExecutorWithItsOwnLink() {
        val decision = concern(JSONObject().put("threadId", "real-concern").put("nextAction", action()))
            .put("action", "message").put("text", "我去核对一下。")
            .put("steps", JSONArray().put(action("write_journal")))
        val before = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(2, steps.length())
        assertEquals("write_journal", steps.getJSONObject(0).getString("tool"))
        assertEquals("web_search", steps.getJSONObject(1).getString("tool"))
        assertEquals("real-concern", steps.getJSONObject(1).getString("concernId"))
        assertEquals(before, decision.toString())
    }

    @Test fun aChosenLaterStepUsesTheExistingScheduleAndKeepsTheOriginalGoal() {
        val scheduled = JSONObject().put("tool", "plan_personal_activity").put("args", JSONObject()
            .put("title", "继续核对资料").put("intent", "想弄明白原问题")
            .put("dueAt", "2026-11-01T06:00:00Z").put("activityAction", "learn_topic")
            .put("activityArgs", JSONObject().put("op", "study").put("goalId", "original-goal")))
        val decision = JSONObject().put("innerLife", JSONObject().put("motives", JSONArray()
            .put(JSONObject().put("op", "revise").put("id", "original-motive").put("nextAction", scheduled))))
        val step = CharacterThoughtActionHandoff.actions(decision)!!.getJSONObject(0)
        assertEquals("plan_personal_activity", step.getString("tool"))
        assertEquals("original-motive", step.getJSONObject("args").getString("motiveId"))
        assertEquals("original-goal", step.getJSONObject("args").getJSONObject("activityArgs").getString("goalId"))
    }

    @Test fun duplicateDeclarationsDoNotDoubleExecuteAndCancelledWishesDoNotSpawnActions() {
        val decision = concern(JSONObject().put("threadId", "c").put("nextAction", action()))
            .put("steps", JSONArray().put(action()))
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(1, steps.length())
        assertEquals("c", steps.getJSONObject(0).getString("concernId"))
        val paused = JSONObject().put("innerLife", JSONObject().put("motives", JSONArray()
            .put(JSONObject().put("op", "pause").put("nextAction", action()))))
        assertNull(CharacterThoughtActionHandoff.actions(paused))
        assertNull(CharacterThoughtActionHandoff.actions(concern(JSONObject()
            .put("status", "settled").put("nextAction", action()))))
        // The primary web_search runs before the explicitly chosen journal.
        // The nested web_search is therefore a second attempt, not a mirror
        // of the already executed primary request.
        val repeatedAfterJournal = CharacterThoughtActionHandoff.actions(JSONObject().put("action", "tool")
            .put("tool", "web_search").put("args", action().getJSONObject("args"))
            .put("nextAction", action()).put("steps", JSONArray().put(action("write_journal"))))!!
        assertEquals(2, repeatedAfterJournal.length())
        assertEquals("write_journal", repeatedAfterJournal.getJSONObject(0).getString("tool"))
        assertEquals("web_search", repeatedAfterJournal.getJSONObject(1).getString("tool"))
    }

    @Test fun explicitStepsAndSideActionsMirroringPrimaryDoNotExecuteTwiceOrLoseOwners() {
        val plan = JSONObject().put("title", "继续研究").put("intent", "稍后核实")
            .put("dueAt", "2026-11-06T12:00:00Z")
            .put("activityAction", "publish_moment")
            .put("activityArgs", JSONObject().put("text", "整理发现"))
        val primary = JSONObject().put("action", "tool")
            .put("tool", "plan_personal_activity")
            .put("args", JSONObject(plan.toString()))
        val motiveMirror = JSONObject().put("tool", "plan_personal_activity")
            .put("args", JSONObject(plan.toString())).put("motiveRef", "new-goal-ref")
        val concernMirror = JSONObject().put("tool", "plan_personal_activity")
            .put("args", JSONObject(plan.toString())).put("concernId", "existing-concern")
        val conflict = JSONObject().put("tool", "plan_personal_activity")
            .put("args", JSONObject(plan.toString())).put("motiveRef", "other-goal-ref")
        val decision = JSONObject(primary.toString())
            .put("steps", JSONArray().put(motiveMirror).put(conflict))
            .put("sideActions", JSONArray().put(concernMirror))
        val original = decision.toString()
        val normalized = AutonomousActionWireProtocol.normalize(decision)
        assertEquals("new-goal-ref", normalized.getString("motiveRef"))
        assertEquals("existing-concern", normalized.getString("concernId"))
        val remaining = CharacterThoughtActionHandoff.actions(normalized)!!
        assertEquals(1, remaining.length())
        assertEquals("other-goal-ref", remaining.getJSONObject(0).getString("motiveRef"))
        assertEquals(original, decision.toString())
        // No mirror may execute twice; conflicting explicit ownership still
        // gets its own independent receipt, not the primary's owner.
    }

    @Test fun friendlyPrimaryAliasesSuppressOnlyFullyOwnedExplicitMirrors() {
        // Main delivery is executed outside OrderedCharacterActions. Its
        // secondary spellings must not publish or send the same effect twice.
        for ((tool, expectedAction) in listOf(
            "publish_moment" to "moment",
            "send_private_message" to "message",
            "start_call" to "call",
        )) {
            val args = JSONObject().put("text", "角色本人选择的真实内容")
            val mirror = JSONObject().put("tool", tool).put("args", JSONObject(args.toString()))
            val decision = JSONObject().put("action", "tool").put("tool", tool)
                .put("args", JSONObject(args.toString()))
                .put("steps", JSONArray().put(JSONObject(mirror.toString())
                    .put("motiveRef", "same-goal")))
                .put("sideActions", JSONArray().put(JSONObject(mirror.toString())
                    .put("concernId", "same-concern")))
            val original = decision.toString()
            val normalized = AutonomousActionWireProtocol.normalize(decision)
            assertEquals(expectedAction, normalized.getString("action"))
            assertEquals("same-goal", normalized.getString("motiveRef"))
            assertEquals("same-concern", normalized.getString("concernId"))
            assertNull("Mirror must not repeat the real primary effect: $tool",
                CharacterThoughtActionHandoff.actions(normalized))
            assertEquals(original, decision.toString())

            // A second explicitly different goal is not credited with the
            // first goal's delivery; it retains its own execution/receipt.
            val conflict = JSONObject(decision.toString()).put("motiveRef", "other-goal")
            val conflictNormalized = AutonomousActionWireProtocol.normalize(conflict)
            val steps = CharacterThoughtActionHandoff.actions(conflictNormalized)!!
            assertEquals(tool, 1, steps.length())
            assertEquals("same-goal", steps.getJSONObject(0).getString("motiveRef"))
            assertEquals("same-concern", conflictNormalized.getString("concernId"))
        }
    }

    @Test fun stepsAndSideActionsBothExecuteOnceAndKeepTheirIndependentReceipts() {
        val search = action()
        val journal = JSONObject().put("tool", "write_journal")
            .put("args", JSONObject().put("title", "我今天的发现"))
            .put("requiresPreviousSuccess", true)
        val decision = JSONObject().put("action", "message").put("text", "我也想把这件事记下来")
            .put("steps", JSONArray().put(search))
            .put("sideActions", JSONArray().put(journal)
                .put(JSONObject(search.toString()).put("concernId", "original-concern")))
        val original = decision.toString()

        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(3, steps.length())
        assertEquals("web_search", steps.getJSONObject(0).getString("tool"))
        assertEquals("original-concern", steps.getJSONObject(2).getString("concernId"))
        assertEquals("write_journal", steps.getJSONObject(1).getString("tool"))
        assertTrue(steps.getJSONObject(1).getBoolean("requiresPreviousSuccess"))
        assertEquals("web_search", steps.getJSONObject(2).getString("tool"))
        assertEquals(original, decision.toString())
    }


    @Test fun nestedPrimaryEquivalentAfterExplicitDifferentEffectKeepsItsOwnReceipt() {
        val raw = JSONObject().put("action", "tool").put("tool", "web_search")
            .put("args", JSONObject().put("query", "same"))
            .put("steps", JSONArray().put(JSONObject().put("tool", "read_book")
                .put("args", JSONObject().put("bookId", "source"))))
            .put("innerLife", JSONObject().put("motives", JSONArray().put(
                JSONObject().put("op", "revise").put("id", "later-goal")
                    .put("nextAction", JSONObject().put("tool", "web_search")
                        .put("args", JSONObject().put("query", "same"))))))
        val original = raw.toString()
        val normalized = AutonomousActionWireProtocol.normalize(raw)
        assertFalse("Later nested action cannot own the first primary receipt",
            normalized.has("motiveId"))
        val steps = CharacterThoughtActionHandoff.actions(normalized)!!
        assertEquals(2, steps.length())
        assertEquals("read_book", steps.getJSONObject(0).getString("tool"))
        assertEquals("web_search", steps.getJSONObject(1).getString("tool"))
        assertEquals("later-goal", steps.getJSONObject(1).getString("motiveId"))
        assertEquals(original, raw.toString())
    }

    @Test fun nestedActionAfterInterveningStepRemainsIndependent() {
        val search = action()
        val journal = JSONObject().put("tool", "write_journal")
            .put("args", JSONObject().put("title", "独立记录"))
        val decision = JSONObject().put("steps", JSONArray().put(search).put(journal))
            .put("innerLife", JSONObject().put("thoughts", JSONArray().put(
                JSONObject().put("nextAction", JSONObject(search.toString())))))
        val original = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(3, steps.length())
        assertEquals(listOf("web_search", "write_journal", "web_search"),
            (0 until steps.length()).map { steps.getJSONObject(it).getString("tool") })
        assertEquals(original, decision.toString())
    }

    @Test fun threeFriendlyLifeStepsFromOneCompletedMealAreNotBlankUnknownTools() {
        // Regression for: a real sandwich receipt followed by three "未知工具"
        // steps even though their explicit action labels describe valid tools.
        val afterMeal = JSONObject().put("action", "digital_world")
            .put("worldAction", "use_location").put("activityId", "order_drink")
            .put("requiresPreviousSuccess", true)
        val drink = JSONObject().put("action", "use_location")
            .put("activityId", "slow_drink")
            .put("requiresPreviousSuccess", true)
        val share = JSONObject().put("action", "message")
            .put("text", "刚才吃了三明治，想跟你聊聊。")
            .put("requiresPreviousSuccess", true)
        val decision = JSONObject().put("action", "digital_world")
            .put("worldAction", "use_location").put("activityId", "cafe_consume_sandwich")
            .put("steps", JSONArray().put(afterMeal).put(drink))
            .put("sideActions", JSONArray().put(share))
        val original = decision.toString()
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(3, steps.length())
        assertEquals(listOf("digital_world_action", "digital_world_action", "send_private_message"),
            (0 until steps.length()).map { steps.getJSONObject(it).getString("tool") })
        assertEquals("use_location", steps.getJSONObject(0).getJSONObject("args").getString("worldAction"))
        assertEquals("order_drink", steps.getJSONObject(0).getJSONObject("args").getString("activityId"))
        assertEquals("slow_drink", steps.getJSONObject(1).getJSONObject("args").getString("activityId"))
        assertEquals("刚才吃了三明治，想跟你聊聊。",
            steps.getJSONObject(2).getJSONObject("args").getString("text"))
        assertTrue((0 until steps.length()).all { steps.getJSONObject(it).getBoolean("requiresPreviousSuccess") })
        assertEquals(original, decision.toString())
    }

    @Test fun nestedThoughtActionsAndDifferentSpellingsDeduplicateOneEffect() {
        val coffee = JSONObject().put("action", "digital_world")
            .put("worldAction", "use_location").put("activityId", "slow_drink")
        val duplicate = JSONObject().put("tool", "digital_world_action")
            .put("args", JSONObject().put("worldAction", "use_location")
                .put("activityId", "slow_drink"))
        val decision = JSONObject().put("steps", JSONArray().put(coffee))
            .put("sideActions", JSONArray().put(duplicate))
            .put("appraisal", JSONObject().put("pendingConcerns", JSONArray().put(
                JSONObject().put("threadId", "drink-real")
                    .put("nextAction", JSONObject(coffee.toString())))))
        val steps = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(1, steps.length())
        assertEquals("digital_world_action", steps.getJSONObject(0).getString("tool"))
        assertEquals("drink-real", steps.getJSONObject(0).getString("concernId"))
    }

    @Test fun proseAndNamelessStepsStillCannotTurnIntoFabricatedToolCalls() {
        val wishes = JSONObject().put("nextAction",
            JSONObject().put("why", "去领杯水，待会找主人聊天"))
            .put("steps", JSONArray().put(JSONObject().put("description", "想喝水")))
        val steps = CharacterThoughtActionHandoff.actions(wishes)!!
        assertEquals(2, steps.length())
        assertEquals("", steps.getJSONObject(0).optString("tool"))
        assertEquals("", steps.getJSONObject(1).optString("tool"))
    }

    @Test fun separateInvalidSideActionsMustNotCollapseIntoOneBlankTool() {
        val decision = JSONObject()
            .put("steps", JSONArray().put(JSONObject().put("description", "先找温水")))
            .put("sideActions", JSONArray()
                .put(JSONObject().put("description", "去找别人聊天"))
                .put(JSONObject().put("description", "想发朋友圈")))
        val original = decision.toString()
        val actions = CharacterThoughtActionHandoff.actions(decision)!!
        assertEquals(3, actions.length())
        assertTrue((0 until actions.length()).all {
            actions.getJSONObject(it).optString("tool").isBlank()
        })
        assertEquals(original, decision.toString())
    }

    @Test fun malformedOrderedSlotDoesNotSuppressLaterPrimaryRetry() {
        for (field in listOf("steps", "sideActions")) {
            val retry = JSONObject().put("tool", "web_search")
                .put("args", JSONObject().put("query", "same"))
            val raw = JSONObject().put("action", "tool").put("tool", "web_search")
                .put("args", JSONObject().put("query", "same"))
                .put(field, JSONArray().put(JSONObject.NULL).put(retry))
            val original = raw.toString()
            val normalized = AutonomousActionWireProtocol.normalize(raw)
            val steps = CharacterThoughtActionHandoff.actions(normalized)!!
            assertEquals(field, 2, steps.length())
            assertTrue(field, steps.isNull(0))
            assertEquals(field, "web_search", steps.getJSONObject(1).getString("tool"))
            assertEquals(original, raw.toString())
        }
    }

    @Test fun malformedChosenActionsReachTheExecutorAsFailuresInsteadOfBecomingImaginedSuccess() {
        val steps = CharacterThoughtActionHandoff.actions(JSONObject().put("nextAction", JSONObject()
            .put("tool", "unknown-tool")))!!
        assertEquals("unknown-tool", steps.getJSONObject(0).getString("tool"))
    }
}
