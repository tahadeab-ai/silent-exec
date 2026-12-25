package com.silentexec.android.voice

import android.content.Context
import android.os.Looper
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Publication and native load share the same process gate, not a native LLM lease. */
internal class VoiceAssetAccessGate {
    enum class Mode { INSTALL, LOAD }
    sealed interface Admission {
        data class Accepted(val lease: Lease) : Admission
        data object Busy : Admission
        data object Quarantined : Admission
    }

    private val lock = Any()
    private var token: Any? = null
    private var poisoned = false

    fun acquire(mode: Mode): Admission = synchronized(lock) {
        if (poisoned) return@synchronized Admission.Quarantined
        if (token != null) return@synchronized Admission.Busy
        val current = Any()
        token = current
        Admission.Accepted(Lease(this, current, mode))
    }

    private fun isCurrent(current: Any): Boolean = synchronized(lock) { token === current && !poisoned }

    private fun finish(current: Any, cleanupConfirmed: Boolean) = synchronized(lock) {
        if (token !== current) return@synchronized
        if (!cleanupConfirmed) poisoned = true
        token = null
    }

    internal class Lease internal constructor(
        private val gate: VoiceAssetAccessGate,
        private val token: Any,
        val mode: Mode
    ) {
        private val finished = AtomicBoolean(false)
        fun isActive(): Boolean = !finished.get() && gate.isCurrent(token)
        fun finish(cleanupConfirmed: Boolean) {
            if (finished.compareAndSet(false, true)) gate.finish(token, cleanupConfirmed)
        }
    }
}

/**
 * One explicit local install request. Cancellation wins before the atomic
 * publication boundary; once publication is committed it cannot be revoked.
 * Cancelling does not release the writer's lease or interrupt provider IO.
 */
internal class VoiceAssetInstallRequest {
    private enum class State { NEW, COPYING, CANCELLED, PUBLISHING, FINISHED }
    private val state = AtomicReference(State.NEW)

    internal fun start(): Boolean = state.compareAndSet(State.NEW, State.COPYING)
    internal fun isCancelled(): Boolean = state.get() == State.CANCELLED
    internal fun beginPublication(): Boolean = state.compareAndSet(State.COPYING, State.PUBLISHING)
    internal fun finished() { state.set(State.FINISHED) }

    fun cancel(): Boolean {
        while (true) {
            val current = state.get()
            if (current != State.NEW && current != State.COPYING) return false
            if (state.compareAndSet(current, State.CANCELLED)) return true
        }
    }
}

internal sealed interface VoiceAssetInstallOutcome {
    data object NotOptedIn : VoiceAssetInstallOutcome
    data object Busy : VoiceAssetInstallOutcome
    data object Quarantined : VoiceAssetInstallOutcome
    data object Cancelled : VoiceAssetInstallOutcome
    data object StaleRequest : VoiceAssetInstallOutcome
    data object AlreadyInstalled : VoiceAssetInstallOutcome
    /** Never overwrite an existing invalid or incomplete destination. */
    data class ExistingDestination(val status: VoiceArtifactStatus) : VoiceAssetInstallOutcome
    data class InvalidAsset(val status: VoiceArtifactStatus) : VoiceAssetInstallOutcome
    data object Installed : VoiceAssetInstallOutcome
    data object Unavailable : VoiceAssetInstallOutcome
    data object CleanupUncertain : VoiceAssetInstallOutcome
}

internal sealed interface VoiceAssetLoadAdmission {
    data object NotOptedIn : VoiceAssetLoadAdmission
    data object Busy : VoiceAssetLoadAdmission
    data object Quarantined : VoiceAssetLoadAdmission
    data class Invalid(val status: VoiceArtifactStatus) : VoiceAssetLoadAdmission
    data class Ready(val lease: VerifiedVoiceAssetLease) : VoiceAssetLoadAdmission
}

/**
 * Validated immutable pair for the current worker. Keep this reservation
 * through native model/VAD cleanup, not just file open or UI cancellation.
 * This is NOT an exclusive LLM/native-runtime permit; both are required.
 */
