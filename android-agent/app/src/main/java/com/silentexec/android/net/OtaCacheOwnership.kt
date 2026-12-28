package com.silentexec.android.net

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Names distinguish never-granted stages from potentially installer-owned paths. */
internal class OtaCacheOwnership(private val directory: File,
    private val remove: (File) -> Boolean = { file ->
        Files.deleteIfExists(file.toPath())
        Files.notExists(file.toPath(), NOFOLLOW_LINKS)
    }) {
    private val unhanded = Regex("ota-v2-[1-9][0-9]{0,9}-[0-9a-f]{64}-[0-9a-f-]{36}\\.(?:part|ready)\\.apk")
    private val protected = Regex("ota-v2-([1-9][0-9]{0,9})-([0-9a-f]{64})\\.handoff\\.apk")
    data class Stage(val part: File, val ready: File)
    data class Obsolete(val file: File, val code: Long, val hash: String)

    fun newStage(manifest: OtaManifest): Stage {
        val name = "ota-v2-${manifest.versionCode}-${manifest.sha256}-${UUID.randomUUID()}"
        return Stage(File(directory, "$name.part.apk"), File(directory, "$name.ready.apk"))
    }
    fun handoff(manifest: OtaManifest) =
        File(directory, "ota-v2-${manifest.versionCode}-${manifest.sha256}.handoff.apk")

    /** Resolver constructs/queries the exact URI; it must not grant or launch it.
     * No protected path is created until a unique trusted target is available.
     */
    fun <T : Any> resolveThenProtect(file: File, manifest: OtaManifest, alreadyProtected: Boolean,
        resolve: (File) -> T?): Pair<File, T>? {
        val target = handoff(manifest)
        if (alreadyProtected) require(file == target)
        else require(Files.notExists(target.toPath(), NOFOLLOW_LINKS) && unhanded.matches(file.name) && file.parentFile == directory)
        val intent = resolve(target) ?: return null
        if (!alreadyProtected) Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return target to intent
    }

    // Keep old/unknown OTA filenames in the cap, but do not delete them.
    fun countStages() = directory.listFiles().orEmpty().count { it.name.startsWith("ota-") }
    fun unhandedFromPriorProcess() = directory.listFiles().orEmpty().filter { unhanded.matches(it.name) }
    fun obsoleteProtected(installedCode: Long): List<Obsolete> =
        directory.listFiles().orEmpty().mapNotNull { obsoleteCandidate(it, installedCode) }

    private fun obsoleteCandidate(file: File, installedCode: Long): Obsolete? {
        val match = protected.matchEntire(file.name) ?: return null
        val code = match.groupValues[1].toLongOrNull() ?: return null
        return if (code <= installedCode) Obsolete(file, code, match.groupValues[2]) else null
    }

    /** Missing is harmless; an inaccessible, aliased, or non-directory cache is not.
     * The immediate parent is the app's cache directory; Android may provide a
     * legitimate system alias higher in the path, so compare canonical children
     * against that trusted parent, not an assumed absolute system path.
     */
    private fun directoryPresent(): Boolean {
        val parent = requireNotNull(directory.absoluteFile.parentFile)
        if (Files.notExists(parent.toPath(), NOFOLLOW_LINKS)) return false
        require(Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS))
        if (Files.notExists(directory.toPath(), NOFOLLOW_LINKS)) return false
        require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) &&
            directory.canonicalFile.parentFile == parent.canonicalFile &&
            directory.canonicalFile.name == directory.name)
        return true
    }

    private fun directChild(file: File): Boolean =
        file.absoluteFile.parentFile == directory.absoluteFile &&
            file.canonicalFile.parentFile == directory.canonicalFile &&
            file.canonicalFile.name == file.name

    private fun readableRegularChild(file: File): Boolean =
        directoryPresent() && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && directChild(file)

    /** Prior-process cleanup with caller-owned installed identity and exact archive proof.
     * The caller serializes all cache operations and supplies a cancellation/deadline checkpoint.
     */
    fun maintainPriorProcess(installedCode: Long, checkpoint: () -> Unit,
        verifiedObsolete: (Obsolete) -> Boolean): List<File> {
        checkpoint()
        if (!directoryPresent()) return emptyList()
        val entries = requireNotNull(directory.listFiles())
        val failures = entries.filter { unhanded.matches(it.name) }.flatMap { file ->
            checkpoint()
            deleteUnhanded(listOf(file))
        }
        if (failures.isNotEmpty()) return failures
        entries.mapNotNull { obsoleteCandidate(it, installedCode) }.forEach { obsolete ->
            checkpoint()
            // Never pass a symbolic link or noncanonical/nonregular path to
            // archiveIdentity or fileHash. Leave its name in protected capacity.
            if (readableRegularChild(obsolete.file) && verifiedObsolete(obsolete)) {
                checkpoint()
                // A failed protected deletion remains conservatively counted.
                deleteConfirmedObsolete(obsolete.file)
            }
        }
        return emptyList()
    }

    /** Refuse all paths except exact never-shared OTA stage names in this cache. */
    fun deleteUnhanded(files: List<File>): List<File> =
        files.distinct().filterNot { safeDelete(it, unhanded) }

    // Caller must independently verify actual package, pinned signer, exact code/hash,
    // and prove a newer/equal installed version on a different process.
    fun deleteConfirmedObsolete(file: File): Boolean = safeDelete(file, protected)

    private fun safeDelete(file: File, pattern: Regex): Boolean = runCatching {
        if (!pattern.matches(file.name) || file.absoluteFile.parentFile != directory.absoluteFile) return@runCatching false
        if (!directoryPresent()) return@runCatching true
        !Files.isSymbolicLink(file.toPath()) && directChild(file) &&
            (Files.notExists(file.toPath(), NOFOLLOW_LINKS) || (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && remove(file) && Files.notExists(file.toPath(), NOFOLLOW_LINKS)))
    }.getOrDefault(false)
}
