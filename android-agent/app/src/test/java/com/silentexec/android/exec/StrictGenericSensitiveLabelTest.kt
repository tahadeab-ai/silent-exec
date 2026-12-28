package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

class StrictGenericSensitiveLabelTest {
    private val active = StrictGenericWindowIdentity("fixture.external", 7, 1)

    private data class Node(
        val text: String = "", val description: String = "", val resource: String = "",
        val editable: Boolean = false, val clickable: Boolean = false,
        val visible: Boolean = true, val enabled: Boolean = true, val children: List<Node> = emptyList()
    ) {
        fun snapshot(id: Int, parentId: Int = -1) = UiNodeSnapshot(
            id, parentId, className = if (editable) "android.widget.EditText" else "android.widget.TextView",
            text = text, contentDescription = description, resourceId = resource,
            left = id * 20, top = id * 40, right = id * 20 + 30, bottom = id * 40 + 30,
            isVisible = visible, isClickable = clickable, isEditable = editable
        )
    }

    private class Source(private val active: StrictGenericWindowIdentity) : StrictGenericTreeSource<Node> {
        override fun currentWindow() = active
        override fun header(node: Node) = StrictGenericNodeHeader(active.packageName, active.windowId,
            node.visible, node.enabled, false)
        override fun childCount(node: Node) = node.children.size
        override fun child(node: Node, index: Int) = node.children.getOrNull(index)
        override fun visibleSnapshot(node: Node, id: Int, parentId: Int) = node.snapshot(id, parentId)
    }

    private val field = Node(editable = true)
    private val catalog = Node(text = "Catalog", clickable = true)

    private fun strictResult(vararg nodes: Node): StrictGenericPlanningResult =
        StrictGenericPlanningCollector.collect(Node(children = nodes.toList()), active, Source(active),
            viewportHeight = 1000, time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L))

    private fun detailedResult(vararg nodes: Node): StrictGenericDetailedResult<Node> =
        StrictGenericPlanningCollector.collectDetailed(Node(children = nodes.toList()), active, Source(active),
            viewportHeight = 1000, time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L))

    private fun deny(vararg nodes: Node) {
        val expected = StrictGenericPlanningResult.Denial.UNSAFE_CONTENT
        assertEquals(expected, (strictResult(*nodes) as StrictGenericPlanningResult.Unavailable).reason)
        assertEquals(expected, (detailedResult(*nodes) as StrictGenericDetailedResult.Unavailable).result.reason)
    }

    @Test fun separateUnflaggedCredentialLabelsAreRejectedBeforeAnyOffer() {
        for (label in listOf(
            Node(text = "Password"),
            Node(description = "Passcode"),
            Node(text = "PIN"),
            Node(description = "OTP"),
            Node(text = "CVV"),
            Node(text = "Verification code"),
            Node(text = "كلمة المرور"),
            Node(description = "كَلِمَةُ الْمُرُورِ"),
            Node(text = "الرمز السري"),
            Node(description = "رمز التحقق"),
            Node(text = "الرقم السري"),
            Node(text = "رمز الأمان")
        )) deny(label, field, catalog)
        deny(Node(text = "كلمة"), Node(text = "المرور"), field, catalog)
    }

    @Test fun blankMachineLabelAndDisabledLabelStillGuardCompleteRawTree() {
        for (resource in listOf(
            "fixture.external:id/passwordLabel", "fixture.external:id/PASSWORD_LABEL",
            "fixture.external:id/otp_label", "fixture.external:id/OTPLabel",
            "fixture.external:id/verificationCodeLabel", "fixture.external:id/كلمة_المرور"
        )) deny(Node(resource = resource, enabled = false), field, catalog)
        // Exceed the offered-node cap: a visible label outside the prompt must
        // still be considered by the full raw strict collector.
        val many = Array(TreeCompressor.MAX_AGENT_ELEMENTS + 5) { Node(text = "Item $it", clickable = true) }
        deny(*many, Node(text = "Password"), field)
    }

    @Test fun passiveHelpAndWholeTokenNegativesKeepSafeCatalogUsable() {
        assertTrue(strictResult(Node(text = "Password help"), catalog) is StrictGenericPlanningResult.Ready)
        assertTrue(strictResult(Node(text = "Shopping", resource = "fixture.external:id/shoppingLabel"),
            Node(text = "Verification settings"), field, catalog) is StrictGenericPlanningResult.Ready)
        assertTrue(strictResult(Node(text = "Password", visible = false), field, catalog)
            is StrictGenericPlanningResult.Ready)
        assertTrue(strictResult(Node(text = "Catalog", resource = "com.passwordmanager:id/catalog"), field)
            is StrictGenericPlanningResult.Ready)
        // An exact cue plus any editable field is conservatively treated as
        // potential credential entry, even if the field's relationship is unknown.
        deny(Node(text = "PIN code help"), field, catalog)
    }
}
