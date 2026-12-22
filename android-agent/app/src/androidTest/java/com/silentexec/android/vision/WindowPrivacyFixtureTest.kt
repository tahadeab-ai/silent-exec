package com.silentexec.android.vision

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Dialog
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import com.silentexec.android.vision.FixtureScreenGeometry.RectPx
import com.silentexec.android.vision.FixtureScreenGeometry.Stamp
import com.silentexec.android.vision.FixtureScreenGeometry.Snapshot
import com.silentexec.android.vision.FixtureScreenGeometry.Point
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.MainActivity
import org.junit.Test
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Debug-only, disposable API34 emulator. No model, no screenshot files or network. */
class WindowPrivacyFixtureTest {
    private data class WindowStamp(val packageName: String, val windowId: Int, val bounds: Rect, val rotation: Int)
    private data class CaptureOutcome(val accepted: Boolean, val error: Int? = null)

    private fun verifyGeometryContract() {
        with(FixtureScreenGeometry) {
            val stamp = Stamp("synthetic", 4, 0, RectPx(100, 200, 140, 250), 0, 9)
            // Asymmetric crop, non-centered pad and non-square raster. Target is
            // crop pixel (2,5), expected screen (105,212) at all four rotations.
            val crop = RectPx(3, 7, 14, 28)
            for ((rotation, coord) in listOf(0 to (24.0 to 36.0),
                90 to (50.0 to 30.0), 180 to (36.0 to 56.0), 270 to (30.0 to 42.0))) {
                val quarter = rotation == 90 || rotation == 270
                val content = if (quarter) RectPx(20, 26, 61, 47) else RectPx(20, 26, 41, 67)
                val s = Snapshot(stamp, 100, 40, 50, crop, rotation, 101, 101, content)
                check(map(s, stamp, 5100, true, true, coord.first * 10, coord.second * 10) == Point(105, 212)) { "rotation=$rotation" }
                check(map(s, stamp, 5101, true, true, 300.0, 400.0) == null)
                check(map(s, stamp, 99, true, true, 300.0, 400.0) == null)
                check(map(s, stamp.copy(displayRotation = 1), 101, true, true, 300.0, 400.0) == null)
                check(map(s, stamp.copy(observationEpoch = 10), 101, true, true, 300.0, 400.0) == null)
                check(map(s, stamp.copy(displayId = 1), 101, true, true, 300.0, 400.0) == null)
                check(map(s, stamp.copy(windowId = 5), 101, true, true, 300.0, 400.0) == null)
                check(map(s, stamp.copy(packageName = "other"), 101, true, true, 300.0, 400.0) == null)
                check(map(s, stamp.copy(bounds = RectPx(101, 200, 141, 250)), 101, true, true, 300.0, 400.0) == null)
                check(map(s, stamp, 101, false, true, 300.0, 400.0) == null)
                check(map(s, stamp, 101, true, false, 300.0, 400.0) == null)
                check(map(s, stamp, 101, true, true, 0.0, 400.0) == null) // left padding
                check(map(s, stamp, 101, true, true, 300.0, 1000.0) == null) // bottom padding
                check(map(s, stamp, 101, true, true, Double.NaN, 400.0) == null)
                check(map(s, stamp, 101, true, true, 1000.1, 400.0) == null)
                check(map(s.copy(rasterWidth = 39), stamp, 101, true, true, 300.0, 400.0) == null)
                check(map(s.copy(crop = RectPx(-1, 7, 14, 28)), stamp, 101, true, true, 300.0, 400.0) == null)
                check(map(s.copy(content = RectPx(20, 26, 102, 47)), stamp, 101, true, true, 300.0, 400.0) == null)
                check(map(s.copy(clockwiseRotation = 45), stamp, 101, true, true, 300.0, 400.0) == null)
            }
            val full = Snapshot(stamp, 100, 40, 50, RectPx(0, 0, 40, 50), 0,
                40, 50, RectPx(0, 0, 40, 50))
            check(map(full, stamp, 101, true, true, 0.0, 0.0) == Point(100, 200))
            check(map(full, stamp, 101, true, true, 1000.0, 1000.0) == Point(139, 249))
        }
    }

