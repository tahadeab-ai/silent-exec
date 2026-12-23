package com.silentexec.android.exec

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** Reconstructs the full label using the same nearest-parent folding rule as planning.
 * Strict model-free observations deliberately contain only direct allowlisted labels.
 */
internal object IndexedDispatchLabel {
    fun read(node: AccessibilityNodeInfo, planned: IndexedPlanningWindow): String? {
        fun own(n: AccessibilityNodeInfo) = TreeCompressor.ownLabel(
            n.text?.toString().orEmpty(), n.contentDescription?.toString().orEmpty())
        val label = own(node)
        if (!planned.foldChildLabels) return label
        val childLabels = linkedSetOf<String>()
        var visited = 0
        var incomplete = false
        fun visit(child: AccessibilityNodeInfo?, depth: Int) {
            if (child == null || incomplete || depth > 4) return
            if (++visited > 2000) { incomplete = true; return }
            if (!child.isVisibleToUser) return
            if (child.windowId != planned.windowId || child.packageName?.toString() != planned.packageName ||
                child.isPassword) { incomplete = true; return }
            // Another eligible actionable parent owns all its descendant labels.
            if (child.isClickable || child.isEditable || child.isCheckable) return
            val bounds = Rect().also { child.getBoundsInScreen(it) }
            if (!child.isScrollable && bounds.width() > 0 && bounds.height() > 0) {
                own(child).takeIf(String::isNotBlank)?.let(childLabels::add)
            }
            if (depth < 4) for (i in 0 until child.childCount) visit(child.getChild(i), depth + 1)
        }
        for (i in 0 until node.childCount) visit(node.getChild(i), 1)
        if (incomplete) return null
        return TreeCompressor.combineLabels(label, childLabels)
    }
}
