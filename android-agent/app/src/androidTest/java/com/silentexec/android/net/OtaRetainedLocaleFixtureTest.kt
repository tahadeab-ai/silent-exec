package com.silentexec.android.net

import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

/** Debug emulator only: injects a harmless retained status; no network or actual installer. */
class OtaRetainedLocaleFixtureTest {
    @Suppress("UNCHECKED_CAST")
    @Test fun retainedStatusFollowsReopenedAndChangedLanguage() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("otaCacheFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val settings = AppSettings(context)
        val originalLanguage = settings.language
        val updater = AppUpdater.obtain(context)
        assertFalse(updater.autoDiscoveryEnabled())
        assertEquals(AppUpdateStatus.Idle, updater.status.value)
        val state = AppUpdater::class.java.getDeclaredField("mutableStatus").apply {
            isAccessible = true
        }.get(updater) as MutableStateFlow<AppUpdateStatus>
        val uiGetter = MainActivity::class.java.getDeclaredMethod("getUiState").apply { isAccessible = true }
        fun ui(activity: MainActivity): AgentUiState = uiGetter.invoke(activity) as AgentUiState
        fun waitFor(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            var matched = false
            do {
                inst.runOnMainSync { matched = condition() }
                if (!matched) SystemClock.sleep(100)
            } while (!matched && SystemClock.uptimeMillis() < deadline)
            assertTrue(label, matched)
        }
        fun start() = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        var activity: MainActivity? = null
        try {
            state.value = AppUpdateStatus.Current
            settings.language = "ar"
            val first = start().also { activity = it }
            waitFor("initial Arabic") {
                MainActivity.activeInstance === first && ui(first).updateMessage == "أنت على أحدث إصدار مستقر."
            }
            inst.runOnMainSync { first.finish() }
            waitFor("old Activity finished") { first.isDestroyed && MainActivity.activeInstance !== first }
            settings.language = "en"
            val second = start().also { activity = it }
            waitFor("retained status follows English on reopen") {
                MainActivity.activeInstance === second && !ui(second).isArabic &&
                    ui(second).updateMessage == "You are up to date."
            }
            assertSame(updater, AppUpdater.obtain(second))
            assertEquals(AppUpdateStatus.Current, updater.status.value)
            // Exercise the same observable language property written by onSetLanguage;
            // no fake update emission is allowed to mask stale text.
            inst.runOnMainSync { ui(second).isArabic = true }
            waitFor("same status follows language switch") {
                ui(second).updateMessage == "أنت على أحدث إصدار مستقر."
            }
            assertEquals(AppUpdateStatus.Current, updater.status.value)
            inst.runOnMainSync { ui(second).isArabic = false }
            waitFor("same status switches back") { ui(second).updateMessage == "You are up to date." }
            assertEquals(AppUpdateStatus.Current, updater.status.value)
            state.value = AppUpdateStatus.Failed(UpdateFailure.CACHE_LIMIT)
            waitFor("manual recovery English") {
                ui(second).updateMessage?.contains("without uninstalling or clearing data") == true
            }
            inst.runOnMainSync { ui(second).isArabic = true }
            waitFor("manual recovery Arabic") {
                ui(second).updateMessage?.contains("دون حذفه أو مسح بياناته") == true
            }
            assertEquals(AppUpdateStatus.Failed(UpdateFailure.CACHE_LIMIT), updater.status.value)
            inst.sendStatus(0, android.os.Bundle().apply { putString("ota_locale", "retained_reopen_en_switch_ar_en_and_cache_notice") })
        } finally {
            inst.runOnMainSync { activity?.finish() }
            settings.language = originalLanguage
            state.value = AppUpdateStatus.Idle
        }
    }
}
