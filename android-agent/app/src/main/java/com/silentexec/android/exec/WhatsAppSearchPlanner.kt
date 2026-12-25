package com.silentexec.android.exec

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.Platform
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * Narrow deterministic search-only planner. No model, shell, network, or UI
 * side effects. A caller must apply the existing approval, indexed target
 * freshness and action verification gates before advancing any phase.
 *
 * Not a general language planner: ambiguous input and unrecognized resource
 * IDs deliberately fall through to the normal agent route or fail safely.
 */
internal object WhatsAppSearchPlanner {
    private const val PACKAGE = "com.whatsapp"
    private val request = Regex(
        """(?:open\s+whatsapp\s+and\s+search\s+for|[اأ]فتح\s+(?:ال)?واتس\s*[اأ]ب\s*و\s*[اإا]بحث\s+عن)\s+([\p{L}\p{M}]+(?: +[\p{L}\p{M}]+){0,3})[.!؟]?""",
        RegexOption.IGNORE_CASE
    )
    private val ambiguousWords = setOf(
        "and", "then", "send", "message", "call", "open", "click", "delete", "search", "or", "either", "versus",
        "و", "ثم", "أو", "او"
    )
    // Exact Arabic commands, also rejected when joined to the single conjunction و.
    // Do not strip و from arbitrary names: وليد and وسام remain literal names.
    private val ambiguousArabicCommands = setOf(
        "ارسل", "أرسل", "إرسل", "اتصل", "إتصل", "أتصل", "أفتح", "افتح", "إفتح",
        "احذف", "أحذف", "إحذف", "اضغط", "أضغط", "إضغط", "ابحث", "أبحث", "إبحث"
    )
    private val combiningMarks = Regex("""\p{M}+""")
    private val searchButtons = setOf("com.whatsapp:id/menuitem_search", "com.whatsapp:id/search_button")
    private val searchFields = setOf("com.whatsapp:id/search_src_text", "com.whatsapp:id/search_input",
        "com.whatsapp:id/search_field", "com.whatsapp:id/search_edit_text")

    // Distinguish an invalid literal slot from a different request entirely.
    internal fun hasRequestShape(goal: String): Boolean = request.matches(goal.trim())

    // The old ordinary checkpoint grammar accepted a lone action-word
    // surname (for example Call). This exact English single-token subset
    // admits no compound suffix. Only an authenticated legacy Resume caller
    // may use it; never use it for new or deterministic model-free goals.
    private val legacySingleActionLiteral = Regex(
        """open\s+whatsapp\s+and\s+search\s+for\s+(call|send|message|open|click|delete|search)""",
        RegexOption.IGNORE_CASE
    )

    internal fun parseLegacySingleLiteral(goal: String): String? =
        legacySingleActionLiteral.matchEntire(goal.trim())?.groupValues?.get(1)

    internal fun isSearchButtonId(resourceId: String): Boolean = resourceId in searchButtons
    internal fun isSearchFieldId(resourceId: String): Boolean = resourceId in searchFields

    enum class Phase { ENTER_APP, OPEN_SEARCH, ENTER_QUERY }
    sealed interface Decision {
        data class Advance(val action: ActionCommand, val nextPhase: Phase?) : Decision
        data class Stop(val reason: String) : Decision
    }

    fun parse(goal: String, enabled: Boolean, resumed: Boolean): String? {
        if (!enabled || resumed) return null
        val name = request.matchEntire(goal.trim())?.groupValues?.get(1) ?: return null
        // Ignore combining marks only while checking the denylist; the exact
        // captured name (including marks and spacing) remains the search query.
        if (name.length > 80 || name.split(' ').filter(String::isNotBlank).any {
                val word = combiningMarks.replace(it.lowercase(Locale.ROOT), "")
                word in ambiguousWords || word in ambiguousArabicCommands ||
                    (word.startsWith("و") && word.substring(1) in ambiguousArabicCommands)
            }) return null
        return name
    }

