package com.silentexec.android.exec

import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import java.util.Locale

/**
 * Experimental, pure search harness. It does not launch apps, touch the UI,
 * submit input, or declare an actual YouTube results page. Production wiring
 * is intentionally disabled until real-device IDs and result evidence exist.
 */
internal object YouTubeSearchHarness {
    const val PACKAGE = "com.google.android.youtube"
    private val request = Regex(
        """(?:open\s+youtube\s+and\s+search\s+for|[اأإ]فتح\s+(?:ال)?يوتيوب\s*و\s*[اأإ]بحث\s+عن)\s+([\p{L}\p{M}\p{Nd}]+(?: +[\p{L}\p{M}\p{Nd}]+){0,4})[.!؟]?""",
        RegexOption.IGNORE_CASE
    )
    // Exact compound suffix only; a second unconstrained command is never
    // interpreted as query text or delegated to the generic model.
    private val compoundRequest = Regex(
        """(?:open\s+youtube\s+and\s+search\s+for|[اأإ]فتح\s+(?:ال)?يوتيوب\s*و\s*[اأإ]بحث\s+عن)\s+([\p{L}\p{M}\p{Nd}]+(?: +[\p{L}\p{M}\p{Nd}]+){0,4})\s+(?:and\s+open\s+(?:the\s+)?first\s+video|ثم\s*[اأإ]فتح\s+[أا]ول\s+(?:فيديو|مقطع(?:\s+فيديو)?)|و\s*[اأإ]فتح\s+[أا]ول\s+(?:فيديو|مقطع(?:\s+فيديو)?))[.!؟]?""",
        RegexOption.IGNORE_CASE
    )
    private val denied = setOf("and", "then", "or", "open", "search", "send", "call", "click",
        "delete", "play", "subscribe", "like", "share", "comment", "buy", "download",
        "و", "ثم", "أو", "او", "افتح", "ابحث", "ارسل", "اتصل", "اضغط", "احذف",
        "شغل", "اشترك", "اعجب", "شارك", "علق", "اشتري", "حمل")
    private val marks = Regex("""\p{M}+""")
    private val alef = Regex("[أإآ]")

    data class LocalRequest(val query: String, val openFirstVideo: Boolean)

    enum class CompoundBlocker { REVIEW_ONLY_RESUME, OFFLINE_REQUIRED, INTERACTIVE_REQUIRED, FAST_PATH_DISABLED }

    data class CompoundAdmission(val request: LocalRequest, val blockers: List<CompoundBlocker>) {
        val admitted: LocalRequest? get() = request.takeIf { blockers.isEmpty() }

        // The requested task remains an editable draft. Never imply that
        // changing a setting will automatically send it or replay a checkpoint.
        fun notice(isArabic: Boolean): String? {
            if (blockers.isEmpty()) return null
            if (CompoundBlocker.REVIEW_ONLY_RESUME in blockers) {
                return if (isArabic)
                    "مهمة يوتيوب المحفوظة للمراجعة فقط. تحقّق من الهاتف يدويًا؛ لن تُعاد المهمة تلقائيًا."
                else "This saved YouTube task is review-only. Check your phone manually; it will not be replayed."
            }
            val requirements = blockers.joinToString(" ") {
                when (it) {
                    CompoundBlocker.OFFLINE_REQUIRED -> if (isArabic)
                        "اختر النموذج المحلي (دون اتصال)." else "Select Local/Offline mode."
                    CompoundBlocker.INTERACTIVE_REQUIRED -> if (isArabic)
                        "اختر التنفيذ التفاعلي من الإعدادات." else "Select Interactive execution in Settings."
                    CompoundBlocker.FAST_PATH_DISABLED -> if (isArabic)
                        "فعّل المسار السريع من الإعدادات." else "Enable Fast Path in Settings."
                    CompoundBlocker.REVIEW_ONLY_RESUME -> error("Resume must be handled separately")
                }
            }
            return if (isArabic) "لم يُرسل الطلب. $requirements ثم أرسل المسودة يدويًا."
            else "No action was dispatched. $requirements Then send this draft manually."
        }
    }

    /** A recognized compound request is either typed or explicitly blocked.
     * No automatic setting mutation, generic model fallback, or task replay. */
    fun compoundAdmission(
        goal: String,
        inferenceSource: InferenceSource,
        executionMode: ExecutionMode,
        fastPathEnabled: Boolean,
        resumed: Boolean
    ): CompoundAdmission? {
        val request = parseCompound(goal, enabled = true, resumed = false) ?: return null
        val blockers = buildList {
            if (resumed) add(CompoundBlocker.REVIEW_ONLY_RESUME)
            if (inferenceSource != InferenceSource.OFFLINE) add(CompoundBlocker.OFFLINE_REQUIRED)
            if (executionMode != ExecutionMode.INTERACTIVE) add(CompoundBlocker.INTERACTIVE_REQUIRED)
            if (!fastPathEnabled) add(CompoundBlocker.FAST_PATH_DISABLED)
        }
        return CompoundAdmission(request, blockers)
    }

    fun parseCompound(goal: String, enabled: Boolean, resumed: Boolean): LocalRequest? {
        if (!enabled || resumed || goal.length > 200) return null
        val query = compoundRequest.matchEntire(goal.trim())?.groupValues?.get(1) ?: return null
        if (parse("open YouTube and search for $query", true, false) != query) return null
        return LocalRequest(query, openFirstVideo = true)
    }

