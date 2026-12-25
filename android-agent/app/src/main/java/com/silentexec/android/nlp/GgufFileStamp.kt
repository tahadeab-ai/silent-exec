package com.silentexec.android.nlp

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** A lightweight reload hint for the observed file, never a model-integrity check. */
internal data class GgufFileStamp(
    val canonicalPath: String,
    val size: Long,
    val modified: FileTime,
    val fileKey: Any?
) {
    companion object {
        fun read(file: File): GgufFileStamp? = runCatching {
            val canonical = file.canonicalFile
            val attrs = Files.readAttributes(canonical.toPath(), BasicFileAttributes::class.java)
            if (!attrs.isRegularFile || attrs.size() <= 0L) null
            else GgufFileStamp(canonical.path, attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
        }.getOrNull()
    }
}
