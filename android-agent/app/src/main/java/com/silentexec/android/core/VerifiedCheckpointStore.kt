package com.silentexec.android.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * Isolated, single-process persistence protocol. No AgentOrchestrator or legacy
 * TaskStateStore wiring. A durable dispatch is NOT implied by a saved admission:
 * the caller must consume the returned in-memory permit at most once, then
 * independently verify the postcondition. Never replay a recovered admission.
 */
internal class VerifiedCheckpointStore(private val backend: Backend) {
    internal interface Backend {
        fun read(): String?
        fun commit(value: String): Boolean
    }

    class Snapshot internal constructor(
        val taskId: String,
        val revision: Long,
        val ledger: VerifiedCheckpointLedger,
        internal val fingerprint: String
    )

    class DispatchPermit internal constructor(
        val snapshot: Snapshot,
        val identity: VerifiedCheckpointLedger.Identity
    )

    sealed interface ReadResult {
        data object Empty : ReadResult
        data class Found(val snapshot: Snapshot) : ReadResult
        data object Unavailable : ReadResult
    }

    sealed interface WriteResult {
        data class Committed(val snapshot: Snapshot) : WriteResult
        data object Rejected : WriteResult
        data object Unavailable : WriteResult
    }

    sealed interface AdmissionResult {
        data class Granted(val permit: DispatchPermit) : AdmissionResult
        data object Rejected : AdmissionResult
        data object Unavailable : AdmissionResult
    }

    @Serializable
    private data class WireRecord(
        val version: Int,
        val taskId: String,
        val revision: Long,
        val steps: List<WireStep>
    )

    @Serializable
    private data class WireStep(
        val stepId: String,
        val attemptId: String,
        val phase: String,
        val uncertainty: String?,
        val verifiedObservationId: String?
    )

    private var failed = false
    private var readOnce = false
    private var knownRaw: String? = null
    private var cached: Snapshot? = null
    private var pendingPermit: DispatchPermit? = null
    private var consumedPermit: DispatchPermit? = null

    /** A failed commit may still update SharedPreferences' process map. */
    private fun fence() {
        failed = true
        pendingPermit = null
        consumedPermit = null
    }

    @Synchronized
    fun load(): ReadResult {
        if (failed) return ReadResult.Unavailable
        return try {
            val raw = backend.read()
            if (readOnce) {
                // Only this store instance may mutate its single-process backend.
                if (raw != knownRaw) {
                    fence()
                    ReadResult.Unavailable
                } else cached?.let { ReadResult.Found(it) } ?: ReadResult.Empty
            } else {
                val restored = raw?.let(::decode)
                readOnce = true
                knownRaw = raw
                cached = restored
                restored?.let { ReadResult.Found(it) } ?: ReadResult.Empty
            }
        } catch (_: Exception) {
            fence()
            ReadResult.Unavailable
        }
    }

    /** This isolated adapter deliberately has no reset, clear or implicit replacement. */
    @Synchronized
    fun create(taskId: String, first: VerifiedCheckpointLedger.Identity): WriteResult {
        if (failed) return WriteResult.Unavailable
        if (!TOKEN.matches(taskId)) return WriteResult.Rejected
        return when (load()) {
            ReadResult.Unavailable -> WriteResult.Unavailable
            is ReadResult.Found -> WriteResult.Rejected
            ReadResult.Empty -> {
                val ledger = VerifiedCheckpointLedger.empty().prepare(first) ?: return WriteResult.Rejected
                persist(taskId, 1L, ledger)
            }
        }
    }

    @Synchronized
    fun prepare(expected: Snapshot, identity: VerifiedCheckpointLedger.Identity): WriteResult =
        mutate(expected) { it.prepare(identity) }

    @Synchronized
    fun admit(expected: Snapshot, identity: VerifiedCheckpointLedger.Identity): AdmissionResult =
        when (val result = mutate(expected) { it.admitDispatch(identity) }) {
            WriteResult.Rejected -> AdmissionResult.Rejected
            WriteResult.Unavailable -> AdmissionResult.Unavailable
            is WriteResult.Committed -> AdmissionResult.Granted(
                // One permit in this instance, after commit acknowledgement AND exact readback.
                DispatchPermit(result.snapshot, identity).also { pendingPermit = it }
            )
        }

    /** Must be called immediately before the one intended executor invocation. */
    @Synchronized
    fun consume(permit: DispatchPermit): Boolean {
        if (pendingPermit !== permit) return false
        val current = (load() as? ReadResult.Found)?.snapshot ?: return false
        if (!same(permit.snapshot, current) ||
            current.ledger.steps().lastOrNull()?.let {
                it.identity == permit.identity && it.phase == VerifiedCheckpointLedger.Phase.UNCERTAIN &&
                    it.uncertainty == VerifiedCheckpointLedger.Uncertainty.DISPATCH_ADMITTED
            } != true) return false
        pendingPermit = null
        consumedPermit = permit
        return true
    }

