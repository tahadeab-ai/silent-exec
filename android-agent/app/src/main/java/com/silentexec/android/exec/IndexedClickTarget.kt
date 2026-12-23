package com.silentexec.android.exec

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * An explicit compact index may click only its uniquely revalidated node.
 * Ambiguous identities and coordinate-only targets require a fresh plan.
 * No parent-action fallback, gesture, shell, or implicit target substitution.
 */
internal object IndexedClickTarget {
    private fun sameWindow(root: AccessibilityNodeInfo?, planned: IndexedPlanningWindow): Boolean =
        root != null && root.windowId == planned.windowId && root.packageName?.toString() == planned.packageName

    private fun matches(node: AccessibilityNodeInfo, planned: IndexedPlanningWindow, target: CompressedUiElement, depth: Int): Boolean {
        if (!sameWindow(node, planned) || !node.isVisibleToUser || !node.isEnabled ||
            !node.isClickable || node.isPassword ||
            node.className?.toString()?.substringAfterLast('.') != target.className ||
            node.viewIdResourceName.orEmpty() != target.resourceId) return false
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (bounds.width() <= 0 || bounds.height() <= 0 ||
            bounds.centerX() != target.centerX || bounds.centerY() != target.centerY) return false
        val label = IndexedDispatchLabel.read(node, planned, depth) ?: return false
        return label == target.label && (label.isNotBlank() || target.resourceId.isNotBlank())
    }

    fun click(
        root: AccessibilityNodeInfo,
        planned: IndexedPlanningWindow,
        index: Int,
        activeRoot: () -> AccessibilityNodeInfo?,
        orientation: () -> Int
    ): UiClickOutcome {
        val label = "#$index"
        val target = planned.elements.singleOrNull { it.index == index && it.isClickable }
            ?: return UiClickOutcome.TargetNotFound(label)
        if (!sameWindow(root, planned) || orientation() != planned.orientation)
            return UiClickOutcome.Failed("Click window changed")

        fun find(rootNode: AccessibilityNodeInfo?) =
            IndexedDispatchLabel.findUnique(rootNode, planned) { node, depth ->
                matches(node, planned, target, depth)
            }
        val (node, depth) = find(root) ?: return UiClickOutcome.TargetNotFound(label)
        if (!node.refresh()) return UiClickOutcome.Failed("Selected click target changed")
        val (fresh, freshDepth) = find(activeRoot()) ?: return UiClickOutcome.Failed("Selected click target changed")
        if (fresh != node || freshDepth != depth || !sameWindow(activeRoot(), planned) ||
            orientation() != planned.orientation)
            return UiClickOutcome.Failed("Selected click target changed")
        val wasChecked = fresh.isCheckable && fresh.isChecked
        val wasSelected = fresh.isSelected
        if (!fresh.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            return UiClickOutcome.Failed("ACTION_CLICK unavailable on selected indexed target")
        val changed = fresh.refresh() && ((fresh.isCheckable && fresh.isChecked != wasChecked) ||
            fresh.isSelected != wasSelected)
        // Dispatch is not task success. The executor still verifies screen state.
        return UiClickOutcome.Dispatched("Clicked selected indexed target", stateToggled = changed)
    }
}
