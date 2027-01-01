package com.silentexec.android.ui

import android.os.Build
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.widget.AbsListView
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
/** Read-only owned synthetic fixture observation; no query or app inventory exposed. */
internal class ProductChooserSearchStateForTest(
    val exactInput: Any, val exactList: Any, val exactSnapshot: Any, val revision: Long,
    val snapshotCount: Int, val resultCount: Int, val queryValid: Boolean,
    val selected: Boolean, val useEnabled: Boolean, val imeVisible: Boolean
)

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
 * Actual owned modal issuer for draft-only app selection. Explicit Load
 * issues one immutable snapshot; typing filters only its presentation.
 * Selection and later review/launch remain distinct authority boundaries.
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
        lateinit var goal: TextView
        lateinit var searchInput: EditText
        lateinit var searchClear: ImageButton
        lateinit var searchRow: LinearLayout
        lateinit var shell: LinearLayout
        lateinit var header: LinearLayout
        lateinit var list: ListView
        var decor: View? = null
        var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
        var phase = Phase.READY_TO_LOAD
        var scope: LocalLauncherChooserScope? = null
        var snapshot: LocalLauncherChooserSnapshot? = null
        var projection: ProductLauncherSearchProjection? = null
        var queryRevision = -1L
        var selected: ProductLauncherSearchSelection? = null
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

    private data class ChooserWindow(val width: Int, val height: Int)
    private fun dp(value: Int): Int = (value * host.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun availableChooserWindow(): ChooserWindow? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            val metrics = host.windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val margin = dp(12)
            val width = metrics.bounds.width() - insets.left - insets.right - margin * 2
            val height = metrics.bounds.height() - insets.top - insets.bottom - margin * 2
            if (width !in dp(160)..16_384 || height !in dp(220)..16_384) return null
            ChooserWindow(width, height)
        }.getOrNull()
    }

    private fun invalidateSelection(r: Review) {
        r.selected = null
        r.list.clearChoices()
        r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.isEnabled = false
    }

    private fun selectedCurrent(r: Review): Boolean {
        val selected = r.selected ?: return false
        val projection = r.projection ?: return false
        val snapshot = r.snapshot ?: return false
        val checked = r.list.checkedItemPosition
        if (projection.snapshot !== snapshot || r.list.headerViewsCount != 1 || checked < 1 ||
            checked >= r.list.adapter.count) return false
        return selected.current(r.list, projection, checked - 1, r.list.adapter.getItem(checked))
    }

    private fun updateChoiceEnabled(r: Review) {
        if (pending !== r || r.phase != Phase.CHOOSING) return
        val button = r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        val enabled = worker?.isCompleted != false && !readWork.hasOutstandingWork() &&
            exactDialogCurrent(r) && selectedCurrent(r)
        if (button.isEnabled != enabled) button.isEnabled = enabled
    }

    /** Filter only the exact issued snapshot. No platform query or model. */
    private fun applyProjection(r: Review, query: String): Boolean {
        mainThread()
        if (pending !== r || r.phase != Phase.CHOOSING || !refreshLive(r) ||
            r.queryRevision == Long.MAX_VALUE) { release(r); return false }
        val snapshot = r.snapshot ?: run { release(r); return false }
        invalidateSelection(r)
        val projection = ProductLauncherSearchProjection.create(snapshot, ++r.queryRevision, query)
            ?: run { release(r); return false }
        if (r.list.headerViewsCount != 1 || r.list.parent !== r.shell) {
            release(r); return false
        }
        // Never replace the adapter of a list that can still deliver a
        // pending native click from an earlier query. Retire that list
        // instance and its listener before installing this projection.
        val old = r.list
        val oldHeader = r.header
        r.projection = null
        val fresh = try {
            if (!retireList(old, oldHeader)) { release(r); return false }
            r.shell.removeView(old)
            newList(r, projection)
        } catch (_: Exception) { release(r); return false }
        r.list = fresh
        r.projection = projection
        try {
            r.shell.addView(fresh, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        } catch (_: Exception) { release(r); return false }
        // Do not request focus: the native search input retains its IME
        // focus. The new list remains a native D-pad/TalkBack target.
        fresh.clearChoices()
        fresh.setSelection(0)
        r.searchClear.isEnabled = query.isNotEmpty()
        // Results themselves are the useful content. Keep a full visible
        // message for invalid/no-match states, without a long header
        // displacing real rows at large text or with the keyboard visible.
        r.status.text = when {
            !projection.queryValid -> localized(r.ar, "Search text is not supported.", "نص البحث غير مدعوم.")
            projection.choices.isEmpty() -> localized(r.ar, "No matching eligible apps. Change or clear search.",
                "لا توجد تطبيقات مؤهلة مطابقة. غيّر البحث أو امسحه.")
            else -> ""
        }
        r.status.visibility = if (r.status.text.isNotEmpty()) View.VISIBLE else View.GONE
        updateChoiceEnabled(r)
        return true
    }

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
        val dimensions = availableChooserWindow() ?: return false
        val r = Review(origin, SystemClock.elapsedRealtime(), LocalLauncherLookup.forApplication(host), arabic(), testHold,
            if (monitorScrollForTest) ProductChooserScrollMonitor() else null)
        if (r.openedAt < 0L || !r.focusFence.beginOwnDialog()) return false
        r.goal = TextView(host).apply {
            text = localized(r.ar, "Your goal: ", "هدفك: ") + origin.exactDraft
        }
        r.status = TextView(host).apply {
            text = localized(r.ar,
                "List eligible apps locally, then select an exact app for your draft. Nothing will open.",
                "عرض التطبيقات المؤهلة محلياً ثم اختيار تطبيق للمسودة. لن يُفتح أي تطبيق.")
        }
        r.list = newList(r, null)
        r.searchInput = EditText(host).apply {
            hint = localized(r.ar, "Search eligible apps", "ابحث في التطبيقات المؤهلة")
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            minimumHeight = dp(48)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isEnabled = false
        }
        r.searchClear = ImageButton(host).apply {
            contentDescription = localized(r.ar, "Clear search", "مسح البحث")
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            isEnabled = false
        }
        r.searchRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = View.GONE
            addView(r.searchInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(r.searchClear, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        r.shell = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (r.ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            addView(r.searchRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(r.list, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        r.dialog = AlertDialog.Builder(host)
            .setTitle(localized(r.ar, "Choose app for draft", "اختيار تطبيق للمسودة"))
            .setView(r.shell)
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
            val window = r.dialog.window ?: run { release(r); return false }
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            r.dialog.show()
            if (r.dialog.window !== window) { release(r); return false }
            window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            window.setLayout(dimensions.width, dimensions.height)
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
        r.searchInput.filters = arrayOf(InputFilter { source, start, end, dest, dstart, dend ->
            val length = dest.length.toLong() - (dend - dstart).toLong() + (end - start).toLong()
            if (length in 0L..ProductLauncherSearchProjection.MAX_QUERY_CHARS.toLong()) null
            else {
                // Preserve existing visible text on rejection, but revoke
                // any prior selected projection even for a rejected edit.
                if (pending === r && r.phase == Phase.CHOOSING &&
                    applyProjection(r, r.searchInput.text.toString())) {
                    r.status.text = localized(r.ar, "Search is limited to 256 characters.", "البحث محدود بـ ٢٥٦ حرفاً.")
                    r.status.visibility = View.VISIBLE
                }
                dest.subSequence(dstart, dend)
            }
        })
        r.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (pending !== r) return
                when (r.phase) {
                    Phase.CHOOSING -> applyProjection(r, s?.toString().orEmpty())
                    Phase.REVALIDATING, Phase.RETURNING -> release(r)
                    else -> Unit
                }
            }
        })
        r.searchClear.setOnClickListener {
            if (pending === r && r.phase == Phase.CHOOSING && exactDialogCurrent(r))
                r.searchInput.setText("")
        }
        r.searchInput.setOnEditorActionListener { _, action, _ ->
            if (pending === r && r.phase == Phase.CHOOSING && exactDialogCurrent(r) &&
                action == EditorInfo.IME_ACTION_DONE) {
                host.getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(r.searchInput.windowToken, 0)
                true
            } else false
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

    @androidx.annotation.VisibleForTesting
    fun searchStateForTest(): ProductChooserSearchStateForTest? {
        mainThread()
        val r = pending ?: return null
        if (!BuildConfig.DEBUG || host.packageName != "com.silentexec.android.debug" ||
            Build.VERSION.SDK_INT != 31 || !Build.SUPPORTED_ABIS.contains("x86_64") ||
            r.phase != Phase.CHOOSING || !exactDialogCurrent(r) || !r.searchInput.isShown) return null
        val snapshot = r.snapshot ?: return null
        val projection = r.projection ?: return null
        return ProductChooserSearchStateForTest(r.searchInput, r.list, snapshot, projection.revision,
            snapshot.choices.size, projection.choices.size, projection.queryValid, selectedCurrent(r),
            r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled,
            r.decor?.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true)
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
                    updateChoiceEnabled(r)
                }
            }
        }
        if (!job.start()) release(r)
    }

    private fun retireList(list: ListView, header: LinearLayout): Boolean {
        // Cancel this exact native list's delayed input and remove every
        // callback before detaching it. A queued old callback also fails
        // the list-identity/projection check in the listener below.
        list.cancelPendingInputEvents()
        list.cancelLongPress()
        list.onItemClickListener = null
        list.setOnScrollListener(null)
        list.clearChoices()
        val removed = list.removeHeaderView(header)
        list.adapter = null
        return removed && list.adapter == null && list.onItemClickListener == null
    }

    private fun newList(r: Review, projection: ProductLauncherSearchProjection?): ListView {
        val header = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val pad = if (projection == null) dp(16) else 0
            setPadding(pad, pad, pad, pad)
        }
        // Move the existing exact goal/status views into a fresh header;
        // never reuse a native row or header wrapper from the retired list.
        (r.goal.parent as? ViewGroup)?.removeView(r.goal)
        (r.status.parent as? ViewGroup)?.removeView(r.status)
        header.addView(r.goal)
        header.addView(r.status)
        r.header = header
        val list = ListView(host).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            isFocusable = true
            isVerticalScrollBarEnabled = true
            addHeaderView(header, null, false)
            r.scrollMonitor?.let { setOnScrollListener(it) }
        }
        list.adapter = wrappingRows(list, projection)
        if (projection != null) list.setOnItemClickListener { parent, view, position, _ ->
            // Even an old native callback already dequeued before retirement
            // has no authority over the new list, projection or selection.
            if (r.list !== list || r.projection !== projection) return@setOnItemClickListener
            val row = view as? CheckedTextView
            if (pending !== r || r.phase != Phase.CHOOSING || !exactDialogCurrent(r) ||
                parent !== list || list.parent !== r.shell || !list.isShown || !list.hasWindowFocus() ||
                !list.isAttachedToWindow || list.windowToken !== r.decor?.windowToken ||
                projection.snapshot !== r.snapshot || list.headerViewsCount != 1 ||
                row == null || row.parent !== list || !row.isShown || !row.isAttachedToWindow ||
                row.windowToken !== list.windowToken || !row.isChecked ||
                position < 1 || position >= list.adapter.count ||
                list.getPositionForView(row) != position ||
                list.getChildAt(position - list.firstVisiblePosition) !== row) {
                release(r)
            } else {
                val item = list.adapter.getItem(position) as? LocalLauncherChoice
                val selection = if (item != null && row.text.toString() == shownChoice(item))
                    ProductLauncherSearchSelection.fromCheckedRow(list, projection, position - 1,
                        list.checkedItemPosition - 1, item, row.tag, row.text.toString())
                else null
                if (selection == null) release(r)
                else {
                    r.selected = selection
                    updateChoiceEnabled(r)
                }
            }
        }
        return list
    }

    private fun wrappingRows(owner: ListView, projection: ProductLauncherSearchProjection?): BaseAdapter =
        object : BaseAdapter() {
            private val choices = projection?.choices.orEmpty()
            override fun getCount(): Int = choices.size
            override fun getItem(position: Int): LocalLauncherChoice = choices[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun hasStableIds(): Boolean = false
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView as? CheckedTextView) ?: LayoutInflater.from(host)
                    .inflate(android.R.layout.simple_list_item_single_choice, parent, false) as CheckedTextView
                val item = getItem(position)
                val shown = shownChoice(item)
                row.text = shown
                row.tag = ProductLauncherSearchRowBinding.bind(owner, requireNotNull(projection),
                    position, item, shown) ?: error("Unbound chooser presentation row")
                row.layoutParams = AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                row.setSingleLine(false)
                row.setHorizontallyScrolling(false)
                row.ellipsize = null
                row.maxLines = Int.MAX_VALUE
                row.minimumHeight = dp(48)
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
            r.phase = Phase.CHOOSING
            val button = r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            button.text = choiceLabel(r)
            button.isEnabled = false
            // The complete goal was visible before Load and remains unchanged
            // for the later mandatory review. Keep search/results reachable.
            r.goal.visibility = View.GONE
            (r.goal.parent as? LinearLayout)?.setPadding(0, 0, 0, 0)
            r.status.setPadding(dp(12), dp(8), dp(12), dp(8))
            r.searchRow.visibility = View.VISIBLE
            r.searchInput.isEnabled = true
            applyProjection(r, r.searchInput.text.toString())
        }
    }

    private fun choose(r: Review) {
        if (!refreshLive(r)) { release(r); return }
        val snapshot = r.snapshot ?: run { release(r); return }
        val scope = r.scope ?: run { release(r); return }
        val selection = r.selected ?: run { release(r); return }
        val projection = r.projection ?: run { release(r); return }
        val choice = selection.choice
        if (projection.snapshot !== snapshot || !selectedCurrent(r) ||
            !snapshot.choices.any { it === choice } || worker?.isCompleted == false ||
            readWork.hasOutstandingWork()) { release(r); return }
        r.phase = Phase.REVALIDATING
        r.dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = false
        r.list.isEnabled = false
        r.searchInput.isEnabled = false
        r.searchClear.isEnabled = false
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
            if (!refreshLive(r) || r.projection !== projection || r.selected !== selection ||
                staged == null || staged.stamp.identity != choice.identity ||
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
        r.projection = null
        r.selected = null
        // Revoke the exact list and callbacks before dismissing the modal.
        r.list.cancelPendingInputEvents()
        r.list.cancelLongPress()
        r.list.onItemClickListener = null
        r.list.setOnScrollListener(null)
        r.dialog.dismiss()
    }
}
