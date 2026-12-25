package com.silentexec.android.net

import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

internal class ModelImportCleanupException : IOException("Temporary model import file could not be removed")

internal fun requireModelImportActive(cancelled: () -> Boolean) {
    if (cancelled()) throw IOException("Model import cancelled")
}

/** Temporary resolver grant is used only by this worker; never persist it. */
internal fun cancellableModelInput(input: InputStream, cancelled: () -> Boolean): InputStream =
    object : FilterInputStream(input) {
        override fun read(): Int {
            requireModelImportActive(cancelled)
            return super.read()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            requireModelImportActive(cancelled)
            return super.read(buffer, offset, length)
        }
    }

/**
 * Install only a fully copied, nonempty file. Stage beside destination so the
 * move stays on its filesystem. The retained process owner serializes import,
 * removal and downloads; the move never requests replacement of an existing
 * model. This is copy integrity, not inference/model-format verification.
 */
internal fun installNewModelFile(
    directory: File,
    filename: String,
    cancelled: () -> Boolean,
    openInput: () -> InputStream
): File {
    require(filename == File(filename).name && filename.isNotBlank())
    requireModelImportActive(cancelled)
    val destination = File(directory, filename)
    check(!destination.exists()) { "A model with this filename already exists" }
    val staged = File.createTempFile("model-import-", ".part", directory)
    try {
        cancellableModelInput(openInput(), cancelled).use { input ->
            staged.outputStream().use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        requireModelImportActive(cancelled)
        check(staged.length() > 0) { "Selected model file is empty" }
        check(!destination.exists()) { "A model with this filename already exists" }
        // Same directory, no REPLACE_EXISTING and no deletion of the old model.
        Files.move(staged.toPath(), destination.toPath())
        return destination
    } finally {
        if (staged.exists() && !staged.delete()) throw ModelImportCleanupException()
    }
}
