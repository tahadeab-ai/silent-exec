package com.silentexec.android

import android.provider.Settings
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.NativeCapabilityAdmission
import com.silentexec.android.core.Platform
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.AndroidExecutionResult
import com.silentexec.android.exec.NativeIntentExecutors
import com.silentexec.android.exec.allowFuzzyAppLabel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

/** No Context, Intent dispatch, permissions, account or native library. */
class NativeCapabilityAdmissionTest {
    private fun command(action: ActionType, target: String?, type: String,
                        vararg values: Pair<String, JsonElement>): ActionCommand =
        ActionCommand(action, target = target, args = buildJsonObject {
            put("intent_type", JsonPrimitive(type))
            values.forEach { (key, value) -> put(key, value) }
        }, confidence = 1.0)

    private val executor = AndroidActionExecutor(context = null, uiDriverProvider = { null })

    private fun assertBlocked(cmd: ActionCommand) {
        assertTrue(SafetyGate.evaluate(cmd) is SafetyDecision.Block)
        assertTrue(executor.execute(cmd, confirmed = true) is AndroidExecutionResult.Blocked)
        assertTrue(executor.executeVerified(cmd, confirmed = true) is ActionExecutionResult.Blocked)
        // Direct native entry also refuses an invalid contract, even in simulation.
        assertTrue(NativeIntentExecutors.executeNative(null, cmd) is AndroidExecutionResult.Blocked)
    }

    @Test fun outerActionCannotBorrowAnotherNativeCapabilityOrTier() {
        val candidate = command(ActionType.TOGGLE_SETTING, "wifi", "open_settings_section",
            "settings_action" to JsonPrimitive(Settings.ACTION_WIFI_SETTINGS))
        for (action in listOf(ActionType.REPLY, ActionType.LAUNCH_APP, ActionType.OPEN_ANDROID_APP,
                ActionType.UI_CLICK, ActionType.COPY_TO_CLIPBOARD)) {
            assertBlocked(candidate.copy(action = action))
        }
        assertBlocked(candidate.copy(platform = Platform.PC))
        val alarm = command(ActionType.REPLY, "07:30", "set_alarm",
            "hour" to JsonPrimitive(7), "minute" to JsonPrimitive(30))
        assertBlocked(alarm)
    }

    @Test fun reservedIntentTypeCannotBeUnknownNullOrNonString() {
        for (value: JsonElement in listOf(JsonPrimitive("unlisted"), JsonNull, JsonPrimitive(42),
                buildJsonObject { put("type", JsonPrimitive("open_app")) })) {
            assertBlocked(ActionCommand(ActionType.REPLY, "x",
                args = buildJsonObject { put("intent_type", value) }, confidence = 1.0))
        }
    }

    @Test fun exactSettingsAllowlistBindsRequestedSectionAndRequiresApproval() {
        for ((section, action) in NativeCapabilityAdmission.settingsSections) {
            val cmd = command(ActionType.TOGGLE_SETTING, section, "open_settings_section",
                "settings_action" to JsonPrimitive(action))
            assertTrue(NativeCapabilityAdmission.evaluate(cmd) is NativeCapabilityAdmission.Decision.Accepted)
            assertTrue(SafetyGate.evaluate(cmd) is SafetyDecision.RequireConfirm)
            assertTrue(executor.executeVerified(cmd) is ActionExecutionResult.Blocked)
            val result = executor.executeVerified(cmd, confirmed = true) as ActionExecutionResult.Success
            assertFalse("Simulated dispatch is not independently verified", result.verified)
        }
        assertBlocked(command(ActionType.TOGGLE_SETTING, "wifi", "open_settings_section",
            "settings_action" to JsonPrimitive("android.intent.action.VIEW")))
        assertBlocked(command(ActionType.TOGGLE_SETTING, "wifi", "open_settings_section",
            "settings_action" to JsonPrimitive(Settings.ACTION_DISPLAY_SETTINGS)))
        assertBlocked(command(ActionType.TOGGLE_SETTING, "unknown", "open_settings_section",
            "settings_action" to JsonPrimitive(Settings.ACTION_WIFI_SETTINGS)))
        assertBlocked(command(ActionType.TOGGLE_SETTING, "wifi", "open_settings_section"))
    }

