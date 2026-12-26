package com.silentexec.android.net

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

/** Run discovery only after AndroidX has actually dispatched RESUMED.
 * The Activity owns job cancellation; no generic Agent or background worker is involved.
 */
internal class OtaForegroundDiscovery(
    private val isCurrentOwner: () -> Boolean,
    private val due: () -> Boolean,
    private val start: () -> Unit,
    private val pause: () -> Unit
) : LifecycleEventObserver {
    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_RESUME -> {
                if (source.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && isCurrentOwner() && due()) start()
            }
            Lifecycle.Event.ON_PAUSE -> pause()
            else -> Unit
        }
    }
}
