package com.silentexec.android.nlp

import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService

// GgufFileStamp is a format-agnostic filesystem snapshot (canonical path,
// size, modification time and inode key), not content integrity or validation
// of the LiteRT container. Native initialization still decides format support.
internal fun liteRtModelStamp(file: File): GgufFileStamp? =
    runCatching {
        if (ModelRuntimeType.fromFilename(file.name) != ModelRuntimeType.LITERT_LM || !file.canRead()) null
        else GgufFileStamp.read(file)
    }.getOrNull()

/** A selection is ready only if the observed file is the loaded engine's exact stamp. */
internal fun ensureSelectedLiteRtModel(
    file: File,
    loadedStamp: () -> GgufFileStamp?,
    load: (GgufFileStamp) -> Boolean
): Boolean {
    val expected = liteRtModelStamp(file) ?: return false
    if (loadedStamp() != expected && !load(expected)) return false
    return loadedStamp() == expected && liteRtModelStamp(file) == expected
}

// Model preparation has an outer cancellable waiter and this dedicated
// runtime worker. Interrupting the former must not release its ownership
// lease while a native initialization or close is still executing.
private val activeLiteRtWorker = ThreadLocal<ExecutorService>()

internal fun <T> awaitLiteRtWorker(executor: ExecutorService, operation: () -> T): T {
    // A token callback must not recursively queue an operation and wait for
    // the same single worker that is currently running that callback.
    check(activeLiteRtWorker.get() !== executor) { "Recursive LiteRT runtime operation" }
    val future = executor.submit(Callable {
        val previous = activeLiteRtWorker.get()
        activeLiteRtWorker.set(executor)
        try {
            operation()
        } finally {
            if (previous == null) activeLiteRtWorker.remove() else activeLiteRtWorker.set(previous)
        }
    })
    var interrupted = false
    try {
        while (true) {
            try {
                return future.get()
            } catch (_: InterruptedException) {
                interrupted = true
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

// Keep the suspending stream in a local event loop on the already occupied
// runtime worker. Dispatching runBlocking to that same executor would deadlock;
// launching a coroutine on its dispatcher would allow queued close/load jobs
// to run whenever the stream suspends.
internal fun <T> awaitLiteRtStream(executor: ExecutorService, operation: suspend () -> T): T =
    awaitLiteRtWorker(executor) { runBlocking { operation() } }
