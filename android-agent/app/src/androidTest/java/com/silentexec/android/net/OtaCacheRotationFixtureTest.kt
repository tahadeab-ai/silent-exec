package com.silentexec.android.net

import android.content.Intent
import android.os.SystemClock
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Disposable debug emulator only. No network, actual update or installer permission. */
class OtaCacheRotationFixtureTest {
    @Suppress("UNCHECKED_CAST")
    @Test fun activityRecreationRetainsExactReadyOwnerAndCanDiscard() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("otaCacheFixture"))
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("ota_rotation", value) })
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val updater = AppUpdater.obtain(context)
        assertFalse(updater.autoDiscoveryEnabled())
        assertEquals(AppUpdateStatus.Idle, updater.status.value)
        val cache = OtaCacheOwnership(java.io.File(context.cacheDir, "updates").apply { mkdirs() })
        val manifest = OtaManifest("6.9.0", 35, "v6.9.0-android", OtaManifest.REPO +
            "/releases/download/v6.9.0-android/" + OtaManifest.APK_NAME, 4, "a".repeat(64), "")
        val stage = cache.newStage(manifest)
        stage.ready.writeText("test")
        val fakeReady = AppUpdateStatus.Ready(manifest, stage.ready)
        // A synthetic state injection tests process ownership only; it does not
        // assert that these bytes passed validation or expose a grantable URI.
        val field = AppUpdater::class.java.getDeclaredField("mutableStatus").apply { isAccessible = true }
        val state = field.get(updater) as MutableStateFlow<AppUpdateStatus>
        var activity: MainActivity? = null
        try {
            state.value = fakeReady
            val first = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = first
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (MainActivity.activeInstance !== first && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
            assertSame(first, MainActivity.activeInstance)
            inst.runOnMainSync { first.recreate() }
            var next: MainActivity? = null
            val replacementDeadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < replacementDeadline && next == null) {
                inst.runOnMainSync {
                    next = MainActivity.activeInstance?.takeIf { it !== first && first.isDestroyed && !it.isDestroyed }
                }
                if (next == null) SystemClock.sleep(100)
            }
            val replacement = requireNotNull(next)
            activity = replacement
            assertSame(updater, AppUpdater.obtain(replacement))
            assertEquals(fakeReady, updater.status.value)
            assertEquals("test", stage.ready.readText())
            mark("synthetic_ready_preserved_across_actual_recreation")
            runBlocking { updater.discardReady() }
            assertEquals(AppUpdateStatus.Cancelled, updater.status.value)
            assertFalse(stage.ready.exists())
            mark("exact_unshared_ready_discarded")
        } finally {
            inst.runOnMainSync { activity?.finish() }
            runBlocking { if (updater.status.value is AppUpdateStatus.Ready) updater.discardReady() }
            assertTrue(cache.deleteUnhanded(listOf(stage.ready)).isEmpty())
            state.value = AppUpdateStatus.Idle
        }
    }
}
