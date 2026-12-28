package com.silentexec.android.exec

import java.util.Locale

/**
 * Deliberately finite local search-entry grammar. The user asks to fill a
 * search input, not submit a search, open results, play, send or perform a
 * follow-on clause. Neither this classifier nor its derived launcher phrase
 * authorizes an action. Never send the complete draft or query to a model.
 */
internal object ExplicitLocalSearchEntryParser {
    private const val MAX_DRAFT_CHARS = 256
    private const val MAX_QUERY_CHARS = 80
    private val opener = Regex("""^(?:open|[اأإ]فتح)[\s\p{Zs}]+""", RegexOption.IGNORE_CASE)
    // Recognize malformed forms before the strict full parse so a later caller
    // can preserve the draft and deny, rather than silently use generic inference.
    private val signal = Regex("""[\s\p{Zs}]+(?:and[\s\p{Zs}]+enter|و[\s\p{Zs}]*[اأإ]كتب)(?![\p{L}\p{N}\p{M}])""", RegexOption.IGNORE_CASE)
    private val en = Regex("""open +(.+?) +and +enter +(.+?) +in +search""", RegexOption.IGNORE_CASE)
    private val ar = Regex("""[اأإ]فتح +(.+?) +و *[اأإ]كتب +(.+?) +في +البحث""")
    private val literal = Regex("""[\p{L}\p{M}\p{N}]+(?: [\p{L}\p{M}\p{N}]+){0,7}""")
    private val marks = Regex("""\p{M}+""")
    private val alef = Regex("[أإآ]")
    private val wordsDenied = setOf(
        "and", "then", "or", "after", "before", "followed", "also", "next", "if", "when",
        "open", "launch", "enter", "search", "submit", "send", "play", "click", "tap", "delete",
        "call", "message", "buy", "pay", "confirm", "install", "download", "share", "post",
        "subscribe", "like", "watch",
        "و", "ثم", "او", "بعد", "قبل", "بعدها", "بعدين", "اذا", "عندما", "افتح", "شغل",
        "اكتب", "ابحث", "بحث", "ارسل", "ارسال", "اضغط", "احذف", "اتصل", "اشتر", "اشتري",
        "ادفع", "اكد", "ثبت", "حمل", "شارك", "انشر", "اشترك", "اعجب", "شاهد", "اعرض",
        "تنفيذ", "نفذ", "ادخال", "ارسله", "ارسالها"
    )

    sealed interface Result {
        object NotRecognized : Result
        /** Recognized shape but invalid/ambiguous; no fallback or task dispatch. */
        object Rejected : Result
        /** Preserve existing known routes; this new grammar may not execute them. */
        object KnownTypedApp : Result
        class Candidate internal constructor(val request: Request) : Result {
            override fun toString() = "SearchEntryCandidate(redacted)"
        }
    }

    class Request private constructor(
        val exactDraft: String,
        val launchGoal: String,
        val literalQuery: String
    ) {
        companion object {
            internal fun parsed(draft: String, app: String, query: String) =
                Request(draft, "open $app", query)
        }

        internal fun sameAs(other: Request) =
            exactDraft == other.exactDraft && launchGoal == other.launchGoal && literalQuery == other.literalQuery

        override fun toString() = "ExplicitLocalSearchEntryRequest(redacted)"
    }

    private fun safeText(value: String): Boolean = value.none { c ->
        Character.isISOControl(c) || Character.getType(c) == Character.FORMAT.toInt() ||
            Character.getType(c) == Character.LINE_SEPARATOR.toInt() ||
            Character.getType(c) == Character.PARAGRAPH_SEPARATOR.toInt()
    }

    private fun validQuery(query: String): Boolean {
        if (query.length !in 1..MAX_QUERY_CHARS || !literal.matches(query)) return false
        return query.split(' ').all { word ->
            val normalized = word.replace(marks, "").replace(alef, "ا").lowercase(Locale.ROOT)
            normalized.isNotEmpty() && normalized !in wordsDenied &&
                !(normalized.startsWith("و") && normalized.drop(1) in wordsDenied)
        }
    }

    fun parse(exactDraft: String): Result {
        val clean = exactDraft.trim()
        if (!opener.containsMatchIn(clean) || !signal.containsMatchIn(clean)) return Result.NotRecognized
        if (exactDraft.length > MAX_DRAFT_CHARS || !safeText(exactDraft)) return Result.Rejected
        val match = en.matchEntire(clean) ?: ar.matchEntire(clean) ?: return Result.Rejected
        val app = match.groupValues[1]
        val query = match.groupValues[2]
        if (!validQuery(query) || app != app.trim()) return Result.Rejected
        val request = Request.parsed(exactDraft, app, query)
        // Existing whole-app parser is the authority for valid labels/package
        // names, including compound/format rejection. No new lookup mechanism.
        val preflight = ExplicitAppIdentitySelector.preflight(request.launchGoal,
            offline = true, interactive = true, fastEnabled = true, freshUserSend = true)
        if (preflight == ExplicitAppIdentityResult.ExistingTypedRoute ||
            FastIntentRouter.select("افتح $app", enabled = true, resumed = false) != null ||
            ExplicitAppIdentitySelector.exactPackageScope(request.launchGoal)?.let(FastIntentRouter::requiresExactPackage) == true)
            return Result.KnownTypedApp
        if (preflight != null) return Result.Rejected
        return Result.Candidate(request)
    }

    /** Exact reviewed identity is independently captured by the local launcher adapter. */
    fun matchesReviewedApp(request: Request, stamp: LocalLauncherReviewStamp, hostPackage: String): Boolean {
        val parsed = (parse(request.exactDraft) as? Result.Candidate)?.request ?: return false
        return request.sameAs(parsed) && stamp.valid() &&
            !FastIntentRouter.requiresExactPackage(stamp.identity.packageName) &&
            ExplicitAppIdentitySelector.isAddressableIdentity(stamp.identity, hostPackage) &&
            ExplicitAppIdentitySelector.matchesReviewedName(request.launchGoal, stamp.identity, stamp.displayedLabel)
    }
}