internal class VerifiedVoiceAssetLease internal constructor(
    private val lease: VoiceAssetAccessGate.Lease,
    private val folder: File,
    private val model: PinnedVoiceArtifact,
    private val vad: PinnedVoiceArtifact
) {
    private val worker = Thread.currentThread()

    fun isActiveOnCurrentWorker(): Boolean = worker === Thread.currentThread() && lease.isActive()

    fun modelFile(): File {
        check(isActiveOnCurrentWorker()) { "Voice asset lease unavailable" }
        return File(folder, model.filename)
    }

    fun vadFile(): File {
        check(isActiveOnCurrentWorker()) { "Voice asset lease unavailable" }
        return File(folder, vad.filename)
    }

    /**
     * Only the actual worker may attest cleanup (or that no native asset was
     * opened). Never release this gate on UI Stop or merely a canceled job.
     */
    fun finish(confirmedReleased: Boolean): Boolean {
        if (!isActiveOnCurrentWorker()) return false
        lease.finish(confirmedReleased)
        return true
    }
}

/**
 * Bounded explicit private-pair publication and verified loading ownership.
 * No URI/UI/network/native operations are performed here. Input factories
 * must be explicitly selected local streams; the app wrapper passes filesDir.
 * A potentially blocked provider read holds only this asset gate, never the
 * process-native LLM lease. All in-app voice writers/loaders must use it.
 */