    @Synchronized
    fun verifyLive(expected: Snapshot, proof: VerifiedCheckpointLedger.Proof): WriteResult {
        if (failed) return WriteResult.Unavailable
        val consumed = consumedPermit
        if (consumed == null || !same(consumed.snapshot, expected) ||
            consumed.identity != proof.identity) return WriteResult.Rejected
        return mutate(expected) { it.observeVerified(proof) }
    }

    @Synchronized
    fun reconcileVerified(expected: Snapshot, proof: VerifiedCheckpointLedger.Proof,
                          explicitlyConfirmed: Boolean): WriteResult =
        mutate(expected) { it.reconcileVerified(proof, explicitlyConfirmed) }

    @Synchronized
    fun recordUncertain(expected: Snapshot, identity: VerifiedCheckpointLedger.Identity,
                        reason: VerifiedCheckpointLedger.Uncertainty): WriteResult =
        mutate(expected) { it.recordUncertain(identity, reason) }

    @Synchronized
    fun recordBlocked(expected: Snapshot, identity: VerifiedCheckpointLedger.Identity): WriteResult =
        mutate(expected) { it.recordBlocked(identity) }

    @Synchronized
    fun recordCancelled(expected: Snapshot, identity: VerifiedCheckpointLedger.Identity): WriteResult =
        mutate(expected) { it.recordCancelled(identity) }

    private fun same(left: Snapshot, right: Snapshot): Boolean =
        left.taskId == right.taskId && left.revision == right.revision && left.fingerprint == right.fingerprint

    private fun mutate(expected: Snapshot, change: (VerifiedCheckpointLedger) -> VerifiedCheckpointLedger?): WriteResult {
        val current = when (val loaded = load()) {
            ReadResult.Empty -> return WriteResult.Rejected
            ReadResult.Unavailable -> return WriteResult.Unavailable
            is ReadResult.Found -> loaded.snapshot
        }
        if (!same(expected, current) || current.revision == Long.MAX_VALUE) return WriteResult.Rejected
        val next = change(current.ledger) ?: return WriteResult.Rejected
        return persist(current.taskId, current.revision + 1L, next)
    }

    private fun persist(taskId: String, revision: Long, ledger: VerifiedCheckpointLedger): WriteResult {
        if (failed) return WriteResult.Unavailable
        return try {
            val wire = WireRecord(VERSION, taskId, revision, ledger.steps().map {
                WireStep(it.identity.stepId, it.identity.attemptId, it.phase.name,
                    it.uncertainty?.name, it.verifiedObservationId)
            })
            val raw = JSON.encodeToString(wire)
            check(raw.length <= MAX_CHARS)
            // Do not grant any new effect until this transaction and readback succeed.
            if (!backend.commit(raw) || backend.read() != raw) {
                fence()
                WriteResult.Unavailable
            } else {
                val snapshot = Snapshot(taskId, revision, ledger, digest(raw))
                knownRaw = raw
                readOnce = true
                cached = snapshot
                pendingPermit = null
                consumedPermit = null
                WriteResult.Committed(snapshot)
            }
        } catch (_: Exception) {
            fence()
            WriteResult.Unavailable
        }
    }

    private fun decode(raw: String): Snapshot {
        check(raw.length in 1..MAX_CHARS)
        val wire = JSON.decodeFromString<WireRecord>(raw)
        check(wire.version == VERSION && TOKEN.matches(wire.taskId) && wire.revision > 0L &&
            wire.steps.isNotEmpty() && wire.steps.size <= VerifiedCheckpointLedger.MAX_STEPS)
        val records = wire.steps.map {
            VerifiedCheckpointLedger.Step(
                VerifiedCheckpointLedger.Identity(it.stepId, it.attemptId),
                VerifiedCheckpointLedger.Phase.valueOf(it.phase),
                it.uncertainty?.let { name -> VerifiedCheckpointLedger.Uncertainty.valueOf(name) },
                it.verifiedObservationId
            )
        }
        val ledger = checkNotNull(VerifiedCheckpointLedger.restore(records))
        return Snapshot(wire.taskId, wire.revision, ledger, digest(raw))
    }

    companion object {
        private const val VERSION = 1
        private const val MAX_CHARS = 65_536
        private val TOKEN = Regex("[A-Za-z0-9_-]{1,64}")
        private val JSON = Json { ignoreUnknownKeys = false; encodeDefaults = true }
        private fun digest(raw: String): String = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
