package com.jiacimu.lulu.ai

import com.jiacimu.lulu.data.CharacterThoughtActionHandoff

/**
 * Request-local projection, shared by the normal actor wire and pressure fallback.
 * The stores, recall decisions, permissions and conversation are not mutated.
 * Only proven duplicate application-authored protocol text may be coalesced;
 * user persona, world books, current dialogue and factual evidence are untouched.
 */
internal class ActorContextCompiler(
    source: String,
    fullActorDecision: Boolean,
    resident: Boolean,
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
        val projected = if (coalesce) ActorPromptStaticCopies.system(sections) else sections
        val sceneProjection = if (coalesce) compileScene(projected, scene) else scene
        return Projection(projected, sceneProjection,
            sections.sumOf { it.second.length } + scene.length -
                projected.sumOf { it.second.length } - sceneProjection.length)
    }

    /** Re-evaluate after pressure reduction: never reference a removed rule. */
    private fun compileScene(sections: List<Pair<String, String>>, facts: String): String {
        val input = shareAttemptRows(sections, ActorPromptStaticCopies.scene(facts))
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
