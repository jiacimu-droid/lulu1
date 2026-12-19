package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.CharacterLearningAgenda
import com.jiacimu.lulu.data.CharacterMotiveDrive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActorPromptStaticCopiesTest {
    @Test fun contextCompilerPreservesActualSourcesAndRechecksFallback() {
        val rule = com.jiacimu.lulu.data.CharacterThoughtActionHandoff.runtimeGuidance
        val body = listOf("【本人已有的未竟事 → 本轮可选行动】",
            "若真想推进，选择本轮action/steps或真实未来安排，并关联准确ID；",
            rule, "想稍后做时，在本轮steps选择tool=plan_personal_activity，args={}",
            "真实用户信息与任务ID不得改写").joinToString("\n")
        val sections = listOf("统一人物协议" to rule, "角色人设" to "原始人格全文",
            "未完成责任" to "taskId=keep;status=WaitingForFeedback")
        val compiler = ActorContextCompiler("聊天工具规划", true, false)
        val normal = compiler.compile(sections, body)
        assertEquals(sections, normal.sections)
        assertEquals(body.replace("\n$rule", ""), normal.scene)
        assertTrue(normal.removedCharacters > 0)
        val reduced = compiler.compile(sections.drop(1), body)
        assertEquals(body, reduced.scene)
        assertEquals(0, reduced.removedCharacters)
        assertEquals(body, ActorContextCompiler("电话回复", true, false).compile(sections, body).scene)
        assertEquals(body, ActorContextCompiler("聊天工具规划", false, false).compile(sections, body).scene)
    }

    @Test fun receiptReferencesRequireIdenticalRevisionAndSurvivingCanonicalRow() {
        val row = "- actionEvidenceId=tool-role-request at=2026-12-17T02:00:00Z revision=2；工具=send_private_message；执行=succeeded；原始输入ID=message-1；实际结果=真实消息已送达，但用户是否满意未知"
        val oldRevision = row.replace("revision=2", "revision=1")
        val differentResult = row.replace("真实消息已送达", "消息尚未送达")
        val heading = "【亲手试过的办法】对做法本身的体会可写入 JSON 的 toolMethods=[]。"
        val scene = listOf(heading, row, oldRevision, differentResult, "【其他现场】", row).joinToString("\n")
        val sections = listOf("近期工具尝试" to row)
        val compiler = ActorContextCompiler("后台主动感知", true, false)
        val compiled = compiler.compile(sections, scene)
        assertTrue(compiled.scene.contains("- actionEvidenceId=tool-role-request revision=2；同一原回执见近期工具尝试"))
        assertTrue(compiled.scene.contains(oldRevision))
        assertTrue(compiled.scene.contains(differentResult))
        assertTrue(compiled.scene.endsWith(row))
        assertEquals(sections, compiled.sections)
        assertTrue(compiled.removedCharacters > 0)
        assertEquals(scene, compiler.compile(emptyList(), scene).scene)
        assertEquals(scene, compiler.compile(listOf("角色人设" to row), scene).scene)
    }

    @Test fun sharedResponsibilityColumnsRetainEveryTaskAndMixedStates() {
        val heading = "以下是当前全部未完成责任，直接来自任务 Store，不依赖语义召回或生活记录条目数量："
        fun row(i: Int, status: String = "WaitingForFeedback") =
            "- taskId=task-$i；revision=$i；status=$status；目标=目标$i；动作=start_call；" +
                "完成条件=真实反馈$i；核验方式=outcome；当次结果目标=未立；最近结果=回执$i；复查时间=未来$i"
        val body = (listOf(heading) + (1..8).map { row(it) }).joinToString("\n")
        val compiler = ActorContextCompiler("聊天工具规划", true, false)
        val result = compiler.compile(listOf("未完成责任" to body), "").system
        assertTrue(result.length < body.length)
        assertTrue(result.contains("每行均适用"))
        assertTrue(result.contains("status=WaitingForFeedback"))
        assertTrue(result.contains("核验方式=outcome；当次结果目标=未立"))
        (1..8).forEach { i ->
            assertTrue(result.contains("taskId=task-$i；revision=$i"))
            assertTrue(result.contains("完成条件=真实反馈$i"))
            assertTrue(result.contains("最近结果=回执$i；复查时间=未来$i"))
        }
        val mixed = body.replace(row(8), row(8, "Blocked"))
        val mixedResult = compiler.compile(listOf("未完成责任" to mixed), "").system
        assertTrue(mixedResult.contains("status=Blocked"))
        assertTrue(mixedResult.contains("status=WaitingForFeedback；目标=目标1"))
        assertEquals(body, compiler.compile(listOf("角色人设" to body), "").system)
        assertEquals(body, ActorContextCompiler("电话回复", true, false)
            .compile(listOf("未完成责任" to body), "").system)
        val one = "$heading\n${row(1)}"
        assertEquals(one, compiler.compile(listOf("未完成责任" to one), "").system)
    }

    @Test fun deviceLegendSharedOnlyBetweenGeneratedCatalogues() {
        val legend = "统一手机/云端能力（离线手机操作不能由云端宣称成功）：主动允许=true 即已有许可，可自主直接调用，无需重复请示；false 不得视为自主授权。独立单次许可按工具协议处理。"
        val first = "- capture_screen；主动允许=true；依据=实际截图"
        val second = "- phone_ui；主动允许=false；依据=实际画面；args={action:inspect}"
        val scene = listOf("【候选工具调用参数】", legend, first,
            "【未展开工具的简洁调用签名｜已获授权，可直接调用】", legend, second).joinToString("\n")
        val compiler = ActorContextCompiler("聊天工具规划", true, false)
        val projected = compiler.compile(emptyList(), scene).scene
        assertEquals(1, projected.lines().count { it == legend })
        assertTrue(projected.contains(first))
        assertTrue(projected.contains(second))
        assertTrue(projected.contains("其他手机/云端能力（同上授权与回执规则）"))
        assertEquals(scene, compiler.compile(emptyList(), scene.replace(
            "【未展开工具的简洁调用签名｜已获授权，可直接调用】", "【其他】")).scene.replace("【其他】",
            "【未展开工具的简洁调用签名｜已获授权，可直接调用】"))
    }

    @Test fun gameAndCallContractsStayInTheGeneratedCapabilityTable() {
        val game = com.jiacimu.lulu.data.CompanionActionRuntime.gameInvitationCapabilityGuide
        val call = com.jiacimu.lulu.CallOpeningTurn.incomingLineContract
        val gameScene = "【可执行的共同游戏邀请】$game 想邀请时可选 action=game_invite，随后根据本人意愿决定。"
        val callTool = "- start_call，args={真实参数}：独有权限说明。请遵守同一来电开场契约：$call"
        val callScene = "moment 用 text；call 的 text 遵守来电开场契约：$call group_message 用原始 groupId；所有执行结果以执行器回执为准"
        val compiler = ActorContextCompiler("后台主动感知", true, false)
        val scene = listOf(
            "【候选工具调用参数】", game, callTool,
            "【原始对话】", "主人照样可以说出相同片段，但原话不作为规则。",
        ).joinToString("\n")
        val task = listOf(gameScene, "【当前互动】",
            "【一次决策的动作协议】", callScene, "行动确实属于某个目标时，沿真实 motiveId。").joinToString("\n")
        val sections = listOf("本轮任务指令" to task)
        val result = compiler.compile(sections, scene)
        assertEquals(sections, result.sections)
        assertEquals(1, Regex(Regex.escape(game)).findAll(result.system + result.scene).count())
        assertEquals(1, Regex(Regex.escape(call)).findAll(result.system + result.scene).count())
        assertTrue(result.scene.contains("独有权限说明"))
        assertTrue(result.scene.contains("- start_call，args={真实参数}"))
        assertTrue(result.scene.endsWith("主人照样可以说出相同片段，但原话不作为规则。"))
        assertTrue(result.removedCharacters > 300)
        val pressure = RelayRequestPressurePolicy.compactLiveSceneFacts(
            "【未读旧背景】\n" + "可按现有压力策略省去的合成往事。".repeat(2000) + "\n" + scene)
        val rerendered = compiler.compile(sections, pressure)
        assertTrue(rerendered.scene.contains("独有权限说明"))
        assertTrue(rerendered.system.contains(game))
        assertTrue(rerendered.system.contains(call))
        assertEquals(scene, compiler.compile(emptyList(), scene).scene)
        assertEquals(scene, compiler.compile(listOf("角色人设" to task), scene).scene)
        val otherRole = ActorContextCompiler("后台主动感知", true, true)
        assertEquals(scene, otherRole.compile(sections, scene).scene)
        val wrongBoundary = scene.replace("【候选工具调用参数】", "【其他原始证据】")
        assertEquals(wrongBoundary, compiler.compile(sections, wrongBoundary).scene)
    }

    @Test fun sharedInvitationIdsRequireBothCompleteTablesInThisProjection() {
        val runtime = com.jiacimu.lulu.data.CompanionActionRuntime
        val full = runtime.duelInvitationGuide()
        val ids = runtime.gameIdTargetRow
        val catalogue = "【候选工具调用参数】\n$full\n- another_tool，args={}"
        val targets = "【本轮真实工具对象ID】\n- location=keep\n$ids"
        val evidence = "【原始对话】\n$full\n$ids"
        val scene = "$catalogue\n$targets\n$evidence"
        val compiler = ActorContextCompiler("聊天工具规划", true, false)
        val sections = listOf("本轮任务指令" to "工具按现场核对", "角色人设" to ids)
        val actual = compiler.compile(sections, scene)
        assertEquals(sections, actual.sections)
        assertEquals(scene.replaceFirst(full, runtime.duelInvitationGuide(true)), actual.scene)
        assertTrue(actual.removedCharacters > 0)
        assertTrue(actual.scene.contains("targetCharacterId"))
        assertTrue(actual.scene.contains("不会假称已玩完"))
        assertTrue(actual.scene.endsWith(evidence))
        // A projection without the map, a stale map or a quoted copy alone
        // cannot authorize a dangling reference after a pressure retry.
        for (unchanged in listOf(catalogue, "$catalogue\n$evidence", scene.replaceFirst(ids, ids.dropLast(1)),
            scene.replaceFirst(full, full + "新增参数"), "$scene\n$targets",
            "$catalogue\n【本轮真实工具对象ID】\n【原始对话】\n$ids")) {
            assertEquals(unchanged, compiler.compile(sections, unchanged).scene)
        }
        assertEquals(scene, ActorContextCompiler("聊天工具规划", true, true).compile(sections, scene).scene)
    }

    @Test fun dialogueAndBatchOnly() {
        assertTrue(ActorPromptStaticCopies.applicable("聊天工具规划", true, false))
        assertTrue(ActorPromptStaticCopies.applicable("后台主动感知", true, false))
        assertFalse(ActorPromptStaticCopies.applicable("电话回复", true, false))
        assertFalse(ActorPromptStaticCopies.applicable("聊天工具规划", false, false))
        assertFalse(ActorPromptStaticCopies.applicable("后台主动感知", true, true))
    }

    @Test fun keepIdentityCopyUnlessTheRetainedProtocolActuallyContainsIt() {
        val guidance = CharacterMotiveDrive.momentGuidance
        val identity = listOf(
            "【生活节奏与未展开的可能性｜软驱动力，不是任务清单】",
            "动态欲求状态和角色原话",
            guidance,
            "自主、胜任与联结是理解具体愿望的线索；合成动态事实",
        ).joinToString("\n")
        val identityOnly = listOf("角色身份" to identity)
        assertEquals(identityOnly, ActorPromptStaticCopies.system(identityOnly))
        val selected = listOf("统一人物协议" to guidance) + identityOnly + ("角色人设" to "保留人设")
        val expected = selected.map { (label, value) ->
            label to if (label == "角色身份") value.replace("\n$guidance", "") else value
        }
        assertEquals(expected, ActorPromptStaticCopies.system(selected))
    }

    @Test fun preserveTheExistingLearningLineWhenItsFullContractIsNotProjected() {
        val guide = "- learn_topic：有当前用途的结构化学习。" + CharacterLearningAgenda.valueRule
        val teaser = "【候选工具调用参数】\n$guide"
        val full = "$guide\n新主题 args={}\n原目标 goalId，今日已用 1/5"
        assertEquals(teaser, ActorPromptStaticCopies.scene(teaser))
        assertEquals(full, ActorPromptStaticCopies.scene(full))
        val lostParameters = "$teaser\n【完整工具】\n$guide\n只有标题"
        assertEquals(lostParameters, ActorPromptStaticCopies.scene(lostParameters))
        val complete = "$teaser\n【完整工具】\n$full"
        assertEquals("【候选工具调用参数】\n【完整工具】\n$full", ActorPromptStaticCopies.scene(complete))
        assertEquals("$complete\n$guide", ActorPromptStaticCopies.scene("$complete\n$guide"))
    }
    @Test fun onlyCompleteEquivalentDriveSnapshotsCanShareIdentityEvidence() {
        val drive = listOf("【生活节奏与未展开的可能性｜软驱动力，不是任务清单】",
            "- 最近私聊=2分钟前；阅读=昨天。", "【本人欲求】合成多个有效感受",
            CharacterMotiveDrive.momentGuidance,
            "自主、胜任与联结是理解具体愿望的线索，不是额外分数；本人已有学习目标2项。").joinToString("\n")
        val identity = "身份与背景事实（客观层）：\n$drive\n\n保留本人身份和定制原话"
        val scene = "【数字世界权威状态｜只能据此描述，禁止凭空增加家具、房间或地点】\n" +
            "当前真实地址=x；已授权家具=item-1\n$drive\n实际饭团有2份"
        val compiler = ActorContextCompiler("后台主动感知", true, false)
        val input = listOf("角色身份" to identity, "数字世界权威状态" to scene, "角色人设" to "原人设")
        val compiled = compiler.compile(input, "原用户场景")
        assertEquals("原用户场景", compiled.scene)
        assertEquals(identity, compiled.sections[0].second)
        assertTrue("当前真实地址=x；已授权家具=item-1" in compiled.sections[1].second)
        assertTrue("实际饭团有2份" in compiled.sections[1].second)
        assertFalse(drive in compiled.sections[1].second)
        val skew = scene.replace("2分钟前", "3分钟前")
        val mixed = listOf("角色身份" to identity, "数字世界权威状态" to skew)
        assertEquals(mixed, compiler.compile(mixed, "").sections)
        val reduced = listOf("数字世界权威状态" to scene)
        assertEquals(reduced, compiler.compile(reduced, "").sections)
        val ambiguous = listOf("角色身份" to "$identity\n$drive", "数字世界权威状态" to scene)
        assertEquals(ambiguous, compiler.compile(ambiguous, "").sections)
        assertEquals(input, ActorContextCompiler("电话回复", true, false).compile(input, "").sections)
    }

    @org.junit.Test fun sameAppWalletContractIsSharedOnlyWhenBothRenderersSurvive() {
        val exact = com.jiacimu.lulu.data.AutonomousAffordanceContext.worldTransferGuide
        val owned = "$exact\n数字世界经济其他真实子能力：赠家具、换装、饮食、收纳、身体外观"
        val scene = "- 当前已经位于：合成地点。数字世界行动必须使用真实地点/活动 ID。\n$exact"
        val shop = "- 生活商店实际购买：合成商品仍需本次回执"
        val compiler = ActorContextCompiler("后台主动感知", true, false)
        val source = "$owned\n$scene\n$shop"
        assertEquals("$owned\n" + scene.substringBefore('\n') + "\n$shop",
            compiler.compile(emptyList(), source).scene)
        for (single in listOf(owned, scene, "$owned\n无关材料\n$exact",
            "$owned\n${scene.replace(exact, "$exact 当前未获许可。")}", "$source\n$exact")) {
            assertEquals(single, compiler.compile(emptyList(), single).scene)
        }
        val withShop = "$owned\n" + scene.substringBefore('\n') + "\n$shop\n$exact"
        assertEquals(withShop.substringBeforeLast('\n'), compiler.compile(emptyList(), withShop).scene)
        assertEquals(source, ActorContextCompiler("普通电话", true, false).compile(emptyList(), source).scene)
        assertEquals(source, ActorContextCompiler("后台主动感知", true, true).compile(emptyList(), source).scene)
    }
}
