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
        val input = ActorPromptStaticCopies.scene(facts)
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
}
