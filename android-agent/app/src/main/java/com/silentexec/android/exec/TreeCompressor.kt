package com.silentexec.android.exec

import java.util.Locale

/** Shared limits for indexed planning and dispatch. An incomplete scan cannot prove uniqueness. */
internal object IndexedTreeLimits {
    const val MAX_DEPTH = 40
    const val MAX_NODES = 2000
    const val MAX_FOLD_DEPTH = 4

    fun foldDepthAt(absoluteDepth: Int): Int =
        (MAX_DEPTH - absoluteDepth).coerceIn(0, MAX_FOLD_DEPTH)

    class Budget {
        private var visited = 0
        var incomplete = false
            private set

        fun visit(depth: Int): Boolean {
            if (incomplete || depth !in 0..MAX_DEPTH || ++visited > MAX_NODES) {
                incomplete = true
                return false
            }
            return true
        }
    }
}

/**
 * Platform-independent snapshot of a UI node for pure-JVM compression and testing.
 */
data class UiNodeSnapshot(
    val id: Int,
    val parentId: Int = -1,
    val className: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val resourceId: String = "",
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val isVisible: Boolean = true,
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val isCheckable: Boolean = false,
    val canScrollForward: Boolean = false,
    val canScrollBackward: Boolean = false
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val shortClass: String get() = className.substringAfterLast('.').ifBlank { "View" }
    val isActionable: Boolean get() = isClickable || isEditable || isScrollable || isCheckable
}

data class CompressedUiElement(
    val index: Int,
    val className: String,
    val label: String,
    val centerX: Int,
    val centerY: Int,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isCheckable: Boolean,
    val canScrollForward: Boolean,
    val canScrollBackward: Boolean,
    val resourceId: String = "",
    internal val hasStructuralSearchCue: Boolean = false
) {
    fun formatLine(): String {
        val flags = buildList {
            if (isEditable) add("editable")
            if (isClickable) add("clickable")
            if (isCheckable) add("checkable")
            if (isScrollable) add("scrollable")
            if (isScrollable && canScrollForward) add("more-below")
            if (isScrollable && canScrollBackward) add("more-above")
        }.joinToString(" ")
        val quotedLabel = if (label.isNotBlank()) " \"${label.replace("\"", "'").take(64)}\"" else ""
        val flagsPart = if (flags.isNotBlank()) " $flags" else ""
        return "[$index] $className$quotedLabel$flagsPart ($centerX,$centerY)"
    }

    /**
     * Ultra-compact token-budget representation for on-device Agent prompts:
     * e.g. `1:Search(btn)` or `2:Message(input)` with coordinates stored internally in Kotlin.
     */
    fun formatUltraCompact(): String {
        val role = when {
            isEditable -> "input"
            isCheckable -> "chk"
            isScrollable && !isClickable -> "scroll"
            className.contains("Tab", ignoreCase = true) -> "tab"
            isClickable -> "btn"
            else -> "txt"
        }
        val cleanLabel = label
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(32)
            .ifBlank {
                resourceId.substringAfterLast('/').take(16).ifBlank { "item" }
            }
        // A long text label can hide a real Search description/resource in the
        // 32-char prompt budget. Keep a fixed semantic cue, not a guessed target.
        val promptLabel = if ((isClickable || isEditable) &&
            hasStructuralSearchCue &&
            !TreeCompressor.isStructuralSearch(cleanLabel, "")
        ) {
            "Search: $cleanLabel".take(32)
        } else cleanLabel
        return "$index:$promptLabel($role)"
    }
}

data class CompactScreenSnapshot(
    val promptText: String,
    val nodeMap: Map<Int, CompressedUiElement>
)

/**
 * Compresses raw accessibility node trees into a token-efficient, 1-line-per-element
 * indexed representation (inspired by OpenPhoneUse MIT).
 */
object TreeCompressor {

    const val MAX_ELEMENTS = 22
    const val MAX_AGENT_ELEMENTS = 40

    fun compressForAgent(
        nodes: List<UiNodeSnapshot>,
        goal: String = "",
        viewportHeight: Int = 2400
    ): CompactScreenSnapshot {
        val keywords = goal.split(Regex("\\s+")).filter { it.length >= 2 }
        val elements = compress(nodes, keywords, viewportHeight, MAX_AGENT_ELEMENTS)
        return compressElementsForAgent(elements)
    }