    @Test fun alarmRangesAndTypeAreStrictAndNoSilentDefaultOrClamp() {
        val valid = command(ActionType.LAUNCH_APP, "07:30", "set_alarm",
            "hour" to JsonPrimitive(7), "minute" to JsonPrimitive(30))
        assertTrue(NativeCapabilityAdmission.evaluate(valid) is NativeCapabilityAdmission.Decision.Accepted)
        assertTrue(executor.execute(valid) is AndroidExecutionResult.Success)
        assertTrue(executor.executeVerified(valid) is ActionExecutionResult.NotImplemented)
        assertBlocked(command(ActionType.LAUNCH_APP, "07:00", "set_alarm",
            "hour" to JsonPrimitive(7)))
        assertBlocked(command(ActionType.LAUNCH_APP, "07:30", "set_alarm",
            "hour" to JsonPrimitive("7"), "minute" to JsonPrimitive(30)))
        assertBlocked(command(ActionType.LAUNCH_APP, "23:59", "set_alarm",
            "hour" to JsonPrimitive(24), "minute" to JsonPrimitive(59)))
        assertBlocked(command(ActionType.LAUNCH_APP, "07:59", "set_alarm",
            "hour" to JsonPrimitive(7), "minute" to JsonPrimitive(60)))
        assertBlocked(valid.copy(target = "08:30"))
        for (goal in listOf("set alarm 24:00", "set alarm 07:60", "set alarm 123", "set alarm 7:3")) {
            assertNull(NativeIntentExecutors.tryResolveStep(goal))
        }
        for (goal in listOf("set alarm 07:30", "اضبط منبه الساعة 7:30", "set alarm at 0:00",
                "set alarm for 23:59")) {
            val generated = checkNotNull(NativeIntentExecutors.tryResolveStep(goal))
            assertTrue(NativeCapabilityAdmission.evaluate(generated) is NativeCapabilityAdmission.Decision.Accepted)
        }
    }

    @Test fun preparedDialAndShareCannotFuzzyLaunchFromModelText() {
        val dial = checkNotNull(NativeIntentExecutors.tryResolveStep("اتصل بـ 777123456"))
        val share = checkNotNull(NativeIntentExecutors.tryResolveStep("شارك مسودة"))
        for (cmd in listOf(dial, share)) {
            assertTrue(NativeCapabilityAdmission.evaluate(cmd) is NativeCapabilityAdmission.Decision.Accepted)
            assertTrue("Legacy simulation remains available", executor.execute(cmd) is AndroidExecutionResult.Success)
            assertTrue(executor.executeVerified(cmd) is ActionExecutionResult.NotImplemented)
        }
        assertBlocked(dial.copy(target = "tel:99999999"))
        assertBlocked(command(ActionType.LAUNCH_APP, "tel:123", "dial_number",
            "number" to JsonPrimitive("123")))
        assertBlocked(share.copy(target = "different"))
    }

