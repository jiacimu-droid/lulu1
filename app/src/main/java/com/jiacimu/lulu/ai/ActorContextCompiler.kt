package com.jiacimu.lulu.ai

import com.jiacimu.lulu.CallOpeningTurn
import com.jiacimu.lulu.data.AutonomousAffordanceContext
import com.jiacimu.lulu.data.CompanionActionRuntime
import com.jiacimu.lulu.data.CharacterMotiveDrive
import com.jiacimu.lulu.data.CharacterThoughtActionHandoff

/**
 * Request-local projection, shared by the normal actor wire and pressure fallback.
 * The stores, recall decisions, permissions and conversation are not mutated.
 * Only proven duplicates from application-owned formatting may be coalesced;
 * user persona, world books, current dialogue and factual evidence are untouched.
 */
internal class ActorContextCompiler(
    source: String,
    fullActorDecision: Boolean,
    resident: Boolean,
    private val verifiedPeerCopies: List<com.jiacimu.lulu.data.PeerMailWireCopies.Copy> = emptyList(),
) {
    private val coalesce = ActorPromptStaticCopies.applicable(source, fullActorDecision, resident)

    internal data class Projection(
        val sections: List<Pair<String, String>>,
        val scene: String,
        val removedCharacters: Int,
    ) {
        val system: String get() = sections.map { it.second }
            .filter(String::isNotBlank).joinToString("\n\n")
    }

    fun compile(sections: List<Pair<String, String>>, scene: String): Projection {
        val projected = if (coalesce) shareResponsibilityColumns(
            ActorPromptStaticCopies.system(shareIdenticalRoleDriveSnapshot(sections))
        ) else sections
        val sceneProjection = if (coalesce) com.jiacimu.lulu.data.PeerMailWireCopies.fold(
            projected, compileScene(projected, scene), verifiedPeerCopies,
        ) else scene
        return Projection(projected, sceneProjection,
            sections.sumOf { it.second.length } + scene.length -
                projected.sumOf { it.second.length } - sceneProjection.length)
    }

    /**
     * Full world details and the same actor's generated identity can carry an
     * identical drive snapshot. Match both complete, renderer-framed blocks
     * before the static guidance projection, not individual similar sentences.
     * If the snapshots differ, the identity is absent, or framing changed,
     * retain the original text. This runs again after pressure compaction.
     */
    private fun shareIdenticalRoleDriveSnapshot(
        sections: List<Pair<String, String>>,
    ): List<Pair<String, String>> {
        val identity = sections.singleOrNull { it.first == "角色身份" }?.second ?: return sections
        val world = sections.singleOrNull { it.first == "数字世界权威状态" }?.second ?: return sections
        if (!identity.startsWith("身份与背景事实（客观层）：\n") ||
            !world.startsWith("【数字世界权威状态｜只能据此描述，禁止凭空增加家具、房间或地点】\n"))
            return sections
        val heading = "【生活节奏与未展开的可能性｜软驱动力，不是任务清单】"
        val finalLine = "自主、胜任与联结是理解具体愿望的线索，不是额外分数；"
        fun range(lines: List<String>): IntRange? {
            val start = lines.indices.filter { lines[it] == heading }.singleOrNull() ?: return null
            val end = lines.indices.filter { it > start && lines[it].startsWith(finalLine) }
                .singleOrNull() ?: return null
            if (lines.subList(start, end + 1).count { it == CharacterMotiveDrive.momentGuidance } != 1) return null
            return start..end
        }
        val identityLines = identity.lines()
        val worldLines = world.lines()
        val canonical = range(identityLines) ?: return sections
        val duplicate = range(worldLines) ?: return sections
        if (identityLines.slice(canonical) != worldLines.slice(duplicate)) return sections
        return sections.map { (name, body) ->
            name to if (name == "数字世界权威状态")
                worldLines.filterIndexed { index, _ -> index !in duplicate }.joinToString("\n")
            else body
        }
    }

    /**
     * Keep all task IDs, conditions, revisions, timestamps and evidence. Only
     * lift identical renderer-owned columns into a section-local legend.
     * Mixed or unfamiliar layouts keep their full rows; no task selection,
     * lifecycle, verification or store is involved.
     */
    private fun shareResponsibilityColumns(sections: List<Pair<String, String>>): List<Pair<String, String>> =
        sections.map { (label, body) ->
            label to if (label == "未完成责任") compactResponsibilityColumns(body) else body
        }

    private fun compactResponsibilityColumns(body: String): String {
        val lines = body.lines()
        val heading = lines.indexOf("以下是当前全部未完成责任，直接来自任务 Store，不依赖语义召回或生活记录条目数量：")
        if (heading < 0) return body
        val rowPattern = Regex("""^- taskId=[^；]+；revision=\d+；status=[^；]+；目标=.+$""")
        val rows = (heading + 1 until lines.size).takeWhile { rowPattern.matches(lines[it]) }
        if (rows.size < 2) return body
        // If another task appears outside the contiguous authoritative rows,
        // the meaning of a shared legend could be ambiguous. Leave it alone.
        if (lines.indices.any { it !in rows && lines[it].startsWith("- taskId=") }) return body
        val shared = listOf(
            "；status=WaitingForFeedback；目标=" to ("；目标=" to "status=WaitingForFeedback"),
            "；核验方式=outcome；当次结果目标=未立；最近结果=" to
                ("；最近结果=" to "核验方式=outcome；当次结果目标=未立"),
        ).filter { (literal, _) ->
            rows.all { index -> lines[index].indexOf(literal) >= 0 &&
                lines[index].indexOf(literal) == lines[index].lastIndexOf(literal) }
        }
        if (shared.isEmpty()) return body
        val legend = "以下连续责任行共同字段（每行均适用）：" +
            shared.joinToString("；") { it.second.second } + "。其他字段仍以各行为准。"
        val projected = lines.flatMapIndexed { index, line ->
            when {
                index == heading -> listOf(line, legend)
                index in rows -> listOf(shared.fold(line) { value, (literal, replacement) ->
                    value.replace(literal, replacement.first)
                })
                else -> listOf(line)
            }
        }.joinToString("\n")
        return if (projected.length < body.length) projected else body
    }

    /** The selected and compact device catalogues use the same authorization
     * legend. Share its text, not any device row or parameter. */
    private fun shareDeviceLegend(facts: String): String {
        val legend = "统一手机/云端能力（离线手机操作不能由云端宣称成功）：主动允许=true 即已有许可，可自主直接调用，无需重复请示；false 不得视为自主授权。独立单次许可按工具协议处理。"
        val lines = facts.lines()
        val copies = lines.indices.filter { lines[it] == legend }
        if (copies.size != 2) return facts
        val (first, second) = copies
        val detailed = lines.take(first).indexOfLast { it == "【候选工具调用参数】" || it == "【本轮真实工具对象ID】" }
        val compact = lines.take(second).indexOfLast { it == "【未展开工具的简洁调用签名｜已获授权，可直接调用】" }
        if (detailed < 0 || compact <= first ||
            copies.any { index -> lines.getOrNull(index + 1)?.let {
                it.startsWith("- ") && it.contains("；主动允许=") && it.contains("；依据=")
            } != true }) return facts
        return lines.mapIndexed { index, line ->
            if (index == second) "其他手机/云端能力（同上授权与回执规则）：" else line
        }.joinToString("\n")
    }

    /** The wallet catalogue and the scene affordances can print the same
     * app-owned transfer contract. Keep the complete copy alongside the
     * catalogue's other economy actions, never coalesce unrelated evidence.
     */
    private fun shareWorldTransferContract(facts: String): String {
        val lines = facts.lines()
        val guide = AutonomousAffordanceContext.worldTransferGuide
        val copies = lines.indices.filter { lines[it] == guide }
        if (copies.size != 2) return facts
        val (catalogue, scene) = copies
        if (lines.getOrNull(catalogue + 1)?.startsWith("数字世界经济其他真实子能力：") != true ||
            lines.take(scene).lastOrNull { it.isNotBlank() }?.let { prior ->
                prior.startsWith("- 当前已经位于：") ||
                    prior.startsWith("- 生活商店实际购买：")
            } != true
        ) return facts
        return lines.filterIndexed { index, _ -> index != scene }.joinToString("\n")
    }

    /**
     * The same two authored contracts can appear in the separate tool scene
     * and the system task instructions. Keep the latter intact, and only
     * shorten a catalogue row when its exact rule survives that same wire
     * projection. User messages, profile, world-book and evidence are not
     * considered as an alternative source.
     */
    private fun shareGameAndCallGuides(sections: List<Pair<String, String>>, facts: String): String {
        val task = sections.singleOrNull { it.first == "本轮任务指令" }?.second?.lines() ?: return facts
        val lines = facts.lines()
        val catalogue = lines.indices.filter { lines[it] == "【候选工具调用参数】" }
            .singleOrNull() ?: return facts
        val end = (catalogue + 1 until lines.size).firstOrNull { lines[it].startsWith("【") }
            ?: lines.size
        val output = lines.toMutableList()
        val game = CompanionActionRuntime.gameInvitationCapabilityGuide
        val gameScenePrefix = "【可执行的共同游戏邀请】" + game + " 想邀请时可选 action=game_invite，"
        val gameIntro = task.indices.filter {
            task[it].startsWith(gameScenePrefix) && task.getOrNull(it + 1) == "【当前互动】"
        }.singleOrNull()
        val gameRow = (catalogue + 1 until end).filter { lines[it] == game }.singleOrNull()
        if (gameIntro != null && gameRow != null) {
            output[gameRow] = "- send_game_invite：调用参数、有效 gameId 和送达回执见本轮任务指令的【可执行的共同游戏邀请】。"
        }
        // Normal and pressure-reduced requests must each carry the full map.
        // Match both authored rows within adjacent generated tables. Quoted
        // IDs in a chat, persona or earlier tool receipt never count.
        if (lines.getOrNull(end) == "【本轮真实工具对象ID】" &&
            lines.count { it == "【本轮真实工具对象ID】" } == 1) {
            val targetEnd = (end + 1 until lines.size).firstOrNull { lines[it].startsWith("【") } ?: lines.size
            val ids = CompanionActionRuntime.gameIdTargetRow
            val duel = CompanionActionRuntime.duelInvitationGuide()
            if ((end + 1 until targetEnd).count { lines[it] == ids } == 1) {
                (catalogue + 1 until end).singleOrNull { lines[it] == duel }?.let {
                    output[it] = CompanionActionRuntime.duelInvitationGuide(shareTargetRow = true)
                }
            }
        }
        val call = CallOpeningTurn.incomingLineContract
        val toolContract = "请遵守同一来电开场契约：$call"
        val duplicate = "call 的 text 遵守来电开场契约：$call"
        val actionProtocol = task.indices.filter { task[it] == "【一次决策的动作协议】" }.singleOrNull()
        val actionNotes = actionProtocol?.let { from ->
            (from + 1 until task.size).filter { index ->
                val line = task[index]
                (line.startsWith("moment 用 text；") || line.startsWith("私聊只发图用 action=sticker(stickerId)")) &&
                    line.indexOf(duplicate) >= 0 && line.indexOf(duplicate) == line.lastIndexOf(duplicate) &&
                    line.contains("以执行器回执为准") &&
                    task.getOrNull(index + 1)?.startsWith("行动确实属于某个目标时，") == true
            }.singleOrNull()
        }
        val callRow = (catalogue + 1 until end).filter {
            lines[it].startsWith("- start_call，args=") && lines[it].endsWith(toolContract)
        }.singleOrNull()
        if (actionNotes != null && callRow != null) {
            output[callRow] = lines[callRow].removeSuffix(toolContract) + "来电开场契约见本轮任务指令。"
        }
        return output.joinToString("\n")
    }

    /** Re-evaluate after pressure reduction: never reference a removed rule. */
    private fun compileScene(sections: List<Pair<String, String>>, facts: String): String {
        val input = shareAttemptRows(sections,
            shareWorldTransferContract(shareDeviceLegend(ActorPromptStaticCopies.scene(shareGameAndCallGuides(sections, facts)))))
        val guidance = CharacterThoughtActionHandoff.runtimeGuidance
        val protocol = sections.singleOrNull { it.first == "统一人物协议" }?.second ?: return input
        if (protocol.lineSequence().count { it == guidance } != 1) return input
        val lines = input.lines()
        val candidates = lines.indices.filter { index ->
            lines[index] == guidance &&
                lines.getOrNull(index - 1)?.startsWith("若真想推进，选择本轮action/steps或真实未来安排，并关联准确ID；") == true &&
                lines.getOrNull(index + 1)?.startsWith("想稍后做时，在本轮steps选择tool=plan_personal_activity，args=") == true
        }
        if (candidates.size != 1) return input
        val at = candidates.single()
        return lines.filterIndexed { index, _ -> index != at }.joinToString("\n")
    }

    /**
     * A method review is a different purpose from ordinary recall, but not a
     * different execution event. Keep the review's real actionEvidenceId and
     * its method-writing protocol; refer to the exact same complete rendered
     * row only when it actually survives the current system projection.
     * Recomputed for fallback, with no changes to selection or evidence audit.
     */
    private fun shareAttemptRows(sections: List<Pair<String, String>>, facts: String): String {
        val rowPattern = Regex("""^- actionEvidenceId=(\S+) at=(\S+) revision=(\d+)；.+$""")
        val canonical = sections.filter { it.first == "近期工具尝试" }
            .flatMap { it.second.lines() }.filter { rowPattern.matches(it) }.toSet()
        if (canonical.isEmpty()) return facts
        var review = false
        return facts.lines().joinToString("\n") { line ->
            if (line.startsWith("【亲手试过的办法】对做法本身的体会可写入 JSON 的 toolMethods=")) {
                review = true
                line
            } else {
                val match = rowPattern.matchEntire(line)
                if (match == null) review = false
                if (!review || match == null || line !in canonical) line
                else {
                    val ref = "- actionEvidenceId=${match.groupValues[1]} revision=${match.groupValues[3]}；同一原回执见近期工具尝试"
                    if (ref.length < line.length) ref else line
                }
            }
        }
    }
}