    @Test fun windowScopedCaptureRejectsSecureAndStaleOwnedWindows() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("windowPrivacyFixture") == "true")
        check(context.packageName == "com.silentexec.android.debug")
        check(Build.VERSION.SDK_INT >= 34)
        check(checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork == null)
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val manager = checkNotNull(context.getSystemService(AccessibilityManager::class.java))
        val component = ComponentName(context, SilentExecAccessibilityService::class.java)
        fun shell(command: String) = automation.executeShellCommand(command).let {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { input ->
                input.readBytes().toString(Charsets.UTF_8).trim()
            }
        }
        val oldServices = shell("settings get secure enabled_accessibility_services")
        val oldEnabled = shell("settings get secure accessibility_enabled")
        check(oldServices in listOf("", "null"))
        check(oldEnabled in listOf("", "null", "0", "1"))
        var changedService = false
        var activity: MainActivity? = null
        var dialog: Dialog? = null
        val green = Color.rgb(27, 142, 91)
        val blue = Color.rgb(35, 72, 205)
        lateinit var target: View
        fun mark(stage: String) = Log.i("VisionWindowQA", stage)
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < end) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        fun fixture(service: SilentExecAccessibilityService, launched: MainActivity): WindowStamp? {
            val root = service.rootInActiveWindow ?: return null
            val window = root.window ?: return null
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION || !window.isActive ||
                root.packageName?.toString() != context.packageName || root.windowId != window.id
            ) return null
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            if (bounds.isEmpty) return null
            val rotation = launched.display?.rotation ?: return null
            return WindowStamp(context.packageName, window.id, bounds, rotation)
        }
        fun stamp(service: SilentExecAccessibilityService, launched: MainActivity): WindowStamp? {
            var value: WindowStamp? = null
            inst.runOnMainSync { value = fixture(service, launched) }
            return value
        }
        fun isOurService(info: AccessibilityServiceInfo): Boolean {
            val service = info.resolveInfo?.serviceInfo ?: return false
            return ComponentName(service.packageName, service.name) == component
        }

        try {
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            inst.runOnMainSync {
                launched.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                launched.setContentView(FrameLayout(launched).apply {
                    setBackgroundColor(green)
                    target = View(launched).apply { setBackgroundColor(blue) }
                    addView(target, FrameLayout.LayoutParams(36, 32, Gravity.START or Gravity.TOP).apply {
                        leftMargin = 72; topMargin = 104
                    })
                    addView(TextView(launched).apply {
                        text = "Synthetic fixture A"
                        setTextColor(Color.WHITE)
                        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
                })
            }
            check(manager.installedAccessibilityServiceList.any(::isOurService))
            changedService = true
            shell("settings put secure enabled_accessibility_services ${component.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            check(shell("settings get secure enabled_accessibility_services") == component.flattenToString())
            await("Accessibility service not enabled") {
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any(::isOurService)
            }
            var bound: SilentExecAccessibilityService? = null
            await("Accessibility service did not connect", 30_000) {
                inst.runOnMainSync { bound = SilentExecAccessibilityService.get() }
                bound != null
            }
            val service = checkNotNull(bound)
            check(checkNotNull(service.serviceInfo).capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0)
            await("No active app-owned fixture") { stamp(service, launched) != null }
            mark("service_bound_debug_only")
            verifyGeometryContract()
            mark("geometry_rotations_crop_padding_and_freshness")

            fun capture(optIn: Boolean, requested: WindowStamp, executor: Executor,
                        pixelCheck: Boolean, result: AtomicReference<CaptureOutcome>, done: CountDownLatch): Boolean {
                // API30-33 display capture is deliberately not used; the test
                // proves scoped-window capability only, not a fallback.
                if (!optIn || Build.VERSION.SDK_INT < 34) return false
                val started = SystemClock.uptimeMillis()
                inst.runOnMainSync {
                    check(fixture(service, launched) == requested)
                    service.takeScreenshotOfWindow(requested.windowId, executor,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onFailure(errorCode: Int) {
                                result.set(CaptureOutcome(false, errorCode))
                                done.countDown()
                            }
                            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                                val buffer = screenshot.hardwareBuffer
                                try {
                                    // Reject before reading pixels if window or orientation changed,
                                    // consent was absent, or the pending image is too old.
                                    if (fixture(service, launched) != requested ||
                                        SystemClock.uptimeMillis() - started !in 0L..5_000L || !pixelCheck
                                    ) {
                                        result.set(CaptureOutcome(false))
                                        return
                                    }
                                    val hardware = checkNotNull(Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace))
                                    val bitmap = try {
                                        checkNotNull(hardware.copy(Bitmap.Config.ARGB_8888, false))
                                    } finally { hardware.recycle() }
                                    try {
                                        check(bitmap.width > 0 && bitmap.height > 0)
                                        val color = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                                        check(abs(Color.red(color) - Color.red(green)) <= 8 &&
                                            abs(Color.green(color) - Color.green(green)) <= 8 &&
                                            abs(Color.blue(color) - Color.blue(green)) <= 8)
                                        val b = requested.bounds
                                        val location = IntArray(2)
                                        target.getLocationOnScreen(location)
                                        val expectedX = location[0] + target.width / 2
                                        val expectedY = location[1] + target.height / 2
                                        val stamp = Stamp(requested.packageName, requested.windowId,
                                            checkNotNull(launched.display).displayId, RectPx(b.left, b.top, b.right, b.bottom),
                                            requested.rotation, 1L)
                                        val snap = Snapshot(stamp, started, bitmap.width, bitmap.height,
                                            RectPx(0, 0, bitmap.width, bitmap.height), 0,
                                            bitmap.width, bitmap.height, RectPx(0, 0, bitmap.width, bitmap.height))
                                        val nx = (expectedX - b.left) * 1000.0 / (bitmap.width - 1)
                                        val ny = (expectedY - b.top) * 1000.0 / (bitmap.height - 1)
                                        val point = FixtureScreenGeometry.map(snap, stamp,
                                            SystemClock.uptimeMillis(), true, true, nx, ny)
                                        check(point == Point(expectedX, expectedY)) { "Window raster/bounds mismatch" }
                                        val mapped = checkNotNull(point)
                                        val pixel = bitmap.getPixel(mapped.x - b.left, mapped.y - b.top)
                                        check(abs(Color.red(pixel) - Color.red(blue)) <= 8 &&
                                            abs(Color.green(pixel) - Color.green(blue)) <= 8 &&
                                            abs(Color.blue(pixel) - Color.blue(blue)) <= 8)
                                        mark("mapped_owned_target_pixel_verified")
                                        result.set(CaptureOutcome(true))
                                    } finally { bitmap.recycle() }
                                } finally {
                                    buffer.close()
                                    done.countDown()
                                }
                            }
                        })
                }
                return true
            }

            val first = checkNotNull(stamp(service, launched))
            val denied = AtomicReference<CaptureOutcome>()
            val deniedDone = CountDownLatch(1)
            check(!capture(false, first, context.mainExecutor, true, denied, deniedDone))
            check(denied.get() == null && deniedDone.count == 1L)
            mark("opt_in_required_no_capture")

            val valid = AtomicReference<CaptureOutcome>()
            val validDone = CountDownLatch(1)
            check(capture(true, first, context.mainExecutor, true, valid, validDone))
            check(validDone.await(10, TimeUnit.SECONDS))
            check(valid.get() == CaptureOutcome(true))
            mark("owned_window_pixels_verified_in_memory")
            SystemClock.sleep(800)

            // OS-level protection: attempt only on our synthetic secure
            // window, never read pixels if the OS unexpectedly returns success.
            inst.runOnMainSync { launched.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            SystemClock.sleep(1_000)
            val secure = AtomicReference<CaptureOutcome>()
            val secureDone = CountDownLatch(1)
            check(capture(true, checkNotNull(stamp(service, launched)), context.mainExecutor, false, secure, secureDone))
            check(secureDone.await(10, TimeUnit.SECONDS))
            check(secure.get() == CaptureOutcome(false, AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW))
            mark("os_rejected_flag_secure_no_pixels")
            inst.runOnMainSync { launched.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            SystemClock.sleep(1_000)

            val pending = checkNotNull(stamp(service, launched))
            val callbacks = ArrayBlockingQueue<Runnable>(1)
            val stale = AtomicReference<CaptureOutcome>()
            val staleDone = CountDownLatch(1)
            check(capture(true, pending, Executor { check(callbacks.offer(it)) }, true, stale, staleDone))
            val callback = checkNotNull(callbacks.poll(10, TimeUnit.SECONDS))
            // Force a new *app-owned* window while a successful screenshot
            // callback is queued; the guarded consumer must not inspect it.
            try {
                inst.runOnMainSync {
                    dialog = Dialog(launched).apply {
                        setContentView(TextView(launched).apply { text = "Synthetic fixture B" })
                        show()
                    }
                }
                await("New synthetic window not active") {
                    stamp(service, launched)?.let { it.windowId != pending.windowId } == true
                }
            } finally {
                // Always release a delivered buffer, even if fixture navigation fails.
                inst.runOnMainSync { callback.run() }
            }
            check(staleDone.await(5, TimeUnit.SECONDS))
            check(stale.get() == CaptureOutcome(false)) // success payload discarded, not an OS failure
            mark("stale_window_payload_discarded_no_pixels")
            check(checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork == null)
            mark("no_storage_no_network_no_model")
        } finally {
            inst.runOnMainSync {
                dialog?.dismiss()
                activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                activity?.finish()
            }
            if (changedService) {
                if (oldServices in listOf("", "null")) shell("settings delete secure enabled_accessibility_services")
                else shell("settings put secure enabled_accessibility_services $oldServices")
                if (oldEnabled in listOf("", "null")) shell("settings delete secure accessibility_enabled")
                else shell("settings put secure accessibility_enabled $oldEnabled")
            }
        }
    }
}
