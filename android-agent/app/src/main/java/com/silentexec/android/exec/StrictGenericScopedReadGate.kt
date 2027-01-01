package com.silentexec.android.exec

/**
 * Expected local foreground identity, not permission to read or act. The
 * caller still owns selected-app consent, lifecycle, signer and service
 * checks. A package-only scope is for the first read; a following read can
 * require the exact first window and orientation.
 */
internal class StrictGenericExpectedReadScope(
    val packageName: String,
    val exactWindow: StrictGenericWindowIdentity? = null
) {
    internal fun accepts(identity: StrictGenericWindowIdentity?, selfPackages: Set<String>): Boolean =
        packageName.isNotBlank() && packageName == packageName.trim() &&
            identity != null && identity.packageName == packageName &&
            identity.packageName !in selfPackages && identity.windowId >= 0 &&
            identity.orientation in 1..2 && (exactWindow == null || exactWindow == identity)

    override fun toString(): String = "StrictGenericExpectedReadScope(redacted)"
}

/**
 * Ordering boundary for the opt-in Android scoped reader. Callbacks named
 * identity/activeProof/header must access structural metadata only. Screen
 * content is reachable only through readNode after scope/current/header
 * checks; a root count is reachable only after the expected identity and
 * exact active-window proof. This does not make Android reads atomic.
 */
internal object StrictGenericScopedReadGate {
    fun <N : Any> acquire(
        scope: StrictGenericExpectedReadScope,
        selfPackages: Set<String>,
        retained: StrictGenericWindowIdentity?,
        root: () -> N?,
        identity: (N) -> StrictGenericWindowIdentity?,
        activeProof: (N, StrictGenericWindowIdentity) -> Boolean,
        childCount: ((N) -> Int)? = null
    ): Pair<StrictGenericWindowIdentity, N>? {
        val node = root() ?: return null
        val candidate = identity(node) ?: return null
        if (!scope.accepts(candidate, selfPackages) || (retained != null && retained != candidate)) return null
        if (!activeProof(node, candidate) || identity(node) != candidate) return null
        if (childCount != null) {
            // Only now may the expected sole active root's structure be read.
            if (childCount(node) <= 0) return null
            if (identity(node) != candidate || !activeProof(node, candidate) || identity(node) != candidate) return null
        }
        return candidate to node
    }

    fun <T> readNode(
        scope: StrictGenericExpectedReadScope,
        selfPackages: Set<String>,
        retained: StrictGenericWindowIdentity,
        current: () -> StrictGenericWindowIdentity?,
        header: () -> StrictGenericNodeHeader?,
        requireVisible: Boolean = false,
        read: () -> T
    ): T? {
        if (!scope.accepts(retained, selfPackages) || current() != retained) return null
        val node = header() ?: return null
        if (node.packageName != retained.packageName || node.windowId != retained.windowId ||
            node.password || (requireVisible && !node.visible)) return null
        val value = read()
        if (header() != node || current() != retained) return null
        return value
    }
}
