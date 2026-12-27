package com.silentexec.android

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.mutableStateOf
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.SkillManifest
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.components.PermissionsHubSheet
import com.silentexec.android.ui.components.SkillsManagerSheet
import com.silentexec.android.ui.screens.SettingsScreen
import com.silentexec.android.ui.theme.SilentExecTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Actual Compose screens, synthetic state and callbacks. No real permission grants,
 * clipboard copying, updates, skill persistence, bridge connections or model calls.
 * The workflow may set font_scale=1.30 or 2.0 before running this debug-only fixture.
 */
class SettingsCompactUiFixtureTest {
    @Test
    fun settingsDiagnosticAndPermissionActionsRemainAccessible() {
        forEachLocale { inst, activity, arabic, dark ->
            val hubOpen = mutableStateOf(false)
            val refreshed = AtomicInteger()
            val copied = AtomicInteger()
            val permissionsOpened = AtomicInteger()
            val accessRequests = AtomicInteger()
            val text = if (arabic) Labels(
                "متقدم", "المطور", "بسيط", "إدارة الأذونات", "ليس الآن",
                "مطلوب للتحكم بالشاشة", "قواعد GBNF الصارمة", "تحديث التشخيص",
                "نسخ تقرير التشخيص"
            ) else Labels(
                "Advanced", "Developer", "Simple", "Manage permissions", "Not now",
                "For screen control", "Strict GBNF Grammar", "Refresh diagnostics",
                "Copy Diagnostic Report"
            )
            inst.runOnMainSync {
                val state = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java].uiState
                state.isArabic = arabic
                state.showPermissionsHub = false
                state.accessibilityEnabled = false
                activity.setContent {
                    SilentExecTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT, arabic) {
                        SettingsScreen(
                            state = state,
                            onSetLanguage = {},
                            onSetTheme = {},
                            onSetExecutionMode = {},
                            onSetExecutionEngine = {},
                            onSetThinkingMode = {},
                            onSetSafeMode = {},
                            contextWindowSize = 32768,
                            observedLocalContextSize = 4096,
                            onRefreshDiagnostics = { refreshed.incrementAndGet() },
                            onCopyDiagnosticReport = { copied.incrementAndGet() },
                            onRequestShizuku = {},
                            onSaveBridgeConfig = {},
                            onOpenAccessibilitySettings = {},
                            onOpenOverlaySettings = {},
                            onOpenPermissionsHub = {
                                permissionsOpened.incrementAndGet()
                                hubOpen.value = true
                            },
                            onCheckForUpdate = {},
                            onInstallUpdate = {}
                        )
                        if (hubOpen.value) {
                            PermissionsHubSheet(
                                state = state,
                                onDismiss = { hubOpen.value = false },
                                onOpenAccessibility = { accessRequests.incrementAndGet() },
                                onOpenOverlay = {},
                                onRequestBatteryUnrestricted = {},
                                onRequestNotifications = {},
                                onRequestMicrophone = {},
                                onShizukuAction = {}
                            )
                        }
                    }
                }
            }
            val pkg = inst.targetContext.packageName
            val density = activity.resources.displayMetrics.density
            clickTarget(inst, pkg, text.advanced, density)
            awaitLabel(inst, pkg, text.grammar, direction = 1)
            screenshot(inst, "settings-advanced", arabic, dark)

            clickTarget(inst, pkg, text.developer, density, direction = -1)
            clickTarget(inst, pkg, text.refresh, density, direction = 1)
            assertEquals(1, refreshed.get())
            clickTarget(inst, pkg, text.copy, density, direction = 1)
            assertEquals(1, copied.get())
            screenshot(inst, "settings-diagnostics", arabic, dark)

