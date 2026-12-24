package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import org.junit.Test
import java.util.ArrayDeque

/**
 * Evidence-only SDK 34 fixture. It does not call the product FastIntentRouter,
 * AgentOrchestrator or model. Commands below are a test-scoped exact predicate.
 * No setting values are changed and no UI text, descriptions or screenshots are read.
 */
class DisplaySettingsPanelEvidenceFixtureTest {
    private data class Target(val intent: Intent, val activityClasses: Set<String>)
    private data class EventProof(val activityClass: String, val windowId: Int, val eventTime: Long)
    private data class ActiveProof(val windowId: Int, val ids: Set<String>)

    @Test
    fun exactDisplayPanelHasFreshDistinctActivityEvidence() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("displayPanelEvidenceFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug" && Build.VERSION.SDK_INT == 34)
        val net = context.getSystemService(ConnectivityManager::class.java)
        check(net.activeNetwork == null)
        val auto = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val info = auto.serviceInfo
        val originalFlags = info.flags
        info.flags = originalFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        auto.serviceInfo = info
        val settingsPackage = "com.android.settings"
        val english = "Open Settings and show display settings"
        val arabic = "افتح الإعدادات واعرض إعدادات الشاشة"
        fun request(goal: String): Boolean = goal.trim() in setOf(english, arabic)
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("display_panel_evidence", value) })
        fun log(value: String) = Log.i("DisplayPanelQA", value)
        fun safeClass(value: String): Boolean =
            value.matches(Regex("com[.]android[.]settings(?:[.][A-Za-z0-9_\\x24]+)+"))
        fun resolve(action: String): Target {
            val intent = Intent(action).setPackage(settingsPackage)
            val activity = checkNotNull(context.packageManager.resolveActivity(intent, PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo)
            check(activity.packageName == settingsPackage &&
                (activity.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
            val classes = setOfNotNull(activity.name, activity.targetActivity)
                .map { if (it.startsWith(".")) settingsPackage + it else it }.toSet()
            check(classes.isNotEmpty() && classes.all(::safeClass))
            log("resolved action=$action classes=${classes.sorted().joinToString(",")}")
            return Target(intent.setComponent(ComponentName(activity.packageName, activity.name))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), classes)
        }

        fun foregroundPackage(): String = auto.rootInActiveWindow?.packageName?.toString().orEmpty()
        fun awaitHost() {
            val command = "am start -W --activity-reorder-to-front -n ${context.packageName}/com.silentexec.android.ui.MainActivity"
            android.os.ParcelFileDescriptor.AutoCloseInputStream(auto.executeShellCommand(command)).use { it.readBytes() }
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (foregroundPackage() == context.packageName) return
                SystemClock.sleep(100)
            }
            error("Fixture-owned host did not become foreground")
        }

        fun activeProof(): ActiveProof? {
            val root = auto.rootInActiveWindow ?: return null
            val window = root.window ?: return null
            if (root.packageName?.toString() != settingsPackage || root.windowId != window.id ||
                window.type != AccessibilityWindowInfo.TYPE_APPLICATION || !window.isActive ||
                root.childCount == 0) return null
            val ids = mutableSetOf<String>()
            val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty()) {
                if (++visited > 512) return null
                val node = queue.removeFirst()
                if (!node.isVisibleToUser) continue
                if (node.windowId != window.id || node.packageName?.toString() != settingsPackage ||
                    node.isPassword) return null
                val id = node.viewIdResourceName.orEmpty()
                if (id.matches(Regex("(?:com\\.android\\.settings|android):id/[A-Za-z0-9_]+"))) ids.add(id)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            val current = auto.rootInActiveWindow ?: return null
            if (current.windowId != window.id || current.packageName?.toString() != settingsPackage ||
                current.window?.isActive != true) return null
            return ActiveProof(window.id, ids)
        }

        fun match(target: Target, proof: EventProof, active: ActiveProof, started: Long): Boolean =
            proof.eventTime >= started && proof.windowId == active.windowId &&
                proof.activityClass in target.activityClasses

        fun launch(target: Target): Pair<EventProof, ActiveProof> {
            awaitHost()
            check(net.activeNetwork == null)
            val started = SystemClock.uptimeMillis()
            val seen = linkedSetOf<String>()
            val event = try {
                auto.executeAndWaitForEvent(
                    { context.startActivity(target.intent) },
                    { candidate ->
                        val cls = candidate.className?.toString().orEmpty()
                        if (candidate.packageName?.toString() == settingsPackage &&
                            candidate.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                            candidate.eventTime >= started) {
                            if (safeClass(cls) && seen.size < 12) seen.add(cls)
                            candidate.windowId >= 0 && cls in target.activityClasses
                        } else false
                    },
                    15_000
                )
            } catch (failure: java.util.concurrent.TimeoutException) {
                log("no_resolved_activity_event seen=${seen.sorted().joinToString(",")}")
                throw AssertionError("No fresh exact resolved Settings activity event", failure)
            }
            val proof = EventProof(event.className.toString(), event.windowId, event.eventTime)
            event.recycle()
            val deadline = SystemClock.uptimeMillis() + 8_000
            while (SystemClock.uptimeMillis() < deadline) {
                val active = activeProof()
                if (active != null && match(target, proof, active, started)) {
                    log("active_evidence class=${proof.activityClass} resource_ids=${active.ids.sorted().take(40).joinToString(",")}")
                    return proof to active
                }
                SystemClock.sleep(100)
            }
            error("Fresh event was not tied to the exact active Settings window")
        }

        try {
            check(request(english) && request(arabic))
            check(!request("$english and turn on Bluetooth") &&
                !request("$arabic ثم فعّل البلوتوث") &&
                !request("Open Settings") && !request("افتح الإعدادات"))
            mark("test_scoped_exact_bilingual_predicate_rejects_mutations")

            val general = resolve(Settings.ACTION_SETTINGS)
            val display = resolve(Settings.ACTION_DISPLAY_SETTINGS)
            check(general.activityClasses.intersect(display.activityClasses).isEmpty()) {
                "Resolved Activity identities cannot distinguish the two panels"
            }
            mark("official_system_intents_have_distinct_resolved_activity_classes")
            val (generalEvent, generalActive) = launch(general)
            check(!match(display, generalEvent, generalActive, generalEvent.eventTime))
            mark("actual_general_settings_rejected_as_display")
            fun launchExample(goal: String): Pair<EventProof, ActiveProof> {
                check(request(goal)) // test-only route predicate, no product router involved
                return launch(display)
            }
            val (englishEvent, englishActive) = launchExample(english)
            check(match(display, englishEvent, englishActive, englishEvent.eventTime))
            mark("english_example_actual_display_activity_and_active_window")
            SystemClock.sleep(2)
            val generalStarted = SystemClock.uptimeMillis()
            check(generalStarted > englishEvent.eventTime)
            val (generalAgain, generalAgainActive) = launch(general)
            check(!match(display, generalAgain, generalAgainActive, generalStarted) &&
                !match(display, englishEvent, generalAgainActive, generalStarted))
            mark("fresh_general_window_rejects_stale_display_event")
            val (arabicEvent, arabicActive) = launchExample(arabic)
            check(match(display, arabicEvent, arabicActive, arabicEvent.eventTime))
            check(arabicEvent.activityClass == englishEvent.activityClass)
            log("stable_display_only_resource_ids=${(englishActive.ids.intersect(arabicActive.ids) - generalActive.ids - generalAgainActive.ids).sorted().take(40).joinToString(",")}")
            mark("arabic_example_actual_display_activity_and_active_window")
            check(net.activeNetwork == null)
            check(OnDeviceLlamaEngine.isNativeLoaded)
            val engine = OnDeviceLlamaEngine(context)
            check(!engine.nativeIsLoaded() && !engine.isLoaded() && engine.nativeGetModelTrainCtx() == 0)
            mark("offline_no_gguf_model_loaded")
        } finally {
            try { awaitHost() } finally {
                info.flags = originalFlags
                auto.serviceInfo = info
            }
        }
    }
}
