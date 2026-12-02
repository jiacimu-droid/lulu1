package com.jiacimu.lulu.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class AutonomousActionWireProtocolTest {
    @Test fun retiredExplicitBlocklistCannotBeRepairedIntoBroaderLock() {
        val old = JSONObject("""{"action":"start","mode":"home","minutes":20,"blockedAppNames":["微信"]}""")
        assertNotNull(AutonomousActionWireProtocol.supervisionIssue(old))
        assertNull(AutonomousActionWireProtocol.repairSupervisionArgs(old,
            JSONObject("""{"mode":"allowlist","exceptAppNames":["抖音"]}""")))
        assertNull(AutonomousActionWireProtocol.repairSupervisionArgs(old,
            JSONObject("""{"mode":"lockdown"}""")))
        assertNull(AutonomousActionWireProtocol.supervisionIssue(JSONObject(
            """{"action":"start","mode":"lockdown","minutes":20}""")))
    }

    @Test fun supervisionFlatParametersSurviveBothPrimaryAndSideWireForms() {
        val raw = JSONObject("""{"tool":"strict_supervision","action":"start","mode":"allowlist","minutes":20,"exceptAppNames":["抖音"]}""")
        val side = AutonomousActionWireProtocol.normalizeStep(raw).getJSONObject("args")
        assertEquals("start", side.getString("action"))
        assertEquals("allowlist", side.getString("mode"))
        assertEquals(20, side.getInt("minutes"))
        assertEquals("抖音", side.getJSONArray("exceptAppNames").getString(0))
        assertNull(AutonomousActionWireProtocol.supervisionIssue(side))
        val primary = AutonomousActionWireProtocol.normalize(JSONObject(raw.toString())
            .put("action", "tool").put("supervisionAction", "start")).getJSONObject("args")
        assertEquals("抖音", primary.getJSONArray("exceptAppNames").getString(0))
        assertEquals("start", primary.getString("action"))
        val nested = AutonomousActionWireProtocol.normalizeStep(JSONObject(raw.toString())
            .put("args", JSONObject().put("minutes", 10))).getJSONObject("args")
        assertEquals(10, nested.getInt("minutes"))
    }

    @Test fun supervisionRepairPreservesDurationAndDoesNotBlanketLockOrTouchOtherSteps() {
        val broken = JSONObject("""{"action":"start","mode":"home","minutes":20}""")
        assertNotNull(AutonomousActionWireProtocol.supervisionIssue(broken))
        val patch = JSONObject("""{"mode":"allowlist","minutes":60,"exceptAppNames":["抖音"]}""")
        val fixed = requireNotNull(AutonomousActionWireProtocol.repairSupervisionArgs(broken, patch))
        assertEquals("allowlist", fixed.getString("mode"))
        assertEquals(20, fixed.getInt("minutes"))
        assertEquals("抖音", fixed.getJSONArray("exceptAppNames").getString(0))
        assertNull(AutonomousActionWireProtocol.supervisionIssue(fixed))
        assertNull(AutonomousActionWireProtocol.repairSupervisionArgs(broken, JSONObject().put("mode", "lockdown")))
        val steps = org.json.JSONArray().put(JSONObject().put("tool", "create_alarm").put("args", JSONObject().put("title", "午休")))
            .put(JSONObject().put("tool", "strict_supervision").put("args", broken))
        val repaired = requireNotNull(AutonomousActionWireProtocol.repairSupervisionSteps(steps,
            JSONObject().put("repairs", org.json.JSONArray().put(JSONObject().put("index", 1).put("args", patch)))))
        assertEquals(steps.getJSONObject(0).toString(), repaired.getJSONObject(0).toString())
        assertTrue(AutonomousActionWireProtocol.supervisionStepIssues(repaired).isEmpty())
        assertEquals("home", broken.getString("mode"))
        assertNull(AutonomousActionWireProtocol.supervisionIssue(JSONObject("""{"action":"adjust","mode":"allowlist","exceptAppNames":["抖音"]}""")))
    }

    @Test fun wrappedPrimaryToolPreservesChoiceAndDoesNotResolveConflictsLocally() {
        val wrapped = JSONObject("""{"action":{"tool":"web_search","args":{"op":"search","query":"钟楼"}}}""")
        val normalized = AutonomousActionWireProtocol.normalize(wrapped)
        assertEquals("tool", normalized.getString("action"))
        assertEquals("web_search", normalized.getString("tool"))
        assertEquals("钟楼", normalized.getJSONObject("args").getString("query"))

        wrapped.put("tool", "image_search")
        assertNotNull(AutonomousActionWireProtocol.normalize(wrapped).optJSONObject("action"))
    }

    @Test fun transferArgumentsSurviveExplicitFlatAndNestedWorldChoices() {
        val flat = JSONObject().put("action", "transfer_world_coins").put("targetCharacterId", "user")
            .put("amount", 3000).put("transactionId", "transfer-once").put("note", "gift")
        val step = AutonomousActionWireProtocol.normalizeStep(flat)
        assertEquals("digital_world_action", step.optString("tool"))
        val args = step.getJSONObject("args")
        assertEquals("transfer_world_coins", args.optString("worldAction"))
        assertEquals(3000L, args.optLong("amount"))
        assertEquals("user", args.optString("targetCharacterId"))
        assertEquals("transfer-once", args.optString("transactionId"))
        assertEquals("gift", args.optString("note"))
        val primary = AutonomousActionWireProtocol.normalize(JSONObject().put("action", "digital_world")
            .put("worldAction", "transfer_world_coins").put("amount", 3000)
            .put("targetCharacterId", "user").put("transactionId", "transfer-once"))
        assertEquals(3000L, primary.getJSONObject("args").optLong("amount"))
        assertEquals("transfer-once", primary.getJSONObject("args").optString("transactionId"))
        val nested = AutonomousActionWireProtocol.normalizeStep(JSONObject(flat.toString())
            .put("args", JSONObject().put("amount", 42)))
        assertEquals(42L, nested.getJSONObject("args").optLong("amount"))
        val missing = AutonomousActionWireProtocol.normalizeStep(JSONObject().put("action", "transfer_world_coins"))
        assertFalse(missing.getJSONObject("args").has("transactionId"))
        assertFalse(missing.getJSONObject("args").has("amount"))
    }


    @Test fun stickerOnlyReplyUsesTheActualStickerToolAndHasNoSpokenText() {
        val original = AutonomousActionWireProtocol.normalize(JSONObject("""
            {"action":"tool","tool":"send_private_message","args":{
              "text":"不用一起发","stickerId":"my-sticker","stickerOnly":true}}
        """))
        val decision = AutonomousActionWireProtocol.normalizePrivateStickerReply(original, hasSpeech = true)
        assertEquals("sticker", decision.getString("action"))
        assertEquals("send_private_sticker", decision.getString("tool"))
        assertEquals("my-sticker", decision.getString("stickerId"))
        assertFalse(decision.has("text"))
        assertFalse(decision.getJSONObject("args").has("text"))
        assertNull(AutonomousActionWireProtocol.appendPrivateStickerAttachment(decision, null))
    }

    @Test fun privateSpeechCanCarryOneImageWithoutMovingAuthoredSteps() {
        val original = JSONObject("""
            {"action":"reply","bubbles":["给你看个好玩的"],"stickerId":"my-sticker",
             "steps":[{"tool":"web_search","args":{"text":"小猫"},"requiresPreviousSuccess":true}]}
        """)
        val decision = AutonomousActionWireProtocol.normalizePrivateStickerReply(original, hasSpeech = true)
        val steps = AutonomousActionWireProtocol.appendPrivateStickerAttachment(
            decision, CharacterThoughtActionHandoff.actions(decision),
        )!!
        assertEquals("reply", decision.getString("action"))
        assertEquals("web_search", steps.getJSONObject(0).getString("tool"))
        assertTrue(steps.getJSONObject(0).getBoolean("requiresPreviousSuccess"))
        assertEquals("send_private_sticker", steps.getJSONObject(1).getString("tool"))
        assertEquals("my-sticker", steps.getJSONObject(1).getJSONObject("args").getString("stickerId"))
        assertEquals(2, AutonomousActionWireProtocol.appendPrivateStickerAttachment(decision, steps)?.length())
    }

    @Test fun flatNativeMessageStepPreservesExactlyModelAuthoredBubbles() {
        val authored = org.json.JSONArray().put("刚看到").put("其实还想再说一句")
        val flat = JSONObject().put("tool", "send_character_message")
            .put("targetCharacterId", "resident:someone").put("bubbles", authored)
        val normalized = AutonomousActionWireProtocol.normalizeStep(flat)
        assertEquals("send_character_message", normalized.getString("tool"))
        assertEquals("resident:someone", normalized.getJSONObject("args")
            .getString("targetCharacterId"))
        assertEquals(listOf("刚看到", "其实还想再说一句"),
            ResidentMessageBubbles.texts(normalized.getJSONObject("args")))
        assertFalse(normalized.getJSONObject("args").has("text"))
    }
    @Test fun explicitReadingOrDiaryToolNeverFallsThroughToSilent() {
        val reading = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "read_book")
                .put("args", JSONObject().put("readingBookId", "book-real")))
        assertEquals("reading", reading.getString("action"))
        assertEquals("book-real", reading.getString("readingBookId"))

        val journal = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "write_journal")
                .put("title", "想过的事").put("content", "我真的得重新想一想。"))
        assertEquals("journal", journal.getString("action"))
        assertEquals("想过的事", journal.getString("journalTitle"))
        assertEquals("我真的得重新想一想。", journal.getString("journalContent"))

        val publicPost = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "publish_moment")
                .put("args", JSONObject().put("text", "刚才散步时遇到了一件好玩的事。")))
        assertEquals("moment", publicPost.getString("action"))
        assertEquals("刚才散步时遇到了一件好玩的事。", publicPost.getString("text"))
    }

    @Test fun bothNamedWorldResidentInteractionAndFriendlyActionCanCarryRealIDs() {
        val direct = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "digital_world_action")
                .put("args", JSONObject().put("worldAction", "interact_resident")
                    .put("itemId", "resident-1").put("activityId", "greet")))
        assertEquals("digital_world", direct.getString("action"))
        assertEquals("resident-1", direct.getString("itemId"))

        val friendly = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "digital_world")
                .put("args", JSONObject().put("worldAction", "interact_resident")
                    .put("itemId", "resident-2").put("activityId", "chat")))
        assertEquals("digital_world", friendly.getString("action"))
        assertEquals("resident-2", friendly.getString("itemId"))
        assertEquals("interact_resident", friendly.getString("worldAction"))
    }

    @Test fun toolFormPrivateReplyStillCountsAsActuallyDeliveringAMessage() {
        val result = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "tool").put("tool", "send_private_message")
                .put("args", JSONObject().put("text", "那我跟你说一件刚发现的趣事")))
        assertEquals("message", result.getString("action"))
        assertEquals("那我跟你说一件刚发现的趣事", result.getString("text"))
    }

    @Test fun nestedToolNameIsRecoveredWithoutInventingAnUnknownCapability() {
        val nested = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "tool")
                .put("args", JSONObject().put("tool", "read_xiaohongshu")
                    .put("keyword", "猫咪")))
        assertEquals("tool", nested.getString("action"))
        assertEquals("read_xiaohongshu", nested.getString("tool"))

        val reply = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "tool")
                .put("args", JSONObject().put("name", "send_private_message")
                    .put("text", "我还想和你说句话。")))
        assertEquals("message", reply.getString("action"))
        assertEquals("我还想和你说句话。", reply.getString("text"))

        val nameless = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "tool")
                .put("args", JSONObject().put("keyword", "猫咪")))
        assertEquals("", nameless.optString("tool"))
    }

    @Test fun directFavoriteUsesRegisteredToolWithExactMessageId() {
        val direct = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "favorite_user_message")
                .put("messageId", "msg-user-1").put("reason", "我想留住她这句鼓励"))
        assertEquals("tool", direct.getString("action"))
        assertEquals("favorite_user_message", direct.getString("tool"))
        assertEquals("msg-user-1", direct.getJSONObject("args").getString("messageId"))
        assertEquals("我想留住她这句鼓励", direct.getJSONObject("args").getString("reason"))
        val nested = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "tool").put("tool", "favorite_user_message")
                .put("args", JSONObject().put("messageId", "msg-user-2")
                    .put("reason", "这句话对我很特别")))
        assertEquals("tool", nested.getString("action"))
        assertEquals("msg-user-2", nested.getJSONObject("args").getString("messageId"))
    }

    @Test fun digitalWorldToolCopiesAuthoredFurnitureFieldsWithoutInventingAny() {
        val supplied = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "tool").put("tool", "digital_world_action")
                .put("worldAction", "build_home_item")
                .put("itemType", "shelf").put("itemName", "原木书架")
                .put("appearance", "浅橡木的开放式书架")
                .put("position", "靠墙"))
        assertEquals("digital_world", supplied.optString("action"))
        assertEquals("原木书架", supplied.optJSONObject("args")?.optString("name"))
        assertEquals("浅橡木的开放式书架", supplied.optJSONObject("args")?.optString("appearance"))
        assertTrue(AutonomousActionWireProtocol.missingWorldBuildFields(supplied).isEmpty())

        val incomplete = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "digital_world").put("worldAction", "build_home_item")
                .put("itemType", "lamp").put("position", "窗台"))
        assertEquals(listOf("name", "appearance"),
            AutonomousActionWireProtocol.missingWorldBuildFields(incomplete))
    }

    @Test fun incompleteFurnitureStepCanOnlyBeRepairedWithExplicitModelAuthoredValues() {
        val chat = JSONObject().put("tool", "send_private_message")
            .put("args", JSONObject().put("text", "我想在家里放个小台灯"))
        val build = JSONObject().put("tool", "digital_world_action")
            .put("args", JSONObject().put("worldAction", "build_home_item")
                .put("itemType", "lamp").put("position", "桌上"))
        val steps = org.json.JSONArray().put(chat).put(build)
        assertEquals(listOf("steps[1].name", "steps[1].appearance"),
            AutonomousActionWireProtocol.missingWorldBuildStepFields(steps))
        assertNull(AutonomousActionWireProtocol.repairWorldBuildSteps(steps,
            JSONObject().put("repairs", org.json.JSONArray().put(
                JSONObject().put("index", 1).put("name", "窗边小灯")))))
        val fixed = AutonomousActionWireProtocol.repairWorldBuildSteps(steps,
            JSONObject().put("repairs", org.json.JSONArray().put(
                JSONObject().put("index", 1).put("name", "窗边小灯")
                    .put("appearance", "乳白玻璃灯罩和木底座"))))!!
        assertTrue(AutonomousActionWireProtocol.missingWorldBuildStepFields(fixed).isEmpty())
        assertEquals(chat.toString(), fixed.getJSONObject(0).toString())
        assertEquals("lamp", fixed.getJSONObject(1).getJSONObject("args").getString("itemType"))
        assertEquals("窗边小灯", fixed.getJSONObject(1).getJSONObject("args").getString("name"))
        assertEquals("", steps.getJSONObject(1).getJSONObject("args").optString("name"))
    }

    @Test fun misplacedTopLevelWorldStepFieldsReachTheSameExecutorArguments() {
        val step = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "build_home_item")
                .put("itemType", "shelf").put("name", "原木书架")
                .put("appearance", "木制开放式")
                .put("position", "靠墙"))
        assertEquals("digital_world_action", step.getString("tool"))
        assertTrue(AutonomousActionWireProtocol.missingWorldBuildStepFields(
            org.json.JSONArray().put(step)).isEmpty())
        assertEquals("原木书架", step.getJSONObject("args").getString("name"))
    }

    @Test fun flatBackgroundPhoneStepKeepsExplicitLaunchAndWechatTarget() {
        val step = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("tool", "background_phone")
                .put("action", "launch").put("appName", "微信"))
        assertEquals("background_phone", step.getString("tool"))
        assertEquals("launch", step.getJSONObject("args").getString("action"))
        assertEquals("微信", step.getJSONObject("args").getString("appName"))

        val selected = CharacterThoughtActionHandoff.actions(
            JSONObject().put("action", "message").put("text", "我去打开微信")
                .put("steps", org.json.JSONArray().put(JSONObject()
                    .put("tool", "background_phone").put("action", "launch")
                    .put("appName", "微信"))))!!
        assertEquals("launch", selected.getJSONObject(0)
            .getJSONObject("args").getString("action"))
        assertEquals("微信", selected.getJSONObject(0)
            .getJSONObject("args").getString("appName"))
    }

    @Test fun phoneStepPreservesExplicitNestedArgumentsWithoutInventingLaunch() {
        val nested = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "launch").put("tool", "background_phone")
                .put("appName", "微信")
                .put("args", JSONObject().put("action", "observe")
                    .put("appName", "已验证的其它App")))
        assertEquals("observe", nested.getJSONObject("args").getString("action"))
        assertEquals("已验证的其它App", nested.getJSONObject("args").getString("appName"))

        val missing = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "tool").put("tool", "background_phone")
                .put("appName", "微信"))
        assertFalse(missing.getJSONObject("args").has("action"))
        assertEquals("微信", missing.getJSONObject("args").getString("appName"))

        val withControls = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("tool", "background_phone").put("action", "tap_element")
                .put("screenSnapshotId", "snapshot-1").put("elementRef", "e4")
                .put("mode", "independent_virtual_display").put("reportToUser", false))
        assertEquals("independent_virtual_display", withControls.getJSONObject("args").getString("mode"))
        assertFalse(withControls.getJSONObject("args").getBoolean("reportToUser"))
        assertEquals("tap_element", withControls.getJSONObject("args").getString("action"))
        assertEquals("snapshot-1", withControls.getJSONObject("args").getString("screenSnapshotId"))
        assertEquals("e4", withControls.getJSONObject("args").getString("elementRef"))
    }

    @Test fun explicitPhoneOperationAliasesSurviveFlatteningWithoutGuessingFromAppName() {
        val flat = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "tool").put("tool", "background_phone")
                .put("phoneAction", "launch").put("appName", "微信"))
        assertEquals("launch", flat.getJSONObject("args").getString("action"))
        assertEquals("微信", flat.getJSONObject("args").getString("appName"))

        val nestedAlias = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "tool").put("tool", "background_phone")
                .put("args", JSONObject().put("operation", "observe")))
        assertEquals("observe", nestedAlias.getJSONObject("args").getString("action"))

        val nestedVerbWins = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "launch").put("tool", "background_phone")
                .put("phoneAction", "stop")
                .put("args", JSONObject().put("action", "observe")))
        assertEquals("observe", nestedVerbWins.getJSONObject("args").getString("action"))

        val notGuessed = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "tool").put("tool", "background_phone")
                .put("appName", "微信"))
        assertFalse(notGuessed.getJSONObject("args").has("action"))
    }

    @Test fun missingPhoneStepVerbNeedsRoleCorrectionAndNeverGuessesLaunchFromWechat() {
        val original = org.json.JSONArray().put(JSONObject()
            .put("tool", "background_phone").put("action", "tool")
            .put("args", JSONObject().put("appName", "微信")))
        assertEquals(listOf("steps[0].args.action"),
            AutonomousActionWireProtocol.invalidBackgroundPhoneStepActions(original))
        assertNull(AutonomousActionWireProtocol.repairBackgroundPhoneSteps(
            original, JSONObject().put("repairs", org.json.JSONArray().put(JSONObject()
                .put("index", 0).put("action", "open")))))
        assertFalse(original.getJSONObject(0).getJSONObject("args").has("action"))
        val fixed = AutonomousActionWireProtocol.repairBackgroundPhoneSteps(
            original, JSONObject().put("repairs", org.json.JSONArray().put(JSONObject()
                .put("index", 0).put("action", "launch"))))!!
        assertEquals("launch", fixed.getJSONObject(0).getJSONObject("args").getString("action"))
        assertEquals("微信", fixed.getJSONObject(0).getJSONObject("args").getString("appName"))
        assertTrue(AutonomousActionWireProtocol.invalidBackgroundPhoneStepActions(fixed).isEmpty())
    }

    @Test fun phoneCorrectionDoesNotMutateOtherStepsOrOverrideAuthoredTarget() {
        val original = org.json.JSONArray()
            .put(JSONObject().put("tool", "send_private_message")
                .put("args", JSONObject().put("text", "我先检查一下")))
            .put(JSONObject().put("tool", "background_phone")
                .put("args", JSONObject().put("appName", "微信")))
            .put(JSONObject().put("tool", "background_phone")
                .put("args", JSONObject().put("action", "observe")))
        val before = original.toString()
        val repaired = AutonomousActionWireProtocol.repairBackgroundPhoneSteps(original,
            JSONObject().put("repairs", org.json.JSONArray()
                .put(JSONObject().put("index", 0).put("action", "stop"))
                .put(JSONObject().put("index", 1).put("action", "launch")
                    .put("appName", "抖音"))
                .put(JSONObject().put("index", 2).put("action", "stop"))))!!
        assertEquals(before, original.toString())
        assertEquals("send_private_message", repaired.getJSONObject(0).getString("tool"))
        assertEquals("我先检查一下", repaired.getJSONObject(0)
            .getJSONObject("args").getString("text"))
        assertEquals("launch", repaired.getJSONObject(1).getJSONObject("args").getString("action"))
        assertEquals("微信", repaired.getJSONObject(1).getJSONObject("args").getString("appName"))
        assertEquals("observe", repaired.getJSONObject(2).getJSONObject("args").getString("action"))
    }

    @Test fun primaryPhoneCorrectionMergesExplicitVerbWithOriginalArgs() {
        val initial = JSONObject().put("appName", "微信")
        assertEquals("微信", AutonomousActionWireProtocol.repairBackgroundPhoneArgs(initial,
            JSONObject().put("action", "launch").put("appName", "支付宝"))!!
            .getString("appName"))
        // The original target is never replaced. The role's own valid verb is enough.
        val fixed = AutonomousActionWireProtocol.repairBackgroundPhoneArgs(initial,
            JSONObject().put("action", "launch"))!!
        assertEquals("微信", fixed.getString("appName"))
        assertEquals("launch", fixed.getString("action"))
        assertFalse(initial.has("action"))
        assertNull(AutonomousActionWireProtocol.repairBackgroundPhoneArgs(initial,
            JSONObject().put("action", "open")))
        assertNull(AutonomousActionWireProtocol.repairBackgroundPhoneArgs(
            JSONObject().put("appName", "微信").put("action", "observe"),
            JSONObject().put("action", "stop")))
    }

    @Test fun socialStepAndPrimaryToolKeepAuthoredIdsAndDecisionFields() {
        val acceptedStep = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("tool", "respond_friend_request")
                .put("requestId", "incoming-42").put("decision", "accept"))
        assertEquals("respond_friend_request", acceptedStep.optString("tool"))
        assertEquals("incoming-42", acceptedStep.getJSONObject("args").getString("requestId"))
        assertEquals("accept", acceptedStep.getJSONObject("args").getString("decision"))

        val nestedWins = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("tool", "respond_friend_request")
                .put("requestId", "stale-outer").put("decision", "accept")
                .put("args", JSONObject().put("requestId", "actual-incoming")
                    .put("decision", "decline")))
        assertEquals("actual-incoming", nestedWins.getJSONObject("args").getString("requestId"))
        assertEquals("decline", nestedWins.getJSONObject("args").getString("decision"))

        val socialActions = listOf(
            JSONObject().put("tool", "like_moment").put("postId", "real-post"),
            JSONObject().put("tool", "comment_moment").put("postId", "another-post")
                .put("text", "我自己的评论").put("replyToCommentId", "comment-1"),
            JSONObject().put("tool", "send_friend_request")
                .put("targetCharacterId", "resident:neighbor").put("greeting", "你好"),
            JSONObject().put("tool", "create_group_chat").put("groupName", "书友会")
                .put("memberIds", org.json.JSONArray().put("resident:neighbor")),
        )
        socialActions.forEach { original ->
            val normalized = AutonomousActionWireProtocol.normalizeStep(original)
            val args = normalized.getJSONObject("args")
            listOf("postId", "text", "replyToCommentId", "targetCharacterId",
                "greeting", "groupName", "memberIds").forEach { key ->
                if (original.has(key)) assertEquals(key, original.get(key).toString(),
                    args.get(key).toString())
            }
        }

        val primary = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "respond_friend_request")
                .put("requestId", "incoming-43").put("decision", "decline"))
        assertEquals("tool", primary.optString("action"))
        assertEquals("respond_friend_request", primary.optString("tool"))
        assertEquals("incoming-43", primary.getJSONObject("args").getString("requestId"))
        assertEquals("decline", primary.getJSONObject("args").getString("decision"))
    }

    @Test fun genuineSilenceIsNeverReplacedWithMandatoryAction() {
        val original = JSONObject().put("action", "silent")
            .put("reason", "我现在只想一个人慢慢整理这段心情")
        val parsed = AutonomousActionWireProtocol.normalize(original)
        assertEquals("silent", parsed.getString("action"))
        assertEquals(original.getString("reason"), parsed.getString("reason"))
    }

    @Test fun directRegisteredToolActionKeepsItsRealExecutorAndParameters() {
        val scheduled = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "plan_personal_activity")
                .put("args", JSONObject().put("title", "读会书")
                    .put("dueAt", "2026-10-25T15:00:00+08:00")))
        assertEquals("tool", scheduled.getString("action"))
        assertEquals("plan_personal_activity", scheduled.getString("tool"))
        assertEquals("读会书", scheduled.getJSONObject("args").getString("title"))

        val screenshot = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "capture_screen")
                .put("args", JSONObject().put("purpose", "看看当前画面")))
        assertEquals("tool", screenshot.getString("action"))
        assertEquals("capture_screen", screenshot.getString("tool"))

        val unknown = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "invented_external_tool")
                .put("args", JSONObject().put("text", "假的")))
        assertEquals("invented_external_tool", unknown.getString("action"))
        assertEquals("", unknown.optString("tool"))
    }

    @Test fun explicitSpeechOrToolWithoutActionLabelDoesNotBecomeFalseSilence() {
        val words = AutonomousActionWireProtocol.normalize(
            JSONObject().put("text", "我还在呢")
                .put("steps", org.json.JSONArray().put(
                    JSONObject().put("tool", "control_music")
                        .put("args", JSONObject().put("command", "pause")))))
        assertEquals("message", words.getString("action"))
        assertEquals(1, words.getJSONArray("steps").length())

        val bubbles = AutonomousActionWireProtocol.normalize(
            JSONObject().put("bubbles", org.json.JSONArray().put("等一下").put("我试试。")))
        assertEquals("message", bubbles.getString("action"))

        val directTool = AutonomousActionWireProtocol.normalize(
            JSONObject().put("tool", "background_phone")
                .put("args", JSONObject().put("action", "launch").put("appName", "小红书")))
        assertEquals("tool", directTool.getString("action"))
        assertEquals("background_phone", directTool.getString("tool"))

        val thoughtsOnly = AutonomousActionWireProtocol.normalize(
            JSONObject().put("innerThought", "好想读书"))
        assertEquals("", thoughtsOnly.optString("action"))

        val emptyBubbles = AutonomousActionWireProtocol.normalize(
            JSONObject().put("bubbles", org.json.JSONArray().put(JSONObject().put("mood", "happy"))))
        assertEquals("", emptyBubbles.optString("action"))

        val caseVariant = AutonomousActionWireProtocol.normalize(
            JSONObject().put("action", "tool").put("tool", "WEB_SEARCH")
                .put("args", JSONObject().put("query", "第五人格")))
        assertEquals("tool", caseVariant.getString("action"))
        assertEquals("web_search", caseVariant.getString("tool"))
    }
    @Test fun nestedStepDecoderRecognizesExistingWorldAndAppCapabilities() {
        val world = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "digital_world")
                .put("worldAction", "use_location")
                .put("activityId", "order_drink"))
        assertEquals("digital_world_action", world.getString("tool"))
        assertEquals("use_location", world.getJSONObject("args").getString("worldAction"))
        assertEquals("order_drink", world.getJSONObject("args").getString("activityId"))

        val directVerb = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "use_location")
                .put("activityId", "slow_drink"))
        assertEquals("digital_world_action", directVerb.getString("tool"))
        assertEquals("use_location", directVerb.getJSONObject("args").getString("worldAction"))

        val nested = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "tool")
                .put("args", JSONObject().put("tool", "write_journal")
                    .put("title", "我的一天").put("content", "今天有些新收获")))
        assertEquals("write_journal", nested.getString("tool"))
        assertEquals("我的一天", nested.getJSONObject("args").getString("title"))

        val unknown = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("action", "invented_magic")
                .put("text", "不能执行"))
        assertNull(CapabilityRegistry.find(unknown.getString("tool")))
        val nameless = AutonomousActionWireProtocol.normalizeStep(
            JSONObject().put("why", "只是想告诉她我吃完了"))
        assertEquals("", nameless.optString("tool"))
    }

    @Test fun personalScheduleMissingDueAtIsRepairableWithoutChangingOriginalDecision() {
        val now = java.time.Instant.parse("2026-11-03T12:00:00Z")
        val original = JSONObject().put("action", "tool")
            .put("tool", "plan_personal_activity")
            .put("args", JSONObject().put("title", "下午读一本书")
                .put("intent", "想接着读上次没看完的章节"))
        val normalized = AutonomousActionWireProtocol.normalize(original)
        assertEquals(listOf("dueAt"),
            AutonomousActionWireProtocol.missingPersonalPlanFields(normalized, now))
        assertNull(AutonomousActionWireProtocol.repairPersonalPlanArgs(
            normalized.getJSONObject("args"), JSONObject().put("dueAt", "随便过会儿"), now))
        val patched = AutonomousActionWireProtocol.repairPersonalPlanArgs(
            normalized.getJSONObject("args"), JSONObject()
                .put("title", "不要改写我的标题")
                .put("dueAt", "2026-11-04T15:00:00+08:00"), now)!!
        assertEquals("下午读一本书", patched.getString("title"))
        assertEquals("想接着读上次没看完的章节", patched.getString("intent"))
        assertEquals("2026-11-04T15:00:00+08:00", patched.getString("dueAt"))
        assertTrue(AutonomousActionWireProtocol.missingPersonalPlanArgs(patched, now).isEmpty())
        assertEquals("", normalized.getJSONObject("args").optString("dueAt"))
    }

    @Test fun personalScheduleNestedStepRepairPreservesOtherIndependentActions() {
        val now = java.time.Instant.parse("2026-11-03T12:00:00Z")
        val chat = JSONObject().put("tool", "send_character_message")
            .put("args", JSONObject().put("targetCharacterId", "friend")
                .put("text", "今晚聊聊？"))
        val unscheduled = JSONObject().put("tool", "plan_personal_activity")
            .put("args", JSONObject().put("title", "喝杯热茶")
                .put("intent", "想在读完书后休息一下"))
            .put("requiresPreviousSuccess", false)
        val steps = org.json.JSONArray().put(chat).put(unscheduled)
        assertEquals(listOf("steps[1].dueAt"),
            AutonomousActionWireProtocol.missingPersonalPlanStepFields(steps, now))
        assertNull(AutonomousActionWireProtocol.repairPersonalPlanSteps(
            steps, JSONObject().put("repairs", org.json.JSONArray()
                .put(JSONObject().put("index", 0)
                    .put("dueAt", "2026-11-04T20:00:00+08:00"))), now))
        val correction = JSONObject().put("repairs", org.json.JSONArray()
            .put(JSONObject().put("index", 1)
                .put("dueAt", "2026-11-04T20:00:00+08:00")
                .put("intent", "不允许替换我原本的动机")))
        val fixed = AutonomousActionWireProtocol.repairPersonalPlanSteps(
            steps, correction, now)!!
        assertEquals(steps.getJSONObject(0).toString(), fixed.getJSONObject(0).toString())
        assertEquals("喝杯热茶", fixed.getJSONObject(1)
            .getJSONObject("args").getString("title"))
        assertEquals("想在读完书后休息一下", fixed.getJSONObject(1)
            .getJSONObject("args").getString("intent"))
        assertEquals("2026-11-04T20:00:00+08:00", fixed.getJSONObject(1)
            .getJSONObject("args").getString("dueAt"))
        assertTrue(AutonomousActionWireProtocol.missingPersonalPlanStepFields(fixed, now).isEmpty())
        assertEquals("", steps.getJSONObject(1).getJSONObject("args").optString("dueAt"))
    }

    @Test fun personalScheduleRejectsPastTimesAndRequestsActualRoleChoice() {
        val now = java.time.Instant.parse("2026-11-03T12:00:00Z")
        val args = JSONObject().put("title", "午后散步")
            .put("intent", "想去外面转转")
            .put("dueAt", "2026-11-03T10:00:00Z")
        assertEquals(listOf("dueAt"),
            AutonomousActionWireProtocol.missingPersonalPlanArgs(args, now))
        assertNull(AutonomousActionWireProtocol.repairPersonalPlanArgs(
            args, JSONObject().put("dueAt", "2026-11-03T12:00:30Z"), now))
        assertTrue(AutonomousActionWireProtocol.missingPersonalPlanArgs(
            JSONObject(args.toString()).put("dueAt", "2026-11-03T14:30:00+08:00"), now)
            .contains("dueAt"))
    }

}