    /** Strict corroboration after an independently verified indexed ACTION_SET_TEXT. */
    fun queryObserved(name: String, command: ActionCommand, before: ScreenObservation, after: ScreenObservation): Boolean {
        if (command.action != ActionType.UI_TYPE || command.target != name ||
            before.packageName != PACKAGE || after.packageName != PACKAGE) return false
        val initial = before.planningWindow ?: return false
        val current = after.planningWindow ?: return false
        if (initial.packageName != PACKAGE || current.packageName != PACKAGE ||
            initial.windowId < 0 || initial.windowId != current.windowId ||
            initial.orientation != current.orientation) return false
        val field = ((command.args as? JsonObject)?.get("field") as? JsonPrimitive)?.content
            ?.removePrefix("#")?.toIntOrNull() ?: return false
        val target = TreeCompressor.compressElementsForAgent(initial.elements).nodeMap[field] ?: return false
        if (!target.isEditable || target.resourceId !in searchFields) return false
        val observed = current.elements.filter { it.isEditable && it.resourceId in searchFields }.singleOrNull()
            ?: return false
        // Strict active-window observation exposes the exact text locally;
        // synthetic tests using only compressed nodes may corroborate via label.
        val actualText = after.exactSearchFieldText ?: observed.label
        return observed.resourceId == target.resourceId && actualText == name
    }

    /**
     * For the initial package launch only, no numeric target is selected.
     * For click/type, a current, same-package, unambiguous resource ID is
     * mandatory. Indexes are taken from the same compact map as the engine.
     * Labels alone (including a message reading "Search") are never authority.
     */
    fun plan(name: String, phase: Phase, observation: ScreenObservation): Decision {
        // Do not accept arbitrary payloads if a caller bypasses parse().
        if (parse("open whatsapp and search for $name", true, false) != name)
            return Decision.Stop("Unsupported search query")
        if (observation.packageName.isBlank()) return Decision.Stop("Foreground could not be verified")
        if (phase == Phase.ENTER_APP && observation.packageName != PACKAGE) {
            return Decision.Advance(ActionCommand(ActionType.OPEN_ANDROID_APP, target = PACKAGE,
                platform = Platform.ANDROID, confidence = 1.0), Phase.OPEN_SEARCH)
        }
        if (observation.packageName != PACKAGE) return Decision.Stop("Search target application changed")
        val window = observation.planningWindow ?: return Decision.Stop("No current indexed search window")
        if (window.packageName != PACKAGE || window.windowId < 0)
            return Decision.Stop("Current search window could not be verified")
        val allElements = window.elements
        val compact = TreeCompressor.compressElementsForAgent(allElements).nodeMap

        val visibleFields = allElements.filter { it.isEditable && it.resourceId in searchFields }
        if (phase == Phase.ENTER_QUERY || visibleFields.isNotEmpty()) {
            val matches = visibleFields
            if (matches.size != 1) return Decision.Stop("Unique search field unavailable")
            val matching = compact.entries.filter { (_, el) -> el.isEditable && el.resourceId == matches.single().resourceId }
            val id = matching.singleOrNull()?.key
            if (id == null || observation.editableTargets?.contains(id) != true)
                return Decision.Stop("Search field unavailable in current dispatch map")
            // Use the existing indexed ui_type path, not focused-field fallback.
            // A caller must verify that this exact indexed target still exists.
            return Decision.Advance(ActionCommand(ActionType.UI_TYPE, target = name,
                args = JsonObject(mapOf("field" to JsonPrimitive("#$id"))),
                platform = Platform.ANDROID, confidence = 1.0), null)
        }

        val matches = allElements.filter { it.isClickable && !it.isEditable && it.resourceId in searchButtons }
        if (matches.size != 1) return Decision.Stop("Unique search control unavailable")
        val matching = compact.entries.filter { (_, el) -> el.isClickable && !el.isEditable &&
            el.resourceId == matches.single().resourceId }
        val id = matching.singleOrNull()?.key
        if (id == null || observation.clickableTargets?.contains(id) != true)
            return Decision.Stop("Search control unavailable in current dispatch map")
        return Decision.Advance(ActionCommand(ActionType.UI_CLICK, target = "#$id",
            platform = Platform.ANDROID, confidence = 1.0), Phase.ENTER_QUERY)
    }
}
