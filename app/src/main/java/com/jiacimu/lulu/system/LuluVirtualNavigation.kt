package com.jiacimu.lulu.system

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** A role can choose a short sequence of visible navigation labels. Each step
 * is independently resolved on the current screen and must show an effect. */
internal object LuluVirtualNavigation {
    const val ACTION = "navigate"
    const val LABELS = "navigationLabels"
    private const val MAX_STEPS = 4

    fun label(text: String?): String =
        text.orEmpty().replace(Regex("[\\u200B\\u200E\\u200F\\uFEFF]"), "").trim()

    fun labels(args: JSONObject): List<String>? {
        val list = args.optJSONArray(LABELS) ?: return null
        if (list.length() !in 1..MAX_STEPS) return null
        return (0 until list.length()).map { index ->
            val value = list.opt(index) as? String ?: return null
            label(value).takeIf { it.length in 1..90 && !it.contains('\n') && !it.contains('\r') }
                ?: return null
        }
    }

    const val PAGE_KEYS = "navigationPageKeys"
    private val pagePattern = Regex("[0-9a-f]{24}")

    fun validPageKey(key: String): Boolean = pagePattern.matches(key)

    /** PhoneGo selected-tab identity, adapted to a strict local structural key.
     * No display/window IDs, screen coordinates, typed drafts or raw private
     * labels are stored in the key. Dynamic layouts fail closed, not fuzzy-click. */
    fun pageKey(packageName: String, elements: JSONArray?): String {
        if (packageName.isBlank() || elements == null) return ""
        val anchors = (0 until elements.length()).mapNotNull { index ->
            val n = elements.optJSONObject(index) ?: return@mapNotNull null
            if (n.optBoolean("editable") || n.optBoolean("scrollable") || n.optBoolean("checkable"))
                return@mapNotNull null
            val name = label(n.optString("name"))
            val rid = n.optString("resourceId")
            if ((!n.optBoolean("clickable") && !n.optBoolean("selected")) ||
                (name.isBlank() && rid.isBlank()) || name.length > 60) return@mapNotNull null
            val y = n.optInt("y", -1)
            val chrome = y in 0..240 || y in 760..1000 || n.optBoolean("selected")
            chrome to listOf(name, rid, n.optString("role"),
                n.optBoolean("selected").toString()).joinToString("|")
        }
        val chrome = anchors.filter { it.first }.map { it.second }.distinct().sorted()
        val all = anchors.map { it.second }.distinct().sorted()
        // Include body controls too: two detail screens can have identical
        // headers/tab bars. Conservatively miss rather than conflate them.
        if (all.size < 2) return ""
        return LuluVirtualUiPolicy.fingerprint(listOf(packageName, "chrome") + chrome + listOf("body") + all)
    }

    /** Passively compile safe, explicitly chosen semantic clicks during normal
     * exploration. The label must have been unique on the actual old screen.
     * No generic coordinate taps, text input, toggles or outbound actions. */
    fun learnableLabel(elements: JSONArray?, ref: String): String? {
        if (elements == null || ref.isBlank()) return null
        val nodes = (0 until elements.length()).mapNotNull(elements::optJSONObject)
        val node = nodes.singleOrNull { it.optString("ref") == ref } ?: return null
        val name = label(node.optString("name"))
        if (name.length !in 1..60 || name.contains('\n') || name.contains('\r') ||
            !node.optBoolean("clickable") || node.optBoolean("editable") ||
            node.optBoolean("checkable") || node.optBoolean("scrollable") ||
            nodes.count { label(it.optString("name")) == name } != 1 ||
            !LuluVirtualUiPolicy.mayClick(name, node.optString("resourceId"), "") ||
            LuluMikaClickFallback.mayBeOutward(name, node.optString("resourceId"))) return null
        return name
    }

    fun expectedPages(args: JSONObject, labelCount: Int): List<String>? {
        if (labelCount !in 1..MAX_STEPS) return null
        val array = args.optJSONArray(PAGE_KEYS) ?: return null
        if (array.length() != labelCount + 1) return null
        return (0 until array.length()).map { i ->
            val key = array.opt(i) as? String ?: return null
            key.takeIf(::validPageKey) ?: return null
        }
    }