            clickTarget(inst, pkg, text.simple, density, direction = -1)
            clickTarget(inst, pkg, text.permissions, density, direction = 1)
            assertEquals(1, permissionsOpened.get())
            awaitLabel(inst, pkg, text.permissionHelp, direction = 1)
            screenshot(inst, "settings-permissions", arabic, dark)
            clickTarget(inst, pkg, text.dismiss, density, direction = -1)
            inst.runOnMainSync {
                assertTrue("Permission sheet should be dismissed", !hubOpen.value)
                assertEquals("Dismiss may not grant screen control", 0, accessRequests.get())
            }
            marker(inst, "settings", arabic)
        }
    }

    @Test
    fun skillsListAndCreateDialogKeepNamedTouchTargetsAccessible() {
        forEachLocale { inst, activity, arabic, dark ->
            val open = mutableStateOf(true)
            val toggles = AtomicInteger()
            val deletes = AtomicInteger()
            val creates = AtomicInteger()
            val skill = SkillManifest(
                id = "fixture-custom",
                name = "Fixture skill",
                nameAr = "مهارة اختبارية",
                description = "Synthetic tool description.",
                descriptionAr = "وصف أداة تجريبية.",
                toolName = "fixture_tool",
                enabled = true,
                isBuiltIn = false
            )
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT, arabic) {
                        if (open.value) SkillsManagerSheet(
                            isArabic = arabic,
                            skills = listOf(skill),
                            onToggleSkill = { _, _ -> toggles.incrementAndGet() },
                            onCreateCustomSkill = { _, _, _ -> creates.incrementAndGet() },
                            onDeleteCustomSkill = { deletes.incrementAndGet() },
                            onDismiss = { open.value = false }
                        )
                    }
                }
            }
            val pkg = inst.targetContext.packageName
            val density = activity.resources.displayMetrics.density
            val toggle = if (arabic) "تفعيل مهارة اختبارية" else "Enable Fixture skill"
            val delete = if (arabic) "حذف مهارة اختبارية" else "Delete Fixture skill"
            clickTarget(inst, pkg, toggle, density, direction = 1)
            assertEquals(1, toggles.get())
            clickTarget(inst, pkg, delete, density, direction = 1)
            assertEquals(1, deletes.get())
            screenshot(inst, "settings-skills", arabic, dark)
            clickTarget(inst, pkg, if (arabic) "إضافة" else "Create", density, direction = -1)
            awaitLabel(inst, pkg, if (arabic) "إنشاء مهارة مخصصة" else "Create Custom Skill")
            val save = awaitLabel(inst, pkg, if (arabic) "حفظ" else "Save")
            assertTrue("Blank custom skill may not be submitted", !save.isEnabled)
            screenshot(inst, "settings-skill-create", arabic, dark)
            clickTarget(inst, pkg, if (arabic) "إلغاء" else "Cancel", density)
            assertEquals(0, creates.get())
            marker(inst, "skills", arabic)
        }
    }

    private data class Labels(
        val advanced: String, val developer: String, val simple: String,
        val permissions: String, val dismiss: String, val permissionHelp: String,
        val grammar: String, val refresh: String, val copy: String
    )

    private fun forEachLocale(block: (Instrumentation, MainActivity, Boolean, Boolean) -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug") { "Debug emulator fixture only" }
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val savedLanguage = prefs.getString(AppSettings.KEY_LANGUAGE, null)
        val savedLocales = AppCompatDelegate.getApplicationLocales()
        val dark = InstrumentationRegistry.getArguments().getString("settingsTheme") != "light"
        AppSettings(context).onboardingReadinessShown = true
        val expectedScale = InstrumentationRegistry.getArguments().getString("expectFontScale")?.toFloatOrNull()
        try {
            for (arabic in listOf(false, true)) {
                val lang = if (arabic) "ar" else "en"
                check(prefs.edit().putString(AppSettings.KEY_LANGUAGE, lang).commit())
                inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang)) }
                val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                try {
                    awaitUiFixtureOwner(inst, activity)
                    assertEquals(lang, activity.resources.configuration.locales[0].language)
                    expectedScale?.let { assertTrue("Expected font scale $it", activity.resources.configuration.fontScale >= it - 0.01f) }
                    block(inst, activity, arabic, dark)
                } finally {
                    inst.runOnMainSync { activity.finish() }
                    inst.waitForIdleSync()
                }
            }
        } finally {
            val edit = prefs.edit()
            if (savedLanguage == null) edit.remove(AppSettings.KEY_LANGUAGE) else edit.putString(AppSettings.KEY_LANGUAGE, savedLanguage)
            check(edit.commit())
            inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(savedLocales) }
        }
    }

    private fun marker(inst: Instrumentation, stage: String, arabic: Boolean) {
        inst.sendStatus(0, Bundle().apply {
            putString("settings_compact_fixture", "$stage:${if (arabic) "ar" else "en"}")
        })
    }

    private fun screenshot(inst: Instrumentation, stem: String, arabic: Boolean, dark: Boolean) {
        if (InstrumentationRegistry.getArguments().getString("captureUiEvidence") != "true") return
        inst.waitForIdleSync()
        SystemClock.sleep(400)
        val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
        try {
            File(inst.targetContext.filesDir, "$stem-${if (arabic) "ar" else "en"}-${if (dark) "dark" else "light"}.png")
                .outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun awaitLabel(inst: Instrumentation, pkg: String, label: String, direction: Int = 0): AccessibilityNodeInfo {
        val end = SystemClock.uptimeMillis() + 20_000
        var nextSwipe = SystemClock.uptimeMillis() + 700
        var swipes = 0
        while (SystemClock.uptimeMillis() < end) {
            val root = inst.uiAutomation.rootInActiveWindow
            if (root != null && root.packageName?.toString() == pkg) {
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                nodes.add(root)
                while (nodes.isNotEmpty()) {
                    val node = nodes.removeFirst()
                    if (node.packageName?.toString() == pkg && node.isVisibleToUser &&
                        (node.text?.toString()?.contains(label) == true || node.contentDescription?.toString()?.contains(label) == true)
                    ) return node
                    for (i in 0 until node.childCount) node.getChild(i)?.let(nodes::add)
                }
                if (direction != 0 && swipes < 12 && SystemClock.uptimeMillis() >= nextSwipe) {
                    val r = Rect().also { root.getBoundsInScreen(it) }
                    val from = if (direction > 0) 78 else 30
                    val to = if (direction > 0) 32 else 78
                    val command = "input swipe ${r.centerX()} ${r.top+r.height()*from/100} ${r.centerX()} ${r.top+r.height()*to/100} 400"
                    ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
                    swipes++
                    nextSwipe = SystemClock.uptimeMillis() + 750
                }
            }
            SystemClock.sleep(150)
        }
        throw AssertionError("Control not found: $label")
    }

    private fun clickTarget(inst: Instrumentation, pkg: String, label: String, density: Float, direction: Int = 0) {
        val text = awaitLabel(inst, pkg, label, direction)
        val target = generateSequence(text) { it.parent }.firstOrNull {
            it.packageName?.toString() == pkg && it.isVisibleToUser && it.isClickable && it.isEnabled
        } ?: throw AssertionError("No enabled target for $label")
        val r = Rect().also { target.getBoundsInScreen(it) }
        assertTrue("Visible target too small: $label $r", r.width() >= 48*density-1 && r.height() >= 48*density-1)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, r.exactCenterX(), r.exactCenterY(), 0)
            try { check(inst.uiAutomation.injectInputEvent(e, true)) } finally { e.recycle() }
        }
        inst.waitForIdleSync()
    }
}
