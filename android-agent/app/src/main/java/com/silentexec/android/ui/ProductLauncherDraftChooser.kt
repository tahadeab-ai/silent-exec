package com.silentexec.android.ui

import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AndroidExplicitAppLaunchDriver
import com.silentexec.android.exec.LocalLauncherChoice
import com.silentexec.android.exec.LocalLauncherChooserCurrent
import com.silentexec.android.exec.LocalLauncherChooserScope
import com.silentexec.android.exec.LocalLauncherChooserSnapshot
import com.silentexec.android.exec.LocalLauncherLookup
import com.silentexec.android.exec.LocalLauncherReviewStamp
import com.silentexec.android.exec.LocalLauncherStagedSelection
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.silentexec.android.BuildConfig
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.snapshotFlow

/** One isolated test-only noncooperative read seam; performs no package query. */
internal class ProductChooserReadHold {
    private val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val exited = CountDownLatch(1)
    internal fun holdWithoutQuery() {
        entered.countDown()
        try { check(released.await(30, TimeUnit.SECONDS)) { "Synthetic read hold timed out" } }
        finally { exited.countDown() }
    }
    internal fun awaitEntered(timeoutMs: Long) = entered.await(timeoutMs, TimeUnit.MILLISECONDS)
    internal fun releaseForTest() { released.countDown() }
    internal fun hasExited() = exited.count == 0L
}

/** Isolated fixture observation only; no chooser or action authority. */
internal class ProductChooserScrollState(
    val exactMonitor: Any,
    val generation: Int,
    val idle: Boolean
)

private class ProductChooserScrollMonitor : AbsListView.OnScrollListener {
    // A new ListView has not scrolled. Only actual native callbacks
    // advance the generation or report idle after a scroll.
    private var generation = 0
    private var idle = true
    override fun onScrollStateChanged(view: AbsListView, state: Int) {
        if (state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
            idle = true
        } else {
            if (idle) generation++
            idle = false
        }
    }
    override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) = Unit
    fun snapshot() = ProductChooserScrollState(this, generation, idle)
}

/**
 * Private Activity-owned result for a later product route. Not launch or
 * action consent, not saved in a VM/Bundle, and never passed to the model.
 * A later visible review must capture a fresh stamp and consent.
 */
internal class ProductLauncherDraftSelection(
    val origin: LocalLauncherConfirmationScope,
    val staged: LocalLauncherStagedSelection,
    val lookup: LocalLauncherLookup
) {
    val stamp: LocalLauncherReviewStamp get() = staged.stamp
    override fun toString() = "ProductLauncherDraftSelection(redacted)"
}

/**
 * Actual owned modal issuer for draft-only app selection. There is no
 * production menu/composer entry in this slice. The isolated debug UI
 * test opens it through MainActivity and taps its real positive buttons.
 */
