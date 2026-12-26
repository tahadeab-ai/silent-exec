package com.silentexec.android.voice

import java.io.File
import android.content.Context
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** Separate from Agent/Chat ModelCatalog: these .bin files are ASR-only. */
internal enum class VoiceAssetKind { WHISPER_SMALL, SILERO_VAD }

internal data class PinnedVoiceArtifact(
    val kind: VoiceAssetKind,
    val repo: String,
    val revision: String,
    val filename: String,
    val exactBytes: Long,
    val sha256: String,
    val license: String = "MIT"
) {
    init {
        require(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+").matches(repo))
        require(repo.split('/').none { it == "." || it == ".." })
        require(Regex("[0-9a-f]{40}").matches(revision))
        require(Regex("[A-Za-z0-9_-]+[A-Za-z0-9_.-]*\\.bin").matches(filename))
        require(!filename.contains(".."))
        require(exactBytes in 1L..(256L * 1024 * 1024) && Regex("[0-9a-f]{64}").matches(sha256))
        require(license == "MIT")
    }

    val downloadUrl: String
        get() = "https://huggingface.co/$repo/resolve/$revision/$filename"
}

/**
 * Optional, immutable on-device speech asset identities. Do not include these
 * in a model selector or auto-download. The pinned converted-model cards
 * declare MIT; upstream OpenAI Whisper, ggml Whisper and Silero are MIT.
 * Preserve the upstream notices when introducing any distributable library
 * or model installation path.
 *
 * https://huggingface.co/ggerganov/whisper.cpp/blob/fb5ed9369c26eaf08392504d8446da431e0fffb9/README.md
 * https://huggingface.co/ggml-org/whisper-vad/blob/9ffd54a1e1ee413ddf265af9913beaf518d1639b/README.md
 * https://github.com/openai/whisper/blob/v20250625/LICENSE
 * https://github.com/ggml-org/whisper.cpp/blob/2eeeba56e9edd762b4b38467bab96c2517163158/LICENSE
 * https://github.com/snakers4/silero-vad/blob/v5.1.2/LICENSE
 */
internal object WhisperVoiceArtifacts {
    val model = PinnedVoiceArtifact(
        VoiceAssetKind.WHISPER_SMALL,
        "ggerganov/whisper.cpp", "fb5ed9369c26eaf08392504d8446da431e0fffb9",
        "ggml-small-q5_1.bin", 190085487L,
        "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"
    )
    val vad = PinnedVoiceArtifact(
        VoiceAssetKind.SILERO_VAD,
        "ggml-org/whisper-vad", "9ffd54a1e1ee413ddf265af9913beaf518d1639b",
        "ggml-silero-v5.1.2.bin", 885098L,
        "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf"
    )
    val totalBytes: Long get() = model.exactBytes + vad.exactBytes
}

internal sealed interface VoiceArtifactStatus {
    data object NotOptedIn : VoiceArtifactStatus
    data class Missing(val kind: VoiceAssetKind) : VoiceArtifactStatus
    data class WrongSize(val kind: VoiceAssetKind) : VoiceArtifactStatus
    data class WrongDigest(val kind: VoiceAssetKind) : VoiceArtifactStatus
    data object InvalidPath : VoiceArtifactStatus
    data object Unavailable : VoiceArtifactStatus
    /** Verified bytes on disk only. This does NOT authorize a decoder load. */
    data object VerifiedOnDisk : VoiceArtifactStatus
}

/**
 * Worker-only, read-only artifact preflight. Pass Context.filesDir (not an
 * external directory) from a future explicit install/selection owner.
 * Opt-in false performs no disk access. Nothing downloads, creates, repairs,
 * executes or loads files. Paths are fixed, private and separate from LLMs.
 *
 * Verification is a snapshot, not a persistent trust flag. A future installer
 * must serialize atomic file publication and native load, then reverify BOTH
 * files under that same ownership lock immediately before loading them.
 */
internal class VoiceArtifactAdmission(
    private val model: PinnedVoiceArtifact = WhisperVoiceArtifacts.model,
    private val vad: PinnedVoiceArtifact = WhisperVoiceArtifacts.vad
) {
    init {
        require(model.kind == VoiceAssetKind.WHISPER_SMALL && vad.kind == VoiceAssetKind.SILERO_VAD)
        require(model.filename != vad.filename)
    }

    fun inspect(filesDir: File, explicitOptIn: Boolean = false): VoiceArtifactStatus {
        if (!explicitOptIn) return VoiceArtifactStatus.NotOptedIn
        return try {
            inspectPrivateDirectory(filesDir)
        } catch (_: IOException) {
            VoiceArtifactStatus.Unavailable
        } catch (_: SecurityException) {
            VoiceArtifactStatus.Unavailable
        } catch (_: UnsupportedOperationException) {
            // A filesystem without no-follow opens is not an admitted source.
            VoiceArtifactStatus.Unavailable
        }
    }

    private fun inspectPrivateDirectory(filesDir: File): VoiceArtifactStatus {
        val canonicalRoot = filesDir.canonicalFile
        if (!canonicalRoot.isDirectory) return VoiceArtifactStatus.Unavailable
        val folder = File(canonicalRoot, DIRECTORY)
        if (Files.isSymbolicLink(folder.toPath()) || folder.canonicalFile != folder) {
            return VoiceArtifactStatus.InvalidPath
        }
        if (!folder.exists()) return VoiceArtifactStatus.Missing(vad.kind)
        if (!folder.isDirectory) return VoiceArtifactStatus.InvalidPath

        // Check the small VAD first; never hash a 190 MB artifact if its
        // companion is missing, the path is unsafe, or either size is wrong.
        val artifacts = listOf(vad, model)
        val files = artifacts.map { artifact ->
            val file = File(folder, artifact.filename)
            if (Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file) {
                return VoiceArtifactStatus.InvalidPath
            }
            if (!file.exists()) return VoiceArtifactStatus.Missing(artifact.kind)
            if (!file.isFile) return VoiceArtifactStatus.InvalidPath
            if (file.length() != artifact.exactBytes) return VoiceArtifactStatus.WrongSize(artifact.kind)
            file
        }
        for ((index, artifact) in artifacts.withIndex()) {
            val file = files[index]
            val status = boundedHash(file, artifact)
            if (status != VoiceArtifactStatus.VerifiedOnDisk) return status
        }
        return VoiceArtifactStatus.VerifiedOnDisk
    }

    private fun boundedHash(file: File, artifact: PinnedVoiceArtifact): VoiceArtifactStatus {
        val parent = file.parentFile ?: return VoiceArtifactStatus.InvalidPath
        if (Files.isSymbolicLink(parent.toPath()) || parent.canonicalFile != parent ||
            Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file) {
            return VoiceArtifactStatus.InvalidPath
        }
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        try {
            Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                var remaining = artifact.exactBytes
                while (remaining > 0) {
                    val requested = minOf(remaining, buffer.size.toLong()).toInt()
                    val count = input.read(buffer, 0, requested)
                    if (count <= 0) return VoiceArtifactStatus.WrongSize(artifact.kind)
                    md.update(buffer, 0, count)
                    remaining -= count
                }
                // Also catch growth after the metadata check without hashing
                // an unbounded file.
                if (input.read() != -1) return VoiceArtifactStatus.WrongSize(artifact.kind)
            }
        } finally {
            buffer.fill(0)
        }
        if (Files.isSymbolicLink(parent.toPath()) || parent.canonicalFile != parent ||
            Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file) {
            return VoiceArtifactStatus.InvalidPath
        }
        if (!file.isFile || file.length() != artifact.exactBytes) return VoiceArtifactStatus.WrongSize(artifact.kind)
        val observed = md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return if (observed == artifact.sha256) VoiceArtifactStatus.VerifiedOnDisk
        else VoiceArtifactStatus.WrongDigest(artifact.kind)
    }

    companion object {
        const val DIRECTORY = "offline-voice"
    }
}

/** Product-facing entry can only resolve the app's private files directory. */
internal object WhisperVoiceArtifactAdmission {
    fun inspect(context: Context, explicitOptIn: Boolean = false): VoiceArtifactStatus {
        if (!explicitOptIn) return VoiceArtifactStatus.NotOptedIn
        return VoiceArtifactAdmission().inspect(context.applicationContext.filesDir, explicitOptIn = true)
    }
}
