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
        depth: Int,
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
        val label = IndexedDispatchLabel.read(node, planned, depth) ?: return false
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
        // Re-scan the active root after refreshing to reject moved or ambiguous targets.
        fun find(rootNode: AccessibilityNodeInfo?, checkLabel: Boolean) =
            IndexedDispatchLabel.findUnique(rootNode, planned) { node, depth ->
                matches(node, planned, target, depth, checkLabel)
            }
        val (original, depth) = find(root, true) ?: return UiTypeOutcome.TargetNotFound(label)
        if (!original.refresh()) return UiTypeOutcome.Failed("Input field changed")
        val (field, freshDepth) = find(activeRoot(), true) ?: return UiTypeOutcome.Failed("Input field changed")
        if (field != original || freshDepth != depth || !sameWindow(activeRoot(), planned) ||
            orientation() != planned.orientation)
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
            val (submitField, submitDepth) = find(activeRoot(), false)
                ?: return UiTypeOutcome.Failed("Text entered; Enter could not be verified")
            if (submitField != field || submitDepth != depth ||
                submitField.text?.toString() != text || !sameWindow(activeRoot(), planned) ||
                orientation() != planned.orientation ||
                !submitField.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id))
                return UiTypeOutcome.Failed("Text entered; Enter could not be verified")
        }
        return UiTypeOutcome.Typed(text, "Selected indexed input verified")
    }
}
