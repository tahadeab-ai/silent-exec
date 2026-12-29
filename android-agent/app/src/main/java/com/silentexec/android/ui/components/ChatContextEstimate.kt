package com.silentexec.android.ui.components

/**
 * The transcript estimate is not the actual model prompt token count.
 * Local capacity is the last runtime/plan value reported by the current UI
 * state, not evidence of the next generation's allocation. A configured
 * cloud window is a planning limit, not provider-reported capacity.
 */
internal data class ChatContextEstimate(
    val transcriptTokens: Int,
    val requestedTokens: Int?,
    val reportedLocalTokens: Int?,
    val reportedModelMaxTokens: Int?,
    val estimateRatio: Float?
)

internal fun chatContextEstimate(
    usedTokens: Int,
    requestedTokens: Int,
    reportedLocalTokens: Int,
    reportedModelMaxTokens: Int,
    isOffline: Boolean
): ChatContextEstimate {
    val estimate = usedTokens.coerceAtLeast(0)
    val requested = requestedTokens.takeIf { it > 0 }
    val local = reportedLocalTokens.takeIf { isOffline && it > 0 }
    val modelMax = reportedModelMaxTokens.takeIf { local != null && it > local }
    // No invented local fallback capacity while the model has not reported
    // one. Compare cloud estimates against its requested planning limit only.
    val denominator = if (isOffline) local else requested
    return ChatContextEstimate(
        transcriptTokens = estimate,
        requestedTokens = requested,
        reportedLocalTokens = local,
        reportedModelMaxTokens = modelMax,
        estimateRatio = denominator?.let { (estimate.toDouble() / it).coerceIn(0.0, 1.0).toFloat() }
    )
}
