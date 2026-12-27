package com.silentexec.android.exec

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure one-shot contract for a future explicitly chosen local launcher component.
 * No Android query, dispatch implementation, model, goal, label or logging.
 * The caller binds human consent and exact checkpoint ownership, and competes
 * with Stop under its existing lock. This class never takes that ownership lock.
 *
 * The same admitted request must never be wrapped in a new instance or replayed.
 * A rejected/uncertain/checkpointed request remains review-only; a separately
 * confirmed fresh request requires a new caller-owned admission.
 */
internal class ExplicitAppLaunchDispatch(
    private val identity: LocalLauncherIdentity,
    private val hostPackage: String
) {
    interface Driver {
        /** Exact current-profile component eligibility, no start or fallback. */
        fun stillEligible(identity: LocalLauncherIdentity): Boolean

        /**
         * Re-resolve the exact selected component and safe foreground, then
         * invoke [admit] synchronously once, immediately before the single
         * Android start call. Never start unless it returns true. No Intent
         * alternatives, search, arbitrary extras, retry or fuzzy fallback.
         *
         * True means the single start call was accepted; false may mean no
         * effect only if admission was never granted. After admission an error
         * or false return is deliberately uncertain, not permission to retry.
         */
        fun dispatchExact(identity: LocalLauncherIdentity, admit: () -> Boolean): Boolean

        /** Bounded, cancellation-aware independent strict active-package proof. */
        fun observeForeground(): String?
    }

    enum class Outcome {
        NOT_ELIGIBLE, ALREADY_USED, CANCELLED_BEFORE_DISPATCH, UNAVAILABLE_BEFORE_DISPATCH,
        DISPATCH_ATTEMPT_UNCERTAIN, DISPATCHED_UNVERIFIED, APP_VISIBLE
    }

    private val used = AtomicBoolean(false)

    /**
     * [claimAdmission] is the caller's final one-shot consent, service,
     * Stop and durable checkpoint fence. It must perform no Android calls
     * while holding its ownership lock. False means no admission; a throw
     * leaves its durable outcome uncertain. The driver owns the platform
     * call outside that lock. APP_VISIBLE proves only exact package visibility.
     */
    fun run(
        driver: Driver,
        claimAdmission: (LocalLauncherIdentity) -> Boolean,
        cancelled: () -> Boolean
    ): Outcome {
        if (!used.compareAndSet(false, true)) return Outcome.ALREADY_USED
        if (!ExplicitAppIdentitySelector.isAddressableIdentity(identity, hostPackage))
            return Outcome.NOT_ELIGIBLE
        fun stopped(): Boolean = try { cancelled() } catch (_: Exception) { true }
        fun beforeAdmissionFailure(): Outcome = if (stopped())
            Outcome.CANCELLED_BEFORE_DISPATCH else Outcome.UNAVAILABLE_BEFORE_DISPATCH
        if (stopped()) return Outcome.CANCELLED_BEFORE_DISPATCH
        val eligible = try { driver.stillEligible(identity) } catch (_: Exception) { false }
        if (!eligible) return beforeAdmissionFailure()
        if (stopped()) return Outcome.CANCELLED_BEFORE_DISPATCH

        val ownerThread = Thread.currentThread()
        var callbackOpen = true
        var callbackCalled = false
        var admitted = false
        var admissionUnknown = false
        var repeatedCallback = false
        val invalidCallback = AtomicBoolean(false)
        val accepted = try {
            driver.dispatchExact(identity) {
                // A retained or asynchronous driver callback is never a
                // valid final admission. Local state is confined to this thread.
                if (Thread.currentThread() !== ownerThread) {
                    invalidCallback.set(true)
                    false
                } else if (!callbackOpen) false
                else if (callbackCalled) {
                    repeatedCallback = true
                    false
                } else {
                    callbackCalled = true
                    admitted = if (stopped()) false else try {
                        claimAdmission(identity)
                    } catch (_: Exception) {
                        admissionUnknown = true
                        false
                    }
                    admitted
                }
            }
        } catch (_: Exception) {
            // Once admission may have occurred, even a throwing driver can
            // have issued the start. Never interpret it as a safe retry.
            return if (admitted || admissionUnknown || repeatedCallback || invalidCallback.get())
                Outcome.DISPATCH_ATTEMPT_UNCERTAIN else beforeAdmissionFailure()
        } finally {
            callbackOpen = false
        }
        if (admissionUnknown || repeatedCallback || invalidCallback.get()) return Outcome.DISPATCH_ATTEMPT_UNCERTAIN
        // A true driver response without its required successful admission is
        // a contract violation, not verified or known-no-effect execution.
        if (!admitted) return if (accepted) Outcome.DISPATCH_ATTEMPT_UNCERTAIN else beforeAdmissionFailure()
        if (!accepted) return Outcome.DISPATCH_ATTEMPT_UNCERTAIN
        if (stopped()) return Outcome.DISPATCHED_UNVERIFIED
        val foreground = try { driver.observeForeground() } catch (_: Exception) { null }
        return if (!stopped() && foreground == identity.packageName)
            Outcome.APP_VISIBLE else Outcome.DISPATCHED_UNVERIFIED
    }
}
