package com.silentexec.android

import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.ModelReleaseItem
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.ModelCardState
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Actual HTTP transfer + retained lifecycle, never a native model/inference. */
class RetainedModelDownloadFixtureTest {
    @Test fun recreatedActivityCanPauseAndCancelTheSameTransferOwner() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("retainedModelDownloadFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        assertNull(checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork)
        val filename = "retained-download-fixture.gguf"
        val body = ByteArray(256 * 1024) { (it % 251).toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val started = List(2) { CountDownLatch(1) }
        val release = List(2) { CountDownLatch(1) }
        val offsets = IntArray(2)
        val server = FutureTask(Callable {
            listener.soTimeout = 25_000
            repeat(2) { attempt ->
                repeat(2) { request ->
                    listener.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = DataInputStream(socket.getInputStream().buffered())
                        @Suppress("DEPRECATION")
                        fun line(): String = input.readLine() ?: error("Unexpected end of fixture request")
                        val first = line()
                        check(first.startsWith(if (request == 0) "HEAD /fixture " else "GET /fixture "))
                        var range: Int? = null
                        var ended = false
                        repeat(64) {
                            if (!ended) {
                                val header = line()
                                if (header.isEmpty()) ended = true
                                else {
                                    check(!header.startsWith("Authorization:", ignoreCase = true))
                                    if (header.startsWith("Range:", ignoreCase = true)) {
                                        range = header.substringAfter("bytes=").substringBefore('-').toInt()
                                    }
                                }
                            }
                        }
                        check(ended)
                        val out = socket.getOutputStream()
                        if (request == 0) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nETag: fixture-v1\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                        } else {
                            val offset = range ?: 0
                            offsets[attempt] = offset
                            check(if (attempt == 0) offset == 0 else offset in 1 until body.size - 65536)
                            val status = if (range == null) "200 OK" else "206 Partial Content"
                            val contentRange = if (range == null) "" else "Content-Range: bytes $offset-${body.lastIndex}/${body.size}\r\n"
                            out.write("HTTP/1.1 $status\r\nContent-Length: ${body.size - offset}\r\n${contentRange}Connection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.write(body, offset, 65536)
                            out.flush()
                            started[attempt].countDown()
                            check(release[attempt].await(25, TimeUnit.SECONDS))
                            // The client may close immediately upon observing
                            // the control. A short write is not test failure.
                            runCatching { out.write(body, offset + 65536, body.size - offset - 65536); out.flush() }
                        }
                    }
                }
            }
            true
        })
        Thread(server, "retained-download-loopback").apply { isDaemon = true; start() }
        val start = MainActivity::class.java.getDeclaredMethod("startModelDownload", ModelCardState::class.java).apply { isAccessible = true }
        val refresh = MainActivity::class.java.getDeclaredMethod("refreshModelsList").apply { isAccessible = true }
        val item = ModelReleaseItem("fixture", filename, body.size.toLong(), "http://127.0.0.1:${listener.localPort}/fixture", null, expectedSha256 = hash)
        val card = ModelCardState(item, isDownloaded = false, isActive = false)
        var owner: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        lateinit var part: File
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("retained_model_download", value) })
        fun await(label: String, predicate: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < until) {
                var ready = false
                inst.runOnMainSync { ready = predicate() }
                if (ready) return
                SystemClock.sleep(50)
            }
            throw AssertionError(label)
        }
        fun currentCard() = vm.uiState.models.single { it.release.filename == filename }
        try {
            owner = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            val first = checkNotNull(owner)
            inst.runOnMainSync {
                vm = ViewModelProvider(first)[SilentExecSessionViewModel::class.java]
                part = File(vm.modelDownloader(context).modelsDir, "$filename.part")
                assertFalse(part.exists())
                assertFalse(vm.modelDownloader(context).getModelFile(filename).exists())
            }
            await("Runtime must be admitted and idle") { vm.hasRuntimeAdmission() && !vm.agentModelWork.hasOutstandingWork() }
            val downloader = vm.modelDownloader(context)
            inst.runOnMainSync {
                vm.uiState.models.add(0, card)
                start.invoke(first, card)
                assertTrue(vm.isDownloadActive(filename))
                assertTrue(vm.agentModelWork.hasOutstandingWork())
            }
            assertTrue(started[0].await(15, TimeUnit.SECONDS))
            await("First actual bytes not written") { part.length() >= 65536 }
            fun recreate(old: MainActivity): MainActivity {
                inst.runOnMainSync { old.recreate() }
                await("No recreated admitted Activity") {
                    MainActivity.activeInstance?.let { it !== old && !it.isDestroyed } == true
                }
                val next = checkNotNull(MainActivity.activeInstance)
                owner = next
                inst.runOnMainSync {
                    val retained = ViewModelProvider(next)[SilentExecSessionViewModel::class.java]
                    assertSame(vm, retained)
                    assertSame(downloader, retained.modelDownloader(context))
                    refresh.invoke(next)
                    assertEquals(DownloadStatus.DOWNLOADING, currentCard().status)
                    assertTrue(retained.agentModelWork.hasOutstandingWork())
                }
                return next
            }
            val second = recreate(first)
            inst.runOnMainSync {
                vm.pauseModelDownload(filename) // exact control callback target
                assertTrue(downloader.isPaused(filename))
                assertEquals(DownloadStatus.PAUSED, currentCard().status)
                assertTrue("Pause must not release actual worker lease", vm.agentModelWork.hasOutstandingWork())
            }
            mark("same_retained_downloader_pause_holds_actual_lease")
            release[0].countDown()
            await("Paused real worker did not return") { !vm.isDownloadActive(filename) && !vm.agentModelWork.hasOutstandingWork() }
            val pausedBytes = part.length()
            assertTrue(pausedBytes in 65536L until body.size.toLong())
            inst.runOnMainSync {
                assertEquals(DownloadStatus.PAUSED, currentCard().status)
                assertFalse(downloader.getModelFile(filename).exists())
                start.invoke(second, currentCard())
            }
            assertTrue(started[1].await(15, TimeUnit.SECONDS))
            assertEquals(pausedBytes, offsets[1].toLong())
            await("Resumed actual bytes not written") { part.length() > pausedBytes }
            recreate(second)
            inst.runOnMainSync {
                vm.cancelModelDownload(filename)
                assertTrue(downloader.isCancelled(filename))
                assertTrue("Cancel must not release actual worker lease", vm.agentModelWork.hasOutstandingWork())
            }
            mark("actual_range_resume_and_recreated_cancel_holds_lease")
            release[1].countDown()
            await("Cancelled real worker did not return") { !vm.isDownloadActive(filename) && !vm.agentModelWork.hasOutstandingWork() }
            inst.runOnMainSync {
                assertNull(currentCard().status)
                assertFalse(currentCard().isDownloaded)
                assertFalse(downloader.getModelFile(filename).exists())
            }
            assertTrue(server.get(5, TimeUnit.SECONDS))
            mark("cancelled_after_real_return_no_model_installed")
        } finally {
            release.forEach { it.countDown() }
            runCatching { listener.close() }
            owner?.let { last -> inst.runOnMainSync { if (!last.isDestroyed) last.finish() } }
            // The workflow clears isolated app data after the fixture.
        }
    }
}
