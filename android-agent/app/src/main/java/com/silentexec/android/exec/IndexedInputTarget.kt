package com.silentexec.android.exec

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Fail closed for an explicit indexed input. A compact index is not a coordinate
 * or an instruction to populate whichever field happens to be focused.
 */
internal object IndexedInputTarget {
    private fun sameWindow(root: AccessibilityNodeInfo?, planned: IndexedPlanningWindow): Boolean =
        root != null && root.windowId == planned.windowId && root.packageName?.toString() == planned.packageName

    private fun matches(
        node: AccessibilityNodeInfo,
        planned: IndexedPlanningWindow,
        target: CompressedUiElement,
        checkLabel: Boolean
    ): Boolean {
        if (!sameWindow(node, planned) || !node.isVisibleToUser || !node.isEnabled ||
            !node.isEditable || node.isPassword ||
            node.className?.toString()?.substringAfterLast('.') != target.className ||
            node.viewIdResourceName.orEmpty() != target.resourceId) return false
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (bounds.width() <= 0 || bounds.height() <= 0 ||
            bounds.centerX() != target.centerX || bounds.centerY() != target.centerY) return false
        if (!checkLabel) return true
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val label = when {
            text.isNotBlank() && desc.isNotBlank() && !text.equals(desc, ignoreCase = true) -> "$text ($desc)"
            text.isNotBlank() -> text
            else -> desc
        }
        // Folded labels without a direct match are ambiguous: ask for a fresh target.
        return label == target.label
    }

    fun type(
        root: AccessibilityNodeInfo,
        planned: IndexedPlanningWindow,
        index: Int,
        text: String,
        pressEnter: Boolean,
        activeRoot: () -> AccessibilityNodeInfo?,
        orientation: () -> Int
    ): UiTypeOutcome {
        val label = "#$index"
        val target = planned.elements.singleOrNull { it.index == index && it.isEditable }
            ?: return UiTypeOutcome.TargetNotFound(label)
        if (!sameWindow(root, planned) || orientation() != planned.orientation)
            return UiTypeOutcome.Failed("Input window changed")
        // Bounded scan; an incomplete traversal cannot establish uniqueness.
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
            if (matches(node, planned, target, checkLabel = true)) candidates.add(node)
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        val field = candidates.singleOrNull()?.takeUnless { incomplete }
            ?: return UiTypeOutcome.TargetNotFound(label)
        if (!field.refresh() || !matches(field, planned, target, checkLabel = true) ||
            !sameWindow(activeRoot(), planned) || orientation() != planned.orientation)
            return UiTypeOutcome.Failed("Input field changed")
        // Never type and then emulate a different submit button if Enter is unsupported.
        if (pressEnter && (Build.VERSION.SDK_INT < 30 || field.actionList.none {
                it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            })) return UiTypeOutcome.Failed("Enter is unavailable on the selected input")
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) || !field.refresh() ||
            field.text?.toString() != text)
            return UiTypeOutcome.Failed("Selected input could not be verified")
        if (pressEnter) {
            if (!matches(field, planned, target, checkLabel = false) ||
                !sameWindow(activeRoot(), planned) || orientation() != planned.orientation ||
                !field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id))
                return UiTypeOutcome.Failed("Text entered; Enter could not be verified")
        }
        return UiTypeOutcome.Typed(text, "Selected indexed input verified")
    }
}
