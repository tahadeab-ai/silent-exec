package com.silentexec.android.exec

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** Reconstructs the full label using the same nearest-parent folding rule as planning.
 * Strict model-free observations deliberately contain only direct allowlisted labels.
 */
internal object IndexedDispatchLabel {
    /** A partial traversal is never enough to prove a unique indexed identity. */
    fun findUnique(
        root: AccessibilityNodeInfo?,
        planned: IndexedPlanningWindow,
        matches: (AccessibilityNodeInfo, Int) -> Boolean
    ): Pair<AccessibilityNodeInfo, Int>? {
        if (root == null || root.windowId != planned.windowId ||
            root.packageName?.toString() != planned.packageName) return null
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        val budget = IndexedTreeLimits.Budget()
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || candidates.size > 1 || !budget.visit(depth)) return
            if (!node.isVisibleToUser) return
            if (matches(node, depth)) candidates.add(node to depth)
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        return candidates.singleOrNull()?.takeUnless { budget.incomplete }
    }

    fun read(node: AccessibilityNodeInfo, planned: IndexedPlanningWindow, absoluteDepth: Int): String? {
        fun own(n: AccessibilityNodeInfo) = TreeCompressor.ownLabel(
            n.text?.toString().orEmpty(), n.contentDescription?.toString().orEmpty())
        if (absoluteDepth !in 0..IndexedTreeLimits.MAX_DEPTH) return null
        val label = own(node)
        if (!planned.foldChildLabels) return label
        val foldDepth = IndexedTreeLimits.foldDepthAt(absoluteDepth)
        if (foldDepth == 0) return label
        val childLabels = linkedSetOf<String>()
        var visited = 0
        var incomplete = false
        fun visit(child: AccessibilityNodeInfo?, depth: Int) {
            if (child == null || incomplete || depth > foldDepth) return
            if (++visited > IndexedTreeLimits.MAX_NODES) { incomplete = true; return }
            if (!child.isVisibleToUser) return
            if (child.windowId != planned.windowId || child.packageName?.toString() != planned.packageName ||
                child.isPassword) { incomplete = true; return }
            // Another eligible actionable parent owns all its descendant labels.
            if (child.isClickable || child.isEditable || child.isCheckable) return
            val bounds = Rect().also { child.getBoundsInScreen(it) }
            if (!child.isScrollable && bounds.width() > 0 && bounds.height() > 0) {
                own(child).takeIf(String::isNotBlank)?.let(childLabels::add)
            }
            if (depth < foldDepth) for (i in 0 until child.childCount) visit(child.getChild(i), depth + 1)
        }
        for (i in 0 until node.childCount) visit(node.getChild(i), 1)
        if (incomplete) return null
        return TreeCompressor.combineLabels(label, childLabels)
    }
}
