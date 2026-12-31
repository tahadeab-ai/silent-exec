package com.silentexec.android

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.mutableStateOf
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.SkillManifest
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.components.PermissionsHubSheet
import com.silentexec.android.ui.components.CompactNavigationBar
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
            val themeChanges = AtomicInteger()
            val modeChanges = AtomicInteger()
            val contextChanges = AtomicInteger()
            val skillOpenings = AtomicInteger()
            val updateChecks = AtomicInteger()
            val cleanupRetries = AtomicInteger()
            val bridgeSaves = AtomicInteger()
            val directAccessRequests = AtomicInteger()
            val requestedContext = mutableStateOf(32768)
            val text = if (arabic) Labels(
                "إعدادات متقدمة", "التشخيص والأداء", "التشغيل التجريبي",
                "المظهر", "الدردشة والنموذج", "ضبط النموذج", "سلوك الوكيل",
                "الأذونات والمهارات", "حول التطبيق والتحديثات", "رجوع",
                "إدارة الأذونات", "ليس الآن", "مطلوب للتحكم بالشاشة",
                "قواعد GBNF الصارمة", "تحديث التشخيص", "نسخ تقرير التشخيص"
            ) else Labels(
                "Advanced settings", "Diagnostics & performance", "Experimental runtime",
                "Appearance", "Chat & model", "Model tuning", "Agent behavior",
                "Permissions & skills", "About & updates", "Back",
                "Manage permissions", "Not now", "For screen control",
                "Strict GBNF Grammar", "Refresh diagnostics", "Copy Diagnostic Report"
            )
            inst.runOnMainSync {
                val state = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java].uiState
                state.isArabic = arabic
                state.showPermissionsHub = false
                state.accessibilityEnabled = false
                state.themeMode = ThemeMode.SYSTEM
                state.executionMode = com.silentexec.android.core.ExecutionMode.DRY_RUN
                state.isRunning = false
                state.isCheckingUpdate = false
                state.updateDownloadProgress = null
                state.updateReady = false
                state.updateCleanupRequired = false
                state.availableRelease = null
                state.bridgeToken = "synthetic-settings-token"
                activity.setContent {
                    SilentExecTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT, arabic) {
                        // Match the idle production Scaffold, including real bottom navigation
                        // and its edge-to-edge inset contract. Callbacks remain synthetic.
                        Scaffold(
                            modifier = Modifier.imePadding(),
                            bottomBar = {
                                CompactNavigationBar(
                                    activeTab = AgentTab.SETTINGS,
                                    isArabic = arabic,
                                    onSelect = {}
                                )
                            }
                        ) { innerPadding ->
                            SettingsScreen(
                                state = state,
                                onSetLanguage = {},
                                onSetTheme = { state.themeMode = it; themeChanges.incrementAndGet() },
                                onSetExecutionMode = { state.executionMode = it; modeChanges.incrementAndGet() },
                                onSetExecutionEngine = {},
                                onSetThinkingMode = {},
                                onSetSafeMode = {},
                                onSetFastRouterEnabled = { state.fastRouterEnabled = it },
                                contextWindowSize = requestedContext.value,
                                onSetContextWindow = { requestedContext.value = it; contextChanges.incrementAndGet() },
                                observedLocalContextSize = 4096,
                                onRefreshDiagnostics = { refreshed.incrementAndGet() },
                                onCopyDiagnosticReport = { copied.incrementAndGet() },
                                onRequestShizuku = {},
                                onSaveBridgeConfig = { bridgeSaves.incrementAndGet() },
                                onOpenAccessibilitySettings = { directAccessRequests.incrementAndGet() },
                                onOpenOverlaySettings = {},
                                onOpenPermissionsHub = {
                                    permissionsOpened.incrementAndGet()
                                    hubOpen.value = true
                                },
                                onOpenSkillsManager = { skillOpenings.incrementAndGet() },
                                onCheckForUpdate = { updateChecks.incrementAndGet() },
                                onInstallUpdate = {},
                                onCancelUpdate = { cleanupRetries.incrementAndGet() },
                                modifier = Modifier.padding(innerPadding)
                            )
                        }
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
            // Compact category index: no actionable settings are exposed until their page opens.
            assertTrue(visibleLabel(inst, pkg, text.refresh) == null)
            assertTrue(visibleLabel(inst, pkg, text.permissions) == null)
            fun backOnePage() {
                val target = awaitTarget(inst, pkg, text.back, density)
                // The name must belong to the enabled clickable button itself,
                // not an unlabeled parent of a separately described glyph.
                assertTrue("Back owner is still current", target.node.refresh())
                assertEquals(text.back, target.node.contentDescription?.toString())
                assertTrue(target.node.isVisibleToUser && target.node.isEnabled && target.node.isClickable)
                assertTrue(target.node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                assertEquals(target.bounds, bounds(target.node))
                tap(inst, target.bounds)
                inst.waitForIdleSync()
                inst.sendStatus(0, Bundle().apply {
                    putString("settings_back_named_button", if (arabic) "ar" else "en")
                })
            }

            clickTarget(inst, pkg, text.appearance, density, direction = 1)
            clickTarget(inst, pkg, if (arabic) "فاتح" else "Light", density, direction = 1)
            awaitCondition(inst, "One actual theme callback") { themeChanges.get() == 1 }
            backOnePage()

            clickTarget(inst, pkg, text.chat, density, direction = 1)
            awaitLabel(inst, pkg, if (arabic) "النموذج ووضع التشغيل" else "Active Model & Preset", direction = 1)
            clickTarget(inst, pkg, if (arabic) "السرعة (4K)" else "Speed (4K)", density, direction = 1)
            awaitCondition(inst, "One actual context preset callback") { contextChanges.get() == 1 }
            inst.runOnMainSync { assertEquals(4096, requestedContext.value) }
            clickTarget(inst, pkg, text.tuning, density, direction = 1)
            awaitLabel(inst, pkg, if (arabic) "نافذة السياق المطلوبة" else "Requested context window", direction = 1)
            // The system Back action, not just the toolbar, returns to the correct parent.
            inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            awaitLabel(inst, pkg, if (arabic) "النموذج ووضع التشغيل" else "Active Model & Preset", direction = 1)
            backOnePage()

            clickTarget(inst, pkg, text.agent, density, direction = 1)
            clickTarget(inst, pkg, activity.getString(R.string.agent_mode_interactive), density, direction = 1)
            awaitCondition(inst, "One actual execution-mode callback") { modeChanges.get() == 1 }
            backOnePage()

            clickTarget(inst, pkg, text.advanced, density, direction = 1)
            clickTarget(inst, pkg, text.experimental, density, direction = 1)
            awaitLabel(inst, pkg, text.grammar, direction = 1)
            assertReadableSettingsTitle(inst, activity, pkg, text.experimental, dark)
            screenshot(inst, "settings-advanced", arabic, dark)
            backOnePage()

            clickTarget(inst, pkg, text.diagnostics, density, direction = 1)
            clickTarget(inst, pkg, text.refresh, density, direction = 1)
            awaitCondition(inst, "Refresh callback exactly once") { refreshed.get() == 1 }
            clickTarget(inst, pkg, text.copy, density, direction = 1)
            awaitCondition(inst, "Copy callback exactly once") { copied.get() == 1 }
            assertReadableSettingsTitle(inst, activity, pkg, text.diagnostics, dark)
            screenshot(inst, "settings-diagnostics", arabic, dark)
            val performanceTitle = if (arabic) "لوحة قياس الأداء (4 مقاييس)" else "4-Metric Performance Dashboard"
            awaitLabel(inst, pkg, performanceTitle, direction = 1)
            assertReadableSettingsTitle(inst, activity, pkg, performanceTitle, dark)
            backOnePage() // Diagnostics -> Advanced

            clickTarget(inst, pkg, if (arabic) "جسر الحاسوب" else "Desktop bridge", density, direction = 1)
            val bridgeToken = awaitEditable(inst, pkg, if (arabic) "رمز الاقتران" else "Pairing Token",
                direction = 1, density = density)
            assertTrue("Pairing token must be a password field", bridgeToken.isPassword)
            assertTrue("Raw pairing token must not appear as a visible label",
                visibleLabel(inst, pkg, "synthetic-settings-token") == null)
            clickTarget(inst, pkg, if (arabic) "حفظ إعدادات الجسر" else "Save Bridge Pairing", density, direction = 1)
            awaitCondition(inst, "One synthetic bridge save") { bridgeSaves.get() == 1 }
            backOnePage() // Desktop bridge -> Advanced
            backOnePage() // Advanced -> Settings

            clickTarget(inst, pkg, text.about, density, direction = 1)
            clickTarget(inst, pkg, if (arabic) "فحص التحديث" else "Check Update", density, direction = 1)
            awaitCondition(inst, "One actual update-check callback") { updateChecks.get() == 1 }
            inst.runOnMainSync {
                ViewModelProvider(activity)[SilentExecSessionViewModel::class.java].uiState.updateCleanupRequired = true
            }
            val blockedCheck = awaitTarget(inst, pkg, if (arabic) "فحص التحديث" else "Check Update", density, enabled = false)
            assertTrue("Update check remains disabled during required cleanup", !blockedCheck.node.isEnabled)
            clickTarget(inst, pkg, if (arabic) "إعادة محاولة التنظيف" else "Retry cleanup", density, direction = 1)
            awaitCondition(inst, "One actual cleanup retry callback") { cleanupRetries.get() == 1 }
            backOnePage()

            clickTarget(inst, pkg, text.privacy, density, direction = 1)
            clickTarget(inst, pkg, if (arabic) "إدارة" else "Manage", density, direction = 1)
            awaitCondition(inst, "One actual skills manager callback") { skillOpenings.get() == 1 }
            clickTarget(inst, pkg, if (arabic) "تفاصيل أذونات النظام" else "System permission details", density, direction = 1)
            assertEquals("Opening the page cannot request screen control", 0, directAccessRequests.get())
            clickTarget(inst, pkg, if (arabic) "تفعيل الوصول" else "Enable A11y", density, direction = 1)
            awaitCondition(inst, "One explicit accessibility settings callback") { directAccessRequests.get() == 1 }
            backOnePage()
            clickTarget(inst, pkg, text.permissions, density, direction = -1)
            awaitCondition(inst, "Permission sheet opened exactly once") { permissionsOpened.get() == 1 }
            awaitLabel(inst, pkg, text.permissionHelp, direction = 1)
            assertReadablePermissionStatusBar(inst, activity, dark)
            screenshot(inst, "settings-permissions", arabic, dark)
            clickTarget(inst, pkg, text.dismiss, density, direction = -1)
            awaitCondition(inst, "Permission dismiss callback and closed sheet") {
                var closed = false
                inst.runOnMainSync { closed = !hubOpen.value }
                closed && visibleLabel(inst, pkg, text.dismiss) == null
            }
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
            val fixtureSkills = mutableStateOf(listOf(skill))
            val createdName = if (arabic) "مهارة جديدة تجريبية" else "New fixture skill"
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT, arabic) {
                        if (open.value) SkillsManagerSheet(
                            isArabic = arabic,
                            skills = fixtureSkills.value,
                            onToggleSkill = { id, enabled ->
                                check(id == skill.id && !enabled)
                                fixtureSkills.value = fixtureSkills.value.map {
                                    if (it.id == id) it.copy(enabled = enabled) else it
                                }
                                toggles.incrementAndGet()
                            },
                            onCreateCustomSkill = { name, description, instructions ->
                                check(name == createdName && description.isEmpty() && instructions.isEmpty())
                                fixtureSkills.value = fixtureSkills.value + skill.copy(
                                    id = "fixture-created", name = name, nameAr = name
                                )
                                creates.incrementAndGet()
                            },
                            onDeleteCustomSkill = { id ->
                                check(id == skill.id)
                                fixtureSkills.value = fixtureSkills.value.filterNot { it.id == id }
                                deletes.incrementAndGet()
                            },
                            onDismiss = { open.value = false }
                        )
                    }
                }
            }
            val pkg = inst.targetContext.packageName
            val density = activity.resources.displayMetrics.density
            val toggle = if (arabic) "تفعيل مهارة اختبارية" else "Enable Fixture skill"
            val delete = if (arabic) "حذف مهارة اختبارية" else "Delete Fixture skill"
            val create = if (arabic) "إضافة" else "Create"
            val dialogTitle = if (arabic) "إنشاء مهارة مخصصة" else "Create Custom Skill"
            val save = if (arabic) "حفظ" else "Save"
            val cancel = if (arabic) "إلغاء" else "Cancel"

            clickTarget(inst, pkg, toggle, density, direction = 1)
            awaitCondition(inst, "Real skill toggle callback and unchecked state") {
                var unchecked = false
                inst.runOnMainSync { unchecked = fixtureSkills.value.singleOrNull()?.enabled == false }
                toggles.get() == 1 && unchecked
            }
            // Retain a real screenshot of the populated skill list before deleting it.
            screenshot(inst, "settings-skills", arabic, dark)
            clickTarget(inst, pkg, delete, density, direction = 1, physicalScrollFallback = true)
            awaitCondition(inst, "Real skill deletion callback and absence") {
                var empty = false
                inst.runOnMainSync { empty = fixtureSkills.value.isEmpty() }
                deletes.get() == 1 && empty && visibleLabel(inst, pkg, toggle) == null
            }
            clickTarget(inst, pkg, create, density, direction = -1)
            awaitLabel(inst, pkg, dialogTitle)
            val blankSave = awaitTarget(inst, pkg, save, density, enabled = false)
            assertTrue("Blank custom skill may not be submitted", !blankSave.node.isEnabled)
            // Attempt one actual touch on the disabled button; must not call onCreate.
            tap(inst, blankSave.bounds)
            inst.waitForIdleSync()
            SystemClock.sleep(450)
            assertEquals("Disabled Save must not create a skill", 0, creates.get())
            awaitLabel(inst, pkg, dialogTitle)
            screenshot(inst, "settings-skill-create", arabic, dark)
            clickTarget(inst, pkg, cancel, density)
            awaitCondition(inst, "Create dialog cancelled") { visibleLabel(inst, pkg, dialogTitle) == null }
            assertEquals(0, creates.get())

            clickTarget(inst, pkg, create, density, direction = -1)
            awaitLabel(inst, pkg, dialogTitle)
            // This is actual editable-field accessibility input with a synthetic name;
            // no file persistence, permission changes or model calls are wired.
            val inputLabel = if (arabic) "اسم المهارة" else "Skill Name"
            val input = awaitEditable(inst, pkg, inputLabel)
            assertTrue("Set synthetic name through actual editable field", input.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, createdName) }
            ))
            awaitCondition(inst, "Synthetic name visible in dialog") { visibleLabel(inst, pkg, createdName) != null }
            clickTarget(inst, pkg, save, density)
            awaitCondition(inst, "Real create callback and dialog closure") {
                var created = false
                inst.runOnMainSync { created = fixtureSkills.value.singleOrNull()?.name == createdName }
                creates.get() == 1 && created && visibleLabel(inst, pkg, dialogTitle) == null
            }
            awaitLabel(inst, pkg, createdName, direction = 1)
            assertEquals(1, toggles.get())
            assertEquals(1, deletes.get())
            assertEquals(1, creates.get())
            marker(inst, "skills", arabic)
        }
    }

    private data class Labels(
        val advanced: String, val diagnostics: String, val experimental: String,
        val appearance: String, val chat: String, val tuning: String, val agent: String,
        val privacy: String, val about: String, val back: String,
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
            val selectedLocale = InstrumentationRegistry.getArguments().getString("settingsLocale")
            val locales = when (selectedLocale) {
                null -> listOf(false, true)
                "en" -> listOf(false)
                "ar" -> listOf(true)
                else -> error("Unexpected settingsLocale")
            }
            for (arabic in locales) {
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

    // Real rendered pixels, not just a semantics label or theoretical palette.
    private fun statusInset(activity: MainActivity): Int =
        checkNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView))
            .getInsets(WindowInsetsCompat.Type.statusBars()).top

    private fun relativeLuminance(pixel: Int): Double {
        fun linear(channel: Int): Double {
            val s = channel / 255.0
            return if (s <= 0.04045) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * linear(Color.red(pixel)) + 0.7152 * linear(Color.green(pixel)) +
            0.0722 * linear(Color.blue(pixel))
    }

    private fun assertPixelContrast(bitmap: Bitmap, area: Rect, dark: Boolean, message: String) {
        val crop = Rect(area)
        assertTrue("$message: nonempty screenshot region", crop.intersect(0, 0, bitmap.width, bitmap.height))
        val pixels = IntArray(crop.width() * crop.height())
        bitmap.getPixels(pixels, 0, crop.width(), crop.left, crop.top, crop.width(), crop.height())
        // The flat background is the most frequent pixel in these isolated
        // title/status regions. Check actual foreground polarity and >=4.5:1
        // contrast; antialiased edge pixels alone cannot satisfy this.
        val backdrop = pixels.asIterable().groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?: error("$message: missing background")
        val bg = relativeLuminance(backdrop)
        assertTrue("$message: theme background polarity", if (dark) bg < 0.5 else bg > 0.3)
        val distinctInk = pixels.count { pixel ->
            val fg = relativeLuminance(pixel)
            val contrast = (maxOf(bg, fg) + 0.05) / (minOf(bg, fg) + 0.05)
            contrast >= 4.5 && (if (dark) fg > bg else fg < bg)
        }
        assertTrue("$message: actual readable foreground pixels ($distinctInk)", distinctInk >= 12)
    }

    private fun assertReadableSettingsTitle(
        inst: Instrumentation, activity: MainActivity, pkg: String, label: String, dark: Boolean
    ) {
        inst.waitForIdleSync()
        val title = awaitLabel(inst, pkg, label)
        val area = bounds(title)
        val top = statusInset(activity)
        assertTrue("$label: must not overlap the status bar ($area, inset=$top)", area.top >= top)
        val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
        try { assertPixelContrast(bitmap, area, dark, label) } finally { bitmap.recycle() }
    }

    private fun assertReadablePermissionStatusBar(inst: Instrumentation, activity: MainActivity, dark: Boolean) {
        inst.waitForIdleSync()
        // Let the sheet's actual dialog appear and finish its transition.
        SystemClock.sleep(400)
        val top = statusInset(activity)
        assertTrue("Visible status bar inset", top > 0)
        val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
        try {
            // Actual status-bar glyphs, excluding app content below its inset.
            // The sheet scrims the activity background, so use the actual
            // sampled backdrop rather than comparing to a hard-coded color.
            assertPixelContrast(bitmap, Rect(0, 0, bitmap.width, top), dark, "Permission status bar")
        } finally { bitmap.recycle() }
    }

    private data class Target(val node: AccessibilityNodeInfo, val bounds: Rect)

    private fun matchesLabel(node: AccessibilityNodeInfo, label: String): Boolean =
        listOf(node.text, node.contentDescription, node.hintText).any { value ->
            value?.toString()?.let { text -> text.trim() == label || text.lineSequence().any { it.trim() == label } } == true
        }

    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also { node.getBoundsInScreen(it) }

    private fun nodes(root: AccessibilityNodeInfo, pkg: String): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            if (node.packageName?.toString() == pkg && node.isVisibleToUser) result.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
        }
        return result
    }

    private fun activeRoot(inst: Instrumentation, pkg: String): AccessibilityNodeInfo? =
        inst.uiAutomation.rootInActiveWindow?.takeIf { it.packageName?.toString() == pkg }

    private fun visibleLabel(inst: Instrumentation, pkg: String, label: String): AccessibilityNodeInfo? =
        activeRoot(inst, pkg)?.let { root -> nodes(root, pkg).firstOrNull { matchesLabel(it, label) } }

    private fun actionNode(node: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? =
        generateSequence(node) { it.parent }.firstOrNull {
            it.packageName?.toString() == pkg && it.isVisibleToUser &&
                (it.isClickable || it.actionList.any { a -> a.id == AccessibilityNodeInfo.ACTION_CLICK } ||
                    it.className?.toString() in setOf("android.widget.Button", "android.widget.Switch", "android.widget.CheckBox"))
        }

    private fun scroll(inst: Instrumentation, root: AccessibilityNodeInfo, pkg: String, direction: Int,
                       near: AccessibilityNodeInfo? = null): Boolean {
        val action = if (direction > 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val candidates = generateSequence(near) { it.parent }.filter {
            it.isVisibleToUser && it.packageName?.toString() == pkg && it.isScrollable
        }.toList() + nodes(root, pkg).filter { it.isScrollable }
            .sortedByDescending { bounds(it).let { r -> r.width().toLong() * r.height() } }
        // LazyColumn/verticalScroll expose real scroll actions. Prefer the nearest
        // scroll container instead of swiping over an unrelated slider or scrim.
        for (node in candidates.distinctBy { bounds(it) }) {
            if (node.actionList.any { it.id == action } && node.performAction(action)) return true
        }
        return false
    }

    private fun dragScrollableViewport(inst: Instrumentation, root: AccessibilityNodeInfo, pkg: String,
                                       direction: Int, near: AccessibilityNodeInfo?): Boolean {
        val viewport = generateSequence(near) { it.parent }.firstOrNull {
            it.packageName?.toString() == pkg && it.isVisibleToUser && it.isScrollable
        } ?: nodes(root, pkg).filter { it.isScrollable }
            .maxByOrNull { bounds(it).let { r -> r.width().toLong() * r.height() } } ?: return false
        val r = bounds(viewport)
        if (r.height() < 120 || r.width() < 50) return false
        val x = r.exactCenterX()
        val y1 = r.top + r.height() * if (direction > 0) 0.78f else 0.22f
        val y2 = r.top + r.height() * if (direction > 0) 0.22f else 0.78f
        val down = SystemClock.uptimeMillis()
        for (i in 0..12) {
            val action = when (i) {
                0 -> MotionEvent.ACTION_DOWN
                12 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x,
                y1 + (y2 - y1) * i / 12f, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { check(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            if (i < 12) SystemClock.sleep(25)
        }
        return true
    }

    private fun awaitLabel(inst: Instrumentation, pkg: String, label: String, direction: Int = 0): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 25_000
        var nextScroll = SystemClock.uptimeMillis() + 900
        var reverse = false
        var scrolls = 0
        while (SystemClock.uptimeMillis() < deadline) {
            val root = activeRoot(inst, pkg)
            if (root != null) {
                nodes(root, pkg).firstOrNull { matchesLabel(it, label) }?.let { return it }
                if (direction != 0 && scrolls < 30 && SystemClock.uptimeMillis() >= nextScroll) {
                    val moved = scroll(inst, root, pkg, if (reverse) -direction else direction)
                    if (!moved) reverse = !reverse
                    scrolls++
                    nextScroll = SystemClock.uptimeMillis() + 500
                }
            }
            SystemClock.sleep(150)
        }
        throw AssertionError("Exact visible label not found: $label")
    }

    private fun awaitTarget(inst: Instrumentation, pkg: String, label: String, density: Float,
                            direction: Int = 0, enabled: Boolean = true,
                            physicalScrollFallback: Boolean = false): Target {
        val deadline = SystemClock.uptimeMillis() + 30_000
        val minimum = 48f * density - 1f
        var stable: Rect? = null
        var sameBoundsSince = 0L
        var nextScroll = SystemClock.uptimeMillis() + 900
        var reverse = false
        var scrolls = 0
        var observed = "none"
        while (SystemClock.uptimeMillis() < deadline) {
            val root = activeRoot(inst, pkg)
            if (root != null) {
                val candidates = nodes(root, pkg).filter { matchesLabel(it, label) }
                    .mapNotNull { actionNode(it, pkg) }.distinctBy { bounds(it) }
                val candidate = candidates.singleOrNull()
                val r = candidate?.let { bounds(it) }
                observed = if (r == null) "matches=${candidates.size}"
                    else "bounds=$r enabled=${candidate?.isEnabled}"
                if (candidate != null && r != null && candidate.isEnabled == enabled &&
                    r.width() >= minimum && r.height() >= minimum) {
                    if (stable == r) {
                        if (SystemClock.uptimeMillis() - sameBoundsSince >= 450) return Target(candidate, r)
                    } else {
                        stable = r
                        sameBoundsSince = SystemClock.uptimeMillis()
                    }
                } else {
                    stable = null
                    if (direction != 0 && (r == null || r.width() < minimum || r.height() < minimum) &&
                        scrolls < 30 && SystemClock.uptimeMillis() >= nextScroll) {
                        // A visible but clipped control must be scrolled into view;
                        // 48dp measured after clipping is not its intrinsic target size.
                        val viewport = candidate?.let { node ->
                            generateSequence(node) { it.parent }.firstOrNull { it.isScrollable }?.let { bounds(it) }
                        } ?: bounds(root)
                        val toward = if (r != null && r.height() < minimum)
                            (if (r.centerY() > viewport.centerY()) 1 else -1)
                        else if (reverse) -direction else direction
                        // A successful semantics scroll request can still leave a
                        // modal nested-scroll viewport at the same offset. Alternate
                        // with a real drag for the skills delete regression only.
                        val moved = if (physicalScrollFallback && scrolls % 2 == 1) {
                            dragScrollableViewport(inst, root, pkg, toward, candidate)
                        } else scroll(inst, root, pkg, toward, candidate)
                        if (!moved) reverse = !reverse
                        scrolls++
                        nextScroll = SystemClock.uptimeMillis() + 500
                    }
                }
            }
            SystemClock.sleep(150)
        }
        throw AssertionError("No stable fully visible 48dp ${if (enabled) "enabled" else "disabled"} target: $label ($observed)")
    }

    private fun awaitEditable(
        inst: Instrumentation, pkg: String, label: String,
        direction: Int = 0, density: Float? = null
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + (if (direction == 0) 15_000L else 30_000L)
        val minimum = density?.let { 48f * it - 1f }
        var nextScroll = SystemClock.uptimeMillis() + 900L
        var reverse = false
        var scrolls = 0
        while (SystemClock.uptimeMillis() < deadline) {
            val root = activeRoot(inst, pkg)
            if (root != null) {
                val all = nodes(root, pkg)
                val labels = all.filter { matchesLabel(it, label) }
                val named = labels.mapNotNull { node ->
                    generateSequence(node) { it.parent }.firstOrNull {
                        it.packageName?.toString() == pkg && it.isVisibleToUser && it.isEditable && it.isEnabled
                    }
                }.distinctBy { bounds(it) }
                val labelNode = if (direction == 0) labels.firstOrNull()
                    else labels.distinctBy { bounds(it) }.singleOrNull()
                var candidate = named.singleOrNull()
                if (candidate == null && labelNode != null && (direction == 0 || named.isEmpty())) {
                    val labelRect = bounds(labelNode)
                    // Compose may expose a separate label node. On a scrolling
                    // form, require exactly one editable intersecting that actual
                    // label, not just the first field in the screen.
                    candidate = if (direction != 0) {
                        all.filter { it.isEditable && it.isEnabled && Rect.intersects(bounds(it), labelRect) }
                            .distinctBy { bounds(it) }.singleOrNull()
                    } else {
                        // Retain the existing dialog-name behavior for the skills fixture.
                        all.firstOrNull { it.isEditable && it.isEnabled }
                            ?.takeIf { Rect.intersects(bounds(it), labelRect) }
                    }
                }
                val r = candidate?.let { bounds(it) }
                if (candidate != null && r != null && !r.isEmpty &&
                    (minimum == null || (r.width() >= minimum && r.height() >= minimum))) {
                    return candidate
                }
                if (direction != 0 && scrolls < 30 && SystemClock.uptimeMillis() >= nextScroll) {
                    val near = candidate ?: labelNode
                    val viewport = near?.let { node ->
                        generateSequence(node) { it.parent }.firstOrNull { it.isScrollable }?.let { bounds(it) }
                    } ?: bounds(root)
                    val toward = if (r != null && minimum != null && r.height() < minimum) {
                        if (r.centerY() > viewport.centerY()) 1 else -1
                    } else if (reverse) -direction else direction
                    if (!scroll(inst, root, pkg, toward, near)) reverse = !reverse
                    scrolls++
                    nextScroll = SystemClock.uptimeMillis() + 500L
                }
            }
            SystemClock.sleep(150)
        }
        throw AssertionError("Exact visible editable field not found: $label")
    }

    private fun awaitCondition(inst: Instrumentation, message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            inst.waitForIdleSync()
            if (predicate()) return
            SystemClock.sleep(150)
        }
        throw AssertionError(message)
    }

    private fun tap(inst: Instrumentation, r: Rect) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, r.exactCenterX(), r.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { check(inst.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(70)
        }
    }

    private fun clickTarget(inst: Instrumentation, pkg: String, label: String, density: Float, direction: Int = 0,
                            physicalScrollFallback: Boolean = false) {
        val target = awaitTarget(inst, pkg, label, density, direction,
            physicalScrollFallback = physicalScrollFallback)
        tap(inst, target.bounds)
        inst.waitForIdleSync()
    }
}