    @Test fun explicitPackageDoesNotAdmitExtraSearchArgsOrFuzzyFallback() {
        val exact = command(ActionType.OPEN_ANDROID_APP, "com.example.fixture", "open_app",
            "app_label" to JsonPrimitive("Fixture"))
        assertTrue(NativeCapabilityAdmission.evaluate(exact) is NativeCapabilityAdmission.Decision.Accepted)
        assertTrue(executor.executeVerified(exact) is ActionExecutionResult.Success)
        assertFalse(allowFuzzyAppLabel("com.example.fixture", exactPackageOnly = true))
        assertFalse(allowFuzzyAppLabel("com.android.settings", exactPackageOnly = false))
        // A syntactically valid missing package can contain the name of an
        // installed app. This generic route must not attempt a fuzzy launch.
        for (pkg in listOf("com.silentexec.android.debug.fixture_missing", "org.example.CustomApp",
            "com.example.unlisted", " com.example.unlisted ")) {
            assertFalse(allowFuzzyAppLabel(pkg, exactPackageOnly = false))
        }
        assertTrue(allowFuzzyAppLabel("fixture", exactPackageOnly = false))
        assertBlocked(exact.copy(target = "Fixture"))
        assertBlocked(command(ActionType.OPEN_ANDROID_APP, "com.google.android.youtube", "open_app",
            "query" to JsonPrimitive("test")))
        val search = command(ActionType.LAUNCH_APP, "com.google.android.youtube", "youtube_search",
            "query" to JsonPrimitive("fixture"))
        val result = executor.executeVerified(search) as ActionExecutionResult.Success
        assertFalse("Foreground alone does not verify search results", result.verified)
    }

    @Test fun batchPreflightRejectsNativeMismatchAndUnverifiedCapabilityBeforeAnyAction() {
        var driverReads = 0
        val guarded = AndroidActionExecutor(context = null, uiDriverProvider = { driverReads++; null })
        val first = ActionCommand(ActionType.UI_BACK, confidence = 1.0)
        val mismatch = command(ActionType.REPLY, "wifi", "open_settings_section",
            "settings_action" to JsonPrimitive(Settings.ACTION_WIFI_SETTINGS))
        val settings = mismatch.copy(action = ActionType.TOGGLE_SETTING)
        val malformedNested = ActionCommand(ActionType.BATCH_ACTIONS, actions = listOf(mismatch), confidence = 1.0)
        for (child in listOf(mismatch, settings, malformedNested)) {
            val batch = ActionCommand(ActionType.BATCH_ACTIONS, actions = listOf(first, child), confidence = 1.0)
            assertTrue(SafetyGate.evaluate(batch) is SafetyDecision.Block)
            assertTrue(guarded.executeVerified(batch, confirmed = true) is ActionExecutionResult.Blocked)
            assertTrue(guarded.execute(batch, confirmed = true) is AndroidExecutionResult.Blocked)
        }
        assertEquals("No earlier action should reach UI dispatch", 0, driverReads)
    }

    @Test fun genericActionAndOrdinaryBatchWithoutReservedKeyRemainAvailable() {
        val reply = ActionCommand(ActionType.REPLY, target = "fixture response", confidence = 1.0)
        assertSame(NativeCapabilityAdmission.Decision.NotRequested, NativeCapabilityAdmission.evaluate(reply))
        assertTrue(SafetyGate.evaluate(reply) is SafetyDecision.AllowSilent)
        assertTrue((executor.executeVerified(reply) as ActionExecutionResult.Success).verified)
        for (action in listOf(ActionType.OPEN_ANDROID_APP, ActionType.LAUNCH_APP)) {
            val generic = ActionCommand(action, target = "com.example.fixture", confidence = 1.0)
            assertSame(NativeCapabilityAdmission.Decision.NotRequested, NativeCapabilityAdmission.evaluate(generic))
            assertTrue(SafetyGate.evaluate(generic) is SafetyDecision.AllowSilent)
            assertTrue((executor.executeVerified(generic) as ActionExecutionResult.Success).verified)
        }
        val genericApp = ActionCommand(ActionType.OPEN_ANDROID_APP, target = "com.example.fixture", confidence = 1.0)
        val batch = ActionCommand(ActionType.BATCH_ACTIONS, actions = listOf(genericApp, reply), confidence = 1.0)
        assertTrue(SafetyGate.evaluate(batch) is SafetyDecision.AllowSilent)
        assertTrue((executor.executeVerified(batch) as ActionExecutionResult.Success).verified)
        assertTrue(SafetyGate.evaluate(ActionCommand(ActionType.TOGGLE_SETTING, target = "wifi", confidence = 1.0))
            is SafetyDecision.RequireConfirm)
    }
}