    fun parseTask(goal: String, enabled: Boolean, resumed: Boolean): LocalRequest? =
        parse(goal, enabled, resumed)?.let { LocalRequest(it, openFirstVideo = false) }
            ?: parseCompound(goal, enabled, resumed)

    /** Model-free checkpoints for either exact fresh-only grammar are review-only.
     * Ordinary model-backed and other local routes retain their resume policy. */
    fun isNonReplayableCheckpoint(goal: String, modelFree: Boolean): Boolean =
        modelFree && parseTask(goal, enabled = true, resumed = false) != null

    fun parse(goal: String, enabled: Boolean, resumed: Boolean): String? {
        if (!enabled || resumed || goal.length > 200) return null
        val query = request.matchEntire(goal.trim())?.groupValues?.get(1) ?: return null
        if (query.length > 80 || query.split(' ').any {
                val word = alef.replace(marks.replace(it.lowercase(Locale.ROOT), ""), "ا")
                word in denied || (word.startsWith("و") && word.substring(1) in denied)
            }) return null
        return query
    }

    // Profiles must come from reviewed, app-version-specific local evidence,
    // never from the model, query, screen text, or a remote provider.
    data class Profile(val buttonIds: Set<String>, val fieldIds: Set<String>) {
        init {
            require(buttonIds.isNotEmpty() && fieldIds.isNotEmpty())
            require(buttonIds.intersect(fieldIds).isEmpty())
            require((buttonIds + fieldIds).all {
                it.matches(Regex("""com\.google\.android\.youtube:id/[A-Za-z0-9_]+"""))
            })
        }
    }

    data class Window(val packageName: String, val windowId: Int, val orientation: Int,
        val revision: Long, val activeAndSafe: Boolean)
    data class Target(val index: Int, val resourceId: String, val clickable: Boolean,
        val editable: Boolean, val enabledAndVisible: Boolean)
    data class Snapshot(val window: Window, val targets: List<Target>, val exactFieldText: String? = null)
    enum class Phase { ENTER_APP, OPEN_SEARCH, ENTER_QUERY }
    sealed interface Decision {
        data object LaunchExactPackage : Decision
        data class Click(val window: Window, val target: Target) : Decision
        data class Type(val window: Window, val target: Target, val query: String) : Decision
        data class Stop(val reason: String) : Decision
    }

    fun plan(query: String, phase: Phase, snapshot: Snapshot, profile: Profile?): Decision {
        if (parse("open YouTube and search for $query", true, false) != query)
            return Decision.Stop("Unsupported literal")
        val w = snapshot.window
        if (!w.activeAndSafe || w.windowId < 0 || w.revision < 0 || w.packageName.isBlank())
            return Decision.Stop("No safe active window")
        if (profile == null) return Decision.Stop("No verified search profile")
        if (phase == Phase.ENTER_APP && w.packageName != PACKAGE) return Decision.LaunchExactPackage
        if (w.packageName != PACKAGE) return Decision.Stop("Foreground changed")
        if (snapshot.targets.size > 256 || snapshot.targets.any { it.index <= 0 } ||
            snapshot.targets.map { it.index }.toSet().size != snapshot.targets.size)
            return Decision.Stop("Invalid dispatch map")
        val fields = snapshot.targets.filter { it.resourceId in profile.fieldIds }
        if (phase == Phase.ENTER_QUERY || fields.isNotEmpty()) {
            val field = fields.singleOrNull()?.takeIf { it.enabledAndVisible && it.editable }
                ?: return Decision.Stop("Unique editable search field unavailable")
            return Decision.Type(w, field, query)
        }
        val button = snapshot.targets.filter { it.resourceId in profile.buttonIds }.singleOrNull()
            ?.takeIf { it.enabledAndVisible && it.clickable && !it.editable }
            ?: return Decision.Stop("Unique search button unavailable")
        return Decision.Click(w, button)
    }

    /** Re-observe immediately before dispatch. An index alone is not authority. */
    fun stillCurrent(decision: Decision, fresh: Snapshot, profile: Profile?): Boolean = when (decision) {
        is Decision.Click -> plan("fixture", Phase.OPEN_SEARCH, fresh, profile) == decision
        is Decision.Type -> plan(decision.query, Phase.ENTER_QUERY, fresh, profile) == decision
        else -> false
    }

    /** Exact local field observation is only query-entry evidence, not completion. */
    fun queryEntered(decision: Decision.Type, after: Snapshot, profile: Profile?): Boolean {
        val w = after.window
        if (profile == null || decision.target.resourceId !in profile.fieldIds ||
            !decision.target.editable || !decision.target.enabledAndVisible ||
            !decision.window.activeAndSafe || !w.activeAndSafe || w.packageName != PACKAGE ||
            w.packageName != decision.window.packageName || w.windowId != decision.window.windowId ||
            w.orientation != decision.window.orientation || w.revision <= decision.window.revision ||
            after.exactFieldText != decision.query) return false
        val field = after.targets.filter { it.resourceId in profile.fieldIds }.singleOrNull()
        return field != null && field.resourceId == decision.target.resourceId && field.editable && field.enabledAndVisible
    }
}
