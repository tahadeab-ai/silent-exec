package com.silentexec.android.nlp

private val CONTEXT_PRESETS = listOf(131072, 65536, 32768, 16384, 8192, 4096, 2048, 1024, 512)

/** Selects the requested size or a smaller preset; never invents a fitting size. */
internal fun selectGgufContextForBudget(
    requested: Int,
    budgetMb: Long,
    estimateMb: (Int) -> Long
): Int? {
    if (estimateMb(requested) <= budgetMb) return requested
    return CONTEXT_PRESETS.firstOrNull { it < requested && estimateMb(it) <= budgetMb }
}
