package com.silentexec.android.nlp

/** An SDK initialization configuration, never a hardware execution assertion. */
internal enum class LiteRtBackendConfiguration { CPU, GPU }

internal data class LiteRtBackendConfigurationObservation(
    val requested: LiteRtBackendConfiguration,
    val initialized: LiteRtBackendConfiguration
) {
    val fellBack: Boolean get() = requested != initialized
}

/** Preserve the original one-time GPU-to-CPU retry and cleanup admission gate. */
internal fun <T> initializeLiteRtBackendConfiguration(
    requested: LiteRtBackendConfiguration,
    canFallback: () -> Boolean,
    onFallback: () -> Unit,
    initialize: (LiteRtBackendConfiguration) -> T
): T {
    return try {
        initialize(requested)
    } catch (failure: Throwable) {
        if (requested != LiteRtBackendConfiguration.GPU || !canFallback()) throw failure
        onFallback()
        initialize(LiteRtBackendConfiguration.CPU)
    }
}
