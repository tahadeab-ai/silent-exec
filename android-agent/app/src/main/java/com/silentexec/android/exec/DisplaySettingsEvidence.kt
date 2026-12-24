package com.silentexec.android.exec

/** One request's local activity evidence; never retains unrelated screen content. */
internal class DisplaySettingsEvidence {
    internal class Ticket internal constructor(
        internal val activityClasses: Set<String>,
        internal val armedAt: Long
    )

    private data class Proof(val activityClass: String, val windowId: Int, val eventTime: Long)
    private var active: Ticket? = null
    private var proof: Proof? = null
    private var lastEventTime = 0L
    private var dispatchedAt: Long? = null

    @Synchronized
    fun arm(activityClasses: Set<String>, now: Long): Ticket? {
        if (active != null || activityClasses.isEmpty() ||
            activityClasses.any { !it.startsWith("$PACKAGE.") }) return null
        return Ticket(activityClasses.toSet(), now).also {
            active = it
            proof = null
            lastEventTime = now
            dispatchedAt = null
        }
    }

    /** The ticket may be armed earlier, but only a real dispatch boundary admits events. */
    @Synchronized
    fun markDispatched(ticket: Ticket, now: Long): Boolean {
        if (active !== ticket || dispatchedAt != null || now < ticket.armedAt ||
            now - ticket.armedAt > MAX_REQUEST_MS) return false
        proof = null
        dispatchedAt = now
        lastEventTime = now
        return true
    }

    @Synchronized
    fun record(packageName: String, activityClass: String, windowId: Int, eventTime: Long,
               verifiedOwnOverlayActiveSettingsWindow: Int = -1) {
        val ticket = active ?: return
        val boundary = dispatchedAt ?: return
        if (eventTime <= boundary || eventTime < lastEventTime) return
        // A certified non-focusable owner overlay is not an application transition.
        // It cannot create proof; if an existing proof belongs to a different active
        // application window, use normal invalidation instead.
        if (verifiedOwnOverlayActiveSettingsWindow >= 0 &&
            (proof == null || proof?.windowId == verifiedOwnOverlayActiveSettingsWindow)) return
        if (packageName == PACKAGE && activityClass in ticket.activityClasses && windowId >= 0) {
            proof = Proof(activityClass, windowId, eventTime)
            lastEventTime = eventTime
        } else if ((packageName == PACKAGE && activityClass.startsWith("$PACKAGE.")) ||
            (packageName.isNotBlank() && packageName != PACKAGE && activityClass.isNotBlank())) {
            // A different Activity/window can supersede the matching event.
            // Framework widget events within Settings are not Activity identity.
            proof = null
            lastEventTime = eventTime
        }
    }

    @Synchronized
    fun matches(ticket: Ticket, activePackage: String, activeWindowId: Int, now: Long): Boolean {
        if (active !== ticket || activePackage != PACKAGE || activeWindowId < 0) return false
        val boundary = dispatchedAt ?: return false
        val current = proof ?: return false
        return current.activityClass in ticket.activityClasses && current.windowId == activeWindowId &&
            current.eventTime > boundary && current.eventTime <= now &&
            now - ticket.armedAt <= MAX_REQUEST_MS
    }

    @Synchronized
    fun end(ticket: Ticket) {
        if (active === ticket) clear()
    }

    @Synchronized
    fun clear() {
        active = null
        proof = null
        lastEventTime = 0L
        dispatchedAt = null
    }

    companion object {
        const val PACKAGE = "com.android.settings"
        const val MAX_REQUEST_MS = 3_000L
    }
}
