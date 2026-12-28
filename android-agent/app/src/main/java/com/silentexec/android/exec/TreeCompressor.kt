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
    val resourceId: String = ""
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
        return "$index:$cleanLabel($role)"
    }
}

data class CompactScreenSnapshot(
    val promptText: String,
    val nodeMap: Map<Int, CompressedUiElement>
)

/**
 * Local-only compression provenance. The pre-dedup candidates include every
 * candidate the legacy algorithm considered, even if a later duplicate or
 * cap removed it. Never expose these lists to a model or log their content.
 */
internal data class OriginAwareCandidate(val sourceId: Int, val element: CompressedUiElement) {
    override fun toString(): String = "OriginAwareCandidate(redacted)"
}
internal data class OriginAwareOffer(val sourceId: Int, val element: CompressedUiElement) {
    override fun toString(): String = "OriginAwareOffer(redacted)"
}
internal class OriginAwareCompression(
    val offered: List<OriginAwareOffer>,
    val preDedup: List<OriginAwareCandidate>
) {
    override fun toString(): String = "OriginAwareCompression(redacted)"
}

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
    ): List<CompressedUiElement> =
        compressInternal(nodes, goalKeywords, viewportHeight, maxElements, captureOrigins = false).elements

    internal fun compressWithOrigins(
        nodes: List<UiNodeSnapshot>,
        goalKeywords: List<String> = emptyList(),
        viewportHeight: Int = 2400,
        maxElements: Int = MAX_ELEMENTS
    ): OriginAwareCompression =
        checkNotNull(compressInternal(nodes, goalKeywords, viewportHeight, maxElements, captureOrigins = true).origins)

    private class CompressionOutput(val elements: List<CompressedUiElement>, val origins: OriginAwareCompression?)
    private class ScoredCandidate(val score: Int, val sourceId: Int, val element: CompressedUiElement)

    private fun compressInternal(
        nodes: List<UiNodeSnapshot>, goalKeywords: List<String>, viewportHeight: Int,
        maxElements: Int, captureOrigins: Boolean
    ): CompressionOutput {
        fun emptyOutput() = CompressionOutput(emptyList(),
            if (captureOrigins) OriginAwareCompression(emptyList(), emptyList()) else null)
        if (nodes.isEmpty()) return emptyOutput()

        val nodeById = nodes.associateBy { it.id }
        val visibleNodes = nodes.filter { it.isVisible && it.width > 0 && it.height > 0 }
        if (visibleNodes.isEmpty()) return emptyOutput()

        // Fold non-clickable child TextView labels into their nearest clickable/actionable parent container
        val foldedLabels = HashMap<Int, LinkedHashSet<String>>()
        val consumedChildIds = HashSet<Int>()

        for (node in visibleNodes) {
            val label = bestLabel(node)
            if (!node.isActionable && label.isNotBlank() && node.parentId != -1) {
                var ancestorId = node.parentId
                var depth = 0
                while (ancestorId != -1 && depth < IndexedTreeLimits.MAX_FOLD_DEPTH) {
                    val ancestor = nodeById[ancestorId] ?: break
                    if (ancestor.isVisible && (ancestor.isClickable || ancestor.isEditable || ancestor.isCheckable)) {
                        foldedLabels.getOrPut(ancestor.id) { LinkedHashSet() }.add(label)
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
        val scoredCandidates = mutableListOf<ScoredCandidate>()
        val preDedup = if (captureOrigins) mutableListOf<OriginAwareCandidate>() else null

        for (node in visibleNodes) {
            if (node.id in consumedChildIds) continue

            val ownLabel = bestLabel(node)
            val childLabels = foldedLabels[node.id].orEmpty()
            val combinedLabel = combineLabels(ownLabel, childLabels)

            if (!node.isActionable && combinedLabel.isBlank()) continue

            // On the ordinary path allocate only the same surviving elements
            // as before. Provenance mode alone retains pre-dedup candidates.
            val captured = if (preDedup != null) toCandidateElement(node, combinedLabel) else null
            if (captured != null) preDedup?.add(OriginAwareCandidate(node.id, captured))
            val dedupKey = "${combinedLabel.lowercase(Locale.ROOT)}|${node.centerX / 12}|${node.centerY / 12}|${node.isClickable}|${node.isEditable}"
            if (!dedupKeys.add(dedupKey)) continue

            val score = scoreNode(node, combinedLabel, keywordsLower, viewportHeight)
            scoredCandidates.add(ScoredCandidate(score, node.id, captured ?: toCandidateElement(node, combinedLabel)))
        }

        val selected = scoredCandidates.sortedByDescending { it.score }.take(maxElements.coerceAtLeast(1))
        val elements = selected.mapIndexed { idx, candidate -> candidate.element.copy(index = idx + 1) }
        val origins = preDedup?.let { all ->
            OriginAwareCompression(
                java.util.Collections.unmodifiableList(ArrayList(selected.mapIndexed { idx, candidate ->
                    OriginAwareOffer(candidate.sourceId, elements[idx])
                })),
                java.util.Collections.unmodifiableList(ArrayList(all))
            )
        }
        return CompressionOutput(elements, origins)
    }

    private fun toCandidateElement(node: UiNodeSnapshot, combinedLabel: String) = CompressedUiElement(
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
        resourceId = node.resourceId
    )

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

    private fun scoreNode(
        node: UiNodeSnapshot,
        label: String,
        keywordsLower: List<String>,
        viewportHeight: Int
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
        val lowerRes = node.resourceId.lowercase(Locale.ROOT)
        if (lowerLabel.contains("search") || lowerLabel.contains("بحث") || lowerRes.contains("search")) {
            score += 70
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
