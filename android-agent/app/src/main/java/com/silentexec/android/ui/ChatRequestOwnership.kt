package com.silentexec.android.ui

import kotlinx.coroutines.Job

/** A completed normal request may deliver its posted final result, but a
 * cancelled/replaced request cannot update the new session or clear its busy UI.
 */
internal fun ownsChatRequest(
    request: Job,
    active: Job?,
    requestSessionId: String,
    activeSessionId: String
): Boolean =
    !request.isCancelled && active === request && requestSessionId == activeSessionId
