package com.jiacimu.lulu.data

/**
 * Documentation density, not capability or execution policy.
 * Every authorized name keeps a callable index; only the multi-operation
 * manuals selected by Decision are expanded in the existing catalogue.
 * No state, extra model call, or new permission gate lives here.
 */
internal object ToolManualProjection {
    val heavy = setOf(
        "digital_world_action", "background_phone", "manage_self_todo",
        "gig_work", "read_self_preface", "evolve_behavior_policy",
        "self_workshop", "phone_ui", "write_phone_memo", "image_search",
    )

    data class Selection(val granted: Set<String>, val detailed: Set<String>) {
        val unexpanded: Set<String> get() = granted - detailed
    }

    fun select(granted: Set<String>, routed: Set<String>?): Selection =
        Selection(granted, routed?.intersect(granted) ?: granted)

    // A simple foreground click/back/scroll is not a reason to load the
    // independent-display shopping, health, and social-operation manual.
    fun needsPhoneManual(detailed: Set<String>): Boolean =
        detailed.any { it == "background_phone" || it == "phone_ui" }

    fun compactIndex(unexpanded: Set<String>, signature: (String) -> String?): String {
        val rows = unexpanded.sorted().mapNotNull(signature)
        if (rows.isEmpty()) return ""
        return rows.joinToString("\n", "【未展开工具的简洁调用签名｜已获授权，可直接调用】\n")
    }
}
