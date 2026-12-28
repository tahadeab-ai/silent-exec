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

/** One admission estimate for a new native allocation. A zero FP16 cap
 * deliberately permits no native FP16 fallback; it is not a context size.
 */
internal data class GgufLoadContextPlan(val primaryContext: Int?, val fp16FallbackCap: Int)

internal fun selectGgufLoadContextPlan(
    requested: Int,
    budgetMb: Long?,
    estimateRequestedMb: (Int) -> Long,
    estimateFp16Mb: ((Int) -> Long)?
): GgufLoadContextPlan {
    require(requested in 512..262144)
    // The pinned llama.cpp context implementation rounds n_ctx up by
    // 256 tokens. Align downward before estimating any native allocation.
    val alignedRequest = requested - requested % 256
    // Preserve the existing headless primary-load behavior, but do not
    // authorize an unmeasured FP16 fallback.
    if (budgetMb == null) return GgufLoadContextPlan(alignedRequest, 0)
    val primary = selectGgufContextForBudget(alignedRequest, budgetMb, estimateRequestedMb)
        ?: return GgufLoadContextPlan(null, 0)
    val fallback = estimateFp16Mb?.let {
        selectGgufContextForBudget(primary, budgetMb, it)
    } ?: 0
    return GgufLoadContextPlan(primary, fallback)
}
