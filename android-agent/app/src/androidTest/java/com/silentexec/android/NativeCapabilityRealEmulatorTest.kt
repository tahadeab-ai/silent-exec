package com.silentexec.android

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.AndroidExecutionResult
import com.silentexec.android.exec.NativeIntentExecutors
import com.silentexec.android.ui.MainActivity
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Locale

/** Actual platform intent dispatch, on an isolated offline debug emulator only. */
class NativeCapabilityRealEmulatorTest {
    @Test fun typedAdmissionGuardsActualPlatformBoundary() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("nativeCapabilityRealFixture") == "true")
        check(context.packageName == "com.silentexec.android.debug")
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        // Android can acknowledge radio commands before ConnectivityService
        // withdraws its default network. Wait for actual offline state, not
        // merely an exit code from the emulator shell.
        val offlineDeadline = SystemClock.uptimeMillis() + 20_000
        while (connectivity.activeNetwork != null && SystemClock.uptimeMillis() < offlineDeadline) {
            SystemClock.sleep(100)
        }
        check(connectivity.activeNetwork == null) { "Emulator still has an active network after offline setup" }
        val auto = inst.uiAutomation
        val pm = context.packageManager
        val systemPackage = "com.android.settings"
        val sectionAction = Settings.ACTION_DISPLAY_SETTINGS
        val expected = checkNotNull(pm.resolveActivity(
            Intent(sectionAction).setPackage(systemPackage), PackageManager.MATCH_SYSTEM_ONLY
        )?.activityInfo)
        assertEquals(systemPackage, expected.packageName)
        assertTrue(expected.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
        val expectedComponent = ComponentName(expected.packageName, expected.name)
        val attempts = mutableListOf<Intent>()
        var permitDisplay = false
        val guardedContext = object : ContextWrapper(context) {
            private fun checkDispatch(intent: Intent) {
                attempts.add(Intent(intent))
                // A regression must never dispatch dial, alarms, share, arbitrary
                // settings, or any other activity, even in this emulator.
                check(permitDisplay && attempts.size == 1 &&
                    intent.action == sectionAction &&
                    intent.component == expectedComponent &&
                    intent.`package` == systemPackage &&
                    intent.data == null &&
                    intent.extras == null &&
                    intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0) {
                    "Unexpected intent attempted by native executor"
                }
            }
            override fun startActivity(intent: Intent) {
                checkDispatch(intent)
                baseContext.startActivity(intent)
            }
            override fun startActivity(intent: Intent, options: Bundle?) {
                checkDispatch(intent)
                baseContext.startActivity(intent, options)
            }
        }
        var driverReads = 0
        val executor = AndroidActionExecutor(guardedContext) { driverReads++; null }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply {
            putString("native_capability_real", value)
        })
        fun foreground(): String = auto.rootInActiveWindow?.packageName?.toString().orEmpty()
        fun awaitForeground(pkg: String) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (foreground() == pkg) return
                SystemClock.sleep(100)
            }
            error("Expected foreground package not visible: $pkg")
        }
        fun command(action: ActionType, target: String, type: String,
                    vararg values: Pair<String, JsonElement>): ActionCommand =
            ActionCommand(action, target = target, args = buildJsonObject {
                put("intent_type", JsonPrimitive(type))
                values.forEach { (key, value) -> put(key, value) }
            }, confidence = 1.0)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        var file: File? = null
        try {
            awaitForeground(context.packageName)
            val display = command(ActionType.TOGGLE_SETTING, "display", "open_settings_section",
                "settings_action" to JsonPrimitive(sectionAction))
            val arbitrary = command(ActionType.TOGGLE_SETTING, "display", "open_settings_section",
                "settings_action" to JsonPrimitive("android.intent.action.VIEW"))
            val wrongSection = command(ActionType.TOGGLE_SETTING, "display", "open_settings_section",
                "settings_action" to JsonPrimitive(Settings.ACTION_WIFI_SETTINGS))
            val mismatch = display.copy(action = ActionType.REPLY)
            for (bad in listOf(arbitrary, wrongSection, mismatch)) {
                assertTrue(executor.executeVerified(bad, confirmed = true) is ActionExecutionResult.Blocked)
                assertTrue(executor.execute(bad, confirmed = true) is AndroidExecutionResult.Blocked)
                assertTrue(NativeIntentExecutors.executeNative(guardedContext, bad) is AndroidExecutionResult.Blocked)
            }
            assertTrue(executor.executeVerified(display) is ActionExecutionResult.Blocked)
            assertTrue(executor.execute(display) is AndroidExecutionResult.ConfirmationRequired)
            assertTrue(attempts.isEmpty())
            assertEquals(context.packageName, foreground())
            mark("invalid_and_unconfirmed_settings_no_dispatch")

            val nonexistent = context.packageName + ".fixture_missing"
            val launchProbe = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            // Use our own launchable package as real fuzzy bait, independent of
            // stock Settings launcher visibility/label on the system image.
            // Both app locales define the launcher label as "SilentExec".
            val launchCandidates = pm.queryIntentActivities(launchProbe, 0)
            val ownedCandidates = launchCandidates.filter { it.activityInfo.packageName == context.packageName }
            val ownedBait = ownedCandidates.any {
                it.loadLabel(pm).toString().lowercase(Locale.ROOT).let { label ->
                    label.isNotBlank() && nonexistent.contains(label)
                }
            }
            val ownedLaunch = pm.getLaunchIntentForPackage(context.packageName)
            val ownedLaunchable = ownedLaunch?.component?.packageName == context.packageName
            // Counts/predicates only; never list other installed apps or labels.
            assertTrue("Real owned fuzzy bait missing: launchers=${launchCandidates.size}, " +
                "owned=${ownedCandidates.size}, bait=$ownedBait, launchable=$ownedLaunchable",
                ownedBait && ownedLaunchable)
            assertNull(pm.getLaunchIntentForPackage(nonexistent))
            val missing = command(ActionType.OPEN_ANDROID_APP, nonexistent, "open_app",
                "app_label" to JsonPrimitive("SilentExec"))
            assertTrue(executor.executeVerified(missing) is ActionExecutionResult.ExecutionFailed)
            assertTrue(executor.execute(missing) is AndroidExecutionResult.Error)
            assertTrue(executor.executeVerified(ActionCommand(ActionType.OPEN_ANDROID_APP,
                target = nonexistent, confidence = 1.0)) is ActionExecutionResult.ExecutionFailed)
            assertTrue(attempts.isEmpty())
            assertEquals(context.packageName, foreground())
            mark("explicit_missing_package_no_fuzzy_dispatch")

            for (prepared in listOf(
                command(ActionType.LAUNCH_APP, "tel:5550100", "dial_number", "number" to JsonPrimitive("5550100")),
                command(ActionType.LAUNCH_APP, "07:30", "set_alarm", "hour" to JsonPrimitive(7), "minute" to JsonPrimitive(30)),
                command(ActionType.LAUNCH_APP, "fixture only", "share_text", "text" to JsonPrimitive("fixture only"))
            )) {
                assertTrue(executor.executeVerified(prepared, confirmed = true) is ActionExecutionResult.NotImplemented)
            }
            assertEquals(0, driverReads)
            assertTrue(attempts.isEmpty())
            assertEquals(context.packageName, foreground())
            mark("prepared_actions_no_dispatch")

            // Actual app-owned read through the unchanged generic executor, no
            // Context-null simulation or arbitrary private device files.
            val owned = File.createTempFile("native-admission-fixture-", ".txt", context.cacheDir)
            file = owned
            owned.writeText("owned synthetic fixture")
            val read = executor.executeVerified(ActionCommand(ActionType.READ_FILE,
                target = owned.absolutePath, confidence = 1.0))
            assertEquals(ActionExecutionResult.Success("owned synthetic fixture", true), read)
            val reply = executor.executeVerified(ActionCommand(ActionType.REPLY,
                target = "fixture reply", confidence = 1.0))
            assertEquals(ActionExecutionResult.Success("fixture reply", true), reply)
            assertTrue(attempts.isEmpty())
            mark("generic_owned_read_and_reply_verified")

            val brightness = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            val brightnessMode = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, -1)
            permitDisplay = true
            val dispatched = executor.executeVerified(display, confirmed = true)
            permitDisplay = false
            assertTrue("Expected successful dispatch", dispatched is ActionExecutionResult.Success)
            assertFalse("Dispatch is not verified completion", (dispatched as ActionExecutionResult.Success).verified)
            assertEquals(1, attempts.size)
            assertEquals(expectedComponent, attempts.single().component)
            assertEquals(sectionAction, attempts.single().action)
            awaitForeground(systemPackage)
            assertEquals(brightness, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1))
            assertEquals(brightnessMode, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, -1))
            assertEquals(0, driverReads)
            check(connectivity.activeNetwork == null) { "Emulator became connected during native admission fixture" }
            // Return to the fixture using Back only. Never touch a Settings control.
            check(auto.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            awaitForeground(context.packageName)
            mark("allowlisted_system_display_visible_dispatch_only_no_setting_change")
        } finally {
            permitDisplay = false
            file?.delete()
            inst.runOnMainSync { activity.finish() }
        }
    }
}
