package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.exec.AgentAdmissionDiagnostics.Observation
import com.silentexec.android.exec.AgentAdmissionDiagnostics.Observer
import com.silentexec.android.exec.AgentAdmissionDiagnostics.GenericRootSelection
import com.silentexec.android.exec.AgentAdmissionDiagnostics.GenericPlanningPhase
import com.silentexec.android.exec.AgentAdmissionDiagnostics.GenericPlanningResult
import com.silentexec.android.exec.AgentAdmissionDiagnostics.GenericPollResult
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Local-only identity of the window and untruncated indexed targets used for planning. */
data class IndexedPlanningWindow(
    val packageName: String,
    val windowId: Int,
    val orientation: Int,
    val elements: List<CompressedUiElement>,
    val foldChildLabels: Boolean = true
)

data class PhoneState(
    val packageName: String,
    val activityName: String,
    val focusedElement: String?,
    val keyboardVisible: Boolean,
    val isSecureScreen: Boolean
)

data class UiElementInfo(
    val index: Int,
    val text: String,
    val contentDescription: String,
    val className: String,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val bounds: Rect,
    val resourceId: String = "",
    val isPassword: Boolean = false
) {
    fun formatForPrompt(): String {
        val label = when {
            text.isNotBlank() && contentDescription.isNotBlank() && text != contentDescription -> "$text ($contentDescription)"
            text.isNotBlank() -> text
            contentDescription.isNotBlank() -> contentDescription
            isEditable -> "input field"
            else -> className.substringAfterLast('.')
        }
        val role = when {
            isEditable -> "input"
            isClickable -> "button"
            isScrollable -> "list"
            else -> className.substringAfterLast('.').ifBlank { "view" }
        }
        val idSuffix = resourceId.substringAfterLast('/').takeIf { it.isNotBlank() }?.let { " #$it" } ?: ""
        return "[$index] $role: $label$idSuffix [${bounds.centerX()},${bounds.centerY()}]"
    }
}

data class MobilerunA11yNode(
    val index: Int,
    val className: String,
    val text: String,
    val contentDescription: String,
    val resourceId: String,
    val bounds: String,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isPassword: Boolean
)

data class MobilerunA11yTree(
    val packageName: String,
    val activityName: String,
    val interactiveCount: Int,
    val nodes: List<MobilerunA11yNode>,
    val requiresVisionFallback: Boolean = interactiveCount <= SilentExecAccessibilityService.VISION_FALLBACK_NODE_THRESHOLD
)

class SilentExecAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastActivityName: String = ""
    private val captureInterruptions = AtomicLong(0)
    private val captureWindowTransitions = AtomicLong(0)

    override fun onServiceConnected() {
        runCatching {
            super.onServiceConnected()
            captureInterruptions.incrementAndGet()
            instance = WeakReference(this)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        runCatching {
            val type = event?.eventType ?: return@runCatching
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            ) {
                lastAccessibilityEventAtMs.set(System.currentTimeMillis())
            }
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                captureWindowTransitions.incrementAndGet()
                val cls = event.className?.toString().orEmpty()
                val pkg = event.packageName?.toString().orEmpty()
                if (cls.isNotBlank() && pkg != applicationContext.packageName) {
                    lastActivityName = cls
                }
            }
        }
    }

    override fun onInterrupt() {
        captureInterruptions.incrementAndGet()
        // Service interrupted
    }

    override fun onUnbind(intent: Intent?): Boolean {
        captureInterruptions.incrementAndGet()
        // Stop publishing this connection as soon as the system unbinds it,
        // rather than leaving a stale live-service probe until onDestroy.
        if (instance.get() === this) instance = WeakReference(null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        captureInterruptions.incrementAndGet()
        if (instance.get() === this) instance = WeakReference(null)
        super.onDestroy()
    }

    private fun isSelfPackage(pkg: String): Boolean {
        val selfPkg = applicationContext.packageName
        return pkg == selfPkg || pkg == "com.silentexec.android" || pkg == "com.silentexec.android.debug"
    }

    /**
     * Resolves the foreground non-self, non-overlay window root so SilentExec never inspects its own UI or overlay.
     */
    private fun resolveTargetWindowRoot(
        onResolution: ((GenericRootSelection) -> Unit)? = null
    ): AccessibilityNodeInfo? {
        // Optional redacted provenance from the very branch that returned the
        // root. Never inspect a second window solely for diagnostics.
        fun resolved(root: AccessibilityNodeInfo?, selection: GenericRootSelection): AccessibilityNodeInfo? {
            onResolution?.let { sink -> runCatching { sink(selection) } }
            return root
        }
        val allWindows = windows
        if (!allWindows.isNullOrEmpty()) {
            // Prefer active application window that is NOT self and NOT an accessibility overlay
            for (win in allWindows) {
                if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val root = win.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg.isNotEmpty() && isSelfPackage(pkg)) continue
                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION && win.isActive) {
                    return resolved(root, GenericRootSelection.ACTIVE_APPLICATION)
                }
            }
            // Fallback to any non-self, non-overlay application window
            for (win in allWindows) {
                if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val root = win.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg.isNotEmpty() && isSelfPackage(pkg)) continue
                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    return resolved(root, GenericRootSelection.APPLICATION_WINDOW_FALLBACK)
                }
            }
        }
        val fallbackRoot = rootInActiveWindow
            ?: return resolved(null, GenericRootSelection.ACTIVE_ROOT_UNAVAILABLE)
        val fallbackPkg = fallbackRoot.packageName?.toString().orEmpty()
        return if (isSelfPackage(fallbackPkg)) resolved(null, GenericRootSelection.SELF_ROOT_REJECTED)
        else resolved(fallbackRoot, GenericRootSelection.ACTIVE_ROOT_FALLBACK)
    }

    /**
     * Returns structured Mobilerun-style PhoneState for perception & TakeOverGate.
     */
    fun getPhoneState(): PhoneState {
        val selfPkg = applicationContext.packageName
        val allWindows = windows
        var keyboardVisible = false
        var activeAppPkg = ""
        var activeRoot: AccessibilityNodeInfo? = null

        if (!allWindows.isNullOrEmpty()) {
            for (win in allWindows) {
                if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    keyboardVisible = true
                }
                if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val root = win.root
                val pkg = root?.packageName?.toString().orEmpty()
                if (pkg.isNotEmpty() && pkg == selfPkg) continue
                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION && win.isActive) {
                    activeAppPkg = pkg
                    activeRoot = root
                }
            }
        }

        if (activeRoot == null) {
            activeRoot = resolveTargetWindowRoot()
            if (activeAppPkg.isEmpty()) {
                activeAppPkg = activeRoot?.packageName?.toString().orEmpty()
            }
        }

        val focusedNode = activeRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val focusedLabel = focusedNode?.let { n ->
            n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: n.viewIdResourceName?.substringAfterLast('/')
        }

        val isSecure = activeAppPkg.isNotEmpty() && activeAppPkg != selfPkg &&
            (activeRoot == null || activeRoot.childCount == 0)

        return PhoneState(
            packageName = activeAppPkg.ifEmpty { activePackageName() },
            activityName = lastActivityName,
            focusedElement = focusedLabel,
            keyboardVisible = keyboardVisible,
            isSecureScreen = isSecure
        )
    }

    /**
     * Traverses the active non-self window and extracts a pruned, indexed summary of interactive/visible UI elements.
     * Prunes invisible nodes and non-interactive decorative nodes covering < 1% of screen area,
     * deduplicates nested containers, and caps at 45 highest-priority elements.
     */
    fun extractPrunedUiTree(): List<UiElementInfo> {
        return runCatching {
            val root = resolveTargetWindowRoot() ?: return emptyList()
            val dm = resources.displayMetrics
            val screenArea = (dm.widthPixels.toLong() * dm.heightPixels.toLong()).coerceAtLeast(1L)
            val minDecorativeArea = screenArea / 100L // 1% of screen area

            val interactiveCandidates = mutableListOf<UiElementInfo>()
            val textCandidates = mutableListOf<UiElementInfo>()
            val seenSignatures = HashSet<String>()

            fun traverse(node: AccessibilityNodeInfo?, depth: Int = 0) {
                if (node == null || depth > 40) return
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
                if (!visible) return

                val text = node.text?.toString()?.trim() ?: ""
                val desc = node.contentDescription?.toString()?.trim() ?: ""
                val isClickable = node.isClickable
                val isEditable = node.isEditable
                val isScrollable = node.isScrollable
                val isCheckable = node.isCheckable
                val isFocusable = node.isFocusable

                val isInteractiveControl = isClickable || isEditable || isScrollable || isCheckable
                val hasMeaningfulText = text.isNotEmpty() || desc.isNotEmpty()

                if (isInteractiveControl || hasMeaningfulText || isFocusable) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    val w = bounds.width().toLong()
                    val h = bounds.height().toLong()
                    val area = w * h
                    if (w > 0 && h > 0) {
                        // Prune non-interactive decorative nodes covering < 1% of screen area
                        val keep = isInteractiveControl || (hasMeaningfulText && (isFocusable || area >= minDecorativeArea))
                        if (keep) {
                            val dedupKey = "${text}|${desc}|${isInteractiveControl}|${bounds.centerX() / 8}|${bounds.centerY() / 8}"
                            if (seenSignatures.add(dedupKey)) {
                                val info = UiElementInfo(
                                    index = 0,
                                    text = text,
                                    contentDescription = desc,
                                    className = node.className?.toString() ?: "",
                                    isClickable = isClickable,
                                    isEditable = isEditable,
                                    isScrollable = isScrollable,
                                    bounds = bounds,
                                    resourceId = node.viewIdResourceName ?: "",
                                    isPassword = node.isPassword
                                )
                                if (isInteractiveControl) {
                                    interactiveCandidates.add(info)
                                } else if (hasMeaningfulText) {
                                    textCandidates.add(info)
                                }
                            }
                        }
                    }
                }

                val childCount = runCatching { node.childCount }.getOrDefault(0)
                for (i in 0 until childCount) {
                    traverse(runCatching { node.getChild(i) }.getOrNull(), depth + 1)
                }
            }

            traverse(root)

            val prioritized = (interactiveCandidates + textCandidates).take(45)
            prioritized.mapIndexed { idx, item -> item.copy(index = idx) }
        }.getOrDefault(emptyList())
    }

    @Volatile
    private var lastPlanningWindow: IndexedPlanningWindow? = null

    /**
     * Extracts a full node snapshot tree with parent links and scroll flags, then runs
     * `TreeCompressor` to fold child labels, deduplicate, and cap at 22 compact lines.
     */
    /**
     * Strict local search-route observer. Never substitute an inactive window.
     * Scan the actual active window for sensitive UI, but return only package
     * identity and the exact allowlisted search nodes. No screenshot, model,
     * cloud call, or text from unrelated screen content is returned.
     */
    internal fun observeDeterministicSearch(): ScreenObservation {
        val unavailable = ScreenObservation("", emptyList())
        lastPlanningWindow = null
        var outcome = Observation.OBSERVATION_ERROR
        fun reject(reason: Observation): ScreenObservation {
            outcome = reason
            return unavailable
        }
        val result = runCatching {
            val root = rootInActiveWindow ?: return@runCatching reject(Observation.ROOT_UNAVAILABLE)
            val window = root.window ?: return@runCatching reject(Observation.WINDOW_UNAVAILABLE)
            val pkg = root.packageName?.toString().orEmpty()
            val orientation = resources.configuration.orientation
            if (pkg.isBlank()) return@runCatching reject(Observation.PACKAGE_IDENTITY_UNAVAILABLE)
            if (root.childCount == 0) return@runCatching reject(Observation.EMPTY_ROOT)
            if (window.id != root.windowId) return@runCatching reject(Observation.WINDOW_IDENTITY_MISMATCH)
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@runCatching reject(Observation.NON_APPLICATION_WINDOW)
            if (!window.isActive) return@runCatching reject(Observation.INACTIVE_WINDOW)
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val visible = mutableListOf<UiElementInfo>()
            val relevant = mutableListOf<UiNodeSnapshot>()
            var buttonCount = 0
            var fieldCount = 0
            var exactFieldText: String? = null
            var visited = 0
            while (queue.isNotEmpty()) {
                if (++visited > 256) return@runCatching reject(Observation.TREE_LIMIT)
                val node = queue.removeFirst()
                if (!node.isVisibleToUser) continue
                if (node.isPassword) return@runCatching reject(Observation.SENSITIVE_OR_PASSWORD)
                if (node.packageName?.toString() != pkg || node.windowId != window.id)
                    return@runCatching reject(Observation.NODE_IDENTITY_MISMATCH)
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val id = node.viewIdResourceName.orEmpty()
                val text = node.text?.toString().orEmpty()
                val desc = node.contentDescription?.toString().orEmpty()
                val clazz = node.className?.toString().orEmpty()
                visible.add(UiElementInfo(visited, text, desc, clazz, node.isClickable,
                    node.isEditable, node.isScrollable, Rect(), id))
                if (pkg == "com.whatsapp" &&
                    (WhatsAppSearchPlanner.isSearchButtonId(id) || WhatsAppSearchPlanner.isSearchFieldId(id))) {
                    // Count the whole bounded window before compression, which
                    // otherwise may deduplicate identical controls.
                    if (WhatsAppSearchPlanner.isSearchButtonId(id)) buttonCount++ else {
                        fieldCount++
                        exactFieldText = text
                    }
                    if (!node.isEnabled || bounds.width() <= 0 || bounds.height() <= 0 ||
                        (WhatsAppSearchPlanner.isSearchButtonId(id) && (!node.isClickable || node.isEditable)) ||
                        (WhatsAppSearchPlanner.isSearchFieldId(id) && !node.isEditable))
                        return@runCatching reject(Observation.SEARCH_TARGET_UNUSABLE)
                    relevant.add(UiNodeSnapshot(id = visited, className = clazz, text = text, contentDescription = desc,
                        resourceId = id, left = bounds.left, top = bounds.top, right = bounds.right, bottom = bounds.bottom,
                        isClickable = node.isClickable, isEditable = node.isEditable))
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            if (visible.isEmpty()) return@runCatching reject(Observation.EMPTY_TREE)
            if (buttonCount > 1 || fieldCount > 1) return@runCatching reject(Observation.SEARCH_TARGET_AMBIGUOUS)
            if (SensitiveScreenGuard.evaluate(1, null, null, uiElements = visible) != null)
                return@runCatching reject(Observation.SENSITIVE_OR_PASSWORD)
            val current = rootInActiveWindow ?: return@runCatching reject(Observation.ROOT_UNAVAILABLE)
            val active = current.window ?: return@runCatching reject(Observation.WINDOW_UNAVAILABLE)
            if (current.packageName?.toString() != pkg || current.windowId != window.id ||
                active.id != window.id) return@runCatching reject(Observation.WINDOW_CHANGED)
            if (!active.isActive) return@runCatching reject(Observation.INACTIVE_WINDOW)
            if (active.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@runCatching reject(Observation.NON_APPLICATION_WINDOW)
            if (resources.configuration.orientation != orientation) return@runCatching reject(Observation.WINDOW_CHANGED)
            val identity = "$pkg|${window.id}|$orientation"
            if (pkg != "com.whatsapp") return@runCatching ScreenObservation(pkg, emptyList(), signatureHash = identity)
                .also { outcome = Observation.IDENTITY_READY }
            val elements = TreeCompressor.compress(relevant, maxElements = TreeCompressor.MAX_AGENT_ELEMENTS)
            val planned = IndexedPlanningWindow(pkg, window.id, orientation, elements, foldChildLabels = false)
            lastPlanningWindow = planned
            ScreenObservation(pkg, elements.map { it.formatUltraCompact() }, signatureHash = identity,
                indexedTargets = elements.map { it.index }.toSet(),
                clickableTargets = elements.filter { it.isClickable }.map { it.index }.toSet(),
                planningWindow = planned,
                editableTargets = elements.filter { it.isEditable }.map { it.index }.toSet(),
                exactSearchFieldText = exactFieldText)
                .also { outcome = if (elements.isEmpty()) Observation.IDENTITY_READY else Observation.SEARCH_READY }
        }.getOrElse {
            lastPlanningWindow = null
            outcome = Observation.OBSERVATION_ERROR
            unavailable
        }
        AgentAdmissionDiagnostics.recordObserved(Observer.STRICT_SEARCH, outcome) {
            CrashDiagnosticStore.recordEvent("AGENT_OBSERVATION", it)
        }
        return result
    }

    fun extractCompressedUiTree(goal: String = ""): List<CompressedUiElement> =
        extractCompressedPlanningWindow(goal)?.elements.orEmpty()

    /**
     * Experimental strict external planning primitives. Not used by default
     * observer or any existing typed/DRY_RUN route. Never mutate
     * lastPlanningWindow or read inactive window roots.
     */
    internal fun observeStrictGenericPlanning(goal: String = ""): StrictGenericPlanningResult =
        withStrictGenericRead<StrictGenericPlanningResult>(StrictGenericObservationBudget(), { it }) { read, expected, root, time ->
            StrictGenericPlanningCollector.collect(root, expected, read, goal,
                resources.displayMetrics.heightPixels, time = time)
        }

    /** Local direct-driver input only; raw handles must not enter model, cache or logs. */
    internal fun observeStrictGenericDetailed(
        goal: String = "", time: StrictGenericObservationBudget = StrictGenericObservationBudget()
    ): StrictGenericDetailedResult<AccessibilityNodeInfo> =
        withStrictGenericRead<StrictGenericDetailedResult<AccessibilityNodeInfo>>(time, { StrictGenericDetailedResult.Unavailable(it) }) { read, expected, root, budget ->
            StrictGenericPlanningCollector.collectDetailed(root, expected, read, goal,
                resources.displayMetrics.heightPixels, time = budget)
        }

    /**
     * Dormant opt-in target-scoped reader. Callers must separately prove
     * explicit selected-app/owner/consent and a real active foreground.
     */
    internal fun observeScopedStrictGenericPlanning(
        scope: StrictGenericExpectedReadScope,
        goal: String = "", time: StrictGenericObservationBudget = StrictGenericObservationBudget()
    ): StrictGenericPlanningResult =
        withStrictGenericRead<StrictGenericPlanningResult>(time, { it }, scope) { read, expected, root, budget ->
            StrictGenericPlanningCollector.collect(root, expected, read, goal,
                resources.displayMetrics.heightPixels, time = budget)
        }

    /** Package/window metadata only; never reads child count, labels or content. */
    internal fun probeScopedForeground(scope: StrictGenericExpectedReadScope,
                                       time: StrictGenericObservationBudget): StrictGenericWindowIdentity? =
        try { StrictGenericRead(time, scope).probeIdentity() }
        catch (_: StrictGenericObservationBudget.Exceeded) { null }

    internal fun scopedCaptureInterruptionRevision(): Long = captureInterruptions.get()
    internal fun scopedCaptureWindowRevision(): Long = captureWindowTransitions.get()

    /** Transient scoped local detailed frame; not model input or dispatch authority. */
    internal fun observeScopedStrictGenericDetailed(
        scope: StrictGenericExpectedReadScope,
        goal: String = "", time: StrictGenericObservationBudget = StrictGenericObservationBudget()
    ): StrictGenericDetailedResult<AccessibilityNodeInfo> =
        withStrictGenericRead<StrictGenericDetailedResult<AccessibilityNodeInfo>>(
            time, { StrictGenericDetailedResult.Unavailable(it) }, scope
        ) { read, expected, root, budget ->
            StrictGenericPlanningCollector.collectDetailed(root, expected, read, goal,
                resources.displayMetrics.heightPixels, time = budget)
        }

    private fun <T> withStrictGenericRead(
        time: StrictGenericObservationBudget,
        unavailable: (StrictGenericPlanningResult.Unavailable) -> T,
        scope: StrictGenericExpectedReadScope? = null,
        collect: (StrictGenericRead, StrictGenericWindowIdentity, AccessibilityNodeInfo, StrictGenericObservationBudget) -> T
    ): T {
        val read = StrictGenericRead(time, scope)
        val (expected, root) = try {
            read.acquire() ?: return unavailable(StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE))
        } catch (_: StrictGenericObservationBudget.Exceeded) {
            return unavailable(StrictGenericPlanningResult.Unavailable(StrictGenericPlanningResult.Denial.TIME_BUDGET))
        }
        return collect(read, expected, root, time)
    }

    // Each read session owns the same monotonic deadline and exact root
    // identity. No field is retained on the service instance.
    private inner class StrictGenericRead(
        private val time: StrictGenericObservationBudget,
        private val scope: StrictGenericExpectedReadScope? = null
    ) : StrictGenericTreeSource<AccessibilityNodeInfo> {
        private val selfPackages = setOf(applicationContext.packageName, "com.silentexec.android", "com.silentexec.android.debug")
        private var acquiredRoot: AccessibilityNodeInfo? = null
        private var acquiredIdentity: StrictGenericWindowIdentity? = null

        fun probeIdentity(): StrictGenericWindowIdentity? =
            scopedCurrent(requireNonEmpty = false)?.first

        fun acquire(): Pair<StrictGenericWindowIdentity, AccessibilityNodeInfo>? {
            val result = if (scope == null) current() else scopedCurrent(requireNonEmpty = true)
            result ?: return null
            acquiredRoot = result.second
            acquiredIdentity = result.first
            return result
        }

        // The preexisting unscoped diagnostic path is unchanged.
        private fun current(): Pair<StrictGenericWindowIdentity, AccessibilityNodeInfo>? {
            try {
                time.check()
                if (get() !== this@SilentExecAccessibilityService) return null
                // Every potentially remote acquisition is a separate bounded
                // call under the same collector deadline.
                val root = time.call { rootInActiveWindow } ?: return null
                val ownWindow = time.call { root.window } ?: return null
                val orientation = resources.configuration.orientation
                val entries = time.call { windows.orEmpty() }
                val active = entries.singleOrNull { it.isActive } ?: return null
                if (ownWindow.id != root.windowId || ownWindow.id != active.id ||
                    ownWindow.type != AccessibilityWindowInfo.TYPE_APPLICATION || !ownWindow.isActive ||
                    !root.isVisibleToUser || time.call { root.childCount } == 0) return null
                val activeRoot = time.call { active.root } ?: return null
                val identity = StrictGenericWindowIdentity(root.packageName?.toString().orEmpty(), root.windowId, orientation)
                val activeIdentity = StrictGenericWindowIdentity(activeRoot.packageName?.toString().orEmpty(),
                    activeRoot.windowId, orientation)
                if (activeRoot != root || !StrictGenericWindowGate.accepts(identity, activeIdentity, entries.map {
                        StrictGenericWindowEntry(it.id, it.type == AccessibilityWindowInfo.TYPE_APPLICATION, it.isActive)
                    }, selfPackages)) return null
                time.check()
                return identity to root
            } catch (timeout: StrictGenericObservationBudget.Exceeded) {
                throw timeout
            } catch (_: Exception) {
                return null
            }
        }

        private fun identityOf(node: AccessibilityNodeInfo): StrictGenericWindowIdentity? =
            time.call {
                if (get() !== this@SilentExecAccessibilityService || !node.refresh() ||
                    get() !== this@SilentExecAccessibilityService) null
                else StrictGenericWindowIdentity(node.packageName?.toString().orEmpty(), node.windowId,
                    resources.configuration.orientation)
            }

        /** Identity-only reproof; no inactive root or node text access. */
        private fun scopedCurrent(requireNonEmpty: Boolean): Pair<StrictGenericWindowIdentity, AccessibilityNodeInfo>? {
            val expectedScope = scope ?: return null
            return try {
                time.check()
                if (get() !== this@SilentExecAccessibilityService) return null
                val result = StrictGenericScopedReadGate.acquire(
                    scope = expectedScope,
                    selfPackages = selfPackages,
                    retained = acquiredIdentity,
                    root = { time.call { rootInActiveWindow } },
                    identity = ::identityOf,
                    activeProof = { root, identity ->
                        // Expected package/window has already been admitted by
                        // the ordering gate before this structural inquiry.
                        val own = time.call {
                            if (get() !== this@SilentExecAccessibilityService) null else root.window
                        }
                        val entries = time.call { windows.orEmpty() }
                        val active = entries.singleOrNull { it.isActive }
                        val metadata = if (entries.size <= 64) entries.map {
                            StrictGenericWindowEntry(it.id, it.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                                it.isActive)
                        } else emptyList()
                        if (own == null || active == null || own.id != identity.windowId || own.id != active.id ||
                            own.type != AccessibilityWindowInfo.TYPE_APPLICATION || !own.isActive ||
                            !time.call { root.isVisibleToUser && !root.isPassword } ||
                            !StrictGenericWindowGate.accepts(identity, identity, metadata, selfPackages)) {
                            false
                        } else {
                            // Only the validated sole active application may
                            // expose a root. No fallback to another window.
                            val activeRoot = time.call { active.root }
                            activeRoot != null && activeRoot == root &&
                                StrictGenericWindowGate.accepts(identity, identityOf(activeRoot), metadata, selfPackages) &&
                                get() === this@SilentExecAccessibilityService
                        }
                    },
                    childCount = if (requireNonEmpty) { node: AccessibilityNodeInfo ->
                        time.call { if (get() === this@SilentExecAccessibilityService) node.childCount else -1 }
                    } else null
                )
                time.check()
                result.takeIf { get() === this@SilentExecAccessibilityService }
            } catch (timeout: StrictGenericObservationBudget.Exceeded) {
                throw timeout
            } catch (_: Exception) {
                null
            }
        }

        override fun currentWindow(): StrictGenericWindowIdentity? =
            (if (scope == null) current() else scopedCurrent(requireNonEmpty = false))
                ?.takeIf { it.second == acquiredRoot && (scope == null || it.first == acquiredIdentity) }?.first

        private fun rawHeader(node: AccessibilityNodeInfo): StrictGenericNodeHeader? {
            // Getters can reflect a stale cached snapshot. Refresh at
            // structural boundaries; reject obsolete/unavailable nodes.
            if (!node.refresh()) return null
            return StrictGenericNodeHeader(node.packageName?.toString().orEmpty(), node.windowId,
                node.isVisibleToUser, node.isEnabled, node.isPassword)
        }
        // A node header contains identity/roles only. Content and structure
        // in scoped mode are fenced independently before each access.
        override fun header(node: AccessibilityNodeInfo): StrictGenericNodeHeader? = rawHeader(node)

        private fun <T> scopedNodeRead(
            node: AccessibilityNodeInfo, requireVisible: Boolean = false, read: () -> T
        ): T? {
            val expectedScope = scope ?: return null
            val expected = acquiredIdentity ?: return null
            return StrictGenericScopedReadGate.readNode(
                expectedScope, selfPackages, expected,
                current = ::currentWindow,
                header = {
                    time.call { if (get() === this@SilentExecAccessibilityService) rawHeader(node) else null }
                },
                requireVisible = requireVisible,
                read = { time.call { if (get() === this@SilentExecAccessibilityService) read() else null } }
            )
        }

        override fun childCount(node: AccessibilityNodeInfo): Int =
            if (scope == null) node.childCount else scopedNodeRead(node) { node.childCount } ?: -1

        override fun child(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? =
            if (scope == null) node.getChild(index) else scopedNodeRead(node) { node.getChild(index) }

        override fun visibleSnapshot(node: AccessibilityNodeInfo, id: Int, parentId: Int): UiNodeSnapshot? =
            if (scope == null) rawVisibleSnapshot(node, id, parentId)
            else scopedNodeRead(node, requireVisible = true) { rawVisibleSnapshot(node, id, parentId) }

        fun supportsAction(node: AccessibilityNodeInfo, actionId: Int): Boolean =
            if (scope == null) time.call { node.actionList.any { it.id == actionId } }
            else scopedNodeRead(node, requireVisible = true) { node.actionList.any { it.id == actionId } } == true

        private fun rawVisibleSnapshot(node: AccessibilityNodeInfo, id: Int, parentId: Int): UiNodeSnapshot? {
            // Never truncate a field before sensitive-content screening.
            val text = node.text
            val description = node.contentDescription
            val resource = node.viewIdResourceName
            val clazz = node.className
            if (listOf(text, description, resource, clazz).any { (it?.length ?: 0) > 4096 }) return null
            val bounds = Rect().also(node::getBoundsInScreen)
            val actions = node.actionList
            return UiNodeSnapshot(
                id = id, parentId = parentId, className = clazz?.toString().orEmpty(),
                text = text?.toString().orEmpty(), contentDescription = description?.toString().orEmpty(),
                resourceId = resource.orEmpty(), left = bounds.left, top = bounds.top,
                right = bounds.right, bottom = bounds.bottom, isVisible = true,
                isClickable = node.isClickable, isEditable = node.isEditable, isScrollable = node.isScrollable,
                isCheckable = node.isCheckable,
                canScrollForward = actions.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD },
                canScrollBackward = actions.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }
            )
        }
    }

    /**
     * Final local reproof following the caller's admission fence. Requires a
     * fresh complete strict scan in the SAME pre-dispatch budget, identical
     * full candidate bindings and offer map, then the exact refreshed path
     * handle and supported action. Never performs any action itself.
     * Caller still owns one-shot admission and immediate cancellation check.
     */
    internal fun revalidateStrictGenericNode(
        expected: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
        binding: StrictGenericRawBinding<AccessibilityNodeInfo>,
        actionId: Int, time: StrictGenericObservationBudget, goal: String = ""
    ): AccessibilityNodeInfo? = revalidateStrictGenericNodeInternal(expected, binding, actionId, time, goal, null)

    /**
     * Opt-in scoped reproof only. Requires an exact window scope; this does
     * not authorize or execute an action, and has no existing caller.
     */
    internal fun revalidateScopedStrictGenericNode(
        scope: StrictGenericExpectedReadScope,
        expected: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
        binding: StrictGenericRawBinding<AccessibilityNodeInfo>,
        actionId: Int, time: StrictGenericObservationBudget, goal: String = ""
    ): AccessibilityNodeInfo? {
        val window = expected.planningWindow
        val identity = StrictGenericWindowIdentity(window.packageName, window.windowId, window.orientation)
        if (scope.exactWindow != identity ||
            !scope.accepts(identity, setOf(applicationContext.packageName, "com.silentexec.android", "com.silentexec.android.debug")))
            return null
        return revalidateStrictGenericNodeInternal(expected, binding, actionId, time, goal, scope)
    }

    private fun revalidateStrictGenericNodeInternal(
        expected: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
        binding: StrictGenericRawBinding<AccessibilityNodeInfo>,
        actionId: Int, time: StrictGenericObservationBudget, goal: String,
        scope: StrictGenericExpectedReadScope?
    ): AccessibilityNodeInfo? = runCatching {
        time.check()
        // The selected raw candidate must actually be one of the offered
        // bindings from this exact transient observation, not a substituted peer.
        if (expected.preDedupBindings.count { it === binding } != 1 ||
            expected.offeredSourceIds.values.count { it == binding.sourceId } != 1 ||
            !binding.header.visible || !binding.header.enabled || binding.header.password ||
            binding.rawSnapshot.width <= 0 || binding.rawSnapshot.height <= 0) return@runCatching null
        val supported = when (actionId) {
            AccessibilityNodeInfo.ACTION_CLICK -> binding.candidate.isClickable
            AccessibilityNodeInfo.ACTION_SET_TEXT -> binding.candidate.isEditable
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> binding.candidate.isScrollable &&
                binding.candidate.canScrollForward && !binding.candidate.isClickable &&
                !binding.candidate.isEditable && !binding.candidate.isCheckable
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> binding.candidate.isScrollable &&
                binding.candidate.canScrollBackward && !binding.candidate.isClickable &&
                !binding.candidate.isEditable && !binding.candidate.isCheckable
            else -> false
        }
        if (!supported) return@runCatching null

        val fresh = (if (scope == null) observeStrictGenericDetailed(goal, time)
            else observeScopedStrictGenericDetailed(scope, goal, time)) as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
            ?: return@runCatching null
        if (fresh.planningWindow != expected.planningWindow ||
            fresh.offeredSourceIds != expected.offeredSourceIds ||
            fresh.preDedupBindings.size != expected.preDedupBindings.size ||
            fresh.visibleRecognitionInventory.size != expected.visibleRecognitionInventory.size) return@runCatching null
        for (index in expected.visibleRecognitionInventory.indices) {
            time.check()
            if (expected.visibleRecognitionInventory[index] != fresh.visibleRecognitionInventory[index])
                return@runCatching null
        }
        for (index in expected.preDedupBindings.indices) {
            time.check()
            val before = expected.preDedupBindings[index]
            val after = fresh.preDedupBindings[index]
            if (before.sourceId != after.sourceId || before.rawSnapshot != after.rawSnapshot ||
                before.header != after.header || before.candidate != after.candidate ||
                before.childPath != after.childPath || before.handle != after.handle) return@runCatching null
        }
        val selected = fresh.preDedupBindings.singleOrNull { it.sourceId == binding.sourceId }
            ?: return@runCatching null
        val window = expected.planningWindow
        val expectedIdentity = StrictGenericWindowIdentity(window.packageName, window.windowId, window.orientation)
        val localRead = StrictGenericRead(time, scope)
        val (activeIdentity, root) = localRead.acquire() ?: return@runCatching null
        if (activeIdentity != expectedIdentity || selected.childPath.size > IndexedTreeLimits.MAX_DEPTH)
            return@runCatching null
        var node = root
        for (index in selected.childPath) {
            val header = time.call { localRead.header(node) } ?: return@runCatching null
            if (header.packageName != window.packageName || header.windowId != window.windowId ||
                header.password || !header.visible) return@runCatching null
            val count = time.call { localRead.childCount(node) }
            if (count !in 0..IndexedTreeLimits.MAX_NODES || index !in 0 until count) return@runCatching null
            node = time.call { localRead.child(node, index) } ?: return@runCatching null
        }
        if (node != selected.handle || node != binding.handle) return@runCatching null
        // Exact refreshed raw snapshot, not the compact label, index or
        // approximate coordinate. Confirm the action is explicitly available.
        repeat(2) {
            if (time.call { localRead.header(node) } != binding.header ||
                time.call { localRead.visibleSnapshot(node, binding.sourceId, binding.rawSnapshot.parentId) } != binding.rawSnapshot ||
                !localRead.supportsAction(node, actionId)) return@runCatching null
        }
        if (time.call { localRead.currentWindow() } != expectedIdentity || get() !== this)
            return@runCatching null
        time.check()
        node
    }.getOrNull()

    fun extractCompressedPlanningWindow(goal: String = ""): IndexedPlanningWindow? =
        extractCompressedPlanningWindowInternal(goal, phase = null)

    internal fun extractCompressedPlanningWindowForAdmission(phase: GenericPlanningPhase): IndexedPlanningWindow? =
        extractCompressedPlanningWindowInternal(goal = "", phase = phase)

    private fun extractCompressedPlanningWindowInternal(
        goal: String,
        phase: GenericPlanningPhase?
    ): IndexedPlanningWindow? {
        var initialSelection = GenericRootSelection.NOT_REACHED
        var revalidationSelection = GenericRootSelection.NOT_REACHED
        var result = GenericPlanningResult.OBSERVATION_ERROR
        fun reject(reason: GenericPlanningResult): IndexedPlanningWindow? {
            result = reason
            return null
        }
        val observed = runCatching {
            val root = (if (phase == null) resolveTargetWindowRoot()
                else resolveTargetWindowRoot { initialSelection = it })
                ?: return@runCatching reject(GenericPlanningResult.INITIAL_ROOT_UNAVAILABLE)
            val packageName = root.packageName?.toString()?.takeIf { it.isNotBlank() }
                ?: return@runCatching reject(GenericPlanningResult.PACKAGE_IDENTITY_UNAVAILABLE)
            val windowId = root.windowId
            if (windowId < 0) return@runCatching reject(GenericPlanningResult.INVALID_WINDOW_ID)
            if (isSelfPackage(packageName)) return@runCatching reject(GenericPlanningResult.SELF_PACKAGE)
            val orientation = resources.configuration.orientation
            val dm = resources.displayMetrics
            val snapshots = mutableListOf<UiNodeSnapshot>()
            var nextId = 1
            val budget = IndexedTreeLimits.Budget()

            fun walk(node: AccessibilityNodeInfo?, parentId: Int, depth: Int) {
                if (node == null || !budget.visit(depth)) return
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
                if (!visible) return

                val myId = nextId++
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val actions = runCatching { node.actionList }.getOrDefault(emptyList())
                val canForward = actions.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                val canBackward = actions.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }

                snapshots.add(
                    UiNodeSnapshot(
                        id = myId,
                        parentId = parentId,
                        className = node.className?.toString() ?: "",
                        text = node.text?.toString()?.trim() ?: "",
                        contentDescription = node.contentDescription?.toString()?.trim() ?: "",
                        resourceId = node.viewIdResourceName ?: "",
                        left = bounds.left,
                        top = bounds.top,
                        right = bounds.right,
                        bottom = bounds.bottom,
                        isVisible = true,
                        isClickable = node.isClickable,
                        isEditable = node.isEditable,
                        isScrollable = node.isScrollable,
                        isCheckable = node.isCheckable,
                        canScrollForward = canForward,
                        canScrollBackward = canBackward
                    )
                )

                val childCount = runCatching { node.childCount }.getOrDefault(0)
                for (i in 0 until childCount) {
                    walk(runCatching { node.getChild(i) }.getOrNull(), myId, depth + 1)
                }
            }

            walk(root, -1, 0)
            // Do not offer an index from a partial tree that dispatch would reject.
            if (budget.incomplete) return@runCatching reject(GenericPlanningResult.TREE_LIMIT)
            val keywords = goal.split(Regex("\\s+")).filter { it.length >= 2 }
            val compressed = TreeCompressor.compress(snapshots, keywords, dm.heightPixels)
            // Never associate the old tree with a replacement window.
            val current = (if (phase == null) resolveTargetWindowRoot()
                else resolveTargetWindowRoot { revalidationSelection = it })
                ?: return@runCatching reject(GenericPlanningResult.REVALIDATION_ROOT_UNAVAILABLE)
            if (current.windowId != windowId) return@runCatching reject(GenericPlanningResult.WINDOW_ID_CHANGED)
            if (current.packageName?.toString() != packageName) return@runCatching reject(GenericPlanningResult.PACKAGE_CHANGED)
            if (resources.configuration.orientation != orientation) return@runCatching reject(GenericPlanningResult.ORIENTATION_CHANGED)
            result = if (compressed.isEmpty()) GenericPlanningResult.EMPTY_TREE else GenericPlanningResult.READY
            IndexedPlanningWindow(packageName, windowId, orientation, compressed)
        }.onFailure { result = GenericPlanningResult.OBSERVATION_ERROR }.getOrNull()
        lastPlanningWindow = observed
        // At most one closed-token detail for each existing failed admission
        // planning attempt; leave successful planning at the ordinary observer summary.
        if (phase != null && observed?.elements.isNullOrEmpty()) {
            AgentAdmissionDiagnostics.recordGenericPlanning(phase, initialSelection, revalidationSelection, result) {
                CrashDiagnosticStore.recordEvent("AGENT_OBSERVATION", it)
            }
        }
        return observed
    }

    /**
     * Returns Mobilerun Portal-compatible structured a11y_tree with package, activity,
     * interactive node count, and vision-fallback flag (triggered when interactive nodes <= 3).
     */
    fun extractMobilerunA11yTree(): MobilerunA11yTree {
        val state = getPhoneState()
        val elements = extractPrunedUiTree()
        val interactiveCount = elements.count { it.isClickable || it.isEditable || it.isScrollable }
        val nodes = elements.map { el ->
            MobilerunA11yNode(
                index = el.index,
                className = el.className,
                text = el.text,
                contentDescription = el.contentDescription,
                resourceId = el.resourceId,
                bounds = "${el.bounds.left},${el.bounds.top},${el.bounds.right},${el.bounds.bottom}",
                isClickable = el.isClickable,
                isEditable = el.isEditable,
                isScrollable = el.isScrollable,
                isPassword = el.isPassword
            )
        }
        return MobilerunA11yTree(
            packageName = state.packageName,
            activityName = state.activityName,
            interactiveCount = interactiveCount,
            nodes = nodes,
            requiresVisionFallback = shouldTriggerVisionFallback(interactiveCount)
        )
    }

    /**
     * Captures a compressed JPEG screenshot (API 30+) as Base64 for Vision/Fallback recovery
     * when the accessibility tree has <= 3 interactive nodes (e.g., WebView, Flutter, game).
     */
    fun captureCompressedScreenshotBase64(timeoutMs: Long = 2000L): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var encoded: String? = null
        return try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        runCatching {
                            val hwBuffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            val bmp = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            if (bmp != null) {
                                val soft = bmp.copy(Bitmap.Config.ARGB_8888, false)
                                val baos = ByteArrayOutputStream()
                                soft.compress(Bitmap.CompressFormat.JPEG, 60, baos)
                                encoded = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                soft.recycle()
                                bmp.recycle()
                            }
                            hwBuffer.close()
                        }
                        latch.countDown()
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            encoded
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Returns the pruned screen elements formatted for prompt inclusion.
     */
    fun extractPrunedUiStrings(): List<String> {
        return extractPrunedUiTree().map { it.formatForPrompt() }
    }

    /**
     * A launch-only route must see the actual active application, including SilentExec.
     * The normal semantic observer deliberately excludes the host and may fall back to
     * a non-active window. Never use that fallback as proof of launch foreground.
     * Only return package/window identity and a local signature, not screen text.
     */
    fun observeFastLaunchForeground(): ScreenObservation {
        var outcome = Observation.OBSERVATION_ERROR
        val result = runCatching {
            val unavailable = ScreenObservation("", emptyList())
            fun reject(reason: Observation): ScreenObservation {
                outcome = reason
                return unavailable
            }
            val root = rootInActiveWindow ?: return@runCatching reject(Observation.ROOT_UNAVAILABLE)
            val win = root.window ?: return@runCatching reject(Observation.WINDOW_UNAVAILABLE)
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg.isBlank()) return@runCatching reject(Observation.PACKAGE_IDENTITY_UNAVAILABLE)
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@runCatching reject(Observation.NON_APPLICATION_WINDOW)
            if (!win.isActive) return@runCatching reject(Observation.INACTIVE_WINDOW)
            if (root.childCount == 0) return@runCatching reject(Observation.EMPTY_ROOT)

            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val visible = mutableListOf<UiElementInfo>()
            var visited = 0
            while (queue.isNotEmpty()) {
                if (++visited > 256) return@runCatching reject(Observation.TREE_LIMIT)
                val node = queue.removeFirst()
                if (!node.isVisibleToUser) continue
                if (node.isPassword) return@runCatching reject(Observation.SENSITIVE_OR_PASSWORD)
                val text = node.text?.toString().orEmpty()
                val description = node.contentDescription?.toString().orEmpty()
                visible.add(UiElementInfo(
                    index = visited, text = text, contentDescription = description,
                    className = node.className?.toString().orEmpty(),
                    isClickable = node.isClickable, isEditable = node.isEditable,
                    isScrollable = node.isScrollable, bounds = Rect(),
                    resourceId = node.viewIdResourceName.orEmpty()
                ))
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            if (visible.isEmpty()) return@runCatching reject(Observation.EMPTY_TREE)
            if (SensitiveScreenGuard.evaluate(1, null, null, uiElements = visible) != null) {
                return@runCatching reject(Observation.SENSITIVE_OR_PASSWORD)
            }
            // This launch never targets screen coordinates or node IDs. The window
            // identity is sufficient; the sensitive-content guard runs again before dispatch.
            ScreenObservation(pkg, emptyList(), signatureHash = "$pkg|${win.id}")
                .also { outcome = Observation.IDENTITY_READY }
        }.getOrElse {
            outcome = Observation.OBSERVATION_ERROR
            ScreenObservation("", emptyList())
        }
        AgentAdmissionDiagnostics.recordObserved(Observer.STRICT_LAUNCH, outcome) {
            CrashDiagnosticStore.recordEvent("AGENT_OBSERVATION", it)
        }
        return result
    }

    /**
     * Read identity only for the terminal postcondition of a launch-only action.
     * No text, node enumeration, screenshots or fallback to an inactive window.
     * Never use this to authorize dispatch or further interactions.
     */
    fun verifyFastLaunchActivePackage(): String = runCatching {
        val root = rootInActiveWindow ?: return ""
        val win = root.window ?: return ""
        if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION || !win.isActive ||
            root.childCount == 0) return ""
        root.packageName?.toString().orEmpty()
    }.getOrDefault("")

    fun activePackageName(): String {
        val resolvedPkg = resolveTargetWindowRoot()?.packageName?.toString().orEmpty()
        if (resolvedPkg.isNotEmpty()) return resolvedPkg
        val rawPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        return if (isSelfPackage(rawPkg)) "" else rawPkg
    }

    /**
     * Polls up to [timeoutMs] (in [intervalMs] steps) until a non-self foreground window is active
     * AND has at least one pruned UI node, preventing premature "Observed 0 nodes" during transitions.
     */
    fun awaitNonSelfWindowWithNodes(
        selfPkg: String,
        timeoutMs: Long = 2000L,
        intervalMs: Long = 200L,
        isCancelled: () -> Boolean = { false }
    ): Pair<String, List<UiElementInfo>> =
        awaitNonSelfWindowWithNodesInternal(selfPkg, timeoutMs, intervalMs, isCancelled, admissionDiagnostics = false)

    internal fun awaitNonSelfWindowWithNodesForAdmission(
        selfPkg: String,
        timeoutMs: Long,
        intervalMs: Long
    ): Pair<String, List<UiElementInfo>> =
        awaitNonSelfWindowWithNodesInternal(selfPkg, timeoutMs, intervalMs, { false }, admissionDiagnostics = true)

    private fun awaitNonSelfWindowWithNodesInternal(
        selfPkg: String,
        timeoutMs: Long,
        intervalMs: Long,
        isCancelled: () -> Boolean,
        admissionDiagnostics: Boolean
    ): Pair<String, List<UiElementInfo>> {
        var waitedMs = 0L
        var lastPkg = activePackageName()
        var lastNodes = extractPrunedUiTree()
        fun finish(outcome: GenericPollResult): Pair<String, List<UiElementInfo>> {
            if (admissionDiagnostics) {
                AgentAdmissionDiagnostics.recordGenericPoll(outcome, lastPkg.isNotBlank(), lastNodes.isNotEmpty()) {
                    CrashDiagnosticStore.recordEvent("AGENT_OBSERVATION", it)
                }
            }
            return lastPkg to lastNodes
        }
        // Identical short-circuit order, observation calls and sleep budget.
        // An exhausted wait can still return nonempty data from its last sample.
        while (waitedMs < timeoutMs) {
            if (isCancelled()) return finish(GenericPollResult.CANCELLED)
            val nonSelf = lastPkg.isNotBlank() && lastPkg != selfPkg && !isSelfPackage(lastPkg)
            if (nonSelf && lastNodes.isNotEmpty()) {
                return finish(GenericPollResult.READY)
            }
            try {
                Thread.sleep(intervalMs)
            } catch (_: InterruptedException) {
                return finish(GenericPollResult.INTERRUPTED)
            }
            waitedMs += intervalMs
            lastPkg = activePackageName()
            lastNodes = extractPrunedUiTree()
        }
        return finish(GenericPollResult.WAIT_LIMIT_REACHED)
    }

    fun computeScreenSignature(): String {
        val pkg = activePackageName()
        val elements = extractPrunedUiStrings()
        return "$pkg|${elements.joinToString("\n")}".hashCode().toString()
    }

    fun focusedNodeSummary(): String? {
        val root = resolveTargetWindowRoot() ?: rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: return null
        val id = focused.viewIdResourceName?.substringAfterLast('/').orEmpty()
        val txt = focused.text?.toString()?.trim().orEmpty()
        val desc = focused.contentDescription?.toString()?.trim().orEmpty()
        return "$id|$txt|$desc|${focused.isChecked}|${focused.isSelected}"
    }

    /**
     * Executes `ui_click` by index (`#0`, `1`) OR matching target label with Arabic/English normalization,
     * returning a structured [UiClickOutcome] distinguishing TargetNotFound, Failed, and Dispatched.
     */
    fun performUiClick(target: String): Boolean {
        return performUiClickVerified(target) is UiClickOutcome.Dispatched
    }

    fun performUiClickVerified(target: String): UiClickOutcome {
        val nodeOutcome = performNodeClick(target)
        if (nodeOutcome is UiClickOutcome.Dispatched) return nodeOutcome
        val gestureOutcome = performGestureTap(target)
        if (gestureOutcome is UiClickOutcome.Dispatched) return gestureOutcome
        val shizukuOutcome = performShizukuTap(target)
        if (shizukuOutcome is UiClickOutcome.Dispatched) return shizukuOutcome
        return if (nodeOutcome is UiClickOutcome.TargetNotFound &&
            gestureOutcome is UiClickOutcome.TargetNotFound &&
            shizukuOutcome is UiClickOutcome.TargetNotFound
        ) {
            nodeOutcome
        } else {
            UiClickOutcome.Failed("Click action failed on '$target'")
        }
    }

    /**
     * Step 1 of click ordering: try AccessibilityNodeInfo.ACTION_CLICK on target node or clickable parent.
     */
    fun performNodeClick(target: String): UiClickOutcome {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return UiClickOutcome.TargetNotFound(target)

        val indexMatch = Regex("""^\[?#?(\d+)]?$""").matchEntire(trimmed)
        if (indexMatch != null) {
            val targetIndex = indexMatch.groupValues[1].toIntOrNull()
                ?: return UiClickOutcome.TargetNotFound(target)
            val planned = lastPlanningWindow ?: return UiClickOutcome.TargetNotFound(target)
            val root = rootInActiveWindow ?: return UiClickOutcome.TargetNotFound(target)
            if (isSelfPackage(planned.packageName)) return UiClickOutcome.Failed("Click window changed")
            return IndexedClickTarget.click(
                root = root, planned = planned, index = targetIndex,
                activeRoot = { rootInActiveWindow },
                orientation = { resources.configuration.orientation }
            )
        }

        val candidate = findTextCandidateNode(trimmed) ?: run {
            performUiScroll("down")
            IdleWaiter.awaitSettled(maxWaitMs = 600L)
            findTextCandidateNode(trimmed)
        } ?: return UiClickOutcome.TargetNotFound(target)

        return tryNodeClickChain(candidate, trimmed)
            ?: UiClickOutcome.Failed("ACTION_CLICK unavailable on '$target'")
    }

    /**
     * Step 2 of click ordering: physical dispatchGesture coordinate tap at element bounds center.
     */
    fun performGestureTap(target: String): UiClickOutcome {
        val (cx, cy) = resolveTapCoordinates(target) ?: return UiClickOutcome.TargetNotFound(target)
        return if (dispatchTapGesture(cx, cy)) {
            UiClickOutcome.Dispatched("Tapped '$target' via dispatchGesture at ($cx,$cy)")
        } else {
            UiClickOutcome.Failed("dispatchGesture failed on '$target' at ($cx,$cy)")
        }
    }

    /**
     * Step 3 of click ordering: Shizuku shell input tap fallback at element bounds center.
     */
    fun performShizukuTap(target: String): UiClickOutcome {
        val (cx, cy) = resolveTapCoordinates(target) ?: return UiClickOutcome.TargetNotFound(target)
        return if (ShizukuInputFallback.tap(applicationContext, cx, cy)) {
            UiClickOutcome.Dispatched("Shizuku tapped '$target' at ($cx,$cy)")
        } else {
            UiClickOutcome.Failed("Shizuku tap failed on '$target' at ($cx,$cy)")
        }
    }

    private fun tryNodeClickChain(candidate: AccessibilityNodeInfo, label: String): UiClickOutcome? {
        val wasChecked = candidate.isCheckable && candidate.isChecked
        val wasSelected = candidate.isSelected
        if (candidate.isClickable && candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            candidate.refresh()
            val toggled = (candidate.isCheckable && candidate.isChecked != wasChecked) ||
                (candidate.isSelected != wasSelected)
            return UiClickOutcome.Dispatched("Clicked '$label' via ACTION_CLICK", stateToggled = toggled)
        }
        var parent = candidate.parent
        while (parent != null) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                parent.refresh()
                val toggled = (parent.isCheckable && parent.isChecked != wasChecked) ||
                    (parent.isSelected != wasSelected)
                return UiClickOutcome.Dispatched("Clicked parent of '$label' via ACTION_CLICK", stateToggled = toggled)
            }
            parent = parent.parent
        }
        return null
    }

    private fun resolveTapCoordinates(target: String): Pair<Float, Float>? {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return null
        // A compact index authorizes a specific node, not any element at its
        // former coordinates. Neither coordinate nor shell fallbacks may reuse it.
        if (Regex("""^\[?#?(\d+)]?$""").matches(trimmed)) return null
        val candidate = findTextCandidateNode(trimmed) ?: return null
        val bounds = Rect()
        candidate.getBoundsInScreen(bounds)
        return if (bounds.width() > 0 && bounds.height() > 0) {
            bounds.centerX().toFloat() to bounds.centerY().toFloat()
        } else {
            null
        }
    }

    private fun findTextCandidateNode(target: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val normTarget = normalizeText(target)
        if (normTarget.isEmpty()) return null
        var targetNode: AccessibilityNodeInfo? = null
        var fallbackNode: AccessibilityNodeInfo? = null
        fun findMatchingNode(node: AccessibilityNodeInfo?) {
            if (node == null || targetNode != null) return
            if (!node.isVisibleToUser) return
            val nodeText = normalizeText(node.text?.toString() ?: "")
            val nodeDesc = normalizeText(node.contentDescription?.toString() ?: "")
            if (nodeText == normTarget || nodeDesc == normTarget) {
                targetNode = node
                return
            }
            if (fallbackNode == null && (nodeText.contains(normTarget) || nodeDesc.contains(normTarget))) {
                fallbackNode = node
            }
            for (i in 0 until node.childCount) {
                findMatchingNode(node.getChild(i))
                if (targetNode != null) return
            }
        }
        findMatchingNode(root)
        return targetNode ?: fallbackNode
    }

    /**
     * Executes `ui_type` by locating focused or target input field and setting text via ACTION_SET_TEXT.
     * Verifies that the node is editable/focused and that node text reflects the input.
     */
    fun performUiType(text: String, targetField: String? = null, pressEnter: Boolean = false): Boolean {
        return performUiTypeVerified(text, targetField, pressEnter) is UiTypeOutcome.Typed
    }

    fun performUiTypeVerified(text: String, targetField: String? = null, pressEnter: Boolean = false): UiTypeOutcome {
        val root = rootInActiveWindow ?: return UiTypeOutcome.TargetNotFound(targetField ?: "input")

        var targetNode: AccessibilityNodeInfo? = null

        // Never fall through to focused input, first editable field, Enter or shell input.
        if (targetField == "whatsapp:search-only") {
            if (root.packageName?.toString() != "com.whatsapp" || pressEnter) return UiTypeOutcome.Failed("Search unavailable")
            val fields = mutableListOf<AccessibilityNodeInfo>()
            fun collectSearch(node: AccessibilityNodeInfo, depth: Int) {
                if (depth > 40 || fields.size > 1) return
                if (node.isVisibleToUser && node.isEditable && node.isEnabled && !node.isPassword &&
                    node.packageName?.toString() == "com.whatsapp" &&
                    node.viewIdResourceName?.substringAfterLast('/') in setOf("search_src_text", "search_input", "search_field", "search_edit_text")) {
                    fields.add(node)
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { collectSearch(it, depth + 1) }
            }
            collectSearch(root, 0)
            val field = fields.singleOrNull() ?: return UiTypeOutcome.TargetNotFound("WhatsApp search field")
            if (!field.refresh() || !field.isVisibleToUser || rootInActiveWindow?.packageName?.toString() != "com.whatsapp")
                return UiTypeOutcome.Failed("WhatsApp search changed")
            val inputArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, inputArgs) || !field.refresh() || field.text?.toString() != text)
                return UiTypeOutcome.Failed("Search input could not be verified")
            return UiTypeOutcome.Typed(actualText = text, detail = "WhatsApp search input verified")
        }

        // An explicit numeric field never falls through to gestures, focus,
        // an unrelated editable field, shell input or generic Send/Search.
        if (!targetField.isNullOrBlank()) {
            val indexMatch = Regex("""^\[?#?(\d+)]?$""").matchEntire(targetField.trim())
            if (indexMatch != null) {
                val index = indexMatch.groupValues[1].toIntOrNull()
                    ?: return UiTypeOutcome.TargetNotFound(targetField)
                val planned = lastPlanningWindow ?: return UiTypeOutcome.TargetNotFound(targetField)
                if (resources.configuration.orientation != planned.orientation ||
                    isSelfPackage(planned.packageName)) return UiTypeOutcome.Failed("Input window changed")
                return IndexedInputTarget.type(
                    root = root, planned = planned, index = index, text = text, pressEnter = pressEnter,
                    activeRoot = { rootInActiveWindow },
                    orientation = { resources.configuration.orientation }
                )
            }
        }

        // 2. If targetField label provided, search for matching editable field
        if (targetNode == null && !targetField.isNullOrBlank()) {
            val normField = normalizeText(targetField)
            fun findEditableByLabel(node: AccessibilityNodeInfo?) {
                if (node == null || targetNode != null) return
                if (node.isEditable) {
                    val nodeText = normalizeText(node.text?.toString() ?: "")
                    val nodeDesc = normalizeText(node.contentDescription?.toString() ?: "")
                    if (nodeText.contains(normField) || nodeDesc.contains(normField)) {
                        targetNode = node
                        return
                    }
                }
                for (i in 0 until node.childCount) {
                    findEditableByLabel(node.getChild(i))
                    if (targetNode != null) return
                }
            }
            findEditableByLabel(root)
        }

        // 3. If no target found, locate currently focused input
        if (targetNode == null) {
            targetNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }

        // 4. If still null, pick first editable node
        if (targetNode == null) {
            fun findFirstEditable(node: AccessibilityNodeInfo?) {
                if (node == null || targetNode != null) return
                if (node.isEditable && node.isVisibleToUser) {
                    targetNode = node
                    return
                }
                for (i in 0 until node.childCount) {
                    findFirstEditable(node.getChild(i))
                    if (targetNode != null) return
                }
            }
            findFirstEditable(root)
        }

        val node = targetNode ?: return UiTypeOutcome.TargetNotFound(targetField ?: "editable field")
        if (!node.isEditable && !node.isFocused) {
            return UiTypeOutcome.Failed("Target node is neither editable nor focused")
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var typed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!typed) {
            typed = ShizukuInputFallback.inputText(applicationContext, text)
        }
        if (!typed) {
            return UiTypeOutcome.Failed("ACTION_SET_TEXT returned false for '$text'")
        }

        // Verify node text reflects input (allow password masking or non-empty match)
        node.refresh()
        val actualText = node.text?.toString().orEmpty()
        if (!node.isPassword && text.isNotEmpty() &&
            !actualText.contains(text, ignoreCase = true)
        ) {
            return UiTypeOutcome.Failed("Text verification mismatch: expected '$text', got '$actualText'")
        }

        if (pressEnter) {
            var submitted = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                submitted = runCatching {
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }.getOrDefault(false)
            }
            if (!submitted) {
                fun tryClickSendOrSearch(n: AccessibilityNodeInfo?) {
                    if (n == null || submitted) return
                    val desc = normalizeText(n.contentDescription?.toString() ?: "")
                    val txt = normalizeText(n.text?.toString() ?: "")
                    if (desc.contains("send") || desc.contains("search") || desc.contains("ارسال") || desc.contains("بحث") ||
                        txt.contains("send") || txt.contains("search") || txt.contains("ارسال") || txt.contains("بحث")
                    ) {
                        if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            submitted = true
                            return
                        }
                    }
                    for (i in 0 until n.childCount) {
                        tryClickSendOrSearch(n.getChild(i))
                    }
                }
                tryClickSendOrSearch(rootInActiveWindow)
            }
        }

        return UiTypeOutcome.Typed(actualText = actualText.ifEmpty { text }, detail = "Typed '$text'${if (pressEnter) " + Enter" else ""}")
    }

    /**
     * Executes `ui_scroll` with direction ("up" | "down" | "left" | "right").
     */
    fun performUiScroll(direction: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val normDir = direction.trim().lowercase()
        val isUp = normDir in listOf("up", "فوق", "اعلى", "أعلى")
        val isLeft = normDir in listOf("left", "يسار", "شمال")
        val isRight = normDir in listOf("right", "يمين")

        // 1. Try finding scrollable node
        var scrollableNode: AccessibilityNodeInfo? = null
        fun findScrollable(node: AccessibilityNodeInfo?) {
            if (node == null || scrollableNode != null) return
            if (node.isScrollable && node.isVisibleToUser) {
                scrollableNode = node
                return
            }
            for (i in 0 until node.childCount) {
                findScrollable(node.getChild(i))
                if (scrollableNode != null) return
            }
        }
        findScrollable(root)

        val target = scrollableNode ?: root
        val action = if (isUp || isLeft) {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }

        if (target.performAction(action)) {
            return true
        }

        // 2. Fallback to swipe gesture across screen bounds
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            bounds.set(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        }

        val startX: Float
        val startY: Float
        val endX: Float
        val endY: Float

        when {
            isUp -> {
                startX = bounds.centerX().toFloat()
                startY = bounds.top + bounds.height() * 0.25f
                endX = startX
                endY = bounds.top + bounds.height() * 0.75f
            }
            isLeft -> {
                startX = bounds.left + bounds.width() * 0.25f
                startY = bounds.centerY().toFloat()
                endX = bounds.left + bounds.width() * 0.75f
                endY = startY
            }
            isRight -> {
                startX = bounds.left + bounds.width() * 0.75f
                startY = bounds.centerY().toFloat()
                endX = bounds.left + bounds.width() * 0.25f
                endY = startY
            }
            else -> {
                startX = bounds.centerX().toFloat()
                startY = bounds.top + bounds.height() * 0.75f
                endX = startX
                endY = bounds.top + bounds.height() * 0.25f
            }
        }

        return dispatchSwipeGesture(startX, startY, endX, endY)
    }

    fun performUiBack(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun performUiHome(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    private fun dispatchTapGesture(x: Float, y: Float): Boolean {
        com.silentexec.android.ui.LiveOverlayController.setMomentarilyInvisible(true)
        com.silentexec.android.ui.FloatingBubbleService.setMomentarilyInvisible(true)
        return try {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0, 50)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    com.silentexec.android.ui.LiveOverlayController.setMomentarilyInvisible(false)
                    com.silentexec.android.ui.FloatingBubbleService.setMomentarilyInvisible(false)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    com.silentexec.android.ui.LiveOverlayController.setMomentarilyInvisible(false)
                    com.silentexec.android.ui.FloatingBubbleService.setMomentarilyInvisible(false)
                }
            }, null)
        } catch (t: Throwable) {
            com.silentexec.android.ui.LiveOverlayController.setMomentarilyInvisible(false)
            com.silentexec.android.ui.FloatingBubbleService.setMomentarilyInvisible(false)
            false
        }
    }

    private fun dispatchSwipeGesture(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 300)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    companion object {
        const val VISION_FALLBACK_NODE_THRESHOLD = 3
        val lastAccessibilityEventAtMs = AtomicLong(0L)
        @Volatile private var instance: WeakReference<SilentExecAccessibilityService> = WeakReference(null)

        fun get(): SilentExecAccessibilityService? = instance.get()

        /**
         * Returns true when the observed accessibility tree has <= 3 interactive nodes
         * (e.g. WebView, Flutter, or custom surface), requiring screenshot/vision fallback.
         */
        fun shouldTriggerVisionFallback(interactiveNodeCount: Int): Boolean {
            return interactiveNodeCount <= VISION_FALLBACK_NODE_THRESHOLD
        }

        /**
         * Normalizes text for robust element matching:
         * - Strips Arabic Tashkeel / diacritics
         * - Normalizes Alef variants (أ / إ / آ -> ا)
         * - Normalizes Teh Marbuta (ة -> ه)
         * - Normalizes Alef Maksura (ى -> ي)
         * - Strips Tatweel (ـ)
         * - Lowercases English, trims whitespace
         */
        fun normalizeText(input: String): String {
            return input
                .replace(Regex("""[\u064B-\u065F\u0670]"""), "") // Tashkeel
                .replace('أ', 'ا')
                .replace('إ', 'ا')
                .replace('آ', 'ا')
                .replace('ة', 'ه')
                .replace('ى', 'ي')
                .replace("ـ", "") // Tatweel
                .lowercase()
                .trim()
        }
    }
}