    data class Edge(val from: String, val to: String, val label: String, val evidenceId: String,
        val verified: Boolean)
    data class Route(val labels: List<String>, val pages: List<String>, val evidenceIds: List<String>)

    /** Newest observation of each directed label wins; a failed/changed
     * transition shadows an older success. Compose relative routes by BFS,
     * never assume a cold-start path can run from an arbitrary screen. */
    fun routes(current: String, newestFirst: List<Edge>): List<Route> {
        if (!validPageKey(current)) return emptyList()
        val graph = newestFirst.filter { validPageKey(it.from) && it.label.isNotBlank() }
            .distinctBy { it.from to it.label }
            .filter { it.verified && validPageKey(it.to) && it.from != it.to }
            .groupBy { it.from }
        val queue = java.util.ArrayDeque<Route>()
        queue.add(Route(emptyList(), listOf(current), emptyList()))
        val best = linkedMapOf<String, Route>()
        while (queue.isNotEmpty() && best.size < 16) {
            val path = queue.removeFirst()
            if (path.labels.size >= MAX_STEPS) continue
            for (edge in graph[path.pages.last()].orEmpty()) {
                if (edge.to in path.pages || edge.to in best) continue
                val next = Route(path.labels + edge.label, path.pages + edge.to,
                    (path.evidenceIds + edge.evidenceId).distinct())
                best[edge.to] = next
                queue.add(next)
                if (best.size >= 16) break
            }
        }
        return best.values.sortedByDescending { it.labels.size }.take(4)
    }

    enum class Resolution(val code: String) {
        UNIQUE(""), MISSING("navigation_label_not_found"), AMBIGUOUS("navigation_label_ambiguous")
    }

    fun resolution(physicalTargets: Int): Resolution = when (physicalTargets) {
        0 -> Resolution.MISSING
        1 -> Resolution.UNIQUE
        else -> Resolution.AMBIGUOUS
    }

    fun allowsTouchFallback(
        nodeRejectedOrUnavailable: Boolean, sameTarget: Boolean, navigationOnly: Boolean,
    ): Boolean = nodeRejectedOrUnavailable && sameTarget && navigationOnly

    suspend fun run(
        labels: List<String>,
        pauseReason: suspend () -> String?,
        click: suspend (String) -> JSONObject,
        changed: suspend (JSONObject) -> Boolean,
        pageKey: suspend () -> String = { "" },
        expectedPages: List<String>? = null,
    ): JSONObject {
        val steps = JSONArray()
        fun result(completed: Boolean, error: String = "") = JSONObject()
            .put("navigationAttempted", true).put("navigationCompleted", completed)
            .put("navigationSteps", steps).put("navigationError", error)
        if (expectedPages != null && expectedPages.size != labels.size + 1)
            return result(false, "navigation_page_guard_invalid")
        for ((index, label) in labels.withIndex()) {
            pauseReason()?.let { return result(false, it) }
            val before = pageKey()
            val step = JSONObject().put("label", label).put("fromPage", before)
            steps.put(step)
            if (expectedPages != null && before != expectedPages[index])
                return result(false, "navigation_source_page_changed")
            pauseReason()?.let { return result(false, it) }
            val receipt = try {
                click(label)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return result(false, "navigation_device_error")
            }
            step
                .put("method", receipt.optString("actionMethod"))
                .put("accepted", receipt.optBoolean("accepted"))
            if (!receipt.optBoolean("accepted")) {
                return result(false, receipt.optString("errorCode").ifBlank { "navigation_click_rejected" })
            }
            val changedPage = changed(receipt)
            step.put("uiChanged", changedPage)
            if (!changedPage) return result(false, "navigation_change_unverified")
            pauseReason()?.let { return result(false, it) }
            val after = pageKey()
            step.put("toPage", after)
            if (expectedPages != null && after != expectedPages[index + 1])
                return result(false, "navigation_destination_page_changed")
        }
        return result(true)
    }
}