internal class ProductLauncherDraftChooser(
    private val host: MainActivity,
    private val currentScope: (AgentModelWork.ChooserReadToken?) -> LocalLauncherConfirmationScope,
    private val readWork: AgentModelWork,
    private val eligibleContext: () -> Boolean,
    private val arabic: () -> Boolean,
    private val publishDraft: (ProductLauncherDraftSelection) -> Unit
) {
    private enum class Phase { READY_TO_LOAD, LOADING, CHOOSING, REVALIDATING, RETURNING }

    private class Review(val origin: LocalLauncherConfirmationScope, val openedAt: Long,
                          val lookup: LocalLauncherLookup, val ar: Boolean,
                          val testHold: ProductChooserReadHold?, val scrollMonitor: ProductChooserScrollMonitor?) {
        val focusFence = LocalLauncherReviewFocusFence()
        val live = AtomicReference<LocalLauncherChooserCurrent?>(null)
        lateinit var dialog: AlertDialog
        lateinit var status: TextView
        lateinit var list: ListView
        var decor: View? = null
        var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
        var phase = Phase.READY_TO_LOAD
        var scope: LocalLauncherChooserScope? = null
        var snapshot: LocalLauncherChooserSnapshot? = null
        var selected: LocalLauncherChoice? = null
        var ready: ProductLauncherDraftSelection? = null
        var watch: Job? = null
        var expiry: Job? = null
        var returnWork: Job? = null
    }

    private var pending: Review? = null
    private var worker: Job? = null
    private var workerToken: AgentModelWork.ChooserReadToken? = null
    val blocksAgent: Boolean get() = pending != null || worker?.isCompleted == false
    private fun mainThread() = check(Looper.myLooper() === Looper.getMainLooper())
    private fun localized(ar: Boolean, en: String, rtl: String) = if (ar) rtl else en
    private fun openLabel(r: Review) = localized(r.ar, "Load apps", "عرض التطبيقات")
    private fun choiceLabel(r: Review) = localized(r.ar, "Use selected app", "اختيار التطبيق")
    private fun within(r: Review): Boolean {
        val now = SystemClock.elapsedRealtime()
        return now >= r.openedAt && now - r.openedAt < 120_000L
    }

    private fun ownedCurrent(r: Review): LocalLauncherConfirmationScope? {
        mainThread()
        val live = currentScope(workerToken)
        return live.takeIf { pending === r && within(r) && eligibleContext() && it.matchesOrigin(r.origin) }
    }

    private fun exactDialogCurrent(r: Review): Boolean =
        ownedCurrent(r) != null && r.dialog.isShowing &&
            r.decor === r.dialog.window?.decorView && r.decor?.hasWindowFocus() == true

    /** Publish only main-thread sampled facts; IO never reads Compose/Activity UI. */
    private fun refreshLive(r: Review): Boolean {
        mainThread()
        val live = ownedCurrent(r)
        if (live == null || !exactDialogCurrent(r) || r.phase == Phase.RETURNING) {
            r.live.set(null)
            return false
        }
        r.live.set(LocalLauncherChooserCurrent(live.owner, live.sessionId, live.mutationRevision,
            ownerCurrent = live.currentOwner, chooserVisible = true,
            offline = live.source == InferenceSource.OFFLINE,
            interactive = live.mode == ExecutionMode.INTERACTIVE, fastEnabled = live.fastPathEnabled))
        return true
    }

    private fun exactPositive(r: Review, clicked: View, label: String): Boolean {
        val button = r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        return exactDialogCurrent(r) && clicked === button && clicked.isShown && clicked.isEnabled &&
            clicked.hasWindowFocus() && button.text.toString() == label
    }

    private fun shownChoice(choice: LocalLauncherChoice): String =
        choice.displayedLabel + "\n\u2066" + choice.identity.packageName +
            "\u2069\n\u2066" + choice.identity.activityName + "\u2069"

    fun open(testHold: ProductChooserReadHold? = null, monitorScrollForTest: Boolean = false): Boolean {
        mainThread()
        if ((testHold != null || monitorScrollForTest) && (!BuildConfig.DEBUG || host.packageName != "com.silentexec.android.debug" ||
                android.os.Build.VERSION.SDK_INT != 31 || !android.os.Build.SUPPORTED_ABIS.contains("x86_64"))) return false
        if (blocksAgent || readWork.hasOutstandingWork() || !host.hasWindowFocus() || !eligibleContext()) return false
        val origin = currentScope(null)
        if (!origin.isEligible() || origin.exactDraft.length !in 1..256 ||
            origin.exactDraft.any { c -> Character.isISOControl(c) ||
                Character.getType(c) == Character.FORMAT.toInt() ||
                Character.getType(c) == Character.LINE_SEPARATOR.toInt() ||
                Character.getType(c) == Character.PARAGRAPH_SEPARATOR.toInt() || c == '<' || c == '>' }) return false
        val r = Review(origin, SystemClock.elapsedRealtime(), LocalLauncherLookup.forApplication(host), arabic(), testHold,
            if (monitorScrollForTest) ProductChooserScrollMonitor() else null)
        if (r.openedAt < 0L || !r.focusFence.beginOwnDialog()) return false
        val content = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        content.addView(TextView(host).apply {
            text = localized(r.ar, "Your goal: ", "هدفك: ") + origin.exactDraft
        })
        r.status = TextView(host).apply {
            text = localized(r.ar,
                "List eligible apps locally, then select an exact app for your draft. Nothing will open.",
                "عرض التطبيقات المؤهلة محلياً ثم اختيار تطبيق للمسودة. لن يُفتح أي تطبيق.")
        }
        content.addView(r.status)
        r.list = ListView(host).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            isFocusable = true
            isVerticalScrollBarEnabled = true
            // A single native scroll surface: the goal and instructions
            // are a nonselectable header, then wrapping checkable app rows.
            // No fixed height or nested scroll obscures large-font rows.
            addHeaderView(content, null, false)
            adapter = wrappingRows(emptyList())
            // Fresh ListView has no existing listener. This read-only
            // monitor is installed only by the isolated fixture.
            r.scrollMonitor?.let { setOnScrollListener(it) }
        }
        r.dialog = AlertDialog.Builder(host)
            .setTitle(localized(r.ar, "Choose app for draft", "اختيار تطبيق للمسودة"))
            .setView(r.list)
            .setNegativeButton(localized(r.ar, "Cancel", "إلغاء"), null)
            .setPositiveButton(openLabel(r), null)
            .create()
        pending = r
        r.dialog.setOnDismissListener { handleDismiss(r) }
        val decor = r.dialog.window?.decorView
        if (decor == null) { release(r); return false }
        r.decor = decor
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (pending === r && !r.focusFence.ownDialogFocusChanged(focused)) release(r)
        }
        r.focusListener = listener
        try {
            val observer = decor.viewTreeObserver
            if (!observer.isAlive) { release(r); return false }
            observer.addOnWindowFocusChangeListener(listener)
            r.dialog.show()
        } catch (_: Exception) { release(r); return false }
        if (pending !== r) return false
        if (decor.hasWindowFocus()) r.focusFence.ownDialogFocusChanged(true)
        r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener { clicked ->
            when (r.phase) {
                Phase.READY_TO_LOAD -> if (exactPositive(r, clicked, openLabel(r))) load(r)
                    else release(r)
                Phase.CHOOSING -> if (exactPositive(r, clicked, choiceLabel(r))) choose(r)
                    else release(r)
                else -> Unit
            }
        }
        r.watch = host.lifecycleScope.launch {
            snapshotFlow { currentScope(workerToken) to eligibleContext() }.collect { (live, eligible) ->
                if (pending === r && (!eligible || !live.matchesOrigin(r.origin))) release(r)
            }
        }
        r.expiry = host.lifecycleScope.launch {
            delay(120_000L)
            if (pending === r) release(r)
        }
        return true
    }

    fun scrollStateForTest(): ProductChooserScrollState? {
        mainThread()
        val r = pending ?: return null
        if (!BuildConfig.DEBUG || host.packageName != "com.silentexec.android.debug" ||
            android.os.Build.VERSION.SDK_INT != 31 || !android.os.Build.SUPPORTED_ABIS.contains("x86_64") ||
            r.phase != Phase.CHOOSING || !exactDialogCurrent(r) ||
            !r.list.isShown || !r.list.hasWindowFocus()) return null
        return r.scrollMonitor?.snapshot()
    }

    fun hostFocusChanged(focused: Boolean) {
        mainThread()
        pending?.let { if (!it.focusFence.hostFocusChanged(focused)) release(it) }
    }

    fun cancel() {
        mainThread()
        pending?.let { release(it) }
    }

    private fun track(r: Review, block: suspend () -> Unit) {
        mainThread()
        if (worker?.isCompleted == false) { release(r); return }
        val job = host.lifecycleScope.launch(start = CoroutineStart.LAZY) { block() }
        val token = readWork.trackChooserRead(host, job)
        if (token == null) {
            job.cancel()
            release(r)
            return
        }
        worker = job
        workerToken = token
        job.invokeOnCompletion {
            host.runOnUiThread {
                if (worker === job && workerToken === token) {
                    worker = null
                    workerToken = null
                }
            }
        }
        if (!job.start()) release(r)
    }

    private fun wrappingRows(shown: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(host, android.R.layout.simple_list_item_single_choice, shown) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = super.getView(position, convertView, parent) as CheckedTextView
                row.layoutParams = AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                row.setSingleLine(false)
                row.setHorizontallyScrolling(false)
                row.ellipsize = null
                row.maxLines = Int.MAX_VALUE
                row.minimumHeight = (48 * host.resources.displayMetrics.density).toInt()
                row.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
                return row
            }
        }

    private fun load(r: Review) {
        if (!refreshLive(r)) { release(r); return }
        val live = r.live.get() ?: run { release(r); return }
        // Actual visible Load apps positive action is the local lookup gate.
        val scope = LocalLauncherChooserScope(live.owner, live.sessionId, live.draftRevision, r.openedAt,
            live.offline, live.interactive, live.fastEnabled, userOpenedPicker = true,
            localLookupApproved = true, current = r.live::get)
        r.scope = scope
        r.phase = Phase.LOADING
        r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = false
        r.status.text = localized(r.ar, "Checking launchable apps…", "جارٍ التحقق من التطبيقات…")
        track(r) {
            val snapshot = withTimeoutOrNull(8_000L) {
                withContext(Dispatchers.IO) {
                    val held = r.testHold
                    if (held != null) {
                        held.holdWithoutQuery()
                        null // This deterministic synthetic seam NEVER queries.
                    } else r.lookup.chooserSnapshot(scope)
                }
            }
            if (pending !== r) return@track
            if (!refreshLive(r) || snapshot == null || snapshot.choices.isEmpty()) {
                release(r); return@track
            }
            r.snapshot = snapshot
            val shown = snapshot.choices.map(::shownChoice)
            if (r.list.headerViewsCount != 1) { release(r); return@track }
            r.list.adapter = wrappingRows(shown)
            r.status.text = localized(r.ar, "Select one exact app. Your goal stays editable after this dialog.",
                "اختر تطبيقاً واحداً. سيظل هدفك قابلاً للتعديل بعد إغلاق النافذة.")
            r.phase = Phase.CHOOSING
            val button = r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            button.text = choiceLabel(r)
            button.isEnabled = false
            r.list.setOnItemClickListener { parent, view, position, _ ->
                val choice = snapshot.choices.getOrNull(position - r.list.headerViewsCount)
                if (r.list.headerViewsCount != 1 || pending !== r || r.phase != Phase.CHOOSING || !exactDialogCurrent(r) ||
                    parent !== r.list || !view.isShown || !r.list.hasWindowFocus() || choice == null ||
                    r.list.checkedItemPosition != position || r.list.adapter.getItem(position) != shownChoice(choice)) {
                    release(r)
                } else {
                    r.selected = choice
                    button.isEnabled = true
                }
            }
        }
    }

    private fun choose(r: Review) {
        if (!refreshLive(r)) { release(r); return }
        val snapshot = r.snapshot ?: run { release(r); return }
        val scope = r.scope ?: run { release(r); return }
        val choice = r.selected ?: run { release(r); return }
        val index = snapshot.choices.indexOfFirst { it === choice }
        val position = index + r.list.headerViewsCount
        if (index < 0 || r.list.headerViewsCount != 1 || r.list.checkedItemPosition != position ||
            r.list.adapter.getItem(position) != shownChoice(choice)) { release(r); return }
        r.phase = Phase.REVALIDATING
        r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = false
        r.list.isEnabled = false
        val app = host.applicationContext
        track(r) {
            val staged = withTimeoutOrNull(8_000L) {
                withContext(Dispatchers.IO) {
                    val draft = r.lookup.chooseDraft(scope, snapshot, choice, r.origin.exactDraft)
                    draft?.let { AndroidExplicitAppLaunchDriver.captureStagedChooserSelection(app,
                        r.lookup, scope, it) }
                }
            }
            if (pending !== r) return@track
            if (!refreshLive(r) || staged == null || staged.stamp.identity != choice.identity ||
                staged.stamp.displayedLabel != choice.displayedLabel ||
                !r.focusFence.approveOwnDialog(exactDialogCurrent(r))) {
                release(r); return@track
            }
            // Positive selection only; no launch approval or dispatch.
            r.ready = ProductLauncherDraftSelection(r.origin, staged, r.lookup)
            r.phase = Phase.RETURNING
            r.live.set(null)
            r.dialog.dismiss()
        }
    }

    private fun handleDismiss(r: Review) {
        if (pending !== r) return
        if (r.phase != Phase.RETURNING || r.ready == null) {
            release(r)
            return
        }
        val start = SystemClock.elapsedRealtime()
        r.returnWork = host.lifecycleScope.launch {
            while (pending === r && within(r) && SystemClock.elapsedRealtime() - start in 0L..1_999L) {
                if (ownedCurrent(r) == null) break
                if (host.hasWindowFocus() && r.focusFence.hostFocusChanged(true) &&
                    r.focusFence.isHostRegained() && worker?.isCompleted != false &&
                    !readWork.hasOutstandingWork()) {
                    val result = requireNotNull(r.ready)
                    release(r, cancelReturn = false)
                    // Caller rechecks the exact origin again on main before
                    // publishing its private staged selection.
                    publishDraft(result)
                    return@launch
                }
                delay(50L)
            }
            release(r)
        }
    }

    private fun release(r: Review, cancelReturn: Boolean = true) {
        mainThread()
        if (pending !== r) return
        pending = null
        r.live.set(null)
        r.focusFence.invalidate()
        r.watch?.cancel()
        r.expiry?.cancel()
        if (cancelReturn) r.returnWork?.cancel()
        worker?.cancel()
        val observer = r.decor?.viewTreeObserver
        val listener = r.focusListener
        if (listener != null && observer?.isAlive == true) observer.removeOnWindowFocusChangeListener(listener)
        r.focusListener = null
        r.decor = null
        r.ready = null
        r.snapshot = null
        r.selected = null
        if (r.scrollMonitor != null) r.list.setOnScrollListener(null)
        r.dialog.dismiss()
    }
}