internal class VoiceAssetStore(
    private val model: PinnedVoiceArtifact = WhisperVoiceArtifacts.model,
    private val vad: PinnedVoiceArtifact = WhisperVoiceArtifacts.vad,
    private val gate: VoiceAssetAccessGate = VoiceAssetAccessGate()
) {
    private val verifier = VoiceArtifactAdmission(model, vad)

    init {
        require(model.exactBytes <= MAX_PAIR_BYTES - vad.exactBytes)
    }

    fun acquireVerifiedLoad(filesDir: File, explicitOptIn: Boolean): VoiceAssetLoadAdmission {
        if (!explicitOptIn) return VoiceAssetLoadAdmission.NotOptedIn
        val access = when (val admission = gate.acquire(VoiceAssetAccessGate.Mode.LOAD)) {
            VoiceAssetAccessGate.Admission.Busy -> return VoiceAssetLoadAdmission.Busy
            VoiceAssetAccessGate.Admission.Quarantined -> return VoiceAssetLoadAdmission.Quarantined
            is VoiceAssetAccessGate.Admission.Accepted -> admission.lease
        }
        var handedOff = false
        try {
            val status = verifier.inspect(filesDir, explicitOptIn = true)
            if (status != VoiceArtifactStatus.VerifiedOnDisk) return VoiceAssetLoadAdmission.Invalid(status)
            val folder = File(filesDir.canonicalFile, VoiceArtifactAdmission.DIRECTORY)
            if (!isSafeDirectory(folder)) return VoiceAssetLoadAdmission.Invalid(VoiceArtifactStatus.InvalidPath)
            val pair = VerifiedVoiceAssetLease(access, folder, model, vad)
            handedOff = true
            return VoiceAssetLoadAdmission.Ready(pair)
        } catch (_: IOException) {
            return VoiceAssetLoadAdmission.Invalid(VoiceArtifactStatus.Unavailable)
        } catch (_: SecurityException) {
            return VoiceAssetLoadAdmission.Invalid(VoiceArtifactStatus.Unavailable)
        } finally {
            // No native load was performed here. Only the returned worker
            // keeps the gate through its actual native context lifetime.
            if (!handedOff) access.finish(cleanupConfirmed = true)
        }
    }

    fun installPrivatePair(
        filesDir: File,
        explicitOptIn: Boolean,
        request: VoiceAssetInstallRequest,
        openModel: () -> InputStream,
        openVad: () -> InputStream
    ): VoiceAssetInstallOutcome {
        if (!explicitOptIn) return VoiceAssetInstallOutcome.NotOptedIn
        if (!request.start()) return if (request.isCancelled()) VoiceAssetInstallOutcome.Cancelled
            else VoiceAssetInstallOutcome.StaleRequest
        val access = when (val admission = gate.acquire(VoiceAssetAccessGate.Mode.INSTALL)) {
            VoiceAssetAccessGate.Admission.Busy -> {
                request.finished()
                return VoiceAssetInstallOutcome.Busy
            }
            VoiceAssetAccessGate.Admission.Quarantined -> {
                request.finished()
                return VoiceAssetInstallOutcome.Quarantined
            }
            is VoiceAssetAccessGate.Admission.Accepted -> admission.lease
        }

        var stageRoot: File? = null
        var stageCreationAttempted = false
        var published = false
        var publicationUncertain = false
        var result: VoiceAssetInstallOutcome = VoiceAssetInstallOutcome.Unavailable
        try {
            result = run {
                if (request.isCancelled()) return@run VoiceAssetInstallOutcome.Cancelled
                val root = filesDir.canonicalFile
                if (!root.isDirectory) return@run VoiceAssetInstallOutcome.Unavailable
                val target = File(root, VoiceArtifactAdmission.DIRECTORY)
                if (existsNoFollow(target)) {
                    val status = verifier.inspect(root, explicitOptIn = true)
                    if (request.isCancelled()) return@run VoiceAssetInstallOutcome.Cancelled
                    return@run if (status == VoiceArtifactStatus.VerifiedOnDisk) VoiceAssetInstallOutcome.AlreadyInstalled
                        else VoiceAssetInstallOutcome.ExistingDestination(status)
                }
                if (!definitelyAbsent(target)) return@run VoiceAssetInstallOutcome.Unavailable
                if (target.canonicalFile != target) return@run VoiceAssetInstallOutcome.InvalidAsset(VoiceArtifactStatus.InvalidPath)

                stageCreationAttempted = true
                val created = Files.createTempDirectory(root.toPath(), STAGE_PREFIX).toFile()
                stageRoot = created
                check(created.parentFile == root && isSafeDirectory(created))
                val folder = File(created, VoiceArtifactAdmission.DIRECTORY)
                Files.createDirectory(folder.toPath())
                check(isSafeDirectory(folder))

                // Stage the small companion first. Both are private and never
                // visible at the final voice directory during provider reads.
                val vadStatus = copyBounded(vad, File(folder, vad.filename), request, openVad)
                if (request.isCancelled()) return@run VoiceAssetInstallOutcome.Cancelled
                if (vadStatus != VoiceArtifactStatus.VerifiedOnDisk) return@run VoiceAssetInstallOutcome.InvalidAsset(vadStatus)
                val modelStatus = copyBounded(model, File(folder, model.filename), request, openModel)
                if (request.isCancelled()) return@run VoiceAssetInstallOutcome.Cancelled
                if (modelStatus != VoiceArtifactStatus.VerifiedOnDisk) return@run VoiceAssetInstallOutcome.InvalidAsset(modelStatus)

                val verified = verifier.inspect(created, explicitOptIn = true)
                if (verified != VoiceArtifactStatus.VerifiedOnDisk) return@run VoiceAssetInstallOutcome.InvalidAsset(verified)
                if (!request.beginPublication()) return@run VoiceAssetInstallOutcome.Cancelled
                // No replacing a pre-existing target. All in-app publishers
                // serialize on this gate; the directory is private, and the
                // stage is on the same filesystem. No non-atomic fallback.
                if (existsNoFollow(target)) return@run VoiceAssetInstallOutcome.ExistingDestination(
                    verifier.inspect(root, explicitOptIn = true)
                )
                if (!definitelyAbsent(target)) return@run VoiceAssetInstallOutcome.Unavailable
                publicationUncertain = true
                try {
                    Files.move(folder.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    published = true
                } catch (failure: Throwable) {
                    // If the move's outcome cannot be determined, preserve
                    // the target and quarantine. Never delete or replace it.
                    // Only definite absent target + intact owned source allow
                    // ordinary cleanup after an unsuccessful rename.
                    publicationUncertain = !(definitelyAbsent(target) && isSafeDirectory(folder))
                    throw failure
                }
                val confirmed = verifier.inspect(root, explicitOptIn = true)
                if (confirmed != VoiceArtifactStatus.VerifiedOnDisk) {
                    return@run VoiceAssetInstallOutcome.CleanupUncertain
                }
                publicationUncertain = false
                VoiceAssetInstallOutcome.Installed
            }
        } catch (failure: Exception) {
            result = if (request.isCancelled()) VoiceAssetInstallOutcome.Cancelled
                else VoiceAssetInstallOutcome.Unavailable
        } finally {
            val clean = stageRoot?.let { cleanupOwnStage(it, published) } ?: !stageCreationAttempted
            request.finished()
            access.finish(cleanupConfirmed = clean && !publicationUncertain)
            if (!clean || publicationUncertain) result = VoiceAssetInstallOutcome.CleanupUncertain
        }
        return result
    }

    private fun copyBounded(
        artifact: PinnedVoiceArtifact,
        destination: File,
        request: VoiceAssetInstallRequest,
        open: () -> InputStream
    ): VoiceArtifactStatus {
        if (request.isCancelled()) return VoiceArtifactStatus.Unavailable
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        try {
            open().use { input ->
                FileChannel.open(
                    destination.toPath(),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
                ).use { output ->
                    var remaining = artifact.exactBytes
                    while (remaining > 0) {
                        if (request.isCancelled()) return VoiceArtifactStatus.Unavailable
                        val requested = minOf(remaining, buffer.size.toLong()).toInt()
                        val count = input.read(buffer, 0, requested)
                        if (request.isCancelled()) return VoiceArtifactStatus.Unavailable
                        if (count <= 0 || count > requested) return VoiceArtifactStatus.WrongSize(artifact.kind)
                        val pending = ByteBuffer.wrap(buffer, 0, count)
                        while (pending.hasRemaining()) {
                            if (request.isCancelled()) return VoiceArtifactStatus.Unavailable
                            if (output.write(pending) <= 0) throw IOException("Voice asset write made no progress")
                        }
                        md.update(buffer, 0, count)
                        remaining -= count
                    }
                    if (request.isCancelled()) return VoiceArtifactStatus.Unavailable
                    if (input.read() != -1) return VoiceArtifactStatus.WrongSize(artifact.kind)
                    if (request.isCancelled()) return VoiceArtifactStatus.Unavailable
                    // Flush this verified-size staged file before directory
                    // publication. This is NOT a parent-directory fsync or
                    // proof of power-loss durability; both files are still
                    // hash-verified under the load lease on every load.
                    output.force(true)
                    if (request.isCancelled()) return VoiceArtifactStatus.Unavailable
                }
            }
        } finally { buffer.fill(0) }
        val digest = md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return if (digest == artifact.sha256) VoiceArtifactStatus.VerifiedOnDisk
        else VoiceArtifactStatus.WrongDigest(artifact.kind)
    }

    /** Delete only known children within this request's unique stage. */
    private fun cleanupOwnStage(root: File, published: Boolean): Boolean = try {
        if (!isSafeDirectory(root) || !root.name.startsWith(STAGE_PREFIX)) false
        else {
            val folder = File(root, VoiceArtifactAdmission.DIRECTORY)
            var safe = true
            if (existsNoFollow(folder)) {
                if (published || !isSafeDirectory(folder)) safe = false
                else {
                    val children = folder.listFiles()
                    if (children == null || children.any {
                            it.name != model.filename && it.name != vad.filename
                        }) safe = false
                    else for (child in children) {
                        if (Files.isSymbolicLink(child.toPath()) || child.canonicalFile != child || !child.isFile) {
                            safe = false
                            break
                        }
                        Files.delete(child.toPath())
                    }
                    if (safe) Files.delete(folder.toPath())
                }
            }
            if (!safe) false
            else {
                val remaining = root.listFiles()
                if (remaining == null || remaining.isNotEmpty()) false
                else { Files.delete(root.toPath()); true }
            }
        }
    } catch (_: Exception) { false }

    private fun existsNoFollow(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun definitelyAbsent(file: File): Boolean = Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun isSafeDirectory(file: File): Boolean =
        !Files.isSymbolicLink(file.toPath()) && file.canonicalFile == file && file.isDirectory

    companion object {
        private const val MAX_PAIR_BYTES = 256L * 1024 * 1024
        private const val STAGE_PREFIX = ".voice-install-"
    }
}

/** One process-wide gate, only app-private filesDir and no network or native call. */
internal object WhisperVoiceAssetStore {
    private val store = VoiceAssetStore()

    fun acquireVerifiedLoad(context: Context, explicitOptIn: Boolean): VoiceAssetLoadAdmission {
        if (!explicitOptIn) return VoiceAssetLoadAdmission.NotOptedIn
        if (Looper.myLooper() == Looper.getMainLooper()) return VoiceAssetLoadAdmission.Invalid(VoiceArtifactStatus.Unavailable)
        return store.acquireVerifiedLoad(context.applicationContext.filesDir, explicitOptIn = true)
    }

    fun installPrivatePair(
        context: Context,
        explicitOptIn: Boolean,
        request: VoiceAssetInstallRequest,
        openModel: () -> InputStream,
        openVad: () -> InputStream
    ): VoiceAssetInstallOutcome {
        if (!explicitOptIn) return VoiceAssetInstallOutcome.NotOptedIn
        if (Looper.myLooper() == Looper.getMainLooper()) return VoiceAssetInstallOutcome.Unavailable
        return store.installPrivatePair(context.applicationContext.filesDir, true, request, openModel, openVad)
    }
}
