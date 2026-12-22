package com.silentexec.android.nlp

/** Keep automatic fallbacks within the existing Chat prompt-budget floor. */
private val FALLBACK_CONTEXT_PRESETS = listOf(131072, 65536, 32768, 16384, 8192, 4096, 2048)

/** Selects the requested size or a smaller preset; never invents a fitting size. */
internal fun selectGgufContextForBudget(
    requested: Int,
    budgetMb: Long,
    estimateMb: (Int) -> Long
): Int? {
    if (estimateMb(requested) <= budgetMb) return requested
    return FALLBACK_CONTEXT_PRESETS.firstOrNull { it < requested && estimateMb(it) <= budgetMb }
}

/** After a loaded model is reconfigured, expose the effective context, not the RAM estimate. */
internal fun loadedGgufContextResult(
    plannedTokens: Int,
    effectiveTokens: Int,
    budgetWarning: String?
): Pair<Int, String?> {
    if (plannedTokens == effectiveTokens) return effectiveTokens to budgetWarning
    val runtimeWarning = "The GGUF runtime is using $effectiveTokens tokens (prepared for $plannedTokens)."
    return effectiveTokens to listOfNotNull(budgetWarning, runtimeWarning).joinToString(" ")
}