    fun compressElementsForAgent(elements: List<CompressedUiElement>): CompactScreenSnapshot {
        val capped = elements.take(MAX_AGENT_ELEMENTS).mapIndexed { idx, el ->
            el.copy(index = idx + 1)
        }
        val nodeMap = capped.associateBy { it.index }
        val promptText = capped.joinToString(" ") { it.formatUltraCompact() }
        return CompactScreenSnapshot(promptText = promptText, nodeMap = nodeMap)
    }

    fun compress(
        nodes: List<UiNodeSnapshot>,
        goalKeywords: List<String> = emptyList(),
        viewportHeight: Int = 2400,
        maxElements: Int = MAX_ELEMENTS
    ): List<CompressedUiElement> {
        if (nodes.isEmpty()) return emptyList()

        val nodeById = nodes.associateBy { it.id }
        val visibleNodes = nodes.filter { it.isVisible && it.width > 0 && it.height > 0 }
        if (visibleNodes.isEmpty()) return emptyList()

        // Fold non-clickable child TextView labels into their nearest clickable/actionable parent container
        val foldedLabels = HashMap<Int, LinkedHashSet<String>>()
        val consumedChildIds = HashSet<Int>()
        val foldedSearchEvidence = HashSet<Int>()

        for (node in visibleNodes) {
            val label = bestLabel(node)
            if (!node.isActionable && label.isNotBlank() && node.parentId != -1) {
                var ancestorId = node.parentId
                var depth = 0
                while (ancestorId != -1 && depth < IndexedTreeLimits.MAX_FOLD_DEPTH) {
                    val ancestor = nodeById[ancestorId] ?: break
                    if (ancestor.isVisible && (ancestor.isClickable || ancestor.isEditable || ancestor.isCheckable)) {
                        foldedLabels.getOrPut(ancestor.id) { LinkedHashSet() }.add(label)
                        if (isStructuralSearch(node.text, "") || isStructuralSearch(node.contentDescription, "")) {
                            foldedSearchEvidence.add(ancestor.id)
                        }
                        consumedChildIds.add(node.id)
                        break
                    }
                    ancestorId = ancestor.parentId
                    depth++
                }
            }
        }

        val keywordsLower = goalKeywords
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.length >= 2 }

        val dedupKeys = HashSet<String>()
        val scoredCandidates = mutableListOf<Pair<Int, CompressedUiElement>>()

        for (node in visibleNodes) {
            if (node.id in consumedChildIds) continue

            val ownLabel = bestLabel(node)
            val childLabels = foldedLabels[node.id].orEmpty()
            val combinedLabel = combineLabels(ownLabel, childLabels)

            if (!node.isActionable && combinedLabel.isBlank()) continue

            val dedupKey = "${combinedLabel.lowercase(Locale.ROOT)}|${node.centerX / 12}|${node.centerY / 12}|${node.isClickable}|${node.isEditable}"
            if (!dedupKeys.add(dedupKey)) continue

            // Keep raw evidence separate from combined labels: a literal result
            // title ending in "(Search)" is not an accessibility description.
            val searchCue = (node.isClickable || node.isEditable) &&
                (isStructuralSearch(node.text, node.resourceId) ||
                    isStructuralSearch(node.contentDescription, "") || node.id in foldedSearchEvidence)
            val score = scoreNode(node, combinedLabel, keywordsLower, viewportHeight, searchCue)
            scoredCandidates.add(
                score to CompressedUiElement(
                    index = 0,
                    className = node.shortClass,
                    label = combinedLabel,
                    centerX = node.centerX,
                    centerY = node.centerY,
                    isClickable = node.isClickable,
                    isEditable = node.isEditable,
                    isScrollable = node.isScrollable,
                    isCheckable = node.isCheckable,
                    canScrollForward = node.canScrollForward,
                    canScrollBackward = node.canScrollBackward,
                    resourceId = node.resourceId,
                    hasStructuralSearchCue = searchCue
                )
            )
        }

