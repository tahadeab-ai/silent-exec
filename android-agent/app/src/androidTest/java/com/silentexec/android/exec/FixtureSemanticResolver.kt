package com.silentexec.android.exec

/** Test-only strict semantic target policy; no gestures, scrolling or coordinate fallback. */
internal object FixtureSemanticResolver {
    enum class Kind { CLICK, TYPE }
    data class Window(val pkg: String, val id: Int, val rotation: Int, val bounds: List<Int>)
    data class Node(
        val pkg: String, val window: Int, val id: String, val label: String, val description: String,
        val role: String, val bounds: List<Int>, val visible: Boolean, val enabled: Boolean,
        val clickable: Boolean, val editable: Boolean, val password: Boolean
    )
    data class Target(val id: String?, val exactLabel: String?, val kind: Kind)
    data class Proposal(val stamp: Window, val node: Node, val target: Target, val observedMs: Long)
    fun propose(stamp: Window, nodes: List<Node>, desired: Target, nowMs: Long): Proposal? {
        if (nowMs < 0 || stamp.pkg.isBlank() || stamp.id < 0 ||
            stamp.rotation !in 0..3 || !validBounds(stamp.bounds)) return null
        val candidates = nodes.filter { it.pkg == stamp.pkg && it.window == stamp.id && it.visible }
        // Strong resource ID is mandatory when supplied; never fall back from
        // a missing or ambiguous ID to a similarly named control.
        val matching = if (!desired.id.isNullOrBlank()) {
            candidates.filter { it.id == desired.id }
        } else {
            val label = desired.exactLabel?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            candidates.filter { it.label.trim() == label || it.description.trim() == label }
        }
        val node = matching.singleOrNull() ?: return null
        if (!node.enabled || node.password || !validBounds(node.bounds) ||
            !contains(stamp.bounds,node.bounds)) return null
        if (desired.kind == Kind.CLICK && (!node.clickable || node.editable)) return null
        if (desired.kind == Kind.TYPE && !node.editable) return null
        return Proposal(stamp,node,desired,nowMs)
    }

    fun revalidate(proposal: Proposal, fresh: Window?, nodes: List<Node>, nowMs: Long): Node? {
        val stamp = fresh ?: return null
        if (stamp != proposal.stamp || nowMs < proposal.observedMs ||
            nowMs - proposal.observedMs > 5_000L) return null
        return propose(stamp,nodes,proposal.target,nowMs)?.node?.takeIf { it == proposal.node }
    }

    private fun validBounds(b: List<Int>) = b.size == 4 && b[0] < b[2] && b[1] < b[3]
    private fun contains(w: List<Int>, n: List<Int>) =
        n[0] >= w[0] && n[1] >= w[1] && n[2] <= w[2] && n[3] <= w[3]
}
