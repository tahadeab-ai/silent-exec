package com.silentexec.android.exec

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * An explicit compact index may click only its uniquely revalidated node.
 * Folded/ambiguous identities and coordinate-only targets require a fresh plan.
 * No parent traversal, gesture, shell, or implicit target substitution.
 */
internal object IndexedClickTarget {
    private fun sameWindow(root: AccessibilityNodeInfo?, planned: IndexedPlanningWindow): Boolean =
        root != null && root.windowId == planned.windowId && root.packageName?.toString() == planned.packageName

    private fun matches(node: AccessibilityNodeInfo, planned: IndexedPlanningWindow, target: CompressedUiElement): Boolean {
        if (!sameWindow(node, planned) || !node.isVisibleToUser || !node.isEnabled ||
            !node.isClickable || node.isPassword ||
            node.className?.toString()?.substringAfterLast('.') != target.className ||
            node.viewIdResourceName.orEmpty() != target.resourceId) return false
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (bounds.width() <= 0 || bounds.height() <= 0 ||
            bounds.centerX() != target.centerX || bounds.centerY() != target.centerY) return false
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val label = when {
            text.isNotBlank() && desc.isNotBlank() && !text.equals(desc, ignoreCase = true) -> "$text ($desc)"
            text.isNotBlank() -> text
            else -> desc
        }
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

        val candidates = mutableListOf<AccessibilityNodeInfo>()
        var visited = 0
        var incomplete = false
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || candidates.size > 1 || incomplete) return
            if (depth > 40 || ++visited > 2000) {
                incomplete = true
                return
            }
            if (!node.isVisibleToUser) return
            if (matches(node, planned, target)) candidates.add(node)
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        val node = candidates.singleOrNull()?.takeUnless { incomplete }
            ?: return UiClickOutcome.TargetNotFound(label)
        if (!node.refresh() || !matches(node, planned, target) ||
            !sameWindow(activeRoot(), planned) || orientation() != planned.orientation)
            return UiClickOutcome.Failed("Selected click target changed")
        val wasChecked = node.isCheckable && node.isChecked
        val wasSelected = node.isSelected
        if (!node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            return UiClickOutcome.Failed("ACTION_CLICK unavailable on selected indexed target")
        val changed = node.refresh() && ((node.isCheckable && node.isChecked != wasChecked) ||
            node.isSelected != wasSelected)
        // Dispatch is not task success. The executor still verifies screen state.
        return UiClickOutcome.Dispatched("Clicked selected indexed target", stateToggled = changed)
    }
}