        return scoredCandidates
            .sortedByDescending { it.first }
            .take(maxElements.coerceAtLeast(1))
            .mapIndexed { idx, (_, el) -> el.copy(index = idx + 1) }
    }

    fun compressLines(
        nodes: List<UiNodeSnapshot>,
        goal: String = "",
        viewportHeight: Int = 2400,
        maxElements: Int = MAX_ELEMENTS
    ): List<String> {
        val keywords = goal.split(Regex("\\s+")).filter { it.length >= 2 }
        return compress(nodes, keywords, viewportHeight, maxElements).map { it.formatLine() }
    }

    fun fromUiElements(
        elements: List<UiElementInfo>,
        goal: String = "",
        viewportHeight: Int = 2400
    ): List<String> {
        val snapshots = elements.mapIndexed { idx, el ->
            UiNodeSnapshot(
                id = idx + 1,
                parentId = -1,
                className = el.className,
                text = el.text,
                contentDescription = el.contentDescription,
                resourceId = el.resourceId,
                left = el.bounds.left,
                top = el.bounds.top,
                right = el.bounds.right,
                bottom = el.bounds.bottom,
                isVisible = true,
                isClickable = el.isClickable,
                isEditable = el.isEditable,
                isScrollable = el.isScrollable
            )
        }
        return compressLines(snapshots, goal, viewportHeight)
    }

    private fun bestLabel(node: UiNodeSnapshot): String = ownLabel(node.text, node.contentDescription)

    internal fun combineLabels(own: String, children: Iterable<String>): String = buildList {
        if (own.isNotBlank()) add(own)
        for (child in children) {
            if (child.isNotBlank() && child != own && none { it.equals(child, ignoreCase = true) }) add(child)
        }
    }.joinToString(" | ")

    internal fun ownLabel(text: String, description: String): String {
        val t = text.trim()
        val d = description.trim()
        return when {
            t.isNotBlank() && d.isNotBlank() && !t.equals(d, ignoreCase = true) -> "$t ($d)"
            t.isNotBlank() -> t
            d.isNotBlank() -> d
            else -> ""
        }
    }

    // Exact generic control names, not substring matches against result titles.
    // The cue is for planning only; dispatch still uses the original node identity.
    private val searchLabels = setOf(
        "search", "search button", "search icon", "search box", "search field", "search input",
        "بحث", "البحث", "ابحث", "زر البحث", "أيقونة البحث", "مربع البحث", "حقل البحث"
    )
    private val searchResourceNames = setOf(
        "search", "search_button", "search_icon", "search_view", "search_bar",
        "search_box", "search_field", "search_input", "search_edit_text", "search_src_text"
    )
    private val camelBoundary = Regex("([a-z0-9])([A-Z])")

    internal fun isStructuralSearch(label: String, resourceId: String): Boolean {
        val normalizedResource = camelBoundary.replace(resourceId.substringAfterLast('/')) {
            "${it.groupValues[1]}_${it.groupValues[2]}"
        }.lowercase(Locale.ROOT)
        if (normalizedResource in searchResourceNames) return true
        return label.trim().lowercase(Locale.ROOT) in searchLabels
    }

    private fun scoreNode(
        node: UiNodeSnapshot,
        label: String,
        keywordsLower: List<String>,
        viewportHeight: Int,
        searchCue: Boolean
    ): Int {
        var score = 0
        if (node.isEditable || node.shortClass.contains("EditText", ignoreCase = true)) {
            score += 120
        }
        if (node.isClickable) score += 60
        if (node.isCheckable) score += 50
        if (node.isScrollable) score += 30
        if (label.isNotBlank()) score += 25

        val lowerLabel = label.lowercase(Locale.ROOT)
        if (searchCue) {
            score += 160
        }
        for (kw in keywordsLower) {
            if (lowerLabel.contains(kw)) {
                score += 80
            }
        }

        // Prefer center-viewport items over extreme edges
        if (viewportHeight > 0) {
            val distFromCenter = kotlin.math.abs(node.centerY - viewportHeight / 2).toFloat() / (viewportHeight / 2f)
            score += ((1f - distFromCenter.coerceIn(0f, 1f)) * 20f).toInt()
        }
        return score
    }
}
