package com.silentexec.android.net

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real disposable Activity lifecycle, controlled discovery seam. Never calls a remote endpoint or opens an installer. */
class OtaLifecycleAndInstallerFixtureTest {
    @Test fun actualResumeUsesOptInThrottleAndUniqueInstallerEvidence() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("otaCacheFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val application = context.applicationContext as Application
        val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        assertNull(connectivity.activeNetwork)
        val updater = AppUpdater.obtain(context)
        assertFalse(updater.autoDiscoveryEnabled())
        val starts = AtomicInteger()
        val pauses = AtomicInteger()
        val simulatedWifi = AtomicBoolean(true)
        val autoActive = AtomicBoolean(false)
        val manualActive = AtomicBoolean(true)
        val last = AtomicLong(0)
        val now = 100_000L
        var activity: MainActivity? = null
        val callback = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(created: Activity, state: Bundle?) {
                if (created !is MainActivity) return
                created.lifecycle.addObserver(OtaForegroundDiscovery(
                    isCurrentOwner = { MainActivity.activeInstance === created && !created.isDestroyed },
                    due = { automaticCheckDue(updater.autoDiscoveryEnabled(), simulatedWifi.get(), now, last.get()) },
                    start = {
                        assertEquals(Lifecycle.State.RESUMED, created.lifecycle.currentState)
                        assertSame(created, MainActivity.activeInstance)
                        assertTrue(autoActive.compareAndSet(false, true))
                        last.set(now)
                        starts.incrementAndGet()
                    },
                    pause = {
                        if (autoActive.compareAndSet(true, false)) pauses.incrementAndGet()
                        // This seam models cancellation of only the admitted automatic job.
                        // It never calls appUpdater.check or mutates a real manual request.
                    }
                ))
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("ota_lifecycle", value) })
        fun awaitReady(old: MainActivity? = null): MainActivity {
            val deadline = SystemClock.uptimeMillis() + 20_000
            var ready: MainActivity? = null
            while (SystemClock.uptimeMillis() < deadline) {
                inst.runOnMainSync {
                    ready = MainActivity.activeInstance?.takeIf { it !== old && !it.isDestroyed &&
                        it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && (old == null || old.isDestroyed) }
                }
                ready?.let { return it }
                SystemClock.sleep(100)
            }
            error("Activity did not reach a fresh RESUMED state")
        }
        fun recreate() {
            val old = requireNotNull(activity)
            inst.runOnMainSync { old.recreate() }
            activity = awaitReady(old)
        }
        application.registerActivityLifecycleCallbacks(callback)
        try {
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            assertSame(activity, awaitReady())
            inst.waitForIdleSync()
            assertEquals(0, starts.get())
            mark("real_resume_opt_out_no_discovery")

            // The actual updater remains offline even if enabled: no network is opened.
            updater.setAutoDiscoveryEnabled(true)
            assertTrue(updater.autoDiscoveryEnabled())
            assertFalse(updater.automaticDue())
            simulatedWifi.set(false)
            recreate()
            inst.waitForIdleSync()
            assertEquals(0, starts.get())
            mark("real_resume_opt_in_without_validated_wifi_denied")

            // Controlled Wi-Fi admission invokes only the observer's harmless callback.
            simulatedWifi.set(true)
            recreate()
            inst.waitForIdleSync()
            assertEquals(1, starts.get())
            assertTrue(autoActive.get())
            mark("real_resume_with_opt_in_wifi_and_due_admitted")

            recreate()
            inst.waitForIdleSync()
            assertEquals(1, pauses.get())
            assertFalse(autoActive.get())
            assertTrue(manualActive.get())
            assertEquals(1, starts.get())
            mark("real_pause_controlled_auto_and_daily_resume_throttled")
            assertNull(connectivity.activeNetwork)

            fun handler(pkg: String, system: Boolean = true, exported: Boolean = true,
                enabled: Boolean = true, appPackage: String = pkg, activityName: String = "$pkg.Installer"): ResolveInfo =
                ResolveInfo().apply {
                    activityInfo = ActivityInfo().apply {
                        packageName = pkg
                        this.name = activityName
                        this.exported = exported
                        this.enabled = enabled
                        applicationInfo = ApplicationInfo().apply {
                            packageName = appPackage
                            this.enabled = enabled
                            flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
                        }
                    }
                }
            val aosp = handler("com.android.packageinstaller")
            val google = handler("com.google.android.packageinstaller")
            assertEquals(ComponentName("com.android.packageinstaller", "com.android.packageinstaller.Installer"),
                selectUniqueSystemInstaller(listOf(aosp, aosp, handler("untrusted.viewer"))))
            assertNotNull(selectUniqueSystemInstaller(listOf(google)))
            assertNull(selectUniqueSystemInstaller(listOf(aosp, google)))
            assertNull(selectUniqueSystemInstaller(listOf(handler("com.vendor.unknowninstaller"))))
            assertNull(selectUniqueSystemInstaller(listOf(handler("com.android.packageinstaller", system = false))))
            assertNull(selectUniqueSystemInstaller(listOf(handler("com.android.packageinstaller", exported = false))))
            assertNull(selectUniqueSystemInstaller(listOf(handler("com.android.packageinstaller", enabled = false))))
            assertNull(selectUniqueSystemInstaller(listOf(handler("com.android.packageinstaller", appPackage = "different.app"))))
            mark("synthetic_installer_unique_known_system_only")

            val dir = File(context.cacheDir, "ota-fixture-${UUID.randomUUID()}").apply { assertTrue(mkdirs()) }
            val manifest = OtaManifest("6.9.0", 35, "v6.9.0-android", OtaManifest.REPO +
                "/releases/download/v6.9.0-android/" + OtaManifest.APK_NAME, 4, "a".repeat(64), "")
            var fail = true
            val cache = OtaCacheOwnership(dir) { file -> if (fail) false else file.delete() }
            val stage = cache.newStage(manifest)
            val protected = cache.handoff(manifest)
            try {
                stage.ready.writeText("test")
                protected.writeText("synthetic protected")
                val failed = cache.deleteUnhanded(listOf(stage.ready))
                assertEquals(listOf(stage.ready), failed)
                assertTrue(stage.ready.exists())
                fail = false
                assertTrue(cache.deleteUnhanded(failed).isEmpty())
                assertFalse(stage.ready.exists())
                assertEquals(listOf(protected), cache.deleteUnhanded(listOf(protected)))
                assertEquals("synthetic protected", protected.readText())
                assertEquals(1, cache.countStages())
                mark("synthetic_protected_path_preserved_cleanup_retry_verified")
            } finally {
                // This file was never granted or handed to any installer.
                protected.delete()
                stage.ready.delete()
                dir.delete()
            }
        } finally {
            updater.setAutoDiscoveryEnabled(false)
            application.unregisterActivityLifecycleCallbacks(callback)
            inst.runOnMainSync { activity?.finish() }
        }
    }
}
