package com.silentexec.android.ui

import com.silentexec.android.core.ModelSelectionStamp
import com.silentexec.android.nlp.GgufFileStamp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Main-thread admission and result consumption. A request owns no Activity or URI. */
internal class RetainedModelImport {
    class Request internal constructor(val selection: ModelSelectionStamp) {
        private val cancelled = AtomicBoolean(false)
        fun cancel() { cancelled.set(true) }
        fun isCancelled(): Boolean = cancelled.get()
    }

    sealed interface Outcome {
        val request: Request
        data class Installed(override val request: Request, val file: File, val stamp: GgufFileStamp) : Outcome
        data class Failed(override val request: Request, val cleanupUncertain: Boolean) : Outcome
    }

    private var active: Request? = null
    private var retired = false
    private var cleanupBlocked = false
    private val _outcome = MutableStateFlow<Outcome?>(null)
    val outcome: StateFlow<Outcome?> = _outcome.asStateFlow()

    fun begin(selection: ModelSelectionStamp): Request? {
        if (retired || cleanupBlocked || active != null || _outcome.value != null) return null
        return Request(selection).also { active = it }
    }

    fun isCurrent(request: Request): Boolean =
        !retired && active === request && !request.isCancelled()

    fun discardUnstarted(request: Request) {
        if (active === request) {
            request.cancel()
            active = null
        }
    }

    /** Called on main only after the actual worker returned. */
    fun complete(request: Request, result: Outcome) {
        if (active !== request || result.request !== request) return
        active = null
        if (result is Outcome.Failed && result.cleanupUncertain) cleanupBlocked = true
        if (!retired && !request.isCancelled()) _outcome.value = result
    }

    /** Only the current admitted Activity may consume the exact pending result. */
    fun take(expected: Outcome): Outcome? {
        if (retired || _outcome.value !== expected) return null
        return expected.also { _outcome.value = null }
    }

    fun isCleanupBlocked(): Boolean = cleanupBlocked

    /** Main-thread voice admission must not discard an active provider stage or pending result. */
    fun hasPendingRequestOrOutcome(): Boolean = !retired && (active != null || _outcome.value != null)

    fun retire() {
        retired = true
        active?.cancel()
        _outcome.value = null
    }
}

